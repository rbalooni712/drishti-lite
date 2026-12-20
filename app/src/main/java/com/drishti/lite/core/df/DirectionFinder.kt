package com.drishti.lite.core.df

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Bearing from one slow turn, by body shielding.
 *
 * With an omni antenna held against the chest, the operator's body blocks
 * signals arriving from behind (roughly 6-15 dB at 2.4/5.8 GHz). Turning a
 * full circle while the HackRF measures the target's power traces a pattern
 * that is strongest facing the transmitter and weakest with it directly
 * behind. Both ends are used: the peak, and the null turned through 180°,
 * which is usually the sharper of the two.
 *
 * This is a field technique, not a precision instrument: expect ±20-40°.
 * Reflections near buildings can move the peak. A directional antenna
 * (patch, Yagi) does much better and works with exactly the same method.
 */
class DirectionFinder(private val binDeg: Int = 10) {
    val bins = 360 / binDeg
    private val sum = DoubleArray(bins)
    private val count = IntArray(bins)

    enum class Quality { GOOD, WEAK }

    data class Estimate(
        val bearingDeg: Double,
        /** ± this many degrees. */
        val halfWidthDeg: Double,
        /** Strongest minus weakest direction, dB: how much the body shielded. */
        val contrastDb: Double,
        val quality: Quality,
        /** Where the null pointed (behind you when facing the target). */
        val nullDeg: Double,
    )

    fun reset() { sum.fill(0.0); count.fill(0) }

    fun add(headingDeg: Double, powerDb: Double) {
        if (!headingDeg.isFinite() || !powerDb.isFinite()) return
        val b = (((headingDeg % 360 + 360) % 360) / binDeg).toInt().coerceIn(0, bins - 1)
        sum[b] += powerDb
        count[b]++
    }

    /** Fraction of the circle with at least [MIN_PER_BIN] samples. */
    fun coverage(): Double = count.count { it >= MIN_PER_BIN }.toDouble() / bins

    /** Mean power per direction bin; NaN where not yet measured. */
    fun profile(): DoubleArray = DoubleArray(bins) { if (count[it] >= MIN_PER_BIN) sum[it] / count[it] else Double.NaN }

    /** The bearing, or null while the turn is incomplete or nothing stood out. */
    fun estimate(): Estimate? {
        if (coverage() < MIN_COVERAGE) return null
        val raw = profile()
        // Fill gaps from the nearest measured neighbours, then smooth over
        // three bins (30°) to take out the sample-to-sample jitter.
        val filled = DoubleArray(bins) { i ->
            if (!raw[i].isNaN()) raw[i] else {
                var l = 1; while (raw[(i - l + bins) % bins].isNaN()) l++
                var r = 1; while (raw[(i + r) % bins].isNaN()) r++
                val a = raw[(i - l + bins) % bins]; val c = raw[(i + r) % bins]
                a + (c - a) * l / (l + r).toDouble()
            }
        }
        val sm = DoubleArray(bins) { i -> (filled[(i - 1 + bins) % bins] + 2 * filled[i] + filled[(i + 1) % bins]) / 4.0 }
        var pk = 0; var nl = 0
        for (i in 0 until bins) { if (sm[i] > sm[pk]) pk = i; if (sm[i] < sm[nl]) nl = i }
        val contrast = sm[pk] - sm[nl]
        if (contrast < MIN_CONTRAST_DB) return null
        val peakDeg = refine(sm, pk, true)
        val nullDeg = refine(sm, nl, false)
        val fromNull = (nullDeg + 180.0) % 360.0
        val disagree = angleDiff(peakDeg, fromNull)
        // Weight the two ends by how sharp each is.
        val wPeak = sharpness(sm, pk, true)
        val wNull = sharpness(sm, nl, false)
        val bearing = if (disagree <= MAX_DISAGREE_DEG) circMean(peakDeg, wPeak, fromNull, wNull) else peakDeg
        // Uncertainty: a body-shield pattern is broad by nature, so its 3 dB
        // width says nothing about precision. What does: how much the body
        // shielded (more contrast, sharper estimate) and whether the peak and
        // the reversed null agree.
        var half = (MIN_HALF_DEG + 120.0 / contrast).coerceAtLeast(disagree / 2.0).coerceIn(MIN_HALF_DEG, MAX_HALF_DEG)
        if (disagree > MAX_DISAGREE_DEG) half = MAX_HALF_DEG
        val q = if (contrast >= GOOD_CONTRAST_DB && disagree <= MAX_DISAGREE_DEG && half <= 40.0) Quality.GOOD else Quality.WEAK
        return Estimate(bearing, half, contrast, q, nullDeg)
    }

    /** Parabolic interpolation around bin i, returning degrees (bin centre convention). */
    private fun refine(sm: DoubleArray, i: Int, peak: Boolean): Double {
        val a = sm[(i - 1 + bins) % bins]; val b = sm[i]; val c = sm[(i + 1) % bins]
        val den = a - 2 * b + c
        var off = if (abs(den) < 1e-9) 0.0 else 0.5 * (a - c) / den
        if ((peak && den >= 0) || (!peak && den <= 0)) off = 0.0
        off = off.coerceIn(-0.5, 0.5)
        return (((i + 0.5 + off) * binDeg) % 360.0 + 360.0) % 360.0
    }

    private fun sharpness(sm: DoubleArray, i: Int, peak: Boolean): Double {
        val n = (sm[(i - 1 + bins) % bins] + sm[(i + 1) % bins]) / 2.0
        return max(0.1, if (peak) sm[i] - n else n - sm[i])
    }

    companion object {
        const val MIN_PER_BIN = 3
        const val MIN_COVERAGE = 0.80
        const val MIN_CONTRAST_DB = 3.0
        const val GOOD_CONTRAST_DB = 6.0
        const val MAX_DISAGREE_DEG = 60.0
        const val MIN_HALF_DEG = 15.0
        const val MAX_HALF_DEG = 90.0

        fun angleDiff(a: Double, b: Double): Double { val d = abs((a - b) % 360.0); return min(d, 360.0 - d) }

        fun circMean(a: Double, wa: Double, b: Double, wb: Double): Double {
            val x = wa * cos(Math.toRadians(a)) + wb * cos(Math.toRadians(b))
            val y = wa * sin(Math.toRadians(a)) + wb * sin(Math.toRadians(b))
            return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
        }

        /** "245° WSW" */
        fun label(deg: Double): String {
            val names = arrayOf("N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE", "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW")
            val d = ((deg % 360) + 360) % 360
            return "${d.roundToInt() % 360}° ${names[((d + 11.25) / 22.5).toInt() % 16]}"
        }
    }
}
