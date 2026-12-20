package com.drishti.lite.ui

import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.drishti.lite.core.LogEntry
import com.drishti.lite.core.ScanController
import com.drishti.lite.core.SessionLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun LogScreen(onReplayStarted: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val entries by ScanController.log.entries.collectAsStateWithLifecycle()
    var refresh by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf<String?>(null) }
    var confirmClear by remember { mutableStateOf(false) }

    val sessions = remember(refresh) {
        SessionLog.sessionsDir(ctx).listFiles { f -> f.isDirectory }
            ?.sortedByDescending { it.name } ?: emptyList()
    }
    val recordings = remember(refresh) {
        ScanController.recordingsDir().listFiles { f -> f.name.endsWith(".drs") }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { ScanController.startReplay(uri); onReplayStarted() }
    }

    LazyColumn(
        Modifier.fillMaxSize().background(DColors.Bg).padding(horizontal = 8.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        item {
            Spacer(Modifier.height(6.dp))
            Rule("SESSION RECORDINGS")
            Text(
                "Every run writes a full record: one row per frame, one row per signal per frame " +
                    "(confirmed or not), and the spectrum itself several times a second. Share the " +
                    "zip for analysis.",
                color = DColors.TextDim, fontSize = 10.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(onClick = { refresh++ }) { Text("REFRESH", fontSize = 10.sp) }
            }
        }
        if (sessions.isEmpty()) {
            item { Text("No sessions yet — press START on the scan screen.", color = DColors.TextDim, fontSize = 11.sp) }
        }
        items(sessions, key = { it.absolutePath }) { dir ->
            SessionRow(
                dir = dir,
                onShare = {
                    busy = dir.name
                    scope.launch {
                        val zip = withContext(Dispatchers.IO) { SessionLog.zipFolder(dir) }
                        busy = null
                        if (zip != null) share(ctx, zip, "application/zip", "DRISHTI session ${dir.name}")
                    }
                },
                onDelete = { dir.deleteRecursively(); File(dir.parentFile, "${dir.name}.zip").delete(); refresh++ },
                busy = busy == dir.name,
            )
        }

        item {
            Spacer(Modifier.height(10.dp))
            Rule("CONFIRMED DETECTIONS  (${entries.size})")
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(onClick = {
                    val i = ScanController.log.shareIntent()
                    if (i != null) ctx.startActivity(Intent.createChooser(i, "Export detections CSV"))
                }, enabled = entries.isNotEmpty()) { Text("EXPORT CSV", fontSize = 11.sp) }
                OutlinedButton(onClick = { confirmClear = true }, enabled = entries.isNotEmpty()) {
                    Text("CLEAR", fontSize = 11.sp)
                }
            }
            Spacer(Modifier.height(6.dp))
            // Flight paths, for review on a map afterwards. Only decoded
            // positions go in - a sweep contact has a frequency and a level
            // but no location, so there is nothing honest to plot for one.
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = {
                    val files = ScanController.exportTracks()
                    val kml = files.firstOrNull { it.name.endsWith(".kml") }
                    if (kml != null) {
                        val i = ScanController.shareFile(kml, "application/vnd.google-earth.kml+xml")
                        if (i != null) ctx.startActivity(Intent.createChooser(i, "Aircraft tracks (KML)"))
                    }
                }) { Text("TRACKS KML", fontSize = 11.sp) }
                OutlinedButton(onClick = {
                    val files = ScanController.exportTracks()
                    val gpx = files.firstOrNull { it.name.endsWith(".gpx") }
                    if (gpx != null) {
                        val i = ScanController.shareFile(gpx, "application/gpx+xml")
                        if (i != null) ctx.startActivity(Intent.createChooser(i, "Aircraft tracks (GPX)"))
                    }
                }) { Text("TRACKS GPX", fontSize = 11.sp) }
            }
        }
        items(entries.take(120)) { e -> LogRow(e) }

        item {
            Spacer(Modifier.height(10.dp))
            Rule("IQ RECORDINGS  (${recordings.size})")
            Text(
                "Raw sweep data. Replay runs it back through the detector with no hardware attached.",
                color = DColors.TextDim, fontSize = 10.sp,
            )
            OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text("OPEN FILE…", fontSize = 11.sp) }
        }
        items(recordings, key = { it.absolutePath }) { f ->
            RecordingRow(
                f,
                onReplay = { ScanController.startReplay(f); onReplayStarted() },
                onShare = { share(ctx, f, "application/octet-stream", "DRISHTI recording") },
                onDelete = { f.delete(); refresh++ },
            )
        }
        item { Spacer(Modifier.height(24.dp)) }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            containerColor = DColors.Panel,
            title = { Text("CLEAR DETECTION LOG?", color = DColors.Amber, fontWeight = FontWeight.Bold) },
            text = { Text("This deletes detections.csv. Session recordings are not affected.", color = DColors.Text) },
            confirmButton = { TextButton(onClick = { ScanController.log.clear(); confirmClear = false }) { Text("DELETE") } },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("CANCEL") } },
        )
    }
}

@Composable
private fun SessionRow(dir: File, onShare: () -> Unit, onDelete: () -> Unit, busy: Boolean) {
    var confirm by remember { mutableStateOf(false) }
    val bytes = remember(dir) { dir.listFiles()?.sumOf { it.length() } ?: 0L }
    val files = remember(dir) { dir.listFiles()?.size ?: 0 }
    val when0 = remember(dir) {
        runCatching {
            SimpleDateFormat("dd MMM HH:mm:ss", Locale.US)
                .format(SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).parse(dir.name)!!)
        }.getOrDefault(dir.name)
    }
    Column(
        Modifier.fillMaxWidth().background(DColors.Panel).border(1.dp, DColors.Line).padding(9.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(when0, color = DColors.Phosphor, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                Text(
                    "%.1f MB · %d files · %s".format(Locale.US, bytes / 1e6, files, dir.name),
                    color = DColors.TextDim, fontSize = 10.sp,
                )
            }
            if (busy) {
                Text("ZIPPING…", color = DColors.Amber, fontSize = 10.sp)
            } else {
                TextButton(onClick = onShare) { Text("SHARE", fontSize = 10.sp) }
                TextButton(onClick = { confirm = true }) { Text("DEL", fontSize = 10.sp) }
            }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            containerColor = DColors.Panel,
            title = { Text("DELETE SESSION?", color = DColors.Amber, fontWeight = FontWeight.Bold) },
            text = { Text("${dir.name} will be permanently deleted.", color = DColors.Text) },
            confirmButton = { TextButton(onClick = { confirm = false; onDelete() }) { Text("DELETE") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("CANCEL") } },
        )
    }
}

@Composable
private fun LogRow(e: LogEntry) {
    val t = remember(e.timeMs) { SimpleDateFormat("dd MMM HH:mm:ss", Locale.US).format(Date(e.timeMs)) }
    val c = if (e.score >= 70) DColors.Crimson else if (e.score >= 45) DColors.Ember else DColors.Amber
    Column(Modifier.fillMaxWidth().background(DColors.Panel).border(1.dp, DColors.Line).padding(8.dp)) {
        Text("$t   ${e.cls}   SCORE ${e.score}", color = c, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        Text(
            "%.2f MHz · %.1f MHz · %.0f dBm (+%.0f) · %s".format(
                Locale.US, e.centerMHz, e.bandwidthMHz, e.peakDb, e.excessDb, e.band,
            ),
            color = DColors.Text, fontSize = 11.sp,
        )
        Text(
            if (e.lat != null && e.lon != null) {
                "GPS %.5f, %.5f (±%.0f m)".format(Locale.US, e.lat, e.lon, e.accuracyM ?: 0f)
            } else {
                "no GPS fix"
            },
            color = DColors.TextDim, fontSize = 9.sp,
        )
    }
}

@Composable
private fun RecordingRow(f: File, onReplay: () -> Unit, onShare: () -> Unit, onDelete: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().background(DColors.Panel).border(1.dp, DColors.Line).padding(7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(f.name, color = DColors.Text, fontSize = 10.sp)
            Text("%.0f MB".format(Locale.US, f.length() / 1e6), color = DColors.TextDim, fontSize = 9.sp)
        }
        TextButton(onClick = onReplay) { Text("REPLAY", fontSize = 10.sp) }
        TextButton(onClick = onShare) { Text("SHARE", fontSize = 10.sp) }
        TextButton(onClick = { confirm = true }) { Text("DEL", fontSize = 10.sp) }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            containerColor = DColors.Panel,
            title = { Text("DELETE RECORDING?", color = DColors.Amber, fontWeight = FontWeight.Bold) },
            text = { Text("${f.name} will be permanently deleted.", color = DColors.Text) },
            confirmButton = { TextButton(onClick = { confirm = false; onDelete() }) { Text("DELETE") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("CANCEL") } },
        )
    }
}

private fun share(ctx: Context, f: File, mime: String, subject: String) {
    runCatching {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
        val i = Intent(Intent.ACTION_SEND)
            .setType(mime)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, subject)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ctx.startActivity(Intent.createChooser(i, subject))
    }
}
