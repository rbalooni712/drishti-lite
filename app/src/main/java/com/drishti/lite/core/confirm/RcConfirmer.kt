package com.drishti.lite.core.confirm

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Decides when an RC control link is confirmed, from many dwells.
 *
 * A line-by-line port of detection_rules.RcConfirmer in the Raspberry Pi
 * DRISHTI project, with the same numbers. One dwell is never enough: a link
 * is confirmed only when dwells AGREE on a crystal-locked packet period at a
 * real protocol rate, and the carriers behind them HOP (3+ channels over 4+
 * MHz). A carrier that sits in the same place dwell after dwell is a fixed
 * device and is blanked.
 */
class RcConfirmer {

    data class Emitter(val freqMHz: Double, val priMs: Double, val snrDb: Double, val bwMHz: Double)

    data class Report(
        val freqMHz: Double,
        val priMs: Double,
        val snrDb: Double,
        val protocol: String,
        val dwells: Int,
        val hopSpreadMHz: Double,
        val carriers: List<Double>,
    )

    private data class Dwell(val t: Long, val pri: Double, val freqs: List<Double>, val snr: Double, val bestFreq: Double)
    private data class Coverage(val t: Long, val centreMHz: Double?, val carriers: Set<Int>)

    private val dwells = ArrayDeque<Dwell>()
    private val coverage = ArrayDeque<Coverage>()
    var confirmedPri: Double? = null
        private set
    var protocol: String? = null
        private set
    var lastConfirmedMs = 0L
        private set
    /** Why the latest dwell did not confirm, for the log. */
    var lastReject: String = "no dwell yet"
        private set
    /** The latest dwell held a qualifying emitter without confirming: dwell there again at once. */
    var lastDwellPromising = false
        private set

    private fun prune(now: Long) {
        while (dwells.isNotEmpty() && now - dwells.first().t > CONFIRM_WINDOW_MS) dwells.removeFirst()
        while (coverage.isNotEmpty() && now - coverage.first().t > CONFIRM_WINDOW_MS * 2) coverage.removeFirst()
    }

    /** 1 MHz carriers that behave like a fixed emitter: seen in most dwells that could see them. */
    fun fixedCarriers(): Set<Int> {
        val seen = HashMap<Int, Int>()
        for (c in coverage) for (f in c.carriers) seen[f] = (seen[f] ?: 0) + 1
        if (seen.isEmpty()) return emptySet()
        val clusters = ArrayList<MutableList<Int>>()
        for (c in seen.keys.sorted()) {
            if (clusters.isNotEmpty() && c - clusters.last().last() <= 1) clusters.last().add(c) else clusters.add(mutableListOf(c))
        }
        val fixed = HashSet<Int>()
        for (group in clusters) {
            val nSeen = group.sumOf { seen[it] ?: 0 }
            val covering = coverage.count { cov ->
                cov.centreMHz == null || group.any { abs(it - cov.centreMHz) <= DWELL_HALF_SPAN_MHZ }
            }
            if (nSeen >= FIXED_MIN_DWELLS && nSeen.toDouble() / max(1, covering) > FIXED_FRACTION) fixed.addAll(group)
        }
        return fixed
    }

    fun observe(emitters: List<Emitter>, now: Long, centreMHz: Double?): Report? {
        prune(now)
        coverage.addLast(Coverage(now, centreMHz, emitters.filter { qualifies(it) }.map { it.freqMHz.roundToInt() }.toSet()))
        val fixed = fixedCarriers()
        val qualified = emitters.filter { qualifies(it) && it.freqMHz.roundToInt() !in fixed }
        lastDwellPromising = qualified.isNotEmpty()
        if (qualified.isEmpty()) {
            lastReject = "no qualifying emitter (${emitters.size} seen, ${fixed.size} fixed blanked)"
            return alive(now)
        }
        val best = qualified.maxBy { it.snrDb }
        val family = qualified.filter { priAgree(it.priMs, best.priMs) }
        val pri = dominantPri(family.map { it.priMs })
        val rec = Dwell(now, pri, family.map { it.freqMHz }, family.maxOf { it.snrDb }, best.freqMHz)
        dwells.addLast(rec)

        // Keep-alive: a confirmed link refreshed by one dwell at its OWN rate
        // (no harmonics) that still shows hop evidence.
        val cp = confirmedPri
        if (cp != null && abs(pri - cp) <= PRI_AGREE_FRAC * max(pri, cp) && now - lastConfirmedMs <= KEEPALIVE_MS) {
            val sp = spread(pri)
            if (sp >= MIN_HOP_SPREAD_MHZ || channels(pri) >= MIN_HOP_CHANNELS) {
                lastDwellPromising = false
                lastConfirmedMs = now
                return report(rec, agreeing(pri).size, sp)
            }
        }

        val agree = agreeing(pri)
        val proto = matchProtocol(pri)
        val need = if (proto != null) CONFIRM_DWELLS else CONFIRM_DWELLS_UNKNOWN
        val sp = spread(pri)
        val ch = channels(pri)
        val consistency = agree.size.toDouble() / max(1, dwells.size)
        if (agree.size >= need && sp >= MIN_HOP_SPREAD_MHZ && ch >= MIN_HOP_CHANNELS && consistency >= MIN_CONSISTENCY) {
            lastDwellPromising = false
            confirmedPri = pri
            protocol = proto ?: "Unknown hopping protocol"
            lastConfirmedMs = now
            lastReject = "confirmed"
            return report(rec, agree.size, sp)
        }
        val missing = ArrayList<String>()
        if (agree.size < need) missing += "agreeing dwells ${agree.size}/$need"
        if (sp < MIN_HOP_SPREAD_MHZ) missing += "hop spread %.1f/%.0f MHz".format(java.util.Locale.US, sp, MIN_HOP_SPREAD_MHZ)
        if (ch < MIN_HOP_CHANNELS) missing += "hop channels $ch/$MIN_HOP_CHANNELS"
        if (consistency < MIN_CONSISTENCY) missing += "consistency %.2f/%.1f".format(java.util.Locale.US, consistency, MIN_CONSISTENCY)
        lastReject = missing.joinToString("; ")
        return null
    }

    fun isConfirmed(now: Long): Boolean = confirmedPri != null && now - lastConfirmedMs <= KEEPALIVE_MS

    /** The link is gone: a returning controller must re-earn the full bar. Fixed carriers are kept. */
    fun forget() {
        confirmedPri = null
        protocol = null
        lastConfirmedMs = 0L
        dwells.clear()
    }

    private fun agreeing(pri: Double) = dwells.filter { priAgree(it.pri, pri) }
    private fun carriers(pri: Double): List<Double> {
        val fixed = fixedCarriers()
        return agreeing(pri).flatMap { it.freqs }.filter { it.roundToInt() !in fixed }
    }
    private fun spread(pri: Double): Double {
        val fs = carriers(pri)
        return if (fs.size >= 2) fs.max() - fs.min() else 0.0
    }
    private fun channels(pri: Double): Int {
        var n = 0
        var last: Double? = null
        for (f in carriers(pri).sorted()) {
            if (last == null || f - last > CLUSTER_MHZ) n++
            last = f
        }
        return n
    }
    private fun alive(now: Long): Report? {
        if (confirmedPri != null && now - lastConfirmedMs > KEEPALIVE_MS) {
            confirmedPri = null
            protocol = null
        }
        return null
    }
    private fun report(rec: Dwell, n: Int, spread: Double): Report {
        val fam = agreeing(rec.pri).map { it.pri }.ifEmpty { listOf(rec.pri) }
        val pri = dominantPri(fam)
        val proto = matchProtocol(pri)
        if (proto != null) protocol = proto else if (protocol != null) protocol = "Unknown hopping protocol"
        return Report(rec.bestFreq, pri, rec.snr, protocol ?: "Unknown hopping protocol", n,
            kotlin.math.round(spread * 10) / 10, rec.freqs.sorted())
    }

    companion object {
        // detection_rules.py, section 2
        val PROTOCOLS = listOf(
            1.00 to "1000 Hz link (ExpressLRS)",
            2.00 to "500 Hz link (ExpressLRS, or DJI OcuSync)",
            3.00 to "333 Hz link (ExpressLRS)",
            3.85 to "FlySky AFHDS 2A",
            4.00 to "250 Hz link (ExpressLRS/TBS Tracer, or DJI OcuSync)",
            5.00 to "200 Hz link (ExpressLRS)",
            6.67 to "150 Hz link (ExpressLRS)",
            9.00 to "FrSky D8 / D16 / ACCESS",
            10.00 to "100 Hz link (ExpressLRS)",
            11.00 to "Spektrum DSMX 11 ms",
            20.00 to "50 Hz link (ExpressLRS)",
            22.00 to "Spektrum DSMX 22 ms",
        )
        const val PRI_MATCH_FRAC = 0.05
        const val PRI_AGREE_FRAC = 0.04
        const val PRI_MIN_MS = 0.9
        const val PRI_MAX_MS = 23.0
        const val MIN_SNR_DB = 8.0
        const val MAX_WIDTH_MHZ = 2.5
        const val MIN_HOP_SPREAD_MHZ = 4.0
        const val CONFIRM_DWELLS = 2
        const val CONFIRM_DWELLS_UNKNOWN = 4
        const val MIN_HOP_CHANNELS = 3
        const val CLUSTER_MHZ = 1.5
        const val MIN_CONSISTENCY = 0.6
        const val CONFIRM_WINDOW_MS = 45_000L
        const val KEEPALIVE_MS = 60_000L
        const val FIXED_MIN_DWELLS = 3
        const val FIXED_FRACTION = 0.6
        const val DWELL_HALF_SPAN_MHZ = 9.0
        val BLE_ADV_MHZ = doubleArrayOf(2402.0, 2426.0, 2480.0)
        const val BLE_GUARD_MHZ = 1.0
        const val BAND_LO_MHZ = 2399.0
        const val BAND_HI_MHZ = 2483.0

        fun matchProtocol(priMs: Double): String? {
            if (priMs <= 0) return null
            var best: Pair<Double, String>? = null
            for ((nominal, name) in PROTOCOLS) {
                val err = abs(priMs - nominal) / nominal
                if (err > PRI_MATCH_FRAC) continue
                if (best == null || err < best.first) best = err to name
            }
            return best?.second
        }

        fun priAgree(a: Double, b: Double): Boolean {
            if (a <= 0 || b <= 0) return false
            for (k in doubleArrayOf(1.0, 2.0, 0.5)) if (abs(a - b * k) <= PRI_AGREE_FRAC * max(a, b * k)) return true
            return false
        }

        fun qualifies(e: Emitter): Boolean =
            e.priMs in PRI_MIN_MS..PRI_MAX_MS &&
                e.snrDb >= MIN_SNR_DB &&
                e.bwMHz <= MAX_WIDTH_MHZ &&
                e.freqMHz in BAND_LO_MHZ..BAND_HI_MHZ &&
                BLE_ADV_MHZ.none { abs(e.freqMHz - it) <= BLE_GUARD_MHZ }

        /** The longest table-matching period is the fundamental; else the commonest. */
        fun dominantPri(pris: List<Double>): Double {
            val rounded = pris.map { kotlin.math.round(it * 100) / 100 }
            val known = rounded.filter { matchProtocol(it) != null }
            if (known.isNotEmpty()) {
                val longest = known.max()
                val close = known.filter { abs(it - longest) <= PRI_AGREE_FRAC * longest }
                return kotlin.math.round(close.average() * 100) / 100
            }
            return rounded.groupingBy { kotlin.math.round(it * 10) / 10 }.eachCount().maxBy { it.value }.key
        }
    }
}
