package app.potato.camera.util

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat

/**
 * Lightweight platform GPS/Network location helper with zero Google Play Services dependency.
 * Active only when the user explicitly enables "Save location" in Settings.
 */
class LocationHelper(context: Context) {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(LocationManager::class.java)

    @Volatile private var latestLocation: Location? = null
    private var listening = false

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            latestLocation = location
        }
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun startIfPermitted() {
        if (listening || !hasPermission() || manager == null) return
        var registered = false
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            runCatching {
                if (manager.isProviderEnabled(provider)) {
                    manager.getLastKnownLocation(provider)?.let { pickFresherIfRecent(it) }
                    manager.requestLocationUpdates(provider, 15_000L, 10f, listener, Looper.getMainLooper())
                    registered = true
                }
            }
        }
        listening = registered
    }

    fun stop() {
        if (!listening || manager == null) return
        listening = false
        runCatching { manager.removeUpdates(listener) }
    }

    @SuppressLint("MissingPermission")
    fun currentLocation(): Location? {
        if (!hasPermission()) return null
        if (latestLocation == null && manager != null) {
            for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
                runCatching { manager.getLastKnownLocation(provider) }.getOrNull()?.let { pickFresherIfRecent(it) }
            }
        }
        return latestLocation?.takeIf { isFresh(it) }
    }

    private fun isFresh(candidate: Location): Boolean {
        val ageMs = System.currentTimeMillis() - candidate.time
        return ageMs in -60_000L..MAX_LAST_KNOWN_AGE_MS
    }

    private fun pickFresherIfRecent(candidate: Location) {
        if (!isFresh(candidate)) return
        val cur = latestLocation
        if (cur == null || candidate.time >= cur.time) {
            latestLocation = candidate
        }
    }

    companion object {
        private const val MAX_LAST_KNOWN_AGE_MS = 30L * 60L * 1000L
    }
}
