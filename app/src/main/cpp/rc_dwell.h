// DRISHTI LITE - RC control-link detection from one fixed-frequency capture.
//
// Port of the Raspberry Pi DRISHTI project's RC path:
//   emitter_detection.find_spectral_peaks   -> peaks()
//   emitter_detection.isolate_subband       -> isolate()
//   burst_timing.analyze_burst_timing       -> timing()
//   burst_timing.estimate_pri_phase_folding -> phaseFold()
//   emitter_detection.classify_emitter      -> the is_rc_timing gate in analyse()
//
// The sweep cannot see an RC link's rhythm: it visits any 1 MHz slice for
// well under a millisecond. Parking on a 20 MHz window for 150 ms lets
// enough packets land to measure the packet period, and a crystal-locked
// period at a real protocol rate is what separates a controller from
// Wi-Fi and Bluetooth. Decisions across dwells are made in Kotlin
// (RcConfirmer), exactly as detection_rules.RcConfirmer does on the Pi.
#pragma once

#include <cstdint>
#include <vector>

namespace drishti {

struct BurstTiming {
    enum Profile { INSUFFICIENT = 0, CONTINUOUS = 1, NOISE = 2, RC_LINK = 3, OTHER = 4 };
    Profile profile = INSUFFICIENT;
    int bursts = 0;
    double duty = 0.0;
    double medianBurstMs = 0.0;
    double medianGapMs = 0.0;
    double gapCv = 1.0;
    double rateHz = 0.0;
    double burstSnrDb = 0.0;
    double pfRateHz = 0.0;
    double pfPriMs = 0.0;
    double pfR = 0.0;
    bool pfLocked = false;
};

struct RcEmitter {
    double freqMHz = 0.0;      // absolute
    double bwMHz = 0.0;
    double snrDb = 0.0;        // PSD peak above the capture's median floor
    BurstTiming timing;
    bool rcTiming = false;     // passed the Pi's is_rc_timing gate
};

class RcDwell {
public:
    // Packet periods of real 2.4 GHz RC links, ms (detection_rules.RC_PROTOCOLS).
    static const std::vector<double>& protocolPeriodsMs();

    // iq: interleaved signed 8-bit I/Q, n complex samples at rateHz, tuned to centreMHz.
    static std::vector<RcEmitter> analyse(const int8_t* iq, int n, double rateHz, double centreMHz,
                                          int maxEmitters = 8);

    // Exposed for the host tests.
    static BurstTiming timing(const std::vector<float>& re, const std::vector<float>& im, double rateHz);
    static void phaseFold(const std::vector<double>& onsetsS, BurstTiming& t);
};

}  // namespace drishti
