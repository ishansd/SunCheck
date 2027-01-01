package com.ishansd.suncheck.location

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import android.util.Log
import com.ishansd.suncheck.solar.GeoLocation
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/**
 * Explicit GPS acquisition state — never silently fabricates a default city.
 */
sealed class LocationState {
    data object PermissionRequired : LocationState()
    data object Searching : LocationState()
    data object ProvidersDisabled : LocationState()
    data class Locked(val location: GeoLocation) : LocationState()
    data class Error(val message: String) : LocationState()
}

/**
 * Lightweight, zero-GMS GPS tracker using Android's built-in LocationManager.
 * Emits explicit [LocationState] transitions: immediately surfaces [LocationState.ProvidersDisabled]
 * if Location Services are turned off rather than hanging silently.
 */
class LocationTracker(private val context: Context) {

    @SuppressLint("MissingPermission")
    fun locationUpdates(): Flow<LocationState> = callbackFlow {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (lm == null) {
            trySend(LocationState.Error("Device LocationManager service is unavailable."))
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

        val activeProviders = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(LocationManager.FUSED_PROVIDER)
            }
            add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
        }

        // Emit best last-known fix right away if available
        val bestCached = cachedProviders.mapNotNull { provider ->
            runCatching { lm.getLastKnownLocation(provider) }.getOrNull()
        }.maxByOrNull { it.time }

        if (bestCached != null) {
            trySend(LocationState.Locked(bestCached.toGeoLocation()))
        } else {
            trySend(LocationState.Searching)
        }

        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                trySend(LocationState.Locked(location.toGeoLocation()))
            }

            override fun onProviderDisabled(provider: String) {
                val anyEnabled = activeProviders.any { p ->
                    runCatching { lm.isProviderEnabled(p) }.getOrDefault(false)
                }
                if (!anyEnabled) {
                    trySend(LocationState.ProvidersDisabled)
                }
            }
        }

        var registeredCount = 0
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
                    registeredCount++
                }
            }.onFailure { err ->
                Log.w(TAG, "Failed to subscribe to location provider '$provider'", err)
            }
        }

        if (registeredCount == 0 && bestCached == null) {
            trySend(LocationState.ProvidersDisabled)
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

    companion object {
        private const val TAG = "LocationTracker"
    }
}
