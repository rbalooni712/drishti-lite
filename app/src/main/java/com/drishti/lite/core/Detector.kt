package com.drishti.lite.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/*
 * DRISHTI LITE detector.
 *
 * Input every UI frame (~20/s): the average and peak-hold spectra in dB.
 *
 *  1. TWO noise floors. This matters more than anything else here.
 *     The peak-hold spectrum is the maximum of ~30 noise samples per bin, so on
 *     pure noise it naturally sits 10-12 dB ABOVE the average. Comparing the
 *     peak against a floor learned from the average therefore reports a ~11 dB
 *     "signal" in every empty bin of the band — thousands of false detections
 *     per minute. So each statistic is compared against its own floor.
 *     Each floor drops fast, rises slowly, and is capped a little above the
 *     band median so a long continuous transmission is never absorbed into it.
 *
 *  2. Hits: bins where EITHER the average or the peak stands `thresholdDb`
 *     above its own floor. Average catches continuous links, peak catches
 *     short bursts.
 *
 *  3. Clusters: neighbouring hit bins grouped into one signal (centre, width).
 *
 *  4. Tracks: clusters matched frame to frame. Presence (how often it is seen)
 *     and burstiness (how far the peak excess exceeds the average excess)
 *     separate a continuous video link from bursty data traffic.
 *
 *  5. Rules:
 *     - on a known analog FPV video channel     -> strong drone evidence
 *     - wide + continuous + off the Wi-Fi grid  -> likely drone video
 *     - wide + continuous on the Wi-Fi grid     -> possible video, or busy Wi-Fi
 *     - wide + bursty on the Wi-Fi grid         -> Wi-Fi, scored right down
 *     - many short narrow bursts on changing    -> hopping control link
 *       frequencies                                (or Bluetooth)
 *
 *  6. Threat score 0-100 and a level.
 *
 * These are heuristics. They cut Wi-Fi false alarms sharply; they do not prove
 * a drone is present. Field-test and tune with your own drone.
 */

enum class SignalClass(val label: String, val short: String, val weight: Int) {
    FPV_VIDEO("Video transmitter on an FPV channel — likely drone", "FPV-VIDEO", 85),
    VIDEO_OFF_GRID("Continuous wideband link, not Wi-Fi-like — likely drone video", "VIDEO-DRONE", 75),
    VIDEO_LINK("Continuous wideband link on a Wi-Fi channel — drone video or busy Wi-Fi", "VIDEO", 50),
    WIDE_BURSTY("Bursty wideband signal away from Wi-Fi channels", "WIDE-BURST", 32),
    WIFI_LIKE("Bursty traffic on a Wi-Fi channel — Wi-Fi", "WIFI", 5),
    RC_CONTROL("Fast frequency hopping — RC controller link (or Bluetooth)", "RC-CONTROL", 70),
    NARROW("Steady narrowband signal", "NARROW", 18),
}

enum class Threat(val label: String, val minScore: Int) {
    CLEAR("CLEAR", 0),
    WATCH("WATCH", 25),
    WARNING("WARNING", 45),
    ALERT("ALERT — POSSIBLE DRONE", 70);

    companion object {
        fun of(score: Int): Threat = entries.last { score >= it.minScore }
    }
}

/** Immutable snapshot of a tracked signal for the UI and the log. */
data class Track(
    val id: Int,
    val centerMHz: Double,
    val bandwidthMHz: Double,
    val peakDb: Float,
    val excessDb: Float,
    val presence: Float,
    val burstiness: Float,
    /** Frame-to-frame wobble of the signal level (dB). Steady links are low. */
    val steadinessDb: Float,
    val cls: SignalClass,
    val confirmed: Boolean,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
    val score: Int,
)

data class DetectorResult(
    /** Confirmed signals, for the UI and alerts. */
    val tracks: List<Track>,
    /** Every live signal including ones not yet confirmed, for the session log. */
    val allTracks: List<Track>,
    val newlyConfirmed: List<Track>,
    /** Distinct 1 MHz channels carrying short narrow bursts in the last 2 s. */
    val hopChannels: Int,
    val hopScore: Int,
    val score: Int,
    val threat: Threat,
    /** Floor of the peak-hold spectrum, for display under the peak trace. */
    val floorDb: FloatArray,
    /** Band median of the average spectrum (dB), used for display scaling. */
    val refDb: Float,
)

class Detector(
    /** The band this instance watches; fixes which channel grids apply. */
    private val band: Band,
) {
    private class TrackState(
        val id: Int,
        var centerMHz: Double,
        var bwMHz: Double,
        val firstSeen: Long,
    ) {
        var lastSeen = firstSeen
        var seenFrames = 0
        var totalFrames = 0
        var peakDb = -200f
        var avgExcess = 0f
        var peakExcess = 0f
        /** EMA of the squared frame-to-frame deviation of avgExcess (dB^2). */
        var avgVar = INITIAL_VAR
        var confirmed = false
        var cls = SignalClass.NARROW
        var score = 0
        fun presence() = if (totalFrames == 0) 0f else seenFrames.toFloat() / totalFrames
    }

    private class Cluster(
        val centerMHz: Double,
        val bwMHz: Double,
        val peakDb: Float,
        val avgExcess: Float,
        val peakExcess: Float,
    )

    private var floorAvg: FloatArray? = null
    private var floorPeak: FloatArray? = null
    private var calibrateNext = false
    private val tracks = ArrayList<TrackState>()
    /** Recent narrow bursts: the raw material for spotting a hopping control link. */
    private class Burst(val timeMs: Long, val channel: Int, val centerMHz: Double, val bwMHz: Double, val excessDb: Float, val peakDb: Float)
    private val narrowBursts = ArrayDeque<Burst>()
    private var hopConfirmed = false
    private var hopFirstSeenMs = 0L
    private var nextId = 1
    private var sorted = FloatArray(0)

    fun reset() {
        floorAvg = null
        floorPeak = null
        tracks.clear()
        narrowBursts.clear()
        hopConfirmed = false
    }

    /** Re-learn both noise floors from the next frame (do this with no drone nearby). */
    fun calibrate() {
        calibrateNext = true
    }

    /**
     * @param avg average power per bin (dB)
     * @param peak peak-hold power per bin (dB)
     * @param firstBinHz centre frequency of bin 0
     * @param binHz bin width
     */
    fun process(
        avg: FloatArray,
        peak: FloatArray,
        firstBinHz: Double,
        binHz: Double,
        s: ScanSettings,
        nowMs: Long,
    ): DetectorResult {
        val n = avg.size
        var fa = floorAvg
        var fp = floorPeak
        if (fa == null || fp == null || fa.size != n || fp.size != n || calibrateNext) {
            fa = avg.copyOf()
            fp = peak.copyOf()
            floorAvg = fa
            floorPeak = fp
            calibrateNext = false
            tracks.clear()
            narrowBursts.clear()
        }

        // ---- 1. the two noise floors ---------------------------------------
        val refAvg = median(avg)
        val refPeak = median(peak)
        val capAvg = refAvg + 3f
        val capPeak = refPeak + 3f
        for (i in 0 until n) {
            var v = fa[i]
            val a = avg[i]
            v += if (a < v) 0.2f * (a - v) else 0.0008f * (a - v)
            fa[i] = min(v, capAvg)

            var w = fp[i]
            val p = peak[i]
            w += if (p < w) 0.2f * (p - w) else 0.0008f * (p - w)
            fp[i] = min(w, capPeak)
        }

        // ---- 2 + 3. hits -> clusters ----------------------------------------
        //
        // Two stages, because a real transmitter is not a flat rectangle.
        // An analog FPV video link is frequency-modulated: the energy sweeps
        // across the channel, so a snapshot shows a peaked, structured shape
        // with nulls up to ~1 MHz wide inside one signal. Bridging only a
        // couple of bins shattered a 7.5 MHz VTX into nine narrow fragments
        // that were then read as frequency hopping - a drone reported as an
        // RC link, and never as video.
        //
        // Stage 1 finds tight runs of hit bins (good for genuinely narrow
        // signals and for hops). Stage 2 merges neighbouring runs into one
        // envelope, and keeps the merge only if the envelope is wide AND
        // well filled. Two separate hops stay separate because their envelope
        // is narrow; a modulated video carrier is joined because its envelope
        // is wide and mostly occupied.
        val clusters = ArrayList<Cluster>()
        val thr = s.thresholdDb
        fun hit(i: Int) = (avg[i] - fa[i]) > thr || (peak[i] - fp[i]) > thr

        val mergeGapBins = max(4, (MERGE_GAP_MHZ * 1e6 / binHz).toInt())
        // Same physical width at any sample rate. See MIN_CLUSTER_KHZ.
        val minClusterBins = max(3, (MIN_CLUSTER_KHZ * 1000.0 / binHz).toInt())
        val runs = ArrayList<Int>() // flattened start,end pairs
        var i = 0
        while (i < n) {
            if (!hit(i)) { i++; continue }
            var end = i
            var gap = 0
            var j = i + 1
            while (j < n) {
                if (hit(j)) { end = j; gap = 0 } else if (++gap > FINE_GAP_BINS) break
                j++
            }
            runs.add(i); runs.add(end)
            i = end + 1
        }

        /** Measures one cluster over [from]..[to], ignoring the bins that are below threshold. */
        fun emit(from: Int, to: Int) {
            var wSum = 0.0; var fSum = 0.0; var pk = -200f; var aEx = 0f; var pEx = 0f; var cnt = 0
            for (k in from..to) {
                if (!hit(k)) continue
                val exPeak = max(0f, peak[k] - fp[k])
                val w = 10.0.pow(exPeak / 10.0)
                wSum += w
                fSum += w * (firstBinHz + k * binHz)
                pk = max(pk, peak[k])
                aEx += avg[k] - fa[k]
                pEx += peak[k] - fp[k]
                cnt++
            }
            // A cluster of one or two bins is 39-78 kHz wide. Nothing a drone
            // carries is that narrow: an ExpressLRS hop is 800 kHz (20 bins),
            // FrSky 1.5 MHz, Bluetooth 1 MHz, analog FPV video 7 MHz. But the
            // peak-hold of 8 FFTs of pure noise throws up a 1-2 bin spike over
            // the threshold about 0.4 times per frame - roughly nine a second -
            // and those were being fed to the hopping estimator, which
            // manufactured a "frequency hopping RC controller" out of nothing:
            // 22 contacts, all 0.04-0.08 MHz wide, in a 25-second field run.
            // Measured over 3800 frames of noise, clusters of three bins or
            // more occur twice. So three bins is the floor of credibility.
            if (cnt < minClusterBins || wSum <= 0.0) return
            val centerMHz = fSum / wSum / 1e6
            if (s.ignored.any { it.contains(centerMHz) }) return
            clusters += Cluster(centerMHz, (to - from + 1) * binHz / 1e6, pk, aEx / cnt, pEx / cnt)
        }

        val runCount = runs.size / 2
        var g = 0
        while (g < runCount) {
            // extend the envelope while the next run is close enough
            var last = g
            while (last + 1 < runCount && runs[2 * (last + 1)] - runs[2 * last + 1] <= mergeGapBins) last++
            val from = runs[2 * g]
            val to = runs[2 * last + 1]
            val spanBins = to - from + 1
            var hitBins = 0
            for (k in g..last) hitBins += runs[2 * k + 1] - runs[2 * k] + 1
            val spanMHz = spanBins * binHz / 1e6
            val fill = hitBins.toFloat() / spanBins
            if (last > g && spanMHz >= WIDE_MHZ && fill >= MIN_FILL) {
                emit(from, to)                       // one real wideband signal
            } else {
                for (k in g..last) emit(runs[2 * k], runs[2 * k + 1])
            }
            g = last + 1
        }

        // ---- 4. tracks --------------------------------------------------------
        // Spans of the wideband signals in this frame. A narrow cluster that
        // falls inside one of them is a piece of that signal - an analog FPV
        // carrier breaks into fragments as it sweeps its deviation range - and
        // must not be offered to the hopping estimator, which would otherwise
        // report a drone's own video as an RC controller.
        // Both this frame's wide clusters and the wide signals already being
        // tracked: in the frames where an FM carrier shatters completely there
        // is no wide cluster left to shield its own fragments, so the established
        // track has to do it.
        val wideSpans = (
            clusters.filter { it.bwMHz >= WIDE_MHZ }.map { it.centerMHz to it.bwMHz } +
                tracks.filter { it.bwMHz >= WIDE_MHZ }.map { it.centerMHz to it.bwMHz }
            ).map { (c, bw) -> (c - bw) to (c + bw) }
        for (t in tracks) t.totalFrames++
        val matched = HashSet<TrackState>()
        for (c in clusters) {
            val t = tracks.firstOrNull { tr ->
                tr !in matched &&
                    abs(tr.centerMHz - c.centerMHz) < max(1.0, 0.5 * max(tr.bwMHz, c.bwMHz)) &&
                    (tr.bwMHz >= WIDE_MHZ) == (c.bwMHz >= WIDE_MHZ)
            }
            if (t == null) {
                val nt = TrackState(nextId++, c.centerMHz, c.bwMHz, nowMs)
                nt.totalFrames = 1
                apply(nt, c, nowMs, first = true)
                tracks += nt
                matched += nt
            } else {
                apply(t, c, nowMs, first = false)
                matched += t
            }
            // Narrow, short-lived bursts feed the hopping estimator.
            if (c.bwMHz < WIDE_MHZ && c.bwMHz >= HOP_MIN_MHZ &&
                wideSpans.none { c.centerMHz >= it.first && c.centerMHz <= it.second }
            ) {
                narrowBursts.addLast(Burst(nowMs, c.centerMHz.toInt(), c.centerMHz, c.bwMHz, c.peakExcess, c.peakDb))
            }
        }
        tracks.removeAll { nowMs - it.lastSeen > TRACK_TIMEOUT_MS }
        if (tracks.size > MAX_TRACKS) {
            tracks.sortByDescending { it.peakExcess }
            while (tracks.size > MAX_TRACKS) tracks.removeAt(tracks.size - 1)
        }

        // ---- hopping activity --------------------------------------------------
        while (narrowBursts.isNotEmpty() && nowMs - narrowBursts.first().timeMs > HOP_WINDOW_MS) narrowBursts.removeFirst()
        // Channels held by a steady narrow track are not "hops".
        val steady = tracks.filter { it.bwMHz < WIDE_MHZ && it.presence() > 0.6f && it.seenFrames > s.persistFrames }
            .map { it.centerMHz.toInt() }.toSet()
        val hopping = narrowBursts.filter { it.channel !in steady }
        val hopChannels = hopping.map { it.channel }.toSet().size
        // An RC controller a few metres away hops hard and often. Bluetooth
        // looks similar, so the label names both; the score is high either way
        // because a control link means a drone is being flown nearby.
        val hopScore = when {
            hopChannels >= 20 -> 78
            hopChannels >= 14 -> 70
            hopChannels >= 9 -> 55
            hopChannels >= 5 -> 30
            else -> 0
        }

        // ---- 5. classify + 6. score --------------------------------------------
        val newly = ArrayList<Track>()
        var best = hopScore
        for (t in tracks) {
            t.cls = classify(t, s)
            val strength = ((t.peakExcess - thr) / 2f).coerceIn(0f, 15f).toInt()
            t.score = (t.cls.weight + strength).coerceAtMost(100)
            val becameConfirmed = !t.confirmed && t.seenFrames >= s.persistFrames && t.presence() >= 0.5f
            if (becameConfirmed) {
                t.confirmed = true
                newly += snapshot(t)
            }
            if (t.confirmed) best = max(best, t.score)
        }
        val everything = ArrayList(tracks.map { snapshot(it) })
        val snapshots = ArrayList(everything.filter { it.confirmed })

        // The hopping control link is reported as a signal in its own right.
        if (hopScore >= RC_MIN_SCORE && hopping.isNotEmpty()) {
            if (!hopConfirmed) {
                hopConfirmed = true
                hopFirstSeenMs = nowMs
            }
            val freqs = hopping.map { it.centerMHz }.sorted()
            val widths = hopping.map { it.bwMHz }.sorted()
            val rc = Track(
                id = RC_TRACK_ID,
                centerMHz = freqs[freqs.size / 2],
                bandwidthMHz = widths[widths.size / 2],
                peakDb = hopping.maxOf { it.peakDb },
                excessDb = hopping.maxOf { it.excessDb },
                presence = 1f,
                burstiness = 0f,
                steadinessDb = 0f,
                cls = SignalClass.RC_CONTROL,
                confirmed = true,
                firstSeenMs = hopFirstSeenMs,
                lastSeenMs = nowMs,
                score = hopScore,
            )
            snapshots += rc
            everything += rc
            if (hopFirstSeenMs == nowMs) newly += rc
        } else {
            hopConfirmed = false
        }
        snapshots.sortByDescending { it.score }
        everything.sortByDescending { it.score }
        return DetectorResult(snapshots, everything, newly, hopChannels, hopScore, best, Threat.of(best), fp, refAvg)
    }

    private fun apply(t: TrackState, c: Cluster, now: Long, first: Boolean) {
        t.lastSeen = now
        t.seenFrames++
        if (first) {
            t.avgExcess = c.avgExcess; t.peakExcess = c.peakExcess; t.peakDb = c.peakDb
        } else {
            t.centerMHz += 0.3 * (c.centerMHz - t.centerMHz)
            t.bwMHz += 0.3 * (c.bwMHz - t.bwMHz)
            val d = c.avgExcess - t.avgExcess
            t.avgVar += 0.15f * (d * d - t.avgVar)
            t.avgExcess += 0.2f * d
            t.peakExcess += 0.2f * (c.peakExcess - t.peakExcess)
            t.peakDb += 0.3f * (c.peakDb - t.peakDb)
        }
    }

    /**
     * Decides what a wideband signal is, from several pieces of evidence
     * rather than one rigid test. Real transmitters are messy: an analog FPV
     * link is frequency-modulated so its level wobbles, and a video downlink
     * seen through a moving antenna fades. Requiring a perfectly steady
     * carrier missed real drones.
     *
     * The evidence used:
     *  - WIDTH. Wi-Fi channels are 20, 40 or 80 MHz. Analog FPV video occupies
     *    roughly 6-12 MHz and DJI digital 10-20 MHz. A signal in the video
     *    width range that is not 20 MHz wide is unlikely to be Wi-Fi.
     *  - PERSISTENCE. A video downlink transmits continuously while the drone
     *    is powered. Wi-Fi traffic comes and goes.
     *  - STEADINESS. A constant-rate link holds its level; Wi-Fi traffic
     *    wanders with load. Used as supporting evidence, no longer required.
     *  - CHANNEL. Sitting on a known analog FPV channel is strong evidence of
     *    a drone. Being clear of the Wi-Fi grid is supporting evidence, but
     *    only in 5.8 GHz: the 13 channels of 2.4 GHz blanket that band, so
     *    nothing there is off-grid and width plus steadiness must carry the
     *    decision instead.
     *
     * Calibration from simulation: burstiness is -4.1 dB at full duty, -1.9 at
     * half, +0.8 at a quarter; steadiness is 0.05 dB for a constant carrier
     * and 0.6-2.8 dB for varying traffic.
     */
    private fun classify(t: TrackState, s: ScanSettings): SignalClass {
        if (t.bwMHz < WIDE_MHZ) return SignalClass.NARROW

        val steadiness = kotlin.math.sqrt(t.avgVar.toDouble()).toFloat()
        val burst = t.peakExcess - t.avgExcess
        val steady = burst < CONTINUOUS_BURST_DB && steadiness < STEADY_DB
        // presence() is seenFrames/totalFrames, which is 1.0 on a track's very
        // first frame. Taken alone it called a single Wi-Fi burst "always
        // there", which is how bursts on Wi-Fi channels 5, 8 and 10 were
        // reported as drone video. Persistence has to be earned over time.
        val persistent = t.seenFrames >= MIN_PERSIST_FRAMES &&
            (t.lastSeen - t.firstSeen) >= MIN_PERSIST_MS &&
            t.presence() > 0.75f

        val b = band
        val tol = b.wifiTolerance(t.bwMHz)
        val dWifi = b.distanceToWifi(t.centerMHz)
        val dFpv = b.distanceToFpv(t.centerMHz)

        val onAnyWifi = dWifi <= tol
        // Away from EVERY Wi-Fi channel, not merely away from the three
        // non-overlapping ones. 2432, 2447 and 2457 MHz are channels 5, 8 and
        // 10; calling them "off the Wi-Fi grid" turned ordinary Wi-Fi into a
        // drone. In 2.4 GHz the 13 channels cover the band, so nothing there
        // is off-grid and a wideband link can only reach VIDEO_LINK - which is
        // the honest answer, because in that band frequency alone cannot tell
        // a drone downlink from Wi-Fi.
        val offGrid = dWifi > tol
        // In 5.8 GHz the FPV and Wi-Fi grids interleave, so the closer match wins.
        val onFpv = dFpv <= FPV_TOL_MHZ && dFpv <= dWifi
        // Widths typical of a drone video link rather than a Wi-Fi channel.
        val videoWidth = t.bwMHz in VIDEO_MIN_MHZ..VIDEO_MAX_MHZ
        val wifiWidth = t.bwMHz > VIDEO_MAX_MHZ
        // Not Wi-Fi, judged by behaviour rather than by frequency. Wi-Fi
        // carries 20/40/80 MHz of OFDM in bursts; it is never a steady carrier
        // 4-15 MHz wide. In 2.4 GHz this is the only discriminator that works,
        // because the 13 channels blanket the band and nothing is off-grid.
        val notWifiLike = videoWidth && steady

        return when {
            // An analog FPV channel carrying a persistent signal of video width.
            onFpv && videoWidth && persistent -> SignalClass.FPV_VIDEO
            // Video-width and always there, clear of every Wi-Fi channel.
            persistent && videoWidth && offGrid -> SignalClass.VIDEO_OFF_GRID
            // Or on a Wi-Fi frequency but behaving nothing like Wi-Fi.
            persistent && notWifiLike -> SignalClass.VIDEO_OFF_GRID
            // A genuinely steady carrier, held for long enough to prove it.
            persistent && steady && offGrid -> SignalClass.VIDEO_OFF_GRID
            // Wide or steady and persistent, but the evidence stops short.
            persistent && (videoWidth || steady) -> SignalClass.VIDEO_LINK
            // Wi-Fi width on a Wi-Fi channel, coming and going: Wi-Fi.
            onAnyWifi && wifiWidth -> SignalClass.WIFI_LIKE
            onAnyWifi -> SignalClass.WIFI_LIKE
            else -> SignalClass.WIDE_BURSTY
        }
    }

    private fun snapshot(t: TrackState) = Track(
        id = t.id,
        centerMHz = t.centerMHz,
        bandwidthMHz = t.bwMHz,
        peakDb = t.peakDb,
        excessDb = t.peakExcess,
        presence = t.presence(),
        burstiness = t.peakExcess - t.avgExcess,
        steadinessDb = kotlin.math.sqrt(t.avgVar.toDouble()).toFloat(),
        cls = t.cls,
        confirmed = t.confirmed,
        firstSeenMs = t.firstSeen,
        lastSeenMs = t.lastSeen,
        score = t.score,
    )

    private fun median(a: FloatArray): Float {
        if (a.isEmpty()) return -100f
        if (sorted.size != a.size) sorted = FloatArray(a.size)
        a.copyInto(sorted)
        sorted.sort()
        return sorted[sorted.size / 2]
    }

    companion object {
        /** At or above this width a signal is treated as a video-style carrier. */
        const val WIDE_MHZ = 4.0

        /**
         * Fewest hit bins a cluster must have to be believed at all.
         *
         * 8 bins is 312 kHz. Measured on pure noise, surviving clusters reach
         * 7 bins (0.27 MHz), while the narrowest real link a drone uses is
         * FlySky AFHDS at 500 kHz (13 bins); ExpressLRS is 800 kHz (20),
         * FrSky 1.5 MHz (38), Bluetooth 1 MHz (25) and analog video 7 MHz
         * (180). So this sits above every noise cluster and below every real
         * signal. It costs sensitivity only for a transmitter so weak that
         * fewer than 8 of its bins clear the threshold, which cannot be told
         * from noise anyway.
         */
        /**
         * Narrowest cluster worth calling a signal, as a WIDTH not a bin count.
         *
         * This was MIN_CLUSTER_BINS = 8, which at the original 39.06 kHz bins
         * meant 312.5 kHz. Expressed in bins it silently tracks the sample
         * rate: halving the rate halves the bin width and so halved the
         * guard, which is precisely the mechanism behind the 22 phantom
         * RC contacts in the first field logs. Held as a frequency width it
         * stays 312.5 kHz whatever the receiver is configured for.
         */
        const val MIN_CLUSTER_KHZ = 312.5

        /** Gap bridged inside one tight run (bins). */
        const val FINE_GAP_BINS = 2

        /** Neighbouring runs closer than this may be merged into one signal. */
        const val MERGE_GAP_MHZ = 1.5

        /** A merged envelope is one signal only if this fraction of it is occupied. */
        const val MIN_FILL = 0.25f

        /** Peak-minus-average excess below which a signal counts as continuous. */
        const val CONTINUOUS_BURST_DB = -2.5f

        /** Level wobble (dB) below which a signal counts as steady. */
        const val STEADY_DB = 1.5f

        /** Width range that looks like a drone video link rather than Wi-Fi. */
        const val VIDEO_MIN_MHZ = 4.0
        const val VIDEO_MAX_MHZ = 15.0

        /** How close to an analog FPV channel centre still counts as on it. */
        const val FPV_TOL_MHZ = 3.5

        const val TRACK_TIMEOUT_MS = 3000L
        const val HOP_WINDOW_MS = 2000L

        /**
         * A burst must be at least this wide to count as a control-link hop.
         *
         * Without it, pure noise alone produced a CONFIRMED "RC-CONTROL" at
         * score 78 - a full ALERT on an empty band - in both 2.4 and 5.8 GHz,
         * because noise spikes scatter across the band and the estimator
         * counted them as 20-plus hopping channels. The phantom bursts measured
         * 0.12-0.27 MHz; every real control link is 0.5 MHz or wider.
         */
        const val HOP_MIN_MHZ = 0.35

        /** Hop score at or above which the control link is reported as a signal. */
        const val RC_MIN_SCORE = 30

        /** Fixed id for the synthetic hopping track. */
        const val RC_TRACK_ID = -1
        private const val MAX_TRACKS = 60

        /** Start a track at 2 dB of assumed wobble so steadiness must be proven. */
        const val INITIAL_VAR = 4f

        /** Frames a signal must actually be seen in before it counts as persistent. */
        const val MIN_PERSIST_FRAMES = 6

        /** And the span of time it must cover, so a burst train cannot qualify. */
        const val MIN_PERSIST_MS = 400L
    }
}
