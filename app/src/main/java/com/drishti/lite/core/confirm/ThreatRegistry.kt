package com.drishti.lite.core.confirm

import java.util.Locale
import kotlin.math.abs

/**
 * The only list of threats the operator sees: drones and RC controllers.
 *
 * Port of the Pi project's drone_registry life cycle. Every threat enters
 * here from a confirmer - never from raw sweep energy - and then lives
 * through ACTIVE -> COASTING -> LOST, so a target that drops out of one
 * look does not vanish and reappear (the flicker the field tests showed).
 *
 *   ACTIVE    evidence within the last coast period
 *   COASTING  no fresh evidence, still counted, shown dimmed
 *   LOST      gone; not counted; removed after a short grace
 *
 * Patience differs by evidence because the evidence arrives at different
 * rates: an RC dwell or video look comes every few seconds, while Android
 * lets an app refresh the Wi-Fi scan only four times in two minutes.
 */
class ThreatRegistry {

    enum class Role { DRONE, RC }
    enum class Source { WIFI, REMOTE_ID, FPV, RC_LINK, DRONEID, DIGITAL_VIDEO }
    enum class Life { ACTIVE, COASTING, LOST }

    data class Threat(
        val id: String,
        val role: Role,
        val source: Source,
        /** What it is: network name, model, protocol, "Analog FPV video". */
        val name: String,
        val freqMHz: Double,
        /** One line of supporting detail for the row and the popup. */
        val detail: String,
        val firstMs: Long,
        val lastMs: Long,
        val life: Life,
        val key: String,
    )

    sealed class Event {
        data class New(val threat: Threat) : Event()
        data class Lost(val threat: Threat) : Event()
    }

    private class Entry(var t: Threat)

    private val entries = LinkedHashMap<String, Entry>()
    /** IDs of threats that went LOST, kept REACQUIRE_MS so a returning one keeps its name. */
    private val lostIds = HashMap<String, Pair<String, Long>>()
    private var droneSeq = 0
    private var rcSeq = 0
    private val pending = ArrayList<Event>()

    /** Evidence for a threat. Returns its current snapshot. */
    fun observe(
        key: String,
        role: Role,
        source: Source,
        name: String,
        freqMHz: Double,
        detail: String,
        now: Long,
    ): Threat {
        val e = entries[key]
        if (e == null || e.t.life == Life.LOST) {
            val remembered = lostIds.remove(key)?.takeIf { now - it.second <= REACQUIRE_MS }?.first
            val id = (if (e != null && e.t.life == Life.LOST) e.t.id else null) ?: remembered ?: nextId(role)
            val t = Threat(id, role, source, name, freqMHz, detail, now, now, Life.ACTIVE, key)
            entries[key] = Entry(t)
            pending += Event.New(t)
            return t
        }
        e.t = e.t.copy(name = name, freqMHz = freqMHz, detail = detail, lastMs = now, life = Life.ACTIVE, source = source)
        return e.t
    }

    /**
     * Fresh evidence for a threat that already exists and is not LOST; never
     * creates one. Used for corroboration that is too weak to raise a threat
     * on its own but is enough to say a confirmed one is still there.
     */
    fun refresh(key: String, now: Long): Boolean {
        val e = entries[key] ?: return false
        if (e.t.life == Life.LOST) return false
        e.t = e.t.copy(lastMs = maxOf(e.t.lastMs, now), life = Life.ACTIVE)
        return true
    }

    /** Advance every life cycle. Returns new/lost events since the last call. */
    fun tick(now: Long): List<Event> {
        val gone = ArrayList<String>()
        for ((k, e) in entries) {
            val silent = now - e.t.lastMs
            val (coast, lost) = patience(e.t.source)
            val next = when {
                silent >= lost -> Life.LOST
                silent >= coast -> Life.COASTING
                else -> Life.ACTIVE
            }
            if (next != e.t.life) {
                e.t = e.t.copy(life = next)
                if (next == Life.LOST) {
                    pending += Event.Lost(e.t)
                    lostIds[k] = e.t.id to now
                }
            }
            if (e.t.life == Life.LOST && silent >= lost + ARCHIVE_MS) gone += k
        }
        gone.forEach { entries.remove(it) }
        lostIds.entries.removeAll { now - it.value.second > REACQUIRE_MS }
        val out = ArrayList(pending)
        pending.clear()
        return out
    }

    /** End a threat now (e.g. its confirmer judged it gone). */
    fun drop(key: String, now: Long) {
        val e = entries[key] ?: return
        if (e.t.life != Life.LOST) {
            e.t = e.t.copy(life = Life.LOST, lastMs = minOf(e.t.lastMs, now))
            pending += Event.Lost(e.t)
        }
    }

    /** Threats counted on screen: ACTIVE and COASTING, drones first, newest first. */
    fun live(): List<Threat> = entries.values.map { it.t }.filter { it.life != Life.LOST }
        .sortedWith(compareBy<Threat>({ it.role.ordinal }, { -it.firstMs }))

    fun counts(): Pair<Int, Int> {
        val l = live()
        return l.count { it.role == Role.DRONE } to l.count { it.role == Role.RC }
    }

    fun keys(): Set<String> = entries.keys.toSet()

    private fun nextId(role: Role) = when (role) {
        Role.DRONE -> "DRN-%02d".format(Locale.US, ++droneSeq)
        Role.RC -> "RC-%02d".format(Locale.US, ++rcSeq)
    }

    companion object {
        const val ARCHIVE_MS = 8_000L
        const val REACQUIRE_MS = 60_000L

        fun patience(s: Source): Pair<Long, Long> = when (s) {
            // At least the confirmer's own 60 s keep-alive, as on the Pi: a
            // shorter patience dropped a controller that was still on, wiped
            // its evidence, and made it re-earn 2-3 minutes of confirmation.
            Source.RC_LINK -> 30_000L to 75_000L
            Source.FPV -> 20_000L to 40_000L
            Source.REMOTE_ID -> 15_000L to 30_000L
            // Android scans at most 4 times in 2 minutes, so a network can
            // legitimately go 30 s without a fresh sighting.
            Source.WIFI -> 45_000L to 75_000L
            // Beacons are re-found only when the hunt is on the drone's
            // current centre, so gaps of 30-60 s are normal while it hops.
            Source.DRONEID -> 45_000L to 90_000L
            Source.DIGITAL_VIDEO -> 30_000L to 60_000L
        }

        /** "Wi-Fi channel 153" for 5765 MHz, "channel 6" for 2437. */
        fun wifiChannel(freqMHz: Double): Int? = when {
            freqMHz in 2412.0..2472.0 -> ((freqMHz - 2412.0) / 5.0).toInt() + 1
            abs(freqMHz - 2484.0) < 1 -> 14
            freqMHz in 5000.0..5900.0 -> ((freqMHz - 5000.0) / 5.0).toInt()
            else -> null
        }
    }
}
