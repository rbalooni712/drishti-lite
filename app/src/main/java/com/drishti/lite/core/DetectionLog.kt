package com.drishti.lite.core

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LogEntry(
    val timeMs: Long,
    val band: String,
    val centerMHz: Double,
    val bandwidthMHz: Double,
    val peakDb: Float,
    val excessDb: Float,
    val cls: String,
    val score: Int,
    val lat: Double?,
    val lon: Double?,
    val accuracyM: Float?,
    val lnaGain: Int,
    val vgaGain: Int,
    /** Level wobble in dB: low means a steady carrier, high means bursty traffic. */
    val steadinessDb: Float = 0f,
    /** Peak minus average excess in dB: negative means continuous. */
    val burstinessDb: Float = 0f,
    /** Fraction of frames the signal was present. */
    val presence: Float = 0f,
) {
    fun toCsv(): String {
        val t = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date(timeMs))
        return listOf(
            t, band, "%.3f".format(Locale.US, centerMHz), "%.2f".format(Locale.US, bandwidthMHz),
            "%.1f".format(Locale.US, peakDb), "%.1f".format(Locale.US, excessDb), cls, score.toString(),
            lat?.let { "%.6f".format(Locale.US, it) } ?: "", lon?.let { "%.6f".format(Locale.US, it) } ?: "",
            accuracyM?.let { "%.0f".format(Locale.US, it) } ?: "", lnaGain.toString(), vgaGain.toString(),
            "%.2f".format(Locale.US, steadinessDb), "%.2f".format(Locale.US, burstinessDb),
            "%.2f".format(Locale.US, presence),
        ).joinToString(",")
    }

    companion object {
        const val HEADER =
            "time,band,center_mhz,bandwidth_mhz,peak_db,excess_db,class,threat_score," +
                "lat,lon,acc_m,lna_gain,vga_gain,steadiness_db,burstiness_db,presence"

        fun fromCsv(line: String): LogEntry? = runCatching {
            val p = line.split(',')
            if (p.size < 13) return null
            val t = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).parse(p[0])?.time ?: return null
            LogEntry(
                t, p[1], p[2].toDouble(), p[3].toDouble(), p[4].toFloat(), p[5].toFloat(), p[6], p[7].toInt(),
                p[8].toDoubleOrNull(), p[9].toDoubleOrNull(), p[10].toFloatOrNull(), p[11].toInt(), p[12].toInt(),
                p.getOrNull(13)?.toFloatOrNull() ?: 0f,
                p.getOrNull(14)?.toFloatOrNull() ?: 0f,
                p.getOrNull(15)?.toFloatOrNull() ?: 0f,
            )
        }.getOrNull()
    }
}

/** Append-only CSV of confirmed detections + the most recent entries in memory for the UI. */
class DetectionLog(private val ctx: Context) {
    private val dir = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "logs").apply { mkdirs() }
    val file = File(dir, "detections.csv")
    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries

    init {
        if (file.exists()) {
            val recent = runCatching { file.readLines().drop(1).takeLast(MAX_IN_MEMORY) }.getOrDefault(emptyList())
            _entries.value = recent.mapNotNull { LogEntry.fromCsv(it) }.reversed()
        }
    }

    @Synchronized
    fun add(e: LogEntry) {
        runCatching {
            if (!file.exists() || file.length() == 0L) file.writeText(LogEntry.HEADER + "\n")
            file.appendText(e.toCsv() + "\n")
        }
        _entries.value = (listOf(e) + _entries.value).take(MAX_IN_MEMORY)
    }

    @Synchronized
    fun clear() {
        runCatching { file.delete() }
        _entries.value = emptyList()
    }

    fun shareIntent(): Intent? {
        if (!file.exists()) return null
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file)
        return Intent(Intent.ACTION_SEND)
            .setType("text/csv")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, "DRISHTI LITE detections")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    companion object {
        private const val MAX_IN_MEMORY = 300
    }
}
