package com.ishansd.suncheck.vision

import androidx.camera.core.ImageProxy
import com.ishansd.suncheck.solar.HorizonProfile
import com.ishansd.suncheck.solar.ObstructionKind
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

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
    val maskWidth: Int = 0,
    val maskHeight: Int = 0,
    val columnKinds: ByteArray? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SkyOverlayFrame) return false
        return horizonYNormalized.contentEquals(other.horizonYNormalized) &&
            clearSkyRatio == other.clearSkyRatio &&
            maskWidth == other.maskWidth &&
            maskHeight == other.maskHeight &&
            (mask2d?.contentEquals(other.mask2d) ?: (other.mask2d == null)) &&
            (columnKinds?.contentEquals(other.columnKinds) ?: (other.columnKinds == null))
    }

    override fun hashCode(): Int {
        var result = horizonYNormalized.contentHashCode()
        result = 31 * result + clearSkyRatio.hashCode()
        result = 31 * result + maskWidth
        result = 31 * result + maskHeight
        result = 31 * result + (mask2d?.contentHashCode() ?: 0)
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
     * Projects screen-space horizon contour points into world (azimuth, elevation) angles
     * and updates the 72-bin [HorizonProfile] smoothly.
     */
    fun fuseHorizonIntoProfile(
        current: HorizonProfile,
        overlay: SkyOverlayFrame,
        pose: CameraPose,
        fov: CameraFov,
        azimuthOffsetDeg: Float = 0f
    ): HorizonProfile {
        // Only record horizon bins when camera is reasonably aimed near the horizon/sky (not pointed at feet)
        if (pose.pitchDeg < -20f || pose.pitchDeg > 78f) return current

        val newElevs = current.elevationsDeg.copyOf()
        val newMask = current.scannedMask.copyOf()
        val newKinds = current.obstructionKinds.copyOf()
        val colKinds = overlay.columnKinds
        val rollRad = Math.toRadians(pose.rollDeg.toDouble())
        val cosR = cos(rollRad)
        val sinR = sin(rollRad)
        val cols = overlay.horizonYNormalized.size

        // Ignore extreme 10% left/right borders to reduce lens distortion
        val startC = cols / 10
        val endC = cols - startC

        for (c in startC until endC) {
            val uNorm = (c + 0.5) / cols.toDouble() - 0.5 // -0.5 (left) .. +0.5 (right)
            val vNorm = 0.5 - overlay.horizonYNormalized[c].toDouble() // +0.5 (top) .. -0.5 (bottom)

            // Unroll camera-plane offsets into world horizontal/vertical angular offsets
            val dxDeg = uNorm * fov.horizontalDeg
            val dyDeg = vNorm * fov.verticalDeg
            val worldDeltaAz = dxDeg * cosR - dyDeg * sinR
            val worldDeltaEl = dxDeg * sinR + dyDeg * cosR

            // Account for cos(pitch) horizontal stretch when tilted upward
            val pitchScale = max(0.35, cos(Math.toRadians(pose.pitchDeg.toDouble())))
            val worldAz = ((pose.azimuthDeg + azimuthOffsetDeg + worldDeltaAz / pitchScale) % 360.0 + 360.0) % 360.0
            val worldEl = (pose.pitchDeg + worldDeltaEl).coerceIn(0.0, 88.0)

            val bin = ((worldAz / HorizonProfile.BIN_STEP_DEG).toInt()) % HorizonProfile.BIN_COUNT

            // If horizon is pinned to bottom of frame (all sky visible), only lower bin if camera actually
            // sees below the previously recorded elevation; if pinned to top (all blocked), only raise it.
            val normY = overlay.horizonYNormalized[c]
            val obsEl = worldEl.toFloat()

            if (!newMask[bin]) {
                newElevs[bin] = obsEl
                newMask[bin] = true
                if (colKinds != null && colKinds[c] != ObstructionKind.NONE.code) {
                    newKinds[bin] = colKinds[c]
                }
            } else {
                val prev = newElevs[bin]
                val updated = when {
                    normY >= 0.96f -> min(prev, obsEl) // all sky -> obstruction cannot be higher than bottom of view
                    normY <= 0.04f -> max(prev, obsEl) // all blocked -> obstruction is at least top of view
                    else -> prev * 0.65f + obsEl * 0.35f // clear boundary visible -> smooth convergence
                }
                newElevs[bin] = updated.coerceIn(0f, 88f)
                if (colKinds != null && normY < 0.94f && colKinds[c] != ObstructionKind.NONE.code) {
                    newKinds[bin] = colKinds[c]
                }
            }
        }

        return HorizonProfile(newElevs, newMask, newKinds)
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
