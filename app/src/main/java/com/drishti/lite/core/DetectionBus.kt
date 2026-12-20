package com.drishti.lite.core

/**
 * Where all three engines put what they found.
 *
 * Two jobs beyond holding a list. It suppresses duplicates, because a Remote ID
 * aircraft re-broadcasts about once a second and a beacon repeats every scan -
 * without suppression the history would be thousands of identical rows and the
 * message counts would say nothing about real traffic. And it keeps a bounded
 * history, so a long watch cannot exhaust memory.
 *
 * Thread-safe: the SDR loop, the Bluetooth callback and the Wi-Fi callback all
 * arrive on different threads.
 */
class DetectionBus(
    /** Events kept for the history view. Oldest are dropped past this. */
    private val capacity: Int = 500,
    /** The same event re-seen inside this window is counted, not re-listed. */
    private val dedupeWindowMs: Long = 10_000,
) {
    /** One entry, with how many times it has been seen. */
    data class Entry(
        val event: DetectionEvent,
        val firstMs: Long,
        var lastMs: Long,
        var count: Int,
    )

    private val entries = ArrayDeque<Entry>()
    private val lastByKey = HashMap<String, Entry>()

    /**
     * Records an event. Returns true when it is new rather than a repeat,
     * which is what a caller should alert on.
     */
    fun emit(event: DetectionEvent): Boolean = synchronized(this) {
        val existing = lastByKey[event.key]
        if (existing != null && event.atMs - existing.lastMs <= dedupeWindowMs) {
            existing.lastMs = event.atMs
            existing.count++
            return false
        }
        val entry = Entry(event, event.atMs, event.atMs, 1)
        entries.addLast(entry)
        lastByKey[event.key] = entry
        while (entries.size > capacity) {
            val dropped = entries.removeFirst()
            if (lastByKey[dropped.event.key] === dropped) lastByKey.remove(dropped.event.key)
        }
        true
    }

    /** Everything still inside [withinMs], newest first. */
    fun recent(nowMs: Long, withinMs: Long = 60_000): List<Entry> = synchronized(this) {
        entries.filter { nowMs - it.lastMs <= withinMs }.sortedByDescending { it.lastMs }
    }

    /** The whole retained history, newest first. */
    fun history(): List<Entry> = synchronized(this) { entries.sortedByDescending { it.lastMs } }

    /**
     * Only what may honestly be called a detection.
     *
     * Observations are excluded by design: this is the list a person acts on,
     * and a name pattern or a bare radio signal does not belong in it.
     */
    fun detections(nowMs: Long, withinMs: Long = 60_000): List<Entry> =
        recent(nowMs, withinMs).filter { it.event.confidence.rank >= Confidence.PROBABLE.rank }

    fun clear() = synchronized(this) {
        entries.clear()
        lastByKey.clear()
    }

    val size: Int get() = synchronized(this) { entries.size }
}
