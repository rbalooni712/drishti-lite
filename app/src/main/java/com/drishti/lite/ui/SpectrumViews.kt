package com.drishti.lite.ui

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.drishti.lite.core.Band
import com.drishti.lite.core.ScanController
import com.drishti.lite.core.SpectrumFrame
import kotlin.math.roundToInt

private val labelPaint = Paint().apply {
    color = android.graphics.Color.rgb(110, 131, 138)   // DColors.TextDim
    textSize = 24f
    isAntiAlias = true
    typeface = Typeface.MONOSPACE
}

private fun DrawScope.freqAxis(minHz: Double, maxHz: Double, tickMHz: Int, labels: Boolean) {
    val minM = minHz / 1e6
    val maxM = maxHz / 1e6
    var m = (kotlin.math.ceil(minM / tickMHz) * tickMHz)
    while (m <= maxM) {
        val x = ((m - minM) / (maxM - minM) * size.width).toFloat()
        drawLine(DColors.Grid, Offset(x, 0f), Offset(x, size.height), 1f)
        if (labels) drawIntoCanvas { it.nativeCanvas.drawText(m.roundToInt().toString(), x + 4f, size.height - 6f, labelPaint) }
        m += tickMHz
    }
}

/** Live spectrum: peak-hold (orange), average (blue), noise floor and threshold (grey). */
@Composable
fun SpectrumView(frame: SpectrumFrame?, band: Band, modifier: Modifier = Modifier) {
    Canvas(modifier.background(DColors.Bg)) {
        val f = frame ?: return@Canvas
        if (f.band != band) return@Canvas
        val lo = f.refDb - 10f
        val hi = f.refDb + 55f
        fun y(db: Float) = size.height * (1f - ((db - lo) / (hi - lo)).coerceIn(0f, 1f))

        // dB grid every 10 dB
        var g = (kotlin.math.ceil(lo / 10f) * 10f)
        while (g < hi) {
            val yy = y(g)
            drawLine(DColors.Grid, Offset(0f, yy), Offset(size.width, yy), 1f)
            drawIntoCanvas { it.nativeCanvas.drawText("${g.roundToInt()}", 4f, yy - 4f, labelPaint) }
            g += 10f
        }
        freqAxis(f.minHz, f.maxHz, band.tickMHz, labels = true)

        fun line(values: FloatArray, offset: Float = 0f): Path {
            val p = Path()
            val n = values.size
            if (n < 2) return p
            for (i in 0 until n) {
                val x = i * size.width / (n - 1)
                val yy = y(values[i] + offset)
                if (i == 0) p.moveTo(x, yy) else p.lineTo(x, yy)
            }
            return p
        }
        drawPath(line(f.floor), DColors.TraceFloor, style = Stroke(1.5f))
        drawPath(
            line(f.floor, f.thresholdDb), DColors.TraceThresh,
            style = Stroke(1.5f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))),
        )
        drawPath(line(f.avg), DColors.TraceAvg, style = Stroke(2f))
        drawPath(line(f.peak), DColors.TracePeak, style = Stroke(1.6f))
    }
}

/**
 * Scrolling waterfall (newest line on top).
 *
 * The bitmap is a circular buffer of rows: each new line overwrites ONE row
 * (4 KB) instead of rewriting the whole 1.2 MB image, and the view draws the
 * buffer as two slices to produce the scroll. That keeps the 20 Hz update off
 * the critical path on the main thread.
 */
class WaterfallState(val width: Int = 1024, val height: Int = 300) {
    val bitmap: Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val row = IntArray(width)

    /** Bitmap row holding the newest line. */
    var head = 0
        private set

    /** Bumped on every new line; read inside the draw scope to trigger a redraw. */
    var version by mutableIntStateOf(0)
        private set

    init {
        bitmap.eraseColor(BG)
    }

    fun push(f: SpectrumFrame) {
        val n = f.peak.size
        if (n == 0) return
        val lo = f.refDb - 3f
        for (x in 0 until width) {
            val v = f.peak[(x.toLong() * n / width).toInt().coerceIn(0, n - 1)]
            val t = ((v - lo) / RANGE_DB).coerceIn(0f, 1f)
            row[x] = PALETTE[(t * 255f).toInt()]
        }
        head = (head - 1 + height) % height
        bitmap.setPixels(row, 0, width, 0, head, width, 1)
        version++
    }

    fun clear() {
        bitmap.eraseColor(BG)
        head = 0
        version++
    }

    companion object {
        private val BG = 0xFF050A0C.toInt()

        /** dB above the noise floor that maps to the top of the colour scale. */
        private const val RANGE_DB = 45f

        // instrument phosphor ramp: black -> deep teal -> green -> amber -> ember
        private val STOPS = listOf(
            0.00f to 0x050A0C,
            0.28f to 0x0E3A3A,
            0.52f to 0x2E8B63,
            0.74f to 0xC9972F,
            1.00f to 0xE0574A,
        )
        val PALETTE = IntArray(256) { i ->
            val t = i / 255f
            val k = STOPS.indexOfLast { it.first <= t }.coerceIn(0, STOPS.size - 2)
            val (t0, c0) = STOPS[k]
            val (t1, c1) = STOPS[k + 1]
            val u = ((t - t0) / (t1 - t0)).coerceIn(0f, 1f)
            fun ch(c: Int, s: Int) = (c shr s) and 0xFF
            fun mix(s: Int) = (ch(c0, s) + (ch(c1, s) - ch(c0, s)) * u).roundToInt()
            (0xFF shl 24) or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
        }
    }
}

@Composable
fun WaterfallView(band: Band, modifier: Modifier = Modifier) {
    // One waterfall per band, so AUTO mode does not wipe the history of the
    // band it just left. Switching back shows what was there before.
    val states = remember { mutableStateMapOf<Band, WaterfallState>() }
    val state = states.getOrPut(band) { WaterfallState() }

    LaunchedEffect(band) {
        ScanController.frames.collect { f ->
            // Only feed a frame into the waterfall of the band it came from.
            if (f != null && f.band == band) state.push(f)
        }
    }
    val image = remember(state) { state.bitmap.asImageBitmap() }

    Canvas(modifier.background(DColors.Bg)) {
        // Reading `version` here registers a snapshot read, so the Canvas
        // redraws whenever a new line arrives.
        if (state.version < 0) return@Canvas

        val cw = size.width.roundToInt()
        val chh = size.height.roundToInt()
        if (cw <= 0 || chh <= 0) return@Canvas

        val h = state.height
        val head = state.head
        val topRows = h - head
        val splitY = (chh.toLong() * topRows / h).toInt()

        if (topRows > 0 && splitY > 0) {
            drawImage(
                image,
                srcOffset = IntOffset(0, head),
                srcSize = IntSize(state.width, topRows),
                dstOffset = IntOffset.Zero,
                dstSize = IntSize(cw, splitY),
            )
        }
        if (head > 0 && chh - splitY > 0) {
            drawImage(
                image,
                srcOffset = IntOffset.Zero,
                srcSize = IntSize(state.width, head),
                dstOffset = IntOffset(0, splitY),
                dstSize = IntSize(cw, chh - splitY),
            )
        }

        val f = ScanController.frames.value
        if (f != null && f.band == band) freqAxis(f.minHz, f.maxHz, band.tickMHz, labels = false)
    }
}
