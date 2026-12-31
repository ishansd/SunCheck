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
    fun neuralSkyMaskProcessorExtractsHorizonAndDistinguishesTreeVsBuilding() {
        val w = 64
        val h = 64
        val classMap = IntArray(w * h)
        // Left half: sky (class 2) top 60%, building (class 1) bottom 40%
        // Right half: overhanging tree branch (class 4) top 25%, open sky (class 2) middle 50%, palm (class 72) bottom 25%
        for (y in 0 until h) {
            for (x in 0 until w) {
                classMap[y * w + x] = if (x < w / 2) {
                    if (y < (h * 0.60).toInt()) 2 else 1
                } else {
                    when {
                        y < (h * 0.25).toInt() -> 4
                        y < (h * 0.75).toInt() -> 2
                        else -> 72
                    }
                }
            }
        }

        val frame = NeuralSkyMaskProcessor.fromAde20kClassMap(classMap, w, h)
        assertTrue("Expected 2D mask populated", frame.mask2d != null && frame.maskWidth == 64 && frame.maskHeight == 64)
        val leftHorizon = frame.horizonYNormalized[10]
        val rightHorizon = frame.horizonYNormalized[38]
        assertTrue("Expected left rising-building horizon ~0.60, got $leftHorizon", abs(leftHorizon - 0.60f) < 0.06f)
        assertTrue("Expected right overhanging-branch sky fraction ~0.50, got $rightHorizon", abs(rightHorizon - 0.50f) < 0.08f)
        assertTrue("Left column should be BUILDING", frame.columnKinds!![10] == com.ishansd.suncheck.solar.ObstructionKind.BUILDING.code)
        assertTrue("Right column should be TREE", frame.columnKinds!![38] == com.ishansd.suncheck.solar.ObstructionKind.TREE.code)
    }
}
