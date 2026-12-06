package dev.aurolink.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import dev.aurolink.app.accessibility.HeadUnitServerAccessibilityService
import dev.aurolink.app.link.CarSession
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.IntentCompat
import dev.aurolink.app.MainActivity
import dev.aurolink.app.R
import dev.aurolink.app.connection.localizedName
import dev.aurolink.app.connection.ConnectionPhase
import dev.aurolink.app.connection.ConnectionRecoveryPolicy
import dev.aurolink.app.connection.ConnectionSnapshot
import dev.aurolink.app.connection.ConnectionStateHolder
import dev.aurolink.app.connection.TransportMode
import dev.aurolink.app.diagnostics.AdbHandshakeProbe
import dev.aurolink.app.diagnostics.DiagnosticLogger
import dev.aurolink.app.diagnostics.UsbSnifferDiagnostic
import dev.aurolink.app.settings.AppSettings
import dev.aurolink.app.wifi.WifiDirectConnector
import dev.aurolink.app.wifi.WifiReconnectPolicy
import java.net.InetAddress

/**
 * Keeps the USB link alive while the app is backgrounded (screen off is
 * expected and fine — see claude/roadmap.md; this does NOT force the screen
 * on, only holds a partial wake lock so the CPU doesn't doze mid-read).
 * Hosts the live [CarSession] and the optional USB diagnostic modes.
 */
class UsbLinkForegroundService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val serviceLogger by lazy { DiagnosticLogger(this, "service") }
    private val wifiLogger by lazy { DiagnosticLogger(this, "wifi") }
    private var wakeLock: PowerManager.WakeLock? = null
    private var sniffer: UsbSnifferDiagnostic? = null
    private var adbProbe: AdbHandshakeProbe? = null
    private var session: CarSession? = null
    private var wifiConnector: WifiDirectConnector? = null
    private var pendingProjection: Pair<Int, Intent>? = null
    private var pendingAccessory: UsbAccessory? = null
    private var detachStopRunnable: Runnable? = null
    // Confirmed from real logs (chatgpt-status.md "EIO" findings): the
    // Mirror transport dies with "read failed: EIO" after sustained use,
    // at a different request count every time -- not a fixed timeout or
    // counter, looks like CarbitLink itself dropping the link. Previously
    // this always fell straight to stopSelfCleanly(), which is the actual
    // mechanism behind the long-standing "have to manually toggle head
    // unit server" complaint. The accessory is usually still physically
    // attached when this happens (unlike a real unplug, which the
    // detachReceiver below already handles separately with its own grace
    // period) -- reusing the already-granted [pendingAccessory] avoids
    // re-triggering Android's accessory chooser. Retry ownership stays in the
    // session callback, not in synchronous error-state notification listeners.
    // Capped and backed off so a permanently-dead link still gives
    // up instead of retrying forever.
    private data class WifiSessionRequest(
        val targetName: String?,
        val targetAddress: String?,
        val targetSn: String?,
        val fromQr: Boolean,
    )

    private var transportReconnectAttempts = 0
    private var transportReconnectRunnable: Runnable? = null
    private var activeWifiRequest: WifiSessionRequest? = null
    private var wifiReconnectAttempts = 0
    private var wifiReconnectRunnable: Runnable? = null
    private var stopping = false

    private val stateListener: (ConnectionSnapshot) -> Unit = { snapshot ->
        val apply = {
            if (!stopping) {
                updateNotification(snapshot)
                if (snapshot.phase == ConnectionPhase.STREAMING) {
                    transportReconnectAttempts = 0
                    wifiReconnectAttempts = 0
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            apply()
        } else {
            handler.post(apply)
        }
    }

    // Shouldn't keep running (and showing a notification) indefinitely once
    // actually unplugged from the car -- 30s grace in case it's a brief
    // reseat, then quietly stop: no lingering service, no lingering AA
    // reconnect loop, notification gone.
    private val detachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (ConnectionStateHolder.snapshot.transportMode == TransportMode.WIFI) {
                serviceLogger.log("USB_ACCESSORY_DETACHED ignored during active Wi-Fi session")
                return
            }
            Log.i(TAG, "USB_ACCESSORY_DETACHED -- stopping in 30s unless reattached")
            serviceLogger.log("USB_ACCESSORY_DETACHED -- stopping in 30s unless reattached")
            detachStopRunnable?.let { handler.removeCallbacks(it) }
            val runnable = Runnable {
                detachStopRunnable = null
                Log.i(TAG, "detachStopRunnable: still unplugged after 30s, stopping")
                stopping = true
                stopSelfCleanly(resetToDisconnected = true)
            }
            detachStopRunnable = runnable
            handler.postDelayed(runnable, 30_000L)
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(dev.aurolink.app.RussianLocale.wrap(newBase))
    }

    override fun onCreate() {
        super.onCreate()
        dev.aurolink.app.RussianLocale.applyToResources(this)
        createNotificationChannel()
        ConnectionStateHolder.addListener(stateListener)
        val filter = IntentFilter(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(detachReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(detachReceiver, filter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "onStartCommand: action=${intent?.action}")
        serviceLogger.log("onStartCommand: action=${intent?.action}")
        when (intent?.action) {
            ACTION_START_SNIFFER -> handleStart(intent) { accessory -> beginSniffing(accessory) }
            ACTION_START_ADB_PROBE -> handleStart(intent) { accessory -> beginAdbProbe(accessory) }
            ACTION_START_SESSION -> handleStart(intent) { accessory -> beginSession(accessory) }
            ACTION_START_WIFI_SESSION -> handleStartWifi(intent)
            ACTION_PROJECTION_GRANTED -> onProjectionGranted(intent)
            ACTION_PROJECTION_DENIED -> {
                cancelCaptureNotification()
                session?.cancelMirrorRequest()
            }
            ACTION_STOP -> {
                Log.i(TAG, "onStartCommand: ACTION_STOP")
                serviceLogger.log("ACTION_STOP requested by user")
                stopping = true
                stopSelfCleanly(resetToDisconnected = true, removeWifiGroup = true)
            }
        }
        return START_NOT_STICKY
    }

    private fun handleStart(intent: Intent, begin: (UsbAccessory) -> Unit) {
        val accessory = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
        if (accessory == null) {
            Log.w(TAG, "handleStart: ${intent.action} with no EXTRA_ACCESSORY")
            serviceLogger.log("handleStart: ${intent.action} missing EXTRA_ACCESSORY")
            if (session == null && sniffer == null && adbProbe == null && wifiConnector == null) {
                runCatching { startForegroundWithMic() }
                stopSelfCleanly()
            }
            return
        }
        Log.i(TAG, "handleStart: ${intent.action} with accessory=${accessory.manufacturer}/${accessory.model}")
        serviceLogger.log("handleStart: ${intent.action} accessory=${accessory.manufacturer}/${accessory.model}")
        cancelWifiReconnect()
        activeWifiRequest = null
        wifiConnector?.stop(removeGroup = true)
        wifiConnector = null
        detachStopRunnable?.let { handler.removeCallbacks(it) }
        detachStopRunnable = null
        transportReconnectRunnable?.let { handler.removeCallbacks(it) }
        transportReconnectRunnable = null
        transportReconnectAttempts = 0
        stopping = false
        ConnectionStateHolder.update {
            it.copy(
                transportMode = TransportMode.USB,
                accessoryManufacturer = accessory.manufacturer,
                accessoryModel = accessory.model,
                lastError = null,
                statusDetail = null,
            )
        }
        val started = try {
            startForegroundWithMic()
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "startForeground(connectedDevice) refused -- accessory permission likely lapsed", e)
            serviceLogger.log("startForeground refused (USB): ${e.message}")
            ConnectionStateHolder.update {
                it.copy(
                    phase = ConnectionPhase.ERROR,
                    transportMode = TransportMode.USB,
                    lastError = "No USB accessory permission",
                    statusDetail = null,
                )
            }
            stopSelf()
            false
        } catch (e: IllegalStateException) {
            Log.w(TAG, "startForeground(connectedDevice) not allowed in current app state", e)
            serviceLogger.log("startForeground blocked (USB): ${e.message}")
            ConnectionStateHolder.update {
                it.copy(
                    phase = ConnectionPhase.ERROR,
                    transportMode = TransportMode.USB,
                    lastError = "Foreground service start blocked",
                    statusDetail = null,
                )
            }
            stopSelf()
            false
        }
        if (started) {
            pendingAccessory = accessory
            acquireWakeLock()
            begin(accessory)
        }
    }

    private fun handleStartWifi(intent: Intent) {
        val targetName = intent.getStringExtra(EXTRA_WIFI_TARGET_NAME)?.trim()?.takeIf { it.isNotEmpty() }
        val explicitAddress = intent.getStringExtra(EXTRA_WIFI_TARGET_ADDRESS)?.trim()?.takeIf { it.isNotEmpty() }
        val targetSn = intent.getStringExtra(EXTRA_WIFI_TARGET_SN)?.trim()?.takeIf { it.isNotEmpty() }
        val rawQr = intent.getStringExtra(EXTRA_WIFI_RAW_QR)
        val isNewQrScan = !rawQr.isNullOrBlank()
        // Never reuse a previous car's MAC address when scanning a brand-new QR code.
        val savedName = AppSettings.lastWifiCarName(this)
        val sameSavedCar = targetName == null || targetName.equals(savedName, ignoreCase = true)
        val targetAddress = explicitAddress ?: if (!isNewQrScan && sameSavedCar) {
            AppSettings.lastWifiCarAddress(this)
        } else {
            null
        }
        val rememberedIp = if (sameSavedCar) AppSettings.lastWifiCarIp(this) else null
        serviceLogger.log(
            "handleStartWifi: targetName='${targetName ?: "*"}' addr='${targetAddress ?: "-"}' " +
                "ip='${rememberedIp ?: "-"}' sn='${targetSn ?: "-"}' fromQr=$isNewQrScan " +
                dev.aurolink.app.wifi.WifiNetworkDiagnostics.summarizeActiveNetworks(this),
        )
        if (!rawQr.isNullOrBlank()) {
            wifiLogger.log("QR payload: ${dev.aurolink.app.wifi.CarbitQrParser.sanitizeForLog(rawQr)}")
        }

        detachStopRunnable?.let { handler.removeCallbacks(it) }
        detachStopRunnable = null
        transportReconnectRunnable?.let { handler.removeCallbacks(it) }
        transportReconnectRunnable = null
        transportReconnectAttempts = 0
        cancelWifiReconnect()
        pendingAccessory = null
        stopping = false

        val started = try {
            startForegroundWithMic()
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "startForeground(connectedDevice) refused for Wi-Fi", e)
            serviceLogger.log("startForeground refused (Wi-Fi): ${e.message}")
            ConnectionStateHolder.update {
                it.copy(
                    phase = ConnectionPhase.ERROR,
                    transportMode = TransportMode.WIFI,
                    lastError = "Не удалось запустить фоновую службу Wi-Fi",
                    statusDetail = null,
                )
            }
            stopSelf()
            false
        } catch (e: IllegalStateException) {
            Log.w(TAG, "startForeground(connectedDevice) not allowed for Wi-Fi", e)
            serviceLogger.log("startForeground blocked (Wi-Fi): ${e.message}")
            ConnectionStateHolder.update {
                it.copy(
                    phase = ConnectionPhase.ERROR,
                    transportMode = TransportMode.WIFI,
                    lastError = "Фоновый запуск Wi-Fi заблокирован системой",
                    statusDetail = null,
                )
            }
            stopSelf()
            false
        }
        if (!started) return

        sniffer?.stop()
        sniffer = null
        adbProbe?.stop()
        adbProbe = null
        session?.stop()
        session = null
        wifiConnector?.stop(removeGroup = false)
        wifiConnector = null
        acquireWakeLock()

        val request = WifiSessionRequest(
            targetName = targetName,
            targetAddress = targetAddress,
            targetSn = targetSn,
            fromQr = isNewQrScan,
        )
        activeWifiRequest = request
        startWifiConnector(request, attempt = 0)
    }

    private fun startWifiConnector(request: WifiSessionRequest, attempt: Int) {
        val savedName = AppSettings.lastWifiCarName(this)
        val sameSavedCar = request.targetName == null || request.targetName.equals(savedName, ignoreCase = true)
        val rememberedIp = if (sameSavedCar) AppSettings.lastWifiCarIp(this) else null
        val rememberedAddr = request.targetAddress ?: if (!request.fromQr && sameSavedCar) {
            AppSettings.lastWifiCarAddress(this)
        } else {
            null
        }
        val initialDetail = when {
            attempt > 0 -> "Переподключение по Wi-Fi (попытка $attempt)…"
            request.targetName != null -> "Поиск ${request.targetName} по Wi-Fi…"
            else -> "Поиск автомобиля по Wi-Fi…"
        }
        ConnectionStateHolder.update {
            it.copy(
                phase = ConnectionPhase.RECONNECTING,
                transportMode = TransportMode.WIFI,
                accessoryManufacturer = "Wi-Fi",
                accessoryModel = request.targetName ?: "CarbitLink",
                lastError = null,
                reconnectAttempts = attempt,
                statusDetail = initialDetail,
            )
        }

        val connector = WifiDirectConnector(
            context = this,
            targetName = request.targetName,
            rememberedAddress = rememberedAddr,
            logger = wifiLogger,
            listener = object : WifiDirectConnector.Listener {
                override fun onStatusUpdate(detail: String) {
                    if (stopping) return
                    ConnectionStateHolder.update { it.copy(statusDetail = detail) }
                }

                override fun onPeerConnected(peerName: String, peerAddress: String?) {
                    AppSettings.saveLastWifiCar(this@UsbLinkForegroundService, peerName, peerAddress)
                    activeWifiRequest = activeWifiRequest?.copy(
                        targetName = peerName,
                        targetAddress = peerAddress ?: activeWifiRequest?.targetAddress,
                    )
                }

                override fun onCarReachable(host: String, localAddress: InetAddress?, carName: String) {
                    if (stopping) return
                    AppSettings.saveLastWifiCar(this@UsbLinkForegroundService, carName, null)
                    activeWifiRequest = activeWifiRequest?.copy(targetName = carName)
                    beginWifiSession(host, localAddress, carName)
                }

                override fun onGroupLost() {
                    if (stopping) return
                    wifiLogger.log("Wi-Fi Direct group lost -- stopping Wi-Fi session")
                    if (session != null) {
                        session?.stop("Wi-Fi Direct group lost")
                    } else if (!scheduleWifiReconnect("Wi-Fi Direct group lost", groupLost = true)) {
                        stopSelfCleanly(resetToDisconnected = true, removeWifiGroup = false)
                    }
                }

                override fun onFailed(reason: String) {
                    if (stopping) return
                    wifiLogger.log("Wi-Fi Direct failed: $reason")
                    if (scheduleWifiReconnect(reason, groupLost = false)) return
                    val vpnActive = dev.aurolink.app.wifi.WifiNetworkDiagnostics.isVpnActive(this@UsbLinkForegroundService)
                    val displayError = if (WifiReconnectPolicy.isLikelyVpnBlocked(reason, vpnActive)) {
                        dev.aurolink.app.wifi.WifiNetworkDiagnostics.vpnBlockedWifiErrorMessage()
                    } else {
                        reason
                    }
                    ConnectionStateHolder.update {
                        it.copy(
                            phase = ConnectionPhase.ERROR,
                            transportMode = TransportMode.WIFI,
                            lastError = displayError,
                            statusDetail = null,
                        )
                    }
                    stopSelfCleanly(resetToDisconnected = false, removeWifiGroup = true)
                }
            },
            rememberedIp = rememberedIp,
        )
        wifiConnector = connector
        if (!connector.start()) {
            if (wifiConnector === connector) wifiConnector = null
        }
    }

    private fun scheduleWifiReconnect(reason: String, groupLost: Boolean = false): Boolean {
        val request = activeWifiRequest
        val vpnActive = dev.aurolink.app.wifi.WifiNetworkDiagnostics.isVpnActive(this)
        if (!WifiReconnectPolicy.shouldReconnect(
                reason = reason,
                stopping = stopping,
                hasTarget = request != null,
                attemptSoFar = wifiReconnectAttempts,
                groupLost = groupLost,
                vpnActive = vpnActive,
            )
        ) {
            return false
        }
        val nextAttempt = ++wifiReconnectAttempts
        val delayMs = WifiReconnectPolicy.backoffDelayMs(nextAttempt)
        serviceLogger.log("scheduleWifiReconnect: attempt=$nextAttempt/${WifiReconnectPolicy.MAX_ATTEMPTS} in ${delayMs}ms (reason=$reason)")
        wifiConnector?.stop(removeGroup = !groupLost)
        wifiConnector = null
        session?.stop()
        session = null
        wifiReconnectRunnable?.let { handler.removeCallbacks(it) }
        ConnectionStateHolder.update {
            it.copy(
                phase = ConnectionPhase.RECONNECTING,
                transportMode = TransportMode.WIFI,
                reconnectAttempts = nextAttempt,
                lastError = null,
                statusDetail = "Переподключение по Wi-Fi (попытка $nextAttempt)…",
            )
        }
        val runnable = Runnable {
            wifiReconnectRunnable = null
            val currentRequest = activeWifiRequest
            if (!stopping && currentRequest != null) {
                startWifiConnector(currentRequest, attempt = nextAttempt)
            }
        }
        wifiReconnectRunnable = runnable
        handler.postDelayed(runnable, delayMs)
        return true
    }

    private fun cancelWifiReconnect() {
        wifiReconnectRunnable?.let { handler.removeCallbacks(it) }
        wifiReconnectRunnable = null
        wifiReconnectAttempts = 0
    }

    private fun beginWifiSession(host: String, localAddress: InetAddress?, carName: String) {
        serviceLogger.log("beginWifiSession: host=$host local=${localAddress?.hostAddress} car='$carName'")
        session?.stop()
        lateinit var s: CarSession
        s = CarSession(
            context = this,
            accessory = null,
            phone = phoneActions,
            wifiTarget = CarSession.WifiTarget(host, localAddress, carName),
            onWifiConfirmed = { confirmedName, confirmedHost ->
                AppSettings.saveLastWifiCarIp(this@UsbLinkForegroundService, confirmedName, confirmedHost)
            },
            onEnded = { reason ->
                handler.post {
                    if (session !== s) return@post
                    Log.i(TAG, "Wi-Fi session ended: $reason")
                    serviceLogger.log("Wi-Fi session ended: $reason")
                    session = null
                    if (WifiReconnectPolicy.shouldClearCachedIp(reason)) {
                        AppSettings.clearLastWifiCarIp(this@UsbLinkForegroundService)
                    }
                    if (!scheduleWifiReconnect(reason, groupLost = reason == "Wi-Fi Direct group lost")) {
                        val vpnActive = dev.aurolink.app.wifi.WifiNetworkDiagnostics.isVpnActive(this@UsbLinkForegroundService)
                        if (WifiReconnectPolicy.isLikelyVpnBlocked(reason, vpnActive)) {
                            ConnectionStateHolder.update {
                                it.copy(
                                    phase = ConnectionPhase.ERROR,
                                    transportMode = TransportMode.WIFI,
                                    lastError = dev.aurolink.app.wifi.WifiNetworkDiagnostics.vpnBlockedWifiErrorMessage(),
                                    statusDetail = null,
                                )
                            }
                        }
                        stopSelfCleanly(resetToDisconnected = reason == "stopped by user", removeWifiGroup = true)
                    }
                }
            },
        )
        session = s
        if (!s.start()) {
            s.stop()
            session = null
            ConnectionStateHolder.update {
                it.copy(
                    phase = ConnectionPhase.ERROR,
                    transportMode = TransportMode.WIFI,
                    lastError = "Не удалось открыть Wi-Fi TCP порты",
                    statusDetail = null,
                )
            }
            stopSelfCleanly(resetToDisconnected = false, removeWifiGroup = true)
        }
    }

    private fun beginSniffing(accessory: UsbAccessory) {
        Log.i(TAG, "beginSniffing: ${accessory.manufacturer}/${accessory.model}")
        session?.stop()
        session = null
        adbProbe?.stop()
        adbProbe = null
        sniffer?.stop()
        sniffer = null
        val s = UsbSnifferDiagnostic(this)
        sniffer = s
        s.start(accessory)
    }

    private fun beginAdbProbe(accessory: UsbAccessory) {
        Log.i(TAG, "beginAdbProbe: ${accessory.manufacturer}/${accessory.model}")
        session?.stop()
        session = null
        sniffer?.stop()
        sniffer = null
        adbProbe?.stop()
        adbProbe = null
        val p = AdbHandshakeProbe(this)
        adbProbe = p
        p.start(accessory)
    }

    private fun beginSession(accessory: UsbAccessory) {
        val usbManager = runCatching { getSystemService(UsbManager::class.java) }.getOrNull()
        val liveAccessory = runCatching { usbManager?.accessoryList?.firstOrNull() }.getOrNull()
        // If an accessory is physically attached right now but Android revoked one-time USB permission
        // (user chose "Just once" instead of "Always"), background retries will only fail with
        // SecurityException for 60s and block MainActivity from reconnecting. Stop cleanly right away
        // so the user can accept Android's USB prompt or tap "Connect USB".
        if (liveAccessory != null && usbManager?.hasPermission(liveAccessory) == false) {
            Log.w(
                TAG,
                "beginSession: no USB permission for attached ${liveAccessory.manufacturer}/${liveAccessory.model} -- stopping reconnect cleanly",
            )
            serviceLogger.log("beginSession: no USB permission for attached ${liveAccessory.manufacturer}/${liveAccessory.model} -- stopping cleanly")
            stopSelfCleanly(resetToDisconnected = true)
            return
        }
        val targetAccessory = liveAccessory ?: accessory
        pendingAccessory = targetAccessory
        Log.i(TAG, "beginSession: ${targetAccessory.manufacturer}/${targetAccessory.model}")
        serviceLogger.log("beginSession: target=${targetAccessory.manufacturer}/${targetAccessory.model} live=${liveAccessory != null}")
        sniffer?.stop()
        sniffer = null
        adbProbe?.stop()
        adbProbe = null
        session?.stop()
        lateinit var s: CarSession
        s = CarSession(this, targetAccessory, phoneActions) { reason ->
            handler.post {
                if (session !== s) return@post
                Log.i(TAG, "session ended: $reason")
                session = null
                if (ConnectionRecoveryPolicy.shouldReconnect(
                        reason = reason,
                        stopping = stopping,
                        hasAccessory = pendingAccessory != null,
                        enabled = dev.aurolink.app.settings.AppSettings.autoReconnectUsb(this@UsbLinkForegroundService),
                    )
                ) {
                    scheduleTransportReconnect()
                } else {
                    stopSelfCleanly()
                }
            }
        }
        session = s
        if (!s.start()) {
            s.stop()
            session = null
            val reason = "openAccessory() returned null"
            ConnectionStateHolder.update {
                it.copy(
                    phase = ConnectionPhase.ERROR,
                    transportMode = TransportMode.USB,
                    lastError = reason,
                    statusDetail = null,
                )
            }
            if (ConnectionRecoveryPolicy.shouldReconnect(
                    reason = reason,
                    stopping = stopping,
                    hasAccessory = pendingAccessory != null,
                    enabled = dev.aurolink.app.settings.AppSettings.autoReconnectUsb(this),
                )
            ) {
                scheduleTransportReconnect()
            } else {
                stopSelfCleanly()
            }
            return
        }
        pendingProjection?.let { (code, data) ->
            pendingProjection = null
            applyProjection(code, data)
        }
    }

    private fun onProjectionGranted(@Suppress("UNUSED_PARAMETER") intent: Intent) {
        cancelCaptureNotification()
        session?.cancelMirrorRequest()
        if (session == null && sniffer == null && adbProbe == null) {
            runCatching { startForegroundWithMic() }
            stopSelfCleanly()
        }
    }

    private fun startForegroundWithMic(
        baseTypes: Int = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
    ) {
        val notification = buildNotification(ConnectionStateHolder.snapshot)
        val micGranted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (micGranted) {
            try {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    baseTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
                return
            } catch (e: SecurityException) {
                Log.w(TAG, "startForeground with microphone refused -- retrying without microphone", e)
            } catch (e: IllegalStateException) {
                // Android 14+ ForegroundServiceStartNotAllowedException extends IllegalStateException
                // when MICROPHONE while-in-use FGS is started from background.
                Log.w(TAG, "startForeground with microphone not allowed -- retrying without microphone", e)
            }
        }
        startForeground(NOTIFICATION_ID, notification, baseTypes)
    }

    private fun applyProjection(@Suppress("UNUSED_PARAMETER") code: Int, @Suppress("UNUSED_PARAMETER") data: Intent) {
        // Screen capture (MediaProjection) was intentionally removed to keep permissions minimal.
        session?.cancelMirrorRequest()
    }

    private fun cancelCaptureNotification() {
        getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID_CAPTURE)
    }

    private val phoneActions = object : CarSession.PhoneActions {
        override fun back() {
            HeadUnitServerAccessibilityService.instance?.backOnPhone()
                ?: Log.w(TAG, "back ignored: accessibility service off")
        }

        override fun requestScreenCapture() {
            session?.cancelMirrorRequest()
        }
    }

    override fun onDestroy() {
        cancelCaptureNotification()
        stopping = true
        transportReconnectRunnable?.let { handler.removeCallbacks(it) }
        transportReconnectRunnable = null
        cancelWifiReconnect()
        activeWifiRequest = null
        wifiConnector?.stop(removeGroup = false)
        wifiConnector = null
        session?.stop()
        session = null
        ConnectionStateHolder.removeListener(stateListener)
        detachStopRunnable?.let { handler.removeCallbacks(it) }
        detachStopRunnable = null
        runCatching { unregisterReceiver(detachReceiver) }
        sniffer?.stop()
        adbProbe?.stop()
        releaseWakeLock()
        super.onDestroy()
    }

    /**
     * There was never a "Disconnect"/"Exit" control anywhere in the app --
     * the only user-facing way to end a session was unplugging the USB
     * cable (which the detach receiver above deliberately waits 30s on, in
     * case it's a brief reseat). Swiping CarAALink away from recents does
     * NOT call onDestroy() on its own -- without overriding this, the
     * foreground service (and the whole USB/AA session underneath it) just
     * keeps running invisibly in the background. That's "CarAALink won't
     * close cleanly": swiping it away looks like closing it, but the stale
     * session stays alive and wedged, which is exactly the kind of state
     * that then needs the head-unit-server toggle to actually break.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.i(TAG, "onTaskRemoved: app swiped away -- stopping session")
        serviceLogger.log("onTaskRemoved: app swiped away -- stopping session cleanly")
        stopping = true
        stopSelfCleanly(resetToDisconnected = true, removeWifiGroup = true)
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopDiagnosticOnError(snapshot: ConnectionSnapshot) {
        if (snapshot.phase != ConnectionPhase.ERROR) return
        if (ConnectionRecoveryPolicy.shouldStopDiagnosticOnError(
                hasSession = session != null,
                hasDiagnostic = sniffer != null || adbProbe != null,
            )
        ) {
            stopSelfCleanly()
        }
    }

    private fun scheduleTransportReconnect() {
        val accessory = pendingAccessory ?: return
        if (transportReconnectAttempts >= MAX_TRANSPORT_RECONNECT_ATTEMPTS) {
            val stillAttached = runCatching {
                getSystemService(UsbManager::class.java)?.accessoryList?.isNotEmpty() == true
            }.getOrDefault(false)
            Log.w(TAG, "scheduleTransportReconnect: giving up after $transportReconnectAttempts attempts (stillAttached=$stillAttached)")
            stopSelfCleanly(resetToDisconnected = !stillAttached)
            return
        }
        transportReconnectAttempts++
        ConnectionStateHolder.update {
            it.copy(
                phase = ConnectionPhase.RECONNECTING,
                transportMode = TransportMode.USB,
                reconnectAttempts = transportReconnectAttempts,
                statusDetail = null,
            )
        }
        val delayMs = (TRANSPORT_RECONNECT_BASE_DELAY_MS * (1L shl (transportReconnectAttempts - 1).coerceAtMost(4)))
            .coerceAtMost(TRANSPORT_RECONNECT_MAX_DELAY_MS)
        Log.i(TAG, "scheduleTransportReconnect: attempt $transportReconnectAttempts in ${delayMs}ms")
        val runnable = Runnable {
            transportReconnectRunnable = null
            if (!stopping) beginSession(pendingAccessory ?: accessory)
        }
        transportReconnectRunnable = runnable
        handler.postDelayed(runnable, delayMs)
    }

    private fun stopSelfCleanly(resetToDisconnected: Boolean = false, removeWifiGroup: Boolean = false) {
        cancelCaptureNotification()
        stopping = true
        transportReconnectRunnable?.let { handler.removeCallbacks(it) }
        transportReconnectRunnable = null
        cancelWifiReconnect()
        activeWifiRequest = null
        pendingProjection = null
        wifiConnector?.stop(removeGroup = removeWifiGroup)
        wifiConnector = null
        session?.stop()
        session = null
        sniffer?.stop()
        sniffer = null
        adbProbe?.stop()
        adbProbe = null
        if (resetToDisconnected) {
            ConnectionStateHolder.update {
                it.copy(phase = ConnectionPhase.DISCONNECTED, lastError = null, reconnectAttempts = 0, statusDetail = null)
            }
        }
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "aurolink:usb-link").apply {
            setReferenceCounted(false)
            acquire(/* no timeout — released explicitly on stop/destroy */)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.notification_usb_channel), NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun updateNotification(snapshot: ConnectionSnapshot) {
        stopDiagnosticOnError(snapshot)
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(snapshot))
    }

    private fun buildNotification(snapshot: ConnectionSnapshot): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, UsbLinkForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )

        val statusText = when (snapshot.phase) {
            ConnectionPhase.DISCONNECTED,
            ConnectionPhase.ATTACHED,
            ConnectionPhase.STREAMING -> snapshot.phase.localizedName(this).replaceFirstChar(Char::uppercase)
            ConnectionPhase.SNIFFING -> {
                val bytes = resources.getQuantityString(
                    R.plurals.connection_byte_count,
                    snapshot.bytesRead.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    snapshot.bytesRead,
                )
                getString(R.string.connection_usb_sniffer_bytes, bytes)
            }
            ConnectionPhase.RECONNECTING -> snapshot.statusDetail
                ?: getString(R.string.connection_reconnect_attempt, snapshot.reconnectAttempts)
            ConnectionPhase.ERROR -> getString(
                R.string.connection_error_detail,
                snapshot.lastError ?: getString(R.string.connection_unknown_error),
            )
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(statusText)
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(0, getString(R.string.action_stop), stopIntent)
            .build()
    }

    companion object {
        private const val TAG = "UsbLinkForegroundService"
        private const val CHANNEL_ID = "usb_link"
        private const val NOTIFICATION_ID = 1
        private const val NOTIFICATION_ID_CAPTURE = 2
        private const val MAX_TRANSPORT_RECONNECT_ATTEMPTS = 8
        private const val TRANSPORT_RECONNECT_BASE_DELAY_MS = 2_000L
        private const val TRANSPORT_RECONNECT_MAX_DELAY_MS = 10_000L

        const val ACTION_START_SNIFFER = "dev.aurolink.app.service.action.START_SNIFFER"
        const val ACTION_START_ADB_PROBE = "dev.aurolink.app.service.action.START_ADB_PROBE"
        const val ACTION_STOP = "dev.aurolink.app.service.action.STOP"
        const val ACTION_START_SESSION = "dev.aurolink.app.service.action.START_SESSION"
        const val ACTION_START_WIFI_SESSION = "dev.aurolink.app.service.action.START_WIFI_SESSION"
        const val ACTION_PROJECTION_GRANTED = "dev.aurolink.app.service.action.PROJECTION_GRANTED"
        const val ACTION_PROJECTION_DENIED = "dev.aurolink.app.service.action.PROJECTION_DENIED"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_WIFI_TARGET_NAME = "wifi_target_name"
        const val EXTRA_WIFI_TARGET_ADDRESS = "wifi_target_address"
        const val EXTRA_WIFI_TARGET_SN = "wifi_target_sn"
        const val EXTRA_WIFI_RAW_QR = "wifi_raw_qr"
    }
}
