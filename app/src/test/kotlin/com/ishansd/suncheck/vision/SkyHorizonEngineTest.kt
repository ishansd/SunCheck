package com.ishansd.suncheck.vision

import com.ishansd.suncheck.solar.HorizonProfile
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SkyHorizonEngineTest {

    @Test
    fun detectsMidFrameTreeHorizonOnBlueAndHazySkies() {
        val cols = SkyHorizonEngine.COLUMNS
        val rows = SkyHorizonEngine.ROWS

        // 1. Calibrate on an all-sky frame (hazy pale sky: Y=205, U=138, V=120)
        val calY = FloatArray(cols * rows) { 205f }
        val calU = FloatArray(cols * rows) { 138f }
        val calV = FloatArray(cols * rows) { 120f }
        val sky = SkyHorizonEngine.calibrateSkySignature(calY, calU, calV, cols, rows)

        // 2. Test frame: top half sky (rows 0..31), bottom half dark green tree canopy (rows 32..63)
        val yGrid = FloatArray(cols * rows)
        val uGrid = FloatArray(cols * rows)
        val vGrid = FloatArray(cols * rows)
        for (r in 0 until rows) {
            val isTree = r >= rows / 2
            for (c in 0 until cols) {
                val idx = r * cols + c
                yGrid[idx] = if (isTree) 65f else 202f
                uGrid[idx] = if (isTree) 105f else 137f
                vGrid[idx] = if (isTree) 110f else 121f
            }
        }

        val overlay = SkyHorizonEngine.extractHorizonLine(yGrid, uGrid, vGrid, sky, sensitivity = 1.0f)
        val meanHorizon = overlay.horizonYNormalized.average()
        assertTrue("Expected horizon near 0.50, got $meanHorizon", abs(meanHorizon - 0.50) < 0.06)

        // 3. Fuse into 360° HorizonProfile with camera facing South (180°), pitched up 22°
        val pose = CameraPose(azimuthDeg = 180f, pitchDeg = 22f, rollDeg = 0f, hasSensor = true)
        val fused = SkyHorizonEngine.fuseHorizonIntoProfile(
            current = HorizonProfile.empty(),
            overlay = overlay,
            pose = pose,
            fov = CameraFov(horizontalDeg = 50f, verticalDeg = 64f)
        )

        val southElev = fused.elevationAt(180.0)
        assertTrue("Expected South obstruction near 22°, got $southElev", abs(southElev - 22.0) < 4.0)
        assertTrue("South bin should be marked scanned", fused.scannedMask[36])
    }

    @Test
    fun neuralSkyMaskProcessorExtractsHorizonAndHandlesOverhangingCanopy() {
        val w = 64
        val h = 64
        val prob = FloatArray(w * h)
        // Left half: sky top 60%, solid building bottom 40%
        // Right half: overhanging tree branch top 25%, open sky middle 50%, ground wall bottom 25%
        for (y in 0 until h) {
            for (x in 0 until w) {
                val isSky = if (x < w / 2) {
                    y < (h * 0.60).toInt()
                } else {
                    y in (h * 0.25).toInt() until (h * 0.75).toInt()
                }
                prob[y * w + x] = if (isSky) 0.95f else 0.05f
            }
        }

        val frame = NeuralSkyMaskProcessor.toSkyOverlayFrame(prob, w, h)
        assertTrue("Expected 2D mask populated", frame.mask2d != null && frame.maskWidth == 64 && frame.maskHeight == 64)
        val leftHorizon = frame.horizonYNormalized[10]
        val rightHorizon = frame.horizonYNormalized[38]
        assertTrue("Expected left rising-building horizon ~0.60, got $leftHorizon", abs(leftHorizon - 0.60f) < 0.06f)
        assertTrue("Expected right overhanging-branch sky fraction ~0.50, got $rightHorizon", abs(rightHorizon - 0.50f) < 0.08f)
    }
}
