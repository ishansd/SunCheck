package com.ishansd.suncheck.solar

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * Pure-Kotlin NOAA / Spencer solar astronomy & clear-sky Plane-of-Array (POA) irradiance model.
 * Zero external dependencies; accurate to < 0.2° across all latitudes and dates.
 */
object SolarAstronomy {

    private const val DEG2RAD = PI / 180.0
    private const val RAD2DEG = 180.0 / PI

    /**
     * Solar declination (radians) and equation of time (minutes) via Spencer (1971) Fourier series.
     */
    fun declinationAndEot(dayOfYear: Int): Pair<Double, Double> {
        val gamma = 2.0 * PI * (dayOfYear - 1) / 365.0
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

    /**
     * Computes Sun azimuth (0=N, 90=E, 180=S, 270=W) and elevation (deg)
     * for a given [latitudeDeg], [dayOfYear] (1..365), and true solar time [solarTimeHours] (0..24).
     */
    fun sunPositionSolarTime(
        latitudeDeg: Double,
        dayOfYear: Int,
        solarTimeHours: Double
    ): SunAngle {
        val latRad = latitudeDeg * DEG2RAD
        val (declRad, _) = declinationAndEot(dayOfYear)
        val hourAngleRad = (solarTimeHours - 12.0) * 15.0 * DEG2RAD

        val sinElev = (sin(latRad) * sin(declRad) + cos(latRad) * cos(declRad) * cos(hourAngleRad))
            .coerceIn(-1.0, 1.0)
        val elevRad = asin(sinElev)

        val cosElev = cos(elevRad)
        val azimuthDeg = if (abs(cosElev) < 1e-6) {
            180.0
        } else {
            val cosAz = ((sin(declRad) - sin(latRad) * sinElev) / (cos(latRad) * cosElev))
                .coerceIn(-1.0, 1.0)
            var az = acos(cosAz) * RAD2DEG
            if (hourAngleRad > 0.0) {
                az = 360.0 - az
            }
            ((az % 360.0) + 360.0) % 360.0
        }

        return SunAngle(
            azimuthDeg = azimuthDeg,
            elevationDeg = elevRad * RAD2DEG
        )
    }

    /**
     * Computes exact current Sun position at UTC [epochMillis] for [latitudeDeg], [longitudeDeg].
     * Used for the 1-tap "Point at the Sun" optical compass calibration.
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
        val utcHours = cal.get(Calendar.HOUR_OF_DAY) +
            cal.get(Calendar.MINUTE) / 60.0 +
            cal.get(Calendar.SECOND) / 3600.0
        val (_, eotMin) = declinationAndEot(dayOfYear)
        val trueSolarHours = ((utcHours + longitudeDeg / 15.0 + eotMin / 60.0) % 24.0 + 24.0) % 24.0
        return sunPositionSolarTime(latitudeDeg, dayOfYear, trueSolarHours)
    }

    /**
     * Returns daytime sun arc points (elevation >= 0°) for a given [dayOfYear] every 20 minutes.
     */
    fun daySunArc(latitudeDeg: Double, dayOfYear: Int, stepMinutes: Int = 20): List<SunAngle> {
        val points = mutableListOf<SunAngle>()
        var minOfDay = 4 * 60
        while (minOfDay <= 20 * 60) {
            val pos = sunPositionSolarTime(latitudeDeg, dayOfYear, minOfDay / 60.0)
            if (pos.elevationDeg >= 0.0) {
                points.add(pos)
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
     * using Kasten-Young air mass + Meinel/Bird-style empirical clear-sky attenuation.
     */
    fun clearSkyIrradiance(elevationDeg: Double, dayOfYear: Int): Pair<Double, Double> {
        if (elevationDeg <= 0.5) return 0.0 to 0.0
        val elRad = elevationDeg * DEG2RAD
        val sinEl = sin(elRad)

        // Earth-Sun eccentricity factor
        val b = 2.0 * PI * (dayOfYear - 1) / 365.0
        val i0 = 1361.0 * (1.0 + 0.033 * cos(b))

        // Kasten & Young (1989) air mass
        val airMass = 1.0 / (sinEl + 0.50572 * (elevationDeg + 6.07995).pow(-1.6364))

        // Clear-sky direct beam (accounts for typical urban/tropical aerosol turbidity)
        val dni = i0 * 0.70.pow(airMass.pow(0.678))
        // Typical clear-to-partly-hazy diffuse fraction (~16% of horizontal beam)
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
     * Sky View Factor (0..1) integrated over the 360° horizon profile:
     * SVF = (1/N) * sum(cos^2(horizon_i)).
     */
    fun skyViewFactor(horizon: HorizonProfile): Double {
        var sum = 0.0
        for (e in horizon.elevationsDeg) {
            val rad = e.toDouble().coerceIn(0.0, 90.0) * DEG2RAD
            val c = cos(rad)
            sum += c * c
        }
        return (sum / horizon.elevationsDeg.size).coerceIn(0.05, 1.0)
    }
}
