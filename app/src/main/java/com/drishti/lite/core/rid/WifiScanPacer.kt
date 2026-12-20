package com.drishti.lite.core.rid

/**
 * How often to ask Android for a fresh Wi-Fi scan.
 *
 * This matters more than it sounds. Beacon information elements - which carry
 * both ASTM Remote ID and DJI's DroneID - only appear in a scan result, and a
 * scan result only refreshes when something asks for one. An app that merely
 * registers a results callback and waits can sit for minutes with stale data,
 * or receive nothing at all, while its parsing code is perfectly correct.
 *
 * Android limits a foreground app to four scans in any two minutes. Asking
 * faster than that is not merely wasted: once the quota is spent, further
 * requests are refused until the window rolls, so an impatient app ends up
 * with *less* data than a patient one. Hence two paces:
 *
 *  - throttling on (the default): one scan every 31 seconds, which fits four
 *    into two minutes with a little room for jitter
 *  - throttling off (the user has turned it off in Developer Options): every
 *    8 seconds, which is about as fast as the radio will usefully go
 *
 * Kept as a pure function so the pacing can be tested without a radio.
 */
object WifiScanPacer {

    /** Android's quota: this many scans per [QUOTA_WINDOW_MS]. */
    const val QUOTA_SCANS = 4
    const val QUOTA_WINDOW_MS = 120_000L

    /** Pace that stays inside the quota, with margin for jitter. */
    const val THROTTLED_INTERVAL_MS = 31_000L

    /** Pace when the user has turned scan throttling off. */
    const val FAST_INTERVAL_MS = 8_000L

    /** The gap to leave between scan requests. */
    fun intervalMs(throttled: Boolean): Long =
        if (throttled) THROTTLED_INTERVAL_MS else FAST_INTERVAL_MS

    /**
     * Whether to ask for a scan now. [lastRequestMs] is null before the first
     * request, which always scans so the first reading arrives at once rather
     * than after a half-minute wait.
     *
     * Null rather than zero on purpose: zero would have to serve as both "never
     * asked" and a real timestamp, and a test that used it as a timestamp
     * promptly spent five scans out of a quota of four.
     */
    fun shouldScan(nowMs: Long, lastRequestMs: Long?, throttled: Boolean): Boolean {
        if (lastRequestMs == null) return true
        return nowMs - lastRequestMs >= intervalMs(throttled)
    }

    /**
     * What to tell the user about the pace, or null when there is nothing to say.
     *
     * Worth surfacing because the difference is large - 31 seconds against 8 -
     * and a drone crosses a lot of ground in half a minute.
     */
    fun advice(throttled: Boolean): String? =
        if (throttled) {
            "Wi-Fi scans are limited by Android to four every two minutes, so Wi-Fi " +
                "contacts refresh about every 31 seconds. Turning off \"Wi-Fi scan " +
                "throttling\" in Developer Options reduces that to 8 seconds."
        } else {
            null
        }
}
