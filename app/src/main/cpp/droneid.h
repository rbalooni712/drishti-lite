// DRISHTI LITE - DJI DroneID: detect, demodulate, turbo-decode, parse.
//
// A port of the Raspberry Pi DRISHTI project's droneid.py, droneid_decode.py,
// droneid_fec.py and droneid_frame.py, which follow the published reverse
// engineering (RUB-SysSec DroneSecurity, NDSS 2023; TS 36.211/36.212 for the
// LTE-style scrambler, turbo code and rate matching).
//
// Every decoded field is gated on BOTH checksums - the outer LTE CRC-24A and
// DJI's frame CRC-16. One passing is a candidate, never a result.
#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace drishti {

struct DroneIdFrame {
    bool crcOk = false;
    int sequence = 0;
    int stateInfo = 0;
    std::string serial;
    double lat = 0, lon = 0;          // degrees
    int heightM = 0, altitudeM = 0;
    int vNorth = 0, vEast = 0, vUp = 0; // cm/s as broadcast
    int yaw = 0;
    double pilotLat = 0, pilotLon = 0;
    double homeLat = 0, homeLon = 0;
    int productType = 0;
    std::string uuid;
};

struct DroneIdResult {
    // detection
    double peakRatio = 0, peakCorr = 0, ratio6 = 0;
    bool confirmedPair = false;
    int burstStart = -1;
    // decode
    bool decoded = false;              // CRC-24A AND CRC-16 passed
    bool crc24 = false, crc16 = false;
    double pilotMatch = -1, evmDb = 0, cfoHz = 0;
    DroneIdFrame frame;
};

class DroneId {
public:
    static constexpr double kSampleRate = 15.36e6;
    static constexpr int kFft = 1024;
    static constexpr int kBurstLen = 9880;
    static constexpr double kPeakRatio = 9.0;
    static constexpr double kMinCorr = 0.10;

    // Analyse a capture of interleaved int8 IQ at 15.36 Msps: every burst
    // whose Zadoff-Chu match clears the threshold, strongest first, each one
    // decoded. Empty when no burst was found.
    static std::vector<DroneIdResult> analyse(const int8_t* iq, int n, int maxBursts = 4);

    // Decode one burst from complex samples (exposed for the tests).
    static DroneIdResult decodeBurst(const std::vector<double>& re, const std::vector<double>& im, int burstStart);

    // ---- test-vector support: a known-answer transmitter, never put on air ----
    static std::vector<uint8_t> buildFrame(const std::string& serial, int productType, double lat, double lon,
                                           int heightM, double pilotLat, double pilotLon,
                                           double homeLat, double homeLon, int seq);
    static void synthesizeBurst(const std::vector<uint8_t>& frame, std::vector<double>& re, std::vector<double>& im);
    static bool parseFrame(const uint8_t* raw, DroneIdFrame& out);
    static uint16_t crc16(const uint8_t* d, int n);
    static uint32_t crc24a(const uint8_t* d, int n);
    static const char* productName(int productType);
};

}  // namespace drishti
