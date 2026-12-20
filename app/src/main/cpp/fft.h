// DRISHTI LITE - small, dependency-free radix-2 complex FFT.
// Split real/imag float arrays, in-place, precomputed twiddles and
// bit-reversal table. Fast enough for 512-point FFTs at the HackRF sweep
// rate on any modern phone (the compiler auto-vectorises the inner loops).
#pragma once

#include <cmath>
#include <cstdint>
#include <vector>

namespace drishti {

class Fft {
public:
    explicit Fft(int n = 512) { init(n); }

    void init(int n) {
        n_ = n;
        log2n_ = 0;
        while ((1 << log2n_) < n) ++log2n_;
        // n must be a power of two
        rev_.resize(n);
        for (int i = 0; i < n; ++i) {
            int r = 0;
            for (int b = 0; b < log2n_; ++b) r |= ((i >> b) & 1) << (log2n_ - 1 - b);
            rev_[i] = r;
        }
        cos_.resize(n / 2);
        sin_.resize(n / 2);
        for (int i = 0; i < n / 2; ++i) {
            const double a = -2.0 * M_PI * i / n;
            cos_[i] = static_cast<float>(std::cos(a));
            sin_[i] = static_cast<float>(std::sin(a));
        }
    }

    int size() const { return n_; }

    // Forward FFT in place.
    void forward(float* re, float* im) const {
        const int n = n_;
        for (int i = 0; i < n; ++i) {
            const int j = rev_[i];
            if (j > i) {
                float t = re[i]; re[i] = re[j]; re[j] = t;
                t = im[i]; im[i] = im[j]; im[j] = t;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            const int half = len >> 1;
            const int step = n / len;
            for (int start = 0; start < n; start += len) {
                for (int k = 0; k < half; ++k) {
                    const float wr = cos_[k * step];
                    const float wi = sin_[k * step];
                    const int a = start + k;
                    const int b = a + half;
                    const float xr = re[b] * wr - im[b] * wi;
                    const float xi = re[b] * wi + im[b] * wr;
                    re[b] = re[a] - xr;
                    im[b] = im[a] - xi;
                    re[a] += xr;
                    im[a] += xi;
                }
            }
        }
    }

private:
    int n_ = 0;
    int log2n_ = 0;
    std::vector<int> rev_;
    std::vector<float> cos_, sin_;
};

}  // namespace drishti
