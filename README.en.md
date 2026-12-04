# AuroLink — Android Auto over USB for CarbitLink Head Units

<p align="center">
  <a href="README.md">🇷🇺 Русский</a> ·
  <b>🇬🇧 English</b> ·
  <a href="README.es.md">🇪🇸 Español</a> ·
  <a href="README.pt.md">🇧🇷 Português</a> ·
  <a href="README.ar.md">🇸🇦 العربية</a>
</p>

<p align="center">
  <img src="docs/readme/aurolink-banner.svg" alt="AuroLink" width="100%" />
</p>

**AuroLink** is a free, open-source Android app that replaces an external CarbitLink / EasyConnection USB dongle. Plug your phone into your car's factory head unit with a regular USB data cable and get **real full-screen Android Auto** (Google Maps, Waze, Yandex Navigator, Spotify, YouTube Music, calls, and voice assistant).

Works with vehicles equipped with CarbitLink / EasyConnection head units (**Jetour, Chery, Omoda, Jaecoo, Geely, Changan, Exeed, Kaiyi**, and more).

---

## Download

👉 **[Download the latest AuroLink APK from Releases](https://github.com/ErmolinSA/AuroLink/releases)**

> Pick **`AuroLink-0.0.2-beta-release.apk`** (signed release build, package `dev.aurolink.app`).  
> Requires **Android 10 or newer** and **Android Auto** installed (usually pre-installed on Android).

---

## 3-Minute Setup Guide

### Step 1. Install the APK
1. Download `AuroLink-0.0.2-beta-release.apk` to your phone and open it.
2. If Android asks for permission to install from your browser / Telegram, enable **"Allow from this source"**.
3. **Why does Google Play Protect show a warning?**  
   AuroLink is distributed directly via GitHub (outside Google Play), so Android and Play Protect show a standard warning for sideloaded APKs. All source code is open right here in this repository.  
   Tap **"More details" → "Install anyway"**.

---

### Step 2. Grant Permissions in AuroLink
Open **AuroLink** — a short permissions checklist will appear on first launch. Walk through it top to bottom:

1. **Accessibility service** — lets AuroLink automatically start Android Auto's Head Unit Server when you plug in the cable.
   - Tap **"Open AuroLink in Accessibility"** → select **AuroLink** → toggle it on.
   - **If the toggle is greyed out ("Restricted setting") on Android 13+ (Samsung One UI, etc.):**
     1. Tap the greyed-out AuroLink switch once and dismiss the popup with **OK**.
     2. Return to AuroLink and tap **"Switch greyed out? Open App info"**.
     3. Tap **⋮ (three dots)** in the top-right corner → **"Allow restricted settings"** and confirm with PIN / fingerprint.
     4. Open **Accessibility → Installed apps → AuroLink** again and enable the switch.
2. **Battery optimization** — tap **"Request exemption"** so Android doesn't kill the USB link with the screen off.
3. **Microphone**, **Car Bluetooth**, and **Notifications** — tap **"Allow"**.

---

### Step 3. Enable Android Auto Developer Mode (One-Time Setup)
Android Auto requires developer mode enabled once to accept local Head Unit Server connections:

1. Open your phone's **Settings** and search for **"Android Auto"**.
2. Scroll all the way down to **"Version"** (or *"Version and permission info"*).
3. Tap **"Version" 10 times quickly** → tap **OK** when asked *"Allow development settings?"*.

*(Done once — from now on, AuroLink starts Android Auto's Head Unit Server automatically in the background.)*

---

### Step 4. Connect to Your Car
1. **Pair your phone to your car's Bluetooth** (one-time setup — reconnects automatically afterward).
2. **Plug your phone into the car's USB data port** with a reliable data cable.
3. If Android asks which app to open for the USB accessory, choose **AuroLink** and tap **"Always"**.
4. Within a few seconds, **full-screen Android Auto** opens on the car display — you can turn off your phone's screen and put it away.

---

## Frequently Asked Questions (FAQ)

### Do I need Bluetooth? Can audio go over the USB cable?
Yes, Bluetooth is required. Most CarbitLink head units do not expose USB audio channels and route media/voice audio over the car's native Bluetooth instead. This keeps the full USB bandwidth free for smooth `1920×1080 @ 60 fps` video. If Bluetooth is disconnected, audio falls back to the phone speaker.

### Music stutters when navigation and a music player run together
1. In your phone's **Settings → Apps**, set **Battery → Unrestricted** for both your navigation app and music app.
2. In **AuroLink Settings → Android Auto → Mic / speaker for Android Auto**, you can switch to **"Phone plays music and prompts itself (over Bluetooth to the car)"** to bypass audio re-encoding.

### The car screen is stuck on "AA: starting head unit server…"
Almost always this means **Step 3** (Android Auto developer mode) has not been completed. Tap "Version" 10 times in Android Auto Settings and confirm "OK". You can verify by tapping `⋮` in the top-right of Android Auto Settings and checking that **"Start head unit server"** is visible.

### How do I exit full-screen Android Auto back to the car menu?
- Tap the standard **Exit** icon inside Android Auto's app drawer, **or**
- **Press and hold the top-left corner** of the car screen for **2 seconds**.

### Something went wrong — how do I share a diagnostic log?
1. On AuroLink's home screen, tap the circular **Logs** button (next to Settings) or open **Settings → Debug → Logs & diagnostics**.
2. Toggle **"Debug & logging mode"** on (it does not reduce video quality or disable 60 fps).
3. If an issue occurs while driving, tap **"Drop marker in log"**, then **"Send to Telegram"** / **"Send to MAX"** or **"Save report to Downloads"**, and attach the report to a GitHub Issue.

---

## Key Features

- **Zero-config automatic setup:** resolution, frame rate (up to 60 fps), bitrate, and DPI scaling are negotiated automatically for your car's display.
- **Direct H.264 passthrough (60 fps, zero re-encoding)** when the screen matches 16:9 (`1920×1080` / `1280×720`), with seamless automatic fallback to safe encoding if the car overlays climate/camera panels.
- **Resilient USB link:** automatic reconnection after USB drops or engine off/on ignition cycles without unplugging the cable.
- **Unified software audio mixer:** mixes media, navigation guidance, and system audio into a single stable `AudioTrack` (eliminates Android 14–17 `AudioFlinger` dead-track storms), plus working voice/microphone and call handling.
- **Direct multi-touch** (pinch-to-zoom on maps) and Back / Home controls.
- **Minimal permissions & privacy:** **no** Notification Listener, **no** `CAMERA` permission (QR scanning uses Google Code Scanner), **no** GPS tracking (Android 13+ uses `NEARBY_WIFI_DEVICES` with `neverForLocation`; on Android 10–12 the OS mandates `ACCESS_FINE_LOCATION` solely for Wi-Fi Direct peer discovery), **no** screen capture (`MediaProjection`), and **no** silent APK installer; Accessibility Service is strictly scoped to `com.google.android.projection.gearhead`.
- **Universal OLED dark design:** clean `#06080B` interface with a live connection hub, built-in diagnostic console, and automatic log cleanup.

---

## Building from Source

Requires **JDK 17** and **Android SDK 34**:

```bash
# Debug build + unit tests + lint
./gradlew clean testDebugUnitTest lintDebug assembleDebug

# Release build (requires local keystore.properties — never commit it!)
./gradlew assembleRelease
```

---

## Credits & License

Forked and heavily developed from [JObersi10/CarAALink](https://github.com/JObersi10/CarAALink) (with additional protocol insights studied from `alimorgaan/AA-Bridge`).

Licensed under **GPL-3.0** — see [LICENSE](LICENSE).
