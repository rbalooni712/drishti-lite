// Host test for digital FPV, 1.2 GHz video and sub-GHz RC confirmation rules.
import com.drishti.lite.core.SignalClass
import com.drishti.lite.core.Track
import com.drishti.lite.core.confirm.SideBandHunter
import com.drishti.lite.core.confirm.SideBandHunter.Narrow
import com.drishti.lite.core.confirm.SideBandHunter.WideLook

private var fails = 0
private fun check(c: Boolean, m: String) { if (c) println("  ok   $m") else { println("  FAIL $m"); fails++ } }

private fun track(f: Double, bw: Double, presence: Float = 0.9f, excess: Float = 12f) =
    Track(1, f, bw, -40f, excess, presence, 0.1f, 1f, SignalClass.entries.first(), true, 0, 0, 50)
private val video = WideLook(0.0, 1.0, 18.0, 1.0, 1.0, 1, 20.0)
private val tdd = WideLook(0.0, 1.0, 18.0, 0.9, 8.0, 3, 7.5)
private val wifi = WideLook(0.0, 1.0, 18.0, 0.52, 12.0, 10, 1.2)
private val wifiSat = WideLook(0.0, 1.0, 18.0, 0.92, 11.6, 8, 2.46)

fun main() {
    println("[1] digital FPV")
    check(video.videoLike && tdd.videoLike, "always-on and long-frame TDD read as video")
    check(!wifi.videoLike && !wifiSat.videoLike, "Wi-Fi, even saturated, does not")
    val h = SideBandHunter()
    val t0 = 1_000_000L
    val tr = listOf(track(5780.0, 18.0))
    check(h.digitalCandidate(tr, emptyList(), t0) == null, "no digital look before the analog test fails")
    h.noteAnalogMiss(5780.0, t0)
    check(h.digitalCandidate(tr, emptyList(), t0 + 100) == 5780.0, "after an analog miss: candidate")
    check(h.digitalCandidate(tr, listOf(5785.0), t0 + 100) == null, "a phone-seen AP on that channel: skipped")
    check(h.digitalCandidate(listOf(track(5780.0, 3.0)), emptyList(), t0) == null, "narrow carrier: not digital video")
    check(h.observeDigital(5780.0, video, t0) == null && h.observeDigital(5781.0, video, t0 + 2000) == null, "two looks: not yet")
    val c = h.observeDigital(5779.0, video, t0 + 4500)
    check(c != null && c.label == "Digital FPV video", "third look over 4.5 s: confirmed")
    check(h.observeDigital(5780.0, video, t0 + 20_000) != null, "keeps alive while it stays on")
    val w = SideBandHunter()
    for (k in 0 until 6) w.observeDigital(5745.0, if (k % 2 == 0) wifiSat else wifi, t0 + k * 3000L)
    check(w.observeDigital(5745.0, wifi, t0 + 20_000) == null, "Wi-Fi traffic over 20 s never confirms")
    val m = SideBandHunter()
    m.observeDigital(5800.0, video, t0); m.observeDigital(5800.0, wifi, t0 + 1000); m.observeDigital(5800.0, wifi, t0 + 2000)
    check(m.observeDigital(5800.0, video, t0 + 5000) == null, "mixed looks (2 Wi-Fi-like): no")

    println("[2] 1.2 GHz video")
    val v = SideBandHunter()
    check(v.next12Centres(t0) == listOf(1080.0, 1120.0, 1160.0, 1200.0) && v.next12Centres(t0) == listOf(1240.0, 1280.0, 1320.0, 1360.0), "all 8 channels in two looks")
    check(v.is12Candidate(WideLook(1.0, 22.0, 1.0, 1.0, 0.3, 1, 20.0)), "strong continuous carrier: line-sync look")
    check(!v.is12Candidate(WideLook(1.0, 4.0, 18.0, 1.0, 1.0, 1, 20.0)), "flat noise: no")
    v.stick12(1200.0, t0)
    check(v.next12Centres(t0 + 1) == listOf(1200.0), "after a hit: stays on that channel")

    println("[3] sub-GHz RC")
    val s = SideBandHunter()
    fun look(pri: Double, chans: List<Double>) = chans.mapIndexed { i, f -> Narrow(f, 0.15, 30.0, if (i == 0) pri else 0.0, i == 0) }
    check(s.nextSubCentre(t0) == 866.0, "starts on 866 MHz (India 865-867, Europe 863-870)")
    check(s.observeSub(866.0, look(5.0, listOf(866.13, 865.13, 866.62, 865.63)), t0) == null, "one look: not yet")
    check(s.nextSubCentre(t0 + 1) == 866.0, "a promising look holds the centre")
    val r = s.observeSub(866.0, look(5.0, listOf(865.38, 866.88, 865.88)), t0 + 8000)
    check(r != null && r.label.startsWith("Sub-GHz RC") && r.detail.contains("5.00 ms"), "second agreeing look: confirmed (${r?.label})")
    val f = SideBandHunter()
    for (k in 0 until 6) f.observeSub(866.0, look(5.0, listOf(866.0)), t0 + k * 8000L)
    check(f.observeSub(866.0, look(5.0, listOf(866.0)), t0 + 60_000) == null, "one fixed channel (no hopping): never")
    val u = SideBandHunter()
    u.observeSub(866.0, look(13.7, listOf(865.2, 866.0, 866.8)), t0)
    check(u.observeSub(866.0, look(13.7, listOf(865.2, 866.0, 866.8)), t0 + 8000) == null, "period matching no protocol: never")
    val g = SideBandHunter()
    for (k in 0 until 8) g.observeSub(866.0, look(0.0, listOf(865.2, 866.0, 866.8)).map { it.copy(rcTiming = false) }, t0 + k * 8000L)
    check(g.observeSub(866.0, look(0.0, listOf(865.2, 866.0, 866.8)).map { it.copy(rcTiming = false) }, t0 + 70_000) == null, "untimed bursts (meters, sensors): never")

    println(if (fails == 0) "\nALL SIDE-BAND TESTS PASSED" else "\nSIDE-BAND: $fails FAILED")
    if (fails != 0) kotlin.system.exitProcess(1)
}
