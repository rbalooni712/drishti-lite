package com.drishti.lite.core.rid

/**
 * ASTM F3411 / OpenDroneID ("Remote ID") message decoder.
 *
 * Remote ID is a plain broadcast that compliant aircraft emit at about 1 Hz on
 * two transports, both of which an ordinary phone can already receive without
 * any SDR:
 *
 *   - Bluetooth LE, as service data under 16-bit UUID 0xFFFA
 *   - Wi-Fi, as a vendor information element with OUI FA:0B:BC and type 0x0D
 *
 * Each advertisement carries one or more 25-byte messages, or a "message pack"
 * holding several at once. Between them they give the aircraft's identity, its
 * position and altitude, its velocity, and - the field no spectrum measurement
 * can ever produce - the position of the operator on the ground.
 *
 * What this cannot do is see an aircraft that does not broadcast. Analog FPV
 * quads send nothing at all, and neither does anything home-built or
 * deliberately non-compliant. So this complements the HackRF sweep rather than
 * replacing it: the sweep sees every transmitter but names none, this names the
 * cooperative ones exactly. See [com.drishti.lite.core.rid.Fusion] for what the
 * disagreement between the two means.
 *
 * The message layout is the published ASTM F3411 standard. Several details that
 * the standard leaves easy to get wrong - the east/west direction segment, the
 * two-slope speed encoding, the altitude offsets, and how the BLE and Wi-Fi
 * framings are told apart - were cross-checked against the Remote ID decoder in
 * Fieldwatch (https://github.com/OffGridPete/Fieldwatch), MIT licensed,
 * Copyright (c) 2026 Off Grid Pete LLC. See docs/THIRD_PARTY.md.
 */
object OpenDroneId {

    /** 16-bit BLE service UUID that carries Remote ID. */
    const val BLE_SERVICE_UUID16 = 0xFFFA

    /** Wi-Fi vendor IE OUI for Remote ID, FA:0B:BC. */
    val WIFI_OUI = byteArrayOf(0xFA.toByte(), 0x0B, 0xBC.toByte())

    /** Vendor-specific type byte following [WIFI_OUI]. */
    const val WIFI_IE_TYPE = 0x0D

    /** Every ASTM message is exactly this long. */
    const val MSG_LEN = 25

    /** Application code that opens a BLE Remote ID advertisement. */
    private const val APP_CODE = 0x0D

    private const val TYPE_BASIC_ID = 0
    private const val TYPE_LOCATION = 1
    private const val TYPE_AUTH = 2
    private const val TYPE_SELF_ID = 3
    private const val TYPE_SYSTEM = 4
    private const val TYPE_OPERATOR_ID = 5
    private const val TYPE_PACK = 0xF

    /** Basic ID id_type 1 is a CTA-2063-A serial number. */
    const val ID_TYPE_SERIAL = 1

    /** Location operational status 3 means the aircraft declared an emergency. */
    const val STATUS_EMERGENCY = 3

    /** Self-ID description type 1 means the text describes an emergency. */
    const val SELF_ID_EMERGENCY = 1

    private const val INVALID_DIR = 255
    private const val INVALID_SPEED = 255
    private const val INVALID_VSPEED = -128
    private const val ALT_OFFSET = -1000.0
    private const val ALT_STEP = 0.5

    // ---------------------------------------------------------------- framing

    /**
     * Decodes the service-data bytes of a BLE advertisement on [BLE_SERVICE_UUID16].
     *
     * The payload is normally `[0x0D][counter][message...]`, but some
     * transmitters omit the header, so it is detected rather than assumed.
     */
    fun parseBleServiceData(data: ByteArray): List<RidMessage> {
        if (data.isEmpty()) return emptyList()
        val start = if (bleShaped(data)) 2 else 0
        return decodeFrom(data, start)
    }

    /**
     * Decodes a Wi-Fi vendor IE payload, the bytes *after* OUI and type byte.
     *
     * Here the standard shape is `[counter][message...]`, one byte shorter than
     * the BLE form, but transmitters exist that repeat the BLE header, so both
     * are accepted.
     */
    fun parseWifiVendorIe(data: ByteArray): List<RidMessage> {
        if (data.isEmpty()) return emptyList()
        val start = if (bleShaped(data)) 2 else 1
        return decodeFrom(data, start)
    }

    private fun bleShaped(b: ByteArray): Boolean =
        b.size >= 2 + MSG_LEN && b[0].toInt() and 0xFF == APP_CODE

    /** Splits a payload into messages, expanding a message pack if present. */
    private fun decodeFrom(b: ByteArray, start: Int): List<RidMessage> {
        if (start >= b.size) return emptyList()
        val head = b[start].toInt() and 0xFF
        if (head shr 4 == TYPE_PACK) {
            if (start + 3 > b.size) return emptyList()
            val stride = (b[start + 1].toInt() and 0xFF).coerceAtLeast(MSG_LEN)
            val count = b[start + 2].toInt() and 0xFF
            val out = ArrayList<RidMessage>(count)
            var i = start + 3
            for (n in 0 until count) {
                if (i + MSG_LEN > b.size) break
                parseOne(b, i)?.let { out += it }
                i += stride
            }
            return out
        }
        val out = ArrayList<RidMessage>(2)
        var i = start
        while (i + MSG_LEN <= b.size) {
            parseOne(b, i)?.let { out += it }
            i += MSG_LEN
        }
        return out
    }

    // --------------------------------------------------------------- messages

    private fun parseOne(b: ByteArray, at: Int): RidMessage? =
        when ((b[at].toInt() and 0xFF) shr 4) {
            TYPE_BASIC_ID -> basicId(b, at)
            TYPE_LOCATION -> location(b, at)
            TYPE_AUTH -> auth(b, at)
            TYPE_SELF_ID -> selfId(b, at)
            TYPE_SYSTEM -> system(b, at)
            TYPE_OPERATOR_ID -> operatorId(b, at)
            else -> null
        }

    private fun basicId(b: ByteArray, at: Int): RidMessage.BasicId {
        val h = b[at + 1].toInt() and 0xFF
        return RidMessage.BasicId(
            idType = h shr 4,
            uaType = h and 0x0F,
            uasId = ascii(b, at + 2, 20),
        )
    }

    private fun location(b: ByteArray, at: Int): RidMessage.Location {
        val flags = b[at + 1].toInt() and 0xFF
        val eastWest = (flags shr 1) and 1
        val fastScale = flags and 1

        val dirRaw = b[at + 2].toInt() and 0xFF
        // Direction is sent as 0-179 plus a flag for the other half of the
        // compass, so the flag must be added back or every heading east of
        // south comes out 180 degrees wrong.
        val heading = if (dirRaw == INVALID_DIR) null
        else ((dirRaw + if (eastWest == 1) 180 else 0) % 360).toDouble()

        val spdRaw = b[at + 3].toInt() and 0xFF
        // Two slopes: fine below 63.75 m/s, coarse above, continuing from where
        // the fine scale ends. Reading it with one slope understates fast
        // aircraft by a factor of three.
        val speed = when {
            spdRaw == INVALID_SPEED -> null
            fastScale == 0 -> spdRaw * 0.25
            else -> spdRaw * 0.75 + INVALID_SPEED * 0.25
        }

        val vRaw = b[at + 4].toInt().let { if (it > 127) it - 256 else it }
        val vspeed = if (vRaw == INVALID_VSPEED) null else vRaw * 0.5

        return RidMessage.Location(
            lat = lat(i32(b, at + 5)),
            lon = lon(i32(b, at + 9)),
            pressureAltM = altitude(u16(b, at + 13)),
            geodeticAltM = altitude(u16(b, at + 15)),
            heightAboveTakeoffM = altitude(u16(b, at + 17)),
            headingDeg = heading,
            speedMps = speed,
            vspeedMps = vspeed,
            status = flags shr 4,
            horizontalAccuracyM = HORIZONTAL_ACCURACY_M.getOrNull((b[at + 19].toInt() and 0xFF) shr 4),
        )
    }

    private fun selfId(b: ByteArray, at: Int) = RidMessage.SelfId(
        kind = b[at + 1].toInt() and 0xFF,
        text = ascii(b, at + 2, 23),
    )

    private fun auth(b: ByteArray, at: Int): RidMessage.Auth {
        val flags = b[at + 1].toInt() and 0xFF
        val page = flags and 0x0F
        return RidMessage.Auth(
            authType = flags shr 4,
            page = page,
            lastPage = if (page == 0) b[at + 2].toInt() and 0xFF else null,
            length = if (page == 0) b[at + 3].toInt() and 0xFF else null,
            timestamp = if (page == 0) u32(b, at + 4) else null,
        )
    }

    /**
     * Message type 5: who the operator is on paper.
     *
     * This is the registration number a civil aviation authority issued to the
     * person flying, which is a different and stronger thing than the serial
     * number of the airframe: the serial identifies the machine, this
     * identifies the human responsible for it.
     *
     * Fieldwatch does not decode this message. It is in the standard and it is
     * the most directly actionable field in the whole set, so it is here.
     */
    private fun operatorId(b: ByteArray, at: Int) = RidMessage.OperatorId(
        idType = b[at + 1].toInt() and 0xFF,
        operatorId = ascii(b, at + 2, 20),
    )

    private fun system(b: ByteArray, at: Int) = RidMessage.System(
        operatorLat = lat(i32(b, at + 2)),
        operatorLon = lon(i32(b, at + 6)),
        operatorAltM = altitude(u16(b, at + 18)),
        operatorLocationType = (b[at + 1].toInt() and 0xFF) and 0x03,
    )

    // ----------------------------------------------------------------- fields

    /**
     * ASTM sends "no value" as zero, and zero is a real place in the Gulf of
     * Guinea. Left unguarded it puts a phantom aircraft there and computes a
     * distance of several thousand kilometres to it.
     */
    private fun lat(raw: Int): Double? = coord(raw, 90.0)

    private fun lon(raw: Int): Double? = coord(raw, 180.0)

    private fun coord(raw: Int, limit: Double): Double? {
        if (raw == 0) return null
        val d = raw * 1e-7
        return if (d >= -limit && d <= limit) d else null
    }

    /** Raw 0 means unknown; everything else is half-metre steps from -1000 m. */
    private fun altitude(raw: Int): Double? =
        if (raw == 0) null else raw * ALT_STEP + ALT_OFFSET

    private fun ascii(b: ByteArray, at: Int, len: Int): String {
        if (at + len > b.size) return ""
        val sb = StringBuilder(len)
        for (i in at until at + len) {
            val c = b[i].toInt() and 0xFF
            if (c in 0x20..0x7E) sb.append(c.toChar())
        }
        return sb.toString().trim()
    }

    private fun i32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or
            ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or
            ((b[at + 3].toInt() and 0xFF) shl 24)

    private fun u16(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun u32(b: ByteArray, at: Int): Long =
        (b[at].toLong() and 0xFF) or
            ((b[at + 1].toLong() and 0xFF) shl 8) or
            ((b[at + 2].toLong() and 0xFF) shl 16) or
            ((b[at + 3].toLong() and 0xFF) shl 24)

    /** ASTM horizontal-accuracy codes, as metres. Index is the 4-bit code. */
    private val HORIZONTAL_ACCURACY_M = arrayOf<Double?>(
        null,       // 0 unknown
        18_520.0,   // 1 < 10 NM
        7_408.0,    // 2 < 4 NM
        3_704.0,    // 3 < 2 NM
        1_852.0,    // 4 < 1 NM
        926.0,      // 5 < 0.5 NM
        555.6,      // 6 < 0.3 NM
        185.2,      // 7 < 0.1 NM
        92.6,       // 8 < 0.05 NM
        30.0,       // 9 < 30 m
        10.0,       // 10 < 10 m
        3.0,        // 11 < 3 m
        1.0,        // 12 < 1 m
    )

    /** ASTM aircraft categories, by the `uaType` field of a Basic ID message. */
    private val UA_TYPES = arrayOf(
        null, "Aeroplane", "Multirotor", "Gyroplane", "Hybrid lift", "Ornithopter",
        "Glider", "Kite", "Free balloon", "Captive balloon", "Airship",
        "Parachute", "Rocket", "Tethered powered aircraft", "Ground obstacle",
    )

    /** The aircraft category in words, or null when not stated or unknown. */
    fun uaTypeName(uaType: Int?): String? =
        if (uaType == null) null else UA_TYPES.getOrNull(uaType)

    /**
     * Manufacturer from a CTA-2063-A serial number.
     *
     * The format is a 4-character manufacturer code, a length character, then
     * the maker's own serial. Only the code is interpreted here, and no lookup
     * table is shipped: the code itself is reported, which is enough to tell
     * two aircraft apart and to recognise the same one again.
     */
    fun manufacturerCode(uasId: String, idType: Int): String? {
        if (idType != ID_TYPE_SERIAL || uasId.length < 5) return null
        val code = uasId.take(4)
        return if (code.all { it.isLetterOrDigit() }) code else null
    }
}
