package com.drishti.lite.ui

import kotlin.math.abs

/**
 * Published analog FPV channel plans, in MHz.
 *
 * Analog video transmitters sit on these fixed frequencies, which is what lets the
 * feed window label a detection as "R8" and lets the operator pick a channel by name
 * instead of typing a frequency.
 *
 * Ported from sumir47/Fpv_viewer (fpvv/channels.py, android_app Channels.java).
 */
object FpvChannels {

    data class Channel(
        val name: String,
        val band: String,
        val bandName: String,
        val mhz: Double,
    )

    /** Band code -> display name + the eight channel frequencies, in channel order. */
    val BANDS: List<Triple<String, String, List<Int>>> = listOf(
        Triple("A", "Band A", listOf(5865, 5845, 5825, 5805, 5785, 5765, 5745, 5725)),
        Triple("B", "Band B", listOf(5733, 5752, 5771, 5790, 5809, 5828, 5847, 5866)),
        Triple("E", "Band E", listOf(5705, 5685, 5665, 5645, 5885, 5905, 5925, 5945)),
        Triple("F", "Fatshark / Airwave", listOf(5740, 5760, 5780, 5800, 5820, 5840, 5860, 5880)),
        Triple("R", "Raceband", listOf(5658, 5695, 5732, 5769, 5806, 5843, 5880, 5917)),
        Triple("L", "Low race", listOf(5362, 5399, 5436, 5473, 5510, 5547, 5584, 5621)),
    )

    val BAND_CODES: List<String> = BANDS.map { it.first }

    /** Every named channel, sorted by frequency then name. */
    val ALL: List<Channel> = BANDS
        .flatMap { (code, bandName, freqs) ->
            freqs.mapIndexed { i, mhz -> Channel("$code${i + 1}", code, bandName, mhz.toDouble()) }
        }
        .sortedWith(compareBy({ it.mhz }, { it.name }))

    fun forBand(code: String): List<Channel> =
        ALL.filter { it.band == code }.sortedBy { it.name }

    fun bandName(code: String): String =
        BANDS.firstOrNull { it.first == code }?.second ?: code

    /**
     * The closest named channel, or null when nothing sits within [maxDistanceMHz].
     *
     * Several bands share a frequency (5880 is both F8 and R7); the lowest distance wins
     * and ties fall to the first by frequency order. The frequency is what matters for
     * tuning, the name is only a label.
     */
    fun nearest(freqMHz: Double, maxDistanceMHz: Double = 4.0): Channel? =
        ALL.filter { abs(it.mhz - freqMHz) <= maxDistanceMHz }
            .minByOrNull { abs(it.mhz - freqMHz) }
}
