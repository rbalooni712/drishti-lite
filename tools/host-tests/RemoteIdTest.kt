import com.drishti.lite.core.SignalClass
import com.drishti.lite.core.Track
import com.drishti.lite.core.rid.Cooperation
import com.drishti.lite.core.rid.Fusion
import com.drishti.lite.core.rid.Geo
import com.drishti.lite.core.rid.GeoFix
import com.drishti.lite.core.rid.OpenDroneId
import com.drishti.lite.core.rid.RidMessage
import com.drishti.lite.core.rid.RidResult
import com.drishti.lite.core.rid.RidSettings
import com.drishti.lite.core.rid.RidTracker
import com.drishti.lite.core.rid.RidTransport
import com.drishti.lite.core.rid.WifiScanPacer
import kotlin.math.abs

/*
 * ASTM F3411 / OpenDroneID decoding, tracking and fusion.
 *
 * The byte vectors below were built from the published message layout with an
 * independent script, not from this decoder, so they test the decoder rather
 * than agree with it. Each is 25 bytes, hand-checked field by field.
 */

object V {
    const val BASIC_ID  = "02123135393646313233343536373839414243444500000000"
    const val LOCATION  = "12205A280478220E119028052E0000C0089808A00000000000"
    const val SYSTEM    = "4201208A0D1100C9032E000000000000000034080000000000"
    const val SELF_ID   = "320053555256455920464C4947485400000000000000000000"
    const val AUTH      = "2210000840C333690000000000000000000000000000000000"
    const val BLE_LOC   = "0D0512205A280478220E119028052E0000C0089808A00000000000"
    const val WIFI_LOC  = "0712205A280478220E119028052E0000C0089808A00000000000"
    const val BLE_PACK  = "0D09F219030212313539364631323334353637383941424344450000000012205A280478220E119028052E0000C0089808A000000000004201208A0D1100C9032E000000000000000034080000000000"
    const val LOC_NONE  = "1220FFFF000000000000000000000000000000000000000000"
    const val LOC_FAST  = "12211E640078220E119028052E000000000000000000000000"
    const val LOC_EW    = "12221E280078220E119028052E000000000000000000000000"
    const val LOC_EMERG = "12305A280078220E119028052E000000000000000000000000"
}

var fails = 0
fun check(ok: Boolean, what: String) { println((if (ok) "[PASS] " else "[FAIL] ") + what); if (!ok) fails++ }
fun near(a: Double?, b: Double, tol: Double = 1e-4) = a != null && abs(a - b) <= tol

fun bytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
fun ble(hex: String) = OpenDroneId.parseBleServiceData(bytes(hex))
fun raw(hex: String) = OpenDroneId.parseBleServiceData(bytes(hex))

fun track(
    cls: SignalClass, excessDb: Float, centerMHz: Double = 5800.0, confirmed: Boolean = true,
) = Track(
    id = 1, centerMHz = centerMHz, bandwidthMHz = 7.0, peakDb = -40f, excessDb = excessDb,
    presence = 1f, burstiness = 0f, steadinessDb = 0.5f, cls = cls, confirmed = confirmed,
    firstSeenMs = 0, lastSeenMs = 1000, score = cls.weight,
)

fun main() {
    // --- 1. Basic ID ---------------------------------------------------------
    run {
        val m = raw(V.BASIC_ID).filterIsInstance<RidMessage.BasicId>().firstOrNull()
        println("  basic id -> ${m?.uasId} idType=${m?.idType} uaType=${m?.uaType}")
        check(m != null, "1a: a Basic ID message is decoded")
        check(m?.uasId == "1596F123456789ABCDE", "1b: the serial is read exactly (${m?.uasId})")
        check(m?.idType == OpenDroneId.ID_TYPE_SERIAL, "1c: id type 1 is a CTA-2063 serial")
        check(m?.uaType == 2, "1d: aircraft type 2, a multirotor")
        val mfr = OpenDroneId.manufacturerCode(m?.uasId ?: "", m?.idType ?: 0)
        check(mfr == "1596", "1e: the manufacturer code comes off the serial ($mfr)")
    }

    // --- 2. Location ---------------------------------------------------------
    run {
        val m = raw(V.LOCATION).filterIsInstance<RidMessage.Location>().firstOrNull()
        println("  location -> %.4f %.4f geo=%s agl=%s hdg=%s spd=%s vs=%s acc=%s"
            .format(m?.lat ?: 0.0, m?.lon ?: 0.0, m?.geodeticAltM, m?.heightAboveTakeoffM,
                    m?.headingDeg, m?.speedMps, m?.vspeedMps, m?.horizontalAccuracyM))
        check(near(m?.lat, 28.6139), "2a: latitude decodes to 28.6139")
        check(near(m?.lon, 77.2090), "2b: longitude decodes to 77.2090")
        check(near(m?.geodeticAltM, 120.0, 0.5), "2c: geodetic altitude 120 m")
        check(near(m?.heightAboveTakeoffM, 100.0, 0.5), "2d: height above take-off 100 m")
        check(near(m?.headingDeg, 90.0, 0.5), "2e: heading 90 degrees")
        check(near(m?.speedMps, 10.0, 0.01), "2f: ground speed 10 m/s on the fine scale")
        check(near(m?.vspeedMps, 2.0, 0.01), "2g: climbing at 2 m/s")
        check(near(m?.horizontalAccuracyM, 10.0, 0.01), "2h: horizontal accuracy under 10 m")
        check(m?.status == 2, "2i: operational status 2, airborne")
    }

    // --- 3. the encodings that are easy to get wrong -------------------------
    run {
        val fast = raw(V.LOC_FAST).filterIsInstance<RidMessage.Location>().first()
        check(near(fast.speedMps, 138.75, 0.01),
            "3a: the coarse speed scale continues from the fine one (%.2f m/s)".format(fast.speedMps ?: 0.0))
        val ew = raw(V.LOC_EW).filterIsInstance<RidMessage.Location>().first()
        check(near(ew.headingDeg, 210.0, 0.5),
            "3b: the east/west flag adds 180 degrees (${ew.headingDeg})")
        val none = raw(V.LOC_NONE).filterIsInstance<RidMessage.Location>().first()
        check(none.headingDeg == null, "3c: direction 255 means unknown, not 255 degrees")
        check(none.speedMps == null, "3d: speed 255 means unknown")
        check(none.lat == null && none.lon == null,
            "3e: a zero position is unknown, not the Gulf of Guinea (${none.lat}, ${none.lon})")
        val em = raw(V.LOC_EMERG).filterIsInstance<RidMessage.Location>().first()
        check(em.status == OpenDroneId.STATUS_EMERGENCY, "3f: an emergency status is read")
    }

    // --- 4. System, Self-ID, Auth -------------------------------------------
    run {
        val s = raw(V.SYSTEM).filterIsInstance<RidMessage.System>().first()
        println("  system -> operator %.4f %.4f alt=%s kind=%d"
            .format(s.operatorLat ?: 0.0, s.operatorLon ?: 0.0, s.operatorAltM, s.operatorLocationType))
        check(near(s.operatorLat, 28.6100), "4a: the OPERATOR latitude is decoded")
        check(near(s.operatorLon, 77.2000), "4b: the operator longitude is decoded")
        check(near(s.operatorAltM, 50.0, 0.5), "4c: operator altitude 50 m")
        check(s.operatorLocationType == 1, "4d: operator position is live GPS, not the take-off point")
        val sid = raw(V.SELF_ID).filterIsInstance<RidMessage.SelfId>().first()
        check(sid.text == "SURVEY FLIGHT", "4e: the operator's own text is read ('${sid.text}')")
        val a = raw(V.AUTH).filterIsInstance<RidMessage.Auth>().first()
        check(a.authType == 1 && a.page == 0 && a.length == 8, "4f: an Auth page 0 header is read")
    }

    // --- 5. framing: BLE, Wi-Fi and message packs ---------------------------
    run {
        val b = OpenDroneId.parseBleServiceData(bytes(V.BLE_LOC))
        val w = OpenDroneId.parseWifiVendorIe(bytes(V.WIFI_LOC))
        val p = OpenDroneId.parseBleServiceData(bytes(V.BLE_PACK))
        println("  framing -> ble=${b.size} wifi=${w.size} pack=${p.size} ${p.map { it::class.simpleName }}")
        check(b.size == 1 && b[0] is RidMessage.Location, "5a: a BLE advert with the 0x0D header decodes")
        check(w.size == 1 && w[0] is RidMessage.Location,
            "5b: a Wi-Fi vendor IE, one byte shorter, decodes to the same thing")
        check(near((b[0] as RidMessage.Location).lat, (w[0] as RidMessage.Location).lat ?: 0.0),
            "5c: both transports give the same position")
        check(p.size == 3, "5d: a message pack yields all three messages (got ${p.size})")
        check(p.any { it is RidMessage.BasicId } && p.any { it is RidMessage.Location } &&
            p.any { it is RidMessage.System }, "5e: identity, position and operator all present")
        check(OpenDroneId.parseBleServiceData(ByteArray(0)).isEmpty(), "5f: an empty advert is not an error")
        check(OpenDroneId.parseBleServiceData(bytes("0D05121234")).isEmpty(),
            "5g: a truncated advert is discarded rather than half-read")
    }

    // --- 6. geometry ---------------------------------------------------------
    run {
        val d = Geo.distanceM(28.6000, 77.2000, 28.6139, 77.2090)
        val br = Geo.bearingDeg(28.6000, 77.2000, 28.6139, 77.2090)
        println("  geo -> %.1f m, bearing %.1f (%s)".format(d, br, Geo.compass(br)))
        check(abs(d - 1777.9) < 2.0, "6a: distance matches an independent haversine (%.1f m)".format(d))
        check(br > 25 && br < 40, "6b: bearing is north-east (%.1f)".format(br))
        check(Geo.compass(0.0) == "N" && Geo.compass(90.0) == "E" && Geo.compass(225.0) == "SW",
            "6c: compass points are right")
    }

    // --- 7. tracking: Location has no identity of its own -------------------
    run {
        val t = RidTracker()
        // Messages arrive on separate adverts from the same radio. Only the
        // source address ties the position to the serial.
        t.onAdvert("AA:BB:CC:DD:EE:FF", raw(V.BASIC_ID), RidTransport.BLE, -62, 1000)
        t.onAdvert("AA:BB:CC:DD:EE:FF", raw(V.LOCATION), RidTransport.BLE, -62, 1100)
        t.onAdvert("AA:BB:CC:DD:EE:FF", raw(V.SYSTEM), RidTransport.BLE, -62, 1200)
        val r = t.update(1300, GeoFix(28.6000, 77.2000))
        val c = r.contacts.firstOrNull()
        println("  track -> ${r.count} contact(s): ${c?.uasId} at %.0f m %s, operator %.0f m"
            .format(c?.distanceM ?: 0.0, c?.bearingDeg?.let { Geo.compass(it) }, c?.operatorDistanceM ?: 0.0))
        check(r.count == 1, "7a: three adverts from one radio are one aircraft (got ${r.count})")
        check(c?.uasId == "1596F123456789ABCDE", "7b: the position is joined to the serial")
        check(near(c?.distanceM, 1777.9, 2.0), "7c: distance to the aircraft is computed")
        check(near(c?.operatorDistanceM, 1112.0, 2.0), "7d: and distance to the operator")
        check(c?.heightAboveTakeoffM != null, "7e: height is carried through")
        check(r.newlyIdentified.size == 1, "7f: it is reported as newly identified once")
        check(t.update(1400, GeoFix(28.6000, 77.2000)).newlyIdentified.isEmpty(),
            "7g: and not reported as new again")
    }

    // --- 8. one aircraft on both radios is one contact ----------------------
    run {
        val t = RidTracker()
        t.onAdvert("AA:BB:CC:DD:EE:FF", raw(V.BASIC_ID), RidTransport.BLE, -60, 1000)
        t.onAdvert("11:22:33:44:55:66", raw(V.BASIC_ID), RidTransport.WIFI, -70, 1000)
        t.onAdvert("11:22:33:44:55:66", raw(V.LOCATION), RidTransport.WIFI, -70, 1050)
        val r = t.update(1100, null)
        println("  dual transport -> ${r.count} contact(s), transports=${r.contacts.firstOrNull()?.transports}")
        check(r.count == 1, "8a: the same serial on BLE and Wi-Fi is one aircraft (got ${r.count})")
        check(r.contacts.first().transports.size == 2, "8b: both transports are recorded")
        check(r.contacts.first().rssi == -60, "8c: the stronger reading is kept")
    }

    // --- 9. timeout, perimeter and swarm ------------------------------------
    run {
        val t = RidTracker(RidSettings(perimeterM = 2000, timeoutMs = 5_000))
        t.onAdvert("A", raw(V.BASIC_ID), RidTransport.BLE, -60, 0)
        t.onAdvert("A", raw(V.LOCATION), RidTransport.BLE, -60, 0)
        val here = GeoFix(28.6000, 77.2000)
        val first = t.update(100, here)
        check(first.perimeterBreaches.size == 1, "9a: crossing inside the perimeter fires once")
        check(t.update(200, here).perimeterBreaches.isEmpty(), "9b: and does not fire every frame after")
        check(t.update(9_000, here).count == 0, "9c: an aircraft not heard for the timeout is dropped")
    }
    run {
        val t = RidTracker(RidSettings(swarmCount = 3, swarmWindowMs = 60_000))
        for (i in 1..3) {
            val id = "0%03dF00000000000000%d".format(i, i)
            val m = listOf<RidMessage>(RidMessage.BasicId(1, 2, id))
            t.onAdvert("src$i", m, RidTransport.BLE, -60, i * 1000L)
        }
        val r = t.update(4000, null)
        println("  swarm -> ${r.count} aircraft, recentlyAppeared=${r.recentlyAppeared}, swarm=${r.swarm}")
        check(r.count == 3, "9d: three distinct serials are three aircraft")
        check(r.swarm, "9e: three new aircraft inside the window is a swarm")
    }

    // --- 10. fusion: what the two sensors mean together ---------------------
    run {
        val ridWith = RidTracker().let { t ->
            t.onAdvert("A", raw(V.BASIC_ID), RidTransport.BLE, -60, 0)
            t.onAdvert("A", raw(V.LOCATION), RidTransport.BLE, -60, 0)
            t.onAdvert("A", raw(V.SYSTEM), RidTransport.BLE, -60, 0)
            t.update(100, GeoFix(28.6000, 77.2000))
        }
        val empty = RidResult()
        val loud = listOf(track(SignalClass.FPV_VIDEO, 30f))
        val faint = listOf(track(SignalClass.FPV_VIDEO, 12f))
        val wifiOnly = listOf(track(SignalClass.WIFI_LIKE, 30f, 2437.0))

        val a = Fusion.assess(loud, ridWith, true)
        val b = Fusion.assess(loud, empty, true)
        val c = Fusion.assess(faint, empty, true)
        val d = Fusion.assess(emptyList(), ridWith, true)
        val e = Fusion.assess(emptyList(), empty, true)
        val f = Fusion.assess(loud, empty, false)
        val g = Fusion.assess(wifiOnly, empty, true)
        println("  fusion -> ${a.cooperation} / ${b.cooperation} / ${c.cooperation} / ${d.cooperation} / ${e.cooperation} / ${f.cooperation} / ${g.cooperation}")
        println("    identified: ${a.detail}")
        println("    uncooperative: ${b.headline}")
        check(a.cooperation == Cooperation.IDENTIFIED, "10a: RF plus Remote ID is an identified aircraft")
        check(a.detail.contains("Operator"), "10b: and the operator's position is in the readout")
        check(b.cooperation == Cooperation.UNCOOPERATIVE,
            "10c: a STRONG drone signal with no Remote ID is uncooperative")
        check(c.cooperation == Cooperation.UNIDENTIFIED_DISTANT,
            "10d: a FAINT one is merely unidentified - it may be out of Remote ID range")
        check(d.cooperation == Cooperation.RID_ONLY, "10e: Remote ID with no RF is an aircraft out of range")
        check(e.cooperation == Cooperation.CLEAR, "10f: neither sensor has anything")
        check(f.cooperation == Cooperation.RID_UNAVAILABLE,
            "10g: with Remote ID unavailable, nothing is called uncooperative")
        check(g.cooperation == Cooperation.CLEAR, "10h: Wi-Fi alone is not a drone")

        // Field log, 15 Dec 2026: a busy Wi-Fi channel classed VIDEO at
        // 2453 MHz, +24.7 dB, beside a hopping 2404 MHz signal at +32 dB.
        // The alarm said clear; this panel said UNCOOPERATIVE AIRCRAFT in red.
        val busyWifi = listOf(
            track(SignalClass.VIDEO_LINK, 24.7f, 2453.1),
            track(SignalClass.RC_CONTROL, 32f, 2404.3).copy(id = 2),
        )
        val h = Fusion.assess(busyWifi, empty, true)
        val i = Fusion.assess(busyWifi + track(SignalClass.FPV_VIDEO, 30f).copy(id = 3), empty, true)
        println("  field case -> ${h.cooperation} / with FPV ${i.cooperation}")
        check(h.cooperation == Cooperation.CLEAR,
            "10i: busy Wi-Fi plus a hopper (or Bluetooth) is not an uncooperative aircraft")
        check(i.cooperation == Cooperation.UNCOOPERATIVE,
            "10j: the same air with a real FPV video carrier still is")
    }

    // --- 11. Wi-Fi scan pacing ----------------------------------------------
    //
    // Beacon elements - which carry both ASTM Remote ID and DJI's DroneID -
    // only appear in a scan result, and a result only refreshes when a scan is
    // requested. An app that registers a callback and waits can sit for
    // minutes on stale data with perfectly correct parsing code, which is
    // exactly the bug this pacer exists to prevent.
    run {
        check(WifiScanPacer.shouldScan(1_000, null, true),
            "11a: the first scan is requested immediately, not after half a minute")
        check(!WifiScanPacer.shouldScan(10_000, 1_000, true),
            "11b: a second request 9 s later is withheld while throttling is on")
        check(WifiScanPacer.shouldScan(40_000, 1_000, true),
            "11c: and allowed once the throttled interval has passed")
        check(WifiScanPacer.shouldScan(10_000, 1_000, false),
            "11d: with throttling off, 9 s is long enough")

        // The quota is four scans per two minutes. Asking faster is not just
        // wasteful: once spent, further requests are refused until the window
        // rolls, so an impatient app ends up with less data than a patient one.
        var t = 0L
        var last: Long? = null
        var scans = 0
        while (t <= WifiScanPacer.QUOTA_WINDOW_MS) {
            if (WifiScanPacer.shouldScan(t, last, true)) { scans++; last = t }
            t += 1_000
        }
        println("  scans requested in a 2-minute window: $scans (quota ${WifiScanPacer.QUOTA_SCANS})")
        check(scans <= WifiScanPacer.QUOTA_SCANS,
            "11e: the throttled pace never exceeds Android's quota (asked $scans)")
        check(scans >= WifiScanPacer.QUOTA_SCANS - 1,
            "11f: and does not waste it either (asked $scans)")
        check(WifiScanPacer.advice(true)?.contains("Developer Options") == true,
            "11g: the user is told how to make Wi-Fi contacts refresh faster")
        check(WifiScanPacer.advice(false) == null,
            "11h: and not nagged once throttling is already off")
    }

    println(if (fails == 0) "\nALL REMOTE ID TESTS PASSED" else "\n$fails REMOTE ID TEST(S) FAILED")
    if (fails > 0) kotlin.system.exitProcess(1)
}
