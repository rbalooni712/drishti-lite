// DRISHTI LITE - analog FPV video demodulation.
//
// An analog FPV transmitter sends composite video as wideband FM. Recovering
// a picture is three steps, and this header is the whole of the contract:
//
//   1. FM demodulate the IQ stream to a baseband composite waveform.
//   2. Find the sync structure in that waveform - the horizontal pulse that
//      starts every line, and the vertical interval that starts every field.
//   3. Slice each line into samples and write them as a row of luminance.
//
// Monochrome only. Colour is carried on a 3.58 MHz (NTSC) or 4.43 MHz (PAL)
// subcarrier that needs its own quadrature demodulator locked to the burst;
// that is a separate job and a picture without it is still a picture.
//
// Nothing here allocates while running. The frame buffer is sized once.

#ifndef DRISHTI_VIDEO_DEMOD_H_
#define DRISHTI_VIDEO_DEMOD_H_

#include <cstdint>
#include <vector>

namespace drishti {

class VideoDemod {
public:
    /** Output picture size. Fixed, so the UI can keep one bitmap. */
    static constexpr int kWidth = 360;
    static constexpr int kHeight = 288;

    /**
     * Line and field timings.
     *
     * CCIR/PAL: 625 lines at 25 Hz, 64 us per line, 4.7 us sync.
     * EIA/NTSC: 525 lines at 30 Hz, 63.556 us per line, 4.7 us sync.
     *
     * FPV gear is sold in both, and which one is in the air is not known in
     * advance, so the line period is measured from the signal rather than
     * assumed. These are only the search bounds.
     */
    static constexpr double kLineMinUs = 60.0;
    static constexpr double kLineMaxUs = 68.0;

    void configure(double sampleRateHz);

    /**
     * Feed demodulated composite samples. Returns true when a complete frame
     * was finished during this call, at which point frame() holds it.
     */
    bool feed(const float* composite, int n);

    /** 8-bit luminance, kWidth * kHeight, top row first. */
    const std::vector<uint8_t>& frame() const { return frame_; }

    /** Measured line period in microseconds; 0 until sync is found. */
    double lineUs() const { return lineUs_; }

    /** True once horizontal sync has been locked for several lines. */
    bool locked() const { return lockRun_ >= kLockLines; }

    /** Frames completed since configure(). */
    uint32_t frameCount() const { return frames_; }

    /**
     * FM demodulate interleaved 8-bit IQ into composite samples.
     *
     * out must hold at least n/2 floats. Returns how many were written.
     * Uses the differentiated-phase form (I*dQ - Q*dI) / (I^2 + Q^2) rather
     * than atan2 per sample: same result for small steps, and roughly an
     * order of magnitude cheaper, which matters at ten million samples a
     * second on a phone.
     */
    static int fmDemodulate(const int8_t* iq, int n, float* out, float* lastI, float* lastQ);

private:
    static constexpr int kLockLines = 8;

    void pushLine(const float* line, int n);

    double sampleRateHz_ = 0.0;
    double lineUs_ = 0.0;
    int samplesPerLine_ = 0;
    int lockRun_ = 0;
    int row_ = 0;
    uint32_t frames_ = 0;

    float prev_ = 0.0f;
    bool primed_ = false;
    int sinceSync_ = 0;
    float syncLevel_ = 0.0f;
    float whiteLevel_ = 1.0f;
    int blankRun_ = 0;

    // Moving average over ~0.5 us applied before anything else. FM
    // discriminator noise is white and spiky; without this the fast-attack
    // level trackers chased noise spikes, the sync threshold landed below
    // the real sync tips, and a 15 dB carrier never locked (measured).
    std::vector<float> smooth_;
    int smoothIdx_ = 0;
    float smoothSum_ = 0.0f;

    std::vector<float> lineBuf_;
    std::vector<uint8_t> frame_;
};

}  // namespace drishti

#endif  // DRISHTI_VIDEO_DEMOD_H_
