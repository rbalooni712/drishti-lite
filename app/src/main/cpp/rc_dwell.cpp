#include "rc_dwell.h"

#include <algorithm>
#include <cmath>
#include <numeric>

#include "fft.h"

namespace drishti {

namespace {

constexpr int kPsdSize = 2048;
// The whole capture, as the Pi does. A cap at the first 52 ms dropped two
// thirds of the bursts and with them most of a hopper's channels.
constexpr int kPsdMaxSamples = 8000000;
constexpr double kPeakMarginDb = 6.0;
constexpr double kMinProminenceDb = 3.0;
constexpr double kMinPeakDistanceHz = 100e3;
constexpr double kDcGuardHz = 40e3;
constexpr double kUsableHalfSpanFrac = 0.45; // +-9 MHz of a 20 Msps capture
constexpr double kMinBandwidthHz = 150e3;
constexpr double kIsolationTargetRate = 2e6;

// burst_timing.py
constexpr int kEnvDecimation = 20;
constexpr double kRegularCv = 0.25;
constexpr double kContinuousDuty = 0.92;
constexpr int kMinBursts = 4;
constexpr double kBimodalityMinDb = 8.0;

// emitter_detection.py
constexpr double kBluetoothMinBurstRateHz = 1300.0;
const double kBleAdvMHz[3] = {2402.0, 2426.0, 2480.0};

double median(std::vector<double> v) {
    if (v.empty()) return 0.0;
    const size_t m = v.size() / 2;
    std::nth_element(v.begin(), v.begin() + m, v.end());
    return v[m];
}

float percentile(std::vector<float> v, double p) {
    if (v.empty()) return 0.0f;
    size_t k = static_cast<size_t>(std::floor(p / 100.0 * (v.size() - 1)));
    k = std::min(k, v.size() - 1);
    std::nth_element(v.begin(), v.begin() + k, v.end());
    return v[k];
}

struct Peak {
    double offsetHz;
    double bwHz;
    double snrDb;
};

std::vector<Peak> peaks(const int8_t* iq, int n, double rate, int maxEmitters) {
    std::vector<Peak> out;
    const int use = std::min(n, kPsdMaxSamples);
    if (use < kPsdSize) return out;
    Fft fft(kPsdSize);
    std::vector<float> win(kPsdSize), re(kPsdSize), im(kPsdSize);
    for (int i = 0; i < kPsdSize; ++i) win[i] = 0.5f - 0.5f * std::cos(2.0 * M_PI * i / (kPsdSize - 1));
    std::vector<double> acc(kPsdSize, 0.0);
    int segs = 0;
    for (int s = 0; s + kPsdSize <= use; s += kPsdSize / 2) {
        for (int i = 0; i < kPsdSize; ++i) {
            re[i] = iq[2 * (s + i)] * win[i];
            im[i] = iq[2 * (s + i) + 1] * win[i];
        }
        fft.forward(re.data(), im.data());
        for (int i = 0; i < kPsdSize; ++i) acc[i] += static_cast<double>(re[i]) * re[i] + static_cast<double>(im[i]) * im[i];
        ++segs;
    }
    if (segs == 0) return out;
    // fftshift into psd[0..N): bin k <-> frequency (k - N/2) * df
    std::vector<double> db(kPsdSize);
    for (int k = 0; k < kPsdSize; ++k) {
        const int src = (k + kPsdSize / 2) % kPsdSize;
        db[k] = 10.0 * std::log10(acc[src] / segs + 1e-20);
    }
    const double floorDb = median(db);
    const double df = rate / kPsdSize;
    const int dist = std::max(1, static_cast<int>(kMinPeakDistanceHz / df));
    const int promWin = std::max(dist, static_cast<int>(1.5e6 / df));
    for (int k = 1; k < kPsdSize - 1; ++k) {
        if (db[k] < floorDb + kPeakMarginDb) continue;
        const double f = (k - kPsdSize / 2) * df;
        if (std::fabs(f) <= kDcGuardHz || std::fabs(f) > rate * kUsableHalfSpanFrac) continue;
        bool isMax = true;
        for (int j = std::max(0, k - dist); j <= std::min(kPsdSize - 1, k + dist) && isMax; ++j) {
            if (j == k) continue;
            if (db[j] > db[k] || (db[j] == db[k] && j < k)) isMax = false;
        }
        if (!isMax) continue;
        // Prominence: drop to the higher of the two side minima before a taller sample.
        double minL = db[k], minR = db[k];
        for (int j = k - 1; j >= std::max(0, k - promWin); --j) { if (db[j] > db[k]) break; minL = std::min(minL, db[j]); }
        for (int j = k + 1; j <= std::min(kPsdSize - 1, k + promWin); ++j) { if (db[j] > db[k]) break; minR = std::min(minR, db[j]); }
        const double prom = db[k] - std::max(minL, minR);
        if (prom < kMinProminenceDb) continue;
        // Width at half prominence (scipy peak_widths rel_height=0.5).
        const double level = db[k] - prom / 2.0;
        int l = k, r = k;
        while (l > 0 && db[l - 1] > level) --l;
        while (r < kPsdSize - 1 && db[r + 1] > level) ++r;
        const double bw = std::max(kMinBandwidthHz, (r - l + 1) * df);
        out.push_back({f, bw, db[k] - floorDb});
    }
    std::sort(out.begin(), out.end(), [](const Peak& a, const Peak& b) { return a.snrDb > b.snrDb; });
    if (static_cast<int>(out.size()) > maxEmitters) out.resize(maxEmitters);
    return out;
}

// Mix the candidate to baseband and decimate with two cascaded boxcars
// (a second-order CIC), so the timing kernel sees mostly that one signal.
void isolate(const int8_t* iq, int n, double rate, double offsetHz, double bwHz,
             std::vector<float>& outRe, std::vector<float>& outIm, double& effRate) {
    double desired = std::max(bwHz * 2.5, 200e3);
    desired = std::min({desired, kIsolationTargetRate, rate});
    int factor = std::max(1, static_cast<int>(rate / desired));
    factor = std::min(factor, 50);
    effRate = rate / factor;
    outRe.clear();
    outIm.clear();
    outRe.reserve(n / factor + 1);
    outIm.reserve(n / factor + 1);
    const double w = -2.0 * M_PI * offsetHz / rate;
    const double cw = std::cos(w), sw = std::sin(w);
    double pr = 1.0, pi = 0.0;
    // Stage 1 boxcar, then stage 2 boxcar over stage-1 outputs, both of length `factor`.
    std::vector<double> r1(factor, 0.0), i1(factor, 0.0), r2(factor, 0.0), i2(factor, 0.0);
    double s1r = 0, s1i = 0, s2r = 0, s2i = 0;
    int idx = 0;
    const double norm = 1.0 / (static_cast<double>(factor) * factor);
    for (int s = 0; s < n; ++s) {
        const double xr = iq[2 * s], xi = iq[2 * s + 1];
        const double mr = xr * pr - xi * pi;
        const double mi = xr * pi + xi * pr;
        const double npr = pr * cw - pi * sw;
        pi = pr * sw + pi * cw;
        pr = npr;
        if ((s & 1023) == 0) {
            const double mag = std::sqrt(pr * pr + pi * pi);
            pr /= mag;
            pi /= mag;
        }
        s1r += mr - r1[idx]; s1i += mi - i1[idx]; r1[idx] = mr; i1[idx] = mi;
        s2r += s1r - r2[idx]; s2i += s1i - i2[idx]; r2[idx] = s1r; i2[idx] = s1i;
        idx = (idx + 1) % factor;
        if (idx == 0 && s >= 2 * factor) {
            outRe.push_back(static_cast<float>(s2r * norm));
            outIm.push_back(static_cast<float>(s2i * norm));
        }
    }
}

bool onBle(double fMHz, double guard) {
    for (double c : kBleAdvMHz) if (std::fabs(fMHz - c) <= guard) return true;
    return false;
}

bool rcTimingGate(const RcEmitter& e, double centreMHz) {
    const BurstTiming& t = e.timing;
    const bool rcBand = centreMHz <= 3000.0;
    const bool ble = onBle(e.freqMHz, 1.5);
    const bool bluetooth = e.bwMHz <= 2.5 && (t.rateHz > kBluetoothMinBurstRateHz || ble) && t.duty < 0.60;
    return rcBand
        && t.profile == BurstTiming::RC_LINK
        && (t.pfLocked || (t.pfR >= 0.80 && t.bursts >= 4 && t.gapCv <= 0.25))
        && e.bwMHz <= 2.2
        && !bluetooth
        && !ble
        && t.duty <= 0.35
        && t.medianBurstMs >= 0.15 && t.medianBurstMs <= 3.5
        && t.burstSnrDb >= 7.0;
}

}  // namespace

const std::vector<double>& RcDwell::protocolPeriodsMs() {
    static const std::vector<double> p = {1.00, 2.00, 3.00, 3.85, 4.00, 5.00, 6.67, 9.00, 10.00, 11.00, 20.00, 22.00};
    return p;
}

// Phase folding over the protocol periods.
//
// The Pi kept the period with the highest coherence, testing fast rates
// first. A link's period also folds perfectly at every period that divides
// it - a 4 ms link folds at 2 ms and at 1 ms with the same coherence - so
// with 1 ms in the list that rule reports the wrong rate. Here the LONGEST
// period that locks is kept: a whole multiple of the true period spreads
// the onsets over several phases and does not lock, so the longest locking
// period is the fundamental.
void RcDwell::phaseFold(const std::vector<double>& onsets, BurstTiming& t) {
    t.pfRateHz = 0.0; t.pfPriMs = 0.0; t.pfR = 0.0; t.pfLocked = false;
    if (onsets.size() < 4) return;
    double bestR = 0.0, bestPri = 0.0;
    double lockPri = 0.0, lockR = 0.0;
    for (double priMs : protocolPeriodsMs()) {
        const double T = priMs / 1000.0;
        double c = 0.0, s = 0.0;
        for (double o : onsets) {
            const double ph = 2.0 * M_PI * std::fmod(o - onsets[0], T) / T;
            c += std::cos(ph);
            s += std::sin(ph);
        }
        const double R = std::sqrt(c * c + s * s) / onsets.size();
        if (R > bestR) { bestR = R; bestPri = priMs; }
        if (R >= 0.85) {
            int ok = 0;
            for (size_t i = 1; i < onsets.size(); ++i) {
                const double g = onsets[i] - onsets[i - 1];
                const double rem = std::fabs(std::fmod(g + 0.5 * T, T) - 0.5 * T);
                if (rem <= 0.15 * T) ++ok;
            }
            const bool consistent = static_cast<double>(ok) / (onsets.size() - 1) >= 0.70;
            if (consistent && priMs > lockPri) { lockPri = priMs; lockR = R; }
        }
    }
    if (lockPri > 0.0) {
        t.pfPriMs = lockPri; t.pfR = lockR; t.pfLocked = true;
    } else {
        t.pfPriMs = bestPri; t.pfR = bestR;
    }
    t.pfRateHz = t.pfPriMs > 0 ? 1000.0 / t.pfPriMs : 0.0;
}

BurstTiming RcDwell::timing(const std::vector<float>& re, const std::vector<float>& im, double rate) {
    BurstTiming t;
    const size_t n = std::min(re.size(), im.size());
    std::vector<float> env;
    double eff = rate;
    if (n > static_cast<size_t>(kEnvDecimation) * 30) {
        env.reserve(n / kEnvDecimation);
        for (size_t s = 0; s + kEnvDecimation <= n; s += kEnvDecimation) {
            double a = 0.0;
            for (int k = 0; k < kEnvDecimation; ++k) a += std::sqrt(re[s + k] * re[s + k] + im[s + k] * im[s + k]);
            env.push_back(static_cast<float>(a / kEnvDecimation));
        }
        eff = rate / kEnvDecimation;
    } else {
        env.resize(n);
        for (size_t s = 0; s < n; ++s) env[s] = std::sqrt(re[s] * re[s] + im[s] * im[s]);
    }
    if (env.size() < 64) return t;
    // Light smoothing (20 us), as the Pi does, so noise does not split a burst.
    const int win = std::max(2, static_cast<int>(eff * 20e-6));
    if (static_cast<int>(env.size()) >= win) {
        std::vector<float> sm(env.size());
        double acc = 0.0;
        for (size_t i = 0; i < env.size(); ++i) {
            acc += env[i];
            if (i >= static_cast<size_t>(win)) acc -= env[i - win];
            const size_t centre = i >= static_cast<size_t>(win / 2) ? i - win / 2 : 0;
            sm[centre] = static_cast<float>(acc / std::min<size_t>(i + 1, win));
        }
        env.swap(sm);
    }
    const float lo = percentile(env, 25.0), hi = percentile(env, 99.5);
    const double ratioDb = 20.0 * std::log10((hi + 1e-12) / (lo + 1e-12));
    if (ratioDb < kBimodalityMinDb) { t.profile = BurstTiming::CONTINUOUS; t.duty = 1.0; return t; }
    const float hiTh = lo + 0.60f * (hi - lo), loTh = lo + 0.35f * (hi - lo);
    std::vector<int> starts, ends;
    bool on = false;
    size_t onCount = 0;
    for (size_t i = 0; i < env.size(); ++i) {
        const bool next = on ? env[i] > loTh : env[i] > hiTh;
        if (next && !on) starts.push_back(static_cast<int>(i));
        if (!next && on) ends.push_back(static_cast<int>(i));
        on = next;
        if (on) ++onCount;
    }
    t.duty = static_cast<double>(onCount) / env.size();
    if (t.duty > 0.99 || t.duty >= kContinuousDuty) { t.profile = BurstTiming::CONTINUOUS; return t; }
    if (!ends.empty() && !starts.empty() && ends[0] < starts[0]) ends.erase(ends.begin());
    if (starts.size() > ends.size()) starts.resize(ends.size());
    t.bursts = static_cast<int>(starts.size());
    if (t.bursts < kMinBursts) return t;
    std::vector<bool> mask(env.size(), false);
    for (size_t b = 0; b < starts.size(); ++b) for (int i = starts[b]; i < ends[b]; ++i) mask[i] = true;
    double bp = 0, np = 0;
    size_t bn = 0, nn = 0;
    for (size_t i = 0; i < env.size(); ++i) {
        const double p = static_cast<double>(env[i]) * env[i];
        if (mask[i]) { bp += p; ++bn; } else { np += p; ++nn; }
    }
    t.burstSnrDb = 10.0 * std::log10(std::max(1e-12, bn ? bp / bn : 0.0) / std::max(1e-12, nn ? np / nn : 1e-12));
    if (t.burstSnrDb < 7.0) { t.profile = BurstTiming::NOISE; return t; }
    std::vector<double> burstS, gapS;
    for (size_t b = 0; b < starts.size(); ++b) burstS.push_back(ends[b] - starts[b]);
    for (size_t b = 1; b < starts.size(); ++b) {
        const int g = starts[b] - ends[b - 1];
        if (g > 0) gapS.push_back(g);
    }
    if (gapS.size() < 2) return t;
    const double toMs = 1000.0 / eff;
    t.medianBurstMs = median(burstS) * toMs;
    t.medianGapMs = median(gapS) * toMs;
    const double gm = std::accumulate(gapS.begin(), gapS.end(), 0.0) / gapS.size();
    double var = 0.0;
    for (double g : gapS) var += (g - gm) * (g - gm);
    t.gapCv = std::sqrt(var / gapS.size()) / (gm + 1e-12);
    const double period = t.medianBurstMs + t.medianGapMs;
    t.rateHz = period > 0 ? 1000.0 / period : 0.0;
    std::vector<double> onsets;
    onsets.reserve(starts.size());
    for (int s : starts) onsets.push_back(s / eff);
    phaseFold(onsets, t);
    if (t.pfLocked && t.pfRateHz >= 50.0) t.profile = BurstTiming::RC_LINK;
    else if (t.gapCv < kRegularCv && period >= 1.4 && period <= 26.0) t.profile = BurstTiming::RC_LINK;
    else t.profile = BurstTiming::OTHER;
    return t;
}

std::vector<RcEmitter> RcDwell::analyse(const int8_t* iq, int n, double rate, double centreMHz, int maxEmitters) {
    std::vector<RcEmitter> out;
    if (iq == nullptr || n < kPsdSize) return out;
    std::vector<float> re, im;
    for (const Peak& p : peaks(iq, n, rate, maxEmitters)) {
        double eff = rate;
        isolate(iq, n, rate, p.offsetHz, p.bwHz, re, im, eff);
        if (re.size() < 256) continue;
        RcEmitter e;
        e.freqMHz = centreMHz + p.offsetHz / 1e6;
        e.bwMHz = p.bwHz / 1e6;
        e.snrDb = p.snrDb;
        e.timing = timing(re, im, eff);
        e.rcTiming = rcTimingGate(e, centreMHz);
        out.push_back(e);
    }
    // Fallback, as band_monitor._rc_dwell_cycle: when no sub-band qualified,
    // time the whole capture under a stricter gate.
    const bool anyRc = std::any_of(out.begin(), out.end(), [](const RcEmitter& e) { return e.rcTiming; });
    if (!anyRc && centreMHz <= 3000.0) {
        // The whole 20 MHz, not a filtered slice: a link that hops on every
        // packet lands each burst on a different channel, so only the
        // envelope of the entire window shows its rhythm. Block-averaged
        // magnitude to 2 Msps; timing() takes it as a real-valued signal.
        const int blk = std::max(1, static_cast<int>(rate / 2e6));
        re.assign(n / blk, 0.0f);
        im.assign(n / blk, 0.0f);
        for (int b = 0; b < n / blk; ++b) {
            double a = 0.0;
            for (int k = 0; k < blk; ++k) {
                const int s = b * blk + k;
                const double xr = iq[2 * s], xi = iq[2 * s + 1];
                a += std::sqrt(xr * xr + xi * xi);
            }
            re[b] = static_cast<float>(a / blk);
        }
        const double eff = rate / blk;
        BurstTiming t = timing(re, im, eff);
        if ((t.pfLocked || (t.pfR >= 0.86 && t.bursts >= 6 && t.gapCv <= 0.20))
            && t.profile == BurstTiming::RC_LINK && t.duty <= 0.35
            && t.medianBurstMs >= 0.15 && t.medianBurstMs <= 3.5 && t.bursts >= 4) {
            RcEmitter e;
            e.freqMHz = centreMHz;
            e.bwMHz = 1.0;
            e.snrDb = t.burstSnrDb;
            e.timing = t;
            e.rcTiming = true;
            out.push_back(e);
        }
    }
    return out;
}

}  // namespace drishti
