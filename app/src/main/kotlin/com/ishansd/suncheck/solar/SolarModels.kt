package com.ishansd.suncheck.solar

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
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
        val MUMBAI = GeoLocation(19.0760, 72.8777, "Mumbai, IN")
        val DELHI = GeoLocation(28.6139, 77.2090, "New Delhi, IN")
        val PUNE = GeoLocation(18.5204, 73.8567, "Pune, IN")
        val CHENNAI = GeoLocation(13.0827, 80.2707, "Chennai, IN")
        val HYDERABAD = GeoLocation(17.3850, 78.4867, "Hyderabad, IN")
        val PRESETS = listOf(BENGALURU, MUMBAI, DELHI, PUNE, CHENNAI, HYDERABAD)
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
 * Semantic category of the obstruction blocking a compass bin (identified by ADE20K multiclass AI).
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
 * 360-degree terrace obstruction horizon sampled in 5-degree azimuth bins (72 bins).
 * Each bin stores the maximum elevation angle (0..90 deg) blocked by trees, walls,
 * water tanks, or neighboring structures, plus the dominant semantic [ObstructionKind].
 */
data class HorizonProfile(
    val elevationsDeg: FloatArray,
    val scannedMask: BooleanArray,
    val obstructionKinds: ByteArray = ByteArray(BIN_COUNT) { ObstructionKind.NONE.code }
) {
    init {
        require(elevationsDeg.size == BIN_COUNT) { "Expected $BIN_COUNT horizon bins" }
        require(scannedMask.size == BIN_COUNT) { "Expected $BIN_COUNT mask entries" }
        require(obstructionKinds.size == BIN_COUNT) { "Expected $BIN_COUNT kind entries" }
    }

    /** Returns the dominant semantic obstruction kind at any compass azimuth. */
    fun kindAt(azimuthDeg: Double): ObstructionKind {
        val norm = ((azimuthDeg % 360.0) + 360.0) % 360.0
        val bin = ((norm / BIN_STEP_DEG).toInt()) % BIN_COUNT
        return ObstructionKind.fromCode(obstructionKinds[bin])
    }

    /** Returns the obstruction elevation (deg) at any compass azimuth via linear interpolation. */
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
     * assuming obstructions are at a typical horizontal distance [obstacleDistanceMeters].
     */
    fun raisedBy(raiseMeters: Double, obstacleDistanceMeters: Double): HorizonProfile {
        if (raiseMeters <= 0.0 || obstacleDistanceMeters <= 0.5) return this
        val adjusted = FloatArray(BIN_COUNT) { i ->
            val e = elevationsDeg[i].toDouble().coerceIn(0.0, 89.0)
            if (e <= 0.5) {
                0f
            } else {
                val obsHeight = obstacleDistanceMeters * tan(Math.toRadians(e))
                val newHeight = max(0.0, obsHeight - raiseMeters)
                Math.toDegrees(atan2(newHeight, obstacleDistanceMeters)).toFloat()
            }
        }
        return HorizonProfile(adjusted, scannedMask.copyOf(), obstructionKinds.copyOf())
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
            obstructionKinds.contentEquals(other.obstructionKinds)
    }

    override fun hashCode(): Int {
        var result = elevationsDeg.contentHashCode()
        result = 31 * result + scannedMask.contentHashCode()
        result = 31 * result + obstructionKinds.contentHashCode()
        return result
    }

    companion object {
        const val BIN_COUNT = 72
        const val BIN_STEP_DEG = 5.0

        fun empty(): HorizonProfile = HorizonProfile(
            elevationsDeg = FloatArray(BIN_COUNT) { 0f },
            scannedMask = BooleanArray(BIN_COUNT) { false }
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
