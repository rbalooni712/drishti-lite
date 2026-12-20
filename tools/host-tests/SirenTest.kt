// Host test for when the siren sounds.
import com.drishti.lite.core.SirenPolicy

private var fails = 0
private fun check(c: Boolean, m: String) { if (c) println("  ok   $m") else { println("  FAIL $m"); fails++ } }

fun main() {
    val p = SirenPolicy()
    val t = 1_000_000L
    check(!p.shouldSound(emptyList(), t, true), "silent with no threats")
    check(p.shouldSound(listOf("DRN-01"), t, true), "sounds for a new drone")
    check(!p.shouldSound(listOf("DRN-01"), t, false), "never sounds when the setting is off")
    p.acknowledge(listOf("DRN-01"))
    check(!p.shouldSound(listOf("DRN-01"), t + 1000, true), "acknowledged drone: quiet")
    check(p.shouldSound(listOf("DRN-01", "RC-01"), t + 2000, true), "a new RC after acknowledging: sounds again")
    check(p.unacknowledged(listOf("DRN-01", "RC-01")) == listOf("RC-01"), "only the new one is pending")
    p.acknowledge(listOf("DRN-01", "RC-01"))
    check(!p.shouldSound(listOf("DRN-01", "RC-01"), t + 3000, true), "both acknowledged")
    // DRN-01 goes LOST (leaves the live list), then comes back with the same id.
    check(!p.shouldSound(listOf("RC-01"), t + 4000, true), "drone gone: still quiet")
    check(p.shouldSound(listOf("RC-01", "DRN-01"), t + 5000, true), "drone that was lost and returns alarms again")
    p.silence(t + 6000, SirenPolicy.SILENCE_MS)
    check(!p.shouldSound(listOf("RC-01", "DRN-01", "DRN-02"), t + 7000, true), "silenced: quiet even for a new drone")
    check(p.silenced(t + 7000) && !p.silenced(t + 6000 + SirenPolicy.SILENCE_MS), "silence lasts exactly 5 min")
    check(p.shouldSound(listOf("RC-01", "DRN-01", "DRN-02"), t + 6000 + SirenPolicy.SILENCE_MS, true), "after silence ends, pending threats sound")
    p.silence(t, SirenPolicy.SILENCE_MS); p.resume()
    check(p.shouldSound(listOf("DRN-02"), t + 1, true), "RESUME lifts the silence")
    check(!p.shouldSound(emptyList(), t + 2, true), "everything lost: siren stops by itself")
    println(if (fails == 0) "\nALL SIREN TESTS PASSED" else "\nSIREN: $fails FAILED")
    if (fails != 0) kotlin.system.exitProcess(1)
}
