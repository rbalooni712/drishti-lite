// Host test for rc_dwell: synthetic 20 Msps captures, 150 ms each.
#include <cmath>
#include <cstdio>
#include <random>
#include <vector>

#include "../../app/src/main/cpp/rc_dwell.h"

using drishti::RcDwell;
using drishti::RcEmitter;

static int failures = 0;
static void check(bool ok, const char* what) {
    std::printf("  [%s] %s\n", ok ? "ok" : "FAIL", what);
    if (!ok) ++failures;
}

constexpr double kRate = 20e6;
constexpr int kN = 3000000;
constexpr double kCentre = 2440.0;

struct Air {
    double centre = kCentre;
    std::vector<float> re = std::vector<float>(kN, 0.0f), im = std::vector<float>(kN, 0.0f);
    std::mt19937 rng{7};
    void noise(double sigma) {
        std::normal_distribution<float> g(0.0f, static_cast<float>(sigma));
        for (int i = 0; i < kN; ++i) { re[i] += g(rng); im[i] += g(rng); }
    }
    // A narrowband GFSK-like burst: carrier at fMHz with a little random FM.
    void burst(double fMHz, int start, int len, double amp, double fmHz = 150e3) {
        std::uniform_int_distribution<int> bit(0, 1);
        double ph = 0.0;
        const double f0 = (fMHz - centre) * 1e6;
        int sym = 0, symLen = static_cast<int>(kRate / 1e6);  // 1 Msym/s
        double dev = 0.0;
        for (int i = start; i < start + len && i < kN; ++i) {
            if (sym-- <= 0) { dev = bit(rng) ? fmHz : -fmHz; sym = symLen; }
            ph += 2.0 * M_PI * (f0 + dev) / kRate;
            re[i] += static_cast<float>(amp * std::cos(ph));
            im[i] += static_cast<float>(amp * std::sin(ph));
        }
    }
    // Wideband noise-like burst (OFDM-ish): band-limited noise around fMHz, width bwMHz.
    void wide(double fMHz, double bwMHz, int start, int len, double amp) {
        std::normal_distribution<float> g(0.0f, 1.0f);
        const int taps = std::max(1, static_cast<int>(kRate / (bwMHz * 1e6)));
        double ar = 0, ai = 0;
        double ph = 0.0;
        const double f0 = (fMHz - centre) * 1e6;
        for (int i = start; i < start + len && i < kN; ++i) {
            ar += (g(rng) - ar) / taps; ai += (g(rng) - ai) / taps;
            ph += 2.0 * M_PI * f0 / kRate;
            const double c = std::cos(ph), s = std::sin(ph);
            re[i] += static_cast<float>(amp * std::sqrt(taps) * (ar * c - ai * s));
            im[i] += static_cast<float>(amp * std::sqrt(taps) * (ar * s + ai * c));
        }
    }
    std::vector<int8_t> q() const {
        std::vector<int8_t> o(2 * kN);
        for (int i = 0; i < kN; ++i) {
            o[2 * i] = static_cast<int8_t>(std::max(-127.0f, std::min(127.0f, std::round(re[i]))));
            o[2 * i + 1] = static_cast<int8_t>(std::max(-127.0f, std::min(127.0f, std::round(im[i]))));
        }
        return o;
    }
};

static const RcEmitter* bestRc(const std::vector<RcEmitter>& es) {
    const RcEmitter* b = nullptr;
    for (const auto& e : es) if (e.rcTiming && (!b || e.snrDb > b->snrDb)) b = &e;
    return b;
}

static void dump(const char* name, const std::vector<RcEmitter>& es) {
    std::printf("  %s: %zu emitters\n", name, es.size());
    for (const auto& e : es)
        std::printf("    %.2f MHz bw %.2f snr %.1f | prof %d nb %d duty %.3f burst %.2fms gapcv %.2f pri %.2f R %.2f lock %d | rc %d\n",
                    e.freqMHz, e.bwMHz, e.snrDb, e.timing.profile, e.timing.bursts, e.timing.duty, e.timing.medianBurstMs,
                    e.timing.gapCv, e.timing.pfPriMs, e.timing.pfR, e.timing.pfLocked, e.rcTiming);
}

int main() {
    std::printf("RC dwell analysis\n");
    // Phase folding on its own: onsets every 4 ms with 75% missing.
    {
        std::vector<double> on;
        std::mt19937 r(3);
        for (int k = 0; k < 37; ++k) if (r() % 4 == 0 || k % 9 == 0) on.push_back(k * 0.004 + 1e-5 * (r() % 3));
        drishti::BurstTiming t;
        RcDwell::phaseFold(on, t);
        std::printf("  fold: %zu onsets -> %.2f ms R %.2f lock %d\n", on.size(), t.pfPriMs, t.pfR, t.pfLocked);
        check(t.pfLocked && std::fabs(t.pfPriMs - 4.0) < 0.01, "sparse 4 ms onsets fold to 4 ms, not 2 or 1");
    }
    // A. ELRS-like 250 Hz link, hopping every 4 packets across 2400-2480.
    {
        Air a; a.noise(3.0);
        std::mt19937 r(11);
        double f = 2436.0;
        for (int k = 0; k * 80000 < kN; ++k) {
            if (k % 4 == 0) f = 2400.0 + (r() % 80);
            if (std::fabs(f - kCentre) < 9.0) a.burst(f, k * 80000, 12000, 40.0);   // 0.6 ms burst every 4 ms
        }
        // a co-channel Wi-Fi network too, so the link is not alone
        for (int k = 0; k < 40; ++k) a.wide(2437.0, 16.0, 30000 + k * 73000 + (r() % 20000), 3000 + (r() % 30000), 4.0);
        auto q = a.q();
        auto es = RcDwell::analyse(q.data(), kN, kRate, kCentre);
        dump("ELRS 250 Hz", es);
        const RcEmitter* b = bestRc(es);
        check(b != nullptr, "an ELRS-like controller qualifies");
        check(b && std::fabs(b->timing.pfPriMs - 4.0) < 0.05, "and its period reads 4.0 ms");
    }
    // B. FrSky-like 9 ms link hopping every packet over 47 channels.
    {
        Air a; a.noise(3.0);
        std::mt19937 r(5);
        int hits = 0;
        for (int k = 0; k * 180000 < kN; ++k) {
            const double f = 2404.0 + 1.5 * (r() % 47);
            if (std::fabs(f - kCentre) < 9.0) { a.burst(f, k * 180000, 20000, 40.0); ++hits; }
        }
        auto q = a.q();
        auto es = RcDwell::analyse(q.data(), kN, kRate, kCentre);
        std::printf("  (%d packets landed in the window)\n", hits);
        dump("FrSky 9 ms", es);
        const RcEmitter* b = bestRc(es);
        check(b != nullptr && std::fabs(b->timing.pfPriMs - 9.0) < 0.05,
              "a per-packet hopper is caught by the whole-window rhythm at 9 ms");
    }
    // S1. Sub-GHz: ELRS 900-style 200 Hz link inside India's 865-867 MHz band,
    // hopping per packet over 0.25 MHz-spaced channels (the IN866 domain).
    {
        Air a; a.centre = 866.0; a.noise(3.0);
        std::mt19937 r(21);
        for (int k = 0; k * 100000 < kN; ++k) {
            const double f = 865.125 + 0.25 * (r() % 8);
            a.burst(f, k * 100000, 30000, 40.0, 60e3);            // 1.5 ms every 5 ms
        }
        auto q = a.q();
        auto es = RcDwell::analyse(q.data(), kN, kRate, 866.0);
        dump("ELRS 900 (IN866) 200 Hz", es);
        const RcEmitter* b = bestRc(es);
        check(b != nullptr && std::fabs(b->timing.pfPriMs - 5.0) < 0.05 && b->freqMHz > 864.5 && b->freqMHz < 867.5,
              "sub-GHz: a 200 Hz hopper in 865-867 MHz reads 5.0 ms");
    }
    // S2. Crossfire-style 150 Hz link hopping 860-870 MHz.
    {
        Air a; a.centre = 866.0; a.noise(3.0);
        std::mt19937 r(22);
        for (int k = 0; k * 133333 < kN; ++k) {
            const double f = 860.5 + 0.5 * (r() % 19);
            a.burst(f, k * 133333, 16000, 40.0, 80e3);            // 0.8 ms every 6.67 ms
        }
        auto q = a.q();
        auto es = RcDwell::analyse(q.data(), kN, kRate, 866.0);
        dump("Crossfire-style 150 Hz", es);
        const RcEmitter* b = bestRc(es);
        check(b != nullptr && std::fabs(b->timing.pfPriMs - 6.67) < 0.1, "sub-GHz: a 150 Hz hopper reads 6.67 ms");
    }
    // C. BLE advertising at 2426 MHz: irregular ~20-100 ms intervals.
    {
        Air a; a.centre = 2430.0; a.noise(3.0);
        std::mt19937 r(9);
        int t0 = 10000;
        while (t0 < kN) { a.burst(2426.0, t0, 7000, 40.0, 250e3); t0 += 400000 + (r() % 1200000); }
        auto q = a.q();
        auto es = RcDwell::analyse(q.data(), kN, kRate, 2430.0);
        dump("BLE adv", es);
        check(bestRc(es) == nullptr, "Bluetooth advertising never qualifies");
    }
    // D. Busy Wi-Fi only.
    {
        Air a; a.noise(3.0);
        std::mt19937 r(13);
        int t0 = 0;
        while (t0 < kN) { const int len = 4000 + (r() % 60000); a.wide(2437.0, 16.0, t0, len, 6.0); t0 += len + 2000 + (r() % 40000); }
        auto q = a.q();
        auto es = RcDwell::analyse(q.data(), kN, kRate, kCentre);
        dump("Wi-Fi", es);
        check(bestRc(es) == nullptr, "busy Wi-Fi never qualifies");
    }
    // E. Noise, F. a steady carrier.
    {
        Air a; a.noise(3.0);
        auto q = a.q();
        check(bestRc(RcDwell::analyse(q.data(), kN, kRate, kCentre)) == nullptr, "noise never qualifies");
        Air b; b.noise(3.0); b.burst(2445.0, 0, kN, 30.0, 0.0);
        auto q2 = b.q();
        check(bestRc(RcDwell::analyse(q2.data(), kN, kRate, kCentre)) == nullptr, "a steady carrier never qualifies");
    }
    // G. A periodic transmitter on 5.8 GHz is never an RC link (Pi: RC is 2.4 GHz only).
    {
        Air a; a.centre = 5800.0; a.noise(3.0);
        for (int k = 0; k * 80000 < kN; ++k) a.burst(5803.0, k * 80000, 12000, 40.0);
        auto q = a.q();
        check(bestRc(RcDwell::analyse(q.data(), kN, kRate, 5800.0)) == nullptr, "nothing on 5.8 GHz is called RC");
    }
    std::printf(failures ? "%d RC DWELL TEST(S) FAILED\n" : "ALL RC DWELL TESTS PASSED\n", failures);
    return failures ? 1 : 0;
}
