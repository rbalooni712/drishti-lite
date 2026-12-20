import com.drishti.lite.core.ContactTrail
import com.drishti.lite.core.FrontCard
import com.drishti.lite.core.MapGeometry
import com.drishti.lite.core.ScanState
import com.drishti.lite.core.SignalClass
import com.drishti.lite.core.Track
import com.drishti.lite.core.rid.RidContact
import com.drishti.lite.core.rid.RidProtocol
import com.drishti.lite.core.rid.RidResult
import com.drishti.lite.core.rid.RidTransport
import kotlin.math.abs

private var failures = 0
private fun check(ok: Boolean, what: String) {
    if (!ok) { failures++; println("  [FAIL] $what") } else println("  [ok] $what")
}

private fun track(id: Int, cls: SignalClass, mhz: Double, db: Float) = Track(
    id = id, centerMHz = mhz, bandwidthMHz = 14.0, peakDb = -40f, excessDb = db,
    presence = 1f, burstiness = 0f, steadinessDb = 0.5f, cls = cls, confirmed = true,
    firstSeenMs = 0, lastSeenMs = 1000, score = cls.weight,
)

private fun contact(heading: Double, speed: Double) = RidContact(
    key = "k", uasId = "1581F5FKD229T00A0001", idType = 1, uaType = 2, manufacturer = null,
    lat = 24.95307, lon = 93.84692, geodeticAltM = null, heightAboveTakeoffM = 62.0,
    headingDeg = heading, speedMps = speed, vspeedMps = 0.0, horizontalAccuracyM = null,
    operatorLat = 24.9462, operatorLon = 93.8395, operatorAltM = null, operatorLocationType = null,
    selfId = null, operatorRegistration = null, networkName = null, maker = "DJI", productCode = 68,
    model = "Mini 3 Pro", motorsOn = true, emergency = false, authPresent = false,
    transports = setOf(RidTransport.BLE), protocols = setOf(RidProtocol.DJI), rssi = -60,
    firstSeenMs = 0, lastSeenMs = 1000, messages = 10,
    distanceM = 420.0, bearingDeg = 45.0, operatorDistanceM = 650.0, operatorBearingDeg = 225.0,
)

private val noTrend = FrontCard.TrendLookup { Pair(ContactTrail.Trend.UNKNOWN, 0f) }
private val rising = FrontCard.TrendLookup { Pair(ContactTrail.Trend.STRENGTHENING, 4f) }

fun main() {
    println("FrontCard")
    check(abs(MapGeometry.closingSpeed(6.0, 225.0, 45.0) - 6.0) < 1e-9, "flying straight at me closes at full speed")
    check(abs(MapGeometry.closingSpeed(6.0, 45.0, 45.0) + 6.0) < 1e-9, "flying straight away opens at full speed")
    check(abs(MapGeometry.closingSpeed(6.0, 135.0, 45.0)) < 1e-9, "crossing neither closes nor opens")

    // Field log, 15 Dec: busy Wi-Fi classed VIDEO plus a hopper. No card.
    val wifi = ScanState(tracks = listOf(
        track(1, SignalClass.VIDEO_LINK, 2453.1, 24.7f),
        track(2, SignalClass.RC_CONTROL, 2404.3, 32f),
    ))
    check(FrontCard.build(wifi, noTrend) == null, "busy Wi-Fi and a hopper raise no card")

    val fpv = FrontCard.build(ScanState(tracks = listOf(track(3, SignalClass.FPV_VIDEO, 5806.0, 31f))), rising)
    println("  fpv -> ${fpv?.title} / ${fpv?.lines}")
    check(fpv?.kind == FrontCard.Kind.RF_AIRCRAFT && fpv.title.startsWith("FPV"), "an FPV carrier gets the FPV card")
    check(fpv?.videoMHz == 5806.0, "and offers its channel for video")
    check(fpv?.lines?.any { it.contains("likely approaching") } == true, "a strengthening signal reads as likely approaching")
    check(fpv?.lines?.any { it.contains("No position") } == true, "and says plainly it has no position")

    val toward = FrontCard.build(ScanState(rid = RidResult(contacts = listOf(contact(225.0, 6.0)))), noTrend)
    println("  located -> ${toward?.title} / ${toward?.lines}")
    check(toward?.kind == FrontCard.Kind.LOCATED && toward.title == "MINI 3 PRO · LOCATED", "a decoded DJI is named and located")
    check(toward?.lines?.get(0) == "420 m NE · 62 m above take-off", "distance, direction and height")
    check(toward?.lines?.get(1) == "Approaching at 6 m/s · about 70 s away", "closing speed and time to reach")
    check(toward?.lines?.get(2) == "Pilot 650 m SW · from DJI DroneID", "pilot position and the source")

    val away = FrontCard.build(ScanState(rid = RidResult(contacts = listOf(contact(45.0, 6.0)))), noTrend)
    check(away?.lines?.get(1) == "Moving away at 6 m/s", "flying away reads as moving away")
    val hover = FrontCard.build(ScanState(rid = RidResult(contacts = listOf(contact(45.0, 0.2)))), noTrend)
    check(hover?.lines?.get(1) == "Hovering", "a stationary drone reads as hovering")

    // A located drone outranks an RF-only one.
    val both = FrontCard.build(
        ScanState(tracks = listOf(track(3, SignalClass.FPV_VIDEO, 5806.0, 31f)), rid = RidResult(contacts = listOf(contact(225.0, 6.0)))),
        noTrend,
    )
    check(both?.kind == FrontCard.Kind.LOCATED, "a decoded position takes the card over an RF-only contact")

    val net = FrontCard.build(ScanState(droneNetworks = listOf("DJI-NEO-0279")), noTrend)
    check(net?.kind == FrontCard.Kind.NETWORK && net.lines.first() == "DJI-NEO-0279", "a drone network name gets the network card")

    check(FrontCard.build(ScanState(), noTrend) == null, "nothing on the air, no card")

    val hop = track(-1, SignalClass.RC_CONTROL, 2472.2, 28f).copy(bandwidthMHz = 0.9, score = 70)
    val rc = FrontCard.build(ScanState(tracks = listOf(hop)), rising)
    println("  rc -> ${rc?.title} / ${rc?.lines}")
    check(rc?.kind == FrontCard.Kind.RC && rc.lines.first().startsWith("2.4 GHz · hopping across 14+ channels"),
        "a 14+ channel hopper gets the RC card")
    check(rc?.lines?.any { it.contains("Bluetooth") } == true, "and names the Bluetooth look-alike honestly")
    check(FrontCard.build(ScanState(tracks = listOf(hop.copy(score = 30))), noTrend) == null,
        "a three-channel hopper (Bluetooth advertising) gets no card")
    check(FrontCard.build(ScanState(tracks = listOf(hop, track(3, SignalClass.FPV_VIDEO, 5806.0, 31f))), noTrend)?.kind
        == FrontCard.Kind.RF_AIRCRAFT, "with FPV video on the air, the video takes the card")

    if (failures == 0) println("ALL FRONT CARD TESTS PASSED") else { println("$failures FRONT CARD TEST(S) FAILED"); kotlin.system.exitProcess(1) }
}
