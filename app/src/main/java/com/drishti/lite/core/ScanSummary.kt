package com.drishti.lite.core

import com.drishti.lite.core.rid.OpenDroneId
import com.drishti.lite.core.rid.RidContact
import com.drishti.lite.core.rid.RidProtocol
import com.drishti.lite.core.rid.RidResult
import com.drishti.lite.core.sig.Evidence
import com.drishti.lite.core.sig.SigKind
import com.drishti.lite.core.sig.SigMatch
import java.util.Locale

/**
 * What a scan found, once it is over.
 *
 * Three counts rather than one, and that is deliberate. An identified aircraft
 * and an unidentified signal may well be the same drone - but they may not, and
 * adding them into a single "drones detected" figure would be a guess dressed
 * as a measurement. Where a channel overlaps a sweep track the two are linked
 * and counted once; where they cannot be linked, both are reported and said to
 * be unlinked. A commander reading "3 aircraft" deserves to know whether that
 * is three aircraft or one aircraft counted three ways.
 */
data class ContactSummary(
    /** FPV-VIDEO, RC-CONTROL, DJI DroneID, Remote ID, hardware signature. */
    val kind: String,
    val identity: String?,
    val model: String?,
    val category: String?,
    val networkName: String?,
    val centreMHz: Double?,
    val bandwidthMHz: Double?,
    val peakDb: Float?,
    val excessDb: Float?,
    val closestM: Double?,
    val lat: Double?,
    val lon: Double?,
    val operatorLat: Double?,
    val operatorLon: Double?,
    val firstMs: Long,
    val lastMs: Long,
    /** True when an identity and a sweep measurement were tied together. */
    val linked: Boolean = false,
) {
    val heldMs: Long get() = lastMs - firstMs

    fun csvRow(): String = listOf(
        kind, identity ?: "", model ?: "", category ?: "", networkName ?: "",
        centreMHz?.let { "%.3f".format(Locale.US, it) } ?: "",
        bandwidthMHz?.let { "%.2f".format(Locale.US, it) } ?: "",
        peakDb?.let { "%.1f".format(Locale.US, it) } ?: "",
        excessDb?.let { "%.1f".format(Locale.US, it) } ?: "",
        closestM?.let { "%.0f".format(Locale.US, it) } ?: "",
        lat?.let { "%.6f".format(Locale.US, it) } ?: "",
        lon?.let { "%.6f".format(Locale.US, it) } ?: "",
        operatorLat?.let { "%.6f".format(Locale.US, it) } ?: "",
        operatorLon?.let { "%.6f".format(Locale.US, it) } ?: "",
        firstMs.toString(), lastMs.toString(), (heldMs / 1000).toString(),
        if (linked) "yes" else "no",
    ).joinToString(",") { if (it.contains(',')) "\"$it\"" else it }

    companion object {
        const val CSV_HEADER =
            "kind,identity,model,category,network_name,centre_mhz,bandwidth_mhz," +
                "peak_dbm,excess_db,closest_m,drone_lat,drone_lon,operator_lat,operator_lon," +
                "first_ms,last_ms,held_s,linked_to_sweep"
    }
}

/** The whole scan, summarised. */
data class ScanSummary(
    val startMs: Long,
    val endMs: Long,
    val bands: String,
    /** Aircraft that broadcast an identity we decoded. */
    val identifiedAircraft: Int,
    /** Drone-like signals in the spectrum with no identity attached. */
    val unidentifiedSignals: Int,
    /** Control links, from the hop estimator or a transmitter's own access point. */
    val rcLinks: Int,
    /** Drone hardware heard on the air that broadcast no identity. */
    val hardwareOnly: Int,
    val contacts: List<ContactSummary>,
) {
    val durationMs: Long get() = endMs - startMs

    /** The plain-text block shown when a scan stops. */
    fun toText(): String = buildString {
        val mins = durationMs / 60000
        val secs = (durationMs / 1000) % 60
        appendLine("SCAN SUMMARY · ${mins}m ${secs}s · band $bands")
        appendLine()
        appendLine("  identified aircraft   $identifiedAircraft")
        appendLine("  unidentified signals  $unidentifiedSignals")
        appendLine("  control links         $rcLinks")
        appendLine("  hardware only         $hardwareOnly")
        if (contacts.isEmpty()) {
            appendLine()
            appendLine("  Nothing crossed the detection threshold.")
            return@buildString
        }
        appendLine()
        for ((i, c) in contacts.withIndex()) {
            append("  ").append(i + 1).append(". ").append(c.kind)
            c.model?.let { append(" · ").append(it) }
            c.category?.let { append(" (").append(it).append(")") }
            appendLine()
            c.identity?.let { appendLine("     identity  $it") }
            c.networkName?.let { appendLine("     Wi-Fi     $it") }
            if (c.centreMHz != null) {
                append("     radio     %.3f MHz".format(Locale.US, c.centreMHz))
                c.bandwidthMHz?.let { append(" · %.2f MHz wide".format(Locale.US, it)) }
                c.excessDb?.let { append(" · +%.0f dB".format(Locale.US, it)) }
                appendLine()
            }
            if (c.lat != null && c.lon != null) {
                appendLine("     position  %.6f, %.6f".format(Locale.US, c.lat, c.lon))
            }
            if (c.operatorLat != null && c.operatorLon != null) {
                appendLine("     operator  %.6f, %.6f".format(Locale.US, c.operatorLat, c.operatorLon))
            }
            c.closestM?.let { appendLine("     closest   %.0f m".format(Locale.US, it)) }
            appendLine("     held      ${c.heldMs / 1000}s" + if (c.linked) " · linked to sweep" else "")
        }
        if (identifiedAircraft > 0 && unidentifiedSignals > 0 && contacts.none { it.linked }) {
            appendLine()
            appendLine("  Note: no identity could be tied to a sweep measurement, so an")
            appendLine("  identified aircraft and an unidentified signal above may be the")
            appendLine("  same drone counted twice.")
        }
    }

    fun toCsv(): String = buildString {
        appendLine(ContactSummary.CSV_HEADER)
        for (c in contacts) appendLine(c.csvRow())
    }
}

/**
 * Accumulates a summary while a scan runs.
 *
 * Fed from the slow path, a few times a second. Keyed so that one emitter seen
 * for twenty minutes is one row rather than twenty-four thousand.
 */
class ScanSummaryBuilder(private val startMs: Long) {

    private class Acc(
        val kind: String,
        var identity: String? = null,
        var model: String? = null,
        var category: String? = null,
        var networkName: String? = null,
        var centreMHz: Double? = null,
        var bandwidthMHz: Double? = null,
        var peakDb: Float? = null,
        var excessDb: Float? = null,
        var closestM: Double? = null,
        var lat: Double? = null,
        var lon: Double? = null,
        var opLat: Double? = null,
        var opLon: Double? = null,
        var firstMs: Long = 0,
        var lastMs: Long = 0,
        var linked: Boolean = false,
        var isAircraftIdentity: Boolean = false,
        var isRcLink: Boolean = false,
        var isHardwareOnly: Boolean = false,
        var isRfSignal: Boolean = false,
    )

    private val accs = LinkedHashMap<String, Acc>()

    /** One slow-path tick. */
    fun observe(tracks: List<Track>, rid: RidResult, matches: List<SigMatch>, nowMs: Long) {
        for (t in tracks) {
            if (!t.confirmed) continue
            val key = "rf:" + t.cls.short + ":" + t.centerMHz.toInt()
            val a = accs.getOrPut(key) {
                Acc(kind = t.cls.short, firstMs = nowMs).also {
                    it.isRcLink = t.cls == SignalClass.RC_CONTROL
                    it.isRfSignal = !it.isRcLink
                }
            }
            a.lastMs = nowMs
            a.centreMHz = t.centerMHz
            if (a.bandwidthMHz == null || t.bandwidthMHz > a.bandwidthMHz!!) a.bandwidthMHz = t.bandwidthMHz
            if (a.peakDb == null || t.peakDb > a.peakDb!!) a.peakDb = t.peakDb
            if (a.excessDb == null || t.excessDb > a.excessDb!!) a.excessDb = t.excessDb
        }

        for (c in rid.contacts) {
            val a = accs.getOrPut("id:" + c.key) {
                Acc(
                    kind = if (c.protocols.contains(RidProtocol.DJI)) "DJI DroneID" else "Remote ID",
                    firstMs = c.firstSeenMs,
                ).also { it.isAircraftIdentity = true }
            }
            a.lastMs = nowMs
            c.uasId?.let { a.identity = it }
            c.model?.let { a.model = it }
            OpenDroneId.uaTypeName(c.uaType)?.let { a.category = it }
            c.networkName?.let { a.networkName = it }
            c.lat?.let { a.lat = it }
            c.lon?.let { a.lon = it }
            c.operatorLat?.let { a.opLat = it }
            c.operatorLon?.let { a.opLon = it }
            c.distanceM?.let { d -> if (a.closestM == null || d < a.closestM!!) a.closestM = d }
        }

        for (m in matches) {
            // A name guess is not a contact and never enters a summary.
            if (m.evidence == Evidence.NAME) continue
            val a = accs.getOrPut("hw:" + m.address) {
                Acc(kind = m.signature.name + " hardware", firstMs = nowMs).also {
                    it.isRcLink = m.signature.kind == SigKind.RC_LINK
                    it.isHardwareOnly = !it.isRcLink
                }
            }
            a.lastMs = nowMs
            a.networkName = m.label ?: a.networkName
            m.frequencyMHz?.let { f ->
                a.centreMHz = f.toDouble()
                val track = Correlate.trackFor(f, m.channelWidthMHz, tracks)
                if (track != null) {
                    a.linked = true
                    a.bandwidthMHz = track.bandwidthMHz
                    a.excessDb = track.excessDb
                    a.peakDb = track.peakDb
                } else if (a.bandwidthMHz == null) {
                    a.bandwidthMHz = (m.channelWidthMHz ?: Correlate.DEFAULT_WIFI_WIDTH_MHZ).toDouble()
                }
            }
        }
    }

    /** Links an identified aircraft to a sweep track where its channel is known. */
    fun link(contact: RidContact, channelMHz: Int?, widthMHz: Int?, tracks: List<Track>) {
        val a = accs["id:" + contact.key] ?: return
        val t = Correlate.trackFor(channelMHz, widthMHz, tracks) ?: return
        a.linked = true
        a.centreMHz = t.centerMHz
        a.bandwidthMHz = t.bandwidthMHz
        a.excessDb = t.excessDb
        a.peakDb = t.peakDb
    }

    fun build(endMs: Long, bands: String): ScanSummary {
        val rows = accs.values.map { a ->
            ContactSummary(
                kind = a.kind, identity = a.identity, model = a.model, category = a.category,
                networkName = a.networkName, centreMHz = a.centreMHz, bandwidthMHz = a.bandwidthMHz,
                peakDb = a.peakDb, excessDb = a.excessDb, closestM = a.closestM,
                lat = a.lat, lon = a.lon, operatorLat = a.opLat, operatorLon = a.opLon,
                firstMs = a.firstMs, lastMs = a.lastMs, linked = a.linked,
            )
        }.sortedWith(compareByDescending<ContactSummary> { it.identity != null }.thenByDescending { it.heldMs })

        return ScanSummary(
            startMs = startMs,
            endMs = endMs,
            bands = bands,
            identifiedAircraft = accs.values.count { it.isAircraftIdentity },
            // A signal already tied to an identity is not counted again.
            unidentifiedSignals = accs.values.count { it.isRfSignal && !it.linked },
            rcLinks = accs.values.count { it.isRcLink },
            hardwareOnly = accs.values.count { it.isHardwareOnly },
            contacts = rows,
        )
    }
}
