import com.drishti.lite.core.TrackExport
import com.drishti.lite.core.rid.RidContact

private var failures = 0
private fun check(ok: Boolean, what: String) {
    println((if (ok) "[PASS] " else "[FAIL] ") + what)
    if (!ok) failures++
}

private fun contact(
    id: String, lat: Double?, lon: Double?, alt: Double? = null,
    opLat: Double? = null, opLon: Double? = null, model: String? = null,
) = RidContact(
    key = id, uasId = id, idType = 1, uaType = 2, manufacturer = null,
    lat = lat, lon = lon, geodeticAltM = alt, heightAboveTakeoffM = null,
    headingDeg = null, speedMps = null, vspeedMps = null, horizontalAccuracyM = null,
    operatorLat = opLat, operatorLon = opLon, operatorAltM = null, operatorLocationType = null,
    selfId = null, operatorRegistration = null, networkName = null,
    maker = null, productCode = null, model = model, motorsOn = null,
    emergency = false, authPresent = false,
    transports = emptySet(), protocols = emptySet(),
    rssi = null, firstSeenMs = 0, lastSeenMs = 0, messages = 1,
    distanceM = null, bearingDeg = null,
    operatorDistanceM = null, operatorBearingDeg = null,
)

fun main() {
    println("== aircraft track export ==")
    val ex = TrackExport()

    // A flight from Imphal, moving - the sort of track a decoded DJI gives.
    var t = 1_765_000_000_000L
    var lat = 24.8170
    for (i in 0 until 40) {
        ex.observe(listOf(contact("DJI-TEST-001", lat, 93.9368, 120.0 + i, 24.8100, 93.9300, "Mavic 3")), t)
        lat += 0.0002
        t += 1_000
    }
    // A second aircraft with no position at all must not invent one.
    ex.observe(listOf(contact("NO-POSITION", null, null)), t)

    check(ex.trackCount() == 1, "1a: only the aircraft with real coordinates gets a track (got ${ex.trackCount()})")
    check(ex.pointCount() in 35..40, "1b: its points are recorded (got ${ex.pointCount()})")

    val kml = ex.toKml()
    check(kml.startsWith("<?xml"), "2a: KML starts with an XML declaration")
    check(kml.contains("<LineString>") || kml.contains("<LineString>"), "2b: the flight path is a LineString")
    check(kml.contains("93.936800,24.817000"), "2c: coordinates are lon,lat as KML requires")
    check(kml.contains("operator"), "2d: the operator position is a separate placemark")
    check(!kml.contains("NO-POSITION"), "2e: the position-less aircraft is absent")
    check(kml.trim().endsWith("</kml>"), "2f: and it closes")

    val gpx = ex.toGpx()
    check(gpx.contains("<trkpt lat=\"24.817000\" lon=\"93.936800\">"), "3a: GPX uses lat/lon attributes")
    check(gpx.contains("<ele>120.000000</ele>"), "3b: altitude is carried where reported")
    check(gpx.contains("<time>2025-12-06T"), "3c: points are timestamped in UTC")
    check(gpx.contains("<wpt "), "3d: the operator is a waypoint")
    check(gpx.trim().endsWith("</gpx>"), "3e: and it closes")

    // A name with XML metacharacters must not produce a broken file.
    val ex2 = TrackExport()
    ex2.observe(listOf(contact("A&B<C>\"D\"", 10.0, 20.0, model = "A&B<C>")), 1_765_000_000_000L)
    val k2 = ex2.toKml()
    check(!k2.contains("A&B<C>"), "4a: XML metacharacters in a name are escaped")
    check(k2.contains("&amp;") && k2.contains("&lt;"), "4b: escaped correctly")

    // Points closer than the step threshold are dropped.
    val ex3 = TrackExport()
    repeat(50) { ex3.observe(listOf(contact("STILL", 24.8170, 93.9368)), 1_765_000_000_000L + it * 1000) }
    check(ex3.pointCount() == 1, "5a: a hovering aircraft does not fill the file (got ${ex3.pointCount()})")

    println(if (failures == 0) "\nALL TRACK EXPORT TESTS PASSED" else "\n$failures TEST(S) FAILED")
    if (failures > 0) kotlin.system.exitProcess(1)
}
