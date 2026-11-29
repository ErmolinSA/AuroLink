# Design: Native Android Auto Experience & Hybrid Direct H.264 Passthrough

**Date:** 2026-11-27  
**Target Hardware:** Samsung Galaxy S24 Ultra (Android 15–17 / One UI 9) + Jetour Dashing 2024 1.6 190 hp (Android 9, 12.8"/15.6" Full HD landscape head unit, CarbitLink USB-AOA)  
**Scope:** Personal-use local copy (`D:\CarAALink`), no remote commits/pushes.

---

## 1. Intent & Why

The owner wants CarAALink to behave **1-to-1 like factory-integrated wired Android Auto** and run **as smoothly as possible**: plug in USB, land directly inside Android Auto with no third-party launcher tiles or floating overlay chrome, get crisp 60 fps visuals with minimal latency, responsive touch, proper navigation voice prompts over music, and native car button behavior — while keeping the phone app UI fully in Russian.

Today, five architectural gaps break the native-AA illusion:
1. **Visible wrapper chrome & slow startup:** `aa_auto_launch` defaults to `false`, a floating `⌂` corner button covers AA's top-left corner, car `Back`/`Home` buttons eject out of AA to CarAALink's Home screen, and `CarSession.openAndroidAuto()` sleeps blindly for `2500 ms` + `2000 ms`.
2. **Double video transcode & 30 fps default:** AA defaults to `30 fps`, is decoded into a `TextureView` on a `VirtualDisplay`, and is re-encoded a second time by `CarVideoEncoder` at `75 fps` — adding latency, compression loss, and heat even when the car panel matches an exact AA 16:9 resolution (`1920×1080` or `1280×720`). Also `CaptureConfig.encodeHeight` currently truncates `1080 -> 1072`.
3. **Sluggish touch pipeline:** Every car touch hops through `MainLooper` -> `Presentation` -> `TextureView` with a `30 ms` (~33 Hz) move throttle and a fixed `18 px` slop threshold, while discarding CarbitLink's multi-touch `slot` field.
4. **Single-channel audio without guidance ducking or call-state focus:** Only `AUDIO_STREAM_MEDIA` is advertised — navigation prompts lack a dedicated `GUIDANCE` stream with smooth music ducking, system chimes lack `SYSTEM`, and incoming phone calls never trigger unsolicited `LOSS_TRANSIENT` notifications to Gearhead.
5. **No hardware key forwarding or PXC Bluetooth MAC handoff:** Car/steering keys aren't advertised in `InputSourceService`, and any Bluetooth MAC advertised by CarbitLink PXC (`0x10010`/`0x10400`) is ignored.

---

## 2. Goals, Non-Goals & Anti-Goals

### Goals
- **Transparent Native AA Entry:** Plugging USB opens Android Auto directly with zero CarAALink UI chrome on screen by default, while keeping Settings/Home/Mirror reachable on demand (hidden corner long-press or AA's own Exit icon).
- **Hybrid Zero-Transcode Video (Direct H.264 Passthrough) with Seamless Fallback:** When Jetour's `CONFIG_CAPTURE` dimensions match AA's negotiated resolution with zero crop margins (and no overlay chrome is needed), forward Gearhead's Annex-B H.264 stream directly into CarbitLink's `MirrorDataChannel` (skipping `AaVideoDecoder` + `VirtualDisplay` + `CarVideoEncoder`). Automatically fall back to the hardware decode->crop->encode pipeline whenever dimensions don't match (e.g., if a climate bar shrinks the CarbitLink viewport to `1920×960`), when `aa_direct_h264` is toggled off, when `aa_transparent_mode` is off or `debug_overlay` is on, on cold-start timeout, or when entering Home/Mirror.
- **60 fps & Direct Low-Latency Touch:** Default AA to `60 fps`; route AA touches directly from `CarSession.onTouch()` into `AaSessionProbe.sendTouch()` (bypassing `MainLooper`/`Presentation`/`TextureView`), throttled to `12 ms` (~83 Hz) with resolution-scaled touch slop and multi-slot `pointerId` support.
- **Native 3-Stream AA Audio & Loopback-Safe AudioFocus:** Advertise and play `MEDIA` (AAC-LC 48 kHz stereo), `GUIDANCE` (PCM 16 kHz mono, `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE`), and `SYSTEM` (PCM 16 kHz mono, `USAGE_ASSISTANCE_SONIFICATION`) with local Channel-4 volume ducking during Guidance playback and phone-call mode detection (`AudioManager.mode`) driving unsolicited AA `AudioFocusNotification` without self-preempting the phone's own music apps.
- **Native Key Forwarding & Optional PXC Bluetooth Handoff:** Advertise standard Android Auto keycodes in `InputSourceService` and forward `KEY_BACK`/`KEY_HOME` into AA while in AA mode; capture valid Bluetooth MAC from CarbitLink PXC (`0x10010`/`0x10400`) and advertise AA `BluetoothService` when non-empty.
- **Fast Startup:** Replace fixed 4.5 s sleeps with 150 ms polling of `127.0.0.1:5277`.

### Non-Goals
- No wireless CarbitLink (`EC_TRANSPORT_ANDROID_WIFI`) or wireless AA transport.
- No raw audio over CarbitLink USB (wire framing remains unconfirmed; car speakers continue using Bluetooth A2DP / LE Audio).
- No removal of `CarHomePresentation`, `MirrorPresentation`, `CarVideoEncoder`, or `AaPreviewActivity` — they remain intact as the automatic fallback and optional tools.
- No speculative changes to unconfirmed CarbitLink binary opcodes.

### Anti-Goals (what makes this a failure even if it compiles)
- Black or stretched screen on Jetour if its `CONFIG_CAPTURE` viewport is non-16:9, if `1080` gets truncated to `1072`, if AA fails to connect on cold start, or if Android 9's hardware decoder rejects Gearhead's H.264 stream (must have automatic fallback + instant 1-tap toggle in Settings).
- Trapping the user with no way to reach CarAALink's Home/Mirror if needed (must preserve hidden escape gesture + AA Exit).
- Calling `AudioManager.requestAudioFocus(AUDIOFOCUS_GAIN)` on single-phone loopback and self-killing Spotify/Yandex Music.
- Breaking Gearhead's H.264 reference chain in passthrough mode by injecting stale IDRs during normal static-screen pauses.
- Breaking any of the 112 existing unit/Robolectric tests, breaking Russian localization parity, or introducing Lint/compiler warnings.

---

## 3. Constraints

- `minSdk = 29`, `targetSdk = 34`, JDK 17, Kotlin, native Android APIs only (no external dependencies added).
- **Full Russian UI (Forced):** All user-facing screens, settings, summaries, notifications, and messages must be in idiomatic Russian (`values-ru/strings.xml`) with exact key and format-specifier parity against `values/strings.xml` (verified by `RussianLocalizationTest`). Per owner decision, the app forces the Russian locale (`ru`) via `AppCompatDelegate.setApplicationLocales` and base-context wrapping so all Activities, foreground service notifications, and CarDisplay presentations render in Russian even if the phone OS language is set to English.
- Protocol field numbers and enum values for AA must cite confirmed public `aasdk` / `openauto` protobuf definitions (`aap_protobuf`), never guessed.
- Live hardware behavior on Jetour Dashing + S24 Ultra cannot be verified on JVM; every new policy/router/framing/audio-focus component must be cleanly isolated for JVM/Robolectric unit testing.

---

## 4. Approaches Considered

| Approach | Summary | Trade-off | Verdict |
|---|---|---|---|
| **1. Polished Transcode Only** | Keep `AA -> decode -> VirtualDisplay -> CarVideoEncoder -> USB`, add transparent mode, 60 fps, direct touch, 3-channel audio, keys, fast start | Safe on any aspect ratio; keeps ~15–25 ms extra double-transcode latency + higher heat | Not chosen |
| **2. Hybrid Native AA + Direct H.264 Passthrough with Auto-Fallback** | Everything in Approach 1 **plus** direct H.264 Annex-B forwarding when `CONFIG_CAPTURE` matches AA resolution with zero margins, automatic fallback to transcode otherwise + Settings toggle | Slightly higher state-transition complexity in `CarSession`, requires careful passthrough pull/stall/cold-start handling; delivers true native USB latency & clarity on 16:9 Jetour with zero brick risk on non-16:9 viewports | **Chosen by user** |
| **3. Stripped Passthrough-Only Proxy** | Remove Home, Mirror, `CarDisplay`, and `CarVideoEncoder` entirely | Unusable if Jetour's climate bar makes the CarbitLink viewport non-16:9 or if Android 9's H.264 decoder rejects Gearhead's bitstream | Rejected |

---

## 5. Architecture & Detailed Design

### 5.1 Transparent Native AA Mode & Settings Defaults

New / updated preferences in `root_preferences.xml`, `AppSettings.kt`, `CarProfiles.kt`, `SettingsActivity.kt`, and RU/EN `strings.xml`:
- `aa_auto_launch`: change default from `false` to **`true`** (plug USB -> immediately enter AA on `CONFIG_CAPTURE`).
- `video_frame_rate`: change default from `"30"` to **`"60"`** (still user-selectable between `30` and `60`).
- `aa_transparent_mode` (new `SwitchPreferenceCompat`, default **`true`**, included in `CarProfiles`):
  - When `true`, `AaCarPresentation` does **not** render the visible `⌂` corner button, and `AA_PASSTHROUGH` is allowed when dimensions match.
  - When `false`, `AaPassthroughPolicy` returns `false` so `ENCODER` mode renders `AaCarPresentation` with the visible `⌂` button.
  - Exiting AA back to CarAALink Home in transparent mode remains possible via:
    1. Tapping Android Auto's own "Exit" app icon (Gearhead sends `MSG_SHUTDOWN_REQUEST`, `AaSessionProbe` cleanly ends, `CarSession` switches to `ENCODER` mode and shows Home), OR
    2. A hidden **2-second long-press** inside the top-left `72×72` car-pixel escape zone (tracked in `AaDirectTouchRouter` — emits zero UI chrome; short taps in that corner still pass through normally to Android Auto). Triggering escape cleanly stops `AaSessionProbe` (matching existing `ENCODER` behavior so Gearhead is released cleanly with zero DPB corruption on re-entry) and transitions to `ENCODER` Home.
- `aa_direct_h264` (new `SwitchPreferenceCompat`, default **`true`**, included in `CarProfiles`):
  - Enables Hybrid Direct H.264 Passthrough when eligible; turning it off immediately triggers live reconfiguration into `ENCODER` mode.
- **Live reconfiguration (`SettingsActivity.videoSettingKeys`):**
  - Add `"aa_direct_h264"`, `"aa_transparent_mode"`, `"debug_overlay"`, and `"aa_fill_mode"` to `SettingsActivity.videoSettingKeys` so changing any of them during a live car session immediately reconfigures `CarSession` via `AaReconnectBus.onVideoSettingsChanged`.

### 5.2 Fast Startup Polling (`CarSession.openAndroidAuto()`)

Replace blind sleeps:
- Track `lastAaProbeStoppedAtMs` (`SystemClock.elapsedRealtime()`) whenever `CarSession` stops an `AaSessionProbe`.
- When `isListening(5277)` is `false` and `autoStartHeadUnitServer` is enabled:
  - Trigger `HeadUnitServerLauncher.start(context)`.
  - Poll `isListening(5277)` every **150 ms** for up to **3000 ms** (breaking immediately once listening instead of always sleeping 2500 ms).
- When `isListening(5277)` is `true`:
  - Only apply the Gearhead teardown grace delay if a previous probe was stopped within the last `2500 ms` (`remaining = (1500L - elapsedSinceStop).coerceAtLeast(0L)`). On a cold plug-in where the server was already running idle, **0 ms sleep** -> instant TCP connect.

### 5.3 Hybrid Direct H.264 Passthrough (`AaPassthroughPolicy` + `CaptureConfig` + `AaServiceDiscovery` + `CarSession`)

#### Resolution Alignment Fixes (Making 1080p & 720p Passthrough Actually Reachable)
1. **`CaptureConfig` exact `1080` preservation (`MirrorChannels.kt`):**
   - Previously `encodeHeight = height and 15.inv()` truncated `1080 -> 1072` (causing `1080 != 1072` to fail passthrough eligibility AND causing `0x11` reply to advertise `1920×1072` on a `1920×1080` panel).
   - Update `CaptureConfig.alignEncodeDim(dim: Int)`: preserve `1080` verbatim (`if (dim == 1080) 1080 else (dim and 15.inv())`), since `1080` is a standard H.264 height (`1080 % 8 == 0`, coded as 1088 macroblocks with standard SPS crop) natively supported by every Android `MediaCodec` H.264 encoder/decoder and CarbitLink 1080p head unit. All 16-aligned dimensions (`1920×720`, `1280×720`, `1920×960`, etc.) remain completely unchanged.
2. **`AaServiceDiscovery.configFromSettings()` exact panel-resolution match (`AaServiceDiscovery.kt`):**
   - In Auto mode (`customWh == null && !preview && !videoDownscale720p`), if `(carWidth, carHeight)` exactly matches one of the orientation-filtered `AaResolution` candidates (`800×480`, `1280×720`, `1920×1080`, `2560×1440`, or portrait equivalents), pick that exact `AaResolution` instead of hardcoding `1920×1080`.
   - Result: a `1920×1080` Jetour picks `1920×1080` -> exact passthrough match; a `1280×720` panel picks `1280×720` -> exact passthrough match (zero oversampling!); an ultrawide `1920×720` panel still hits `ultrawidePanel -> R1280X720 + 240px margin` (no regression on existing tests).

#### Eligibility Policy (`AaPassthroughPolicy.kt`, pure Kotlin, unit-tested)
Passthrough is active if and only if **all** of the following hold:
1. `enabled == true` (`AppSettings.aaDirectH264(context)`) and `!blacklistedForSession`.
2. `captureConfig != null` and `aaConfig.widthMargin == 0 && aaConfig.heightMargin == 0`.
3. `aaConfig.resolution.width == captureConfig.encodeWidth && aaConfig.resolution.height == captureConfig.encodeHeight`.
4. `transparentMode == true` (`AppSettings.aaTransparentMode(context)` — when `false`, `ENCODER` mode renders the visible `⌂` button).
5. `debugOverlayEnabled == false` (`AppSettings.debugOverlay(context)` — when `true`, `ENCODER` mode renders the on-screen PerfStats HUD).

*Examples:*
- Jetour reports `1920×1080`, Auto AA picks `1920×1080` (`margins = 0,0`), transparent on, debug off -> **Passthrough engages**.
- Jetour shows bottom climate bar and reports `1920×960` -> `960 != 1080` and `heightMargin > 0` -> **Transcode automatically engages** with clean margin cropping.
- User enables `video_downscale_720p` on a `1920×1080` screen (`1280 != 1920`) -> **Transcode automatically engages** so the car receives the `1920×1080` frame dimensions it requested.

#### Lifecycle & Stream Handoff in `CarSession`
`CarSession` tracks `private var videoSourceMode = VideoSourceMode.ENCODER` (`ENCODER` vs `AA_PASSTHROUGH`) under `lifecycleLock` / `frameLock`:
1. **Cold USB connect (`onCaptureConfig`):**
   - If `!aaAutoLaunch || !passthroughEligible`: start `CarVideoEncoder` + `CarDisplay` immediately as today.
   - If `aaAutoLaunch && passthroughEligible`:
     - **Immediate manual-start check:** If `!isListening(5277) && !autoStartHeadUnitServer`, start `ENCODER` mode immediately so the car screen displays the manual-start prompt rather than sitting blank.
     - Otherwise, set `videoSourceMode = VideoSourceMode.AA_PASSTHROUGH`, skip starting `CarVideoEncoder`/`CarDisplay`, set `displayMode = AA`, arm a **6-second cold-start fallback timer**, and immediately launch `openAndroidAuto()`.
     - **Cold-start fallback timer (`6000 ms`):** If `videoSourceMode == AA_PASSTHROUGH` and `!probe.hasReceivedVideo` when the timer fires, switch seamlessly to `ENCODER` mode (`switchToEncoderMode(keepProbe = true)`) so the user sees CarAALink's live connecting/error status on the car screen while `AaSessionProbe` keeps connecting or retrying.
   - `onStartVideo()` returns `true` when `encoder != null || videoSourceMode == VideoSourceMode.AA_PASSTHROUGH`.
2. **Mid-session `CONFIG_CAPTURE` viewport change (e.g. climate bar `1920×1080` -> `1920×960`):**
   - Re-evaluate `AaPassthroughPolicy.isEligible(...)`.
   - If currently in `AA_PASSTHROUGH` and no longer eligible: call `switchToEncoderMode(keepProbe = true)` — starts `CarVideoEncoder` + `CarDisplay` at the new `captureConfig`, detaches the passthrough sink, attaches `AaVideoDecoder` to `AaCarPresentation`, and replays `AaSessionProbe`'s cached SPS/PPS+IDR so **the live AA session, navigation, and music continue without dropping**.
3. **Switching Home -> AA or Exiting AA -> Home:**
   - **Home -> AA (when `passthroughEligible`):** stop `AaVideoDecoder`, release `CarVideoEncoder` + detach `CarDisplay`, reset stream framing state (`codecConfig = null`, `configSent = false`, `waitingForKey = true`, `pullQueue.clear()`, `discardingUntilKeyframe = false`, cancel `starvationRunnable`), set `videoSourceMode = AA_PASSTHROUGH`, and attach `AaSessionProbe`'s raw H.264 sink directly to `onAaPassthroughFrame`.
   - **AA -> Home (AA Exit, 2-second escape gesture, or AA fatal watchdog):** stop `AaSessionProbe` cleanly and call `switchToEncoderMode(keepProbe = false)` -> starts `CarVideoEncoder` + `CarDisplay.attach()` and shows Home.
4. **Frame routing in `AA_PASSTHROUGH` mode (`onAaPassthroughFrame`):**
   - `AaSessionProbe` invokes a raw frame callback `(isConfig: Boolean, nal: ByteArray, isKey: Boolean)` on `mediaExecutor` (zero `AaVideoDecoder` allocation while in passthrough).
   - `onAaPassthroughFrame` feeds the same `synchronized(frameLock)` delivery path as `onEncodedFrame`, with **two passthrough-specific rules**:
     - **Rule A (Static-screen silence):** Never run the 500 ms `starvationRunnable` IDR-injection loop in `AA_PASSTHROUGH` mode. Gearhead legitimately pauses frames on static screens, and re-injecting an old IDR corrupts Gearhead's DPB because we cannot force Gearhead to emit a fresh IDR.
     - **Rule B (Unrecoverable backpressure / stream-reopen auto-fallback):** Whenever `AA_PASSTHROUGH` enters `discardingUntilKeyframe = true` (dropped P-frame on backlog/pullQueue overflow) **or** `onDataStreamOpen` (`tcp:10920` reopen) occurs mid-session while waiting for an IDR, record `passthroughDiscardStartedAtMs`. If no natural IDR arrives from Gearhead within **2500 ms**, automatically downgrade to `ENCODER` mode for the rest of the session (`passthroughBlacklistedForSession = true`, log reason, call `switchToEncoderMode(keepProbe = true)` which starts `CarVideoEncoder` + `AaVideoDecoder` and replays cached SPS/PPS+IDR) so the car screen never freezes waiting for a long GOP.
   - `bitrateAdaptTick` is paused in `AA_PASSTHROUGH` (Gearhead owns H.264 bitrate; `AdaptiveBitrateController` runs only in `ENCODER` mode).
   - `PerfStats.recordMirrorFrame(nal.size)` and `PerfStats.recordAaFrame(nal.size)` still record metrics for diagnostics.

### 5.4 Direct Low-Latency Touch Pipeline (`AaDirectTouchRouter.kt`)

New pure-Kotlin component `AaDirectTouchRouter` (unit-tested) owned by `CarSession` and used whenever `CarSession` is in AA mode (**both** `AA_PASSTHROUGH` and `ENCODER` modes):
1. **Multi-slot protocol preservation (`MirrorChannels.kt`):**
   - Extend `MirrorHost.onTouch(action: Int, x: Int, y: Int, slot: Int = 0)` so `MirrorControlChannel` passes the `slot` field (`bb.short.toInt()`) instead of discarding it.
   - Maintain `activePointers: LinkedHashMap<Int, Pair<Int, Int>>` inside `AaDirectTouchRouter` keyed by `slot`:
     - `ACTION_DOWN` on a new slot: if map was empty -> AA action `0` (`ACTION_DOWN`); if another slot is already down -> AA action `5` (`ACTION_POINTER_DOWN`).
     - `ACTION_MOVE`: update slot coords, throttle at **`12 ms`** (~83 Hz, vs old 30 ms), send AA action `2` (`ACTION_MOVE`) with all active pointers.
     - `ACTION_UP`: if last slot -> AA action `1` (`ACTION_UP`); if other slots remain -> AA action `6` (`ACTION_POINTER_UP`), then remove slot.
2. **Coordinate Mapping (exact parity with `AaCarPresentation`):**
   - Given car touch `(carX, carY)` in `(carWidth, carHeight)`, AA video `(videoWidth, videoHeight)`, margins `(widthMargin, heightMargin)`, and `fillMode` (`FIT` / `FILL`), compute the exact rendered `TextureView` rectangle (`contentW = videoWidth - widthMargin`, `contentH = videoHeight - heightMargin`).
   - In `AA_PASSTHROUGH` mode (`widthMargin == 0`, `heightMargin == 0`, `videoSize == carSize`), this collapses to a 1:1 clamp `(carX.coerceIn(0, contentW - 1), carY.coerceIn(0, contentH - 1))`.
   - Pass through `AaTouchSlop` with resolution-scaled threshold:
     `slopPx = (contentHeight * 0.015).coerceIn(8.0, 24.0)` (~11 px at 720p, ~16 px at 1080p).
   - Dispatch directly to `AaSessionProbe.sendTouch(pointers, actionIndex, aaAction)` right from `AdbTransport`'s thread (enqueued onto `AaSessionProbe.touchExecutor`) — completely bypassing `MainLooper`, `CarDisplay`, `Presentation`, and `TextureView`.
3. **Escape Handling (Transparent vs Visible `⌂`):**
   - When `transparentMode == true`: if a single-finger `ACTION_DOWN` lands inside the top-left `72×72` car-pixel corner (`x < 72 && y < 72`) and stays within `24 px` for `2000 ms`, trigger `onEscapeToHome()` (stops `AaSessionProbe` and returns to `ENCODER` Home). Moving outside or releasing early cancels the timer cleanly, and the touch behaves normally in AA.
   - When `transparentMode == false`: `ENCODER` mode renders `AaCarPresentation` with the visible `⌂` button; touches inside the `⌂` hit box trigger `onEscapeToHome()` directly.

### 5.5 Native 3-Stream AA Audio & Loopback-Safe AudioFocus

#### Service Discovery (`AaServiceDiscovery.kt`)
When `!config.phoneMediaAudio` (`BT_PREFERRED` or `DEVICE_ONLY`), advertise all three standard `aasdk` audio sinks (`AudioStreamType.proto`: `GUIDANCE=1`, `SYSTEM=2`, `MEDIA=3`):
- Channel `4` (`CHANNEL_MEDIA_SINK_MEDIA_AUDIO`): `CODEC_AUDIO_AAC_LC (2)`, `AUDIO_STREAM_MEDIA (3)`, `48000 Hz / 16-bit / 2 ch`.
- Channel `5` (`CHANNEL_MEDIA_SINK_GUIDANCE_AUDIO`): `CODEC_AUDIO_PCM (1)`, `AUDIO_STREAM_GUIDANCE (1)`, `16000 Hz / 16-bit / 1 ch`.
- Channel `6` (`CHANNEL_MEDIA_SINK_SYSTEM_AUDIO`): `CODEC_AUDIO_PCM (1)`, `AUDIO_STREAM_SYSTEM (2)`, `16000 Hz / 16-bit / 1 ch`.

When `config.phoneMediaAudio == true` (`PHONE_DIRECT` mode), keep existing single `SYSTEM` PCM sink behavior unchanged.

#### PCM Audio Player (`AaPcmAudioPlayer.kt`)
- Lightweight `AudioTrack` player (no `MediaCodec` — AA sends raw signed 16-bit LE PCM on PCM sinks) parameterized by `usage` (`USAGE_ASSISTANCE_NAVIGATION_GUIDANCE` for Guidance, `USAGE_ASSISTANCE_SONIFICATION` for System) and `contentType`.
- Shares the same Bluetooth A2DP / LE Audio dynamic `AudioDeviceCallback` routing policy as `AaAudioPlayer` (and forced built-in speaker in `preview` mode).
- Runs on a dedicated `guidanceExecutor` so turn-by-turn announcements are never queued behind music AAC decoding.
- Invokes an `onPlaybackActiveChanged(active: Boolean)` callback on `MSG_MEDIA_START` (`true`) and `MSG_MEDIA_STOP` / `stop()` (`false`) so Channel 4 (`AaAudioPlayer`) smoothly ducks its own `AudioTrack` volume (`setVolume(0.25f)` while Guidance is speaking, restored to `1.0f` when Guidance stops).

#### Loopback-Safe `AudioFocus` Controller (`AaAudioFocusController.kt`)
*Why not call `AudioManager.requestAudioFocus(AUDIOFOCUS_GAIN)`?* Because CarAALink, Gearhead, Spotify/Yandex Music, and Maps all run on the **same Android phone** sharing one `AudioManager`. If CarAALink requests `AUDIOFOCUS_GAIN` when AA asks for focus, Android immediately sends `AUDIOFOCUS_LOSS` to the user's own music app (killing playback in a self-preemption loop and breaking `PHONE_DIRECT`).

Instead, `AaAudioFocusController` implements exact `aasdk` `AudioFocusStateType.proto` constants (`GAIN=1`, `GAIN_TRANSIENT=2`, `LOSS=3`, `LOSS_TRANSIENT_CAN_DUCK=4`, `LOSS_TRANSIENT=5`, `GAIN_MEDIA_ONLY=6`, `GAIN_TRANSIENT_GUIDANCE_ONLY=7`):
- Handles AA `MSG_AUDIO_FOCUS_REQUEST` (`requestType`: `1=GAIN`, `2=GAIN_TRANSIENT`, `3=GAIN_TRANSIENT_MAY_DUCK`, `4=RELEASE`):
  - If a phone call is currently active (`AudioManager.mode in (MODE_IN_CALL, MODE_RINGTONE)`): reply `LOSS_TRANSIENT (5)` for `GAIN (1)`, allow `GAIN_TRANSIENT_GUIDANCE_ONLY (7)` for `GAIN_TRANSIENT_MAY_DUCK (3)`.
  - Otherwise:
    - `1 (GAIN)` -> reply `GAIN (1)`
    - `2 (GAIN_TRANSIENT)` -> reply `GAIN_TRANSIENT (2)`
    - `3 (GAIN_TRANSIENT_MAY_DUCK)` -> reply `GAIN_TRANSIENT_GUIDANCE_ONLY (7)`
    - `4 (RELEASE)` -> reply `LOSS (3)`
- Monitors real phone call state via `AudioManager.OnModeChangedListener` (API 31+, plus checking `AudioManager.mode` on API 29–30):
  - When entering `MODE_IN_CALL` or `MODE_RINGTONE` while AA holds focus -> send unsolicited `MSG_AUDIO_FOCUS_NOTIFICATION(LOSS_TRANSIENT = 5)` so AA pauses music cleanly.
  - When returning to `MODE_NORMAL` after call end -> send unsolicited `MSG_AUDIO_FOCUS_NOTIFICATION(GAIN = 1)` so AA resumes music like a factory head unit.
- Always unregisters listener and restores Channel 4 volume to `1.0f` on session teardown (`attemptOnce` `finally`).

### 5.6 Native Hardware Key Forwarding (`InputSourceService` + `CarSession`)

- In `AaServiceDiscovery.kt`, add `keycodes_supported` (field `1`, repeated `int32` in `InputSourceService.proto`, confirmed in `aasdk`) advertising:
  `KEYCODE_HOME (3)`, `KEYCODE_BACK (4)`, `KEYCODE_CALL (5)`, `KEYCODE_ENDCALL (6)`, `KEYCODE_SEARCH (84)`, `KEYCODE_MEDIA_PLAY_PAUSE (85)`, `KEYCODE_MEDIA_NEXT (87)`, `KEYCODE_MEDIA_PREVIOUS (88)`, `KEYCODE_MEDIA_PLAY (126)`, `KEYCODE_MEDIA_PAUSE (127)`, `KEYCODE_VOICE_ASSIST (231)`.
- Add `AaSessionProbe.sendKeyEvent(keyCode: Int)` writing `InputReport` (`MSG_INPUT_REPORT = 32769`):
  - `field 1`: timestamp (us)
  - `field 4`: `KeyEvent` (`field 1` repeated `Key`: `keycode=1`, `down=2 bool`, `metastate=3`, `longpress=4 bool`), sending `down=true` followed by `down=false`.
- In `CarSession.onKey(key)`:
  - When in AA mode (`displayMode == Mode.AA` and `AaSessionProbe.active != null`): map `MirrorControlChannel.KEY_BACK (1044) -> KeyEvent.KEYCODE_BACK (4)` and `MirrorControlChannel.KEY_HOME (1042) -> KeyEvent.KEYCODE_HOME (3)` and forward to `AaSessionProbe.sendKeyEvent(...)` instead of calling `display.showHome()`.
  - Log any unknown car keycodes clearly (even with verbose logging off) so if Jetour sends steering-wheel keycodes on `REQ_SCREEN_EVENT` type 4, they appear immediately in the log for mapping.

### 5.7 Optional PXC Car Bluetooth MAC -> AA `BluetoothService`

- In `PxcChannel.kt`:
  - Extract non-empty `btAddress` from `0x10010` (`CLIENT_INFO`) and `address` from `0x10400` (Bluetooth info) when matching `^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$` and not `00:00:00:00:00:00`.
  - Pass via callback to `CarSession` -> `CarScreenInfo.updateBluetoothAddress(mac)` (cleared on disconnect).
- In `AaServiceDiscovery.kt`:
  - If `config.carBluetoothAddress` is non-null (valid MAC from PXC): include `BluetoothService` on channel `7` (`Service.bluetooth_service = field 6`: `car_address = field 1 (string)`, `supported_pairing_methods = field 2 (varint 4 = PAIRING_METHOD_PIN)` per `aasdk` `BluetoothService.proto`).
  - If `carBluetoothAddress` is null/blank (e.g., head unit sends `""`), omit `BluetoothService` completely so discovery matches the currently proven response.
- In `AaSessionProbe.kt`:
  - Handle `CHANNEL_BLUETOOTH (7)` `BLUETOOTH_PAIRING_REQUEST (32769)` by replying `BLUETOOTH_PAIRING_RESPONSE (32770)` with `status = 0 (STATUS_SUCCESS)` and `already_paired = true`.

### 5.8 Smooth Car Home Background Caching (Minor Polish)

- Cache the decoded background `Bitmap` in `CarHomePresentation` (invalidated by file `lastModified` + path, decoded off the main thread when missing) so even when Home IS shown, it never stalls the UI thread.

---

## 6. Decisions Made as Builder Calls (for User Verification)

1. **Default behavior:** `aa_auto_launch = true`, `video_frame_rate = "60"`, `aa_transparent_mode = true`, `aa_direct_h264 = true` — all configurable in Settings & Car Profiles, with live session reconfiguration when toggled.
2. **Exact 1080p & 720p alignment:** `CaptureConfig` preserves `1080` instead of truncating to `1072`, and `AaServiceDiscovery` Auto mode picks exact `AaResolution` matches (`1280×720` on `1280×720`, `1920×1080` on `1920×1080`) so Direct Passthrough engages reliably on both 1080p and 720p head units.
3. **Hidden escape & overlay priority:** In Transparent Mode, a 2-second long-press in the top-left `72×72` px corner exits AA cleanly (stopping `AaSessionProbe`) in addition to AA's own Exit icon. Turning `aa_transparent_mode` OFF or `debug_overlay` ON yields Passthrough to Transcode so the `⌂` button / HUD actually renders.
4. **Passthrough safety nets (cold-start, mid-session resize, stall):**
   - Cold plug-in falls back to `ENCODER` immediately if Head Unit Server isn't running and auto-start is off, or after `6 s` if no AA video arrives.
   - Mid-session `CONFIG_CAPTURE` resize (e.g. Jetour climate bar `1920×1080 -> 1920×960`) switches straight to `ENCODER` **without dropping the live AA session**.
   - Never inject stale IDRs during static-screen silence; if a dropped P-frame or `tcp:10920` reopen waits > `2500 ms` without a natural IDR from Gearhead, downgrade to `ENCODER` for the remainder of the session.
5. **Loopback-safe 3-stream audio & ducking:** Advertise `MEDIA` (AAC-LC 48 kHz stereo) + `GUIDANCE` (PCM 16 kHz mono) + `SYSTEM` (PCM 16 kHz mono). Never call `AudioManager.requestAudioFocus(AUDIOFOCUS_GAIN)` on loopback (prevents self-killing Spotify/Yandex Music); duck Channel 4 locally (`setVolume(0.25f)`) during Guidance announcements, and detect phone calls via `AudioManager.mode` (`LOSS_TRANSIENT = 5` / `GAIN = 1`).

---

## 7. Verification Plan (JVM / Robolectric + Hardware Checklist)

### Automated Tests (Required Before Completion)
- `AaPassthroughPolicyTest`: exact-match eligibility (`1920×1080` and `1280×720`), non-16:9 climate-bar fallback (`1920×960`), margin-present fallback, `transparentMode=false` fallback, `debugOverlayEnabled=true` fallback, setting-disabled and session-blacklisted fallbacks.
- `CaptureConfig` & `AaServiceDiscoveryTest` updates: `1920×1080` keeps `encodeHeight=1080` (while `1920×720`/`1280×720` stay unchanged), Auto mode selects `1280×720` on `1280×720` panel, 3 audio channels (`4=MEDIA`, `5=GUIDANCE`, `6=SYSTEM`), `phoneMediaAudio=true` single-channel preservation, `keycodes_supported` presence, conditional `BluetoothService` inclusion when valid MAC is present vs omitted when blank.
- `AaDirectTouchRouterTest`: 1:1 passthrough mapping, FIT/FILL + margin mapping, multi-slot pointer tracking (`0`/`5`/`6`/`1`), 12 ms move throttling, resolution-scaled slop, 2 s top-left corner escape trigger & cancellation on move/up.
- `AaAudioFocusControllerTest`: `GAIN (1)` / `GAIN_TRANSIENT (2)` / `GAIN_TRANSIENT_MAY_DUCK -> GAIN_TRANSIENT_GUIDANCE_ONLY (7)` / `RELEASE -> LOSS (3)` mapping + call-mode `LOSS_TRANSIENT (5)` / `GAIN (1)` transitions (and zero `AudioManager.requestAudioFocus` self-preemption).
- `AaPcmAudioPlayer` + local Channel-4 ducking test, `PxcChannel` BT MAC extraction test, `CarSession` cold-start & passthrough-to-encoder fallback tests, and `RussianLocalizationTest` parity for all new preference strings.
- Full verification command: `./gradlew clean testDebugUnitTest lintDebug assembleDebug --console=plain` + APK SHA-256 + `apksigner verify`.

### Live Hardware Validation on Jetour Dashing + S24 Ultra (Post-Build)
1. Plug USB -> check logcat for Jetour's exact `CONFIG_CAPTURE` (`width×height`) and confirm whether `AA_PASSTHROUGH` or `ENCODER` auto-selected cleanly.
2. Verify 60 fps fluidity, map pinch/pan responsiveness, and zero `⌂` chrome (plus 2 s top-left escape to Home).
3. Verify music + Yandex/Google Maps navigation prompt ducking + incoming phone call pause/resume.
4. Verify Jetour steering wheel / panel Back & Home buttons work inside AA, and check logged `btAddress` / unknown keycodes if any.
5. Verify 1-tap toggle of `aa_direct_h264` in Settings cleanly switches between Passthrough and Transcode.
