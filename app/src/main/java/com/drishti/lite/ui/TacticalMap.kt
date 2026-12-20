package com.drishti.lite.ui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import com.drishti.lite.core.MapGeometry
import com.drishti.lite.core.MapPoint
import com.drishti.lite.core.df.Triangulation
import com.drishti.lite.core.rid.RidContact
import kotlin.math.max
import kotlin.math.min

/*
 * The tactical map: north-up, centred on the phone, drawn on a Canvas.
 *
 * No street tiles. Tiles need the internet at least once and a third-party
 * library, and this screen must work in a field with no signal. What is
 * drawn is only what was received: a decoded aircraft is a marker at its
 * decoded position, its pilot where the broadcast says, and its recent path.
 *
 * An aircraft heard by the sweep but not broadcasting a position is NOT given
 * a position. One omni antenna measures neither direction nor, without a
 * calibration, distance, so it is shown as a shaded "within radio range"
 * field over the whole map rather than as a dot that would be invented.
 */

private fun paint(r: Int, g: Int, b: Int, size: Float, bold: Boolean = false) = Paint().apply {
    color = android.graphics.Color.rgb(r, g, b)
    textSize = size
    isAntiAlias = true
    typeface = if (bold) Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) else Typeface.MONOSPACE
}

private val ringPaint = paint(110, 131, 138, 24f)
private val northPaint = paint(184, 199, 204, 28f, bold = true)
private val dronePaint = paint(224, 138, 147, 27f, bold = true)
private val pilotPaint = paint(217, 169, 90, 25f, bold = true)
private val notePaint = paint(184, 199, 204, 25f)
private val haloPaint = paint(232, 154, 104, 25f, bold = true)
private val bearingPaint = paint(150, 205, 230, 25f, bold = true)

private val RingLine = Color(0xFF2A4148)
private val DroneRed = Color(0xFFC4545F)
private val PilotAmber = Color(0xFFC9972F)
private val BearingIce = Color(0xFF8CCDE6)

/** Text drawn with its left edge at x, or flipped to end at x when it would leave the frame. */
private fun DrawScope.label(text: String, x: Float, y: Float, p: Paint, gap: Float = 18f) {
    val w = p.measureText(text)
    val left = if (x + gap + w > size.width - 6f) x - gap - w else x + gap
    drawIntoCanvas { it.nativeCanvas.drawText(text, max(6f, left), y, p) }
}

private fun DrawScope.text(text: String, x: Float, y: Float, p: Paint) {
    drawIntoCanvas { it.nativeCanvas.drawText(text, x, y, p) }
}

/**
 * @param me the phone's fix; null until GPS has one.
 * @param located aircraft with a decoded position.
 * @param trails recent decoded positions, keyed by serial (or tracker key).
 * @param unlocated one line per aircraft heard but not placed, e.g. "FPV VIDEO 5806 MHz".
 * @param haloColour colour for the unlocated field, from the alarm level.
 */
@Composable
fun TacticalMap(
    me: MapPoint?,
    meAccuracyM: Int?,
    located: List<RidContact>,
    trails: Map<String, List<MapPoint>>,
    unlocated: List<String>,
    haloColour: Color,
    modifier: Modifier = Modifier,
    /** Direction-finding bearings, drawn as rays from where each was taken. */
    bearings: List<Triangulation.Mark> = emptyList(),
    /** Where the bearings cross, with its error radius. */
    dfFix: Triangulation.Fix? = null,
) {
    Canvas(modifier) {
        val cx = size.width / 2f
        val cy = size.height / 2f
        val radius = min(cx, cy) - 26f
        val centre = Offset(cx, cy)

        val origin: MapPoint? = me ?: located.firstOrNull()?.let { c ->
            val lat = c.lat
            val lon = c.lon
            if (lat != null && lon != null) MapPoint(lat, lon) else null
        }

        // Scale: the smallest that holds every aircraft, pilot and trail point.
        var farthest = 0.0
        if (origin != null) {
            for (c in located) {
                val lat = c.lat ?: continue
                val lon = c.lon ?: continue
                farthest = max(farthest, MapGeometry.polar(origin, MapPoint(lat, lon)).first)
                val oLat = c.operatorLat
                val oLon = c.operatorLon
                if (oLat != null && oLon != null) {
                    farthest = max(farthest, MapGeometry.polar(origin, MapPoint(oLat, oLon)).first)
                }
            }
            for (pts in trails.values) for (p in pts) {
                farthest = max(farthest, MapGeometry.polar(origin, p).first)
            }
            for (m in bearings) farthest = max(farthest, MapGeometry.polar(origin, MapPoint(m.lat, m.lon)).first)
            dfFix?.let { f -> farthest = max(farthest, MapGeometry.polar(origin, MapPoint(f.lat, f.lon)).first + min(f.errorM, 1000.0)) }
            // A bearing alone has no range: give it room to be seen.
            if (bearings.isNotEmpty() && dfFix == null) farthest = max(farthest, 300.0)
        }
        val outer = MapGeometry.outerFor(farthest)

        fun at(p: MapPoint): Offset {
            val o = origin ?: return centre
            val (d, b) = MapGeometry.polar(o, p)
            val (dx, dy) = MapGeometry.toScreen(d, b, outer, radius)
            return Offset(cx + dx, cy + dy)
        }

        // Unlocated aircraft: a shaded field, never a point.
        if (unlocated.isNotEmpty()) {
            drawCircle(haloColour.copy(alpha = 0.10f), radius, centre)
            drawCircle(
                haloColour.copy(alpha = 0.65f), radius, centre,
                style = Stroke(2f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 10f))),
            )
        }

        // Crosshair and range rings.
        drawLine(DColors.Grid, Offset(cx, cy - radius), Offset(cx, cy + radius), 1f)
        drawLine(DColors.Grid, Offset(cx - radius, cy), Offset(cx + radius, cy), 1f)
        for (f in floatArrayOf(0.25f, 0.5f, 1f)) {
            drawCircle(
                RingLine, radius * f, centre,
                style = Stroke(1.5f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 10f))),
            )
            text(MapGeometry.ringLabel(outer * f), cx + radius * f * 0.71f + 6f, cy - radius * f * 0.71f, ringPaint)
        }
        text("N", cx - 8f, 26f, northPaint)

        // Recent paths of decoded aircraft.
        for (pts in trails.values) {
            if (pts.size < 2 || origin == null) continue
            val path = Path()
            pts.forEachIndexed { i, p ->
                val o = at(p)
                if (i == 0) path.moveTo(o.x, o.y) else path.lineTo(o.x, o.y)
            }
            drawPath(
                path, DroneRed.copy(alpha = 0.75f),
                style = Stroke(2.5f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(3f, 9f))),
            )
        }

        // Decoded aircraft and their pilots.
        if (origin != null) {
            for (c in located) {
                val lat = c.lat ?: continue
                val lon = c.lon ?: continue
                val d = at(MapPoint(lat, lon))
                val oLat = c.operatorLat
                val oLon = c.operatorLon
                if (oLat != null && oLon != null) {
                    val p = at(MapPoint(oLat, oLon))
                    drawLine(
                        PilotAmber.copy(alpha = 0.7f), d, p, 2f,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 10f)),
                    )
                    drawCircle(PilotAmber.copy(alpha = 0.25f), 18f, p)
                    drawCircle(PilotAmber, 10f, p)
                    drawCircle(DColors.Bg, 10f, p, style = Stroke(3f))
                    val od = c.operatorDistanceM
                    label("PILOT" + (od?.let { " " + MapGeometry.ringLabel(roundDist(it)) } ?: ""), p.x, p.y + 9f, pilotPaint)
                }
                // A four-rotor mark.
                drawCircle(DroneRed.copy(alpha = 0.2f), 30f, d)
                drawLine(DroneRed, Offset(d.x - 12f, d.y - 12f), Offset(d.x + 12f, d.y + 12f), 4f)
                drawLine(DroneRed, Offset(d.x + 12f, d.y - 12f), Offset(d.x - 12f, d.y + 12f), 4f)
                for (sx in floatArrayOf(-1f, 1f)) for (sy in floatArrayOf(-1f, 1f)) {
                    drawCircle(DroneRed, 7f, Offset(d.x + sx * 15f, d.y + sy * 15f), style = Stroke(3.5f))
                }
                val name = (c.model ?: c.maker ?: "DRONE").uppercase(java.util.Locale.US)
                val dist = c.distanceM?.let { " " + MapGeometry.ringLabel(roundDist(it)) } ?: ""
                label(name.take(18) + dist, d.x, d.y - 26f, dronePaint, gap = 26f)
            }
        }

        // Direction-finding bearings and their crossing.
        if (origin != null) {
            for (m in bearings) {
                val from = at(MapPoint(m.lat, m.lon))
                val len = radius * 2.2f
                val rad = Math.toRadians(m.bearingDeg)
                val to = Offset(from.x + (kotlin.math.sin(rad) * len).toFloat(), from.y - (kotlin.math.cos(rad) * len).toFloat())
                drawLine(BearingIce.copy(alpha = 0.85f), from, to, 3f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(16f, 8f)))
                drawCircle(BearingIce, 6f, from)
            }
            dfFix?.let { f ->
                val p = at(MapPoint(f.lat, f.lon))
                val rPx = (f.errorM / outer * radius).toFloat().coerceIn(16f, radius)
                drawCircle(BearingIce.copy(alpha = 0.12f), rPx, p)
                drawCircle(BearingIce.copy(alpha = 0.7f), rPx, p, style = Stroke(2f))
                drawLine(BearingIce, Offset(p.x - 14f, p.y), Offset(p.x + 14f, p.y), 3f)
                drawLine(BearingIce, Offset(p.x, p.y - 14f), Offset(p.x, p.y + 14f), 3f)
                label("DF ±" + MapGeometry.ringLabel(roundDist(f.errorM)), p.x, p.y - 18f, bearingPaint, gap = 18f)
            }
        }

        // The phone.
        if (me != null) {
            val acc = meAccuracyM
            if (acc != null) {
                val r = (acc / outer * radius).toFloat()
                if (r > 14f) drawCircle(DColors.Phosphor.copy(alpha = 0.08f), min(r, radius), centre)
            }
            drawCircle(DColors.Phosphor.copy(alpha = 0.18f), 24f, centre)
            drawCircle(DColors.Phosphor, 11f, centre)
            drawCircle(DColors.Bg, 11f, centre, style = Stroke(3f))
        }

        // Notes in the corners: what is not drawn, and why.
        var y = 60f
        if (unlocated.isNotEmpty()) {
            text("WITHIN RADIO RANGE,", 16f, y, haloPaint); y += 30f
            text("POSITION NOT BROADCAST:", 16f, y, haloPaint); y += 30f
            for (u in unlocated.take(3)) { text(u, 16f, y, notePaint); y += 28f }
        }
        when {
            me == null && located.isEmpty() ->
                text("WAITING FOR GPS FIX", 16f, size.height - 18f, notePaint)
            me == null ->
                text("NO GPS FIX: CENTRED ON THE AIRCRAFT", 16f, size.height - 18f, notePaint)
            located.isEmpty() && unlocated.isEmpty() ->
                text("NO AIRCRAFT DETECTED", 16f, size.height - 18f, notePaint)
        }
    }
}

/** Distances shown on the map, to a sensible step. */
private fun roundDist(m: Double): Double = when {
    m < 1_000 -> (m / 10).toInt() * 10.0
    else -> (m / 100).toInt() * 100.0
}
