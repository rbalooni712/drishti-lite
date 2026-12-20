package com.drishti.lite.core.confirm

import com.drishti.lite.core.Track
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Presence-only detection outside the two swept bands, plus digital FPV video
 * inside 5.8 GHz. Nothing here reads what a link carries; it only decides
 * that a controller or a video transmitter is on the air.
 *
 * - Digital FPV video (DJI O3/O4, Walksnail, HDZero): a wide signal the sweep
 *   already sees, which fails the analog line-sync test, and which a short
 *   capture shows is on all the time (video) rather than in short frames
 *   with gaps (Wi-Fi). Three such looks over at least 4 s confirm it.
 * - 1.2/1.3 GHz analog video: the standard channel centres are checked with
 *   short captures; a strong continuous carrier gets a line-sync test.
 * - Sub-GHz RC (868/915 MHz, India 865-867 MHz): one window holds the whole
 *   hop set, so hop evidence comes from several narrow channels inside one
 *   capture, and the packet period must match a real protocol.
 */
class SideBandHunter {

    /** One wideband capture result (see wideband.h). */
    data class WideLook(
        val peakOffsetMHz: Double,
        val peakOverFloorDb: Double,
        val occupiedMHz: Double,
        val duty: Double,
        val spreadDb: Double,
        val frames: Int,
        val medianFrameMs: Double,
    ) {
        /** Always on (no on/off structure), or on ≥85% in frames longer than any Wi-Fi frame. */
        val videoLike: Boolean get() = spreadDb < 3.0 || (duty >= VIDEO_DUTY && medianFrameMs >= VIDEO_MIN_FRAME_MS)
    }

    /** One narrow emitter from the RC analyser. */
    data class Narrow(val freqMHz: Double, val bwMHz: Double, val snrDb: Double, val priMs: Double, val rcTiming: Boolean)

    data class Confirmed(val freqMHz: Double, val detail: String, val label: String)

    // ------------------------------------------------------------ digital video
    private class Carrier(val freq: Double) { val looks = ArrayList<Pair<Long, Boolean>>(); var confirmedAt = 0L }
    private val digital = ArrayList<Carrier>()
    private val analogMissAt = HashMap<Int, Long>()

    /** The analog line-sync look at this frequency found no video. */
    fun noteAnalogMiss(freqMHz: Double, now: Long) { analogMissAt[freqMHz.roundToInt()] = now }

    /**
     * A 5.8 GHz carrier worth a digital look: wide and steady in the sweep,
     * failed the analog test recently, and not on a channel the phone sees
     * a Wi-Fi access point on.
     */
    fun digitalCandidate(tracks: List<Track>, wifiApMHz: List<Double>, now: Long): Double? {
        return tracks
            .filter { it.centerMHz in DIGITAL_LO_MHZ..DIGITAL_HI_MHZ && it.bandwidthMHz >= DIGITAL_MIN_BW_MHZ }
            .filter { it.presence >= 0.6f && it.excessDb >= 6f }
            .filter { t -> analogMissAt.entries.any { abs(it.key - t.centerMHz) <= 6 && now - it.value <= 60_000L } }
            .filter { t -> wifiApMHz.none { abs(it - t.centerMHz) <= AP_GUARD_MHZ } }
            .maxByOrNull { it.excessDb }?.centerMHz
    }

    fun observeDigital(freqMHz: Double, look: WideLook, now: Long): Confirmed? {
        val c = digital.firstOrNull { abs(it.freq - freqMHz) <= SAME_CARRIER_MHZ } ?: Carrier(freqMHz).also { digital += it }
        c.looks += now to look.videoLike
        c.looks.removeAll { now - it.first > DIGITAL_WINDOW_MS }
        digital.removeAll { it.looks.isEmpty() }
        val pos = c.looks.filter { it.second }
        val neg = c.looks.size - pos.size
        val keep = c.confirmedAt > 0 && look.videoLike && now - c.confirmedAt <= DIGITAL_KEEPALIVE_MS
        val first = pos.size >= DIGITAL_LOOKS && neg <= 1 && pos.last().first - pos.first().first >= DIGITAL_MIN_SPAN_MS
        if (!keep && !first) return null
        c.confirmedAt = now
        return Confirmed(
            c.freq,
            "wide steady signal %.0f MHz, on %.0f%% of the time, no analog sync".format(java.util.Locale.US, look.occupiedMHz.coerceAtMost(20.0), look.duty * 100),
            "Digital FPV video",
        )
    }

    // ------------------------------------------------------------ 1.2 GHz video
    private var idx12 = 0
    private var sticky12: Double? = null
    private var sticky12Until = 0L

    /** The next 1.2/1.3 GHz channel centres to check in one side look. */
    fun next12Centres(now: Long, count: Int = 4): List<Double> {
        sticky12?.let { if (now < sticky12Until) return listOf(it) }
        return List(count) { CENTRES_12[(idx12++) % CENTRES_12.size] }
    }

    /** A strong continuous carrier at this 1.2 GHz centre: worth a line-sync look. */
    fun is12Candidate(look: WideLook): Boolean =
        look.peakOverFloorDb >= VIDEO12_MIN_DB && look.videoLike

    fun stick12(centre: Double, now: Long) { sticky12 = centre; sticky12Until = now + 60_000L }

    // ------------------------------------------------------------ sub-GHz RC
    private data class SubLook(val t: Long, val pri: Double, val channels: Int, val spread: Double, val freq: Double)
    private val subLooks = ArrayDeque<SubLook>()
    private val carrierSeen = HashMap<Int, Int>()
    private var subLookCount = 0
    private var subConfirmedAt = 0L
    private var subConfirmedPri = 0.0
    private var subIdx = 0
    private var subSticky: Double? = null
    private var subStickyUntil = 0L

    fun nextSubCentre(now: Long): Double {
        subSticky?.let { if (now < subStickyUntil) return it }
        return CENTRES_SUB[(subIdx++) % CENTRES_SUB.size]
    }

    val subStickyActive: Boolean get() = subSticky != null

    fun observeSub(centre: Double, emitters: List<Narrow>, now: Long): Confirmed? {
        while (subLooks.isNotEmpty() && now - subLooks.first().t > SUB_WINDOW_MS) subLooks.removeFirst()
        subLookCount++
        // Narrow channels in this look; a carrier present in most looks is a
        // fixed transmitter (gateway, meter, alarm panel) and is not hop evidence.
        val narrow = emitters.filter { it.bwMHz <= SUB_MAX_BW_MHZ && it.snrDb >= SUB_MIN_SNR_DB }
        val keys = narrow.map { (it.freqMHz * 10).roundToInt() }.toSet()
        for (k in keys) carrierSeen[k] = (carrierSeen[k] ?: 0) + 1
        val fixed = carrierSeen.filter { it.value >= 4 && it.value > 0.6 * subLookCount }.keys
        val hopping = narrow.filter { (it.freqMHz * 10).roundToInt() !in fixed }
        var channels = 0
        var last = -1e9
        for (f in hopping.map { it.freqMHz }.sorted()) { if (f - last > SUB_CLUSTER_MHZ) channels++; last = f }
        val spread = if (hopping.size >= 2) hopping.maxOf { it.freqMHz } - hopping.minOf { it.freqMHz } else 0.0
        val timed = emitters.filter { it.rcTiming && RcConfirmer.matchProtocol(it.priMs) != null }
        val best = timed.maxByOrNull { it.snrDb }
        if (best == null || channels < SUB_MIN_CHANNELS || spread < SUB_MIN_SPREAD_MHZ) {
            // A timed emitter without hop evidence yet: stay here and look again.
            if (best != null) { subSticky = centre; subStickyUntil = now + 45_000L }
            return keepSub(now)
        }
        subSticky = centre; subStickyUntil = now + 90_000L
        val pri = RcConfirmer.dominantPri(timed.map { it.priMs })
        subLooks.addLast(SubLook(now, pri, channels, spread, best.freqMHz))
        val agree = subLooks.filter { abs(it.pri - pri) <= 0.04 * max(it.pri, pri) }
        val confirmedNow = agree.size >= SUB_CONFIRM_LOOKS ||
            (subConfirmedAt > 0 && abs(pri - subConfirmedPri) <= 0.04 * pri && now - subConfirmedAt <= SUB_KEEPALIVE_MS)
        if (!confirmedNow) return null
        subConfirmedAt = now
        subConfirmedPri = pri
        val proto = RcConfirmer.matchProtocol(pri) ?: "hopping link"
        return Confirmed(
            best.freqMHz,
            "%s band · hopping %d channels over %.1f MHz · packet every %.2f ms".format(
                java.util.Locale.US, if (centre < 880) "868 MHz" else "915 MHz", channels, spread, pri),
            "Sub-GHz RC · ${proto.substringBefore(" (")}",
        )
    }

    private fun keepSub(now: Long): Confirmed? = null.also {
        if (subConfirmedAt > 0 && now - subConfirmedAt > SUB_KEEPALIVE_MS) { subConfirmedAt = 0; subSticky = null }
    }

    /** The sub-GHz link went LOST: a returning one must re-earn confirmation. */
    fun forgetSub() { subConfirmedAt = 0; subLooks.clear(); subSticky = null }

    companion object {
        const val DIGITAL_LO_MHZ = 5640.0
        const val DIGITAL_HI_MHZ = 5950.0
        const val DIGITAL_MIN_BW_MHZ = 8.0
        const val AP_GUARD_MHZ = 10.0
        const val SAME_CARRIER_MHZ = 6.0
        const val VIDEO_DUTY = 0.85
        const val VIDEO_MIN_FRAME_MS = 6.0      // longer than any Wi-Fi frame (5.5 ms)
        const val DIGITAL_LOOKS = 3
        const val DIGITAL_MIN_SPAN_MS = 4_000L
        const val DIGITAL_WINDOW_MS = 40_000L
        const val DIGITAL_KEEPALIVE_MS = 30_000L
        /** Common 1.2/1.3 GHz analog video channels. */
        val CENTRES_12 = listOf(1080.0, 1120.0, 1160.0, 1200.0, 1240.0, 1280.0, 1320.0, 1360.0)
        const val VIDEO12_MIN_DB = 12.0
        /** 866: India 865-867 and Europe 863-870 in one window; 909/921 cover 902-928. */
        val CENTRES_SUB = listOf(866.0, 909.0, 921.0)
        const val SUB_MAX_BW_MHZ = 0.6
        const val SUB_MIN_SNR_DB = 10.0
        const val SUB_CLUSTER_MHZ = 0.12
        const val SUB_MIN_CHANNELS = 3
        const val SUB_MIN_SPREAD_MHZ = 0.4
        const val SUB_CONFIRM_LOOKS = 2
        const val SUB_WINDOW_MS = 90_000L
        const val SUB_KEEPALIVE_MS = 120_000L
        const val CAPTURE_RATE_HZ = 20_000_000
        /** 20 ms windows for the wideband looks. */
        const val WIDE_SAMPLES = 400_000
        const val SUB_SAMPLES = 3_000_000
    }
}
