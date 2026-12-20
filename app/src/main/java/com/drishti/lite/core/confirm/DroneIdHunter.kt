package com.drishti.lite.core.confirm

/**
 * DJI OcuSync DroneID hunting: where to look next and what a look proved.
 *
 * Mirrors the Raspberry Pi DRISHTI beacon hunt (band_monitor._beacon_hunt_cycle
 * and detection_rules):
 *  - the beacon is a ~0.64 ms burst every ~600 ms on one of a few published
 *    centres, far too sparse for a sweep to see, so the radio parks on one
 *    centre at a time and matched-filters it;
 *  - after a hit, stay on that centre ([STICKY_MS]): the drone dwells on it
 *    for 12-20 beacons before hopping, and rotating away throws that away;
 *  - a frame that passes CRC-24A and CRC-16 confirms at once - the aircraft
 *    has identified itself; a burst seen but not decodable (encrypted on some
 *    models, or too weak) needs [CONFIRM_HITS] Zadoff-Chu pair matches inside
 *    [CONFIRM_WINDOW_MS].
 */
class DroneIdHunter {

    /** One burst found by the native analyser. */
    data class Record(
        val decoded: Boolean,
        val pair: Boolean,
        val peakRatio: Double,
        val pilotMatch: Double,
        val cfoHz: Double,
        val serial: String,
        val productType: Int,
        val lat: Double,
        val lon: Double,
        val heightM: Int,
        val altitudeM: Int,
        val pilotLat: Double,
        val pilotLon: Double,
        val homeLat: Double,
        val homeLon: Double,
        val sequence: Int,
        val evmDb: Double,
    ) {
        val hasPosition get() = decoded && (lat != 0.0 || lon != 0.0) && lat in -90.0..90.0 && lon in -180.0..180.0
        val hasPilot get() = decoded && (pilotLat != 0.0 || pilotLon != 0.0) && pilotLat in -90.0..90.0 && pilotLon in -180.0..180.0
        val hasHome get() = decoded && (homeLat != 0.0 || homeLon != 0.0) && homeLat in -90.0..90.0 && homeLon in -180.0..180.0
        /** "DJI Mini 2", or the raw product number when there is no public mapping. */
        val modelLabel: String
            get() = modelName(productType)?.let { "DJI $it" } ?: if (productType >= 0) "DJI drone (product $productType)" else "DJI drone"
    }

    sealed interface Outcome {
        /** A frame decoded: identity and telemetry are real. */
        data class Decoded(val record: Record, val centreMHz: Double) : Outcome
        /** Enough undecodable beacon sightings to call it a DJI drone. */
        data class Beacon(val centreMHz: Double, val hits: Int) : Outcome
    }

    private var index24 = 0
    private var index58 = 0
    private var stickyCentre: Double? = null
    private var stickyUntil = 0L
    private val pairHits = ArrayDeque<Long>()

    /** The centre to look at next on this band. */
    fun nextCentre(band58: Boolean, now: Long): Double {
        val centres = if (band58) CENTRES_58 else CENTRES_24
        stickyCentre?.let { if (now < stickyUntil && it in centres) return it }
        return if (band58) centres[index58++ % centres.size] else centres[index24++ % centres.size]
    }

    /** True while a recent hit is pinning the hunt to one centre on this band. */
    fun isSticky(band58: Boolean, now: Long): Boolean {
        val c = stickyCentre ?: return false
        return now < stickyUntil && c in (if (band58) CENTRES_58 else CENTRES_24)
    }

    /**
     * Should the next dwell on this band be a DroneID look? Sticky: every
     * other dwell. Otherwise one in [ROTATE_EVERY], leaving the rest to the
     * RC (2.4 GHz) or video (5.8 GHz) looks.
     */
    fun wantsLook(band58: Boolean, dwellSeq: Long, now: Long): Boolean =
        if (isSticky(band58, now)) dwellSeq % 2L == 0L else dwellSeq % ROTATE_EVERY == 0L

    /** What one look at [centreMHz] found. */
    fun onLook(centreMHz: Double, records: List<Record>, now: Long): List<Outcome> {
        while (pairHits.isNotEmpty() && now - pairHits.first() > CONFIRM_WINDOW_MS) pairHits.removeFirst()
        if (records.isEmpty()) return emptyList()
        stickyCentre = centreMHz
        stickyUntil = now + STICKY_MS
        val out = ArrayList<Outcome>()
        val seen = HashSet<String>()
        for (r in records) {
            if (r.decoded && r.serial.isNotBlank()) {
                if (seen.add(r.serial)) out += Outcome.Decoded(r, centreMHz)
            }
        }
        if (out.isEmpty()) {
            // Only a structural match (both Zadoff-Chu symbols at their fixed
            // spacing) counts toward the beacon rule; a lone ZC peak does not.
            if (records.any { it.pair }) pairHits.addLast(now)
            if (pairHits.size >= CONFIRM_HITS) out += Outcome.Beacon(centreMHz, pairHits.size)
        }
        return out
    }

    companion object {
        /** Published DroneID centres (Pi channel_plans.py). */
        val CENTRES_24 = listOf(2399.5, 2414.5, 2429.5, 2444.5, 2459.5)
        val CENTRES_58 = listOf(5741.5, 5756.5, 5771.5, 5786.5, 5801.5, 5816.5, 5831.5)
        const val SAMPLE_RATE_HZ = 15_360_000
        /** 515 ms of air - the engine's capture limit is 8 M samples. */
        const val CAPTURE_SAMPLES = 7_900_000
        const val STICKY_MS = 45_000L
        const val CONFIRM_HITS = 2
        const val CONFIRM_WINDOW_MS = 240_000L
        const val ROTATE_EVERY = 3L
        const val MAX_BURSTS = 4

        /** Parse one tab-separated record from the native analyser; null if malformed. */
        fun parse(line: String): Record? {
            val f = line.split('\t')
            if (f.size < 21) return null
            return try {
                Record(
                    decoded = f[0] == "1", pair = f[1] == "1",
                    peakRatio = f[2].toDouble(), pilotMatch = f[3].toDouble(), cfoHz = f[4].toDouble(),
                    serial = f[5].trim(), productType = f[6].toInt(),
                    lat = f[7].toDouble(), lon = f[8].toDouble(),
                    heightM = f[9].toInt(), altitudeM = f[10].toInt(),
                    pilotLat = f[15].toDouble(), pilotLon = f[16].toDouble(),
                    homeLat = f[17].toDouble(), homeLon = f[18].toDouble(),
                    sequence = f[19].toInt(), evmDb = f[20].toDouble(),
                )
            } catch (_: NumberFormatException) {
                null
            }
        }

        /** Same published codes as DjiDroneId (Wi-Fi path) plus the Pi's catalogue. */
        private val MODELS = mapOf(
            1 to "Inspire 1", 2 to "Phantom 3 series", 3 to "Phantom 3 Pro", 4 to "Phantom 3 Standard",
            5 to "Matrice 100", 8 to "NAZA", 9 to "A2", 10 to "A3", 11 to "Phantom 4", 12 to "Agras MG-1",
            14 to "Matrice 600", 15 to "Phantom 3 4K", 16 to "Mavic Pro", 17 to "Inspire 2", 18 to "Phantom 4 Pro",
            58 to "Mavic Air 2", 63 to "Mini 2", 69 to "Mavic 2 Enterprise Advanced",
            21 to "Spark", 24 to "Mavic Air", 25 to "Matrice 200", 26 to "Phantom 4 series",
            27 to "Phantom 4 Advanced", 28 to "Matrice 210", 35 to "Phantom 4 RTK", 36 to "Phantom 4 Pro V2.0",
            41 to "Mavic 2", 44 to "Matrice 200 V2", 51 to "Mavic 2 Enterprise", 53 to "Mavic Mini",
            59 to "P4 Multispectral", 60 to "Matrice 300 RTK", 61 to "DJI FPV", 64 to "Agras T10",
            65 to "Agras T30", 66 to "Air 2S", 68 to "Mavic 3", 70 to "Mini SE",
        )

        /** Published name for a product code, or null (normal for newer airframes). */
        fun modelName(productType: Int): String? = MODELS[productType]
    }
}
