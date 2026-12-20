package com.drishti.lite.core

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ServiceCompat

/**
 * Foreground service: keeps the process (and CPU) alive while scanning with
 * the screen off. The actual work happens in [ScanController].
 */
class ScanService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        ScanController.init(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_ACK || intent?.action == ACTION_SILENCE) {
            // From the alert notification: act, and do not touch the
            // foreground state - the scan (if any) already owns it.
            if (intent.action == ACTION_ACK) ScanController.acknowledge() else ScanController.silence()
            if (!ScanController.isScanning()) stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_STOP) {
            ScanController.stop()
            stopSelf()
            return START_NOT_STICKY
        }
        val n = ScanController.alertsHelper().ongoingNotification("Watching for drones…", stopPendingIntent(this))
        try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
            ServiceCompat.startForeground(this, Alerts.ID_ONGOING, n, type)
        } catch (e: Exception) {
            Log.e("Drishti", "startForeground failed", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "drishti:scan").apply {
                setReferenceCounted(false)
                acquire(12 * 60 * 60 * 1000L) // safety timeout 12 h
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_STOP = "com.drishti.lite.STOP"
        const val ACTION_ACK = "com.drishti.lite.ACK"
        const val ACTION_SILENCE = "com.drishti.lite.SILENCE"

        fun actionPendingIntent(ctx: Context, action: String, code: Int): PendingIntent = PendingIntent.getService(
            ctx, code,
            Intent(ctx, ScanService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        fun stopPendingIntent(ctx: Context): PendingIntent = PendingIntent.getService(
            ctx, 1,
            Intent(ctx, ScanService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
