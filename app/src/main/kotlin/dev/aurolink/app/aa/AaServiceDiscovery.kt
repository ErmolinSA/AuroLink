package dev.aurolink.app.aa

import android.content.Context
import dev.aurolink.app.settings.AppSettings

/**
 * Builds the head unit's `SERVICE_DISCOVERY_RESPONSE` — the message that tells
 * the phone what this head unit can do. This is where the video resolution is
 * actually chosen.
 *
 * Field numbers are from aasdk's `aap_protobuf` protos (all `proto2`, so
 * optional/required semantics matter):
 *
 * - `service/control/message/ServiceDiscoveryResponse.proto`
 *     channels = 1 (repeated), driver_position = 6, display_name = 14
 * - `service/Service.proto`
 *     id = 1 (required), media_sink_service = 3, input_source_service = 4
 * - `service/media/sink/MediaSinkService.proto`
 *     available_type = 1, video_configs = 4
 * - `service/media/sink/message/VideoConfiguration.proto`
 *     codec_resolution = 1, frame_rate = 2, density = 5, video_codec_type = 10
 * - `service/inputsource/InputSourceService.proto`
 *     touchscreen = 2 { width = 1, height = 2, type = 3 }
 * - enums: `VideoCodecResolutionType`, `VideoFrameRateType`,
 *   `MediaCodecType`, `DriverPosition`
 *
 * ## The resolution problem (important)
 *
 * Android Auto only offers these `VideoCodecResolutionType` values:
 *
 * ```
 * 800x480  1280x720  1920x1080  2560x1440  3840x2160
 * 720x1280 1080x1920 1440x2560 2160x3840        (portrait)
 * ```
 *
 * There is **no 1920x720** — the CarbitLink head unit's 2.67:1 aspect ratio is
 * not something AA will ever render. "Native res" therefore has to mean one of:
 *
 * - [AaResolution.R1280X720]  — exact height match, pillarboxed by the car
 * - [AaResolution.R1920X1080] — exact width match, letterboxed; more pixels
 *
 * Auto mode uses a panel-fit tier. On CarbitLink's 1920x720 ultrawide
 * panel that is 1280x720 with a 240px height margin (the same largest
 * mode PhoneAuto offers), rather than spending 2.25x as many active
 * pixels on a 1920x1080 frame. Custom remains an explicit override.
 */
object AaServiceDiscovery {

    /**
     * `VideoCodecResolutionType` — only the values AA actually defines
     * (`VideoCodecResolutionType.proto`, confirmed in aasdk). The portrait
     * variants (6-9) exist for head units whose panel is taller than it is
     * wide (e.g. a Tesla-style portrait screen) -- these were previously
     * documented above but never actually implemented, so `configFromSettings`
     * could only ever pick a landscape resolution even for a portrait car.
     */
    enum class AaResolution(val protocolValue: Int, val width: Int, val height: Int) {
        R800X480(1, 800, 480),
        R1280X720(2, 1280, 720),
        R1920X1080(3, 1920, 1080),
        R2560X1440(4, 2560, 1440),
        R3840X2160(5, 3840, 2160),
        R720X1280(6, 720, 1280),
        R1080X1920(7, 1080, 1920),
        R1440X2560(8, 1440, 2560),
        R2160X3840(9, 2160, 3840),
    }

    /** `VideoFrameRateType` */
    const val FPS_60 = 1
    const val FPS_30 = 2

    /** `MediaCodecType` */
    const val CODEC_AUDIO_PCM = 1
    const val CODEC_AUDIO_AAC_LC = 2
    const val CODEC_VIDEO_H264_BP = 3

    /** `AudioStreamType` (AudioStreamType.proto) */
    const val AUDIO_STREAM_GUIDANCE = 1
    const val AUDIO_STREAM_SYSTEM = 2
    const val AUDIO_STREAM_MEDIA = 3

    /** `BluetoothPairingMethod` (BluetoothPairingMethod.proto) */
    const val PAIRING_METHOD_PIN = 4

    /** Android KeyEvent keycodes advertised via `InputSourceService.keycodes_supported`. */
    val SUPPORTED_KEYCODES: List<Int> = listOf(
        3,   // KEYCODE_HOME
        4,   // KEYCODE_BACK
        5,   // KEYCODE_CALL
        6,   // KEYCODE_ENDCALL
        84,  // KEYCODE_SEARCH
        85,  // KEYCODE_MEDIA_PLAY_PAUSE
        87,  // KEYCODE_MEDIA_NEXT
        88,  // KEYCODE_MEDIA_PREVIOUS
        126, // KEYCODE_MEDIA_PLAY
        127, // KEYCODE_MEDIA_PAUSE
        231, // KEYCODE_VOICE_ASSIST
    )

    /** `DriverPosition` */
    const val DRIVER_POSITION_LEFT = 0

    /** `SensorType` (sensorsource/message/SensorType.proto) */
    const val SENSOR_LOCATION = 1
    const val SENSOR_NIGHT_MODE = 10
    const val SENSOR_DRIVING_STATUS_DATA = 13

    /** Control-channel channel ids (`ChannelId.hpp`). */
    const val CHANNEL_MEDIA_SINK_VIDEO = 3
    const val CHANNEL_MEDIA_SINK_MEDIA_AUDIO = 4
    const val CHANNEL_MEDIA_SINK_GUIDANCE_AUDIO = 5
    const val CHANNEL_MEDIA_SINK_SYSTEM_AUDIO = 6
    const val CHANNEL_BLUETOOTH = 7
    const val CHANNEL_SENSOR = 1
    const val CHANNEL_MEDIA_SOURCE_MICROPHONE = 9
    const val CHANNEL_MEDIA_PLAYBACK_STATUS = 13
    const val CHANNEL_PHONE_STATUS = 14
    const val CHANNEL_MEDIA_BROWSER = 15
    const val CHANNEL_VENDOR_EXTENSION = 16
    const val CHANNEL_GENERIC_NOTIFICATION = 17
    const val CHANNEL_WIFI_PROJECTION = 18
    const val CHANNEL_INPUT_SOURCE = 8

    data class Config(
        val resolution: AaResolution = AaResolution.R1920X1080,
        val frameRate: Int = FPS_60,
        /** Physical density; 160 is the AA convention for 1x layouts. */
        val density: Int = 160,
        /** Touch area reported to the phone, in the head unit's own pixels. */
        val touchWidth: Int = 1920,
        val touchHeight: Int = 720,
        /**
         * Total pixels of the rendered video cropped/masked per axis, split
         * evenly on the two sides. AA uses these to fit its fixed render
         * resolutions onto a differently-shaped panel.
         */
        val widthMargin: Int = 0,
        val heightMargin: Int = 0,
        val displayName: String = "AuroLink",
        val driverPosition: Int = DRIVER_POSITION_LEFT,
        /** Declare only the required system sink, so AA plays media and guidance on the phone itself. */
        val phoneMediaAudio: Boolean = false,
        /** Optional car Bluetooth MAC from PXC; when non-null, BluetoothService (ch 7) is advertised. */
        val carBluetoothAddress: String? = null,
    )

    /**
     * Builds [Config] from Settings > Video. AA only ever offers the 9 fixed
     * [AaResolution] values (see the class doc) -- there is no way to
     * request an arbitrary custom size from the phone, so "Custom
     * width/height" picks whichever is closest by pixel count *among
     * resolutions matching the car's orientation setting*, rather than being
     * sent verbatim. A portrait car asking for a landscape resolution (or
     * vice versa) is what made the old "native res" option look wrong/huge
     * on a portrait head unit -- AA has separate portrait codec-resolution
     * values (6-9) and picking from the landscape set regardless of the
     * car's actual shape sent the phone a sideways frame every time.
     * Frame rate only has two real values (30/60); anything else in the
     * setting falls back to 30.
     */
    /**
     * [preview] is true only for the on-phone Car Preview test screen, never
     * for a real car. The auto-DPI formula below keeps AA's logical UI width
     * constant (~541dp) regardless of which resolution is picked, which is
     * the right calibration for a real car panel -- but Car Preview then
     * scales that same buffer up to fill the *phone's* much bigger screen,
     * so UI drawn for a small car panel's dp-width ends up looking tiny
     * relative to the phone. Declaring the phone's own real density instead
     * makes the preview look like a normal-sized app on it.
     */
    fun configFromSettings(context: Context, preview: Boolean = false): Config {
        // Car orientation/resolution settings (and CarScreenInfo, which only
        // ever reflects the last REAL car connected) describe the car's own
        // panel, not whatever phone happens to be running the preview --
        // using them here produced a landscape 1920x1080 feed on a portrait
        // phone screen, confirmed from a real log. Preview always matches
        // the phone's own current screen shape and size instead.
        // A Custom resolution is still the owner's explicit choice -- preview
        // should honour it like the real car does, not silently override it
        // with phone-matched auto-sizing. Preview only takes over orientation
        // and sizing when the owner hasn't set a specific custom target.
        val isCustom = AppSettings.resolutionMode(context) == AppSettings.ResolutionMode.CUSTOM
        val customWh = if (isCustom) AppSettings.customResolution(context) else null
        val metrics = context.resources.displayMetrics
        val portrait = if (preview && customWh == null) {
            metrics.heightPixels >= metrics.widthPixels
        } else if (customWh != null) {
            customWh.second > customWh.first
        } else {
            when (AppSettings.carOrientation(context)) {
                AppSettings.CarOrientation.PORTRAIT -> true
                AppSettings.CarOrientation.LANDSCAPE -> false
                // AUTO: go by what the car itself reported; unknown (no car
                // connected yet) falls back to landscape, the overwhelmingly
                // common case.
                AppSettings.CarOrientation.AUTO -> dev.aurolink.app.link.CarScreenInfo.isPortrait ?: false
            }
        }
        val candidates = AaResolution.values().filter { (it.height > it.width) == portrait }
        // The explicit 720p switch remains a force-downscale override. In
        // Auto mode, also choose a 720p tier for a known ultrawide panel:
        // the 1920x720 CarbitLink panel can use 1280x720 plus a 240px height
        // margin to produce a 1280x480 content region at the panel's 2.67:1
        // aspect ratio. This is the largest option PhoneAuto advertises for
        // that panel. Custom resolution still takes precedence below.
        val carWidth = if (preview) 0 else dev.aurolink.app.link.CarScreenInfo.width
        val carHeight = if (preview) 0 else dev.aurolink.app.link.CarScreenInfo.height
        val carAspect = if (carWidth > 0 && carHeight > 0) carWidth.toFloat() / carHeight else 0f
        val ultrawidePanel = !portrait && carAspect >= ULTRAWIDE_PANEL_ASPECT
        val exactPanelMatch = if (!preview && !AppSettings.videoDownscale720p(context) && carWidth > 0 && carHeight > 0) {
            candidates.firstOrNull { it.width == carWidth && it.height == carHeight }
        } else null
        val defaultRes = when {
            AppSettings.videoDownscale720p(context) || ultrawidePanel ->
                if (portrait) AaResolution.R720X1280 else AaResolution.R1280X720
            exactPanelMatch != null -> exactPanelMatch
            portrait -> AaResolution.R1080X1920
            else -> AaResolution.R1920X1080
        }
        val resolution = if (customWh != null) {
            val (w, h) = customWh
            candidates.minByOrNull { kotlin.math.abs(it.width * it.height - w * h) } ?: defaultRes
        } else if (preview) {
            candidates.minByOrNull {
                kotlin.math.abs(it.width * it.height - metrics.widthPixels * metrics.heightPixels)
            } ?: defaultRes
        } else {
            defaultRes
        }
        val frameRate = if (AppSettings.frameRate(context) >= 60) FPS_60 else FPS_30
        // Advertise the touchscreen at the CONTENT size, not the full video
        // frame -- confirmed from mrmees/open-android-auto's own docs
        // (docs/video-resolution.md, GPL-3.0, facts only): "Touches in the
        // content region map to full AA coordinate space (0-remoteWidth x
        // 0-remoteHeight)", where remoteWidth/Height are the content
        // dimensions, not the margin-padded frame. AaCarPresentation/
        // AaPreviewActivity now map touch events into that same content
        // space (see their own comment), so this has to match or AA
        // misinterprets the range -- this was advertising the full frame
        // size while touch was sent in full-frame coords too, which is
        // internally consistent but wrong per the protocol: AA was always
        // expecting content-space coordinates on the wire.
        // Auto-crop margin and FILL mode both solve the same 16:9-vs-car-panel
        // aspect mismatch, in conflicting ways: the margin asks AA to
        // pre-crop its own video, while FILL then crops our already-cropped
        // render to fill the screen on top of that -- confirmed live, this
        // combination double-crops ("fill made it worse"). They're mutually
        // exclusive: FIT relies on the margin for a clean no-letterbox fit;
        // FILL needs the full uncropped frame to crop from itself.
        // Margins are computed BEFORE density now (used to be after) so the
        // auto-DPI formula below can see the actual visible content region
        // instead of the full pre-crop buffer -- see next comment.
        val (widthMargin, heightMargin) = if (AppSettings.aaAutoCrop(context) && AppSettings.aaFillMode(context) == AppSettings.AaFillMode.FIT) {
            autoMargin(resolution, carWidth, carHeight)
        } else 0 to 0
        // Same principle as Custom resolution above: a manually-set DPI is
        // still the owner's explicit choice, honoured in preview too --
        // only the *auto* case gets overridden with the phone's own density.
        //
        // One reversible change, not yet visually confirmed (see
        // chatgpt-status.md's "OHA geometry vs. CarAALink's actual
        // 1920x720 canvas" analysis): videoDpi() used to be called with the
        // full negotiated resolution.width/height, completely blind to
        // widthMargin/heightMargin -- it would compute the exact same
        // density whether the margin was 0 or 240, because the margin
        // never entered the formula. OHA's own sizing derives density from
        // the VISIBLE (post-margin) pixel dimensions, not the raw buffer;
        // this passes the content region (resolution minus margin) instead,
        // same formula/clamp, now margin-aware. Isolated to this one call's
        // inputs -- nothing else about the formula, the clamp, or the
        // manual-DPI override path changed. Given a previously confirmed
        // (twice, live) density-direction anomaly in this app's real AA
        // rendering (claude/roadmap.md), do NOT treat this as a confirmed
        // fix -- compare before/after on the real car screen before
        // keeping it.
        val contentWidth = (resolution.width - widthMargin).coerceAtLeast(1)
        val contentHeight = (resolution.height - heightMargin).coerceAtLeast(1)
        val density = if (preview && AppSettings.videoDpiAuto(context)) {
            context.resources.displayMetrics.densityDpi
        } else {
            AppSettings.videoDpi(context, contentWidth, contentHeight)
        }
        val btAddress = if (preview) null else dev.aurolink.app.link.CarScreenInfo.bluetoothAddress
        return Config(
            resolution = resolution, frameRate = frameRate, density = density,
            touchWidth = contentWidth, touchHeight = contentHeight,
            widthMargin = widthMargin, heightMargin = heightMargin,
            phoneMediaAudio = AppSettings.aaAudioRoute(context) == AppSettings.AaAudioRoute.PHONE_DIRECT,
            carBluetoothAddress = btAddress,
        )
    }

    /**
     * Crops [resolution]'s content area down to the car's real aspect ratio,
     * so AA letterboxes/pillarboxes to the *exact* shape the car wants
     * instead of a generic 16:9. Which axis gets cropped follows directly
     * from comparing aspect ratios -- that part is just geometry.
     *
     * The "total pixels to remove" vs "pixels to remove per side" question
     * that used to be open here is now CONFIRMED: andreknieriem/open-headunit
     * (GPL-3.0, real open-source AA head-unit implementation) computes its
     * own visible canvas as `uiWidth = videoW - marginW` / `uiHeight =
     * videoH - marginH` (`ProjectionGeometryPolicy.uiWidth/uiHeight`) --
     * a single total subtraction, not a per-side one. This function's
     * original assumption was right.
     */
    fun autoMargin(resolution: AaResolution, carWidth: Int, carHeight: Int): Pair<Int, Int> {
        if (carWidth <= 0 || carHeight <= 0) return 0 to 0
        val carAspect = carWidth.toFloat() / carHeight
        val resAspect = resolution.width.toFloat() / resolution.height
        val (rawWidthMargin, rawHeightMargin) = when {
            resAspect > carAspect + ASPECT_EPSILON -> {
                // Video is wider than the car's panel -- crop width.
                val desiredWidth = (resolution.height * carAspect).toInt()
                (resolution.width - desiredWidth).coerceAtLeast(0) to 0
            }
            resAspect < carAspect - ASPECT_EPSILON -> {
                // Video is taller/narrower than the car's panel -- crop height.
                val desiredHeight = (resolution.width / carAspect).toInt()
                0 to (resolution.height - desiredHeight).coerceAtLeast(0)
            }
            else -> 0 to 0 // already a near-exact aspect match, nothing to crop
        }
        // Confirmed real crash (claude/roadmap.md, 2026-11-02, caught by
        // logcatting gearhead directly): `IllegalArgumentException: Virtual
        // display width must be positive` in gearhead's own
        // VirtualDisplayConfig.Builder, built from the width_margin/
        // height_margin values *we* send. Now that open-headunit confirms
        // margin is a total (not per-side) subtraction, the only way this
        // function could still produce a non-positive canvas is a margin
        // that reaches the *full* dimension -- which only happens at or
        // past a degenerate panel aspect ratio this function never
        // actually hits (the car aspect would have to be 0 or infinite).
        // Kept as a floor anyway, just against MIN_AA_CONTENT_PX now
        // instead of half the dimension, since a crash here means AA gets
        // no video at all and the owner's phone can't be logcat'd to
        // re-diagnose it easily.
        val maxWidthMargin = (resolution.width - MIN_AA_CONTENT_PX).coerceAtLeast(0)
        val maxHeightMargin = (resolution.height - MIN_AA_CONTENT_PX).coerceAtLeast(0)
        return rawWidthMargin.coerceIn(0, maxWidthMargin) to rawHeightMargin.coerceIn(0, maxHeightMargin)
    }

    private const val ASPECT_EPSILON = 0.01f
    private const val ULTRAWIDE_PANEL_ASPECT = 2.5f
    private const val MIN_AA_CONTENT_PX = 32

    /**
     * Serialized `ServiceDiscoveryResponse` with the video/audio sinks,
     * microphone, input, sensors, and supporting services used by the session.
     */
    fun build(config: Config = Config()): ByteArray {
        val videoConfig = AaProtobuf.Writer()
            .int(1, config.resolution.protocolValue) // codec_resolution
            .int(2, config.frameRate)                // frame_rate
            .int(3, config.widthMargin)              // width_margin
            .int(4, config.heightMargin)             // height_margin
            .int(5, config.density)                  // density
            .int(10, CODEC_VIDEO_H264_BP)            // video_codec_type
            .build()

        // openauto's VideoMediaSinkService::fillFeatures() sets available_type
        // to MEDIA_CODEC_VIDEO_H264_BP and available_while_in_call=true on a
        // *video* sink. Our earlier MEDIA_CODEC_AUDIO_PCM there was wrong and
        // is the likely reason the phone dropped us right after discovery.
        val mediaSink = AaProtobuf.Writer()
            .int(1, CODEC_VIDEO_H264_BP)             // available_type
            .bool(5, true)                           // available_while_in_call
            .message(4, videoConfig)                 // video_configs (repeated)
            .build()

        val touchscreen = AaProtobuf.Writer()
            .int(1, config.touchWidth)
            .int(2, config.touchHeight)
            .build()

        val inputSourceWriter = AaProtobuf.Writer()
        SUPPORTED_KEYCODES.forEach { code -> inputSourceWriter.int(1, code) } // keycodes_supported
        val inputSource = inputSourceWriter
            .message(2, touchscreen)                 // touchscreen (repeated)
            .build()

        // AudioConfiguration: sampling_rate=1, number_of_bits=2,
        // number_of_channels=3 (all required). AudioStreamType: GUIDANCE=1, SYSTEM=2, MEDIA=3.
        fun buildAudioService(channelId: Int, codecType: Int, streamType: Int, sampleRate: Int, channels: Int): ByteArray {
            val cfg = AaProtobuf.Writer()
                .int(1, sampleRate)
                .int(2, 16)
                .int(3, channels)
                .build()
            val sink = AaProtobuf.Writer()
                .int(1, codecType)
                .int(2, streamType)
                .message(3, cfg)
                .build()
            return AaProtobuf.Writer()
                .int(1, channelId)
                .message(3, sink) // media_sink_service
                .build()
        }

        val audioServices = if (config.phoneMediaAudio) {
            // phoneMediaAudio: declare only SYSTEM (PCM 16 kHz mono), so AA plays media/guidance on phone.
            listOf(buildAudioService(CHANNEL_MEDIA_SINK_MEDIA_AUDIO, CODEC_AUDIO_PCM, AUDIO_STREAM_SYSTEM, 16_000, 1))
        } else {
            listOf(
                buildAudioService(CHANNEL_MEDIA_SINK_MEDIA_AUDIO, CODEC_AUDIO_AAC_LC, AUDIO_STREAM_MEDIA, 48_000, 2),
                buildAudioService(CHANNEL_MEDIA_SINK_GUIDANCE_AUDIO, CODEC_AUDIO_PCM, AUDIO_STREAM_GUIDANCE, 16_000, 1),
                buildAudioService(CHANNEL_MEDIA_SINK_SYSTEM_AUDIO, CODEC_AUDIO_PCM, AUDIO_STREAM_SYSTEM, 16_000, 1),
            )
        }

        val videoService = AaProtobuf.Writer()
            .int(1, CHANNEL_MEDIA_SINK_VIDEO)        // id (required)
            .message(3, mediaSink)                   // media_sink_service
            .build()

        val inputService = AaProtobuf.Writer()
            .int(1, CHANNEL_INPUT_SOURCE)            // id (required)
            .message(4, inputSource)                 // input_source_service
            .build()

        // ConnectionConfiguration.ping_configuration -- values copied from
        // openauto's AndroidAutoEntity::onServiceDiscoveryRequest(), which is a
        // known-good head unit: tracked=5, timeout=3000ms, interval=1000ms,
        // high-latency threshold=200ms. The phone appears to need this block;
        // without it our earlier 46-byte response was rejected with an EOF.
        val ping = AaProtobuf.Writer()
            .int(1, 3000)   // timeout_ms
            .int(2, 1000)   // interval_ms
            .int(3, 200)    // high_latency_threshold_ms
            .int(4, 5)      // tracked_ping_count
            .build()
        val connectionConfig = AaProtobuf.Writer()
            .message(1, ping) // ping_configuration
            .build()

        val headUnitInfo = AaProtobuf.Writer()
            .string(1, "AuroLink")   // make
            .string(2, "Universal")   // model
            .string(3, "2026")        // year
            .string(4, "aurolink")   // vehicle_id
            .string(5, "AuroLink")   // head_unit_make
            .string(6, "AuroLink")   // head_unit_model
            .string(7, "1")           // head_unit_software_build
            .string(8, "0.1.0")       // head_unit_software_version
            .build()

        // SensorSourceService.sensors (field 1, repeated Sensor{sensor_type=1
        // required}). openauto's SensorService::fillFeatures() advertises
        // exactly these three (driving status, location, night mode); matched
        // byte-for-byte rather than left empty, since it's cheap and this is a
        // known-good reference.
        val sensorService = AaProtobuf.Writer()
            .int(1, CHANNEL_SENSOR)
            .message(
                2,
                AaProtobuf.Writer()
                    .message(1, AaProtobuf.Writer().int(1, SENSOR_DRIVING_STATUS_DATA).build())
                    .message(1, AaProtobuf.Writer().int(1, SENSOR_LOCATION).build())
                    .message(1, AaProtobuf.Writer().int(1, SENSOR_NIGHT_MODE).build())
                    .build(),
            )
            .build()

        // MediaSourceService (microphone, channel 9): available_type=1,
        // audio_config=2 {sampling_rate, number_of_bits, number_of_channels},
        // available_while_in_call=3. openauto's MediaSourceService::
        // fillFeatures() always fills audio_config from its real input device
        // -- an EMPTY body here (no codec, no config) is almost certainly why
        // CAR.SERVICE logged "Critical error 2 detail: 24 msg: No audio/mic"
        // immediately before the phone disconnected. 16 kHz/16-bit/mono is the
        // standard AA mic format (aasdk/openauto default input config).
        val micAudioConfig = AaProtobuf.Writer()
            .int(1, 16_000)   // sampling_rate
            .int(2, 16)       // number_of_bits
            .int(3, 1)        // number_of_channels
            .build()
        val micService = AaProtobuf.Writer()
            .int(1, CODEC_AUDIO_PCM)      // available_type
            .message(2, micAudioConfig)   // audio_config
            .build()
        val microphoneService = AaProtobuf.Writer()
            .int(1, CHANNEL_MEDIA_SOURCE_MICROPHONE)
            .message(5, micService)       // media_source_service
            .build()

        // Remaining services openauto registers. These have no required fields
        // (checked against their .proto), so an empty body is valid. Skipped on
        // purpose: bluetooth (required car_address), navigation_status (required
        // interval + cluster type) -- nothing to guess about those yet.
        val emptyServiceExtra = listOf(
            CHANNEL_MEDIA_PLAYBACK_STATUS to 9,   // media_playback_service
            CHANNEL_PHONE_STATUS to 10,           // phone_status_service
            CHANNEL_MEDIA_BROWSER to 11,          // media_browser_service
            CHANNEL_GENERIC_NOTIFICATION to 13,   // generic_notification_service
            CHANNEL_WIFI_PROJECTION to 14,        // wifi_projection_service
        ).map { (channel, field) ->
            AaProtobuf.Writer()
                .int(1, channel)
                .message(field, ByteArray(0))
                .build()
        }

        val vendorExtension = AaProtobuf.Writer()
            .string(1, config.displayName)   // VendorExtensionService.name (required)
            .build()

        val vendorService = AaProtobuf.Writer()
            .int(1, CHANNEL_VENDOR_EXTENSION)
            .message(12, vendorExtension)
            .build()

        val bluetoothService = config.carBluetoothAddress
            ?.takeIf { dev.aurolink.app.link.CarScreenInfo.isValidBluetoothMac(it) }
            ?.let { mac ->
                val btBody = AaProtobuf.Writer()
                    .string(1, mac)                 // car_address
                    .int(2, PAIRING_METHOD_PIN)     // supported_pairing_methods
                    .build()
                AaProtobuf.Writer()
                    .int(1, CHANNEL_BLUETOOTH)
                    .message(6, btBody)             // bluetooth_service
                    .build()
            }

        val builder = AaProtobuf.Writer()
            .message(1, videoService)                // channels (repeated)
        audioServices.forEach { builder.message(1, it) }
        if (bluetoothService != null) builder.message(1, bluetoothService)
        builder.message(1, inputService)
            .message(1, sensorService)
            .message(1, microphoneService)
        emptyServiceExtra.forEach { builder.message(1, it) }
        return builder.message(1, vendorService)
            .int(6, config.driverPosition)           // driver_position
            .string(14, config.displayName)          // display_name
            .bool(15, false)                         // probe_for_support
            .message(16, connectionConfig)           // connection_configuration
            .message(17, headUnitInfo)               // headunit_info
            .build()
    }

    /** Human-readable summary for the log. */
    fun describe(config: Config = Config()): String =
        "video=${config.resolution.width}x${config.resolution.height}" +
            "@${if (config.frameRate == FPS_60) 60 else 30}fps h264bp density=${config.density}, " +
            "touch=${config.touchWidth}x${config.touchHeight}, name='${config.displayName}', " +
            "audio=${if (config.phoneMediaAudio) "phone" else "aa-3ch"}" +
            (config.carBluetoothAddress?.let { ", bt=$it" } ?: "")
}
