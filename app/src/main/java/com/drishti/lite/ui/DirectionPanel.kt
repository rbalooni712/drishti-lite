package com.drishti.lite.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drishti.lite.core.DfState
import com.drishti.lite.core.ScanController
import com.drishti.lite.core.df.DirectionFinder
import java.util.Locale
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Direction finding: hold the phone (antenna up) flat against the chest and
 * turn slowly through a full circle. The polar plot fills in as you turn; the
 * red wedge is the bearing, the white needle is where you face now.
 */
@Composable
fun DirectionPanel(df: DfState) {
    TacticalFrame(
        label = "DIRECTION FINDING · ${df.targetName.take(22)}",
        right = "%.1f MHz".format(Locale.US, df.freqMHz),
        accent = DColors.Ice,
    ) {
        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("FACING", color = DColors.TextDim, fontSize = 10.sp, letterSpacing = 1.sp)
                    Text(
                        df.headingDeg?.let { DirectionFinder.label(it) } ?: "—",
                        color = if (df.compassOk) DColors.Text else DColors.Amber, fontWeight = FontWeight.Bold, fontSize = 20.sp,
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text("SIGNAL", color = DColors.TextDim, fontSize = 10.sp, letterSpacing = 1.sp)
                    Text(df.powerDb?.let { "%.1f dB".format(Locale.US, it) } ?: "—", color = DColors.Phosphor, fontWeight = FontWeight.Bold, fontSize = 20.sp)
                }
                Column(Modifier.weight(1.3f)) {
                    Text("BEARING", color = DColors.TextDim, fontSize = 10.sp, letterSpacing = 1.sp)
                    val e = df.estimate
                    Text(
                        e?.let { "%s ±%.0f°".format(Locale.US, DirectionFinder.label(it.bearingDeg), it.halfWidthDeg) } ?: "turn…",
                        color = if (e?.quality == DirectionFinder.Quality.GOOD) DColors.Crimson else DColors.Amber,
                        fontWeight = FontWeight.Bold, fontSize = 18.sp,
                    )
                }
            }
            PolarPlot(df, Modifier.fillMaxWidth().height(230.dp))
            LinearProgressIndicator(
                progress = { df.coverage.toFloat().coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
                color = DColors.Ice,
                trackColor = DColors.Line,
            )
            df.estimate?.let { e ->
                Text(
                    "Front/back %.1f dB · %s".format(Locale.US, e.contrastDb, if (e.quality == DirectionFinder.Quality.GOOD) "clear direction" else "weak direction, repeat the turn"),
                    color = DColors.TextDim, fontSize = 11.sp,
                )
            }
            Text(df.note, color = DColors.Text, fontSize = 12.sp)
            if (df.marks.isNotEmpty()) {
                Text(
                    df.marks.mapIndexed { i, m -> "#${i + 1} ${DirectionFinder.label(m.bearingDeg)} ±%.0f°".format(Locale.US, m.halfWidthDeg) }.joinToString("   "),
                    color = DColors.Ice, fontSize = 11.sp,
                )
            }
            df.fix?.let { f ->
                Text(
                    "Estimated position %.5f, %.5f (±%.0f m)".format(Locale.US, f.lat, f.lon, f.errorM),
                    color = DColors.Ice, fontWeight = FontWeight.Bold, fontSize = 12.sp,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = { ScanController.markBearing() },
                    enabled = df.estimate != null,
                    colors = ButtonDefaults.buttonColors(containerColor = DColors.Ice),
                ) { Text("MARK", fontWeight = FontWeight.Bold, fontSize = 12.sp) }
                OutlinedButton(onClick = { ScanController.restartTurn() }) { Text("NEW TURN", fontSize = 11.sp) }
                if (df.marks.isNotEmpty()) TextButton(onClick = { ScanController.clearBearings() }) { Text("CLEAR", fontSize = 11.sp) }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { ScanController.stopDirectionFinding() }) { Text("CLOSE", fontSize = 11.sp) }
            }
            Text(
                "Omni antenna: expect ±20–40°. Keep the HackRF in the same place against you for the whole turn, " +
                    "away from the phone's compass. Away from buildings, reflections are fewer.",
                color = DColors.TextDim, fontSize = 10.sp,
            )
        }
    }
}

@Composable
private fun PolarPlot(df: DfState, modifier: Modifier) {
    Canvas(modifier) {
        val cx = size.width / 2f
        val cy = size.height / 2f
        val r = min(cx, cy) - 10f
        val c = Offset(cx, cy)
        // Rings and the four cardinal ticks; north up.
        for (f in floatArrayOf(0.33f, 0.66f, 1f)) {
            drawCircle(DColors.Grid, r * f, c, style = Stroke(1.5f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 8f))))
        }
        for (k in 0 until 4) {
            val a = Math.toRadians(k * 90.0)
            drawLine(DColors.Grid, c, Offset(cx + (sin(a) * r).toFloat(), cy - (cos(a) * r).toFloat()), 1f)
        }
        drawLine(DColors.Text, Offset(cx, cy - r - 2f), Offset(cx, cy - r + 14f), 3f)
        // Measured pattern: radius scaled from the weakest to the strongest bin.
        val vals = df.profile.filter { !it.isNaN() }
        if (vals.size >= 2) {
            val lo = vals.minOrNull() ?: 0.0
            val hi = vals.maxOrNull() ?: 1.0
            val span = (hi - lo).coerceAtLeast(3.0)
            val n = df.profile.size
            val path = Path()
            var started = false
            for (i in 0..n) {
                val v = df.profile[i % n]
                if (v.isNaN()) { started = false; continue }
                val rr = r * (0.25f + 0.75f * ((v - lo) / span).toFloat())
                val a = Math.toRadians((i % n + 0.5) * 360.0 / n)
                val p = Offset(cx + (sin(a) * rr).toFloat(), cy - (cos(a) * rr).toFloat())
                if (!started) { path.moveTo(p.x, p.y); started = true } else path.lineTo(p.x, p.y)
                drawCircle(DColors.Phosphor, 3f, p)
            }
            drawPath(path, DColors.Phosphor, style = Stroke(2.5f))
        }
        // Bearing wedge.
        df.estimate?.let { e ->
            val col = if (e.quality == DirectionFinder.Quality.GOOD) DColors.Crimson else DColors.Amber
            val w = Path()
            w.moveTo(cx, cy)
            val steps = 16
            for (k in 0..steps) {
                val deg = e.bearingDeg - e.halfWidthDeg + 2 * e.halfWidthDeg * k / steps
                val a = Math.toRadians(deg)
                w.lineTo(cx + (sin(a) * r).toFloat(), cy - (cos(a) * r).toFloat())
            }
            w.close()
            drawPath(w, col.copy(alpha = 0.18f))
            val a = Math.toRadians(e.bearingDeg)
            drawLine(col, c, Offset(cx + (sin(a) * r).toFloat(), cy - (cos(a) * r).toFloat()), 4f)
        }
        // Where the operator faces now.
        df.headingDeg?.let { h ->
            val a = Math.toRadians(h)
            drawLine(DColors.Text, c, Offset(cx + (sin(a) * r * 0.9f).toFloat(), cy - (cos(a) * r * 0.9f).toFloat()), 3f)
            drawCircle(DColors.Text, 6f, c)
        }
    }
}
