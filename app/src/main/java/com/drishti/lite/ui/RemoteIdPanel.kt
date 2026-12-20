package com.drishti.lite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drishti.lite.core.Confidence
import com.drishti.lite.core.DetectionEvent
import com.drishti.lite.core.ScanSummary
import com.drishti.lite.core.DetectionBus
import com.drishti.lite.core.gnss.GnssState
import com.drishti.lite.core.rid.RidHistory
import com.drishti.lite.core.gnss.GnssWatch
import com.drishti.lite.core.rid.Cooperation
import com.drishti.lite.core.rid.FusionState
import com.drishti.lite.core.rid.Geo
import com.drishti.lite.core.rid.RidContact
import com.drishti.lite.core.rid.RidResult
import com.drishti.lite.core.rid.RidTransport
import java.util.Locale

/**
 * The Remote ID half of the picture.
 *
 * Two blocks. The fusion strip says what the sweep and Remote ID mean when read
 * together - the state worth looking at is UNCOOPERATIVE, a strong drone signal
 * with nothing broadcasting an identity behind it. Below it, one row per
 * aircraft that is broadcasting, nearest first, with the operator's position on
 * its own line because that is the most useful number the system produces.
 */

/**
 * Everything the three engines found, in one list, graded.
 *
 * The grading is the whole point and it is shown, not implied. A decoded
 * aircraft is CONFIRMED. Drone-maker hardware actually received over the air is
 * PROBABLE. A spectrum signal, or a network merely *named* like a drone, is an
 * OBSERVATION and is drawn muted with the words "not a detection" on it.
 *
 * A hardcoded name pattern is a guess about the world. Presenting a guess as a
 * caught drone is the one failure that would make this whole instrument
 * untrustworthy, so the tiers never share a colour or a heading.
 */
@Composable
fun DetectionsSection(entries: List<DetectionBus.Entry>, nowMs: Long) {
    if (entries.isEmpty()) return
    val confirmed = entries.filter { it.event.confidence == Confidence.CONFIRMED }
    val probable = entries.filter { it.event.confidence == Confidence.PROBABLE }
    val observed = entries.filter { it.event.confidence == Confidence.OBSERVATION }
    val accent = when {
        confirmed.isNotEmpty() -> DColors.Crimson
        probable.isNotEmpty() -> DColors.Ember
        else -> DColors.PhosphorDim
    }
    TacticalFrame(label = "DETECTIONS", right = "${confirmed.size}/${probable.size}/${observed.size}", accent = accent) {
        Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            tier(confirmed, "CONFIRMED — the aircraft identified itself", DColors.Crimson, nowMs)
            tier(probable, "PROBABLE — drone hardware received, aircraft silent", DColors.Ember, nowMs)
            tier(observed, "OBSERVATIONS — not detections", DColors.TextDim, nowMs)
        }
    }
}

@Composable
private fun tier(
    rows: List<DetectionBus.Entry>,
    heading: String,
    tone: Color,
    nowMs: Long,
) {
    if (rows.isEmpty()) return
    Text(heading, color = tone, fontSize = 9.sp, letterSpacing = 1.sp, fontWeight = FontWeight.Bold)
    rows.take(8).forEach { e ->
        Row(Modifier.fillMaxWidth().background(DColors.PanelHi).padding(horizontal = 6.dp, vertical = 4.dp)) {
            Column(Modifier.weight(1f)) {
                Text(e.event.headline(), color = tone, fontSize = 11.sp)
                // Source and time, so a person can tell WHICH sensor said this
                // and how old it is.
                Text(
                    "${e.event.source.label} · ${ago(nowMs, e.lastMs)}" +
                        if (e.count > 1) " · ${e.count}x" else "",
                    color = DColors.TextDim, fontSize = 9.sp,
                )
            }
        }
    }
    Rule()
}

/** Which aircraft have been here before. */
@Composable
fun HistorySection(records: List<RidHistory.Record>, nowMs: Long) {
    if (records.isEmpty()) return
    TacticalFrame(label = "HISTORY", right = "${records.size}", accent = DColors.Ice) {
        Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            records.take(8).forEach { r ->
                Row(Modifier.fillMaxWidth().background(DColors.PanelHi).padding(horizontal = 6.dp, vertical = 4.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            (r.model ?: r.maker ?: "Aircraft") + " · " + r.uasId,
                            color = if (r.passCount > 1) DColors.Amber else DColors.Text,
                            fontSize = 11.sp,
                        )
                        val closest = r.closestEverM()
                        Text(
                            buildString {
                                append(if (r.passCount == 1) "1 pass" else "${r.passCount} passes")
                                append(" · last ").append(ago(nowMs, r.lastMs))
                                closest?.let { append(" · closest %.0f m".format(Locale.US, it)) }
                                r.operatorRegistration?.let { append(" · operator ").append(it) }
                            },
                            color = DColors.TextDim, fontSize = 9.sp,
                        )
                    }
                }
            }
            Text(
                "A pass is one visit; a returning aircraft is shown in amber.",
                color = DColors.TextDim, fontSize = 9.sp,
            )
        }
    }
}

internal fun ago(nowMs: Long, thenMs: Long): String {
    val s = ((nowMs - thenMs) / 1000).coerceAtLeast(0)
    return when {
        s < 60 -> "${s}s ago"
        s < 3600 -> "${s / 60}m ago"
        s < 86400 -> "${s / 3600}h ago"
        else -> "${s / 86400}d ago"
    }
}

/** Colour for a cooperation state: red for the one that matters. */
private fun tint(c: Cooperation): Color = when (c) {
    Cooperation.UNCOOPERATIVE -> DColors.Crimson
    Cooperation.UNIDENTIFIED_DISTANT -> DColors.Ember
    Cooperation.IDENTIFIED -> DColors.Ice
    Cooperation.RID_ONLY -> DColors.Amber
    Cooperation.HARDWARE_IDENTIFIED -> DColors.Crimson
    Cooperation.RID_UNAVAILABLE -> DColors.TextDim
    Cooperation.CLEAR -> DColors.PhosphorDim
}

@Composable
fun FusionStrip(fusion: FusionState?) {
    if (fusion == null) return
    val c = tint(fusion.cooperation)
    TacticalFrame(label = "CORRELATION", right = fusion.cooperation.name, accent = c) {
        Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(fusion.headline, color = c, fontWeight = FontWeight.Bold, fontSize = 14.sp, letterSpacing = 1.sp)
            Text(fusion.detail, color = DColors.TextDim, fontSize = 11.sp)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Readout("RF", "${fusion.rfDroneTracks}", if (fusion.rfDroneTracks > 0) DColors.Amber else DColors.PhosphorDim)
                Readout("RID", "${fusion.ridContacts}", if (fusion.ridContacts > 0) DColors.Ice else DColors.PhosphorDim)
                fusion.loudestExcessDb?.let {
                    Readout("PEAK", "+%.0f dB".format(Locale.US, it), DColors.Phosphor)
                }
            }
        }
    }
}

@Composable
fun RemoteIdSection(rid: RidResult, available: Boolean, reason: String?, wifiPace: String? = null) {
    val accent = if (rid.count > 0) DColors.Ice else DColors.PhosphorDim
    TacticalFrame(label = "REMOTE ID", right = if (available) "${rid.count}" else "OFF", accent = accent) {
        Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!available) {
                Text("NOT RECEIVING", color = DColors.Amber, fontSize = 11.sp, letterSpacing = 1.sp)
                Text(
                    reason ?: "Remote ID is not being received.",
                    color = DColors.TextDim, fontSize = 10.sp,
                )
                // Said plainly, because the absence of Remote ID is only
                // meaningful if the radio was actually listening.
                Text(
                    "While this is off, nothing can be called uncooperative.",
                    color = DColors.TextDim, fontSize = 10.sp,
                )
            } else if (rid.count == 0) {
                Text("NOTHING BROADCASTING", color = DColors.TextDim, fontSize = 11.sp, letterSpacing = 1.sp)
                Text(
                    "Analog FPV and home-built aircraft never broadcast Remote ID.",
                    color = DColors.TextDim, fontSize = 10.sp,
                )
            } else {
                rid.contacts.take(6).forEach { AircraftRow(it) }
            }
            // Said whether or not anything is in the list, because a slow
            // refresh is the likeliest reason the list looks empty.
            wifiPace?.let {
                Rule()
                Text(it, color = DColors.TextDim, fontSize = 9.sp)
            }
            if (available && rid.count > 0) {
                if (rid.swarm) {
                    Text(
                        "SWARM · ${rid.recentlyAppeared} aircraft appeared recently",
                        color = DColors.Crimson, fontWeight = FontWeight.Bold, fontSize = 11.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun AircraftRow(c: RidContact) {
    val tone = if (c.emergency) DColors.Crimson else DColors.Ice
    Row(
        Modifier.fillMaxWidth().background(DColors.PanelHi).border(1.dp, tone.copy(alpha = 0.35f)).padding(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Column(Modifier.width(44.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(if (c.emergency) "EMG" else "UAS", color = tone, fontWeight = FontWeight.Bold, fontSize = 13.sp)
            Text(
                c.transports.joinToString("/") { when (it) { RidTransport.BLE -> "BT"; RidTransport.WIFI -> "WF"; RidTransport.SDR -> "SDR" } },
                color = DColors.TextDim, fontSize = 8.sp,
            )
        }
        Column(Modifier.weight(1f).padding(start = 6.dp)) {
            Text(c.label(), color = DColors.Text, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            // What it is, as specifically as the broadcast allows.
            val what = buildList {
                c.model?.let { add(it) }
                c.maker?.let { if (c.model == null) add(it) }
                c.manufacturer?.let { if (c.model == null && c.maker == null) add("maker $it") }
                c.productCode?.let { if (c.model == null) add("product code $it") }
                if (c.motorsOn == true) add("motors running")
            }
            if (what.isNotEmpty()) {
                Text(what.joinToString(" · "), color = DColors.Ice, fontSize = 10.sp)
            }
            Text(aircraftLine(c), color = DColors.Phosphor, fontSize = 11.sp)
            Text(operatorLine(c), color = DColors.Amber, fontSize = 11.sp)
            c.operatorRegistration?.let {
                Text("OPERATOR ID $it", color = DColors.Amber, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            }
            c.selfId?.let { Text("\"$it\"", color = DColors.TextDim, fontSize = 10.sp) }
        }
    }
}

/** Range, bearing, height and speed of the aircraft, in that order of use. */
private fun aircraftLine(c: RidContact): String = buildString {
    val d = c.distanceM
    if (d == null) {
        append(if (c.hasPosition) "position known, own position unknown" else "no position broadcast")
    } else {
        append(range(d))
        c.bearingDeg?.let { append(" ").append(Geo.compass(it)).append(" %.0f°".format(Locale.US, it)) }
    }
    c.heightAboveTakeoffM?.let { append(" · %.0f m up".format(Locale.US, it)) }
    c.speedMps?.let { if (it > 0.3) append(" · %.0f m/s".format(Locale.US, it)) }
    c.horizontalAccuracyM?.let { append(" · ±%.0f m".format(Locale.US, it)) }
}

/**
 * The operator line, kept separate and in a different colour.
 *
 * This is the field that no spectrum measurement can produce, and in practice
 * the one a person acts on, so it never shares a line with the aircraft.
 */
private fun operatorLine(c: RidContact): String {
    val od = c.operatorDistanceM
    if (od == null) {
        return if (c.operatorLat != null) "operator position known, own position unknown"
        else "operator position not broadcast"
    }
    val kind = when (c.operatorLocationType) {
        0 -> "take-off point"
        1 -> "live GPS"
        2 -> "fixed"
        else -> null
    }
    return buildString {
        append("OPERATOR ").append(range(od))
        c.operatorBearingDeg?.let { append(" ").append(Geo.compass(it)) }
        kind?.let { append(" (").append(it).append(")") }
    }
}

private fun range(m: Double): String =
    if (m < 1000) "%.0f m".format(Locale.US, m) else "%.2f km".format(Locale.US, m / 1000)

/**
 * The satellite strip.
 *
 * Deliberately a readout rather than a verdict. GPS reception varies with where
 * the phone is, so the numbers are shown plainly and a warning appears only when
 * the watch reports a change - never because reception happens to be poor.
 */
@Composable
fun GnssStrip(gnss: GnssState, available: Boolean) {
    val hit = gnss.hits.firstOrNull()
    val accent = when {
        hit != null -> DColors.Ember
        !available -> DColors.TextDim
        else -> DColors.PhosphorDim
    }
    TacticalFrame(
        label = "GNSS",
        right = if (available) "${gnss.satellitesUsed}/${gnss.satellitesVisible}" else "OFF",
        accent = accent,
    ) {
        Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (!available) {
                Text("NOT WATCHING", color = DColors.TextDim, fontSize = 10.sp, letterSpacing = 1.sp)
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Readout("USED", "${gnss.satellitesUsed}", DColors.Phosphor)
                    Readout("SEEN", "${gnss.satellitesVisible}", DColors.PhosphorDim)
                    Readout("C/N0", "%.0f".format(Locale.US, gnss.meanCn0), DColors.Phosphor)
                    gnss.accuracyM?.let { Readout("ACC", "%.0f m".format(Locale.US, it), DColors.PhosphorDim) }
                }
                if (!gnss.baselineReady) {
                    Text(
                        "learning normal reception before it can report a change",
                        color = DColors.TextDim, fontSize = 9.sp,
                    )
                }
            }
            if (hit != null) {
                Text(
                    GnssWatch.headline(hit),
                    color = DColors.Ember, fontWeight = FontWeight.Bold, fontSize = 12.sp, letterSpacing = 1.sp,
                )
                Text(hit.detail, color = DColors.TextDim, fontSize = 10.sp)
                Text(GnssWatch.CAVEAT, color = DColors.TextDim, fontSize = 9.sp)
            }
        }
    }
}

/**
 * Drones found on the air, at the top of the screen.
 *
 * This is the front view: what was found, named, with the Wi-Fi network name it
 * was found on. None of the machinery behind it appears here - no scan status,
 * no refresh intervals, no receiver availability. Those live under ADVANCED for
 * when something needs diagnosing. A drone using Wi-Fi is, to the sweep, an
 * access point; it is the network's own name and vendor elements that give it
 * away, so the name is the headline rather than a footnote.
 *
 * Only CONFIRMED and PROBABLE entries reach here. A network merely named like a
 * drone stays out of the front view entirely.
 */
@Composable
fun DroneBanner(rows: List<DetectionBus.Entry>, nowMs: Long) {
    if (rows.isEmpty()) return
    val worst = rows.minOf { it.event.confidence.rank }
    val accent = if (rows.any { it.event.confidence == Confidence.CONFIRMED }) {
        DColors.Crimson
    } else {
        DColors.Ember
    }
    TacticalFrame(label = "DRONE", right = "${rows.size}", accent = accent) {
        Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            rows.take(4).forEach { e -> DroneRow(e, nowMs) }
            if (worst < Confidence.CONFIRMED.rank) {
                Text(
                    "PROBABLE entries are drone hardware heard on the air that is not " +
                        "broadcasting its identity. Position unknown.",
                    color = DColors.TextDim, fontSize = 9.sp,
                )
            }
        }
    }
}

@Composable
private fun DroneRow(e: DetectionBus.Entry, nowMs: Long) {
    val ev = e.event
    val confirmed = ev.confidence == Confidence.CONFIRMED
    val tone = if (confirmed) DColors.Crimson else DColors.Ember

    var title = "Drone"
    var network: String? = null
    var detail = ""
    var extra: String? = null

    when (ev) {
        is DetectionEvent.Aircraft -> {
            val c = ev.contact
            title = c.model ?: c.maker ?: "Aircraft"
            network = c.networkName
            detail = buildString {
                append(c.label())
                c.distanceM?.let { append(" · %.0f m".format(Locale.US, it)) }
                c.bearingDeg?.let { append(" ").append(Geo.compass(it)) }
            }
            extra = c.operatorDistanceM?.let { "OPERATOR %.0f m".format(Locale.US, it) }
                ?: c.operatorRegistration?.let { "OPERATOR ID $it" }
        }
        is DetectionEvent.Hardware -> {
            val m = ev.match
            title = m.signature.name
            network = m.label
            detail = buildString {
                append(m.detail)
                append(" · %d dBm".format(Locale.US, m.rssi))
                m.frequencyMHz?.let { append(" · $it MHz") }
            }
            if (m.hidden) extra = "network broadcasts no name"
        }
        else -> {
            title = ev.headline()
        }
    }

    Column(
        Modifier.fillMaxWidth().background(DColors.PanelHi)
            .border(1.dp, tone.copy(alpha = 0.45f)).padding(8.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title.uppercase(), color = tone, fontWeight = FontWeight.Bold, fontSize = 15.sp, letterSpacing = 1.sp)
            Text(
                "  " + if (confirmed) "CONFIRMED" else "PROBABLE",
                color = tone, fontSize = 9.sp, letterSpacing = 1.sp,
            )
        }
        // The network name, which is the thing that gives a Wi-Fi drone away.
        network?.takeIf { it.isNotBlank() }?.let {
            Text("Wi-Fi: $it", color = DColors.Ice, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        Text(detail, color = DColors.Phosphor, fontSize = 11.sp)
        extra?.let { Text(it, color = DColors.Amber, fontSize = 11.sp, fontWeight = FontWeight.Bold) }
        Text(ago(nowMs, e.lastMs) + if (e.count > 1) " · ${e.count}x" else "",
             color = DColors.TextDim, fontSize = 9.sp)
    }
}

/**
 * What the last scan found, shown when it stops.
 *
 * Three separate counts rather than one total: an identified aircraft and an
 * unidentified signal may be the same drone, and adding them would turn a
 * measurement into a guess. Where the two could be tied together the row says
 * so, and where they could not the summary says that too.
 */
@Composable
fun SummarySection(summary: ScanSummary?) {
    if (summary == null) return
    val mins = summary.durationMs / 60000
    val secs = (summary.durationMs / 1000) % 60
    TacticalFrame(
        label = "SCAN SUMMARY",
        right = "${mins}m ${secs}s",
        accent = if (summary.identifiedAircraft > 0) DColors.Crimson else DColors.Ice,
    ) {
        Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Readout("AIRCRAFT", "${summary.identifiedAircraft}",
                    if (summary.identifiedAircraft > 0) DColors.Crimson else DColors.PhosphorDim)
                Readout("UNIDENT", "${summary.unidentifiedSignals}",
                    if (summary.unidentifiedSignals > 0) DColors.Ember else DColors.PhosphorDim)
                Readout("RC", "${summary.rcLinks}",
                    if (summary.rcLinks > 0) DColors.Amber else DColors.PhosphorDim)
                Readout("HW", "${summary.hardwareOnly}", DColors.PhosphorDim)
            }
            Rule()
            if (summary.contacts.isEmpty()) {
                Text("Nothing crossed the detection threshold.", color = DColors.TextDim, fontSize = 10.sp)
            }
            summary.contacts.take(8).forEach { c ->
                Column(Modifier.fillMaxWidth().background(DColors.PanelHi).padding(6.dp)) {
                    Text(
                        buildString {
                            append(c.kind)
                            c.model?.let { append(" · ").append(it) }
                            c.category?.let { append(" (").append(it).append(")") }
                        },
                        color = if (c.identity != null) DColors.Ice else DColors.Phosphor,
                        fontSize = 11.sp, fontWeight = FontWeight.Bold,
                    )
                    c.identity?.let { Text(it, color = DColors.Text, fontSize = 10.sp) }
                    c.networkName?.takeIf { it.isNotBlank() }?.let {
                        Text("Wi-Fi: $it", color = DColors.Ice, fontSize = 10.sp)
                    }
                    // Frequency and bandwidth, which is the pair a person wants
                    // beside an identity.
                    c.centreMHz?.let { f ->
                        Text(
                            buildString {
                                append("%.3f MHz".format(Locale.US, f))
                                c.bandwidthMHz?.let { append(" · %.2f MHz wide".format(Locale.US, it)) }
                                c.excessDb?.let { append(" · +%.0f dB".format(Locale.US, it)) }
                                if (c.linked) append(" · linked to sweep")
                            },
                            color = DColors.PhosphorDim, fontSize = 10.sp,
                        )
                    }
                    if (c.lat != null && c.lon != null) {
                        Text("%.6f, %.6f".format(Locale.US, c.lat, c.lon),
                             color = DColors.Amber, fontSize = 10.sp)
                    }
                    if (c.operatorLat != null && c.operatorLon != null) {
                        Text("operator %.6f, %.6f".format(Locale.US, c.operatorLat, c.operatorLon),
                             color = DColors.Amber, fontSize = 10.sp)
                    }
                    Text(
                        buildString {
                            append("held ").append(c.heldMs / 1000).append("s")
                            c.closestM?.let { append(" · closest %.0f m".format(Locale.US, it)) }
                        },
                        color = DColors.TextDim, fontSize = 9.sp,
                    )
                }
            }
            Text("Saved as summary.txt and summary.csv with the session log.",
                 color = DColors.TextDim, fontSize = 9.sp)
        }
    }
}
