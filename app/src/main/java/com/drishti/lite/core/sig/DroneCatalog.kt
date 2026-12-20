package com.drishti.lite.core.sig

/**
 * Who to look for at the Wi-Fi and Bluetooth layer.
 *
 * Kept deliberately small. A long catalogue of consumer gear is not the job
 * here, and every extra name pattern is another chance to call a television a
 * drone. Each row carries only patterns distinctive enough to be worth acting
 * on, and the matcher grades them so a name never outranks a vendor element.
 *
 * Two kinds of entry are missing on purpose:
 *
 *  - Patterns like "Mini-*", "Air-*" and "FPV_*" match DJI products but also
 *    match a great many routers, televisions and repeaters. They would produce
 *    more false alarms than detections, so they are left out rather than
 *    shipped at a low grade and apologised for in the UI.
 *  - IEEE prefixes are only listed where a published source states them. No
 *    packed vendor table is bundled, so the few DJI prefixes below come from
 *    the research literature rather than from a scraped registry.
 */
object DroneCatalog {

    /**
     * DJI address prefixes named in Bender's analysis (arXiv:2207.10795) as
     * the IEEE vendor tags used for DJI detection.
     *
     * These are the layer that survives a renamed or nameless network - a DJI
     * camera access point broadcasts a hidden SSID, which defeats every name
     * rule but not the address.
     */
    /**
     * Every MA-L block registered to SZ DJI TECHNOLOGY CO.,LTD.
     *
     * Ten blocks, taken from the IEEE registry and cross-checked against two
     * independent mirrors that agree exactly. We previously carried only the
     * first three, which came from one published paper - so a DJI aircraft
     * whose Wi-Fi interface sat in any of the other seven was invisible to
     * the hardware path, and several of those seven were registered in
     * 2024-2025 and therefore cover the newest airframes.
     *
     * All ten are MA-L, so three bytes is the correct prefix length here.
     *
     * The caveat that has to travel with this list: DJI sells gimbals, Osmo
     * cameras, microphones and headsets on these same blocks. A match means
     * DJI equipment is transmitting nearby. It does NOT mean an aircraft, and
     * the alert wording has to say so.
     *
     * Deliberately absent: F8:40:68 (SZ DJI Ronin Technology, a separate
     * entity making gimbals) and 20:1F:55 (Osmo). Neither flies, so including
     * them would add false alarms and no detections.
     */
    val DJI_OUIS = listOf(
        "04:A8:5A", "0C:9A:E6", "34:D2:62", "48:1C:B9", "4C:43:F6",
        "58:B8:58", "60:60:1F", "88:29:85", "8C:58:23", "E4:7A:2C",
    )

    /** DJI's Bluetooth SIG company identifier. */
    const val DJI_COMPANY_ID = 0x08AA

    private val dji = DroneSignature(
        name = "DJI",
        kind = SigKind.AIRCRAFT,
        note = "DJI aircraft, controller or camera access point. The DroneID vendor element " +
            "is proof and carries a serial and take-off point; a name or address prefix " +
            "only says DJI hardware is present.",
        rules = buildList {
            add(SigRule.VendorIe("26:37:12"))
            DJI_OUIS.forEach { add(SigRule.Oui(it)) }
            add(SigRule.ManufacturerId(DJI_COMPANY_ID))
            listOf(
                "DJI*", "Mavic*", "Mavic_*", "Spark-*", "Spark_*",
                "Phantom_*", "Phantom-*", "Avata*", "Matrice*", "Inspire*", "Agras*",
            ).forEach { add(SigRule.SsidGlob(it)); add(SigRule.BleNameGlob(it)) }
        },
    )

    private val remoteId = DroneSignature(
        name = "Remote ID plate",
        kind = SigKind.AIRCRAFT,
        note = "An aircraft broadcasting a standards-based Remote ID plate. The payload is " +
            "decoded separately and carries identity, position and operator location.",
        rules = listOf(
            SigRule.VendorIe("FA:0B:BC"),   // ASTM F3411
            // 90:3A:E6 is Parrot SA's own IEEE block, not an ASTM identifier.
            // It carries the legacy French DRI plate that the European
            // ASD-STAN 4709-002 work grew out of, which is why it belongs
            // here - but it is a maker's block, so the comment should say so.
            SigRule.VendorIe("90:3A:E6"),
            SigRule.VendorIe("6A:5C:35"),   // a further plate transmitter seen in the field
        ),
    )

    /**
     * Address blocks registered to drone makers at the IEEE, checked against
     * the registry rather than copied from another project's list.
     *
     * The matcher compares hex digits, so a prefix may be any length: Autel
     * Robotics holds an MA-M block, which is seven hex digits, NOT the usual
     * six. Matching only its first six would also catch the other fifteen
     * companies sharing that block.
     *
     * Deliberately absent:
     *  - Parrot SA's blocks, which also cover their old car kits.
     *  - "Autel Intelligent Technology", a vehicle-diagnostics company with
     *    no connection to Autel Robotics beyond the name.
     */
    private val MAKER_BLOCKS = listOf(
        "38:1D:14" to "Skydio",        // Skydio Inc., MA-L, registered 2019-07-02
        "EC:5B:CD:E" to "Autel Robotics", // Autel Robotics USA LLC, MA-M (/28), 2024-05-17
    )

    private fun makerBlock(prefix: String, maker: String) = DroneSignature(
        name = maker,
        kind = SigKind.AIRCRAFT,
        note = "$maker hardware. The address block is registered to the maker at the IEEE, " +
            "so this is a reception of their equipment - it does not say which model, " +
            "and the aircraft broadcast no identity of its own.",
        rules = listOf(SigRule.Oui(prefix)),
    )

    private fun named(
        name: String,
        note: String,
        kind: SigKind = SigKind.AIRCRAFT,
        patterns: List<String>,
        wifiOnly: Boolean = false,
    ) = DroneSignature(
        name = name,
        kind = kind,
        note = note,
        rules = buildList {
            patterns.forEach {
                add(SigRule.SsidGlob(it))
                if (!wifiOnly) add(SigRule.BleNameGlob(it))
            }
        },
    )

    /** Every row. Order does not matter: the matcher keeps the strongest hit. */
    val ALL: List<DroneSignature> = MAKER_BLOCKS.map { (prefix, maker) -> makerBlock(prefix, maker) } + listOf(
        dji,
        remoteId,
        named(
            "Parrot", "Parrot ANAFI or Bebop aircraft, or a Skycontroller.",
            patterns = listOf("ANAFI*", "Bebop*", "Skycontroller*"),
        ),
        named("Autel", "Autel Robotics aircraft or controller.", patterns = listOf("Autel*", "Autel_*")),
        named("Skydio", "Skydio aircraft or controller.", patterns = listOf("Skydio*")),
        named(
            "Ryze Tello", "Tello or Tello Talent. Small, and usually with no Remote ID plate.",
            patterns = listOf("TELLO*", "RMTT*"),
        ),
        named("HOVERAir", "HOVERAir self-flying camera.", patterns = listOf("HOVERAir*", "HoverX1*", "Hover-*")),
        named("Potensic", "Potensic aircraft, including the ATOM series.", patterns = listOf("Potensic*")),
        named("Holy Stone", "Holy Stone aircraft.", patterns = listOf("HolyStone*", "Holy Stone*")),
        named("Hubsan", "Hubsan aircraft.", patterns = listOf("Hubsan*")),
        named("Yuneec", "Yuneec aircraft.", patterns = listOf("Yuneec*")),
        named("SwellPro", "SwellPro waterproof aircraft.", patterns = listOf("SwellPro*")),
        named("Crazyflie", "Bitcraze Crazyflie micro aircraft.", patterns = listOf("Crazyflie*")),
        named("Contixo", "Contixo F22 aircraft.", patterns = listOf("Contixo-F22-*")),
        named(
            "Toy aircraft", "A budget aircraft using a generic Wi-Fi name. No Remote ID plate.",
            patterns = listOf("WIFI_UFO*", "FLY-UFO-*", "WIFI-UFO*"),
        ),
        // Control links rather than aircraft. An ExpressLRS transmitter puts up
        // a Wi-Fi access point for configuration, which is a strong tell that a
        // pilot is nearby even when the aircraft itself is analog and silent.
        named(
            "ExpressLRS", "An ExpressLRS control transmitter in its configuration mode. " +
                "Indicates a pilot and a custom-built aircraft nearby.",
            kind = SigKind.RC_LINK, patterns = listOf("ExpressLRS*"), wifiOnly = true,
        ),
        named(
            "TBS Crossfire", "A TBS Crossfire transmitter in its configuration mode.",
            kind = SigKind.RC_LINK, patterns = listOf("TBS_XF_AP_*"), wifiOnly = true,
        ),
    )

    /** Manufacturer codes seen in CTA-2063-A serial numbers. */
    private val SERIAL_PREFIX = mapOf(
        "1581" to "DJI",
        "1596" to "DJI",
        "15AB" to "DJI",
        "15BA" to "DJI",
    )

    /** Best-effort maker name from a CTA-2063 serial, or null if unrecognised. */
    fun makerFromSerial(serial: String): String? =
        if (serial.length >= 4) SERIAL_PREFIX[serial.take(4).uppercase()] else null
}
