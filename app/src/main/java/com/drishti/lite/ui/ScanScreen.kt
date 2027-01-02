package com.drishti.lite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.drishti.lite.BuildConfig
import com.drishti.lite.core.Band
import com.drishti.lite.core.FrontCard
import com.drishti.lite.core.confirm.ThreatRegistry
import com.drishti.lite.core.AlarmLevel
import com.drishti.lite.core.BandMode
import com.drishti.lite.core.Health
import com.drishti.lite.core.Mode
import com.drishti.lite.core.Motion
import com.drishti.lite.core.ContactTrail
import com.drishti.lite.core.ScanController
import com.drishti.lite.core.ScanSettings
import com.drishti.lite.core.ScanState
import com.drishti.lite.core.SignalClass
import com.drishti.lite.core.Threat
import com.drishti.lite.core.Track
import java.util.Locale
import kotlin.math.roundToInt

/** Signals below this score are floor chatter; hidden unless Advanced is open. */
private const val INTERESTING_SCORE = 30

@Composable
fun ScanScreen() {
    val st by ScanController.state.collectAsStateWithLifecycle()
    val s by ScanController.settings.collectAsStateWithLifecycle()
    // The frame flow is deliberately NOT read here. Reading it in this body
    // recomposed the entire screen twenty times a second, because that is how
    // often a new sweep frame arrives. It is read inside SpectrumPane below,
    // so only that one pane follows the frame rate.
    // A one-second tick for the "how long ago" labels, which used to be given
    // System.currentTimeMillis() straight from composition - a value that is
    // different on every pass, so the banner could never be skipped.
    val nowMs by produceState(System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            kotlinx.coroutines.delay(1_000)
        }
    }

    // The drone whose video window is open. Held here, not in the popup,
    // so the window stays when the popup is acknowledged or replaced.
    var viewing by remember { mutableStateOf<ThreatRegistry.Threat?>(null) }

    Column(
        Modifier
            .background(DColors.Bg)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        // FRONT VIEW: status, map, the one card, band, controls, spectrum and
        // waterfall. Everything a glance needs; everything else is below.
        StatusHeader(st)
        // Not hidden: while either is set, detection is not working, and no
        // amount of waiting will change it.
        st.radioStalled?.let { why ->
            TacticalFrame(
                label = "RADIO STALLED",
                right = "%.0f sweeps/s · %.1f MB/s".format(Locale.US, st.sweepsPerSec, st.mbPerSec),
                accent = DColors.Ember,
            ) {
                Text(why, color = DColors.Ember, fontSize = 11.sp, modifier = Modifier.padding(8.dp))
            }
        }
        st.wifiBlocked?.let { why ->
            TacticalFrame(label = "WI-FI DETECTION OFF", right = "", accent = DColors.Ember) {
                Text(why, color = DColors.Ember, fontSize = 11.sp, modifier = Modifier.padding(8.dp))
            }
        }
        st.df?.let { DirectionPanel(it) }
        MapPane(st)
        ThreatList(st, nowMs, onViewFeed = { viewing = it })
        BandSwitch(s, st)
        ControlRow(st, s)

        SpectrumPane(st.activeBand)
        TraceKey()

        TacticalFrame(
            label = "WATERFALL",
            right = if (st.mode != Mode.IDLE) "%.0f sweeps/s".format(Locale.US, st.sweepsPerSec) else "HOLD",
            accent = DColors.PhosphorDim,
        ) {
            WaterfallView(st.activeBand, Modifier.fillMaxWidth().height(210.dp))
        }

        // DETAILS: unchanged panels, moved below the waterfall.
        VideoPane()
        // With two radios both bands are live at once, so the band control
        // only chooses which waterfall is on screen - nothing retunes.
        if (st.radioCount >= 2) {
            TacticalFrame(
                label = "DUAL BAND · 2 RADIOS",
                right = "%.0f + %.0f sweeps/s".format(Locale.US, st.sweepsPerSec24, st.sweepsPerSec58),
                accent = DColors.Phosphor,
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(
                            "2.4 GHz and 5.8 GHz watched together",
                            color = DColors.Phosphor, fontSize = 11.sp,
                        )
                        Text(
                            "RC link and video downlink can now be seen at the same instant",
                            color = DColors.TextDim, fontSize = 9.sp,
                        )
                    }
                    TextButton(onClick = { ScanController.swapBands() }) {
                        Text("SWAP", fontSize = 10.sp, color = DColors.Ice)
                    }
                }
            }
        }
        TopStrip(st, s)
        AdvancedPanel(s, st)
        Spacer(Modifier.height(20.dp))
    }

    DetectionPopup(st, onViewFeed = {
        viewing = it
        ScanController.dismissPopup()
    })
    viewing?.let { FeedDialog(st, it, onClose = { viewing = null }) }
}

/** Build, link state and session size — the things to check before trusting a run. */
@Composable
private fun TopStrip(st: ScanState, s: ScanSettings) {
    StatusStrip(
        listOf(
            Triple("BUILD", BuildConfig.VERSION_NAME, DColors.Ice),
            Triple(
                "LINK",
                if (st.deviceOpen) "ONLINE" else "OFFLINE",
                if (st.deviceOpen) DColors.Phosphor else DColors.Crimson,
            ),
            Triple(
                "GAIN",
                if (s.autoGain) "AUTO" else "${s.lnaGain}/${s.vgaGain}",
                if (s.autoGain) DColors.Phosphor else DColors.Amber,
            ),
            Triple(
                "LOG",
                if (st.mode == Mode.IDLE) "IDLE" else "%.0f MB".format(Locale.US, st.sessionMb),
                if (st.mode == Mode.IDLE) DColors.TextDim else DColors.Phosphor,
            ),
        ),
    )
}

/**
 * One line of status and one pill. The pill reads st.alarm, which only rises
 * for a real aircraft class, a drone network name, or a decoded aircraft.
 */
@Composable
private fun StatusHeader(st: ScanState) {
    val idle = st.mode == Mode.IDLE
    val drones = st.threats.count { it.role == ThreatRegistry.Role.DRONE }
    val rcs = st.threats.count { it.role == ThreatRegistry.Role.RC }
    Column(Modifier.fillMaxWidth().padding(top = 2.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("GUARD", color = DColors.Text, fontWeight = FontWeight.Bold, fontSize = 15.sp, letterSpacing = 4.sp)
            Box(Modifier.weight(1f))
            val (label, c) = when {
                drones + rcs > 0 -> "THREATS DETECTED" to (if (drones > 0) DColors.Crimson else DColors.Amber)
                idle -> "STANDBY" to DColors.TextDim
                else -> "NO THREATS" to DColors.Phosphor
            }
            Row(
                Modifier
                    .background(c.copy(alpha = 0.12f), RoundedCornerShape(50))
                    .border(1.dp, c.copy(alpha = 0.6f), RoundedCornerShape(50))
                    .padding(horizontal = 12.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(8.dp).background(c, RoundedCornerShape(50)))
                Spacer(Modifier.width(7.dp))
                Text(label, color = c, fontWeight = FontWeight.Bold, fontSize = 12.sp, letterSpacing = 1.sp)
            }
        }
        // The count, as large as anything on the screen.
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CountTile("DRONE", drones, DColors.Crimson, Modifier.weight(1f))
            CountTile("RC", rcs, DColors.Amber, Modifier.weight(1f))
        }
        SirenBar(st)
        val radio = when {
            !st.deviceOpen -> "RADIO offline"
            idle -> "RADIO ready"
            else -> "RADIO %.0f sweeps/s".format(Locale.US, st.sweepsPerSec)
        }
        val gps = st.meAccuracyM?.let { "GPS ±$it m" } ?: if (st.me != null) "GPS fix" else "GPS no fix"
        Text("$radio  ·  $gps  ·  v${BuildConfig.VERSION_NAME}", color = DColors.TextDim, fontSize = 11.sp)
        // What the phone's own Wi-Fi is handing the app. "0 networks" or
        // "no results yet" means Android is withholding the list.
        st.receiverStatus?.let { Text(it, color = DColors.TextDim, fontSize = 10.sp) }
        st.dwellNote?.let { Text(it, color = DColors.TextDim, fontSize = 10.sp) }
        if (idle) Text(st.message, color = DColors.Text, fontSize = 12.sp)
        if (st.mode == Mode.REPLAY) Text("REPLAY ${st.replayName}", color = DColors.Ice, fontSize = 11.sp)
    }
}

/** Siren control: one tap to acknowledge, or silence for five minutes. */
@Composable
private fun SirenBar(st: ScanState) {
    if (st.sirenOn) {
        Row(
            Modifier
                .fillMaxWidth()
                .background(DColors.Crimson.copy(alpha = 0.22f), RoundedCornerShape(10.dp))
                .border(1.dp, DColors.Crimson, RoundedCornerShape(10.dp))
                .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "SIREN · ${st.unacknowledged} unacknowledged",
                color = DColors.Crimson, fontWeight = FontWeight.Bold, fontSize = 12.sp, modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { ScanController.silence() }) { Text("SILENCE 5 MIN", fontSize = 11.sp, color = DColors.Amber) }
            Button(
                onClick = { ScanController.acknowledge() },
                colors = ButtonDefaults.buttonColors(containerColor = DColors.Crimson),
            ) { Text("ACKNOWLEDGE", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
        }
    } else if (st.silencedUntilMs > 0L) {
        val left by produceState(initialValue = st.silencedUntilMs - System.currentTimeMillis(), st.silencedUntilMs) {
            while (true) {
                value = st.silencedUntilMs - System.currentTimeMillis()
                kotlinx.coroutines.delay(1000)
            }
        }
        val secs = (left / 1000).coerceAtLeast(0)
        Row(
            Modifier
                .fillMaxWidth()
                .background(DColors.Amber.copy(alpha = 0.10f), RoundedCornerShape(10.dp))
                .border(1.dp, DColors.Amber.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                .padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "ALARMS SILENCED · %d:%02d left".format(Locale.US, secs / 60, secs % 60),
                color = DColors.Amber, fontSize = 12.sp, modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { ScanController.resumeAlarms() }) { Text("RESUME", fontSize = 11.sp) }
        }
    }
}

/**
 * Direction (only when the drone broadcasts its position) and movement (only
 * once it is known). Nothing at all otherwise - no placeholder.
 */
@Composable
private fun MotionLines(m: Motion.Info, size: androidx.compose.ui.unit.TextUnit) {
    m.direction?.let { dir ->
        val dist = m.distanceM?.let { d -> if (d >= 1000) " · %.1f km".format(Locale.US, d / 1000) else " · %.0f m".format(Locale.US, d) } ?: ""
        Text("DIRECTION  $dir$dist", color = DColors.Ice, fontWeight = FontWeight.Bold, fontSize = size)
    }
    m.speedMps?.let { sp ->
        val heading = m.courseDeg?.let { " · heading " + com.drishti.lite.core.rid.Geo.compass(it) } ?: ""
        Text("SPEED  %.0f m/s (%.0f km/h)%s".format(Locale.US, sp, sp * 3.6, heading), color = DColors.Ice, fontSize = size)
    }
    if (m.trend != Motion.Trend.UNKNOWN) {
        val c = when (m.trend) {
            Motion.Trend.APPROACHING -> DColors.Crimson
            Motion.Trend.RECEDING -> DColors.Phosphor
            else -> DColors.Amber
        }
        Text(m.trend.label, color = c, fontWeight = FontWeight.Bold, fontSize = size, letterSpacing = 1.sp)
    }
}

@Composable
private fun CountTile(label: String, n: Int, colour: Color, modifier: Modifier = Modifier) {
    val c = if (n > 0) colour else DColors.TextDim
    Row(
        modifier
            .background(c.copy(alpha = if (n > 0) 0.14f else 0.05f), RoundedCornerShape(10.dp))
            .border(1.dp, c.copy(alpha = if (n > 0) 0.7f else 0.3f), RoundedCornerShape(10.dp))
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("$n", color = c, fontWeight = FontWeight.Bold, fontSize = 30.sp)
        Spacer(Modifier.width(10.dp))
        Text(label, color = c, fontWeight = FontWeight.Bold, fontSize = 15.sp, letterSpacing = 2.sp)
    }
}

/**
 * The map. Decoded aircraft get a marker; aircraft heard but not placed are
 * listed over a shaded field, never given an invented position.
 */
@Composable
private fun MapPane(st: ScanState) {
    val located = st.rid.contacts.filter { it.hasPosition }
    val unlocated = st.threats
        .filter { it.source != ThreatRegistry.Source.REMOTE_ID }
        .filterNot { t ->
            t.source == ThreatRegistry.Source.DRONEID &&
                located.any { c -> c.uasId?.let { id -> t.detail.contains("serial $id") } == true }
        }
        .map { t ->
            (if (t.role == ThreatRegistry.Role.DRONE) "DRONE " else "RC ") + t.name.take(16) +
                (if (t.freqMHz > 0) " %.0f MHz".format(Locale.US, t.freqMHz) else "")
        }
    val halo = if (unlocated.isEmpty()) DColors.PhosphorDim else DColors.Ember
    Box(
        Modifier
            .fillMaxWidth()
            .height(250.dp)
            .background(DColors.Panel)
            .border(1.dp, DColors.Line),
    ) {
        TacticalMap(
            me = st.me,
            meAccuracyM = st.meAccuracyM,
            located = located,
            trails = st.mapTrails,
            unlocated = unlocated,
            haloColour = halo,
            modifier = Modifier.fillMaxSize(),
            bearings = st.df?.marks ?: emptyList(),
            dfFix = st.df?.fix,
        )
    }
}

/**
 * Every confirmed drone and RC controller, one row each. ACTIVE rows are
 * bright; COASTING rows (no fresh evidence, still counted) are dimmed and
 * say how long ago they were last confirmed. Nothing else is listed: no
 * wideband, no hopping, no Wi-Fi survey.
 */
@Composable
private fun ThreatList(st: ScanState, nowMs: Long, onViewFeed: (ThreatRegistry.Threat) -> Unit) {
    if (st.threats.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (t in st.threats) {
            val base = if (t.role == ThreatRegistry.Role.DRONE) DColors.Crimson else DColors.Amber
            val coasting = t.life == ThreatRegistry.Life.COASTING
            val c = if (coasting) base.copy(alpha = 0.55f) else base
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(c.copy(alpha = 0.08f), RoundedCornerShape(10.dp))
                    .border(1.dp, c.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (t.role == ThreatRegistry.Role.DRONE) "DRONE" else "RC", color = c, fontWeight = FontWeight.Bold, fontSize = 13.sp, letterSpacing = 1.sp)
                    Spacer(Modifier.width(8.dp))
                    Text(t.name, color = if (coasting) DColors.TextDim else DColors.Text, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    Text(t.id, color = DColors.TextDim, fontSize = 10.sp)
                }
                val freq = if (t.freqMHz > 0) "%.0f MHz".format(Locale.US, t.freqMHz) else null
                Text(listOfNotNull(freq, t.detail.takeIf { it.isNotBlank() }).joinToString(" · "), color = DColors.TextDim, fontSize = 12.sp)
                st.motion[t.id]?.let { MotionLines(it, 13.sp) }
                val ageS = ((nowMs - t.lastMs) / 1000).coerceAtLeast(0)
                val onS = ((t.lastMs - t.firstMs) / 1000).coerceAtLeast(0)
                Text(
                    if (coasting) "Signal lost ${ageS}s ago · still counted" else "ACTIVE · tracked for ${onS / 60}:%02d".format(Locale.US, onS % 60),
                    color = c, fontSize = 11.sp,
                )
                if (hasFeed(t)) ViewFeedButton(onClick = { onViewFeed(t) })
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (t.freqMHz in 2300.0..6000.0 && st.mode == Mode.LIVE && st.df?.targetId != t.id) {
                        OutlinedButton(onClick = { ScanController.startDirectionFinding(t.id) }) {
                            Text("FIND DIRECTION", fontSize = 12.sp, color = DColors.Ice)
                        }
                    }
                }
            }
        }
    }
}

/**
 * The spectrum, and the only composable that follows the sweep frame rate.
 *
 * Isolating the frame subscription here is the whole point: Compose recomposes
 * what reads changed state, so with the read inside this function the twenty-
 * per-second frame updates stop at its boundary instead of redrawing every
 * panel on the screen. SpectrumView itself is untouched.
 */
@Composable
private fun SpectrumPane(band: Band) {
    val frame by ScanController.framesFor(band).collectAsStateWithLifecycle()
    // Counted here, where the pane actually redraws, so the diagnostic can
    // say whether the UI is keeping up with the sweep or falling behind it.
    Health.frameDrawn()
    TacticalFrame(
        label = "SPECTRUM · ${band.label}",
        right = if (frame != null) {
            "%.0f–%.0f MHz".format(Locale.US, frame!!.minHz / 1e6, frame!!.maxHz / 1e6)
        } else {
            "—"
        },
        accent = DColors.PhosphorDim,
    ) {
        SpectrumView(frame, band, Modifier.fillMaxWidth().height(130.dp))
    }
}

/** Three-position band selector. One receiver hears one band, so AUTO alternates. */
@Composable
private fun BandSwitch(s: ScanSettings, st: ScanState) {
    Row(
        Modifier.fillMaxWidth().background(DColors.Panel).border(1.dp, DColors.Line).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        BandMode.entries.forEach { m ->
            val sel = s.bandMode == m
            Column(
                Modifier
                    .weight(1f)
                    .background(if (sel) DColors.Phosphor.copy(alpha = 0.16f) else Color.Transparent)
                    .border(1.dp, if (sel) DColors.Phosphor.copy(alpha = 0.7f) else Color.Transparent)
                    .clickable { ScanController.updateSettings { it.copy(bandMode = m) } }
                    .padding(vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    m.label.uppercase(Locale.US),
                    color = if (sel) DColors.Phosphor else DColors.TextDim,
                    fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                    fontSize = 14.sp, letterSpacing = 1.sp,
                )
                Text(
                    when (m) {
                        BandMode.B24 -> "CTRL + VIDEO"
                        BandMode.B58 -> "FPV / HD"
                        BandMode.AUTO ->
                            if (st.mode != Mode.IDLE && s.bandMode == BandMode.AUTO && st.bandSecondsLeft > 0) {
                                "${st.activeBand.shortLabel} · ${st.bandSecondsLeft}s"
                            } else {
                                "ALTERNATING"
                            }
                    },
                    color = if (sel) DColors.PhosphorDim else DColors.TextDim,
                    fontSize = 9.sp, letterSpacing = 0.8.sp,
                )
            }
        }
    }
}

@Composable
private fun ControlRow(st: ScanState, s: ScanSettings) {
    Row(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
        if (st.mode == Mode.IDLE) {
            Button(
                onClick = { ScanController.startLive() },
                modifier = Modifier.weight(1.3f).height(50.dp),
                colors = ButtonDefaults.buttonColors(containerColor = DColors.Phosphor, contentColor = Color(0xFF04120C)),
            ) { Text("▶  START", fontWeight = FontWeight.Bold, fontSize = 15.sp, letterSpacing = 1.5.sp) }
        } else {
            Button(
                onClick = { ScanController.stop() },
                modifier = Modifier.weight(1.3f).height(50.dp),
                colors = ButtonDefaults.buttonColors(containerColor = DColors.Crimson, contentColor = Color.White),
            ) { Text("■  STOP", fontWeight = FontWeight.Bold, fontSize = 15.sp, letterSpacing = 1.5.sp) }
        }
        OutlinedButton(
            onClick = { ScanController.calibrate() },
            enabled = st.mode != Mode.IDLE,
            modifier = Modifier.weight(1f).height(50.dp),
        ) { Text("ZERO", fontSize = 12.sp, letterSpacing = 1.sp) }
    }
    if (st.mode != Mode.IDLE) {
        Text(st.message, color = DColors.TextDim, fontSize = 10.sp)
    }
}

@Composable
private fun TraceKey() {
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.padding(start = 2.dp)) {
        Text("━ PEAK", color = DColors.TracePeak, fontSize = 9.sp)
        Text("━ AVG", color = DColors.TraceAvg, fontSize = 9.sp)
        Text("━ FLOOR", color = DColors.TraceFloor, fontSize = 9.sp)
        Text("┄ THRESH", color = DColors.TraceThresh, fontSize = 9.sp)
    }
}

@Composable
private fun Signals(tracks: List<Track>, s: ScanSettings) {
    val shown = if (s.simpleMode) tracks.filter { it.score >= INTERESTING_SCORE } else tracks
    TacticalFrame(label = "CONTACTS", right = "${shown.size}", accent = DColors.PhosphorDim) {
        Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (shown.isEmpty()) {
                Text("NO CONTACTS", color = DColors.TextDim, fontSize = 11.sp, letterSpacing = 1.sp)
            }
            shown.take(6).forEach { t -> ContactRow(t, s) }
        }
    }
}

@Composable
private fun ContactRow(t: Track, s: ScanSettings) {
    val c = when {
        t.score >= Threat.ALERT.minScore -> DColors.Crimson
        t.score >= Threat.WARNING.minScore -> DColors.Ember
        else -> DColors.Amber
    }
    val tag = when (t.cls) {
        SignalClass.RC_CONTROL -> "RC"
        SignalClass.FPV_VIDEO -> "FPV"
        SignalClass.VIDEO_OFF_GRID, SignalClass.VIDEO_LINK -> "VID"
        SignalClass.WIFI_LIKE -> "WIFI"
        else -> "SIG"
    }
    Row(
        Modifier.fillMaxWidth().background(DColors.PanelHi).border(1.dp, c.copy(alpha = 0.35f)).padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            Modifier.width(44.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(tag, color = c, fontWeight = FontWeight.Bold, fontSize = 13.sp)
            Text("${t.score}", color = DColors.TextDim, fontSize = 9.sp)
        }
        Column(Modifier.weight(1f).padding(start = 6.dp)) {
            Text(
                "%.2f MHz  ·  %.1f MHz  ·  +%.0f dB".format(Locale.US, t.centerMHz, t.bandwidthMHz, t.excessDb),
                color = DColors.Text, fontSize = 12.sp,
            )
            Text(t.cls.label, color = DColors.TextDim, fontSize = 10.sp)
            // Whether it is closing. Judged on level, because level exists for
            // every contact while a position does not - so the wording stays
            // cautious and the dB figure is shown behind it.
            val (trend, dB) = ScanController.trendOf(t)
            if (trend != ContactTrail.Trend.UNKNOWN) {
                Text(
                    trend.label + " · %+.0f dB over the last minute".format(Locale.US, dB),
                    color = when (trend) {
                        ContactTrail.Trend.STRENGTHENING -> DColors.Ember
                        ContactTrail.Trend.WEAKENING -> DColors.PhosphorDim
                        else -> DColors.TextDim
                    },
                    fontSize = 10.sp,
                )
            }
            if (!s.simpleMode) {
                Text(
                    "seen %d%%  burst %.1f dB  wobble %.1f dB".format(
                        Locale.US, (t.presence * 100).roundToInt(), t.burstiness, t.steadinessDb,
                    ),
                    color = DColors.TextDim, fontSize = 9.sp,
                )
            }
        }
        // Only offered for a video-class contact on a two-radio rig: there is
        // nothing to demodulate on an RC hop, and with one radio watching
        // would stop detection.
        if (ScanController.dualBand &&
            (t.cls == SignalClass.FPV_VIDEO || t.cls == SignalClass.VIDEO_OFF_GRID ||
                t.cls == SignalClass.VIDEO_LINK)
        ) {
            TextButton(onClick = { ScanController.watchVideo(t.centerMHz) }) {
                Text("WATCH", fontSize = 10.sp, color = DColors.Ice)
            }
        }
        TextButton(onClick = { ScanController.ignoreTrack(t) }) { Text("MASK", fontSize = 10.sp) }
    }
}

@Composable
private fun DetectionPopup(st: ScanState, onViewFeed: (ThreatRegistry.Threat) -> Unit) {
    val p = st.popup ?: return
    AlertDialog(
        onDismissRequest = { ScanController.dismissPopup() },
        containerColor = DColors.Panel,
        title = {
            Text(
                p.headline,
                color = DColors.threat(p.threat),
                fontWeight = FontWeight.Bold,
                fontSize = 17.sp,
                letterSpacing = 1.2.sp,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(p.detail, color = DColors.Text, fontSize = 13.sp)
                p.threatId?.let { id -> st.motion[id] }?.let { MotionLines(it, 15.sp) }
                // Every drone with a radio signal, not only analog FPV.
                val drone = p.threatId?.let { id -> st.threats.firstOrNull { it.id == id } ?: p.announced }
                    ?.takeIf(::hasFeed)
                if (drone != null) ViewFeedButton(onClick = { onViewFeed(drone) })
            }
        },
        confirmButton = {
            Button(
                onClick = { ScanController.acknowledge() },
                colors = ButtonDefaults.buttonColors(containerColor = DColors.Crimson),
            ) { Text("ACKNOWLEDGE", fontWeight = FontWeight.Bold) }
        },
        dismissButton = { TextButton(onClick = { ScanController.silence() }) { Text("SILENCE 5 MIN", color = DColors.Amber) } },
    )
}

@Composable
private fun AdvancedPanel(s: ScanSettings, st: ScanState) {
    var showBiasWarn by remember { mutableStateOf(false) }

    if (s.simpleMode) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            TextButton(onClick = { ScanController.updateSettings { it.copy(simpleMode = false) } }) {
                Text("ADVANCED", fontSize = 10.sp, letterSpacing = 1.sp)
            }
            TextButton(onClick = { ScanController.testAlert() }) {
                Text("TEST ALERT", fontSize = 10.sp, letterSpacing = 1.sp)
            }
        }
        return
    }

    TacticalFrame(label = "ADVANCED", accent = DColors.Amber) {
        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("RF amp locked OFF", color = DColors.Phosphor, fontSize = 11.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = { ScanController.updateSettings { it.copy(simpleMode = true) } }) {
                    Text("SIMPLE", fontSize = 10.sp)
                }
            }

            SwitchRow("Automatic gain", s.autoGain) { on ->
                ScanController.updateSettings { it.copy(autoGain = on) }
            }
            LabeledSlider("Dwell per band (AUTO)", "${s.autoDwellSeconds} s", s.autoDwellSeconds.toFloat(), 3f..30f, 26) { v ->
                ScanController.updateSettings { it.copy(autoDwellSeconds = v.roundToInt()) }
            }
            if (!s.autoGain) {
                LabeledSlider("LNA (IF) gain", "${s.lnaGain} dB", s.lnaGain.toFloat(), 0f..40f, 4) { v ->
                    ScanController.updateSettings { it.copy(lnaGain = (v / 8f).roundToInt() * 8) }
                }
                LabeledSlider("VGA (baseband) gain", "${s.vgaGain} dB", s.vgaGain.toFloat(), 0f..62f, 30) { v ->
                    ScanController.updateSettings { it.copy(vgaGain = (v / 2f).roundToInt() * 2) }
                }
            }
            LabeledSlider("Detection threshold", "${s.thresholdDb.roundToInt()} dB", s.thresholdDb, 4f..25f, 20) { v ->
                ScanController.updateSettings { it.copy(thresholdDb = v.roundToInt().toFloat()) }
            }
            LabeledSlider("Confirm after", "${s.persistFrames * 50} ms", s.persistFrames.toFloat(), 2f..40f, 37) { v ->
                ScanController.updateSettings { it.copy(persistFrames = v.roundToInt()) }
            }
            LabeledSlider("FFTs per block", "${s.fftsPerBlock}", s.fftsPerBlock.toFloat(), 1f..12f, 10) { v ->
                ScanController.updateSettings { it.copy(fftsPerBlock = v.roundToInt()) }
            }
            LabeledSlider("IQ recording length", "${s.recordSeconds} s", s.recordSeconds.toFloat(), 2f..60f, 57) { v ->
                ScanController.updateSettings { it.copy(recordSeconds = v.roundToInt()) }
            }

            SwitchRow("Bias-tee 3.3 V on antenna port", s.biasTee) { on ->
                if (on) showBiasWarn = true else ScanController.updateSettings { it.copy(biasTee = false) }
            }
            SwitchRow("Alert sound", s.alertSound) { on -> ScanController.updateSettings { it.copy(alertSound = on) } }
            SwitchRow("Alert vibration", s.alertVibrate) { on -> ScanController.updateSettings { it.copy(alertVibrate = on) } }
            SwitchRow("Siren until acknowledged", s.alertSiren) { on -> ScanController.updateSettings { it.copy(alertSiren = on) } }
            SwitchRow("Digital FPV video (DJI O3/O4, Walksnail, HDZero)", s.digitalFpv) { on -> ScanController.updateSettings { it.copy(digitalFpv = on) } }
            SwitchRow("1.2 GHz video looks (needs 1.2 GHz antenna)", s.scan12Ghz) { on -> ScanController.updateSettings { it.copy(scan12Ghz = on) } }
            SwitchRow("868/915 MHz RC looks (needs sub-GHz antenna)", s.scanSubGhz) { on -> ScanController.updateSettings { it.copy(scanSubGhz = on) } }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = { ScanController.testAlert() }) { Text("TEST ALERT", fontSize = 11.sp) }
                OutlinedButton(onClick = { ScanController.toggleRecording() }, enabled = st.mode == Mode.LIVE) {
                    Text(if (st.recording) "STOP IQ" else "REC IQ", fontSize = 11.sp)
                }
            }

            if (s.ignored.isNotEmpty()) {
                Rule("MASKED")
                Text(
                    s.ignored.joinToString { "%.1f–%.1f".format(Locale.US, it.minMHz, it.maxMHz) },
                    color = DColors.TextDim, fontSize = 10.sp,
                )
                TextButton(onClick = { ScanController.clearIgnored() }) { Text("CLEAR MASKS", fontSize = 10.sp) }
            }

            Rule()
            // The one control that separates the radios from the sweep. If the
            // phone ever struggles, turning this off answers in a single step
            // whether the cause is the Bluetooth and Wi-Fi scanning or the
            // HackRF path.
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Passive receivers", color = DColors.Phosphor, fontSize = 11.sp)
                    Text(
                        "Bluetooth and Wi-Fi listening, used to name aircraft. " +
                            "Off leaves only the HackRF sweep running.",
                        color = DColors.TextDim, fontSize = 9.sp,
                    )
                }
                Switch(
                    checked = s.remoteIdEnabled,
                    onCheckedChange = { ScanController.setRemoteIdEnabled(it) },
                )
            }
            // What the receivers are ACTUALLY returning. Needed because a
            // silent Wi-Fi path looks identical whether the permission is
            // missing, location services are off, Android is throttling the
            // scan, or the network is simply not one the catalog knows - and
            // those four need four different fixes.
            Text(Health.line(), color = DColors.TextDim, fontSize = 9.sp)
            st.receiverStatus?.let { line ->
                Text(line, color = DColors.Ice, fontSize = 9.sp)
                if (line.contains("0 networks") || line.contains("no results")) {
                    Text(
                        "No networks are reaching the app. Check that Location is " +
                            "switched on in Android settings - network names are hidden " +
                            "without it, even when the permission is granted.",
                        color = DColors.Ember, fontSize = 9.sp,
                    )
                }
            }
        }
    }

    // Diagnostics live behind ADVANCED, not in the front view.
    if (!s.simpleMode) {
        val nowMs = System.currentTimeMillis()
        DetectionsSection(st.detectionRows, nowMs)
        RemoteIdSection(
            st.rid, ScanController.remoteIdAvailable(), ScanController.remoteIdReason(),
            ScanController.wifiPaceAdvice(),
        )
        GnssStrip(ScanController.gnssState(), ScanController.gnssAvailable())
        HistorySection(st.historyRows, nowMs)
    }

    if (showBiasWarn) {
        AlertDialog(
            onDismissRequest = { showBiasWarn = false },
            containerColor = DColors.Panel,
            title = { Text("ENABLE BIAS-TEE?", color = DColors.Amber, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "This puts 3.3 V (max ~50 mA) on the HackRF antenna port.\n\n" +
                        "Only enable it if an LNA is connected DIRECTLY to the HackRF and its datasheet says it " +
                        "can be powered through the RF port at 3.3 V.\n\n" +
                        "Never enable it with only an antenna connected — many antennas are a DC short.",
                    color = DColors.Text,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showBiasWarn = false
                    ScanController.updateSettings { it.copy(biasTee = true) }
                }) { Text("LNA SUPPORTS IT") }
            },
            dismissButton = { TextButton(onClick = { showBiasWarn = false }) { Text("CANCEL") } },
        )
    }
}

@Composable
private fun LabeledSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    onChange: (Float) -> Unit,
) {
    Column {
        Row {
            Text(label, color = DColors.Text, fontSize = 12.sp, modifier = Modifier.weight(1f))
            Text(valueText, color = DColors.Phosphor, fontSize = 12.sp)
        }
        Slider(value = value, onValueChange = onChange, valueRange = range, steps = steps)
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(label, color = DColors.Text, fontSize = 12.sp, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
