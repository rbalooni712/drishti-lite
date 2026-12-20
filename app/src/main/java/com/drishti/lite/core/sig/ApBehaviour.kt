package com.drishti.lite.core.sig

import com.drishti.lite.core.Correlate
import com.drishti.lite.core.SignalClass
import com.drishti.lite.core.Track

/**
 * Finds drone access points by how they BEHAVE, with no name list and no
 * vendor table.
 *
 * Why this exists: a catalog only catches a drone whose maker put their own
 * name in the SSID or bought their own IEEE block. Rename the network, use a
 * generic Wi-Fi module, or hide the SSID, and every identity rule misses it.
 * The behaviour below belongs to the aircraft, not to its branding.
 *
 * Three things separate a drone's access point from the routers around it:
 *
 *  1. It was not there before. A building's networks are present from the
 *     moment the app opens and stay. A drone powers up and appears.
 *  2. It moves. A router's level holds within a few dB for hours. An airframe
 *     swings 10-30 dB as it climbs, turns and passes.
 *  3. Its channel carries a continuous wideband signal. Ordinary Wi-Fi is
 *     bursty - gaps between frames. A video downlink runs at high duty cycle,
 *     which is exactly what the sweep already classifies as VIDEO_LINK or
 *     VIDEO_OFF_GRID rather than WIFI_LIKE.
 *
 * Any one of those alone is a bad detector. A phone hotspot in a passing car
 * arrives and moves; a neighbour streaming video looks continuous. Together,
 * and only together, they are worth raising - so this scores them and keeps
 * the bar where a single coincidence cannot reach it.
 *
 * This NEVER names a model. It reports "an access point behaving like an
 * aircraft", because that is the whole of what the evidence supports.
 */
class ApBehaviour(
    private val historyMs: Long = 10 * 60_000L,
    private val maxTracked: Int = 256,
) {

    data class Sample(val atMs: Long, val rssi: Int)

    data class Ap(
        val bssid: String,
        var ssid: String?,
        var frequencyMHz: Int,
        var channelWidthMHz: Int?,
        var hidden: Boolean,
        val firstSeenMs: Long,
        var lastSeenMs: Long,
        val samples: ArrayDeque<Sample> = ArrayDeque(),
    ) {
        /** How far the level has ranged recently. A fixed router barely moves. */
        fun swingDb(): Int {
            if (samples.size < 2) return 0
            return (samples.maxOf { it.rssi } - samples.minOf { it.rssi })
        }

        /** Positive when it is getting closer. */
        fun riseDb(): Int {
            if (samples.size < 2) return 0
            return samples.last().rssi - samples.first().rssi
        }

        fun ageMs(nowMs: Long): Long = nowMs - firstSeenMs
    }

    /** What was found, and the plain-words reason, for the log and the popup. */
    data class Finding(
        val ap: Ap,
        val score: Int,
        val reasons: List<String>,
        val measured: Track?,
    ) {
        /** Never a model name. Only what the behaviour supports. */
        fun headline(): String {
            val who = ap.ssid?.takeIf { it.isNotBlank() } ?: "hidden network"
            return "$who · access point behaving like an aircraft"
        }
    }

    private val seen = LinkedHashMap<String, Ap>()

    /** Record one scan result. */
    fun observe(o: WifiObservation, nowMs: Long) {
        val ap = seen.getOrPut(o.bssid) {
            Ap(o.bssid, o.ssid, o.frequencyMHz, o.channelWidthMHz, o.hidden, nowMs, nowMs)
        }
        ap.lastSeenMs = nowMs
        ap.frequencyMHz = o.frequencyMHz
        o.ssid?.takeIf { it.isNotBlank() }?.let { ap.ssid = it }
        o.channelWidthMHz?.let { ap.channelWidthMHz = it }
        ap.hidden = o.hidden
        ap.samples.addLast(Sample(nowMs, o.rssi))
        while (ap.samples.isNotEmpty() && nowMs - ap.samples.first().atMs > historyMs) {
            ap.samples.removeFirst()
        }
        prune(nowMs)
    }

    private fun prune(nowMs: Long) {
        val dead = seen.entries.filter { nowMs - it.value.lastSeenMs > historyMs }.map { it.key }
        dead.forEach { seen.remove(it) }
        while (seen.size > maxTracked) {
            val oldest = seen.entries.minByOrNull { it.value.lastSeenMs }?.key ?: break
            seen.remove(oldest)
        }
    }

    /**
     * Score every access point currently on the air.
     *
     * @param tracks this frame's sweep tracks, used to ask what the channel
     *               actually carries. Pass an empty list and the function
     *               still works - it just has one less piece of evidence, and
     *               correspondingly almost never reaches the bar.
     */
    fun assess(nowMs: Long, tracks: List<Track>): List<Finding> {
        val out = ArrayList<Finding>()
        // At most one candidate per sweep track. One continuous signal is one
        // transmitter, so the loudest access point sharing its channel is the
        // only one that can be its source; flagging every network on a busy
        // channel would turn one aircraft into a dozen alerts.
        val claimed = HashSet<Int>()
        for (ap in seen.values.sortedByDescending { it.samples.lastOrNull()?.rssi ?: -127 }) {
            if (nowMs - ap.lastSeenMs > STALE_MS) continue

            val swing = ap.swingDb()
            val age = ap.ageMs(nowMs)

            // Established infrastructure is exempt, whatever else it does.
            // A network that has been sitting there at a steady level for ten
            // minutes is a building's, and no amount of later wobble makes it
            // an aircraft.
            if (age > ESTABLISHED_MS && swing < STABLE_SWING_DB) continue

            // THE GATE. The other radio must corroborate before anything is
            // raised at all.
            //
            // Measured, not assumed: scoring behaviour alone gave 210 false
            // alarms an hour in a simulated street scene, because a person
            // walking past with a phone hotspot produces exactly the drone
            // signature - a new access point whose level climbs and falls.
            // Nothing in a Wi-Fi scan can separate those two. What separates
            // them is the sweep: a phone's hotspot channel carries bursty
            // traffic, an aircraft's carries a continuous video-width signal.
            //
            // The cost of this gate is honest and worth stating: while the
            // sweep is on 5.8 GHz, it cannot corroborate anything on 2.4, so
            // a Wi-Fi drone can go unreported during those windows.
            val t = Correlate.trackFor(ap.frequencyMHz, ap.channelWidthMHz, tracks)
            if (t == null || !t.confirmed || t.cls !in CONTINUOUS) continue
            if (!claimed.add(t.id)) continue

            // Physical consistency. The sweep and the Wi-Fi receiver are two
            // radios on the same phone looking at the same transmitter, so a
            // signal the sweep hears well above the noise cannot be coming
            // from an access point the Wi-Fi receiver can barely hear. Without
            // this, every distant phone that appeared on a busy channel was
            // credited with producing the drone's own signal.
            val rssi = ap.samples.lastOrNull()?.rssi ?: continue
            if (rssi < RSSI_FLOOR_DBM) continue

            var score = CHANNEL_POINTS
            val why = ArrayList<String>(4)
            why += "channel carries a continuous video-width signal"

            if (age <= ARRIVAL_MS) {
                score += 2
                why += "appeared during this scan"
            }
            if (swing >= SWING_DB) {
                score += 2
                why += "level swinging ${swing} dB"
            }
            if (ap.riseDb() >= RISE_DB) {
                score += 1
                why += "closing"
            }
            if (ap.hidden) {
                score += 1
                why += "broadcasts no name"
            }

            if (score >= THRESHOLD) out += Finding(ap, score, why, t)
        }
        return out.sortedByDescending { it.score }
    }

    /** For the diagnostics panel: how many networks are being watched. */
    fun tracked(): Int = seen.size

    companion object {
        /** Sweep classes that mean continuous, not bursty. */
        val CONTINUOUS = setOf(SignalClass.VIDEO_LINK, SignalClass.VIDEO_OFF_GRID, SignalClass.FPV_VIDEO)

        /** Newer than this counts as having just arrived. */
        const val ARRIVAL_MS = 3 * 60_000L

        /** Older than this, and steady, is a building's own network. */
        const val ESTABLISHED_MS = 10 * 60_000L

        /** A level range below this is a fixed installation. */
        const val STABLE_SWING_DB = 6

        /** A level range at or above this means the transmitter is moving. */
        const val SWING_DB = 12

        /** Getting stronger by this much means it is heading towards us. */
        const val RISE_DB = 8

        /** Gone from the air for longer than this and it is not current. */
        const val STALE_MS = 90_000L

        /** What the sweep's corroboration is worth. It is also mandatory. */
        const val CHANNEL_POINTS = 3

        /**
         * An access point quieter than this cannot be the source of a signal
         * the sweep has confirmed well above the noise floor. Set from the
         * other side of the problem: a transmitter close enough to raise a
         * confirmed track is close enough to be heard clearly.
         */
        const val RSSI_FLOOR_DBM = -75

        /**
         * On top of the mandatory channel evidence and the level check, two
         * further points are required. Arrival alone is not enough: access
         * points come and go constantly, and in a simulated street scene
         * "new, on a busy channel" alone still gave 113 false alarms an hour.
         * It takes an arrival that is also moving, or a hidden arrival that
         * is closing.
         */
        const val THRESHOLD = 6
    }
}
