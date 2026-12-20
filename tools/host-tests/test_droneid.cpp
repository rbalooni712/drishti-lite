// Host test for the DroneID chain. Known-answer bursts come from the Raspberry
// Pi DRISHTI project's Python encoder (tools/host-tests/droneid-vectors), so
// the C++ decoder is checked against an independent implementation, not
// against itself. Build:
//   g++ -std=c++17 -O2 -I app/src/main/cpp tools/host-tests/test_droneid.cpp
//       app/src/main/cpp/droneid.cpp -o test_droneid; ./test_droneid <vector dir>
#include "droneid.h"

#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <random>
#include <string>
#include <vector>

using drishti::DroneId;
static int fails = 0;
#define CHECK(c, msg) do { if (c) std::printf("  ok   %s\n", msg); else { std::printf("  FAIL %s\n", msg); ++fails; } } while (0)

static std::vector<int8_t> load(const std::string& p) {
    std::ifstream f(p, std::ios::binary);
    return std::vector<int8_t>((std::istreambuf_iterator<char>(f)), {});
}

int main(int argc, char** argv) {
    const std::string dir = argc > 1 ? argv[1] : "tools/host-tests/droneid-vectors";
    auto frameBytes = load(dir + "/frame1.bin");
    CHECK(frameBytes.size() == 91, "Pi frame vector present (91 bytes)");
    std::vector<uint8_t> f1(frameBytes.begin(), frameBytes.end());

    std::printf("[1] frame layer\n");
    CHECK(DroneId::crc16(f1.data(), 91) == 0, "CRC-16 of Pi frame zeroes");
    drishti::DroneIdFrame fr;
    CHECK(DroneId::parseFrame(f1.data(), fr), "parse Pi frame");
    CHECK(fr.serial == "1581F5FKD229400B", "serial");
    CHECK(std::fabs(fr.lat - 28.6139) < 1e-5 && std::fabs(fr.lon - 77.2090) < 1e-5, "drone position");
    CHECK(std::fabs(fr.homeLat - 28.6100) < 1e-5 && std::fabs(fr.homeLon - 77.2049) < 1e-5, "home (lon-first order)");
    CHECK(std::fabs(fr.pilotLat - 28.6101) < 1e-5, "pilot position");
    CHECK(fr.productType == 63 && std::string(DroneId::productName(63)) == "Mini 2", "product type");
    auto mine = DroneId::buildFrame("1581F5FKD229400B", 63, 28.6139, 77.2090, 87, 28.6101, 77.2050, 28.6100, 77.2049, 321);
    CHECK(mine == f1, "C++ frame builder == Pi frame builder, byte for byte");

    std::printf("[2] transmitter cross-check\n");
    {
        std::ifstream f(dir + "/burst1.f64", std::ios::binary);
        std::vector<double> py(2 * DroneId::kBurstLen);
        f.read(reinterpret_cast<char*>(py.data()), static_cast<std::streamsize>(py.size() * sizeof(double)));
        std::vector<double> re, im;
        DroneId::synthesizeBurst(f1, re, im);
        double err = 0, pw = 0;
        for (int i = 0; i < DroneId::kBurstLen; ++i) {
            err += std::pow(re[i] - py[2 * i], 2) + std::pow(im[i] - py[2 * i + 1], 2);
            pw += py[2 * i] * py[2 * i] + py[2 * i + 1] * py[2 * i + 1];
        }
        char m[96]; std::snprintf(m, sizeof m, "C++ burst matches Pi burst (rel err %.1e)", std::sqrt(err / pw));
        CHECK(re.size() == 9880u && err / pw < 1e-20, m);
    }

    std::printf("[3] decode Pi-made captures (int8, as the HackRF delivers)\n");
    struct C { const char* name; bool mustDecode; };
    const C cases[] = {{"clean", true}, {"cfo12k", true}, {"cfoneg30k", true}, {"snr10", true}, {"snr6", false}};
    for (const C& c : cases) {
        auto iq = load(dir + "/" + c.name + ".cs8");
        auto t0 = std::chrono::steady_clock::now();
        auto r = DroneId::analyse(iq.data(), static_cast<int>(iq.size() / 2));
        double ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
        bool dec = !r.empty() && r[0].decoded && r[0].frame.serial == "1581F5FKD229400B";
        char m[200];
        std::snprintf(m, sizeof m, "%-10s detected=%d pair=%d decoded=%d ratio=%.0f pilot=%.0f%% cfo=%+.0fHz (%.0f ms)%s",
                      c.name, !r.empty(), !r.empty() && r[0].confirmedPair, dec, r.empty() ? 0 : r[0].peakRatio,
                      r.empty() ? 0 : r[0].pilotMatch * 100, r.empty() ? 0 : r[0].cfoHz, ms,
                      c.mustDecode ? "" : "  (limit case; Python also fails)");
        if (c.mustDecode) CHECK(dec && r[0].crc24 && r[0].crc16, m);
        else { std::printf("  info %s\n", m); CHECK(!(!r.empty() && r[0].decoded && r[0].frame.serial != "1581F5FKD229400B"), "limit case never yields a wrong frame"); }
    }

    std::printf("[4] two drones in one capture\n");
    {
        auto iq = load(dir + "/two.cs8");
        auto r = DroneId::analyse(iq.data(), static_cast<int>(iq.size() / 2));
        int a = 0, b = 0;
        for (auto& x : r) if (x.decoded) { a += x.frame.serial == "1581F5FKD229400B"; b += x.frame.serial == "3NZCJ7R00A1234"; }
        CHECK(a == 1 && b == 1, "both serials decoded, once each");
    }

    std::printf("[5] no false detections\n");
    for (const char* n : {"noise", "wifi"}) {
        auto iq = load(dir + "/" + std::string(n) + ".cs8");
        auto r = DroneId::analyse(iq.data(), static_cast<int>(iq.size() / 2));
        bool anyDecoded = false; for (auto& x : r) anyDecoded |= x.decoded;
        char m[96]; std::snprintf(m, sizeof m, "%s: %zu detections, decoded=%d", n, r.size(), anyDecoded);
        CHECK(r.empty() && !anyDecoded, m);
    }
    {
        std::vector<int8_t> z(400000, 0);
        auto r = DroneId::analyse(z.data(), 200000);
        bool d = false; for (auto& x : r) d |= x.decoded;
        CHECK(!d, "silent (all-zero) capture never decodes");
    }

    std::printf("[6] full-length live capture (640 ms, 9.8 M samples) timing\n");
    {
        auto burst = load(dir + "/snr10.cs8");
        std::vector<int8_t> big(2 * 9830400);
        std::mt19937 g(3); std::normal_distribution<double> nd(0, 6);
        for (auto& v : big) v = static_cast<int8_t>(std::lround(std::max(-127.0, std::min(127.0, nd(g)))));
        std::memcpy(big.data() + 2 * 6100000, burst.data(), burst.size());
        auto t0 = std::chrono::steady_clock::now();
        auto r = DroneId::analyse(big.data(), 9830400);
        double ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
        char m[96]; std::snprintf(m, sizeof m, "burst found and decoded inside 640 ms capture (%.0f ms on host)", ms);
        CHECK(!r.empty() && r[0].decoded, m);
    }
    std::printf(fails ? "\nDRONEID: %d FAILED\n" : "\nDRONEID: all passed\n", fails);
    return fails ? 1 : 0;
}
