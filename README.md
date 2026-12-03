# CamLink

An open, lightweight Android app (Kotlin + Jetpack Compose) replacing Canon Camera Connect for Canon EOS cameras—built and verified end-to-end against a **Canon EOS R6 Mark II (firmware 1.7.0)**.

## Features

- **Always-on BLE GPS Geotagging & Remote Shutter**
  - Automatic background reconnect when the camera wakes up (Android Companion Device Manager + foreground service).
  - Configurable GPS interval (`5 / 10 / 30 / 60 s`), precision mode, and haptic reconnect buzz.
  - One-tap remote shutter tile on the Home dashboard and home-screen widget.
- **Zero-Tap 5 GHz Wi-Fi Handoff (Plus From-Scratch Pairing & Direct Wi-Fi)**
  - Automatically retrieves the camera's 5 GHz WPA3/WPA2 Wi-Fi credentials over BLE and joins with zero typing or prompts after first approval.
  - Supports **from-scratch BLE pairing** matching Camera Connect's exact GATT sequence, as well as **direct Wi-Fi** (SSID + password or IP) with no Bluetooth required.
  - Unified [CameraWifiHub](app/src/main/java/com/naryzach/camlink/eos/CameraWifiHub.kt) shares one PTP/IP session across Live View, Photos, and Auto-Backup—switching between Photos and Live View is instant (`0 ms`).
- **Live View, Tap-to-Focus & Pro Studio Controls**
  - Persistent center bottom-bar **Live View** button accessible from every tab.
  - Auto-starts Live View with tap-to-focus (animated reticle), live 256-bin histogram, rule-of-thirds grid, 1×/5×/10× zoom, double-ring shutter dock, automatic camera clock sync, and 4-tab Pro control deck (Exposure, Focus + manual focus pad, Color, Camera).
- **Photos Browser, NAS Viewer & Fast 5 GHz Downloads**
  - Three views: **Camera**, **Phone**, and **NAS**.
  - Dual memory card support (`SD1` / `SD2`), single-call bulk listing (5,200+ files in ~2.8 s), lazy thumbnails, and ~74 Mbps chunked downloads.
  - Download RAW (`.CR3`) files as **full-resolution JPEG** (extracted directly from the `.CR3` container in ~17 ms with EXIF + GPS preserved), **original RAW (`.CR3`)**, or **JPEG + RAW**.
  - Browse, view full-screen previews (including `.CR3` RAW extraction), and re-download photos straight from your SFTP/NAS folder—plus 1-tap launch into an optional web gallery (such as **Immich**).
- **Full-Quality SFTP Auto-Backup**
  - Generic SFTP backup to any SSH server (NAS, Proxmox, Linux, Windows OpenSSH) over Tailscale, home Wi-Fi, or cellular.
  - **Auto-backup while shooting:** Watches live `ObjectAdded` events from the camera, pulls untouched full-quality originals (`.CR3` / `.JPG` / `.HIF` / `.MP4`), uploads over your active internet/VPN network (or queues via WorkManager for Wi-Fi), and cleans up temporary staging copies after verified upload.
  - **Back up entire card:** One-tap catch-up for all un-backed-up originals across the camera's SD cards (with remote NAS deduplication so files already on the NAS are never re-uploaded).
  - Android Keystore AES-256-GCM credential encryption, Password or SSH private key auth (with 1-tap key file import), TOFU SHA-256 host-key pinning, and atomic `.part` → final uploads.

## Protocol & Reverse-Engineering Documentation

All verified Canon BLE, Wi-Fi handoff, UPnP/SSDP, PTP/IP, EOS opcode, CR3 container, and Android networking findings are documented in **[docs/PROTOCOL.md](docs/PROTOCOL.md)**.

## Architecture Overview

| Package | Responsibility |
|---|---|
| `com.naryzach.camlink.ble` | Android BLE GATT transport & bonding helper |
| `com.naryzach.camlink.canon` | Canon BLE protocol (`CanonProtocol`, `CanonSession`, `CanonGeo`, `WifiHandoff`) |
| `com.naryzach.camlink.link` | Always-on `LinkService`, `LinkBus`, `CameraWifi` (`WifiNetworkSpecifier`), GPS feed |
| `com.naryzach.camlink.ptp` | Pure-JVM PTP/IP client (`PtpIp`, `PtpIpClient`) with streaming reads |
| `com.naryzach.camlink.eos` | Shared `CameraWifiHub`, `EosConnector` (SSDP/UPnP), `EosCamera`, `EosFiles`, `LiveController`, `PhotosController` |
| `com.naryzach.camlink.media` | Pure-Kotlin `.CR3` ISOBMFF full-res JPEG + EXIF/GPS extractor (`Cr3Extractor`) |
| `com.naryzach.camlink.data` | `CameraPrefs` and `PhotoStore` (MediaStore gallery saving + backup staging catalog) |
| `com.naryzach.camlink.sync` | `SftpClient` (JSch + TOFU), `SyncPrefs` (Keystore AES-GCM), `SyncController`, `AutoBackupController`, `PhotoSyncWorker` |
| `com.naryzach.camlink.ui` | Compose UI (`HomeTab`, `PhotosTab`, `LiveScreen`, `SyncTab`, `SettingsTab`) |

## Building & Testing

Requires JDK 21 and Android SDK (compileSdk 36, minSdk 31).

```bash
# Run all JVM unit tests (includes embedded Apache MINA SFTP server tests)
./gradlew :app:testDebugUnitTest

# Build debug APK
./gradlew :app:assembleDebug
```

CI runs automatically on Forgejo via [`.forgejo/workflows/ci.yml`](.forgejo/workflows/ci.yml).

## Setup Notes & Troubleshooting

- **VPN / Tailscale:** If you use Tailscale or another always-on VPN, exclude **CamLink** in the VPN's split-tunneling / app-exclusion settings so Android can bind to the camera's no-internet 5 GHz Wi-Fi SoftAP while keeping Tailscale active for the rest of your phone.
- **First Wi-Fi join:** Android shows a system confirmation picker once to approve the camera's SSID + BSSID. Subsequent joins are completely automatic with zero taps.
- **Connecting without Bluetooth:** On the camera, open *Connect to smartphone* (or *EOS Utility*), enter the displayed Wi-Fi SSID and password under **Settings → Camera Wi-Fi**, and open Photos or Live View. Confirm the pairing prompt on the camera screen when asked.
- **Debug ADB helpers (debug builds only):**
  ```bash
  adb shell am broadcast -n com.naryzach.camlink.debug/com.naryzach.camlink.DebugReceiver --es op wifiop --es action liveprobe
  adb shell am broadcast -n com.naryzach.camlink.debug/com.naryzach.camlink.DebugReceiver --es op wifiop --es action photoprobe
  ```
- **Persistent on-device log:** `run-as com.naryzach.camlink.debug cat files/camlink.log` (also viewable in **Settings → Log**).
