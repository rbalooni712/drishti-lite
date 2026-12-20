package com.drishti.lite.core

/**
 * When the siren sounds. Pure logic, no Android, so it is tested on the host.
 *
 *  - Sounds while any live threat (ACTIVE or COASTING) has not been
 *    acknowledged and the operator has not silenced alarms.
 *  - ACKNOWLEDGE covers the threats on screen at that moment. A threat that
 *    was not there then - a second drone, a new controller - starts it again.
 *  - SILENCE mutes everything until it runs out, new threats included; they
 *    still pop up and are counted.
 *  - A threat that is LOST is forgotten, acknowledgement and all, so if it
 *    comes back later it alarms again. When nothing is live the siren stops
 *    on its own.
 */
class SirenPolicy {
    private val acked = HashSet<String>()
    var silencedUntilMs = 0L
        private set

    /** Acknowledge every threat currently live. */
    fun acknowledge(liveIds: Collection<String>) { acked += liveIds }

    fun silence(now: Long, forMs: Long) { silencedUntilMs = now + forMs }

    fun resume() { silencedUntilMs = 0L }

    fun silenced(now: Long) = now < silencedUntilMs

    /** Threats live and not yet acknowledged. Forgets threats no longer live. */
    fun unacknowledged(liveIds: Collection<String>): List<String> {
        acked.retainAll(liveIds.toSet())
        return liveIds.filter { it !in acked }
    }

    /** Should the siren be sounding right now? */
    fun shouldSound(liveIds: Collection<String>, now: Long, enabled: Boolean): Boolean {
        val pending = unacknowledged(liveIds)
        return enabled && pending.isNotEmpty() && !silenced(now)
    }

    companion object {
        const val SILENCE_MS = 5 * 60_000L
    }
}
