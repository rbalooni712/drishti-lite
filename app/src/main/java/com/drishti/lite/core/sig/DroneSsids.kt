package com.drishti.lite.core.sig

/**
 * Default Wi-Fi network names that drones put on the air.
 *
 * Two lists, because one matching rule does not fit all of them.
 *
 * CONTAINS holds words distinctive enough to mean an aircraft wherever they
 * appear in a name. "DJI" belongs here: an operator who renames the network
 * "Mini3Pro_DJI" is still flying a DJI, and matching only the start would miss
 * it.
 *
 * PREFIXES holds the rest, anchored at the beginning. This matters more than
 * it looks. Several patterns in the published list are short or ordinary -
 * "KY-", "XT-", "Flow_", "EVO-", "Spark-", "px4" - and matching those anywhere
 * in a name would fire on LUCKY_HOME, Workflow, REVOLVE and a great many
 * routers. Anchored, they are specific; floating, they would bury a real
 * detection under false ones.
 *
 * Case is ignored throughout.
 *
 * The patterns are from the default catalogue of Fieldwatch
 * (https://github.com/OffGridPete/Fieldwatch), MIT licensed,
 * Copyright (c) 2026 Off Grid Pete LLC. See docs/THIRD_PARTY.md.
 */
object DroneSsids {

    /** Distinctive enough to mean an aircraft anywhere in the name. */
    val CONTAINS = listOf(
        // DJI
        "DJI", "Mavic", "Avata",
        // Ryze / DJI Tello
        "TELLO", "RMTT",
        // Parrot
        "ANAFI", "BebopDrone", "Bebop2", "ARDrone2",
        // Autel, Skydio, Yuneec
        "Skydio", "MantisQ", "TyphoonH", "Yuneec",
        // Xiaomi / FIMI
        "FIMI", "MiDrone",
        // Consumer brands
        "Hubsan", "HolyStone", "Potensic", "SJRC", "EACHINE", "JJRC",
        "MJX-Bugs", "SYMA", "BetaFPV", "Global-Drone",
        // Companion computers, links and ground stations
        "ExpressLRS", "skynode", "openhd", "ardupilot", "MAVProxy", "DroneKit",
    )

    /**
     * Anchored at the start of the name. Short or ordinary strings live here,
     * never in CONTAINS.
     */
    val PREFIXES = listOf(
        // DJI older naming
        "Spark-", "Phantom3", "Phantom4", "MiniSE-",
        // Autel
        "EVO-", "X-Star-", "Max-4T-",
        // Parrot Disco. A prefix, not a word: "Disco" alone would catch
        // Discovery, Disco_Party and the like.
        "Disco-",
        // Hubsan / consumer
        "H501S-", "HS720-", "LH-X25-", "4DRC-", "LSRC-", "KY-", "XT-", "Flow_",
        // Generic white-label modules
        "WiFi-UFO-", "WIFI-FPV-", "HW-UFO-", "RC-FPV-",
        // Flight stacks
        "px4", "ESP8266-WiFi-Bridge",
        // GoPro Karma airframe (the camera's own AP is deliberately absent)
        "Karma-",
    )

    /**
     * Does this network name belong to a drone?
     *
     * A blank name is NOT a match. Hidden networks appear in the published
     * list, and some controller-linked aircraft do hide their SSID - but so do
     * a great many home routers, by choice. Treating every hidden network as
     * an aircraft would raise an alert in most buildings, so a hidden network
     * is evidence only when something else is also true about it, which is
     * what ApBehaviour is for.
     */
    fun match(ssid: String?): String? {
        if (ssid.isNullOrBlank()) return null
        CONTAINS.firstOrNull { ssid.contains(it, ignoreCase = true) }?.let { return it }
        PREFIXES.firstOrNull { ssid.startsWith(it, ignoreCase = true) }?.let { return it }
        return null
    }

    /**
     * Patterns from the published list that are deliberately NOT matched here,
     * and why. Recorded so the omissions are a decision rather than an
     * oversight.
     *
     *  - A hidden or blank SSID. See match(): common on ordinary routers.
     *  - A custom operator SSID. Unmatchable by definition: if the name can be
     *    anything, no name rule can find it. The address-block rules in
     *    DroneCatalog and the behavioural rules in ApBehaviour cover a renamed
     *    aircraft, which is exactly why those exist.
     *  - GOPRO-BP-. That is a GoPro camera's own access point, not an
     *    aircraft. The Karma airframe is matched above; the camera is not.
     *  - Remote ID beacons carrying OUI FA:0B:BC. Not a network name at all -
     *    those are 802.11 management frames, decoded by OpenDroneId from the
     *    vendor information element. Already handled, and not reachable by any
     *    SSID rule.
     */
    val NOT_MATCHED_BY_NAME = listOf(
        "hidden/blank SSID", "custom operator SSID", "GOPRO-BP-", "Remote ID vendor element",
    )
}
