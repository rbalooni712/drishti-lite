package com.drishti.lite.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Watch an analog FPV video channel on one radio while the other keeps
 * sweeping.
 *
 * [start] - the monochrome path - requires two HackRFs. With one, tuning away
 * to look at a picture means no detection at all for as long as you look,
 * which is the wrong trade for a detection system, so it refuses to start
 * rather than silently blinding the sweep.
 *
 * Its sample rate is 8 Msps, not 20. Fixed-tune capture has no retune gaps, so
 * 20 Msps is a solid 40 MB/s, and the other radio's sweep needs roughly
 * 6.5 MB/s of the same USB 2 port. 8 Msps is 16 MB/s, which fits with room to
 * spare, and 8 MHz is enough for an analog FPV carrier.
 *
 * [startColour] has no such room: kepyur takes 20 Msps or nothing, so a colour
 * feed spends the entire port. It runs with one radio or two, but in both
 * cases detection pays - outright with one, by starvation with two. Whether
 * that trade is allowed is ScanController's decision, not this class's.
 */
class VideoWatch(private val scope: CoroutineScope) {

    data class State(
        val active: Boolean = false,
        val channelMHz: Double = 0.0,
        val locked: Boolean = false,
        val frames: Int = 0,
        val lineUs: Double = 0.0,
        val width: Int = 0,
        val height: Int = 0,
        val note: String? = null,
        // ---- colour mode ---------------------------------------------------
        /** True when the kepyur decoder is running instead of the mono one. */
        val colourMode: Boolean = false,
        /**
         * The newest complete picture, already converted, or null before the
         * first frame. Both modes publish this: colour from the decoder's RGBA,
         * monochrome from expanded luminance.
         *
         * Both used to hand the UI a raw buffer to convert itself - the RGBA
         * one for colour, a luminance ByteArray for mono. That put a native
         * write on the poll thread and the pixel work on the Compose thread
         * over one shared buffer with nothing between them, so a drawn frame
         * could be the top of one picture and the bottom of the next. The
         * conversion now happens on the poll thread, into one of two
         * alternating bitmaps, and only a finished one is published - so this
         * may be drawn as it is.
         */
        val picture: android.graphics.Bitmap? = null,
        /** Bumped on every new [picture]; key the draw wrapper on it. */
        val pictureSeq: Long = 0,
        /** The decoder is recovering colour, not just luminance. */
        val colour: Boolean = false,
        /** 1 NTSC, 2 PAL, 0 not yet decided. */
        val standard: Int = 0,
        /** Fraction of lines that found their own sync over the last ~2 fields. */
        val lockFraction: Float = 0f,
        /** Sync depth over sync noise; 0 when not known. */
        val snr: Float = 0f,
        /** Carrier offset currently applied, Hz. */
        val shiftHz: Double = 0.0,
        /** Input level in ADC counts RMS, and the fraction of samples at the rails. */
        val rms: Double = 0.0,
        val clipFraction: Double = 0.0,
        /** Samples the decoder could not keep up with. */
        val dropped: Long = 0,
    ) {
        /** "NTSC", "PAL", or null before the decoder has decided. */
        val standardName: String?
            get() = when (standard) {
                1 -> "NTSC"
                2 -> "PAL"
                else -> null
            }

        // Hand-written: the picture is compared by identity, not contents, and
        // a generated equals over a Bitmap reference would make every poll look
        // like a change to StateFlow.
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is State) return false
            return active == other.active && channelMHz == other.channelMHz &&
                locked == other.locked && frames == other.frames &&
                lineUs == other.lineUs && note == other.note &&
                width == other.width && height == other.height &&
                // The colour readout moves independently of the frame counter -
                // a signal can hold its picture and gain or lose colour - so the
                // UI has to see these change too.
                colourMode == other.colourMode && colour == other.colour &&
                standard == other.standard && lockFraction == other.lockFraction &&
                snr == other.snr && shiftHz == other.shiftHz &&
                rms == other.rms && clipFraction == other.clipFraction &&
                dropped == other.dropped &&
                // Identity, not contents: the bitmap is swapped for a different
                // object on every frame, and pictureSeq moves with it.
                pictureSeq == other.pictureSeq && picture === other.picture
        }

        // Kept in step with equals: every field compared above is folded in
        // here, or two states that differ would be able to share a hash.
        override fun hashCode(): Int {
            var h = active.hashCode()
            h = 31 * h + channelMHz.hashCode()
            h = 31 * h + frames
            h = 31 * h + locked.hashCode()
            h = 31 * h + lineUs.hashCode()
            h = 31 * h + (note?.hashCode() ?: 0)
            h = 31 * h + width
            h = 31 * h + height
            h = 31 * h + colourMode.hashCode()
            h = 31 * h + colour.hashCode()
            h = 31 * h + standard
            h = 31 * h + lockFraction.hashCode()
            h = 31 * h + snr.hashCode()
            h = 31 * h + shiftHz.hashCode()
            h = 31 * h + rms.hashCode()
            h = 31 * h + clipFraction.hashCode()
            h = 31 * h + dropped.hashCode()
            h = 31 * h + pictureSeq.hashCode()
            return h
        }
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private var job: Job? = null
    private var dev = -1

    /** The radio decoding video right now, or -1. The dwell scheduler leaves it alone. */
    val busyDev: Int get() = if (state.value.active) dev else -1

    /**
     * Point [dev] at [channelMHz] and start decoding.
     *
     * Returns a reason string when it will not start, or null on success.
     */
    fun start(dev: Int, channelMHz: Double, lnaGain: Int, vgaGain: Int, sampleRateHz: Int = DEFAULT_RATE_HZ): String? {
        stop()
        this.dev = dev
        val hz = (channelMHz * 1e6).toLong()
        val r = NativeBridge.nativeStartVideo(dev, hz, sampleRateHz, lnaGain, vgaGain)
        if (r != 0) return "Could not tune radio $dev: ${NativeBridge.nativeErrorName(r)}"

        val w = NativeBridge.nativeVideoWidth()
        val h = NativeBridge.nativeVideoHeight()
        val buf = ByteArray(w * h)
        // Expanded luminance, reused. 360x288 is 103k pixels, and this used to
        // be built fresh in the UI on every frame along with a new Bitmap.
        val argb = IntArray(w * h)
        val stats = LongArray(3)
        _state.value = State(
            active = true, channelMHz = channelMHz, width = w, height = h,
            note = "Searching for sync on %.1f MHz".format(java.util.Locale.US, channelMHz),
        )
        job = scope.launch(Dispatchers.Default) {
            // Same double buffering as the colour path, for the same reason.
            val slots = FrameSlots { pw, ph ->
                android.graphics.Bitmap.createBitmap(
                    pw, ph, android.graphics.Bitmap.Config.ARGB_8888,
                )
            }
            var picture: android.graphics.Bitmap? = null
            var pictureSeq = 0L
            var lastFrames = -1
            while (isActive) {
                delay(POLL_MS)
                NativeBridge.nativeVideoStats(dev, stats)
                val frames = stats[0].toInt()
                val locked = stats[1] == 1L
                val lineUs = stats[2] / 1000.0
                val fresh = frames != lastFrames && NativeBridge.nativeVideoFrame(dev, buf)
                if (fresh) {
                    lastFrames = frames
                    // 8-bit luminance to opaque grey, on this thread.
                    for (i in argb.indices) {
                        val l = buf[i].toInt() and 0xFF
                        argb[i] = (0xFF shl 24) or (l shl 16) or (l shl 8) or l
                    }
                    val target = slots.next(w, h)
                    target.setPixels(argb, 0, w, 0, 0, w, h)
                    picture = target
                    pictureSeq++
                }
                _state.value = State(
                    active = true,
                    channelMHz = channelMHz,
                    locked = locked,
                    frames = frames,
                    lineUs = lineUs,
                    picture = picture,
                    pictureSeq = pictureSeq,
                    width = w,
                    height = h,
                    note = when {
                        frames > 0 -> null
                        locked -> "Sync locked (%.1f us lines) - building the picture".format(java.util.Locale.US, lineUs)
                        else -> "No video sync here. Wrong channel, or the transmitter is digital."
                    },
                )
            }
        }
        return null
    }

    /**
     * Point [dev] at [channelMHz] and decode it in colour.
     *
     * Unlike [start] this fixes the sample rate at 20 Msps, because that is the
     * only rate kepyur's front end takes. 20 Msps is 40 MB/s and leaves nothing
     * of a phone's USB 2 port for anything else, so the radio running this
     * cannot sweep: with one HackRF, detection is paused for as long as the
     * picture is up, and ScanController is what decides whether that is allowed.
     *
     * Returns a reason string when it will not start, or null on success.
     */
    fun startColour(
        dev: Int,
        channelMHz: Double,
        lnaGain: Int,
        vgaGain: Int,
        opts: ColourOpts = ColourOpts(),
    ): String? {
        stop()
        if (!NativeBridge.nativeColourAvailable()) {
            return "This build has no colour decoder. Run app/src/main/cpp/fetch-kepyur.sh and rebuild."
        }
        this.dev = dev
        val hz = (channelMHz * 1e6).toLong()
        val r = NativeBridge.nativeStartColourVideo(
            dev, hz, lnaGain, vgaGain, opts.stdForce, opts.colour, opts.comb, opts.smoothLines,
        )
        if (r != 0) return "Could not tune radio $dev: ${NativeBridge.nativeErrorName(r)}"

        val maxW = NativeBridge.nativeColourMaxWidth()
        val maxH = NativeBridge.nativeColourMaxHeight()
        // Staging only, and now touched by this coroutine alone: the decoder
        // writes into it through JNI and the copy into the bitmap happens a few
        // lines later on this same thread, so a 1.66 MB PAL frame still never
        // goes through the Java heap and nothing else can observe it mid-write.
        val rgba = java.nio.ByteBuffer.allocateDirect(maxW * maxH * 4)
        val frameSeq = LongArray(2)
        val stats = LongArray(NativeBridge.COLOUR_STAT_FIELDS)

        _state.value = State(
            active = true, channelMHz = channelMHz, colourMode = true,
            note = "Searching for sync on %.1f MHz".format(java.util.Locale.US, channelMHz),
        )
        job = scope.launch(Dispatchers.Default) {
            // Two bitmaps, alternated by FrameSlots. The UI draws the one that
            // was last published while this thread fills the other, so a frame
            // is never read while it is being written. They are local to the
            // coroutine and are never recycled: the UI may still be drawing the
            // last one when stop() cancels, and recycling it underneath would
            // take the screen down with it. Letting them be collected costs one
            // GC pass.
            val slots = FrameSlots { pw, ph ->
                android.graphics.Bitmap.createBitmap(
                    pw, ph, android.graphics.Bitmap.Config.ARGB_8888,
                )
            }
            var picture: android.graphics.Bitmap? = null
            var pictureSeq = 0L
            var w = 0
            var h = 0
            var seen = 0
            while (isActive) {
                delay(POLL_MS)
                val newW = NativeBridge.nativeColourFrame(dev, rgba, frameSeq)
                if (newW > 0) {
                    w = newW
                    h = frameSeq[1].toInt()
                    if (w > 0 && h > 0) {
                        val target = slots.next(w, h)
                        // kepyur writes R, G, B, 0xFF per pixel, which is
                        // exactly ARGB_8888's byte order in memory, so this is
                        // a straight memcpy with no per-pixel work in Kotlin -
                        // which a 720x576 frame fifty times a second needs.
                        rgba.rewind()
                        rgba.limit(w * h * 4)
                        target.copyPixelsFromBuffer(rgba)
                        // clear(), not rewind(): this puts the limit back to
                        // capacity. Leaving it short would cap every later
                        // frame at the first frame's size, so a switch from
                        // NTSC up to PAL would never fill.
                        rgba.clear()
                        picture = target
                        pictureSeq++
                    }
                }
                NativeBridge.nativeColourStats(dev, stats)
                val frames = stats[0].toInt()
                val locked = stats[1] == 1L
                val colour = stats[2] == 1L
                if (frames > 0) seen = frames
                _state.value = State(
                    active = true,
                    channelMHz = channelMHz,
                    locked = locked,
                    frames = seen,
                    lineUs = stats[5] / 1000.0,
                    width = w,
                    height = h,
                    colourMode = true,
                    picture = picture,
                    pictureSeq = pictureSeq,
                    colour = colour,
                    standard = stats[3].toInt(),
                    lockFraction = stats[4] / 1000f,
                    snr = stats[6] / 100f,
                    shiftHz = stats[7].toDouble(),
                    rms = stats[8] / 100.0,
                    clipFraction = stats[9] / 1_000_000.0,
                    dropped = stats[12],
                    note = when {
                        seen > 0 -> null
                        locked -> "Sync locked - building the picture"
                        else -> "No video sync here. Wrong channel, or the transmitter is digital."
                    },
                )
            }
        }
        return null
    }

    /** Live colour controls. Applied without restarting the stream. */
    fun setShift(shiftHz: Double, autoMode: Boolean) {
        if (dev >= 0) runCatching { NativeBridge.nativeSetColourShift(dev, shiftHz, autoMode) }
    }

    fun setPicture(comb: Boolean, smoothLines: Boolean) {
        if (dev >= 0) runCatching { NativeBridge.nativeSetColourPicture(dev, comb, smoothLines) }
    }

    fun stop() {
        job?.cancel()
        job = null
        if (dev >= 0) runCatching { NativeBridge.nativeStop(dev) }
        dev = -1
        _state.value = State()
    }

    /** Decoder settings that need a restart to change. */
    data class ColourOpts(
        /** 0 auto, 1 NTSC, 2 PAL. */
        val stdForce: Int = 0,
        val colour: Boolean = true,
        val comb: Boolean = false,
        val smoothLines: Boolean = true,
    )

    companion object {
        /** 8 Msps: 16 MB/s, which fits alongside the other radio's sweep. */
        const val DEFAULT_RATE_HZ = 8_000_000

        private const val POLL_MS = 60L
    }
}
