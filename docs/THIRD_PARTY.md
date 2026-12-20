# Third-party notices

## Fieldwatch — Remote ID decoding reference

`app/src/main/java/com/drishti/lite/core/rid/OpenDroneId.kt` implements the
published ASTM F3411 / OpenDroneID message format. Several details that the
standard makes easy to get wrong were cross-checked against the Remote ID
decoder in **Fieldwatch**:

- the east/west direction segment, without which every heading east of south
  decodes 180° out
- the two-slope ground-speed encoding, which understates fast aircraft
  threefold if read with one slope
- the altitude offset and half-metre step, and which of the three altitude
  fields is geodetic
- how the Bluetooth framing (`0x0D`, counter, messages) is told apart from the
  Wi-Fi framing (counter, messages), which is one byte shorter
- the message-pack header and its stride

Source: <https://github.com/OffGridPete/Fieldwatch>

```
MIT License

Copyright (c) 2026 Off Grid Pete LLC

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

### What was deliberately NOT taken

Fieldwatch's own `NOTICE` excludes several things from its MIT grant, and none
of them are used here:

| Excluded there | Status in DRISHTI LITE |
|---|---|
| `radiodb.bin` — IEEE MA-L/MA-M/MA-S and Bluetooth SIG assigned numbers | not used. The CTA-2063 manufacturer **code** is reported as the four characters the aircraft itself sends; no lookup table is shipped. |
| Google Fast Pair model names | not used |
| `CellPlmnData.kt` — AOSP country and operator names | not used |
| OpenStreetMap tiles, plate-reader and sensor lists (ODbL) | not used |

"Fieldwatch" is a trademark of Off Grid Pete LLC. No Fieldwatch branding,
naming, or user-interface material is used here.

## Fieldwatch — GNSS interference reference

`app/src/main/java/com/drishti/lite/core/gnss/GnssWatch.kt` is an independent,
smaller implementation of the same idea as Fieldwatch's `GnssInterference.kt`,
and follows three of its design decisions, which are the right ones and were
worth adopting rather than rediscovering:

- report a **change**, never a level, so a phone indoors or in a vehicle does
  not raise a jamming warning
- a condition already present when the watch starts never fires
- name no source, no direction and no distance, because the readings cannot
  support any of those claims

Same MIT grant and copyright as above.

## Fieldwatch — drone network names and Wi-Fi scan behaviour

`app/src/main/java/com/drishti/lite/core/sig/DroneSsids.kt` carries the drone
Wi-Fi network-name patterns published in Fieldwatch's default catalogue
(`app/src/main/java/app/fieldwatch/domain/DefaultCatalog.kt`). The patterns
were split here into "contains" and "anchored prefix" lists so that short ones
such as `KY-` and `Flow_` cannot match ordinary router names.

`app/src/main/java/com/drishti/lite/core/rid/RidScanner.kt` follows the
behaviour of Fieldwatch's `WifiRadio.kt`, rewritten for this app: read the
phone's cached scan results before and independently of any new scan request,
register both the scan-results broadcast and the callback, and declare
`CHANGE_WIFI_STATE` without the `neverForLocation` flag.

Same MIT grant and copyright as above. Both files are original Fieldwatch
source, not among the tables its `NOTICE` excludes from that grant.

## DJI DroneID — layout references, no code

`app/src/main/java/com/drishti/lite/core/rid/DjiDroneId.kt` decodes DJI's
proprietary DroneID element (802.11 vendor IE 221, OUI `26:37:12`). The field
layout is public, having been reverse-engineered from a leaked Mavic Pro
firmware image. Three sources were used, for layout facts only:

- Department 13, *Anatomy of DJI's Drone Identification Implementation* (2017)
- C. Bender, *DJI drone IDs are not encrypted*, arXiv:2207.10795 — also the
  source of the DJI address prefixes `60:60:1F`, `34:D2:62`, `48:1C:B9`
- Kismet's Kaitai structure `dot11_ie_221_dji_droneid.ksy` — consulted for
  field order and the `state_info` bit meanings

**Kismet is GPL-2 licensed. No Kismet code is copied or derived here.** The
decoder is written from scratch against the documented layout, which is a
factual description of an on-air format rather than an expressive work. The two
published descriptions disagree by one byte on the header, so this
implementation searches for the subcommand and validates the result instead of
assuming either.

The product-code to model mapping in `DjiDroneId.MODELS` is the AeroScope model
id. Low values come from Table IV of arXiv:2207.10795, compiled there from the
FAA aircraft inquiry database and DJI's own service site; codes 58, 63 and 69
were each confirmed against two independent open-source decoders. Codes outside
that list are reported numerically rather than guessed.

No IEEE or Bluetooth SIG vendor table is bundled. The CTA-2063 manufacturer
codes in `DroneCatalog.kt` are a handful of values taken from the research
above, and the manufacturer code an aircraft sends is otherwise reported as-is.

## DJI OcuSync DroneID over the air — port of the user's own Pi decoder

`app/src/main/cpp/droneid.{h,cpp}` detects and decodes the OcuSync DroneID
burst the drone itself transmits (not the Wi-Fi element above). It is a C++
port of the DRISHTI Raspberry Pi project's `droneid.py`, `droneid_decode.py`,
`droneid_fec.py` and `droneid_frame.py`, which are the same author's code.
Those follow published descriptions of the format:

- N. Schiller et al., *Drone Security and the Mysterious Case of DJI's DroneID*,
  NDSS 2023 (RUB-SysSec) — burst structure, Zadoff-Chu roots, scrambler seed,
  frame layout
- 3GPP TS 36.211 (Gold-sequence scrambler) and TS 36.212 (CRC-24A, turbo
  code, QPP interleaver, rate matching) — public standards

No code from RUB-SysSec/DroneSecurity or any other project is copied here.
`tools/host-tests/droneid-vectors` holds known-answer bursts generated by the
Pi project's own Python encoder, used to check the C++ decoder against it.

## libhackrf and libusb

`app/src/main/cpp/third_party/` carries libhackrf and libusb, under their own
licences (GPL-2.0 and LGPL-2.1 respectively). The libhackrf patch adding
`hackrf_open_by_fd()` is in `docs/drishti_libhackrf_android.patch`.
