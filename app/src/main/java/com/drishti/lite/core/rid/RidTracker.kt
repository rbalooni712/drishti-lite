package com.drishti.lite.core.rid

/** Which radio an advertisement arrived on. */
enum class RidTransport { BLE, WIFI, SDR }

/**
 * Which broadcast standard the identity came from.
 *
 * Worth keeping, because the two mean different things. A standards plate is
 * what a compliant aircraft is required to send. DJI's own DroneID predates the
 * standard and is sent by aircraft that may have no plate at all - so a DJI
 * contact proves rather less about the operator's intent to comply, and the
 * position it gives is a take-off point rather than a live operator fix.
 */
enum class RidProtocol(val label: String) {
    ASTM("Remote ID"),
    DJI("DJI DroneID"),
}

/** Where the observer is, for distance and bearing. */
data class GeoFix(val lat: Double, val lon: Double, val accuracyM: Float = 0f)

/** Thresholds for the Remote ID watch. */
data class RidSettings(
    /** Warn when an aircraft comes inside this many metres. 0 disables it. */
    val perimeterM: Int = 500,
    /** Drop an aircraft that has not been heard for this long. */
    val timeoutMs: Long = 30_000,
    /** Window for counting newly appeared aircraft. */
    val swarmWindowMs: Long = 60_000,
    /** How many new aircraft inside the window count as a swarm. */
    val swarmCount: Int = 3,
)

/** One aircraft, as Remote ID describes it. Null means the aircraft did not say. */
data class RidContact(
    val key: String,
    val uasId: String?,
    val idType: Int?,
    val uaType: Int?,
    val manufacturer: String?,
    val lat: Double?,
    val lon: Double?,
    val geodeticAltM: Double?,
    val heightAboveTakeoffM: Double?,
    val headingDeg: Double?,
    val speedMps: Double?,
    val vspeedMps: Double?,
    val horizontalAccuracyM: Double?,
    val operatorLat: Double?,
    val operatorLon: Double?,
    val operatorAltM: Double?,
    val operatorLocationType: Int?,
    val selfId: String?,
    /** The operator's CAA registration number, when broadcast. */
    val operatorRegistration: String?,
    /** The Wi-Fi network name the broadcast arrived on, when it had one. */
    val networkName: String?,
    /** Maker name when the broadcast names itself, e.g. from DJI DroneID. */
    val maker: String?,
    /** Maker's own product code, and its model name where that code is published. */
    val productCode: Int?,
    val model: String?,
    val motorsOn: Boolean?,
    val emergency: Boolean,
    val authPresent: Boolean,
    val transports: Set<RidTransport>,
    val protocols: Set<RidProtocol>,
    val rssi: Int?,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
    val messages: Int,
    /** Straight-line distance from the observer, when both positions are known. */
    val distanceM: Double?,
    val bearingDeg: Double?,
    /** The same for the operator on the ground. */
    val operatorDistanceM: Double?,
    val operatorBearingDeg: Double?,
) {
    /** True when the aircraft gave a position that can be plotted. */
    val hasPosition: Boolean get() = lat != null && lon != null

    /** A short label: the serial if there is one, else the transport source. */
    fun label(): String = uasId?.takeIf { it.isNotEmpty() } ?: "unidentified"
}

/**
 * Collects Remote ID advertisements into aircraft.
 *
 * Two things make this more than a map. A Location message carries no identity,
 * so messages have to be grouped by the radio address they arrived from and
 * joined to an identity only when a Basic ID turns up on the same address. And
 * one aircraft often broadcasts on Bluetooth and Wi-Fi at once, which would
 * otherwise appear as two aircraft, so once identities are known the sources
 * are merged under the serial.
 */
class RidTracker(private val settings: RidSettings = RidSettings()) {

    private class State(
        val sourceKey: String,
        val transport: RidTransport,
        val protocol: RidProtocol,
        val firstMs: Long,
    ) {
        var uasId: String? = null
        var idType: Int? = null
        var uaType: Int? = null
        var lat: Double? = null
        var lon: Double? = null
        var geoAlt: Double? = null
        var height: Double? = null
        var heading: Double? = null
        var speed: Double? = null
        var vspeed: Double? = null
        var hAcc: Double? = null
        var opLat: Double? = null
        var opLon: Double? = null
        var opAlt: Double? = null
        var opKind: Int? = null
        var selfId: String? = null
        var operatorReg: String? = null
        var networkName: String? = null
        var maker: String? = null
        var productCode: Int? = null
        var model: String? = null
        var motorsOn: Boolean? = null
        var emergency = false
        var auth = false
        var rssi: Int? = null
        var lastMs = firstMs
        var messages = 0

        /**
         * Content of the last message of each type, for duplicate suppression.
         *
         * Remote ID repeats the same message about once a second and a Wi-Fi
         * beacon repeats on every scan, so a raw count says nothing about real
         * traffic - it mostly counts how often we looked. Counting only
         * messages whose content changed makes the figure mean something: a
         * moving aircraft updates its Location constantly, a parked one does
         * not.
         */
        val lastOfType = HashMap<String, Int>()

        /** True when this message is new rather than the previous one again. */
        fun isNew(m: RidMessage): Boolean {
            val type = m::class.simpleName ?: return true
            val h = m.hashCode()
            val prev = lastOfType[type]
            lastOfType[type] = h
            return prev != h
        }
    }

    private val sources = LinkedHashMap<String, State>()
    private val everSeen = LinkedHashMap<String, Long>()
    private val insidePerimeter = HashSet<String>()
    private val announced = HashSet<String>()

    /**
     * Feeds one advertisement.
     *
     * [sourceKey] must identify the transmitting radio - a BLE MAC or a Wi-Fi
     * BSSID. Messages from one advertisement all belong to one aircraft, and
     * that is the only thing tying a Location message to an identity.
     */
    fun onAdvert(
        sourceKey: String,
        messages: List<RidMessage>,
        transport: RidTransport,
        rssi: Int?,
        nowMs: Long,
        protocol: RidProtocol = RidProtocol.ASTM,
        networkName: String? = null,
    ) {
        if (messages.isEmpty()) return
        val key = if (protocol == RidProtocol.ASTM) sourceKey else "$sourceKey#${protocol.name}"
        val st = sources.getOrPut(key) { State(key, transport, protocol, nowMs) }
        st.lastMs = nowMs
        if (rssi != null) st.rssi = rssi
        if (networkName != null) st.networkName = networkName
        for (m in messages) {
            if (st.isNew(m)) st.messages++
        }
        for (m in messages) when (m) {
            is RidMessage.BasicId -> {
                if (m.uasId.isNotEmpty()) {
                    st.uasId = m.uasId
                    st.idType = m.idType
                    st.uaType = m.uaType
                    everSeen.getOrPut(m.uasId) { nowMs }
                }
            }
            is RidMessage.Location -> {
                m.lat?.let { st.lat = it }
                m.lon?.let { st.lon = it }
                m.geodeticAltM?.let { st.geoAlt = it }
                m.heightAboveTakeoffM?.let { st.height = it }
                m.headingDeg?.let { st.heading = it }
                m.speedMps?.let { st.speed = it }
                m.vspeedMps?.let { st.vspeed = it }
                m.horizontalAccuracyM?.let { st.hAcc = it }
                if (m.status == OpenDroneId.STATUS_EMERGENCY) st.emergency = true
            }
            is RidMessage.System -> {
                m.operatorLat?.let { st.opLat = it }
                m.operatorLon?.let { st.opLon = it }
                m.operatorAltM?.let { st.opAlt = it }
                st.opKind = m.operatorLocationType
            }
            is RidMessage.SelfId -> {
                if (m.text.isNotEmpty()) st.selfId = m.text
                if (m.kind == OpenDroneId.SELF_ID_EMERGENCY) st.emergency = true
            }
            is RidMessage.OperatorId -> {
                if (m.operatorId.isNotEmpty()) st.operatorReg = m.operatorId
            }
            is RidMessage.Vendor -> {
                st.maker = m.maker
                m.productCode?.let { st.productCode = it }
                m.model?.let { st.model = it }
                m.motorsOn?.let { st.motorsOn = it }
            }
            is RidMessage.Auth -> st.auth = true
        }
    }

    /** Drops stale sources, merges the rest, and reports what changed. */
    fun update(nowMs: Long, observer: GeoFix?): RidResult {
        sources.entries.removeAll { nowMs - it.value.lastMs > settings.timeoutMs }

        // One aircraft broadcasting on both radios is one contact, keyed by its
        // serial. Anything with no identity yet can only be keyed by its radio.
        val grouped = LinkedHashMap<String, MutableList<State>>()
        for (st in sources.values) {
            val k = st.uasId?.takeIf { it.isNotEmpty() }?.let { "id:$it" } ?: "src:${st.sourceKey}"
            grouped.getOrPut(k) { ArrayList(2) } += st
        }

        val contacts = ArrayList<RidContact>(grouped.size)
        for ((key, group) in grouped) contacts += merge(key, group, observer)
        contacts.sortWith(compareBy({ it.distanceM ?: Double.MAX_VALUE }, { it.key }))

        val fresh = ArrayList<RidContact>()
        val breaches = ArrayList<RidContact>()
        for (c in contacts) {
            if (announced.add(c.key)) fresh += c
            val d = c.distanceM
            if (settings.perimeterM > 0 && d != null) {
                if (d <= settings.perimeterM) {
                    // Fire on the crossing, not on every frame inside the ring.
                    if (insidePerimeter.add(c.key)) breaches += c
                } else {
                    insidePerimeter.remove(c.key)
                }
            }
        }
        announced.retainAll(contacts.map { it.key }.toSet())
        insidePerimeter.retainAll(contacts.map { it.key }.toSet())

        val windowStart = nowMs - settings.swarmWindowMs
        everSeen.entries.removeAll { it.value < nowMs - settings.swarmWindowMs * 4 }
        val recent = everSeen.values.count { it >= windowStart }

        return RidResult(
            contacts = contacts,
            newlyIdentified = fresh,
            perimeterBreaches = breaches,
            emergencies = contacts.filter { it.emergency },
            recentlyAppeared = recent,
            swarm = recent >= settings.swarmCount,
        )
    }

    private fun merge(key: String, group: List<State>, observer: GeoFix?): RidContact {
        // Prefer the most recent source for the moving fields.
        val newest = group.maxBy { it.lastMs }
        fun <T> pick(get: (State) -> T?): T? = group.sortedByDescending { it.lastMs }.firstNotNullOfOrNull(get)

        val lat = pick { it.lat }
        val lon = pick { it.lon }
        val opLat = pick { it.opLat }
        val opLon = pick { it.opLon }
        val uasId = pick { it.uasId?.takeIf(String::isNotEmpty) }
        val idType = pick { it.idType }

        var distance: Double? = null
        var bearing: Double? = null
        var opDistance: Double? = null
        var opBearing: Double? = null
        if (observer != null) {
            if (lat != null && lon != null) {
                distance = Geo.distanceM(observer.lat, observer.lon, lat, lon)
                bearing = Geo.bearingDeg(observer.lat, observer.lon, lat, lon)
            }
            if (opLat != null && opLon != null) {
                opDistance = Geo.distanceM(observer.lat, observer.lon, opLat, opLon)
                opBearing = Geo.bearingDeg(observer.lat, observer.lon, opLat, opLon)
            }
        }

        return RidContact(
            key = key,
            uasId = uasId,
            idType = idType,
            uaType = pick { it.uaType },
            manufacturer = uasId?.let { id -> idType?.let { OpenDroneId.manufacturerCode(id, it) } },
            lat = lat,
            lon = lon,
            geodeticAltM = pick { it.geoAlt },
            heightAboveTakeoffM = pick { it.height },
            headingDeg = pick { it.heading },
            speedMps = pick { it.speed },
            vspeedMps = pick { it.vspeed },
            horizontalAccuracyM = pick { it.hAcc },
            operatorLat = opLat,
            operatorLon = opLon,
            operatorAltM = pick { it.opAlt },
            operatorLocationType = pick { it.opKind },
            selfId = pick { it.selfId },
            operatorRegistration = pick { it.operatorReg },
            networkName = pick { it.networkName },
            maker = pick { it.maker },
            productCode = pick { it.productCode },
            model = pick { it.model },
            motorsOn = pick { it.motorsOn },
            emergency = group.any { it.emergency },
            authPresent = group.any { it.auth },
            transports = group.map { it.transport }.toSet(),
            protocols = group.map { it.protocol }.toSet(),
            rssi = group.mapNotNull { it.rssi }.maxOrNull(),
            firstSeenMs = group.minOf { it.firstMs },
            lastSeenMs = newest.lastMs,
            messages = group.sumOf { it.messages },
            distanceM = distance,
            bearingDeg = bearing,
            operatorDistanceM = opDistance,
            operatorBearingDeg = opBearing,
        )
    }
}

/** The state of the Remote ID watch after one update. */
data class RidResult(
    val contacts: List<RidContact> = emptyList(),
    /** Aircraft heard for the first time in this update. */
    val newlyIdentified: List<RidContact> = emptyList(),
    /** Aircraft that have just crossed inside the perimeter. */
    val perimeterBreaches: List<RidContact> = emptyList(),
    val emergencies: List<RidContact> = emptyList(),
    /** Distinct aircraft first heard inside the swarm window. */
    val recentlyAppeared: Int = 0,
    val swarm: Boolean = false,
) {
    val count: Int get() = contacts.size
    val identified: Int get() = contacts.count { it.uasId != null }
    val withPosition: Int get() = contacts.count { it.hasPosition }
}
