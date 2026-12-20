import com.drishti.lite.core.AlarmLevel
import com.drishti.lite.core.Detector
import com.drishti.lite.core.SignalClass
import com.drishti.lite.core.Threat
import com.drishti.lite.core.Track

private var failures = 0
private fun check(ok: Boolean, what: String) {
    println((if (ok) "[PASS] " else "[FAIL] ") + what)
    if (!ok) failures++
}

private fun track(c: SignalClass, score: Int, confirmed: Boolean) = Track(
    id = 1, centerMHz = 2437.0, bandwidthMHz = 20.0, peakDb = -40f, excessDb = 30f,
    presence = 1f, burstiness = 3f, steadinessDb = 1f,
    cls = c, confirmed = confirmed, firstSeenMs = 0, lastSeenMs = 5_000, score = score,
)

fun main() {
    println("== banner gating: a warning only when something is actually up there ==")

    // ---- the exact signals from the field report, 14 Dec ------------------
    // Phone indoors, nothing flying. The app showed WARNING score 55, fired a
    // notification, and popped "DRONE VIDEO LINK DETECTED".
    run {
        val busyWifi = track(SignalClass.VIDEO_LINK, 55, true)        // 2454.8 MHz, 10 MHz wide
        val bluetooth = track(SignalClass.RC_CONTROL, 55, true)       // 2425.99 MHz, 0.7 MHz, hopping
        val scene = listOf(busyWifi, bluetooth)

        check(AlarmLevel.alarming(scene).isEmpty(),
            "0a: busy Wi-Fi + a Bluetooth-like hopper raise nothing")
        check(AlarmLevel.of(Threat.WARNING, scene, 0) == Threat.CLEAR,
            "0b: and the banner reads CLEAR, not WARNING score 55")
    }

    // ---- each ambiguous class alone ---------------------------------------
    check(
        AlarmLevel.of(Threat.WARNING, listOf(track(SignalClass.VIDEO_LINK, 60, true)), 0) == Threat.CLEAR,
        "1a: VIDEO_LINK alone is CLEAR - its own description says 'or busy Wi-Fi'",
    )
    check(
        AlarmLevel.of(Threat.WARNING, listOf(track(SignalClass.RC_CONTROL, 70, true)), 0) == Threat.CLEAR,
        "1b: RC_CONTROL alone is CLEAR - its own description says 'or Bluetooth'",
    )
    check(
        AlarmLevel.of(Threat.WARNING, listOf(track(SignalClass.WIFI_LIKE, 60, true)), 0) == Threat.CLEAR,
        "1c: Wi-Fi-like traffic is CLEAR",
    )
    check(
        AlarmLevel.of(Threat.WATCH, listOf(track(SignalClass.WIDE_BURSTY, 35, true)), 0) == Threat.CLEAR,
        "1d: a bursty non-drone signal is CLEAR",
    )
    check(AlarmLevel.of(Threat.CLEAR, emptyList(), 0) == Threat.CLEAR, "1e: an empty band is CLEAR")

    // ---- what must still get through --------------------------------------
    check(
        AlarmLevel.of(Threat.ALERT, listOf(track(SignalClass.FPV_VIDEO, 88, true)), 0) == Threat.ALERT,
        "2a: a confirmed FPV video link still raises - this path is field-proven",
    )
    check(
        AlarmLevel.of(Threat.WARNING, listOf(track(SignalClass.VIDEO_OFF_GRID, 75, true)), 0) == Threat.WARNING,
        "2b: an off-grid video link still raises - 'not Wi-Fi-like' is unambiguous",
    )

    // ---- RC in company ----------------------------------------------------
    run {
        val withDrone = listOf(
            track(SignalClass.VIDEO_OFF_GRID, 75, true),
            track(SignalClass.RC_CONTROL, 70, true),
        )
        check(AlarmLevel.alarming(withDrone).size == 2,
            "3a: an RC link beside a drone's video counts, both of them")
        check(AlarmLevel.of(Threat.WARNING, withDrone, 0) == Threat.WARNING,
            "3b: and the pair raises")
    }

    // ---- a named network still raises on its own --------------------------
    check(
        AlarmLevel.of(Threat.CLEAR, emptyList(), 1) == Threat.WARNING,
        "4a: a drone named over the air raises with no sweep support at all",
    )
    check(
        AlarmLevel.of(Threat.CLEAR, listOf(track(SignalClass.VIDEO_LINK, 60, true)), 1) == Threat.WARNING,
        "4b: and does so even in the middle of busy Wi-Fi",
    )

    // ---- unconfirmed is not evidence --------------------------------------
    check(
        AlarmLevel.of(Threat.WATCH, listOf(track(SignalClass.FPV_VIDEO, 30, false)), 0) == Threat.CLEAR,
        "5a: an unconfirmed drone-class track does not raise on its own",
    )

    // ---- dual radio: the pairing a single alternating radio cannot see ----
    run {
        // Two HackRFs on a powered hub, one per band, measured the same tick.
        // The RC link is on 2.4, the video downlink on 5.8 - the signature of
        // one aircraft, and only observable when both bands are live at once.
        val rc24 = track(SignalClass.RC_CONTROL, 62, true)
        val video58 = track(SignalClass.VIDEO_OFF_GRID, 74, true)
        val both = listOf(rc24, video58)
        check(AlarmLevel.alarming(both).size == 2,
            "6a: an RC link on 2.4 beside video on 5.8 counts as one aircraft, both parts")
        check(AlarmLevel.of(Threat.WARNING, both, 0) == Threat.WARNING,
            "6b: and it raises")

        // The same RC link alone - which is all a single radio sees while it
        // is dwelling on 2.4 - must still stay quiet, because it is
        // indistinguishable from Bluetooth.
        check(AlarmLevel.alarming(listOf(rc24)).isEmpty(),
            "6c: the same RC link alone still raises nothing")

        // And busy Wi-Fi on 2.4 must not be promoted just because the other
        // radio happens to see something on 5.8 that is also ambiguous.
        val ambiguousPair = listOf(
            track(SignalClass.VIDEO_LINK, 60, true),
            track(SignalClass.RC_CONTROL, 58, true),
        )
        check(AlarmLevel.alarming(ambiguousPair).isEmpty(),
            "6d: two ambiguous classes together are still not an aircraft")
    }

    println("\n== 7. a controller hopping wide enough stands on its own (field log 15 Dec) ==")
    run {
        val hop = { score: Int -> track(SignalClass.RC_CONTROL, score, true).copy(id = Detector.RC_TRACK_ID, bandwidthMHz = 0.9) }
        // Bluetooth LE advertising: three channels, hop score 30 at most.
        check(AlarmLevel.of(Threat.WATCH, listOf(hop(30)), 0) == Threat.CLEAR,
            "7a: hopping on a few channels (Bluetooth advertising) stays CLEAR")
        check(AlarmLevel.of(Threat.WARNING, listOf(hop(55)), 0) == Threat.CLEAR,
            "7b: 9-13 channels is still not enough on its own")
        // The contact on the 6:42 pm screenshot: RC, score 70.
        check(AlarmLevel.of(Threat.WARNING, listOf(hop(70)), 0) == Threat.WARNING,
            "7c: 14+ channels raises WARNING with no video beside it")
        check(AlarmLevel.strongRc(listOf(hop(78))) != null, "7d: 20+ channels likewise")
        check(AlarmLevel.strongRc(listOf(hop(70).copy(confirmed = false))) == null,
            "7e: not before it is confirmed")
        // An RC-classed track that is not the detector's hop track never qualifies.
        check(AlarmLevel.strongRc(listOf(track(SignalClass.RC_CONTROL, 70, true))) == null,
            "7f: only the detector's own hop track counts")
        check(AlarmLevel.alarming(listOf(track(SignalClass.VIDEO_LINK, 60, true), hop(70))).map { it.id } == listOf(Detector.RC_TRACK_ID),
            "7g: busy Wi-Fi beside a wide hopper alarms for the hopper, not the Wi-Fi")
    }

    println(if (failures == 0) "\nALL ALARM TESTS PASSED" else "\n$failures ALARM TEST(S) FAILED")
    if (failures > 0) kotlin.system.exitProcess(1)
}
