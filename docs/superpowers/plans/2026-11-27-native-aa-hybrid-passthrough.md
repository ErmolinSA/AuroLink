# Native Android Auto Experience & Hybrid Direct H.264 Passthrough Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make CarAALink behave 1-to-1 like native wired Android Auto on Jetour Dashing (Android 9) + Samsung Galaxy S24 Ultra, with transparent zero-chrome startup, Hybrid Direct H.264 Passthrough (with automatic transcode fallback), 60 fps + direct multi-slot touch, 3-stream loopback-safe audio + ducking, native car key forwarding, optional PXC Bluetooth MAC handoff, and forced Russian UI.

**Architecture:** Introduce pure, unit-testable policy/routing/arbitration units (`AaPassthroughPolicy`, `AaDirectTouchRouter`, `AaAudioFocusController`, `AaPcmAudioPlayer`, `RussianLocale`) and wire them cleanly into `AaServiceDiscovery`, `AaSessionProbe`, `MirrorChannels`, `PxcChannel`, `CarDisplay`, and `CarSession`. Preserve all existing transcode/Home/Mirror paths as automatic fallbacks and never touch remote git state.

**Tech Stack:** Kotlin, Android SDK (`minSdk = 29`, `targetSdk = 34`, JDK 17), AndroidX AppCompat `1.7.0`, MediaCodec, AudioTrack, JUnit 4, Mockito, Robolectric `4.14.1`.

**Spec:** [2026-11-27-native-aa-hybrid-passthrough-design.md](file:///D:/CarAALink/docs/superpowers/specs/2026-11-27-native-aa-hybrid-passthrough-design.md)

## Global Constraints

- `minSdk = 29`, `targetSdk = 34`, JDK 17, Kotlin, native Android/AndroidX dependencies already in `app/build.gradle.kts` (no new external dependencies).
- Personal-use local workspace (`D:\CarAALink`) only: **NO `git commit`, NO `git push`, NO device/emulator installation**.
- Forced Russian UI across Activities, `UsbLinkForegroundService`, and `CarDisplay`, with 100% EN/RU key & format-specifier parity (`RussianLocalizationTest`).
- All Android Auto protobuf field numbers and enum values must match confirmed `aasdk` / `openauto` definitions (`aap_protobuf`).
- Preserve reflection-tested symbols in `CarSessionReleaseTest`: `release`, `openAndroidAuto`, `showAaSurface`, `aaWatchdog`, `aaWatchdogTick`, and worker thread name `"AA-server-check"`.
- Zero Kotlin compiler warnings, zero Android Lint errors, 100% passing unit/Robolectric tests, updated `D:\CarAALink\CarAALink-1.1.0-debug.apk` verified with `apksigner verify` + SHA-256.

## Review Focus

1. **English-locale phone still renders Russian:** On a phone configured to `en-US`, Activities and `UsbLinkForegroundService` notifications must still display Russian strings (pinned in Task 1 `RussianLocalizationTest`).
2. **Stale/dropped touch slot in multi-touch:** If a second finger lifts out of order or cancels while a first finger is held, `AaDirectTouchRouter` must emit `ACTION_POINTER_UP (6)` with the lifting pointer's index before removing it and never emit an out-of-bounds `actionIndex` or orphan slot (pinned in Task 6 `AaDirectTouchRouterTest`).
3. **Guidance stops before/after `AudioTrack` rebuild on media channel:** Ducking state (`0.25f` vs `1.0f`) must survive `AaAudioPlayer.createTrack()` format rebuilds and always reset to `1.0f` when `AaPcmAudioPlayer.stop()` runs during teardown (pinned in Task 4 `AaPcmAudioPlayerTest`).
4. **Malformed or all-zero PXC Bluetooth MAC:** Empty strings, `"00:00:00:00:00:00"`, or invalid JSON from PXC `0x10010`/`0x10400` must never crash or cause `AaServiceDiscovery` to advertise a bogus `BluetoothService` (pinned in Task 2 `PxcChannelBtTest` & Task 3 `AaServiceDiscoveryTest`).
5. **Mid-session `tcp:10920` reopen or climate-bar resize during `AA_PASSTHROUGH`:** Reopening `tcp:10920` without a fresh Gearhead IDR must downgrade cleanly to `ENCODER` after `2500 ms`, and a mid-session `1920×1080 -> 1920×960` resize must switch to `ENCODER` while keeping the live `AaSessionProbe` running (pinned in Task 7 `CarSessionPassthroughTest`).

---

### Task 1: Forced Russian Locale & Settings/Profiles Foundation

**Files:**
- Create: `app/src/main/kotlin/dev/caraalink/RussianLocale.kt`
- Modify: `app/src/main/kotlin/dev/caraalink/CarAALinkApplication.kt`
- Modify: `app/src/main/kotlin/dev/caraalink/service/UsbLinkForegroundService.kt`
- Modify: `app/src/main/kotlin/dev/caraalink/settings/AppSettings.kt`
- Modify: `app/src/main/kotlin/dev/caraalink/settings/CarProfiles.kt`
- Modify: `app/src/main/kotlin/dev/caraalink/settings/SettingsActivity.kt`
- Modify: `app/src/main/res/xml/root_preferences.xml`
- Modify: `app/src/main/res/values/strings.xml`
- Modify: `app/src/main/res/values-ru/strings.xml`
- Test: `app/src/test/kotlin/dev/caraalink/RussianLocalizationTest.kt`

**Interfaces:**
- Produces:
  - `RussianLocale.RU: Locale`
  - `RussianLocale.wrap(base: Context): Context`
  - `RussianLocale.applyApplicationLocale()`
  - `AppSettings.aaTransparentMode(context: Context): Boolean` (default `true`, key `"aa_transparent_mode"`)
  - `AppSettings.aaDirectH264(context: Context): Boolean` (default `true`, key `"aa_direct_h264"`)
  - Updated defaults: `AppSettings.aaAutoLaunch(context)` -> `true`, `AppSettings.frameRate(context)` -> `60`.

- [ ] **Step 1: Add failing tests in `RussianLocalizationTest.kt`**
  - Add test asserting `@Config(sdk = [34], qualifiers = "en")` still renders Russian text in `MainActivity` (`"Статус: отключено"`) and `UsbLinkForegroundService` notification (`"Отключено"`).
  - Add test asserting new defaults: `AppSettings.aaAutoLaunch(app) == true`, `AppSettings.frameRate(app) == 60`, `AppSettings.aaTransparentMode(app) == true`, `AppSettings.aaDirectH264(app) == true`, and that `aa_transparent_mode` + `aa_direct_h264` appear in `SettingsActivity` with Russian titles/summaries and are persisted by `CarProfiles`.
- [ ] **Step 2: Run `.\gradlew.bat :app:testDebugUnitTest --tests dev.caraalink.RussianLocalizationTest --console=plain`**
  - Expected: FAIL (missing `AppSettings` methods, old defaults, English locale on `en` qualifier).
- [ ] **Step 3: Implement `RussianLocale.kt`, locale hooks, settings defaults/keys, and EN+RU strings**
  - `RussianLocale.wrap(base)` creates a `Configuration(base.resources.configuration)` with `setLocale(RU)` and returns `base.createConfigurationContext(cfg)` (also sets `Locale.setDefault(RU)`).
  - `RussianLocale.applyApplicationLocale()` sets `AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("ru"))` if not already `"ru"`.
  - Override `attachBaseContext` in `CarAALinkApplication` and `UsbLinkForegroundService` to call `RussianLocale.wrap(base)`; call `RussianLocale.applyApplicationLocale()` in `CarAALinkApplication.onCreate()`.
  - Update `AppSettings.kt`, `CarProfiles.kt` (add `"aa_transparent_mode"`, `"aa_direct_h264"` to `PROFILE_KEYS`), `SettingsActivity.kt` (add `"aa_direct_h264"`, `"aa_transparent_mode"`, `"debug_overlay"`, `"aa_fill_mode"` to `videoSettingKeys`), `root_preferences.xml`, `values/strings.xml`, `values-ru/strings.xml`.
- [ ] **Step 4: Re-run `RussianLocalizationTest` and `MainActivityTest`**
  - Expected: PASS.

---

### Task 2: Resolution Alignment, Passthrough Policy & PXC Bluetooth MAC

**Files:**
- Create: `app/src/main/kotlin/dev/caraalink/aa/AaPassthroughPolicy.kt`
- Modify: `app/src/main/kotlin/dev/caraalink/link/MirrorChannels.kt` (`CaptureConfig.encodeWidth`/`encodeHeight`)
- Modify: `app/src/main/kotlin/dev/caraalink/link/CarScreenInfo.kt`
- Modify: `app/src/main/kotlin/dev/caraalink/link/PxcChannel.kt`
- Test: `app/src/test/kotlin/dev/caraalink/aa/AaPassthroughPolicyTest.kt`
- Test: `app/src/test/kotlin/dev/caraalink/link/PxcChannelBtTest.kt`
- Modify: `app/src/test/kotlin/dev/caraalink/link/MirrorChannelsTest.kt`

**Interfaces:**
- Produces:
  - `CaptureConfig.alignEncodeDim(dim: Int): Int` (`if (dim == 1080) 1080 else (dim and 15.inv())`)
  - `CarScreenInfo.bluetoothAddress: String?`, `CarScreenInfo.updateBluetoothAddress(mac: String?)`, `CarScreenInfo.clearBluetoothAddress()`, `CarScreenInfo.isValidBluetoothMac(mac: String?): Boolean`
  - `PxcChannel(..., onBluetoothAddress: (String) -> Unit = {})` + `PxcChannel.BT_INFO = 0x10400`
  - `AaPassthroughPolicy.isEligible(enabled: Boolean, blacklistedForSession: Boolean, captureConfig: CaptureConfig?, aaConfig: AaServiceDiscovery.Config, transparentMode: Boolean, debugOverlayEnabled: Boolean): Boolean`

- [ ] **Step 1: Write failing tests (`AaPassthroughPolicyTest.kt`, `PxcChannelBtTest.kt`, and 1080p case in `MirrorChannelsTest.kt`)**
  - `MirrorChannelsTest`: assert `CaptureConfig` `1920×1080` gives `encodeWidth == 1920, encodeHeight == 1080` (and `1080×1920` gives `1080×1920`), while `1920×720` and `1280×720` remain unchanged.
  - `AaPassthroughPolicyTest`: test `1920×1080` exact match (`true`), `1280×720` exact match (`true`), climate-bar `1920×960` (`false`), non-zero margins (`false`), `transparentMode=false` (`false`), `debugOverlayEnabled=true` (`false`), `enabled=false` (`false`), `blacklistedForSession=true` (`false`), `captureConfig=null` (`false`).
  - `PxcChannelBtTest`: valid MAC in `0x10010` (`btAddress`) and `0x10400` (`address`) invokes `onBluetoothAddress`; empty, `"00:00:00:00:00:00"`, `"not-a-mac"`, and malformed JSON are ignored safely.
- [ ] **Step 2: Run the new tests to verify failure.**
- [ ] **Step 3: Implement `CaptureConfig.alignEncodeDim`, `CarScreenInfo` BT MAC helpers, `PxcChannel` BT extraction, and `AaPassthroughPolicy`.**
- [ ] **Step 4: Re-run Task 2 tests (`AaPassthroughPolicyTest`, `PxcChannelBtTest`, `MirrorChannelsTest`, `MirrorControlChannelTest`) -> PASS.**

---

### Task 3: Android Auto Service Discovery & Framing Extensions

**Files:**
- Modify: `app/src/main/kotlin/dev/caraalink/aa/AaFraming.kt`
- Modify: `app/src/main/kotlin/dev/caraalink/aa/AaServiceDiscovery.kt`
- Test: `app/src/test/kotlin/dev/caraalink/aa/AaServiceDiscoveryTest.kt`

**Interfaces:**
- Consumes: `CarScreenInfo.bluetoothAddress` (Task 2), `AppSettings.frameRate` default `60` (Task 1)
- Produces:
  - `AaFraming`: `CHANNEL_MEDIA_SINK_GUIDANCE_AUDIO = 5`, `CHANNEL_MEDIA_SINK_SYSTEM_AUDIO = 6`, `CHANNEL_BLUETOOTH = 7`, `MSG_BLUETOOTH_PAIRING_REQUEST = 32769`, `MSG_BLUETOOTH_PAIRING_RESPONSE = 32770`
  - `AaServiceDiscovery`: `AUDIO_STREAM_GUIDANCE = 1`, `CHANNEL_MEDIA_SINK_GUIDANCE_AUDIO = 5`, `CHANNEL_MEDIA_SINK_SYSTEM_AUDIO = 6`, `CHANNEL_BLUETOOTH = 7`, `PAIRING_METHOD_PIN = 4`, `SUPPORTED_KEYCODES: List<Int>`, `Config.carBluetoothAddress: String? = null`
  - Exact-match panel resolution in `AaServiceDiscovery.configFromSettings()` Auto mode (`1280×720` panel -> `R1280X720`, `1920×1080` panel -> `R1920X1080`).

- [ ] **Step 1: Add failing assertions in `AaServiceDiscoveryTest.kt`**
  - Default `phoneMediaAudio = false` build advertises Channel 4 (`AUDIO_STREAM_MEDIA=3`, `CODEC_AUDIO_AAC_LC=2`, `48000/16/2`), Channel 5 (`AUDIO_STREAM_GUIDANCE=1`, `CODEC_AUDIO_PCM=1`, `16000/16/1`), and Channel 6 (`AUDIO_STREAM_SYSTEM=2`, `CODEC_AUDIO_PCM=1`, `16000/16/1`).
  - `phoneMediaAudio = true` still advertises ONLY Channel 4 `AUDIO_STREAM_SYSTEM` `16000/16/1` (no ch 5/6).
  - `InputSourceService` (channel 8, field 4) includes `keycodes_supported` (field 1) containing `3, 4, 85, 87, 88, 231`.
  - `carBluetoothAddress = "AA:BB:CC:DD:EE:FF"` includes channel 7 (`bluetooth_service = field 6`, `car_address = field 1`, `supported_pairing_methods = field 2 = 4`); `carBluetoothAddress = null` omits channel 7.
  - `configFromSettings` in Auto mode on `CarScreenInfo(1280, 720)` picks `R1280X720` with `0, 0` margins; on `(1920, 1080)` picks `R1920X1080` with `0, 0` margins; on `(1920, 720)` keeps `R1280X720` + `heightMargin = 240`.
- [ ] **Step 2: Run `AaServiceDiscoveryTest` -> FAIL.**
- [ ] **Step 3: Implement `AaFraming.kt` and `AaServiceDiscovery.kt` changes.**
- [ ] **Step 4: Run `AaServiceDiscoveryTest` and `AaFramingTest` -> PASS.**

---

### Task 4: 3-Stream PCM Audio Player, Local Ducking & Loopback-Safe AudioFocus

**Files:**
- Create: `app/src/main/kotlin/dev/caraalink/aa/AaPcmAudioPlayer.kt`
- Create: `app/src/main/kotlin/dev/caraalink/aa/AaAudioFocusController.kt`
- Modify: `app/src/main/kotlin/dev/caraalink/aa/AaAudioPlayer.kt` (`setDucked(ducked: Boolean)`)
- Test: `app/src/test/kotlin/dev/caraalink/aa/AaAudioFocusControllerTest.kt`
- Test: `app/src/test/kotlin/dev/caraalink/aa/AaPcmAudioPlayerTest.kt`

**Interfaces:**
- Produces:
  - `AaAudioPlayer.setDucked(ducked: Boolean)` (sets `AudioTrack.setVolume(0.25f)` when ducked, `1.0f` otherwise, and reapplies on track rebuild)
  - `AaPcmAudioPlayer(context: Context, sampleRate: Int = 16_000, channelCount: Int = 1, usage: Int, contentType: Int, preview: Boolean = false, onPlaybackActiveChanged: (Boolean) -> Unit = {})` with `onStreamStart()`, `feed(pcm: ByteArray)`, `pauseAndReset()`, `stop()`
  - `AaAudioFocusController(context: Context, onUnsolicitedFocusState: (Int) -> Unit)` with `handleRequest(requestType: Int): Int`, `startMonitoring()`, `stop()`, and `aasdk` constants `STATE_GAIN = 1`, `STATE_GAIN_TRANSIENT = 2`, `STATE_LOSS = 3`, `STATE_LOSS_TRANSIENT_CAN_DUCK = 4`, `STATE_LOSS_TRANSIENT = 5`, `STATE_GAIN_MEDIA_ONLY = 6`, `STATE_GAIN_TRANSIENT_GUIDANCE_ONLY = 7`.

- [ ] **Step 1: Write failing unit tests (`AaAudioFocusControllerTest.kt`, `AaPcmAudioPlayerTest.kt`)**
  - `AaAudioFocusControllerTest`:
    - Verify `REQ_GAIN (1) -> STATE_GAIN (1)`, `REQ_GAIN_TRANSIENT (2) -> STATE_GAIN_TRANSIENT (2)`, `REQ_GAIN_TRANSIENT_MAY_DUCK (3) -> STATE_GAIN_TRANSIENT_GUIDANCE_ONLY (7)`, `REQ_RELEASE (4) -> STATE_LOSS (3)`.
    - Verify zero calls to `AudioManager.requestAudioFocus(...)` (loopback anti-self-preemption guarantee).
    - Verify entering `MODE_IN_CALL` or `MODE_RINGTONE` while AA holds focus fires `onUnsolicitedFocusState(STATE_LOSS_TRANSIENT = 5)`, and returning to `MODE_NORMAL` fires `onUnsolicitedFocusState(STATE_GAIN = 1)`.
    - Verify `REQ_GAIN (1)` during active call returns `STATE_LOSS_TRANSIENT (5)`, while `REQ_GAIN_TRANSIENT_MAY_DUCK (3)` returns `STATE_GAIN_TRANSIENT_GUIDANCE_ONLY (7)`.
  - `AaPcmAudioPlayerTest`:
    - Verify `onStreamStart()` invokes `onPlaybackActiveChanged(true)`, `pauseAndReset()` and `stop()` invoke `onPlaybackActiveChanged(false)` idempotently (no duplicate callbacks), and `AaAudioPlayer.gainForDucked(true) == 0.25f` / `gainForDucked(false) == 1.0f`.
- [ ] **Step 2: Run Task 4 tests -> FAIL.**
- [ ] **Step 3: Implement `AaAudioPlayer.setDucked`, `AaPcmAudioPlayer`, and `AaAudioFocusController`.**
- [ ] **Step 4: Run Task 4 tests -> PASS.**

---

### Task 5: `AaSessionProbe` Wiring (Raw Passthrough Sink, 3-Stream Audio, Key Events, BT Pairing)

**Files:**
- Modify: `app/src/main/kotlin/dev/caraalink/aa/AaSessionProbe.kt`
- Test: `app/src/test/kotlin/dev/caraalink/aa/AaSessionProbeEnhancementsTest.kt`

**Interfaces:**
- Consumes: Task 3 (`AaFraming` & `AaServiceDiscovery` channels 5/6/7), Task 4 (`AaAudioPlayer.setDucked`, `AaPcmAudioPlayer`, `AaAudioFocusController`)
- Produces:
  - `AaSessionProbe.rawVideoSink: ((isConfig: Boolean, nal: ByteArray, isKey: Boolean) -> Unit)?`
  - `AaSessionProbe.attachRawVideoSink(sink: (isConfig: Boolean, nal: ByteArray, isKey: Boolean) -> Unit)`
  - `AaSessionProbe.detachVideoSinks()`
  - `AaSessionProbe.sendKeyEvent(keyCode: Int)`
  - `AaSessionProbe.buildKeyEventReport(keyCode: Int, down: Boolean, timestampUs: Long): ByteArray` (internal, tested)
  - `AaSessionProbe.buildBluetoothPairingResponse(): ByteArray` (internal, tested)

- [ ] **Step 1: Write failing tests in `AaSessionProbeEnhancementsTest.kt`**
  - Verify `buildKeyEventReport(KeyEvent.KEYCODE_BACK, down = true, 12345L)` encodes `InputReport` (`field 1 = 12345`, `field 4 = KeyEvent { field 1 = Key { field 1 = 4, field 2 = 1, field 3 = 0, field 4 = 0 } }`).
  - Verify `buildBluetoothPairingResponse()` encodes `field 1 = 0 (STATUS_SUCCESS)` and `field 2 = 1 (already_paired = true)`.
  - Verify `attachRawVideoSink` replays cached SPS/PPS (`isConfig = true, isKey = false`) followed by cached IDR (`isConfig = false, isKey = true`) on `mediaExecutor`, and clears `videoSink` so decoder isn't fed concurrently.
- [ ] **Step 2: Run `AaSessionProbeEnhancementsTest` -> FAIL.**
- [ ] **Step 3: Implement `AaSessionProbe.kt` updates**
  - Add `rawVideoSink`, `attachRawVideoSink`, `detachVideoSinks`, route `MSG_MEDIA_CODEC_CONFIG` & `MSG_MEDIA_DATA` on `CHANNEL_MEDIA_SINK_VIDEO` to `rawVideoSink` when attached (else `videoSink`).
  - Wire `guidanceExecutor`, `guidancePlayer` (ch 5, `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE`, `onPlaybackActiveChanged = { active -> executeSafe(audioExecutor) { audioPlayer?.setDucked(active) } }`), `systemPlayer` (ch 6, `USAGE_ASSISTANCE_SONIFICATION`), and `AaAudioFocusController` (with `startMonitoring()` after auth and `stop()` + player cleanup in `attemptOnce` `finally`, `guidanceExecutor.shutdownNow()` in `run()` `finally`).
  - Handle `MSG_MEDIA_START`/`MSG_MEDIA_STOP`/`MSG_MEDIA_DATA`/`MSG_MEDIA_CODEC_CONFIG` on ch 5 & 6 (sending `sendAvAck`).
  - Add `sendKeyEvent(keyCode)` and handle `CHANNEL_BLUETOOTH (7)` `MSG_BLUETOOTH_PAIRING_REQUEST`.
- [ ] **Step 4: Run `AaSessionProbeEnhancementsTest` and `AaSessionProbeTransportConfigTest` -> PASS.**

---

### Task 6: Direct Low-Latency Touch Pipeline & Transparent/Cached Presentation UI

**Files:**
- Create: `app/src/main/kotlin/dev/caraalink/video/AaDirectTouchRouter.kt`
- Modify: `app/src/main/kotlin/dev/caraalink/link/MirrorChannels.kt` (`MirrorHost.onTouch` slot overload + `REQ_SCREEN_EVENT` slot pass-through)
- Modify: `app/src/main/kotlin/dev/caraalink/video/AaCarPresentation.kt` (`transparentMode` parameter + 12 ms move throttle + resolution-scaled slop)
- Modify: `app/src/main/kotlin/dev/caraalink/video/CarDisplay.kt` (`detach()`, `setAaPassthroughMode()`, `transparentMode` pass-through)
- Modify: `app/src/main/kotlin/dev/caraalink/video/CarHomePresentation.kt` (async cached background `Bitmap`)
- Test: `app/src/test/kotlin/dev/caraalink/video/AaDirectTouchRouterTest.kt`
- Modify: `app/src/test/kotlin/dev/caraalink/link/MirrorControlChannelTest.kt`
- Modify: `app/src/test/kotlin/dev/caraalink/link/FakeMirrorHost.kt`

**Interfaces:**
- Produces:
  - `MirrorHost.onTouch(action: Int, x: Int, y: Int, slot: Int) = onTouch(action, x, y)`
  - `AaDirectTouchRouter(onSendTouch: (pointers: List<Triple<Int, Int, Int>>, actionIndex: Int, action: Int) -> Unit, onEscapeToHome: () -> Unit, clockMs: () -> Long, scheduleDelayed: (Long, Runnable) -> Unit, cancelScheduled: (Runnable) -> Unit)`
  - `AaDirectTouchRouter.configure(carWidth: Int, carHeight: Int, videoWidth: Int, videoHeight: Int, widthMargin: Int, heightMargin: Int, fillMode: AppSettings.AaFillMode, transparentMode: Boolean, homeButtonPx: Int = 72)`
  - `AaDirectTouchRouter.onTouch(action: Int, carX: Int, carY: Int, slot: Int = 0)`
  - `AaDirectTouchRouter.reset()`
  - `CarDisplay.detach()` & `CarDisplay.setAaPassthroughMode()`

- [ ] **Step 1: Write failing tests (`AaDirectTouchRouterTest.kt` + slot test in `MirrorControlChannelTest.kt`)**
  - `MirrorControlChannelTest`: send `REQ_SCREEN_EVENT` with `slot = 2` -> verify `FakeMirrorHost` receives `slot == 2`.
  - `AaDirectTouchRouterTest`:
    - 1:1 passthrough mapping (`1920×1080` -> `1920×1080`, `margins = 0,0`): exact coordinates clamped to `0..1919 × 0..1079`.
    - FIT with margins (`1920×720` car, `1280×720` video, `heightMargin = 240`): center `(960, 360)` maps to `(640, 240)`.
    - Multi-slot pinch: slot 0 DOWN -> `action = 0`; slot 1 DOWN -> `action = 5, actionIndex = 1, pointers.size = 2`; slot 0 UP while slot 1 stays down -> `action = 6, actionIndex = 0, pointers.size = 2`; slot 1 UP -> `action = 1, actionIndex = 0, pointers.size = 1`.
    - 12 ms move throttle: move at `+5 ms` dropped, move at `+13 ms` delivered.
    - Transparent mode escape: single-finger DOWN at `(20, 20)` held `2000 ms` triggers `onEscapeToHome()` once; moving to `(60, 60)` (`> 24 px`) or lifting at `1500 ms` or adding a 2nd finger cancels escape.
    - Non-transparent mode (`transparentMode = false`): DOWN+UP inside `⌂` button bounds triggers `onEscapeToHome()` without forwarding click to AA.
- [ ] **Step 2: Run Task 6 tests -> FAIL.**
- [ ] **Step 3: Implement `AaDirectTouchRouter`, `MirrorChannels` slot pass-through, `AaCarPresentation` `transparentMode`, `CarDisplay.detach()`/`setAaPassthroughMode()`, and `CarHomePresentation` background cache.**
- [ ] **Step 4: Run Task 6 tests + `CarDisplayTest` + `AaTouchSlopTest` -> PASS.**

---

### Task 7: `CarSession` Hybrid Passthrough Orchestration, Fast Startup & Full Verification

**Files:**
- Modify: `app/src/main/kotlin/dev/caraalink/link/CarSession.kt`
- Test: `app/src/test/kotlin/dev/caraalink/link/CarSessionPassthroughTest.kt`
- Modify: `PROJECT_STATUS_RU.md`

**Interfaces:**
- Consumes: Tasks 1–6 (`AppSettings`, `AaPassthroughPolicy`, `CarScreenInfo.updateBluetoothAddress`, `PxcChannel` BT callback, `AaSessionProbe.attachRawVideoSink`/`sendKeyEvent`, `AaDirectTouchRouter`, `CarDisplay.detach`/`setAaPassthroughMode`).
- Preserves: `CarSessionReleaseTest` reflection contract (`release`, `openAndroidAuto`, `showAaSurface`, `aaWatchdog`, `aaWatchdogTick`, `"AA-server-check"`).

- [ ] **Step 1: Write failing tests in `CarSessionPassthroughTest.kt`**
  - Cold `onCaptureConfig(1920×1080)` with `aa_auto_launch=true, aa_direct_h264=true, aa_transparent_mode=true` (when server listening or auto-start enabled): enters `AA_PASSTHROUGH` without starting `CarVideoEncoder`, and `onStartVideo()` returns `true`.
  - Cold-start fallback timer (`6000 ms`): if no AA video arrives within `6 s`, switches to `ENCODER` mode.
  - Mid-session `onCaptureConfig(1920×960)` while in `AA_PASSTHROUGH`: switches to `ENCODER` mode **without stopping the active `AaSessionProbe`**.
  - Rule A (static-screen silence): `onFrameRequested()` in `AA_PASSTHROUGH` does NOT schedule `starvationRunnable` IDR injection.
  - Rule B (dropped P-frame / `onDataStreamOpen` reopen): if no IDR arrives for `> 2500 ms` after entering discard/reopen state in `AA_PASSTHROUGH`, sets `passthroughBlacklistedForSession = true` and downgrades to `ENCODER` mode keeping the live probe.
  - `onKey(KEY_BACK)` / `onKey(KEY_HOME)` forwards to `AaSessionProbe.sendKeyEvent` in AA mode and calls `display.showHome()` in Home/Mirror mode.
- [ ] **Step 2: Run `CarSessionPassthroughTest` -> FAIL.**
- [ ] **Step 3: Implement `CarSession.kt` updates**
  - Add `VideoSourceMode { ENCODER, AA_PASSTHROUGH }`, `videoSourceMode`, `passthroughBlacklistedForSession`, `passthroughDiscardStartedAtMs`, `lastAaProbeStoppedAtMs`, `coldStartFallbackRunnable`, and `aaTouchRouter: AaDirectTouchRouter`.
  - Fast startup polling in `openAndroidAuto()` (`150 ms` interval up to `3000 ms`; conditional teardown grace `(1500L - elapsed).coerceAtLeast(0L)` when stopped within `2500 ms`, else `0 ms`).
  - Wire cold-start passthrough + manual-start immediate fallback + `6000 ms` fallback timer, `switchToEncoderMode(keepProbe: Boolean)`, `onAaPassthroughFrame(isConfig, nal, isKey)` (Rule A + Rule B), `bitrateAdaptTick` guard, `onTouch(action, x, y, slot)` routing to `aaTouchRouter` in AA mode, `onKey(key)` forwarding in AA mode + unknown-key logging, and `PxcChannel` BT MAC callback -> `CarScreenInfo.updateBluetoothAddress(mac)` (cleared in `release()`).
  - Update `AaReconnectBus.onVideoSettingsChanged` to re-evaluate `AaPassthroughPolicy` cleanly on live setting toggles.
- [ ] **Step 4: Run full verification suite**
  - Run: `.\gradlew.bat clean testDebugUnitTest lintDebug assembleDebug --console=plain`
  - Expected: `BUILD SUCCESSFUL`, 0 Kotlin compiler warnings, 0 Lint errors, 0 failed/skipped tests.
  - Copy `app/build/outputs/apk/debug/app-debug.apk` to `D:\CarAALink\CarAALink-1.1.0-debug.apk`, compute SHA-256, verify signature with `apksigner verify --verbose --print-certs`.
  - Update `D:\CarAALink\PROJECT_STATUS_RU.md` with the new implementation status and verification results.
