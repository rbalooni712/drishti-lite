package com.drishti.lite.ui

import android.content.Context
import com.drishti.lite.core.VideoWatch

/**
 * Everything the operator can adjust on the live FPV feed.
 *
 * Three groups, by what changing one costs:
 *
 *  - **Restart**: channel, colour on/off and the forced standard. The decoder
 *    is built around these, so changing one re-opens the stream (a second or
 *    so of picture).
 *  - **Live decoder**: comb filter, smooth lines, carrier shift. These reach
 *    the decoder within a line of video, no restart.
 *  - **Display**: brightness, contrast, saturation, zoom, invert. Applied as a
 *    colour matrix when the frame is drawn, so they cost nothing at all and
 *    can be dragged while the picture runs.
 *
 * Defaults are what the decoder does untouched, so opening the panel and
 * changing nothing changes nothing.
 */
data class FeedTuning(
    val channelMHz: Double = 0.0,
    val lnaGain: Int = 24,
    val vgaGain: Int = 24,
    val biasTee: Boolean = false,

    // ---- decoder, needs a restart -----------------------------------------
    /** Decode colour. Off gives the luminance picture for less CPU. */
    val colour: Boolean = true,
    /** 0 auto, 1 NTSC, 2 PAL. Auto reads it from the signal and is usually right. */
    val stdForce: Int = 0,

    // ---- decoder, live -----------------------------------------------------
    /** Comb filter: keeps fine detail with no rainbow fringing, costs more CPU. */
    val comb: Boolean = false,
    /** Interpolate between field lines instead of doubling them. */
    val smoothLines: Boolean = true,
    /** Track the carrier offset from the signal; off hands it to [shiftKHz]. */
    val autoShift: Boolean = true,
    /** Manual carrier trim in kHz, used only when [autoShift] is off. */
    val shiftKHz: Float = 0f,

    // ---- display -----------------------------------------------------------
    /** -1.0 .. +1.0 */
    val brightness: Float = 0f,
    /** 0.3 .. 3.0, around mid-grey. */
    val contrast: Float = 1f,
    /** 0 grey .. 2 oversaturated. */
    val saturation: Float = 1f,
    /** 1.0 .. 2.5, centre crop and magnify. */
    val zoom: Float = 1f,
    /** For receivers that deliver an inverted picture. */
    val invert: Boolean = false,
) {
    companion object {
        /** HackRF LNA (IF) gain is 0..40 dB in 8 dB steps. */
        val LNA_STEPS: List<Int> = listOf(0, 8, 16, 24, 32, 40)

        /** HackRF VGA (baseband) gain is 0..62 dB in 2 dB steps. */
        const val VGA_MIN = 0
        const val VGA_MAX = 62
        const val VGA_STEP = 2

        /** How far the manual carrier trim reaches either way. */
        const val SHIFT_KHZ_RANGE = 1500f

        val STANDARDS: List<Pair<Int, String>> =
            listOf(0 to "Auto", 1 to "NTSC", 2 to "PAL")

        private const val PREFS = "drishti_feed_tuning"

        fun load(
            context: Context,
            channelMHz: Double,
            lnaGain: Int,
            vgaGain: Int,
            biasTee: Boolean,
        ): FeedTuning {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return FeedTuning(
                channelMHz = channelMHz,
                lnaGain = p.getInt("lna", lnaGain),
                vgaGain = p.getInt("vga", vgaGain),
                biasTee = p.getBoolean("bias", biasTee),
                colour = p.getBoolean("colour", true),
                stdForce = p.getInt("std", 0),
                comb = p.getBoolean("comb", false),
                smoothLines = p.getBoolean("smooth_lines", true),
                autoShift = p.getBoolean("auto_shift", true),
                shiftKHz = p.getFloat("shift_khz", 0f),
                brightness = p.getFloat("bright", 0f),
                contrast = p.getFloat("contrast", 1f),
                saturation = p.getFloat("saturation", 1f),
                zoom = p.getFloat("zoom", 1f),
                invert = p.getBoolean("invert", false),
            )
        }
    }

    fun save(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt("lna", lnaGain)
            .putInt("vga", vgaGain)
            .putBoolean("bias", biasTee)
            .putBoolean("colour", colour)
            .putInt("std", stdForce)
            .putBoolean("comb", comb)
            .putBoolean("smooth_lines", smoothLines)
            .putBoolean("auto_shift", autoShift)
            .putFloat("shift_khz", shiftKHz)
            .putFloat("bright", brightness)
            .putFloat("contrast", contrast)
            .putFloat("saturation", saturation)
            .putFloat("zoom", zoom)
            .putBoolean("invert", invert)
            .apply()
    }

    /** Re-open the stream: the decoder is built around these. */
    fun needsRestart(other: FeedTuning): Boolean =
        channelMHz != other.channelMHz || colour != other.colour || stdForce != other.stdForce

    /** Gains and bias-tee, which the radio takes without a restart. */
    fun needsRadioPush(other: FeedTuning): Boolean =
        lnaGain != other.lnaGain || vgaGain != other.vgaGain || biasTee != other.biasTee

    /** Comb and smooth lines, which the decoder takes within a line. */
    fun needsPicturePush(other: FeedTuning): Boolean =
        comb != other.comb || smoothLines != other.smoothLines

    /** Carrier offset, likewise live. */
    fun needsShiftPush(other: FeedTuning): Boolean =
        autoShift != other.autoShift || shiftKHz != other.shiftKHz

    /** What VideoWatch needs to construct the decoder. */
    fun colourOpts(): VideoWatch.ColourOpts = VideoWatch.ColourOpts(
        stdForce = stdForce,
        colour = colour,
        comb = comb,
        smoothLines = smoothLines,
    )

    val standardLabel: String
        get() = STANDARDS.firstOrNull { it.first == stdForce }?.second ?: "Auto"

    val display: DisplayOpts
        get() = DisplayOpts(brightness, contrast, saturation, zoom, invert)

    fun resetDisplay(): FeedTuning =
        copy(brightness = 0f, contrast = 1f, saturation = 1f, zoom = 1f, invert = false)
}

/**
 * The draw-time half of [FeedTuning].
 *
 * Kept separate so the colour matrix is rebuilt only when one of these moves,
 * and not on every frame. Brightness, contrast, saturation and invert all fold
 * into a single 4x5 matrix, which the GPU applies while drawing - a 720x576
 * frame arriving fifty times a second leaves no room to touch pixels in Kotlin.
 */
data class DisplayOpts(
    val brightness: Float,
    val contrast: Float,
    val saturation: Float,
    val zoom: Float,
    val invert: Boolean,
) {
    /**
     * Row-major 4x5 colour matrix: saturation, then contrast about mid-grey,
     * then brightness, with invert folded in as a negative scale and an offset.
     */
    fun colorMatrix(): FloatArray {
        val s = saturation.coerceIn(0f, 2f)
        // Rec. 601 luma weights, the same ones the decoder's own conversion uses.
        val lr = 0.299f * (1f - s)
        val lg = 0.587f * (1f - s)
        val lb = 0.114f * (1f - s)

        var c = contrast.coerceIn(0.1f, 4f)
        var off = (0.5f - 0.5f * c + brightness.coerceIn(-1f, 1f)) * 255f
        if (invert) {
            c = -c
            off = 255f - off
        }

        return floatArrayOf(
            (lr + s) * c, lg * c, lb * c, 0f, off,
            lr * c, (lg + s) * c, lb * c, 0f, off,
            lr * c, lg * c, (lb + s) * c, 0f, off,
            0f, 0f, 0f, 1f, 0f,
        )
    }

    val isIdentity: Boolean
        get() = brightness == 0f && contrast == 1f && saturation == 1f &&
            zoom == 1f && !invert
}
