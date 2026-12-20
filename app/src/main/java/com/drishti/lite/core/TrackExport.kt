package com.drishti.lite.core

import com.drishti.lite.core.rid.Geo
import com.drishti.lite.core.rid.RidContact
import java.util.Locale

/**
 * Aircraft tracks, recorded as they are decoded and written out as KML or GPX
 * for review on a map afterwards.
 *
 * Only decoded positions are recorded. A sweep contact has a frequency and a
 * bearing-free signal level, not a location, so inventing a point for one
 * would put a mark on a map that nothing measured. What goes in here comes
 * from Remote ID or DJI DroneID, which carry real coordinates.
 *
 * The operator's own position is recorded separately where the aircraft
 * broadcasts it, because on a map the launch point is often the thing worth
 * looking at.
 */
class TrackExport(
    private val maxPointsPerTrack: Int = 2_000,
    private val maxTracks: Int = 50,
    /** Points closer together than this add nothing but file size. */
    private val minStepM: Double = 2.0,
) {

    data class Point(val atMs: Long, val lat: Double, val lon: Double, val altM: Double?)

    data class Track(
        val uasId: String,
        val label: String,
        val points: MutableList<Point> = ArrayList(),
        var operator: Point? = null,
    )

    private val tracks = LinkedHashMap<String, Track>()

    /** Record whatever positions this frame's contacts carry. */
    fun observe(contacts: List<RidContact>, nowMs: Long) {
        for (c in contacts) {
            val lat = c.lat
            val lon = c.lon
            val id = c.uasId?.takeIf { it.isNotBlank() } ?: c.key
            if (lat != null && lon != null) {
                val t = tracks.getOrPut(id) { Track(id, labelFor(c)) }
                val last = t.points.lastOrNull()
                val far = last == null || Geo.distanceM(last.lat, last.lon, lat, lon) >= minStepM
                if (far) {
                    t.points += Point(nowMs, lat, lon, c.geodeticAltM)
                    while (t.points.size > maxPointsPerTrack) t.points.removeAt(0)
                }
            }
            val oLat = c.operatorLat
            val oLon = c.operatorLon
            if (oLat != null && oLon != null) {
                tracks.getOrPut(id) { Track(id, labelFor(c)) }.operator = Point(nowMs, oLat, oLon, null)
            }
        }
        while (tracks.size > maxTracks) {
            tracks.remove(tracks.keys.first())
        }
    }

    /**
     * The last [n] points of every track, copied, for the map. Called from
     * the same thread as [observe], so the copies are consistent.
     */
    fun recent(n: Int = 40): Map<String, List<Point>> =
        tracks.mapValues { (_, t) -> t.points.takeLast(n).toList() }.filterValues { it.size >= 2 }

    private fun labelFor(c: RidContact): String =
        listOfNotNull(
            c.model?.takeIf { it.isNotBlank() },
            c.maker?.takeIf { it.isNotBlank() },
            c.uasId?.takeIf { it.isNotBlank() },
        ).firstOrNull() ?: "unidentified aircraft"

    fun isEmpty(): Boolean = tracks.values.all { it.points.isEmpty() && it.operator == null }

    fun trackCount(): Int = tracks.values.count { it.points.isNotEmpty() }

    fun pointCount(): Int = tracks.values.sumOf { it.points.size }

    /** Google Earth / Maps. Lines for flight paths, pins for operators. */
    fun toKml(title: String = "DRISHTI LITE aircraft tracks"): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        append("<kml xmlns=\"http://www.opengis.net/kml/2.2\">\n<Document>\n")
        append("  <name>").append(esc(title)).append("</name>\n")
        append("  <Style id=\"flight\"><LineStyle><color>ff00a5ff</color><width>3</width></LineStyle>")
        append("<PolyStyle><fill>0</fill></PolyStyle></Style>\n")
        for (t in tracks.values) {
            if (t.points.isNotEmpty()) {
                append("  <Placemark>\n    <name>").append(esc(t.label)).append("</name>\n")
                append("    <description>").append(esc(describe(t))).append("</description>\n")
                append("    <styleUrl>#flight</styleUrl>\n")
                // absolute altitude only where the aircraft reported one
                val anyAlt = t.points.any { it.altM != null }
                append("    <LineString><tessellate>1</tessellate>")
                append("<altitudeMode>").append(if (anyAlt) "absolute" else "clampToGround").append("</altitudeMode>")
                append("<coordinates>\n")
                for (p in t.points) {
                    append("      ")
                    append(fmt(p.lon)).append(',').append(fmt(p.lat))
                    append(',').append(fmt(p.altM ?: 0.0)).append('\n')
                }
                append("    </coordinates></LineString>\n  </Placemark>\n")
            }
            t.operator?.let { op ->
                append("  <Placemark>\n    <name>").append(esc(t.label)).append(" - operator</name>\n")
                append("    <Point><coordinates>")
                append(fmt(op.lon)).append(',').append(fmt(op.lat)).append(",0")
                append("</coordinates></Point>\n  </Placemark>\n")
            }
        }
        append("</Document>\n</kml>\n")
    }

    /** GPX 1.1, for anything that reads GPS traces. */
    fun toGpx(title: String = "DRISHTI LITE aircraft tracks"): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        append("<gpx version=\"1.1\" creator=\"DRISHTI LITE\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
        append("  <metadata><name>").append(esc(title)).append("</name></metadata>\n")
        for (t in tracks.values) {
            t.operator?.let { op ->
                append("  <wpt lat=\"").append(fmt(op.lat)).append("\" lon=\"").append(fmt(op.lon)).append("\">\n")
                append("    <name>").append(esc(t.label)).append(" - operator</name>\n  </wpt>\n")
            }
            if (t.points.isEmpty()) continue
            append("  <trk>\n    <name>").append(esc(t.label)).append("</name>\n    <trkseg>\n")
            for (p in t.points) {
                append("      <trkpt lat=\"").append(fmt(p.lat)).append("\" lon=\"").append(fmt(p.lon)).append("\">")
                p.altM?.let { append("<ele>").append(fmt(it)).append("</ele>") }
                append("<time>").append(iso(p.atMs)).append("</time>")
                append("</trkpt>\n")
            }
            append("    </trkseg>\n  </trk>\n")
        }
        append("</gpx>\n")
    }

    private fun describe(t: Track): String {
        val first = t.points.firstOrNull() ?: return t.uasId
        val last = t.points.last()
        val secs = (last.atMs - first.atMs) / 1000
        return "${t.uasId} - ${t.points.size} points over ${secs}s"
    }

    private fun fmt(v: Double) = String.format(Locale.US, "%.6f", v)

    /** XML text must survive a name containing & or <. */
    private fun esc(s: String) = s
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun iso(ms: Long): String {
        val f = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        f.timeZone = java.util.TimeZone.getTimeZone("UTC")
        return f.format(java.util.Date(ms))
    }
}
