package dev.aurolink.app.link

import android.content.Context
import android.graphics.Color
import android.hardware.usb.UsbAccessory
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import dev.aurolink.app.R
import dev.aurolink.app.aa.AaPassthroughPolicy
import dev.aurolink.app.aa.AaReconnectBus
import dev.aurolink.app.aa.AaServiceDiscovery
import dev.aurolink.app.aa.AaSessionProbe
import dev.aurolink.app.aa.AaVideoDecoder
import dev.aurolink.app.aa.AaWatchdogPolicy
import dev.aurolink.app.aa.HeadUnitVideoGuard
import dev.aurolink.app.aa.PassthroughCircuitBreaker
import dev.aurolink.app.accessibility.HeadUnitServerLauncher
import dev.aurolink.app.connection.ConnectionPhase
import dev.aurolink.app.connection.ConnectionStateHolder
import dev.aurolink.app.connection.TransportMode
import dev.aurolink.app.diagnostics.DiagnosticLogger
import dev.aurolink.app.diagnostics.PerfStats
import dev.aurolink.app.settings.AppSettings
import dev.aurolink.app.usb.UsbAccessoryConnection
import dev.aurolink.app.video.AaDirectTouchRouter
import dev.aurolink.app.video.AdaptiveBitrateController
import dev.aurolink.app.video.CarDisplay
import dev.aurolink.app.video.CarHomePresentation
import dev.aurolink.app.video.CarVideoEncoder
import dev.aurolink.app.video.VideoEncoder
import dev.aurolink.app.video.WeatherProvider
import dev.aurolink.app.wifi.CarHello
import org.json.JSONObject
import java.net.InetAddress
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One connection to the head unit: ADB (USB-AOA) or direct TCP (Wi-Fi Direct)
 * transport, PXC control, mirror control/data, H.264 encoder (or Direct H.264
 * Passthrough for native AA) and what's on the car screen.
 */
class CarSession(
    private val context: Context,
    private val accessory: UsbAccessory?,
    private val phone: PhoneActions,
    private val wifiTarget: WifiTarget? = null,
    private val onWifiConfirmed: ((carName: String, host: String) -> Unit)? = null,
    private val onEnded: (String) -> Unit,
) : MirrorHost {

    constructor(
        context: Context,
        accessory: UsbAccessory,
        phone: PhoneActions,
        onEnded: (String) -> Unit,
    ) : this(context, accessory, phone, null, null, onEnded)

    data class WifiTarget(
        val host: String,
        val localAddress: InetAddress?,
        val deviceName: String,
    )

    interface PhoneActions {
        fun requestScreenCapture()
        fun back()
    }

    private enum class VideoSourceMode { ENCODER, AA_PASSTHROUGH }

    private val logger = DiagnosticLogger(context, "car-session")
    private var transport: CarTransport? = null
    @Volatile private var wifiHelloThread: Thread? = null
    @Volatile private var wifiHelloCancel: CarHello.CancelHandle? = null
    private var config: CaptureConfig? = null
    private var lastBitRate: Int = -1
    private var encoder: VideoEncoder? = null
    @Volatile private var encoderGeneration = 0L
    private var pxc: PxcChannel? = null
    private val features = CarFeatures(context)
    private val display = CarDisplay(context, listOf(
        CarHomePresentation.Tile(context.getString(R.string.tile_android_auto), R.drawable.ic_tile_android_auto, Color.parseColor("#1E8E3E")) { openAndroidAuto() },
        CarHomePresentation.Tile(context.getString(R.string.tile_phone_screen), R.drawable.ic_tile_phone_screen, Color.parseColor("#1A73E8")) { openMirror() },
        CarHomePresentation.Tile(context.getString(R.string.tile_settings), R.drawable.ic_tile_settings, Color.parseColor("#5F6368")) { showSettings() },
    ), onBack = { phone.back() }, onExit = ::exitToHome)

    @Volatile private var videoSourceMode = VideoSourceMode.ENCODER
    @Volatile private var passthroughBlacklistedForSession = false
    @Volatile private var passthroughFirstFrameAtMs = 0L
    @Volatile private var lastAaProbeStoppedAtMs = 0L

    internal fun videoSourceModeNameForTest(): String = videoSourceMode.name
    internal fun isPassthroughBlacklistedForTest(): Boolean = passthroughBlacklistedForSession

    private val skipPassthroughForSession = PassthroughCircuitBreaker.consumeSkipForReconnect()

    private val aaTouchRouter = AaDirectTouchRouter(
        onSendTouch = { pointers, actionIndex, action ->
            activeAaProbe()?.sendTouch(pointers, actionIndex, action)
        },
        onEscapeToHome = {
            aaWatchdog.post { exitToHome() }
        },
    )

    private fun activeAaProbe(): AaSessionProbe? {
        val owned = ownedAaProbe
        if (owned != null && !owned.isAlive) {
            ownedAaProbe = null
        }
        return ownedAaProbe ?: AaSessionProbe.active?.takeIf { !it.isPreview && it.isAlive }
    }

    private fun stopActiveAaProbe() {
        val probe = ownedAaProbe ?: AaSessionProbe.active?.takeIf { !it.isPreview }
        ownedAaProbe = null
        if (probe != null) {
            lastAaProbeStoppedAtMs = SystemClock.elapsedRealtime()
            probe.onStopped = null
            probe.detachVideoSinks()
            probe.stop()
        }
    }

    private fun exitToHome(): Unit {
        aaTouchRouter.reset()
        aaWatchdog.removeCallbacks(coldStartFallbackRunnable)
        aaWatchdog.removeCallbacks(passthroughIdrTimeoutRunnable)
        val ownedCb = ownedReconnectCallback
        if (ownedCb != null && AaReconnectBus.onVideoSettingsChanged === ownedCb) {
            AaReconnectBus.onVideoSettingsChanged = null
        }
        ownedReconnectCallback = null
        stopActiveAaProbe()
        if (videoSourceMode == VideoSourceMode.AA_PASSTHROUGH) {
            switchToEncoderMode(keepProbe = false, showHome = true)
        } else {
            display.showHome()
        }
    }

    private val lifecycleLock = Any()
    private val frameLock = Any()
    @Volatile private var dataStream: MirrorStream? = null
    private var codecConfig: ByteArray? = null
    private var configSent = false
    private val pullQueue = ArrayDeque<ByteArray>()
    private var framesSent = 0L
    private var framesEncoded = 0L
    private var frameRequests = 0L
    private var pendingRequests = 0
    private var oldestPendingAtMs = 0L
    private var waitingForKey = true
    private var lastKeyFrame: ByteArray? = null
    private var lastSentFrame: ByteArray? = null
    private var lastStarvationRepeat: ByteArray? = null
    private var repeatsSent = 0L
    private var bitrateController: AdaptiveBitrateController? = null
    private val bitrateAdapt = Handler(Looper.getMainLooper())
    private val debugTelemetryTick: Runnable = object : Runnable {
        override fun run() {
            if (released) return
            if (AppSettings.debugMode(context)) {
                val snap = ConnectionStateHolder.snapshot
                val (sent, encoded, reqs, qSize, backlog) = synchronized(frameLock) {
                    arrayOf(framesSent, framesEncoded, frameRequests, pullQueue.size.toLong(), dataStream?.backlogBytes()?.toLong() ?: 0L)
                }
                val carRes = config?.let { "${it.width}x${it.height}(enc=${it.encodeWidth}x${it.encodeHeight})" } ?: "-"
                logger.log(
                    "[telemetry] mode=$videoSourceMode car=$carRes " +
                        "mirror=${PerfStats.mirrorFps.toInt()}fps/${PerfStats.mirrorKbps.toInt()}kbps " +
                        "aa=${PerfStats.aaFps.toInt()}fps/${PerfStats.aaKbps.toInt()}kbps " +
                        "sent=$sent enc=$encoded req=$reqs q=$qSize backlog=${backlog}B drops=${PerfStats.mirrorFramesDropped} " +
                        "usbRx=${snap.bytesRead} usbTx=${snap.bytesWritten} phase=${snap.phase}",
                )
            }
            bitrateAdapt.postDelayed(this, DEBUG_TELEMETRY_INTERVAL_MS)
        }
    }
    private val bitrateAdaptTick = object : Runnable {
        override fun run() {
            if (released || videoSourceMode != VideoSourceMode.ENCODER) return
            val enc = encoder ?: return
            val (sent, repeats) = synchronized(frameLock) { framesSent to repeatsSent }
            val decision = bitrateController?.update(sent, repeats)
            if (decision?.changedBitrate != null) {
                enc.setBitrate(decision.changedBitrate)
                logger.log("bitrateAdapt: repeatRatio=${"%.2f".format(decision.repeatRatio)} -> ${decision.changedBitrate / 1000}kbps")
            } else if (decision != null && decision.repeatRatio >= BITRATE_ADAPT_LOG_REPEAT_RATIO) {
                logger.log("bitrateAdapt: repeatRatio=${"%.2f".format(decision.repeatRatio)} (${bitrateController?.currentBitrate?.div(1000)}kbps unchanged)")
            }
            bitrateAdapt.postDelayed(this, BITRATE_ADAPT_INTERVAL_MS)
        }
    }

    fun start(): Boolean {
        val targetWifi = wifiTarget
        if (targetWifi != null) {
            return startWifi(targetWifi)
        }
        val usbAccessory = accessory ?: run {
            logger.log("CarSession.start: no USB accessory and no Wi-Fi target")
            release()
            return false
        }
        val conn = UsbAccessoryConnection.open(context, usbAccessory) ?: run {
            logger.log("openAccessory() returned null")
            release()
            return false
        }
        logger.log("Opened accessory ${usbAccessory.manufacturer}/${usbAccessory.model}")
        if (AppSettings.debugMode(context)) {
            logger.log("Debug mode active -- session startup snapshot:\n${DiagnosticLogger.buildDiagnosticSnapshot(context)}")
        }
        bitrateAdapt.removeCallbacks(debugTelemetryTick)
        bitrateAdapt.postDelayed(debugTelemetryTick, DEBUG_TELEMETRY_INTERVAL_MS)
        ConnectionStateHolder.update {
            it.copy(
                phase = ConnectionPhase.ATTACHED,
                transportMode = TransportMode.USB,
                accessoryManufacturer = usbAccessory.manufacturer,
                accessoryModel = usbAccessory.model,
                lastError = null,
                reconnectAttempts = 0,
                statusDetail = null,
            )
        }
        features.start()
        val (pxc, ctrl, data) = buildChannels()
        transport = AdbTransport(conn, logger, { service ->
            routeService(service, pxc, ctrl, data)
        }) { reason ->
            handleTransportClosed(reason)
        }.also { it.start() }
        startWeatherUpdates()
        return true
    }

    private fun startWifi(target: WifiTarget): Boolean {
        logger.log(
            "Starting Wi-Fi session to ${target.deviceName} (${target.host}, " +
                "local=${target.localAddress?.hostAddress}, ${dev.aurolink.app.wifi.WifiNetworkDiagnostics.summarizeActiveNetworks(context)})",
        )
        if (AppSettings.debugMode(context)) {
            logger.log("Debug mode active -- Wi-Fi session startup snapshot:\n${DiagnosticLogger.buildDiagnosticSnapshot(context)}")
        }
        bitrateAdapt.removeCallbacks(debugTelemetryTick)
        bitrateAdapt.postDelayed(debugTelemetryTick, DEBUG_TELEMETRY_INTERVAL_MS)
        ConnectionStateHolder.update {
            it.copy(
                phase = ConnectionPhase.ATTACHED,
                transportMode = TransportMode.WIFI,
                accessoryManufacturer = "Wi-Fi",
                accessoryModel = target.deviceName,
                lastError = null,
                reconnectAttempts = 0,
                statusDetail = "Подключение к ${target.deviceName}…",
            )
        }
        features.start()
        val (pxc, ctrl, data) = buildChannels()
        val sock = SocketTransport(
            logger = logger,
            expectedCarHost = target.host,
            handlerFor = { service -> routeService(service, pxc, ctrl, data) },
            onClosed = { reason -> handleTransportClosed(reason) },
        )
        if (!sock.start()) {
            logger.log("Wi-Fi SocketTransport failed to bind TCP ports")
            release()
            return false
        }
        transport = sock
        val cancelHandle = CarHello.CancelHandle()
        wifiHelloCancel = cancelHandle
        wifiHelloThread = Thread({
            val helloOk = CarHello.send(
                host = target.host,
                localAddress = target.localAddress,
                logger = logger,
                networkBinder = { socket ->
                    dev.aurolink.app.wifi.WifiNetworkDiagnostics.bindSocketToP2pNetwork(
                        context = context,
                        socket = socket,
                        localAddress = target.localAddress,
                        logger = logger,
                    )
                },
                cancelHandle = cancelHandle,
                isCancelled = { released },
                hasCarConnected = { sock.acceptedConnections > 0 },
            )
            logger.log("Wi-Fi CarHello finished: ok=$helloOk accepted=${sock.acceptedConnections}")
            if (!released && (helloOk || sock.acceptedConnections > 0)) {
                ConnectionStateHolder.update { it.copy(statusDetail = null) }
                runCatching { onWifiConfirmed?.invoke(target.deviceName, target.host) }
            }
            val connectBackBudgetMs = if (helloOk) WIFI_CONNECT_BACK_TIMEOUT_MS else WIFI_FAILED_HELLO_GRACE_MS
            val deadline = SystemClock.elapsedRealtime() + connectBackBudgetMs
            while (!released && sock.acceptedConnections == 0 && SystemClock.elapsedRealtime() < deadline) {
                try {
                    Thread.sleep(250L)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
            if (!released && sock.acceptedConnections > 0 && !helloOk) {
                ConnectionStateHolder.update { it.copy(statusDetail = null) }
                runCatching { onWifiConfirmed?.invoke(target.deviceName, target.host) }
            }
            if (!released && sock.acceptedConnections == 0) {
                sock.stop(
                    if (helloOk) "Wi-Fi: head unit did not connect back on TCP 10922"
                    else "Wi-Fi: CarHello on ${target.host}:${CarHello.PORT} failed",
                )
            }
        }, "CarSession-WifiHello").apply {
            isDaemon = true
            start()
        }
        startWeatherUpdates()
        return true
    }

    private fun buildChannels(): Triple<PxcChannel, MirrorControlChannel, MirrorDataChannel> {
        val pxc = PxcChannel(
            logger = logger,
            onClientInfo = { info -> onClientInfo(info) },
            replyBody = features::replyBody,
            onBluetoothAddress = { mac ->
                CarScreenInfo.updateBluetoothAddress(mac)
                logger.log("Car Bluetooth MAC from PXC: $mac")
            },
        ).also { this.pxc = it }
        val ctrl = MirrorControlChannel(logger, this, context)
        val data = MirrorDataChannel(logger, this)
        return Triple(pxc, ctrl, data)
    }

    private fun routeService(
        service: String,
        pxc: PxcChannel,
        ctrl: MirrorControlChannel,
        data: MirrorDataChannel,
    ): AdbTransport.StreamHandler? = when (service) {
        "tcp:10922" -> pxc
        "tcp:10921" -> ctrl
        "tcp:10920" -> data
        else -> null
    }

    private fun handleTransportClosed(reason: String) {
        Log.i(TAG, "transport closed: $reason")
        // PassthroughCircuitBreaker protects USB head-unit decoders from crash loops;
        // transient Wi-Fi network drops must never disable Direct H.264 globally.
        if (wifiTarget == null) {
            val breakerAction = PassthroughCircuitBreaker.recordDisconnect(
                context = context,
                passthroughStartedAtMs = passthroughFirstFrameAtMs,
                nowMs = SystemClock.elapsedRealtime(),
                reason = reason,
            )
            if (breakerAction == PassthroughCircuitBreaker.Action.AUTO_DISABLED_PASSTHROUGH) {
                logger.log("Head unit protection tripped: auto-disabled aa_direct_h264 after repeated quick drops")
                notifyPassthroughAutoDisabled()
            } else if (breakerAction == PassthroughCircuitBreaker.Action.SKIP_NEXT_RECONNECT) {
                logger.log("Head unit protection: quick drop in AA_PASSTHROUGH -- next reconnect will use safe ENCODER")
            }
        }
        release()
        val phase = if (reason == "stopped by user") ConnectionPhase.DISCONNECTED else ConnectionPhase.ERROR
        ConnectionStateHolder.update {
            it.copy(
                phase = phase,
                lastError = if (phase == ConnectionPhase.ERROR) reason else null,
                statusDetail = null,
            )
        }
        onEnded(reason)
    }

    @Volatile private var weatherThread: Thread? = null

    private fun startWeatherUpdates() {
        weatherThread = Thread({
            try {
                while (!Thread.currentThread().isInterrupted) {
                    WeatherProvider.fetch(context)?.let { display.setInfo(it) }
                    Thread.sleep(15 * 60 * 1000L)
                }
            } catch (_: InterruptedException) {
            }
        }, "CarWeather").also { it.isDaemon = true; it.start() }
    }

    fun stop(reason: String = "stopped by user") {
        transport?.stop(reason) ?: release()
    }

    fun setProjection(projection: MediaProjection) {
        projectionRequestInFlight = false
        val show = mirrorWanted
        mirrorWanted = false
        display.setProjection(projection, showMirrorNow = show)
        logger.log("Screen capture granted (showMirror=$show)")
    }

    fun cancelMirrorRequest() {
        projectionRequestInFlight = false
        if (!mirrorWanted) return
        mirrorWanted = false
        display.setStatus(context.getString(R.string.car_connected))
        logger.log("Screen capture denied/cancelled by user")
    }

    private fun release() = synchronized(lifecycleLock) {
        if (released) return
        released = true
        openingAa = false
        projectionRequestInFlight = false
        mirrorWanted = false
        aaRestartPending = false
        aaTouchRouter.reset()
        CarScreenInfo.clearBluetoothAddress()
        aaWatchdog.removeCallbacksAndMessages(null)
        watchdog.removeCallbacksAndMessages(null)
        bitrateAdapt.removeCallbacks(bitrateAdaptTick)
        bitrateAdapt.removeCallbacks(debugTelemetryTick)
        PerfStats.activeVideoMode = "IDLE"
        PerfStats.activeCarResolution = "-"
        bitrateController = null
        val ownedCb = ownedReconnectCallback
        if (ownedCb != null && AaReconnectBus.onVideoSettingsChanged === ownedCb) {
            AaReconnectBus.onVideoSettingsChanged = null
        }
        ownedReconnectCallback = null
        stopActiveAaProbe()
        aaDecoder?.stop()
        aaDecoder = null
        weatherThread?.interrupt()
        weatherThread = null
        wifiHelloCancel?.cancel()
        wifiHelloCancel = null
        wifiHelloThread?.interrupt()
        wifiHelloThread = null
        Handler(Looper.getMainLooper()).post { features.stop() }
        releaseEncoder()
        display.release()
        synchronized(frameLock) { dataStream = null; pullQueue.clear(); pendingRequests = 0 }
    }

    private fun onClientInfo(info: JSONObject) {
        logger.log("Head unit: ${info.optString("HUName")} screenType=${info.optInt("screenType")} " +
            "mirror=${info.optBoolean("supportScreenMirroring")} touch=${info.optBoolean("supportScreenTouch")}")
    }

    // --- car home screen & AA lifecycle ---

    @Volatile private var aaDecoder: AaVideoDecoder? = null
    @Volatile private var ownedAaProbe: AaSessionProbe? = null
    @Volatile private var ownedReconnectCallback: (() -> Unit)? = null
    @Volatile private var openingAa = false
    @Volatile private var aaRestartPending = false
    @Volatile private var released = false
    private val aaServerRecoveryRequested = AtomicBoolean(false)

    private val aaWatchdog = Handler(Looper.getMainLooper())

    private val coldStartFallbackRunnable: Runnable = object : Runnable {
        override fun run() {
            if (released || videoSourceMode != VideoSourceMode.AA_PASSTHROUGH) return
            if (openingAa || aaRestartPending) {
                // Do not abort an in-flight Head Unit Server launch or recovery; check again after grace.
                aaWatchdog.postDelayed(this, PASSTHROUGH_COLD_START_FALLBACK_MS)
                return
            }
            val probe = activeAaProbe()
            if (probe == null || !probe.hasReceivedVideo) {
                logger.log("AA passthrough cold-start fallback (${PASSTHROUGH_COLD_START_FALLBACK_MS}ms with no video) -> switching to ENCODER")
                switchToEncoderMode(keepProbe = probe != null, showHome = probe == null)
            }
        }
    }

    private val passthroughIdrTimeoutRunnable = Runnable {
        if (released || videoSourceMode != VideoSourceMode.AA_PASSTHROUGH) return@Runnable
        val stillWaiting = synchronized(frameLock) { waitingForKey || discardingUntilKeyframe }
        if (!stillWaiting) return@Runnable
        logger.log("AA passthrough Rule B timeout (${PASSTHROUGH_IDR_TIMEOUT_MS}ms without natural IDR) -> blacklisting passthrough for session & switching to ENCODER")
        passthroughBlacklistedForSession = true
        switchToEncoderMode(keepProbe = true, showHome = false)
    }

    private fun isPassthroughEligible(capture: CaptureConfig? = config): Boolean {
        if (skipPassthroughForSession) return false
        val aaConfig = activeAaProbe()?.negotiatedConfig ?: AaServiceDiscovery.configFromSettings(context)
        return AaPassthroughPolicy.isEligible(
            enabled = AppSettings.aaDirectH264(context),
            blacklistedForSession = passthroughBlacklistedForSession,
            captureConfig = capture,
            aaConfig = aaConfig,
            transparentMode = AppSettings.aaTransparentMode(context),
            debugOverlayEnabled = AppSettings.debugOverlay(context),
        )
    }

    private fun notifyPassthroughAutoDisabled() {
        runCatching {
            val nm = context.getSystemService(android.app.NotificationManager::class.java) ?: return
            val notification = androidx.core.app.NotificationCompat.Builder(context, "usb_link")
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle(context.getString(R.string.hu_safety_passthrough_disabled_title))
                .setContentText(context.getString(R.string.hu_safety_passthrough_disabled_text))
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIFICATION_ID_HU_SAFETY, notification)
        }
    }

    private fun configureTouchRouter(capture: CaptureConfig?, aaConfig: AaServiceDiscovery.Config) {
        val c = capture ?: return
        val transparent = AppSettings.aaTransparentMode(context)
        val fillMode = AppSettings.aaFillMode(context)
        // Match CarDisplay.attach()'s virtual display density and AaCarPresentation's dp(8)/dp(44) ⌂ bounds.
        val dpi = (minOf(c.encodeWidth, c.encodeHeight) / 720f * 213).toInt().coerceIn(120, 320)
        val density = dpi / 160f
        val scaleX = c.width.toFloat() / c.encodeWidth.coerceAtLeast(1)
        val scaleY = c.height.toFloat() / c.encodeHeight.coerceAtLeast(1)
        val marginX = (8f * density * scaleX).toInt()
        val marginY = (8f * density * scaleY).toInt()
        val sizeX = (44f * density * scaleX).toInt()
        val sizeY = (44f * density * scaleY).toInt()
        aaTouchRouter.configure(
            carWidth = c.width,
            carHeight = c.height,
            videoWidth = aaConfig.resolution.width,
            videoHeight = aaConfig.resolution.height,
            widthMargin = aaConfig.widthMargin,
            heightMargin = aaConfig.heightMargin,
            fillMode = fillMode,
            transparentMode = transparent,
            homeButtonLeft = marginX,
            homeButtonTop = marginY,
            homeButtonRight = marginX + sizeX,
            homeButtonBottom = marginY + sizeY,
        )
    }

    private fun openAndroidAuto() {
        if (released) return
        if (activeAaProbe() != null) {
            aaRestartPending = false
            display.setStatus(context.getString(R.string.car_aa_already_running))
            showAaSurface()
            return
        }
        synchronized(this) {
            if (openingAa) {
                logger.log("openAndroidAuto: already opening -- ignoring concurrent call")
                return
            }
            openingAa = true
        }
        display.setStatus(context.getString(R.string.car_aa_checking_server))
        logger.log("openAndroidAuto: checking 127.0.0.1:5277 before starting")
        Thread({
            try {
                fun serverUp() = isListening(5277)
                var up = serverUp()
                if (!up) {
                    if (AppSettings.autoStartHeadUnitServer(context)) {
                        logger.log("openAndroidAuto: server not accepting TCP -- requesting safe start")
                        aaWatchdog.post {
                            if (!released) {
                                display.setStatus(context.getString(R.string.car_aa_starting_server))
                                HeadUnitServerLauncher.start(context)
                            }
                        }
                        val deadline = SystemClock.elapsedRealtime() + AA_SERVER_POLL_TIMEOUT_MS
                        while (!released && !up && SystemClock.elapsedRealtime() < deadline) {
                            Thread.sleep(AA_SERVER_POLL_INTERVAL_MS)
                            up = serverUp()
                        }
                        if (!up) logger.log("openAndroidAuto: server did not accept TCP within ${AA_SERVER_POLL_TIMEOUT_MS}ms; continuing without another toggle")
                    } else {
                        logger.log("openAndroidAuto: server not listening, auto-start disabled -- notifying only")
                        aaWatchdog.post {
                            if (!released) {
                                if (videoSourceMode == VideoSourceMode.AA_PASSTHROUGH) {
                                    switchToEncoderMode(keepProbe = false, showHome = true)
                                } else {
                                    display.showHome()
                                }
                                display.setStatus(context.getString(R.string.car_aa_start_manually))
                                HeadUnitServerLauncher.notifyOpenAndroidAutoManually(context)
                            }
                        }
                        return@Thread
                    }
                }
                if (up) {
                    val stoppedAt = lastAaProbeStoppedAtMs
                    if (stoppedAt > 0L) {
                        val elapsed = (SystemClock.elapsedRealtime() - stoppedAt).coerceAtLeast(0L)
                        if (elapsed < AA_TEARDOWN_GRACE_WINDOW_MS) {
                            val remaining = (AA_TEARDOWN_RESTART_DELAY_MS - elapsed).coerceAtLeast(0L)
                            if (remaining > 0L) Thread.sleep(remaining)
                        }
                    }
                }
                if (released) return@Thread
                logger.log("openAndroidAuto: starting AA session probe")
                val probe = AaSessionProbe(context)
                probe.onStopped = {
                    aaWatchdog.post {
                        if (!released && !aaRestartPending && display.mode == CarDisplay.Mode.AA && activeAaProbe() == null) {
                            logger.log("AA probe stopped -- returning to car home")
                            exitToHome()
                        }
                    }
                }
                probe.onInitialConnectionFailure = { error ->
                    val canRecover = !released &&
                        AppSettings.autoStartHeadUnitServer(context) &&
                        HeadUnitServerLauncher.isAccessibilityServiceEnabled(context)
                    if (canRecover && aaServerRecoveryRequested.compareAndSet(false, true)) {
                        logger.log("AA startup handshake failed (${error.javaClass.simpleName}) -- requesting one state-aware server recovery")
                        aaRestartPending = true
                        aaWatchdog.post {
                            if (!released) HeadUnitServerLauncher.recover(context)
                        }
                        aaWatchdog.postDelayed({
                            aaRestartPending = false
                            if (mayAutoOpenAa() && activeAaProbe() == null) {
                                openAndroidAuto()
                            }
                        }, AA_SERVER_RECOVERY_RETRY_MS)
                        true
                    } else false
                }
                if (videoSourceMode == VideoSourceMode.AA_PASSTHROUGH) {
                    probe.attachRawVideoSink(::onAaPassthroughFrame)
                }
                ownedAaProbe = probe
                probe.start()
                aaRestartPending = false
                if (released) {
                    probe.stop()
                    return@Thread
                }
                aaWatchdog.post {
                    if (!released) showAaSurface()
                }
            } catch (_: InterruptedException) {
                logger.log("openAndroidAuto: interrupted")
            } finally {
                openingAa = false
            }
        }, "AA-server-check").apply { isDaemon = true }.start()
    }

    private fun mayAutoOpenAa(): Boolean = !released && display.mode == CarDisplay.Mode.AA
    private var watchdogRestartStreak = 0
    private val aaWatchdogTick = object : Runnable {
        override fun run() {
            if (released) return
            val probe = activeAaProbe()
            if (display.mode == CarDisplay.Mode.AA) {
                if (probe == null) {
                    if (!openingAa && !aaRestartPending) {
                        logger.log("AA watchdog: session ended on its own -- returning to car home")
                        watchdogRestartStreak = 0
                        exitToHome()
                    }
                } else {
                    val staleMs = (SystemClock.elapsedRealtime() - probe.lastVideoFrameAt).coerceAtLeast(0L)
                    val stallThreshold = (AA_WATCHDOG_STALL_MS * (1 shl watchdogRestartStreak.coerceAtMost(3)))
                        .coerceAtMost(AA_WATCHDOG_STALL_MAX_MS)
                    val staticPassthrough = videoSourceMode == VideoSourceMode.AA_PASSTHROUGH &&
                        probe.isConnectionActive && probe.hasReceivedVideo
                    val shouldRestart = if (staticPassthrough) {
                        false
                    } else {
                        AaWatchdogPolicy.shouldRestart(
                            hasReceivedVideo = probe.hasReceivedVideo,
                            isConnectionActive = probe.isConnectionActive,
                            videoFocusMode = probe.videoFocusMode,
                            staleMs = staleMs,
                            startupThresholdMs = AA_WATCHDOG_STARTUP_MS,
                            stallThresholdMs = stallThreshold,
                        )
                    }
                    if (staticPassthrough) {
                        watchdogRestartStreak = 0
                        aaServerRecoveryRequested.set(false)
                    } else if (shouldRestart) {
                        logger.log(
                            if (probe.hasReceivedVideo) {
                                "AA watchdog: no video frame in ${staleMs}ms (threshold ${stallThreshold}ms, " +
                                    "streak $watchdogRestartStreak) -- restarting session"
                            } else {
                                "AA watchdog: no video after ${staleMs}ms startup grace -- restarting session"
                            },
                        )
                        PerfStats.aaReconnects++
                        watchdogRestartStreak++
                        aaRestartPending = true
                        stopActiveAaProbe()
                        aaWatchdog.postDelayed({
                            aaRestartPending = false
                            if (mayAutoOpenAa()) openAndroidAuto()
                        }, AA_TEARDOWN_RESTART_DELAY_MS)
                    } else if (probe.isConnectionActive && probe.hasReceivedVideo && staleMs < AA_WATCHDOG_CHECK_MS) {
                        watchdogRestartStreak = 0
                        aaServerRecoveryRequested.set(false)
                    }
                }
            } else {
                aaRestartPending = false
            }
            aaWatchdog.postDelayed(this, AA_WATCHDOG_CHECK_MS)
        }
    }

    private fun showAaSurface() {
        showAaSurface(allowPassthrough = true)
    }

    private fun showAaSurface(allowPassthrough: Boolean) {
        aaWatchdog.removeCallbacks(aaWatchdogTick)
        aaWatchdog.postDelayed(aaWatchdogTick, AA_WATCHDOG_CHECK_MS)
        val reconnectCb: () -> Unit = {
            logger.log("AA video settings changed -- reconnecting session")
            aaWatchdog.removeCallbacks(aaWatchdogTick)
            aaWatchdog.removeCallbacks(coldStartFallbackRunnable)
            aaWatchdog.removeCallbacks(passthroughIdrTimeoutRunnable)
            aaRestartPending = true
            stopActiveAaProbe()
            aaWatchdog.postDelayed({
                aaRestartPending = false
                if (mayAutoOpenAa()) openAndroidAuto()
            }, AA_TEARDOWN_RESTART_DELAY_MS)
        }
        ownedReconnectCallback = reconnectCb
        AaReconnectBus.onVideoSettingsChanged = reconnectCb

        val myProbe = activeAaProbe()
        val aaConfig = myProbe?.negotiatedConfig ?: AaServiceDiscovery.configFromSettings(context)
        val fillMode = AppSettings.aaFillMode(context)
        val transparent = AppSettings.aaTransparentMode(context)
        configureTouchRouter(config, aaConfig)
        logger.log(
            "AA config: resolution=${aaConfig.resolution.width}x${aaConfig.resolution.height} " +
                "fps=${aaConfig.frameRate} density=${aaConfig.density} " +
                "widthMargin=${aaConfig.widthMargin} heightMargin=${aaConfig.heightMargin} " +
                "autoCrop=${AppSettings.aaAutoCrop(context)} fillMode=$fillMode " +
                "transparent=$transparent passthrough=${isPassthroughEligible(config)} " +
                "carScreen=${CarScreenInfo.width}x${CarScreenInfo.height}",
        )

        if (allowPassthrough && isPassthroughEligible(config)) {
            synchronized(lifecycleLock) {
                if (released) return
                enterPassthroughLocked()
            }
            myProbe?.attachRawVideoSink(::onAaPassthroughFrame)
            if (myProbe?.hasReceivedVideo != true) {
                aaWatchdog.removeCallbacks(coldStartFallbackRunnable)
                aaWatchdog.postDelayed(coldStartFallbackRunnable, PASSTHROUGH_COLD_START_FALLBACK_MS)
            }
            return
        }

        // ENCODER mode for AA: make sure encoder & virtual display are active
        synchronized(lifecycleLock) {
            if (released) return
            if (encoder == null && config != null) {
                startEncoderLocked(config!!, showDisplayImmediately = false)
            }
            videoSourceMode = VideoSourceMode.ENCODER
            PerfStats.activeVideoMode = videoSourceMode.name
        }

        var presentationDecoder: AaVideoDecoder? = null
        display.showAa(
            videoWidth = aaConfig.resolution.width,
            videoHeight = aaConfig.resolution.height,
            widthMargin = aaConfig.widthMargin,
            heightMargin = aaConfig.heightMargin,
            transparentMode = transparent,
            onSurface = { surface ->
                if (surface != null) {
                    presentationDecoder?.stop()
                    aaDecoder?.stop()
                    val dec = AaVideoDecoder(
                        width = aaConfig.resolution.width,
                        height = aaConfig.resolution.height,
                        onFatalError = { err ->
                            logger.log("AA video decoder error (${err.message}); recreating decoder")
                            aaWatchdog.post {
                                if (!released && surface.isValid && aaDecoder === presentationDecoder) {
                                    val current = aaDecoder
                                    if (current != null && runCatching { current.start(surface) }.isSuccess) {
                                        myProbe?.attachVideoSink { ts, nal -> current.feed(ts, nal) }
                                    }
                                }
                            }
                        },
                        onKeyFrameNeeded = {
                            myProbe?.requestKeyFrame()
                        },
                    )
                    val started = runCatching { dec.start(surface) }
                        .onFailure { logger.log("AA video decoder start failed: $it") }
                        .isSuccess
                    if (!started) {
                        dec.stop()
                        return@showAa
                    }
                    presentationDecoder = dec
                    aaDecoder = dec
                    myProbe?.attachVideoSink { ts, nal -> dec.feed(ts, nal) }
                } else {
                    if (display.mode != CarDisplay.Mode.AA &&
                        activeAaProbe() === myProbe &&
                        videoSourceMode == VideoSourceMode.ENCODER
                    ) {
                        myProbe?.stop()
                    }
                    val localDec = presentationDecoder
                    presentationDecoder = null
                    localDec?.stop()
                    if (localDec != null && aaDecoder === localDec) {
                        aaDecoder = null
                        if (activeAaProbe() === myProbe && videoSourceMode == VideoSourceMode.ENCODER) {
                            myProbe?.videoSink = null
                        }
                    }
                }
            },
            onTouch = { pointers, actionIndex, action ->
                activeAaProbe()?.sendTouch(pointers, actionIndex, action)
            },
        )
    }

    /** Caller holds [lifecycleLock]. Releases encoder/display and enters Direct H.264 Passthrough. */
    private fun enterPassthroughLocked() {
        val wasEncoder = videoSourceMode != VideoSourceMode.AA_PASSTHROUGH || encoder != null
        videoSourceMode = VideoSourceMode.AA_PASSTHROUGH
        PerfStats.activeVideoMode = videoSourceMode.name
        if (wasEncoder) {
            bitrateAdapt.removeCallbacks(bitrateAdaptTick)
            watchdog.removeCallbacks(starvationRunnable)
            aaDecoder?.stop()
            aaDecoder = null
            releaseEncoder()
            display.setAaPassthroughMode()
            resetFrameStateLocked()
            logger.log("Switched to Direct H.264 Passthrough mode")
        } else {
            display.setAaPassthroughMode()
        }
    }

    private fun switchToEncoderMode(keepProbe: Boolean, showHome: Boolean) {
        val currentCfg: CaptureConfig?
        val willShowHome = showHome || !keepProbe || activeAaProbe() == null
        synchronized(lifecycleLock) {
            if (released) return
            aaWatchdog.removeCallbacks(coldStartFallbackRunnable)
            aaWatchdog.removeCallbacks(passthroughIdrTimeoutRunnable)
            videoSourceMode = VideoSourceMode.ENCODER
            PerfStats.activeVideoMode = videoSourceMode.name
            if (!keepProbe) {
                stopActiveAaProbe()
            } else {
                activeAaProbe()?.detachVideoSinks()
            }
            currentCfg = this.config
            if (currentCfg != null) {
                startEncoderLocked(currentCfg, showDisplayImmediately = willShowHome)
            }
        }
        if (willShowHome) {
            display.showHome()
            display.setStatus(context.getString(R.string.car_connected))
        } else {
            showAaSurface(allowPassthrough = false)
        }
    }

    private fun releaseEncoder() {
        encoderGeneration++
        encoder?.release()
        encoder = null
    }

    /** Caller holds [lifecycleLock]. Rebuilds [CarVideoEncoder] and attaches [display]. */
    private fun startEncoderLocked(cfg: CaptureConfig, showDisplayImmediately: Boolean = true): Boolean {
        val fps = if (cfg.wantFps > 0) cfg.wantFps.coerceAtMost(PULL_MODE_FPS) else PULL_MODE_FPS
        val settingsBitrate = AppSettings.videoBitrateKbps(context) * 1000
        val bitRate = HeadUnitVideoGuard.safeEncoderBitrate(cfg.bitRate, settingsBitrate)

        bitrateAdapt.removeCallbacks(bitrateAdaptTick)
        releaseEncoder()
        val generation = ++encoderGeneration
        this.config = cfg
        lastBitRate = bitRate
        val (sent, repeats) = resetFrameStateLocked()
        val enc: VideoEncoder = CarVideoEncoder(
            cfg.encodeWidth,
            cfg.encodeHeight,
            fps,
            bitRate,
            { data, isConfig, isKey -> onEncodedFrame(generation, data, isConfig, isKey) },
        ) { err ->
            if (generation == encoderGeneration && !released) {
                logger.log("CarVideoEncoder error (${err.message}); rebuilding encoder")
                aaWatchdog.post {
                    val cur = this.config ?: return@post
                    synchronized(lifecycleLock) {
                        if (generation == encoderGeneration && !released && videoSourceMode == VideoSourceMode.ENCODER) {
                            lastBitRate = -1
                            startEncoderLocked(cur)
                        }
                    }
                }
            }
        }
        encoder = enc
        bitrateController = AdaptiveBitrateController(bitRate, sent, repeats)
        try {
            enc.start()
        } catch (e: Exception) {
            releaseEncoder()
            lastBitRate = -1
            bitrateController = null
            logger.log("encoder start failed: $e")
            return false
        }
        bitrateAdapt.postDelayed(bitrateAdaptTick, BITRATE_ADAPT_INTERVAL_MS)
        display.attach(enc.inputSurface, cfg.encodeWidth, cfg.encodeHeight, showImmediately = showDisplayImmediately)
        display.setStatus(context.getString(R.string.car_connected))
        return true
    }

    private fun resetFrameStateLocked(): Pair<Long, Long> = synchronized(frameLock) {
        codecConfig = null
        configSent = false
        waitingForKey = true
        lastSentFrame = null
        lastKeyFrame = null
        lastStarvationRepeat = null
        discardingUntilKeyframe = false
        pullQueue.clear()
        framesSent to repeatsSent
    }

    @Volatile private var mirrorWanted = false
    @Volatile private var projectionRequestInFlight = false

    private fun openMirror() {
        if (display.showMirror()) return
        if (projectionRequestInFlight) return
        projectionRequestInFlight = true
        mirrorWanted = true
        askForCapture()
    }

    private fun askForCapture() {
        display.setStatus(context.getString(R.string.car_allow_mirroring))
        phone.requestScreenCapture()
    }

    private fun showSettings() {
        val c = config
        display.setStatus(
            if (c == null) context.getString(R.string.car_no_video_config)
            else context.getString(
                R.string.car_video_config,
                c.width,
                c.height,
                if (c.wantFps == 0) context.getString(R.string.car_on_demand) else "${c.wantFps} fps",
                (if (c.bitRate > 0) c.bitRate else DEFAULT_BITRATE) / 1000,
                framesSent,
            )
        )
    }

    // --- MirrorHost ---

    override fun onCaptureConfig(config: CaptureConfig): Unit {
        var shouldOpenAaAfter = false
        var shouldSwitchToEncoderKeepingProbe = false

        synchronized(lifecycleLock) {
            if (released) return
            val previous = this.config
            CarScreenInfo.update(config.width, config.height)
            PerfStats.activeCarResolution = "${config.width}x${config.height}"
            val aaConfig = AaServiceDiscovery.configFromSettings(context)
            val passthroughEligible = isPassthroughEligible(config)

            // Case 1: Already in Direct H.264 Passthrough (mid-session CONFIG_CAPTURE change, e.g. climate bar)
            if (videoSourceMode == VideoSourceMode.AA_PASSTHROUGH) {
                this.config = config
                val liveAaConfig = activeAaProbe()?.negotiatedConfig ?: aaConfig
                configureTouchRouter(config, liveAaConfig)
                if (passthroughEligible) {
                    logger.log("CONFIG_CAPTURE in AA_PASSTHROUGH remains eligible (${config.encodeWidth}x${config.encodeHeight})")
                    return
                }
                logger.log("CONFIG_CAPTURE changed to ${config.encodeWidth}x${config.encodeHeight} (ineligible for passthrough) -> switching to ENCODER keeping live AA")
                shouldSwitchToEncoderKeepingProbe = true
            } else {
                // Case 2: Cold plug-in straight into AA_PASSTHROUGH
                val canReachServer = AppSettings.autoStartHeadUnitServer(context) || isListening(5277)
                if (!autoLaunchedAa && AppSettings.aaAutoLaunch(context) && passthroughEligible && canReachServer) {
                    this.config = config
                    autoLaunchedAa = true
                    configureTouchRouter(config, aaConfig)
                    enterPassthroughLocked()
                    aaWatchdog.removeCallbacks(coldStartFallbackRunnable)
                    aaWatchdog.postDelayed(coldStartFallbackRunnable, PASSTHROUGH_COLD_START_FALLBACK_MS)
                    shouldOpenAaAfter = true
                } else {
                    // Case 3: Standard ENCODER mode
                    val settingsBitrate = AppSettings.videoBitrateKbps(context) * 1000
                    val bitRate = HeadUnitVideoGuard.safeEncoderBitrate(config.bitRate, settingsBitrate)
                    if (encoder != null && previous == config && bitRate == lastBitRate) {
                        logger.log("CONFIG_CAPTURE repeated with no change -- not rebuilding encoder")
                        return
                    }
                    if (!startEncoderLocked(config)) return
                    if (!autoLaunchedAa && AppSettings.aaAutoLaunch(context)) {
                        autoLaunchedAa = true
                        shouldOpenAaAfter = true
                    }
                }
            }
        }

        if (shouldSwitchToEncoderKeepingProbe) {
            switchToEncoderMode(keepProbe = true, showHome = false)
        } else if (shouldOpenAaAfter) {
            openAndroidAuto()
        }
    }

    @Volatile private var autoLaunchedAa = false

    override fun onStartVideo(): Boolean {
        encoder?.requestKeyFrame()
        return encoder != null || videoSourceMode == VideoSourceMode.AA_PASSTHROUGH
    }

    override fun onTouch(action: Int, x: Int, y: Int) {
        onTouch(action, x, y, slot = 0)
    }

    override fun onTouch(action: Int, x: Int, y: Int, slot: Int) {
        if (display.mode == CarDisplay.Mode.AA) {
            aaTouchRouter.onTouch(action, x, y, slot)
            return
        }
        val c = config ?: return
        val enc = encoder ?: return
        val fx = x * enc.width.toFloat() / c.width
        val fy = y * enc.height.toFloat() / c.height
        display.touch(action, fx, fy)
    }

    override fun onKey(key: Int) {
        if (display.mode == CarDisplay.Mode.AA) {
            val probe = activeAaProbe()
            if (probe == null) {
                if (key == MirrorControlChannel.KEY_BACK || key == MirrorControlChannel.KEY_HOME) {
                    logger.log("car key $key in AA mode with no live probe -> returning to home")
                    exitToHome()
                }
                return
            }
            when (key) {
                MirrorControlChannel.KEY_BACK -> {
                    logger.log("car key BACK ($key) -> AA KEYCODE_BACK")
                    probe.sendKeyEvent(KeyEvent.KEYCODE_BACK)
                }
                MirrorControlChannel.KEY_HOME -> {
                    logger.log("car key HOME ($key) -> AA KEYCODE_HOME")
                    probe.sendKeyEvent(KeyEvent.KEYCODE_HOME)
                }
                else -> logger.log("car key $key (unmapped in AA mode)")
            }
            return
        }
        logger.log("car key $key")
        if (key == MirrorControlChannel.KEY_HOME || key == MirrorControlChannel.KEY_BACK) {
            display.showHome()
            display.setStatus(context.getString(R.string.car_connected))
        }
    }

    override fun onDataStreamOpen(stream: MirrorStream) {
        val armRuleB: Boolean
        val replayColdStart: Boolean
        val probe: AaSessionProbe?
        synchronized(lifecycleLock) {
            if (released || stream.closed) return
            probe = activeAaProbe()
            synchronized(frameLock) {
                if (released || stream.closed) return
                dataStream = stream
                configSent = false
                waitingForKey = true
                pendingRequests = 0
                pullQueue.clear()
                lastSentFrame = null
                lastKeyFrame = null
                lastStarvationRepeat = null
                discardingUntilKeyframe = false
                val passthroughHasVideo = videoSourceMode == VideoSourceMode.AA_PASSTHROUGH && probe?.hasReceivedVideo == true
                replayColdStart = passthroughHasVideo && framesSent == 0L
                armRuleB = passthroughHasVideo && framesSent > 0L
            }
        }
        if (released || stream.closed) return
        logger.log("data stream open (mode=$videoSourceMode, coldReplay=$replayColdStart, ruleB=$armRuleB); encoded so far=$framesEncoded")
        ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.STREAMING) }
        if (videoSourceMode == VideoSourceMode.ENCODER) {
            if (display.mode == CarDisplay.Mode.AA) {
                probe?.setVideoFocus(projected = true)
            }
            encoder?.requestKeyFrame()
        } else if (replayColdStart) {
            if (probe?.videoFocusMode == 2) {
                probe.setVideoFocus(projected = true)
            }
            probe?.replayCachedRawVideoTo(::onAaPassthroughFrame)
        } else if (armRuleB) {
            probe?.requestKeyFrame()
            aaWatchdog.removeCallbacks(passthroughIdrTimeoutRunnable)
            aaWatchdog.postDelayed(passthroughIdrTimeoutRunnable, PASSTHROUGH_IDR_TIMEOUT_MS)
        }
    }

    override fun onDataStreamClosed(stream: MirrorStream) {
        val closedActive = synchronized(frameLock) {
            if (dataStream === stream) {
                dataStream = null
                true
            } else {
                false
            }
        }
        logger.log("data stream closed; requests=$frameRequests sent=$framesSent encoded=$framesEncoded")
        if (closedActive && !released && display.mode == CarDisplay.Mode.AA) {
            activeAaProbe()?.setVideoFocus(projected = false)
        }
    }

    override fun onFrameRequested(stream: MirrorStream) {
        val logCount: Long
        val queuedNow: Int
        var armRuleBOnResume = false
        synchronized(frameLock) {
            frameRequests++
            logCount = frameRequests
            queuedNow = pullQueue.size
            val next = pullQueue.poll()
            if (next == null) {
                if (pendingRequests == 0) {
                    oldestPendingAtMs = SystemClock.elapsedRealtime()
                    watchdog.removeCallbacks(starvationRunnable)
                    // Rule A: never inject stale IDRs during static-screen silence in AA_PASSTHROUGH.
                    if (videoSourceMode == VideoSourceMode.ENCODER) {
                        watchdog.postDelayed(starvationRunnable, ENCODER_STALL_MS)
                    } else if (waitingForKey || discardingUntilKeyframe) {
                        // Car resumed requesting frames while we still need a fresh IDR after an overflow/reset.
                        armRuleBOnResume = true
                    }
                }
                pendingRequests++
            } else {
                if (!sendFrameLocked(stream, next)) {
                    if (videoSourceMode == VideoSourceMode.AA_PASSTHROUGH) {
                        armRuleBOnResume = true
                    } else {
                        encoder?.requestKeyFrame()
                    }
                }
            }
            Unit
        }
        if (armRuleBOnResume) {
            activeAaProbe()?.requestKeyFrame()
            aaWatchdog.removeCallbacks(passthroughIdrTimeoutRunnable)
            aaWatchdog.postDelayed(passthroughIdrTimeoutRunnable, PASSTHROUGH_IDR_TIMEOUT_MS)
        }
        if (logCount <= 3 || logCount % 100 == 0L) logger.log("frame request #$logCount (queued=$queuedNow)")
    }

    private var lastKeyFrameRequestMs = 0L

    /** Caller holds [frameLock]. Rate-limited so genuine stalls nudge an IDR without flooding GOPs. */
    private fun maybeRequestKeyFrame() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastKeyFrameRequestMs < 500) return
        lastKeyFrameRequestMs = now
        encoder?.requestKeyFrame()
    }

    private val watchdog = Handler(Looper.getMainLooper())

    private val starvationRunnable = object : Runnable {
        override fun run() {
            if (released || videoSourceMode != VideoSourceMode.ENCODER) return
            synchronized(frameLock) {
                if (pendingRequests <= 0) return
                if (waitingForKey) {
                    maybeRequestKeyFrame()
                    watchdog.postDelayed(this, ENCODER_STALL_MS)
                    return
                }
                val stream = dataStream ?: return
                val elapsed = SystemClock.elapsedRealtime() - oldestPendingAtMs
                if (elapsed < ENCODER_STALL_MS) {
                    watchdog.postDelayed(this, ENCODER_STALL_MS - elapsed)
                    return
                }
                maybeRequestKeyFrame()
                val repeat = lastKeyFrame
                if (repeat != null && repeat !== lastStarvationRepeat) {
                    pendingRequests--
                    if (pendingRequests > 0) {
                        oldestPendingAtMs = SystemClock.elapsedRealtime()
                        watchdog.postDelayed(this, ENCODER_STALL_MS)
                    }
                    sendFrameLocked(stream, repeat)
                    lastStarvationRepeat = repeat
                    discardingUntilKeyframe = true
                    repeatsSent++
                } else if (pendingRequests > 0) {
                    // Keep nudging a stalled encoder until a fresh IDR arrives or requests clear.
                    oldestPendingAtMs = SystemClock.elapsedRealtime()
                    watchdog.postDelayed(this, ENCODER_STALL_MS)
                }
                Unit
            }
        }
    }

    /** Caller holds [frameLock]. Codec config always precedes the first frame. */
    private fun sendFrameLocked(stream: MirrorStream, frame: ByteArray): Boolean {
        if (pendingRequests == 0) {
            watchdog.removeCallbacks(starvationRunnable)
        }
        lastStarvationRepeat = null
        val cfg = codecConfig
        val includeConfig = !configSent && cfg != null
        val packet = if (includeConfig) {
            MirrorDataChannel.frame(cfg!!) + MirrorDataChannel.frame(frame)
        } else {
            MirrorDataChannel.frame(frame)
        }
        if (!stream.write(packet)) {
            PerfStats.mirrorFramesDropped++
            configSent = false
            waitingForKey = true
            discardingUntilKeyframe = true
            lastSentFrame = null
            lastKeyFrame = null
            lastStarvationRepeat = null
            pullQueue.clear()
            logger.log("USB stream rejected video packet (${packet.size}B); waiting for a fresh IDR")
            return false
        }
        if (includeConfig) configSent = true
        lastSentFrame = frame
        framesSent++
        if (framesSent <= 3 || framesSent % 300 == 0L) logger.log("frame sent #$framesSent (${frame.size} bytes)")
        return true
    }

    private var discardingUntilKeyframe = false

    private fun onEncodedFrame(generation: Long, data: ByteArray, isConfig: Boolean, isKey: Boolean) {
        if (released || generation != encoderGeneration || videoSourceMode != VideoSourceMode.ENCODER) return
        if (!isConfig) PerfStats.recordMirrorFrame(data.size)
        deliverVideoFrame(data, isConfig, isKey, isPassthrough = false)
    }

    private fun onAaPassthroughFrame(isConfig: Boolean, nal: ByteArray, isKey: Boolean) {
        if (videoSourceMode != VideoSourceMode.AA_PASSTHROUGH) return
        val guard = HeadUnitVideoGuard.validateFrame(nal, isConfig)
        if (!guard.ok) {
            logger.log("HeadUnitVideoGuard rejected passthrough frame (${guard.reason}) -> switching to safe ENCODER")
            passthroughBlacklistedForSession = true
            aaWatchdog.post {
                if (!released && videoSourceMode == VideoSourceMode.AA_PASSTHROUGH) {
                    switchToEncoderMode(keepProbe = true, showHome = false)
                }
            }
            return
        }
        if (!isConfig) {
            if (passthroughFirstFrameAtMs == 0L) {
                passthroughFirstFrameAtMs = SystemClock.elapsedRealtime()
            }
            PerfStats.recordAaFrame(nal.size)
            PerfStats.recordMirrorFrame(nal.size)
            aaWatchdog.removeCallbacks(coldStartFallbackRunnable)
        }
        deliverVideoFrame(nal, isConfig, isKey, isPassthrough = true)
    }

    private fun deliverVideoFrame(data: ByteArray, isConfig: Boolean, isKey: Boolean, isPassthrough: Boolean) {
        val expectedMode = if (isPassthrough) VideoSourceMode.AA_PASSTHROUGH else VideoSourceMode.ENCODER
        val pull = (config?.wantFps ?: 0) <= 0
        var armRuleB = false
        var cancelRuleB = false
        synchronized(frameLock) {
            if (videoSourceMode != expectedMode) return
            framesEncoded++
            if (framesEncoded <= 2) {
                logger.log("video output (passthrough=$isPassthrough) #$framesEncoded config=$isConfig key=$isKey ${data.size} bytes")
            }
            if (isConfig) {
                codecConfig = data
                configSent = false
                waitingForKey = true
                discardingUntilKeyframe = true
                lastSentFrame = null
                lastKeyFrame = null
                lastStarvationRepeat = null
                pullQueue.clear()
                if (isPassthrough && dataStream != null && framesSent > 0L) armRuleB = true
                return@synchronized
            }
            if (isKey) {
                lastKeyFrame = data
                discardingUntilKeyframe = false
                if (isPassthrough) cancelRuleB = true
            } else if (discardingUntilKeyframe) {
                return
            }
            val stream = dataStream ?: return
            if (waitingForKey) {
                if (!isKey) {
                    if (!isPassthrough) encoder?.requestKeyFrame()
                    return
                }
                waitingForKey = false
                if (isPassthrough) cancelRuleB = true
            }
            if (pull) {
                if (pendingRequests > 0) {
                    pendingRequests--
                    if (pendingRequests > 0) {
                        oldestPendingAtMs = SystemClock.elapsedRealtime()
                    }
                    if (!sendFrameLocked(stream, data)) {
                        if (isPassthrough) {
                            armRuleB = true
                            cancelRuleB = false
                        } else {
                            encoder?.requestKeyFrame()
                        }
                    }
                } else {
                    if (isKey && pullQueue.size >= KEYFRAME_TRIM_THRESHOLD) {
                        PerfStats.mirrorFramesDropped += pullQueue.size
                        pullQueue.clear()
                        pullQueue.add(data)
                    } else if (pullQueue.size >= MAX_PULL_QUEUE) {
                        if (!isKey) {
                            PerfStats.mirrorFramesDropped += pullQueue.size + 1
                            pullQueue.clear()
                            discardingUntilKeyframe = true
                            // Do NOT arm Rule B while pendingRequests == 0 (car paused pulling frames,
                            // e.g. reverse camera/home menu). onFrameRequested() arms Rule B if the car
                            // resumes pulling before a natural IDR arrives.
                            if (!isPassthrough) encoder?.requestKeyFrame()
                        } else {
                            PerfStats.mirrorFramesDropped += pullQueue.size
                            pullQueue.clear()
                            pullQueue.add(data)
                        }
                    } else {
                        pullQueue.add(data)
                    }
                }
            } else {
                if (stream.backlogBytes() > MAX_PUSH_BACKLOG) {
                    if (!isKey) {
                        stream.clearBacklog()
                        discardingUntilKeyframe = true
                        if (!isPassthrough) encoder?.requestKeyFrame() else armRuleB = true
                    } else {
                        stream.clearBacklog()
                        if (!sendFrameLocked(stream, data)) {
                            if (isPassthrough) {
                                armRuleB = true
                                cancelRuleB = false
                            } else {
                                encoder?.requestKeyFrame()
                            }
                        }
                    }
                } else {
                    if (!sendFrameLocked(stream, data)) {
                        if (isPassthrough) {
                            armRuleB = true
                            cancelRuleB = false
                        } else {
                            encoder?.requestKeyFrame()
                        }
                    }
                }
            }
        }
        if (cancelRuleB) {
            aaWatchdog.removeCallbacks(passthroughIdrTimeoutRunnable)
        } else if (armRuleB) {
            activeAaProbe()?.requestKeyFrame()
            aaWatchdog.removeCallbacks(passthroughIdrTimeoutRunnable)
            aaWatchdog.postDelayed(passthroughIdrTimeoutRunnable, PASSTHROUGH_IDR_TIMEOUT_MS)
        }
    }

    companion object {
        private const val TAG = "CarSession"
        private const val DEFAULT_BITRATE = 3_000_000
        private const val KEYFRAME_TRIM_THRESHOLD = 12
        private const val MAX_PULL_QUEUE = 90
        private const val ENCODER_STALL_MS = 500L
        private const val MAX_PUSH_BACKLOG = 2 * 1024 * 1024
        private const val AA_WATCHDOG_CHECK_MS = 5_000L
        private const val AA_WATCHDOG_STALL_MS = 10_000L
        private const val AA_WATCHDOG_STARTUP_MS = 60_000L
        private const val AA_WATCHDOG_STALL_MAX_MS = 60_000L
        private const val AA_TEARDOWN_RESTART_DELAY_MS = 1_500L
        private const val AA_TEARDOWN_GRACE_WINDOW_MS = 2_500L
        private const val AA_SERVER_POLL_INTERVAL_MS = 150L
        private const val AA_SERVER_POLL_TIMEOUT_MS = 3_000L
        private const val AA_SERVER_RECOVERY_RETRY_MS = 7_000L
        private const val PASSTHROUGH_COLD_START_FALLBACK_MS = 6_000L
        private const val PASSTHROUGH_IDR_TIMEOUT_MS = 2_500L
        private const val PULL_MODE_FPS = 60
        private const val NOTIFICATION_ID_HU_SAFETY = 4
        private const val BITRATE_ADAPT_INTERVAL_MS = 2_000L
        private const val BITRATE_ADAPT_LOG_REPEAT_RATIO = 0.03f
        private const val DEBUG_TELEMETRY_INTERVAL_MS = 5_000L
        private const val WIFI_CONNECT_BACK_TIMEOUT_MS = 12_000L
        private const val WIFI_FAILED_HELLO_GRACE_MS = 2_000L

        // AA's head unit server never answers again after a connection we close, so probe by bind, not connect.
        internal fun isListening(port: Int): Boolean = runCatching {
            java.net.ServerSocket(port, 1, java.net.InetAddress.getByName("127.0.0.1")).close()
            false
        }.getOrElse { it is java.net.BindException }
    }
}
