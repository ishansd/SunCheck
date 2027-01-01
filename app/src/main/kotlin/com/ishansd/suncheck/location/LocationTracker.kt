package com.ishansd.suncheck.location

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import com.ishansd.suncheck.solar.GeoLocation
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/**
 * Lightweight, zero-GMS GPS tracker using Android's built-in LocationManager.
 * Emits the best cached fix immediately, then streams live FUSED / GPS / NETWORK updates
 * so SunCheck automatically uses the user's exact coordinates anywhere in the world.
 */
class LocationTracker(private val context: Context) {

    @SuppressLint("MissingPermission")
    fun locationUpdates(): Flow<GeoLocation> = callbackFlow {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (lm == null) {
            close()
            return@callbackFlow
        }

        val cachedProviders = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(LocationManager.FUSED_PROVIDER)
            }
            add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
        }

        // Emit best last-known fix right away so the user gets an instant lock
        val bestCached = cachedProviders.mapNotNull { provider ->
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

        val activeProviders = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(LocationManager.FUSED_PROVIDER)
            }
            add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
        }

        for (provider in activeProviders) {
            runCatching {
                if (lm.isProviderEnabled(provider)) {
                    lm.requestLocationUpdates(
                        provider,
                        2_500L,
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
