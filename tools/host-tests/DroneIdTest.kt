// Host test for the DroneID hunt: record parsing, centre rotation, the sticky
// re-look, and the Pi's confirmation rules.
import com.drishti.lite.core.confirm.DroneIdHunter
import com.drishti.lite.core.confirm.DroneIdHunter.Outcome
import com.drishti.lite.core.confirm.ThreatRegistry

private var fails = 0
private fun check(c: Boolean, m: String) { if (c) println("  ok   $m") else { println("  FAIL $m"); fails++ } }

// Exactly the format native-lib.cpp writes.
private fun rec(decoded: Boolean, pair: Boolean, serial: String = "", product: Int = -1, lat: Double = 0.0, lon: Double = 0.0) =
    listOf(if (decoded) 1 else 0, if (pair) 1 else 0, "34.00", "1.000", "12008", serial, product,
        "%.7f".format(lat), "%.7f".format(lon), 87, 0, 0, 0, 0, 0, "28.6101000", "77.2050000", "28.6100000", "77.2049000", 321, "-18.50")
        .joinToString("\t")

fun main() {
    println("[1] parse")
    val r = DroneIdHunter.parse(rec(true, true, "1581F5FKD229400B", 63, 28.6139, 77.2090))!!
    check(r.decoded && r.serial == "1581F5FKD229400B" && r.productType == 63, "decoded record fields")
    check(r.modelLabel == "DJI Mini 2", "model label")
    check(r.hasPosition && r.hasPilot && r.hasHome, "positions present")
    check(Math.abs(r.lat - 28.6139) < 1e-6 && Math.abs(r.pilotLon - 77.2050) < 1e-6, "coordinates")
    check(DroneIdHunter.parse(rec(true, true, "X", 200))!!.modelLabel == "DJI drone (product 200)", "unmapped product kept as a number")
    check(DroneIdHunter.parse("garbage") == null && DroneIdHunter.parse(rec(true, true).replace("34.00", "x")) == null, "malformed rejected")
    val u = DroneIdHunter.parse(rec(false, true))!!
    check(!u.hasPosition && u.modelLabel == "DJI drone", "undecoded has no position, no invented model")

    println("[2] rotation and sticky")
    val h = DroneIdHunter()
    val t0 = 1_000_000L
    val seen = (0 until 5).map { h.nextCentre(false, t0) }
    check(seen == DroneIdHunter.CENTRES_24, "2.4 GHz visits all 5 published centres")
    check((0 until 7).map { h.nextCentre(true, t0) } == DroneIdHunter.CENTRES_58, "5.8 GHz visits all 7")
    check(h.onLook(2429.5, emptyList(), t0).isEmpty() && !h.isSticky(false, t0), "empty look: no stick")
    h.onLook(2429.5, listOf(u), t0)
    check(h.isSticky(false, t0 + 1000) && h.nextCentre(false, t0 + 1000) == 2429.5, "hit pins the centre")
    check(!h.isSticky(true, t0 + 1000), "a 2.4 GHz stick does not pin 5.8 GHz")
    check(!h.isSticky(false, t0 + DroneIdHunter.STICKY_MS + 1), "stick expires after 45 s")
    check(h.wantsLook(false, 0, t0) && !h.wantsLook(false, 1, t0 + DroneIdHunter.STICKY_MS + 1) && h.wantsLook(false, 3, t0 + DroneIdHunter.STICKY_MS + 1),
        "1 in 3 dwells when rotating")
    check(h.wantsLook(false, 2, t0 + 500) && !h.wantsLook(false, 3, t0 + 500), "every other dwell while sticky")

    println("[3] confirmation")
    val c = DroneIdHunter()
    val d = c.onLook(2414.5, listOf(r, r), t0)
    check(d.size == 1 && d[0] is Outcome.Decoded, "a decoded frame confirms at once, once per serial")
    val c2 = DroneIdHunter()
    check(c2.onLook(2414.5, listOf(u), t0).isEmpty(), "one undecodable beacon: not yet")
    val b = c2.onLook(2414.5, listOf(u), t0 + 30_000)
    check(b.size == 1 && b[0] is Outcome.Beacon && (b[0] as Outcome.Beacon).hits == 2, "second beacon within 240 s confirms")
    val c3 = DroneIdHunter()
    c3.onLook(2414.5, listOf(u), t0)
    check(c3.onLook(2414.5, listOf(u), t0 + 300_000).isEmpty(), "beacons 5 min apart do not confirm")
    val c4 = DroneIdHunter()
    val lone = DroneIdHunter.parse(rec(false, false))!!
    c4.onLook(2414.5, listOf(lone), t0)
    check(c4.onLook(2414.5, listOf(lone), t0 + 1000).isEmpty(), "lone ZC peaks (no pair) never confirm")
    val two = c.onLook(2444.5, listOf(r, DroneIdHunter.parse(rec(true, true, "3NZCJ7R00A1234", 68))!!), t0 + 5000)
    check(two.size == 2, "two drones in one look: two threats")

    println("[4] registry hold")
    val reg = ThreatRegistry()
    reg.observe("did:X", ThreatRegistry.Role.DRONE, ThreatRegistry.Source.DRONEID, "DJI Mini 2", 2414.5, "", t0)
    reg.tick(t0)
    reg.tick(t0 + 40_000)
    check(reg.live().single().life == ThreatRegistry.Life.ACTIVE, "still ACTIVE 40 s after the last beacon (drone hopping)")
    reg.tick(t0 + 60_000)
    check(reg.live().single().life == ThreatRegistry.Life.COASTING, "coasting at 60 s")
    reg.tick(t0 + 95_000)
    check(reg.live().isEmpty(), "lost after 90 s")

    println(if (fails == 0) "\nALL DRONEID HUNT TESTS PASSED" else "\nDRONEID HUNT: $fails FAILED")
    if (fails != 0) kotlin.system.exitProcess(1)
}
