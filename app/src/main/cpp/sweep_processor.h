// DRISHTI LITE - turns HackRF sweep-mode blocks into a full-band spectrum.
//
// Port of the logic in hackrf_sweep.c (INTERLEAVED sweep style):
//  * Each 16384-byte block starts with 0x7F 0x7F + 8-byte little-endian
//    frequency f, followed by 8-bit signed IQ samples at 20 MS/s.
//  * From the FFT of a block we keep two 5 MHz segments:
//        [f, f+5 MHz)        <- FFT bins 1+5N/8 ... (negative side)
//        [f+10, f+15 MHz)    <- FFT bins 1+N/8  ... (positive side)
//    The interleaved tuning at f+5 MHz fills the gaps, so the whole range
//    is covered with the clean middle part of the filter passband.
//
// Improvement over hackrf_sweep: instead of one FFT of the last N samples,
// we run several FFTs across each block and keep both the average and the
// PEAK power per bin. Peak-hold makes short frequency-hopping bursts
// (drone control links) far more likely to be seen.
//
// Between two reads by the UI, sweeps are aggregated (mean of averages, max
// of peaks), so nothing is lost even though the UI polls at ~20 Hz while
// the hardware delivers many sweeps per second.
#pragma once

#include <atomic>
#include <cstdint>
#include <mutex>
#include <vector>

#include "fft.h"

namespace drishti {

class SweepProcessor {
public:
    // 20 Msps.
    //
    // 10 Msps was tried, to halve the USB load on a phone-powered link, and
    // reverted: at 19.53 kHz bins the detector resolves the internal notches
    // of an FM video carrier and splits one VTX into fragments. Test 10 (two
    // simultaneous VTXs) fails, with the second measured 5.4 MHz wide instead
    // of 11 and classified as Wi-Fi. Widening MERGE_GAP_MHZ does not recover
    // it - 1.5 is already the optimum, and 2.0, 2.5 and 3.0 all make more
    // tests fail. The 14% USB saving is not worth losing video detection.
    static constexpr uint32_t kSampleRateHz = 20000000;
    static constexpr uint32_t kTuneStepMHz = 20;   // = sample rate
    static constexpr uint32_t kOffsetHz = 7500000;  // = sample rate * 3/8, interleaved
    static constexpr int kBytesPerBlock = 16384;
    static constexpr int kFftSize = 512;  // 39.0625 kHz per bin

    SweepProcessor();

    // fMinMHz / fMaxMHz: requested range. fMax is rounded UP so the range is
    // a whole number of 20 MHz steps (same as hackrf_sweep). Returns the
    // rounded fMax in MHz.
    uint32_t configure(uint32_t fMinMHz, uint32_t fMaxMHz, int fftsPerBlock);

    // Process one USB transfer (any multiple of kBytesPerBlock).
    void processTransfer(const uint8_t* buf, int len);
    // Process exactly one block.
    void processBlock(const uint8_t* block);

    // Copies the aggregated spectrum (dB) since the previous call.
    // Returns how many sweeps were aggregated (0 = nothing new).
    int copyLatest(float* avgDb, float* peakDb, int n);

    int binCount() const { return binCount_; }
    double startHz() const { return static_cast<double>(fMinMHz_) * 1e6; }
    double binHz() const { return static_cast<double>(kSampleRateHz) / kFftSize; }
    uint32_t fMinMHz() const { return fMinMHz_; }
    uint32_t fMaxMHz() const { return fMaxMHz_; }

    uint64_t sweepCount() const { return sweepCount_.load(); }
    uint64_t badBlocks() const { return badBlocks_.load(); }
    uint64_t blockCount() const { return blockCount_.load(); }

    static uint32_t roundedMaxMHz(uint32_t fMinMHz, uint32_t fMaxMHz);

private:
    void finishSweep();

    Fft fft_;
    std::vector<float> window_;
    std::vector<float> re_, im_;
    std::vector<float> chunkAvg_, chunkPeak_;  // per FFT bin, linear power

    // Current sweep (written only by the streaming thread)
    std::vector<float> curAvg_, curPeak_;     // per global bin, linear
    bool started_ = false;

    // Aggregated since last copyLatest (guarded by mtx_)
    std::mutex mtx_;
    std::vector<double> aggAvgSum_;
    std::vector<float> aggPeak_;
    int aggCount_ = 0;

    uint32_t fMinMHz_ = 2400;
    uint32_t fMaxMHz_ = 2500;
    int binCount_ = 0;
    int fftsPerBlock_ = 8;

    std::atomic<uint64_t> sweepCount_{0};
    std::atomic<uint64_t> badBlocks_{0};
    std::atomic<uint64_t> blockCount_{0};
};

}  // namespace drishti
