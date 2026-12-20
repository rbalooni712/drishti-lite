import com.drishti.desktop.Engine
import com.drishti.lite.core.Band
import com.drishti.lite.core.ScanSettings
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.random.Random

/*
 * The sweep path: hackrf_sweep CSV -> SweepReader -> FrameBuilder -> Detector.
 *
 * Three field faults are pinned down here.
 *
 *  1. An EMPTY BAND must report nothing. It did not: pure noise produced a
 *     confirmed RC-CONTROL at score 78 - a full ALERT with no transmitter
 *     anywhere - because noise spikes scattered across the band were counted
 *     as 20-plus hopping channels. This is the symptom from the field: "it has
 *     observed frequency hopping" while nothing was detected.
 *
 *  2. MISSING SEGMENTS must not become signals. A bin that no sweep carried
 *     had its sum left at zero, and zero in dB is 0 dBm - the loudest reading
 *     possible, from no data at all. A bin carried by 3 of 6 sweeps was
 *     divided by 6, turning -70 dBm into -35 dBm. One dropped USB segment was
 *     enough to fill the band with contacts.
 *
 *  3. A TRANSMITTER OUTSIDE THE OLD SWEEP RANGE must be found. The 5.8 GHz
 *     sweep was 5720-5880 MHz, which misses Raceband 1 and 2 (5658, 5695) -
 *     and Raceband is the band most FPV gear ships on.
 */

val rnd = Random(20261210)
var fails = 0
fun check(ok: Boolean, what: String) { println((if (ok) "[PASS] " else "[FAIL] ") + what); if (!ok) fails++ }

const val BIN = 39062.5

/** One CSV line: 5 MHz of bins, as hackrf_sweep prints them. */
fun line(sweep: Int, lowHz: Long, vtxMHz: Double?, vtxSnrDb: Double): String {
    val n = (5e6 / BIN).toInt()
    val sb = StringBuilder()
    sb.append("2026-12-10, 12:40:%02d.%03d, ".format(sweep % 60, (sweep * 37) % 1000))
    sb.append(lowHz).append(", ").append(lowHz + 5_000_000).append(", ")
    sb.append("%.2f, ".format(BIN)).append(n)
    for (i in 0 until n) {
        val f = (lowHz + i * BIN) / 1e6
        var p = 1e-7 * -ln(1.0 - rnd.nextDouble())
        if (vtxMHz != null && abs(f - vtxMHz) < 3.5) {
            val shape = 0.55 + 0.45 * cos((f - vtxMHz) / 3.5 * Math.PI)
            p += 1e-7 * Math.pow(10.0, vtxSnrDb / 10.0) * shape
        }
        sb.append(", ").append("%.2f".format(10.0 * log10(p + 1e-20)))
    }
    return sb.toString()
}

/** Feeds a whole run and returns the engine. [dropOffset] omits one segment. */
fun runSweep(
    band: Band, loMHz: Int, hiMHz: Int, sweeps: Int,
    vtxMHz: Double? = null, vtxSnrDb: Double = 30.0, dropOffset: Long? = null,
): Engine {
    val eng = Engine(band, BIN, ScanSettings(), null)
    for (s in 0 until sweeps) {
        var f = loMHz * 1_000_000L
        while (f < hiMHz * 1_000_000L) {
            // real interleaved order within each 20 MHz group: +0, +10, +5, +15
            for (off in longArrayOf(0, 10_000_000, 5_000_000, 15_000_000)) {
                val low = f + off
                if (low >= hiMHz * 1_000_000L) continue
                if (dropOffset != null && low == dropOffset) continue
                eng.accept(line(s, low, vtxMHz, vtxSnrDb))
            }
            f += 20_000_000
        }
    }
    eng.finish()
    return eng
}

fun main() {
    // --- 1. an empty band must report nothing -------------------------------
    for ((band, lo, hi, sweeps) in listOf(
        Quad(Band.B58, 5645, 5945, 400),
        Quad(Band.B24, 2400, 2500, 900),
    )) {
        val eng = runSweep(band, lo, hi, sweeps)
        val confirmed = eng.contacts.values.filter { it.confirmed }
        val rc = confirmed.filter { it.cls == "RC-CONTROL" }
        println("  empty ${band.label}: ${eng.contacts.size} contacts, ${confirmed.size} confirmed, ${rc.size} phantom RC")
        check(rc.isEmpty(), "1a/${band.label}: pure noise never invents a hopping RC link (got ${rc.size})")
        check(confirmed.isEmpty(), "1b/${band.label}: pure noise confirms nothing at all (got ${confirmed.size})")
    }

    // --- 2. a dropped segment must not become a signal ----------------------
    run {
        val drop = 5_765_000_000L   // one 5 MHz segment never arrives
        val eng = runSweep(Band.B58, 5645, 5945, 400, dropOffset = drop)
        val confirmed = eng.contacts.values.filter { it.confirmed }
        val near = eng.contacts.values.filter { abs(it.centerMHz - 5767.5) < 4.0 }
        val loud = eng.contacts.values.filter { it.peakDbm > -20f }
        println("  dropped segment at 5765-5770: ${eng.contacts.size} contacts, ${confirmed.size} confirmed, ${near.size} in the gap, ${loud.size} above -20 dBm")
        check(loud.isEmpty(), "2a: a bin with no data never reads as a strong signal (got ${loud.size} above -20 dBm)")
        check(near.isEmpty(), "2b: the gap itself produces no contact (got ${near.size})")
        check(confirmed.isEmpty(), "2c: a dropped segment confirms nothing (got ${confirmed.size})")
    }

    // --- 3. a VTX on Raceband 1, outside the old sweep range ----------------
    run {
        val eng = runSweep(Band.B58, 5645, 5945, 400, vtxMHz = 5658.0, vtxSnrDb = 30.0)
        val best = eng.contacts.values.filter { it.confirmed }.maxByOrNull { it.maxScore }
        println("  VTX at 5658 MHz: ${best?.cls} at %.3f MHz, %.2f MHz wide, score ${best?.maxScore}".format(best?.centerMHz ?: 0.0, best?.bwMHz ?: 0.0))
        check(best != null, "3a: a Raceband-1 transmitter is detected at all")
        check(best != null && abs(best.centerMHz - 5658.0) < 1.0, "3b: at the right frequency")
        check(best != null && best.maxScore >= 70, "3c: and raises ALERT (score ${best?.maxScore})")
        check(best != null && best.bwMHz > 4.0 && best.bwMHz < 15.0, "3d: with a plausible video width (%.2f MHz)".format(best?.bwMHz ?: 0.0))
    }

    println(if (fails == 0) "\nALL SWEEP PATH TESTS PASSED" else "\n$fails SWEEP PATH TEST(S) FAILED")
    if (fails > 0) kotlin.system.exitProcess(1)
}

data class Quad(val band: Band, val lo: Int, val hi: Int, val sweeps: Int)
