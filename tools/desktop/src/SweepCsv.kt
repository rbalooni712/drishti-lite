package com.drishti.desktop

import com.drishti.lite.core.Band
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Reads `hackrf_sweep` output and rebuilds the same per-frame spectra the
 * Android app produces, so the identical Detector can be run on a laptop.
 *
 * hackrf_sweep prints one line per 5 MHz segment:
 *
 *   2026-12-10, 09:25:00.123456, 2400000000, 2405000000, 39062.50, 512, -72.1, -71.8, ...
 *   date        time             hz_low      hz_high     bin_width  n     values
 *
 * Two lines come from each 16 KB block, covering [f, f+5 MHz) and
 * [f+10, f+15 MHz) — exactly the segments the app's own sweep processor keeps.
 * A sweep is complete when hz_low wraps back to the bottom of the range.
 *
 * The app computes several FFTs per block and keeps both the mean and the
 * peak; hackrf_sweep gives one FFT per block. The peak statistic is therefore
 * rebuilt here as the maximum across the sweeps that fall inside one frame.
 * The detector tracks a separate noise floor for each statistic, so it adapts
 * to however many samples sit behind them — which is what makes this a valid
 * test of the real decision logic.
 */
class SweepReader(val band: Band, val binHz: Double) {

    val firstBinHz: Double = band.sweepMinMHz * 1e6
    val bins: Int = ((band.sweepMaxMHz - band.sweepMinMHz) * 1e6 / binHz).roundToInt()

    private val current = FloatArray(bins) { EMPTY }
    private var minLowHz = Long.MAX_VALUE
    private var linesSinceSweep = 0

    /** Set when a line completes a sweep; the caller then reads [sweep]. */
    var sweepReady = false
        private set
    val sweep = FloatArray(bins)
    var sweepTimeMs = 0L
        private set

    /** Feeds one CSV line. Returns true when a full sweep became available. */
    fun accept(line: String): Boolean {
        sweepReady = false
        if (line.isBlank() || line.startsWith("#")) return false
        val p = line.split(',')
        if (p.size < 7) return false

        val lowHz = p[2].trim().toLongOrNull() ?: return false
        val width = p[4].trim().toDoubleOrNull() ?: return false
        val timeMs = parseTime(p[0].trim(), p[1].trim())

        // Segments do NOT arrive in frequency order: each block prints its low
        // segment [f, f+5) and then its high one [f+10, f+15), and the blocks
        // themselves interleave, so hz_low goes 5720, 5730, 5725, 5735, ...
        // A sweep has therefore completed when the LOWEST segment of the range
        // comes round again, not when the value simply decreases.
        if (lowHz < minLowHz) minLowHz = lowHz
        if (lowHz == minLowHz && linesSinceSweep > 1) {
            current.copyInto(sweep)
            sweepTimeMs = timeMs
            sweepReady = true
            current.fill(EMPTY)
            linesSinceSweep = 0
        }
        linesSinceSweep++

        val base = ((lowHz - firstBinHz) / binHz).roundToInt()
        for (i in 6 until p.size) {
            val v = p[i].trim().toFloatOrNull() ?: continue
            val idx = base + (i - 6)
            if (idx in 0 until bins) current[idx] = v
        }
        // tolerate a bin width that differs slightly from the one requested
        if (kotlin.math.abs(width - binHz) > binHz * 0.25) widthMismatch = width
        return sweepReady
    }

    /** Non-null when the file's bin width does not match what was expected. */
    var widthMismatch: Double? = null
        private set

    companion object {
        const val EMPTY = -200f
        private val FMT = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSSSSS", Locale.US)

        fun parseTime(date: String, time: String): Long =
            runCatching { FMT.parse("$date $time")!!.time }.getOrDefault(0L)

        /** Reads the bin width from the first usable data line of a file. */
        fun detectBinWidth(lines: Sequence<String>): Double? {
            for (l in lines) {
                val p = l.split(',')
                if (p.size >= 7) p[4].trim().toDoubleOrNull()?.let { return it }
            }
            return null
        }
    }
}

/**
 * Groups sweeps into display frames and produces the average and peak-hold
 * spectra the detector expects, cropped to the band's display range.
 */
class FrameBuilder(private val reader: SweepReader, private val frameMs: Long = 50) {

    private val lo: Int
    private val hi: Int
    val size: Int
    val firstBinHz: Double

    private val sum: DoubleArray
    private val peakAcc: FloatArray
    /** How many sweeps actually carried data for each bin, not for the frame. */
    private val samples: IntArray
    private var count = 0
    private var frameStartMs = 0L

    init {
        val b = reader.band
        lo = max(0, ((b.displayMinHz - reader.firstBinHz) / reader.binHz).roundToInt())
        hi = minOf(reader.bins - 1, ((b.displayMaxHz - reader.firstBinHz) / reader.binHz).roundToInt())
        size = hi - lo + 1
        firstBinHz = reader.firstBinHz + lo * reader.binHz
        sum = DoubleArray(size)
        peakAcc = FloatArray(size) { SweepReader.EMPTY }
        samples = IntArray(size)
    }

    val avg = FloatArray(size)
    val peak = FloatArray(size)

    /** Adds the reader's completed sweep. Returns true when a frame is ready. */
    fun addSweep(nowMs: Long): Boolean {
        if (count == 0) frameStartMs = nowMs
        for (i in 0 until size) {
            val v = reader.sweep[lo + i]
            if (v <= SweepReader.EMPTY) continue
            sum[i] += v.toDouble()
            samples[i]++
            if (v > peakAcc[i]) peakAcc[i] = v
        }
        count++
        // hackrf_sweep computes ONE FFT per block, where the phone computes
        // eight, so a frame built from two or three sweeps rests on three
        // samples per bin where the phone has thirty. That is what made the
        // bench invent signals the phone would not. Hold the frame open until
        // enough sweeps have arrived, even if it runs past its nominal length.
        if (count < MIN_SWEEPS_PER_FRAME) return false
        if (nowMs - frameStartMs < frameMs && count < MAX_SWEEPS_PER_FRAME) return false
        finish()
        return true
    }

    /** Forces the partial frame out, for the end of a file. */
    fun flush(): Boolean {
        if (count == 0) return false
        finish()
        return true
    }

    var sweepsInFrame = 0
        private set

    /**
     * Averages each bin over the sweeps that actually carried it, and gives a
     * bin that carried nothing the level of the rest of the band.
     *
     * Both halves matter. Dividing a bin's sum by the frame's sweep count
     * instead of the bin's own sample count turns a bin seen in 3 of 6 sweeps
     * from -70 dBm into -35 dBm - a phantom signal 35 dB strong. And a bin
     * seen in NO sweep left its sum at zero, which in dB is 0 dBm: the
     * loudest possible reading, from no data at all. Together they filled the
     * band with contacts that were nothing but gaps in coverage, and a dropped
     * USB segment is enough to cause one.
     */
    private fun finish() {
        var covered = 0
        for (i in 0 until size) {
            if (samples[i] > 0) {
                avg[i] = (sum[i] / samples[i]).toFloat()
                peak[i] = if (peakAcc[i] <= SweepReader.EMPTY) avg[i] else peakAcc[i]
                covered++
            }
        }
        if (covered < size) {
            // Fill the holes with the band's own median, so missing data reads
            // as "nothing here" rather than as a signal, and does not drag the
            // median that the detector's floor cap is built on.
            val seen = FloatArray(covered)
            var k = 0
            for (i in 0 until size) if (samples[i] > 0) seen[k++] = avg[i]
            val fill = if (covered == 0) SweepReader.EMPTY else { seen.sort(); seen[covered / 2] }
            for (i in 0 until size) if (samples[i] == 0) { avg[i] = fill; peak[i] = fill }
        }
        sweepsInFrame = count
        binsCovered = covered
        sum.fill(0.0)
        peakAcc.fill(SweepReader.EMPTY)
        samples.fill(0)
        count = 0
    }

    /** Bins that carried real data in the last frame, out of [size]. */
    var binsCovered = 0
        private set

    companion object {
        private const val MAX_SWEEPS_PER_FRAME = 64

        /** Fewest sweeps a frame may be built from, for sane statistics. */
        private const val MIN_SWEEPS_PER_FRAME = 4
    }
}
