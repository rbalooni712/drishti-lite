package com.drishti.lite.core.confirm

import com.drishti.lite.core.Track
import kotlin.math.abs

/**
 * Where the radio parks next. Port of band_monitor's choices on the Pi.
 *
 * RC: six 20 MHz windows cover 2.4 GHz. A tracked controller's window gets
 * 3 dwells in 4 so its keep-alive keeps arriving; a promising dwell is
 * repeated at once ("chase") to shorten time to confirmation.
 *
 * FPV: the sweep nominates steady carriers 2.5-30 MHz wide in the FPV band.
 * Confirmed and half-confirmed carriers are looked at first; a carrier that
 * was looked at and had no video rests for a while so busy Wi-Fi channels
 * do not eat every dwell.
 */
class DwellPlanner {
    private var rcIdx = 0
    private val missedAt = HashMap<Int, Long>()

    fun nextRcCentre(activeFreqMHz: Double?, chaseCentre: Double?): Double {
        if (chaseCentre != null) return chaseCentre
        val active = activeFreqMHz?.let { f -> RC_CENTRES_MHZ.minBy { abs(it - f) } }
        val c = if (active != null && rcIdx % 4 != 3) active else {
            val step = if (active != null) rcIdx / 4 else rcIdx
            RC_CENTRES_MHZ[step % RC_CENTRES_MHZ.size]
        }
        rcIdx++
        return c
    }

    fun fpvCandidates(tracks: List<Track>, pinned: List<Double>, now: Long, max: Int = 1): List<Double> {
        val out = ArrayList<Double>()
        for (f in pinned) if (out.none { abs(it - f) <= FpvConfirmer.SAME_CARRIER_MHZ }) out += f
        val fresh = tracks
            .filter { it.bandwidthMHz in 2.5..30.0 && it.presence >= 0.5f && it.excessDb >= 6f }
            .filter { it.centerMHz in FPV_LO_MHZ..FPV_HI_MHZ }
            .sortedByDescending { it.excessDb }
        for (t in fresh) {
            val key = t.centerMHz.toInt()
            val rested = missedAt[key]?.let { now - it < MISS_REST_MS } ?: false
            if (rested) continue
            if (out.none { abs(it - t.centerMHz) <= FpvConfirmer.SAME_CARRIER_MHZ }) out += t.centerMHz
        }
        return out.take(max)
    }

    fun fpvMiss(freqMHz: Double, now: Long) { missedAt[freqMHz.toInt()] = now }

    companion object {
        val RC_CENTRES_MHZ = listOf(2405.0, 2420.0, 2435.0, 2450.0, 2465.0, 2478.0)
        const val FPV_LO_MHZ = 5300.0
        const val FPV_HI_MHZ = 5950.0
        const val MISS_REST_MS = 20_000L
    }
}
