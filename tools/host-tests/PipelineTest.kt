import com.drishti.lite.core.Confidence
import com.drishti.lite.core.Correlate
import com.drishti.lite.core.ScanSummaryBuilder
import com.drishti.lite.core.DetectionBus
import com.drishti.lite.core.DetectionEvent
import com.drishti.lite.core.DetectionSource
import com.drishti.lite.core.SignalClass
import com.drishti.lite.core.Track
import com.drishti.lite.core.rid.GeoFix
import com.drishti.lite.core.rid.OpenDroneId
import com.drishti.lite.core.rid.RidHistory
import com.drishti.lite.core.rid.RidMessage
import com.drishti.lite.core.rid.RidTracker
import com.drishti.lite.core.rid.RidTransport
import com.drishti.lite.core.sig.SignatureMatcher
import com.drishti.lite.core.sig.SigMatch
import com.drishti.lite.core.sig.WifiObservation
import kotlin.math.abs

/*
 * The detection pipeline: Operator ID, the event bus, aircraft history and
 * duplicate suppression.
 *
 * The most important test in this file is 2c. A hardcoded SSID pattern is a
 * guess about the world. If a guess can reach the screen labelled as a caught
 * drone, the whole instrument is untrustworthy - so there must be no code path
 * from a name match to a confirmed aircraft.
 */

object V {
    // ASTM message type 5, built from the published layout by hand.
    const val OPERATOR_ID = "52004641334142433132444546343536000000000000000000"
    const val BASIC_ID = "02123135393646313233343536373839414243444500000000"
}

var fails = 0
fun check(ok: Boolean, what: String) { println((if (ok) "[PASS] " else "[FAIL] ") + what); if (!ok) fails++ }
fun bytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

fun track(cls: SignalClass, excessDb: Float = 30f) = Track(
    id = 1, centerMHz = 5800.0, bandwidthMHz = 7.0, peakDb = -40f, excessDb = excessDb,
    presence = 1f, burstiness = 0f, steadinessDb = 0.5f, cls = cls, confirmed = true,
    firstSeenMs = 0, lastSeenMs = 1000, score = cls.weight,
)

fun contact(id: String, tracker: RidTracker = RidTracker(), atMs: Long = 1000, distance: Boolean = true) =
    tracker.let { t ->
        t.onAdvert("src-$id", listOf(
            RidMessage.BasicId(1, 2, id),
            RidMessage.Location(28.6139, 77.2090, null, null, 100.0, 90.0, 10.0, 0.0, 2, 10.0),
        ), RidTransport.BLE, -60, atMs)
        t.update(atMs + 10, if (distance) GeoFix(28.6000, 77.2000) else null).contacts.first()
    }

fun main() {
    // --- 1. Operator ID, message type 5 -------------------------------------
    run {
        val m = OpenDroneId.parseBleServiceData(bytes(V.OPERATOR_ID))
            .filterIsInstance<RidMessage.OperatorId>().firstOrNull()
        println("  type 5 -> idType=${m?.idType} operator=${m?.operatorId}")
        check(m != null, "1a: an Operator ID message decodes (Fieldwatch does not decode this)")
        check(m?.operatorId == "FA3ABC12DEF456", "1b: the registration number is read exactly")
        check(m?.idType == 0, "1c: id type 0, a CAA-issued operator ID")

        val t = RidTracker()
        t.onAdvert("A", OpenDroneId.parseBleServiceData(bytes(V.BASIC_ID)), RidTransport.BLE, -60, 1000)
        t.onAdvert("A", OpenDroneId.parseBleServiceData(bytes(V.OPERATOR_ID)), RidTransport.BLE, -60, 1050)
        val c = t.update(1100, null).contacts.first()
        check(c.operatorRegistration == "FA3ABC12DEF456",
            "1d: it reaches the contact, naming the person responsible (${c.operatorRegistration})")
    }

    // --- 2. the bus, and the rule that cannot be broken ---------------------
    run {
        val bus = DetectionBus()
        val aircraft = DetectionEvent.Aircraft(1000, DetectionSource.REMOTE_ID_BLE, contact("SERIAL0001"))
        val rf = DetectionEvent.RfSignal(1000, track(SignalClass.FPV_VIDEO))
        val nameMatch = SignatureMatcher.match(WifiObservation("DE:AD:BE:EF:00:01", "Mavic_Air_1234", 2437, -50))!!
        val ouiMatch = SignatureMatcher.match(WifiObservation("60:60:1F:AA:BB:CC", null, 2437, -48))!!
        val nameEvent = DetectionEvent.fromSignature(nameMatch, 1000, wifi = true)
        val hwEvent = DetectionEvent.fromSignature(ouiMatch, 1000, wifi = true)

        bus.emit(aircraft); bus.emit(rf); bus.emit(nameEvent); bus.emit(hwEvent)
        println("  bus -> ${bus.size} entries; detections=${bus.detections(1000).size}")
        check(aircraft.confidence == Confidence.CONFIRMED, "2a: a decoded aircraft is CONFIRMED")
        check(rf.confidence == Confidence.OBSERVATION,
            "2b: a strong spectrum track is an OBSERVATION, however loud")

        // THE rule, in its current form. A catalog name is raised, because
        // the phone's radio really did receive a device advertising it and
        // the catalog holds no generic patterns. It is still not CONFIRMED:
        // only a decoded payload earns that.
        check(nameEvent is DetectionEvent.NamedNetwork,
            "2c: a received drone network name becomes a NamedNetwork")
        check(nameEvent.confidence == Confidence.PROBABLE,
            "2d: PROBABLE - real reception, self-reported name")
        check(nameEvent.confidence != Confidence.CONFIRMED,
            "2e: and never CONFIRMED, which only a decoded payload earns")
        check(!nameEvent.headline().contains("not a detection"),
            "2f: it no longer disclaims itself out of existence")
        check(hwEvent is DetectionEvent.Hardware && hwEvent.confidence == Confidence.PROBABLE,
            "2g: a received DJI address prefix is PROBABLE - real reception, silent aircraft")

        val det = bus.detections(1000)
        check(det.any { it.event is DetectionEvent.NamedNetwork },
            "2h: the actionable list now carries the named network")
        check(det.none { it.event is DetectionEvent.RfSignal },
            "2i: and still excludes bare spectrum signals")
        check(det.size == 3, "2j: aircraft, hardware and named network (got ${det.size})")
        check(bus.recent(1000).size == 4, "2k: while the full list still shows everything")

        // The case the user actually hit: the phone's Wi-Fi list shows the
        // drone by name while the app says nothing.
        val avata = SignatureMatcher.match(WifiObservation("AA:BB:CC:00:11:22", "DJI AVATA", 2437, -44))
        check(avata != null, "2l: 'DJI AVATA' matches the catalog")
        val avataEvent = DetectionEvent.fromSignature(avata!!, 2000, wifi = true)
        check(avataEvent.confidence.rank >= Confidence.PROBABLE.rank,
            "2m: and reaches the popup threshold")
        check(avataEvent.headline().contains("DJI AVATA"),
            "2n: with the name the user saw in their own network list")

        // An ordinary home network must still raise nothing at all.
        for (ssid in listOf("JioFiber-5G", "Airtel_9099", "TP-Link_4A2C", "iPhone", "Mini-Router")) {
            check(SignatureMatcher.match(WifiObservation("11:22:33:44:55:66", ssid, 2437, -40)) == null,
                "2o: an ordinary network named '$ssid' matches nothing")
        }
    }

    // --- 3. duplicate suppression -------------------------------------------
    run {
        val bus = DetectionBus(dedupeWindowMs = 10_000)
        val c = contact("SERIAL0002")
        var newCount = 0
        // the same aircraft re-broadcasting once a second for a minute
        for (i in 0 until 60) {
            if (bus.emit(DetectionEvent.Aircraft(1000L + i * 1000, DetectionSource.REMOTE_ID_BLE, c))) newCount++
        }
        val entry = bus.history().first()
        println("  60 identical broadcasts -> ${bus.size} entr(ies), counted ${entry.count}, reported new $newCount times")
        check(bus.size <= 7, "3a: a minute of repeats does not become 60 rows (got ${bus.size})")
        check(entry.count > 1, "3b: repeats are counted, not lost")
        check(newCount < 10, "3c: and only the first of each window is reported as new")
    }
    run {
        // Distinct-message counting in the tracker: an unchanged Location sent
        // again is the same message, and should not inflate the count.
        val t = RidTracker()
        val same = listOf<RidMessage>(RidMessage.Location(28.6, 77.2, null, null, 50.0, 10.0, 1.0, 0.0, 2, 10.0))
        repeat(20) { t.onAdvert("A", same, RidTransport.BLE, -60, 1000L + it * 100) }
        val c1 = t.update(4000, null).contacts.first()
        val t2 = RidTracker()
        repeat(20) { i ->
            t2.onAdvert("A", listOf<RidMessage>(
                RidMessage.Location(28.6 + i * 1e-4, 77.2, null, null, 50.0, 10.0, 1.0, 0.0, 2, 10.0),
            ), RidTransport.BLE, -60, 1000L + i * 100)
        }
        val c2 = t2.update(4000, null).contacts.first()
        println("  message counts -> parked=${c1.messages} moving=${c2.messages}")
        check(c1.messages == 1, "3d: a parked aircraft repeating itself counts 1 message (got ${c1.messages})")
        check(c2.messages == 20, "3e: a moving one counts every update (got ${c2.messages})")
    }

    // --- 4. aircraft history and passes -------------------------------------
    run {
        val h = RidHistory(quietMs = 60_000)
        val tr = RidTracker()
        // one visit of 30 seconds
        for (i in 0 until 30) h.observe(contact("AIRCRAFT-A", tr, 1_000L + i * 1000), 1_000L + i * 1000)
        check(h.passCount("AIRCRAFT-A") == 1, "4a: thirty sightings in one visit are one pass")
        check(!h.isReturning("AIRCRAFT-A"), "4b: and it is not yet a returning aircraft")

        // comes back two hours later
        val later = 1_000L + 2 * 3600 * 1000
        for (i in 0 until 5) h.observe(contact("AIRCRAFT-A", tr, later + i * 1000), later + i * 1000)
        println("  history -> passes=${h.passCount("AIRCRAFT-A")} returning=${h.isReturning("AIRCRAFT-A")}")
        check(h.passCount("AIRCRAFT-A") == 2, "4c: a visit after a quiet gap is a second pass")
        check(h.isReturning("AIRCRAFT-A"), "4d: and it is now flagged as returning")

        val rec = h.records().first { it.uasId == "AIRCRAFT-A" }
        check(rec.closestEverM() != null && abs(rec.closestEverM()!! - 1777.9) < 2.0,
            "4e: closest approach is kept across passes (%.0f m)".format(rec.closestEverM() ?: 0.0))
        h.observe(contact("AIRCRAFT-B", RidTracker(), later), later)
        check(h.size == 2, "4f: separate serials are separate records")
    }

    // --- 5. the engines stay independent ------------------------------------
    run {
        // No spectrum value can reach the Remote ID decoder: it takes bytes, and
        // the detector produces floats. This asserts the type-level separation
        // the architecture relies on.
        val spectrumAsBytes = ByteArray(25) { 0x7F }
        val msgs = OpenDroneId.parseBleServiceData(spectrumAsBytes)
        println("  25 bytes of 0x7F fed to the decoder -> ${msgs.size} messages")
        check(msgs.isEmpty(), "5a: arbitrary bytes do not decode into Remote ID messages")
        val bus = DetectionBus()
        bus.emit(DetectionEvent.RfSignal(1000, track(SignalClass.FPV_VIDEO, 40f)))
        check(bus.detections(1000).isEmpty(),
            "5b: a 40 dB spectrum signal alone never appears in the detections list")
    }

    // --- 6. correlating an identity with a sweep measurement ----------------
    //
    // The honest way to present a Wi-Fi find as a 2.4 GHz detection: the sweep
    // really did measure the signal, so its own figures may be shown beside the
    // identity. When no track overlaps, that is reported rather than invented.
    run {
        val onChannel = Track(
            id = 1, centerMHz = 2437.0, bandwidthMHz = 18.0, peakDb = -42f, excessDb = 28f,
            presence = 1f, burstiness = 0f, steadinessDb = 0.5f, cls = SignalClass.WIFI_LIKE,
            confirmed = true, firstSeenMs = 0, lastSeenMs = 1000, score = 5,
        )
        val elsewhere = onChannel.copy(id = 2, centerMHz = 5800.0, bandwidthMHz = 7.0)
        println("  correlate -> " + Correlate.measurementLine(
            Correlate.trackFor(2437, 20, listOf(onChannel)), 2437, 20))
        check(Correlate.trackFor(2437, 20, listOf(onChannel)) === onChannel,
            "6a: a drone's Wi-Fi channel is tied to the sweep track covering it")
        check(Correlate.trackFor(2437, 20, listOf(elsewhere)) == null,
            "6b: a track in another band is not claimed as the same emitter")
        check(Correlate.trackFor(null, null, listOf(onChannel)) == null,
            "6c: with no channel known, nothing is linked")
        check(Correlate.measurementLine(onChannel, 2437, 20).contains("+28 dB"),
            "6d: the sweep's own level is what gets reported")
        check(Correlate.measurementLine(null, 2437, 20).contains("no RF signature"),
            "6e: and an unlinked identity says so rather than borrowing a figure")
    }

    // --- 7. the scan summary ------------------------------------------------
    run {
        val b = ScanSummaryBuilder(0)
        val tr = RidTracker()
        val video = Track(
            id = 1, centerMHz = 5806.0, bandwidthMHz = 7.9, peakDb = -45f, excessDb = 26f,
            presence = 1f, burstiness = 0f, steadinessDb = 0.5f, cls = SignalClass.FPV_VIDEO,
            confirmed = true, firstSeenMs = 0, lastSeenMs = 1000, score = 85,
        )
        val rc = video.copy(id = 2, centerMHz = 2440.0, bandwidthMHz = 0.8, cls = SignalClass.RC_CONTROL)
        tr.onAdvert("A", listOf(
            RidMessage.BasicId(1, 2, "1581F5CKJ2M3K001"),
            RidMessage.Location(28.6139, 77.2090, null, null, 100.0, 90.0, 10.0, 0.0, 2, 10.0),
            RidMessage.System(28.6100, 77.2000, null, 0),
            RidMessage.Vendor("DJI", 16, "Mavic Pro", null, true),
        ), RidTransport.WIFI, -50, 1000)
        val rid = tr.update(1100, GeoFix(28.6000, 77.2000))
        // held for twenty seconds
        for (t in 1000L..21_000L step 500) b.observe(listOf(video, rc), rid, emptyList(), t)

        val sum = b.build(21_500, "2.4 + 5.8")
        println(sum.toText().lines().take(9).joinToString("\n"))
        check(sum.identifiedAircraft == 1, "7a: one identified aircraft (got ${sum.identifiedAircraft})")
        check(sum.rcLinks == 1, "7b: one control link (got ${sum.rcLinks})")
        check(sum.unidentifiedSignals == 1, "7c: one unidentified signal (got ${sum.unidentifiedSignals})")
        val dji = sum.contacts.first { it.identity != null }
        check(dji.model == "Mavic Pro", "7d: the model is in the summary")
        check(dji.category == "Multirotor", "7e: and the aircraft category in words")
        check(dji.lat != null && dji.operatorLat != null, "7f: with the drone AND operator coordinates")
        check(dji.closestM != null, "7g: and the closest approach")
        val fpv = sum.contacts.first { it.kind == "FPV-VIDEO" }
        check(fpv.centreMHz != null && fpv.bandwidthMHz != null,
            "7h: an unidentified signal still carries frequency and bandwidth")
        check(sum.toText().contains("same drone counted twice"),
            "7i: and the summary warns when an identity could not be tied to a signal")
        check(sum.toCsv().lines().first().startsWith("kind,identity,model"),
            "7j: the CSV carries a header")
        check(sum.toCsv().lines().size >= 4, "7k: and one row per contact")
        check(dji.heldMs in 19_000..22_000, "7l: held time is right (${dji.heldMs} ms)")
    }

    println(if (fails == 0) "\nALL PIPELINE TESTS PASSED" else "\n$fails PIPELINE TEST(S) FAILED")
    if (fails > 0) kotlin.system.exitProcess(1)
}
