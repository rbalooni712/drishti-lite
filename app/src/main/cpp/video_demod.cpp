#include "video_demod.h"

#include <algorithm>
#include <cmath>

namespace drishti {

void VideoDemod::configure(double sampleRateHz) {
    sampleRateHz_ = sampleRateHz;
    lineUs_ = 0.0;
    samplesPerLine_ = 0;
    lockRun_ = 0;
    row_ = 0;
    frames_ = 0;
    prev_ = 0.0f;
    primed_ = false;
    sinceSync_ = 0;
    syncLevel_ = 0.0f;
    whiteLevel_ = 1.0f;
    blankRun_ = 0;
    smooth_.assign(static_cast<size_t>(std::max(1.0, std::round(sampleRateHz * 0.5e-6))), 0.0f);
    smoothIdx_ = 0;
    smoothSum_ = 0.0f;
    // Enough for the longest line we will accept, plus slack.
    lineBuf_.assign(static_cast<size_t>(sampleRateHz * kLineMaxUs * 1e-6 * 1.5) + 16, 0.0f);
    frame_.assign(static_cast<size_t>(kWidth) * kHeight, 0);
}

int VideoDemod::fmDemodulate(const int8_t* iq, int n, float* out, float* lastI, float* lastQ) {
    int written = 0;
    float pi = *lastI;
    float pq = *lastQ;
    for (int k = 0; k + 1 < n; k += 2) {
        const float i = static_cast<float>(iq[k]);
        const float q = static_cast<float>(iq[k + 1]);
        // d/dt(phase) = (I*dQ - Q*dI) / (I^2 + Q^2)
        const float di = i - pi;
        const float dq = q - pq;
        const float mag = i * i + q * q;
        out[written++] = (mag > 1.0f) ? ((i * dq - q * di) / mag) : 0.0f;
        pi = i;
        pq = q;
    }
    *lastI = pi;
    *lastQ = pq;
    return written;
}

bool VideoDemod::feed(const float* composite, int n) {
    if (sampleRateHz_ <= 0.0) return false;

    const int minLine = static_cast<int>(sampleRateHz_ * kLineMinUs * 1e-6);
    const int maxLine = static_cast<int>(sampleRateHz_ * kLineMaxUs * 1e-6);
    // A horizontal sync pulse is the most negative excursion in composite
    // video and lasts about 4.7 us. Anything shorter is noise.
    const int syncMin = static_cast<int>(sampleRateHz_ * 3.0e-6);
    bool completed = false;

    const int sl = static_cast<int>(smooth_.size());
    for (int k = 0; k < n; ++k) {
        float v = composite[k];
        if (sl > 1) {
            smoothSum_ += v - smooth_[static_cast<size_t>(smoothIdx_)];
            smooth_[static_cast<size_t>(smoothIdx_)] = v;
            smoothIdx_ = (smoothIdx_ + 1) % sl;
            v = smoothSum_ / static_cast<float>(sl);
        }

        // Learn the extremes FROM THE SIGNAL, starting at it.
        //
        // These used to begin at 0.0 and 1.0. Until whiteLevel_ decayed to
        // where the picture actually sits - thousands of samples, since the
        // coefficient is deliberately small - the span was far too wide and
        // the sync threshold landed ABOVE blanking level. Blanking was then
        // read as sync, so the edges were found in the wrong places and the
        // picture never assembled. Seeding from the first sample removes the
        // whole warm-up period.
        if (!primed_) {
            syncLevel_ = v;
            whiteLevel_ = v + 1e-3f;
            primed_ = true;
        }
        // Asymmetric: follow a new extreme quickly, drift back from it slowly.
        // A sync tip appears once a line and must not be averaged away.
        if (v < syncLevel_) {
            syncLevel_ += (v - syncLevel_) * 0.05f;
        } else {
            syncLevel_ += (v - syncLevel_) * 0.00002f;
        }
        if (v > whiteLevel_) {
            whiteLevel_ += (v - whiteLevel_) * 0.05f;
        } else {
            whiteLevel_ += (v - whiteLevel_) * 0.00002f;
        }
        const float span = std::max(whiteLevel_ - syncLevel_, 1e-6f);
        // Sync threshold sits a quarter of the way up from the tip.
        const float syncThresh = syncLevel_ + span * 0.25f;

        if (v < syncThresh) {
            ++blankRun_;
        } else {
            if (blankRun_ >= syncMin) {
                // Falling edge of a sync pulse: one line has just ended.
                if (sinceSync_ >= minLine && sinceSync_ <= maxLine) {
                    lineUs_ = sinceSync_ * 1e6 / sampleRateHz_;
                    samplesPerLine_ = sinceSync_;
                    if (lockRun_ < kLockLines * 4) ++lockRun_;
                    if (locked()) {
                        pushLine(lineBuf_.data(), std::min<int>(sinceSync_, static_cast<int>(lineBuf_.size())));
                        if (row_ >= kHeight) {
                            row_ = 0;
                            ++frames_;
                            completed = true;
                        }
                    }
                } else if (sinceSync_ > maxLine) {
                    // Far too long: the vertical interval, or lost lock.
                    if (lockRun_ > 0) --lockRun_;
                    row_ = 0;
                }
                sinceSync_ = 0;
            }
            blankRun_ = 0;
        }

        if (sinceSync_ < static_cast<int>(lineBuf_.size())) {
            lineBuf_[static_cast<size_t>(sinceSync_)] = v;
        }
        ++sinceSync_;
        prev_ = v;
    }
    return completed;
}

void VideoDemod::pushLine(const float* line, int n) {
    if (row_ >= kHeight || n <= 0) return;
    // The buffer runs from the end of one sync pulse to the end of the next,
    // so the picture is in the MIDDLE of it: back porch first, then active
    // video, then front porch and the following sync tip. Trimming only the
    // front left that trailing sync inside the window, which put a black bar
    // down the right-hand edge of every frame and squeezed the picture.
    //
    // Of a 64 us line: ~5.7 us back porch, ~52 us active, the rest front
    // porch and sync. That is 9% in and 89% out.
    const int start = n * 9 / 100;
    const int stop = n * 89 / 100;
    const int usable = stop - start;
    if (usable <= 1) return;

    const float black = syncLevel_ + (whiteLevel_ - syncLevel_) * 0.30f;
    const float scale = 255.0f / std::max(whiteLevel_ - black, 1e-6f);
    uint8_t* out = &frame_[static_cast<size_t>(row_) * kWidth];
    for (int x = 0; x < kWidth; ++x) {
        const int src = start + usable * x / kWidth;
        const float lum = (line[src] - black) * scale;
        out[x] = static_cast<uint8_t>(std::clamp(lum, 0.0f, 255.0f));
    }
    ++row_;
}

}  // namespace drishti
