// DRISHTI LITE - is there a wide, continuous transmitter in this window?
//
// Video transmitters (analog FM or digital OFDM) put out a wide signal almost
// all the time. Wi-Fi of the same width transmits in short frames with random
// gaps (CSMA), and its airtime changes from moment to moment. One short IQ
// capture is enough to measure the two things that separate them: how wide
// the strongest emission is, and what fraction of the time it is on.
#pragma once

#include <cstdint>

namespace drishti {

struct WidebandLook {
    double peakOffsetMHz = 0;   // strongest emission, relative to the tuned centre
    double peakOverFloorDb = 0; // its PSD peak above the window's quietest 10%
    double occupiedMHz = 0;     // contiguous width within 10 dB of the peak
    double duty = 0;            // on-fraction of 10 us blocks; 1.0 also when no on/off structure
                                // at all (the caller must already know a signal is there)
    double spreadDb = 0;        // 95th minus 5th percentile block power
    int frames = 0;             // on-bursts seen
    double medianFrameMs = 0;
};

class Wideband {
public:
    // iq: interleaved int8, n complex samples at rateHz.
    static WidebandLook analyse(const int8_t* iq, int n, double rateHz);
};

}  // namespace drishti
