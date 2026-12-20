// Host-side test for the DRISHTI native engine (not shipped in the app).
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <random>
#include <thread>
#include <vector>
#include <fcntl.h>
#include <unistd.h>

#include "engine.h"

using namespace drishti;

static const uint32_t FMIN = 2400, FMAX = 2500;  // 5 steps of 20 MHz
static const double FS = 20e6;

struct Tone { double hz; double amp; int everyNthSweep; };

// Build one sweep-mode block for header frequency f (Hz).
static void makeBlock(uint8_t* b, uint64_t f, const std::vector<Tone>& tones, int sweepIdx, std::mt19937& rng) {
    std::normal_distribution<double> noise(0.0, 2.0);  // ~2 LSB noise
    b[0] = 0x7F; b[1] = 0x7F;
    for (int i = 0; i < 8; ++i) b[2 + i] = (f >> (8 * i)) & 0xFF;
    const double center = double(f) + 7.5e6;
    const int nSamp = (SweepProcessor::kBytesPerBlock - 10) / 2;
    int8_t* s = reinterpret_cast<int8_t*>(b + 10);
    for (int n = 0; n < nSamp; ++n) {
        double I = noise(rng), Q = noise(rng);
        for (const auto& t : tones) {
            if (t.everyNthSweep > 1 && (sweepIdx % t.everyNthSweep) != 0) continue;
            const double off = t.hz - center;
            if (std::fabs(off) >= 10e6) continue;  // outside passband
            const double ph = 2 * M_PI * off / FS * n;
            I += t.amp * std::cos(ph); Q += t.amp * std::sin(ph);
        }
        s[2 * n] = (int8_t) std::max(-127.0, std::min(127.0, std::round(I)));
        s[2 * n + 1] = (int8_t) std::max(-127.0, std::min(127.0, std::round(Q)));
    }
}

static std::vector<uint64_t> sweepOrder() {
    std::vector<uint64_t> v;
    for (uint32_t k = 0; k < (FMAX - FMIN) / 20; ++k) {
        v.push_back((uint64_t)(FMIN + 20 * k) * 1000000ull);
        v.push_back((uint64_t)(FMIN + 20 * k + 5) * 1000000ull);
    }
    return v;
}

static int peakBin(const std::vector<float>& a, int lo, int hi) {
    int best = lo; for (int i = lo; i < hi; ++i) if (a[i] > a[best]) best = i; return best;
}

int main() {
    int fails = 0;
    auto check = [&](bool ok, const char* what) { printf("[%s] %s\n", ok ? "PASS" : "FAIL", what); if (!ok) ++fails; };

    // ---- 1. Engine init + fd-open patch path (no device present) ----------
    Engine eng;
    check(eng.init() == 0, "hackrf_init with USB discovery disabled");
    int fd = open("/dev/null", O_RDWR);
    int r = eng.openFd(fd);
    printf("      openFd(/dev/null) -> %d (%s)\n", r, Engine::errorName(r).c_str());
    check(r != 0 && !eng.isOpen(), "hackrf_open_by_fd rejects a non-USB fd cleanly");
    close(fd);
    check(eng.startSweep(2400, 2490, 16, 20, false, 8) == kErrNotOpen, "startSweep without device -> kErrNotOpen");

    // ---- 2. Synthetic recording ------------------------------------------
    // Tones: strong 'video' carrier at 2441.30 MHz, weaker one at 2412.00,
    // and a 'hopping' burst at 2470.70 present only every 6th sweep.
    std::vector<Tone> tones = {{2441.30e6, 40, 1}, {2412.00e6, 12, 1}, {2470.70e6, 40, 6}};
    const char* path = "/tmp/synthetic.drs";
    FILE* f = fopen(path, "wb");
    RecHeader h; memset(&h, 0, sizeof(h)); memcpy(h.magic, "DRSHTI01", 8);
    h.fMinMHz = FMIN; h.fMaxMHz = FMAX; h.sampleRate = 20000000; h.bytesPerBlock = 16384;
    fwrite(&h, sizeof(h), 1, f);
    std::mt19937 rng(1);
    std::vector<uint8_t> blk(SweepProcessor::kBytesPerBlock);
    auto order = sweepOrder();
    const int SWEEPS = 60;
    for (int sw = 0; sw <= SWEEPS; ++sw)
        for (uint64_t fr : order) { makeBlock(blk.data(), fr, tones, sw, rng); fwrite(blk.data(), 1, blk.size(), f); }
    // one junk block (bad header) to test robustness
    memset(blk.data(), 0, blk.size()); fwrite(blk.data(), 1, blk.size(), f);
    fclose(f);

    // ---- 3. Replay through the engine, poll like the app does -----------
    check(eng.startReplay(path, false, 8) == 0, "startReplay accepts DRSHTI01 file");
    SweepProcessor& p = eng.processor();
    const int nb = p.binCount();
    printf("      bins=%d startHz=%.0f binHz=%.4f\n", nb, p.startHz(), p.binHz());
    check(nb == 2560, "100 MHz range -> 2560 bins of 39.0625 kHz");
    std::vector<float> avg(nb), peak(nb), aSum(nb, 0), pMax(nb, -300);
    int polls = 0, sweepsSeen = 0;
    for (int i = 0; i < 200 && (eng.stats().replaying || polls == 0); ++i) {
        std::this_thread::sleep_for(std::chrono::milliseconds(20));
        int c = p.copyLatest(avg.data(), peak.data(), nb);
        if (c > 0) {
            ++polls; sweepsSeen += c;
            for (int k = 0; k < nb; ++k) { aSum[k] += avg[k] * c; pMax[k] = std::max(pMax[k], peak[k]); }
        }
    }
    int c = p.copyLatest(avg.data(), peak.data(), nb);
    if (c > 0) { sweepsSeen += c; for (int k = 0; k < nb; ++k) { aSum[k] += avg[k] * c; pMax[k] = std::max(pMax[k], peak[k]); } }
    for (auto& v : aSum) v /= std::max(1, sweepsSeen);
    EngineStats st = eng.stats();
    printf("      polls=%d sweepsAggregated=%d stats.sweeps=%llu blocks=%llu bad=%llu\n", polls, sweepsSeen,
           (unsigned long long) st.sweeps, (unsigned long long) st.blocks, (unsigned long long) st.badBlocks);
    check(sweepsSeen == SWEEPS, "every completed sweep aggregated exactly once (none lost between polls)");
    check(st.badBlocks == 1, "junk block counted as bad, not processed");

    auto hzOf = [&](int bin) { return p.startHz() + (bin + 0.5) * p.binHz(); };
    auto binOf = [&](double hz) { return int((hz - p.startHz()) / p.binHz()); };
    // noise floor estimate: median of avg
    std::vector<float> sorted = aSum; std::nth_element(sorted.begin(), sorted.begin() + nb / 2, sorted.end());
    const float floorDb = sorted[nb / 2];
    printf("      noise floor (median avg) = %.1f dB\n", floorDb);

    for (auto t : tones) {
        int b0 = binOf(t.hz);
        int pbA = peakBin(aSum, std::max(0, b0 - 50), std::min(nb, b0 + 50));
        int pbP = peakBin(pMax, std::max(0, b0 - 50), std::min(nb, b0 + 50));
        printf("      tone %.2f MHz: avg peak at %.3f MHz (%.1f dB, +%.1f over floor) | peak-hold at %.3f MHz (%.1f dB)\n",
               t.hz / 1e6, hzOf(pbA) / 1e6, aSum[pbA], aSum[pbA] - floorDb, hzOf(pbP) / 1e6, pMax[pbP]);
        char msg[160];
        snprintf(msg, sizeof msg, "tone %.2f MHz located within 1 bin (peak-hold)", t.hz / 1e6);
        check(std::abs(pbP - b0) <= 1, msg);
        snprintf(msg, sizeof msg, "tone %.2f MHz clearly above floor in peak-hold (>15 dB)", t.hz / 1e6);
        check(pMax[pbP] - floorDb > 15, msg);
    }
    // the intermittent burst must stand out more in peak-hold than in average
    {
        int b0 = binOf(2470.70e6);
        float avgExcess = aSum[b0] - floorDb, peakExcess = pMax[b0] - floorDb;
        printf("      burst 2470.70: avg +%.1f dB vs peak-hold +%.1f dB\n", avgExcess, peakExcess);
        check(peakExcess > avgExcess + 3, "intermittent hopping burst is boosted by peak-hold");
    }
    // segment edges: make sure no bin stayed at the initial value (full coverage)
    int uncovered = 0; for (int k = 0; k < nb; ++k) if (aSum[k] < -150) ++uncovered;
    printf("      uncovered bins: %d\n", uncovered);
    check(uncovered == 0, "interleaved segments cover the full band with no gaps");

    // ---- 4. Throughput benchmark (single core) ---------------------------
    for (int ffts : {4, 8, 12}) {
        SweepProcessor bp; bp.configure(FMIN, FMAX, ffts);
        std::vector<std::vector<uint8_t>> blocks;
        for (uint64_t fr : order) { std::vector<uint8_t> b(16384); makeBlock(b.data(), fr, tones, 0, rng); blocks.push_back(b); }
        const int N = 20000;
        auto t0 = std::chrono::steady_clock::now();
        for (int i = 0; i < N; ++i) bp.processBlock(blocks[i % blocks.size()].data());
        double sec = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
        double bps = N / sec;
        printf("      ffts/block=%2d: %.0f blocks/s  (HackRF needs ~2441/s -> %.0f%% of one core here)\n", ffts, bps, 2441.0 / bps * 100);
    }

    printf("\n%s (%d failure%s)\n", fails ? "SOME TESTS FAILED" : "ALL TESTS PASSED", fails, fails == 1 ? "" : "s");
    return fails ? 1 : 0;
}
