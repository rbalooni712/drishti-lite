package com.drishti.lite.core

import com.drishti.lite.core.gnss.GnssHit
import com.drishti.lite.core.rid.RidContact
import com.drishti.lite.core.rid.RidProtocol
import com.drishti.lite.core.rid.RidTransport
import com.drishti.lite.core.sig.Evidence
import com.drishti.lite.core.sig.ApBehaviour
import com.drishti.lite.core.sig.SigMatch

/**
 * One thing the system noticed, from one sensor, at one moment.
 *
 * Three sensors with three different kinds of certainty feed this: the HackRF
 * sweep, which measures radio energy and can name nothing; the Remote ID
 * receiver, which decodes an aircraft's own broadcast; and the signature
 * matcher, which recognises hardware from what a beacon says about itself.
 *
 * The important property is that **the confidence of an event is fixed by its
 * type and cannot be passed in**. A spectrum measurement is physically
 * incapable of becoming a confirmed aircraft, and a network merely *named*
 * like a drone cannot become one either, because no code path exists to say so.
 * That is deliberate: a hardcoded name pattern is a guess about the world, and
 * presenting a guess as a caught drone is the one failure that would make the
 * whole system untrustworthy.
 */
enum class DetectionSource(val label: String) {
    SDR_SPECTRUM("HackRF sweep"),
    REMOTE_ID_BLE("Remote ID · Bluetooth"),
    REMOTE_ID_WIFI("Remote ID · Wi-Fi"),
    DJI_DRONEID_WIFI("DJI DroneID · Wi-Fi"),
    DJI_DRONEID_SDR("DJI DroneID · HackRF"),
    SIGNATURE_WIFI("Wi-Fi signature"),
    SIGNATURE_BLE("Bluetooth signature"),
    GNSS_WATCH("GNSS watch"),
}

/** How much the event is worth. Fixed per event type, never chosen. */
enum class Confidence(val rank: Int, val label: String) {
    /**
     * A payload was received over the air and decoded. The aircraft identified
     * itself. This is the only level that may be called a detection.
     */
    CONFIRMED(3, "CONFIRMED"),

    /**
     * Hardware received over the air whose address or company identifier is
     * registered to a drone maker. Real reception, but the aircraft said
     * nothing about itself - so it is not a confirmed drone.
     */
    PROBABLE(2, "PROBABLE"),

    /** Something was seen. It is not a detection and must never read as one. */
    OBSERVATION(1, "OBSERVATION"),
}

sealed interface DetectionEvent {
    val source: DetectionSource
    val atMs: Long
    val confidence: Confidence

    /** Identity for duplicate suppression: the same thing seen again. */
    val key: String

    /** One line for the dashboard and the history list. */
    fun headline(): String

    /**
     * An aircraft that broadcast its own identity and we decoded it.
     *
     * Reachable only from a decoded Remote ID or DJI DroneID payload. There is
     * no constructor path from a name pattern or from the spectrum.
     */
    data class Aircraft(
        override val atMs: Long,
        override val source: DetectionSource,
        val contact: RidContact,
    ) : DetectionEvent {
        override val confidence = Confidence.CONFIRMED
        override val key = "aircraft:${contact.key}"
        override fun headline(): String = buildString {
            append(contact.model ?: contact.maker ?: "Aircraft")
            append(" ").append(contact.label())
            contact.distanceM?.let { append(" · %.0f m".format(it)) }
        }
    }

    /**
     * Drone-maker hardware, received over the air but saying nothing about
     * itself. Worth reporting; not a confirmed aircraft.
     */
    data class Hardware(
        override val atMs: Long,
        override val source: DetectionSource,
        val match: SigMatch,
    ) : DetectionEvent {
        override val confidence = Confidence.PROBABLE
        override val key = "hw:${match.address}"
        override fun headline(): String =
            "${match.signature.name} hardware · ${match.detail}"
    }

    /**
     * A network actually received by the radio whose name matches a drone
     * product in the catalog.
     *
     * This is PROBABLE, not OBSERVATION, and the distinction is deliberate.
     * The catalog holds no generic patterns - "Mini-*", "Air-*" and "FPV_*"
     * were all left out precisely because ordinary networks use them - so a
     * name that reaches here came from a pattern only drone hardware ships
     * with. The phone's own Wi-Fi receiver heard a device advertising itself
     * as that product, at a real level, on a real channel.
     *
     * It is not CONFIRMED: a name is self-reported and can be set by anyone,
     * which is why the headline says "identifies itself as" rather than
     * stating the aircraft is that model. But it is a reception by hardware,
     * not a guess from the spectrum, and refusing to raise it meant the app
     * stayed silent while the phone's own network list showed the drone.
     */
    data class NamedNetwork(
        override val atMs: Long,
        override val source: DetectionSource,
        val match: SigMatch,
        /** The sweep track on the same channel, when the sweep also saw it. */
        val measured: Track? = null,
    ) : DetectionEvent {
        override val confidence = Confidence.PROBABLE
        override val key = "named:${match.address}"
        override fun headline(): String {
            val name = match.label?.takeIf { it.isNotBlank() } ?: match.signature.name
            return "$name · identifies itself as ${match.signature.name}"
        }
    }

    /**
     * An access point identified by BEHAVIOUR, with no name list and no
     * vendor table: it arrived, it is moving, and the sweep says its channel
     * carries a continuous video-width signal rather than bursty Wi-Fi.
     *
     * PROBABLE, like the other hardware receptions, and for the same reason:
     * two radios on this phone measured the same transmitter. It never claims
     * a maker or a model, because nothing here can know one.
     */
    data class DroneLikeNetwork(
        override val atMs: Long,
        val finding: ApBehaviour.Finding,
    ) : DetectionEvent {
        override val source = DetectionSource.SIGNATURE_WIFI
        override val confidence = Confidence.PROBABLE
        override val key = "behaviour:" + finding.ap.bssid
        override fun headline(): String = finding.headline()
    }

    /**
     * A network whose NAME resembles a drone product but which did not come
     * from the curated catalog. A guess, nothing more.
     */
    data class NameObservation(
        override val atMs: Long,
        override val source: DetectionSource,
        val match: SigMatch,
    ) : DetectionEvent {
        override val confidence = Confidence.OBSERVATION
        override val key = "name:${match.address}"
        override fun headline(): String =
            "network named like ${match.signature.name} · not a detection"
    }

    /** A signal in the band. The sweep cannot say what it is. */
    data class RfSignal(
        override val atMs: Long,
        val track: Track,
    ) : DetectionEvent {
        override val source = DetectionSource.SDR_SPECTRUM
        override val confidence = Confidence.OBSERVATION
        // Built by concatenation, not String.format, and rounded to the
        // nearest MHz: this is constructed for every track on every sweep
        // frame, and a key that changed with every hertz of jitter filled the
        // history with the same signal over and over.
        override val key = "rf:" + track.cls.short + ":" + track.centerMHz.toInt()
        override fun headline(): String =
            "%s %.3f MHz · %.2f MHz wide · +%.0f dB".format(
                track.cls.short, track.centerMHz, track.bandwidthMHz, track.excessDb,
            )
    }

    /** The phone's own satellite reception changed in a way worth reporting. */
    data class GnssDisturbance(
        override val atMs: Long,
        val hit: GnssHit,
    ) : DetectionEvent {
        override val source = DetectionSource.GNSS_WATCH
        override val confidence = Confidence.OBSERVATION
        override val key = "gnss:${hit.event.name}"
        override fun headline(): String = hit.event.name.replace('_', ' ')
    }

    companion object {
        /**
         * Routes a signature match to the right event type by the strength of
         * its evidence.
         *
         * This is the single place the rule lives, and the rule is: a name is
         * an observation, received hardware is probable, and neither is ever an
         * aircraft. Only a decoded payload makes an aircraft, and that comes
         * from the Remote ID tracker, not from here.
         */
        fun fromSignature(
            match: SigMatch,
            atMs: Long,
            wifi: Boolean,
            measured: Track? = null,
        ): DetectionEvent {
            val src = if (wifi) DetectionSource.SIGNATURE_WIFI else DetectionSource.SIGNATURE_BLE
            return when (match.evidence) {
                // A catalog name match is a real reception by a real radio,
                // so it is raised rather than filed away silently. See
                // NamedNetwork for why this is PROBABLE and not OBSERVATION.
                Evidence.NAME -> NamedNetwork(atMs, src, match, measured)
                Evidence.HARDWARE, Evidence.VENDOR_ELEMENT, Evidence.DECODED_IDENTITY ->
                    Hardware(atMs, src, match)
            }
        }

        /** The source a decoded contact came from. */
        fun sourceOf(contact: RidContact): DetectionSource = when {
            contact.transports.contains(RidTransport.SDR) -> DetectionSource.DJI_DRONEID_SDR
            contact.protocols.contains(RidProtocol.DJI) -> DetectionSource.DJI_DRONEID_WIFI
            contact.transports.contains(RidTransport.BLE) -> DetectionSource.REMOTE_ID_BLE
            else -> DetectionSource.REMOTE_ID_WIFI
        }
    }
}
