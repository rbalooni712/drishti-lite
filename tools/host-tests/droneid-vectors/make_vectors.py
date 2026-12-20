import sys, json, numpy as np
sys.path.insert(0, "/home/claude/pi")
import droneid_frame as fm, droneid_decode as dd
out = sys.argv[1]
rng = np.random.default_rng(7)
cases = []
def emit(name, frame, snr_db, cfo_hz, pad_before, pad_after, amp=40.0):
    b = dd.synthesize_burst(frame)
    p = np.mean(np.abs(b)**2)
    b = b / np.sqrt(p)
    n = pad_before + b.size + pad_after
    sig = np.zeros(n, complex); sig[pad_before:pad_before+b.size] = b
    t = np.arange(n); sig *= np.exp(2j*np.pi*cfo_hz*t/15.36e6)
    sigma = 10**(-snr_db/20)/np.sqrt(2)
    sig += rng.normal(0, sigma, n) + 1j*rng.normal(0, sigma, n)
    sig *= amp / (1 + 10**(-snr_db/20))
    iq = np.empty(2*n, np.int8)
    iq[0::2] = np.clip(np.round(sig.real), -127, 127); iq[1::2] = np.clip(np.round(sig.imag), -127, 127)
    iq.tofile(f"{out}/{name}.cs8")
    cases.append(dict(name=name, snr=snr_db, cfo=cfo_hz))
    return b
f1 = fm.build_frame(serial_number="1581F5FKD229400B", product_type=63, sequence_number=321,
    latitude_deg=28.6139, longitude_deg=77.2090, height_m=87,
    pilot_latitude_deg=28.6101, pilot_longitude_deg=77.2050,
    home_latitude_deg=28.6100, home_longitude_deg=77.2049)
open(f"{out}/frame1.bin","wb").write(f1)
emit("clean", f1, 25, 0, 30000, 30000)
emit("cfo12k", f1, 20, 12000, 20011, 31000)
emit("cfoneg30k", f1, 18, -30000, 45000, 15000)
emit("snr10", f1, 10, 4000, 30000, 30000)
emit("snr6", f1, 6, 0, 30000, 30000)
# raw burst for transmitter cross-check
b = dd.synthesize_burst(f1); np.stack([b.real, b.imag], 1).astype(np.float64).tofile(f"{out}/burst1.f64")
# noise only, and Wi-Fi-like OFDM junk
n = 600000
nz = rng.normal(0, 20, 2*n).clip(-127,127).astype(np.int8); nz.tofile(f"{out}/noise.cs8")
# OFDM 20 MHz-ish with 64-pt symbols at random QPSK, resampled crudely -> not ZC
sym = []
for _ in range(n//80):
    s = np.zeros(64, complex); idx = np.r_[1:27, 38:64]
    s[idx] = (rng.choice([-1,1], idx.size) + 1j*rng.choice([-1,1], idx.size))
    t = np.fft.ifft(s)*8; sym.append(np.r_[t[-16:], t])
w = np.concatenate(sym)[:n]*25
w += rng.normal(0,3,n)+1j*rng.normal(0,3,n)
iq = np.empty(2*n, np.int8); iq[0::2]=np.clip(w.real,-127,127); iq[1::2]=np.clip(w.imag,-127,127); iq.tofile(f"{out}/wifi.cs8")
# two different drones in one capture
f2 = fm.build_frame(serial_number="3NZCJ7R00A1234", product_type=68, sequence_number=9,
    latitude_deg=28.5, longitude_deg=77.1, height_m=40)
open(f"{out}/frame2.bin","wb").write(f2)
b1 = dd.synthesize_burst(f1); b2 = dd.synthesize_burst(f2)
b1/=np.sqrt(np.mean(abs(b1)**2)); b2/=np.sqrt(np.mean(abs(b2)**2))
n = 120000; sig = np.zeros(n, complex); sig[20000:20000+b1.size]=b1; sig[70000:70000+b2.size]=0.6*b2
sig += (rng.normal(0,0.05,n)+1j*rng.normal(0,0.05,n)); sig*=38
iq = np.empty(2*n, np.int8); iq[0::2]=np.clip(np.round(sig.real),-127,127); iq[1::2]=np.clip(np.round(sig.imag),-127,127); iq.tofile(f"{out}/two.cs8")
# Python's own verdict on the same files
for c in cases:
    raw = np.fromfile(f"{out}/{c['name']}.cs8", np.int8).astype(float); x = raw[0::2]+1j*raw[1::2]
    r = dd.decode_capture(x)
    c["python_ok"] = bool(r and r[0].ok)
json.dump(cases, open(f"{out}/cases.json","w"), indent=1)
print(json.dumps(cases))
