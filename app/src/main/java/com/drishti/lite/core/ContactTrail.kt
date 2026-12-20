package com.drishti.lite.core

/**
 * A short history of what one contact has been doing.
 *
 * The waterfall shows the whole band over time; this shows one emitter over
 * time. Opened from a detection, it answers the questions a single reading
 * cannot: is it getting closer, is its bandwidth steady, has it been there the
 * whole while or is it coming and going.
 *
 * Sampled at the slow path's rate rather than the sweep's, so following a
 * contact costs nothing that the waterfall needs. Pure Kotlin, no Android
 * types, so it is testable without a radio.
 */
class ContactTrail(
    /** Samples kept per contact. At 2 Hz, 120 is a minute of history. */
    private val capacity: Int = 120,
    /** Contacts remembered at once. */
    private val maxContacts: Int = 24,
) {
    /** One reading. */
    data class Sample(
        val atMs: Long,
        val excessDb: Float,
        val peakDb: Float,
        val bandwidthMHz: Double,
        val centreMHz: Double,
        /** Range in metres when an identity supplied a position. */
        val distanceM: Double?,
    )

    private val trails = LinkedHashMap<String, ArrayDeque<Sample>>()

    /** Records one reading for [key]. */
    fun record(key: String, s: Sample) {
        val q = trails.getOrPut(key) { ArrayDeque(capacity) }
        q.addLast(s)
        while (q.size > capacity) q.removeFirst()
        if (trails.size > maxContacts) {
            // Drop whichever trail has gone quiet longest.
            val stalest = trails.entries.minByOrNull { it.value.lastOrNull()?.atMs ?: 0L }
            if (stalest != null && stalest.key != key) trails.remove(stalest.key)
        }
    }

    /** The readings for one contact, oldest first. */
    fun samples(key: String): List<Sample> = trails[key]?.toList() ?: emptyList()

    /** True when this contact has enough history to be worth drawing. */
    fun has(key: String): Boolean = (trails[key]?.size ?: 0) >= 2

    /**
     * Whether the contact is closing, opening or holding.
     *
     * Judged on level rather than distance, because level is available for
     * every contact while a position is not. A signal that is strengthening is
     * usually approaching - but not always, so the wording stays cautious and
     * the figure behind it is shown alongside.
     */
    fun trend(key: String): Trend {
        val s = trails[key] ?: return Trend.UNKNOWN
        if (s.size < 6) return Trend.UNKNOWN
        val half = s.size / 2
        val older = s.take(half).map { it.excessDb }.average()
        val newer = s.drop(half).map { it.excessDb }.average()
        val delta = newer - older
        return when {
            delta >= TREND_DB -> Trend.STRENGTHENING
            delta <= -TREND_DB -> Trend.WEAKENING
            else -> Trend.STEADY
        }
    }

    /** Change in level between the first and second half of the trail, in dB. */
    fun trendDb(key: String): Float {
        val s = trails[key] ?: return 0f
        if (s.size < 6) return 0f
        val half = s.size / 2
        return (s.drop(half).map { it.excessDb }.average() -
            s.take(half).map { it.excessDb }.average()).toFloat()
    }

    fun clear() = trails.clear()

    enum class Trend(val label: String) {
        STRENGTHENING("strengthening"),
        STEADY("holding"),
        WEAKENING("weakening"),
        UNKNOWN("too brief to say"),
    }

    companion object {
        /** Level change counted as a real trend rather than wobble. */
        const val TREND_DB = 3.0

        /** The key a track is trailed under: the same one the bus uses. */
        fun keyOf(track: Track): String =
            "rf:" + track.cls.short + ":" + track.centerMHz.toInt()
    }
}
