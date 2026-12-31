// DRISHTI LITE - colour analog FPV video.
//
// video_demod.h decodes luminance only: FM discriminator, sync slicer, one
// byte per pixel. Colour rides a 3.58 MHz (NTSC) or 4.43 MHz (PAL) subcarrier
// and needs its own quadrature demodulator locked to the colour burst, plus a
// comb or notch to keep it out of the brightness. That is a large piece of DSP
// and it already exists, tested, in gilankpam/kepyur.
//
// So this is a thin owner around kp::FrontEnd. The pipeline and the thread
// split are taken from sumir47/Fpv_viewer's kepyur_jni.cpp, which runs it on
// a phone already:
//
//   USB thread  -> feedIq()  : int8 IQ -> complex float, DC removed -> iqRing
//   demod thread: iqRing     -> carrier-offset tracking -> FrontEnd::demod    -> discRing
//   decode thread: discRing  -> FrontEnd::decode -> onFrame() -> RGBA framebuffer
//
// feedIq() never blocks and never allocates after start(), so the libhackrf
// callback is not held up; if the decoder falls behind, samples are dropped
// and counted rather than back-pressured onto USB.
//
// LICENCE: kepyur is GPL-2.0. Its sources are fetched by
// app/src/main/cpp/fetch-kepyur.sh and are NOT vendored into this repository.
// When DRISHTI_WITH_KEPYUR is not defined this file compiles to a stub that
// reports colour as unavailable, and the monochrome VideoDemod path is
// unaffected. Shipping a build with colour enabled puts the whole binary under
// GPL-2.0.

#ifndef DRISHTI_COLOUR_VIDEO_H_
#define DRISHTI_COLOUR_VIDEO_H_

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <memory>

namespace drishti {

/** What the operator can change about the picture while it is running. */
struct ColourVideoOpts {
    /** 0 auto, 1 NTSC, 2 PAL. */
    int stdForce = 0;
    /** Decode colour; falls back to grey by itself when there is no usable burst. */
    bool colour = true;
    /** Comb filter: sharper, no rainbow fringing, costs more CPU. */
    bool comb = false;
    /** Interpolate between field lines instead of doubling them. */
    bool smoothLines = true;
};

/** Everything the UI shows about decoder health. Read under no lock. */
struct ColourVideoStats {
    uint64_t frames = 0;
    uint64_t droppedSamples = 0;
    bool locked = false;
    bool colour = false;
    /** 1 NTSC, 2 PAL, 0 not yet decided. */
    int standard = 0;
    /** Fraction of lines that found their own sync over the last ~2 fields. */
    float lockFraction = 0.0f;
    double lineUs = 0.0;
    /** Sync depth over sync noise; 0 when not known. */
    float syncSnr = 0.0f;
    /** Carrier offset the tracker has settled on, Hz. */
    double shiftHz = 0.0;
    /** Input level in ADC counts RMS, and the fraction of samples at the rails. */
    double rmsCounts = 0.0;
    double clipFraction = 0.0;
    int width = 0;
    int height = 0;
};

/**
 * Colour decoder for one radio.
 *
 * Not copyable, and not safe to start() or stop() from two threads at once;
 * feedIq(), frame() and stats() may each run on their own thread, which is how
 * Engine uses them (USB thread feeds, JNI thread reads).
 */
class ColourVideo {
public:
    ColourVideo();
    ~ColourVideo();
    ColourVideo(const ColourVideo&) = delete;
    ColourVideo& operator=(const ColourVideo&) = delete;

    /** True when this build has the kepyur decoder compiled in. */
    static bool available();

    /**
     * Largest frame kepyur emits: 720 x 576 (PAL) at 4 bytes a pixel. NTSC is
     * 720 x 484. The UI allocates one buffer of this size and reads the actual
     * dimensions from stats().
     */
    static constexpr int kMaxWidth = 720;
    static constexpr int kMaxHeight = 576;
    static constexpr size_t kMaxFrameBytes =
        static_cast<size_t>(kMaxWidth) * kMaxHeight * 4;

    /**
     * kepyur's front end accepts 20 MS/s, or 40 MS/s which it halfbands down.
     * A HackRF tops out at 20, so that is the only usable rate - which is why
     * colour needs the sweep stopped: 20 MS/s is 40 MB/s and leaves nothing of
     * a phone's USB 2 port for a second radio.
     */
    static constexpr uint32_t kRequiredRateHz = 20000000U;

    /**
     * Start decoding at [sampleRateHz]. Returns false when this build has no
     * decoder, or the rate is one kepyur will not take.
     */
    bool start(double sampleRateHz, const ColourVideoOpts& opts);

    /** Stop and join the worker threads. Safe to call when not running. */
    void stop();

    bool running() const { return running_.load(std::memory_order_acquire); }

    /** Push raw interleaved int8 IQ. Called on the USB thread; never blocks. */
    void feedIq(const int8_t* iq, int byteLen);

    /**
     * Copy the newest complete picture into [out].
     *
     * Returns false when nothing new has arrived since [lastSeq], so the caller
     * can skip the copy and keep its previous bitmap. On success [lastSeq] is
     * advanced and the frame's real size is written to [width]/[height].
     */
    bool frame(uint8_t* out, size_t capacity, uint64_t* lastSeq, int* width, int* height);

    ColourVideoStats stats() const;

    /**
     * Carrier offset. With [autoMode] the tracker measures the offset from the
     * stream itself every couple of seconds; without it, [shiftHz] is used as
     * given, which is the manual fine tune.
     */
    void setShift(double shiftHz, bool autoMode);

    /** Comb and smooth-lines take effect within a line; no restart. */
    void setPicture(bool comb, bool smoothLines);

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
    std::atomic<bool> running_{false};
};

}  // namespace drishti

#endif  // DRISHTI_COLOUR_VIDEO_H_
