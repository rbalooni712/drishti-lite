package com.drishti.lite.core

import com.drishti.lite.core.rid.Geo
import com.drishti.lite.core.rid.RidContact
import com.drishti.lite.core.rid.RidProtocol
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The one card under the map: the most important thing on the air, in plain
 * words. Android-free so its wording can be tested.
 *
 * Priority: a decoded aircraft (it has a position), then a signal classed as
 * an aircraft by the sweep, then a drone network name. Nothing else earns the
 * card, so ordinary Wi-Fi never produces one.
 */
object FrontCard {

    enum class Kind { LOCATED, RF_AIRCRAFT, NETWORK, RC }

    data class Card(
        val kind: Kind,
        val title: String,
        val lines: List<String>,
        /** Set when the signal is analog video that could be watched. */
        val videoMHz: Double? = null,
        /** The sweep track behind the card, for MASK. */
        val track: Track? = null,
    )

    /** Signal trend for a track: STRENGTHENING / WEAKENING / STEADY / UNKNOWN and the dB change. */
    fun interface TrendLookup {
        fun trend(t: Track): Pair<ContactTrail.Trend, Float>
    }

    fun build(st: ScanState, trends: TrendLookup): Card? {
        st.rid.contacts.firstOrNull { it.hasPosition }?.let { return located(it) }
        AlarmLevel.alarming(st.tracks)
            .firstOrNull { it.cls in AlarmLevel.AIRCRAFT_CLASSES }
            ?.let { return rfAircraft(it, trends.trend(it)) }
        if (st.droneNetworks.isNotEmpty()) {
            return Card(
                Kind.NETWORK,
                "DRONE NETWORK ON AIR",
                st.droneNetworks.take(2) + "No position broadcast",
            )
        }
        AlarmLevel.strongRc(st.tracks)?.let { return rc(it, trends.trend(it)) }
        return null
    }

    fun rc(t: Track, trend: Pair<ContactTrail.Trend, Float>): Card {
        val spread = if (t.score >= 78) "20+" else "14+"
        val band = if (t.centerMHz >= 4_000) "5.8 GHz" else if (t.centerMHz >= 2_000) "2.4 GHz" else "%.0f MHz".format(Locale.US, t.centerMHz)
        val (tr, db) = trend
        val moving = when (tr) {
            ContactTrail.Trend.STRENGTHENING -> "Signal strengthening (%+.0f dB)".format(Locale.US, db)
            ContactTrail.Trend.WEAKENING -> "Signal weakening (%+.0f dB)".format(Locale.US, db)
            else -> null
        }
        return Card(
            Kind.RC,
            "RC CONTROLLER · HOPPING",
            listOfNotNull(
                "$band · hopping across $spread channels · +%.0f dB".format(Locale.US, t.excessDb),
                moving,
                "A drone is likely being flown nearby (or Bluetooth audio is streaming close by)",
            ),
            track = t,
        )
    }

    fun located(c: RidContact): Card {
        val name = (c.model ?: c.maker ?: "DRONE").uppercase(Locale.US)
        val lines = ArrayList<String>()
        val d = c.distanceM
        val b = c.bearingDeg
        if (d != null && b != null) {
            val h = c.heightAboveTakeoffM?.let { " · ${it.roundToInt()} m above take-off" } ?: ""
            lines += "${metres(d)} ${Geo.compass(b)}$h"
            val v = c.speedMps
            val hd = c.headingDeg
            if (v != null && hd != null) {
                val closing = MapGeometry.closingSpeed(v, hd, b)
                lines += when {
                    closing > 0.5 -> "Approaching at %.0f m/s · about %s away".format(
                        Locale.US, closing, seconds(d / closing),
                    )
                    closing < -0.5 -> "Moving away at %.0f m/s".format(Locale.US, abs(closing))
                    v < 0.5 -> "Hovering"
                    else -> "Holding distance, moving at %.0f m/s".format(Locale.US, v)
                }
            }
        } else {
            lines += "Position received; waiting for your GPS fix for distance"
        }
        val od = c.operatorDistanceM
        val ob = c.operatorBearingDeg
        val via = if (c.protocols.contains(RidProtocol.DJI)) "DJI DroneID" else "Remote ID"
        lines += if (od != null && ob != null) "Pilot ${metres(od)} ${Geo.compass(ob)} · from $via" else "From $via"
        return Card(Kind.LOCATED, "$name · LOCATED", lines)
    }

    fun rfAircraft(t: Track, trend: Pair<ContactTrail.Trend, Float>): Card {
        val title = when (t.cls) {
            SignalClass.FPV_VIDEO -> "FPV DRONE · ANALOG VIDEO"
            else -> "DRONE VIDEO LINK"
        }
        val (tr, db) = trend
        val moving = when (tr) {
            ContactTrail.Trend.STRENGTHENING -> "Signal strengthening (%+.0f dB): likely approaching".format(Locale.US, db)
            ContactTrail.Trend.WEAKENING -> "Signal weakening (%+.0f dB): likely moving away".format(Locale.US, db)
            ContactTrail.Trend.STEADY -> "Signal steady"
            ContactTrail.Trend.UNKNOWN -> "Too brief to judge movement yet"
        }
        return Card(
            Kind.RF_AIRCRAFT,
            title,
            listOf(
                "%.1f MHz · %.1f MHz wide · +%.0f dB".format(Locale.US, t.centerMHz, t.bandwidthMHz, t.excessDb),
                moving,
                "No position broadcast · direction needs a directional antenna",
            ),
            videoMHz = if (t.cls == SignalClass.FPV_VIDEO) t.centerMHz else null,
            track = t,
        )
    }

    private fun metres(m: Double): String =
        if (m < 1_000) "${(m / 10).roundToInt() * 10} m" else "%.1f km".format(Locale.US, m / 1_000)

    private fun seconds(s: Double): String =
        if (s < 90) "${s.roundToInt()} s" else "${(s / 60).roundToInt()} min"
}
