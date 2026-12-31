// DRISHTI LITE - colour analog FPV video. See colour_video.h for the design
// and the licence note.

#include "colour_video.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <complex>
#include <cstring>
#include <mutex>
#include <thread>
#include <vector>

#if defined(__ANDROID__)
#include <android/log.h>
#define CV_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "drishti_colour", __VA_ARGS__)
#else
#define CV_LOGI(...) ((void)0)
#endif

#if defined(DRISHTI_WITH_KEPYUR)
#include "video.h"
#endif

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

namespace drishti {

#if !defined(DRISHTI_WITH_KEPYUR)

// ---------------------------------------------------------------------------
// Stub: built without the GPL decoder. Colour reports unavailable and the
// monochrome VideoDemod path carries on as before.
// ---------------------------------------------------------------------------

struct ColourVideo::Impl {};

ColourVideo::ColourVideo() = default;
ColourVideo::~ColourVideo() = default;
bool ColourVideo::available() { return false; }
bool ColourVideo::start(double, const ColourVideoOpts&) { return false; }
void ColourVideo::stop() {}
void ColourVideo::feedIq(const int8_t*, int) {}
bool ColourVideo::frame(uint8_t*, size_t, uint64_t*, int*, int*) { return false; }
ColourVideoStats ColourVideo::stats() const { return {}; }
void ColourVideo::setShift(double, bool) {}
void ColourVideo::setPicture(bool, bool) {}

#else

namespace {

using cf = kp::cf;

/**
 * Single-producer single-consumer ring. Power-of-two capacity so the index
 * wrap is a mask. Taken from Fpv_viewer's kepyur_jni.cpp.
 */
template <class T>
class Spsc {
public:
    explicit Spsc(size_t capacityPow2) : buf_(capacityPow2), mask_(capacityPow2 - 1) {}

    size_t push(const T* p, size_t n) {
        const size_t wr = w_.load(std::memory_order_relaxed);
        const size_t rd = r_.load(std::memory_order_acquire);
        const size_t freeSpace = buf_.size() - (wr - rd);
        if (n > freeSpace) n = freeSpace;
        if (n == 0) return 0;
        const size_t idx = wr & mask_;
        const size_t first = std::min(n, buf_.size() - idx);
        std::memcpy(buf_.data() + idx, p, first * sizeof(T));
        if (n > first) std::memcpy(buf_.data(), p + first, (n - first) * sizeof(T));
        w_.store(wr + n, std::memory_order_release);
        return n;
    }

    size_t pop(T* p, size_t n) {
        const size_t rd = r_.load(std::memory_order_relaxed);
        const size_t wr = w_.load(std::memory_order_acquire);
        const size_t avail = wr - rd;
        if (n > avail) n = avail;
        if (n == 0) return 0;
        const size_t idx = rd & mask_;
        const size_t first = std::min(n, buf_.size() - idx);
        std::memcpy(p, buf_.data() + idx, first * sizeof(T));
        if (n > first) std::memcpy(p + first, buf_.data(), (n - first) * sizeof(T));
        r_.store(rd + n, std::memory_order_release);
        return n;
    }

private:
    std::vector<T> buf_;
    size_t mask_;
    alignas(64) std::atomic<size_t> w_{0};
    alignas(64) std::atomic<size_t> r_{0};
};

/**
 * Mean instantaneous frequency of a block, by averaging the phase step.
 *
 * This is how the carrier offset is found: an FPV transmitter is rarely exactly
 * on its nominal channel, and the decoder wants the carrier at zero. Averaging
 * arg(x[i] * conj(x[i-1])) over a long block gives the offset directly.
 */
double meanFreqHz(const cf* x, size_t n, double fs) {
    if (n < 2) return 0.0;
    double acc = 0.0;
    for (size_t i = 1; i < n; i++) acc += std::arg(x[i] * std::conj(x[i - 1]));
    return acc / static_cast<double>(n - 1) * fs / (2.0 * M_PI);
}

kp::DecoderOpts decoderOpts(const ColourVideoOpts& o) {
    kp::DecoderOpts d{};
    d.width = ColourVideo::kMaxWidth;
    d.fields = true;
    d.std_force = o.stdForce;
    d.colour = o.colour;
    // The weak-signal machinery earns its keep on a detection range picture:
    // a drone at the edge of reception drops in and out, and these keep the
    // line grid through it instead of resynchronising from scratch.
    d.follow_levels = true;
    d.flywheel = true;
    d.hold = true;
    d.coast = true;
    d.coast_s = 5.0;
    d.channel_filter = true;
    d.filter_colour = true;
    return d;
}

kp::PictureOpts pictureOpts(bool comb, bool smoothLines) {
    kp::PictureOpts p{};
    p.comb = comb;
    p.smooth_lines = smoothLines;
    // Whole pictures, not strips: the UI turns each frame into one bitmap, and
    // a partial frame would tear across the middle of the picture.
    p.strips = false;
    return p;
}

}  // namespace

// ---------------------------------------------------------------------------

struct ColourVideo::Impl {
    double fs;
    std::atomic<bool> stop{false};
    std::atomic<bool> autoShift{true};
    std::atomic<bool> shiftChanged{false};
    std::atomic<bool> resetShiftMeas{true};
    std::atomic<double> wantShiftHz{0.0};
    std::atomic<double> appliedShiftHz{0.0};
    std::atomic<double> rmsCounts{0.0};
    std::atomic<double> clipFrac{0.0};
    std::atomic<uint64_t> dropped{0};

    Spsc<cf> iqRing;
    Spsc<float> discRing;

    kp::FrontEnd fe;

    mutable std::mutex fbMtx;
    std::vector<uint8_t> fbRgba;
    int fbW = 0;
    int fbH = 0;
    uint64_t fbSeq = 0;

    std::atomic<uint64_t> frames{0};
    std::atomic<bool> locked{false};
    std::atomic<bool> colourOn{false};
    std::atomic<int> standard{0};
    std::atomic<float> lockFraction{0.0f};
    std::atomic<double> lineUs{0.0};
    std::atomic<float> syncSnr{0.0f};

    std::thread demodThread;
    std::thread decodeThread;

    Impl(double fsIn, const ColourVideoOpts& o)
        : fs(fsIn),
          iqRing(size_t{1} << 22),    // ~4M complex samples, ~200 ms at 20 MS/s
          discRing(size_t{1} << 21),  // ~2M floats, ~100 ms at 20 MS/s
          fe(fsIn, 0.0,
             [this](const kp::Frame& f) { onFrame(f); },
             decoderOpts(o),
             pictureOpts(o.comb, o.smoothLines)) {
        demodThread = std::thread([this] { runDemod(); });
        decodeThread = std::thread([this] { runDecode(); });
        CV_LOGI("colour video up: fs=%.1f MS/s std=%d colour=%d comb=%d smooth=%d",
                fsIn / 1e6, o.stdForce, o.colour ? 1 : 0, o.comb ? 1 : 0,
                o.smoothLines ? 1 : 0);
    }

    ~Impl() {
        stop.store(true, std::memory_order_release);
        if (demodThread.joinable()) demodThread.join();
        if (decodeThread.joinable()) decodeThread.join();
        CV_LOGI("colour video down: frames=%llu dropped=%llu",
                static_cast<unsigned long long>(frames.load()),
                static_cast<unsigned long long>(dropped.load()));
    }

    void onFrame(const kp::Frame& f) {
        if (f.data == nullptr || f.width <= 0 || f.height <= 0) return;
        const size_t stride = static_cast<size_t>(f.width) * 4;
        {
            std::lock_guard<std::mutex> lock(fbMtx);
            if (fbW != f.width || fbH != f.height) {
                fbW = f.width;
                fbH = f.height;
                fbRgba.assign(stride * static_cast<size_t>(fbH), 0);
            }
            const int y0 = std::max(0, std::min(fbH, f.y0));
            const int y1 = std::max(y0, std::min(fbH, f.y1));
            if (y1 > y0) {
                const size_t off = static_cast<size_t>(y0) * stride;
                std::memcpy(fbRgba.data() + off, f.data + off,
                            static_cast<size_t>(y1 - y0) * stride);
            }
            if (f.finished()) fbSeq++;
        }
        if (f.finished()) frames.fetch_add(1, std::memory_order_relaxed);
    }

    void publishStats(const kp::DecoderStats& s) {
        locked.store(s.lock_recent > 0.25f || s.holding, std::memory_order_relaxed);
        colourOn.store(s.colour, std::memory_order_relaxed);
        lockFraction.store(s.lock_recent, std::memory_order_relaxed);
        lineUs.store(s.line_us, std::memory_order_relaxed);
        syncSnr.store(s.sync_snr, std::memory_order_relaxed);
        // std_name is kepyur's own string; map it to the same 1/2 coding the
        // rest of DRISHTI uses so the UI has one convention.
        const char* n = s.std_name != nullptr ? s.std_name : "?";
        int code = 0;
        if (n[0] == 'N') code = 1;
        else if (n[0] == 'P') code = 2;
        standard.store(code, std::memory_order_relaxed);
    }

    void runDemod() {
        std::vector<cf> x(16384);
        std::vector<float> d;
        std::vector<cf> meas;
        double measAt = 0.0;
        uint64_t tick = 0;
        kp::DecoderStats st{};
        // ~80 ms of samples is enough to average the carrier offset down to a
        // few hundred Hz, and short enough that a channel change re-measures
        // quickly.
        const size_t measTarget = static_cast<size_t>(std::min(2.0e6, fs * 0.08));
        meas.reserve(measTarget);

        while (!stop.load(std::memory_order_acquire)) {
            const size_t n = iqRing.pop(x.data(), x.size());
            if (n == 0) {
                std::this_thread::sleep_for(std::chrono::microseconds(200));
                continue;
            }

            if (resetShiftMeas.exchange(false, std::memory_order_acq_rel)) {
                meas.clear();
                measAt = 0.0;
            }

            if (autoShift.load(std::memory_order_relaxed)) {
                const double t = monoSeconds();
                if (meas.size() < measTarget &&
                    (measAt == 0.0 || (t - measAt > 2.0 && (!meas.empty() || st.acquiring)))) {
                    const size_t take = std::min(n, measTarget - meas.size());
                    meas.insert(meas.end(), x.begin(),
                                x.begin() + static_cast<std::ptrdiff_t>(take));
                    if (meas.size() >= measTarget) {
                        const double f = meanFreqHz(meas.data(), meas.size(), fs);
                        // A measurement near the edge of the band is noise, not
                        // a carrier; leave the shift where it is.
                        if (std::fabs(f) < 0.4 * fs) {
                            wantShiftHz.store(f, std::memory_order_relaxed);
                            shiftChanged.store(true, std::memory_order_release);
                        }
                        meas.clear();
                        measAt = t;
                    }
                }
            }

            if (shiftChanged.exchange(false, std::memory_order_acq_rel)) {
                const double hz = wantShiftHz.load(std::memory_order_relaxed);
                fe.set_shift(hz);
                appliedShiftHz.store(hz, std::memory_order_relaxed);
            }

            fe.demod(x.data(), n, d);
            if ((++tick & 31u) == 1u) {
                st = fe.stats();
                publishStats(st);
            }

            size_t off = 0;
            while (off < d.size() && !stop.load(std::memory_order_acquire)) {
                const size_t pushed = discRing.push(d.data() + off, d.size() - off);
                off += pushed;
                if (pushed == 0) std::this_thread::sleep_for(std::chrono::microseconds(100));
            }
        }
    }

    void runDecode() {
        std::vector<float> d(8192);
        while (!stop.load(std::memory_order_acquire)) {
            d.resize(8192);
            const size_t n = discRing.pop(d.data(), d.size());
            if (n == 0) {
                std::this_thread::sleep_for(std::chrono::microseconds(200));
                continue;
            }
            d.resize(n);
            fe.decode(d, monoSeconds());
        }
    }

    static double monoSeconds() {
        return std::chrono::duration<double>(
                   std::chrono::steady_clock::now().time_since_epoch())
            .count();
    }
};

// ---------------------------------------------------------------------------

ColourVideo::ColourVideo() = default;

ColourVideo::~ColourVideo() { stop(); }

bool ColourVideo::available() { return true; }

bool ColourVideo::start(double sampleRateHz, const ColourVideoOpts& opts) {
    stop();
    // kepyur's front end is built for 20 MS/s (or 40, halfbanded). Anything
    // else would put the subcarrier in the wrong place and there would be no
    // colour, so refuse rather than produce a broken picture.
    if (sampleRateHz < 19.0e6 || sampleRateHz > 41.0e6) return false;
    impl_ = std::make_unique<Impl>(sampleRateHz, opts);
    running_.store(true, std::memory_order_release);
    return true;
}

void ColourVideo::stop() {
    running_.store(false, std::memory_order_release);
    impl_.reset();
}

void ColourVideo::feedIq(const int8_t* iq, int byteLen) {
    Impl* p = impl_.get();
    if (p == nullptr || iq == nullptr) return;
    const int n = byteLen / 2;
    if (n <= 0) return;

    // Block DC removal. A HackRF's I and Q both carry a DC offset, and the
    // decoder would read it as a carrier sitting at zero.
    constexpr float kInv128 = 1.0f / 128.0f;
    double sumI = 0.0, sumQ = 0.0, sumPow = 0.0;
    int clips = 0;
    for (int i = 0; i < n; i++) {
        const int bi = iq[i * 2];
        const int bq = iq[i * 2 + 1];
        sumI += bi;
        sumQ += bq;
        sumPow += static_cast<double>(bi * bi + bq * bq);
        if (bi >= 126 || bi <= -126 || bq >= 126 || bq <= -126) clips++;
    }
    const float meanI = static_cast<float>(sumI / n);
    const float meanQ = static_cast<float>(sumQ / n);
    p->rmsCounts.store(std::sqrt(sumPow / (2.0 * n)), std::memory_order_relaxed);
    p->clipFrac.store(static_cast<double>(clips) / n, std::memory_order_relaxed);

    // thread_local: feedIq runs only on the USB thread, and this keeps the
    // conversion allocation-free after the first transfer.
    thread_local std::vector<cf> tmp;
    if (tmp.size() < static_cast<size_t>(n)) tmp.resize(static_cast<size_t>(n));
    for (int i = 0; i < n; i++) {
        tmp[i] = cf((iq[i * 2] - meanI) * kInv128, (iq[i * 2 + 1] - meanQ) * kInv128);
    }

    const size_t pushed = p->iqRing.push(tmp.data(), static_cast<size_t>(n));
    if (pushed < static_cast<size_t>(n)) {
        p->dropped.fetch_add(static_cast<size_t>(n) - pushed, std::memory_order_relaxed);
    }
}

bool ColourVideo::frame(uint8_t* out, size_t capacity, uint64_t* lastSeq,
                        int* width, int* height) {
    Impl* p = impl_.get();
    if (p == nullptr || out == nullptr || lastSeq == nullptr) return false;
    std::lock_guard<std::mutex> lock(p->fbMtx);
    if (p->fbSeq == *lastSeq || p->fbW <= 0 || p->fbH <= 0) return false;
    const size_t need = static_cast<size_t>(p->fbW) * static_cast<size_t>(p->fbH) * 4;
    if (capacity < need || p->fbRgba.size() < need) return false;
    std::memcpy(out, p->fbRgba.data(), need);
    *lastSeq = p->fbSeq;
    if (width != nullptr) *width = p->fbW;
    if (height != nullptr) *height = p->fbH;
    return true;
}

ColourVideoStats ColourVideo::stats() const {
    ColourVideoStats s{};
    const Impl* p = impl_.get();
    if (p == nullptr) return s;
    s.frames = p->frames.load(std::memory_order_relaxed);
    s.droppedSamples = p->dropped.load(std::memory_order_relaxed);
    s.locked = p->locked.load(std::memory_order_relaxed);
    s.colour = p->colourOn.load(std::memory_order_relaxed);
    s.standard = p->standard.load(std::memory_order_relaxed);
    s.lockFraction = p->lockFraction.load(std::memory_order_relaxed);
    s.lineUs = p->lineUs.load(std::memory_order_relaxed);
    s.syncSnr = p->syncSnr.load(std::memory_order_relaxed);
    s.shiftHz = p->appliedShiftHz.load(std::memory_order_relaxed);
    s.rmsCounts = p->rmsCounts.load(std::memory_order_relaxed);
    s.clipFraction = p->clipFrac.load(std::memory_order_relaxed);
    {
        std::lock_guard<std::mutex> lock(p->fbMtx);
        s.width = p->fbW;
        s.height = p->fbH;
    }
    return s;
}

void ColourVideo::setShift(double shiftHz, bool autoMode) {
    Impl* p = impl_.get();
    if (p == nullptr) return;
    p->autoShift.store(autoMode, std::memory_order_relaxed);
    if (autoMode) {
        // Start a fresh measurement rather than drifting from a hand-set value.
        p->resetShiftMeas.store(true, std::memory_order_release);
    } else {
        p->wantShiftHz.store(shiftHz, std::memory_order_relaxed);
        p->shiftChanged.store(true, std::memory_order_release);
    }
}

void ColourVideo::setPicture(bool comb, bool smoothLines) {
    Impl* p = impl_.get();
    if (p == nullptr) return;
    p->fe.set_picture(pictureOpts(comb, smoothLines));
}

#endif  // DRISHTI_WITH_KEPYUR

}  // namespace drishti
