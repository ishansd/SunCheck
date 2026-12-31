package com.ishansd.suncheck.vision

import android.content.Context
import androidx.camera.core.ImageProxy
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin helper converting a 2D neural sky probability grid (height x width) into:
 * 1. A compact 64x64 2D overlay mask (1 = sky, 0 = obstruction, 2 = white contour edge), and
 * 2. A 48-column effective horizon array for 360-degree HorizonProfile fusion.
 *
 * Kept Android-free so JVM unit tests verify mask-to-horizon physics directly.
 */
object NeuralSkyMaskProcessor {
    const val OVERLAY_W = 64
    const val OVERLAY_H = 64

    fun toSkyOverlayFrame(
        probMap: FloatArray,
        width: Int,
        height: Int,
        threshold: Float = 0.5f
    ): SkyOverlayFrame {
        // Detect if raw outputs are logits outside [0, 1] and apply sigmoid if needed
        var minV = Float.MAX_VALUE
        var maxV = -Float.MAX_VALUE
        for (i in probMap.indices step 17) {
            val v = probMap[i]
            if (v < minV) minV = v
            if (v > maxV) maxV = v
        }
        val isLogits = (minV < -0.02f || maxV > 1.02f)

        fun isSkyAt(x: Int, y: Int): Boolean {
            val raw = probMap[y * width + x]
            val p = if (isLogits) (1.0f / (1.0f + exp(-raw))) else raw
            return p >= threshold
        }

        // 1. Build 64x64 2D overlay mask with crisp 1px contour edges
        val mask = ByteArray(OVERLAY_W * OVERLAY_H)
        var skyPixels = 0
        for (oy in 0 until OVERLAY_H) {
            val sy = ((oy + 0.5f) / OVERLAY_H * (height - 1)).toInt().coerceIn(0, height - 1)
            val rowOff = oy * OVERLAY_W
            for (ox in 0 until OVERLAY_W) {
                val sx = ((ox + 0.5f) / OVERLAY_W * (width - 1)).toInt().coerceIn(0, width - 1)
                val sky = isSkyAt(sx, sy)
                if (sky) skyPixels++
                mask[rowOff + ox] = if (sky) 1 else 0
            }
        }
        // Mark sky/obstruction boundary pixels with code 2 for white contour drawing
        val contoured = mask.copyOf()
        for (oy in 1 until OVERLAY_H) {
            val rowOff = oy * OVERLAY_W
            val prevRow = (oy - 1) * OVERLAY_W
            for (ox in 1 until OVERLAY_W) {
                val cur = mask[rowOff + ox]
                if (cur != mask[prevRow + ox] || cur != mask[rowOff + ox - 1]) {
                    contoured[rowOff + ox] = 2
                }
            }
        }

        // 2. Extract 48-column effective horizon for 360° HorizonProfile fusion:
        //    - Standard case (open sky at top): walk down to the highest rising obstruction (trees/walls/towers).
        //    - Overhanging canopy case (blocked at top, sky underneath): use column sky fraction so
        //      overhead branches aren't miscounted as 100% solid ground walls.
        val cols = SkyHorizonEngine.COLUMNS
        val rawHorizon = FloatArray(cols)
        for (c in 0 until cols) {
            val mx = ((c + 0.5f) / cols * (OVERLAY_W - 1)).toInt().coerceIn(0, OVERLAY_W - 1)
            val topIsSky = mask[mx].toInt() == 1 || mask[OVERLAY_W + mx].toInt() == 1
            var colSkyCount = 0
            var firstBlockedRow = OVERLAY_H
            var consecutiveBlocked = 0
            for (my in 0 until OVERLAY_H) {
                val isSky = mask[my * OVERLAY_W + mx].toInt() == 1
                if (isSky) {
                    colSkyCount++
                    consecutiveBlocked = 0
                } else {
                    consecutiveBlocked++
                    if (firstBlockedRow == OVERLAY_H && consecutiveBlocked >= 2) {
                        firstBlockedRow = (my - 1).coerceAtLeast(0)
                    }
                }
            }

            rawHorizon[c] = if (topIsSky) {
                firstBlockedRow.toFloat() / OVERLAY_H.toFloat()
            } else {
                // Overhanging branch or fully blocked column
                colSkyCount.toFloat() / OVERLAY_H.toFloat()
            }
        }

        // 3-tap horizontal median smoothing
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
            maskHeight = OVERLAY_H
        )
    }
}

/**
 * On-device LiteRT (TFLite) binary sky segmentation engine running Wolosky-Net U2-Net (2.35 MB,
 * SAM3-distilled on 27,374 outdoor sky images). Runs 100% offline on CPU via XNNPACK with zero
 * sky calibration required.
 */
class TfliteSkySegmenter private constructor(
    private val interpreter: Interpreter,
    private val inWidth: Int,
    private val inHeight: Int,
    private val outWidth: Int,
    private val outHeight: Int
) : AutoCloseable {

    private val inputBuffer: ByteBuffer = ByteBuffer
        .allocateDirect(4 * inWidth * inHeight * 3)
        .order(ByteOrder.nativeOrder())

    private val outputBuffer: ByteBuffer = ByteBuffer
        .allocateDirect(4 * outWidth * outHeight)
        .order(ByteOrder.nativeOrder())

    private val outputFloats = FloatArray(outWidth * outHeight)

    @Synchronized
    fun segment(image: ImageProxy): SkyOverlayFrame {
        fillInputFromImageProxy(image)
        outputBuffer.rewind()
        interpreter.run(inputBuffer, outputBuffer)
        outputBuffer.rewind()
        outputBuffer.asFloatBuffer().get(outputFloats)
        return NeuralSkyMaskProcessor.toSkyOverlayFrame(
            probMap = outputFloats,
            width = outWidth,
            height = outHeight
        )
    }

    /**
     * Converts CameraX YUV_420_888 directly into upright normalized RGB float32 [0..1] NHWC tensor
     * without allocating intermediate Bitmaps.
     */
    private fun fillInputFromImageProxy(image: ImageProxy) {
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
        val floatBuf = inputBuffer.asFloatBuffer()
        val inv255 = 1.0f / 255.0f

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

                // BT.601 YUV -> RGB [0..1]
                val red = (yVal + 1.402f * vVal).coerceIn(0f, 255f) * inv255
                val green = (yVal - 0.344136f * uVal - 0.714136f * vVal).coerceIn(0f, 255f) * inv255
                val blue = (yVal + 1.772f * uVal).coerceIn(0f, 255f) * inv255

                floatBuf.put(red)
                floatBuf.put(green)
                floatBuf.put(blue)
            }
        }
    }

    override fun close() {
        runCatching { interpreter.close() }
    }

    companion object {
        private const val MODEL_ASSET_NAME = "sky_seg.tflite"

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
                val inShape = interpreter.getInputTensor(0).shape() // [1, H, W, 3]
                val outShape = interpreter.getOutputTensor(0).shape() // [1, H, W, 1]
                val inH = if (inShape.size >= 3 && inShape[1] > 0) inShape[1] else 320
                val inW = if (inShape.size >= 3 && inShape[2] > 0) inShape[2] else 320
                val outH = if (outShape.size >= 3 && outShape[1] > 0) outShape[1] else inH
                val outW = if (outShape.size >= 3 && outShape[2] > 0) outShape[2] else inW

                TfliteSkySegmenter(interpreter, inW, inH, outW, outH)
            }.getOrNull()
        }
    }
}
