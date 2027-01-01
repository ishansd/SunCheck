package com.ishansd.suncheck.vision

import androidx.camera.core.ImageProxy
import com.ishansd.suncheck.solar.HorizonProfile
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Immutable snapshot of the stitched 360° x 90° hemispherical sky panorama.
 * Layout: row-major [WIDTH] x [HEIGHT] (360 x 90 = 1° azimuth x 1° elevation):
 * - x = 0..359 corresponds to azimuth 0° (N) -> 90° (E) -> 180° (S) -> 270° (W) -> 359°
 * - y = 0 corresponds to 90° (Zenith), y = 89 corresponds to 0° (Horizon)
 * Unseen pixels have ARGB = 0 (fully transparent).
 */
data class SkyDomePanorama(
    val width: Int = WIDTH,
    val height: Int = HEIGHT,
    val pixels: IntArray
) {
    val hasCapturedPixels: Boolean
        get() = pixels.any { (it ushr 24) != 0 }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SkyDomePanorama) return false
        return width == other.width && height == other.height && pixels.contentEquals(other.pixels)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + pixels.contentHashCode()
        return result
    }

    companion object {
        const val WIDTH = 360
        const val HEIGHT = 90
    }
}

/**
 * Lightweight real-time spherical panorama stitcher (~130 KB ARGB buffer).
 * Projects each analyzed CameraX YUV frame directly into 360° x 90° equirectangular
 * sky coordinates using lens-center weighting so overlapping frames stay sharp and seam-free.
 */
class SkyDomePanoramaBuilder {
    private val pixels = IntArray(SkyDomePanorama.WIDTH * SkyDomePanorama.HEIGHT)
    private val bestCenterScore = FloatArray(SkyDomePanorama.WIDTH * SkyDomePanorama.HEIGHT) { Float.MAX_VALUE }

    @Synchronized
    fun reset() {
        pixels.fill(0)
        bestCenterScore.fill(Float.MAX_VALUE)
    }

    @Synchronized
    fun snapshot(): SkyDomePanorama? {
        val copy = pixels.copyOf()
        val pano = SkyDomePanorama(pixels = copy)
        return if (pano.hasCapturedPixels) pano else null
    }

    /**
     * Stitches an upright CameraX YUV_420_888 [image] directly into the 360° x 90° sky dome.
     * Uses a 96x96 sample grid (~1-2 ms on mobile CPU) with center-weighted splatting.
     */
    @Synchronized
    fun fuseFrame(
        image: ImageProxy,
        pose: CameraPose,
        fov: CameraFov,
        azimuthOffsetDeg: Float = 0f
    ) {
        if (!pose.hasSensor || pose.pitchDeg < -25f || pose.pitchDeg > 90f) return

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

        val rollRad = Math.toRadians(pose.rollDeg.toDouble())
        val cosR = cos(rollRad)
        val sinR = sin(rollRad)

        val gridW = 96
        val gridH = 96
        val xStart = 4
        val xEnd = gridW - 4

        for (gy in 0 until gridH) {
            val vFrac = (gy + 0.5f) / gridH.toFloat()
            val vNorm = 0.5 - vFrac.toDouble()
            val dyDeg = vNorm * fov.verticalDeg

            for (gx in xStart until xEnd) {
                val uFrac = (gx + 0.5f) / gridW.toFloat()
                val uNorm = uFrac.toDouble() - 0.5
                val dxDeg = uNorm * fov.horizontalDeg

                val worldDeltaAz = dxDeg * cosR - dyDeg * sinR
                val worldDeltaEl = dxDeg * sinR + dyDeg * cosR

                var worldEl = pose.pitchDeg.toDouble() + worldDeltaEl
                if (worldEl < 0.0) continue

                var azShift = 0.0
                var effectiveDeltaAz = worldDeltaAz
                if (worldEl > 90.0) {
                    worldEl = (180.0 - worldEl).coerceIn(0.0, 89.9)
                    azShift = 180.0
                    effectiveDeltaAz = -worldDeltaAz
                }

                val pitchScale = max(0.28, cos(Math.toRadians(worldEl.coerceIn(0.0, 82.0))))
                val worldAz = ((pose.azimuthDeg + azimuthOffsetDeg + azShift + effectiveDeltaAz / pitchScale) % 360.0 + 360.0) % 360.0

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
                val argb = (0xFF shl 24) or (red shl 16) or (green shl 8) or blue

                // Prefer pixels closer to the lens center (less wide-angle distortion)
                val centerDist = (uNorm * uNorm + vNorm * vNorm).toFloat()
                val px = worldAz.toInt().coerceIn(0, SkyDomePanorama.WIDTH - 1)
                val py = (SkyDomePanorama.HEIGHT - 1 - worldEl.toInt()).coerceIn(0, SkyDomePanorama.HEIGHT - 1)

                // Splat to target pixel + horizontal neighbor at higher elevations to avoid sparse gaps
                val xRadius = if (worldEl > 55.0) 2 else 1
                for (dy in 0..1) {
                    val ty = (py + dy).coerceIn(0, SkyDomePanorama.HEIGHT - 1)
                    val rowBase = ty * SkyDomePanorama.WIDTH
                    for (dx in 0 until xRadius) {
                        val tx = (px + dx) % SkyDomePanorama.WIDTH
                        val idx = rowBase + tx
                        val prevScore = bestCenterScore[idx]
                        if (prevScore == Float.MAX_VALUE || centerDist < prevScore * 0.85f) {
                            pixels[idx] = argb
                            bestCenterScore[idx] = centerDist
                        } else if (centerDist <= prevScore * 1.15f) {
                            pixels[idx] = blendArgb(pixels[idx], argb, 0.35f)
                            bestCenterScore[idx] = min(prevScore, centerDist)
                        }
                    }
                }
            }
        }
    }

    /**
     * Pure-Kotlin helper used by JVM tests to inject a solid RGB patch at a camera pose
     * without requiring Android's ImageProxy.
     */
    @Synchronized
    fun fuseSyntheticPatchForTest(
        argb: Int,
        pose: CameraPose,
        fov: CameraFov,
        azimuthOffsetDeg: Float = 0f
    ) {
        val gridW = 48
        val gridH = 48
        for (gy in 0 until gridH) {
            val vNorm = 0.5 - (gy + 0.5) / gridH.toDouble()
            val worldEl = pose.pitchDeg.toDouble() + vNorm * fov.verticalDeg
            if (worldEl < 0.0 || worldEl >= 90.0) continue
            val pitchScale = max(0.28, cos(Math.toRadians(worldEl.coerceIn(0.0, 82.0))))
            val py = (SkyDomePanorama.HEIGHT - 1 - worldEl.toInt()).coerceIn(0, SkyDomePanorama.HEIGHT - 1)
            for (gx in 0 until gridW) {
                val uNorm = (gx + 0.5) / gridW.toDouble() - 0.5
                val worldAz = ((pose.azimuthDeg + azimuthOffsetDeg + (uNorm * fov.horizontalDeg) / pitchScale) % 360.0 + 360.0) % 360.0
                val px = worldAz.toInt().coerceIn(0, SkyDomePanorama.WIDTH - 1)
                val idx = py * SkyDomePanorama.WIDTH + px
                pixels[idx] = argb
                bestCenterScore[idx] = 0f
            }
        }
    }

    private fun blendArgb(dst: Int, src: Int, alpha: Float): Int {
        val inv = 1f - alpha
        val r = (((dst shr 16) and 0xFF) * inv + ((src shr 16) and 0xFF) * alpha).toInt().coerceIn(0, 255)
        val g = (((dst shr 8) and 0xFF) * inv + ((src shr 8) and 0xFF) * alpha).toInt().coerceIn(0, 255)
        val b = ((dst and 0xFF) * inv + (src and 0xFF) * alpha).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
}
