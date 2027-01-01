package com.drishti.lite.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.drishti.lite.core.AlertPopup
import com.drishti.lite.core.NativeBridge
import com.drishti.lite.core.ScanController
import com.drishti.lite.core.ScanState
import com.drishti.lite.core.confirm.ThreatRegistry
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The live FPV feed, in colour, opened from the detection popup.
 *
 * Detection is untouched: this reads [ScanController.videoWatch] and pushes
 * tuning down to the radio that is already decoding. Closing the window stops
 * the video and hands the radio back to the sweep.
 */

// ---------------------------------------------------------------------------
// Entry point from DetectionPopup
// ---------------------------------------------------------------------------

/**
 * The frequency to open a feed on for this popup, or null when there is nothing
 * watchable.
 *
 * "Watchable" means an analog composite carrier this build can actually decode,
 * which is a much narrower thing than "a drone with a frequency":
 *
 *  - [ThreatRegistry.Source.FPV] is the only source that is an analog video
 *    downlink. It is the only one that passes.
 *  - DIGITAL_VIDEO is precisely the case kepyur cannot decode - digital FPV
 *    (DJI, HDZero, Walksnail) carries no composite picture.
 *  - DRONEID is OcuSync, and its own detail line says the telemetry is not
 *    readable; WIFI and REMOTE_ID are control and telemetry links, not video.
 *    All three have a real frequency with no picture on it, so offering a feed
 *    would promise something the decoder cannot deliver.
 *  - RC_LINK is excluded already by the role check.
 *
 * The life check is what makes this "telemetry we can get" rather than
 * "telemetry we could get": the registry holds an FPV contact for 20 s ACTIVE
 * and 40 s COASTING, and a coasting contact is one the sweep has already lost.
 */
fun feedFrequencyFor(st: ScanState, p: AlertPopup): Double? {
    val id = p.threatId ?: return null
    val t = st.threats.firstOrNull { it.id == id } ?: return null
    if (t.role != ThreatRegistry.Role.DRONE) return null
    if (t.source != ThreatRegistry.Source.FPV) return null
    if (t.life != ThreatRegistry.Life.ACTIVE) return null
    return t.freqMHz.takeIf { it > 0.0 }
}

/**
 * "VIEW FEED" for the detection popup, plus the feed window it opens.
 *
 * Renders nothing unless [feedFrequencyFor] finds a live analog video carrier,
 * so the popup keeps its existing shape for Remote ID, Wi-Fi, DroneID, digital
 * FPV and controller-only detections - everything whose picture this build
 * cannot decode.
 */
@Composable
fun ViewFeedAction(st: ScanState, p: AlertPopup) {
    val mhz = feedFrequencyFor(st, p) ?: return
    // Which feed is open, if any. Keyed on the alert, so acknowledging one and
    // getting another does not leave a window open on the wrong contact.
    var openColour by remember(p.threatId, p.atMs) { mutableStateOf(false) }
    var openMono by remember(p.threatId, p.atMs) { mutableStateOf(false) }

    val haveDecoder = remember { runCatching { NativeBridge.nativeColourAvailable() }.getOrDefault(false) }
    val channel = FpvChannels.nearest(mhz)
    val suffix = channel?.let { " · ${it.name}" } ?: ""
    val haveRadio = st.radioCount > 0
    // Monochrome runs at 8 Msps, which fits beside the other radio's sweep, so
    // it is the one that keeps detection up - but it needs a second radio to do
    // the sweeping. With one radio there is nothing to keep detecting with and
    // watchVideo refuses outright, so the button is not offered.
    val monoKeepsDetection = st.radioCount >= 2

    if (monoKeepsDetection) {
        OutlinedButton(
            onClick = { openMono = true },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                "VIEW FEED$suffix · KEEPS SCANNING",
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp,
                color = DColors.Phosphor,
            )
        }
        Text(
            "Black and white at 8 Msps - the other radio keeps sweeping its band.",
            color = DColors.TextDim,
            fontSize = 10.sp,
        )
    }

    OutlinedButton(
        onClick = { openColour = true },
        enabled = haveDecoder && haveRadio,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            if (monoKeepsDetection) "VIEW IN COLOUR$suffix" else "VIEW FEED$suffix",
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp,
            color = if (haveDecoder && haveRadio) DColors.Ice else DColors.TextDim,
        )
    }
    when {
        !haveDecoder -> Text(
            "No colour decoder in this build - run fetch-kepyur.sh and rebuild." +
                if (monoKeepsDetection) " Black and white still works." else "",
            color = DColors.TextDim,
            fontSize = 10.sp,
        )
        !haveRadio -> Text(
            "No HackRF connected.",
            color = DColors.TextDim,
            fontSize = 10.sp,
        )
        // Said before it happens, not after. Colour needs 20 Msps - 40 MB/s,
        // the whole of a USB 2 port - so there is always a cost, and which cost
        // depends on how many radios there are to pay it.
        ScanController.videoPausesDetection -> Text(
            "Colour STOPS detection - only one HackRF is connected.",
            color = DColors.Amber,
            fontSize = 10.sp,
        )
        else -> Text(
            "Colour takes the whole USB port and will slow or stall the other " +
                "radio's sweep.",
            color = DColors.Amber,
            fontSize = 10.sp,
        )
    }

    // Never both: the two modes want the same radio at different sample rates,
    // and the second to open would stop the first mid-frame.
    if (openMono && !openColour) {
        FeedDialog(startMHz = mhz, colour = false, onClose = { openMono = false })
    } else if (openColour) {
        FeedDialog(startMHz = mhz, colour = true, onClose = { openColour = false })
    }
}

// ---------------------------------------------------------------------------
// The feed window
// ---------------------------------------------------------------------------

/**
 * [colour] false decodes luminance only at 8 Msps, which leaves USB bandwidth
 * for the other radio to keep sweeping - so detection carries on. True decodes
 * colour at 20 Msps, which takes the whole port.
 */
@Composable
fun FeedDialog(startMHz: Double, colour: Boolean, onClose: () -> Unit) {
    val context = LocalContext.current
    val settings by ScanController.settings.collectAsStateWithLifecycle()
    val v by ScanController.videoWatch.state.collectAsStateWithLifecycle()

    var tuning by remember {
        mutableStateOf(
            FeedTuning.load(
                context = context,
                channelMHz = startMHz,
                lnaGain = settings.lnaGain,
                vgaGain = settings.vgaGain,
                biasTee = settings.biasTee,
            )
        )
    }
    var error by remember { mutableStateOf<String?>(null) }
    var showTuning by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        error = if (colour) {
            ScanController.watchVideoColour(startMHz, tuning.colourOpts())
        } else {
            ScanController.watchVideo(startMHz)
        }
        if (error == null) {
            pushRadio(tuning)
            // Carrier tracking is a colour-subcarrier control; the monochrome
            // discriminator has nothing to trim.
            if (colour) pushShift(tuning)
        }
    }

    // Hand the radio back on every exit path, not just the buttons. The alert
    // popup that hosts this window disappears the moment the threat is
    // acknowledged or ages out, which takes this composable with it - without
    // this the radio would stay on video and the sweep would never resume.
    DisposableEffect(Unit) {
        onDispose { ScanController.stopVideo() }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(DColors.Bg)
                .padding(10.dp)
        ) {
            FeedHeader(v, tuning)

            Box(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(vertical = 6.dp)
                    .border(1.dp, DColors.Line)
                    .background(Color.Black),
                contentAlignment = Alignment.Center,
            ) {
                val picture = v.picture
                when {
                    error != null -> Text(
                        error!!,
                        color = DColors.Ember,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(16.dp),
                    )
                    picture != null && v.width > 0 && v.height > 0 -> {
                        val opts = tuning.display
                        // The picture arrives finished, so this only wraps it
                        // for the draw call - no pixel work and no allocation
                        // of a 1.66 MB bitmap on the Compose thread. Keyed on
                        // pictureSeq, which moves whenever the bitmap does.
                        val bmp = remember(v.pictureSeq) { picture.asImageBitmap() }
                        val filter = remember(opts) {
                            if (opts.isIdentity) null
                            else ColorFilter.colorMatrix(
                                androidx.compose.ui.graphics.ColorMatrix(opts.colorMatrix())
                            )
                        }
                        Canvas(
                            Modifier
                                .fillMaxWidth()
                                .aspectRatio(v.width.toFloat() / v.height)
                        ) { drawPicture(bmp, opts.zoom, filter) }
                    }
                    else -> Text(
                        v.note ?: "Tuning %.1f MHz".format(Locale.US, tuning.channelMHz),
                        color = DColors.TextDim,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { showTuning = !showTuning }) {
                    Text(
                        if (showTuning) "HIDE TUNING" else "TUNING",
                        fontSize = 11.sp,
                        letterSpacing = 1.sp,
                        color = DColors.Ice,
                    )
                }
                Box(Modifier.weight(1f))
                // What this feed is costing, stated while it costs it.
                val cost = when {
                    !colour -> null
                    ScanController.videoPausesDetection -> "DETECTION STOPPED"
                    else -> "DETECTION DEGRADED"
                }
                if (cost != null) {
                    Text(cost, color = DColors.Crimson, fontSize = 10.sp,
                        fontWeight = FontWeight.Bold)
                    Box(Modifier.width(8.dp))
                } else {
                    Text("DETECTION RUNNING", color = DColors.Phosphor, fontSize = 10.sp,
                        fontWeight = FontWeight.Bold)
                    Box(Modifier.width(8.dp))
                }
                Button(
                    onClick = onClose,
                    colors = ButtonDefaults.buttonColors(containerColor = DColors.PanelHi),
                ) { Text("CLOSE", fontSize = 11.sp, color = DColors.Text) }
            }

            if (showTuning) {
                TuningPanel(
                    tuning = tuning,
                    colour = colour,
                    onChange = { next ->
                        val prev = tuning
                        tuning = next
                        next.save(context)
                        when {
                            next.needsRestart(prev) -> error = retune(next, colour)
                            else -> {
                                if (next.needsRadioPush(prev)) pushRadio(next)
                                if (next.needsPicturePush(prev)) pushPicture(next)
                                if (next.needsShiftPush(prev)) pushShift(next)
                            }
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun FeedHeader(v: com.drishti.lite.core.VideoWatch.State, tuning: FeedTuning) {
    val mhz = if (v.active) v.channelMHz else tuning.channelMHz
    val ch = FpvChannels.nearest(mhz)
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "FPV FEED",
                color = if (v.locked) DColors.Phosphor else DColors.Ember,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.4.sp,
            )
            Box(Modifier.width(10.dp))
            Text(
                "%.1f MHz%s".format(Locale.US, mhz, ch?.let { " · ${it.name}" } ?: ""),
                color = DColors.Text,
                fontSize = 12.sp,
            )
            Box(Modifier.weight(1f))
            Text(
                when {
                    !v.locked -> "SEARCHING"
                    v.colour -> "COLOUR · ${v.standardName ?: "?"}"
                    else -> "MONO · ${v.standardName ?: "?"}"
                },
                color = when {
                    !v.locked -> DColors.Amber
                    v.colour -> DColors.Phosphor
                    else -> DColors.Ice
                },
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        if (v.locked) {
            Text(
                "%d frames · %dx%d · lock %.0f%% · %.2f us · SNR %.1f dB · shift %+.0f kHz%s"
                    .format(
                        Locale.US, v.frames, v.width, v.height, v.lockFraction * 100f,
                        v.lineUs, v.snr, v.shiftHz / 1000.0,
                        if (v.clipFraction > 0.01) " · CLIPPING" else "",
                    ),
                color = if (v.clipFraction > 0.01) DColors.Ember else DColors.TextDim,
                fontSize = 9.sp,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Tuning panel
// ---------------------------------------------------------------------------

@Composable
private fun TuningPanel(tuning: FeedTuning, colour: Boolean, onChange: (FeedTuning) -> Unit) {
    var band by remember {
        mutableStateOf(FpvChannels.nearest(tuning.channelMHz)?.band ?: "R")
    }

    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(max = 320.dp)
            .verticalScroll(rememberScrollState())
            .background(DColors.Panel)
            .border(1.dp, DColors.Line)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Rule("CHANNEL")
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            FpvChannels.BAND_CODES.forEach { code ->
                Chip(code, selected = code == band, onClick = { band = code })
            }
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            FpvChannels.forBand(band).forEach { c ->
                Chip(
                    text = c.name,
                    selected = abs(c.mhz - tuning.channelMHz) < 0.5,
                    onClick = { onChange(tuning.copy(channelMHz = c.mhz)) },
                )
            }
        }
        Text(FpvChannels.bandName(band), color = DColors.TextDim, fontSize = 9.sp)
        StepRow(
            label = "Frequency",
            value = "%.1f MHz".format(Locale.US, tuning.channelMHz),
            onMinus = { onChange(tuning.copy(channelMHz = tuning.channelMHz - 1.0)) },
            onPlus = { onChange(tuning.copy(channelMHz = tuning.channelMHz + 1.0)) },
        )

        // The whole decoder block is chroma: a standard to lock the subcarrier
        // to, a comb to keep colour out of brightness, a carrier trim to hold
        // the burst. The monochrome discriminator has none of it, so showing
        // these in mono would offer controls that do nothing.
        if (colour) {
            Rule("DECODER")
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Standard", color = DColors.TextDim, fontSize = 10.sp,
                    modifier = Modifier.weight(1f))
                FeedTuning.STANDARDS.forEach { (code, label) ->
                    Chip(label, selected = code == tuning.stdForce,
                        onClick = { onChange(tuning.copy(stdForce = code)) })
                }
            }
            SwitchRow("Colour", tuning.colour) { onChange(tuning.copy(colour = it)) }
            SwitchRow("Comb filter (sharper, more CPU)", tuning.comb) {
                onChange(tuning.copy(comb = it))
            }
            SwitchRow("Smooth lines", tuning.smoothLines) {
                onChange(tuning.copy(smoothLines = it))
            }
            SwitchRow("Auto carrier tracking", tuning.autoShift) {
                onChange(tuning.copy(autoShift = it))
            }
            if (!tuning.autoShift) {
                LabeledSlider(
                    label = "Carrier trim",
                    valueText = "%+.0f kHz".format(Locale.US, tuning.shiftKHz),
                    value = tuning.shiftKHz,
                    range = -FeedTuning.SHIFT_KHZ_RANGE..FeedTuning.SHIFT_KHZ_RANGE,
                    onChange = { onChange(tuning.copy(shiftKHz = it)) },
                )
                Text(
                    "Manual trim: nudge until the picture stops tearing and colour locks.",
                    color = DColors.TextDim,
                    fontSize = 9.sp,
                )
            }
        }

        Rule("RADIO")
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("LNA", color = DColors.TextDim, fontSize = 10.sp, modifier = Modifier.width(44.dp))
            FeedTuning.LNA_STEPS.forEach { g ->
                Chip("$g", selected = g == tuning.lnaGain,
                    onClick = { onChange(tuning.copy(lnaGain = g)) })
            }
        }
        LabeledSlider(
            label = "VGA",
            valueText = "${tuning.vgaGain} dB",
            value = tuning.vgaGain.toFloat(),
            range = FeedTuning.VGA_MIN.toFloat()..FeedTuning.VGA_MAX.toFloat(),
            steps = (FeedTuning.VGA_MAX / FeedTuning.VGA_STEP) - 1,
            onChange = {
                val stepped = (it / FeedTuning.VGA_STEP).roundToInt() * FeedTuning.VGA_STEP
                onChange(tuning.copy(vgaGain = stepped.coerceIn(FeedTuning.VGA_MIN, FeedTuning.VGA_MAX)))
            },
        )
        SwitchRow("Bias-tee (powers the LNA)", tuning.biasTee) {
            onChange(tuning.copy(biasTee = it))
        }

        Rule("PICTURE")
        LabeledSlider(
            label = "Brightness",
            valueText = "%+.2f".format(Locale.US, tuning.brightness),
            value = tuning.brightness,
            range = -1f..1f,
            onChange = { onChange(tuning.copy(brightness = it)) },
        )
        LabeledSlider(
            label = "Contrast",
            valueText = "%.2f".format(Locale.US, tuning.contrast),
            value = tuning.contrast,
            range = 0.3f..3f,
            onChange = { onChange(tuning.copy(contrast = it)) },
        )
        LabeledSlider(
            label = "Saturation",
            valueText = "%.2f".format(Locale.US, tuning.saturation),
            value = tuning.saturation,
            range = 0f..2f,
            onChange = { onChange(tuning.copy(saturation = it)) },
        )
        LabeledSlider(
            label = "Zoom",
            valueText = "%.2fx".format(Locale.US, tuning.zoom),
            value = tuning.zoom,
            range = 1f..2.5f,
            onChange = { onChange(tuning.copy(zoom = it)) },
        )
        SwitchRow("Invert", tuning.invert) { onChange(tuning.copy(invert = it)) }
        TextButton(onClick = { onChange(tuning.resetDisplay()) }) {
            Text("RESET PICTURE", fontSize = 10.sp, letterSpacing = 1.sp, color = DColors.Amber)
        }
    }
}

@Composable
private fun Chip(text: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .background(if (selected) DColors.PhosphorDim else DColors.PanelHi)
            .border(1.dp, if (selected) DColors.Phosphor else DColors.Line)
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp)
    ) {
        Text(
            text,
            color = if (selected) DColors.Bg else DColors.Text,
            fontSize = 10.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
        )
    }
}

@Composable
private fun StepRow(label: String, value: String, onMinus: () -> Unit, onPlus: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = DColors.TextDim, fontSize = 10.sp, modifier = Modifier.weight(1f))
        Chip("-1", selected = false, onClick = onMinus)
        Box(Modifier.width(6.dp))
        Text(value, color = DColors.Text, fontSize = 11.sp)
        Box(Modifier.width(6.dp))
        Chip("+1", selected = false, onClick = onPlus)
    }
}

@Composable
private fun LabeledSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
    onChange: (Float) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = DColors.TextDim, fontSize = 10.sp, modifier = Modifier.weight(1f))
            Text(valueText, color = DColors.Text, fontSize = 10.sp)
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            steps = steps,
            modifier = Modifier.fillMaxWidth().height(28.dp),
            colors = SliderDefaults.colors(
                thumbColor = DColors.Phosphor,
                activeTrackColor = DColors.PhosphorDim,
                inactiveTrackColor = DColors.Line,
            ),
        )
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = DColors.TextDim, fontSize = 10.sp, modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = DColors.Phosphor,
                checkedTrackColor = DColors.PhosphorDim,
            ),
        )
    }
}

// ---------------------------------------------------------------------------
// Radio plumbing
// ---------------------------------------------------------------------------

/**
 * Re-open the stream for a channel, colour or standard change.
 *
 * Always back through ScanController, because it is what picks the radio and
 * what knows whether watching pauses detection; the UI does not get to choose
 * a radio for itself.
 */
private fun retune(next: FeedTuning, colour: Boolean): String? {
    ScanController.stopVideo()
    val err = if (colour) {
        ScanController.watchVideoColour(next.channelMHz, next.colourOpts())
    } else {
        ScanController.watchVideo(next.channelMHz)
    }
    if (err == null) {
        pushRadio(next)
        if (colour) pushShift(next)
    }
    return err
}

/** Gains and bias-tee apply without restarting the stream. */
private fun pushRadio(t: FeedTuning) {
    val dev = ScanController.videoWatch.busyDev
    if (dev < 0) return
    runCatching { NativeBridge.nativeSetGains(dev, t.lnaGain, t.vgaGain) }
    runCatching { NativeBridge.nativeSetBiasTee(dev, t.biasTee) }
}

/** Comb and smooth lines reach the decoder within a line of video. */
private fun pushPicture(t: FeedTuning) {
    ScanController.videoWatch.setPicture(t.comb, t.smoothLines)
}

/** Carrier offset: automatic tracking, or the operator's manual trim. */
private fun pushShift(t: FeedTuning) {
    ScanController.videoWatch.setShift(t.shiftKHz.toDouble() * 1000.0, t.autoShift)
}

// ---------------------------------------------------------------------------
// Picture
// ---------------------------------------------------------------------------

private fun DrawScope.drawPicture(bmp: ImageBitmap, zoom: Float, filter: ColorFilter?) {
    val z = zoom.coerceAtLeast(1f)
    val srcW = (bmp.width / z).roundToInt().coerceAtLeast(1)
    val srcH = (bmp.height / z).roundToInt().coerceAtLeast(1)
    drawImage(
        image = bmp,
        srcOffset = IntOffset((bmp.width - srcW) / 2, (bmp.height - srcH) / 2),
        srcSize = IntSize(srcW, srcH),
        dstSize = IntSize(size.width.toInt(), size.height.toInt()),
        colorFilter = filter,
        filterQuality = FilterQuality.Medium,
    )
}

