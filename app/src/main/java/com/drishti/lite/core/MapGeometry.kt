package com.drishti.lite.core

import com.drishti.lite.core.rid.Geo
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** A point on the map. Rounded where it is made, so a still phone compares equal. */
data class MapPoint(val lat: Double, val lon: Double)

/**
 * The arithmetic behind the tactical map, free of Android so it can be tested.
 *
 * The map is north-up and centred on the phone. Everything on it is placed by
 * distance and bearing from the phone, which is exactly what a decoded
 * position gives, so nothing is drawn that was not received.
 */
object MapGeometry {

    /** Outer ring radii, metres. The smallest that holds everything is used. */
    val OUTER_STEPS = listOf(400.0, 1_000.0, 2_000.0, 4_000.0, 10_000.0, 20_000.0, 40_000.0)

    /**
     * The outer ring for objects out to [farthestM], with 15 % margin so a
     * marker never sits on the frame edge. Rings are drawn at a quarter, a
     * half and the whole of it.
     */
    fun outerFor(farthestM: Double): Double {
        val need = farthestM * 1.15
        return OUTER_STEPS.firstOrNull { it >= need } ?: OUTER_STEPS.last()
    }

    /** Label for a ring radius: metres below a kilometre, kilometres above. */
    fun ringLabel(m: Double): String =
        if (m < 1_000.0) "${m.toInt()} m" else {
            val km = m / 1_000.0
            if (km == km.toInt().toDouble()) "${km.toInt()} km" else "%.1f km".format(java.util.Locale.US, km)
        }

    /**
     * Screen offset, in pixels from the centre, of a point [distM] away on
     * [bearingDeg], with [outerM] mapped to [radiusPx]. +x is east, +y is south
     * (screen down), so north is up.
     */
    fun toScreen(distM: Double, bearingDeg: Double, outerM: Double, radiusPx: Float): Pair<Float, Float> {
        val r = (distM / outerM * radiusPx).toFloat()
        val a = bearingDeg * PI / 180.0
        return Pair((r * sin(a)).toFloat(), (-r * cos(a)).toFloat())
    }

    /**
     * How fast an aircraft is closing on the observer, m/s; negative when it
     * is moving away. [bearingFromMeDeg] is the bearing from the observer to
     * the aircraft, so the aircraft must fly the reverse of it to approach.
     */
    fun closingSpeed(speedMps: Double, headingDeg: Double, bearingFromMeDeg: Double): Double {
        val towardMe = (bearingFromMeDeg + 180.0) * PI / 180.0
        return speedMps * cos(headingDeg * PI / 180.0 - towardMe)
    }

    /** Distance and bearing from [from] to [to]. */
    fun polar(from: MapPoint, to: MapPoint): Pair<Double, Double> =
        Pair(
            Geo.distanceM(from.lat, from.lon, to.lat, to.lon),
            Geo.bearingDeg(from.lat, from.lon, to.lat, to.lon),
        )
}
