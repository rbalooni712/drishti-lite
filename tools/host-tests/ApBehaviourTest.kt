import com.drishti.lite.core.SignalClass
import com.drishti.lite.core.Track
import com.drishti.lite.core.sig.ApBehaviour
import com.drishti.lite.core.sig.SignatureMatcher
import com.drishti.lite.core.sig.WifiObservation
import kotlin.random.Random

private var failures = 0
private fun check(ok: Boolean, what: String) {
    println((if (ok) "[PASS] " else "[FAIL] ") + what)
    if (!ok) failures++
}

private fun obs(bssid: String, ssid: String?, rssi: Int, freq: Int = 2437) =
    WifiObservation(bssid, ssid, freq, rssi, channelWidthMHz = 20)

private fun videoTrack(freq: Double) = Track(
    id = 1, centerMHz = freq, bandwidthMHz = 18.0, peakDb = -42f, excessDb = 24f,
    presence = 0.95f, burstiness = 1.1f, steadinessDb = 1.2f,
    cls = SignalClass.VIDEO_LINK, confirmed = true,
    firstSeenMs = 0, lastSeenMs = 60_000, score = 62,
)

private const val SCAN = 10_000L   // one Wi-Fi scan every 10 s

fun main() {
    println("== behavioural Wi-Fi: no name list, no vendor table ==")

    // ---- 1. a building. Fixed routers, ordinary jitter, for an hour. -------
    run {
        val b = ApBehaviour()
        val rng = Random(7)
        val aps = (1..40).map { "AA:BB:CC:00:%02X:01".format(it) to -30 - rng.nextInt(55) }
        var t = 0L
        var findings = 0
        while (t < 60 * 60_000L) {
            aps.forEach { (bssid, base) ->
                b.observe(obs(bssid, "Home_$bssid", base + rng.nextInt(-2, 3)), t)
            }
            findings += b.assess(t, emptyList()).size
            t += SCAN
        }
        check(findings == 0, "1a: 40 fixed routers over an hour raise nothing (got $findings)")
    }

    // ---- 2. a neighbour streaming video, established ----------------------
    run {
        val b = ApBehaviour()
        val rng = Random(11)
        var t = 0L
        while (t < 40 * 60_000L) {
            b.observe(obs("11:22:33:44:55:66", "Neighbour_5G", -48 + rng.nextInt(-2, 3)), t)
            t += SCAN
        }
        val f = b.assess(t, listOf(videoTrack(2437.0)))
        check(f.isEmpty(), "2a: an established network on a video-carrying channel is exempt (got ${f.size})")
    }

    // ---- 3. a phone hotspot in a passing car: arrives AND moves -----------
    run {
        val b = ApBehaviour()
        var t = 0L
        // rises then falls as the car passes - swings hard, but no video
        val levels = listOf(-85, -78, -70, -62, -58, -61, -69, -77, -86)
        levels.forEach { b.observe(obs("DE:AD:00:11:22:33", "Pixel_7420", it), t); t += SCAN }
        val f = b.assess(t, emptyList())
        check(f.isEmpty(), "3a: a hotspot passing in a car does not reach the bar (got ${f.size})")
    }

    // ---- 4. a drone: arrives, moves, and its channel carries video --------
    run {
        val b = ApBehaviour()
        var t = 0L
        listOf(-80, -72, -64, -55, -48).forEach {
            b.observe(obs("99:88:77:66:55:44", "SkyRunner_X", it), t); t += SCAN
        }
        val f = b.assess(t, listOf(videoTrack(2437.0)))
        check(f.size == 1, "4a: an arriving, closing aircraft on a video channel is found (got ${f.size})")
        if (f.isNotEmpty()) {
            check(f[0].score >= ApBehaviour.THRESHOLD, "4b: score ${f[0].score} clears the bar")
            check(!f[0].headline().contains("DJI"), "4c: and names no maker it cannot know")
            check(f[0].reasons.any { it.contains("continuous") }, "4d: the sweep is cited as the reason")
            println("       -> ${f[0].headline()}  [${f[0].reasons.joinToString("; ")}]")
        }
    }

    // ---- 5. a drone with a hidden SSID, barely moving yet ------------------
    run {
        val b = ApBehaviour()
        var t = 0L
        listOf(-60, -59, -61, -60).forEach {
            b.observe(WifiObservation("55:44:33:22:11:00", null, 2437, it, channelWidthMHz = 20), t)
            t += SCAN
        }
        val f = b.assess(t, listOf(videoTrack(2437.0)))
        check(f.size == 1, "5a: a hidden, newly arrived AP on a video channel is found (got ${f.size})")
        if (f.isNotEmpty()) check(f[0].headline().contains("hidden"), "5b: and is described as hidden")
    }

    // ---- 6. a renamed drone on a band the sweep is not watching -----------
    run {
        val b = ApBehaviour()
        var t = 0L
        listOf(-82, -74, -66, -57).forEach {
            b.observe(obs("12:34:56:78:9A:BC", "mynetwork", it), t); t += SCAN
        }
        // Sweep is on 5.8 GHz, so it has nothing to say about 2.4.
        val f = b.assess(t, emptyList())
        check(f.isEmpty(),
            "6a: with no sweep corroboration nothing is raised - the known cost " +
                "of the gate, and the reason a 2.4 GHz drone can be missed while " +
                "the sweep is on 5.8 (got ${f.size})")
        // The same aircraft, once the sweep is watching its band.
        val f2 = b.assess(t, listOf(videoTrack(2437.0)))
        check(f2.size == 1, "6b: and is found the moment the sweep covers that band (got ${f2.size})")
    }

    // ---- 7. an AP that arrives and sits still is NOT a drone --------------
    run {
        val b = ApBehaviour()
        var t = 0L
        repeat(6) { b.observe(obs("00:11:00:11:00:11", "GuestWiFi", -55), t); t += SCAN }
        val f = b.assess(t, emptyList())
        check(f.isEmpty(), "7a: a newly switched-on router that does not move raises nothing")
    }

    // ---- 8. false-positive rate over a busy, churning scene ---------------
    run {
        val b = ApBehaviour()
        val rng = Random(2026)
        var t = 0L
        val flagged = HashSet<String>()
        var scans = 0
        // 30 fixed routers + a stream of transient phones walking past
        val fixed = (1..30).map { "FF:EE:00:00:%02X:01".format(it) to -35 - rng.nextInt(50) }
        while (t < 90 * 60_000L) {
            fixed.forEach { (b2, base) -> b.observe(obs(b2, "Fixed_$b2", base + rng.nextInt(-3, 4)), t) }
            // a passer-by every few scans, present for 3-6 scans, drifting
            if (rng.nextInt(4) == 0) {
                val who = "0A:0B:%02X:%02X:%02X:%02X".format(
                    rng.nextInt(256), rng.nextInt(256), rng.nextInt(256), rng.nextInt(256))
                var lvl = -88 + rng.nextInt(10)
                repeat(3 + rng.nextInt(4)) { k ->
                    b.observe(obs(who, "phone-$who", lvl), t + k * SCAN)
                    lvl += rng.nextInt(-6, 9)
                }
            }
            b.assess(t, listOf(videoTrack(2437.0))).forEach { flagged += it.ap.bssid }
            scans++
            t += SCAN
        }
        val perHour = flagged.size * 3600.0 / (90 * 60)
        println("       churning scene: ${flagged.size} distinct networks flagged over $scans scans (%.2f/hour)".format(perHour))
        check(perHour < 1.0,
            "8a: under one false alarm an hour in a busy street scene, WITH the sweep " +
                "reporting continuous video on the shared channel the whole time (got %.2f)".format(perHour))
    }

    // ---- 9. the ten DJI address blocks ------------------------------------
    run {
        // Every MA-L block registered to SZ DJI TECHNOLOGY CO.,LTD, from the
        // IEEE registry. A Mini 3 or Mini 4 whose Wi-Fi interface sits in any
        // of these is caught by hardware, whatever its network is called.
        val blocks = listOf(
            "04:A8:5A", "0C:9A:E6", "34:D2:62", "48:1C:B9", "4C:43:F6",
            "58:B8:58", "60:60:1F", "88:29:85", "8C:58:23", "E4:7A:2C",
        )
        var hit = 0
        for (b in blocks) {
            // Renamed network, so no name rule can help. Hardware must carry it.
            val m = SignatureMatcher.match(WifiObservation("$b:11:22:33", "my-network", 5765, -45))
            if (m?.signature?.name == "DJI") hit++
        }
        check(hit == blocks.size, "9a: all ${blocks.size} DJI blocks match a renamed network (got $hit)")

        val hidden = SignatureMatcher.match(
            WifiObservation("4C:43:F6:AA:BB:CC", null, 5765, -45),
        )
        check(hidden != null, "9b: and a DJI aircraft broadcasting no name at all")

        // Blocks that belong to DJI but do not fly must stay out.
        check(SignatureMatcher.match(WifiObservation("F8:40:68:11:22:33", "x", 2437, -45)) == null,
            "9c: DJI Ronin gimbals are not in the catalog")
        check(SignatureMatcher.match(WifiObservation("20:1F:55:11:22:33", "x", 2437, -45)) == null,
            "9d: nor Osmo cameras")
    }

    println(if (failures == 0) "\nALL AP BEHAVIOUR TESTS PASSED" else "\n$failures TEST(S) FAILED")
    if (failures > 0) kotlin.system.exitProcess(1)
}
