// Host test for the wideband look: video-like vs Wi-Fi-like vs noise.
#include <cmath>
#include <cstdio>
#include <random>
#include <vector>

#include "../../app/src/main/cpp/wideband.h"

using drishti::Wideband;
static int failures = 0;
static void check(bool ok, const char* what) { std::printf("  [%s] %s\n", ok ? "ok" : "FAIL", what); if (!ok) ++failures; }

constexpr double kRate = 20e6;
constexpr int kN = 400000;   // 20 ms

struct Air {
    std::vector<float> re = std::vector<float>(kN, 0.f), im = std::vector<float>(kN, 0.f);
    std::mt19937 rng{1};
    void noise(double s) { std::normal_distribution<float> g(0, s); for (int i = 0; i < kN; ++i) { re[i] += g(rng); im[i] += g(rng); } }
    // band-limited noise (OFDM-like) of width bw at offset f, on during [a,b)
    void wide(double fMHz, double bwMHz, int a, int b, double amp) {
        std::normal_distribution<float> g(0, 1);
        const int taps = std::max(1, int(kRate / (bwMHz * 1e6)));
        double ar = 0, ai = 0, ph = 0;
        for (int i = a; i < b && i < kN; ++i) {
            ar += (g(rng) - ar) / taps; ai += (g(rng) - ai) / taps;
            ph += 2 * M_PI * fMHz * 1e6 / kRate;
            const double c = std::cos(ph), s = std::sin(ph), k = amp * std::sqrt(taps);
            re[i] += float(k * (ar * c - ai * s)); im[i] += float(k * (ar * s + ai * c));
        }
    }
    // analog FM video: 15.6 kHz line rate composite, 3 MHz deviation
    void fmVideo(double fMHz, double amp) {
        double ph = 0;
        for (int i = 0; i < kN; ++i) {
            const double t = i / kRate, line = std::fmod(t, 64e-6);
            const double v = line < 4.7e-6 ? -0.3 : 0.3 + 0.5 * std::sin(2 * M_PI * 1e5 * t);
            ph += 2 * M_PI * (fMHz * 1e6 + 3e6 * v) / kRate;
            re[i] += float(amp * std::cos(ph)); im[i] += float(amp * std::sin(ph));
        }
    }
    std::vector<int8_t> q() const {
        std::vector<int8_t> o(2 * kN);
        for (int i = 0; i < kN; ++i) {
            o[2 * i] = int8_t(std::max(-127.f, std::min(127.f, std::round(re[i]))));
            o[2 * i + 1] = int8_t(std::max(-127.f, std::min(127.f, std::round(im[i]))));
        }
        return o;
    }
};

static drishti::WidebandLook run(Air& a, const char* name) {
    auto q = a.q();
    auto w = Wideband::analyse(q.data(), kN, kRate);
    std::printf("  %-26s peak %+5.1f MHz %5.1f dB  width %5.1f MHz  duty %.2f  spread %4.1f dB  frames %d (%.2f ms)\n",
                name, w.peakOffsetMHz, w.peakOverFloorDb, w.occupiedMHz, w.duty, w.spreadDb, w.frames, w.medianFrameMs);
    return w;
}

int main() {
    std::printf("Wideband look\n");
    { Air a; a.noise(4); a.wide(0, 16, 0, kN, 14); auto w = run(a, "continuous OFDM 16 MHz");
      check(w.duty >= 0.95 && w.occupiedMHz >= 10, "continuous digital video: duty ~1, wide"); }
    { Air a; a.noise(4); for (int s = 0; s < kN; s += 160000) a.wide(1.0, 12, s, s + 150000, 14); auto w = run(a, "TDD video 7.5/0.5 ms");
      check(w.duty >= 0.85 && w.occupiedMHz >= 8, "TDD digital video: duty >= 0.85"); }
    { Air a; a.noise(4); std::mt19937 r(5); int t = 0;
      while (t < kN) { int len = 4000 + r() % 30000; int gap = 3000 + r() % 40000; a.wide(-2, 16, t, t + len, 14); t += len + gap; }
      auto w = run(a, "Wi-Fi frames, random gaps");
      check(w.duty < 0.7 && w.frames >= 5, "Wi-Fi: duty well below video"); }
    { Air a; a.noise(4); std::mt19937 r(6); int t = 0;
      while (t < kN) { int len = 20000 + r() % 60000; int gap = 1500 + r() % 6000; a.wide(0, 16, t, t + len, 14); t += len + gap; }
      auto w = run(a, "Wi-Fi saturated download");
      std::printf("    (saturated Wi-Fi can look busy in one look - the Kotlin rule needs 3 looks and no AP on the channel)\n");
      check(w.frames >= 3, "saturated Wi-Fi still shows its gaps as frames"); }
    { Air a; a.noise(4); a.fmVideo(3.0, 25); auto w = run(a, "analog FM video +3 MHz");
      check(w.duty >= 0.95 && w.peakOverFloorDb >= 12 && std::fabs(w.peakOffsetMHz - 3.0) < 4.0, "analog video: continuous, strong, near +3 MHz"); }
    { Air a; a.noise(4); auto w = run(a, "noise only");
      check(w.peakOverFloorDb < 6 && w.spreadDb < 3, "noise: no peak, no structure (sweep decides presence)"); }
    { Air a; a.noise(4); for (int k = 0; k < 40; ++k) a.wide(4, 1, k * 10000, k * 10000 + 600, 20); auto w = run(a, "RC-like short bursts");
      check(w.duty < 0.2, "narrow RC bursts: low duty, not video"); }
    std::printf(failures ? "\nWIDEBAND: %d FAILED\n" : "\nALL WIDEBAND TESTS PASSED\n", failures);
    return failures ? 1 : 0;
}
