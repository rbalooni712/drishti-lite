package com.drishti.lite.core

/**
 * Links an identity to a measurement.
 *
 * The two halves of this system see different things. The sweep measures a
 * signal and cannot name it; the Remote ID and Wi-Fi layers name a radio and
 * cannot measure it. Neither alone can say "that signal is that drone".
 *
 * When a drone's channel falls inside a track the sweep is holding, the two are
 * almost certainly the same emitter, and then the identity can legitimately be
 * reported with the sweep's own measurement beside it - frequency, occupied
 * bandwidth, level above the noise floor. That is the honest version of showing
 * a Wi-Fi find as a 2.4 GHz detection: the sweep really did detect it, and the
 * link is stated rather than assumed.
 *
 * When no track overlaps, that is reported too, and it means something useful:
 * the drone is close enough for its beacon to reach us while its video link is
 * quiet, idle, or on a band we are not sweeping.
 */
object Correlate {

    /** Overlap allowed beyond the stated edges, for tuning and measurement slop. */
    private const val EDGE_TOLERANCE_MHZ = 2.0

    /**
     * The sweep track that overlaps a radio's channel, strongest first.
     *
     * [channelMHz] is the channel centre the beacon reported; [widthMHz] its
     * occupied width, when the beacon said. With no width, a nominal 20 MHz
     * Wi-Fi channel is assumed, which is what a drone in Wi-Fi mode uses.
     */
    fun trackFor(channelMHz: Int?, widthMHz: Int?, tracks: List<Track>): Track? {
        if (channelMHz == null) return null
        val half = (widthMHz ?: DEFAULT_WIFI_WIDTH_MHZ) / 2.0 + EDGE_TOLERANCE_MHZ
        val lo = channelMHz - half
        val hi = channelMHz + half
        return tracks
            .filter { it.confirmed }
            .filter { t ->
                val tHalf = t.bandwidthMHz / 2.0
                t.centerMHz + tHalf >= lo && t.centerMHz - tHalf <= hi
            }
            .maxByOrNull { it.excessDb }
    }

    /** A measurement line for the popup, from the sweep when it has one. */
    fun measurementLine(track: Track?, channelMHz: Int?, widthMHz: Int?): String = when {
        track != null ->
            "%.1f MHz · %.1f MHz wide · +%.0f dB".format(
                track.centerMHz, track.bandwidthMHz, track.excessDb,
            )

        channelMHz != null ->
            "$channelMHz MHz" + (widthMHz?.let { " · $it MHz channel" } ?: "") +
                " · no RF signature in the sweep"

        else -> "frequency not known"
    }

    /** 20 MHz, the channel a drone in Wi-Fi mode occupies. */
    const val DEFAULT_WIFI_WIDTH_MHZ = 20
}
