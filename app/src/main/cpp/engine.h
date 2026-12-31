// DRISHTI LITE - HackRF control: open by Android fd, sweep RX, gains,
// bias-tee, raw recording and file replay.
//
// SAFETY: this engine is RECEIVE ONLY. It never calls any libhackrf TX
// function, and the built-in RF amplifier is forced OFF every time a sweep
// starts (an external LNA is used instead).
#pragma once

#include <atomic>
#include <cstdint>
#include <cstdio>
#include <mutex>
#include <vector>
#include <string>
#include <thread>

#include "hackrf.h"
#include "colour_video.h"
#include "sweep_processor.h"
#include "video_demod.h"

namespace drishti {

// Engine-specific error codes (libhackrf codes are 0 / negative > -10000)
enum EngineError {
    kErrNotOpen = -2001,
    kErrBusy = -2002,
    kErrFile = -2003,
    kErrBadRange = -2004,
    kErrBadFile = -2005,
    kErrNoColour = -2006,
};

struct EngineStats {
    uint64_t bytes = 0;        // bytes received from USB (or read in replay)
    uint64_t sweeps = 0;       // completed full-band sweeps
    uint64_t blocks = 0;       // 16 KB blocks processed
    uint64_t badBlocks = 0;    // blocks without a valid header
    uint64_t recBytes = 0;     // bytes written to the current recording
    bool streaming = false;    // hardware is streaming
    bool replaying = false;    // file replay running
    bool recording = false;
};

class Engine {
public:
    Engine();
    ~Engine();

    int init();                       // hackrf_init (once)
    int openFd(int fd);               // open HackRF from Android fd
    void close();
    bool isOpen() const { return dev_ != nullptr; }
    std::string info();               // board id, firmware, serial

    int startSweep(int fMinMHz, int fMaxMHz, int lnaGain, int vgaGain, bool biasTee, int fftsPerBlock);
    int stop();                       // stops sweep or replay
    int setGains(int lnaGain, int vgaGain);
    int setBiasTee(bool on);
    bool hardwareStreaming();         // false if the device stopped / unplugged

    int startRecording(const std::string& path, int maxSeconds);
    uint64_t stopRecording();

    int startReplay(const std::string& path, bool loop, int fftsPerBlock);

    /**
     * Fixed-tune receive, for watching an analog FPV video channel.
     *
     * Everything above sweeps: the radio retunes continuously across a band
     * and never dwells. Video needs the opposite - sit on one channel and
     * take a continuous IQ stream - so this is a second capture mode, not a
     * variation of the first.
     *
     * It is also why the second radio matters. One HackRF cannot sweep and
     * watch video at the same time; with two, one keeps searching while the
     * other looks.
     *
     * The sample rate is deliberately a parameter. Fixed-tune IQ has no
     * retune gaps, so 20 Msps is a solid 40 MB/s - more than a phone's USB 2
     * port will carry alongside the other radio's sweep. 8 to 10 Msps fits,
     * and 8 MHz is enough for an analog FPV carrier.
     */
    int startVideo(uint64_t freqHz, uint32_t sampleRateHz, int lnaGain, int vgaGain);

    /**
     * Fixed-tune receive in colour, for watching an analog FPV channel.
     *
     * Same capture mode as startVideo, but the IQ goes to the kepyur-backed
     * ColourVideo instead of the monochrome VideoDemod, and the sample rate is
     * fixed at 20 Msps because that is the only rate kepyur's front end takes.
     *
     * 20 Msps is 40 MB/s, which is the whole of a phone's USB 2 port. That is
     * the trade this mode makes and why it is separate: colour means this radio
     * cannot sweep at the same time, and on a one-radio setup it means
     * detection pauses for as long as the picture is up. Returns kErrNoColour
     * when the build has no decoder compiled in.
     */
    int startColourVideo(uint64_t freqHz, int lnaGain, int vgaGain, const ColourVideoOpts& opts);

    /** True while the colour decoder is the one being fed. */
    bool colourVideoRunning() const { return colourMode_.load(std::memory_order_relaxed); }

    /**
     * Copy the newest colour picture out as RGBA. Returns false when nothing
     * has arrived since lastSeq, so the caller keeps its existing bitmap.
     */
    bool colourVideoFrame(uint8_t* out, size_t capacity, uint64_t* lastSeq, int* width, int* height);

    ColourVideoStats colourVideoStats() const { return colourVideo_.stats(); }

    /** Carrier offset: automatic tracking, or a hand-set value for fine tuning. */
    void setColourShift(double shiftHz, bool autoMode) { colourVideo_.setShift(shiftHz, autoMode); }

    /** Comb filter and smooth lines; both take effect within a line. */
    void setColourPicture(bool comb, bool smoothLines) { colourVideo_.setPicture(comb, smoothLines); }

    /** Copy the latest picture out. Returns false if none is ready. */
    bool videoFrame(uint8_t* out, int capacity);

    /** Frames decoded, whether sync is locked, and the measured line period. */
    uint32_t videoFrames() const { return videoFrames_.load(); }
    bool videoLocked() const { return videoLocked_.load(); }
    double videoLineUs() const { return videoLineUs_.load(); }

    /**
     * Park on one frequency and record `samples` complex samples of raw IQ,
     * for the RC dwell. The first few milliseconds after the retune are
     * discarded while the synthesiser settles. Streaming continues until the
     * caller restarts the sweep; only the first `samples` are kept.
     */
    int startCapture(uint64_t freqHz, uint32_t sampleRateHz, uint32_t samples, int lnaGain, int vgaGain);
    /** Complex samples recorded so far by the current capture; -1 if none is running. */
    int captureFilled() const;
    /**
     * Move a finished capture aside so the radio can go straight back to
     * sweeping while it is analysed. Returns false if it is not finished.
     */
    bool takeCapture(double* centreMHz, double* rateHz);
    /** RC analysis of the capture last taken; fills `out` (kRcFields per emitter). Returns emitter count. */
    int analyseCapture(double* out, int maxEmitters);
    static constexpr int kRcFields = 12;
    /** Run `f` on the capture last taken, under the capture lock (DroneID path). */
    template <class F>
    auto withCapture(F&& f) {
        std::lock_guard<std::mutex> lock(captureMtx_);
        return f(analysisBuf_);
    }

    SweepProcessor& processor() { return proc_; }
    EngineStats stats();

    static std::string errorName(int code);

private:
    static int rxCallback(hackrf_transfer* transfer);
    void handleTransfer(const uint8_t* buf, int len);
    void handleVideoTransfer(const int8_t* buf, int len);
    void stopReplayLocked();
    void replayLoop(std::string path, bool loop);

    std::mutex ctrlMtx_;
    hackrf_device* dev_ = nullptr;
    bool initialised_ = false;
    SweepProcessor proc_;

    // Video capture. Guarded by videoMtx_ for the frame copy only; the
    // demodulator itself is touched solely on the USB thread.
    VideoDemod videoDemod_;
    std::mutex videoMtx_;
    std::vector<uint8_t> videoOut_;
    std::vector<float> videoWork_;
    std::atomic<bool> videoMode_{false};

    // Colour video. The decoder owns its own threads and framebuffer; this
    // engine only feeds it raw IQ from the USB thread and reads frames out.
    ColourVideo colourVideo_;
    std::atomic<bool> colourMode_{false};

    // Raw IQ capture for the RC dwell. captureBuf_ is written only on the USB
    // thread while captureMode_ is set; takeCapture() swaps it out under
    // captureMtx_ once full.
    std::atomic<bool> captureMode_{false};
    std::atomic<int> captureFill_{0};
    int captureWant_ = 0;
    int captureSkipBytes_ = 0;
    std::vector<int8_t> captureBuf_;
    std::mutex captureMtx_;
    std::vector<int8_t> analysisBuf_;
    double analysisCentreMHz_ = 0.0;
    double analysisRateHz_ = 0.0;
    double captureCentreMHz_ = 0.0;
    double captureRateHz_ = 0.0;
    std::atomic<uint32_t> videoFrames_{0};
    std::atomic<bool> videoLocked_{false};
    std::atomic<double> videoLineUs_{0.0};
    float videoLastI_ = 0.0f;
    float videoLastQ_ = 0.0f;

    /**
     * How long without a USB transfer before the radio counts as stopped.
     *
     * Generous on purpose. A band retune tears the sweep down and builds it
     * again, which takes a few hundred milliseconds of control traffic, and a
     * phone-powered HackRF can take longer. Anything tighter reports a healthy
     * radio as dead in the middle of normal AUTO-mode band switching.
     */
    static constexpr int64_t kRxStallMs = 3000;

    std::atomic<bool> streaming_{false};
    // Milliseconds of the last USB transfer to arrive. Written on the USB
    // thread, read by the liveness probe, so the probe needs no mutex and no
    // libhackrf call. See Engine::hardwareStreaming().
    std::atomic<int64_t> lastRxMs_{0};
    /** When the current sweep was started, so "nothing yet" can time out. */
    std::atomic<int64_t> startedMs_{0};
    std::atomic<uint64_t> bytes_{0};
    uint32_t lnaGain_ = 16;
    uint32_t vgaGain_ = 20;

    // recording
    std::mutex recMtx_;
    FILE* recFile_ = nullptr;
    uint64_t recLimit_ = 0;
    std::atomic<uint64_t> recBytes_{0};

    // replay
    std::thread replayThread_;
    std::atomic<bool> replayRun_{false};
    std::atomic<bool> replaying_{false};
};

// Recording file header (64 bytes, little-endian), followed by raw
// 16384-byte sweep blocks exactly as received from the HackRF.
struct RecHeader {
    char magic[8];          // "DRSHTI01"
    uint32_t fMinMHz;
    uint32_t fMaxMHz;
    uint32_t sampleRate;
    uint32_t bytesPerBlock;
    uint32_t lnaGain;
    uint32_t vgaGain;
    int64_t unixTimeMs;
    uint8_t reserved[24];
};
static_assert(sizeof(RecHeader) == 64, "RecHeader must be 64 bytes");

}  // namespace drishti
