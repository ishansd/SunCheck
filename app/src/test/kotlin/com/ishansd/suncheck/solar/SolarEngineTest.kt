package com.ishansd.suncheck.solar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SolarEngineTest {

    @Test
    fun equinoxNoonElevationMatchesLatitude() {
        // March 21 (DOY 80) at Bengaluru (12.97°N), solar noon (12:00): elevation ≈ 90 - 12.97 = 77.0°
        val sun = SolarAstronomy.sunPositionSolarTime(
            latitudeDeg = GeoLocation.BENGALURU.latitudeDeg,
            dayOfYear = 80,
            solarTimeHours = 12.0
        )
        assertTrue("Expected ~77° noon elevation, got ${sun.elevationDeg}", abs(sun.elevationDeg - 77.0) < 1.2)
        assertTrue("Expected South azimuth (~180°), got ${sun.azimuthDeg}", abs(sun.azimuthDeg - 180.0) < 2.0)
    }

    @Test
    fun winterSolsticeNoonElevationAtDelhi() {
        // Dec 21 (DOY 355) at New Delhi (28.61°N): elevation ≈ 90 - 28.61 - 23.44 = 37.95°
        val sun = SolarAstronomy.sunPositionSolarTime(
            latitudeDeg = GeoLocation.DELHI.latitudeDeg,
            dayOfYear = 355,
            solarTimeHours = 12.0
        )
        assertTrue("Expected ~38° winter noon elevation, got ${sun.elevationDeg}", abs(sun.elevationDeg - 38.0) < 1.0)
    }

    @Test
    fun flatClearTerraceScores100WithRealisticIndianYield() {
        val report = SolarPotentialEngine.evaluate(
            horizon = HorizonProfile.flatClear(),
            location = GeoLocation.BENGALURU,
            systemSizeKw = 1.0,
            currency = CurrencyMode.INR
        )
        assertEquals(100, report.solarScore)
        assertEquals(SolarVerdict.EXCELLENT, report.verdict)
        assertNull(report.primaryCulprit)
        // Realistic Bengaluru unshaded yield is ~1,300–1,850 kWh/kWp/yr
        assertTrue("Unexpected 1kW yield: ${report.annualKwh}", report.annualKwh in 1250.0..1900.0)
        assertEquals(12, report.monthlyStats.size)
    }

    @Test
    fun demoTerraceIdentifiesSoutheastTreeAndImprovesWhenRaised() {
        val demo = HorizonProfile.demoTerraceWithTrees()
        val baseReport = SolarPotentialEngine.evaluate(
            horizon = demo,
            location = GeoLocation.BENGALURU,
            systemSizeKw = 3.0,
            standRaiseMeters = 0.0,
            obstacleDistanceMeters = 8.0
        )
        val raisedReport = SolarPotentialEngine.evaluate(
            horizon = demo,
            location = GeoLocation.BENGALURU,
            systemSizeKw = 3.0,
            standRaiseMeters = 2.5,
            obstacleDistanceMeters = 8.0
        )

        assertNotNull("Expected a primary shadow culprit", baseReport.primaryCulprit)
        assertEquals("SE", baseReport.primaryCulprit!!.shortCode)
        assertEquals(ObstructionKind.TREE, baseReport.primaryCulprit!!.obstructionKind)
        assertTrue("Demo score should be below 100", baseReport.solarScore in 55..94)
        assertTrue(
            "Raising stand by 2.5m should improve score (${baseReport.solarScore} -> ${raisedReport.solarScore})",
            raisedReport.solarScore > baseReport.solarScore
        )
        assertTrue(
            "Raising stand should increase annual kWh",
            raisedReport.annualKwh > baseReport.annualKwh
        )
    }

    @Test
    fun pvgisExportHasAll72AzimuthBins() {
        val text = HorizonProfile.demoTerraceWithTrees().toPvgisHorizonText()
        val dataLines = text.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertEquals(HorizonProfile.BIN_COUNT, dataLines.size)
    }

    @Test
    fun westFacingBalconyWith260DegWallsAndCeilingScoresPoor() {
        // West-facing balcony: 100° open sky facing West (220°..320°), 260° solid floor-to-ceiling walls
        // Plus overhead balcony roof blocking elevation > 40° even on the West opening!
        val dome = ByteArray(HorizonProfile.BIN_COUNT * HorizonProfile.ELEV_BINS) { HorizonProfile.DOME_BUILDING }
        val mask = BooleanArray(HorizonProfile.BIN_COUNT) { true }

        for (az in 0 until HorizonProfile.BIN_COUNT) {
            val azDeg = az * HorizonProfile.BIN_STEP_DEG
            if (azDeg in 220.0..320.0) {
                // Railing 0°..10° (bins 0..1), open West sky 10°..40° (bins 2..7), balcony ceiling 40°..90° (bins 8..17)
                for (eb in 2..7) {
                    dome[az * HorizonProfile.ELEV_BINS + eb] = HorizonProfile.DOME_SKY
                }
            }
        }

        val balcony = HorizonProfile.fromDomeCells(dome, mask)
        val report = SolarPotentialEngine.evaluate(
            horizon = balcony,
            location = GeoLocation.BENGALURU,
            systemSizeKw = 3.0
        )

        assertTrue("Covered West balcony must score POOR (<= 30), got ${report.solarScore}", report.solarScore <= 30)
        assertEquals(SolarVerdict.POOR, report.verdict)
        assertTrue("Covered West balcony SVF must be low (<= 20%), got ${report.skyViewFactorPercent}%", report.skyViewFactorPercent <= 20)

        // Raising the stand by 2m cannot shine sunlight through the apartment walls or balcony roof!
        val raisedReport = SolarPotentialEngine.evaluate(
            horizon = balcony,
            location = GeoLocation.BENGALURU,
            systemSizeKw = 3.0,
            standRaiseMeters = 2.0
        )
        assertTrue(
            "Raising stand on a covered balcony must still stay POOR (<= 35), got ${raisedReport.solarScore}",
            raisedReport.solarScore <= 35
        )
    }

    @Test
    fun openTopWestBalconyWith260DegWallsStillScoresLow() {
        // West-facing balcony WITHOUT ceiling: 100° open sky facing West (220°..320°, 10°..90°),
        // 260° solid floor-to-ceiling apartment walls (0°..90°)
        val dome = ByteArray(HorizonProfile.BIN_COUNT * HorizonProfile.ELEV_BINS) { HorizonProfile.DOME_BUILDING }
        val mask = BooleanArray(HorizonProfile.BIN_COUNT) { true }

        for (az in 0 until HorizonProfile.BIN_COUNT) {
            val azDeg = az * HorizonProfile.BIN_STEP_DEG
            if (azDeg in 220.0..320.0) {
                for (eb in 2 until HorizonProfile.ELEV_BINS) {
                    dome[az * HorizonProfile.ELEV_BINS + eb] = HorizonProfile.DOME_SKY
                }
            }
        }

        val balcony = HorizonProfile.fromDomeCells(dome, mask)
        val report = SolarPotentialEngine.evaluate(
            horizon = balcony,
            location = GeoLocation.BENGALURU,
            systemSizeKw = 3.0
        )

        assertTrue("Open-top West balcony with 260° walls must score <= 48, got ${report.solarScore}", report.solarScore <= 48)
        assertEquals(SolarVerdict.POOR, report.verdict)
        assertTrue("Open-top West balcony SVF should be ~25-32%, got ${report.skyViewFactorPercent}%", report.skyViewFactorPercent in 22..34)
    }

    @Test
    fun southernHemisphereSydneyUsesDecemberSummerAndJuneWinter() {
        val sydney = GeoLocation(-33.8688, 151.2093, "Sydney, AU")
        val report = SolarPotentialEngine.evaluate(
            horizon = HorizonProfile.flatClear(),
            location = sydney,
            systemSizeKw = 1.0
        )
        assertEquals("North", report.optimalFacing)
        val summerPeak = report.summerArc.maxOf { it.elevationDeg }
        val winterPeak = report.winterArc.maxOf { it.elevationDeg }
        assertTrue("Sydney Summer (Dec) peak should be ~79.5°, got $summerPeak", abs(summerPeak - 79.5) < 1.5)
        assertTrue("Sydney Winter (Jun) peak should be ~32.7°, got $winterPeak", abs(winterPeak - 32.7) < 1.5)
        assertTrue("Summer arc peak must exceed Winter arc peak", summerPeak > winterPeak + 40.0)
    }

    @Test
    fun coveredBalconyRaisedByLowersOverheadCeilingInsteadOfImprovingScore() {
        val dome = ByteArray(HorizonProfile.BIN_COUNT * HorizonProfile.ELEV_BINS) { HorizonProfile.DOME_BUILDING }
        val mask = BooleanArray(HorizonProfile.BIN_COUNT) { true }
        for (az in 0 until HorizonProfile.BIN_COUNT) {
            val azDeg = az * HorizonProfile.BIN_STEP_DEG
            if (azDeg in 220.0..320.0) {
                for (eb in 2..7) dome[az * HorizonProfile.ELEV_BINS + eb] = HorizonProfile.DOME_SKY // 10°..40°
            }
        }
        val balcony = HorizonProfile.fromDomeCells(dome, mask)
        val base = SolarPotentialEngine.evaluate(balcony, GeoLocation.BENGALURU, standRaiseMeters = 0.0, obstacleDistanceMeters = 4.0)
        val raised = SolarPotentialEngine.evaluate(balcony, GeoLocation.BENGALURU, standRaiseMeters = 2.0, obstacleDistanceMeters = 4.0)
        assertTrue(
            "Raising panel 2m under a 40° roof at 4m must REDUCE or keep score <= base (${base.solarScore} -> ${raised.solarScore})",
            raised.solarScore <= base.solarScore
        )
        assertTrue(
            "Overhead roof edge must drop when panel rises closer to ceiling (SVF ${base.skyViewFactorPercent}% -> ${raised.skyViewFactorPercent}%)",
            raised.skyViewFactorPercent < base.skyViewFactorPercent
        )
    }

    @Test
    fun tiltedSkyViewFactorIgnoresNorthWallBehindSteepSouthPanel() {
        val dome = ByteArray(HorizonProfile.BIN_COUNT * HorizonProfile.ELEV_BINS) { HorizonProfile.DOME_SKY }
        val mask = BooleanArray(HorizonProfile.BIN_COUNT) { true }
        // 45° tall wall strictly to the North (300°..60°), completely behind a 45°-tilted South panel
        for (az in 0 until HorizonProfile.BIN_COUNT) {
            val azDeg = az * HorizonProfile.BIN_STEP_DEG
            if (azDeg <= 60.0 || azDeg >= 300.0) {
                for (eb in 0..8) dome[az * HorizonProfile.ELEV_BINS + eb] = HorizonProfile.DOME_BUILDING
            }
        }
        val profile = HorizonProfile.fromDomeCells(dome, mask)
        val horizSvf = SolarAstronomy.skyViewFactor(profile)
        val tiltedSvf = SolarAstronomy.tiltedSkyViewFactor(profile, tiltDeg = 45.0, panelAzimuthDeg = 180.0)
        assertTrue("Horizontal SVF should drop to ~0.83, got $horizSvf", horizSvf < 0.88)
        assertTrue("Tilted South panel SVF should ignore North wall behind it (>= 0.98), got $tiltedSvf", tiltedSvf >= 0.98)
    }

    @Test
    fun partiallyScannedColumnBorrowsAdjacentCeilingAndPreservesBuildingKind() {
        val dome = ByteArray(HorizonProfile.BIN_COUNT * HorizonProfile.ELEV_BINS) { HorizonProfile.DOME_UNSEEN }
        val mask = BooleanArray(HorizonProfile.BIN_COUNT) { false }
        val ab = HorizonProfile.azimuthToBin(180.0)
        // Center column scanned only low (trees 0°..35°), upper bands UNSEEN
        mask[ab] = true
        for (eb in 0..6) dome[ab * HorizonProfile.ELEV_BINS + eb] = HorizonProfile.DOME_TREE
        dome[ab * HorizonProfile.ELEV_BINS + 7] = HorizonProfile.DOME_BUILDING // explicit building overhang
        // Adjacent column saw overhead ceiling at 50°..90°
        val adj = (ab + 1) % HorizonProfile.BIN_COUNT
        mask[adj] = true
        for (eb in 10..17) dome[adj * HorizonProfile.ELEV_BINS + eb] = HorizonProfile.DOME_BUILDING

        val profile = HorizonProfile.fromDomeCells(dome, mask)
        assertTrue("Partially scanned column must borrow adjacent ceiling at 60°", profile.isBlockedAt(180.0, 60.0))
        assertEquals(
            "Explicit DOME_BUILDING cell must NOT be mislabeled TREE in a tree-dominated column",
            ObstructionKind.BUILDING,
            profile.cellObstructionKind(ab, 7)
        )
    }

    @Test
    fun wideUnscannedWallGapBorrowsNearestWallInsteadOfFakingOpenSky() {
        val dome = ByteArray(HorizonProfile.BIN_COUNT * HorizonProfile.ELEV_BINS) { HorizonProfile.DOME_UNSEEN }
        val mask = BooleanArray(HorizonProfile.BIN_COUNT) { false }
        // Scan 0°..115° and 245°..355° as solid wall; leave a wide 130° gap (120°..240°, > 90°) unscanned
        for (az in 0 until HorizonProfile.BIN_COUNT) {
            val azDeg = az * HorizonProfile.BIN_STEP_DEG
            if (azDeg <= 115.0 || azDeg >= 245.0) {
                mask[az] = true
                for (eb in 0 until HorizonProfile.ELEV_BINS) {
                    dome[az * HorizonProfile.ELEV_BINS + eb] = HorizonProfile.DOME_BUILDING
                }
            }
        }
        val profile = HorizonProfile.fromDomeCells(dome, mask)
        assertTrue(
            "Center of >90° unscanned gap surrounded by walls must NOT secretly fall back to open sky",
            profile.isBlockedAt(180.0, 35.0)
        )
        assertTrue(
            "Expected wall elevation >= 85° across gap, got ${profile.elevationAt(180.0)}",
            profile.elevationAt(180.0) >= 85.0
        )
    }
}
