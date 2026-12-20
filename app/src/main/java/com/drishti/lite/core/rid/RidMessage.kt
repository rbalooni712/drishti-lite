package com.drishti.lite.core.rid

/** One decoded ASTM F3411 message. Every field is null when not sent. */
sealed interface RidMessage {

    /** Who the aircraft says it is. */
    data class BasicId(
        /** 0 none, 1 CTA-2063-A serial, 2 CAA registration, 3 UTM UUID, 4 session id. */
        val idType: Int,
        /** Aircraft category: 1 aeroplane, 2 helicopter/multirotor, and so on. */
        val uaType: Int,
        val uasId: String,
    ) : RidMessage

    /** Where the aircraft is and how it is moving. */
    data class Location(
        val lat: Double?,
        val lon: Double?,
        val pressureAltM: Double?,
        val geodeticAltM: Double?,
        /** Height above the take-off point: usually the number a person wants. */
        val heightAboveTakeoffM: Double?,
        val headingDeg: Double?,
        val speedMps: Double?,
        val vspeedMps: Double?,
        /** 0 undeclared, 1 ground, 2 airborne, [OpenDroneId.STATUS_EMERGENCY] emergency. */
        val status: Int,
        val horizontalAccuracyM: Double?,
    ) : RidMessage

    /**
     * The operator's registration number, issued by a civil aviation authority.
     *
     * [idType] 0 is a CAA-issued operator ID. Unlike the airframe serial, this
     * names the person accountable for the flight.
     */
    data class OperatorId(val idType: Int, val operatorId: String) : RidMessage

    /** Free text the operator set, and what kind of text it is. */
    data class SelfId(val kind: Int, val text: String) : RidMessage

    /** Where the operator is standing. */
    data class System(
        val operatorLat: Double?,
        val operatorLon: Double?,
        val operatorAltM: Double?,
        /** 0 take-off point, 1 live operator GPS, 2 a fixed location. */
        val operatorLocationType: Int,
    ) : RidMessage

    /**
     * Maker-specific extras that the ASTM message set has no field for.
     *
     * DJI's own DroneID carries a product code and the motor state, which are
     * genuinely useful and have nowhere else to live. Kept separate so the
     * standard messages stay exactly that.
     */
    data class Vendor(
        val maker: String,
        val productCode: Int?,
        val model: String?,
        val uuid: String?,
        val motorsOn: Boolean?,
    ) : RidMessage

    /** Signature pages. Presence is recorded; the signature is not verified. */
    data class Auth(
        val authType: Int,
        val page: Int,
        val lastPage: Int?,
        val length: Int?,
        val timestamp: Long?,
    ) : RidMessage
}
