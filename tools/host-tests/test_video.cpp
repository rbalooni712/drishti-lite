// Does the video demodulator recover a picture from composite video?
//
// Synthesises a PAL-timed composite waveform carrying a known test pattern,
// feeds it through, and checks the picture that comes out. This is the proof
// the DSP works before any hardware is built around it.

#include "video_demod.h"

#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <random>
#include <vector>

using drishti::VideoDemod;

static int failures = 0;
static void check(bool ok, const char* what) {
    std::printf("%s %s\n", ok ? "[PASS]" : "[FAIL]", what);
    if (!ok) ++failures;
}

// Composite video levels, normalised: sync tip -0.3, blanking 0.0, white 0.7.
static constexpr double kSync = -0.30;
static constexpr double kBlank = 0.0;
static constexpr double kWhite = 0.70;

/**
 * One PAL line: 4.7 us sync, 5.7 us back porch, then 52 us of picture.
 * The picture is a vertical ramp so the output can be checked for shape
 * rather than just "something arrived".
 */
static void appendLine(std::vector<float>& out, double fs, int row, int rows, bool blankLine) {
    const double lineUs = 64.0;
    const int n = static_cast<int>(fs * lineUs * 1e-6);
    const int sync = static_cast<int>(fs * 4.7e-6);
    const int porch = static_cast<int>(fs * 5.7e-6);
    for (int i = 0; i < n; ++i) {
        double v;
        if (i < sync) {
            v = kSync;
        } else if (i < sync + porch) {
            v = kBlank;
        } else if (blankLine) {
            v = kBlank;
        } else {
            // Left-to-right ramp, brightness rising down the frame.
            const double x = static_cast<double>(i - sync - porch) / (n - sync - porch);
            const double shade = 0.25 + 0.75 * (static_cast<double>(row) / rows);
            v = kBlank + (kWhite - kBlank) * x * shade;
        }
        out.push_back(static_cast<float>(v));
    }
}

int main() {
    const double fs = 12.0e6;   // 12 Msps of composite, a realistic decimated rate
    VideoDemod d;
    d.configure(fs);

    // Three fields' worth, so lock has time to establish and frames complete.
    std::vector<float> sig;
    const int rows = VideoDemod::kHeight;
    int completed = 0;
    for (int field = 0; field < 4; ++field) {
        sig.clear();
        for (int r = 0; r < rows + 20; ++r) {
            appendLine(sig, fs, r, rows, r >= rows);   // last rows blank = vertical interval
        }
        if (d.feed(sig.data(), static_cast<int>(sig.size()))) ++completed;
    }

    std::printf("  locked=%d lineUs=%.2f frames=%u\n", d.locked() ? 1 : 0, d.lineUs(), d.frameCount());
    check(d.locked(), "1a: horizontal sync locks onto a clean composite signal");
    check(std::fabs(d.lineUs() - 64.0) < 1.0, "1b: measures the PAL line period as 64 us");
    check(d.frameCount() >= 1, "1c: completes at least one frame");

    // The picture should be a ramp: dark at the left, bright at the right.
    const auto& f = d.frame();
    check(f.size() == static_cast<size_t>(VideoDemod::kWidth) * VideoDemod::kHeight,
          "2a: the frame is the declared size");
    long leftSum = 0, rightSum = 0;
    for (int y = VideoDemod::kHeight / 4; y < VideoDemod::kHeight * 3 / 4; ++y) {
        for (int x = 0; x < 40; ++x) {
            leftSum += f[static_cast<size_t>(y) * VideoDemod::kWidth + x];
            rightSum += f[static_cast<size_t>(y) * VideoDemod::kWidth + (VideoDemod::kWidth - 1 - x)];
        }
    }
    std::printf("  left=%ld right=%ld\n", leftSum, rightSum);
    check(rightSum > leftSum * 2, "2b: the ramp comes out bright on the right, dark on the left");

    // Noise alone must never produce a lock, or the UI would show static and
    // call it a drone's camera.
    VideoDemod n;
    n.configure(fs);
    std::mt19937 rng(7);
    std::normal_distribution<float> gauss(0.0f, 0.3f);
    std::vector<float> noise(static_cast<size_t>(fs * 0.05));   // 50 ms
    for (int pass = 0; pass < 6; ++pass) {
        for (auto& v : noise) v = gauss(rng);
        n.feed(noise.data(), static_cast<int>(noise.size()));
    }
    std::printf("  noise: locked=%d frames=%u\n", n.locked() ? 1 : 0, n.frameCount());
    check(!n.locked(), "3a: pure noise never locks");
    check(n.frameCount() == 0, "3b: and never produces a frame");

    // The FM demodulator itself: a constant tone must give a constant output.
    std::vector<int8_t> iq(4096);
    const double tone = 1.0e6, iqFs = 12.0e6;
    for (size_t k = 0; k + 1 < iq.size(); k += 2) {
        const double t = static_cast<double>(k / 2) / iqFs;
        iq[k] = static_cast<int8_t>(100 * std::cos(2 * M_PI * tone * t));
        iq[k + 1] = static_cast<int8_t>(100 * std::sin(2 * M_PI * tone * t));
    }
    std::vector<float> dem(iq.size() / 2);
    float li = 0, lq = 0;
    const int got = VideoDemod::fmDemodulate(iq.data(), static_cast<int>(iq.size()), dem.data(), &li, &lq);
    double sum = 0;
    for (int k = 10; k < got; ++k) sum += dem[k];
    const double mean = sum / (got - 10);
    double var = 0;
    for (int k = 10; k < got; ++k) var += (dem[k] - mean) * (dem[k] - mean);
    var /= (got - 10);
    std::printf("  fm demod: mean=%.4f sd=%.5f (expect steady)\n", mean, std::sqrt(var));
    check(got == static_cast<int>(iq.size() / 2), "4a: demodulator writes one sample per IQ pair");
    check(std::sqrt(var) < 0.02, "4b: a constant tone demodulates to a steady level");
    check(mean > 0.01, "4c: and a positive frequency gives a positive output");

    // 5. The real path: FM video as 8-bit IQ, noisy, carrier off-centre the
    // way the sweep nominates it, at the FPV look's 20 Msps, in 50 ms USB
    // chunks. The app needs two locked polls inside 450 ms. Before smoothing
    // was added this locked 0 times in 54 trials.
    {
        const double rf = 20e6;
        std::mt19937 rg(21);
        std::normal_distribution<double> gn(0.0, 1.0);
        auto comp = [&](long i) {
            const double t = i / rf, x = std::fmod(t, 64e-6);
            const long line = static_cast<long>(t / 64e-6) % 625;
            if (x < 4.7e-6) return -0.3;
            if (x < 10.4e-6 || line >= 610) return 0.0;
            return 0.7 * (0.3 + 0.7 * ((x - 10.4e-6) / 53.6e-6));
        };
        int lockedRuns = 0;
        for (int run = 0; run < 3; ++run) {
            VideoDemod v;
            v.configure(rf);
            float li = 0, lq = 0;
            double ph = 0;
            const int chunk = static_cast<int>(rf * 0.05);
            std::vector<int8_t> iqb(2 * chunk);
            std::vector<float> dm(chunk);
            const double off = 1.5e6 * run, sigma = 60.0 / std::sqrt(2.0) / std::pow(10.0, 12.0 / 20.0);
            long n0 = 0;
            int locks = 0;
            for (int poll = 0; poll < 9 && locks < 2; ++poll) {
                for (int k = 0; k < chunk; ++k) {
                    ph += 2 * M_PI * (off + 3e6 * comp(n0 + k)) / rf;
                    iqb[2 * k] = static_cast<int8_t>(std::max(-127.0, std::min(127.0, std::round(60 * std::cos(ph) + sigma * gn(rg)))));
                    iqb[2 * k + 1] = static_cast<int8_t>(std::max(-127.0, std::min(127.0, std::round(60 * std::sin(ph) + sigma * gn(rg)))));
                }
                n0 += chunk;
                const int got = VideoDemod::fmDemodulate(iqb.data(), 2 * chunk, dm.data(), &li, &lq);
                v.feed(dm.data(), got);
                if (v.locked() && v.lineUs() > 61 && v.lineUs() < 67) ++locks;
            }
            if (locks >= 2) ++lockedRuns;
        }
        std::printf("  RF path, 20 Msps, 12 dB, carrier 0/1.5/3 MHz off: %d/3 locked within 450 ms\n", lockedRuns);
        check(lockedRuns == 3, "5a: a noisy off-centre FM video carrier locks inside one FPV look");
    }

    std::printf(failures == 0 ? "\nALL VIDEO TESTS PASSED\n" : "\n%d VIDEO TEST(S) FAILED\n", failures);
    return failures == 0 ? 0 : 1;
}
