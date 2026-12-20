package com.drishti.desktop

import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin

/**
 * Kotlin port of the app's native sweep_processor.cpp, for a FIXED centre
 * frequency instead of a sweep.
 *
 * This is the exact-fidelity test path. `hackrf_sweep` computes one FFT per
 * 16 KB block; the app computes several and keeps BOTH their mean and their
 * peak. For a frequency-modulated video carrier the difference matters a lot,
 * because the peak over many closely-spaced FFTs is what reveals the carrier
 * sweeping across its deviation range as one wide signal rather than a train
 * of narrow spikes.
 *
 * Fed raw IQ from `hackrf_transfer`, this produces the same avg/peak arrays
 * the phone's engine produces, so the Detector sees exactly what it would see
 * on the phone.
 */
class IqProcessor(
    val sampleRateHz: Double = 20_000_000.0,
    val fftSize: Int = 512,
    val fftsPerBlock: Int = 8,
) {
    val binHz = sampleRateHz / fftSize
    val bins = fftSize

    private val window = FloatArray(fftSize) {
        (0.5 * (1.0 - cos(2.0 * Math.PI * it / (fftSize - 1)))).toFloat()
    }
    private val re = FloatArray(fftSize)
    private val im = FloatArray(fftSize)
    private val cosT = FloatArray(fftSize / 2)
    private val sinT = FloatArray(fftSize / 2)
    private val rev = IntArray(fftSize)

    private val accAvg = DoubleArray(fftSize)
    private val accPeak = FloatArray(fftSize)
    private var blocks = 0

    /** avg/peak in dB, in frequency order (lowest frequency first). */
    val avg = FloatArray(fftSize)
    val peak = FloatArray(fftSize)

    init {
        var log2n = 0
        while ((1 shl log2n) < fftSize) log2n++
        for (i in 0 until fftSize) {
            var r = 0
            for (b in 0 until log2n) r = r or (((i shr b) and 1) shl (log2n - 1 - b))
            rev[i] = r
        }
        for (i in 0 until fftSize / 2) {
            val a = -2.0 * Math.PI * i / fftSize
            cosT[i] = cos(a).toFloat()
            sinT[i] = sin(a).toFloat()
        }
    }

    private fun fft() {
        for (i in 0 until fftSize) {
            val j = rev[i]
            if (j > i) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= fftSize) {
            val half = len shr 1
            val step = fftSize / len
            var start = 0
            while (start < fftSize) {
                for (k in 0 until half) {
                    val wr = cosT[k * step]
                    val wi = sinT[k * step]
                    val a = start + k
                    val b = a + half
                    val xr = re[b] * wr - im[b] * wi
                    val xi = re[b] * wi + im[b] * wr
                    re[b] = re[a] - xr
                    im[b] = im[a] - xi
                    re[a] += xr
                    im[a] += xi
                }
                start += len
            }
            len = len shl 1
        }
    }

    /** Feeds one 16384-byte block of signed 8-bit IQ, exactly as the app does. */
    fun addBlock(buf: ByteArray, off: Int) {
        val n = fftSize
        val scale = 1.0f / (128.0f * n)
        for (c in 0 until fftsPerBlock) {
            val start = off + BLOCK_BYTES - (c + 1) * n * 2
            if (start < off) break
            for (i in 0 until n) {
                re[i] = buf[start + 2 * i].toFloat() * window[i] * scale
                im[i] = buf[start + 2 * i + 1].toFloat() * window[i] * scale
            }
            fft()
            for (i in 0 until n) {
                val p = re[i] * re[i] + im[i] * im[i]
                accAvg[i] += p.toDouble()
                if (p > accPeak[i]) accPeak[i] = p
            }
        }
        blocks++
    }

    val blocksInFrame get() = blocks

    /**
     * Completes a frame. Output is fftshifted so index 0 is the lowest
     * frequency of the window, matching how the Detector reads a spectrum.
     */
    fun finishFrame(): Boolean {
        if (blocks == 0) return false
        val n = fftSize
        val half = n / 2
        val inv = 1.0 / (blocks * fftsPerBlock)
        for (i in 0 until n) {
            val src = if (i < half) i + half else i - half   // fftshift
            avg[i] = (10.0 * log10(accAvg[src] * inv + 1e-20)).toFloat()
            peak[i] = (10.0 * log10(accPeak[src].toDouble() + 1e-20)).toFloat()
        }
        suppressDc()
        accAvg.fill(0.0)
        accPeak.fill(0f)
        blocks = 0
        return true
    }

    /**
     * Blanks the bins at the exact centre of the window.
     *
     * The HackRF is a zero-IF receiver: its own local-oscillator leakage and
     * ADC offset land on DC, which after the fftshift above is precisely the
     * tuned frequency. On a 20 MHz window at 5800 MHz that produced a
     * permanent 0.12 MHz "signal" at 5800.000 sitting 34 dB above the noise -
     * an artefact of the radio, reported as a contact, and present in every
     * single frame of a 170-second run.
     *
     * The sweep path never sees this: it takes its two 5 MHz segments from
     * bins well away from DC, which is exactly why the phone is unaffected.
     * Here the bins are replaced by a straight line across the gap, the way a
     * spectrum analyser notches its own residual carrier.
     */
    private fun suppressDc() {
        val c = fftSize / 2
        val lo = c - DC_GUARD - 1
        val hi = c + DC_GUARD + 1
        if (lo < 0 || hi >= fftSize) return
        val span = (hi - lo).toFloat()
        for (k in lo + 1 until hi) {
            val f = (k - lo) / span
            avg[k] = avg[lo] + (avg[hi] - avg[lo]) * f
            peak[k] = peak[lo] + (peak[hi] - peak[lo]) * f
        }
    }

    /** Lowest frequency of the window, for a given centre. */
    fun firstBinHz(centreHz: Double): Double = centreHz - sampleRateHz / 2.0

    companion object {
        const val BLOCK_BYTES = 16384

        /** Bins each side of the window centre replaced by interpolation. */
        const val DC_GUARD = 3
    }
}
