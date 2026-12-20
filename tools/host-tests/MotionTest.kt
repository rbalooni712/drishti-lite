// Host test for approaching / moving away / holding, and direction.
import com.drishti.lite.core.Motion
import com.drishti.lite.core.Motion.Trend
import java.util.Random

private var fails = 0
private fun check(c: Boolean, m: String) { if (c) println("  ok   $m") else { println("  FAIL $m"); fails++ } }

/** Power at the sweep rate (~25/s after band sharing), body-movement jitter of ±3 dB. */
private fun powerRun(dbPerS: Double, seconds: Int, seed: Long): Trend {
    val m = Motion(); val r = Random(seed); var t = 0L
    while (t < seconds * 1000L) { m.addPower("k", t, -60 + dbPerS * t / 1000.0 + r.nextGaussian() * 3.0); t += 40 }
    return m.info("k", t).trend
}

fun main() {
    println("[1] from signal power")
    check(powerRun(0.4, 25, 1) == Trend.APPROACHING, "+0.4 dB/s (walking-pace approach): APPROACHING")
    check(powerRun(-0.4, 25, 2) == Trend.RECEDING, "-0.4 dB/s: MOVING AWAY")
    var holds = 0; var wrong = 0
    for (seed in 10L until 40L) { when (powerRun(0.0, 25, seed)) { Trend.HOLDING -> holds++; Trend.APPROACHING, Trend.RECEDING -> wrong++; else -> {} } }
    check(wrong == 0, "steady signal, ±3 dB jitter, 30 runs: never called approaching/away ($wrong)")
    check(holds >= 25, "steady signal mostly HOLDING ($holds/30)")
    check(powerRun(0.4, 5, 3) == Trend.UNKNOWN, "first 5 s: still measuring, no guess")
    val m = Motion(); m.addPower("k", 0, -60.0)
    check(m.info("k", 1000).direction == null, "power alone gives no direction")

    println("[2] from GPS range")
    val g = Motion()
    for (i in 0..15) g.addRange("d", i * 1000L, 400.0 - 5.0 * i, 45.0)
    val gi = g.info("d", 15_000)
    check(gi.trend == Trend.APPROACHING && gi.direction == "NE" && gi.fromRange, "closing 5 m/s from the NE: APPROACHING, NE (${gi.rate})")
    val h = Motion()
    for (i in 0..15) h.addRange("d", i * 1000L, 200.0 + (if (i % 2 == 0) 2.0 else -2.0), 180.0)
    check(h.info("d", 15_000).trend == Trend.HOLDING && h.info("d", 15_000).direction == "S", "hovering to the S: HOLDING")
    val a = Motion()
    for (i in 0..15) a.addRange("d", i * 1000L, 100.0 + 4.0 * i, 270.0)
    check(a.info("d", 15_000).trend == Trend.RECEDING, "opening 4 m/s: MOVING AWAY")

    println("[2b] speed and heading")
    val sp = Motion()
    // 0.0001 deg latitude ≈ 11.1 m; moving north 11.1 m per second
    for (i in 0..10) { sp.addRange("d", i * 1000L, 300.0, 0.0); sp.addFix("d", i * 1000L, 28.6 + i * 0.0001, 77.2) }
    val si = sp.info("d", 10_000)
    check(si.speedMps != null && Math.abs(si.speedMps!! - 11.1) < 0.5 && si.courseDeg != null && Math.abs(si.courseDeg!!) < 2,
        "from positions: %.1f m/s heading %.0f°".format(si.speedMps ?: -1.0, si.courseDeg ?: -1.0))
    val hv = Motion()
    for (i in 0..10) { hv.addRange("d", i * 1000L, 300.0, 0.0); hv.addFix("d", i * 1000L, 28.6, 77.2) }
    check(hv.info("d", 10_000).speedMps == 0.0 && hv.info("d", 10_000).courseDeg == null, "hovering: 0 m/s, no heading")
    val bc = Motion(); bc.addRange("d", 0, 100.0, 90.0); bc.setBroadcast("d", 7.5, 135.0)
    check(bc.info("d", 0).speedMps == 7.5 && bc.info("d", 0).courseDeg == 135.0, "Remote ID broadcast speed/heading used as sent")
    check(Motion().info("x", 0).speedMps == null, "no positions: no speed shown")

    println("[3] housekeeping")
    g.retain(emptySet())
    check(g.info("d", 16_000).trend == Trend.UNKNOWN && g.info("d", 16_000).direction == null, "lost threats forgotten")
    println(if (fails == 0) "\nALL MOTION TESTS PASSED" else "\nMOTION: $fails FAILED")
    if (fails != 0) kotlin.system.exitProcess(1)
}
