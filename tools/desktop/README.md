# DRISHTI LITE — desktop test bench

Runs the phone app's **own detection code** on a Windows laptop with the HackRF
plugged into the laptop, so the whole chain can be proved against real signals
before an APK goes near the phone.

`Detector.kt` and `ScanSettings.kt` are compiled in **unchanged** from the app.
Nothing here reimplements the detection logic — what passes here is what the
phone will do.

---

## Getting it

From the repository's **Releases** page download `drishti-desktop-windows.zip`,
unzip anywhere, and run `DrishtiDesktop\DrishtiDesktop.exe` from a Command
Prompt. A Java runtime is bundled, so nothing needs installing.

You also need the HackRF command line tools on your PATH (`hackrf_sweep.exe`
and `hackrf_transfer.exe`) — the same ones you already used for `hackrf_info`.
If they are not on the PATH, pass the full path with `--sweep` or `--transfer`.

---

## Start here: find out what is actually on the air

Before testing whether a drone is *classified*, confirm the receiver can *see*
it. Every run now ends with a **BAND SURVEY** listing the strongest points in
the band, whatever their class and whether or not they crossed any threshold:

```
BAND SURVEY - strongest points seen, whatever their class
  (band noise reference -62.3 dBm; anything 10 dB above it is a real emitter)
     FREQ MHz  PEAK dBm      +dB
     5658.008     -40.0     22.4
```

That is the number to look at first. If your transmitter is not in this list,
no amount of classifier tuning will help - the signal is not reaching the
receiver, or it is not where you think it is.

So sweep the whole band before anything else:

```bat
DrishtiDesktop.exe --live --band 5.8
DrishtiDesktop.exe --live --band 2.4
```

The 5.8 GHz sweep covers **5645-5945 MHz**, which is the full analog FPV range
including Raceband 1 and 2 (5658 and 5695 MHz) and band E. Guessing a channel
and going straight to IQ mode is how a transmitter gets missed: a 20 MHz IQ
window at 5800 MHz sees only 5790-5810.

---

## Two modes, and when to use each

### 1. IQ mode — the definitive test (use this for a VTX)

Looks at one 20 MHz window and runs **exactly** the DSP the phone runs:
512-point FFT, Hann window, eight FFTs per 16 KB block, average **and**
peak-hold, four blocks per 50 ms frame. That last detail matters — it
reproduces how often the phone's sweep revisits a given frequency, so the
statistics behind every decision are identical.

```bat
DrishtiDesktop.exe --iq --freq 5800 --band 5.8
DrishtiDesktop.exe --iq --freq 2440 --band 2.4
```

Set `--freq` to the middle of where you expect the signal. A 20 MHz window at
5800 MHz covers 5790–5810 MHz.

Capture first and analyse afterwards:

```bat
hackrf_transfer -r vtx.iq -f 5800000000 -s 20000000 -a 0 -l 16 -g 20 -n 200000000
DrishtiDesktop.exe --iq-file vtx.iq --freq 5800 --band 5.8
```

`-n 200000000` is about 5 seconds and makes a 400 MB file.

### 2. Sweep mode — whole band, to find what is out there

Drives `hackrf_sweep` across the full band. Good for seeing every signal at
once and for spotting a hopping controller.

```bat
DrishtiDesktop.exe --live --band 2.4
DrishtiDesktop.exe --live --band 5.8
```

Capture and replay:

```bat
hackrf_sweep -f 2400:2500 -w 39062 -l 16 -g 20 -a 0 -r capture.csv
DrishtiDesktop.exe --file capture.csv --band 2.4
```

**Known limit of sweep mode.** `hackrf_sweep` computes one FFT per block; the
phone computes eight and keeps their peak. A frame here is therefore built from
far fewer samples per bin than the phone uses, so the bench is held open until
at least four sweeps have arrived - and even then its statistics are thinner
than the phone's. For a frequency-modulated analog
video carrier that difference matters: the phone's peak-hold reveals the
carrier sweeping its deviation range as one wide signal, while a single FFT
catches it at one instant and it can look like a train of narrow spikes. So a
VTX may be reported as narrower, or as hopping, in sweep mode. **Confirm any
video transmitter with IQ mode**, which has no such gap.

---

## Options

```
--band 2.4|5.8     band to scan                     (default 2.4)
--iq               exact-fidelity 20 MHz window     (needs --freq)
--freq <MHz>       centre frequency for IQ mode
--iq-file <file>   replay a raw IQ capture
--live             sweep the whole band now
--file <csv>       replay a hackrf_sweep capture
--gui / --no-gui   waterfall window                 (default: on when live)
--sweep <path>     path to hackrf_sweep.exe
--transfer <path>  path to hackrf_transfer.exe
--out <dir>        log folder                       (default drishti-out/<time>)
--lna <0-40>       IF gain                          (default 16)
--vga <0-62>       baseband gain                    (default 20)
```

---

## What it writes

Into `drishti-out\<timestamp>\`:

| file | contents |
|---|---|
| `events.csv` | one row per signal per frame, confirmed or not, with every measurement the classifier used |
| `spectrum.csv` | PEAK, AVG and FLOOR traces, 512 points, several times a second |

The console summary distinguishes **confirmed** contacts from candidates. Only a
confirmed contact sets the threat level; anything seen for a frame or two is
listed as a candidate and counted, never alerted on.

Plus a summary on the console listing every contact with its class, centre
frequency, width, score and peak level.

Send the whole output folder if a signal is being missed: `spectrum.csv` shows
what the receiver actually saw, even for signals that never crossed the
threshold.

---

## Suggested test sequence

1. **Nothing transmitting.** `--live --band 2.4` for 30 s. Expect CLEAR and no
   contacts beyond your own Wi-Fi, which should be labelled `WIFI`.
2. **Controller only.** Switch the transmitter on. Expect an `RC-CONTROL`
   contact and ALERT.
3. **Video only.** `--iq --freq <your VTX channel> --band 5.8`. Expect one
   `FPV-VIDEO` contact a few MHz wide, and ALERT.
4. **Both, and then walking away** to see how range affects the numbers.

If any step disagrees with what you expect, keep the output folder — the raw
spectrum in it is enough to work out why.
