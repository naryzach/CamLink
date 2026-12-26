# Canon EOS BLE, Wi-Fi Handoff, PTP/IP & CR3 Protocol Notes

This document records the exact protocol mechanics reverse-engineered and verified live against a **Canon EOS R6 Mark II (firmware 1.7.0)** and **OnePlus (Android 16)** during CamLink development. [Section 8](#8-gopro) is about GoPro and comes from its published documents instead.

> **Safety Warning:** Never send guessed or unverified bytes to Canon BLE characteristics—especially `0001000a` (`CHR_IDENTITY`). During early exploration, unverified writes to `0001000a` correlated with a camera `Err 70` lockup. Only send sequences verified against Canon Camera Connect / EOS Utility captures.

---

## 1. BLE Services & Characteristics

All Canon custom UUIDs follow `%08x-0000-1000-0000-d8492fffa821`.

| Service | Characteristic | Props | Purpose |
|---|---|---|---|
| `00010000` (Pairing) | `00010005` | R | Pairing state (`0x01` when paired) |
| | `00010006` | W, I | Write `0x01` + ASCII phone name; indicates pairing result (`0x02` = accepted, `0x03` = rejected) |
| | `0001000a` | W | Identity & completion writes (`0x03` + 16-byte UUID, `0x04` + name, `0x05 0x02` = smartphone type, `0x01` = pairing/init success) |
| | `0001000b` | R | Camera pairing info |
| | `0001000c` | R, I | Pairing/camera status indications |
| `00020000` (Wi-Fi Handoff) | `00020001` | R | Wi-Fi feature capabilities (`7f000000` on R6 II) |
| | `00020002` | W, N | Command channel (`0x0a` = request AP config, `0x01` = start Wi-Fi default/WPA3, `0x02` = stop Wi-Fi, `0x04 <u32-le>` = start with specific security type). Camera replies to `0x0a` via notification here. |
| | `00020003` | R, I | Wi-Fi status indications: `[1, 3]` = start accepted, `[2, 3]` = AP ready, `[1, 4..9]` = refused (`subCode 7` = camera busy with Wi-Fi / showing error dialog) |
| | `00020004` | R | Camera SoftAP SSID (NUL-terminated ASCII, e.g., `EOSR6m2-824_Canon0A`) |
| | `00020005` | R | Supported Wi-Fi security types: up to five little-endian `u32` values (`22` / `0x16` = WPA3-SAE, `9` = WPA2-PSK) |
| | `00020006` | R | Camera SoftAP password (8 ASCII chars, readable over encrypted BLE GATT — never log in plaintext) |
| `00030000` (Remote) | `00030010` | W | Mode (`0x02` = remote shoot mode; write only on first shutter press, not during init) |
| | `00030030` | W | Shutter (`00 01` = press, `00 02` = release) |
| `00040000` (GPS) | `00040002` | W | `0x01` = enable location, then 20-byte `CanonGeo` packets |
| | `00040003` | R, I | `0x03` = camera requests location, `0x02` = location confirmed active |

---

## 2. How BLE Wi-Fi Credentials Are Obtained (No Sniffing Needed)

The camera leaves `00020004` (SSID) and `00020006` (password) empty—and ignores `0x0A` on `00020002`—unless the BLE state machine follows **Camera Connect's exact sequence**:

### Reconnect Path (Already Paired)
1. **Do NOT re-send phone identity (`03`/`04`/`05 02`) or write `MODE_SHOOT`.** Re-sending identity causes the R6 II to drop the BLE link after ~45 s and ignore Wi-Fi handoff requests.
2. Read `00010005` (`CHR_PAIRING_STATE`).
3. Enable indications/notifications on Canon's characteristics (`00010006`, `0001000c`, `00020003`, `00020002`, `00030001`, `00030002`, `00030011`, `00030021`, `00030031`, `00040003`).
4. Read `00020001` (`CHR_WIFI_CAPS`).
5. **Send `0x0A` (`WIFI_REQUEST_AP`) to `00020002` BEFORE writing `0x01` (`PAIRING_DONE`) to `0001000a`.**
6. Wait for the notification on `00020002` (answered only once per BLE connection; cache the result!).
7. Read `00020004` (SSID), `00020006` (password), and `00020005` (security types).
8. Write `0x01` (`PAIRING_DONE` / `SUCCESS`) to `0001000a`. Only after this write completes is the session ready for Wi-Fi `START` and GPS requests.

### First-Time Pairing From Scratch (Camera Connect Order)
Verified from Camera Connect's `com.canon.eos.p.B` / `g.b` / `t0.c`:
1. Subscribe to `00010006` (`CHR_NAME`) and write `[0x01]` + UTF-8/ASCII phone name to `00010006`.
2. Wait for the user to confirm on the camera (`00010006` indicates `0x02` = `PAIR_ACCEPT`, `0x03` = `PAIR_REJECT`).
3. Read `00010005`, subscribe to all characteristics above, and read `00020001`.
4. Write to `0001000a` (`CHR_IDENTITY`) in order:
   - `[0x03]` + 16-byte phone UUID (big-endian MSB+LSB)
   - `[0x04]` + phone name
   - `[0x05, 0x02]` (`TYPE = SMARTPHONE`)
5. Call `0x0A` (`WIFI_REQUEST_AP`) on `00020002` and read SSID/password/security.
6. Write `[0x01]` (`PAIRING_DONE`) to `0001000a`.

### Parsing the `0x0A` TLV Response
Example real R6 Mark II notification on `00020002`:
```text
7f10 1004 0201a8c0 0206 ffeeddccbbaa 3001 3c
```
- `7f 10`: 2-byte response header
- TLV fields `[type: u8, len: u8, value: bytes]`:
  - `0x10` (len 4): IPv4 address in **reversed byte order** (`02 01 a8 c0` → `192.168.1.2`)
  - `0x02` (len 6): SoftAP BSSID in **reversed byte order** (`ff ee dd cc bb aa` → `aa:bb:cc:dd:ee:ff`)
  - `0x30` (len 1): Suggested wait in units of 100 ms (`0x3c` = `60` → `6000 ms`)

---

## 3. Starting & Joining the Camera's 5 GHz Wi-Fi AP

### WPA3 vs. WPA2 Start Opcodes
Characteristic `00020005` on the R6 Mark II returns `[22, 9]`:
- `22` (`0x16`) = **WPA3-SAE**
- `9` (`0x09`) = **WPA2-PSK**

Commands on `00020002`:
- `01` (`WIFI_START`): Starts the camera's default 5 GHz SoftAP (`[RSN-PSK+SAE-CCMP-128]` — supports WPA3-SAE and WPA2-PSK, 802.11ac 433 Mbps).
- `04 09 00 00 00` (`WIFI_START_WPA2`): Explicitly forces security type `9` (WPA2-PSK only).
- `02` (`WIFI_STOP`): Stops the SoftAP cleanly, but only once a PTP/IP connection has been made over it. Before that the camera accepts the write and ignores it: the AP stays on the air for 3 minutes (measured: 186 s).

### When the camera refuses: `[1, 7]` on `00020003`
The camera answers every start with `[1, 7]` (busy) in two situations (R6 Mark II, 2026-12-23):
- **It uses its Wi-Fi itself.** With automatic transfer to image.canon it does so when it is switched on: the first 12 seconds a start still works, then it is refused for 10 to 40 seconds. Asking again every few seconds is enough.
- **Its AP is still on from the last time**, because the hand-off ended before a PTP/IP connection was made (screen closed early, or blocked by a VPN). Asking again is no use until the 3 minutes are over, so CamLink joins the AP as it is. It tells the two situations apart by a Wi-Fi scan after the refusal (`WifiHandoff.startWhenFree`). Checked on the camera up to finding the AP, which takes about 5 s; a second join with a working PTP/IP connection has not been seen yet.

**Pitfall avoided:** Sending `04 09 00 00 00` while requesting `setWpa3Passphrase()` in Android's `WifiNetworkSpecifier` causes Android to never match the AP and time out. Use `01` with `setWpa3Passphrase()` when the phone supports WPA3 (`WifiManager.isWpa3SaeSupported`, which requires `ACCESS_WIFI_STATE`), and `04 09 00 00 00` with `setWpa2Passphrase()` otherwise.

### Fast Joining & Android Platform Quirks
- **Pre-join wait:** The camera reports `waitMs = 6000`, but Android's `WifiNetworkSpecifier` actively scans until the beacon appears. Waiting only `1200 ms` after `[2, 3]` Ready lets Android catch the very first beacon, shaving ~4–5 s off join time.
- **Zero-tap auto-join:** Pinning `setBssid(MacAddress.fromString(bssid))` on `WifiNetworkSpecifier` makes Android remember the user's approval after the very first tap—all subsequent joins happen with zero prompts.
- **OnePlus / OxygenOS quirk:** `Settings$NetworkRequestDialogActivity` is `singleTop`. If an old stale picker task is left open in Recents, it can silently swallow new `requestNetwork` callbacks (`No callback registered`).
- **Always-on VPNs (Tailscale):** Non-bypassable VPNs block `bindProcessToNetwork()` / socket routing to the no-internet camera AP (`EPERM`). An app that is excluded in Tailscale's app-based split tunneling is let through, but cannot reach a server inside the tailnet. `VpnPause` therefore asks Tailscale to disconnect before the hand-off and to connect again after it, with the broadcasts `com.tailscale.ipn.DISCONNECT_VPN` and `CONNECT_VPN` to `com.tailscale.ipn/.IPNReceiver`.
- **Joining without anybody at the phone:** a request with an SSID, BSSID and security type that were approved once joins without a dialog, even if the AP is not on the air yet: Android goes on scanning and joins it when it turns up (Android 17 logs `Approved network found. Allowing user dialogue to get bypassed.`). A new SSID needs a new approval.
- **The first time, look before you ask** (`CameraWifi.find`): without an approval Android scans for the AP and lists it in a dialog. That scan is broken off when another one is running, and OnePlus lists the AP nevertheless. A user who taps it then gets the phone into the AP, but the app is never told, and nothing is remembered.
- **Scan results need the location permission "all the time"** when nobody has opened the app since the phone was restarted. Allowed only while the app is in use, `getScanResults` is empty for a service that Android started again in the background.
- **Reach** (OnePlus 12 and R6 Mark II, 2026-12-23): at -41 to -66 dBm all of six joins got an address within 3 s. At -86 to -91 dBm one of five did; the others got no answer to `DHCPDISCOVER`, which Android gives up after 18 s. There, the camera's Bluetooth advertisement came in at -97 to -99 dBm. The backup starts at -88 dBm (Bluetooth) or better.
- **Two networks at a time:** while the process is bound to the camera's AP, `EosConnector.findInternetSocketFactory()` gives sockets on another `Network` with internet (cellular, for example), to try out the server from the Sync page. The backup sends only after the camera's AP has been left.

---

## 4. UPnP Discovery, Little-Endian `X_targetId` GUID, and PTP/IP Handshake

Once joined to `192.168.1.2`, connecting straight to PTP/IP port `15740` will either time out or return `INIT_FAIL (reason = 1, REJECTED_INITIATOR)` unless the exact UPnP + GUID sequence is followed:

1. **Never send a bare TCP reachability probe to port `15740`** before `PtpIpClient.connect()`. The camera only permits one PTP/IP session and a probe socket can confuse its listener.
2. **Send SSDP `M-SEARCH`** to `239.255.255.250:1900` on a `DatagramSocket` bound to the camera `Network` (`network.bindSocket(sock)`):
   - Smartphone service: `urn:schemas-canon-com:service:ICPO-SmartPhoneEOSSystemService:1`
   - EOS Utility service (for direct computer-mode fallback): `urn:schemas-canon-com:service:ICPO-WFTEOSSystemService:1`
3. **Fetch `/upnp/CameraDevDesc.xml` on port `49152` over a raw TCP socket** (`User-Agent: wsCDeviceDetector`). Android's `HttpURLConnection` rejects Canon's HTTP response framing on some firmware versions.
4. **Decode `<ns:X_targetId>` with little-endian GUID field reversal:**
   - Example XML returned by the R6 II:
     ```xml
     <ns:X_targetId xmlns:ns="urn:schemas-canon-com:schema-upnp">uuid:B663FE5A-1772-0444-9844-4615D7CF4C02</ns:X_targetId>
     ```
   - Canon serializes the 16-byte GUID in Microsoft little-endian `{u32, u16, u16, u8[8]}` order, whereas PTP/IP `InitCommandRequest` expects standard network order.
   - Reversing bytes `[0..3]`, `[4..5]`, and `[6..7]` turns `B663FE5A-1772-0444-9844-4615D7CF4C02` into `5afe63b67217440498444615d7cf4c02`.
   - When the camera is in unpaired direct-Wi-Fi mode, `X_targetId` ends in `FFFFFFFFFFFF`; in that case, CamLink sends its persistent `eosGuid` so the camera prompts the user to tap OK on screen.
5. **Open PTP/IP command & event channels (`192.168.1.2:15740`):**
   - Brief `~250 ms` pause after the description GET (with one fast `600 ms` retry on `ConnectException`/`EOFException`).
   - Send `InitCommandRequest` (type 1) with the decoded 16-byte GUID and UTF-16LE `Build.MODEL`.
   - Expect `InitCommandAck` (type 2) with connection number, then open the event socket and send `InitEventRequest` (type 3) → `InitEventAck` (type 4).
   - Total post-Wi-Fi PTP/IP + EOS session open time on R6 Mark II: **~858 ms**.
6. **Single-session rule:** Canon cameras allow only **one** active PTP/IP connection. `CameraWifiHub` serializes all commands, Live View frames, thumbnail fetches, downloads, and event polls on one shared `EosCamera` instance so Live View, Photos, and the backup never collide.

---

## 5. EOS PTP Operations, Properties & Events (Verified on R6 Mark II)

### Session Startup
1. `0x1001` (`GetDeviceInfo`) — returns model (`Canon EOS R6m2`) and 153 supported operations
2. `0x1002` (`OpenSession`, `sessionId = 0x41`)
3. `0x9114` (`EOS_SetRemoteMode`, `5`)
4. `0x9115` (`EOS_SetEventMode`, `1`)
5. `0x9116` (`EOS_GetEvent`) — initial dump of ~158 camera properties and available value lists

### Live View, Clock & Shooting
- `0x9110` (`EOS_SetDevicePropValueEx`) payload: `[len=12: u32, prop: u32, value: u32]` (little-endian)
  - `0xD17C` (`PROP_CLOCK`): UTC Unix epoch seconds (`u32`)
  - `0xD1B0` (`PROP_EVF_OUTPUT`): `3` = PC + camera LCD (`EVF_PC_AND_CAMERA`), `0` = off
  - `0xD101` Aperture, `0xD102` Shutter, `0xD103` ISO, `0xD104` EV comp, `0xD106` Drive mode, `0xD107` Metering, `0xD109` White balance, `0xD1BA` AF area, `0xD1C9` Electronic level
- `0x9153` (`EOS_GetViewFinderData`, params `0x200000, 0, 0`): returns TLV stream containing:
  - `tag 0x01`: JPEG frame (`FF D8 FF`..`FF D9`)
  - `tag 0x0E`: Live View coordinate space (`u32 width = 6000`, `u32 height = 4000` on R6 II)
  - `tag 0x11`: Live luminance/RGB histogram (`256 × u32` bins per channel)
- `0x9154` (`EOS_DoAf`): triggers autofocus (`0x2001` OK on R6 II)
- `0x9155` (`EOS_DriveLens`, param `0x0001..0x0003` Near 1–3, `0x8001..0x8003` Far 1–3): manual lens focus stepping (`0x2001` OK on R6 II)
- `0x9158` (`EOS_Zoom`, `1 | 5 | 10`): Live View magnification
- `0x9159` (`EOS_ZoomPosition`, `x, y` in `6000×4000`): pans magnified Live View box (`0x2001` OK on R6 II)
- `0x915B` (`EOS_TouchAfPosition`, `type=3, x, y` in `6000×4000`): moves touch-AF point to tapped location (`0x2001` OK on R6 II); follow with `0x9154` to focus
- `0x9160` (`EOS_AfCancel`): cancels active autofocus (`0x2001` OK on R6 II)
- Additional verified R6 II changeable properties: `0xD108` AF Operation (`0`=One-Shot, `1`=AI Focus, `2`=Servo), `0xD10A` Color Temp (`2500K–10000K`), `0xD10B`/`0xD10C` WB Shift B↔A & M↔G (`-9..+9`), `0xD10D`/`0xD10E` WB Bracket, `0xD10F` Color Space (`1`=sRGB, `2`=Adobe RGB), `0xD110` Picture Style (`0x81..0x88`, `0x21..0x23`), `0xD114` Auto Power Off, `0xD11B` Available Shots, `0xD126` Flash Exp Comp, `0xD178` High ISO NR, `0xD194` Aspect Ratio (`0`=3:2, `1`=1.6× Crop, `2`=1:1, `7`=4:3, `13`=16:9), `0xD1C1` Auto Lighting Optimizer, `0xD1D9` AE Bracketing.
- `0xD111` Battery, in the steps of gPhoto2's `config.c`: `0` low, `5` 25 %, `1` 50 %, `4` 75 %, `2` full (only `2` was seen on the R6 II)
- Remote shutter in Live View: enter remote shooting (`0x9114(1)`, `0x9189(1)`, `0x9189(2)`), then `0x9128(3, 0)` press → hold → `0x9129(3)` release

### Card Browsing, Thumbnails & Fast Downloads
- `0x1004` (`GetStorageIDs`): returns card IDs (`0x00010001` = SD1, `0x00020001` = SD2)
- `0x9102` (`EOS_GetStorageInfo`, `storageId`): capacity, free space, UTF-16LE label (`SD1` / `SD2`)
- `0x9173` (`EOS_GetObjectInfoEx64LFN`, `storageId, 0, 0x200000`): returns **all** folders and media files on the card in one binary reply (5,278 items in ~2.85 s on R6 II):
  - Header: `u32 count`
  - Each record (`recSize` typically 60 bytes):
    - `+0`: `u32 recSize`
    - `+4`: `u32 handle`
    - `+8`: `u32 storageId`
    - `+12`: `u16 format` (`0x3001` folder, `0x3801` JPEG, `0xB108` CR3, `0xB103` CR2, `0xB982` MP4)
    - `+24`: `u64 fileSize`
    - `+32`: `u32 parentHandle`
    - `+40`: ASCII NUL-terminated filename (`recSize - 44` bytes)
    - `+(recSize - 4)`: `u32` time on the camera's clock, written as if that were UTC (compared with the photos' own data on the R6 II). `CameraClock.trueTime` makes it a true time
- `0x910A` (`EOS_GetThumbEx`, `handle, 0x32000`) with fallback to standard `0x100A` (`GetThumb`)
- `0x9174` (`EOS_GetPartialObjectEx64`, `handle, offsetLow, chunkSize, offsetHigh, 0`): 2 MB (`0x200000`) streaming chunks, sustained **~74.4 Mbps** on 5 GHz (16.4 MB `.CR3` in 1.76 s)
- **Pictures of a `.CR3`** (R6 II): `0x9174` reads any part of a file, and all that is needed is at its beginning.
  - The first 64 KB have `moov` with Canon's `uuid` box `85c0b687…`: `CMT1` (which way up the photo is), `CMT4` (GPS) and `THMB`, a 160×120 JPEG of which the photo takes the middle 160×107.
  - After `moov` come a `uuid` box with XMP (65,560 bytes) and the `uuid` box `eaf42b5e…` with `PRVW`, a 1620×1080 JPEG of about 570 KB. Two small reads of the headers find it, a third one gets it.
  - Neither of the two JPEGs says which way up it is.
  - Of a JPEG on the card there is only the thumbnail in its EXIF. A larger one is made on the phone, from a copy of the whole file.
- **Any of these may be refused for a moment**, for which PTP has the code `0x2019` (device busy). A refusal comes at once, so a whole screen of thumbnails can be refused in no time. `CameraPictures` asks again until it has them; the log names the code of each refusal.
- `0x1008` (`GetObjectInfo`, `handle`): standard PTP single-object metadata (storageId, format, size, UTF-16LE filename, capture timestamp) used for ~5 ms lookups on live capture events

### Live Capture Events
Inside `0x9116` (`EOS_GetEvent`) responses (`[size: u32, type: u32, payload...]`, terminated by `type == 0`):
- `0xC189`: `PropChanged(prop, value)`
- `0xC18A`: `AvailList(prop, values...)`
- `0xC1A9` (`ObjectAddedNew`, verified in R6 II `shoot.pcapng`, 52 bytes):
  - `+8`: `u32 handle`
  - `+12`: `u16 format` (`0xB108` = CR3, `0x3801` = JPG, etc.)
  - `+20`: `u64 sizeBytes`
- Also supported for older bodies: `0xC1A7` (`ObjectAddedEx64`) and `0xC181` (`ObjectAddedEx`).

---

## 6. Fast `.CR3` → Full-Resolution JPEG + EXIF/GPS Extraction

Canon `.CR3` files use ISO BMFF (`ftyp` / `moov` / `mdat`) containers (`Cr3Extractor.kt`):
- **Full-res JPEG:** Track 1 (`moov/trak[0]`) stores a complete **6000×4000** JPEG inside `mdat` (located via `stsz` + `stco`/`co64`). Extracting it directly takes **~17 ms** on-device with zero RAW demosaicing.
- **EXIF + GPS preservation:** Inside `moov/uuid` (`85c0b687-820f-11e0-8111-f4ce462b6a48`), Canon stores separate TIFF-headered metadata boxes:
  - `CMT1` — IFD0 (Make, Model, Orientation, DateTime, etc.)
  - `CMT2` — ExifIFD (ExposureTime, FNumber, ISO, LensModel, DateTimeOriginal, etc.)
  - `CMT4` — GPSInfo IFD (Latitude, Longitude, Altitude, UTC timestamp)
- `Cr3Extractor` merges `CMT1` + `CMT2` + `CMT4` into a single valid little-endian TIFF structure with relocated offsets and injects it as a JPEG `APP1 Exif\0\0` segment right after `FF D8`, so the extracted JPEG preserves full camera EXIF and GPS coordinates in Android's gallery and downstream photo libraries.

### The RAW picture itself

For the photo editor, `Cr3File.kt` and `CrxDecoder.kt` develop the sensor data. The format was worked out by Alexey Danilchenko (LibRaw, `src/decoders/crx.cpp`) and [Laurent Clévy](https://github.com/lclevy/canon_cr3); the result was compared with LibRaw on three files from an R6 Mark II and is the same photosite by photosite.

- The photo is the biggest track whose `CRAW` entry has a `CMP1` box (there is also a small RAW, and a second big one with Dual Pixel RAW).
- `CMP1`, counted from the box's content, all big-endian: `+4 u16` version (`0x100`, `0x200`), `+8`/`+12 u32` width and height, `+16`/`+20 u32` size of a tile, `+24 u8` bits, `+25 u8` planes (high 4 bits) and where red is in the block of 2×2 (low 4 bits), `+26 u8` encoding and wavelet levels (0 for RAW, 3 for C-RAW), `+28 u32` size of the list of tiles, planes and bands in front of the data.
- `IAD1` has rectangles as first and last photosite: the photo at `+16`, the covered left edge at `+24`. The average of that edge is the black level; ColorData has one too, for files without the edge.
- RAW: four planes (red, green, green, blue), each value predicted from its neighbors as in JPEG-LS, the errors in adaptive Rice codes with run lengths. C-RAW: three levels of the 5/3 wavelet, ten quantized bands per plane.
- White balance as shot: in the `CTMD` track, a record of type 7 to 9 holds a TIFF block with Canon's tag `0x4001` (ColorData). Its length says where the red, green, green and blue multipliers are (positions from ExifTool):

| Cameras | Values | Multipliers at | Black at |
|---|---|---|---|
| R, RP, M50, 250D | 1816, 1820, 1824 | `0x47` | `0x149` |
| 1D X Mark III, R5, R6 | 2024, 3656 | `0x55` | `0x157` |
| R3 | 3973 | `0x69` | `0x16B` |
| R6 Mark II, R7, R8, R10, R50 | 3778 | `0x69` | `0x17F` (`0x16B` when the first value is at most `0x40`) |
| R1, R5 Mark II | 4528, 3447 | `0x69` | `0x17F` |

---

## 7. The advertisement: awake, asleep or switched off

While nothing is connected, the camera's advertisement carries manufacturer data under company id `0x01A9` (Canon). Layout from Camera Connect's scan callback (`com.canon.eos.d.onScanResult`, applied by `f.j`):

| Bytes | Meaning |
|---|---|
| `0` | `0x01` (camera) |
| `1..2` | Model id, little-endian (`0x330B` = R6 II) |
| `3..4` | 6-byte form: last two bytes of the registered phone's UUID (`0000` while pairing) |
| `5` | 6-byte form: status. Bits 1–2: `0` = auto power off, `1` = on, `2` = power switch off. Bit 0: not used by CamLink |

A 19-byte form carries a whole UUID in `3..18` and no status; Camera Connect treats it as on.

Seen on the R6 II (2026-12-07):

| Camera | Data |
|---|---|
| Pairing mode | `01 0b33 0000 02` |
| Awake | `01 0b33 xxxx 02` |
| Asleep (auto power off) | `01 0b33 xxxx 01` |
| Power switch off | `01 0b33 xxxx 05` |

**What matters for GPS:**
- The camera hangs up (`status 19`) when its auto power off fires, even while positions are being written, and advertises "asleep" a few seconds later.
- **Connecting to a sleeping camera wakes it.** Reconnecting after every hang-up, or leaving an `autoConnect` request pending, keeps it awake indefinitely. Connect only when the advertisement says on.
- **The backup uses that on purpose** (measured on the R6 II, 2026-12-23): a camera that is switched off hands over its card as well. From waking it to the Bluetooth link takes about 9 s, to the joined Wi-Fi another 23 s. After CamLink has let go of it, a switched off camera says "switched off" again within about 11 s. A sleeping one hangs up by itself after 36 to 40 s, is not heard for 28 to 90 s, and then says "asleep".
- Whether the advertisement is merely present says nothing: a sleeping camera advertises too, and Android's presence reports for it come and go.

**Hearing it while the phone lies still:** in deep doze OxygenOS (Android 17) suspends every ordinary BLE scan, that of a foreground service without battery optimization included: `ScanManager: Cannot start regular scan in screen-off & doze`, and `(Suspended)` in `dumpsys bluetooth_manager`. It spares scans with a report delay (`ScanSettings.setReportDelay`), whose results the Bluetooth chip collects. So `cameraAdvertisements` runs one of those too while the screen is off. Its results come every 30 to 80 s, and a connection to the camera works in doze as well.

---

## 8. GoPro

Unlike everything above, none of this was reverse-engineered or seen on a camera. It comes from GoPro's published [Open GoPro](https://gopro.github.io/OpenGoPro/) documents and their Python SDK, and has not been tried on a real GoPro yet.

### Bluetooth

Ids are `b5f9XXXX-aa8d-11e3-9046-0002a5d5c51b`, written `GP-XXXX`. The camera must be bonded before it answers.

| Service | Characteristic | Purpose |
|---|---|---|
| `FEA6` | `GP-0072` → `GP-0073` | Commands and their answers |
| | `GP-0074` → `GP-0075` | Settings and the keep-alive |
| | `GP-0076` → `GP-0077` | Status questions, and changes the camera reports by itself |
| `GP-0001` | `GP-0002`, `GP-0003` | Wi-Fi name and password (never logged) |
| `GP-0090` | `GP-0091` → `GP-0092` | "Pairing finished" |

Messages are cut into packets of at most 20 bytes. The first starts with a length (CamLink always sends the 13-bit form, `20 | high bits`, `low byte`), the rest with `80 | counter`.

CamLink's sequence on every connection:
1. Subscribe to the answers. The camera forgets subscriptions when the link drops.
2. Ask for the hardware info (`3C`) until the answer is a success. A camera that was asleep is still starting up.
3. First time only: `03 01` + protobuf {result = 0, phone name}, which ends the camera's pairing screen.
4. Set the clock: `0F` (local time, minutes from UTC with summer time included, summer time flag), or `0D` without the time zone if that is refused.
5. Subscribe to status changes (`53`): overheating 6, busy 8, recording 10, card 33, Wi-Fi 69, battery 70, preset group 96.

- **Shutter:** `01 01 01` starts, `01 01 00` stops. The recording status is asked for first, since the same button does both.
- **Wi-Fi:** `17 01 01` on, `17 01 00` off. The answer only means the command was accepted; the network is up when status 69 turns `1`.
- **Keep-alive:** `5B 01 42` every 3 s, sent only while the Wi-Fi is in use, so the camera's own auto power off still works the rest of the time.
- **Sleep:** `05` without parameters (`SLEEP` in GoPro's Python SDK). The backup sends it to a camera that it has woken itself.

### Advertisement

Manufacturer data, company id sent as `F2 02` (CamLink accepts either byte order): `[layout version 2 or 3] [status] [model id] …`. Status bit 0 = awake, bit 1 = Wi-Fi on, bit 2 = pairing mode. As with Canon, connecting wakes a sleeping camera, so CamLink connects only when bit 0 is set. The camera advertises while on and for the first 8 hours of sleep, and does not tell sleep from switched off.

### Wi-Fi

The camera is `10.5.5.9:8080` on its own network. Every command is an HTTP GET; a busy camera answers 409 or 503 and is asked again.

| Path | Purpose |
|---|---|
| `/gopro/camera/info`, `/gopro/camera/state` | Model; statuses (same ids as over Bluetooth) |
| `/gopro/camera/stream/start`, `/stop` | Preview: MPEG transport stream to the phone's UDP port 8554, H.264 or HEVC depending on the model |
| `/gopro/camera/shutter/start`, `/stop` | Shutter |
| `/gopro/camera/presets/set_group?id=` | 1000 video, 1001 photo, 1002 time lapse |
| `/gopro/camera/digital_zoom?percent=` | Zoom |
| `/gopro/camera/set_date_time?date=&time=&tzone=&dst=` | Clock |
| `/gopro/media/list`, `/thumbnail?path=`, `/delete/file?path=` | Card |
| `/gopro/media/screennail?path=` | A larger picture, of photos only |
| `/videos/DCIM/<folder>/<file>` | Download |

### To check on a real camera

- **Times in the media list** are taken to be local time written as if it were UTC. That comes from a single report for a HERO12 (gopro/OpenGoPro issue 585). If downloads are off by the time zone, look at `CameraClock.trueTime`.
- **`/gopro/media/screennail`** is taken from the documents; how large these pictures are, and how long they take, is not known.
- **`.GPR` files:** the documents do not say whether they can be downloaded. CamLink asks for the first one and hides them all if the camera does not have it.
- **MISSION 1:** the documents describe a second set of status commands with two-byte ids for some newer cameras. CamLink uses the one-byte ones.
