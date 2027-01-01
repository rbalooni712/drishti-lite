package com.drishti.lite.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.drishti.lite.core.ScanController
import java.util.Locale

/**
 * The decoded monochrome FPV picture, inline under the waterfall.
 *
 * Monochrome is not a lesser fallback here, it is the one that coexists with
 * detection: luminance decodes at 8 Msps (16 MB/s), which leaves room on the
 * USB port for the other radio to keep sweeping. Colour needs 20 Msps - the
 * whole port - so it gets its own window and its own warning.
 */
@Composable
fun VideoPane() {
    val v by ScanController.videoWatch.state.collectAsStateWithLifecycle()
    // Colour has its own window, opened from the detection popup, and it owns
    // the stop control while it is up. Showing this frame behind it duplicates
    // the readout and offers a second STOP for the same radio.
    if (!v.active || v.colourMode) return

    TacticalFrame(
        label = "FPV VIDEO · %.1f MHz".format(Locale.US, v.channelMHz),
        right = if (v.locked) "LOCKED · %.1f us".format(Locale.US, v.lineUs) else "SEARCHING",
        accent = if (v.locked) DColors.Phosphor else DColors.Ember,
    ) {
        Column(Modifier.fillMaxWidth()) {
            val pic = v.picture
            if (pic != null && v.width > 0) {
                // Arrives finished from the poll thread; this only wraps it.
                val bmp = remember(v.pictureSeq) { pic.asImageBitmap() }
                Canvas(Modifier.fillMaxWidth().height(220.dp)) {
                    drawPicture(bmp)
                }
            }
            v.note?.let {
                Text(it, color = DColors.TextDim, fontSize = 10.sp, modifier = Modifier.padding(8.dp))
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("${v.frames} frames", color = DColors.TextDim, fontSize = 9.sp)
                TextButton(onClick = { ScanController.stopVideo() }) {
                    Text("STOP VIDEO", fontSize = 10.sp, color = DColors.Ice)
                }
            }
        }
    }
}

private fun DrawScope.drawPicture(bmp: ImageBitmap) {
    drawImage(
        image = bmp,
        dstSize = androidx.compose.ui.unit.IntSize(size.width.toInt(), size.height.toInt()),
    )
}
