package com.drishti.lite.core.rid

import com.drishti.lite.core.SignalClass
import com.drishti.lite.core.Track
import com.drishti.lite.core.sig.Evidence
import com.drishti.lite.core.sig.SigMatch

/**
 * What the spectrum and Remote ID say when put side by side.
 *
 * The two sensors fail in opposite directions, which is what makes the pair
 * worth more than either alone:
 *
 *   - The HackRF sweep sees every transmitter in the band, out to a kilometre
 *     or more, and can name none of them.
 *   - Remote ID names an aircraft exactly, with its position and its operator's
 *     position, but only if the aircraft chooses to broadcast, and only inside
 *     Bluetooth or Wi-Fi range, which is usually shorter than the sweep's.
 *
 * So their disagreement carries information. An aircraft loud in the spectrum
 * and silent on Remote ID is uncooperative, and that is the one worth attention.
 */
enum class Cooperation {
    /** Neither sensor has anything. */
    CLEAR,

    /** Remote ID and the spectrum agree: a known aircraft is up. */
    IDENTIFIED,

    /**
     * A drone-like signal with no Remote ID behind it, strong enough that it
     * ought to be in Remote ID range. An analog FPV quad, something home-built,
     * or something with Remote ID switched off.
     */
    UNCOOPERATIVE,

    /**
     * A drone-like signal and no Remote ID, but faint. It may simply be beyond
     * Bluetooth range while still inside the sweep's reach, so nothing can be
     * concluded about whether it is cooperating.
     */
    UNIDENTIFIED_DISTANT,

    /** Remote ID only. Approaching from outside RF range, or on another band. */
    RID_ONLY,

    /**
     * Drone hardware recognised at the Wi-Fi or Bluetooth layer - a maker's
     * address prefix or company ID - but broadcasting no position. A DJI access
     * point with a hidden network name lands here: we know what it is and that
     * it is close, and we do not know where it is.
     */
    HARDWARE_IDENTIFIED,

    /** Remote ID cannot be received, so no comparison is possible. */
    RID_UNAVAILABLE,
}

/** The fused picture, ready to put on screen. */
data class FusionState(
    val cooperation: Cooperation,
    val headline: String,
    val detail: String,
    val ridContacts: Int,
    val rfDroneTracks: Int,
    val loudestExcessDb: Float?,
    /** The nearest Remote ID aircraft, when one gave a position. */
    val nearest: RidContact? = null,
    /** Hardware recognised by signature, strongest evidence first. */
    val signatures: List<SigMatch> = emptyList(),
)

object Fusion {

    /**
     * Above this much signal over the noise floor, a transmitter is close
     * enough that Remote ID should also be reaching us, so its absence means
     * something. Below it, absence proves nothing.
     *
     * Remote ID over Bluetooth LE reaches a few hundred metres at best, while
     * the sweep hears a 25 mW video transmitter well past a kilometre. Without
     * this gate every distant drone would be branded uncooperative.
     */
    const val NEAR_EXCESS_DB = 24f


    /**
     * Compares the two sensors.
     *
     * [ridAvailable] must be false when Remote ID cannot be received at all -
     * Bluetooth off, permission refused, scanning not started. Reporting
     * "uncooperative" because nobody was listening would be worse than
     * reporting nothing.
     */
    fun assess(
        tracks: List<Track>,
        rid: RidResult,
        ridAvailable: Boolean,
        sigMatches: List<SigMatch> = emptyList(),
    ): FusionState {
        // The same rule as the alarm, from the same place. This panel kept its
        // own wider list - including VIDEO_LINK ("drone video OR BUSY WI-FI")
        // and RC_CONTROL alone ("or Bluetooth") - after the alarm was
        // narrowed, so an ordinary busy Wi-Fi channel 24 dB up was declared an
        // UNCOOPERATIVE AIRCRAFT in red while the alarm correctly said clear.
        val droneTracks = com.drishti.lite.core.AlarmLevel.alarming(tracks)
        val loudest = droneTracks.maxOfOrNull { it.excessDb }
        val rf = droneTracks.isNotEmpty()
        val nearest = rid.contacts.firstOrNull { it.hasPosition }

        // Graded. An address prefix or company ID registered to a drone maker
        // is hardware evidence and may stand on its own. A network name is a
        // hint only - anyone can call a router "Mavic_Air_1234" - so it is
        // reported alongside a verdict and never allowed to create one.
        val strong = sigMatches.filter { it.evidence.rank >= Evidence.HARDWARE.rank }
        val hint = sigMatches.filter { it.evidence == Evidence.NAME }
        val hintText = if (hint.isEmpty()) "" else {
            " A network named like " + hint.first().signature.name +
                " is also present, which is suggestive but not proof."
        }

        if (!ridAvailable) {
            return FusionState(
                cooperation = Cooperation.RID_UNAVAILABLE,
                headline = if (rf) "RF CONTACT - IDENTITY UNKNOWN" else "RF ONLY",
                detail = "Remote ID is not being received, so nothing can be said about " +
                    "whether any aircraft is broadcasting its identity.",
                ridContacts = 0,
                rfDroneTracks = droneTracks.size,
                loudestExcessDb = loudest,
            )
        }

        val ridCount = rid.count
        return when {
            rf && ridCount > 0 -> FusionState(
                cooperation = Cooperation.IDENTIFIED,
                headline = "IDENTIFIED - $ridCount BROADCASTING",
                detail = describe(rid) + " A drone-like signal is also present in the band." +
                    (if (rid.contacts.any { it.protocols.contains(RidProtocol.DJI) }) {
                        " Identity came from DJI's own DroneID, not a standards plate."
                    } else {
                        ""
                    }),
                ridContacts = ridCount,
                rfDroneTracks = droneTracks.size,
                loudestExcessDb = loudest,
                nearest = nearest,
            )

            strong.isNotEmpty() -> {
                val m = strong.first()
                FusionState(
                    cooperation = Cooperation.HARDWARE_IDENTIFIED,
                    headline = "${m.signature.name.uppercase()} HARDWARE PRESENT",
                    detail = "Recognised by ${m.evidence.label}: ${m.detail}." +
                        (if (m.hidden) " The network broadcasts no name." else "") +
                        " No position is being broadcast, so range and bearing are unknown." +
                        (if (rf) " A drone-like signal is also present in the band." else "") +
                        hintText,
                    ridContacts = ridCount,
                    rfDroneTracks = droneTracks.size,
                    loudestExcessDb = loudest,
                    signatures = sigMatches,
                )
            }

            rf && (loudest ?: 0f) >= NEAR_EXCESS_DB -> FusionState(
                cooperation = Cooperation.UNCOOPERATIVE,
                headline = "UNCOOPERATIVE AIRCRAFT",
                detail = "A strong drone-like signal is present and nothing is broadcasting " +
                    "Remote ID. At this signal strength the aircraft should be within " +
                    "Remote ID range, so it is either analog, home-built, or not " +
                    "broadcasting its identity." + hintText,
                ridContacts = 0,
                rfDroneTracks = droneTracks.size,
                loudestExcessDb = loudest,
                signatures = sigMatches,
            )

            rf -> FusionState(
                cooperation = Cooperation.UNIDENTIFIED_DISTANT,
                headline = "UNIDENTIFIED CONTACT",
                detail = "A drone-like signal is present with no Remote ID. It is faint, so " +
                    "it may be beyond Remote ID range rather than withholding its identity." + hintText,
                ridContacts = 0,
                rfDroneTracks = droneTracks.size,
                loudestExcessDb = loudest,
                signatures = sigMatches,
            )

            ridCount > 0 -> FusionState(
                cooperation = Cooperation.RID_ONLY,
                headline = "$ridCount BROADCASTING - NO RF YET",
                detail = describe(rid) + " No matching signal in the band being swept: it may " +
                    "be beyond RF range, or transmitting outside this band.",
                ridContacts = ridCount,
                rfDroneTracks = 0,
                loudestExcessDb = null,
                nearest = nearest,
            )

            else -> FusionState(
                cooperation = Cooperation.CLEAR,
                headline = "CLEAR",
                detail = "No drone-like signal and nothing broadcasting Remote ID." + hintText,
                ridContacts = 0,
                rfDroneTracks = 0,
                loudestExcessDb = null,
                signatures = sigMatches,
            )
        }
    }

    private fun describe(rid: RidResult): String {
        val c = rid.contacts.firstOrNull() ?: return ""
        val sb = StringBuilder()
        sb.append(c.label())
        c.manufacturer?.let { sb.append(" (").append(it).append(")") }
        val d = c.distanceM
        if (d != null) {
            sb.append(" at ").append(if (d < 1000) "%.0f m".format(d) else "%.1f km".format(d / 1000))
            c.bearingDeg?.let { sb.append(" ").append(Geo.compass(it)) }
        }
        c.heightAboveTakeoffM?.let { sb.append(", ").append("%.0f m".format(it)).append(" up") }
        val od = c.operatorDistanceM
        if (od != null) {
            sb.append(". Operator ")
                .append(if (od < 1000) "%.0f m".format(od) else "%.1f km".format(od / 1000))
            c.operatorBearingDeg?.let { sb.append(" ").append(Geo.compass(it)) }
        }
        sb.append(".")
        return sb.toString()
    }
}
