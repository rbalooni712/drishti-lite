package com.drishti.lite.core.confirm

import kotlin.math.abs

/**
 * Analog FPV video, confirmed by horizontal line sync - the Pi project's rule.
 *
 * Wi-Fi, Bluetooth and noise never carry a 64 us (PAL) or 63.6 us (NTSC)
 * line rhythm; a video transmitter always does. A carrier is confirmed when
 * line sync locks in 2 separate looks at least 0.8 s apart within 30 s, and
 * stays confirmed while looks keep locking. Looking straight at it 3 times
 * running and finding no video, with 8 s gone since the last lock, ends it.
 */
class FpvConfirmer {

    data class Carrier(val freqMHz: Double, val firstMs: Long, val lastLockMs: Long, val confirmed: Boolean, val lineUs: Double)

    private class State(var freqMHz: Double) {
        val locks = ArrayList<Long>()
        var confirmed = false
        var firstMs = 0L
        var lastLockMs = 0L
        var misses = 0
        var lineUs = 0.0
    }

    private val states = ArrayList<State>()

    /** Result of one look at [freqMHz]. Returns the carrier if it is (still) confirmed. */
    fun observe(freqMHz: Double, locked: Boolean, lineUs: Double, now: Long): Carrier? {
        states.removeAll { !it.confirmed && it.locks.none { t -> now - t <= WINDOW_MS } && now - it.firstMs > WINDOW_MS }
        var st = states.firstOrNull { abs(it.freqMHz - freqMHz) <= SAME_CARRIER_MHZ }
        if (st == null) {
            if (!locked) return null
            st = State(freqMHz).also { it.firstMs = now; states.add(it) }
        }
        if (locked && isVideoLine(lineUs)) {
            st.locks.add(now)
            st.locks.removeAll { now - it > WINDOW_MS }
            st.misses = 0
            st.lastLockMs = now
            st.lineUs = lineUs
            st.freqMHz = (st.freqMHz + freqMHz) / 2.0
            if (!st.confirmed) {
                val span = st.locks.max() - st.locks.min()
                if (st.locks.size >= CONFIRM_LOOKS && span >= MIN_SPAN_MS) st.confirmed = true
            }
        } else {
            st.misses++
            if (st.confirmed && st.misses >= ABSENT_MISSES && now - st.lastLockMs >= ABSENT_MIN_MS) {
                states.remove(st)
                return null
            }
        }
        if (st.confirmed && now - st.lastLockMs > KEEPALIVE_MS) {
            states.remove(st)
            return null
        }
        return if (st.confirmed) Carrier(st.freqMHz, st.firstMs, st.lastLockMs, true, st.lineUs) else null
    }

    /** Carriers worth looking at again first: confirmed ones, then ones with one lock. */
    fun pinned(): List<Double> = states.sortedByDescending { if (it.confirmed) 2 else 1 }.map { it.freqMHz }

    fun confirmed(now: Long): List<Carrier> = states.filter { it.confirmed && now - it.lastLockMs <= KEEPALIVE_MS }
        .map { Carrier(it.freqMHz, it.firstMs, it.lastLockMs, true, it.lineUs) }

    companion object {
        const val CONFIRM_LOOKS = 2
        const val MIN_SPAN_MS = 800L
        const val WINDOW_MS = 30_000L
        const val SAME_CARRIER_MHZ = 4.0
        const val KEEPALIVE_MS = 25_000L
        const val ABSENT_MISSES = 3
        const val ABSENT_MIN_MS = 8_000L
        /** PAL 64.0 us, NTSC 63.56 us; the demodulator's estimate wanders a little. */
        fun isVideoLine(lineUs: Double) = lineUs in 61.0..67.0
    }
}
