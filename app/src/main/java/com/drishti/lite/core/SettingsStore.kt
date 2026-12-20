package com.drishti.lite.core

import android.content.Context

object SettingsStore {
    private const val PREFS = "drishti_settings"

    fun load(ctx: Context): ScanSettings {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val d = ScanSettings()
        return ScanSettings(
            bandMode = runCatching { BandMode.valueOf(p.getString("bandmode", d.bandMode.name)!!) }.getOrDefault(d.bandMode),
            autoDwellSeconds = p.getInt("dwell", d.autoDwellSeconds),
            autoGain = p.getBoolean("autogain", d.autoGain),
            lnaGain = p.getInt("lna", d.lnaGain),
            vgaGain = p.getInt("vga", d.vgaGain),
            biasTee = false, // never auto-enable bias-tee on launch
            thresholdDb = p.getFloat("thr", d.thresholdDb),
            persistFrames = p.getInt("persist", d.persistFrames),
            simpleMode = p.getBoolean("simple", d.simpleMode),
            remoteIdEnabled = p.getBoolean("ridon", d.remoteIdEnabled),
            fftsPerBlock = p.getInt("ffts", d.fftsPerBlock),
            bandAssignment = p.getBoolean("bandasg", d.bandAssignment),
            band24Serial = p.getString("band24sn", d.band24Serial) ?: d.band24Serial,
            alertSound = p.getBoolean("sound", d.alertSound),
            alertVibrate = p.getBoolean("vibrate", d.alertVibrate),
            alertSiren = p.getBoolean("siren", d.alertSiren),
            digitalFpv = p.getBoolean("digitalFpv", d.digitalFpv),
            scan12Ghz = p.getBoolean("scan12", d.scan12Ghz),
            scanSubGhz = p.getBoolean("scanSub", d.scanSubGhz),
            recordSeconds = p.getInt("recsec", d.recordSeconds),
            ignored = decodeIgnored(p.getString("ignored", "") ?: ""),
        )
    }

    fun save(ctx: Context, s: ScanSettings) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("bandmode", s.bandMode.name)
            .putInt("dwell", s.autoDwellSeconds)
            .putBoolean("autogain", s.autoGain)
            .putInt("lna", s.lnaGain)
            .putInt("vga", s.vgaGain)
            .putFloat("thr", s.thresholdDb)
            .putInt("persist", s.persistFrames)
            .putBoolean("simple", s.simpleMode)
            .putBoolean("ridon", s.remoteIdEnabled)
            .putInt("ffts", s.fftsPerBlock)
            .putBoolean("bandasg", s.bandAssignment)
            .putString("band24sn", s.band24Serial)
            .putBoolean("sound", s.alertSound)
            .putBoolean("vibrate", s.alertVibrate)
            .putBoolean("siren", s.alertSiren)
            .putBoolean("digitalFpv", s.digitalFpv)
            .putBoolean("scan12", s.scan12Ghz)
            .putBoolean("scanSub", s.scanSubGhz)
            .putInt("recsec", s.recordSeconds)
            .putString("ignored", s.ignored.joinToString(";") { "${it.minMHz}:${it.maxMHz}" })
            .apply()
    }

    private fun decodeIgnored(s: String): List<IgnoreRange> =
        s.split(';').mapNotNull { part ->
            val bits = part.split(':')
            if (bits.size != 2) return@mapNotNull null
            val a = bits[0].toDoubleOrNull() ?: return@mapNotNull null
            val b = bits[1].toDoubleOrNull() ?: return@mapNotNull null
            IgnoreRange(minOf(a, b), maxOf(a, b))
        }
}
