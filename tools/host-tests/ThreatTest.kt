import com.drishti.lite.core.Track
import com.drishti.lite.core.SignalClass
import com.drishti.lite.core.confirm.DwellPlanner
import com.drishti.lite.core.confirm.FpvConfirmer
import com.drishti.lite.core.confirm.RcConfirmer
import com.drishti.lite.core.confirm.ThreatRegistry
import com.drishti.lite.core.confirm.ThreatRegistry.Event
import com.drishti.lite.core.confirm.ThreatRegistry.Life
import com.drishti.lite.core.confirm.ThreatRegistry.Role
import com.drishti.lite.core.confirm.ThreatRegistry.Source

private var failures = 0
private fun check(ok: Boolean, what: String) {
    if (!ok) { failures++; println("  [FAIL] $what") } else println("  [ok] $what")
}

private fun e(f: Double, pri: Double, snr: Double = 25.0, bw: Double = 0.6) = RcConfirmer.Emitter(f, pri, snr, bw)

fun main() {
    println("== RC confirmer (Pi rules) ==")
    run {
        val c = RcConfirmer()
        var t = 0L
        // ELRS 250 Hz hopping: each dwell sees it on different carriers.
        val r1 = c.observe(listOf(e(2431.2, 4.0), e(2437.9, 4.0)), t, 2435.0)
        check(r1 == null, "one dwell never confirms")
        check(c.lastDwellPromising, "but it is promising, so the planner chases it")
        t += 3_000
        val r2 = c.observe(listOf(e(2441.6, 2.0)), t, 2435.0)   // its x0.5 harmonic
        println("    -> ${r2?.protocol} pri ${r2?.priMs} spread ${r2?.hopSpreadMHz} dwells ${r2?.dwells} (${c.lastReject})")
        check(r2 != null, "two agreeing dwells over 3 channels / 10 MHz confirm")
        check(r2?.priMs == 4.0, "the fundamental (4 ms), not the harmonic, names the link")
        check(r2?.protocol?.startsWith("250 Hz") == true, "named as a 250 Hz link")
        t += 30_000
        check(c.observe(listOf(e(2433.0, 4.0), e(2446.0, 4.0)), t, 2435.0) != null, "one agreeing dwell keeps it alive")
        t += 61_000
        c.observe(emptyList(), t, 2435.0)
        check(!c.isConfirmed(t), "a minute of silence ends it")
    }
    run {
        val c = RcConfirmer()
        var t = 0L
        var confirmed = false
        // A fixed periodic device on one frequency, every dwell.
        repeat(12) { if (c.observe(listOf(e(2430.2, 10.0)), t, 2435.0) != null) confirmed = true; t += 3_000 }
        check(!confirmed, "a fixed 10 ms device on one frequency never becomes RC")
        check(2430 in c.fixedCarriers(), "and is learned as a fixed carrier")
    }
    run {
        val c = RcConfirmer()
        var confirmed = false
        var t = 0L
        repeat(10) { if (c.observe(listOf(e(2426.1, 4.0), e(2402.3, 4.0), e(2479.8, 4.0)), t, 2420.0) != null) confirmed = true; t += 3_000 }
        check(!confirmed, "periodic bursts on the three Bluetooth advertising channels never become RC")
    }
    run {
        val c = RcConfirmer()
        var t = 0L
        var confirmed = false
        val pris = listOf(1.3, 7.7, 13.1, 2.6, 17.9, 5.4)
        for (p in pris) { if (c.observe(listOf(e(2410.0 + p, p)), t, 2420.0) != null) confirmed = true; t += 3_000 }
        check(!confirmed, "scattered periods (clutter) never confirm")
    }

    println("== FPV confirmer (line sync) ==")
    run {
        val f = FpvConfirmer()
        check(f.observe(5806.0, true, 64.0, 0) == null, "one lock is not enough")
        check(f.observe(5807.5, true, 64.1, 400) == null, "two locks 0.4 s apart are the same look")
        check(f.observe(5805.0, true, 63.9, 1_500) != null, "a second lock 1.5 s later confirms")
        check(f.observe(5745.0, false, 0.0, 2_000) == null && f.confirmed(2_000).size == 1, "a Wi-Fi channel with no sync adds nothing")
        check(f.observe(5917.0, true, 90.0, 2_100) == null, "a lock at a non-video line rate does not count")
        var t = 12_000L
        repeat(3) { f.observe(5806.0, false, 0.0, t); t += 1_000 }
        check(f.confirmed(t).isEmpty(), "three aimed looks with no video, 8 s on, end it")
    }

    println("== registry: hold, count, no flicker ==")
    run {
        val r = ThreatRegistry()
        var t = 0L
        r.observe("rc", Role.RC, Source.RC_LINK, "250 Hz link", 2438.0, "", t)
        r.observe("fpv:5806", Role.DRONE, Source.FPV, "Analog FPV video", 5806.0, "", t)
        r.observe("wifi:aa", Role.DRONE, Source.WIFI, "DJI-NEO-0279", 5765.0, "", t)
        val ev = r.tick(t)
        check(ev.count { it is Event.New } == 3, "three new threats, one popup each")
        check(r.counts() == (2 to 1), "counted as 2 DRONE, 1 RC")
        // Evidence arriving irregularly every 2-9 s: no new events, stays ACTIVE.
        var newEvents = 0
        repeat(20) { i ->
            t += listOf(2_000L, 5_000L, 9_000L)[i % 3]
            r.observe("rc", Role.RC, Source.RC_LINK, "250 Hz link", 2438.0, "", t)
            newEvents += r.tick(t).count { it is Event.New }
        }
        check(newEvents == 0, "a target seen every few seconds never re-announces (no flicker)")
        check(r.live().first { it.key == "rc" }.life == Life.ACTIVE, "and stays ACTIVE")
        t += 31_000
        r.tick(t)
        check(r.live().first { it.key == "rc" }.life == Life.COASTING, "31 s silent: COASTING, still counted")
        t += 30_000
        check(r.live().any { it.key == "rc" }, "61 s silent: still held - longer than the confirmer's 60 s keep-alive")
        t += 15_000
        val lost = r.tick(t)
        check(lost.any { it is Event.Lost && it.threat.key == "rc" }, "76 s silent: LOST")
        check(r.counts().second == 0, "and no longer counted")
        t += 20_000
        r.tick(t)
        check(r.live().none { it.key == "rc" }, "the LOST row has left the screen")
        val back = r.observe("rc", Role.RC, Source.RC_LINK, "250 Hz link", 2438.0, "", t)
        check(back.id == "RC-01", "a returning controller keeps its old ID")
        check(r.tick(t).any { it is Event.New }, "and is announced again")
        val r2 = ThreatRegistry()
        check(!r2.refresh("rc", 0) && r2.live().isEmpty(), "sweep corroboration never creates a threat")
        r2.observe("rc", Role.RC, Source.RC_LINK, "250 Hz link", 2438.0, "", 0)
        r2.tick(0)
        var tt = 0L
        repeat(40) { tt += 5_000; r2.refresh("rc", tt); r2.tick(tt) }
        check(r2.live().first().life == Life.ACTIVE, "a confirmed controller the sweep keeps seeing stays ACTIVE for minutes")
        check(ThreatRegistry.wifiChannel(5765.0) == 153 && ThreatRegistry.wifiChannel(2437.0) == 6, "Wi-Fi channel numbers")
    }

    println("== dwell planner ==")
    run {
        val p = DwellPlanner()
        val seq = (0 until 8).map { p.nextRcCentre(2438.0, null) }
        check(seq.count { it == 2435.0 } == 6, "a tracked controller's window gets 3 dwells in 4: $seq")
        check(p.nextRcCentre(null, 2465.0) == 2465.0, "a chase dwell goes back to the same window")
        fun tr(f: Double, bw: Double, ex: Float) = Track(1, f, bw, -40f, ex, 1f, 0f, 0.5f, SignalClass.WIDE_BURSTY, false, 0, 1, 30)
        val c = p.fpvCandidates(listOf(tr(5806.0, 14.0, 20f), tr(5745.0, 18.0, 25f), tr(2437.0, 18.0, 30f), tr(5850.0, 0.5, 30f)), emptyList(), 0, max = 3)
        check(c == listOf(5745.0, 5806.0), "candidates: wide steady 5.8 GHz carriers only, strongest first: $c")
        p.fpvMiss(5745.0, 0)
        check(p.fpvCandidates(listOf(tr(5806.0, 14.0, 20f), tr(5745.0, 18.0, 25f)), emptyList(), 5_000) == listOf(5806.0),
            "a carrier with no video rests, so Wi-Fi does not take every look")
        check(p.fpvCandidates(emptyList(), listOf(5917.0), 0) == listOf(5917.0), "a confirmed carrier is looked at first")
    }

    if (failures == 0) println("ALL THREAT TESTS PASSED") else { println("$failures THREAT TEST(S) FAILED"); kotlin.system.exitProcess(1) }
}
