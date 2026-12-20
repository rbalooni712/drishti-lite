package com.drishti.lite.core

/**
 * Decides what the headline banner is allowed to say.
 *
 * Kept apart from ScanState, and free of any Android type, so the rule can be
 * tested on every push rather than only on a phone.
 *
 * The problem it solves: the detector's score is a measure of how unusual the
 * band looks, and ordinary 2.4 GHz traffic in any building pushes it past the
 * WATCH and WARNING thresholds. The banner read from that score directly, so
 * the app showed a warning the moment it opened, with nothing in the sky. A
 * warning that is always on is not a warning - it teaches the operator to
 * ignore the one that matters.
 */
object AlarmLevel {

    /**
     * Classes that mean an aircraft ON THEIR OWN.
     *
     * Read the detector's own descriptions and the list writes itself:
     *
     *   FPV_VIDEO       "Video transmitter on an FPV channel - likely drone"
     *   VIDEO_OFF_GRID  "Continuous wideband link, NOT Wi-Fi-like - likely drone video"
     *   VIDEO_LINK      "Continuous wideband link on a Wi-Fi channel -
     *                    drone video OR BUSY WI-FI"
     *   RC_CONTROL      "Fast frequency hopping - RC controller link
     *                    OR BLUETOOTH"
     *
     * The two that carry an "or <something ordinary>" are the two that cannot
     * tell a drone from the radio traffic in any occupied building. Both used
     * to raise an alarm here, which is why the app warned the moment it opened
     * with nothing in the sky: a busy 2.4 GHz channel is VIDEO_LINK, and any
     * phone with Bluetooth on is RC_CONTROL.
     *
     * So only the two unambiguous classes raise by themselves.
     */
    val AIRCRAFT_CLASSES = setOf(
        SignalClass.FPV_VIDEO,
        SignalClass.VIDEO_OFF_GRID,
    )

    /**
     * Classes that mean an aircraft only in company.
     *
     * A hopping narrowband signal is a controller or it is Bluetooth, and
     * nothing in the spectrum separates them. But a controller transmitting
     * while a drone's video is also on the air is a controller: the pair is
     * evidence that neither is alone. So RC_CONTROL raises only alongside one
     * of the classes above, and otherwise stays in the contact list without
     * interrupting anyone.
     */
    val CORROBORATED_CLASSES = setOf(SignalClass.RC_CONTROL)

    /**
     * The tracks worth interrupting the operator for.
     *
     * Used by the banner AND by the popup AND by the notification, so the
     * three cannot drift apart - which they have done twice already.
     */
    fun alarming(tracks: List<Track>): List<Track> {
        val confirmed = tracks.filter { it.confirmed }
        val aircraft = confirmed.filter { it.cls in AIRCRAFT_CLASSES }
        if (aircraft.isEmpty()) return listOfNotNull(strongRc(confirmed))
        return aircraft + confirmed.filter { it.cls in CORROBORATED_CLASSES }
    }

    /**
     * Hop score at which a hopping link counts as a controller ON ITS OWN:
     * 70 means at least 14 distinct 1 MHz channels inside the hop window.
     *
     * Bluetooth LE advertising - every phone, watch and earbud - uses only
     * three channels, 2402, 2426 and 2480 MHz, so it cannot reach 14. The
     * field log of 15 Dec showed exactly that: the weak "RC" rows sat on those
     * three channels, while a real hopper reached score 70 and was silenced
     * by the old "RC only in company" rule. What can still reach 14 is classic
     * Bluetooth streaming audio, so the wording says so.
     */
    const val STRONG_RC_SCORE = 70

    /** The detector's hop track, when it is spread wide enough to be a controller. */
    fun strongRc(tracks: List<Track>): Track? = tracks.firstOrNull {
        it.confirmed && it.cls == SignalClass.RC_CONTROL &&
            it.id == Detector.RC_TRACK_ID && it.score >= STRONG_RC_SCORE
    }

    /**
     * @param threat     the detector's own level, from the score.
     * @param tracks     this frame's tracks.
     * @param namedCount how many receptions reached the detection threshold:
     *                   a decoded aircraft, registered hardware, or a network
     *                   that named itself as a drone.
     */
    fun of(threat: Threat, tracks: List<Track>, namedCount: Int): Threat {
        val flying = alarming(tracks).isNotEmpty()
        if (!flying && namedCount == 0) return Threat.CLEAR
        // A radio heard a drone by name but the sweep has not classified
        // anything: still worth raising, so give it a floor.
        return if (threat == Threat.CLEAR) Threat.WARNING else threat
    }
}
