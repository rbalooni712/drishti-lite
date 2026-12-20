import com.drishti.lite.core.sig.DroneSsids

private var failures = 0
private fun check(ok: Boolean, what: String) {
    if (!ok) { println("[FAIL] $what"); failures++ }
}

fun main() {
    println("== drone network names: 91 published patterns vs real-world names ==")

    // Every pattern from the published list that a name rule can reach, with
    // the XXXX suffix filled in as a real device would.
    val drones = listOf(
        "DJI-A4F2C1", "DJI-Mini-2-8821", "DJI-Mini-3-1140", "DJI-Mini-3P-7742",
        "DJI-Mini-4P-0931", "DJI-Mini-5P-5513", "DJI-Air-2-6620", "DJI-Air-2S-3318",
        "DJI-Air-3-9074", "DJI-Air-3S-2256", "DJI-Mavic-3-4418", "DJI-Mavic-3P-7731",
        "DJI-Mavic-4P-1192", "DJI-Avata-5540", "DJI-Avata-2-8863", "DJI-Neo-2204",
        "DJI-Flip-6678", "Mavic-A1B2C3", "MavicPro-D4E5F6", "MavicAir-112233",
        "MAVIC_AIR-445566", "MavicMini-778899", "MiniSE-AABBCC", "Spark-DDEEFF",
        "Spark-RC-102030", "Phantom3_405060", "TELLO-708090", "RMTT-A0B0C0",
        "RMTT-AP", "ANAFI-D0E0F0", "ANAFI-Ai-010203", "ANAFI-USA-040506",
        "BebopDrone-L123456", "Bebop2-070809", "Disco-0A0B0C", "ARDrone2_0D0E0F",
        "EVO-111213", "EVO-II-141516", "EVO-Nano-171819", "EVO-Lite-1A1B1C",
        "X-Star-1D1E1F", "Max-4T-202122", "Skydio2-2324", "Skydio2+-2526",
        "SkydioX2-2728", "SkydioX10-292A", "Yuneec_2B2C2D", "MantisQ-2E2F30",
        "TyphoonH-313233", "FIMI-X8-343536", "FIMI-X8SE-373839", "FIMI-MINI-3A3B3C",
        "MiDrone-3D3E3F", "Hubsan-404142", "Hubsan-Zino-434445", "H501S-464748",
        "HolyStoneFPV-494A4B", "HolyStone-4C4D4E", "HS720-4F5051", "Potensic-525354",
        "SJRC-F11-555657", "MJX-Bugs-58595A", "SYMA-FPV-5B5C5D", "EACHINE-5E5F60",
        "JJRC-616263", "WiFi-UFO-646566", "WIFI-FPV-676869", "HW-UFO-6A6B6C",
        "RC-FPV-6D6E6F", "Flow_707172", "LH-X25-737475", "KY-767778",
        "XT-797A7B", "4DRC-7C7D7E", "LSRC-7F8081", "Global-Drone-828384",
        "BetaFPV-858687", "ExpressLRS TX", "ExpressLRS RX", "Karma-8B8C8D",
        "skynode-8E8F90", "openhd", "ardupilot", "px4", "MAVProxy", "DroneKit",
        "ESP8266-WiFi-Bridge",
        // renamed, maker's word no longer at the start
        "Mini3Pro_DJI", "dji-fpv-0931", "DjI_Mavic_3",
    )
    var missed = 0
    for (n in drones) if (DroneSsids.match(n) == null) { println("[MISS] $n"); missed++ }
    check(missed == 0, "all reachable published patterns match ($missed missed)")
    println("matched ${drones.size - missed}/${drones.size} drone names")

    // Real-world names, including the ones that broke the first draft of this.
    val ordinary = listOf(
        // Indian ISPs and routers
        "JioFiber-5G", "JioFiber_2.4G", "Airtel_9099", "Airtel-Xstream-4421",
        "ACT_Fibernet", "ACTFIBERNET_5G", "BSNL_AP_221", "Hathway-2.4G",
        "Excitel_5G", "Tikona_8812", "Spectra-Home", "You-Broadband-11",
        // routers
        "TP-Link_4A2C", "TPLink_Extender", "D-Link_DIR615", "Tenda_8891",
        "Netgear_EXT", "Netgear-Orbi-5G", "Linksys00231", "ASUS_RT_AC59U",
        "iBall-Baton", "Digisol_DG", "Binatone-WR3005", "Beetel-777",
        // phones and hotspots
        "iPhone", "iPhone (2)", "Galaxy S23", "Galaxy-A54", "AndroidAP",
        "Pixel_7420", "realme GT", "OnePlus 11R", "Redmi Note 12", "VIVO_1906",
        "POCO X5 Pro", "MyHotspot", "Nothing Phone (2)",
        // the ones that would break a naive substring match
        "LUCKY_HOME", "Rocky-WiFi", "SKYNET-2G", "Workflow_Office",
        "Airflow-Lab", "REVOLVE-5G", "EVOLUTION_FIT", "Sparkle_Home",
        "Maxwell-House", "KYOTO_CAFE", "Sky-Broadband-4412", "FlowerShop_WiFi",
        "NEXT-GEN", "TextBook", "Phantasm", "Parrotfish-Dive",
        "Discovery-Home", "Disco_Party_2G", "DiscoveryChannel",
        // offices, shops, public
        "Office-Guest", "Starbucks WiFi", "CCD_FREE", "Metro_Free_WiFi",
        "IRCTC-FreeWiFi", "Hotel_Lobby_2G", "Hospital-Guest", "Campus_WiFi",
        // IoT
        "SmartTV_Samsung", "Chromecast1234", "Alexa-9KL", "MiHome_Plug",
        "Sonoff-A1B2", "Shelly1-C3D4", "Printer_HP_LJ", "CCTV_NVR_01",
    )
    var falseHits = 0
    for (n in ordinary) {
        val m = DroneSsids.match(n)
        if (m != null) { println("[FALSE ALARM] '$n' matched on '$m'"); falseHits++ }
    }
    check(falseHits == 0, "no ordinary name matches ($falseHits false alarms)")
    println("cleared ${ordinary.size - falseHits}/${ordinary.size} ordinary names")

    // Hidden networks must not be a detection on their own.
    check(DroneSsids.match(null) == null, "a null name is not a detection")
    check(DroneSsids.match("") == null, "a blank name (hidden network) is not a detection")
    check(DroneSsids.match("   ") == null, "whitespace is not a detection")

    println(
        if (failures == 0) "\nALL NAME MATCH TESTS PASSED" else "\n$failures TEST(S) FAILED",
    )
    if (failures > 0) kotlin.system.exitProcess(1)
}
