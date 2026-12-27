# CamLink

An open, lightweight Android app (Kotlin + Jetpack Compose) replacing Canon Camera Connect for Canon EOS cameras—built and verified end-to-end against a **Canon EOS R6 Mark II (firmware 1.7.0)**. It also works with **GoPro** cameras through GoPro's published [Open GoPro](https://gopro.github.io/OpenGoPro/) API; see [GoPro cameras](#gopro-cameras) for what that covers.

## Features

The list below describes the Canon side. What a GoPro shares with it, and what it does not, is under [GoPro cameras](#gopro-cameras).

- **Always-on BLE GPS Geotagging & Remote Shutter**
  - Automatic background reconnect when the camera wakes up (Android Companion Device Manager + foreground service).
  - Configurable GPS interval (`5 / 10 / 30 / 60 s`), precision mode, and haptic reconnect buzz.
  - One-tap remote shutter tile on the Home dashboard and home-screen widget.
  - **On whenever a camera is paired:** nothing to switch on. **Pause / Resume** (Home tab or notification) turns Bluetooth and GPS off until you want them again, and **Turn off** in the notification also removes the notification.
  - **Lets the camera sleep:** the camera's own auto power off decides when. CamLink then leaves it alone and sends GPS again when you wake it; see [Sleep and wake](#sleep-and-wake).
- **Zero-Tap 5 GHz Wi-Fi Handoff (Plus From-Scratch Pairing & Direct Wi-Fi)**
  - Automatically retrieves the camera's 5 GHz WPA3/WPA2 Wi-Fi credentials over BLE and joins with zero typing or prompts after first approval.
  - Supports **from-scratch BLE pairing** matching Camera Connect's exact GATT sequence, as well as **direct Wi-Fi** (SSID + password or IP) with no Bluetooth required.
  - Unified [CameraWifiHub](app/src/main/java/com/naryzach/camlink/eos/CameraWifiHub.kt) shares one PTP/IP session across Live View, Photos, and the backup—switching between Photos and Live View is instant (`0 ms`).
- **Live View, Tap-to-Focus & Pro Studio Controls**
  - Persistent center bottom-bar **Live View** button accessible from every tab.
  - Auto-starts Live View with tap-to-focus (animated reticle), live 256-bin histogram, rule-of-thirds grid, 1×/5×/10× zoom, double-ring shutter dock, automatic camera clock sync, and 4-tab Pro control deck (Exposure, Focus + manual focus pad, Color, Camera).
- **Photos Browser, NAS Viewer & Fast 5 GHz Downloads**
  - Three views: **Camera**, **Phone**, and **NAS**, each with a full-screen viewer you can swipe through.
  - Leaving the Photos tab disconnects the camera's Wi-Fi (after any running download), so the camera can sleep. Opening Live View from Photos keeps the connection.
  - Dual memory card support (`SD1` / `SD2`), single-call bulk listing (5,200+ files in ~2.8 s), and ~74 Mbps chunked downloads.
  - **Sharp previews:** the list and the full-screen viewer show the 1620 × 1080 picture that is in every `.CR3`, and copies of the JPEGs on the card. What is in sight comes first, and a camera that is busy is asked again until every photo has its picture.
  - **Look before you pick:** tap the circle on a photo to start selecting. The button in the corner of each photo then shows it full screen, where you can swipe through the shots and select them too.
  - Download RAW (`.CR3`) files as **full-resolution JPEG** (extracted directly from the `.CR3` container in ~17 ms with EXIF + GPS preserved), **original RAW (`.CR3`)**, or **JPEG + RAW**.
  - Browse, view full-screen previews (including `.CR3` RAW extraction), and re-download photos straight from your SFTP/NAS folder—plus 1-tap launch into an optional web gallery (such as **Immich**).
- **Pins and a Map for Photos with a Location**
  - A small pin marks every photo that has a location, and a map shows where they were all taken; see [Locations and the map](#locations-and-the-map).
- **Photo Editor for RAW and JPEG**
  - An **Edit** button in the **Phone** and **NAS** viewers opens a full editor with exposure, curves, color, detail, crop and presets for `.CR3`, `.DNG`, GoPro `.GPR`, JPEG, HEIF, PNG and WebP; see [Photo editor](#photo-editor).
- **Automatic Backup to Your Own Server**
  - New photos go to your own server by themselves, in full quality, so nothing has to be uploaded to image.canon; see [Automatic backup](#automatic-backup).
  - Any server with SSH or SFTP works (NAS, SFTPGo, Proxmox, Linux, Windows OpenSSH), at home or over Tailscale.
  - The password or SSH key is stored encrypted (Android Keystore, AES-256-GCM), and the server's own key is remembered from the first connection on.

## GoPro cameras

Written against GoPro's documentation for the **HERO9 Black (firmware 1.70 or newer), HERO10, HERO11, HERO11 Mini, HERO12, HERO13, MAX 2, LIT HERO and MISSION 1** families. **Not yet tried on a real GoPro**: it has been tested with a pretend camera that follows those documents.

| | Canon EOS | GoPro |
|---|---|---|
| Always-on Bluetooth link, reconnect when the camera wakes | yes | yes |
| Shutter from the Home tab and the home-screen widget | photo | photo, or start/stop a recording |
| GPS geotagging | yes | **no**: GoPro's API has no way to send the phone's location |
| Camera Wi-Fi switched on over Bluetooth and joined automatically | yes | yes |
| Live View | with focus, zoom steps and exposure settings | video preview, Video/Photo/Time lapse, zoom, recording time |
| Photos: browse, view, download, delete | yes | yes, including bursts, `.360` and (where the camera hands them out) `.GPR` RAW files |
| [Automatic backup](#automatic-backup) | yes, once the camera is switched off | yes, once the GoPro is asleep; it is woken for that and sent back to sleep |
| Camera clock set from the phone | yes | yes |

- **Pairing:** on the GoPro, swipe down and open *Preferences → Connections → Connect Device → GoPro Quik App* (names differ a little between models). Close GoPro Quik on the phone, then choose **GoPro** under **Pair your camera** and tap **Pair camera**.
- **Several cameras:** pair as many as you like. CamLink connects to one at a time; pick it with **Switch** on the Home tab or **Use** in Settings. The others stay paired.
- **Asleep or off:** switching a GoPro off with its button is the same as sleep. It can be woken over Bluetooth for about 8 hours after that; later, or after its battery was out, switch it on by hand.
- **Preview port:** GoPro sends the preview to UDP port 8554. If GoPro Quik is running it may hold that port; close it.

## Automatic backup

Meant to take the place of the camera's automatic upload to image.canon. Set up your server on the **Sync** page, tap **Save and test**, and switch on **Back up new photos by itself**. Then tap **Get new photos now** once with the camera nearby, and agree when Android asks whether CamLink may connect to the camera's Wi-Fi. From then on:

1. Take photos as usual. Nothing happens while you use the camera or the phone.
2. Once the camera has been switched off for a minute (or has been asleep for ten) and the phone is locked, CamLink wakes the camera over Bluetooth, joins its Wi-Fi and copies the new photos to the phone. The camera then goes back to its rest.
3. Back in a normal Wi-Fi, the phone sends them to your server, into one folder a day (`photos/2026/2026-12-23/IMG_1234.CR3`), and deletes its copies.

- **It gives way.** Unlock the phone, take a photo or open Photos or Live View, and it stops and goes on later. It also stops when the camera's or the phone's battery gets low. **Get new photos now** on the Sync page fetches them at once, whatever else is going on.
- **What is new:** everything from the start date on. That is the day on which you switched the backup on (in the morning: the day before), or the one you choose under **Start date** on the Sync page. Older photos stay on the card until you choose an earlier date or tap **Back them up too**; for a full card, copying it to the server with a computer is quicker, and CamLink then only fetches what is missing there.
- **Another phone**, or a new copy of CamLink, goes on where the last one stopped: enter the same server and choose the last one's start date. Before CamLink fetches anything, it looks what is on the server already.
- **Nothing on the server is ever replaced or deleted.** Cameras start their numbers again after 9999, so another photo with the same name becomes `IMG_1234_2.CR3`. While a file is being sent its name starts with a dot and ends in `.part`; if the connection breaks, sending goes on where it stopped.
- **Android's question** comes back when the camera's network gets a new name, which a Canon gives it now and then. CamLink never lets the question pop up by itself: it sends you a notification, and you tap **Get new photos now** and agree once more.
- **The phone has to be near the camera**, about in the same room: the camera's Wi-Fi does not reach far. CamLink tells from the strength of the Bluetooth signal, and waits until the two are close enough. It has to be switched on and not paused. While it fetches, the phone is not in its usual Wi-Fi.
- **A phone that lies still** with its screen off may hear the camera only every minute or two, so it can take a few minutes until CamLink starts.
- **Videos** are left out unless you switch them on, because of their size.
- **Mobile data** is only used if you turn off **Send over Wi-Fi only**, or tap **Send now**.

### The account on the server

CamLink needs a login for SSH or SFTP, and a folder that belongs to it. Make one just for this rather than using your own: it is kept on a phone. A login that is only meant for a web page (`name@pve` on Proxmox) or for shared folders (SMB) does not work. There are two ways.

**With a file server program such as [SFTPGo](https://github.com/drakkan/sftpgo).** Better when several apps keep their backups on the same server: each gets a login of its own and sees only its own folder, and none of these logins opens the server itself. Make a user `camlink` there. In CamLink, enter the server's address, SFTPGo's port (2022 unless you changed it), the user `camlink`, its password and the folder `/photos`, which CamLink makes itself. If SFTPGo runs in a container, keep its folder `/var/lib/sftpgo` outside of it: the server's key is in there, and CamLink sends nothing more to a server whose key has changed.

**With a Linux user** (Proxmox, Debian, Ubuntu), as root:

```bash
adduser --gecos "" camlink        # asks for a new password, the one to enter in CamLink
mkdir -p /srv/photos && chown camlink: /srv/photos
```

In CamLink, enter the server's address, port 22, the user `camlink`, the password and the folder `/srv/photos`. On Proxmox, choose a folder on the disk with the most room (`df -h` lists them); `/srv/photos` is on the system disk.

To log in with a key instead, put its public half on the server and import the private one in CamLink. In SFTPGo it goes into the user's settings; for a Linux user:

```bash
install -d -m 700 -o camlink -g camlink /home/camlink/.ssh
echo 'restrict,command="internal-sftp" ssh-ed25519 AAAA... camlink' > /home/camlink/.ssh/authorized_keys
```

`restrict,command="internal-sftp"` lets this key transfer files and nothing else. Ed25519, ECDSA and RSA keys work, with or without a passphrase. Some older phones cannot use Ed25519; CamLink says so, and a key made with `ssh-keygen -t ecdsa` works on all of them.

### Tailscale and other VPNs

Android keeps an app whose connections go through a VPN out of the camera's own Wi-Fi. If your server is only there inside of Tailscale, do **not** leave CamLink out of Tailscale, because then it could not reach the server. Switch on **Pause Tailscale for the camera** on the Sync page instead: CamLink switches Tailscale off while it is in the camera's Wi-Fi and on again afterwards. The rest of the phone is without Tailscale for that time too. With any other VPN, leave CamLink out of it.

## Locations and the map

In **Photos**, an orange pin marks every photo that has a location, whether it is still on the camera, on the phone or on your server. A photo without a pin has none. Open a photo to see the coordinates, and tap **Map** next to them to see the place.

The map button at the top shows all photos of the page that have a location, as small pictures with a number where several were taken close together. Tap one to see which photos those are, and tap a photo there to open it.

- **On the camera**, CamLink finds the location along with the picture of a photo, both from the beginning of its file. While the map is open it goes through the whole card, which takes some minutes for thousands of photos; the top of the map says how many are left. It remembers what it has found, also for the same photo on the phone and on the server.
- **On the server**, only the photos that this phone has sent there or opened before have a pin. CamLink does not fetch the others just to look into them.
- **Videos** have no pin.
- **The map comes from [OpenStreetMap](https://www.openstreetmap.org).** CamLink asks you before it loads the first piece, and **Settings → Map** switches it off again. The server of openstreetmap.org then knows which area you look at, as it does when you open the map in a browser. It gets neither your photos nor the pins.
- What you have seen of the map stays on the phone for a while (up to 60 MB), so it is there without the internet too. In the camera's own Wi-Fi, the rest comes over mobile data.

## Photo editor

Open a photo in **Photos → Phone** or **Photos → NAS** and tap **Edit**. A RAW file is developed from the sensor's own data, not from the JPEG inside it, so there is more to bring back in bright and dark places and the white balance can be chosen freely.

| Tool | What it does |
|---|---|
| Presets | Ready-made looks, shown on your photo |
| Light | Auto, exposure, contrast, highlights, shadows, whites, blacks |
| Curve | Tone curve for all colors, or for red, green and blue |
| Color | White balance (temperature, tint, a gray picker, auto), vibrance, saturation, black and white |
| Mixer | Hue, saturation and luminance of eight colors, or their gray in black and white |
| Grading | A color for shadows, midtones and highlights |
| Effects | Texture, clarity, dehaze, vignette, grain |
| Detail | Sharpening, and noise reduction for brightness and color |
| Crop | Free or fixed shapes, straighten, turn, mirror |
| Lens | Distortion and dark corners, by hand |

- **The original is never changed.** CamLink remembers the settings for each photo, by its name and size, and you can change them or undo them all later. **Save** puts a new JPEG next to your other photos (`IMG_1234-edit.jpg`), in full size or smaller, with the camera's EXIF and, if you want, the location.
- Hold the compare button or the photo to see it without edits. Double-tap for 100%. The menu copies edits from one photo to another.
- **RAW files it can read:** Canon `.CR3` (RAW and C-RAW), `.DNG` that is uncompressed or packed without loss, and GoPro `.GPR`. A `.GPR` has no small picture inside, so until it is edited the app shows an icon for it; the JPG that GoPro saves next to it shows as usual.
- **It can't read:** `.CR2` and other makers' RAW files, C-RAW from Canon models before 2020 (such as the EOS R, RP, M50 and 250D; their normal RAW works), DNG files packed with loss or with JPEG XL, sensors without a Bayer pattern, and HEIF photos the phone itself has no decoder for. Canon's own `.HIF` photos can be among them, because they use 10-bit 4:2:2 color; the camera can make JPEGs of them (Playback menu, **HEIF→JPEG conversion**).
- **Not there:** local edits (masks, brushes, healing), lens profiles, layers, HDR. An HDR photo opens as an ordinary one, without what is brighter than white.

How it works: the decoders are written in Kotlin, and the picture is drawn with OpenGL ES 3. The CR3 decoder is based on the work of Alexey Danilchenko (in [LibRaw](https://github.com/LibRaw/LibRaw)) and of [Laurent Clévy](https://github.com/lclevy/canon_cr3), the white balance positions come from [ExifTool](https://exiftool.org), the color matrices are Adobe's as published in LibRaw, and the GPR decoder follows GoPro's [GPR SDK](https://github.com/gopro/gpr). The CR3 decoder was compared with LibRaw on three files from an EOS R6 Mark II: every photosite came out the same.

## Protocol & Reverse-Engineering Documentation

All verified Canon BLE, Wi-Fi handoff, UPnP/SSDP, PTP/IP, EOS opcode, CR3 container, and Android networking findings are documented in **[docs/PROTOCOL.md](docs/PROTOCOL.md)**, with a [section on GoPro](docs/PROTOCOL.md#8-gopro).

## Architecture Overview

| Package | Responsibility |
|---|---|
| `com.naryzach.camlink.ble` | Android BLE GATT transport & bonding helper |
| `com.naryzach.camlink.canon` | Canon BLE protocol (`CanonProtocol`, `CanonSession`, `CanonGeo`, `WifiHandoff`) |
| `com.naryzach.camlink.camera` | What every make has in common: `CameraBrand`, `RemoteCamera` |
| `com.naryzach.camlink.gopro` | GoPro: Bluetooth (`GoProProtocol`, `GoProSession`), HTTP (`GoProCamera`, `GoProMedia`), preview (`MpegTs`, `GoProPreview`) |
| `com.naryzach.camlink.link` | Always-on `LinkService`, `LinkBus`, `CameraWifi` (`WifiNetworkSpecifier`), `VpnPause` (Tailscale), GPS feed |
| `com.naryzach.camlink.ptp` | Pure-JVM PTP/IP client (`PtpIp`, `PtpIpClient`) with streaming reads |
| `com.naryzach.camlink.eos` | Shared `CameraWifiHub`, `EosConnector` (SSDP/UPnP), `EosCamera`, `EosFiles`, `LiveController`, `PhotosController`, and the pictures of what is on the card: `CameraPictures` (which one to fetch next), `PictureStore` (those kept on the phone, up to 200 MB) |
| `com.naryzach.camlink.media` | Pure-Kotlin `.CR3` ISOBMFF full-res JPEG + EXIF/GPS extractor (`Cr3Extractor`), and the pictures and notes at the beginning of a photo (`PhotoFront`) |
| `com.naryzach.camlink.raw` | Pure-Kotlin RAW decoders: `Cr3File` + `CrxDecoder`, `DngFile` + `LosslessJpeg`, `Vc5Decoder` (GPR), white balance and camera colors |
| `com.naryzach.camlink.edit` | Photo editor: `EditSettings`, `Planner` (what to draw), `Renderer` (OpenGL ES 3, shaders in `assets/edit/`), `EditSession`, `EditStore` (settings in `files/edits/`), `PhotoSaver` |
| `com.naryzach.camlink.map` | Where photos were taken: `PhotoPlaces` (what was found, in `files/photo_places.txt`), `MapView` (the arithmetic of the map), `MapTiles` (OpenStreetMap's pictures, with a cache) |
| `com.naryzach.camlink.data` | `CameraPrefs` and `PhotoStore` (MediaStore gallery saving, and what is known about the saved photos) |
| `com.naryzach.camlink.sync` | The backup. When: `BackupTrigger`, `BackupMemory`. From the camera to the phone: `BackupController`, `BackupRun`, `BackupPlan` (what is new), `BackupQueue`. From the phone to the server: `BackupSender`, `SendRun`, `SftpSession` (JSch). `BackupLedger` remembers what is on the server; `SyncPrefs` keeps the settings (Keystore AES-GCM) |
| `com.naryzach.camlink.ui` | Compose UI (`HomeTab`, `PhotosTab`, `PhotoMap`, `LiveScreen`, `EditorScreen`, `SyncTab`, `SettingsTab`) |

## Building & Testing

Requires JDK 21 and Android SDK (compileSdk 36, minSdk 33, so Android 13 or newer).

```bash
# Run all JVM unit tests (includes embedded Apache MINA SFTP server tests)
./gradlew :app:testDebugUnitTest

# Build debug APK
./gradlew :app:assembleDebug
```

CI runs automatically on Forgejo via [`.forgejo/workflows/ci.yml`](.forgejo/workflows/ci.yml).

## Releases

Pushing a tag that matches `versionName` (for example `v0.2.0`) runs [`.forgejo/workflows/release.yml`](.forgejo/workflows/release.yml), which tests, builds and signs with the sideload key, and publishes the release APK, the debug APK and their checksums on Forgejo.

## Setup Notes & Troubleshooting

- **"Your VPN does not let CamLink into the camera's own network":** see [Tailscale and other VPNs](#tailscale-and-other-vpns). If you do not use the backup, or your server can be reached without Tailscale, you can also leave CamLink out of Tailscale in its app-based split tunneling.
- **"The camera is using its Wi-Fi itself":** A camera that sends its photos to image.canon by itself does so right after it is switched on, and starts no Wi-Fi for CamLink until it is done (10 to 40 seconds on an R6 Mark II). CamLink keeps asking for a minute, so just wait.
- **First Wi-Fi join:** Android shows a system confirmation picker once to approve the camera's SSID + BSSID. Subsequent joins are completely automatic with zero taps.
- **Connecting without the Bluetooth hand-off:** Open Photos or Live View, then choose **Connect via EOS Utility Wi-Fi…** (or **EOS Utility…** on the "Taking longer than usual?" prompt). On the camera, open *Menu → Wireless → Remote control (EOS Utility) → Add a device to connect to*, enter the SSID and password it shows, tap **Join camera Wi-Fi**, and press OK on the camera. This route is never tried automatically; details saved under **Settings → EOS Utility / manual Wi-Fi** only pre-fill the prompt. A manual camera IP set there is the exception: it is tried first.
- **Debug ADB helpers (debug builds only):** the receiver requires `android.permission.DUMP`, so `adb shell` can reach it and other apps on the phone cannot.
  ```bash
  adb shell am broadcast -n com.naryzach.camlink.debug/com.naryzach.camlink.DebugReceiver --es op wifiop --es action liveprobe
  adb shell am broadcast -n com.naryzach.camlink.debug/com.naryzach.camlink.DebugReceiver --es op wifiop --es action photoprobe
  ```
  `--es op gopro --es host 10.0.2.2:8080 --ez save true` makes the app talk to a pretend GoPro at that address (in an emulator, `10.0.2.2` is the computer), and `--es op canon --es host 10.0.2.2` to a pretend Canon, on the PTP/IP port 15740. `--es op map --es server http://10.0.2.2:8092` makes it load the map from there instead of from OpenStreetMap, whose server is not meant for tests.

  To drive the app without touching the phone, use `--es op` with `on`, `off`, `pause`, `resume`, `wake` (connect to a sleeping camera), `photosopen` or `photosleave`.
- **Trying the release code on a paired phone:** `./gradlew :app:assembleShrunk` builds the shrunk release code under the debug app's id, with the commands above. Install it with `adb install -r` over the debug app (pairing and settings stay), then reinstall the debug APK. Read its log with `adb logcat -s CamLink`.
- **Persistent on-device log:** `adb shell run-as com.naryzach.camlink.debug cat files/camlink.log` (also viewable under **Settings → Diagnostics**).

## Sleep and wake

Connecting to a sleeping camera wakes it, so CamLink never reconnects just because the camera hung up. The camera's Bluetooth advertisement says whether it is **awake**, **asleep** (auto power off) or **switched off** ([details](docs/PROTOCOL.md#7-the-advertisement-awake-asleep-or-switched-off)), and CamLink connects only when it says awake. Listening sends the camera nothing.

- **Camera falls asleep:** it hangs up, CamLink shows **Camera asleep**, and Bluetooth GPS stops.
- **You wake it** (half-press): CamLink connects and sends GPS again.
- **You need it from the phone:** **Wake** in the notification, the shutter, Live View and Photos connect anyway, which wakes the camera.
- **Camera switched off:** CamLink shows **Camera switched off** and waits. Photos can still connect and import (verified on the R6 II).
- Needs the **Nearby devices** permission, including Bluetooth scanning (declared as never used for location).
- Live View and Photos from a sleeping camera take about 20 seconds to connect; the offer of a manual connection appears after 35.
