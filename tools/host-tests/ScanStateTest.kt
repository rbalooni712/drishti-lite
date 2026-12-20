import com.drishti.lite.core.ScanState
import com.drishti.lite.core.SignalClass
import com.drishti.lite.core.Threat
import com.drishti.lite.core.Track

private var failures = 0
private fun check(ok: Boolean, what: String) {
    println((if (ok) "[PASS] " else "[FAIL] ") + what)
    if (!ok) failures++
}

private fun track(id: Int, mhz: Double) = Track(
    id = id, centerMHz = mhz, bandwidthMHz = 18.0, peakDb = -40f, excessDb = 25f,
    presence = 0.9f, burstiness = 2f, steadinessDb = 1f,
    cls = SignalClass.WIFI_LIKE, confirmed = true, firstSeenMs = 0, lastSeenMs = 9_000, score = 40,
)

fun main() {
    println("== state churn: the fast path must not emit when nothing visible changed ==")

    val prev = ScanState(
        threat = Threat.WATCH, score = 40, hopChannels = 0,
        tracks = listOf(track(1, 2412.0)),
    )

    // What the sweep's fast path writes, frame after frame, on a quiet band.
    val fast = prev.copy(threat = Threat.WATCH, score = 40, hopChannels = 0)
    check(prev == fast, "1a: identical scalars give an equal state, so StateFlow stays silent")

    // The regression this guards: a rebuilt track list in the fast path.
    val withTracks = prev.copy(tracks = listOf(track(2, 2412.0)))
    check(prev != withTracks, "1b: a changed track list IS a changed state (so it belongs in the snapshot)")

    // Real changes must still get through.
    check(prev != prev.copy(score = 41), "2a: a score change emits")
    check(prev != prev.copy(threat = Threat.ALERT), "2b: a threat change emits")
    check(prev != prev.copy(hopChannels = 3), "2c: a hop-channel change emits")

    // Rate counters are rounded upstream to what the screen prints, so a
    // sub-visible fluctuation must not produce a new state.
    val rate = prev.copy(sweepsPerSec = 18f, mbPerSec = 13.6f)
    check(rate == rate.copy(sweepsPerSec = 18f, mbPerSec = 13.6f),
        "3a: identical rounded rate counters do not emit")
    check(rate != rate.copy(sweepsPerSec = 19f), "3b: a whole sweep/s change does")

    println(if (failures == 0) "\nALL SCAN STATE TESTS PASSED" else "\n$failures TEST(S) FAILED")
    if (failures > 0) kotlin.system.exitProcess(1)
}
