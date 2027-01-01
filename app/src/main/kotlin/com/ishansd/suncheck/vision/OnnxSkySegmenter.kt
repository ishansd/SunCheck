package com.ishansd.suncheck.vision

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import androidx.camera.core.ImageProxy
import com.ishansd.suncheck.solar.ObstructionKind
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Collections
import kotlin.math.max
import kotlin.math.min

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

    fun isFoliageClass(classId: Int): Boolean =
        classId == 4 || classId == 17 || classId == 72 // tree, plant, palm

    fun isSkyClass(classId: Int): Boolean = classId == ADE_CLASS_SKY

    /**
     * Builds a [SkyOverlayFrame] directly from an ADE20K class-ID grid of dimensions [width] x [height].
     */
    fun fromAde20kClassMap(
        classMap: IntArray,
        width: Int,
        height: Int
    ): SkyOverlayFrame {
        val mask = ByteArray(OVERLAY_W * OVERLAY_H)
        var skyPixels = 0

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
                val cls = classMap[sy * width + sx]
                mask[rowOff + ox] = when {
                    isSkyClass(cls) -> {
                        skyPixels++
                        1 // Green: Clear Sky
                    }
                    isFoliageClass(cls) -> 3 // Amber: Trimmable Tree / Palm / Foliage
                    else -> 0                // Red: Building / Wall / Structure
                }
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

        return SkyOverlayFrame(
            horizonYNormalized = smoothed,
            clearSkyRatio = (skyPixels.toFloat() / (OVERLAY_W * OVERLAY_H)).coerceIn(0f, 1f),
            mask2d = contoured,
            maskWidth = OVERLAY_W,
            maskHeight = OVERLAY_H,
            columnKinds = colKinds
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
    private val classMap = IntArray(OUT_W * OUT_H)

    @Synchronized
    fun segment(image: ImageProxy): SkyOverlayFrame {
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

        return NeuralSkyMaskProcessor.fromAde20kClassMap(classMap, OUT_W, OUT_H)
    }

    /**
     * Converts CameraX YUV_420_888 directly into upright ImageNet-normalized NCHW FLOAT32 [1, 3, 512, 512]
     * without allocating intermediate Bitmaps.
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

                val red = (yVal + 1.402f * vVal).coerceIn(0f, 255f)
                val green = (yVal - 0.344136f * uVal - 0.714136f * vVal).coerceIn(0f, 255f)
                val blue = (yVal + 1.772f * uVal).coerceIn(0f, 255f)

                val off = rowOff + c
                inputFloatBuffer.put(off, red * invR - biasR)
                inputFloatBuffer.put(planeSize + off, green * invG - biasG)
                inputFloatBuffer.put(2 * planeSize + off, blue * invB - biasB)
            }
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

        fun createOrNull(context: Context): OnnxSkySegmenter? {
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
                Log.e(TAG, "Failed to initialize ONNX sky segmenter; falling back to YUV", err)
            }.getOrNull()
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
