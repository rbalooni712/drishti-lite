package com.drishti.desktop

import com.drishti.lite.core.Band
import com.drishti.lite.core.Detector
import com.drishti.lite.core.DetectorResult
import com.drishti.lite.core.ScanSettings
import com.drishti.lite.core.Threat
import com.drishti.lite.core.Track
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Runs the Android app's own Detector over sweeps from a laptop-attached
 * HackRF, live or from a saved file. Nothing here reimplements the detection
 * logic — Detector.kt and ScanSettings.kt are compiled in unchanged, so what
 * passes on the laptop is what the phone will do.
 */
class Engine(
    val band: Band,
    binHz: Double,
    private val settings: ScanSettings,
    private val outDir: File?,
) {
    private val reader = SweepReader(band, binHz)
    internal val frames = FrameBuilder(reader)
    private val detector = Detector(band)

    // The frame currently being classified; set by whichever driver produced it.
    private var curAvg: FloatArray = FloatArray(0)
    private var curPeak: FloatArray = FloatArray(0)
    private var curFirstHz: Double = 0.0
    private var curBinHz: Double = binHz

    var framesProcessed = 0L
        private set
    var sweepsSeen = 0L
        private set
    var lastResult: DetectorResult? = null
        private set
    val spectrumSize get() = curAvg.size
    val firstBinHz get() = curFirstHz
    var binHzValue = binHz
        private set

    /** Everything the run saw, keyed by the frequency it sat on. */
    val contacts = LinkedHashMap<String, Contact>()

    private var events: BufferedWriter? = null
    private var spectra: BufferedWriter? = null
    private var startMs = 0L
    private var closed = false

    /** Per-bin maximum of the peak trace over the whole run (the band survey). */
    private var surveyMax = FloatArray(0)
    private var surveyFirstHz = 0.0
    private var surveyBinHz = 0.0

    class Contact(
        /** The best-supported class seen for this emitter, not the first. */
        var cls: String,
        val centerMHz: Double,
    ) {
        var bwMHz = 0.0
        var maxScore = 0
        var maxExcess = 0f
        var frames = 0
        var firstMs = 0L
        var lastMs = 0L
        var peakDbm = -200f
        /** True once the detector confirmed this signal, not merely saw it. */
        var confirmed = false
    }

    init {
        if (outDir != null) {
            outDir.mkdirs()
            events = File(outDir, "events.csv").bufferedWriter().also {
                it.write("t_ms,iso,band,track_id,center_mhz,bw_mhz,peak_dbm,excess_db,steadiness_db,burstiness_db,presence,class,score,confirmed,threat,hop_channels\n")
            }
            spectra = File(outDir, "spectrum.csv").bufferedWriter().also {
                it.write("t_ms,iso,band,kind,f_start_mhz,step_khz,points,values...\n")
            }
        }
    }

    /** Feeds one raw hackrf_sweep line. Returns a result when a frame completed. */
    fun accept(line: String): DetectorResult? {
        if (!reader.accept(line)) return null
        sweepsSeen++
        val t = if (reader.sweepTimeMs > 0) reader.sweepTimeMs else System.currentTimeMillis()
        if (!frames.addSweep(t)) return null
        curAvg = frames.avg; curPeak = frames.peak
        curFirstHz = frames.firstBinHz; curBinHz = binHzValue
        return process(t)
    }

    /** Driver entry for the exact-fidelity IQ path. */
    fun pushFrame(avg: FloatArray, peak: FloatArray, firstHz: Double, binHz: Double, nowMs: Long): DetectorResult {
        curAvg = avg; curPeak = peak; curFirstHz = firstHz; curBinHz = binHz; binHzValue = binHz
        return process(nowMs)
    }

    fun finish(): DetectorResult? {
        // Ctrl-C runs a shutdown hook that calls this, and the reader loop then
        // falls through and calls it again, which threw "Stream closed" after
        // the first close. Finishing twice is normal; it must be harmless.
        if (closed) return lastResult
        closed = true
        val r = if (frames.flush()) {
            curAvg = frames.avg; curPeak = frames.peak; curFirstHz = frames.firstBinHz
            process(System.currentTimeMillis())
        } else {
            null
        }
        events?.flush(); events?.close()
        spectra?.flush(); spectra?.close()
        return r
    }

    private fun process(nowMs: Long): DetectorResult {
        if (startMs == 0L) startMs = nowMs
        framesProcessed++
        val res = detector.process(curAvg, curPeak, curFirstHz, curBinHz, settings, nowMs)
        lastResult = res

        if (surveyMax.size != curAvg.size) {
            surveyMax = FloatArray(curAvg.size) { -200f }
            surveyFirstHz = curFirstHz
            surveyBinHz = curBinHz
        }
        for (i in curPeak.indices) if (curPeak[i] > surveyMax[i]) surveyMax[i] = curPeak[i]

        for (tr in res.allTracks) {
            // A hopping control link is ONE emitter. Its synthetic track sits on
            // the median hop frequency, which moves every frame, so keying by
            // frequency turned a single RC transmitter into 22 separate rows.
            // One row per emitter. Keying by class as well as frequency split a
            // single transmitter across several rows as its classification
            // firmed up: the Raceband VTX appeared once as WIFI from its first
            // few frames and again as FPV-VIDEO once persistence was proven.
            val key = if (tr.id == Detector.RC_TRACK_ID) "RC-CONTROL@hopping"
                      else "@%.0f".format(tr.centerMHz)
            val c = contacts.getOrPut(key) { Contact(tr.cls.short, tr.centerMHz).also { it.firstMs = nowMs } }
            c.frames++
            c.lastMs = nowMs
            if (tr.score > c.maxScore) { c.maxScore = tr.score; c.cls = tr.cls.short }
            if (tr.excessDb > c.maxExcess) c.maxExcess = tr.excessDb
            if (tr.peakDb > c.peakDbm) c.peakDbm = tr.peakDb
            if (tr.confirmed) c.confirmed = true
            c.bwMHz = tr.bandwidthMHz
            events?.write(eventRow(nowMs, tr, res))
        }
        if (framesProcessed % 10L == 0L) writeSpectrum(nowMs, res)
        return res
    }

    private fun eventRow(nowMs: Long, t: Track, res: DetectorResult): String = buildString {
        append(nowMs - startMs).append(',').append(iso(nowMs)).append(',').append(band.label).append(',')
        append(t.id).append(',').append(f3(t.centerMHz)).append(',').append(f2(t.bandwidthMHz)).append(',')
        append(f1(t.peakDb)).append(',').append(f1(t.excessDb)).append(',')
        append(f2(t.steadinessDb)).append(',').append(f2(t.burstiness)).append(',').append(f2(t.presence)).append(',')
        append(t.cls.short).append(',').append(t.score).append(',').append(if (t.confirmed) 1 else 0).append(',')
        append(res.threat.name).append(',').append(res.hopChannels).append('\n')
    }

    private fun writeSpectrum(nowMs: Long, res: DetectorResult) {
        val w = spectra ?: return
        fun row(kind: String, v: FloatArray, useMax: Boolean) {
            val sb = StringBuilder(POINTS * 7 + 80)
            sb.append(nowMs - startMs).append(',').append(iso(nowMs)).append(',').append(band.label)
                .append(',').append(kind).append(',').append(f3(curFirstHz / 1e6)).append(',')
                .append(f3(binHzValue * v.size / POINTS / 1e3)).append(',').append(POINTS)
            for (i in 0 until POINTS) {
                val a = i * v.size / POINTS
                val b = maxOf(a + 1, (i + 1) * v.size / POINTS)
                var acc = v[a]
                for (k in a + 1 until b) if (useMax) { if (v[k] > acc) acc = v[k] } else acc += v[k]
                if (!useMax) acc /= (b - a)
                sb.append(',').append(f1(acc))
            }
            sb.append('\n')
            w.write(sb.toString())
        }
        row("PEAK", curPeak, true)
        row("AVG", curAvg, false)
        row("FLOOR", res.floorDb, false)
    }

    val displayAvg get() = curAvg
    val displayPeak get() = curPeak

    /** Human-readable summary of what the run found. */
    fun report(): String = buildString {
        val secs = if (framesProcessed > 0) framesProcessed * 0.05 else 0.0
        appendLine("Band              : ${band.label}")
        appendLine("Sweeps / frames   : $sweepsSeen / $framesProcessed  (~%.1f s of data)".format(secs))
        if (sweepsSeen > 0 && frames.size > 0 && frames.binsCovered in 1 until frames.size) {
            appendLine(
                "WARNING           : only %d of %d bins carried data (%.0f%% of the band). Segments are being dropped."
                    .format(frames.binsCovered, frames.size, 100.0 * frames.binsCovered / frames.size),
            )
        }
        reader.widthMismatch?.let {
            appendLine("WARNING           : file bin width %.1f Hz, expected %.1f Hz".format(it, binHzValue))
        }
        appendLine()
        if (contacts.isEmpty()) {
            appendLine("No signals crossed the detection threshold.")
            return@buildString
        }
        appendLine("CONTACTS (strongest first)")
        appendLine("  %-12s %11s %9s %7s %9s %8s %7s %5s".format("CLASS", "CENTRE MHz", "WIDTH", "SCORE", "PEAK dBm", "+dB", "SEEN", "CONF"))
        contacts.values.sortedByDescending { it.maxScore }.take(25).forEach { c ->
            appendLine(
                "  %-12s %11.3f %7.2f MHz %7d %9.1f %8.1f %6.1fs %5s".format(
                    c.cls, c.centerMHz, c.bwMHz, c.maxScore, c.peakDbm, c.maxExcess,
                    c.frames * 0.05, if (c.confirmed) "yes" else "no",
                ),
            )
        }
        appendLine()

        // Only a CONFIRMED signal may set the threat level. Listing an
        // unconfirmed two-frame blip as "ALERT" was wrong, and it hid the fact
        // that nothing had actually been established.
        val confirmed = contacts.values.filter { it.confirmed }
        val best = confirmed.maxByOrNull { it.maxScore }
        if (best != null) {
            appendLine("Highest CONFIRMED threat: ${Threat.of(best.maxScore)} (score ${best.maxScore}, ${best.cls})")
        } else {
            appendLine("Highest CONFIRMED threat: none - no signal was held long enough to confirm.")
        }
        val unconfirmed = contacts.values.count { !it.confirmed }
        if (unconfirmed > 0) {
            appendLine("($unconfirmed contact(s) seen but never confirmed - too brief. Those are candidates, not detections.)")
        }

        appendLine()
        appendLine(survey())
    }

    /**
     * What the receiver actually saw, independent of any classification.
     *
     * This is the part to read when an expected transmitter is "not detected":
     * it lists the strongest points in the band over the whole run, so a VTX
     * sitting on a channel you did not expect still shows up here with its
     * real frequency. Nothing is filtered, scored or interpreted.
     */
    fun survey(): String = buildString {
        if (surveyMax.isEmpty() || surveyBinHz <= 0.0) {
            appendLine("BAND SURVEY: no spectrum captured.")
            return@buildString
        }
        val sortedCopy = surveyMax.clone(); sortedCopy.sort()
        val floor = sortedCopy[sortedCopy.size / 2]
        appendLine("BAND SURVEY - strongest points seen, whatever their class")
        appendLine("  (band noise reference %.1f dBm; anything 10 dB above it is a real emitter)".format(floor))
        appendLine("  %11s %9s %8s".format("FREQ MHz", "PEAK dBm", "+dB"))

        val work = surveyMax.clone()
        val guard = kotlin.math.max(1, (2.0e6 / surveyBinHz).toInt())   // +/-2 MHz
        var shown = 0
        while (shown < 12) {
            var bi = -1; var bv = -1e30f
            for (i in work.indices) if (work[i] > bv) { bv = work[i]; bi = i }
            if (bi < 0 || bv - floor < 6f) break
            val fMHz = (surveyFirstHz + bi * surveyBinHz) / 1e6
            appendLine("  %11.3f %9.1f %8.1f".format(fMHz, bv, bv - floor))
            for (k in kotlin.math.max(0, bi - guard)..kotlin.math.min(work.size - 1, bi + guard)) work[k] = -1e30f
            shown++
        }
        if (shown == 0) appendLine("  nothing more than 6 dB above the noise - the band was empty.")
    }

    companion object {
        const val POINTS = 512
        private val ISO = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)
        fun iso(ms: Long): String = synchronized(ISO) { ISO.format(Date(ms)) }
        fun f1(v: Float) = String.format(Locale.US, "%.1f", v)
        fun f2(v: Float) = String.format(Locale.US, "%.2f", v)
        fun f2(v: Double) = String.format(Locale.US, "%.2f", v)
        fun f3(v: Double) = String.format(Locale.US, "%.3f", v)
    }
}
