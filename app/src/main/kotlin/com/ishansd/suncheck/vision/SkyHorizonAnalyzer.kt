package com.ishansd.suncheck.vision

import androidx.camera.core.ImageProxy
import com.ishansd.suncheck.solar.HorizonProfile
import com.ishansd.suncheck.solar.ObstructionKind
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Learned appearance model of today's sky (sampled from zenith / open sky).
 * Works across clear blue skies, hazy grey Indian skies, and bright overcast clouds.
 */
data class SkySignature(
    val meanY: Float,
    val meanU: Float,
    val meanV: Float,
    val stdY: Float,
    val stdChroma: Float
)

/**
 * Result of analyzing a single upright camera frame for sky vs. obstructions.
 * - [horizonYNormalized]: length [SkyHorizonEngine.COLUMNS], each value in [0f..1f] (0 = top, 1 = bottom)
 *   representing the effective horizon boundary for fusing into the 360° HorizonProfile.
 * - [columnKinds]: optional per-column [ObstructionKind.code] (length [SkyHorizonEngine.COLUMNS]).
 * - [mask2d]: optional compact 2D semantic sky mask of dimensions [maskWidth] x [maskHeight]:
 *   `1` = clear sky (green), `3` = trimmable tree/foliage (amber), `0` = building/wall (red), `2` = white contour.
 */
data class SkyOverlayFrame(
    val horizonYNormalized: FloatArray,
    val clearSkyRatio: Float,
    val mask2d: ByteArray? = null,
    /** Uncontoured 2D semantic mask (codes 0/1/3 only) for exact boundary fusion into the sky dome. */
    val rawMask2d: ByteArray? = null,
    val maskWidth: Int = 0,
    val maskHeight: Int = 0,
    val columnKinds: ByteArray? = null,
    val glareRatio: Float = 0f,
    /** Normalized upright (x, y) in [0..1] of the brightest sky/highlight cluster for hardware Spot-AE. */
    val aeMeterX: Float = -1f,
    val aeMeterY: Float = -1f
) {
    val hasAeMeterTarget: Boolean
        get() = aeMeterX in 0f..1f && aeMeterY in 0f..1f

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SkyOverlayFrame) return false
        return horizonYNormalized.contentEquals(other.horizonYNormalized) &&
            clearSkyRatio == other.clearSkyRatio &&
            glareRatio == other.glareRatio &&
            aeMeterX == other.aeMeterX &&
            aeMeterY == other.aeMeterY &&
            maskWidth == other.maskWidth &&
            maskHeight == other.maskHeight &&
            (mask2d?.contentEquals(other.mask2d) ?: (other.mask2d == null)) &&
            (rawMask2d?.contentEquals(other.rawMask2d) ?: (other.rawMask2d == null)) &&
            (columnKinds?.contentEquals(other.columnKinds) ?: (other.columnKinds == null))
    }

    override fun hashCode(): Int {
        var result = horizonYNormalized.contentHashCode()
        result = 31 * result + clearSkyRatio.hashCode()
        result = 31 * result + glareRatio.hashCode()
        result = 31 * result + aeMeterX.hashCode()
        result = 31 * result + aeMeterY.hashCode()
        result = 31 * result + maskWidth
        result = 31 * result + maskHeight
        result = 31 * result + (mask2d?.contentHashCode() ?: 0)
        result = 31 * result + (rawMask2d?.contentHashCode() ?: 0)
        result = 31 * result + (columnKinds?.contentHashCode() ?: 0)
        return result
    }
}

/**
 * Pure-Kotlin sky-vs-obstruction segmentation and 360-degree horizon accumulator.
 * Kept Android-agnostic at the math core so unit tests can verify horizon extraction directly.
 */
object SkyHorizonEngine {

    const val COLUMNS = 48
    const val ROWS = 64

    /**
     * Samples the center-upper sky patch from a downsampled upright YUV grid (size COLUMNS x ROWS)
     * to learn today's exact sky luminance and chromaticity.
     */
    fun calibrateSkySignature(
        yGrid: FloatArray,
        uGrid: FloatArray,
        vGrid: FloatArray,
        cols: Int = COLUMNS,
        rows: Int = ROWS
    ): SkySignature {
        val xStart = cols / 4
        val xEnd = (cols * 3) / 4
        val yStart = rows / 6
        val yEnd = (rows * 3) / 5

        var sumY = 0.0
        var sumU = 0.0
        var sumV = 0.0
        var count = 0
        for (r in yStart until yEnd) {
            val rowOff = r * cols
            for (c in xStart until xEnd) {
                val idx = rowOff + c
                sumY += yGrid[idx]
                sumU += uGrid[idx]
                sumV += vGrid[idx]
                count++
            }
        }
        val n = max(1, count).toDouble()
        val mY = (sumY / n).toFloat()
        val mU = (sumU / n).toFloat()
        val mV = (sumV / n).toFloat()

        var varY = 0.0
        var varC = 0.0
        for (r in yStart until yEnd) {
            val rowOff = r * cols
            for (c in xStart until xEnd) {
                val idx = rowOff + c
                val dy = yGrid[idx] - mY
                val du = uGrid[idx] - mU
                val dv = vGrid[idx] - mV
                varY += dy * dy
                varC += du * du + dv * dv
            }
        }

        return SkySignature(
            meanY = mY,
            meanU = mU,
            meanV = mV,
            stdY = sqrt(varY / n).toFloat().coerceIn(8f, 45f),
            stdChroma = sqrt(varC / n).toFloat().coerceIn(5f, 30f)
        )
    }

    /**
     * Scans each vertical column top-down to find the boundary where clear sky transitions into
     * trees, foliage, parapet walls, water tanks, or buildings.
     *
     * [sensitivity] in [0.4f..1.8f] (default 1.0f): higher = stricter sky matching (flags lighter
     * trees/walls as obstructions); lower = more permissive sky matching.
     */
    fun extractHorizonLine(
        yGrid: FloatArray,
        uGrid: FloatArray,
        vGrid: FloatArray,
        sky: SkySignature,
        sensitivity: Float = 1.0f,
        cols: Int = COLUMNS,
        rows: Int = ROWS
    ): SkyOverlayFrame {
        val rawHorizon = FloatArray(cols)
        val sens = sensitivity.coerceIn(0.4f, 1.8f)

        // Adaptive luma and chroma thresholds relative to learned zenith sky
        val maxDarkDrop = (48f + 1.6f * sky.stdY) / sens
        val maxChromaDist = (26f + 1.8f * sky.stdChroma) / sens
        // Trees & shaded structures are also noticeably darker than the top-of-frame sky
        val minSkyLuma = max(45f, sky.meanY - maxDarkDrop)

        var totalSkyFraction = 0f

        for (c in 0 until cols) {
            var horizonRow = rows // default: entire column is clear sky
            var consecutiveBlocked = 0

            for (r in 0 until rows) {
                val idx = r * cols + c
                val y = yGrid[idx]
                val u = uGrid[idx]
                val v = vGrid[idx]

                val du = u - sky.meanU
                val dv = v - sky.meanV
                val chromaDist = sqrt(du * du + dv * dv)

                // Sky pixel: bright enough AND chromatically close to calibrated sky (or bright white cloud/sun)
                val isBrightWhiteSky = y >= max(190f, sky.meanY - 12f) && chromaDist <= maxChromaDist * 1.4f
                val isNormalSky = y >= minSkyLuma && chromaDist <= maxChromaDist
                // Strong green foliage rejection (in YUV, green foliage has low U and low V compared to sky,
                // or markedly lower luma than sky)
                val isSky = isBrightWhiteSky || isNormalSky

                if (!isSky) {
                    consecutiveBlocked++
                    // Require 2 consecutive non-sky pixels to ignore thin wires/sensor noise
                    if (consecutiveBlocked >= 2) {
                        horizonRow = (r - 1).coerceAtLeast(0)
                        break
                    }
                } else {
                    consecutiveBlocked = 0
                }
            }

            val normY = horizonRow.toFloat() / rows.toFloat()
            rawHorizon[c] = normY
            totalSkyFraction += normY
        }

        // 3-tap median smoothing horizontally to remove single-column jitter while keeping crisp wall edges
        val smoothed = FloatArray(cols) { c ->
            val a = rawHorizon[max(0, c - 1)]
            val b = rawHorizon[c]
            val d = rawHorizon[min(cols - 1, c + 1)]
            median3(a, b, d)
        }

        return SkyOverlayFrame(
            horizonYNormalized = smoothed,
            clearSkyRatio = (totalSkyFraction / cols.toFloat()).coerceIn(0f, 1f)
        )
    }

    /**
     * Projects screen-space sky/obstruction observations into the 2D hemispherical sky dome
     * (72 azimuth x 18 elevation cells = 5° x 5° over 0°..90°).
     *
     * When a 2D semantic mask ([SkyOverlayFrame.mask2d]) is present, every pixel votes directly
     * into its true (azimuth, elevation) dome cell — accurately capturing solid floor-to-ceiling
     * balcony walls, overhead ceilings/balcony roofs, overhanging tree canopies, and open skies.
     *
     * Key physical continuation rule above the top edge of the camera lens:
     * - If the top edge of a column sees clear SKY, upper unseen cells infer SKY (effortless 10s
     *   open-terrace sweeps), without ever erasing an explicitly observed overhead ceiling/canopy.
     * - If the top edge of a column is STILL BLOCKED (tall wall/building/balcony ceiling), upper
     *   unseen cells infer BLOCKED up to 90° until the user tilts up and actually observes sky!
     */
    fun fuseHorizonIntoProfile(
        current: HorizonProfile,
        overlay: SkyOverlayFrame,
        pose: CameraPose,
        fov: CameraFov,
        azimuthOffsetDeg: Float = 0f
    ): HorizonProfile {
        // Record from slight downward tilt all the way up to straight zenith (+90° ceiling/sky)
        if (pose.pitchDeg < -25f || pose.pitchDeg > 90f) return current

        val mask2d = overlay.rawMask2d ?: overlay.mask2d
        if (mask2d != null && overlay.maskWidth > 0 && overlay.maskHeight > 0 &&
            mask2d.size >= overlay.maskWidth * overlay.maskHeight
        ) {
            return fuse2dMaskIntoSkyDome(
                current = current,
                mask2d = mask2d,
                mw = overlay.maskWidth,
                mh = overlay.maskHeight,
                glareRatio = overlay.glareRatio,
                pose = pose,
                fov = fov,
                azimuthOffsetDeg = azimuthOffsetDeg
            )
        }

        // Fallback path for 1D YUV horizon (when neural AI mask is unavailable)
        val newElevs = current.elevationsDeg.copyOf()
        val newMask = current.scannedMask.copyOf()
        val newKinds = current.obstructionKinds.copyOf()
        val newDome = current.domeCells.copyOf()
        val colKinds = overlay.columnKinds
        val rollRad = Math.toRadians(pose.rollDeg.toDouble())
        val cosR = cos(rollRad)
        val sinR = sin(rollRad)
        val cols = overlay.horizonYNormalized.size

        val startC = cols / 10
        val endC = cols - startC

        for (c in startC until endC) {
            val uNorm = (c + 0.5) / cols.toDouble() - 0.5
            val normY = overlay.horizonYNormalized[c]
            val vNorm = 0.5 - normY.toDouble()

            val dxDeg = uNorm * fov.horizontalDeg
            val dyDeg = vNorm * fov.verticalDeg
            // Exact screen-to-world unroll for clockwise rollDeg (matches buildEnuRotationMatrix)
            val worldDeltaAz = dxDeg * cosR + dyDeg * sinR
            val worldDeltaEl = -dxDeg * sinR + dyDeg * cosR

            val pitchScale = max(0.35, cos(Math.toRadians(pose.pitchDeg.toDouble())))
            val worldAz = ((pose.azimuthDeg + azimuthOffsetDeg + worldDeltaAz / pitchScale) % 360.0 + 360.0) % 360.0
            val worldEl = (pose.pitchDeg + worldDeltaEl).coerceIn(0.0, 90.0)
            val bin = HorizonProfile.azimuthToBin(worldAz)

            val obsEl = if (normY <= 0.04f) 90f else worldEl.toFloat()
            if (!newMask[bin]) {
                newElevs[bin] = obsEl
                newMask[bin] = true
                if (colKinds != null && colKinds[c] != ObstructionKind.NONE.code) {
                    newKinds[bin] = colKinds[c]
                }
            } else {
                val prev = newElevs[bin]
                val updated = when {
                    normY >= 0.96f -> min(prev, worldEl.toFloat())
                    normY <= 0.04f -> max(prev, 90f)
                    else -> prev * 0.65f + worldEl.toFloat() * 0.35f
                }
                newElevs[bin] = updated.coerceIn(0f, 90f)
                if (colKinds != null && normY < 0.94f && colKinds[c] != ObstructionKind.NONE.code) {
                    newKinds[bin] = colKinds[c]
                }
            }

            // Sync 2D dome column from updated 1D horizon
            val base = bin * HorizonProfile.ELEV_BINS
            val obsCell = if (newKinds[bin] == ObstructionKind.TREE.code) {
                HorizonProfile.DOME_TREE
            } else {
                HorizonProfile.DOME_BUILDING
            }
            for (eb in 0 until HorizonProfile.ELEV_BINS) {
                val mid = (eb + 0.5) * HorizonProfile.ELEV_STEP_DEG
                newDome[base + eb] = if (mid < newElevs[bin]) obsCell else HorizonProfile.DOME_SKY
            }
        }

        return HorizonProfile(newElevs, newMask, newKinds, newDome)
    }

    private fun fuse2dMaskIntoSkyDome(
        current: HorizonProfile,
        mask2d: ByteArray,
        mw: Int,
        mh: Int,
        glareRatio: Float,
        pose: CameraPose,
        fov: CameraFov,
        azimuthOffsetDeg: Float
    ): HorizonProfile {
        val totalCells = HorizonProfile.BIN_COUNT * HorizonProfile.ELEV_BINS
        val skyVotes = IntArray(totalCells)
        val treeVotes = IntArray(totalCells)
        val bldgVotes = IntArray(totalCells)

        // Track highest elevation band observed in this frame per azimuth bin & whether top saw sky
        val maxSeenEl = IntArray(HorizonProfile.BIN_COUNT) { -1 }
        val topSkyVotes = IntArray(HorizonProfile.BIN_COUNT)
        val topBlockedVotes = IntArray(HorizonProfile.BIN_COUNT)

        val rMat = pose.trueNorthRotationMatrix()
        val tanHalfH = tan(Math.toRadians(fov.horizontalDeg * 0.5))
        val tanHalfV = tan(Math.toRadians(fov.verticalDeg * 0.5))

        // Ignore outermost 8% left/right borders to reduce wide-angle edge distortion
        val xStart = (mw * 0.08f).toInt().coerceAtLeast(1)
        val xEnd = (mw - xStart).coerceAtLeast(xStart + 1)

        for (oy in 0 until mh) {
            val dy = (2.0 * (0.5 - (oy + 0.5) / mh.toDouble())) * tanHalfV
            val rowOff = oy * mw

            for (ox in xStart until xEnd) {
                var code = mask2d[rowOff + ox].toInt()
                // Code 2 is the 1px white boundary contour; inherit immediate vertical neighbor class
                if (code == 2) {
                    code = if (oy > 0) mask2d[(oy - 1) * mw + ox].toInt() else 0
                    if (code == 2) continue
                }

                val dx = (2.0 * ((ox + 0.5) / mw.toDouble() - 0.5)) * tanHalfH

                // Exact 3D camera ray: v_world(E, N, U) = R * (dx, dy, -1)
                val wx = rMat[0] * dx + rMat[1] * dy - rMat[2]
                val wy = rMat[3] * dx + rMat[4] * dy - rMat[5]
                val wz = rMat[6] * dx + rMat[7] * dy - rMat[8]
                if (wz < 0.0) continue

                val horiz = sqrt(wx * wx + wy * wy)
                val worldEl = Math.toDegrees(atan2(wz, horiz)).coerceIn(0.0, 89.99)
                val worldAz = ((Math.toDegrees(atan2(wx, wy)) + azimuthOffsetDeg) % 360.0 + 360.0) % 360.0
                val azBin = HorizonProfile.azimuthToBin(worldAz)
                val elBin = (worldEl / HorizonProfile.ELEV_STEP_DEG).toInt().coerceIn(0, HorizonProfile.ELEV_BINS - 1)
                val cellIdx = azBin * HorizonProfile.ELEV_BINS + elBin

                when (code) {
                    1 -> skyVotes[cellIdx]++
                    3 -> treeVotes[cellIdx]++
                    else -> bldgVotes[cellIdx]++
                }

                if (elBin > maxSeenEl[azBin]) {
                    maxSeenEl[azBin] = elBin
                }
                // Top 3 rows of camera frame tell us whether sky or wall/roof extends past the lens top
                // (only meaningful when not already pointing straight up past zenith)
                if (oy < 3 && pose.pitchDeg < 65f) {
                    if (code == 1) topSkyVotes[azBin]++ else topBlockedVotes[azBin]++
                }
            }
        }

        val newDome = current.domeCells.copyOf()
        val newMask = current.scannedMask.copyOf()
        val newConf = current.domeConfidence.copyOf()
        // Downweight obstruction votes slightly during intense sun glare so a single flared
        // frame cannot wipe out clean scanned sky while real multi-frame walls still lock in.
        val isHighGlare = glareRatio >= 0.12f
        val obsStep = if (isHighGlare) -1 else -2
        val skyStep = 2

        for (az in 0 until HorizonProfile.BIN_COUNT) {
            val topEl = maxSeenEl[az]
            if (topEl < 0) continue

            val base = az * HorizonProfile.ELEV_BINS
            var touchedAny = false

            for (eb in 0 until HorizonProfile.ELEV_BINS) {
                val idx = base + eb
                val s = skyVotes[idx]
                val t = treeVotes[idx]
                val b = bldgVotes[idx]
                val sum = s + t + b
                if (sum == 0) continue

                touchedAny = true
                // True sky majority against combined tree + building obstruction votes
                val obsVotes = t + b
                val frameIsSky = s >= obsVotes
                val frameObsCell = if (t > b) HorizonProfile.DOME_TREE else HorizonProfile.DOME_BUILDING

                val prevConf = newConf[idx].toInt()
                val updatedConf = (prevConf + if (frameIsSky) skyStep else obsStep).coerceIn(-4, 4)
                newConf[idx] = updatedConf.toByte()

                val existingCell = newDome[idx]
                newDome[idx] = when {
                    updatedConf > 0 -> HorizonProfile.DOME_SKY
                    updatedConf < 0 -> when {
                        // Only update obstruction type when this frame actually observed obstruction votes;
                        // never mutate a confirmed DOME_BUILDING into DOME_TREE on a pure-sky jitter frame!
                        !frameIsSky && obsVotes > 0 -> frameObsCell
                        existingCell == HorizonProfile.DOME_TREE || existingCell == HorizonProfile.DOME_BUILDING -> existingCell
                        else -> frameObsCell
                    }
                    else -> if (frameIsSky) HorizonProfile.DOME_SKY else frameObsCell
                }
            }

            if (!touchedAny) continue
            newMask[az] = true

            // Use the temporally filtered top cell (respecting domeConfidence) so a single glared frame
            // cannot flip inferred sky/wall above a locked-in cell!
            val topCell = newDome[base + topEl]
            val topIsSky = topCell == HorizonProfile.DOME_SKY

            // Propagate above the camera's top edge up to 90° zenith WITHOUT crossing explicit ceilings/skies
            for (eb in (topEl + 1) until HorizonProfile.ELEV_BINS) {
                val idx = base + eb
                val prev = newDome[idx]
                if (topIsSky) {
                    // Stop if we hit an explicitly observed overhead roof/ceiling/branch!
                    if (prev == HorizonProfile.DOME_BUILDING || prev == HorizonProfile.DOME_TREE) break
                    if (prev == HorizonProfile.DOME_UNSEEN || prev == HorizonProfile.DOME_INFERRED_BLOCKED) {
                        newDome[idx] = HorizonProfile.DOME_INFERRED_SKY
                    }
                } else {
                    // Stop if we hit explicitly observed real sky above this wall!
                    if (prev == HorizonProfile.DOME_SKY) break
                    // During heavy glare, avoid replacing previously inferred open sky with a glare wall
                    if (prev == HorizonProfile.DOME_UNSEEN || (!isHighGlare && prev == HorizonProfile.DOME_INFERRED_SKY)) {
                        newDome[idx] = HorizonProfile.DOME_INFERRED_BLOCKED
                    }
                }
            }
        }

        return HorizonProfile.fromDomeCells(newDome, newMask, newConf)
    }

    /**
     * Extracts a compact upright (COLUMNS x ROWS) YUV grid from a CameraX [ImageProxy].
     * Handles sensor rotation (0/90/180/270) automatically without allocating full Bitmaps.
     */
    fun downsampleImageProxyToUprightYuv(
        image: ImageProxy,
        cols: Int = COLUMNS,
        rows: Int = ROWS
    ): Triple<FloatArray, FloatArray, FloatArray> {
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val yPixStride = yPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixStride = vPlane.pixelStride

        val rawW = image.width
        val rawH = image.height
        val rot = ((image.imageInfo.rotationDegrees % 360) + 360) % 360

        val yGrid = FloatArray(cols * rows)
        val uGrid = FloatArray(cols * rows)
        val vGrid = FloatArray(cols * rows)

        for (r in 0 until rows) {
            val vFrac = (r + 0.5f) / rows.toFloat()
            val rowOff = r * cols
            for (c in 0 until cols) {
                val uFrac = (c + 0.5f) / cols.toFloat()

                // Map upright normalized (uFrac, vFrac) back into raw sensor buffer coordinates
                val (sxFrac, syFrac) = when (rot) {
                    90 -> vFrac to (1f - uFrac)
                    180 -> (1f - uFrac) to (1f - vFrac)
                    270 -> (1f - vFrac) to uFrac
                    else -> uFrac to vFrac
                }

                val sx = (sxFrac * (rawW - 1)).toInt().coerceIn(0, rawW - 1)
                val sy = (syFrac * (rawH - 1)).toInt().coerceIn(0, rawH - 1)

                val yIdx = sy * yRowStride + sx * yPixStride
                val uvx = sx / 2
                val uvy = sy / 2
                val uIdx = uvy * uRowStride + uvx * uPixStride
                val vIdx = uvy * vRowStride + uvx * vPixStride

                val outIdx = rowOff + c
                yGrid[outIdx] = (yBuf.get(yIdx).toInt() and 0xFF).toFloat()
                uGrid[outIdx] = (uBuf.get(uIdx).toInt() and 0xFF).toFloat()
                vGrid[outIdx] = (vBuf.get(vIdx).toInt() and 0xFF).toFloat()
            }
        }
        return Triple(yGrid, uGrid, vGrid)
    }

    private fun median3(a: Float, b: Float, c: Float): Float {
        return max(min(a, b), min(max(a, b), c))
    }
}
