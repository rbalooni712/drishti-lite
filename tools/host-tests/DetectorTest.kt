import com.drishti.lite.core.*
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.random.Random

/*
 * Detector tests driven by a physically realistic noise model.
 *
 * Per bin and per UI frame the receiver delivers M power samples (FFTs per
 * block x sweeps aggregated between polls). Each noise sample is exponentially
 * distributed in power. The app reports:
 *      avg  = 10*log10(mean of the M samples)
 *      peak = 10*log10(max  of the M samples)
 *
 * The max of M exponentials sits well above their mean. Comparing that peak
 * against a floor learned from the average is what produced ~7,300 false
 * "NARROW" detections in the real field log of 9 Dec 2026 — a flat carpet of
 * hits across the whole band, every one of them 10.5-11.0 dB "above the floor"
 * and 0.1 MHz wide. Test 0 below is the regression guard for that.
 */

// Bin width under test.
//
// The receiver was moved from 20 Msps to 10 Msps, which halves this and so
// DOUBLES the number of bins in a band - twice as many chances per frame for
// noise to throw a spike past the threshold. Test 0 is run at BOTH widths so
// the phantom-detection guard is proved at whichever the receiver is set to,
// not just the one it happened to ship with.
const val BIN_20MSPS = 39062.5
const val BIN_10MSPS = 19531.25
const val BIN = BIN_20MSPS
// FFTs averaged per bin per frame - the single most important number in this
// model, because it sets how wild the noise is.
//
// It depends on the path and the band width:
//   desktop sweep bench  ~6   (hackrf_sweep does ONE FFT per block; a frame
//                              averages about six sweeps)
//   phone, 5645-5945 MHz ~11  (8 FFTs/block, ~27 sweeps/s, 20 frames/s)
//   phone, 2400-2500 MHz ~32  (8 FFTs/block, ~81 sweeps/s, 20 frames/s)
//
// This was 32 - the most benign case - so the tests never saw the noise the
// desktop bench and the wide 5.8 GHz sweep actually produce, and the
// single-bin phantom bursts that manufactured a "hopping RC controller" in
// the field went unnoticed. 8 is a deliberately pessimistic middle.
const val M = 8
const val NOISE_DBM = -75.0

/** A frequency grid matching one of the app's bands. */
class Grid(val f0: Double, val n: Int, val band: Band)

val G24 = Grid(2400.0e6 + BIN, (83.5e6 / BIN).toInt(), Band.B24)
val G58 = Grid(5725.0e6 + BIN, (150.0e6 / BIN).toInt(), Band.B58)

/** Pure noise, at a given bin width, must produce no contacts at all. */
fun noiseAtBinWidth(binHz: Double, label: String) {
    val n = (83.5e6 / binHz).toInt()
    val g = Grid(2400.0e6 + binHz, n, Band.B24)
    val det = Detector(g.band)
    var t = 0L
    var contacts = 0
    var confirmed = 0
    repeat(2_000) {
        val f = frame(g)
        val r = det.process(f.avg, f.peak, g.f0, binHz, ScanSettings(), t)
        t += 50
        contacts += r.tracks.size
        confirmed += r.tracks.count { it.confirmed }
    }
    println("    $label: $n bins, 2000 frames -> $contacts contacts, $confirmed confirmed")
    check(confirmed == 0, "0z-$label: pure noise confirms nothing at ${(binHz / 1000).toInt()} kHz bins")
    check(contacts == 0, "0z-$label: pure noise raises nothing at all at ${(binHz / 1000).toInt()} kHz bins")
}

val rnd = Random(20261209)
var fails = 0
fun check(ok: Boolean, what: String) { println((if (ok) "[PASS] " else "[FAIL] ") + what); if (!ok) fails++ }

fun expSample(): Double = -ln(1.0 - rnd.nextDouble())

class Frame(val avg: FloatArray, val peak: FloatArray)

/**
 * One frame on [g]. [signal] gives a bin's signal power relative to the noise
 * mean; [duty] is the fraction of the M samples that carry it (1.0 continuous,
 * 0.25 bursty like Wi-Fi traffic).
 */
fun frame(g: Grid, duty: Double = 1.0, signal: (Int) -> Double = { 0.0 }): Frame {
    val avg = FloatArray(g.n)
    val peak = FloatArray(g.n)
    val carrying = (M * duty).toInt().coerceAtLeast(1)
    for (b in 0 until g.n) {
        val s = signal(b)
        var sum = 0.0
        var mx = 0.0
        for (k in 0 until M) {
            val v = expSample() + if (s > 0.0 && k < carrying) s else 0.0
            sum += v
            if (v > mx) mx = v
        }
        avg[b] = (NOISE_DBM + 10.0 * log10(sum / M)).toFloat()
        peak[b] = (NOISE_DBM + 10.0 * log10(mx)).toFloat()
    }
    return Frame(avg, peak)
}

/** Real traffic does not transmit a fixed fraction of every frame. */
fun jitterDuty(base: Double) = (base * (0.3 + 1.4 * rnd.nextDouble())).coerceIn(0.03, 1.0)

fun binOf(g: Grid, mhz: Double) = ((mhz * 1e6 - g.f0) / BIN).toInt()

/** A channel [bwMHz] wide centred on [centerMHz], [snrDb] above the noise mean. */
fun channel(g: Grid, centerMHz: Double, bwMHz: Double, snrDb: Double): (Int) -> Double {
    val c = binOf(g, centerMHz)
    val half = (bwMHz * 1e6 / BIN / 2).toInt()
    val amp = 10.0.pow(snrDb / 10.0)
    return { b -> if (b in (c - half)..(c + half)) amp else 0.0 }
}

/**
 * A realistic ANALOG FPV video transmitter. FM video keeps a constant
 * envelope but sweeps the energy across the channel, so one frame shows a
 * peaked, structured shape with nulls up to ~1 MHz inside a single signal,
 * plus slow fading as the drone moves. This is the signal that a naive
 * clustering step shatters into fragments.
 */
fun fpvFrame(g: Grid, centerMHz: Double, snrDb: Double, t: Int): Frame {
    val avg = FloatArray(g.n); val peak = FloatArray(g.n)
    val c = binOf(g, centerMHz)
    val amp = 10.0.pow(snrDb / 10.0)
    val fade = 10.0.pow((sin(t * 0.07) * 2.5) / 10.0)
    val devBins = 4.0e6 / BIN
    val acc = DoubleArray(g.n); val mx = DoubleArray(g.n)
    for (k in 0 until M) {
        val inst = c + (devBins * sin((t * M + k) * 0.37) * 0.9).toInt()
        for (b in 0 until g.n) {
            var sig = 0.0
            val d = abs(b - inst)
            if (d < 8) sig += amp * fade * exp(-d * d / 12.0)
            val dc = abs(b - c)
            if (dc < devBins * 2.4) sig += amp * fade * 0.012 * exp(-dc / (devBins * 1.1))
            val v = expSample() * (1.0 + sig)
            acc[b] += v
            if (v > mx[b]) mx[b] = v
        }
    }
    for (b in 0 until g.n) {
        avg[b] = (NOISE_DBM + 10 * log10(acc[b] / M)).toFloat()
        peak[b] = (NOISE_DBM + 10 * log10(mx[b])).toFloat()
    }
    return Frame(avg, peak)
}

/** Adds the second frame's signal into the first (two transmitters at once). */
fun mix(a: Frame, b: Frame): Frame {
    val avg = FloatArray(a.avg.size); val peak = FloatArray(a.peak.size)
    for (i in avg.indices) {
        avg[i] = max(a.avg[i], b.avg[i])
        peak[i] = max(a.peak[i], b.peak[i])
    }
    return Frame(avg, peak)
}

fun run(
    name: String,
    frames: Int,
    g: Grid = G24,
    settings: ScanSettings = ScanSettings(),
    det: Detector = Detector(g.band),
    warmup: Int = 60,
    quiet: Boolean = false,
    build: (Int) -> Frame,
): DetectorResult {
    var t = 0L
    var res: DetectorResult? = null
    repeat(warmup) { val f = frame(g); res = det.process(f.avg, f.peak, g.f0, BIN, settings, t); t += 50 }
    repeat(frames) { i -> val f = build(i); res = det.process(f.avg, f.peak, g.f0, BIN, settings, t); t += 50 }
    val r = res!!
    if (!quiet) {
        println(
            "  $name -> ${r.threat} score=${r.score} hop=${r.hopChannels} " +
                r.tracks.joinToString { "[%.1f MHz/%.1f MHz %s pres=%.2f burst=%.1f]".format(it.centerMHz, it.bandwidthMHz, it.cls.short, it.presence, it.burstiness) },
        )
    }
    return r
}

/** Largest excess over its own floor that pure noise reaches, in dB. */
fun noiseMargin(g: Grid): Pair<Float, Float> {
    val det = Detector(g.band)
    var t = 0L
    var worstPeak = -99f
    var worstAvg = -99f
    repeat(200) { i ->
        val f = frame(g)
        val r = det.process(f.avg, f.peak, g.f0, BIN, ScanSettings(), t); t += 50
        if (i > 60) {
            for (b in 0 until g.n) {
                val ex = f.peak[b] - r.floorDb[b]
                if (ex > worstPeak) worstPeak = ex
            }
            for (tr in r.tracks) if (tr.excessDb > worstAvg) worstAvg = tr.excessDb
        }
    }
    return worstPeak to worstAvg
}

fun main() {
    println("== pure noise at both receiver settings ==")
    noiseAtBinWidth(BIN_20MSPS, "20 Msps")
    noiseAtBinWidth(BIN_10MSPS, "10 Msps")

    // --- 12. THE FIELD CASE: Wi-Fi bursts truncated to one sweep segment -----
    //
    // hackrf_sweep dwells ~0.2 ms on each 20 MHz step and we keep two 5 MHz
    // segments from it. A bursty 20 MHz Wi-Fi signal is therefore caught in one
    // segment and missed in its neighbours, arriving as an isolated ~5 MHz
    // cluster - squarely inside the 4-15 MHz "video width" range.
    //
    // In the field this produced three contacts reported as "likely drone
    // video" at 2432, 2447 and 2457 MHz, which are Wi-Fi channels 5, 8 and 10,
    // each seen for 0.1 s, and one of them set the run to ALERT. Two faults
    // combined: presence() is 1.0 on a track's first frame, so two frames
    // counted as "always there"; and "off the Wi-Fi grid" only tested the three
    // non-overlapping channels, so channels 5, 8 and 10 counted as clear of
    // Wi-Fi entirely.
    run {
        val det = Detector(Band.B24)
        val st = ScanSettings()
        var t = 0L
        var worst = Threat.CLEAR
        var videoClaims = 0
        val claimed = HashSet<String>()
        repeat(60) { val f = frame(G24); det.process(f.avg, f.peak, G24.f0, BIN, st, t); t += 50 }
        repeat(400) { i ->
            // a 5 MHz segment-wide burst, present for 2 frames in every 8
            val on = (i % 8) < 2
            val ch = listOf(2432.0, 2447.0, 2457.0)[(i / 8) % 3]
            val f = if (on) frame(G24, 1.0, channel(G24, ch, 5.0, 22.0)) else frame(G24)
            val r = det.process(f.avg, f.peak, G24.f0, BIN, st, t); t += 50
            if (r.threat.ordinal > worst.ordinal) worst = r.threat
            for (tr in r.tracks) {
                if (tr.cls == SignalClass.VIDEO_OFF_GRID || tr.cls == SignalClass.FPV_VIDEO) {
                    videoClaims++
                    claimed += "%.0f/%s".format(tr.centerMHz, tr.cls.short)
                }
            }
        }
        println("  12 segment-truncated Wi-Fi bursts -> worst=$worst videoClaims=$videoClaims $claimed")
        check(videoClaims == 0, "12a: a 2-frame Wi-Fi burst is never called drone video (got $videoClaims)")
        check(worst.ordinal <= Threat.WATCH.ordinal, "12b: segment-truncated Wi-Fi never alerts (got $worst)")
    }

    // --- 13. the same bursts, but a REAL link that stays put -----------------
    // The fix must not cost sensitivity: an identical 5 MHz carrier that is
    // actually continuous has to be detected.
    run {
        val det = Detector(Band.B24)
        val st = ScanSettings()
        var t = 0L
        var best = Threat.CLEAR
        var sawVideo = false
        repeat(60) { val f = frame(G24); det.process(f.avg, f.peak, G24.f0, BIN, st, t); t += 50 }
        repeat(200) {
            val f = frame(G24, 1.0, channel(G24, 2457.0, 5.0, 22.0))
            val r = det.process(f.avg, f.peak, G24.f0, BIN, st, t); t += 50
            if (r.threat.ordinal > best.ordinal) best = r.threat
            if (r.tracks.any { it.cls == SignalClass.VIDEO_OFF_GRID || it.cls == SignalClass.VIDEO_LINK }) sawVideo = true
        }
        println("  13 continuous 5 MHz carrier on ch10 -> best=$best sawVideo=$sawVideo")
        check(sawVideo, "13a: a genuinely continuous carrier is still reported as a video link")
        check(best.ordinal >= Threat.WARNING.ordinal, "13b: and still raises at least WARNING (got $best)")
    }

    println("2.4 GHz grid: ${G24.n} bins   5.8 GHz grid: ${G58.n} bins   $M samples per bin per frame\n")

    // --- 0. REGRESSION GUARD: pure noise must be silent ----------------------
    val quiet = run("0 pure noise, 15 s", 300) { frame(G24) }
    check(quiet.threat == Threat.CLEAR, "0a: 15 s of pure noise -> CLEAR")
    check(quiet.tracks.isEmpty(), "0b: no confirmed tracks on pure noise (got ${quiet.tracks.size})")
    check(quiet.hopChannels < 5, "0c: no phantom hopping on noise (got ${quiet.hopChannels})")

    val (mp, _) = noiseMargin(G24)
    println("  worst noise excess over its own peak floor: %.1f dB (threshold is 10 dB)".format(mp))
    // Individual bins DO cross 10 dB: the peak-hold of 8 FFTs of noise reaches
    // 11-13 dB above its own floor. The margin was never what kept noise out,
    // and asserting one here (with an unrealistic 32-FFT model) is what let the
    // single-bin phantom bursts reach the field. What matters is that nothing
    // survives clustering, so that is what is checked.
    println("     worst single-bin noise excess %.1f dB (bins do exceed the threshold; clustering is the filter)".format(mp))
    run {
        val det = Detector(Band.B24)
        val st = ScanSettings()
        var t = 0L
        var clusters = 0
        var worstHop = 0
        repeat(1200) {
            val f = frame(G24)
            val r = det.process(f.avg, f.peak, G24.f0, BIN, st, t); t += 50
            clusters += r.allTracks.count { it.id != Detector.RC_TRACK_ID && it.lastSeenMs == t - 50 }
            if (r.hopChannels > worstHop) worstHop = r.hopChannels
        }
        println("  0d 60 s of pure noise -> surviving clusters=$clusters worstHopChannels=$worstHop")
        check(clusters <= 60, "0d: noise almost never survives clustering (got $clusters in 1200 frames)")
        check(worstHop < 5, "0e: noise never reaches the hopping threshold (worst $worstHop channels)")
    }

    // --- 1. the real field false alarm: Wi-Fi channel 10 at 2457 MHz ---------
    val wifi = run("1 Wi-Fi ch10 normal traffic", 200) { frame(G24, jitterDuty(0.25), channel(G24, 2457.0, 20.0, 22.0)) }
    check(wifi.tracks.any { it.cls == SignalClass.WIFI_LIKE }, "1a: Wi-Fi ch10 classified WIFI (field log called it 'off the Wi-Fi grid')")
    check(wifi.threat.ordinal <= Threat.WATCH.ordinal, "1b: Wi-Fi does not raise WARNING (got ${wifi.threat})")

    var bad = 0
    val chans = listOf(2412.0, 2417.0, 2422.0, 2427.0, 2432.0, 2437.0, 2442.0, 2447.0, 2452.0, 2457.0, 2462.0, 2467.0, 2472.0)
    for (ch in chans) {
        val r = run("ch$ch", 100, quiet = true) { frame(G24, jitterDuty(0.3), channel(G24, ch, 20.0, 22.0)) }
        if (r.threat.ordinal > Threat.WATCH.ordinal) { bad++; println("    channel $ch raised ${r.threat}") }
    }
    check(bad == 0, "1c: all 13 Wi-Fi channels stay at WATCH or below ($bad raised an alarm)")

    // The hard case: an access point busy enough to look continuous. Only the
    // level-steadiness test separates it from a drone downlink.
    val busy = run("1d busy Wi-Fi ch6", 200) { frame(G24, jitterDuty(0.8), channel(G24, 2437.0, 20.0, 24.0)) }
    check(busy.threat.ordinal <= Threat.WATCH.ordinal, "1d: heavily loaded Wi-Fi stays at WATCH or below (got ${busy.threat})")

    // --- 2. a drone video link must still be caught --------------------------
    val drone = run("2 drone video 2429.5 MHz", 120) { frame(G24, 1.0, channel(G24, 2429.5, 10.0, 18.0)) }
    check(drone.threat == Threat.ALERT, "2a: continuous off-grid wideband -> ALERT (got ${drone.threat})")
    check(drone.tracks.firstOrNull()?.cls == SignalClass.VIDEO_OFF_GRID, "2b: classified VIDEO_OFF_GRID")
    check(abs((drone.tracks.firstOrNull()?.centerMHz ?: 0.0) - 2429.5) < 1.0, "2c: centre within 1 MHz")

    // --- 3. analog FPV video transmitter, Raceband R4 = 5769 MHz -------------
    val fpv = run("3 FPV VTX 5769 MHz", 120, G58, ScanSettings(bandMode = BandMode.B58)) {
        frame(G58, 1.0, channel(G58, 5769.0, 9.0, 20.0))
    }
    check(fpv.tracks.firstOrNull()?.cls == SignalClass.FPV_VIDEO, "3a: signal on an FPV channel classified FPV_VIDEO")
    check(fpv.threat == Threat.ALERT, "3b: FPV video transmitter -> ALERT (got ${fpv.threat})")

    // A 5.8 GHz Wi-Fi access point must NOT look like an FPV drone.
    val wifi58 = run("3c 5.8 Wi-Fi 5785 MHz", 150, G58, ScanSettings(bandMode = BandMode.B58)) {
        frame(G58, jitterDuty(0.3), channel(G58, 5785.0, 20.0, 22.0))
    }
    check(wifi58.threat.ordinal <= Threat.WATCH.ordinal, "3c: 5.8 GHz Wi-Fi stays at WATCH or below (got ${wifi58.threat})")

    // --- 4. hopping control link ---------------------------------------------
    val hop = run("4 hopping control link", 120) { i ->
        frame(G24, 0.15, channel(G24, 2402.0 + ((i * 37) % 78), 1.0, 26.0))
    }
    check(hop.hopChannels >= 9, "4a: hopping seen across many channels (got ${hop.hopChannels})")
    check(hop.threat.ordinal >= Threat.WARNING.ordinal, "4b: hopping -> WARNING or higher")
    val rc = hop.tracks.firstOrNull { it.cls == SignalClass.RC_CONTROL }
    check(rc != null, "4c: the RC controller link is reported as its own signal")
    check(hop.tracks.any { it.score >= Threat.ALERT.minScore }, "4d: a strong RC link reaches ALERT (got score ${rc?.score})")

    // The RC controller alone, with no video link, must still raise a detection:
    // the pilot usually powers the transmitter before the drone's video.
    val rcOnly = run("4e RC controller only", 150) { i ->
        frame(G24, 0.1, channel(G24, 2404.0 + ((i * 53) % 74), 0.9, 24.0))
    }
    check(
        rcOnly.tracks.any { it.cls == SignalClass.RC_CONTROL },
        "4e: controller on its own is detected (no drone video present)",
    )
    check(rcOnly.newlyConfirmed.isNotEmpty() || rcOnly.tracks.isNotEmpty(), "4f: the RC detection is reportable for alerts and the log")

    // --- 5. behaviour that must not regress ----------------------------------
    val ign = run("5 ignored range", 120, settings = ScanSettings(ignored = listOf(IgnoreRange(2425.0, 2434.0)))) {
        frame(G24, 1.0, channel(G24, 2429.5, 10.0, 18.0))
    }
    check(ign.threat == Threat.CLEAR, "5a: ignore list suppresses a detection")

    val long = run("6 60 s continuous", 1200) { frame(G24, 1.0, channel(G24, 2429.5, 10.0, 18.0)) }
    check(long.threat == Threat.ALERT, "6a: still ALERT after 60 s, not absorbed into the floor")

    val det = Detector(G24.band)
    run("7a signal present", 60, det = det) { frame(G24, 1.0, channel(G24, 2429.5, 10.0, 18.0)) }
    var t = 500_000L
    var gone: DetectorResult? = null
    repeat(100) { val f = frame(G24); gone = det.process(f.avg, f.peak, G24.f0, BIN, ScanSettings(), t); t += 50 }
    check(gone!!.threat == Threat.CLEAR, "7b: threat clears 5 s after the signal stops")

    val blip = run("8 short blip", 30) { i ->
        if (i < 3) frame(G24, 1.0, channel(G24, 2429.5, 10.0, 18.0)) else frame(G24)
    }
    check(blip.threat == Threat.CLEAR, "8a: a 150 ms blip does not alert")

    // --- 9. the real-world failure: a transmitting VTX that was never seen ---
    // Field report: "VTX on and video running, but it only shows frequency
    // hopping, never a drone." The FM structure was being split into narrow
    // fragments that then looked like hops.
    val vtx = run("9 analog FPV VTX, FM structure", 120, G58, ScanSettings(bandMode = BandMode.B58)) { i ->
        fpvFrame(G58, 5800.0, 25.0, i)
    }
    check(vtx.threat == Threat.ALERT, "9a: a real modulated VTX raises ALERT (got ${vtx.threat})")
    check(vtx.tracks.any { it.cls == SignalClass.FPV_VIDEO }, "9b: classified FPV_VIDEO, not hopping")
    check(vtx.tracks.size <= 2, "9c: seen as ONE signal, not shattered into fragments (got ${vtx.tracks.size})")
    val vt = vtx.tracks.first()
    check(vt.bandwidthMHz > 5.0, "9d: measured width is the real width %.1f MHz".format(vt.bandwidthMHz))
    check(vtx.hopChannels <= 3, "9e: no longer misreported as frequency hopping (got ${vtx.hopChannels})")

    // --- 10. two drones at once must stay two signals ------------------------
    val two = run("10 two VTXs at once", 120, G58, ScanSettings(bandMode = BandMode.B58)) { i ->
        mix(fpvFrame(G58, 5760.0, 24.0, i), fpvFrame(G58, 5825.0, 22.0, i + 40))
    }
    val vids = two.tracks.filter { it.cls == SignalClass.FPV_VIDEO || it.cls == SignalClass.VIDEO_OFF_GRID }
    check(vids.size >= 2, "10a: two transmitters are reported separately (got ${vids.size})")
    check(
        vids.any { abs(it.centerMHz - 5760.0) < 3.0 } && vids.any { abs(it.centerMHz - 5825.0) < 3.0 },
        "10b: both centre frequencies recovered",
    )

    // --- 11. drone video and its controller at the same time -----------------
    val both = run("11 VTX plus RC controller", 150) { i ->
        mix(
            fpvFrame(G24, 2440.0, 24.0, i),
            frame(G24, 0.1, channel(G24, 2404.0 + ((i * 53) % 74), 0.9, 24.0)),
        )
    }
    check(both.threat == Threat.ALERT, "11a: video plus controller -> ALERT")
    check(both.tracks.any { it.cls == SignalClass.RC_CONTROL }, "11b: the RC controller is still reported")
    check(
        both.tracks.any { it.cls == SignalClass.VIDEO_OFF_GRID || it.cls == SignalClass.FPV_VIDEO || it.cls == SignalClass.VIDEO_LINK },
        "11c: the video link is reported alongside it",
    )

    println(if (fails == 0) "\nALL DETECTOR TESTS PASSED" else "\n$fails DETECTOR TEST(S) FAILED")
    if (fails > 0) kotlin.system.exitProcess(1)
}
