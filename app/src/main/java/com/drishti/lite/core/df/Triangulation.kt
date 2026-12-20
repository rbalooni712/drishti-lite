package com.drishti.lite.core.df

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Where two or more bearings, taken from different spots, cross.
 *
 * Works on a local flat plane around the first mark - fine for the few
 * hundred metres a handheld DF fix spans.
 */
object Triangulation {

    data class Mark(
        val lat: Double,
        val lon: Double,
        val bearingDeg: Double,
        val halfWidthDeg: Double,
        val atMs: Long,
    )

    data class Fix(val lat: Double, val lon: Double, val errorM: Double, val marksUsed: Int)

    private const val R = 6_371_000.0
    const val MIN_BASELINE_M = 30.0
    const val MIN_CROSS_DEG = 20.0
    const val MAX_RANGE_M = 5_000.0

    /** Intersection of two bearings, or null when they cannot give a fix. */
    fun intersect(a: Mark, b: Mark): Fix? {
        val k = cos(a.lat * PI / 180)
        val bx = (b.lon - a.lon) * PI / 180 * R * k
        val by = (b.lat - a.lat) * PI / 180 * R
        if (hypot(bx, by) < MIN_BASELINE_M) return null
        val ax1 = sin(a.bearingDeg * PI / 180); val ay1 = cos(a.bearingDeg * PI / 180)
        val bx1 = sin(b.bearingDeg * PI / 180); val by1 = cos(b.bearingDeg * PI / 180)
        val den = ax1 * by1 - ay1 * bx1           // sin of the crossing angle
        val cross = Math.toDegrees(kotlin.math.asin(abs(den).coerceAtMost(1.0)))
        if (cross < MIN_CROSS_DEG) return null
        // a + t*da = b + s*db
        val t = (bx * by1 - by * bx1) / den
        val s = (bx * ay1 - by * ax1) / den
        if (t <= 0 || s <= 0 || t > MAX_RANGE_M || s > MAX_RANGE_M) return null
        val x = ax1 * t; val y = ay1 * t
        val ea = t * tan(a.halfWidthDeg.coerceAtMost(80.0) * PI / 180)
        val eb = s * tan(b.halfWidthDeg.coerceAtMost(80.0) * PI / 180)
        val err = sqrt(ea * ea + eb * eb) / abs(den)
        return Fix(a.lat + y / R * 180 / PI, a.lon + x / (R * k) * 180 / PI, err, 2)
    }

    /** Best fix from every usable pair, weighted by 1/error². */
    fun best(marks: List<Mark>): Fix? {
        val fixes = ArrayList<Fix>()
        for (i in marks.indices) for (j in i + 1 until marks.size) intersect(marks[i], marks[j])?.let { fixes += it }
        if (fixes.isEmpty()) return null
        var w = 0.0; var lat = 0.0; var lon = 0.0
        for (f in fixes) { val wi = 1.0 / (f.errorM * f.errorM + 1.0); w += wi; lat += f.lat * wi; lon += f.lon * wi }
        val err = 1.0 / sqrt(w)
        return Fix(lat / w, lon / w, err, marks.size)
    }
}
