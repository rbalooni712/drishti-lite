#include "droneid.h"

#include "fft.h"

#include <algorithm>
#include <cmath>
#include <complex>
#include <cstring>

namespace drishti {

namespace {

using cd = std::complex<double>;
using cf = std::complex<float>;

constexpr int N = DroneId::kFft;
constexpr int kCp[9] = {80, 72, 72, 72, 72, 72, 72, 72, 80};
constexpr int kZcSym[2] = {3, 5};
constexpr int kPilotSym = 0;
constexpr int kDataSym[6] = {1, 2, 4, 6, 7, 8};
constexpr int kBitsPerSym = 1200;
constexpr int kRateMatched = 7200;
constexpr int kK = 1408;          // turbo block size (176 bytes)
constexpr int kD = kK + 4;        // per-stream length after tail
constexpr int kPayload = 176;
constexpr int kFrameLen = 91;
constexpr double kQ = 0.70710678118654752440;  // QPSK amplitude
constexpr double kCoordScale = 10000000.0 / 57.2957795785523;
const double kPi = std::acos(-1.0);

// ---------------------------------------------------------------- FFT (double)
void fftInPlace(std::vector<cd>& a, bool inverse) {
    const int n = static_cast<int>(a.size());
    for (int i = 1, j = 0; i < n; ++i) {
        int bit = n >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) std::swap(a[i], a[j]);
    }
    for (int len = 2; len <= n; len <<= 1) {
        const double ang = 2 * kPi / len * (inverse ? 1 : -1);
        const cd wl(std::cos(ang), std::sin(ang));
        for (int i = 0; i < n; i += len) {
            cd w(1);
            for (int j = 0; j < len / 2; ++j) {
                const cd u = a[i + j], v = a[i + j + len / 2] * w;
                a[i + j] = u + v;
                a[i + j + len / 2] = u - v;
                w *= wl;
            }
        }
    }
    if (inverse) for (auto& x : a) x /= n;
}

// fftshift for even N: swap halves.
void shift(std::vector<cd>& a) { std::rotate(a.begin(), a.begin() + a.size() / 2, a.end()); }

const std::vector<int>& carriers() {
    static std::vector<int> c = [] {
        std::vector<int> v;
        for (int i = 212; i <= 812; ++i) if (i != 512) v.push_back(i);
        return v;
    }();
    return c;
}

// Time-domain Zadoff-Chu symbol (droneid.zadoff_chu_sequence).
std::vector<cd> zc(int root) {
    const int L = 601;
    std::vector<cd> seq;
    for (int n = 0; n < L; ++n) {
        if (n == L / 2) continue;
        const double ph = -kPi * root * static_cast<double>(n) * (n + 1) / L;
        seq.emplace_back(std::cos(ph), std::sin(ph));
    }
    std::vector<cd> spec(N, 0.0);
    const auto& c = carriers();
    for (size_t k = 0; k < c.size(); ++k) spec[c[k]] = seq[k];
    shift(spec);
    fftInPlace(spec, true);
    return spec;
}
const std::vector<cd>& zc4() { static std::vector<cd> t = zc(600); return t; }
const std::vector<cd>& zc6() { static std::vector<cd> t = zc(147); return t; }

std::vector<std::pair<int, int>> symbolOffsets() {
    std::vector<std::pair<int, int>> o;
    int pos = 0;
    for (int cp : kCp) { o.emplace_back(pos, pos + cp); pos += cp + N; }
    return o;
}

// ---------------------------------------------------------------- scrambler
const std::vector<uint8_t>& scrambler() {
    static std::vector<uint8_t> s = [] {
        const int nc = 1600, num = kRateMatched, total = nc + num + 31;
        const int msbFirst[31] = {0,0,1, 0,0,1,0, 0,0,1,1, 0,1,0,0, 0,1,0,1, 0,1,1,0, 0,1,1,1, 1,0,0,0};
        std::vector<uint8_t> x1(total, 0), x2(total, 0);
        x1[0] = 1;
        for (int i = 0; i < 31; ++i) x2[i] = static_cast<uint8_t>(msbFirst[30 - i]);
        for (int n = 0; n < total - 31; ++n) {
            x1[n + 31] = (x1[n + 3] ^ x1[n]) & 1;
            x2[n + 31] = (x2[n + 3] ^ x2[n + 2] ^ x2[n + 1] ^ x2[n]) & 1;
        }
        std::vector<uint8_t> out(num);
        for (int i = 0; i < num; ++i) out[i] = x1[nc + i] ^ x2[nc + i];
        return out;
    }();
    return s;
}

// ---------------------------------------------------------------- turbo code
struct Trellis {
    int next[8][2], parity[8][2], tailIn[8], tailPar[8], tailNext[8];
    Trellis() {
        for (int s = 0; s < 8; ++s) {
            const int r1 = (s >> 2) & 1, r2 = (s >> 1) & 1, r3 = s & 1;
            for (int u = 0; u < 2; ++u) {
                const int a = u ^ r2 ^ r3;
                parity[s][u] = a ^ r1 ^ r3;
                next[s][u] = (a << 2) | (r1 << 1) | r2;
            }
            tailIn[s] = r2 ^ r3;
            tailPar[s] = r1 ^ r3;
            tailNext[s] = (r1 << 1) | r2;
        }
    }
};
const Trellis& tr() { static Trellis t; return t; }

const std::vector<int>& qpp() {
    static std::vector<int> p = [] {
        std::vector<int> v(kK);
        for (long long i = 0; i < kK; ++i) v[i] = static_cast<int>((43 * i + 88 * i * i) % kK);
        return v;
    }();
    return p;
}
const std::vector<int>& qppInv() {
    static std::vector<int> p = [] {
        std::vector<int> v(kK);
        for (int i = 0; i < kK; ++i) v[qpp()[i]] = i;
        return v;
    }();
    return p;
}

// Rate-matching plan: output position -> (stream, index). TS 36.212 5.1.4.1.
struct Plan { std::vector<int> stream, index; };
const Plan& plan() {
    static Plan p = [] {
        const int perm[32] = {0,16,8,24,4,20,12,28,2,18,10,26,6,22,14,30,1,17,9,25,5,21,13,29,3,19,11,27,7,23,15,31};
        const int cols = 32, rows = (kD + cols - 1) / cols, kpi = rows * cols, dummy = kpi - kD;
        std::vector<int> v01(kpi), v2(kpi);
        for (int k = 0; k < kpi; ++k) {
            const int col = k / rows, row = k % rows;
            v01[k] = row * cols + perm[col] - dummy;
            v2[k] = (perm[col] + cols * row + 1) % kpi - dummy;
        }
        const int ncb = 3 * kpi;
        std::vector<int> ws(ncb), wi(ncb);
        for (int k = 0; k < kpi; ++k) { ws[k] = 0; wi[k] = v01[k]; }
        for (int k = 0; k < kpi; ++k) {
            ws[kpi + 2 * k] = 1; wi[kpi + 2 * k] = v01[k];
            ws[kpi + 2 * k + 1] = 2; wi[kpi + 2 * k + 1] = v2[k];
        }
        const int k0 = rows * (2 * ((ncb + 8 * rows - 1) / (8 * rows)) * 0 + 2);
        Plan r;
        int j = 0;
        while (static_cast<int>(r.stream.size()) < kRateMatched) {
            const int pos = (k0 + j) % ncb;
            ++j;
            if (wi[pos] < 0) continue;
            r.stream.push_back(ws[pos]);
            r.index.push_back(wi[pos]);
        }
        return r;
    }();
    return p;
}

constexpr double kNegInf = -1.0e9;

// Max-log-MAP over one constituent code; returns extrinsic LLRs (+ = bit 0).
std::vector<double> bcjr(const std::vector<double>& sys, const std::vector<double>& par,
                         const double tsys[3], const double tpar[3]) {
    const Trellis& T = tr();
    const int total = kK + 3;
    std::vector<double> g(static_cast<size_t>(total) * 16, kNegInf);
    auto G = [&](int t, int s, int u) -> double& { return g[(static_cast<size_t>(t) * 8 + s) * 2 + u]; };
    for (int t = 0; t < kK; ++t)
        for (int s = 0; s < 8; ++s)
            for (int u = 0; u < 2; ++u)
                G(t, s, u) = 0.5 * (u == 0 ? 1 : -1) * sys[t] + 0.5 * (T.parity[s][u] == 0 ? 1 : -1) * par[t];
    for (int t = kK; t < total; ++t)
        for (int s = 0; s < 8; ++s) {
            const int u = T.tailIn[s];
            G(t, s, u) = 0.5 * (u == 0 ? 1 : -1) * tsys[t - kK] + 0.5 * (T.tailPar[s] == 0 ? 1 : -1) * tpar[t - kK];
        }
    std::vector<double> alpha(static_cast<size_t>(total + 1) * 8, kNegInf), beta(static_cast<size_t>(total + 1) * 8, kNegInf);
    alpha[0] = 0.0;
    for (int t = 0; t < total; ++t) {
        double* an = &alpha[static_cast<size_t>(t + 1) * 8];
        const double* ap = &alpha[static_cast<size_t>(t) * 8];
        for (int s = 0; s < 8; ++s)
            for (int u = 0; u < 2; ++u) {
                if (t >= kK && u != T.tailIn[s]) continue;
                const double v = ap[s] + G(t, s, u);
                int ns = T.next[s][u];
                if (v > an[ns]) an[ns] = v;
            }
        const double m = *std::max_element(an, an + 8);
        for (int s = 0; s < 8; ++s) an[s] -= m;
    }
    beta[static_cast<size_t>(total) * 8 + 0] = 0.0;
    for (int t = total - 1; t >= 0; --t) {
        double* bt = &beta[static_cast<size_t>(t) * 8];
        const double* bn = &beta[static_cast<size_t>(t + 1) * 8];
        for (int s = 0; s < 8; ++s) {
            double best = kNegInf;
            for (int u = 0; u < 2; ++u) best = std::max(best, G(t, s, u) + bn[T.next[s][u]]);
            bt[s] = best;
        }
        const double m = *std::max_element(bt, bt + 8);
        for (int s = 0; s < 8; ++s) bt[s] -= m;
    }
    std::vector<double> out(kK);
    for (int t = 0; t < kK; ++t) {
        double m0 = kNegInf, m1 = kNegInf;
        const double* at = &alpha[static_cast<size_t>(t) * 8];
        const double* bn = &beta[static_cast<size_t>(t + 1) * 8];
        for (int s = 0; s < 8; ++s) {
            m0 = std::max(m0, at[s] + G(t, s, 0) + bn[T.next[s][0]]);
            m1 = std::max(m1, at[s] + G(t, s, 1) + bn[T.next[s][1]]);
        }
        out[t] = (m0 - m1) - sys[t];
    }
    return out;
}

std::vector<uint8_t> turboDecode(const std::vector<double>& d0, const std::vector<double>& d1,
                                 const std::vector<double>& d2, int iterations) {
    const int k = kK;
    std::vector<double> sys(d0.begin(), d0.begin() + k), p1(d1.begin(), d1.begin() + k), p2(d2.begin(), d2.begin() + k);
    const double t1s[3] = {d0[k], d2[k], d1[k + 1]}, t1p[3] = {d1[k], d0[k + 1], d2[k + 1]};
    const double t2s[3] = {d0[k + 2], d2[k + 2], d1[k + 3]}, t2p[3] = {d1[k + 2], d0[k + 3], d2[k + 3]};
    std::vector<double> ext(k, 0.0), ext1(k, 0.0), in(k);
    for (int it = 0; it < iterations; ++it) {
        for (int i = 0; i < k; ++i) in[i] = sys[i] + ext[i];
        ext1 = bcjr(in, p1, t1s, t1p);
        for (int i = 0; i < k; ++i) in[i] = sys[qpp()[i]] + ext1[qpp()[i]];
        const std::vector<double> ext2 = bcjr(in, p2, t2s, t2p);
        for (int i = 0; i < k; ++i) ext[i] = ext2[qppInv()[i]];
    }
    std::vector<uint8_t> bits(k);
    for (int i = 0; i < k; ++i) bits[i] = (sys[i] + ext1[i] + ext[i]) < 0 ? 1 : 0;
    return bits;
}

void encodeConstituent(const std::vector<uint8_t>& bits, std::vector<uint8_t>& par, uint8_t tsys[3], uint8_t tpar[3]) {
    const Trellis& T = tr();
    int s = 0;
    par.assign(bits.size(), 0);
    for (size_t i = 0; i < bits.size(); ++i) { par[i] = static_cast<uint8_t>(T.parity[s][bits[i]]); s = T.next[s][bits[i]]; }
    for (int i = 0; i < 3; ++i) { tsys[i] = static_cast<uint8_t>(T.tailIn[s]); tpar[i] = static_cast<uint8_t>(T.tailPar[s]); s = T.tailNext[s]; }
}

std::vector<uint8_t> bytesToBits(const std::vector<uint8_t>& b) {
    std::vector<uint8_t> o;
    for (uint8_t x : b) for (int i = 7; i >= 0; --i) o.push_back((x >> i) & 1);
    return o;
}

int32_t rd32(const uint8_t* p) { return static_cast<int32_t>(p[0] | (p[1] << 8) | (p[2] << 16) | (static_cast<uint32_t>(p[3]) << 24)); }
int16_t rd16(const uint8_t* p) { return static_cast<int16_t>(p[0] | (p[1] << 8)); }
void wr32(std::vector<uint8_t>& v, int32_t x) { for (int i = 0; i < 4; ++i) v.push_back(static_cast<uint8_t>((x >> (8 * i)) & 0xFF)); }
void wr16(std::vector<uint8_t>& v, int x) { v.push_back(static_cast<uint8_t>(x & 0xFF)); v.push_back(static_cast<uint8_t>((x >> 8) & 0xFF)); }
double coord(int32_t raw) { const double d = raw / kCoordScale; return std::isfinite(d) ? d : 0.0; }
int32_t toCoord(double deg) { return static_cast<int32_t>(std::llround(deg * kCoordScale)); }

// scipy.signal.firwin(51, 10/15.36): Hamming-windowed sinc, unity DC gain.
const std::vector<double>& lpf() {
    static std::vector<double> h = [] {
        const int taps = 51;
        const double c = 10e6 / DroneId::kSampleRate;
        std::vector<double> v(taps);
        double sum = 0;
        for (int n = 0; n < taps; ++n) {
            const double m = n - (taps - 1) / 2.0;
            const double x = c * m;
            const double sinc = (x == 0) ? 1.0 : std::sin(kPi * x) / (kPi * x);
            const double w = 0.54 - 0.46 * std::cos(2 * kPi * n / (taps - 1));
            v[n] = c * sinc * w;
            sum += v[n];
        }
        for (auto& x : v) x /= sum;
        return v;
    }();
    return h;
}

double cpScore(const std::vector<cd>& s, int offset, const std::vector<std::pair<int, int>>& so) {
    double total = 0;
    for (int idx = 1; idx < 9; ++idx) {
        const int cpLen = kCp[idx];
        const int a = offset + so[idx].first, b = offset + so[idx].second + N - cpLen;
        if (a < 0 || b + cpLen > static_cast<int>(s.size())) return -1.0;
        cd dot = 0; double ea = 0, eb = 0;
        for (int i = 0; i < cpLen; ++i) {
            dot += std::conj(s[a + i]) * s[b + i];
            ea += std::norm(s[a + i]);
            eb += std::norm(s[b + i]);
        }
        total += std::abs(dot) / (std::sqrt(ea * eb) + 1e-12);
    }
    return total / 8.0;
}

}  // namespace

// ============================================================== frame layer
uint16_t DroneId::crc16(const uint8_t* d, int n) {
    static uint16_t table[256];
    static bool init = false;
    if (!init) {
        for (int b = 0; b < 256; ++b) {
            uint32_t r = b;
            for (int i = 0; i < 8; ++i) r = (r & 1) ? (r >> 1) ^ 0x8408 : r >> 1;
            table[b] = static_cast<uint16_t>(r);
        }
        init = true;
    }
    uint16_t reg = 0x3692;
    for (int i = 0; i < n; ++i) reg = static_cast<uint16_t>((reg >> 8) ^ table[(reg ^ d[i]) & 0xFF]);
    return reg;
}

uint32_t DroneId::crc24a(const uint8_t* d, int n) {
    static uint32_t table[256];
    static bool init = false;
    if (!init) {
        for (int b = 0; b < 256; ++b) {
            uint32_t r = static_cast<uint32_t>(b) << 16;
            for (int i = 0; i < 8; ++i) { r <<= 1; if (r & 0x1000000) r ^= 0x1864CFB; }
            table[b] = r & 0xFFFFFF;
        }
        init = true;
    }
    uint32_t reg = 0;
    for (int i = 0; i < n; ++i) reg = ((reg << 8) & 0xFFFFFF) ^ table[((reg >> 16) ^ d[i]) & 0xFF];
    return reg & 0xFFFFFF;
}

bool DroneId::parseFrame(const uint8_t* raw, DroneIdFrame& f) {
    f.crcOk = crc16(raw, kFrameLen) == 0;
    f.sequence = static_cast<uint16_t>(rd16(raw + 3));
    f.stateInfo = static_cast<uint16_t>(rd16(raw + 5));
    f.serial.clear();
    for (int i = 7; i < 23 && raw[i]; ++i) f.serial.push_back((raw[i] >= 32 && raw[i] < 127) ? static_cast<char>(raw[i]) : '?');
    f.lon = coord(rd32(raw + 23));
    f.lat = coord(rd32(raw + 27));
    f.heightM = rd16(raw + 31);
    f.altitudeM = rd16(raw + 33);
    f.vNorth = rd16(raw + 35);
    f.vEast = rd16(raw + 37);
    f.vUp = rd16(raw + 39);
    f.yaw = rd16(raw + 41);
    f.pilotLat = coord(rd32(raw + 51));
    f.pilotLon = coord(rd32(raw + 55));
    f.homeLon = coord(rd32(raw + 59));   // longitude FIRST here, as in the firmware
    f.homeLat = coord(rd32(raw + 63));
    f.productType = raw[67];
    f.uuid.clear();
    const int ul = std::min<int>(raw[68], 20);
    for (int i = 69; i < 69 + ul && i < kFrameLen && raw[i]; ++i) f.uuid.push_back((raw[i] >= 32 && raw[i] < 127) ? static_cast<char>(raw[i]) : '?');
    return f.crcOk;
}

const char* DroneId::productName(int t) {
    switch (t) {
        case 1: return "Inspire 1"; case 2: case 3: return "Phantom 3 Series"; case 4: return "Phantom 3 Std";
        case 5: return "Matrice 100"; case 11: return "Phantom 4"; case 14: return "Matrice 600"; case 15: return "Phantom 3 4K";
        case 16: return "Mavic Pro"; case 17: return "Inspire 2"; case 18: return "Phantom 4 Pro"; case 21: return "Spark";
        case 23: return "Matrice 600 Pro"; case 24: return "Mavic Air"; case 25: return "Matrice 200"; case 26: return "Phantom 4 Series";
        case 27: return "Phantom 4 Adv"; case 28: return "Matrice 210"; case 30: return "Matrice 210 RTK"; case 35: return "Phantom 4 RTK";
        case 36: return "Phantom 4 Pro V2.0"; case 41: return "Mavic 2"; case 44: return "Matrice 200 V2"; case 51: return "Mavic 2 Enterprise";
        case 53: return "Mavic Mini"; case 58: return "Mavic Air 2"; case 59: return "P4 Multispectral"; case 60: return "Matrice 300 RTK";
        case 61: return "DJI FPV"; case 63: return "Mini 2"; case 64: return "AGRAS T10"; case 65: return "AGRAS T30";
        case 66: return "Air 2S"; case 68: return "Mavic 3"; case 69: return "Mavic 2 Enterprise Advanced"; case 70: return "Mini SE";
        default: return nullptr;   // newer airframes have no public mapping - normal, not a failure
    }
}

std::vector<uint8_t> DroneId::buildFrame(const std::string& serial, int productType, double lat, double lon,
                                         int heightM, double pilotLat, double pilotLon,
                                         double homeLat, double homeLon, int seq) {
    std::vector<uint8_t> c;
    c.push_back(0x10);
    c.push_back(2);
    wr16(c, seq);
    wr16(c, 0);
    for (int i = 0; i < 16; ++i) c.push_back(i < static_cast<int>(serial.size()) ? static_cast<uint8_t>(serial[i]) : 0);
    wr32(c, toCoord(lon)); wr32(c, toCoord(lat));
    wr16(c, heightM); wr16(c, 0); wr16(c, 0); wr16(c, 0); wr16(c, 0); wr16(c, 0);
    for (int i = 0; i < 8; ++i) c.push_back(0);
    wr32(c, toCoord(pilotLat)); wr32(c, toCoord(pilotLon));
    wr32(c, toCoord(homeLon)); wr32(c, toCoord(homeLat));
    c.push_back(static_cast<uint8_t>(productType));
    c.push_back(19);
    for (int i = 0; i < 19; ++i) c.push_back(0);
    c.push_back(0);
    std::vector<uint8_t> f;
    f.push_back(static_cast<uint8_t>(c.size()));
    f.insert(f.end(), c.begin(), c.end());
    const uint16_t crc = crc16(f.data(), static_cast<int>(f.size()));
    f.push_back(static_cast<uint8_t>(crc & 0xFF));
    f.push_back(static_cast<uint8_t>(crc >> 8));
    return f;
}

void DroneId::synthesizeBurst(const std::vector<uint8_t>& frame, std::vector<double>& outRe, std::vector<double>& outIm) {
    // payload = frame + 82 zero bytes + CRC-24A
    std::vector<uint8_t> payload(frame);
    payload.resize(kPayload - 3, 0);
    const uint32_t crc = crc24a(payload.data(), static_cast<int>(payload.size()));
    payload.push_back(static_cast<uint8_t>((crc >> 16) & 0xFF));
    payload.push_back(static_cast<uint8_t>((crc >> 8) & 0xFF));
    payload.push_back(static_cast<uint8_t>(crc & 0xFF));
    const std::vector<uint8_t> bits = bytesToBits(payload);
    std::vector<uint8_t> ilv(kK);
    for (int i = 0; i < kK; ++i) ilv[i] = bits[qpp()[i]];
    std::vector<uint8_t> p1, p2;
    uint8_t t1s[3], t1p[3], t2s[3], t2p[3];
    encodeConstituent(bits, p1, t1s, t1p);
    encodeConstituent(ilv, p2, t2s, t2p);
    std::vector<uint8_t> d[3] = {std::vector<uint8_t>(kD), std::vector<uint8_t>(kD), std::vector<uint8_t>(kD)};
    for (int i = 0; i < kK; ++i) { d[0][i] = bits[i]; d[1][i] = p1[i]; d[2][i] = p2[i]; }
    const int k = kK;
    d[0][k] = t1s[0]; d[1][k] = t1p[0]; d[2][k] = t1s[1];
    d[0][k + 1] = t1p[1]; d[1][k + 1] = t1s[2]; d[2][k + 1] = t1p[2];
    d[0][k + 2] = t2s[0]; d[1][k + 2] = t2p[0]; d[2][k + 2] = t2s[1];
    d[0][k + 3] = t2p[1]; d[1][k + 3] = t2s[2]; d[2][k + 3] = t2p[2];
    std::vector<uint8_t> coded(kRateMatched);
    for (int i = 0; i < kRateMatched; ++i) coded[i] = d[plan().stream[i]][plan().index[i]];

    const auto& scr = scrambler();
    const auto& c = carriers();
    std::vector<std::vector<cd>> sym(9, std::vector<cd>(N, 0.0));
    auto place = [&](const uint8_t* b) {
        std::vector<cd> spec(N, 0.0);
        for (int k2 = 0; k2 < 600; ++k2)
            spec[c[k2]] = cd(b[2 * k2] ? -kQ : kQ, b[2 * k2 + 1] ? -kQ : kQ);
        shift(spec);
        fftInPlace(spec, true);
        return spec;
    };
    sym[kPilotSym] = place(scr.data());
    std::vector<uint8_t> row(kBitsPerSym);
    for (int r = 0; r < 6; ++r) {
        for (int i = 0; i < kBitsPerSym; ++i) row[i] = coded[r * kBitsPerSym + i] ^ scr[r * kBitsPerSym + i];
        sym[kDataSym[r]] = place(row.data());
    }
    sym[kZcSym[0]] = zc4();
    sym[kZcSym[1]] = zc6();
    outRe.clear(); outIm.clear();
    for (int idx = 0; idx < 9; ++idx) {
        for (int i = N - kCp[idx]; i < N; ++i) { outRe.push_back(sym[idx][i].real()); outIm.push_back(sym[idx][i].imag()); }
        for (int i = 0; i < N; ++i) { outRe.push_back(sym[idx][i].real()); outIm.push_back(sym[idx][i].imag()); }
    }
}

// ============================================================== receive chain
DroneIdResult DroneId::decodeBurst(const std::vector<double>& re, const std::vector<double>& im, int burstStart) {
    DroneIdResult r;
    const int total = static_cast<int>(std::min(re.size(), im.size()));
    const int margin = 256;
    const int lo = std::max(0, burstStart - margin), hi = std::min(total, burstStart + kBurstLen + margin);
    if (hi - lo < kBurstLen) return r;
    const int local = burstStart - lo;
    std::vector<cd> w(hi - lo);
    for (int i = lo; i < hi; ++i) w[i - lo] = cd(re[i], im[i]);
    // Low-pass, delay-compensated (lfilter then shift back by 25).
    {
        const auto& h = lpf();
        const int taps = static_cast<int>(h.size()), delay = (taps - 1) / 2;
        std::vector<cd> f(w.size(), 0.0);
        for (size_t n = 0; n < w.size(); ++n) {
            cd acc = 0;
            for (int t = 0; t < taps; ++t) if (static_cast<int>(n) - t >= 0) acc += h[t] * w[n - t];
            f[n] = acc;
        }
        std::vector<cd> s(w.size(), 0.0);
        for (size_t n = 0; n + delay < f.size(); ++n) s[n] = f[n + delay];
        w.swap(s);
    }
    const auto so = symbolOffsets();
    int best = local; double bestScore = -1;
    const int a = std::max(0, local - 80), b = std::min(static_cast<int>(w.size()) - kBurstLen, local + 80);
    for (int o = a; o <= b; ++o) { const double sc = cpScore(w, o, so); if (sc > bestScore) { bestScore = sc; best = o; } }
    if (bestScore < 0) return r;
    r.burstStart = lo + best;
    std::vector<cd> burst(w.begin() + best, w.begin() + best + kBurstLen);

    // Integer CFO: the ZC symbol's empty DC carrier marks the true centre.
    {
        const int ds = so[kZcSym[0]].second;
        std::vector<cd> s(burst.begin() + ds, burst.begin() + ds + N);
        fftInPlace(s, false); shift(s);
        int nul = 512 - 15; double mn = 1e300;
        for (int k = 512 - 15; k <= 512 + 15; ++k) if (std::norm(s[k]) < mn) { mn = std::norm(s[k]); nul = k; }
        const int off = 512 - nul;
        if (off != 0) {
            for (int n = 0; n < kBurstLen; ++n) burst[n] *= std::polar(1.0, 2 * kPi * off * n / N);
            r.cfoHz = -off * (kSampleRate / N);
        }
    }
    // Fractional CFO from the ZC symbol's cyclic prefix against its tail.
    {
        const int idx = kZcSym[0], cs = so[idx].first, ds = so[idx].second, cl = kCp[idx], ts = ds + N - cl;
        cd dot = 0;
        for (int i = 0; i < cl; ++i) dot += std::conj(burst[cs + i]) * burst[ts + i];
        const double off = std::arg(dot) / N;
        for (int n = 0; n < kBurstLen; ++n) burst[n] *= std::polar(1.0, -off * n);
        r.cfoHz += off * kSampleRate / (2 * kPi);
    }
    std::vector<std::vector<cd>> fs(9);
    for (int idx = 0; idx < 9; ++idx) {
        fs[idx].assign(burst.begin() + so[idx].second, burst.begin() + so[idx].second + N);
        fftInPlace(fs[idx], false); shift(fs[idx]);
    }
    const auto& c = carriers();
    std::vector<cd> ref(zc4());
    fftInPlace(ref, false); shift(ref);
    std::vector<cd> taps(600);
    for (int k = 0; k < 600; ++k) {
        const cd t = ref[c[k]] / fs[kZcSym[0]][c[k]];
        taps[k] = (std::isfinite(t.real()) && std::isfinite(t.imag())) ? t : cd(0);
    }
    std::vector<std::vector<cd>> eq(9, std::vector<cd>(600));
    for (int idx = 0; idx < 9; ++idx) for (int k = 0; k < 600; ++k) eq[idx][k] = fs[idx][c[k]] * taps[k];
    double errSum = 0, sigSum = 0; int cnt = 0;
    auto sgn = [](double x) { return x > 0 ? 1.0 : (x < 0 ? -1.0 : 0.0); };
    for (int di : kDataSym) for (int k = 0; k < 600; ++k) {
        const cd p = eq[di][k], ideal(sgn(p.real()) * kQ, sgn(p.imag()) * kQ);
        errSum += std::norm(p - ideal); sigSum += std::norm(ideal); ++cnt;
    }
    const double noiseVar = errSum / cnt / 2.0;
    r.evmDb = 10 * std::log10(std::max(errSum / cnt, 1e-20) / std::max(sigSum / cnt, 1e-20));
    const auto& scr = scrambler();
    int match = 0;
    for (int k = 0; k < 600; ++k) {
        match += ((eq[kPilotSym][k].real() < 0 ? 1 : 0) == scr[2 * k]);
        match += ((eq[kPilotSym][k].imag() < 0 ? 1 : 0) == scr[2 * k + 1]);
    }
    r.pilotMatch = match / 1200.0;
    std::vector<double> soft;
    soft.reserve(kRateMatched);
    const double scale = 2.0 * kQ / std::max(noiseVar, 1e-9);
    for (int di : kDataSym) for (int k = 0; k < 600; ++k) {
        soft.push_back(std::clamp(eq[di][k].real() * scale, -40.0, 40.0));
        soft.push_back(std::clamp(eq[di][k].imag() * scale, -40.0, 40.0));
    }
    for (int i = 0; i < kRateMatched; ++i) if (scr[i]) soft[i] = -soft[i];
    std::vector<double> d[3] = {std::vector<double>(kD, 0.0), std::vector<double>(kD, 0.0), std::vector<double>(kD, 0.0)};
    for (int i = 0; i < kRateMatched; ++i) d[plan().stream[i]][plan().index[i]] += soft[i];
    const std::vector<uint8_t> bits = turboDecode(d[0], d[1], d[2], 6);
    std::vector<uint8_t> payload(kPayload, 0);
    for (int i = 0; i < kK; ++i) payload[i / 8] |= static_cast<uint8_t>(bits[i] << (7 - i % 8));
    r.crc24 = crc24a(payload.data(), kPayload) == 0;
    r.crc16 = parseFrame(payload.data(), r.frame);
    r.decoded = r.crc24 && r.crc16;
    return r;
}

// Streaming normalized correlation against the symbol-4 template, from the
// raw int8 buffer: overlap-save FFT blocks, nothing of capture size held in
// floating point. Records the correlation histogram (for the median the
// Pi's peak ratio is measured against) and the maximum of every 512-sample
// chunk (the candidate peaks).
std::vector<DroneIdResult> DroneId::analyse(const int8_t* iq, int n, int maxBursts) {
    std::vector<DroneIdResult> out;
    if (iq == nullptr || n < 2 * N + kBurstLen) return out;
    constexpr int L = 16384, M = N, S = L - M + 1, CH = 512, HB = 4096;
    static const Fft fft(L);
    const auto& t4 = zc4();
    double tE = 0;
    for (const cd& x : t4) tE += std::norm(x);
    // Conjugated spectrum of the template, zero-padded to L.
    static std::vector<float> Tr, Ti;
    if (Tr.empty()) {
        Tr.assign(L, 0.0f); Ti.assign(L, 0.0f);
        for (int i = 0; i < M; ++i) { Tr[i] = static_cast<float>(t4[i].real()); Ti[i] = static_cast<float>(t4[i].imag()); }
        fft.forward(Tr.data(), Ti.data());
        for (auto& v : Ti) v = -v;
    }
    const int valid = n - M + 1;
    std::vector<uint32_t> hist(HB, 0);
    const int nCh = (valid + CH - 1) / CH;
    std::vector<float> chMax(nCh, 0.0f);
    std::vector<int> chIdx(nCh, 0);
    std::vector<float> xr(L), xi(L);
    std::vector<double> pe(L + 1);
    const double sqrtTE = std::sqrt(tE);
    for (int b = 0; b < valid; b += S) {
        pe[0] = 0;
        for (int i = 0; i < L; ++i) {
            const int s2 = b + i;
            const float r0 = (s2 < n) ? iq[2 * s2] : 0.0f, i0 = (s2 < n) ? iq[2 * s2 + 1] : 0.0f;
            xr[i] = r0; xi[i] = i0;
            pe[i + 1] = pe[i] + static_cast<double>(r0) * r0 + static_cast<double>(i0) * i0;
        }
        fft.forward(xr.data(), xi.data());
        // Multiply by conj(template) and inverse-transform by swapping re/im.
        for (int i = 0; i < L; ++i) {
            const float a = xr[i], c = xi[i];
            const float pr = a * Tr[i] - c * Ti[i];
            const float pi = a * Ti[i] + c * Tr[i];
            xr[i] = pi; xi[i] = pr;
        }
        fft.forward(xr.data(), xi.data());
        for (int i = 0; i < S && b + i < valid; ++i) {
            const double e = pe[i + M] - pe[i];
            const double mag = std::hypot(static_cast<double>(xr[i]), static_cast<double>(xi[i])) / L;
            const double v = mag / (std::sqrt(e) * sqrtTE + 1e-20);
            const float fv = static_cast<float>(std::min(v, 1.0));
            ++hist[std::min(HB - 1, static_cast<int>(fv * HB))];
            const int pos = b + i, ch = pos / CH;
            if (fv > chMax[ch]) { chMax[ch] = fv; chIdx[ch] = pos; }
        }
    }
    // Median from the histogram.
    uint64_t want = static_cast<uint64_t>(valid) / 2, acc = 0;
    double median = 0;
    for (int k = 0; k < HB; ++k) { acc += hist[k]; if (acc >= want) { median = (k + 0.5) / HB; break; } }
    // Candidates, strongest first, one per burst.
    std::vector<int> order(nCh);
    for (int i = 0; i < nCh; ++i) order[i] = i;
    std::sort(order.begin(), order.end(), [&](int a, int b) { return chMax[a] > chMax[b]; });
    std::vector<int> taken;
    const int zcOffset = kCp[0] + kCp[1] + kCp[2] + kCp[3] + N * 3;
    const int spacing = 2 * (N + kCp[4]);
    const auto& t6 = zc6();
    for (int oi : order) {
        if (static_cast<int>(out.size()) >= maxBursts) break;
        const double pv = chMax[oi];
        const double ratio = pv / (median + 1e-12);
        if (ratio < kPeakRatio || pv < kMinCorr) break;
        const int peak = chIdx[oi];
        bool near = false;
        for (int t : taken) if (std::abs(t - peak) < kBurstLen) near = true;
        if (near) continue;
        taken.push_back(peak);
        DroneIdResult r;
        r.peakRatio = ratio;
        r.peakCorr = pv;
        r.burstStart = std::max(0, peak - zcOffset);
        // Second ZC symbol (root 147) at its fixed spacing: direct correlation
        // over the +-400 sample window only.
        double best6 = 0;
        for (int p = std::max(0, peak + spacing - 400); p <= std::min(n - M, peak + spacing + 400); ++p) {
            cd dot = 0; double e = 0;
            for (int m = 0; m < M; ++m) {
                const cd x(iq[2 * (p + m)], iq[2 * (p + m) + 1]);
                dot += x * std::conj(t6[m]);
                e += std::norm(x);
            }
            best6 = std::max(best6, std::abs(dot) / (std::sqrt(e * tE) + 1e-20));
        }
        r.ratio6 = best6 / (median + 1e-12);
        r.confirmedPair = r.ratio6 >= 12.0 && best6 >= 0.10;
        // Decode from a window around the burst.
        const int lo = std::max(0, r.burstStart - 512), hi = std::min(n, r.burstStart + kBurstLen + 512);
        std::vector<double> re(hi - lo), im(hi - lo);
        for (int i = lo; i < hi; ++i) { re[i - lo] = iq[2 * i]; im[i - lo] = iq[2 * i + 1]; }
        DroneIdResult d = decodeBurst(re, im, r.burstStart - lo);
        r.decoded = d.decoded; r.crc24 = d.crc24; r.crc16 = d.crc16;
        r.pilotMatch = d.pilotMatch; r.evmDb = d.evmDb; r.cfoHz = d.cfoHz;
        r.frame = d.frame;
        if (d.burstStart >= 0) r.burstStart = d.burstStart + lo;
        out.push_back(r);
    }
    return out;
}

}  // namespace drishti
