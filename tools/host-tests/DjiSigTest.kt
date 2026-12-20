import com.drishti.lite.core.SignalClass
import com.drishti.lite.core.Track
import com.drishti.lite.core.rid.Cooperation
import com.drishti.lite.core.rid.DjiDroneId
import com.drishti.lite.core.rid.Fusion
import com.drishti.lite.core.rid.GeoFix
import com.drishti.lite.core.rid.RidProtocol
import com.drishti.lite.core.rid.RidResult
import com.drishti.lite.core.rid.RidTracker
import com.drishti.lite.core.rid.RidTransport
import com.drishti.lite.core.sig.BleObservation
import com.drishti.lite.core.sig.DroneCatalog
import com.drishti.lite.core.sig.Evidence
import com.drishti.lite.core.sig.SigKind
import com.drishti.lite.core.sig.SignatureMatcher
import com.drishti.lite.core.sig.WifiObservation
import kotlin.math.abs
import kotlin.random.Random

/*
 * DJI DroneID over Wi-Fi, and drone identification at the Wi-Fi/Bluetooth layer.
 *
 * This is the case a spectrum sweep cannot solve: a DJI in Wi-Fi mode transmits
 * inside the Wi-Fi band with Wi-Fi modulation, so by radio shape it IS an
 * access point. What separates it is what the beacon says.
 *
 * The byte vectors were built from the published layout by a separate script,
 * not from this decoder.
 */

object V {
    const val TEL_H3 = "2637125862131002D204FD0F313538314635434B4A324D334B3030319028052E78220E11B004E803F401D4FE6400FA006AFF282300C9032E208A0D1110145555494430313233343536373839414243444546"
    const val TEL_H4 = "263712DD00001002D204FD0F313538314635434B4A324D334B3030319028052E78220E11B004E803F401D4FE6400FA006AFF282300C9032E208A0D1110145555494430313233343536373839414243444546"
    const val TEL_NOGPS = "26371258621310020700BD0F313538314635434B4A324D334B3030319028052E78220E11B004E803F401D4FE6400FA006AFF282300C9032E208A0D1110145555494430313233343536373839414243444546"
    const val PURPOSE = "26371258621311313538314635434B4A324D334B3030310A44524F4E4531323334350D53757276657920666C69676874"
}

var fails = 0
fun check(ok: Boolean, what: String) { println((if (ok) "[PASS] " else "[FAIL] ") + what); if (!ok) fails++ }
fun near(a: Double?, b: Double, tol: Double = 1e-4) = a != null && abs(a - b) <= tol
fun bytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

fun wifi(
    bssid: String, ssid: String?, ouis: List<String> = emptyList(),
    rssi: Int = -55, freq: Int = 2437,
) = WifiObservation(bssid, ssid, freq, rssi, ouis)

fun track(cls: SignalClass, excessDb: Float) = Track(
    id = 1, centerMHz = 2437.0, bandwidthMHz = 18.0, peakDb = -40f, excessDb = excessDb,
    presence = 1f, burstiness = 0f, steadinessDb = 0.5f, cls = cls, confirmed = true,
    firstSeenMs = 0, lastSeenMs = 1000, score = cls.weight,
)

fun main() {
    // --- 1. the telemetry record -------------------------------------------
    run {
        val f = DjiDroneId.parse(bytes(V.TEL_H3))
        val t = f.telemetry
        println("  0x10 -> serial=${t?.serial} %.4f,%.4f home %.4f,%.4f yaw=%s product=${t?.productType}"
            .format(t?.lat ?: 0.0, t?.lon ?: 0.0, t?.homeLat ?: 0.0, t?.homeLon ?: 0.0, t?.yawDeg))
        check(t != null, "1a: a DJI DroneID telemetry element decodes")
        check(t?.serial == "1581F5CKJ2M3K001", "1b: the 16-byte serial is read exactly (${t?.serial})")
        check(near(t?.lat, 28.6139), "1c: aircraft latitude 28.6139")
        check(near(t?.lon, 77.2090), "1d: aircraft longitude 77.2090")
        check(near(t?.homeLat, 28.6100), "1e: HOME POINT latitude 28.6100 - where it took off")
        check(near(t?.homeLon, 77.2000), "1f: home point longitude 77.2000")
        check(near(t?.yawDeg, 90.0, 0.01), "1g: yaw read from centidegrees (${t?.yawDeg})")
        check(t?.productType == 16, "1h: product type is carried")
        check(t?.inAir == true && t?.motorsOn == true && t?.gpsValid == true,
            "1i: the state flags report airborne, motors on, GPS valid")
        check(t?.uuid == "UUID0123456789ABCDEF", "1j: the UUID field is read when its flag is set")
        check(DroneCatalog.makerFromSerial(t?.serial ?: "") == "DJI",
            "1k: the serial prefix resolves to DJI")
    }

    // --- 2. the header ambiguity -------------------------------------------
    // The published descriptions disagree by one byte on how much sits between
    // the OUI and the subcommand, and firmware versions differ. Both shapes
    // must decode to the same aircraft.
    run {
        val a = DjiDroneId.parse(bytes(V.TEL_H3)).telemetry
        val b = DjiDroneId.parse(bytes(V.TEL_H4)).telemetry
        println("  header variants -> ${a?.serial} / ${b?.serial}")
        check(b != null, "2a: the other documented header shape also decodes")
        check(a?.serial == b?.serial && near(b?.lat, a?.lat ?: 0.0),
            "2b: both shapes give the same aircraft")
    }

    // --- 3. validity flags are obeyed --------------------------------------
    run {
        val t = DjiDroneId.parse(bytes(V.TEL_NOGPS)).telemetry
        println("  GPS-invalid -> lat=${t?.lat} lon=${t?.lon} serial=${t?.serial}")
        check(t != null, "3a: a record with no GPS fix still decodes its identity")
        check(t?.lat == null && t?.lon == null,
            "3b: with the GPS-valid bit clear, no position is reported rather than a stale one")
        check(t?.serial == "1581F5CKJ2M3K001", "3c: and the serial is still given")
    }

    // --- 4. nothing is invented from noise ---------------------------------
    // The decoder searches for the subcommand byte, so it must reject rubbish
    // that happens to contain 0x10 or 0x11.
    run {
        val rnd = Random(4242)
        var decoded = 0
        repeat(100_000) {
            val b = ByteArray(90) { rnd.nextInt(256).toByte() }
            b[0] = 0x26; b[1] = 0x37; b[2] = 0x12
            if (!DjiDroneId.parse(b).isEmpty) decoded++
        }
        println("  100,000 random payloads under the DJI OUI -> $decoded decoded")
        check(decoded == 0, "4a: random bytes never decode to an aircraft (got $decoded)")
        check(DjiDroneId.parse(ByteArray(0)).isEmpty, "4b: an empty element is not an error")
        check(DjiDroneId.parse(bytes("FA0BBC0D")).isEmpty, "4c: a Remote ID element is not claimed as DJI")
        check(!DjiDroneId.matches(bytes("FA0BBC0D")), "4d: the OUI test rejects other vendors")
    }

    // --- 5. flight purpose -------------------------------------------------
    run {
        val p = DjiDroneId.parse(bytes(V.PURPOSE)).purpose
        println("  0x11 -> serial=${p?.serial} id=${p?.droneId} purpose=\"${p?.purpose}\"")
        check(p != null, "5a: the flight-purpose record decodes")
        check(p?.serial == "1581F5CKJ2M3K001", "5b: with the same serial")
        check(p?.purpose == "Survey flight", "5c: and the text the operator typed in")
    }

    // --- 6. it becomes an ordinary contact ---------------------------------
    // The whole point of translating into ASTM messages: the tracker, the
    // perimeter alerts, the fusion verdict and the UI need no DJI-specific code.
    run {
        val t = RidTracker()
        val msgs = DjiDroneId.toRidMessages(DjiDroneId.parse(bytes(V.TEL_H3)))
        t.onAdvert("AA:BB:CC:00:11:22", msgs, RidTransport.WIFI, -52, 1000, RidProtocol.DJI)
        val r = t.update(1100, GeoFix(28.6000, 77.2000))
        val c = r.contacts.firstOrNull()
        println("  as a contact -> ${c?.uasId} at %.0f m, operator at %.0f m, protocols=${c?.protocols}"
            .format(c?.distanceM ?: 0.0, c?.operatorDistanceM ?: 0.0))
        check(r.count == 1, "6a: a DJI aircraft becomes one ordinary contact")
        check(c?.uasId == "1581F5CKJ2M3K001", "6b: identified by its serial")
        check(near(c?.distanceM, 1777.9, 2.0), "6c: range to the aircraft is computed")
        check(near(c?.operatorDistanceM, 1112.0, 2.0), "6d: and range to the take-off point")
        check(c?.operatorLocationType == 0, "6e: marked as a take-off point, not a live operator fix")
        check(c?.protocols?.contains(RidProtocol.DJI) == true, "6f: recorded as DJI DroneID, not a standards plate")
    }

    // --- 7. signature matching, and its grading ----------------------------
    run {
        val ie = SignatureMatcher.match(wifi("AA:BB:CC:11:22:33", "whatever", listOf("26:37:12")))
        val oui = SignatureMatcher.match(wifi("60:60:1F:AA:BB:CC", null))
        val name = SignatureMatcher.match(wifi("DE:AD:BE:EF:00:01", "Mavic_Air_1234"))
        val router = SignatureMatcher.match(wifi("11:22:33:44:55:66", "BSNL-Home-5G"))
        val elrs = SignatureMatcher.match(wifi("22:33:44:55:66:77", "ExpressLRS TX"))
        val astm = SignatureMatcher.match(wifi("33:44:55:66:77:88", "x", listOf("90:3A:E6")))
        println("  signatures -> ie=${ie?.evidence} oui=${oui?.evidence}/${oui?.hidden} name=${name?.evidence} router=$router elrs=${elrs?.signature?.kind}")
        check(ie?.evidence == Evidence.VENDOR_ELEMENT, "7a: the DJI vendor element is conclusive evidence")
        check(oui?.evidence == Evidence.HARDWARE && oui.signature.name == "DJI",
            "7b: a DJI address prefix identifies the hardware")
        check(oui?.hidden == true, "7c: and a nameless network is flagged as hidden")
        check(name?.evidence == Evidence.NAME, "7d: a name like Mavic_Air_1234 ranks only as a hint")
        check(router == null, "7e: an ordinary home router matches nothing")
        check(elrs?.signature?.kind == SigKind.RC_LINK, "7f: an ExpressLRS access point is an RC link")
        check(astm?.signature?.name == "Remote ID plate", "7g: the European ASD-STAN element is recognised")
    }
    run {
        // Both a name and a vendor element: the stronger must win.
        val m = SignatureMatcher.match(wifi("60:60:1F:00:00:01", "Mavic_Air_9", listOf("26:37:12")))
        check(m?.evidence == Evidence.VENDOR_ELEMENT, "7h: the strongest evidence wins (got ${m?.evidence})")
        val b = SignatureMatcher.match(BleObservation("11:22:33:44:55:66", "DJI RC Pro", listOf(0x08AA)))
        check(b?.evidence == Evidence.HARDWARE, "7i: the DJI Bluetooth company ID identifies hardware")
    }
    run {
        check(SignatureMatcher.glob("Mavic*", "mavic_air_2") && !SignatureMatcher.glob("Mavic*", "my-mavic"),
            "7j: globs anchor at the start and ignore case")
    }

    // --- 8. fusion with the new evidence -----------------------------------
    run {
        val empty = RidResult()
        val loud = listOf(track(SignalClass.VIDEO_OFF_GRID, 30f))
        val ouiMatch = listOfNotNull(SignatureMatcher.match(wifi("60:60:1F:AA:BB:CC", null)))
        val nameOnly = listOfNotNull(SignatureMatcher.match(wifi("DE:AD:BE:EF:00:01", "Mavic_Air_1234")))

        val hw = Fusion.assess(loud, empty, true, ouiMatch)
        val hinted = Fusion.assess(loud, empty, true, nameOnly)
        val bare = Fusion.assess(emptyList(), empty, true, nameOnly)
        println("  fusion -> ${hw.cooperation} / ${hinted.cooperation} / ${bare.cooperation}")
        println("    ${hw.headline}: ${hw.detail}")
        check(hw.cooperation == Cooperation.HARDWARE_IDENTIFIED,
            "8a: a DJI address prefix with no position is HARDWARE_IDENTIFIED")
        check(hw.detail.contains("no name"), "8b: and the readout says the network is nameless")
        check(hinted.cooperation == Cooperation.UNCOOPERATIVE,
            "8c: a name hint does NOT upgrade the verdict - the loud signal still decides")
        check(hinted.detail.contains("suggestive but not proof"),
            "8d: but the hint is reported honestly alongside it")
        check(bare.cooperation == Cooperation.CLEAR,
            "8e: a name alone, with no signal, raises nothing")
    }

    // --- 9. model, product code and channel width ---------------------------
    run {
        val t = DjiDroneId.parse(bytes(V.TEL_H3)).telemetry
        println("  product code ${t?.productType} -> ${DjiDroneId.modelName(t?.productType ?: -1)}")
        check(DjiDroneId.modelName(16) == "Mavic Pro", "9a: product code 16 resolves to Mavic Pro")
        check(DjiDroneId.modelName(58) == "Mavic Air 2", "9b: and 58 to a Mavic Air 2")
        // An unpublished code must stay a number. Naming the wrong aircraft is
        // worse than naming none.
        check(DjiDroneId.modelName(200) == null, "9c: an unpublished code is not guessed at")

        val tr = RidTracker()
        tr.onAdvert("A", DjiDroneId.toRidMessages(DjiDroneId.parse(bytes(V.TEL_H3))),
            RidTransport.WIFI, -50, 1000, RidProtocol.DJI)
        val c = tr.update(1100, GeoFix(28.6000, 77.2000)).contacts.first()
        println("  contact -> model=${c.model} maker=${c.maker} code=${c.productCode} motors=${c.motorsOn}")
        check(c.model == "Mavic Pro", "9d: the model reaches the contact (${c.model})")
        check(c.maker == "DJI", "9e: and the maker")
        check(c.motorsOn == true, "9f: and the motor state")
    }
    run {
        val m = SignatureMatcher.match(
            WifiObservation("60:60:1F:AA:BB:CC", null, 2437, -48, emptyList(), channelWidthMHz = 20),
        )
        println("  radio -> ${m?.frequencyMHz} MHz, ${m?.channelWidthMHz} MHz wide")
        check(m?.frequencyMHz == 2437, "9g: the channel frequency is reported")
        check(m?.channelWidthMHz == 20, "9h: and the occupied channel width")
    }

    println(if (fails == 0) "\nALL DJI / SIGNATURE TESTS PASSED" else "\n$fails DJI / SIGNATURE TEST(S) FAILED")
    if (fails > 0) kotlin.system.exitProcess(1)
}
