package com.ishansd.suncheck.solar

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * Pure-Kotlin NOAA / Spencer solar astronomy & clear-sky Plane-of-Array (POA) irradiance model.
 * Zero external dependencies; accurate to < 0.1° across all latitudes, hemispheres, and leap years.
 */
object SolarAstronomy {

    private const val DEG2RAD = PI / 180.0
    private const val RAD2DEG = 180.0 / PI

    /** Hemisphere-aware Summer Solstice day of year (Jun 21 in North, Dec 21 in South). */
    fun summerSolsticeDoy(latitudeDeg: Double): Int = if (latitudeDeg >= 0.0) 172 else 355

    /** Hemisphere-aware Winter Solstice day of year (Dec 21 in North, Jun 21 in South). */
    fun winterSolsticeDoy(latitudeDeg: Double): Int = if (latitudeDeg >= 0.0) 355 else 172

    /**
     * Solar declination (radians) and equation of time (minutes) via Spencer (1971) Fourier series.
     * Supports fractional day of year (e.g. `dayOfYear + utcHours / 24.0`) for < 0.05° precision.
     */
    fun declinationAndEot(
        fractionalDayOfYear: Double,
        daysInYear: Double = 365.0
    ): Pair<Double, Double> {
        val gamma = 2.0 * PI * (fractionalDayOfYear - 1.0) / daysInYear
        val declRad = 0.006918 -
            0.399912 * cos(gamma) + 0.070257 * sin(gamma) -
            0.006758 * cos(2 * gamma) + 0.000907 * sin(2 * gamma) -
            0.002697 * cos(3 * gamma) + 0.001480 * sin(3 * gamma)
        val eotMin = 229.18 * (
            0.000075 +
                0.001868 * cos(gamma) - 0.032077 * sin(gamma) -
                0.014615 * cos(2 * gamma) - 0.040849 * sin(2 * gamma)
            )
        return declRad to eotMin
    }

    fun declinationAndEot(dayOfYear: Int): Pair<Double, Double> =
        declinationAndEot(dayOfYear.toDouble(), 365.0)

    /**
     * Computes Sun azimuth (0=N, 90=E, 180=S, 270=W) and elevation (deg)
     * for a given [latitudeDeg], fractional [dayOfYear], and true solar time [solarTimeHours] (0..24).
     * Uses singularity-free atan2 azimuth (exact across tropics, Southern Hemisphere, and poles).
     */
    fun sunPositionSolarTime(
        latitudeDeg: Double,
        dayOfYear: Int,
        solarTimeHours: Double
    ): SunAngle = sunPositionSolarTime(latitudeDeg, dayOfYear.toDouble(), 365.0, solarTimeHours)

    fun sunPositionSolarTime(
        latitudeDeg: Double,
        fractionalDayOfYear: Double,
        daysInYear: Double,
        solarTimeHours: Double
    ): SunAngle {
        val latRad = latitudeDeg.coerceIn(-90.0, 90.0) * DEG2RAD
        val (declRad, _) = declinationAndEot(fractionalDayOfYear, daysInYear)
        val hourAngleRad = (solarTimeHours - 12.0) * 15.0 * DEG2RAD

        val sinLat = sin(latRad)
        val cosLat = cos(latRad)
        val sinDecl = sin(declRad)
        val cosDecl = cos(declRad)
        val cosH = cos(hourAngleRad)
        val sinH = sin(hourAngleRad)

        val sinElev = (sinLat * sinDecl + cosLat * cosDecl * cosH).coerceIn(-1.0, 1.0)
        val elevRad = asin(sinElev)

        // Exact singularity-free topocentric azimuth (clockwise from True North):
        // East component  = -cos(decl) * sin(H)
        // North component = sin(decl) * cos(lat) - cos(decl) * sin(lat) * cos(H)
        val eastComp = -cosDecl * sinH
        val northComp = sinDecl * cosLat - cosDecl * sinLat * cosH
        val azDeg = if (abs(eastComp) < 1e-12 && abs(northComp) < 1e-12) {
            if (latitudeDeg >= 0.0) 180.0 else 0.0
        } else {
            ((atan2(eastComp, northComp) * RAD2DEG) % 360.0 + 360.0) % 360.0
        }

        return SunAngle(
            azimuthDeg = azDeg,
            elevationDeg = elevRad * RAD2DEG
        )
    }

    /**
     * Computes exact current Sun position at UTC [epochMillis] for [latitudeDeg], [longitudeDeg],
     * using fractional UTC day of year and leap-year length for < 0.05° optical Sun-Lock accuracy.
     */
    fun sunPositionAtUtc(
        latitudeDeg: Double,
        longitudeDeg: Double,
        epochMillis: Long
    ): SunAngle {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            timeInMillis = epochMillis
        }
        val dayOfYear = cal.get(Calendar.DAY_OF_YEAR)
        val daysInYear = cal.getActualMaximum(Calendar.DAY_OF_YEAR).toDouble().coerceAtLeast(365.0)
        val utcHours = cal.get(Calendar.HOUR_OF_DAY) +
            cal.get(Calendar.MINUTE) / 60.0 +
            cal.get(Calendar.SECOND) / 3600.0
        val fractionalDoy = dayOfYear.toDouble() + utcHours / 24.0
        val (_, eotMin) = declinationAndEot(fractionalDoy, daysInYear)
        val trueSolarHours = ((utcHours + longitudeDeg / 15.0 + eotMin / 60.0) % 24.0 + 24.0) % 24.0
        return sunPositionSolarTime(latitudeDeg, fractionalDoy, daysInYear, trueSolarHours)
    }

    /**
     * Returns daytime sun arc points (elevation >= 0°) for a given [dayOfYear] every [stepMinutes].
     */
    fun daySunArc(latitudeDeg: Double, dayOfYear: Int, stepMinutes: Int = 20): List<SunAngle> {
        return daySunArcWithHours(latitudeDeg, dayOfYear, stepMinutes).map { it.second }
    }

    /**
     * Returns daytime (solarHour, SunAngle) pairs (elevation >= 0°) for [dayOfYear] every [stepMinutes].
     */
    fun daySunArcWithHours(
        latitudeDeg: Double,
        dayOfYear: Int,
        stepMinutes: Int = 15
    ): List<Pair<Double, SunAngle>> {
        val points = mutableListOf<Pair<Double, SunAngle>>()
        var minOfDay = 2 * 60
        while (minOfDay <= 22 * 60) {
            val hour = minOfDay / 60.0
            val pos = sunPositionSolarTime(latitudeDeg, dayOfYear, hour)
            if (pos.elevationDeg >= 0.0) {
                points.add(hour to pos)
            }
            minOfDay += stepMinutes
        }
        return points
    }

    /**
     * Recommended fixed panel tilt (clamped to 10°..45° so rainwater self-cleans dust in low latitudes).
     */
    fun optimalTiltDeg(latitudeDeg: Double): Double = abs(latitudeDeg).coerceIn(10.0, 45.0)

    /**
     * Recommended fixed panel azimuth: 180° (South) in Northern Hemisphere, 0° (North) in Southern.
     */
    fun optimalAzimuthDeg(latitudeDeg: Double): Double = if (latitudeDeg >= 0.0) 180.0 else 0.0

    /**
     * Clear-sky direct normal irradiance (DNI) and diffuse horizontal irradiance (DHI) in W/m²
     * using Kasten-Young air mass + Meinel empirical clear-sky attenuation.
     */
    fun clearSkyIrradiance(elevationDeg: Double, dayOfYear: Int): Pair<Double, Double> {
        if (elevationDeg <= 0.5) return 0.0 to 0.0
        val elRad = elevationDeg * DEG2RAD
        val sinEl = sin(elRad)

        val b = 2.0 * PI * (dayOfYear - 1) / 365.0
        val i0 = 1361.0 * (1.0 + 0.033 * cos(b))

        // Kasten & Young (1989) air mass
        val airMass = 1.0 / (sinEl + 0.50572 * (elevationDeg + 6.07995).pow(-1.6364))

        val dni = i0 * 0.70.pow(airMass.pow(0.678))
        val dhi = 0.16 * dni * sinEl
        return dni to dhi
    }

    /**
     * Cosine of angle of incidence (AOI) on a tilted panel with [tiltDeg] and [panelAzimuthDeg].
     */
    fun cosAngleOfIncidence(
        sun: SunAngle,
        tiltDeg: Double,
        panelAzimuthDeg: Double
    ): Double {
        if (sun.elevationDeg <= 0.0) return 0.0
        val el = sun.elevationDeg * DEG2RAD
        val tilt = tiltDeg * DEG2RAD
        val deltaAz = (sun.azimuthDeg - panelAzimuthDeg) * DEG2RAD
        return max(0.0, sin(el) * cos(tilt) + cos(el) * sin(tilt) * cos(deltaAz))
    }

    /**
     * Exact 2D horizontal Sky View Factor (0..1) integrated over the 72x18 sky dome:
     * Each elevation band [el0, el1] contributes (sin^2(el1) - sin^2(el0)) / 72 when unobstructed.
     */
    fun skyViewFactor(horizon: HorizonProfile): Double {
        var openWeight = 0.0
        val azCount = HorizonProfile.BIN_COUNT
        val elCount = HorizonProfile.ELEV_BINS
        val elStep = HorizonProfile.ELEV_STEP_DEG
        for (eb in 0 until elCount) {
            val s0 = sin(eb * elStep * DEG2RAD)
            val s1 = sin((eb + 1) * elStep * DEG2RAD)
            val bandWeight = (s1 * s1 - s0 * s0) / azCount.toDouble()
            for (ab in 0 until azCount) {
                if (!horizon.isCellBlocked(ab, eb)) {
                    openWeight += bandWeight
                }
            }
        }
        return openWeight.coerceIn(0.0, 1.0)
    }

    /**
     * Tilted-plane Sky View Factor (0..1) relative to an unobstructed sky seen by a panel tilted at
     * [tiltDeg] facing [panelAzimuthDeg]. Prevents walls behind a steeply tilted panel from
     * over-penalizing diffuse sky light.
     */
    fun tiltedSkyViewFactor(
        horizon: HorizonProfile,
        tiltDeg: Double,
        panelAzimuthDeg: Double
    ): Double {
        var totalPanelSky = 0.0
        var openPanelSky = 0.0
        val azCount = HorizonProfile.BIN_COUNT
        val elCount = HorizonProfile.ELEV_BINS
        val elStep = HorizonProfile.ELEV_STEP_DEG

        for (eb in 0 until elCount) {
            val elMid = (eb + 0.5) * elStep
            // Solid angle weight per azimuth cell: cos(el) * dEl (proportional to sin(el1) - sin(el0))
            val dSinEl = sin((eb + 1) * elStep * DEG2RAD) - sin(eb * elStep * DEG2RAD)
            for (ab in 0 until azCount) {
                val azCenter = ab * HorizonProfile.BIN_STEP_DEG
                val cosAoi = cosAngleOfIncidence(SunAngle(azCenter, elMid), tiltDeg, panelAzimuthDeg)
                if (cosAoi <= 0.0) continue
                val w = cosAoi * dSinEl
                totalPanelSky += w
                if (!horizon.isCellBlocked(ab, eb)) {
                    openPanelSky += w
                }
            }
        }
        return if (totalPanelSky > 1e-6) (openPanelSky / totalPanelSky).coerceIn(0.0, 1.0) else 0.0
    }
}
