package com.drishti.lite.core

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

/** Keeps the latest GPS fix so every logged detection can carry a position. */
class LocationTracker(private val ctx: Context) {

    @Volatile
    var last: Location? = null
        private set

    private val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private var running = false

    // Explicit object (not a lambda): on Android 8-10 the framework still calls
    // the old abstract methods, which a SAM lambda would not implement.
    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) { last = location }
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun start() {
        if (running || !hasPermission()) return
        runCatching {
            for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                if (lm.isProviderEnabled(p)) {
                    lm.getLastKnownLocation(p)?.let { if (last == null) last = it }
                    lm.requestLocationUpdates(p, 2000L, 0f, listener, Looper.getMainLooper())
                }
            }
            running = true
        }
    }

    fun stop() {
        if (!running) return
        runCatching { lm.removeUpdates(listener) }
        running = false
    }
}
