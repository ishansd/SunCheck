package com.ishansd.suncheck.location

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import com.ishansd.suncheck.solar.GeoLocation
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/**
 * Lightweight, zero-GMS GPS tracker using Android's built-in LocationManager.
 * Emits the best cached fix immediately, then streams finer GPS/network updates.
 */
class LocationTracker(private val context: Context) {

    @SuppressLint("MissingPermission")
    fun locationUpdates(): Flow<GeoLocation> = callbackFlow {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (lm == null) {
            close()
            return@callbackFlow
        }

        // Emit best last-known fix right away so the user never waits on a cold GPS lock
        val bestCached = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        ).mapNotNull { provider ->
            runCatching { lm.getLastKnownLocation(provider) }.getOrNull()
        }.maxByOrNull { it.time }

        bestCached?.let { loc ->
            trySend(loc.toGeoLocation())
        }

        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                trySend(location.toGeoLocation())
            }
        }

        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        for (provider in providers) {
            runCatching {
                if (lm.isProviderEnabled(provider)) {
                    lm.requestLocationUpdates(
                        provider,
                        3_000L,
                        5f,
                        listener,
                        Looper.getMainLooper()
                    )
                }
            }
        }

        awaitClose {
            runCatching { lm.removeUpdates(listener) }
        }
    }

    private fun Location.toGeoLocation(): GeoLocation {
        val latStr = "%.3f°%s".format(kotlin.math.abs(latitude), if (latitude >= 0) "N" else "S")
        val lonStr = "%.3f°%s".format(kotlin.math.abs(longitude), if (longitude >= 0) "E" else "W")
        return GeoLocation(
            latitudeDeg = latitude,
            longitudeDeg = longitude,
            label = "GPS ($latStr, $lonStr)",
            isLiveGps = true
        )
    }
}
