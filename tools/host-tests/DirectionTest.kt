// Host test for direction finding: bearing from a simulated body-shield turn,
// and triangulation from two marks.
import com.drishti.lite.core.df.DirectionFinder
import com.drishti.lite.core.df.Triangulation
import com.drishti.lite.core.rid.Geo
import java.util.Random

private var fails = 0
private fun check(c: Boolean, m: String) { if (c) println("  ok   $m") else { println("  FAIL $m"); fails++ } }

/** One slow turn: samples at the sweep rate, uneven turning speed, noisy power. */
private fun turn(target: Double, contrastDb: Double, noiseDb: Double, seed: Long, degrees: Double = 380.0, reflectAt: Double? = null): DirectionFinder {
    val df = DirectionFinder()
    val rng = Random(seed)
    var h = rng.nextDouble() * 360
    var turned = 0.0
    while (turned < degrees) {
        val step = 0.10 + rng.nextDouble() * 0.35          // ~20 s per circle at 80 sweeps/s
        h += step; turned += step
        val rel = Math.toRadians(h - target)
        var p = -60.0 + contrastDb / 2 * (1 + Math.cos(rel))
        if (reflectAt != null) p += 2.5 * Math.exp(-Math.pow(DirectionFinder.angleDiff(h, reflectAt) / 25.0, 2.0))
        df.add(h % 360, p + rng.nextGaussian() * noiseDb)
    }
    return df
}

fun main() {
    println("[1] bearing from one turn")
    var worst = 0.0
    for ((i, tgt) in listOf(0.0, 47.0, 133.0, 245.0, 312.0, 359.0).withIndex()) {
        val e = turn(tgt, 10.0, 2.5, 100L + i).estimate()
        val err = if (e == null) 999.0 else DirectionFinder.angleDiff(e.bearingDeg, tgt)
        worst = maxOf(worst, err)
        check(e != null && err <= 15 && e.quality == DirectionFinder.Quality.GOOD && tgt.let { DirectionFinder.angleDiff(e.bearingDeg, it) <= e.halfWidthDeg },
            "target %.0f°: got %s ±%.0f° (%.1f dB), error %.0f°".format(tgt, e?.let { DirectionFinder.label(it.bearingDeg) }, e?.halfWidthDeg ?: 0.0, e?.contrastDb ?: 0.0, err))
    }
    run {
        val e = turn(200.0, 6.0, 3.0, 7L).estimate()
        check(e != null && DirectionFinder.angleDiff(e.bearingDeg, 200.0) <= 30, "weak shielding (6 dB, noisy): within 30° (${e?.bearingDeg?.toInt()}°)")
    }
    run {
        val e = turn(90.0, 9.0, 2.0, 8L, reflectAt = 300.0).estimate()
        check(e != null && DirectionFinder.angleDiff(e.bearingDeg, 90.0) <= 25, "with a reflection at 300°: still finds 90° (${e?.bearingDeg?.toInt()}°)")
    }
    println("[2] refuses when it cannot know")
    check(turn(100.0, 0.0, 2.0, 9L).estimate() == null, "no shielding (flat pattern): no bearing")
    check(turn(100.0, 10.0, 2.0, 10L, degrees = 200.0).estimate() == null, "half a turn: no bearing yet")
    check(DirectionFinder().estimate() == null, "no samples: no bearing")
    run {
        val d = turn(100.0, 10.0, 2.0, 11L, degrees = 200.0)
        check(d.coverage() in 0.45..0.65, "coverage after half a turn ≈ 0.5 (%.2f)".format(d.coverage()))
    }

    println("[3] triangulation")
    val tLat = 28.6200; val tLon = 77.2100
    val aLat = 28.6150; val aLon = 77.2050
    val bLat = 28.6160; val bLon = 77.2160
    val a = Triangulation.Mark(aLat, aLon, Geo.bearingDeg(aLat, aLon, tLat, tLon), 20.0, 0)
    val b = Triangulation.Mark(bLat, bLon, Geo.bearingDeg(bLat, bLon, tLat, tLon), 20.0, 1)
    val f = Triangulation.intersect(a, b)
    val miss = f?.let { Geo.distanceM(it.lat, it.lon, tLat, tLon) } ?: 1e9
    check(miss < 5, "exact bearings: fix within 5 m (%.1f m), error radius %.0f m".format(miss, f?.errorM ?: 0.0))
    val a2 = a.copy(bearingDeg = a.bearingDeg + 15); val b2 = b.copy(bearingDeg = b.bearingDeg - 15)
    val f2 = Triangulation.intersect(a2, b2)
    val miss2 = f2?.let { Geo.distanceM(it.lat, it.lon, tLat, tLon) } ?: 1e9
    check(f2 != null && miss2 <= f2.errorM, "15° errors: true position inside the error radius (%.0f m off, radius %.0f m)".format(miss2, f2?.errorM ?: 0.0))
    check(Triangulation.intersect(a, a.copy(lat = aLat + 0.0001, atMs = 5)) == null, "marks 11 m apart: refused (baseline too short)")
    check(Triangulation.intersect(a, b.copy(bearingDeg = a.bearingDeg)) == null, "parallel bearings: refused")
    check(Triangulation.intersect(a, b.copy(bearingDeg = (b.bearingDeg + 180) % 360)) == null, "bearings crossing behind: refused")
    val c = Triangulation.Mark(28.6250, 77.2040, Geo.bearingDeg(28.6250, 77.2040, tLat, tLon), 20.0, 2)
    val f3 = Triangulation.best(listOf(a2, b2, c))
    val miss3 = f3?.let { Geo.distanceM(it.lat, it.lon, tLat, tLon) } ?: 1e9
    check(f3 != null && miss3 < miss2, "a third good mark improves the fix (%.0f m → %.0f m)".format(miss2, miss3))

    println(if (fails == 0) "\nALL DIRECTION FINDING TESTS PASSED" else "\nDIRECTION: $fails FAILED")
    if (fails != 0) kotlin.system.exitProcess(1)
}
