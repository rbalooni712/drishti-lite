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
 * The decoded FPV picture.
 *
 * Monochrome, because colour rides a 3.58 MHz subcarrier that needs its own
 * demodulator locked to the burst. A picture without colour is still a
 * picture, and this one is built from the aircraft's own transmission.
 */
@Composable
fun VideoPane() {
    val v by ScanController.videoWatch.state.collectAsStateWithLifecycle()
    if (!v.active) return

    TacticalFrame(
        label = "FPV VIDEO · %.1f MHz".format(Locale.US, v.channelMHz),
        right = if (v.locked) "LOCKED · %.1f us".format(Locale.US, v.lineUs) else "SEARCHING",
        accent = if (v.locked) DColors.Phosphor else DColors.Ember,
    ) {
        Column(Modifier.fillMaxWidth()) {
            val px = v.pixels
            if (px != null && v.width > 0) {
                val bmp = remember(v.frames) { toBitmap(px, v.width, v.height) }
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

/** 8-bit luminance to an opaque greyscale bitmap. */
private fun toBitmap(px: ByteArray, w: Int, h: Int): ImageBitmap {
    val out = IntArray(w * h)
    for (i in out.indices) {
        val l = px[i].toInt() and 0xFF
        out[i] = (0xFF shl 24) or (l shl 16) or (l shl 8) or l
    }
    return android.graphics.Bitmap
        .createBitmap(out, w, h, android.graphics.Bitmap.Config.ARGB_8888)
        .asImageBitmap()
}
