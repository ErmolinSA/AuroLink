<p align="center">
  <img src="docs/readme/banner.svg" alt="CarAALink" width="100%" />
</p>

CarAALink is a native Android replacement for a CarbitLink USB CarPlay/Android
Auto dongle. An Android phone connects directly to a factory head unit that
speaks CarbitLink; no external adapter is required.

## What is implemented

- **CarbitLink transport and phone mirroring** — ADB-over-AOA transport, PXC
  control, H.264 video, touch replay, car home screen, GPS/network responses,
  and bounded USB reconnects.
- **Real Android Auto on the car screen** — the phone runs Android Auto's
  head-unit-server developer mode while CarAALink acts as the receiver. The
  implementation includes version exchange, TLS, service discovery, channel
  negotiation, H.264 decode, and rendering into the same CarbitLink encoder
  used by phone mirroring.
- **AA input** — single- and multi-touch forwarding, coordinate remapping for
  cropped video, touch-slop filtering for car-screen jitter, and cancellation
  handling.
- **AA audio and microphone** — AAC media decode with playback prebuffering,
  microphone capture, and explicit output routing to a paired Bluetooth A2DP
  device or the phone speaker. Raw audio over the CarbitLink USB protocol is
  not implemented; car-speaker playback uses the car's Bluetooth connection.
- **Reliability** — focus-aware AA watchdog, adaptive CarbitLink bitrate,
  frame-drop/reference-chain handling, stale-session callback protection, and
  lifecycle cleanup for animations and Android contexts.
- **Hybrid video** — optional direct H.264 passthrough on exact resolution
  matches, with automatic fallback to the encoder, stream guards, and bounded
  USB/media flow control.
- **Three AA audio streams** — AAC media plus PCM guidance and system sounds,
  local ducking, phone-call handling, microphone routing, and recovery from a
  dead AudioTrack.
- **Local diagnostics** — Russian debug console, markers, telemetry, and
  user-initiated report export through Telegram, MAX, or Android sharing.

Protocol details are based on live captures, decompiled evidence, and cited
open-source implementations. Unconfirmed wire details must remain marked as
unknown rather than being guessed; see `claude/claude.md` and
`docs/CarbitLink-Protocol.md`.

## Requirements

- Android 10 or newer.
- Android Auto installed, with developer mode and **Head unit server** enabled.
  In Android Auto's developer settings this is normally exposed as **Start head
  unit server**. CarAALink can automate that start through its accessibility
  service after developer mode has been enabled manually.
- A USB connection to a compatible CarbitLink/EasyConnection factory head unit.
- Bluetooth pairing with the car for audio through the car speakers.
- Runtime permissions requested by the app, including microphone, location,
  notifications, nearby Bluetooth devices on Android 12+, and screen capture
  when phone mirroring is used.

The local personal build is displayed as **AuroLink** and forces a Russian interface,
including when the phone's system language is not Russian. English resources remain
available as a localization fallback in the source tree. The Android Auto
accessibility automation recognizes both English and Russian head-unit-server labels.

## Build

Use JDK 17 and Android SDK 34:

```bash
./gradlew assembleDebug
```

The installable, debug-signed APK is written to:

```text
app/build/outputs/apk/debug/app-debug.apk
```

Install it over an existing CarAALink debug build with:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Verify

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug
```

The test suite covers pure-Kotlin protocol/state logic and Android UI/lifecycle
behavior through Robolectric. These checks do not replace an end-to-end test
with the target phone and head unit. CarbitLink implementations differ between
vehicles, so a new phone/head-unit combination still needs a live USB, video,
touch, audio, and reconnect validation before being called production-ready.

## Project layout

- `app/` — Android application, AA receiver, CarbitLink session, video/audio,
  settings, diagnostics, and tests.
- `protocol/` — isolated reverse-engineered CarbitLink protocol definitions.
- `docs/` — protocol notes and implementation plans.
- `claude/` — chronological hardware findings and working notes.
- `.github/workflows/` — debug build, tests, and development APK publishing.

## License

GPL-3.0 — see [LICENSE](LICENSE).
