package com.drishti.lite.core

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.drishti.lite.MainActivity
import com.drishti.lite.R

/** Vibration, sound and notifications. */
class Alerts(private val ctx: Context) {

    private var tone: ToneGenerator? = null
    private var lastAlertMs = 0L
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var sirenRunning = false
    private var sirenHigh = true
    private var sirenTone: ToneGenerator? = null
    private val sirenStep = object : Runnable {
        override fun run() {
            if (!sirenRunning) return
            // Hi-lo two-tone, 450 ms each: unmistakable and not a phone ring.
            runCatching {
                sirenTone?.startTone(if (sirenHigh) ToneGenerator.TONE_CDMA_HIGH_L else ToneGenerator.TONE_CDMA_LOW_L, SIREN_STEP_MS)
            }
            sirenHigh = !sirenHigh
            main.postDelayed(this, SIREN_STEP_MS.toLong())
        }
    }

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CH_SCAN, "Scanning", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while DRISHTI LITE is scanning"
                },
            )
            nm.createNotificationChannel(
                NotificationChannel(CH_ALERT, "Drone alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Possible drone detected"
                    enableVibration(true)
                },
            )
        }
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        ctx, 0,
        Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun ongoingNotification(text: String, stopIntent: PendingIntent?): Notification =
        NotificationCompat.Builder(ctx, CH_SCAN)
            .setSmallIcon(R.drawable.ic_stat_drishti)
            .setContentTitle("DRISHTI LITE scanning")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .apply { if (stopIntent != null) addAction(0, "Stop", stopIntent) }
            .build()

    @SuppressLint("MissingPermission")
    fun updateOngoing(text: String, stopIntent: PendingIntent?) {
        if (!canNotify()) return
        NotificationManagerCompat.from(ctx).notify(ID_ONGOING, ongoingNotification(text, stopIntent))
    }

    /** Fires sound/vibration/notification, throttled to one every [MIN_INTERVAL_MS]. */
    @SuppressLint("MissingPermission")
    fun fire(threat: Threat, text: String, s: ScanSettings) {
        val now = System.currentTimeMillis()
        if (now - lastAlertMs < MIN_INTERVAL_MS) return
        lastAlertMs = now

        if (s.alertVibrate && !sirenRunning) vibrate(threat)
        if (s.alertSound && !sirenRunning) runCatching {
            val tg = tone ?: ToneGenerator(AudioManager.STREAM_ALARM, 90).also { tone = it }
            tg.startTone(
                if (threat == Threat.ALERT) ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK else ToneGenerator.TONE_PROP_BEEP2,
                if (threat == Threat.ALERT) 1500 else 400,
            )
        }
        if (canNotify()) {
            val n = NotificationCompat.Builder(ctx, CH_ALERT)
                .setSmallIcon(R.drawable.ic_stat_drishti)
                .setContentTitle("DRISHTI: ${threat.label}")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setAutoCancel(true)
                .setContentIntent(openAppIntent())
                .addAction(0, "ACKNOWLEDGE", ScanService.actionPendingIntent(ctx, ScanService.ACTION_ACK, 2))
                .addAction(0, "SILENCE 5 MIN", ScanService.actionPendingIntent(ctx, ScanService.ACTION_SILENCE, 3))
                .build()
            NotificationManagerCompat.from(ctx).notify(ID_ALERT, n)
        }
    }

    /**
     * Start or stop the continuous siren. Sound needs [ScanSettings.alertSound],
     * the repeating vibration [ScanSettings.alertVibrate]. Safe to call every
     * tick; it only acts on a change.
     */
    @Synchronized
    fun siren(on: Boolean, s: ScanSettings) {
        if (on == sirenRunning) return
        sirenRunning = on
        main.removeCallbacks(sirenStep)
        if (on) {
            if (s.alertSound) {
                sirenTone = runCatching { ToneGenerator(AudioManager.STREAM_ALARM, 100) }.getOrNull()
                sirenHigh = true
                main.post(sirenStep)
            }
            if (s.alertVibrate) vibrator()?.let { v ->
                runCatching { v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 700, 300), 0)) }
            }
        } else {
            runCatching { sirenTone?.stopTone() }
            sirenTone?.release()
            sirenTone = null
            runCatching { vibrator()?.cancel() }
        }
    }

    val isSirenOn: Boolean get() = sirenRunning

    /** Remove the alert notification (everything acknowledged or gone). */
    fun clearAlertNotification() {
        runCatching { NotificationManagerCompat.from(ctx).cancel(ID_ALERT) }
    }

    /** Sample alert so the user can confirm sound and vibration actually work. */
    fun test(s: ScanSettings) {
        lastAlertMs = 0L
        fire(Threat.ALERT, "Test alert — this is what a drone detection looks like.", s)
    }

    private fun vibrate(threat: Threat) {
        val pattern = if (threat == Threat.ALERT) longArrayOf(0, 500, 150, 500, 150, 500) else longArrayOf(0, 250, 120, 250)
        runCatching { vibrator()?.vibrate(VibrationEffect.createWaveform(pattern, -1)) }
    }

    private fun vibrator(): Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        ctx.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    private fun canNotify(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun release() {
        siren(false, ScanSettings())
        tone?.release()
        tone = null
    }

    companion object {
        const val CH_SCAN = "scan"
        const val CH_ALERT = "alerts"
        const val ID_ONGOING = 1
        const val ID_ALERT = 2
        private const val MIN_INTERVAL_MS = 8000L
        private const val SIREN_STEP_MS = 450
    }
}
