package com.drishti.lite.core.gnss

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Watches this phone's own GNSS receiver for signs of interference.
 *
 * Why a drone detector cares: GPS jamming very often accompanies a drone
 * incursion, and is a hostile act in its own right. The phone's satellite
 * readings are free to look at and will show a jammer long before anything else
 * in this app notices.
 *
 * Pure Kotlin, no Android types, so the whole thing is testable on a desktop.
 * The Android side only has to feed it one epoch at a time.
 *
 * Three limits are built in deliberately, because a GNSS warning that cries
 * wolf is worse than none:
 *
 *  - It reports a CHANGE, never a level. A phone indoors, in a vehicle, or in a
 *    city street has poor reception all the time; that is not interference. A
 *    condition already present when the watch starts never fires.
 *  - It names no source, no direction and no distance. It cannot. A nearby
 *    switching supply or a bad USB cable looks much the same as a jammer, and
 *    the HackRF's own USB 3 traffic is a classic offender.
 *  - Spoofing is reported as a suspicion, not a finding. The public Android API
 *    exposes no navigation-message data, so the only hints available are
 *    statistical.
 */

/** How much to trust a hit. */
enum class GnssConfidence { LOW, MEDIUM, HIGH }

/** What kind of disturbance the readings look like. */
enum class GnssEvent {
    /** Signal strength collapsed across the whole sky: the shape of jamming. */
    SIGNAL_COLLAPSE,

    /** The receiver lost most of the satellites it was using. */
    FIX_LOSS,

    /** Position accuracy ballooned while satellites remained visible. */
    ACCURACY_COLLAPSE,

    /**
     * Many satellites reporting near-identical, implausibly strong signals.
     * Real sky never looks this tidy; a spoofer transmitting one synthetic
     * constellation does.
     */
    UNIFORM_STRENGTH,

    /** The position jumped further than the elapsed time can explain. */
    POSITION_JUMP,
}

/** One satellite in one epoch. */
data class SatObs(
    /** Carrier-to-noise density in dB-Hz. Roughly 35-50 in clear sky. */
    val cn0DbHz: Float,
    val usedInFix: Boolean,
)

/** One reading of the receiver's state. */
data class GnssEpoch(
    val atMs: Long,
    val sats: List<SatObs>,
    /** Horizontal accuracy of the current fix in metres, null when there is none. */
    val accuracyM: Float?,
    val lat: Double?,
    val lon: Double?,
    /** Ground speed in m/s when known, used to judge whether a jump is possible. */
    val speedMps: Float?,
)

/** A single disturbance worth telling the operator about. */
data class GnssHit(
    val event: GnssEvent,
    val confidence: GnssConfidence,
    val atMs: Long,
    val detail: String,
)

/** The watch's view after one epoch. */
data class GnssState(
    val hits: List<GnssHit> = emptyList(),
    val satellitesVisible: Int = 0,
    val satellitesUsed: Int = 0,
    val meanCn0: Float = 0f,
    val accuracyM: Float? = null,
    /** False until enough quiet epochs have passed to know what normal is. */
    val baselineReady: Boolean = false,
)

/**
 * Feed [accept] one epoch at a time, as fast as the receiver reports.
 *
 * The baseline is a slow average of quiet conditions, so a jammer that switches
 * on produces a hit, while gradually walking indoors does not.
 */
class GnssWatch(private val cfg: Config = Config()) {

    data class Config(
        /** Epochs of quiet needed before anything can fire. */
        val warmupEpochs: Int = 12,
        /**
         * How many consecutive epochs a disturbance must be present before it
         * is reported.
         *
         * Without this the watch fired about twelve seconds after launch on a
         * phone indoors: the baseline was seeded from one epoch taken with a
         * clear view, the satellite count then fell as it always does inside a
         * building, and that read as fix loss. A jammer does not flicker for
         * one epoch and stop, so requiring persistence costs nothing real and
         * removes the whole class of false alarm.
         */
        val persistEpochs: Int = 5,
        /**
         * The baseline must have been built on at least this many satellites
         * before fix loss means anything. A phone that only ever saw four
         * cannot lose sixty per cent of them meaningfully.
         */
        val minBaselineSats: Float = 6f,
        /** A drop this far below the learned mean C/N0 is a collapse. */
        val cn0DropDb: Float = 8f,
        /** Losing this fraction of the satellites in the fix is a loss. */
        val fixLossFraction: Float = 0.6f,
        /** Accuracy worsening by this factor, with satellites still visible. */
        val accuracyFactor: Float = 4f,
        /** Spread below this, with a high mean, is implausibly uniform. */
        val uniformSpreadDb: Float = 1.2f,
        /** And that only counts above this mean strength. */
        val uniformMeanDb: Float = 44f,
        /** Satellites needed before uniformity means anything. */
        val uniformMinSats: Int = 8,
        /** Speed allowed for when judging a position jump, m/s. */
        val jumpAllowanceMps: Float = 60f,
        /** Do not fire the same event again inside this many ms. */
        val repeatMs: Long = 20_000,
        /** Weight of each epoch in the baseline. Small means slow and steady. */
        val baselineAlpha: Float = 0.05f,
    )

    private var epochs = 0
    private var baseCn0 = 0f
    private var baseUsed = 0f
    private var baseAccuracy = 0f
    private var lastLat: Double? = null
    private var lastLon: Double? = null
    private var lastAtMs = 0L
    private val lastFired = HashMap<GnssEvent, Long>()

    /** Consecutive epochs each event has been present for. */
    private val runLength = HashMap<GnssEvent, Int>()

    /** Events seen this epoch, before the persistence test. */
    private val present = HashSet<GnssEvent>()

    fun accept(e: GnssEpoch): GnssState {
        present.clear()
        val used = e.sats.count { it.usedInFix }
        val strengths = e.sats.filter { it.cn0DbHz > 0f }.map { it.cn0DbHz }
        val mean = if (strengths.isEmpty()) 0f else strengths.sum() / strengths.size
        val spread = if (strengths.size < 2) 0f else {
            val m = mean
            sqrt(strengths.sumOf { ((it - m) * (it - m)).toDouble() }.toFloat() / strengths.size)
        }

        val hits = ArrayList<GnssHit>(2)
        val ready = epochs >= cfg.warmupEpochs
        // Whether a disturbance is PRESENT, which is not the same as whether one
        // was reported: repeat suppression stops the warnings, and if the
        // baseline kept learning during those quiet gaps it would absorb a
        // sustained jam as the new normal inside about twenty seconds and then
        // fall silent - hiding exactly the attack worth catching.
        var disturbed = false

        if (ready) {
            // Jamming raises the noise floor, so C/N0 falls across every
            // satellite at once, whatever part of the sky it is in.
            if (mean > 0f && baseCn0 - mean >= cfg.cn0DropDb) {
                disturbed = true
                if (sustained(GnssEvent.SIGNAL_COLLAPSE)) add(hits, e.atMs, GnssEvent.SIGNAL_COLLAPSE,
                    if (baseCn0 - mean >= cfg.cn0DropDb * 2) GnssConfidence.HIGH else GnssConfidence.MEDIUM,
                    "mean C/N0 fell %.1f dB-Hz below normal (%.1f from %.1f)".format(baseCn0 - mean, mean, baseCn0))
            }
            if (baseUsed >= cfg.minBaselineSats && used <= baseUsed * (1f - cfg.fixLossFraction)) {
                disturbed = true
                if (sustained(GnssEvent.FIX_LOSS)) add(hits, e.atMs, GnssEvent.FIX_LOSS,
                    if (used == 0) GnssConfidence.HIGH else GnssConfidence.MEDIUM,
                    "satellites in fix fell from %.0f to %d".format(baseUsed, used))
            }
            val acc = e.accuracyM
            if (acc != null && baseAccuracy > 0f && acc >= baseAccuracy * cfg.accuracyFactor && e.sats.size >= 4) {
                disturbed = true
                if (sustained(GnssEvent.ACCURACY_COLLAPSE)) add(hits, e.atMs, GnssEvent.ACCURACY_COLLAPSE, GnssConfidence.LOW,
                    "accuracy worsened from %.0f m to %.0f m with %d satellites still visible"
                        .format(baseAccuracy, acc, e.sats.size))
            }
            // A real constellation spans the sky, so its signals differ by many
            // dB. One transmitter faking the lot produces a suspiciously flat,
            // strong set.
            if (strengths.size >= cfg.uniformMinSats && mean >= cfg.uniformMeanDb && spread <= cfg.uniformSpreadDb) {
                disturbed = true
                if (sustained(GnssEvent.UNIFORM_STRENGTH)) add(hits, e.atMs, GnssEvent.UNIFORM_STRENGTH, GnssConfidence.LOW,
                    "%d satellites within %.1f dB-Hz of each other at %.1f dB-Hz"
                        .format(strengths.size, spread, mean))
            }
            val jump = positionJump(e)
            if (jump != null) {
                disturbed = true
                // No persistence test here. A jump is a discrete event, not a
                // condition that lasts: a spoofer may drag the fix once and
                // then hold it steady, and requiring five consecutive jumps
                // would mean never reporting that at all. The speed check
                // inside positionJump() is what keeps this honest.
                add(hits, e.atMs, GnssEvent.POSITION_JUMP, GnssConfidence.MEDIUM,
                    "position moved %.0f m in %.1f s, faster than %.0f m/s allows"
                        .format(jump.first, jump.second / 1000.0, cfg.jumpAllowanceMps))
            }
        }

        // Anything not seen this epoch starts counting again from zero.
        runLength.keys.retainAll(present)

        // The baseline only learns from epochs that looked normal, or there
        // would be nothing left to compare a long jamming event against.
        if (!disturbed) {
            if (epochs == 0) {
                baseCn0 = mean
                baseUsed = used.toFloat()
                baseAccuracy = e.accuracyM ?: 0f
            } else {
                val a = cfg.baselineAlpha
                if (mean > 0f) baseCn0 += (mean - baseCn0) * a
                baseUsed += (used - baseUsed) * a
                e.accuracyM?.let { baseAccuracy = if (baseAccuracy <= 0f) it else baseAccuracy + (it - baseAccuracy) * a }
            }
            epochs++
        }

        if (e.lat != null && e.lon != null) {
            lastLat = e.lat
            lastLon = e.lon
            lastAtMs = e.atMs
        }

        return GnssState(
            hits = hits,
            satellitesVisible = e.sats.size,
            satellitesUsed = used,
            meanCn0 = mean,
            accuracyM = e.accuracyM,
            baselineReady = ready,
        )
    }

    private fun positionJump(e: GnssEpoch): Pair<Double, Long>? {
        val pLat = lastLat ?: return null
        val pLon = lastLon ?: return null
        val lat = e.lat ?: return null
        val lon = e.lon ?: return null
        val dt = e.atMs - lastAtMs
        if (dt <= 0 || dt > 10_000) return null
        val d = haversine(pLat, pLon, lat, lon)
        val allowed = (cfg.jumpAllowanceMps + (e.speedMps ?: 0f)) * (dt / 1000.0) +
            (e.accuracyM ?: 0f) * 3.0 + 50.0
        return if (d > allowed) d to dt else null
    }

    private fun haversine(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_008.8
        val p = Math.PI / 180.0
        val a = Math.sin((lat2 - lat1) * p / 2).let { it * it } +
            Math.cos(lat1 * p) * Math.cos(lat2 * p) * Math.sin((lon2 - lon1) * p / 2).let { it * it }
        return 2 * r * Math.asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    /**
     * Has this event been present long enough to be worth saying out loud?
     * Called once per epoch per event; the run length resets as soon as an
     * epoch goes by without it.
     */
    private fun sustained(ev: GnssEvent): Boolean {
        present += ev
        val n = (runLength[ev] ?: 0) + 1
        runLength[ev] = n
        return n >= cfg.persistEpochs
    }

    private fun add(
        into: MutableList<GnssHit>, atMs: Long, ev: GnssEvent,
        conf: GnssConfidence, detail: String,
    ) {
        val last = lastFired[ev] ?: 0L
        if (atMs - last < cfg.repeatMs) return
        lastFired[ev] = atMs
        into += GnssHit(ev, conf, atMs, detail)
    }

    /** What to show a person, without claiming more than the data supports. */
    companion object {
        fun headline(hit: GnssHit): String = when (hit.event) {
            GnssEvent.SIGNAL_COLLAPSE -> "POSSIBLE GPS JAMMING"
            GnssEvent.FIX_LOSS -> "GPS FIX LOST"
            GnssEvent.ACCURACY_COLLAPSE -> "GPS ACCURACY DEGRADED"
            GnssEvent.UNIFORM_STRENGTH -> "POSSIBLE GPS SPOOFING"
            GnssEvent.POSITION_JUMP -> "GPS POSITION JUMPED"
        }

        /** The caveat that must travel with every one of these warnings. */
        const val CAVEAT: String =
            "This describes a change in this phone's own GPS reception. It names no " +
                "source, direction or distance. A switching power supply, a poor USB " +
                "cable, or the HackRF's own USB traffic can look the same."
    }
}
