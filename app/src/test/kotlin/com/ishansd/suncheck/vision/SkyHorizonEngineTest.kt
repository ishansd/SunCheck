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

    @Test
    fun levelBalconySweepMarksSolidWallsAllTheWayToZenithAndScoresLow() {
        // Simulate standing on a West-facing balcony holding the phone nearly level (pitch = +5°)
        // and panning 360°: 260° is solid red apartment wall (0% sky), 100° West (220°..320°) has
        // railing at bottom, sky in middle, and balcony ceiling at top of camera frame!
        val w = 64
        val h = 64
        val wallClassMap = IntArray(w * h) { 1 } // 100% ADE20K building/wall
        val wallOverlay = NeuralSkyMaskProcessor.fromAde20kClassMap(wallClassMap, w, h)

        val westOpenClassMap = IntArray(w * h) { idx ->
            val y = idx / w
            when {
                y < 14 -> 1 // balcony ceiling slab at top of camera (~24°..38°)
                y < 42 -> 2 // open West sky gap in middle
                else -> 1   // balcony railing / opposite buildings at bottom
            }
        }
        val westOverlay = NeuralSkyMaskProcessor.fromAde20kClassMap(westOpenClassMap, w, h)

        var profile = HorizonProfile.empty()
        val fov = CameraFov(horizontalDeg = 52f, verticalDeg = 66f)

        // Pan 360° in 20° steps holding phone nearly level (pitch = 5°)
        for (az in 0 until 360 step 20) {
            val isWestOpening = az in 230..310
            val overlay = if (isWestOpening) westOverlay else wallOverlay
            profile = SkyHorizonEngine.fuseHorizonIntoProfile(
                current = profile,
                overlay = overlay,
                pose = CameraPose(azimuthDeg = az.toFloat(), pitchDeg = 5f, rollDeg = 0f, hasSensor = true),
                fov = fov
            )
        }

        // Solid East/South walls MUST be blocked all the way up to 75° (not capped at ~38°!)
        assertTrue("East wall at 60° elevation must be blocked", profile.isBlockedAt(90.0, 60.0))
        assertTrue("South wall at 75° elevation must be blocked", profile.isBlockedAt(180.0, 75.0))
        // West opening must allow mid-elevation sky (~15°) while STILL blocking the overhead ceiling (~60°)!
        assertTrue("West opening at 15° elevation should be open sky", !profile.isBlockedAt(270.0, 15.0))
        assertTrue("West balcony ceiling at 60° elevation must be blocked", profile.isBlockedAt(270.0, 60.0))

        val report = com.ishansd.suncheck.solar.SolarPotentialEngine.evaluate(
            horizon = profile,
            location = com.ishansd.suncheck.solar.GeoLocation.BENGALURU,
            systemSizeKw = 3.0
        )
        assertTrue(
            "Level West-facing balcony sweep must NOT get an inflated score (expected <= 30, got ${report.solarScore})",
            report.solarScore <= 30
        )
    }

    @Test
    fun dippingCameraBelowCeilingDoesNotEraseObservedOverheadCeiling() {
        val w = 64
        val h = 64
        // Frame 1: tilted up (+25°), sees balcony ceiling across top half (~25°..58°)
        val ceilingMap = IntArray(w * h) { idx -> if (idx / w < 32) 1 else 2 }
        val ceilingOverlay = NeuralSkyMaskProcessor.fromAde20kClassMap(ceilingMap, w, h)
        // Frame 2: dipped down (-5°), sees sky at top of frame (+5°..+28°) below the ceiling
        val lowSkyMap = IntArray(w * h) { idx -> if (idx / w < 32) 2 else 1 }
        val lowSkyOverlay = NeuralSkyMaskProcessor.fromAde20kClassMap(lowSkyMap, w, h)

        val fov = CameraFov(horizontalDeg = 52f, verticalDeg = 66f)
        var profile = HorizonProfile.empty()
        profile = SkyHorizonEngine.fuseHorizonIntoProfile(
            profile, ceilingOverlay, CameraPose(270f, 25f, 0f, true), fov
        )
        profile = SkyHorizonEngine.fuseHorizonIntoProfile(
            profile, lowSkyOverlay, CameraPose(270f, -5f, 0f, true), fov
        )

        assertTrue("Sky gap at 15° should remain open", !profile.isBlockedAt(270.0, 15.0))
        assertTrue("Observed ceiling at 45° must stay blocked", profile.isBlockedAt(270.0, 45.0))
        assertTrue("Ceiling continuation at 75° must NOT be overwritten with sky", profile.isBlockedAt(270.0, 75.0))
    }

    @Test
    fun skyDomePanoramaBuilderStitchesPixelsAtTargetAzimuthAndElevation() {
        val builder = SkyDomePanoramaBuilder()
        val blueSky = 0xFF38BDF8.toInt()
        val fov = CameraFov(horizontalDeg = 52f, verticalDeg = 66f)
        builder.fuseSyntheticPatchForTest(
            argb = blueSky,
            pose = CameraPose(azimuthDeg = 270f, pitchDeg = 25f, rollDeg = 0f, hasSensor = true),
            fov = fov
        )

        val pano = builder.snapshot()
        assertTrue("Expected non-null stitched panorama", pano != null && pano.hasCapturedPixels)
        // Center of view: az = 270°, el = 25° -> x = 270, y = 89 - 25 = 64
        val centerPx = pano!!.pixels[(SkyDomePanorama.HEIGHT - 1 - 25) * SkyDomePanorama.WIDTH + 270]
        assertTrue("Expected stitched sky pixel at West 25°, got 0x${centerPx.toString(16)}", centerPx == blueSky)
        // Opposite side (East 90°) should still be transparent/unseen
        val eastPx = pano.pixels[(SkyDomePanorama.HEIGHT - 1 - 25) * SkyDomePanorama.WIDTH + 90]
        assertTrue("Expected East 25° unseen (0), got 0x${eastPx.toString(16)}", eastPx == 0)
    }

    @Test
    fun glareRescueRecoversClippedSunAndBrightBalconyWindowWithoutWhiteWallBleed() {
        val w = 64
        val h = 64
        val total = w * h
        // Top half: ADE20K misclassified blazing sun glare as wall (0) and bright windowpane (8)
        // Bottom half: sunlit white stone building wall (class 1, RGB = 220, 215, 210 — NOT sensor clipped)
        val cls = IntArray(total) { idx ->
            val y = idx / w
            when {
                y < 16 -> 0 // misclassified clipped sun core + halo
                y < 32 -> 8 // bright windowpane glare opening
                else -> 1   // real sunlit white building wall
            }
        }
        val r = IntArray(total) { idx ->
            val y = idx / w
            when {
                y < 8 -> 254  // clipped sun core
                y < 16 -> 244 // contiguous bright glare halo
                y < 32 -> 232 // bright blown-out balcony sky opening
                else -> 220   // normal sunlit white stone wall
            }
        }
        val g = IntArray(total) { idx ->
            val y = idx / w
            when {
                y < 8 -> 246
                y < 16 -> 236
                y < 32 -> 230
                else -> 215
            }
        }
        val b = IntArray(total) { idx ->
            val y = idx / w
            when {
                y < 8 -> 228
                y < 16 -> 218
                y < 32 -> 226
                else -> 210
            }
        }

        val frame = NeuralSkyMaskProcessor.fromAde20kClassMap(cls, w, h, r, g, b)
        assertTrue("Expected top half rescued as sky (~50%), got ${frame.clearSkyRatio}", frame.clearSkyRatio in 0.45f..0.55f)
        assertTrue("Bottom sunlit white wall must NOT bleed into sky", frame.mask2d!![50 * w + 32].toInt() == 0)
        assertTrue("Glare ratio should be detected (> 0.10)", frame.glareRatio > 0.10f)
    }

    @Test
    fun highGlareSingleFrameDoesNotWipeOutCleanScannedSky() {
        val w = 64
        val h = 64
        val cleanSky = NeuralSkyMaskProcessor.fromAde20kClassMap(IntArray(w * h) { 2 }, w, h)
        val glaredWall = NeuralSkyMaskProcessor.fromAde20kClassMap(IntArray(w * h) { 0 }, w, h)
            .copy(glareRatio = 0.25f)

        val pose = CameraPose(azimuthDeg = 270f, pitchDeg = 20f, rollDeg = 0f, hasSensor = true)
        val fov = CameraFov(horizontalDeg = 52f, verticalDeg = 66f)

        var profile = HorizonProfile.empty()
        // 1 clean frame establishes West sky (+2 confidence)
        profile = SkyHorizonEngine.fuseHorizonIntoProfile(profile, cleanSky, pose, fov)
        assertTrue("West 25° should be open sky after clean frame", !profile.isBlockedAt(270.0, 25.0))

        // 1 transient heavily-glared frame (-1 confidence) must NOT flip it to wall!
        profile = SkyHorizonEngine.fuseHorizonIntoProfile(profile, glaredWall, pose, fov)
        assertTrue("Single glared frame must NOT overwrite clean sky at West 25°", !profile.isBlockedAt(270.0, 25.0))
        assertTrue("Single glared frame must NOT paint inferred wall at West 75°", !profile.isBlockedAt(270.0, 75.0))
    }

    @Test
    fun highlightMeteringAnchorTargetsBrightSkyOpeningAndSkipsDarkWall() {
        val w = 64
        val h = 64
        val total = w * h
        // Balcony with dark walls (luma=60) surrounding a bright sky opening on the right-upper quadrant (x in 36..56, y in 12..32)
        val cls = IntArray(total) { 1 }
        val r = IntArray(total) { 60 }
        val g = IntArray(total) { 60 }
        val b = IntArray(total) { 60 }
        for (y in 12..32) {
            for (x in 36..56) {
                val idx = y * w + x
                cls[idx] = 2
                r[idx] = 248
                g[idx] = 246
                b[idx] = 242
            }
        }
        val frame = NeuralSkyMaskProcessor.fromAde20kClassMap(cls, w, h, r, g, b)
        assertTrue("Expected Spot-AE meter target active", frame.hasAeMeterTarget)
        assertTrue("Expected aeMeterX near right opening (~0.72), got ${frame.aeMeterX}", frame.aeMeterX in 0.62f..0.82f)
        assertTrue("Expected aeMeterY near upper opening (~0.35), got ${frame.aeMeterY}", frame.aeMeterY in 0.24f..0.46f)

        // Solid dark wall (luma=75) should produce NO Spot-AE target
        val darkFrame = NeuralSkyMaskProcessor.fromAde20kClassMap(
            IntArray(total) { 1 }, w, h,
            IntArray(total) { 75 }, IntArray(total) { 75 }, IntArray(total) { 75 }
        )
        assertTrue("Dark wall should not set a Spot-AE sky target", !darkFrame.hasAeMeterTarget)
    }

    @Test
    fun separableMedian5ErasesThinPigeonNetWhilePreservingBuildingHorizon() {
        // 32x32 test patch: top half bright sky (220), bottom half dark building (40),
        // with a 1-2px dark pigeon net grid (every 8px vertically and horizontally) across the sky!
        val w = 32
        val h = 32
        val src = ByteArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val isBuilding = y >= h / 2
                val isNetString = (x % 8 == 0) || (y % 8 == 0)
                val v = when {
                    isBuilding -> 40
                    isNetString -> 30 // dark pigeon-net string crossing bright sky
                    else -> 220       // open sky
                }
                src[y * w + x] = v.toByte()
            }
        }
        val tmp = ByteArray(w * h)
        val out = ByteArray(w * h)
        NeuralSkyMaskProcessor.separableMedian5(src, tmp, out, w, h)

        // Pigeon net string intersections inside sky (e.g. (8,8)) must be completely erased back to 220!
        val netCrossVal = out[8 * w + 8].toInt() and 0xFF
        assertTrue("Expected pigeon-net intersection erased to 220, got $netCrossVal", netCrossVal == 220)
        // Building interior (e.g. (10,24)) must remain sharp dark building (40)!
        val bldgVal = out[24 * w + 10].toInt() and 0xFF
        assertTrue("Expected building preserved at 40, got $bldgVal", bldgVal == 40)
    }

    @Test
    fun upwardZenithScanFillsUpperSkyDomeWithoutGimbalDistortion() {
        val w = 64
        val h = 64
        val ceilingOverlay = NeuralSkyMaskProcessor.fromAde20kClassMap(IntArray(w * h) { 1 }, w, h)
        val fov = CameraFov(horizontalDeg = 52f, verticalDeg = 66f)

        var profile = HorizonProfile.empty()
        // Pan at +60° upward tilt across East, South, West -> directly paints 45°..90° upper dome!
        for (az in listOf(90f, 150f, 210f, 270f)) {
            profile = SkyHorizonEngine.fuseHorizonIntoProfile(
                current = profile,
                overlay = ceilingOverlay,
                pose = CameraPose(azimuthDeg = az, pitchDeg = 60f, rollDeg = 0f, hasSensor = true),
                fov = fov
            )
        }
        // Plus straight-up +88° zenith shot (testing zero gimbal singularity!)
        profile = SkyHorizonEngine.fuseHorizonIntoProfile(
            current = profile,
            overlay = ceilingOverlay,
            pose = CameraPose(azimuthDeg = 180f, pitchDeg = 88f, rollDeg = 0f, hasSensor = true),
            fov = fov
        )

        val upperCov = profile.upperDomeCoverageFraction(12.97)
        assertTrue("Expected substantial direct upper-dome coverage (> 0.60), got $upperCov", upperCov > 0.60f)
        assertTrue("Overhead zenith at 85° South must be blocked", profile.isBlockedAt(180.0, 85.0))
        assertTrue("Overhead ceiling at 70° East must be explicitly observed", profile.isExplicitlyObserved(HorizonProfile.azimuthToBin(90.0), 14))
    }

    @Test
    fun temporalVotingNeverMutatesLockedBuildingIntoTreeOnSkyJitter() {
        val w = 64
        val h = 64
        val wallOverlay = NeuralSkyMaskProcessor.fromAde20kClassMap(IntArray(w * h) { 1 }, w, h)
        val skyOverlay = NeuralSkyMaskProcessor.fromAde20kClassMap(IntArray(w * h) { 2 }, w, h)
        val pose = CameraPose(azimuthDeg = 180f, pitchDeg = 15f, rollDeg = 0f, hasSensor = true)
        val fov = CameraFov(horizontalDeg = 52f, verticalDeg = 66f)

        var profile = HorizonProfile.empty()
        // Lock in DOME_BUILDING across 2 frames (confidence = -4)
        profile = SkyHorizonEngine.fuseHorizonIntoProfile(profile, wallOverlay, pose, fov)
        profile = SkyHorizonEngine.fuseHorizonIntoProfile(profile, wallOverlay, pose, fov)
        val ab = HorizonProfile.azimuthToBin(180.0)
        assertTrue("Wall should be DOME_BUILDING", profile.cellAt(ab, 3) == HorizonProfile.DOME_BUILDING)

        // Single pure-sky jitter frame nudges conf -4 -> -2: cell MUST stay DOME_BUILDING, NOT DOME_TREE!
        profile = SkyHorizonEngine.fuseHorizonIntoProfile(profile, skyOverlay, pose, fov)
        assertTrue(
            "Pure-sky jitter must never mutate locked DOME_BUILDING into DOME_TREE (got ${profile.cellAt(ab, 3)})",
            profile.cellAt(ab, 3) == HorizonProfile.DOME_BUILDING
        )
    }

    @Test
    fun fallbackYuvRollSignProjectsRightSideLowerWhenRolledClockwise() {
        // Horizontal line at center of screen (normY = 0.5) when phone faces North (0°), Pitch=20°, Roll=+20° clockwise:
        // Right side of screen dips downward in world elevation, so East-of-North (az ~ 15°) must have LOWER elevation
        // than West-of-North (az ~ 345°)!
        val flatHorizon = SkyOverlayFrame(
            horizonYNormalized = FloatArray(SkyHorizonEngine.COLUMNS) { 0.5f },
            clearSkyRatio = 0.5f,
            mask2d = null
        )
        val profile = SkyHorizonEngine.fuseHorizonIntoProfile(
            current = HorizonProfile.empty(),
            overlay = flatHorizon,
            pose = CameraPose(azimuthDeg = 0f, pitchDeg = 20f, rollDeg = 20f, hasSensor = true),
            fov = CameraFov(horizontalDeg = 52f, verticalDeg = 66f)
        )
        val rightEl = profile.elevationAt(15.0)
        val leftEl = profile.elevationAt(345.0)
        assertTrue(
            "Clockwise +20° roll must dip right side (15°: $rightEl°) BELOW left side (345°: $leftEl°)",
            rightEl < leftEl - 4.0
        )
    }
}
