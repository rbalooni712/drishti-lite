#include "wideband.h"

#include <algorithm>
#include <cmath>
#include <vector>

#include "fft.h"

namespace drishti {

WidebandLook Wideband::analyse(const int8_t* iq, int n, double rateHz) {
    WidebandLook w;
    if (iq == nullptr || n < 8192 || rateHz <= 0) return w;

    // ---- spectrum: Welch, 1024-point Hann, up to 200 segments
    constexpr int N = 1024;
    static const Fft fft(N);
    std::vector<float> win(N), psd(N, 0.0f), re(N), im(N);
    for (int i = 0; i < N; ++i) win[i] = 0.5f - 0.5f * std::cos(2.0f * 3.14159265f * i / (N - 1));
    const int segs = std::min(200, n / N);
    const int stride = n / std::max(1, segs);
    for (int s = 0; s < segs; ++s) {
        const int base = s * stride;
        for (int i = 0; i < N; ++i) {
            re[i] = iq[2 * (base + i)] * win[i];
            im[i] = iq[2 * (base + i) + 1] * win[i];
        }
        fft.forward(re.data(), im.data());
        for (int i = 0; i < N; ++i) psd[(i + N / 2) % N] += re[i] * re[i] + im[i] * im[i];
    }
    // Ignore the outer 5% each side (HackRF baseband filter roll-off) and the DC bin.
    const int lo = N / 20, hi = N - N / 20;
    std::vector<float> db;
    for (int i = lo; i < hi; ++i) {
        if (std::abs(i - N / 2) <= 1) continue;
        db.push_back(10.0f * std::log10(psd[i] / std::max(1, segs) + 1e-9f));
    }
    std::vector<float> sorted(db);
    std::sort(sorted.begin(), sorted.end());
    const float floor = sorted[sorted.size() / 10];
    // Smooth over 9 bins (~175 kHz at 20 Msps) before finding the peak.
    auto smoothAt = [&](int i) {
        float a = 0; int c = 0;
        for (int k = std::max(lo, i - 4); k <= std::min(hi - 1, i + 4); ++k) {
            if (std::abs(k - N / 2) <= 1) continue;
            a += 10.0f * std::log10(psd[k] / std::max(1, segs) + 1e-9f); ++c;
        }
        return c ? a / c : floor;
    };
    int pk = lo; float pv = -1e9f;
    std::vector<float> sm(N, floor);
    for (int i = lo; i < hi; ++i) { sm[i] = smoothAt(i); if (sm[i] > pv) { pv = sm[i]; pk = i; } }
    w.peakOverFloorDb = pv - floor;
    w.peakOffsetMHz = (pk - N / 2) * rateHz / N / 1e6;
    int a = pk, b = pk;
    while (a > lo && sm[a - 1] >= pv - 10.0f) --a;
    while (b < hi - 1 && sm[b + 1] >= pv - 10.0f) ++b;
    w.occupiedMHz = (b - a + 1) * rateHz / N / 1e6;

    // ---- time: power in 10 us blocks
    const int blk = std::max(1, static_cast<int>(rateHz * 10e-6));
    const int nb = n / blk;
    if (nb < 64) return w;
    std::vector<float> p(nb);
    for (int k = 0; k < nb; ++k) {
        double e = 0;
        for (int i = k * blk; i < (k + 1) * blk; ++i) e += double(iq[2 * i]) * iq[2 * i] + double(iq[2 * i + 1]) * iq[2 * i + 1];
        p[k] = 10.0f * std::log10(static_cast<float>(e / blk) + 1e-6f);
    }
    std::vector<float> ps(p);
    std::sort(ps.begin(), ps.end());
    const float p5 = ps[ps.size() / 20], p95 = ps[ps.size() * 19 / 20];
    w.spreadDb = p95 - p5;
    if (w.spreadDb < 3.0) {
        // No on/off structure: always on. A wide signal filling the window
        // looks exactly like noise to one capture, so whether anything is
        // there at all is the sweep's call (it has a real noise floor).
        w.duty = 1.0;
        w.frames = 1;
        w.medianFrameMs = nb * 0.01;
        return w;
    }
    const float thr = p5 + 0.5f * (p95 - p5);
    int on = 0, run = 0;
    std::vector<int> runs;
    for (int k = 0; k < nb; ++k) {
        if (p[k] > thr) { ++on; ++run; }
        else if (run) { runs.push_back(run); run = 0; }
    }
    if (run) runs.push_back(run);
    w.duty = static_cast<double>(on) / nb;
    w.frames = static_cast<int>(runs.size());
    if (!runs.empty()) {
        std::nth_element(runs.begin(), runs.begin() + runs.size() / 2, runs.end());
        w.medianFrameMs = runs[runs.size() / 2] * 0.01;
    }
    return w;
}

}  // namespace drishti
