package com.drishti.lite.core.rid

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Great-circle distance and bearing. No Android types, so it is testable on a desktop. */
object Geo {
    private const val EARTH_M = 6_371_008.8
    private const val DEG = Math.PI / 180.0

    /** Metres between two WGS-84 points. */
    fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = (lat2 - lat1) * DEG
        val dLon = (lon2 - lon1) * DEG
        val a = sin(dLat / 2).let { it * it } +
            cos(lat1 * DEG) * cos(lat2 * DEG) * sin(dLon / 2).let { it * it }
        return 2.0 * EARTH_M * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    /** Initial bearing from point 1 to point 2, degrees true, 0 = north. */
    fun bearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = lat1 * DEG
        val p2 = lat2 * DEG
        val dl = (lon2 - lon1) * DEG
        val y = sin(dl) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        val d = atan2(y, x) / DEG
        return (d + 360.0) % 360.0
    }

    /** Compass point for a bearing, for a readout that has no room for degrees. */
    fun compass(bearingDeg: Double): String {
        val names = arrayOf("N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE",
                            "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW")
        val i = (((bearingDeg % 360.0) + 360.0) % 360.0 / 22.5 + 0.5).toInt() % 16
        return names[i]
    }
}
