import com.drishti.desktop.IqProcessor
import com.drishti.lite.core.Band
import com.drishti.lite.core.Detector
import com.drishti.lite.core.ScanSettings
import com.drishti.lite.core.SignalClass
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.random.Random

/*
 * The HackRF is a zero-IF receiver: its local-oscillator leakage and ADC
 * offset land on DC, which is the exact centre of the tuned window. In the
 * field this was reported as a permanent 0.12 MHz contact at 5800.000 MHz,
 * 34 dB above the noise, in every frame of a 170-second run - the radio
 * detecting itself.
 *
 * This feeds synthetic 8-bit IQ carrying exactly that defect and checks that
 * the artefact is gone and that a real transmitter beside it still is not.
 */

val rnd = Random(20261210)
var fails = 0
fun check(ok: Boolean, what: String) { println((if (ok) "[PASS] " else "[FAIL] ") + what); if (!ok) fails++ }

/** One 16 KB block of noise, with a DC offset and optionally an FM carrier. */
fun block(dcI: Int, dcQ: Int, toneHz: Double?, ampl: Double, phase: DoubleArray): ByteArray {
    val b = ByteArray(IqProcessor.BLOCK_BYTES)
    var i = 0
    while (i < IqProcessor.BLOCK_BYTES) {
        var re = gauss() * 6.0 + dcI
        var im = gauss() * 6.0 + dcQ
        if (toneHz != null) {
            // frequency-modulated carrier, like an analog video transmitter
            phase[1] += 2.0 * PI * 1.2e6 / 20.0e6 * 0.0
            phase[0] += 2.0 * PI * (toneHz + 3.0e6 * sin(phase[2])) / 20.0e6
            phase[2] += 2.0 * PI * 15.0e3 / 20.0e6
            re += ampl * cos(phase[0])
            im += ampl * sin(phase[0])
        }
        b[i] = re.coerceIn(-127.0, 127.0).toInt().toByte()
        b[i + 1] = im.coerceIn(-127.0, 127.0).toInt().toByte()
        i += 2
    }
    return b
}

fun gauss(): Double {
    val u = 1.0 - rnd.nextDouble()
    val v = rnd.nextDouble()
    return kotlin.math.sqrt(-2.0 * ln(u)) * cos(2.0 * PI * v)
}

fun main() {
    val centreMHz = 5800.0

    // --- 1. DC offset only: nothing should be reported ----------------------
    run {
        val dsp = IqProcessor()
        val det = Detector(Band.B58)
        val st = ScanSettings()
        var t = 0L
        var worstCentreExcess = -99f
        var tracksAtCentre = 0
        val ph = DoubleArray(3)
        repeat(60) {
            repeat(4) { dsp.addBlock(block(14, -10, null, 0.0, ph), 0) }
            dsp.finishFrame()
            val c = dsp.bins / 2
            // how far the centre bins stand above the surrounding spectrum
            val near = (c - 40 until c - 8).map { dsp.peak[it] } + (c + 9..c + 40).map { dsp.peak[it] }
            val ref = near.sorted()[near.size / 2]
            for (k in c - 4..c + 4) {
                val ex = dsp.peak[k] - ref
                if (ex > worstCentreExcess) worstCentreExcess = ex
            }
            val r = det.process(dsp.avg, dsp.peak, dsp.firstBinHz(centreMHz * 1e6), dsp.binHz, st, t)
            t += 50
            tracksAtCentre += r.tracks.count { abs(it.centerMHz - centreMHz) < 0.5 }
        }
        println("  DC offset only: worst centre excess %.1f dB, tracks at centre %d".format(worstCentreExcess, tracksAtCentre))
        check(worstCentreExcess < 6f, "1a: the DC spike is gone (worst %.1f dB above its surroundings)".format(worstCentreExcess))
        check(tracksAtCentre == 0, "1b: no phantom contact at the tuned frequency (got $tracksAtCentre)")
    }

    // --- 2. DC offset AND a real VTX: the VTX must still be found -----------
    run {
        val dsp = IqProcessor()
        val det = Detector(Band.B58)
        val st = ScanSettings()
        var t = 0L
        var found: SignalClass? = null
        var foundMHz = 0.0
        var widest = 0.0
        val ph = DoubleArray(3)
        repeat(80) {
            // carrier 6 MHz below centre => 5794 MHz, well clear of DC
            repeat(4) { dsp.addBlock(block(14, -10, -6.0e6, 26.0, ph), 0) }
            dsp.finishFrame()
            val r = det.process(dsp.avg, dsp.peak, dsp.firstBinHz(centreMHz * 1e6), dsp.binHz, st, t)
            t += 50
            r.tracks.maxByOrNull { it.score }?.let {
                if (it.bandwidthMHz > widest) { widest = it.bandwidthMHz; found = it.cls; foundMHz = it.centerMHz }
            }
        }
        println("  DC offset + VTX at 5794: %s at %.2f MHz, %.1f MHz wide".format(found?.short ?: "nothing", foundMHz, widest))
        check(found != null, "2a: a real transmitter beside the DC bin is still detected")
        check(abs(foundMHz - 5794.0) < 2.0, "2b: found at the right frequency (%.2f MHz)".format(foundMHz))
        check(widest > 3.0, "2c: and measured as a wideband signal (%.1f MHz)".format(widest))
    }

    println(if (fails == 0) "\nALL IQ/DC TESTS PASSED" else "\n$fails IQ/DC TEST(S) FAILED")
    if (fails > 0) kotlin.system.exitProcess(1)
}
