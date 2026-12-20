package com.drishti.lite.core

/** Frequency bands DRISHTI LITE can scan. Sweep ranges are whole 20 MHz steps. */
enum class Band(
    val label: String,
    val shortLabel: String,
    val sweepMinMHz: Int,
    val sweepMaxMHz: Int,
    val displayMinHz: Double,
    val displayMaxHz: Double,
    /**
     * Wi-Fi channel centres (MHz). A wideband signal sitting on one of these is
     * far more likely to be Wi-Fi than a drone, so it is scored down.
     * The 2.4 GHz list MUST be complete: a missing channel makes ordinary Wi-Fi
     * look like an unknown off-grid signal and triggers false warnings.
     */
    val wifiCentersMHz: DoubleArray,
    /**
     * The three non-overlapping channels that nearly every access point uses.
     * A CONTINUOUS wideband signal sitting here is most likely a busy AP; one
     * away from them is more interesting.
     */
    val commonWifiCentersMHz: DoubleArray,
    /**
     * Analog FPV video channel centres (MHz). A continuous signal centred on
     * one of these is strong evidence of a drone video transmitter.
     */
    val fpvCentersMHz: DoubleArray,
    val tickMHz: Int,
) {
    B24(
        "2.4 GHz", "2.4",
        2400, 2500, 2400.0e6, 2483.5e6,
        // Channels 1-13, 5 MHz apart, plus channel 14.
        doubleArrayOf(
            2412.0, 2417.0, 2422.0, 2427.0, 2432.0, 2437.0, 2442.0,
            2447.0, 2452.0, 2457.0, 2462.0, 2467.0, 2472.0, 2484.0,
        ),
        doubleArrayOf(2412.0, 2437.0, 2462.0),
        doubleArrayOf(),
        10,
    ),
    B58(
        "5.8 GHz", "5.8",
        // 5645-5945 MHz, because that is where analog FPV actually lives.
        // The old 5720-5880 window missed Raceband 1 and 2 (5658, 5695),
        // Raceband 8 (5917) and the whole of band E - and Raceband is the
        // band most FPV gear ships on. A transmitter outside the sweep can
        // never be detected, however good the classifier is.
        5645, 5945, 5650.0e6, 5940.0e6,
        // Wi-Fi: U-NII-3 / ISM plus the U-NII-2C DFS channels that now fall
        // inside the widened sweep, so a DFS access point is not read as a
        // drone. Nothing is invented above 5875, where Wi-Fi is not expected.
        doubleArrayOf(
            5745.0, 5765.0, 5785.0, 5805.0, 5825.0, 5845.0, 5865.0, // 20 MHz U-NII-3
            5755.0, 5795.0, 5835.0,                                 // 40 MHz
            5775.0, 5855.0,                                         // 80 MHz
            5660.0, 5680.0, 5700.0,                                 // 20 MHz U-NII-2C
            5670.0, 5710.0,                                         // 40 MHz
            5690.0,                                                 // 80 MHz
        ),
        doubleArrayOf(5745.0, 5765.0, 5785.0, 5805.0, 5825.0, 5845.0, 5865.0),
        // Every analog FPV channel of bands A, B, E, F (Fatshark) and R
        // (Raceband). 39 channels; at +/-3.5 MHz they cover 67% of the band,
        // so sitting on one is still real evidence rather than a given.
        doubleArrayOf(
            5725.0, 5745.0, 5765.0, 5785.0, 5805.0, 5825.0, 5845.0, 5865.0, // A
            5733.0, 5752.0, 5771.0, 5790.0, 5809.0, 5828.0, 5847.0, 5866.0, // B
            5645.0, 5665.0, 5685.0, 5705.0, 5885.0, 5905.0, 5925.0, 5945.0, // E
            5740.0, 5760.0, 5780.0, 5800.0, 5820.0, 5840.0, 5860.0, 5880.0, // F
            5658.0, 5695.0, 5732.0, 5769.0, 5806.0, 5843.0, 5917.0,         // R
        ),
        50,
    ),
    ;

    /**
     * How tolerant to be when matching a measured signal to a channel centre.
     * Measured width is unreliable (a 20 MHz Wi-Fi burst often measures 9-16
     * MHz above the threshold), so the tolerance grows with the width.
     */
    fun wifiTolerance(bandwidthMHz: Double) = (bandwidthMHz * 0.45).coerceIn(3.0, 12.0)

    fun distanceToWifi(centerMHz: Double): Double =
        wifiCentersMHz.minOfOrNull { kotlin.math.abs(it - centerMHz) } ?: Double.MAX_VALUE

    fun distanceToCommonWifi(centerMHz: Double): Double =
        commonWifiCentersMHz.minOfOrNull { kotlin.math.abs(it - centerMHz) } ?: Double.MAX_VALUE

    fun distanceToFpv(centerMHz: Double): Double =
        fpvCentersMHz.minOfOrNull { kotlin.math.abs(it - centerMHz) } ?: Double.MAX_VALUE
}

/**
 * What the user picked on the band switch.
 *
 * One HackRF can only listen to one band at a time. The original dual-band
 * design used two receivers; with a single receiver and one wideband antenna,
 * AUTO alternates between the bands so both are covered, at the cost of
 * possibly missing a transmission that happens while the other band is live.
 */
enum class BandMode(val label: String) {
    B24("2.4 GHz"),
    B58("5.8 GHz"),
    AUTO("Auto"),
    ;

    /** The band this mode starts on. */
    fun startBand(): Band = if (this == B58) Band.B58 else Band.B24
}

/** A frequency range the user chose to ignore (e.g. their own Wi-Fi router). */
data class IgnoreRange(val minMHz: Double, val maxMHz: Double) {
    fun contains(mhz: Double) = mhz in minMHz..maxMHz
}

data class ScanSettings(
    /** Which band switch position the user selected. */
    val bandMode: BandMode = BandMode.AUTO,
    /** Seconds to dwell on each band before switching, in AUTO mode. */
    val autoDwellSeconds: Int = 8,
    /**
     * Keep the receiver out of overload without the user touching anything.
     * A nearby Wi-Fi access point can reach -20 dBm, and hand-set gains can
     * saturate the whole band; this backs the gain off automatically.
     */
    val autoGain: Boolean = true,
    /** HackRF IF ("LNA") gain 0-40 dB, 8 dB steps. */
    val lnaGain: Int = 16,
    /** HackRF baseband ("VGA") gain 0-62 dB, 2 dB steps. */
    val vgaGain: Int = 20,
    /** 3.3 V on the antenna port. ONLY with an LNA that accepts bias-tee power. */
    val biasTee: Boolean = false,
    /**
     * dB a signal must stand above the learned noise floor to count as a hit.
     * The average and the peak-hold spectrum are each compared against their
     * OWN floor, so this is a true signal-to-noise margin for both.
     */
    val thresholdDb: Float = 10f,
    /** UI frames (~20/s) a signal must persist before it is confirmed. */
    val persistFrames: Int = 8,
    /** Hide the technical controls and show only what a field user needs. */
    val simpleMode: Boolean = true,
    /**
     * Whether the Remote ID engine listens at all.
     *
     * Turning it off stops every Bluetooth and Wi-Fi scan. It is the one
     * control that isolates the radios from the sweep, so if the phone ever
     * struggles this says in one step whether the cause is here.
     */
    val remoteIdEnabled: Boolean = true,
    /**
     * With two radios: true means radio 0 carries the 2.4 GHz antenna and
     * radio 1 the 5.8. Nothing over USB reveals which antenna is on which,
     * so this is the operator's answer, remembered. See swapBands().
     */
    val bandAssignment: Boolean = true,
    /**
     * Serial number of the radio carrying the 2.4 GHz antenna.
     *
     * Bound to the SERIAL, not to the USB enumeration order. The order comes
     * from the device's bus path, which changes the moment the two radios are
     * plugged into different hub ports - so an assignment stored by index
     * would silently transpose the bands after an innocent re-cabling, and
     * the only symptom would be a waterfall that looked wrong.
     *
     * Empty until the operator confirms one with SWAP.
     */
    val band24Serial: String = "",
    /** FFTs per 16 KB sweep block (1-12). More = better burst capture, more CPU. */
    val fftsPerBlock: Int = 8,
    val alertSound: Boolean = true,
    val alertVibrate: Boolean = true,
    /** Keep sounding a siren until every threat is acknowledged. */
    val alertSiren: Boolean = true,
    /** Look for digital FPV video (DJI O3/O4, Walksnail, HDZero) on 5.8 GHz. */
    val digitalFpv: Boolean = true,
    /** Short looks at 1.2/1.3 GHz analog video channels (needs a suitable antenna). */
    val scan12Ghz: Boolean = true,
    /** Short looks for 868/915 MHz RC links (needs a sub-GHz antenna). */
    val scanSubGhz: Boolean = true,
    val recordSeconds: Int = 10,
    val ignored: List<IgnoreRange> = emptyList(),
)
