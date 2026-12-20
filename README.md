# DRISHTI LITE — Android passive RF drone detector

Phone + HackRF One (or PortaPack in HackRF mode). An antenna straight into the HackRF works;
a bandpass filter and LNA add range.
**Receive only. The app never transmits.**

```
wideband antenna → HackRF → USB-C cable → phone
     (optional, for more range: antenna → filter → LNA → HackRF)
                                                          ↑ power bank
```

## What changed in v0.4.0

Driven by a field report: "the VTX is on and the video feed is running, but it
only shows frequency hopping, never a drone."

**The cause, found by simulating a real transmitter.** An analog FPV link is
frequency-modulated: its energy sweeps across the channel, so a single frame
shows a peaked, structured spectrum with nulls up to **820 kHz wide inside one
signal**. The clustering step bridged gaps of only **78 kHz**, so a 7.5 MHz
video transmitter was shattered into **nine narrow fragments**. None was wide
enough to be classified as video, and because the fragments moved from frame to
frame they fed the hopping estimator — the drone was reported as an RC link.

The fix is two-stage clustering. Tight runs are found first, then neighbouring
runs are merged into one envelope, and the merge is kept only if the envelope is
both wide and well filled. Two separate hops stay separate because their
envelope is narrow; a modulated video carrier is joined because its envelope is
wide and mostly occupied. The same VTX is now **one 7.8 MHz track, FPV-VIDEO,
score 89, ALERT**, with the phantom hopping gone.

Classification was also rebuilt around several pieces of evidence rather than
one rigid test, because requiring a perfectly steady carrier rejected real,
modulated, fading signals. It now weighs width, persistence, steadiness and
channel together.

**Full session logging.** Every run now records, from the moment START is
pressed, into `sessions/<timestamp>/`:

| file | contents |
|---|---|
| `meta.txt` | build, phone, receiver, and every setting used |
| `frames.csv` | one row per processed frame (~20/s): threat, score, hops |
| `events.csv` | one row per signal per frame, **confirmed or not**, with every measurement the classifier used |
| `spectrum.csv` | the spectrum itself — PEAK, AVG and FLOOR traces, 512 points, twice a second |

`spectrum.csv` is the important one: a signal that was *not* detected can still
be found in the raw trace. Sessions are shared as a single zip from the LOGS
tab. Writing happens on its own thread so scanning is never blocked, and a
session is capped so a long run cannot fill the phone.

**Tactical interface.** Muted phosphor on near-black, monospace throughout,
corner-bracketed instrument panels, a proper graticule, and a waterfall ramp
that runs black → teal → phosphor → amber → ember. The build number sits in the
top strip, so an old APK is obvious at a glance.

## What changed in v0.3.0

Driven by the field log of 9 Dec 2026 and a single-receiver setup (wideband
antenna straight into the HackRF, powered by the phone, no hub).

- **Auto band mode.** The original design used two HackRFs, one per band. With
  one receiver and one wideband antenna, the band switch now has three
  positions — 2.4, 5.8 and **Auto**, which alternates between the bands every
  8 seconds (adjustable). Each band keeps its own learned noise floor and its
  own waterfall history, so switching costs nothing in detection quality. The
  trade-off is stated in the app: a very short transmission on the other band
  can be missed.
- **The RC controller is now its own detection.** Fast frequency hopping is
  reported as a signal in its own right, labelled "RC controller link (or
  Bluetooth)", scored up to 78, which reaches ALERT. The pilot usually powers
  the transmitter before the drone, so this is often the first thing to appear.
- **An on-screen popup** names what was found — RC CONTROLLER DETECTED, FPV
  VIDEO TRANSMITTER DETECTED or DRONE VIDEO LINK DETECTED — with frequency,
  width, strength, band and GPS position, alongside the sound, vibration and
  notification.
- **Automatic gain.** A field log showed hand-set gains of 40/46 saturating the
  whole band into one 83 MHz "signal" at -15.6 dBm, and a nearby access point
  reaching -20 dBm. The app now keeps the strongest signal in a usable window
  by itself. The manual gain sliders only appear if you turn auto gain off.
- **No more hub.** Every message and instruction now describes the antenna →
  HackRF → USB-C → phone setup actually in use.

## What changed in v0.2.0 (from the 9 Dec 2026 field log)

A 20 minute field log contained **7,301 detections — 7,279 of them pure noise**,
spread evenly across the whole band at a suspiciously tight 10.5-11.0 dB above
the floor and 0.1 MHz wide. Two real bugs, both fixed:

1. **The noise floor was learned from the wrong statistic.** The floor tracked
   the AVERAGE spectrum, but the threshold was tested against the PEAK-HOLD
   spectrum. The peak of ~32 noise samples naturally sits 10-12 dB above their
   average, so every empty bin in the band permanently reported a ~11 dB
   "signal". The detector now keeps a separate floor for each statistic and
   compares like with like. Measured on simulated noise: the worst excess is
   now 8.2 dB against a 10 dB threshold, and 15 seconds of pure noise produces
   **zero** detections.

2. **The Wi-Fi channel list was incomplete** — 6 channels instead of 13. The
   one real signal in the log, an access point on channel 10 (2457 MHz), was
   4.5 MHz from the nearest listed channel and so was reported 22 times as a
   "bursty wideband signal off the Wi-Fi grid", which raised WARNING. All 13
   channels are now listed, and all 22 of those warnings are classified as
   Wi-Fi.

Also in this release:

- **Wi-Fi is now separated from drone video by how steady the signal is**, not
  just by frequency. In 2.4 GHz the channels are only 5 MHz apart, so almost
  any frequency is "on the grid" and frequency alone proves nothing. A drone
  downlink transmits at a constant rate; Wi-Fi traffic wanders. The detector
  measures that wobble, and it rejects even a heavily loaded access point.
- **Analog FPV video channels are recognised** (bands A, B, F and Raceband). A
  continuous carrier on one of those scores 85 and raises ALERT.
- **The log is readable again:** only signals scoring 30 or more are recorded,
  re-logged at most once a minute, with three new diagnostic columns.
- **Alerts repeat** every 25 s while a threat persists instead of firing once,
  and there is a **Test alert** button to check sound and vibration.
- **Simple view by default:** large band selector, large START, and the
  technical controls tucked behind "Advanced settings".

## What the app does (v0.4.0)

| Feature | Status |
|---|---|
| Opens the HackRF on non-rooted Android (patched libhackrf + libusb, fd from UsbManager) | ✅ |
| Fast firmware **sweep mode** over 2400–2500 MHz (or 5720–5880 MHz) | ✅ |
| Multi-FFT per block with **peak-hold**, so short hopping bursts are caught | ✅ |
| Live spectrum (peak, average, noise floor, threshold) + scrolling waterfall | ✅ |
| Detector: dual noise floors, clustering, tracking, Wi-Fi vs video-link vs FPV vs RC-hopping rules | ✅ |
| Auto band mode: one receiver alternating across 2.4 and 5.8 GHz | ✅ |
| RC controller (hopping control link) reported and alerted as its own signal | ✅ |
| On-screen detection popup naming drone video vs RC controller | ✅ |
| Automatic gain control | ✅ |
| Threat levels CLEAR / WATCH / WARNING / ALERT, with vibration, sound and notification | ✅ |
| "Ignore" a frequency (your own router), "Calibrate" the noise floor | ✅ |
| Background scanning (foreground service, screen off) | ✅ |
| Detection log (CSV) with GPS, export/share | ✅ |
| Raw recording (`.drs`) and **replay through the same detector** without hardware | ✅ |
| Gain controls, bias-tee (with safety confirmation), RF amp locked OFF | ✅ |
| Remote ID, ML classifier, bearing, map | ⏳ Phase 3 |

## Test it on a laptop first

Before putting an APK on the phone, the same detection code can be run on a
Windows laptop with the HackRF plugged into the laptop instead. `Detector.kt`
and `ScanSettings.kt` compile into a desktop test bench unchanged, so what
passes there is what the phone will do.

Download `drishti-desktop-windows.zip` from Releases, unzip, and run:

```bat
DrishtiDesktop.exe --iq --freq 5800 --band 5.8     exact-fidelity, one 20 MHz window
DrishtiDesktop.exe --live --band 2.4               whole band, find what is out there
```

Full instructions, including capture-and-replay and the one place sweep mode is
less faithful than the phone: **[tools/desktop/README.md](tools/desktop/README.md)**

## 1. Build and install

**No Android Studio? Build it in the cloud instead.** Push this project to a free
GitHub repository and `.github/workflows/build-apk.yml` builds the APK for you on
GitHub's machines — browser only, nothing to install. Step-by-step:
**[docs/BUILD_WITHOUT_ANDROID_STUDIO.md](docs/BUILD_WITHOUT_ANDROID_STUDIO.md)**
(that guide also covers a command-line build with the ~150 MB Android command
line tools, instead of the ~10 GB Studio install).

### With Android Studio (Windows)

1. Install **Android Studio** (latest stable).
2. In Android Studio, open **File → Open…** and select this `DrishtiLite` folder (the one with `settings.gradle.kts`).
3. Let Gradle sync. The first sync downloads Gradle 8.11.1, the Android plugin, **NDK 27.0.12077973** and **CMake 3.22.1**.
   If Studio asks to install the NDK or CMake, accept. You can also add them manually under
   *Settings → Languages & Frameworks → Android SDK → SDK Tools*.
4. If Studio offers the *AGP Upgrade Assistant*, you can skip it for now. The pinned versions are a known-good set.
5. Connect your phone over **Wi-Fi debugging**, because the USB port is needed for the HackRF:
   - Phone: *Settings → About phone → tap Build number 7×*, then *Developer options → Wireless debugging → ON*.
   - Studio: *Device Manager → Pair devices using Wi-Fi* → scan the QR code.
6. Press **Run ▶**. The app installs over Wi-Fi.

**APK to install without Studio:** *Build → Build App Bundle(s) / APK(s) → Build APK(s)*, then copy
`app/build/outputs/apk/debug/app-debug.apk` to the phone and open it (allow "install unknown apps").
For a long-term build, use *Build → Generate Signed App Bundle / APK* with your own keystore, and keep that keystore safe.

## 2. First run

1. Open the app and allow **Location** (GPS in the log) and **Notifications** (alerts).
2. Connect: antenna → HackRF → USB-C cable → phone. Nothing else is needed.
   PortaPack: choose **HackRF mode** on the PortaPack first.
3. Android asks *"Open DRISHTI LITE to handle HackRF One?"*. Tick *always* and press OK.
   Or go to the **Device** tab → **Connect**. The tab shows Board ID 4 / firmware v2.0.1 / serial.
4. **Scan** tab → **Start**. The status line should show about **35–40 MB/s** and many sweeps/s.
5. With no drone nearby, press **Calibrate**. On each signal from your own Wi-Fi router, press **Ignore**.
6. Gains: start with LNA 16, VGA 20. If the noise floor jumps or false signals appear near strong Wi-Fi, lower them.
   Turn **bias-tee** on only if your LNA's datasheet says it accepts 3.3 V through the RF port.
7. Fly your own drone (legally) and watch for **WARNING / ALERT**. Press **Rec** to save examples. Replay them
   from the **Log** tab to tune the threshold at your desk.

## 3. Troubleshooting

| Symptom | Fix |
|---|---|
| "HackRF not found" | PortaPack not in HackRF mode; cable not fully seated; check the phone's USB OTG setting (some phones turn it off after 10 min) |
| "Opening HackRF failed: …LIBUSB" | Unplug and replug the HackRF, accept the permission dialog, press Connect again |
| Sweeps/s low or falling, bad-block counter rising | Phone USB or power problem: try a shorter cable, or externally powered USB |
| "HackRF stopped streaming" | Power dip or a loose cable |
| Everything shows ALERT near Wi-Fi | Press Calibrate, Ignore your router, raise the threshold, lower the gains |
| Build error about NDK/CMake | Install NDK 27.0.12077973 and CMake 3.22.1 in the SDK Manager |
| Background scanning stops | Settings → Apps → DRISHTI LITE → Battery → **Unrestricted** |

Logs: in Android Studio, open **Logcat** and filter by `Drishti` (Kotlin) or `DrishtiNative` (C++).

## 4. How it works

```
UsbManager (permission, fd)
   └─ JNI ─ Engine (C++) ─ libhackrf (patched: hackrf_open_by_fd) ─ libusb (no discovery)
              │  hackrf_init_sweep(INTERLEAVED, 20 MHz steps, 7.5 MHz offset)
              ▼
         SweepProcessor: per 16 KB block → up to 12 × 512-pt FFT (Hann) → avg + peak per bin
              │  keeps the clean 5 MHz segments [f, f+5) and [f+10, f+15)
              │  aggregates sweeps between UI polls (mean of avg, max of peak)
              ▼
Kotlin ScanController (20 Hz) → Detector → Alerts / DetectionLog / UI (spectrum, waterfall)
```

- Bin `i` is at `startHz + (i+1) × 39 062.5 Hz` (same convention as `hackrf_sweep`).
- Detection rules live in `core/Detector.kt`, with notes on each rule. Tune them with recordings of your own drone.
- `.drs` recording = 64-byte header (`DRSHTI01`, range, gains, time) + raw 16 384-byte sweep blocks.
  It holds about 40 MB per second, so keep recordings short (2–60 s).

### Project layout
```
app/src/main/cpp/
  third_party/libusb        libusb 1.0.30 (LGPL-2.1), Android source set
  third_party/libhackrf     libhackrf (BSD-3), patched — see docs/drishti_libhackrf_android.patch
  engine.*                  HackRF control, recording, replay   (receive only, amp forced off)
  sweep_processor.*         sweep blocks → full-band avg/peak spectrum
  fft.h                     radix-2 FFT
  native-lib.cpp            JNI
app/src/main/java/com/drishti/lite/
  core/  NativeBridge, HackRfUsb, ScanController, ScanService, Detector, DetectionLog, Alerts, LocationTracker, settings
  ui/    ScanScreen, SpectrumViews (spectrum + waterfall), LogScreen, DeviceScreen, Theme
tools/host-tests/           PC tests for the native engine, detector and session log
tools/desktop/              laptop test bench: the app's Detector driven by a HackRF on a PC
.github/workflows/          cloud APK build (GitHub Actions)
```

## 5. Tests that were run on the native engine and detector

- Native: libusb + patched libhackrf + engine + JNI compiled with `-Wall -Wextra -Werror`, linked with `--no-undefined`.
- `tools/host-tests/test_engine.cpp` (20 checks, all pass):
  - fd-open path rejects a bad fd cleanly
  - synthetic sweep recording replayed through the real engine
  - all 60 sweeps aggregated, none lost between polls
  - full band coverage with no gaps
  - tones located within 1 bin
  - peak-hold lifts an intermittent hopping burst by about 15 dB over the average
  - throughput about 10 % of one desktop core at 8 FFTs/block
- `tools/host-tests/DetectorTest.kt` (20 checks, all pass) — driven by a physically
  realistic noise model, where each bin's average and peak come from 32
  exponentially distributed power samples, the same statistics that produced
  the false detections in the field:
  - 15 s of pure noise -> CLEAR, zero tracks, worst excess 8.2 dB vs a 10 dB threshold
  - Wi-Fi on all 13 2.4 GHz channels -> classified WIFI, stays at WATCH or below
  - a heavily loaded access point (80% duty, fluctuating) -> still rejected
  - continuous off-grid 10 MHz link -> ALERT, centre within 1 MHz
  - analog FPV transmitter on Raceband R4 -> FPV_VIDEO, ALERT
  - 5.8 GHz Wi-Fi -> not mistaken for FPV
  - frequency hopping across 39 channels -> RC_CONTROL track, ALERT (score 78)
  - an RC controller with no drone video present -> still detected
  - a realistic FM-modulated analog VTX -> ONE track, FPV_VIDEO, ALERT, no phantom hopping
  - two transmitters at once -> two separate tracks, both centre frequencies recovered
  - drone video and its controller together -> both reported
- `tools/host-tests/LogTest.kt` — the session logger end to end: every frame and
  signal recorded, all three spectrum traces present and parseable, 20-field
  event rows, and the session zips for sharing
  - ignore list, 60 s persistence, 5 s expiry, and 150 ms blips all behave
- All Kotlin in `core/` type-checked with Kotlin 2.0.21. The JNI names and signatures of all 19 native functions were verified against the `.so`.
- Waterfall scroll logic (circular row buffer + two-slice draw) verified by simulation: newest line always on top, no gaps or duplicates across buffer wraparound.
- UI sources parse cleanly, and every cross-file reference between the app's own classes resolves. Only the Compose/AndroidX libraries themselves were unavailable to the checker.
- **Not yet verified on a real phone.** The Compose UI could not be fully compiled in the build environment (no Android SDK or Compose artifacts there). Expect at most small fixes on the first build — the cloud workflow prints any compiler errors in a "Collect failure details" step.

## 6. Limits (from the design document)

- Detects drones only while they **transmit**. A pre-programmed flight with the radio off, or 4G/LTE control, is invisible.
- Wi-Fi false alarms are the main engineering problem. The rules reduce them but do not remove them.
- Range depends on drone power, antenna and local noise. Expect a few hundred metres to a couple of km line of sight;
  confirm with field tests.
- Signal strength only, no position.

## 7. Next steps (roadmap)

1. Field-test with your drone. Record examples. Tune `thresholdDb`, `persistFrames` and the rules in `Detector.kt`.
2. 5.8 GHz chain: second filter + LNA with an SMA switch. The band is already selectable in the app.
3. Remote ID (Bluetooth / Wi-Fi beacons) using the phone's own radios.
4. TFLite classifier trained on your `.drs` recordings.
5. Bearing with a directional antenna and the phone's compass.

## Licences
- libusb: LGPL-2.1 (`third_party/libusb/COPYING`). The full source is included, so the library can be rebuilt or replaced.
- libhackrf: BSD-3-Clause (header of `hackrf.c`/`hackrf.h`), © Great Scott Gadgets and contributors.
- DRISHTI LITE code: yours.
