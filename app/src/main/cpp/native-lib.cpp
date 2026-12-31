// DRISHTI LITE - JNI bridge for com.drishti.lite.core.NativeBridge
#include <jni.h>

#include <algorithm>
#include <vector>

#include <string>

#include "engine.h"
#include "colour_video.h"
#include "droneid.h"
#include "wideband.h"
#include "video_demod.h"

using drishti::Engine;

namespace {

/**
 * One Engine per radio.
 *
 * The setup this serves is a powered hub carrying two HackRFs, one on a
 * 2.4 GHz antenna and one on 5.8 GHz, so both bands are watched at once
 * instead of AUTO alternating and leaving each blind half the time.
 *
 * Engine was already a class with all its state in members - device handle,
 * sweep processor, counters - so two instances need nothing from Engine
 * itself. Only this accessor was a singleton, and every JNI entry point now
 * carries the device index that selects between them.
 *
 * Index 0 is the first radio found, 1 the second. Which antenna is on which
 * is a physical fact the phone cannot read, so the band assignment lives in
 * Kotlin where the operator can swap it.
 */
constexpr int kMaxDevices = 2;

Engine& engine(jint dev) {
    static Engine engines[kMaxDevices];
    const int i = (dev >= 0 && dev < kMaxDevices) ? static_cast<int>(dev) : 0;
    return engines[i];
}

std::string toStd(JNIEnv* env, jstring s) {
    if (s == nullptr) return {};
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string out(c ? c : "");
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}
}  // namespace

#define JNI_FN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_drishti_lite_core_NativeBridge_##name

JNI_FN(jint, nativeInit)(JNIEnv*, jobject, jint dev) { return engine(dev).init(); }

JNI_FN(jint, nativeOpen)(JNIEnv*, jobject, jint dev, jint fd) { return engine(dev).openFd(fd); }

JNI_FN(void, nativeClose)(JNIEnv*, jobject, jint dev) { engine(dev).close(); }

JNI_FN(jboolean, nativeIsOpen)(JNIEnv*, jobject, jint dev) { return engine(dev).isOpen() ? JNI_TRUE : JNI_FALSE; }

JNI_FN(jstring, nativeInfo)(JNIEnv* env, jobject, jint dev) {
    return env->NewStringUTF(engine(dev).info().c_str());
}

JNI_FN(jint, nativeStartSweep)(JNIEnv*, jobject, jint dev, jint fMinMHz, jint fMaxMHz, jint lna, jint vga,
                               jboolean biasTee, jint fftsPerBlock) {
    return engine(dev).startSweep(fMinMHz, fMaxMHz, lna, vga, biasTee == JNI_TRUE, fftsPerBlock);
}

JNI_FN(jint, nativeStop)(JNIEnv*, jobject, jint dev) { return engine(dev).stop(); }

JNI_FN(jint, nativeSetGains)(JNIEnv*, jobject, jint dev, jint lna, jint vga) { return engine(dev).setGains(lna, vga); }

JNI_FN(jint, nativeSetBiasTee)(JNIEnv*, jobject, jint dev, jboolean on) {
    return engine(dev).setBiasTee(on == JNI_TRUE);
}

JNI_FN(jboolean, nativeHardwareStreaming)(JNIEnv*, jobject, jint dev) {
    return engine(dev).hardwareStreaming() ? JNI_TRUE : JNI_FALSE;
}

JNI_FN(jint, nativeBinCount)(JNIEnv*, jobject, jint dev) { return engine(dev).processor().binCount(); }

JNI_FN(jdouble, nativeStartHz)(JNIEnv*, jobject, jint dev) { return engine(dev).processor().startHz(); }

JNI_FN(jdouble, nativeBinHz)(JNIEnv*, jobject, jint dev) { return engine(dev).processor().binHz(); }

// Fills avg/peak (dB) with everything aggregated since the last call.
// Returns number of sweeps aggregated (0 = nothing new yet).
JNI_FN(jint, nativeGetSpectrum)(JNIEnv* env, jobject, jint dev, jfloatArray avg, jfloatArray peak) {
    const jsize n = env->GetArrayLength(avg);
    if (env->GetArrayLength(peak) < n) return 0;
    jfloat* a = env->GetFloatArrayElements(avg, nullptr);
    jfloat* p = env->GetFloatArrayElements(peak, nullptr);
    const int count = engine(dev).processor().copyLatest(a, p, n);
    // mode 0 = copy back + free; JNI_ABORT = free without copy
    env->ReleaseFloatArrayElements(avg, a, count > 0 ? 0 : JNI_ABORT);
    env->ReleaseFloatArrayElements(peak, p, count > 0 ? 0 : JNI_ABORT);
    return count;
}

// out[0]=bytes out[1]=sweeps out[2]=blocks out[3]=badBlocks out[4]=recBytes
// out[5]=streaming out[6]=replaying out[7]=recording
JNI_FN(void, nativeGetStats)(JNIEnv* env, jobject, jint dev, jlongArray out) {
    if (env->GetArrayLength(out) < 8) return;
    const drishti::EngineStats s = engine(dev).stats();
    const jlong v[8] = {static_cast<jlong>(s.bytes),     static_cast<jlong>(s.sweeps),
                        static_cast<jlong>(s.blocks),    static_cast<jlong>(s.badBlocks),
                        static_cast<jlong>(s.recBytes),  s.streaming ? 1 : 0,
                        s.replaying ? 1 : 0,             s.recording ? 1 : 0};
    env->SetLongArrayRegion(out, 0, 8, v);
}

JNI_FN(jint, nativeStartRecording)(JNIEnv* env, jobject, jint dev, jstring path, jint maxSeconds) {
    return engine(dev).startRecording(toStd(env, path), maxSeconds);
}

JNI_FN(jlong, nativeStopRecording)(JNIEnv*, jobject, jint dev) {
    return static_cast<jlong>(engine(dev).stopRecording());
}

JNI_FN(jint, nativeStartReplay)(JNIEnv* env, jobject, jint dev, jstring path, jboolean loop, jint fftsPerBlock) {
    return engine(dev).startReplay(toStd(env, path), loop == JNI_TRUE, fftsPerBlock);
}

JNI_FN(jint, nativeStartVideo)(JNIEnv*, jobject, jint dev, jlong freqHz, jint sampleRateHz,
                               jint lna, jint vga) {
    return engine(dev).startVideo(static_cast<uint64_t>(freqHz),
                                  static_cast<uint32_t>(sampleRateHz), lna, vga);
}

JNI_FN(jint, nativeStartCapture)(JNIEnv*, jobject, jint dev, jlong freqHz, jint sampleRateHz,
                                 jint samples, jint lna, jint vga) {
    return engine(dev).startCapture(static_cast<uint64_t>(freqHz), static_cast<uint32_t>(sampleRateHz),
                                    static_cast<uint32_t>(samples), lna, vga);
}

JNI_FN(jint, nativeCaptureFilled)(JNIEnv*, jobject, jint dev) {
    return engine(dev).captureFilled();
}

JNI_FN(jboolean, nativeTakeCapture)(JNIEnv*, jobject, jint dev) {
    return engine(dev).takeCapture(nullptr, nullptr) ? JNI_TRUE : JNI_FALSE;
}

JNI_FN(jint, nativeAnalyseCapture)(JNIEnv* env, jobject, jint dev, jdoubleArray out, jint maxEmitters) {
    if (out == nullptr || maxEmitters <= 0) return 0;
    const jsize cap = env->GetArrayLength(out);
    const int fit = std::min<int>(maxEmitters, cap / drishti::Engine::kRcFields);
    if (fit <= 0) return 0;
    std::vector<double> buf(static_cast<size_t>(fit) * drishti::Engine::kRcFields, 0.0);
    const int n = engine(dev).analyseCapture(buf.data(), fit);
    if (n > 0) env->SetDoubleArrayRegion(out, 0, n * drishti::Engine::kRcFields, buf.data());
    return n;
}

/**
 * DJI DroneID over the capture last taken (must be 15.36 Msps). One
 * tab-separated record per burst found, strongest first - see
 * DroneIdRecord.kt for the field order. Empty array when nothing matched.
 */
/**
 * Wideband look over the capture last taken: out[0..6] = peak offset MHz,
 * peak over floor dB, occupied MHz, duty, spread dB, frames, median frame ms.
 * Returns the number of fields written (0 if out is too short).
 */
JNI_FN(jint, nativeAnalyseWideband)(JNIEnv* env, jobject, jint dev, jdouble rateHz, jdoubleArray out) {
    if (out == nullptr || env->GetArrayLength(out) < 7) return 0;
    drishti::WidebandLook w = engine(dev).withCapture([&](const std::vector<int8_t>& b) {
        return drishti::Wideband::analyse(b.data(), static_cast<int>(b.size() / 2), rateHz);
    });
    const jdouble v[7] = {w.peakOffsetMHz, w.peakOverFloorDb, w.occupiedMHz, w.duty, w.spreadDb,
                          static_cast<jdouble>(w.frames), w.medianFrameMs};
    env->SetDoubleArrayRegion(out, 0, 7, v);
    return 7;
}

JNI_FN(jobjectArray, nativeAnalyseDroneId)(JNIEnv* env, jobject, jint dev, jint maxBursts) {
    std::vector<drishti::DroneIdResult> rs = engine(dev).withCapture([&](const std::vector<int8_t>& b) {
        return drishti::DroneId::analyse(b.data(), static_cast<int>(b.size() / 2), std::max(1, static_cast<int>(maxBursts)));
    });
    jclass strCls = env->FindClass("java/lang/String");
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(rs.size()), strCls, nullptr);
    for (size_t i = 0; i < rs.size(); ++i) {
        const drishti::DroneIdResult& r = rs[i];
        const drishti::DroneIdFrame& f = r.frame;
        char buf[512];
        std::snprintf(buf, sizeof buf,
                      "%d\t%d\t%.2f\t%.3f\t%.0f\t%s\t%d\t%.7f\t%.7f\t%d\t%d\t%d\t%d\t%d\t%d\t%.7f\t%.7f\t%.7f\t%.7f\t%d\t%.2f",
                      r.decoded ? 1 : 0, r.confirmedPair ? 1 : 0, r.peakRatio, r.pilotMatch, r.cfoHz,
                      r.decoded ? f.serial.c_str() : "", r.decoded ? f.productType : -1,
                      f.lat, f.lon, f.heightM, f.altitudeM, f.vNorth, f.vEast, f.vUp, f.yaw,
                      f.pilotLat, f.pilotLon, f.homeLat, f.homeLon, f.sequence, r.evmDb);
        jstring s = env->NewStringUTF(buf);
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), s);
        env->DeleteLocalRef(s);
    }
    return arr;
}

JNI_FN(jboolean, nativeVideoFrame)(JNIEnv* env, jobject, jint dev, jbyteArray out) {
    if (out == nullptr) return JNI_FALSE;
    const jsize cap = env->GetArrayLength(out);
    jbyte* p = env->GetByteArrayElements(out, nullptr);
    if (p == nullptr) return JNI_FALSE;
    const bool ok = engine(dev).videoFrame(reinterpret_cast<uint8_t*>(p), static_cast<int>(cap));
    env->ReleaseByteArrayElements(out, p, ok ? 0 : JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

/** out: frames, locked, lineUs x1000 */
JNI_FN(void, nativeVideoStats)(JNIEnv* env, jobject, jint dev, jlongArray out) {
    if (out == nullptr || env->GetArrayLength(out) < 3) return;
    jlong v[3];
    v[0] = static_cast<jlong>(engine(dev).videoFrames());
    v[1] = engine(dev).videoLocked() ? 1 : 0;
    v[2] = static_cast<jlong>(engine(dev).videoLineUs() * 1000.0);
    env->SetLongArrayRegion(out, 0, 3, v);
}

JNI_FN(jint, nativeVideoWidth)(JNIEnv*, jobject) { return drishti::VideoDemod::kWidth; }
JNI_FN(jint, nativeVideoHeight)(JNIEnv*, jobject) { return drishti::VideoDemod::kHeight; }

// ----------------------------------------------------------- colour video ---

JNI_FN(jboolean, nativeColourAvailable)(JNIEnv*, jobject) {
    return drishti::ColourVideo::available() ? JNI_TRUE : JNI_FALSE;
}

JNI_FN(jint, nativeColourMaxWidth)(JNIEnv*, jobject) { return drishti::ColourVideo::kMaxWidth; }
JNI_FN(jint, nativeColourMaxHeight)(JNIEnv*, jobject) { return drishti::ColourVideo::kMaxHeight; }
JNI_FN(jint, nativeColourRateHz)(JNIEnv*, jobject) {
    return static_cast<jint>(drishti::ColourVideo::kRequiredRateHz);
}

JNI_FN(jint, nativeStartColourVideo)(JNIEnv*, jobject, jint dev, jlong freqHz, jint lnaGain,
                                     jint vgaGain, jint stdForce, jboolean colour,
                                     jboolean comb, jboolean smoothLines) {
    drishti::ColourVideoOpts opts{};
    opts.stdForce = static_cast<int>(stdForce);
    opts.colour = colour == JNI_TRUE;
    opts.comb = comb == JNI_TRUE;
    opts.smoothLines = smoothLines == JNI_TRUE;
    return engine(dev).startColourVideo(static_cast<uint64_t>(freqHz), lnaGain, vgaGain, opts);
}

/**
 * Copy the newest picture into a direct ByteBuffer.
 *
 * Direct, not a jbyteArray: a PAL frame is 720*576*4 = 1.66 MB and they arrive
 * fifty times a second. GetByteArrayElements would either pin the heap or copy
 * the whole thing twice per frame; a direct buffer is written once, in place,
 * and Bitmap.copyPixelsFromBuffer reads it without another copy.
 *
 * seqInOut carries the caller's last frame sequence in and the new one out, so
 * an unchanged picture costs nothing. Returns -1 when nothing is new, else the
 * width, with the height in seqInOut[1].
 */
JNI_FN(jint, nativeColourFrame)(JNIEnv* env, jobject, jint dev, jobject buffer,
                                jlongArray seqInOut) {
    if (buffer == nullptr || seqInOut == nullptr) return -1;
    if (env->GetArrayLength(seqInOut) < 2) return -1;
    auto* p = static_cast<uint8_t*>(env->GetDirectBufferAddress(buffer));
    if (p == nullptr) return -1;
    const jlong cap = env->GetDirectBufferCapacity(buffer);
    if (cap <= 0) return -1;

    jlong seq[2];
    env->GetLongArrayRegion(seqInOut, 0, 2, seq);
    auto last = static_cast<uint64_t>(seq[0]);
    int w = 0, h = 0;
    const bool fresh = engine(dev).colourVideoFrame(p, static_cast<size_t>(cap), &last, &w, &h);
    if (!fresh) return -1;
    seq[0] = static_cast<jlong>(last);
    seq[1] = h;
    env->SetLongArrayRegion(seqInOut, 0, 2, seq);
    return w;
}

/**
 * out: frames, locked, colour, standard, lockFraction x1000, lineUs x1000,
 *      syncSnr x100, shiftHz, rmsCounts x100, clipFraction x1e6, width, height,
 *      droppedSamples
 *
 * Scaled integers rather than a double array so one JNI call carries the whole
 * readout; the Kotlin side divides them back.
 */
JNI_FN(void, nativeColourStats)(JNIEnv* env, jobject, jint dev, jlongArray out) {
    if (out == nullptr || env->GetArrayLength(out) < 13) return;
    const drishti::ColourVideoStats s = engine(dev).colourVideoStats();
    jlong v[13];
    v[0] = static_cast<jlong>(s.frames);
    v[1] = s.locked ? 1 : 0;
    v[2] = s.colour ? 1 : 0;
    v[3] = s.standard;
    v[4] = static_cast<jlong>(s.lockFraction * 1000.0f);
    v[5] = static_cast<jlong>(s.lineUs * 1000.0);
    v[6] = static_cast<jlong>(s.syncSnr * 100.0f);
    v[7] = static_cast<jlong>(s.shiftHz);
    v[8] = static_cast<jlong>(s.rmsCounts * 100.0);
    v[9] = static_cast<jlong>(s.clipFraction * 1000000.0);
    v[10] = s.width;
    v[11] = s.height;
    v[12] = static_cast<jlong>(s.droppedSamples);
    env->SetLongArrayRegion(out, 0, 13, v);
}

JNI_FN(void, nativeSetColourShift)(JNIEnv*, jobject, jint dev, jdouble shiftHz,
                                   jboolean autoMode) {
    engine(dev).setColourShift(shiftHz, autoMode == JNI_TRUE);
}

JNI_FN(void, nativeSetColourPicture)(JNIEnv*, jobject, jint dev, jboolean comb,
                                     jboolean smoothLines) {
    engine(dev).setColourPicture(comb == JNI_TRUE, smoothLines == JNI_TRUE);
}

JNI_FN(jstring, nativeErrorName)(JNIEnv* env, jobject, jint code) {
    return env->NewStringUTF(Engine::errorName(code).c_str());
}
