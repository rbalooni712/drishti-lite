// Host test for app/src/main/cpp/colour_video.cpp.
//
// Builds a clean analog colour television signal from the standards, FM
// modulates it to int8 IQ exactly as a HackRF would deliver it, and pushes it
// through ColourVideo. That exercises the whole chain this integration adds:
//
//   int8 IQ -> DC removal -> complex float -> ring -> carrier tracking ->
//   kp::FrontEnd::demod -> ring -> kp::FrontEnd::decode -> RGBA frames
//
// Checks that pictures come out, that the standard is identified, that the
// frame is the right size for it, and - the point of the whole exercise - that
// the decoder reports colour and the pixels are actually coloured.
//
// Build (needs the kepyur sources; see app/src/main/cpp/fetch-kepyur.sh):
//   KP=app/src/main/cpp/third_party/kepyur/native/dsp
//   g++ -std=c++20 -O2 -pthread -DDRISHTI_WITH_KEPYUR -I"$KP"
//       -o /tmp/test_colour_video tools/host-tests/test_colour_video.cpp
//       app/src/main/cpp/colour_video.cpp $KP/*.cpp
//   /tmp/test_colour_video

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <thread>
#include <vector>

#include "../../app/src/main/cpp/colour_video.h"

namespace {

int g_checks = 0;
int g_failed = 0;

#define CHECK(c)                                                                 \
    do {                                                                         \
        g_checks++;                                                              \
        if (!(c)) {                                                              \
            g_failed++;                                                          \
            std::fprintf(stderr, "%s:%d: CHECK failed: %s\n", __FILE__, __LINE__, #c); \
        }                                                                        \
    } while (0)

constexpr double kFs = 20.0e6;          // kepyur's input rate
constexpr double kUs = kFs * 1e-6;      // samples per microsecond
constexpr float kTip = -2.0f;           // sync tip, MHz of discriminator output
constexpr float kBlank = 0.0f;
constexpr float kGrey = 1.5f;

/** One analog standard, as much of it as making a test signal needs. */
struct Standard {
    const char* name;
    double lineUs;
    int halfLinesPerField;   // odd, so fields interlace
    int eq;                  // equalising half lines either side of the broad ones
    int broad;
    double pic0, pic1;       // picture window, us after the sync edge
    double subHz;            // colour subcarrier
    double burst0, burst1;   // burst window on the back porch
    bool vSwitch;            // PAL: V inverted on alternate lines, burst swung +-45 deg
    int frameLines;          // what kepyur emits for this standard
};

constexpr Standard kNtsc{"NTSC", 63.5556, 525, 6, 6, 9.4, 62.0, 3.579545e6, 5.3, 7.8, false, 484};
constexpr Standard kPal{"PAL", 64.0, 625, 5, 5, 10.5, 62.5, 4433618.75, 5.6, 7.85, true, 576};

/** Flat colour across the picture, in the YUV the subcarrier carries. */
struct Yuv {
    double y, u, v;
};

/**
 * Composite video as a discriminator would produce it: MHz of frequency
 * offset, at kFs, sync at the low end, interlaced with a proper vertical
 * interval.
 *
 * With [colour] a burst goes on every back porch and the picture is painted in
 * six vertical bars, the last white - a colour-bar pattern, which is what a
 * decoder's colour path is meant to recover.
 */
std::vector<float> composite(const Standard& s, double seconds, bool colour) {
    const double T = s.lineUs * kUs;  // samples per line
    std::vector<float> d(static_cast<size_t>(seconds * kFs), kBlank);
    const auto put = [&](double from, double to, float level) {
        const int64_t a = std::max<int64_t>(0, std::llround(from));
        const int64_t b = std::min<int64_t>(static_cast<int64_t>(d.size()), std::llround(to));
        for (int64_t i = a; i < b; i++) d[static_cast<size_t>(i)] = level;
    };
    const int64_t halfLines = static_cast<int64_t>(static_cast<double>(d.size()) / (T / 2)) + 2;
    const auto at = [&](int64_t g) { return static_cast<double>(g) * (T / 2); };
    const auto inVertical = [&](int64_t g) {
        return g % s.halfLinesPerField < 2 * s.eq + s.broad;
    };

    // Grey picture on every line, then the pulses over the top of it.
    for (int64_t g = 0; g < halfLines; g += 2)
        put(at(g) + s.pic0 * kUs, at(g) + s.pic1 * kUs, kGrey);
    for (int64_t g = 0; g < halfLines; g++) {
        const double t = at(g);
        if (inVertical(g)) {
            const int in = static_cast<int>(g % s.halfLinesPerField);
            put(t, t + T / 2, kBlank);
            const bool isBroad = in >= s.eq && in < s.eq + s.broad;
            put(t, t + (isBroad ? T / 2 - 4.7 * kUs : 2.3 * kUs), kTip);
        } else if (g % 2 == 0) {
            put(t, t + 4.7 * kUs, kTip);
        }
    }

    if (!colour) return d;

    // Colour bars: six bars of flat chroma, the last white. The U and V values
    // are nominal 75% bars rounded to something a test can assert on.
    static const Yuv kBars[] = {
        {1.10, 0.45, -0.10},   // blue-ish
        {1.20, -0.30, 0.40},   // red-ish
        {1.35, -0.40, -0.25},  // green-ish
        {1.15, 0.35, 0.35},    // magenta-ish
        {1.25, -0.20, -0.45},  // yellow-ish
        {1.50, 0.0, 0.0},      // white
    };
    constexpr int kBarCount = 6;
    const double sub = 2 * M_PI * s.subHz / kFs;          // radians per sample
    const double burstAmp = 0.5 * (kBlank - kTip);        // half the sync depth each way

    for (int64_t g = 0; g < halfLines; g += 2) {
        if (inVertical(g) || inVertical(g + 1) || inVertical(g - 1)) continue;
        const int64_t line = g / 2;
        const double start = at(g);
        const double sw = (s.vSwitch && line % 2) ? -1.0 : 1.0;
        const double swing = s.vSwitch ? sw * M_PI / 4 : 0.0;
        const auto idx = [&](double us) {
            return std::min<int64_t>(static_cast<int64_t>(d.size()),
                                     std::llround(start + us * kUs));
        };
        for (int64_t i = idx(s.burst0); i < idx(s.burst1); i++)
            d[static_cast<size_t>(i)] +=
                static_cast<float>(burstAmp * std::cos(sub * static_cast<double>(i) - swing));
        const int64_t p0 = idx(s.pic0), p1 = idx(s.pic1);
        for (int64_t i = p0; i < p1; i++) {
            const int bar = static_cast<int>((i - p0) * kBarCount / std::max<int64_t>(1, p1 - p0));
            const Yuv& c = kBars[std::min(bar, kBarCount - 1)];
            d[static_cast<size_t>(i)] = static_cast<float>(
                c.y - c.u * std::cos(sub * static_cast<double>(i)) +
                sw * c.v * std::sin(sub * static_cast<double>(i)));
        }
    }
    return d;
}

/**
 * FM modulate MHz-of-offset into interleaved int8 IQ, as the HackRF delivers.
 *
 * The discriminator output is frequency offset in MHz, so the phase advances by
 * 2*pi*offset*1e6/fs each sample. Amplitude is set to 90 counts, well inside
 * the +-127 rail, so nothing clips and the DC-removal path has something
 * realistic to work on.
 */
std::vector<int8_t> fmModulate(const std::vector<float>& mhz) {
    std::vector<int8_t> iq(mhz.size() * 2);
    double phase = 0.0;
    constexpr double kAmp = 90.0;
    for (size_t i = 0; i < mhz.size(); i++) {
        phase += 2 * M_PI * static_cast<double>(mhz[i]) * 1e6 / kFs;
        if (phase > M_PI) phase -= 2 * M_PI;
        if (phase < -M_PI) phase += 2 * M_PI;
        iq[2 * i] = static_cast<int8_t>(std::lround(kAmp * std::cos(phase)));
        iq[2 * i + 1] = static_cast<int8_t>(std::lround(kAmp * std::sin(phase)));
    }
    return iq;
}

/** What one run of the decoder produced. */
struct Result {
    drishti::ColourVideoStats stats{};
    int width = 0;
    int height = 0;
    uint64_t pictures = 0;
    double colouredFraction = 0.0;  // pixels whose channels are not all equal
};

/**
 * Push [iq] through a ColourVideo in USB-sized transfers and collect frames.
 *
 * Transfers are 262144 bytes, which is what libhackrf hands over, with a short
 * pause between them so the worker threads drain the ring rather than the test
 * overrunning it - the same back-pressure a real 20 MS/s stream applies.
 */
Result run(const std::vector<int8_t>& iq, const drishti::ColourVideoOpts& opts) {
    drishti::ColourVideo cv;
    Result r;
    if (!cv.start(kFs, opts)) {
        std::fprintf(stderr, "ColourVideo::start refused\n");
        return r;
    }

    std::vector<uint8_t> frame(drishti::ColourVideo::kMaxFrameBytes);
    uint64_t seq = 0;
    constexpr size_t kTransfer = 262144;
    const auto collect = [&]() {
        int w = 0, h = 0;
        while (cv.frame(frame.data(), frame.size(), &seq, &w, &h)) {
            r.pictures++;
            r.width = w;
            r.height = h;
            // Measure colour on the last picture only; counting every frame
            // would dominate the test's run time.
            const size_t px = static_cast<size_t>(w) * static_cast<size_t>(h);
            size_t tinted = 0;
            for (size_t i = 0; i < px; i++) {
                const uint8_t red = frame[i * 4], green = frame[i * 4 + 1], blue = frame[i * 4 + 2];
                const int spread = std::max({red, green, blue}) - std::min({red, green, blue});
                if (spread > 24) tinted++;
            }
            r.colouredFraction = px ? static_cast<double>(tinted) / static_cast<double>(px) : 0.0;
        }
    };

    for (size_t off = 0; off < iq.size(); off += kTransfer) {
        const int len = static_cast<int>(std::min(kTransfer, iq.size() - off));
        cv.feedIq(iq.data() + off, len);
        std::this_thread::sleep_for(std::chrono::microseconds(1500));
        collect();
    }
    // Let the tail of the stream work through both stages.
    for (int i = 0; i < 400; i++) {
        std::this_thread::sleep_for(std::chrono::milliseconds(5));
        collect();
    }
    r.stats = cv.stats();
    cv.stop();
    return r;
}

void report(const char* what, const Result& r) {
    std::printf(
        "  %-18s pictures=%-4llu %dx%d std=%d locked=%d colour=%d lock=%.2f "
        "line=%.2fus shift=%.0fHz rms=%.0f clip=%.4f dropped=%llu tinted=%.2f\n",
        what, static_cast<unsigned long long>(r.pictures), r.width, r.height,
        r.stats.standard, r.stats.locked ? 1 : 0, r.stats.colour ? 1 : 0,
        static_cast<double>(r.stats.lockFraction), r.stats.lineUs, r.stats.shiftHz,
        r.stats.rmsCounts, r.stats.clipFraction,
        static_cast<unsigned long long>(r.stats.droppedSamples), r.colouredFraction);
}

void testStandard(const Standard& s) {
    std::printf("%s\n", s.name);

    drishti::ColourVideoOpts opts{};
    opts.colour = true;
    opts.comb = false;
    opts.smoothLines = true;
    opts.stdForce = 0;  // let the decoder work it out

    const Result colour = run(fmModulate(composite(s, 0.5, true)), opts);
    report("colour bars", colour);

    // Pictures arrive, of the size kepyur emits for this standard.
    CHECK(colour.pictures > 0);
    CHECK(colour.width == drishti::ColourVideo::kMaxWidth);
    CHECK(colour.height == s.frameLines);
    // The standard is identified from the signal, not assumed.
    CHECK(colour.stats.standard == (s.vSwitch ? 2 : 1));
    CHECK(colour.stats.locked);
    CHECK(colour.stats.lineUs > s.lineUs - 1.0 && colour.stats.lineUs < s.lineUs + 1.0);
    // The whole reason for this module: colour is decoded, and the picture is
    // actually coloured rather than reported as colour and drawn grey.
    CHECK(colour.stats.colour);
    CHECK(colour.colouredFraction > 0.30);
    // The carrier tracker brings the stream's MEAN frequency to zero, which is
    // what kepyur wants - and an FM video signal's mean sits near its mean
    // picture level, not at the sync tip, so a megahertz of offset on a clean
    // signal is correct rather than a fault. What matters is that it stays a
    // small fraction of the sample rate: a runaway tracker lands near the
    // 0.4*fs guard and the picture never locks.
    CHECK(std::fabs(colour.stats.shiftHz) < 2.0e6);
    CHECK(colour.stats.clipFraction < 0.01);

    // The same signal with no burst and no chroma must still give a picture,
    // and must not claim colour.
    const Result grey = run(fmModulate(composite(s, 0.35, false)), opts);
    report("grey", grey);
    CHECK(grey.pictures > 0);
    CHECK(grey.height == s.frameLines);
    CHECK(!grey.stats.colour);
    CHECK(grey.colouredFraction < 0.05);
}

void testForcedStandard(const Standard& s) {
    drishti::ColourVideoOpts opts{};
    opts.colour = true;
    opts.smoothLines = true;
    opts.stdForce = s.vSwitch ? 2 : 1;
    const Result r = run(fmModulate(composite(s, 0.35, true)), opts);
    report(s.vSwitch ? "forced PAL" : "forced NTSC", r);
    CHECK(r.pictures > 0);
    CHECK(r.stats.standard == opts.stdForce);
    CHECK(r.height == s.frameLines);
}

void testRejectsWrongRate() {
    drishti::ColourVideo cv;
    drishti::ColourVideoOpts opts{};
    // 8 MS/s is the monochrome path's rate; kepyur cannot use it, and start
    // must say so rather than decode rubbish.
    CHECK(!cv.start(8.0e6, opts));
    CHECK(!cv.running());
    CHECK(cv.start(drishti::ColourVideo::kRequiredRateHz, opts));
    CHECK(cv.running());
    cv.stop();
    CHECK(!cv.running());
}

void testSafeWhenIdle() {
    // Every entry point must tolerate being called before start() and after
    // stop(); the UI polls on its own timer and does not synchronise with the
    // radio's state.
    drishti::ColourVideo cv;
    std::vector<uint8_t> buf(drishti::ColourVideo::kMaxFrameBytes);
    uint64_t seq = 0;
    int w = 0, h = 0;
    const std::vector<int8_t> iq(4096, 0);
    cv.feedIq(iq.data(), static_cast<int>(iq.size()));
    CHECK(!cv.frame(buf.data(), buf.size(), &seq, &w, &h));
    cv.setShift(1000.0, false);
    cv.setPicture(true, true);
    const drishti::ColourVideoStats s = cv.stats();
    CHECK(s.frames == 0);
    CHECK(s.width == 0);
    cv.stop();
}

}  // namespace

int main() {
    if (!drishti::ColourVideo::available()) {
        std::printf("colour_video built without kepyur - nothing to test\n");
        return 0;
    }
    std::printf("colour_video host test\n");
    testRejectsWrongRate();
    testSafeWhenIdle();
    testStandard(kNtsc);
    testStandard(kPal);
    testForcedStandard(kNtsc);
    testForcedStandard(kPal);
    std::printf("%d checks, %d failed\n", g_checks, g_failed);
    return g_failed == 0 ? 0 : 1;
}
