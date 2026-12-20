package com.drishti.lite.core

import kotlin.math.abs

/**
 * Is each threat coming closer, moving away, or holding in one spot - and in
 * which compass direction, when that is actually known.
 *
 * Two kinds of evidence, never mixed:
 *  - RANGE: a drone that broadcasts its GPS (decoded DJI DroneID, Remote ID).
 *    Distance from the operator is measured, so the verdict is direct.
 *  - POWER: everything else (RC, FPV, encrypted DJI). The HackRF's received
 *    power at the threat's frequency, gain removed. Stronger over time means
 *    closer. Power jumps with every turn of the operator's body, so the trend
 *    is a straight-line fit over [WINDOW_MS], and it says nothing until the
 *    change is well clear of that jitter.
 *
 * Direction is only ever a GPS bearing. With one omni antenna the received
 * power carries no direction, so none is invented.
 */
class Motion {

    enum class Trend(val label: String) {
        APPROACHING("APPROACHING"),
        RECEDING("MOVING AWAY"),
        HOLDING("HOLDING POSITION"),
        UNKNOWN("measuring…"),
    }

    data class Info(
        /** "NE", or null when no position is broadcast. */
        val direction: String?,
        val bearingDeg: Double?,
        val distanceM: Double?,
        val trend: Trend,
        /** "+1.4 dB/s" or "-3 m/s", for the detail line. */
        val rate: String?,
        /** True when the verdict comes from GPS range, false from signal power. */
        val fromRange: Boolean,
        /** Ground speed and direction of travel: broadcast, or from successive positions. */
        val speedMps: Double? = null,
        val courseDeg: Double? = null,
    )

    private class Series { val t = ArrayDeque<Long>(); val v = ArrayDeque<Double>() }
    private val power = HashMap<String, Series>()
    private val range = HashMap<String, Series>()
    private val where = HashMap<String, Pair<Double, Double>>()   // bearing, distance
    private class Fix(val t: Long, val lat: Double, val lon: Double)
    private val fixes = HashMap<String, ArrayDeque<Fix>>()
    private val broadcast = HashMap<String, Pair<Double, Double?>>()   // speed m/s, heading deg

    /** A position the drone itself broadcast. */
    fun addFix(key: String, now: Long, lat: Double, lon: Double) {
        val q = fixes.getOrPut(key) { ArrayDeque() }
        if (q.isNotEmpty() && q.last().t == now) return
        q.addLast(Fix(now, lat, lon))
        while (q.isNotEmpty() && now - q.first().t > WINDOW_MS) q.removeFirst()
    }

    /** Speed and heading the drone itself broadcast (Remote ID). */
    fun setBroadcast(key: String, speedMps: Double, headingDeg: Double?) { broadcast[key] = speedMps to headingDeg }

    private fun travel(key: String): Pair<Double?, Double?> {
        broadcast[key]?.let { return it.first to it.second }
        val q = fixes[key] ?: return null to null
        if (q.size < 2) return null to null
        val a = q.first(); val b = q.last()
        val dt = (b.t - a.t) / 1000.0
        if (dt < MIN_TRAVEL_S) return null to null
        val d = com.drishti.lite.core.rid.Geo.distanceM(a.lat, a.lon, b.lat, b.lon)
        if (d < MIN_TRAVEL_M) return 0.0 to null
        return d / dt to com.drishti.lite.core.rid.Geo.bearingDeg(a.lat, a.lon, b.lat, b.lon)
    }

    fun addPower(key: String, now: Long, db: Double) = add(power, key, now, db)

    fun addRange(key: String, now: Long, distanceM: Double, bearingDeg: Double) {
        add(range, key, now, distanceM)
        where[key] = bearingDeg to distanceM
    }

    /** Drop everything about threats no longer live. */
    fun retain(keys: Set<String>) {
        power.keys.retainAll(keys); range.keys.retainAll(keys); where.keys.retainAll(keys)
        fixes.keys.retainAll(keys); broadcast.keys.retainAll(keys)
    }

    fun info(key: String, now: Long): Info {
        val base = infoNoTravel(key, now)
        val (sp, co) = travel(key)
        return if (sp == null) base else base.copy(speedMps = sp, courseDeg = co)
    }

    private fun infoNoTravel(key: String, now: Long): Info {
        val w = where[key]
        val dir = w?.let { com.drishti.lite.core.rid.Geo.compass(it.first) }
        range[key]?.let { s ->
            val fit = fit(s, now)
            if (fit != null) {
                val (slope, change) = fit
                val trend = when {
                    slope <= -RANGE_MPS && change <= -RANGE_MIN_M -> Trend.APPROACHING
                    slope >= RANGE_MPS && change >= RANGE_MIN_M -> Trend.RECEDING
                    abs(change) < RANGE_MIN_M -> Trend.HOLDING
                    else -> Trend.UNKNOWN
                }
                return Info(dir, w?.first, w?.second, trend, "%+.0f m/s".format(java.util.Locale.US, slope), true)
            }
            return Info(dir, w?.first, w?.second, Trend.UNKNOWN, null, true)
        }
        val s = power[key] ?: return Info(dir, w?.first, w?.second, Trend.UNKNOWN, null, false)
        val fit = fit(s, now) ?: return Info(dir, w?.first, w?.second, Trend.UNKNOWN, null, false)
        val (slope, change) = fit
        val trend = when {
            slope >= POWER_DBPS && change >= POWER_MIN_DB -> Trend.APPROACHING
            slope <= -POWER_DBPS && change <= -POWER_MIN_DB -> Trend.RECEDING
            abs(change) < POWER_HOLD_DB -> Trend.HOLDING
            else -> Trend.UNKNOWN
        }
        return Info(dir, w?.first, w?.second, trend, "%+.1f dB/s".format(java.util.Locale.US, slope), false)
    }

    private fun add(m: HashMap<String, Series>, key: String, now: Long, v: Double) {
        if (!v.isFinite()) return
        val s = m.getOrPut(key) { Series() }
        s.t.addLast(now); s.v.addLast(v)
        while (s.t.isNotEmpty() && now - s.t.first() > WINDOW_MS) { s.t.removeFirst(); s.v.removeFirst() }
        while (s.t.size > MAX_SAMPLES) { s.t.removeFirst(); s.v.removeFirst() }
    }

    /** Least-squares slope (units/s) and the fitted change across the window; null when too little data. */
    private fun fit(s: Series, now: Long): Pair<Double, Double>? {
        while (s.t.isNotEmpty() && now - s.t.first() > WINDOW_MS) { s.t.removeFirst(); s.v.removeFirst() }
        if (s.t.size < MIN_SAMPLES) return null
        val span = (s.t.last() - s.t.first()) / 1000.0
        if (span < MIN_SPAN_S) return null
        val t0 = s.t.first()
        var sx = 0.0; var sy = 0.0; var sxx = 0.0; var sxy = 0.0
        val n = s.t.size
        for (i in 0 until n) {
            val x = (s.t[i] - t0) / 1000.0; val y = s.v[i]
            sx += x; sy += y; sxx += x * x; sxy += x * y
        }
        val den = n * sxx - sx * sx
        if (den <= 0) return null
        val slope = (n * sxy - sx * sy) / den
        return slope to slope * span
    }

    companion object {
        const val WINDOW_MS = 20_000L
        const val MIN_SPAN_S = 8.0
        const val MIN_SAMPLES = 4
        const val MAX_SAMPLES = 2000
        const val POWER_DBPS = 0.12      // ≥ 2.4 dB over the 20 s window
        const val POWER_MIN_DB = 2.0
        const val POWER_HOLD_DB = 1.5
        const val RANGE_MPS = 1.0
        const val RANGE_MIN_M = 10.0
        const val MIN_TRAVEL_S = 4.0
        const val MIN_TRAVEL_M = 8.0
    }
}
