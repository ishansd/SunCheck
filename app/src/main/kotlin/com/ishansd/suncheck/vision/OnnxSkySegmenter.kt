package com.ishansd.suncheck.vision

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import androidx.camera.core.ImageProxy
import com.ishansd.suncheck.solar.ObstructionKind
import com.ishansd.suncheck.solar.SunAngle
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Collections
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Pure-Kotlin post-processor converting a 2D ADE20K (150-class) semantic class map into:
 * 1. A compact 64x64 2D overlay mask (`1` = Sky, `3` = Tree/Foliage, `0` = Building/Wall, `2` = white contour),
 * 2. A 48-column effective horizon array for 360-degree HorizonProfile fusion, and
 * 3. Per-column dominant [ObstructionKind] (Tree vs. Building/Wall).
 *
 * Kept Android-free so JVM unit tests verify multiclass mask-to-horizon physics directly.
 */
object NeuralSkyMaskProcessor {
    const val OVERLAY_W = 64
    const val OVERLAY_H = 64

    // Standard ADE20K 0-based class IDs (PaddleSeg PP-MobileSeg-Base ADE20K, Apache-2.0)
    const val ADE_CLASS_SKY = 2
    const val ADE_CLASS_WINDOWPANE = 8
    const val ADE_CLASS_LIGHT = 82

    fun isFoliageClass(classId: Int): Boolean =
        classId == 4 || classId == 17 || classId == 72 // tree, plant, palm

    fun isSkyClass(classId: Int): Boolean = classId == ADE_CLASS_SKY

    /**
     * Exact branch-minimal 5-element median (verified across all 5! permutations).
     * Used in a separable H5 -> V5 pass to erase thin 1-2 px balcony pigeon nets,
     * mosquito meshes, and overhead wires before semantic segmentation without blurring edges.
     */
    fun median5(a0: Int, b0: Int, c: Int, d0: Int, e0: Int): Int {
        var a = a0
        var b = b0
        var d = d0
        var e = e0
        if (a > b) {
            val t = a; a = b; b = t
        }
        if (d > e) {
            val t = d; d = e; e = t
        }
        if (a > d) {
            val t1 = a; a = d; d = t1
            val t2 = b; b = e; e = t2
        }
        return if (c > b) {
            if (b > d) min(b, e) else min(c, d)
        } else {
            if (c > d) min(c, e) else min(b, d)
        }
    }

    /**
     * Runs a separable 5-tap median (horizontal then vertical) on a single [width] x [height]
     * unsigned byte channel, writing the filtered unsigned bytes into [out].
     */
    fun separableMedian5(src: ByteArray, tmp: ByteArray, out: ByteArray, width: Int, height: Int) {
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val xm2 = max(0, x - 2)
                val xm1 = max(0, x - 1)
                val xp1 = min(width - 1, x + 1)
                val xp2 = min(width - 1, x + 2)
                tmp[row + x] = median5(
                    src[row + xm2].toInt() and 0xFF,
                    src[row + xm1].toInt() and 0xFF,
                    src[row + x].toInt() and 0xFF,
                    src[row + xp1].toInt() and 0xFF,
                    src[row + xp2].toInt() and 0xFF
                ).toByte()
            }
        }
        for (y in 0 until height) {
            val ym2 = max(0, y - 2) * width
            val ym1 = max(0, y - 1) * width
            val y0 = y * width
            val yp1 = min(height - 1, y + 1) * width
            val yp2 = min(height - 1, y + 2) * width
            for (x in 0 until width) {
                out[y0 + x] = median5(
                    tmp[ym2 + x].toInt() and 0xFF,
                    tmp[ym1 + x].toInt() and 0xFF,
                    tmp[y0 + x].toInt() and 0xFF,
                    tmp[yp1 + x].toInt() and 0xFF,
                    tmp[yp2 + x].toInt() and 0xFF
                ).toByte()
            }
        }
    }

    /**
     * Builds a [SkyOverlayFrame] directly from an ADE20K class-ID grid of dimensions [width] x [height].
     *
     * Optional per-cell average RGB arrays ([cellR], [cellG], [cellB], length 64x64) and optional
     * [sunHaloMask] (cells within ~18° of the astronomical sun) enable anti-glare sky rescue:
     * - Rescues sensor-clipped blazing sun / white-gold glare cores misclassified as wall/ceiling,
     * - Rescues ADE20K indoor-opening confusion (bright `windowpane` / `light` on balconies),
     * - Flood-expands contiguous blown-out glare halos connected to sky/sun without bleeding into
     *   sunlit white walls or foliage.
     */
    fun fromAde20kClassMap(
        classMap: IntArray,
        width: Int,
        height: Int,
        cellR: IntArray? = null,
        cellG: IntArray? = null,
        cellB: IntArray? = null,
        sunHaloMask: BooleanArray? = null
    ): SkyOverlayFrame {
        val total = OVERLAY_W * OVERLAY_H
        val sampledCls = IntArray(total)
        val isSky = BooleanArray(total)
        val hasRgb = cellR != null && cellG != null && cellB != null &&
            cellR.size >= total && cellG.size >= total && cellB.size >= total
        val luma = IntArray(total)
        val sat = IntArray(total)
        var clippedGlareCells = 0

        for (oy in 0 until OVERLAY_H) {
            val sy = if (height == OVERLAY_H) {
                oy
            } else {
                ((oy + 0.5f) / OVERLAY_H * (height - 1)).toInt().coerceIn(0, height - 1)
            }
            val rowOff = oy * OVERLAY_W
            for (ox in 0 until OVERLAY_W) {
                val sx = if (width == OVERLAY_W) {
                    ox
                } else {
                    ((ox + 0.5f) / OVERLAY_W * (width - 1)).toInt().coerceIn(0, width - 1)
                }
                val idx = rowOff + ox
                val cls = classMap[sy * width + sx]
                sampledCls[idx] = cls

                if (isSkyClass(cls)) {
                    isSky[idx] = true
                }

                if (hasRgb) {
                    val r = cellR!![idx]
                    val g = cellG!![idx]
                    val b = cellB!![idx]
                    val y = (0.299f * r + 0.587f * g + 0.114f * b).toInt()
                    val s = max(r, max(g, b)) - min(r, min(g, b))
                    luma[idx] = y
                    sat[idx] = s

                    // 1. Sensor-clipped blazing sun / white-gold glare core
                    val clippedSunCore = r >= 248 && g >= 236 && y >= 242
                    if (clippedSunCore) clippedGlareCells++

                    // 2. ADE20K indoor-opening misclassification under bright glare (windowpane / light)
                    val brightWindowOrLight = (cls == ADE_CLASS_WINDOWPANE || cls == ADE_CLASS_LIGHT) &&
                        y >= 220 && s <= 55

                    // 3. Astronomical sun-disc prior: bright non-foliage glare right on the real Sun
                    val onSunGlare = sunHaloMask != null && idx < sunHaloMask.size && sunHaloMask[idx] &&
                        !isFoliageClass(cls) && y >= 216 && r >= 224 && g >= 208 && s <= 75

                    if (clippedSunCore || brightWindowOrLight || onSunGlare) {
                        isSky[idx] = true
                    }
                }
            }
        }

        // 4. Flood-expand from sky / clipped sun core into contiguous blown-out glare halo
        // (never crosses dark edges, foliage, or normal sunlit white walls below luma 234)
        if (hasRgb) {
            val next = isSky.copyOf()
            var pass = 0
            while (pass < 12) {
                var changed = false
                for (oy in 0 until OVERLAY_H) {
                    val rowOff = oy * OVERLAY_W
                    for (ox in 0 until OVERLAY_W) {
                        val idx = rowOff + ox
                        if (isSky[idx] || isFoliageClass(sampledCls[idx])) continue
                        if (luma[idx] < 234 || cellR!![idx] < 236 || cellG!![idx] < 222 || sat[idx] > 55) continue
                        val adj = (ox > 0 && isSky[idx - 1]) ||
                            (ox < OVERLAY_W - 1 && isSky[idx + 1]) ||
                            (oy > 0 && isSky[idx - OVERLAY_W]) ||
                            (oy < OVERLAY_H - 1 && isSky[idx + OVERLAY_W])
                        if (adj) {
                            next[idx] = true
                            changed = true
                        }
                    }
                }
                if (!changed) break
                next.copyInto(isSky)
                pass++
            }
        }

        val mask = ByteArray(total)
        var skyPixels = 0
        for (idx in 0 until total) {
            mask[idx] = when {
                isSky[idx] -> {
                    skyPixels++
                    1 // Green: Clear Sky
                }
                isFoliageClass(sampledCls[idx]) -> 3 // Amber: Trimmable Tree / Palm / Foliage
                else -> 0                            // Red: Building / Wall / Structure
            }
        }

        // Draw crisp white contour (code 2) strictly on Sky <-> Non-Sky transitions
        val contoured = mask.copyOf()
        for (oy in 1 until OVERLAY_H) {
            val rowOff = oy * OVERLAY_W
            val prevRow = (oy - 1) * OVERLAY_W
            for (ox in 1 until OVERLAY_W) {
                val curSky = (mask[rowOff + ox].toInt() == 1)
                val upSky = (mask[prevRow + ox].toInt() == 1)
                val leftSky = (mask[rowOff + ox - 1].toInt() == 1)
                if (curSky != upSky || curSky != leftSky) {
                    contoured[rowOff + ox] = 2
                }
            }
        }

        // Extract 48-column effective horizon & dominant obstruction type (Tree vs. Building/Wall)
        val cols = SkyHorizonEngine.COLUMNS
        val rawHorizon = FloatArray(cols)
        val colKinds = ByteArray(cols) { ObstructionKind.NONE.code }

        for (c in 0 until cols) {
            val mx = ((c + 0.5f) / cols * (OVERLAY_W - 1)).toInt().coerceIn(0, OVERLAY_W - 1)
            val topIsSky = mask[mx].toInt() == 1 || mask[OVERLAY_W + mx].toInt() == 1
            var colSkyCount = 0
            var firstBlockedRow = OVERLAY_H
            var consecutiveBlocked = 0
            var treePixels = 0
            var bldgPixels = 0

            for (my in 0 until OVERLAY_H) {
                val code = mask[my * OVERLAY_W + mx].toInt()
                if (code == 1) {
                    colSkyCount++
                    consecutiveBlocked = 0
                } else {
                    if (code == 3) treePixels++ else bldgPixels++
                    consecutiveBlocked++
                    if (firstBlockedRow == OVERLAY_H && consecutiveBlocked >= 2) {
                        firstBlockedRow = (my - 1).coerceAtLeast(0)
                    }
                }
            }

            rawHorizon[c] = if (topIsSky) {
                firstBlockedRow.toFloat() / OVERLAY_H.toFloat()
            } else {
                // Overhanging branch or fully blocked column: preserve open sky fraction
                colSkyCount.toFloat() / OVERLAY_H.toFloat()
            }

            colKinds[c] = when {
                treePixels == 0 && bldgPixels == 0 -> ObstructionKind.NONE.code
                treePixels >= bldgPixels -> ObstructionKind.TREE.code
                else -> ObstructionKind.BUILDING.code
            }
        }

        // 3-tap horizontal median smoothing on horizon curve
        val smoothed = FloatArray(cols) { c ->
            val a = rawHorizon[max(0, c - 1)]
            val b = rawHorizon[c]
            val d = rawHorizon[min(cols - 1, c + 1)]
            max(min(a, b), min(max(a, b), d))
        }

        // Compute brightest sky/highlight centroid in upright normalized [0..1] coordinates
        // so CameraX hardware Spot-AE meters the bright sky instead of dark balcony walls!
        var aeMeterX = -1f
        var aeMeterY = -1f
        if (hasRgb) {
            var peakLuma = 0
            val yLimit = (OVERLAY_H * 0.80f).toInt()
            val xMargin = (OVERLAY_W * 0.08f).toInt()
            for (oy in 2 until yLimit) {
                val rowOff = oy * OVERLAY_W
                for (ox in xMargin until (OVERLAY_W - xMargin)) {
                    val idx = rowOff + ox
                    if (isSky[idx] || luma[idx] >= 225) {
                        if (luma[idx] > peakLuma) peakLuma = luma[idx]
                    }
                }
            }
            if (peakLuma >= 185) {
                val threshold = max(185, peakLuma - 18)
                var sumX = 0.0
                var sumY = 0.0
                var weightSum = 0.0
                for (oy in 2 until yLimit) {
                    val rowOff = oy * OVERLAY_W
                    for (ox in xMargin until (OVERLAY_W - xMargin)) {
                        val idx = rowOff + ox
                        val yVal = luma[idx]
                        if (yVal >= threshold && (isSky[idx] || yVal >= 230)) {
                            val w = (yVal - threshold + 1).toDouble()
                            sumX += ((ox + 0.5) / OVERLAY_W) * w
                            sumY += ((oy + 0.5) / OVERLAY_H) * w
                            weightSum += w
                        }
                    }
                }
                if (weightSum > 0.0) {
                    aeMeterX = (sumX / weightSum).toFloat().coerceIn(0.10f, 0.90f)
                    aeMeterY = (sumY / weightSum).toFloat().coerceIn(0.08f, 0.78f)
                }
            }
        }

        return SkyOverlayFrame(
            horizonYNormalized = smoothed,
            clearSkyRatio = (skyPixels.toFloat() / total).coerceIn(0f, 1f),
            mask2d = contoured,
            rawMask2d = mask,
            maskWidth = OVERLAY_W,
            maskHeight = OVERLAY_H,
            columnKinds = colKinds,
            glareRatio = (clippedGlareCells.toFloat() / total).coerceIn(0f, 1f),
            aeMeterX = aeMeterX,
            aeMeterY = aeMeterY
        )
    }
}

/**
 * On-device ONNX Runtime multiclass semantic segmentation engine running PaddleSeg's
 * Apache-2.0 PP-MobileSeg-Base ADE20K (150 classes, FP16 weights with fused pre-upsample ArgMax).
 *
 * - Input:  FLOAT32 NCHW [1, 3, 512, 512] (ImageNet-normalized RGB)
 * - Output: UINT8 [1, 64, 64] (4 KB class-ID map directly from fused ArgMax; avoids 78+ MB logit upsample)
 * - Runs 100% offline on-device; cleanly distinguishes Sky (class 2) from dark storm clouds,
 *   sunlit white walls, hazy buildings, and trimmable trees/palms!
 */
class OnnxSkySegmenter private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    private val inputName: String
) : AutoCloseable {

    private val inputFloatBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(3 * IN_W * IN_H * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()

    private val inputShape = longArrayOf(1L, 3L, IN_H.toLong(), IN_W.toLong())
    private val rawR = ByteArray(IN_W * IN_H)
    private val rawG = ByteArray(IN_W * IN_H)
    private val rawB = ByteArray(IN_W * IN_H)
    private val tmpR = ByteArray(IN_W * IN_H)
    private val tmpG = ByteArray(IN_W * IN_H)
    private val tmpB = ByteArray(IN_W * IN_H)
    private val classMap = IntArray(OUT_W * OUT_H)
    private val cellSumR = IntArray(OUT_W * OUT_H)
    private val cellSumG = IntArray(OUT_W * OUT_H)
    private val cellSumB = IntArray(OUT_W * OUT_H)
    private val cellAvgR = IntArray(OUT_W * OUT_H)
    private val cellAvgG = IntArray(OUT_W * OUT_H)
    private val cellAvgB = IntArray(OUT_W * OUT_H)
    private val sunHaloMask = BooleanArray(OUT_W * OUT_H)

    @Synchronized
    fun segment(
        image: ImageProxy,
        pose: CameraPose? = null,
        fov: CameraFov? = null,
        azimuthOffsetDeg: Float = 0f,
        currentSun: SunAngle? = null
    ): SkyOverlayFrame {
        fillNormalizedNchwFromImageProxy(image)
        inputFloatBuffer.rewind()

        OnnxTensor.createTensor(env, inputFloatBuffer, inputShape).use { inputTensor ->
            session.run(Collections.singletonMap(inputName, inputTensor)).use { result ->
                val outTensor = result[0] as OnnxTensor
                val outBytes = outTensor.byteBuffer
                val count = min(classMap.size, outBytes.remaining())
                for (i in 0 until count) {
                    classMap[i] = outBytes.get(i).toInt() and 0xFF
                }
            }
        }

        val hasSunMask = fillSunHaloMask(pose, fov, azimuthOffsetDeg, currentSun)

        return NeuralSkyMaskProcessor.fromAde20kClassMap(
            classMap = classMap,
            width = OUT_W,
            height = OUT_H,
            cellR = cellAvgR,
            cellG = cellAvgG,
            cellB = cellAvgB,
            sunHaloMask = if (hasSunMask) sunHaloMask else null
        )
    }

    /**
     * Marks cells within ~18° exact 3D angular radius of the current daytime Sun using the
     * 3x3 True-North rotation matrix (exact across all roll angles and straight-up zenith tilts).
     */
    private fun fillSunHaloMask(
        pose: CameraPose?,
        fov: CameraFov?,
        azimuthOffsetDeg: Float,
        sun: SunAngle?
    ): Boolean {
        if (pose == null || !pose.hasSensor || fov == null || sun == null || sun.elevationDeg < 2.0) {
            return false
        }
        val rMat = pose.trueNorthRotationMatrix()
        val azRad = Math.toRadians(sun.azimuthDeg - azimuthOffsetDeg)
        val elRad = Math.toRadians(sun.elevationDeg)
        val cosEl = cos(elRad)
        val sx = cosEl * sin(azRad)
        val sy = cosEl * cos(azRad)
        val sz = sin(elRad)

        // World ENU -> Device coordinates via R^T * sun_world
        val sunDevX = rMat[0] * sx + rMat[3] * sy + rMat[6] * sz
        val sunDevY = rMat[1] * sx + rMat[4] * sy + rMat[7] * sz
        val sunDevZ = rMat[2] * sx + rMat[5] * sy + rMat[8] * sz

        // Camera forward is (0, 0, -1); skip quickly if Sun is far behind/outside the lens
        val cosMaxView = cos(Math.toRadians(max(fov.horizontalDeg, fov.verticalDeg) * 0.75 + 18.0))
        if (-sunDevZ < cosMaxView) {
            return false
        }

        val tanHalfH = tan(Math.toRadians(fov.horizontalDeg * 0.5))
        val tanHalfV = tan(Math.toRadians(fov.verticalDeg * 0.5))
        val cosHaloThreshold = cos(Math.toRadians(18.0))
        var anyMarked = false

        for (oy in 0 until OUT_H) {
            val dy = (2.0 * (0.5 - (oy + 0.5) / OUT_H.toDouble())) * tanHalfV
            val rowOff = oy * OUT_W
            for (ox in 0 until OUT_W) {
                val dx = (2.0 * ((ox + 0.5) / OUT_W.toDouble() - 0.5)) * tanHalfH
                val invLen = 1.0 / sqrt(dx * dx + dy * dy + 1.0)
                // Unit camera ray (dx, dy, -1) * invLen dotted with unit sun vector in device coords
                val cosAng = (dx * sunDevX + dy * sunDevY - sunDevZ) * invLen
                val inside = cosAng >= cosHaloThreshold
                sunHaloMask[rowOff + ox] = inside
                if (inside) anyMarked = true
            }
        }
        return anyMarked
    }

    /**
     * Converts CameraX YUV_420_888 directly into upright RGB, applies a zero-allocation
     * separable 5-tap median filter (removing thin 1-2 px balcony pigeon nets / mesh / wires
     * without blurring building or tree edges), and writes ImageNet-normalized NCHW FLOAT32.
     */
    private fun fillNormalizedNchwFromImageProxy(image: ImageProxy) {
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

        val planeSize = IN_W * IN_H
        val invR = 1f / (255f * STD_R)
        val invG = 1f / (255f * STD_G)
        val invB = 1f / (255f * STD_B)
        val biasR = MEAN_R / STD_R
        val biasG = MEAN_G / STD_G
        val biasB = MEAN_B / STD_B

        // Pass 1: Extract upright 512x512 RGB bytes
        for (r in 0 until IN_H) {
            val vFrac = (r + 0.5f) / IN_H.toFloat()
            val rowOff = r * IN_W
            for (c in 0 until IN_W) {
                val uFrac = (c + 0.5f) / IN_W.toFloat()

                val sxFrac: Float
                val syFrac: Float
                when (rot) {
                    90 -> {
                        sxFrac = vFrac
                        syFrac = 1f - uFrac
                    }
                    180 -> {
                        sxFrac = 1f - uFrac
                        syFrac = 1f - vFrac
                    }
                    270 -> {
                        sxFrac = 1f - vFrac
                        syFrac = uFrac
                    }
                    else -> {
                        sxFrac = uFrac
                        syFrac = vFrac
                    }
                }

                val sx = (sxFrac * (rawW - 1)).toInt().coerceIn(0, rawW - 1)
                val sy = (syFrac * (rawH - 1)).toInt().coerceIn(0, rawH - 1)

                val yVal = (yBuf.get(sy * yRowStride + sx * yPixStride).toInt() and 0xFF).toFloat()
                val uvx = sx shr 1
                val uvy = sy shr 1
                val uVal = (uBuf.get(uvy * uRowStride + uvx * uPixStride).toInt() and 0xFF) - 128f
                val vVal = (vBuf.get(uvy * vRowStride + uvx * vPixStride).toInt() and 0xFF) - 128f

                val off = rowOff + c
                rawR[off] = (yVal + 1.402f * vVal).toInt().coerceIn(0, 255).toByte()
                rawG[off] = (yVal - 0.344136f * uVal - 0.714136f * vVal).toInt().coerceIn(0, 255).toByte()
                rawB[off] = (yVal + 1.772f * uVal).toInt().coerceIn(0, 255).toByte()
            }
        }

        // Pass 2: Horizontal 5-tap median (erases vertical pigeon-net strings & wires)
        for (r in 0 until IN_H) {
            val rowOff = r * IN_W
            for (c in 0 until IN_W) {
                val cm2 = max(0, c - 2)
                val cm1 = max(0, c - 1)
                val cp1 = min(IN_W - 1, c + 1)
                val cp2 = min(IN_W - 1, c + 2)
                val idx = rowOff + c
                tmpR[idx] = NeuralSkyMaskProcessor.median5(
                    rawR[rowOff + cm2].toInt() and 0xFF,
                    rawR[rowOff + cm1].toInt() and 0xFF,
                    rawR[idx].toInt() and 0xFF,
                    rawR[rowOff + cp1].toInt() and 0xFF,
                    rawR[rowOff + cp2].toInt() and 0xFF
                ).toByte()
                tmpG[idx] = NeuralSkyMaskProcessor.median5(
                    rawG[rowOff + cm2].toInt() and 0xFF,
                    rawG[rowOff + cm1].toInt() and 0xFF,
                    rawG[idx].toInt() and 0xFF,
                    rawG[rowOff + cp1].toInt() and 0xFF,
                    rawG[rowOff + cp2].toInt() and 0xFF
                ).toByte()
                tmpB[idx] = NeuralSkyMaskProcessor.median5(
                    rawB[rowOff + cm2].toInt() and 0xFF,
                    rawB[rowOff + cm1].toInt() and 0xFF,
                    rawB[idx].toInt() and 0xFF,
                    rawB[rowOff + cp1].toInt() and 0xFF,
                    rawB[rowOff + cp2].toInt() and 0xFF
                ).toByte()
            }
        }

        // Pass 3: Vertical 5-tap median (erases horizontal net strings) + write NCHW FloatBuffer + 64x64 avg RGB
        cellSumR.fill(0)
        cellSumG.fill(0)
        cellSumB.fill(0)

        for (r in 0 until IN_H) {
            val rm2 = max(0, r - 2) * IN_W
            val rm1 = max(0, r - 1) * IN_W
            val r0 = r * IN_W
            val rp1 = min(IN_H - 1, r + 1) * IN_W
            val rp2 = min(IN_H - 1, r + 2) * IN_W
            val cellRowOff = (r shr 3) * OUT_W

            for (c in 0 until IN_W) {
                val red = NeuralSkyMaskProcessor.median5(
                    tmpR[rm2 + c].toInt() and 0xFF,
                    tmpR[rm1 + c].toInt() and 0xFF,
                    tmpR[r0 + c].toInt() and 0xFF,
                    tmpR[rp1 + c].toInt() and 0xFF,
                    tmpR[rp2 + c].toInt() and 0xFF
                )
                val green = NeuralSkyMaskProcessor.median5(
                    tmpG[rm2 + c].toInt() and 0xFF,
                    tmpG[rm1 + c].toInt() and 0xFF,
                    tmpG[r0 + c].toInt() and 0xFF,
                    tmpG[rp1 + c].toInt() and 0xFF,
                    tmpG[rp2 + c].toInt() and 0xFF
                )
                val blue = NeuralSkyMaskProcessor.median5(
                    tmpB[rm2 + c].toInt() and 0xFF,
                    tmpB[rm1 + c].toInt() and 0xFF,
                    tmpB[r0 + c].toInt() and 0xFF,
                    tmpB[rp1 + c].toInt() and 0xFF,
                    tmpB[rp2 + c].toInt() and 0xFF
                )

                val cellIdx = cellRowOff + (c shr 3)
                cellSumR[cellIdx] += red
                cellSumG[cellIdx] += green
                cellSumB[cellIdx] += blue

                val off = r0 + c
                inputFloatBuffer.put(off, red * invR - biasR)
                inputFloatBuffer.put(planeSize + off, green * invG - biasG)
                inputFloatBuffer.put(2 * planeSize + off, blue * invB - biasB)
            }
        }

        for (i in 0 until OUT_W * OUT_H) {
            cellAvgR[i] = cellSumR[i] shr 6 // / 64 (8x8 block per 64x64 cell)
            cellAvgG[i] = cellSumG[i] shr 6
            cellAvgB[i] = cellSumB[i] shr 6
        }
    }

    override fun close() {
        runCatching { session.close() }
    }

    companion object {
        private const val TAG = "OnnxSkySegmenter"
        private const val MODEL_ASSET_NAME = "pp_mobileseg_ade20k_fp16.onnx"
        private const val EXPECTED_MODEL_BYTES = 11_891_685L
        private const val IN_W = 512
        private const val IN_H = 512
        private const val OUT_W = 64
        private const val OUT_H = 64

        private const val MEAN_R = 0.485f
        private const val MEAN_G = 0.456f
        private const val MEAN_B = 0.406f
        private const val STD_R = 0.229f
        private const val STD_G = 0.224f
        private const val STD_B = 0.225f

        /**
         * Loads the Apache-2.0 PP-MobileSeg-Base FP16 ONNX model and returns an explicit [Result]
         * so initialization errors are surfaced cleanly rather than silently downgrading.
         */
        fun create(context: Context): Result<OnnxSkySegmenter> {
            return runCatching {
                val modelFile = ensureCachedModelFile(context)
                val env = OrtEnvironment.getEnvironment()
                val opts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(4)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                }
                val session = env.createSession(modelFile.absolutePath, opts)
                val inputName = session.inputNames.first()
                Log.i(TAG, "Loaded Apache-2.0 PP-MobileSeg-Base FP16 ONNX ($inputName -> class_ids [1,64,64])")
                OnnxSkySegmenter(env, session, inputName)
            }.onFailure { err ->
                Log.e(TAG, "Failed to initialize ONNX sky segmenter", err)
            }
        }

        private fun ensureCachedModelFile(context: Context): File {
            val outFile = File(context.cacheDir, MODEL_ASSET_NAME)
            if (outFile.exists() && outFile.length() == EXPECTED_MODEL_BYTES) {
                return outFile
            }
            val tmpFile = File(context.cacheDir, "$MODEL_ASSET_NAME.tmp")
            context.assets.open(MODEL_ASSET_NAME).use { input ->
                tmpFile.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            }
            if (outFile.exists()) outFile.delete()
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
            return outFile
        }
    }
}
