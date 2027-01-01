package com.ishansd.suncheck.solar

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * Geographic coordinates on Earth.
 */
data class GeoLocation(
    val latitudeDeg: Double,
    val longitudeDeg: Double,
    val label: String = "Current Location",
    val isLiveGps: Boolean = false
) {
    companion object {
        val BENGALURU = GeoLocation(12.9716, 77.5946, "Bengaluru, IN")
        val DELHI = GeoLocation(28.6139, 77.2090, "New Delhi, IN")
    }
}

/**
 * Sun position in local topocentric coordinates.
 * Azimuth: 0° = North, 90° = East, 180° = South, 270° = West.
 * Elevation: 0° = Horizon, 90° = Zenith, < 0° = Below horizon.
 */
data class SunAngle(
    val azimuthDeg: Double,
    val elevationDeg: Double
)

/**
 * Semantic category of the obstruction blocking a sky cell or compass bin.
 */
enum class ObstructionKind(val code: Byte, val label: String) {
    NONE(0, "Obstruction"),
    TREE(1, "Tree / Foliage"),
    BUILDING(2, "Building / Wall");

    companion object {
        fun fromCode(code: Byte): ObstructionKind = when (code.toInt()) {
            1 -> TREE
            2 -> BUILDING
            else -> NONE
        }
    }
}

/**
 * Full 2D hemispherical sky-obstruction profile sampled in 5° azimuth x 5° elevation cells
 * ([BIN_COUNT] = 72 azimuth bins x [ELEV_BINS] = 18 elevation bands covering 0°..90°).
 *
 * Unlike a 1D lower-horizon line, the 2D [domeCells] grid accurately models:
 * - Floor-to-ceiling balcony/apartment walls (never falsely capped at camera FOV top edge),
 * - Overhead balcony roofs / overhangs / overhanging tree branches, and
 * - Open rooftop terraces where sky continues cleanly up to zenith.
 */
data class HorizonProfile(
    val elevationsDeg: FloatArray,
    val scannedMask: BooleanArray,
    val obstructionKinds: ByteArray = ByteArray(BIN_COUNT) { ObstructionKind.NONE.code },
    val domeCells: ByteArray = buildDomeFromLowerHorizon(elevationsDeg, scannedMask, obstructionKinds),
    val domeConfidence: ByteArray = ByteArray(BIN_COUNT * ELEV_BINS)
) {
    init {
        require(elevationsDeg.size == BIN_COUNT) { "Expected $BIN_COUNT horizon bins" }
        require(scannedMask.size == BIN_COUNT) { "Expected $BIN_COUNT mask entries" }
        require(obstructionKinds.size == BIN_COUNT) { "Expected $BIN_COUNT kind entries" }
        require(domeCells.size == BIN_COUNT * ELEV_BINS) { "Expected ${BIN_COUNT * ELEV_BINS} dome cells" }
        require(domeConfidence.size == BIN_COUNT * ELEV_BINS) { "Expected ${BIN_COUNT * ELEV_BINS} confidence entries" }
    }

    /** Raw 2D dome cell state at [azBin] (0..71) and [elBin] (0..17). */
    fun cellAt(azBin: Int, elBin: Int): Byte {
        val ab = ((azBin % BIN_COUNT) + BIN_COUNT) % BIN_COUNT
        val eb = elBin.coerceIn(0, ELEV_BINS - 1)
        return domeCells[ab * ELEV_BINS + eb]
    }

    /**
     * Resolves whether cell ([azBin], [elBin]) is obstructed.
     * For any unseen cell (even in a partially scanned column whose upper bands weren't scanned),
     * borrows from the nearest azimuth neighbor across the full 360° ring that observed band [elBin].
     * Checks both equidistant left/right neighbors conservatively (prefers blocked on tie).
     */
    fun resolvedCellAt(azBin: Int, elBin: Int): Byte {
        val ab = ((azBin % BIN_COUNT) + BIN_COUNT) % BIN_COUNT
        val eb = elBin.coerceIn(0, ELEV_BINS - 1)
        val raw = domeCells[ab * ELEV_BINS + eb]
        if (raw != DOME_UNSEEN) return raw

        for (d in 1..(BIN_COUNT / 2)) { // search nearest observed neighbor across the full 360° circle
            val left = (ab - d + BIN_COUNT) % BIN_COUNT
            val right = (ab + d) % BIN_COUNT
            val lc = domeCells[left * ELEV_BINS + eb]
            val rc = domeCells[right * ELEV_BINS + eb]
            val leftSeen = lc != DOME_UNSEEN
            val rightSeen = rc != DOME_UNSEEN
            if (leftSeen && rightSeen) {
                val leftBlocked = (lc == DOME_TREE || lc == DOME_BUILDING || lc == DOME_INFERRED_BLOCKED)
                val rightBlocked = (rc == DOME_TREE || rc == DOME_BUILDING || rc == DOME_INFERRED_BLOCKED)
                return if (leftBlocked && !rightBlocked) lc else if (rightBlocked && !leftBlocked) rc else lc
            } else if (leftSeen) {
                return lc
            } else if (rightSeen) {
                return rc
            }
        }
        return DOME_UNSEEN
    }

    fun isCellBlocked(azBin: Int, elBin: Int): Boolean {
        return when (resolvedCellAt(azBin, elBin)) {
            DOME_TREE, DOME_BUILDING, DOME_INFERRED_BLOCKED -> true
            DOME_SKY, DOME_INFERRED_SKY -> false
            else -> {
                // Unseen fallback: compare band midpoint against legacy 1D horizon
                val midEl = (elBin + 0.5) * ELEV_STEP_DEG
                midEl < elevationsDeg[((azBin % BIN_COUNT) + BIN_COUNT) % BIN_COUNT]
            }
        }
    }

    fun cellObstructionKind(azBin: Int, elBin: Int): ObstructionKind {
        return when (resolvedCellAt(azBin, elBin)) {
            DOME_TREE -> ObstructionKind.TREE
            DOME_BUILDING -> ObstructionKind.BUILDING
            DOME_INFERRED_BLOCKED -> {
                // Preserve tree classification only for inferred continuation above a tree column
                val dom = ObstructionKind.fromCode(obstructionKinds[((azBin % BIN_COUNT) + BIN_COUNT) % BIN_COUNT])
                if (dom == ObstructionKind.TREE) ObstructionKind.TREE else ObstructionKind.BUILDING
            }
            else -> ObstructionKind.NONE
        }
    }

    /**
     * Exact 2D hemispherical obstruction query for a Sun position ([azimuthDeg], [elevationDeg]).
     * Uses the 2D sky dome when the cell (or its neighbor) was scanned, accurately blocking
     * both tall walls and overhead balcony ceilings / tree overhangs.
     */
    fun isBlockedAt(azimuthDeg: Double, elevationDeg: Double): Boolean {
        if (elevationDeg <= 0.0) return true
        if (elevationDeg >= 90.0) {
            val ab = azimuthToBin(azimuthDeg)
            return isCellBlocked(ab, ELEV_BINS - 1)
        }
        val ab = azimuthToBin(azimuthDeg)
        val eb = (elevationDeg / ELEV_STEP_DEG).toInt().coerceIn(0, ELEV_BINS - 1)
        val cell = resolvedCellAt(ab, eb)
        return when (cell) {
            DOME_TREE, DOME_BUILDING, DOME_INFERRED_BLOCKED -> true
            DOME_SKY, DOME_INFERRED_SKY -> false
            else -> elevationDeg < elevationAt(azimuthDeg)
        }
    }

    /** Returns the dominant semantic obstruction kind at any compass azimuth. */
    fun kindAt(azimuthDeg: Double): ObstructionKind {
        val bin = azimuthToBin(azimuthDeg)
        return ObstructionKind.fromCode(obstructionKinds[bin])
    }

    /** Returns the lower obstruction elevation (deg) at any compass azimuth via linear interpolation. */
    fun elevationAt(azimuthDeg: Double): Double {
        val norm = ((azimuthDeg % 360.0) + 360.0) % 360.0
        val exactBin = norm / BIN_STEP_DEG
        val b0 = exactBin.toInt() % BIN_COUNT
        val b1 = (b0 + 1) % BIN_COUNT
        val frac = exactBin - exactBin.toInt()
        val e0 = elevationsDeg[b0].toDouble()
        val e1 = elevationsDeg[b1].toDouble()
        return e0 + frac * (e1 - e0)
    }

    /** Fraction of all 72 azimuth bins scanned (0..1). */
    val totalCoverageFraction: Float
        get() = scannedMask.count { it }.toFloat() / BIN_COUNT.toFloat()

    /** Returns true if cell ([azBin], [elBin]) was directly observed by the camera (not merely inferred). */
    fun isExplicitlyObserved(azBin: Int, elBin: Int): Boolean {
        val c = cellAt(azBin, elBin)
        return c == DOME_SKY || c == DOME_TREE || c == DOME_BUILDING
    }

    /**
     * Fraction of the upper sky hemisphere (45°..90° elevation) along the primary solar arc
     * that has been directly photographed by tilting the phone upward (0..1).
     */
    fun upperDomeCoverageFraction(latitudeDeg: Double): Float {
        var total = 0
        var direct = 0
        for (az in 0 until BIN_COUNT) {
            val azDeg = az * BIN_STEP_DEG
            val inArc = if (latitudeDeg >= 0.0) {
                azDeg in 60.0..300.0
            } else {
                azDeg <= 120.0 || azDeg >= 240.0
            }
            if (!inArc) continue
            val base = az * ELEV_BINS
            for (eb in 9 until ELEV_BINS) { // 45°..90°
                total++
                val c = domeCells[base + eb]
                if (c == DOME_SKY || c == DOME_TREE || c == DOME_BUILDING) {
                    direct++
                }
            }
        }
        return if (total == 0) 1f else direct.toFloat() / total.toFloat()
    }

    /**
     * Fraction of the primary solar arc scanned:
     * Northern hemisphere: East (60°) -> South (180°) -> West (300°).
     * Southern hemisphere: West (240°) -> North (0°) -> East (120°).
     */
    fun solarArcCoverageFraction(latitudeDeg: Double): Float {
        var total = 0
        var covered = 0
        for (i in 0 until BIN_COUNT) {
            val az = i * BIN_STEP_DEG
            val inArc = if (latitudeDeg >= 0.0) {
                az in 60.0..300.0
            } else {
                az <= 120.0 || az >= 240.0
            }
            if (inArc) {
                total++
                if (scannedMask[i]) covered++
            }
        }
        return if (total == 0) 1f else covered.toFloat() / total.toFloat()
    }

    /**
     * Geometrically simulates raising solar panels by [raiseMeters] above the scan height,
     * assuming obstructions are at horizontal distance [obstacleDistanceMeters].
     * - Ground-rising lower obstructions (trees, parapets, neighboring roofs) drop in elevation.
     * - Overhead ceilings / balcony roofs (blocked bands ABOVE an open sky band) ALSO drop in
     *   elevation as the panel moves closer to the ceiling (blocking more sky, or 100% if raised
     *   into/above the ceiling!).
     * - Solid floor-to-ceiling 90° walls remain 100% blocked.
     */
    fun raisedBy(raiseMeters: Double, obstacleDistanceMeters: Double): HorizonProfile {
        if (raiseMeters <= 0.0 || obstacleDistanceMeters <= 0.5) return this
        val newDome = domeCells.copyOf()
        val newElevs = FloatArray(BIN_COUNT)

        for (az in 0 until BIN_COUNT) {
            val base = az * ELEV_BINS
            // Find the lowest open-sky band in this azimuth column
            var firstSkyEl = -1
            for (el in 0 until ELEV_BINS) {
                val c = domeCells[base + el]
                if (c == DOME_SKY || c == DOME_INFERRED_SKY) {
                    firstSkyEl = el
                    break
                }
            }

            if (firstSkyEl == -1) {
                // Entire column is solid wall/roof (0°..90°) or unseen
                newElevs[az] = elevationsDeg[az]
                continue
            }

            // 1. Shrink lower ground-rising obstruction below firstSkyEl
            val oldLowerElDeg = elevationsDeg[az].toDouble().coerceIn(0.0, 89.0)
            val newLowerElDeg = if (oldLowerElDeg <= 0.5) {
                0.0
            } else {
                val obsHeight = obstacleDistanceMeters * tan(Math.toRadians(oldLowerElDeg))
                val newHeight = max(0.0, obsHeight - raiseMeters)
                Math.toDegrees(atan2(newHeight, obstacleDistanceMeters))
            }

            // 2. Check if there is an overhead ceiling / balcony roof above firstSkyEl
            var ceilingStartEl = -1
            var ceilingCell: Byte = DOME_BUILDING
            for (el in (firstSkyEl + 1) until ELEV_BINS) {
                val c = domeCells[base + el]
                if (c == DOME_BUILDING || c == DOME_TREE || c == DOME_INFERRED_BLOCKED) {
                    ceilingStartEl = el
                    ceilingCell = if (c == DOME_TREE) DOME_TREE else DOME_BUILDING
                    break
                }
            }

            if (ceilingStartEl == -1) {
                // Open sky above: clear lower obstruction cells now above newLowerElDeg
                newElevs[az] = newLowerElDeg.toFloat()
                for (el in 0 until firstSkyEl) {
                    val bandMid = (el + 0.5) * ELEV_STEP_DEG
                    if (bandMid >= newLowerElDeg) {
                        newDome[base + el] = DOME_SKY
                    }
                }
            } else {
                // Covered balcony / overhang: raising the panel moves it CLOSER to the overhead roof!
                // Assume balcony overhang lip is at min(obstacleDistanceMeters, 3.0m) or obstacleDistanceMeters
                val oldCeilElDeg = (ceilingStartEl * ELEV_STEP_DEG).coerceIn(1.0, 89.0)
                val ceilHeight = obstacleDistanceMeters * tan(Math.toRadians(oldCeilElDeg))
                val newCeilHeight = ceilHeight - raiseMeters
                val newCeilElDeg = Math.toDegrees(atan2(newCeilHeight, obstacleDistanceMeters))

                if (newCeilElDeg <= newLowerElDeg) {
                    // Raised into or past the overhead ceiling: entire column blocked!
                    for (el in 0 until ELEV_BINS) {
                        newDome[base + el] = ceilingCell
                    }
                    newElevs[az] = 90f
                } else {
                    newElevs[az] = newLowerElDeg.toFloat()
                    for (el in 0 until ELEV_BINS) {
                        val bandMid = (el + 0.5) * ELEV_STEP_DEG
                        when {
                            bandMid >= newCeilElDeg -> newDome[base + el] = ceilingCell
                            bandMid >= newLowerElDeg && el < firstSkyEl -> newDome[base + el] = DOME_SKY
                        }
                    }
                }
            }
        }

        return HorizonProfile(newElevs, scannedMask.copyOf(), obstructionKinds.copyOf(), newDome, domeConfidence.copyOf())
    }

    /**
     * Formats the horizon into a PVGIS-compatible text block (azimuth deg, elevation deg).
     */
    fun toPvgisHorizonText(): String {
        val sb = StringBuilder()
        sb.appendLine("# SunCheck Horizon Profile (PVGIS compatible)")
        sb.appendLine("# Azimuth_deg(0=N,90=E,180=S,270=W), Elevation_deg")
        for (i in 0 until BIN_COUNT) {
            val az = i * BIN_STEP_DEG
            val el = elevationsDeg[i].coerceIn(0f, 90f)
            sb.appendLine("${az.roundToInt()}, ${"%.1f".format(el)}")
        }
        return sb.toString()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HorizonProfile) return false
        return elevationsDeg.contentEquals(other.elevationsDeg) &&
            scannedMask.contentEquals(other.scannedMask) &&
            obstructionKinds.contentEquals(other.obstructionKinds) &&
            domeCells.contentEquals(other.domeCells) &&
            domeConfidence.contentEquals(other.domeConfidence)
    }

    override fun hashCode(): Int {
        var result = elevationsDeg.contentHashCode()
        result = 31 * result + scannedMask.contentHashCode()
        result = 31 * result + obstructionKinds.contentHashCode()
        result = 31 * result + domeCells.contentHashCode()
        result = 31 * result + domeConfidence.contentHashCode()
        return result
    }

    companion object {
        const val BIN_COUNT = 72
        const val BIN_STEP_DEG = 5.0
        const val ELEV_BINS = 18
        const val ELEV_STEP_DEG = 5.0

        const val DOME_UNSEEN: Byte = 0
        const val DOME_SKY: Byte = 1
        const val DOME_TREE: Byte = 2
        const val DOME_BUILDING: Byte = 3
        const val DOME_INFERRED_SKY: Byte = 4
        const val DOME_INFERRED_BLOCKED: Byte = 5

        /** Nearest-center 5° azimuth bin: bin `b` is centered at `5*b` degrees (0°, 5°, ..., 355°). */
        fun azimuthToBin(azimuthDeg: Double): Int {
            val norm = ((azimuthDeg % 360.0) + 360.0) % 360.0
            return (((norm + BIN_STEP_DEG * 0.5) / BIN_STEP_DEG).toInt()) % BIN_COUNT
        }

        fun buildDomeFromLowerHorizon(
            elevationsDeg: FloatArray,
            scannedMask: BooleanArray,
            obstructionKinds: ByteArray
        ): ByteArray {
            val dome = ByteArray(BIN_COUNT * ELEV_BINS) { DOME_UNSEEN }
            for (az in 0 until BIN_COUNT) {
                if (!scannedMask[az]) continue
                val elDeg = elevationsDeg[az].toDouble().coerceIn(0.0, 90.0)
                val obsCell = when (ObstructionKind.fromCode(obstructionKinds[az])) {
                    ObstructionKind.TREE -> DOME_TREE
                    else -> DOME_BUILDING
                }
                val base = az * ELEV_BINS
                for (eb in 0 until ELEV_BINS) {
                    val bandMid = (eb + 0.5) * ELEV_STEP_DEG
                    dome[base + eb] = if (bandMid < elDeg) obsCell else DOME_SKY
                }
            }
            return dome
        }

        /**
         * Derives summary 1D [elevationsDeg] (effective lower horizon, or 90° if fully blocked)
         * and dominant [obstructionKinds] from a 2D [domeCells] grid.
         */
        fun fromDomeCells(
            domeCells: ByteArray,
            scannedMask: BooleanArray,
            domeConfidence: ByteArray = ByteArray(BIN_COUNT * ELEV_BINS)
        ): HorizonProfile {
            val elevs = FloatArray(BIN_COUNT)
            val kinds = ByteArray(BIN_COUNT) { ObstructionKind.NONE.code }

            for (az in 0 until BIN_COUNT) {
                if (!scannedMask[az]) continue
                val base = az * ELEV_BINS
                var treeCount = 0
                var bldgCount = 0
                var firstSkyEl = -1
                var blockedCount = 0

                for (eb in 0 until ELEV_BINS) {
                    when (domeCells[base + eb]) {
                        DOME_SKY, DOME_INFERRED_SKY -> {
                            if (firstSkyEl == -1) firstSkyEl = eb
                        }
                        DOME_TREE -> {
                            treeCount++
                            blockedCount++
                        }
                        DOME_BUILDING, DOME_INFERRED_BLOCKED -> {
                            bldgCount++
                            blockedCount++
                        }
                    }
                }

                elevs[az] = when {
                    firstSkyEl == -1 && blockedCount > 0 -> 90f // Solid floor-to-ceiling wall!
                    firstSkyEl >= 0 -> (firstSkyEl * ELEV_STEP_DEG).toFloat()
                    else -> 0f
                }

                kinds[az] = when {
                    treeCount == 0 && bldgCount == 0 -> ObstructionKind.NONE.code
                    treeCount >= bldgCount -> ObstructionKind.TREE.code
                    else -> ObstructionKind.BUILDING.code
                }
            }

            // Fill unscanned summary 1D bins by interpolating between nearest left/right scanned columns
            // so elevationAt() and PVGIS export stay consistent with 2D resolvedCellAt() across gaps
            // (scannedMask remains untouched so coverage metrics stay exact).
            val hasAnyScanned = scannedMask.any { it }
            if (hasAnyScanned) {
                for (az in 0 until BIN_COUNT) {
                    if (scannedMask[az]) continue
                    var dL = 1
                    while (dL < BIN_COUNT && !scannedMask[(az - dL + BIN_COUNT) % BIN_COUNT]) dL++
                    var dR = 1
                    while (dR < BIN_COUNT && !scannedMask[(az + dR) % BIN_COUNT]) dR++
                    val leftBin = (az - dL + BIN_COUNT) % BIN_COUNT
                    val rightBin = (az + dR) % BIN_COUNT
                    elevs[az] = (elevs[leftBin] * dR + elevs[rightBin] * dL) / (dL + dR).toFloat()
                    kinds[az] = if (dL <= dR) kinds[leftBin] else kinds[rightBin]
                }
            }

            return HorizonProfile(elevs, scannedMask, kinds, domeCells, domeConfidence)
        }

        fun empty(): HorizonProfile = HorizonProfile(
            elevationsDeg = FloatArray(BIN_COUNT) { 0f },
            scannedMask = BooleanArray(BIN_COUNT) { false },
            obstructionKinds = ByteArray(BIN_COUNT) { ObstructionKind.NONE.code },
            domeCells = ByteArray(BIN_COUNT * ELEV_BINS) { DOME_UNSEEN }
        )

        fun flatClear(): HorizonProfile = HorizonProfile(
            elevationsDeg = FloatArray(BIN_COUNT) { 0f },
            scannedMask = BooleanArray(BIN_COUNT) { true }
        )

        /**
         * Realistic Indian residential terrace demo:
         * - Tall mango/neem tree in the Southeast (105°..155°, peaking at ~44°)
         * - Water tank / staircase mumti to the North-Northwest (310°..35°, peaking at ~38°)
         * - Neighboring parapet & building to the West (245°..285°, peaking at ~26°)
         */
        fun demoTerraceWithTrees(): HorizonProfile {
            val kinds = ByteArray(BIN_COUNT) { ObstructionKind.BUILDING.code }
            val els = FloatArray(BIN_COUNT) { i ->
                val az = i * BIN_STEP_DEG
                var h = 7f // low terrace parapet all around
                // Southeast tall tree canopy
                val seDist = abs(az - 130.0)
                if (seDist < 32.0) {
                    val canopy = 39.0 * exp(-(seDist * seDist) / (2.0 * 14.0 * 14.0))
                    val treeH = (7.0 + canopy).toFloat()
                    if (treeH > h) {
                        h = treeH
                        kinds[i] = ObstructionKind.TREE.code
                    }
                }
                // West neighboring building + small tree
                val wDist = abs(az - 265.0)
                if (wDist < 28.0) {
                    val bldg = 21.0 * exp(-(wDist * wDist) / (2.0 * 13.0 * 13.0))
                    h = max(h, (7.0 + bldg).toFloat())
                }
                // North-Northwest staircase cabin / Sintex tank
                val nDist = min(abs(az - 340.0), abs(az + 20.0))
                if (nDist < 35.0) {
                    val cabin = 30.0 * exp(-(nDist * nDist) / (2.0 * 16.0 * 16.0))
                    h = max(h, (8.0 + cabin).toFloat())
                }
                h.coerceIn(0f, 85f)
            }
            return HorizonProfile(els, BooleanArray(BIN_COUNT) { true }, kinds)
        }
    }
}

enum class CurrencyMode(val symbol: String, val defaultTariffPerKwh: Double, val label: String) {
    INR("₹", 8.0, "INR (₹)"),
    USD("$", 0.16, "USD ($)")
}

enum class SolarVerdict(val title: String, val subtitle: String) {
    EXCELLENT(
        "Excellent Spot for Solar",
        "Very little shade year-round. Ideal for rooftop panels."
    ),
    GOOD(
        "Good Spot — Minor Shade",
        "Strong sun most of the day, with light tree or wall shadows."
    ),
    MODERATE(
        "Okay — Noticeable Shade",
        "Trees or walls block a real chunk of sun. Raising panels or trimming can help."
    ),
    POOR(
        "Too Shaded — Try Another Spot",
        "Heavy obstructions block direct sunlight. Walk 3–5 meters away and scan again."
    )
}

data class MonthlySolarStats(
    val monthIndex: Int, // 0 = Jan .. 11 = Dec
    val monthShort: String,
    val sunAccessPercent: Int,
    val estimatedKwh: Double
)

data class ShadowCulprit(
    val directionLabel: String,   // e.g. "Southeast"
    val shortCode: String,        // e.g. "SE"
    val obstructionKind: ObstructionKind = ObstructionKind.NONE,
    val percentAnnualLoss: Int,   // e.g. 11
    val peakElevationDeg: Int,
    val worstMonthsLabel: String, // e.g. "Nov–Jan"
    val timeWindowLabel: String   // e.g. "7:30–10:00 AM"
)

data class SolarReport(
    val solarScore: Int,               // 0..100 irradiance-weighted unshaded %
    val verdict: SolarVerdict,
    val annualKwh: Double,
    val unshadedAnnualKwh: Double,
    val annualSavings: Double,
    val currency: CurrencyMode,
    val systemSizeKw: Double,
    val optimalTiltDeg: Int,
    val optimalFacing: String,         // "South" or "North"
    val skyViewFactorPercent: Int,
    val primaryCulprit: ShadowCulprit?,
    val monthlyStats: List<MonthlySolarStats>,
    val winterSunPercent: Int,
    val summerSunPercent: Int,
    val effectiveHorizon: HorizonProfile,
    val summerArc: List<SunAngle>,
    val equinoxArc: List<SunAngle>,
    val winterArc: List<SunAngle>
)
