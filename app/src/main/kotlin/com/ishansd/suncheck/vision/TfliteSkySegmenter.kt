package com.ishansd.suncheck.vision

import android.content.Context
import androidx.camera.core.ImageProxy
import com.ishansd.suncheck.solar.ObstructionKind
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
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

    // ADE20K 0-based class IDs (matching nvidia/segformer-b0-finetuned-ade-512-512 & Qualcomm AI Hub)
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
            val sy = ((oy + 0.5f) / OVERLAY_H * (height - 1)).toInt().coerceIn(0, height - 1)
            val rowOff = oy * OVERLAY_W
            for (ox in 0 until OVERLAY_W) {
                val sx = ((ox + 0.5f) / OVERLAY_W * (width - 1)).toInt().coerceIn(0, width - 1)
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
 * On-device LiteRT (TFLite) multiclass semantic segmentation engine running Qualcomm AI Hub's
 * quantized W8A8 SegFormer-B0 ADE20K (4.15 MB, 150 classes, Apache-2.0).
 *
 * - Input:  UINT8 RGB [1, 512, 512, 3] (raw 0..255 bytes; normalization baked into graph)
 * - Output: UINT8 logits [1, 128, 128, 150] (direct unsigned argmax over 150 ADE20K classes)
 * - Runs 100% offline on CPU via XNNPACK; distinguishes Sky (class 2) from dark storm clouds,
 *   sunlit white walls, hazy buildings, and trimmable trees/palms!
 */
class TfliteSkySegmenter private constructor(
    private val interpreter: Interpreter,
    private val inWidth: Int,
    private val inHeight: Int,
    private val outWidth: Int,
    private val outHeight: Int,
    private val numClasses: Int
) : AutoCloseable {

    private val inputBuffer: ByteBuffer = ByteBuffer
        .allocateDirect(inWidth * inHeight * 3)
        .order(ByteOrder.nativeOrder())

    private val outputBuffer: ByteBuffer = ByteBuffer
        .allocateDirect(outWidth * outHeight * numClasses)
        .order(ByteOrder.nativeOrder())

    private val outputBytes = ByteArray(outWidth * outHeight * numClasses)
    private val sampledClassMap = IntArray(NeuralSkyMaskProcessor.OVERLAY_W * NeuralSkyMaskProcessor.OVERLAY_H)

    @Synchronized
    fun segment(image: ImageProxy): SkyOverlayFrame {
        fillUint8RgbFromImageProxy(image)
        outputBuffer.rewind()
        interpreter.run(inputBuffer, outputBuffer)
        outputBuffer.rewind()
        outputBuffer.get(outputBytes)

        // Stride-sample directly onto the 64x64 overlay grid (4,096 pixels x 150 unsigned bytes < 2 ms)
        val ow = NeuralSkyMaskProcessor.OVERLAY_W
        val oh = NeuralSkyMaskProcessor.OVERLAY_H
        for (oy in 0 until oh) {
            val sy = ((oy + 0.5f) / oh * (outHeight - 1)).toInt().coerceIn(0, outHeight - 1)
            val outRowBase = oy * ow
            val tensorRowBase = sy * outWidth
            for (ox in 0 until ow) {
                val sx = ((ox + 0.5f) / ow * (outWidth - 1)).toInt().coerceIn(0, outWidth - 1)
                val base = (tensorRowBase + sx) * numClasses
                var bestClass = 0
                var bestVal = outputBytes[base].toInt() and 0xFF
                for (c in 1 until numClasses) {
                    val v = outputBytes[base + c].toInt() and 0xFF
                    if (v > bestVal) {
                        bestVal = v
                        bestClass = c
                    }
                }
                sampledClassMap[outRowBase + ox] = bestClass
            }
        }

        return NeuralSkyMaskProcessor.fromAde20kClassMap(sampledClassMap, ow, oh)
    }

    /**
     * Converts CameraX YUV_420_888 directly into upright UINT8 RGB [1, H, W, 3] tensor bytes
     * without allocating intermediate Bitmaps.
     */
    private fun fillUint8RgbFromImageProxy(image: ImageProxy) {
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

        inputBuffer.rewind()

        for (r in 0 until inHeight) {
            val vFrac = (r + 0.5f) / inHeight.toFloat()
            for (c in 0 until inWidth) {
                val uFrac = (c + 0.5f) / inWidth.toFloat()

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

                val red = (yVal + 1.402f * vVal).toInt().coerceIn(0, 255)
                val green = (yVal - 0.344136f * uVal - 0.714136f * vVal).toInt().coerceIn(0, 255)
                val blue = (yVal + 1.772f * uVal).toInt().coerceIn(0, 255)

                inputBuffer.put(red.toByte())
                inputBuffer.put(green.toByte())
                inputBuffer.put(blue.toByte())
            }
        }
    }

    override fun close() {
        runCatching { interpreter.close() }
    }

    companion object {
        private const val MODEL_ASSET_NAME = "segformer_ade20k.tflite"

        fun createOrNull(context: Context): TfliteSkySegmenter? {
            return runCatching {
                val afd = context.assets.openFd(MODEL_ASSET_NAME)
                val mapped = FileInputStream(afd.fileDescriptor).channel.map(
                    FileChannel.MapMode.READ_ONLY,
                    afd.startOffset,
                    afd.declaredLength
                )
                afd.close()

                val opts = Interpreter.Options().apply {
                    numThreads = 4
                    useXNNPACK = true
                }
                val interpreter = Interpreter(mapped, opts)
                val inTensor = interpreter.getInputTensor(0)
                val outTensor = interpreter.getOutputTensor(0)

                // Verify expected UINT8 [1, H, W, 3] -> UINT8 [1, OH, OW, C] layout
                require(inTensor.dataType() == DataType.UINT8 && outTensor.dataType() == DataType.UINT8) {
                    "Unexpected SegFormer tensor dtypes: in=${inTensor.dataType()}, out=${outTensor.dataType()}"
                }
                val inShape = inTensor.shape()
                val outShape = outTensor.shape()
                val inH = inShape[1]
                val inW = inShape[2]
                val outH = outShape[1]
                val outW = outShape[2]
                val numClasses = outShape[3]

                TfliteSkySegmenter(interpreter, inW, inH, outW, outH, numClasses)
            }.getOrNull()
        }
    }
}
