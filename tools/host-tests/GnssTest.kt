import com.drishti.lite.core.gnss.GnssEpoch
import com.drishti.lite.core.gnss.GnssEvent
import com.drishti.lite.core.gnss.GnssWatch
import com.drishti.lite.core.gnss.SatObs
import kotlin.random.Random

/*
 * GNSS interference watch.
 *
 * The hard part is not noticing a jammer; it is NOT crying wolf. A phone
 * indoors, in a vehicle, or in a street canyon has poor reception all the time,
 * and an operator who gets a jamming warning every time they walk inside will
 * switch the feature off. So most of these tests are about silence.
 */

val rnd = Random(99)
var fails = 0
fun check(ok: Boolean, what: String) { println((if (ok) "[PASS] " else "[FAIL] ") + what); if (!ok) fails++ }

/** A plausible sky: strengths spread over many dB, as real geometry gives. */
fun sky(count: Int, meanDbHz: Float, usedOf: Int = count, spread: Float = 5f): List<SatObs> =
    (0 until count).map { i ->
        val v = meanDbHz + (rnd.nextFloat() - 0.5f) * 2f * spread
        SatObs(cn0DbHz = v.coerceAtLeast(0f), usedInFix = i < usedOf)
    }

fun epoch(
    t: Long, count: Int, mean: Float, used: Int = count, acc: Float? = 6f,
    lat: Double? = 28.6000, lon: Double? = 77.2000, spread: Float = 5f, speed: Float? = 0f,
) = GnssEpoch(t, sky(count, mean, used, spread), acc, lat, lon, speed)

fun main() {
    // --- 1. a quiet sky says nothing ----------------------------------------
    run {
        val w = GnssWatch()
        var hits = 0
        for (i in 0 until 200) hits += w.accept(epoch(i * 1000L, 11, 42f)).hits.size
        println("  clear sky, 200 epochs -> $hits hits")
        check(hits == 0, "1a: a steady clear sky never fires (got $hits)")
    }

    // --- 2. reception that was ALWAYS poor says nothing ----------------------
    // This is the indoors case, and the one that makes or breaks the feature.
    run {
        val w = GnssWatch()
        var hits = 0
        for (i in 0 until 200) hits += w.accept(epoch(i * 1000L, 5, 26f, used = 4, acc = 40f)).hits.size
        println("  permanently poor reception, 200 epochs -> $hits hits")
        check(hits == 0, "2a: poor reception that never changes is not interference (got $hits)")
    }

    // --- 3. a jammer switching on ------------------------------------------
    run {
        val w = GnssWatch()
        for (i in 0 until 40) w.accept(epoch(i * 1000L, 11, 42f))
        // Five epochs, because a jammer stays on and a flicker does not.
        var r = w.accept(epoch(40_000, 11, 28f, used = 2, acc = 60f))
        check(r.hits.isEmpty(), "3z: one bad epoch alone reports nothing - this is the indoor flicker")
        for (i in 1..4) r = w.accept(epoch(40_000 + i * 1000L, 11, 28f, used = 2, acc = 60f))
        val events = r.hits.map { it.event }
        println("  jammer on -> $events  ${r.hits.firstOrNull()?.detail}")
        check(GnssEvent.SIGNAL_COLLAPSE in events, "3a: signal collapsing across the sky is flagged")
        check(r.hits.any { it.confidence.ordinal >= 1 }, "3b: with at least medium confidence")
    }

    // --- 4. losing the fix while satellites stay visible --------------------
    run {
        val w = GnssWatch()
        for (i in 0 until 40) w.accept(epoch(i * 1000L, 12, 42f, used = 10))
        var r = w.accept(epoch(40_000, 12, 41f, used = 1, acc = 90f))
        check(r.hits.isEmpty(), "4z: one epoch of fix loss reports nothing - that is a phone in a pocket")
        for (i in 1..4) r = w.accept(epoch(40_000 + i * 1000L, 12, 41f, used = 1, acc = 90f))
        println("  fix lost -> ${r.hits.map { it.event }}")
        check(GnssEvent.FIX_LOSS in r.hits.map { it.event }, "4a: losing most satellites in the fix is flagged")
    }

    // --- 5. the spoofing hint -----------------------------------------------
    run {
        val w = GnssWatch()
        for (i in 0 until 40) w.accept(epoch(i * 1000L, 11, 42f))
        // One transmitter faking a constellation: many satellites, all strong,
        // all within a fraction of a dB of each other.
        val flat = (0 until 11).map { SatObs(46.0f + (rnd.nextFloat() - 0.5f) * 0.4f, true) }
        var r = w.accept(GnssEpoch(40_000, flat, 4f, 28.6000, 77.2000, 0f))
        for (i in 1..4) r = w.accept(GnssEpoch(40_000 + i * 1000L, flat, 4f, 28.6000, 77.2000, 0f))
        println("  uniform strengths -> ${r.hits.map { it.event }}  ${r.hits.firstOrNull()?.detail}")
        check(GnssEvent.UNIFORM_STRENGTH in r.hits.map { it.event },
            "5a: implausibly uniform strong signals raise a spoofing suspicion")
        check(r.hits.all { it.confidence == com.drishti.lite.core.gnss.GnssConfidence.LOW },
            "5b: and only ever as LOW confidence, because the API cannot prove it")
    }

    // --- 6. a position jump -------------------------------------------------
    run {
        val w = GnssWatch()
        for (i in 0 until 40) w.accept(epoch(i * 1000L, 11, 42f))
        val r = w.accept(epoch(41_000, 11, 42f, lat = 28.6500, lon = 77.2500))
        println("  position jump -> ${r.hits.map { it.event }}  ${r.hits.firstOrNull()?.detail}")
        check(GnssEvent.POSITION_JUMP in r.hits.map { it.event }, "6a: a position jump no speed explains is flagged")
    }
    run {
        // Driving fast is not a jump.
        val w = GnssWatch()
        for (i in 0 until 40) w.accept(epoch(i * 1000L, 11, 42f, speed = 25f))
        var hits = 0
        var lat = 28.6000
        for (i in 40 until 120) {
            lat += 25.0 / 111_320.0           // 25 m/s north
            hits += w.accept(epoch(i * 1000L, 11, 42f, lat = lat, speed = 25f)).hits.size
        }
        println("  driving at 25 m/s for 80 s -> $hits hits")
        check(hits == 0, "6b: moving at speed is not a jump (got $hits)")
    }

    // --- 7. a long event keeps reporting, and is not learned as normal ------
    run {
        val w = GnssWatch()
        for (i in 0 until 40) w.accept(epoch(i * 1000L, 11, 42f))
        var fired = 0
        for (i in 0 until 60) fired += w.accept(epoch(40_000L + i * 1000L, 11, 28f, used = 2)).hits
            .count { it.event == GnssEvent.SIGNAL_COLLAPSE }
        println("  60 s of continuous jamming -> SIGNAL_COLLAPSE reported $fired time(s)")
        check(fired in 2..6, "7a: a sustained jam is reported repeatedly but not every second (got $fired)")
        // And once it stops, the sky must read as normal again rather than as a
        // second event.
        var after = 0
        for (i in 0 until 40) after += w.accept(epoch(110_000L + i * 1000L, 11, 42f)).hits.size
        println("  after it stops -> $after hits")
        check(after == 0, "7b: recovery is not itself an event (got $after)")
    }

    // --- 8. nothing fires before the baseline is learned --------------------
    run {
        val w = GnssWatch()
        val r = w.accept(epoch(0, 3, 20f, used = 0, acc = 200f))
        println("  first epoch, terrible -> ${r.hits.size} hits, baselineReady=${r.baselineReady}")
        check(r.hits.isEmpty(), "8a: a bad first epoch cannot fire - there is nothing to compare to")
        check(!r.baselineReady, "8b: and the watch says its baseline is not ready")
    }

    println(if (fails == 0) "\nALL GNSS TESTS PASSED" else "\n$fails GNSS TEST(S) FAILED")
    if (fails > 0) kotlin.system.exitProcess(1)
}
