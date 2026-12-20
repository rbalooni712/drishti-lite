package com.drishti.lite.core.sig

/**
 * Identifying a drone at the Wi-Fi and Bluetooth layer, rather than by its
 * radio energy.
 *
 * This exists because of one awkward fact: a DJI or Parrot aircraft in Wi-Fi
 * mode transmits inside the 2.4 GHz Wi-Fi band, with Wi-Fi modulation and
 * Wi-Fi bandwidth. No spectrum measurement can separate it from a domestic
 * access point, because at the level of radio shape it IS one. What separates
 * them is what the beacon says: its vendor elements, its address prefix, and
 * its network name.
 *
 * Every match is graded, which is the part that matters. A vendor element
 * carrying DJI's own DroneID is proof. A network called "Mavic_Air_1234" is a
 * hint, because anyone may name a router that. Treating those as equal - which
 * is what an OR-ed rule list does - produces confident nonsense, so the
 * strength of the evidence travels with the match and the UI never promotes a
 * name match to a detection.
 */

/** How much a match is worth. Higher rank wins when several rules hit. */
enum class Evidence(val rank: Int, val label: String) {
    /** A name pattern. Anyone can call their router Mavic, so this is a hint. */
    NAME(1, "network name"),

    /** A Bluetooth company ID or an IEEE address prefix registered to the maker. */
    HARDWARE(2, "hardware address"),

    /** A vendor element only that manufacturer's firmware emits. */
    VENDOR_ELEMENT(3, "vendor element"),

    /** A decoded identity: a serial number came out of the payload. */
    DECODED_IDENTITY(4, "decoded identity"),
}

/** One test against an observation. */
sealed interface SigRule {
    /** Vendor-specific information element OUI, as "26:37:12". */
    data class VendorIe(val oui: String) : SigRule

    /** IEEE address prefix of the BSSID or BLE address, as "60:60:1F". */
    data class Oui(val prefix: String) : SigRule

    /** Wildcard match on the Wi-Fi network name. */
    data class SsidGlob(val pattern: String) : SigRule

    /** Wildcard match on the advertised Bluetooth name. */
    data class BleNameGlob(val pattern: String) : SigRule

    /** Bluetooth SIG company identifier in manufacturer data. */
    data class ManufacturerId(val companyId: Int) : SigRule
}

/** What a rule set is looking for. */
enum class SigKind { AIRCRAFT, CONTROLLER, RC_LINK }

/** One manufacturer or product family. */
data class DroneSignature(
    val name: String,
    val kind: SigKind,
    val note: String,
    val rules: List<SigRule>,
)

/** A Wi-Fi network as the phone saw it. */
data class WifiObservation(
    val bssid: String,
    val ssid: String?,
    val frequencyMHz: Int,
    val rssi: Int,
    /** OUIs of every vendor element in the beacon, as "FA:0B:BC". */
    val vendorIeOuis: List<String> = emptyList(),
    /** Occupied channel width in MHz - 20, 40, 80, 160 or 320 - when reported. */
    val channelWidthMHz: Int? = null,
) {
    /**
     * A network broadcasting no name.
     *
     * Worth recording because DJI camera access points do exactly this, which
     * defeats every name rule. It is never evidence on its own - there are far
     * too many hidden home networks - so it travels as context beside a match
     * found some other way.
     */
    val hidden: Boolean get() = ssid.isNullOrBlank()
}

/** A Bluetooth advertiser as the phone saw it. */
data class BleObservation(
    val address: String,
    val name: String?,
    val companyIds: List<Int> = emptyList(),
    val rssi: Int = 0,
)

/** A signature that matched, and how strongly. */
data class SigMatch(
    val signature: DroneSignature,
    val evidence: Evidence,
    /** What actually matched, in words, for the UI and the log. */
    val detail: String,
    val address: String,
    val label: String?,
    val rssi: Int,
    val hidden: Boolean = false,
    val frequencyMHz: Int? = null,
    val channelWidthMHz: Int? = null,
) {
    /** True only for evidence a person should act on without corroboration. */
    val conclusive: Boolean get() = evidence.rank >= Evidence.VENDOR_ELEMENT.rank
}

object SignatureMatcher {

    /** Matches one Wi-Fi network, keeping the strongest evidence found. */
    fun match(obs: WifiObservation, catalog: List<DroneSignature> = DroneCatalog.ALL): SigMatch? {
        var best: SigMatch? = null
        for (sig in catalog) {
            for (rule in sig.rules) {
                val m = when (rule) {
                    is SigRule.VendorIe ->
                        if (obs.vendorIeOuis.any { it.equalsIgnoreCase(rule.oui) }) {
                            hit(sig, Evidence.VENDOR_ELEMENT, "vendor element ${rule.oui}", obs)
                        } else {
                            null
                        }

                    is SigRule.Oui ->
                        if (obs.bssid.startsWithOui(rule.prefix)) {
                            hit(sig, Evidence.HARDWARE, "address prefix ${rule.prefix}", obs)
                        } else {
                            null
                        }

                    is SigRule.SsidGlob -> {
                        val name = obs.ssid
                        if (name != null && glob(rule.pattern, name)) {
                            hit(sig, Evidence.NAME, "network name \"$name\"", obs)
                        } else {
                            null
                        }
                    }

                    else -> null
                }
                if (m != null && (best == null || m.evidence.rank > best!!.evidence.rank)) best = m
            }
        }
        return best
    }

    /** Matches one Bluetooth advertiser. */
    fun match(obs: BleObservation, catalog: List<DroneSignature> = DroneCatalog.ALL): SigMatch? {
        var best: SigMatch? = null
        for (sig in catalog) {
            for (rule in sig.rules) {
                val m = when (rule) {
                    is SigRule.ManufacturerId ->
                        if (obs.companyIds.contains(rule.companyId)) {
                            SigMatch(
                                sig, Evidence.HARDWARE,
                                "Bluetooth company ID 0x%04X".format(rule.companyId),
                                obs.address, obs.name, obs.rssi,
                            )
                        } else {
                            null
                        }

                    is SigRule.Oui ->
                        if (obs.address.startsWithOui(rule.prefix)) {
                            SigMatch(
                                sig, Evidence.HARDWARE, "address prefix ${rule.prefix}",
                                obs.address, obs.name, obs.rssi,
                            )
                        } else {
                            null
                        }

                    is SigRule.BleNameGlob -> {
                        val name = obs.name
                        if (name != null && glob(rule.pattern, name)) {
                            SigMatch(
                                sig, Evidence.NAME, "Bluetooth name \"$name\"",
                                obs.address, obs.name, obs.rssi,
                            )
                        } else {
                            null
                        }
                    }

                    else -> null
                }
                if (m != null && (best == null || m.evidence.rank > best!!.evidence.rank)) best = m
            }
        }
        return best
    }

    private fun hit(sig: DroneSignature, ev: Evidence, detail: String, obs: WifiObservation) =
        SigMatch(sig, ev, detail, obs.bssid, obs.ssid, obs.rssi, obs.hidden, obs.frequencyMHz, obs.channelWidthMHz)

    /** `*` matches any run of characters; everything else is literal. Case-insensitive. */
    fun glob(pattern: String, text: String): Boolean {
        val p = pattern.lowercase()
        val t = text.lowercase()
        var pi = 0
        var ti = 0
        var star = -1
        var mark = 0
        while (ti < t.length) {
            if (pi < p.length && (p[pi] == '?' || p[pi] == t[ti])) {
                pi++; ti++
            } else if (pi < p.length && p[pi] == '*') {
                star = pi++; mark = ti
            } else if (star >= 0) {
                pi = star + 1; ti = ++mark
            } else {
                return false
            }
        }
        while (pi < p.length && p[pi] == '*') pi++
        return pi == p.length
    }

    private fun String.startsWithOui(prefix: String): Boolean {
        val a = filter { it.isLetterOrDigit() }.uppercase()
        val b = prefix.filter { it.isLetterOrDigit() }.uppercase()
        return b.isNotEmpty() && a.startsWith(b)
    }

    private fun String.equalsIgnoreCase(other: String): Boolean =
        filter { it.isLetterOrDigit() }.equals(other.filter { it.isLetterOrDigit() }, ignoreCase = true)
}
