package com.drishti.lite.core

import android.content.Context
import android.os.Build
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Records EVERYTHING from the moment scanning starts, for offline analysis.
 *
 * A session is a folder holding four files:
 *   meta.txt      build, device, hardware and settings for the run
 *   frames.csv    one row per processed frame (~20/s): threat, score, hops
 *   events.csv    one row per signal per frame, confirmed or not, with every
 *                 measurement the classifier used to make its decision
 *   spectrum.csv  the actual spectrum, a few times a second, downsampled -
 *                 this is what lets a signal that was NOT detected be studied
 *
 * Writing happens on its own thread behind a queue, so the scanning loop is
 * never blocked by storage. The session is capped so a long run cannot fill
 * the phone.
 */
class SessionLog private constructor(
    val dir: File,
    private val startedMs: Long,
) {
    private val queue = LinkedBlockingQueue<Pair<Int, String>>(20000)
    @Volatile private var running = true
    @Volatile var bytesWritten = 0L
        private set
    @Volatile var rowsWritten = 0L
        private set
    @Volatile var capped = false
        private set
    private var frameSeq = 0L
    private var lastSpectrumMs = 0L

    private val writer = Thread({ pump() }, "drishti-log").apply { isDaemon = true; start() }

    private fun pump() {
        val files = arrayOf(File(dir, "frames.csv"), File(dir, "events.csv"), File(dir, "spectrum.csv"))
        val outs = arrayOfNulls<BufferedWriter>(3)
        try {
            for (i in files.indices) {
                outs[i] = BufferedWriter(OutputStreamWriter(FileOutputStream(files[i], true), Charsets.UTF_8), 1 shl 16)
            }
            var lastFlush = System.currentTimeMillis()
            while (running || queue.isNotEmpty()) {
                val item = queue.poll(250, TimeUnit.MILLISECONDS) ?: run {
                    outs.forEach { it?.flush() }
                    null
                } ?: continue
                val w = outs[item.first] ?: continue
                w.write(item.second)
                w.write("\n")
                bytesWritten += item.second.length + 1
                rowsWritten++
                if (bytesWritten > MAX_BYTES) {
                    capped = true
                    running = false
                }
                val now = System.currentTimeMillis()
                if (now - lastFlush > 2000) {
                    outs.forEach { it?.flush() }
                    lastFlush = now
                }
            }
        } catch (_: Exception) {
            // Logging must never take the app down.
        } finally {
            outs.forEach { runCatching { it?.flush(); it?.close() } }
        }
    }

    private fun put(file: Int, line: String) {
        if (!running) return
        queue.offer(file to line)   // drops rather than blocks if storage stalls
    }

    /** One row per processed frame. */
    fun frame(
        nowMs: Long, band: Band, threat: Threat, score: Int, hopChannels: Int,
        trackCount: Int, refDb: Float, sweepsPerSec: Float, lna: Int, vga: Int,
    ) {
        frameSeq++
        put(
            FRAMES,
            listOf(
                frameSeq.toString(), (nowMs - startedMs).toString(), iso(nowMs), band.label,
                threat.name, score.toString(), hopChannels.toString(), trackCount.toString(),
                f1(refDb), f1(sweepsPerSec), lna.toString(), vga.toString(),
            ).joinToString(","),
        )
    }

    /** One row per signal per frame, including signals not yet confirmed. */
    fun event(nowMs: Long, band: Band, t: Track, threat: Threat, hopChannels: Int, lat: Double?, lon: Double?) {
        put(
            EVENTS,
            listOf(
                frameSeq.toString(), (nowMs - startedMs).toString(), iso(nowMs), band.label,
                t.id.toString(), f3(t.centerMHz), f2(t.bandwidthMHz), f1(t.peakDb), f1(t.excessDb),
                f2(t.steadinessDb), f2(t.burstiness), f2(t.presence), t.cls.short, t.score.toString(),
                if (t.confirmed) "1" else "0", threat.name, hopChannels.toString(),
                (nowMs - t.firstSeenMs).toString(),
                lat?.let { f6(it) } ?: "", lon?.let { f6(it) } ?: "",
            ).joinToString(","),
        )
    }

    /**
     * The spectrum itself, downsampled to [POINTS] values. Written a few times
     * a second so a missed signal can still be found in the raw data.
     */
    fun spectrum(nowMs: Long, band: Band, firstBinHz: Double, binHz: Double, peak: FloatArray, avg: FloatArray, floor: FloatArray) {
        if (nowMs - lastSpectrumMs < SPECTRUM_INTERVAL_MS) return
        lastSpectrumMs = nowMs
        row(nowMs, band, "PEAK", firstBinHz, binHz, peak, max = true)
        row(nowMs, band, "AVG", firstBinHz, binHz, avg, max = false)
        row(nowMs, band, "FLOOR", firstBinHz, binHz, floor, max = false)
    }

    private fun row(nowMs: Long, band: Band, kind: String, firstBinHz: Double, binHz: Double, v: FloatArray, max: Boolean) {
        if (v.isEmpty()) return
        val sb = StringBuilder(POINTS * 7 + 80)
        sb.append(frameSeq).append(',').append(nowMs - startedMs).append(',').append(iso(nowMs)).append(',')
            .append(band.label).append(',').append(kind).append(',')
            .append(f3(firstBinHz / 1e6)).append(',')
            .append(f3(binHz * v.size / POINTS / 1e3)).append(',').append(POINTS)
        for (i in 0 until POINTS) {
            val a = i * v.size / POINTS
            val b = maxOf(a + 1, (i + 1) * v.size / POINTS)
            var acc = v[a]
            for (k in a + 1 until b) {
                if (max) { if (v[k] > acc) acc = v[k] } else acc += v[k]
            }
            if (!max) acc /= (b - a)
            sb.append(',').append(f1(acc))
        }
        put(SPECTRUM, sb.toString())
    }

    fun note(nowMs: Long, text: String) {
        put(FRAMES, "# ${iso(nowMs)} $text")
    }

    /** Writes the scan summary beside the raw logs. */
    fun writeSummary(text: String, csv: String) {
        runCatching { File(dir, "summary.txt").writeText(text) }
        runCatching { File(dir, "summary.csv").writeText(csv) }
    }

    fun close() {
        running = false
        runCatching { writer.join(3000) }
    }

    /** Packs the whole session into one .zip for sharing. */
    fun zip(): File? = zipFolder(dir)

    companion object {
        private const val FRAMES = 0
        private const val EVENTS = 1
        private const val SPECTRUM = 2

        /** Spectrum values written per row. */
        const val POINTS = 512

        /** How often a spectrum snapshot is written. */
        const val SPECTRUM_INTERVAL_MS = 500L

        /** Hard cap on one session, so a long run cannot fill the phone. */
        const val MAX_BYTES = 400L * 1024 * 1024

        private val ISO = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)
        private fun iso(ms: Long) = synchronized(ISO) { ISO.format(Date(ms)) }
        private fun f1(v: Float) = String.format(Locale.US, "%.1f", v)
        private fun f2(v: Float) = String.format(Locale.US, "%.2f", v)
        private fun f2(v: Double) = String.format(Locale.US, "%.2f", v)
        private fun f3(v: Double) = String.format(Locale.US, "%.3f", v)
        private fun f6(v: Double) = String.format(Locale.US, "%.6f", v)

        fun sessionsDir(ctx: Context): File =
            File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "sessions").apply { mkdirs() }

        /** Starts a new session folder and writes the headers and metadata. */
        fun start(ctx: Context, versionName: String, deviceInfo: String, s: ScanSettings): SessionLog? = runCatching {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val dir = File(sessionsDir(ctx), stamp).apply { mkdirs() }
            val now = System.currentTimeMillis()

            File(dir, "meta.txt").writeText(
                buildString {
                    appendLine("DRISHTI LITE session $stamp")
                    appendLine("app build      : $versionName")
                    appendLine("started        : ${iso(now)}")
                    appendLine("phone          : ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
                    appendLine("band switch    : ${s.bandMode.label}")
                    appendLine("auto dwell     : ${s.autoDwellSeconds} s")
                    appendLine("auto gain      : ${s.autoGain}")
                    appendLine("threshold      : ${s.thresholdDb} dB")
                    appendLine("confirm after  : ${s.persistFrames} frames")
                    appendLine("ffts per block : ${s.fftsPerBlock}")
                    appendLine("bias tee       : ${s.biasTee}")
                    appendLine()
                    appendLine("--- receiver ---")
                    appendLine(deviceInfo)
                    appendLine()
                    appendLine("--- files ---")
                    appendLine("frames.csv   one row per processed frame")
                    appendLine("events.csv   one row per signal per frame, confirmed or not")
                    appendLine("spectrum.csv PEAK/AVG/FLOOR traces, $POINTS points, every ${SPECTRUM_INTERVAL_MS} ms")
                },
            )
            File(dir, "frames.csv").writeText(
                "frame,t_ms,iso,band,threat,score,hop_channels,tracks,ref_db,sweeps_per_s,lna,vga\n",
            )
            File(dir, "events.csv").writeText(
                "frame,t_ms,iso,band,track_id,center_mhz,bw_mhz,peak_dbm,excess_db," +
                    "steadiness_db,burstiness_db,presence,class,score,confirmed,threat,hop_channels,age_ms,lat,lon\n",
            )
            File(dir, "spectrum.csv").writeText(
                "frame,t_ms,iso,band,kind,f_start_mhz,step_khz,points,values...\n",
            )
            SessionLog(dir, now)
        }.getOrNull()

        /** Zips a session folder next to it and returns the archive. */
        fun zipFolder(dir: File): File? = runCatching {
            val out = File(dir.parentFile, "${dir.name}.zip")
            ZipOutputStream(FileOutputStream(out).buffered()).use { z ->
                dir.listFiles()?.sortedBy { it.name }?.forEach { f ->
                    if (!f.isFile) return@forEach
                    z.putNextEntry(ZipEntry("${dir.name}/${f.name}"))
                    f.inputStream().use { it.copyTo(z) }
                    z.closeEntry()
                }
            }
            out
        }.getOrNull()
    }
}
