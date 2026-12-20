#include "sweep_processor.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace drishti {

namespace {
// Skip the first quarter of every block: samples right after a retune may
// still be settling. hackrf_sweep only ever uses the END of the block.
constexpr int kSettleBytes = SweepProcessor::kBytesPerBlock / 4;
constexpr int kMaxFftsPerBlock =
    (SweepProcessor::kBytesPerBlock - kSettleBytes) / (SweepProcessor::kFftSize * 2);  // 12

inline float dbOf(double lin) { return static_cast<float>(10.0 * std::log10(lin + 1e-20)); }
}  // namespace

SweepProcessor::SweepProcessor() : fft_(kFftSize) {
    window_.resize(kFftSize);
    for (int i = 0; i < kFftSize; ++i) {
        // Hann window, same as hackrf_sweep
        window_[i] = static_cast<float>(0.5 * (1.0 - std::cos(2.0 * M_PI * i / (kFftSize - 1))));
    }
    re_.resize(kFftSize);
    im_.resize(kFftSize);
    chunkAvg_.resize(kFftSize);
    chunkPeak_.resize(kFftSize);
    configure(2400, 2490, 8);
}

uint32_t SweepProcessor::roundedMaxMHz(uint32_t fMinMHz, uint32_t fMaxMHz) {
    if (fMaxMHz <= fMinMHz) fMaxMHz = fMinMHz + kTuneStepMHz;
    const uint32_t steps = 1 + (fMaxMHz - fMinMHz - 1) / kTuneStepMHz;
    return fMinMHz + steps * kTuneStepMHz;
}

uint32_t SweepProcessor::configure(uint32_t fMinMHz, uint32_t fMaxMHz, int fftsPerBlock) {
    std::lock_guard<std::mutex> lock(mtx_);
    fMinMHz_ = fMinMHz;
    fMaxMHz_ = roundedMaxMHz(fMinMHz, fMaxMHz);
    fftsPerBlock_ = std::clamp(fftsPerBlock, 1, kMaxFftsPerBlock);
    binCount_ = static_cast<int>(
        (static_cast<uint64_t>(fMaxMHz_ - fMinMHz_) * 1000000ull * kFftSize) / kSampleRateHz);
    curAvg_.assign(binCount_, 1e-20f);
    curPeak_.assign(binCount_, 1e-20f);
    aggAvgSum_.assign(binCount_, 0.0);
    aggPeak_.assign(binCount_, 0.0f);
    aggCount_ = 0;
    started_ = false;
    sweepCount_ = 0;
    badBlocks_ = 0;
    blockCount_ = 0;
    return fMaxMHz_;
}

void SweepProcessor::processTransfer(const uint8_t* buf, int len) {
    const int blocks = len / kBytesPerBlock;
    for (int b = 0; b < blocks; ++b) processBlock(buf + static_cast<size_t>(b) * kBytesPerBlock);
}

void SweepProcessor::processBlock(const uint8_t* ub) {
    blockCount_.fetch_add(1, std::memory_order_relaxed);
    if (ub[0] != 0x7F || ub[1] != 0x7F) {
        badBlocks_.fetch_add(1, std::memory_order_relaxed);
        return;
    }
    uint64_t freq = 0;
    for (int i = 9; i >= 2; --i) freq = (freq << 8) | ub[i];

    const uint64_t fMinHz = static_cast<uint64_t>(fMinMHz_) * 1000000ull;
    if (freq == fMinHz) {
        if (started_) finishSweep();
        started_ = true;
    }
    if (!started_ || freq < fMinHz) return;

    // --- FFTs across the block, average + peak per FFT bin -----------------
    const int N = kFftSize;
    std::fill(chunkAvg_.begin(), chunkAvg_.end(), 0.0f);
    std::fill(chunkPeak_.begin(), chunkPeak_.end(), 0.0f);
    const int8_t* samples = reinterpret_cast<const int8_t*>(ub);
    const float scale = 1.0f / (128.0f * N);  // int8 -> [-1,1), then 1/N like hackrf_sweep
    for (int c = 0; c < fftsPerBlock_; ++c) {
        // chunks taken from the END of the block backwards
        const int startByte = kBytesPerBlock - (c + 1) * N * 2;
        const int8_t* s = samples + startByte;
        for (int i = 0; i < N; ++i) {
            re_[i] = s[2 * i] * window_[i] * scale;
            im_[i] = s[2 * i + 1] * window_[i] * scale;
        }
        fft_.forward(re_.data(), im_.data());
        for (int i = 0; i < N; ++i) {
            const float p = re_[i] * re_[i] + im_[i] * im_[i];
            chunkAvg_[i] += p;
            if (p > chunkPeak_[i]) chunkPeak_[i] = p;
        }
    }
    const float inv = 1.0f / static_cast<float>(fftsPerBlock_);
    for (int i = 0; i < N; ++i) chunkAvg_[i] *= inv;

    // --- place the two clean 5 MHz segments into the full-band arrays ------
    const int quarter = N / 4;
    const int64_t idxA = static_cast<int64_t>((freq - fMinHz) * N / kSampleRateHz);
    const int64_t idxB = static_cast<int64_t>((freq + kSampleRateHz / 2 - fMinHz) * N / kSampleRateHz);
    const int srcA = 1 + (N * 5) / 8;
    const int srcB = 1 + N / 8;
    if (idxA >= 0 && idxA + quarter <= binCount_) {
        for (int i = 0; i < quarter; ++i) {
            curAvg_[idxA + i] = chunkAvg_[srcA + i];
            curPeak_[idxA + i] = chunkPeak_[srcA + i];
        }
    }
    if (idxB >= 0 && idxB + quarter <= binCount_) {
        for (int i = 0; i < quarter; ++i) {
            curAvg_[idxB + i] = chunkAvg_[srcB + i];
            curPeak_[idxB + i] = chunkPeak_[srcB + i];
        }
    }
}

void SweepProcessor::finishSweep() {
    std::lock_guard<std::mutex> lock(mtx_);
    for (int i = 0; i < binCount_; ++i) {
        aggAvgSum_[i] += curAvg_[i];
        if (curPeak_[i] > aggPeak_[i]) aggPeak_[i] = curPeak_[i];
    }
    ++aggCount_;
    sweepCount_.fetch_add(1, std::memory_order_relaxed);
}

int SweepProcessor::copyLatest(float* avgDb, float* peakDb, int n) {
    std::lock_guard<std::mutex> lock(mtx_);
    if (aggCount_ == 0) return 0;
    const int m = std::min(n, binCount_);
    const double inv = 1.0 / aggCount_;
    for (int i = 0; i < m; ++i) {
        if (avgDb) avgDb[i] = dbOf(aggAvgSum_[i] * inv);
        if (peakDb) peakDb[i] = dbOf(aggPeak_[i]);
    }
    std::fill(aggAvgSum_.begin(), aggAvgSum_.end(), 0.0);
    std::fill(aggPeak_.begin(), aggPeak_.end(), 0.0f);
    const int count = aggCount_;
    aggCount_ = 0;
    return count;
}

}  // namespace drishti
