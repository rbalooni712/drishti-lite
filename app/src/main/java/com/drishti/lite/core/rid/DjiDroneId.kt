package com.drishti.lite.core.rid

/**
 * DJI's own DroneID, carried in an 802.11 beacon vendor element under OUI
 * 26:37:12.
 *
 * This is a different thing from ASTM Remote ID, and it is the reason a DJI
 * aircraft can be invisible to a Remote ID receiver. DJI shipped this years
 * before the standard existed, and it is unencrypted. Two subcommands matter:
 *
 *   0x10  flight telemetry - serial number, aircraft position, HOME POINT,
 *         altitude, velocity, attitude, product type
 *   0x11  the flight purpose the operator typed into the app
 *
 * Why it belongs in this app: a DJI in Wi-Fi mode sits inside the 2.4 GHz
 * Wi-Fi band, so the HackRF sweep cannot separate it from an access point by
 * spectrum shape alone. The discriminator has to be at the Wi-Fi layer, and
 * this element names the aircraft outright - with its serial and its take-off
 * point - using the beacon information elements the phone already receives.
 *
 * What it does NOT cover, which matters: modern DJI aircraft (Mini 3 and 4,
 * Air 3, Mavic 3) carry DroneID over OcuSync O3/O4, which is OFDM in the video
 * band and not Wi-Fi at all. No Wi-Fi receiver can see those. This path reaches
 * the Enhanced Wi-Fi generation - Spark, first-generation Mavic Air, the
 * Phantom series - and budget models.
 *
 * The field layout is published. It was reverse-engineered by Department 13
 * from a leaked Mavic Pro firmware image, described in Bender's analysis
 * (arXiv:2207.10795), and is expressed as a Kaitai structure in Kismet. Kismet
 * is GPL-2, so nothing is copied from it: the layout is a fact, the code here
 * is written from scratch. See docs/THIRD_PARTY.md.
 */
object DjiDroneId {

    /** The vendor OUI that identifies a DJI DroneID element. */
    val OUI = byteArrayOf(0x26, 0x37, 0x12)

    const val SUB_TELEMETRY = 0x10
    const val SUB_FLIGHT_PURPOSE = 0x11

    /** Bytes of the 0x10 record after the subcommand byte. */
    private const val TELEMETRY_LEN = 75

    /** Serial number field width, null-padded ASCII. */
    private const val SERIAL_LEN = 16

    /** Shortest serial believed to be real rather than noise. */
    private const val MIN_SERIAL_LEN = 8

    /** Highest record version seen in the wild; above this it is not a record. */
    private const val MAX_VERSION = 4

    /** Top nibble of the state word is unassigned, so it must be clear. */
    private const val RESERVED_STATE_BITS = 0xF000

    // state_info bits. The layout's author marks several as inferred, so each
    // is used only to decide whether to trust a field, never asserted as fact.
    private const val ST_SERIAL_VALID = 0x0001
    private const val ST_HOME_SET = 0x0004
    private const val ST_UUID_SET = 0x0008
    private const val ST_MOTORS_ON = 0x0010
    private const val ST_IN_AIR = 0x0020
    private const val ST_GPS_VALID = 0x0040
    private const val ST_ALT_VALID = 0x0080
    private const val ST_HEIGHT_VALID = 0x0100
    private const val ST_HVEL_VALID = 0x0200
    private const val ST_VVEL_VALID = 0x0400
    private const val ST_ATTITUDE_VALID = 0x0800

    /**
     * How far past the OUI to look for the subcommand byte.
     *
     * The published descriptions disagree by a byte: Bender's figure shows six
     * constant bytes before the flight info (three of OUI plus three more),
     * while Kismet's structure reads four fields before the record. Firmware
     * versions differ too. Rather than pick one and be wrong on half the fleet,
     * the subcommand is searched for and the decode is accepted only if the
     * result is self-consistent.
     */
    private const val MAX_HEADER_SEARCH = 8

    /** Everything the 0x10 record carries. */
    data class Telemetry(
        val serial: String?,
        val lat: Double?,
        val lon: Double?,
        /** The take-off point. In practice, where the operator is standing. */
        val homeLat: Double?,
        val homeLon: Double?,
        /**
         * Altitude and height as sent. The published layout states no unit for
         * these, so no conversion is invented here; callers that need metres
         * must treat them as unverified.
         */
        val altitudeRaw: Int?,
        val heightRaw: Int?,
        val vNorthRaw: Int?,
        val vEastRaw: Int?,
        val vUpRaw: Int?,
        val pitchDeg: Double?,
        val rollDeg: Double?,
        val yawDeg: Double?,
        val productType: Int,
        val uuid: String?,
        val sequence: Int,
        val stateFlags: Int,
    ) {
        val inAir: Boolean get() = stateFlags and ST_IN_AIR != 0
        val motorsOn: Boolean get() = stateFlags and ST_MOTORS_ON != 0
        val gpsValid: Boolean get() = stateFlags and ST_GPS_VALID != 0
        val homeSet: Boolean get() = stateFlags and ST_HOME_SET != 0
    }

    /** The 0x11 record: what the operator declared about the flight. */
    data class FlightPurpose(
        val serial: String?,
        val droneId: String?,
        val purpose: String?,
    )

    /** Either record, or nothing. */
    data class Frame(
        val telemetry: Telemetry? = null,
        val purpose: FlightPurpose? = null,
    ) {
        val isEmpty: Boolean get() = telemetry == null && purpose == null
    }

    /** True when an IE body starts with the DJI DroneID OUI. */
    fun matches(body: ByteArray): Boolean {
        if (body.size < OUI.size) return false
        for (i in OUI.indices) if (body[i] != OUI[i]) return false
        return true
    }

    /**
     * Decodes a vendor IE body, OUI included.
     *
     * Never throws and never guesses: a record that does not decode to
     * self-consistent values is discarded rather than reported.
     */
    fun parse(body: ByteArray): Frame {
        if (!matches(body)) return Frame()
        for (off in OUI.size until minOf(OUI.size + MAX_HEADER_SEARCH, body.size)) {
            when (body[off].toInt() and 0xFF) {
                SUB_TELEMETRY -> telemetry(body, off + 1)?.let { return Frame(telemetry = it) }
                SUB_FLIGHT_PURPOSE -> purpose(body, off + 1)?.let { return Frame(purpose = it) }
            }
        }
        return Frame()
    }

    // ------------------------------------------------------------- telemetry

    private fun telemetry(b: ByteArray, at: Int): Telemetry? {
        if (at + TELEMETRY_LEN > b.size) return null
        val state = u16(b, at + 3)
        val serial = ascii(b, at + 5, SERIAL_LEN)
        val lon = coord(i32(b, at + 21), 180.0)
        val lat = coord(i32(b, at + 25), 90.0)
        val homeLon = coord(i32(b, at + 45), 180.0)
        val homeLat = coord(i32(b, at + 49), 90.0)

        // Self-consistency, and it has to be strict.
        //
        // Because the subcommand byte is searched for rather than assumed, a
        // weak check lets noise through: with only "four printable characters"
        // required, 24 of 4000 random payloads under the DJI OUI decoded into
        // an aircraft. Four conditions together bring that to nothing:
        //
        //   - the serial is at least 8 characters and strictly alphanumeric
        //     (random printable bytes are full of punctuation)
        //   - the version byte is small, as DJI's firmware sends
        //   - the reserved top nibble of the state word is clear
        //   - a claimed GPS fix actually yields coordinates in range
        //
        // The cost is an aircraft whose serial is shorter than 8 characters or
        // carries punctuation, which would be missed here. The address-prefix
        // signature still catches that case, and a missed aircraft is better
        // than a phantom one.
        val version = b[at].toInt() and 0xFF
        val serialOk = serial != null && serial.length >= MIN_SERIAL_LEN &&
            serial.all { it.isLetterOrDigit() }
        if (!serialOk) return null
        if (version < 1 || version > MAX_VERSION) return null
        if (state and RESERVED_STATE_BITS != 0) return null
        val gpsClaimed = state and ST_GPS_VALID != 0
        if (gpsClaimed && (lat == null || lon == null)) return null

        val uuidSet = state and ST_UUID_SET != 0
        return Telemetry(
            serial = serial,
            lat = if (gpsClaimed) lat else null,
            lon = if (gpsClaimed) lon else null,
            homeLat = if (state and ST_HOME_SET != 0) homeLat else null,
            homeLon = if (state and ST_HOME_SET != 0) homeLon else null,
            altitudeRaw = if (state and ST_ALT_VALID != 0) i16(b, at + 29) else null,
            heightRaw = if (state and ST_HEIGHT_VALID != 0) i16(b, at + 31) else null,
            vNorthRaw = if (state and ST_HVEL_VALID != 0) i16(b, at + 33) else null,
            vEastRaw = if (state and ST_HVEL_VALID != 0) i16(b, at + 35) else null,
            vUpRaw = if (state and ST_VVEL_VALID != 0) i16(b, at + 37) else null,
            pitchDeg = if (state and ST_ATTITUDE_VALID != 0) centiDeg(i16(b, at + 39)) else null,
            rollDeg = if (state and ST_ATTITUDE_VALID != 0) centiDeg(i16(b, at + 41)) else null,
            yawDeg = if (state and ST_ATTITUDE_VALID != 0) centiDeg(i16(b, at + 43)) else null,
            productType = b[at + 53].toInt() and 0xFF,
            uuid = if (uuidSet) ascii(b, at + 55, 20) else null,
            sequence = u16(b, at + 1),
            stateFlags = state,
        )
    }

    private fun purpose(b: ByteArray, at: Int): FlightPurpose? {
        if (at + SERIAL_LEN + 1 > b.size) return null
        val serial = ascii(b, at, SERIAL_LEN) ?: return null
        if (serial.length < MIN_SERIAL_LEN || !serial.all { it.isLetterOrDigit() }) return null
        // Both text fields are preceded by a declared length that the layout
        // notes is unreliable, because firmware sends a fixed-size field
        // anyway. The declared value is therefore clamped, not trusted.
        var p = at + SERIAL_LEN
        if (p >= b.size) return null
        p++ // declared drone_id length
        val droneId = ascii(b, p, minOf(10, b.size - p))
        p += 10
        if (p >= b.size) return FlightPurpose(serial, droneId, null)
        p++ // declared purpose length
        val text = if (p < b.size) ascii(b, p, b.size - p) else null
        return FlightPurpose(serial, droneId, text)
    }

    // ---------------------------------------------------------------- fields

    /**
     * Coordinates. The layout divides the raw value by 174533 to get radians;
     * since 174533 equals 10^7 multiplied by pi/180, that is the same as
     * dividing by 10^7 to get degrees - the identical scaling ASTM uses.
     */
    private fun coord(raw: Int, limit: Double): Double? {
        if (raw == 0) return null
        val d = raw / 1e7
        return if (d >= -limit && d <= limit) d else null
    }

    /** Attitude is sent in centidegrees. */
    private fun centiDeg(raw: Int): Double = raw / 100.0

    private fun ascii(b: ByteArray, at: Int, len: Int): String? {
        if (len <= 0 || at + len > b.size) return null
        val sb = StringBuilder(len)
        for (i in at until at + len) {
            val c = b[i].toInt() and 0xFF
            if (c == 0) break
            if (c < 0x20 || c > 0x7E) return null
            sb.append(c.toChar())
        }
        val s = sb.toString().trim()
        return s.ifEmpty { null }
    }

    private fun i16(b: ByteArray, at: Int): Int {
        val v = u16(b, at)
        return if (v > 0x7FFF) v - 0x10000 else v
    }

    private fun u16(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun i32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or
            ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or
            ((b[at + 3].toInt() and 0xFF) shl 24)

    /**
     * Expresses a DJI frame as ASTM messages.
     *
     * Everything downstream - the tracker, the perimeter rings, the swarm
     * count, the fusion verdict and the whole UI - already works on
     * [RidMessage]. Translating here means a DJI aircraft becomes a contact
     * with no change to any of it, and the take-off point lands in the field
     * the UI already labels as the operator.
     */
    fun toRidMessages(frame: Frame): List<RidMessage> {
        val out = ArrayList<RidMessage>(3)
        val t = frame.telemetry
        if (t != null) {
            t.serial?.let {
                out += RidMessage.BasicId(
                    idType = OpenDroneId.ID_TYPE_SERIAL,
                    uaType = UA_TYPE_MULTIROTOR,
                    uasId = it,
                )
            }
            if (t.lat != null && t.lon != null) {
                out += RidMessage.Location(
                    lat = t.lat,
                    lon = t.lon,
                    pressureAltM = null,
                    geodeticAltM = null,
                    heightAboveTakeoffM = null,
                    headingDeg = t.yawDeg?.let { (it + 360.0) % 360.0 },
                    speedMps = null,
                    vspeedMps = null,
                    status = if (t.inAir) STATUS_AIRBORNE else STATUS_GROUND,
                    horizontalAccuracyM = null,
                )
            }
            out += RidMessage.Vendor(
                maker = "DJI",
                productCode = t.productType,
                model = modelName(t.productType),
                uuid = t.uuid,
                motorsOn = t.motorsOn,
            )
            if (t.homeLat != null && t.homeLon != null) {
                out += RidMessage.System(
                    operatorLat = t.homeLat,
                    operatorLon = t.homeLon,
                    operatorAltM = null,
                    // The home point is where it took off, not a live operator
                    // fix, and the UI already distinguishes the two.
                    operatorLocationType = OPERATOR_TAKEOFF,
                )
            }
        }
        frame.purpose?.let { p ->
            p.serial?.let {
                out += RidMessage.BasicId(OpenDroneId.ID_TYPE_SERIAL, UA_TYPE_MULTIROTOR, it)
            }
            p.purpose?.let { out += RidMessage.SelfId(kind = 0, text = it) }
        }
        return out
    }

    /**
     * Product codes, as published.
     *
     * The code in this field is DJI's AeroScope model id. The low values come
     * from Table IV of Bender's analysis (arXiv:2207.10795), compiled from the
     * FAA aircraft inquiry database and DJI's own service site. The three
     * higher ones were each confirmed against two independent open-source
     * decoders. Codes outside this list are reported as a number rather than
     * guessed at - there is no authoritative public table, and naming the wrong
     * aircraft is worse than naming none.
     */
    private val MODELS = mapOf(
        1 to "Inspire 1",
        2 to "Phantom 3 series",
        3 to "Phantom 3 Pro",
        4 to "Phantom 3 Standard",
        5 to "Matrice 100",
        8 to "NAZA",
        9 to "A2",
        10 to "A3",
        11 to "Phantom 4",
        12 to "Agras MG-1",
        14 to "Matrice 600",
        15 to "Phantom 3 4K",
        16 to "Mavic Pro",
        17 to "Inspire 2",
        18 to "Phantom 4 Pro",
        58 to "Mavic Air 2",
        63 to "Mini 2",
        69 to "Mavic 2 Enterprise Advanced",
    )

    /** Model name for a product code, or null when the code is not published. */
    fun modelName(productCode: Int): String? = MODELS[productCode]

    private const val UA_TYPE_MULTIROTOR = 2
    private const val STATUS_GROUND = 1
    private const val STATUS_AIRBORNE = 2
    private const val OPERATOR_TAKEOFF = 0
}
