package com.drishti.lite.core.gnss

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

/**
 * Feeds the phone's own satellite readings to [GnssWatch].
 *
 * The receiver reports its satellite status about once a second. Each report
 * becomes one epoch; the fix itself (position, accuracy, speed) is read
 * separately because the satellite callback does not carry it.
 *
 * Everything here is optional. If the location permission is refused or the GPS
 * provider is off, [available] stays false and no verdict is ever drawn from a
 * receiver that was not being watched - the same rule the Remote ID side
 * follows.
 */
class GnssMonitor(
    private val context: Context,
    private val lastFix: () -> FixSnapshot?,
) {
    /** The parts of the current fix the watch needs, supplied by the caller. */
    data class FixSnapshot(
        val lat: Double?,
        val lon: Double?,
        val accuracyM: Float?,
        val speedMps: Float?,
    )

    val watch = GnssWatch()

    @Volatile
    var available: Boolean = false
        private set

    @Volatile
    var state: GnssState = GnssState()
        private set

    /** Called on the main thread whenever a disturbance is reported. */
    var onHits: ((List<GnssHit>) -> Unit)? = null

    private var manager: LocationManager? = null

    private val callback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            val n = status.satelliteCount
            val sats = ArrayList<SatObs>(n)
            for (i in 0 until n) {
                sats += SatObs(cn0DbHz = status.getCn0DbHz(i), usedInFix = status.usedInFix(i))
            }
            val fix = lastFix()
            val s = watch.accept(
                GnssEpoch(
                    atMs = System.currentTimeMillis(),
                    sats = sats,
                    accuracyM = fix?.accuracyM,
                    lat = fix?.lat,
                    lon = fix?.lon,
                    speedMps = fix?.speedMps,
                ),
            )
            state = s
            if (s.hits.isNotEmpty()) onHits?.invoke(s.hits)
        }

        override fun onStopped() {
            available = false
        }

        override fun onStarted() {
            available = true
        }
    }

    fun start() {
        if (manager != null) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        val handler = Handler(Looper.getMainLooper())
        val ok = runCatching { lm.registerGnssStatusCallback(callback, handler) }.getOrDefault(false)
        if (ok) {
            manager = lm
            available = true
        }
    }

    fun stop() {
        manager?.let { runCatching { it.unregisterGnssStatusCallback(callback) } }
        manager = null
        available = false
    }
}
