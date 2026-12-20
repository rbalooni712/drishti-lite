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
 * Requires two HackRFs. With one, tuning away to look at a picture means no
 * detection at all for as long as you look, which is the wrong trade for a
 * detection system - so this refuses to start rather than silently blinding
 * the sweep.
 *
 * Sample rate is 8 Msps by default, not 20. Fixed-tune capture has no retune
 * gaps, so 20 Msps is a solid 40 MB/s, and the other radio's sweep needs
 * roughly 6.5 MB/s of the same USB 2 port. 8 Msps is 16 MB/s, which fits with
 * room to spare, and 8 MHz is enough for an analog FPV carrier.
 */
class VideoWatch(private val scope: CoroutineScope) {

    data class State(
        val active: Boolean = false,
        val channelMHz: Double = 0.0,
        val locked: Boolean = false,
        val frames: Int = 0,
        val lineUs: Double = 0.0,
        /** Luminance, width*height, or null before the first frame. */
        val pixels: ByteArray? = null,
        val width: Int = 0,
        val height: Int = 0,
        val note: String? = null,
    ) {
        // ByteArray in a data class needs these or equality is by reference,
        // which would make every poll look like a change to StateFlow.
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is State) return false
            return active == other.active && channelMHz == other.channelMHz &&
                locked == other.locked && frames == other.frames &&
                lineUs == other.lineUs && note == other.note &&
                width == other.width && height == other.height
        }

        override fun hashCode(): Int {
            var h = active.hashCode()
            h = 31 * h + channelMHz.hashCode()
            h = 31 * h + frames
            h = 31 * h + locked.hashCode()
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
        val stats = LongArray(3)
        _state.value = State(
            active = true, channelMHz = channelMHz, width = w, height = h,
            note = "Searching for sync on %.1f MHz".format(java.util.Locale.US, channelMHz),
        )
        job = scope.launch(Dispatchers.Default) {
            var lastFrames = -1
            while (isActive) {
                delay(POLL_MS)
                NativeBridge.nativeVideoStats(dev, stats)
                val frames = stats[0].toInt()
                val locked = stats[1] == 1L
                val lineUs = stats[2] / 1000.0
                val fresh = frames != lastFrames && NativeBridge.nativeVideoFrame(dev, buf)
                if (fresh) lastFrames = frames
                _state.value = State(
                    active = true,
                    channelMHz = channelMHz,
                    locked = locked,
                    frames = frames,
                    lineUs = lineUs,
                    pixels = if (frames > 0) buf else null,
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

    fun stop() {
        job?.cancel()
        job = null
        if (dev >= 0) runCatching { NativeBridge.nativeStop(dev) }
        dev = -1
        _state.value = State()
    }

    companion object {
        /** 8 Msps: 16 MB/s, which fits alongside the other radio's sweep. */
        const val DEFAULT_RATE_HZ = 8_000_000

        private const val POLL_MS = 60L
    }
}
