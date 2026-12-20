import com.drishti.lite.core.MapGeometry
import com.drishti.lite.core.MapPoint
import kotlin.math.abs

private var failures = 0
private fun check(ok: Boolean, what: String) {
    if (!ok) { failures++; println("  [FAIL] $what") } else println("  [ok] $what")
}

fun main() {
    println("MapGeometry")
    check(MapGeometry.outerFor(0.0) == 400.0, "nothing on the map: smallest scale")
    check(MapGeometry.outerFor(420.0) == 1_000.0, "a drone at 420 m fits the 1 km scale")
    check(MapGeometry.outerFor(900.0) == 2_000.0, "900 m needs margin, so 2 km")
    check(MapGeometry.outerFor(99_000.0) == 40_000.0, "beyond the largest scale clamps rather than crashing")
    check(MapGeometry.ringLabel(250.0) == "250 m" && MapGeometry.ringLabel(1_000.0) == "1 km" &&
        MapGeometry.ringLabel(2_500.0) == "2.5 km", "ring labels read naturally")

    val (nx, ny) = MapGeometry.toScreen(500.0, 0.0, 1_000.0, 100f)
    check(abs(nx) < 0.01f && abs(ny + 50f) < 0.01f, "north is up: 500 m north at 1 km scale is 50 px above")
    val (ex, ey) = MapGeometry.toScreen(1_000.0, 90.0, 1_000.0, 100f)
    check(abs(ex - 100f) < 0.01f && abs(ey) < 0.01f, "east is right")

    // A point roughly 420 m north-east of a fix near the field site.
    val me = MapPoint(24.95040, 93.84397)
    val ne = MapPoint(24.95307, 93.84692)
    val (d, b) = MapGeometry.polar(me, ne)
    println("  polar -> %.0f m at %.0f deg".format(d, b))
    check(d in 380.0..460.0, "distance is about 420 m")
    check(b in 35.0..55.0, "bearing is north-east")

    if (failures == 0) println("ALL MAP GEOMETRY TESTS PASSED") else { println("$failures MAP GEOMETRY TEST(S) FAILED"); kotlin.system.exitProcess(1) }
}
