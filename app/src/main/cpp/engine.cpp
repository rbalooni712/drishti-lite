#include "engine.h"

#include <cstring>

#include "rc_dwell.h"

#include <chrono>
#include <cstring>
#include <vector>

#include "hackrf.h"

#ifdef __ANDROID__
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "DrishtiNative", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "DrishtiNative", __VA_ARGS__)
#else
#define LOGI(...) (fprintf(stderr, __VA_ARGS__), fprintf(stderr, "\n"))
#define LOGE(...) (fprintf(stderr, __VA_ARGS__), fprintf(stderr, "\n"))
#endif

namespace drishti {

namespace {
// HackRF gain limits (see hackrf.h)
uint32_t clampLna(int g) { g = g < 0 ? 0 : (g > 40 ? 40 : g); return static_cast<uint32_t>(g - g % 8); }
uint32_t clampVga(int g) { g = g < 0 ? 0 : (g > 62 ? 62 : g); return static_cast<uint32_t>(g - g % 2); }

int64_t nowMs() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(system_clock::now().time_since_epoch()).count();
}
}  // namespace

Engine::Engine() = default;

Engine::~Engine() {
    stop();
    stopRecording();
    close();
}

int Engine::init() {
    std::lock_guard<std::mutex> lock(ctrlMtx_);
    if (initialised_) return HACKRF_SUCCESS;
    const int r = hackrf_init();
    if (r == HACKRF_SUCCESS) initialised_ = true;
    LOGI("hackrf_init -> %d (%s)", r, hackrf_library_version());
    return r;
}

int Engine::openFd(int fd) {
    if (!initialised_) {
        const int r = init();
        if (r != HACKRF_SUCCESS) return r;
    }
    std::lock_guard<std::mutex> lock(ctrlMtx_);
    if (dev_ != nullptr) return HACKRF_SUCCESS;  // already open
    hackrf_device* d = nullptr;
    const int r = hackrf_open_by_fd(fd, &d);
    LOGI("hackrf_open_by_fd(%d) -> %d", fd, r);
    if (r != HACKRF_SUCCESS) return r;
    dev_ = d;
    return HACKRF_SUCCESS;
}

void Engine::close() {
    std::lock_guard<std::mutex> lock(ctrlMtx_);
    stopReplayLocked();
    if (dev_ != nullptr) {
        if (streaming_) {
            hackrf_stop_rx(dev_);
            streaming_ = false;
        }
        hackrf_close(dev_);
        dev_ = nullptr;
        LOGI("hackrf closed");
    }
}

std::string Engine::info() {
    std::lock_guard<std::mutex> lock(ctrlMtx_);
    if (dev_ == nullptr) return "HackRF not open";
    std::string out;
    char buf[256];

    uint8_t boardId = BOARD_ID_UNDETECTED;
    if (hackrf_board_id_read(dev_, &boardId) == HACKRF_SUCCESS) {
        snprintf(buf, sizeof(buf), "Board ID: %u (%s)\n", boardId,
                 hackrf_board_id_name(static_cast<hackrf_board_id>(boardId)));
        out += buf;
    }
    char version[256] = {0};
    if (hackrf_version_string_read(dev_, version, sizeof(version) - 1) == HACKRF_SUCCESS) {
        uint16_t api = 0;
        hackrf_usb_api_version_read(dev_, &api);
        snprintf(buf, sizeof(buf), "Firmware: %s (API %x.%02x)\n", version, (api >> 8) & 0xFF, api & 0xFF);
        out += buf;
    }
    uint8_t rev = BOARD_REV_UNDETECTED;
    if (hackrf_board_rev_read(dev_, &rev) == HACKRF_SUCCESS) {
        snprintf(buf, sizeof(buf), "Board rev: %s\n",
                 hackrf_board_rev_name(static_cast<hackrf_board_rev>(rev)));
        out += buf;
    }
    read_partid_serialno_t ps;
    memset(&ps, 0, sizeof(ps));
    if (hackrf_board_partid_serialno_read(dev_, &ps) == HACKRF_SUCCESS) {
        snprintf(buf, sizeof(buf), "Serial: %08x%08x%08x%08x\n", ps.serial_no[0], ps.serial_no[1],
                 ps.serial_no[2], ps.serial_no[3]);
        out += buf;
    }
    snprintf(buf, sizeof(buf), "libhackrf: %s", hackrf_library_version());
    out += buf;
    return out;
}

/**
 * Sit on one channel and take a continuous IQ stream, demodulating analog
 * FPV video from it.
 *
 * Deliberately NOT hackrf_init_sweep. Sweep mode retunes continuously and
 * dwells nowhere, which is the opposite of what a video carrier needs.
 */
int Engine::startVideo(uint64_t freqHz, uint32_t sampleRateHz, int lnaGain, int vgaGain) {
    std::lock_guard<std::mutex> lock(ctrlMtx_);
    if (dev_ == nullptr) return kErrNotOpen;
    stopReplayLocked();
    if (streaming_) {
        hackrf_stop_rx(dev_);
        streaming_ = false;
    }
    if (freqHz < 1000000ULL || freqHz > 7250000000ULL) return kErrBadRange;
    if (sampleRateHz < 2000000U || sampleRateHz > 20000000U) return kErrBadRange;

    lnaGain_ = clampLna(lnaGain);
    vgaGain_ = clampVga(vgaGain);
    bytes_ = 0;

    int r = hackrf_set_sample_rate_manual(dev_, sampleRateHz, 1);
    if (r != HACKRF_SUCCESS) return r;
    // The baseband filter should pass the whole FM-modulated carrier, which
    // is far wider than the video bandwidth itself.
    r = hackrf_set_baseband_filter_bandwidth(dev_, sampleRateHz);
    if (r != HACKRF_SUCCESS) return r;
    r = hackrf_set_vga_gain(dev_, vgaGain_);
    r |= hackrf_set_lna_gain(dev_, lnaGain_);
    if (r != HACKRF_SUCCESS) return HACKRF_ERROR_INVALID_PARAM;
    r = hackrf_set_freq(dev_, freqHz);
    if (r != HACKRF_SUCCESS) return r;

    {
        std::lock_guard<std::mutex> vlock(videoMtx_);
        videoDemod_.configure(static_cast<double>(sampleRateHz));
        videoOut_.assign(static_cast<size_t>(VideoDemod::kWidth) * VideoDemod::kHeight, 0);
    }
    videoWork_.assign(262144, 0.0f);
    videoLastI_ = 0.0f;
    videoLastQ_ = 0.0f;
    captureMode_ = false;
    colourMode_ = false;
    colourVideo_.stop();
    videoFrames_ = 0;
    videoLocked_ = false;
    videoLineUs_ = 0.0;
    videoMode_ = true;

    lastRxMs_.store(0, std::memory_order_relaxed);
    startedMs_.store(nowMs(), std::memory_order_relaxed);
    r = hackrf_start_rx(dev_, &Engine::rxCallback, this);
    if (r != HACKRF_SUCCESS) {
        videoMode_ = false;
        return r;
    }
    streaming_ = true;
    return HACKRF_SUCCESS;
}

int Engine::startColourVideo(uint64_t freqHz, int lnaGain, int vgaGain,
                             const ColourVideoOpts& opts) {
    if (!ColourVideo::available()) return kErrNoColour;

    std::lock_guard<std::mutex> lock(ctrlMtx_);
    if (dev_ == nullptr) return kErrNotOpen;
    stopReplayLocked();
    if (streaming_) {
        hackrf_stop_rx(dev_);
        streaming_ = false;
    }
    if (freqHz < 1000000ULL || freqHz > 7250000000ULL) return kErrBadRange;

    const uint32_t rate = ColourVideo::kRequiredRateHz;
    lnaGain_ = clampLna(lnaGain);
    vgaGain_ = clampVga(vgaGain);
    bytes_ = 0;

    int r = hackrf_set_sample_rate_manual(dev_, rate, 1);
    if (r != HACKRF_SUCCESS) return r;
    // As in startVideo: the baseband filter has to pass the whole FM carrier,
    // which is far wider than the video bandwidth itself.
    r = hackrf_set_baseband_filter_bandwidth(dev_, rate);
    if (r != HACKRF_SUCCESS) return r;
    r = hackrf_set_vga_gain(dev_, vgaGain_);
    r |= hackrf_set_lna_gain(dev_, lnaGain_);
    if (r != HACKRF_SUCCESS) return HACKRF_ERROR_INVALID_PARAM;
    // RECEIVE ONLY, and the internal amplifier stays off: an external LNA is
    // used instead and two in series would overload the receiver.
    hackrf_set_amp_enable(dev_, 0);
    r = hackrf_set_freq(dev_, freqHz);
    if (r != HACKRF_SUCCESS) return r;

    // Leave the monochrome path idle while colour owns the stream.
    videoMode_ = false;
    captureMode_ = false;
    videoFrames_ = 0;
    videoLocked_ = false;
    videoLineUs_ = 0.0;

    if (!colourVideo_.start(static_cast<double>(rate), opts)) return kErrNoColour;
    colourMode_ = true;

    lastRxMs_.store(0, std::memory_order_relaxed);
    startedMs_.store(nowMs(), std::memory_order_relaxed);
    r = hackrf_start_rx(dev_, &Engine::rxCallback, this);
    if (r != HACKRF_SUCCESS) {
        colourMode_ = false;
        colourVideo_.stop();
        return r;
    }
    streaming_ = true;
    return HACKRF_SUCCESS;
}

bool Engine::colourVideoFrame(uint8_t* out, size_t capacity, uint64_t* lastSeq,
                              int* width, int* height) {
    return colourVideo_.frame(out, capacity, lastSeq, width, height);
}

/**
 * One USB block of IQ, on the USB thread.
 *
 * Kept tight: demodulate straight into a reusable buffer and hand it to the
 * sync recovery. No allocation, no locking except the brief frame swap.
 */
void Engine::handleVideoTransfer(const int8_t* buf, int len) {
    const size_t need = static_cast<size_t>(len / 2);
    if (videoWork_.size() < need) videoWork_.resize(need);
    const int n = VideoDemod::fmDemodulate(buf, len, videoWork_.data(), &videoLastI_, &videoLastQ_);
    if (videoDemod_.feed(videoWork_.data(), n)) {
        std::lock_guard<std::mutex> vlock(videoMtx_);
        videoOut_ = videoDemod_.frame();
        videoFrames_.store(videoDemod_.frameCount(), std::memory_order_relaxed);
    }
    videoLocked_.store(videoDemod_.locked(), std::memory_order_relaxed);
    videoLineUs_.store(videoDemod_.lineUs(), std::memory_order_relaxed);
}

int Engine::startCapture(uint64_t freqHz, uint32_t sampleRateHz, uint32_t samples, int lnaGain, int vgaGain) {
    std::lock_guard<std::mutex> lock(ctrlMtx_);
    if (dev_ == nullptr) return kErrNotOpen;
    stopReplayLocked();
    if (streaming_) {
        hackrf_stop_rx(dev_);
        streaming_ = false;
    }
    if (freqHz < 1000000ULL || freqHz > 7250000000ULL) return kErrBadRange;
    if (sampleRateHz < 2000000U || sampleRateHz > 20000000U) return kErrBadRange;
    if (samples < 4096U || samples > 8000000U) return kErrBadRange;

    lnaGain_ = clampLna(lnaGain);
    vgaGain_ = clampVga(vgaGain);
    int r = hackrf_set_sample_rate_manual(dev_, sampleRateHz, 1);
    if (r != HACKRF_SUCCESS) return r;
    r = hackrf_set_baseband_filter_bandwidth(dev_, sampleRateHz);
    if (r != HACKRF_SUCCESS) return r;
    r = hackrf_set_vga_gain(dev_, vgaGain_);
    r |= hackrf_set_lna_gain(dev_, lnaGain_);
    if (r != HACKRF_SUCCESS) return HACKRF_ERROR_INVALID_PARAM;
    hackrf_set_amp_enable(dev_, 0);
    r = hackrf_set_freq(dev_, freqHz);
    if (r != HACKRF_SUCCESS) return r;

    videoMode_ = false;
    colourMode_ = false;
    colourVideo_.stop();
    captureBuf_.assign(static_cast<size_t>(samples) * 2, 0);
    captureWant_ = static_cast<int>(samples);
    // ~3 ms of settling after the retune.
    captureSkipBytes_ = static_cast<int>(sampleRateHz / 1000U * 3U * 2U);
    captureFill_.store(0, std::memory_order_relaxed);
    captureCentreMHz_ = static_cast<double>(freqHz) / 1e6;
    captureRateHz_ = static_cast<double>(sampleRateHz);
    captureMode_ = true;

    lastRxMs_.store(0, std::memory_order_relaxed);
    startedMs_.store(nowMs(), std::memory_order_relaxed);
    r = hackrf_start_rx(dev_, &Engine::rxCallback, this);
    if (r != HACKRF_SUCCESS) {
        captureMode_ = false;
        return r;
    }
    streaming_ = true;
    return HACKRF_SUCCESS;
}

int Engine::captureFilled() const {
    if (!captureMode_.load(std::memory_order_relaxed)) return -1;
    return captureFill_.load(std::memory_order_relaxed);
}

bool Engine::takeCapture(double* centreMHz, double* rateHz) {
    if (!captureMode_.load()) return false;
    if (captureFill_.load() < captureWant_) return false;
    captureMode_ = false;
    std::lock_guard<std::mutex> lock(captureMtx_);
    analysisBuf_.swap(captureBuf_);
    analysisCentreMHz_ = captureCentreMHz_;
    analysisRateHz_ = captureRateHz_;
    if (centreMHz) *centreMHz = analysisCentreMHz_;
    if (rateHz) *rateHz = analysisRateHz_;
    return true;
}

int Engine::analyseCapture(double* out, int maxEmitters) {
    std::lock_guard<std::mutex> lock(captureMtx_);
    const int n = static_cast<int>(analysisBuf_.size() / 2);
    if (n == 0 || out == nullptr || maxEmitters <= 0) return 0;
    const std::vector<RcEmitter> es = RcDwell::analyse(analysisBuf_.data(), n, analysisRateHz_, analysisCentreMHz_, maxEmitters);
    int k = 0;
    for (const RcEmitter& e : es) {
        if (k >= maxEmitters) break;
        double* o = out + static_cast<size_t>(k) * kRcFields;
        o[0] = e.freqMHz;
        o[1] = e.bwMHz;
        o[2] = e.snrDb;
        o[3] = e.timing.pfPriMs;
        o[4] = e.timing.pfR;
        o[5] = e.timing.pfLocked ? 1.0 : 0.0;
        o[6] = e.timing.bursts;
        o[7] = e.timing.duty;
        o[8] = e.timing.medianBurstMs;
        o[9] = e.timing.gapCv;
        o[10] = e.timing.burstSnrDb;
        o[11] = e.rcTiming ? 1.0 : 0.0;
        ++k;
    }
    return k;
}

bool Engine::videoFrame(uint8_t* out, int capacity) {
    const int want = VideoDemod::kWidth * VideoDemod::kHeight;
    if (out == nullptr || capacity < want) return false;
    std::lock_guard<std::mutex> vlock(videoMtx_);
    if (videoOut_.size() < static_cast<size_t>(want)) return false;
    std::copy(videoOut_.begin(), videoOut_.begin() + want, out);
    return true;
}

int Engine::startSweep(int fMinMHz, int fMaxMHz, int lnaGain, int vgaGain, bool biasTee, int fftsPerBlock) {
    std::lock_guard<std::mutex> lock(ctrlMtx_);
    if (dev_ == nullptr) return kErrNotOpen;
    stopReplayLocked();
    if (streaming_) {
        hackrf_stop_rx(dev_);
        streaming_ = false;
    }
    if (fMinMHz < 1 || fMaxMHz > 7250 || fMaxMHz <= fMinMHz) return kErrBadRange;

    videoMode_ = false;
    colourMode_ = false;
    colourVideo_.stop();
    captureMode_ = false;
    const uint32_t fMax = proc_.configure(static_cast<uint32_t>(fMinMHz), static_cast<uint32_t>(fMaxMHz), fftsPerBlock);
    lnaGain_ = clampLna(lnaGain);
    vgaGain_ = clampVga(vgaGain);
    bytes_ = 0;

    // Same order as hackrf_sweep.c
    int r = hackrf_set_sample_rate_manual(dev_, SweepProcessor::kSampleRateHz, 1);
    if (r != HACKRF_SUCCESS) return r;
    r = hackrf_set_baseband_filter_bandwidth(dev_, 15000000);
    if (r != HACKRF_SUCCESS) return r;
    r = hackrf_set_vga_gain(dev_, vgaGain_);
    r |= hackrf_set_lna_gain(dev_, lnaGain_);
    if (r != HACKRF_SUCCESS) return HACKRF_ERROR_INVALID_PARAM;

    hackrf_set_amp_enable(dev_, 0);

    const uint16_t freqs[2] = {static_cast<uint16_t>(fMinMHz), static_cast<uint16_t>(fMax)};
    r = hackrf_init_sweep(dev_, freqs, 1, SweepProcessor::kBytesPerBlock,
                          SweepProcessor::kTuneStepMHz * 1000000u, SweepProcessor::kOffsetHz, INTERLEAVED);
    if (r != HACKRF_SUCCESS) return r;

    r = hackrf_start_rx_sweep(dev_, &Engine::rxCallback, this);
    if (r != HACKRF_SUCCESS) return r;
    lastRxMs_.store(0, std::memory_order_relaxed);
    startedMs_.store(nowMs(), std::memory_order_relaxed);
    streaming_ = true;

    // Built-in RF amp is ALWAYS off: the external LNA does the work.
    hackrf_set_amp_enable(dev_, 0);
    // Bias-tee must be (re)enabled after streaming starts; firmware clears it in idle.
    hackrf_set_antenna_enable(dev_, biasTee ? 1 : 0);

    LOGI("sweep %d-%u MHz lna=%u vga=%u bias=%d ffts=%d bins=%d", fMinMHz, fMax, lnaGain_, vgaGain_,
         biasTee ? 1 : 0, fftsPerBlock, proc_.binCount());
    return HACKRF_SUCCESS;
}

int Engine::stop() {
    std::lock_guard<std::mutex> lock(ctrlMtx_);
    stopReplayLocked();
    int r = HACKRF_SUCCESS;
    if (dev_ != nullptr && streaming_) {
        r = hackrf_stop_rx(dev_);
        streaming_ = false;
        hackrf_set_antenna_enable(dev_, 0);
    }
    // Release the decoder's threads and its 6 MB of rings. Done after the USB
    // stream is down, so feedIq cannot be running as it goes.
    colourMode_ = false;
    colourVideo_.stop();
    return r;
}

int Engine::setGains(int lnaGain, int vgaGain) {
    std::lock_guard<std::mutex> lock(ctrlMtx_);
    if (dev_ == nullptr) return kErrNotOpen;
    lnaGain_ = clampLna(lnaGain);
    vgaGain_ = clampVga(vgaGain);
    int r = hackrf_set_lna_gain(dev_, lnaGain_);
    if (r != HACKRF_SUCCESS) return r;
    return hackrf_set_vga_gain(dev_, vgaGain_);
}

int Engine::setBiasTee(bool on) {
    std::lock_guard<std::mutex> lock(ctrlMtx_);
    if (dev_ == nullptr) return kErrNotOpen;
    return hackrf_set_antenna_enable(dev_, on ? 1 : 0);
}

// Is the radio still delivering?
//
// This is polled twenty times a second by the frame loop, and it used to take
// ctrlMtx_ and call hackrf_is_streaming(). That mutex is held by every control
// operation on the device - startSweep, stop, setGains, setBiasTee, info -
// and each of those performs USB control transfers while holding it. So the
// frame loop blocked behind USB traffic: a gain change (two transfers) or a
// band retune (several) stalled frame production for as long as the transfers
// took, and on a HackRF powered from the phone alone those can be slow and can
// retry. Frames stopped, the waterfall froze, and the app appeared to hang.
//
// There is no need to ask libhackrf. A transfer arriving IS the evidence that
// the radio is streaming, so the USB thread stamps the time and this compares
// against it. Lock-free, no USB traffic, and it cannot be blocked by a control
// operation that is in flight.
bool Engine::hardwareStreaming() {
    if (!streaming_.load(std::memory_order_relaxed)) return false;
    const int64_t last = lastRxMs_.load(std::memory_order_relaxed);
    if (last == 0) {
        // Nothing has arrived since the sweep was started. That is normal for
        // the first moments and a fault after that, so it is measured from
        // the start instant rather than treated as healthy indefinitely -
        // which is what the previous version did, reporting a radio that
        // never delivered a single byte as streaming, for ever.
        const int64_t began = startedMs_.load(std::memory_order_relaxed);
        if (began == 0) return true;
        return (nowMs() - began) < kRxStallMs;
    }
    return (nowMs() - last) < kRxStallMs;
}

// Runs on libhackrf's USB thread. Keep it fast; never call libhackrf here.
int Engine::rxCallback(hackrf_transfer* transfer) {
    auto* self = static_cast<Engine*>(transfer->rx_ctx);
    if (self == nullptr || !self->streaming_) return 0;
    self->handleTransfer(transfer->buffer, transfer->valid_length);
    return 0;
}

void Engine::handleTransfer(const uint8_t* buf, int len) {
    // Proof of life for hardwareStreaming(), stamped on the USB thread.
    lastRxMs_.store(nowMs(), std::memory_order_relaxed);
    if (captureMode_.load(std::memory_order_relaxed)) {
        bytes_.fetch_add(static_cast<uint64_t>(len), std::memory_order_relaxed);
        int off = 0;
        if (captureSkipBytes_ > 0) {
            off = std::min(len, captureSkipBytes_);
            captureSkipBytes_ -= off;
        }
        const int fill = captureFill_.load(std::memory_order_relaxed);
        const int room = (captureWant_ - fill) * 2;
        const int take = std::min(len - off, room) & ~1;
        if (take > 0) {
            std::memcpy(captureBuf_.data() + static_cast<size_t>(fill) * 2, buf + off, static_cast<size_t>(take));
            captureFill_.store(fill + take / 2, std::memory_order_release);
        }
        return;
    }
    if (colourMode_.load(std::memory_order_relaxed)) {
        bytes_.fetch_add(static_cast<uint64_t>(len), std::memory_order_relaxed);
        // feedIq converts and queues; the decode work happens on ColourVideo's
        // own threads so this USB callback is not held up by it.
        colourVideo_.feedIq(reinterpret_cast<const int8_t*>(buf), len);
        return;
    }
    if (videoMode_.load(std::memory_order_relaxed)) {
        bytes_.fetch_add(static_cast<uint64_t>(len), std::memory_order_relaxed);
        handleVideoTransfer(reinterpret_cast<const int8_t*>(buf), len);
        return;
    }
    bytes_.fetch_add(static_cast<uint64_t>(len), std::memory_order_relaxed);
    proc_.processTransfer(buf, len);

    // Raw recording (only whole blocks)
    std::lock_guard<std::mutex> lock(recMtx_);
    if (recFile_ != nullptr) {
        const size_t whole = (static_cast<size_t>(len) / SweepProcessor::kBytesPerBlock) * SweepProcessor::kBytesPerBlock;
        if (whole > 0) {
            const size_t w = fwrite(buf, 1, whole, recFile_);
            recBytes_ += w;
            if (w != whole || recBytes_ >= recLimit_) {
                fclose(recFile_);
                recFile_ = nullptr;
                LOGI("recording finished: %llu bytes", static_cast<unsigned long long>(recBytes_.load()));
            }
        }
    }
}

int Engine::startRecording(const std::string& path, int maxSeconds) {
    std::lock_guard<std::mutex> lock(recMtx_);
    if (recFile_ != nullptr) return kErrBusy;
    if (!streaming_) return kErrNotOpen;
    FILE* f = fopen(path.c_str(), "wb");
    if (f == nullptr) return kErrFile;
    setvbuf(f, nullptr, _IOFBF, 4 * 1024 * 1024);
    RecHeader h;
    memset(&h, 0, sizeof(h));
    memcpy(h.magic, "DRSHTI01", 8);
    h.fMinMHz = proc_.fMinMHz();
    h.fMaxMHz = proc_.fMaxMHz();
    h.sampleRate = SweepProcessor::kSampleRateHz;
    h.bytesPerBlock = SweepProcessor::kBytesPerBlock;
    h.lnaGain = lnaGain_;
    h.vgaGain = vgaGain_;
    h.unixTimeMs = nowMs();
    if (fwrite(&h, sizeof(h), 1, f) != 1) {
        fclose(f);
        return kErrFile;
    }
    if (maxSeconds < 1) maxSeconds = 1;
    if (maxSeconds > 120) maxSeconds = 120;
    recLimit_ = static_cast<uint64_t>(maxSeconds) * 40000000ull;  // 20 MS/s * 2 bytes
    recBytes_ = 0;
    recFile_ = f;
    return HACKRF_SUCCESS;
}

uint64_t Engine::stopRecording() {
    std::lock_guard<std::mutex> lock(recMtx_);
    if (recFile_ != nullptr) {
        fclose(recFile_);
        recFile_ = nullptr;
    }
    return recBytes_.load();
}

int Engine::startReplay(const std::string& path, bool loop, int fftsPerBlock) {
    std::lock_guard<std::mutex> lock(ctrlMtx_);
    if (dev_ != nullptr && streaming_) {
        hackrf_stop_rx(dev_);
        streaming_ = false;
    }
    stopReplayLocked();

    FILE* f = fopen(path.c_str(), "rb");
    if (f == nullptr) return kErrFile;
    RecHeader h;
    const bool ok = fread(&h, sizeof(h), 1, f) == 1 && memcmp(h.magic, "DRSHTI01", 8) == 0 &&
                    h.bytesPerBlock == SweepProcessor::kBytesPerBlock && h.fMaxMHz > h.fMinMHz;
    fclose(f);
    if (!ok) return kErrBadFile;

    proc_.configure(h.fMinMHz, h.fMaxMHz, fftsPerBlock);
    bytes_ = 0;
    replayRun_ = true;
    replaying_ = true;
    replayThread_ = std::thread(&Engine::replayLoop, this, path, loop);
    return HACKRF_SUCCESS;
}

void Engine::stopReplayLocked() {
    replayRun_ = false;
    if (replayThread_.joinable()) replayThread_.join();
    replaying_ = false;
}

void Engine::replayLoop(std::string path, bool loop) {
    using clock = std::chrono::steady_clock;
    constexpr int kChunkBlocks = 16;
    // Real-time pacing: one block = 8192 samples at 20 MS/s = 409.6 us
    const auto chunkDuration = std::chrono::microseconds(kChunkBlocks * 4096 / 10);
    std::vector<uint8_t> buf(static_cast<size_t>(kChunkBlocks) * SweepProcessor::kBytesPerBlock);

    do {
        FILE* f = fopen(path.c_str(), "rb");
        if (f == nullptr) break;
        fseek(f, sizeof(RecHeader), SEEK_SET);
        auto next = clock::now();
        while (replayRun_) {
            const size_t n = fread(buf.data(), 1, buf.size(), f);
            const size_t whole = (n / SweepProcessor::kBytesPerBlock) * SweepProcessor::kBytesPerBlock;
            if (whole == 0) break;
            bytes_.fetch_add(whole, std::memory_order_relaxed);
            proc_.processTransfer(buf.data(), static_cast<int>(whole));
            next += chunkDuration;
            std::this_thread::sleep_until(next);
        }
        fclose(f);
    } while (loop && replayRun_);
    replaying_ = false;
}

EngineStats Engine::stats() {
    EngineStats s;
    s.bytes = bytes_.load();
    s.sweeps = proc_.sweepCount();
    s.blocks = proc_.blockCount();
    s.badBlocks = proc_.badBlocks();
    s.recBytes = recBytes_.load();
    s.streaming = streaming_.load();
    s.replaying = replaying_.load();
    {
        std::lock_guard<std::mutex> lock(recMtx_);
        s.recording = recFile_ != nullptr;
    }
    return s;
}

std::string Engine::errorName(int code) {
    switch (code) {
        case kErrNotOpen: return "HackRF not open / not streaming";
        case kErrBusy: return "Already recording";
        case kErrFile: return "Cannot open file";
        case kErrBadRange: return "Invalid frequency range";
        case kErrBadFile: return "Not a DRISHTI recording";
        case kErrNoColour: return "This build has no colour video decoder";
        default: return hackrf_error_name(static_cast<hackrf_error>(code));
    }
}

}  // namespace drishti
