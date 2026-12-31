package com.drishti.lite.core

/**
 * JNI bridge to libdrishti.so (app/src/main/cpp).
 * All functions are thread-safe on the native side.
 *
 * Every call takes a device index, because the system supports two HackRFs on
 * a powered hub - one per band, so 2.4 and 5.8 GHz are watched at the same
 * time instead of AUTO alternating and leaving each blind half the time.
 * Index 0 is the first radio enumerated, 1 the second; [MAX_DEVICES] is the
 * ceiling the native side enforces.
 */
object NativeBridge {
    init {
        System.loadLibrary("drishti")
    }

    /** Radios the native layer can hold open at once. */
    const val MAX_DEVICES = 2

    external fun nativeInit(dev: Int): Int
    external fun nativeOpen(dev: Int, fd: Int): Int
    external fun nativeClose(dev: Int)
    external fun nativeIsOpen(dev: Int): Boolean
    external fun nativeInfo(dev: Int): String

    external fun nativeStartSweep(
        dev: Int,
        fMinMHz: Int,
        fMaxMHz: Int,
        lnaGain: Int,
        vgaGain: Int,
        biasTee: Boolean,
        fftsPerBlock: Int,
    ): Int

    external fun nativeStop(dev: Int): Int
    external fun nativeSetGains(dev: Int, lnaGain: Int, vgaGain: Int): Int
    external fun nativeSetBiasTee(dev: Int, on: Boolean): Int
    external fun nativeHardwareStreaming(dev: Int): Boolean

    external fun nativeBinCount(dev: Int): Int
    external fun nativeStartHz(dev: Int): Double
    external fun nativeBinHz(dev: Int): Double

    /** Returns number of sweeps aggregated into [avg]/[peak] (dB); 0 = nothing new. */
    external fun nativeGetSpectrum(dev: Int, avg: FloatArray, peak: FloatArray): Int

    /** out: bytes, sweeps, blocks, badBlocks, recBytes, streaming, replaying, recording */
    external fun nativeGetStats(dev: Int, out: LongArray)

    external fun nativeStartRecording(dev: Int, path: String, maxSeconds: Int): Int
    external fun nativeStopRecording(dev: Int): Long
    external fun nativeStartReplay(dev: Int, path: String, loop: Boolean, fftsPerBlock: Int): Int

    // ---- analog FPV video, fixed-tune capture on one radio ----------------
    //
    // A second capture mode, not a variant of the sweep: the radio sits on
    // one channel and delivers a continuous IQ stream. Only possible without
    // losing detection when a second radio is present to keep sweeping.

    external fun nativeStartVideo(dev: Int, freqHz: Long, sampleRateHz: Int, lnaGain: Int, vgaGain: Int): Int

    /** Fills [out] with width*height 8-bit luminance. False if no frame yet. */
    external fun nativeVideoFrame(dev: Int, out: ByteArray): Boolean

    /** out: frames, locked (0/1), line period in microseconds x1000 */
    external fun nativeVideoStats(dev: Int, out: LongArray)

    /** Raw IQ capture for the RC dwell; see Engine::startCapture. */
    external fun nativeStartCapture(dev: Int, freqHz: Long, sampleRateHz: Int, samples: Int, lnaGain: Int, vgaGain: Int): Int
    /** Complex samples captured so far, or -1 with no capture running. */
    external fun nativeCaptureFilled(dev: Int): Int
    /** Move a finished capture aside so the radio can sweep again while it is analysed. */
    external fun nativeTakeCapture(dev: Int): Boolean
    /** RC analysis of the last taken capture, [RC_FIELDS] doubles per emitter. Returns the count. */
    external fun nativeAnalyseCapture(dev: Int, out: DoubleArray, maxEmitters: Int): Int

    const val RC_FIELDS = 12

    /**
     * DJI DroneID over the last taken capture (15.36 Msps): one tab-separated
     * record per burst found, strongest first. See DroneIdHunter.parse.
     */
    external fun nativeAnalyseDroneId(dev: Int, maxBursts: Int): Array<String>

    /** Wideband look over the last taken capture; fills 7 fields, returns how many. */
    external fun nativeAnalyseWideband(dev: Int, rateHz: Double, out: DoubleArray): Int

    external fun nativeVideoWidth(): Int
    external fun nativeVideoHeight(): Int

    // ---- colour FPV video (kepyur decoder) --------------------------------
    //
    // The monochrome path above decodes luminance only. Colour rides a
    // 3.58 MHz (NTSC) or 4.43 MHz (PAL) subcarrier and needs its own
    // demodulator locked to the burst; app/src/main/cpp/colour_video.cpp wraps
    // gilankpam/kepyur for that.
    //
    // It is a separate capture mode because it must run at 20 Msps, which is
    // 40 MB/s - the whole of a phone's USB 2 port. The radio decoding colour
    // cannot sweep at the same time, so on a one-radio setup detection pauses
    // while the picture is up. Pictures are 720x484 (NTSC) or 720x576 (PAL).

    /** False when the build has no decoder compiled in; colour then cannot start. */
    external fun nativeColourAvailable(): Boolean

    /** Largest picture the decoder emits, for sizing the frame buffer once. */
    external fun nativeColourMaxWidth(): Int
    external fun nativeColourMaxHeight(): Int

    /** The only sample rate kepyur's front end accepts. */
    external fun nativeColourRateHz(): Int

    /** [stdForce]: 0 auto, 1 NTSC, 2 PAL. */
    external fun nativeStartColourVideo(
        dev: Int,
        freqHz: Long,
        lnaGain: Int,
        vgaGain: Int,
        stdForce: Int,
        colour: Boolean,
        comb: Boolean,
        smoothLines: Boolean,
    ): Int

    /**
     * Copy the newest picture into [buffer], which must be a direct
     * ByteBuffer of at least maxWidth*maxHeight*4 bytes.
     *
     * [seqInOut] carries the caller's last frame sequence in slot 0; on a new
     * frame it is updated and the height is written to slot 1. Returns the
     * width, or -1 when nothing has arrived since - so an unchanged picture
     * costs no copy and the caller keeps its bitmap.
     */
    external fun nativeColourFrame(dev: Int, buffer: java.nio.ByteBuffer, seqInOut: LongArray): Int

    /**
     * out: frames, locked, colour, standard, lockFraction x1000, lineUs x1000,
     * syncSnr x100, shiftHz, rmsCounts x100, clipFraction x1e6, width, height,
     * droppedSamples. [COLOUR_STAT_FIELDS] long.
     */
    external fun nativeColourStats(dev: Int, out: LongArray)

    const val COLOUR_STAT_FIELDS = 13

    /** Carrier offset: [autoMode] tracks it from the signal, else [shiftHz] is used as given. */
    external fun nativeSetColourShift(dev: Int, shiftHz: Double, autoMode: Boolean)

    /** Comb filter and smooth lines; both take effect within a line, no restart. */
    external fun nativeSetColourPicture(dev: Int, comb: Boolean, smoothLines: Boolean)

    /** Pure lookup, the same for every radio. */
    external fun nativeErrorName(code: Int): String

    /** Centre frequency of native bin [i] (same +1 offset as hackrf_sweep). */
    fun binFrequencyHz(startHz: Double, binHz: Double, i: Int): Double = startHz + (i + 1) * binHz
}
