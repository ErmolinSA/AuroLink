package dev.caraalink.service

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
import android.media.projection.MediaProjectionManager
import dev.caraalink.accessibility.HeadUnitServerAccessibilityService
import dev.caraalink.link.CarSession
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
import dev.caraalink.MainActivity
import dev.caraalink.R
import dev.caraalink.connection.localizedName
import dev.caraalink.connection.ConnectionPhase
import dev.caraalink.connection.ConnectionRecoveryPolicy
import dev.caraalink.connection.ConnectionSnapshot
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.diagnostics.AdbHandshakeProbe
import dev.caraalink.diagnostics.UsbSnifferDiagnostic

/**
 * Keeps the USB link alive while the app is backgrounded (screen off is
 * expected and fine — see claude/roadmap.md; this does NOT force the screen
 * on, only holds a partial wake lock so the CPU doesn't doze mid-read).
 * Hosts the live [CarSession] and the optional USB diagnostic modes.
 */
class UsbLinkForegroundService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var sniffer: UsbSnifferDiagnostic? = null
    private var adbProbe: AdbHandshakeProbe? = null
    private var session: CarSession? = null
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
    private var transportReconnectAttempts = 0
    private var transportReconnectRunnable: Runnable? = null
    private var stopping = false

    private val stateListener: (ConnectionSnapshot) -> Unit = { snapshot ->
        val apply = {
            if (!stopping) {
                updateNotification(snapshot)
                if (snapshot.phase == ConnectionPhase.STREAMING) transportReconnectAttempts = 0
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
            Log.i(TAG, "USB_ACCESSORY_DETACHED -- stopping in 30s unless reattached")
            detachStopRunnable?.let { handler.removeCallbacks(it) }
            val runnable = Runnable {
                Log.i(TAG, "detachStopRunnable: still unplugged after 30s, stopping")
                stopping = true
                stopSelfCleanly()
            }
            detachStopRunnable = runnable
            handler.postDelayed(runnable, 30_000L)
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(dev.caraalink.RussianLocale.wrap(newBase))
    }

    override fun onCreate() {
        super.onCreate()
        dev.caraalink.RussianLocale.applyToResources(this)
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
        when (intent?.action) {
            ACTION_START_SNIFFER -> handleStart(intent) { accessory -> beginSniffing(accessory) }
            ACTION_START_ADB_PROBE -> handleStart(intent) { accessory -> beginAdbProbe(accessory) }
            ACTION_START_SESSION -> handleStart(intent) { accessory -> beginSession(accessory) }
            ACTION_PROJECTION_GRANTED -> onProjectionGranted(intent)
            ACTION_PROJECTION_DENIED -> {
                cancelCaptureNotification()
                session?.cancelMirrorRequest()
            }
            ACTION_STOP -> {
                Log.i(TAG, "onStartCommand: ACTION_STOP")
                stopping = true
                stopSelfCleanly()
            }
        }
        return START_NOT_STICKY
    }

    private fun handleStart(intent: Intent, begin: (UsbAccessory) -> Unit) {
        val accessory = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
        if (accessory == null) {
            Log.w(TAG, "handleStart: ${intent.action} with no EXTRA_ACCESSORY")
            if (session == null && sniffer == null && adbProbe == null) {
                runCatching { startForegroundWithMic() }
                stopSelfCleanly()
            }
            return
        }
        Log.i(TAG, "handleStart: ${intent.action} with accessory=${accessory.manufacturer}/${accessory.model}")
        detachStopRunnable?.let { handler.removeCallbacks(it) }
        detachStopRunnable = null
        transportReconnectRunnable?.let { handler.removeCallbacks(it) }
        transportReconnectRunnable = null
        transportReconnectAttempts = 0
        stopping = false
        val started = try {
            startForegroundWithMic()
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "startForeground(connectedDevice) refused -- accessory permission likely lapsed", e)
            ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.ERROR, lastError = "No USB accessory permission") }
            stopSelf()
            false
        } catch (e: IllegalStateException) {
            Log.w(TAG, "startForeground(connectedDevice) not allowed in current app state", e)
            ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.ERROR, lastError = "Foreground service start blocked") }
            stopSelf()
            false
        }
        if (started) {
            pendingAccessory = accessory
            acquireWakeLock()
            begin(accessory)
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
        Log.i(TAG, "beginSession: ${accessory.manufacturer}/${accessory.model}")
        sniffer?.stop()
        sniffer = null
        adbProbe?.stop()
        adbProbe = null
        session?.stop()
        lateinit var s: CarSession
        s = CarSession(this, accessory, phoneActions) { reason ->
            handler.post {
                if (session !== s) return@post
                Log.i(TAG, "session ended: $reason")
                session = null
                if (ConnectionRecoveryPolicy.shouldReconnect(
                        reason = reason,
                        stopping = stopping,
                        hasAccessory = pendingAccessory != null,
                        enabled = dev.caraalink.settings.AppSettings.autoReconnectUsb(this@UsbLinkForegroundService),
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
            ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.ERROR, lastError = reason) }
            if (ConnectionRecoveryPolicy.shouldReconnect(
                    reason = reason,
                    stopping = stopping,
                    hasAccessory = pendingAccessory != null,
                    enabled = dev.caraalink.settings.AppSettings.autoReconnectUsb(this),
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

    private fun onProjectionGranted(intent: Intent) {
        cancelCaptureNotification()
        val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
        if (data == null) {
            if (session == null) {
                runCatching {
                    startForeground(
                        NOTIFICATION_ID,
                        buildNotification(ConnectionStateHolder.snapshot),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                    )
                }
                stopSelfCleanly()
            }
            return
        }
        if (session == null) {
            // Consent can arrive before the session's foreground start; hold it until then.
            pendingProjection = code to data
            runCatching {
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(ConnectionStateHolder.snapshot),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )
            }
            if (pendingAccessory == null) {
                stopSelfCleanly()
            }
            return
        }
        applyProjection(code, data)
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

    private fun applyProjection(code: Int, data: Intent) {
        try {
            // Android 14+: the foreground service must carry the mediaProjection type before getMediaProjection().
            startForegroundWithMic(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
            val projection = getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data)
            if (projection != null) session?.setProjection(projection)
        } catch (e: Exception) {
            Log.w(TAG, "applyProjection failed", e)
        }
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
            val ctx = this@UsbLinkForegroundService
            val intent = Intent(ctx, ProjectionRequestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { startActivity(intent) }.onFailure { Log.w(TAG, "requestScreenCapture failed", it) }
            // Android may silently block activity starts from the background; the notification always works.
            val manager = getSystemService(NotificationManager::class.java)
            manager.notify(NOTIFICATION_ID_CAPTURE, NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_slideshow)
                .setContentTitle(getString(R.string.notification_capture_title))
                .setContentText(getString(R.string.notification_capture_text))
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(PendingIntent.getActivity(ctx, 1, intent, PendingIntent.FLAG_IMMUTABLE))
                .build())
        }
    }

    override fun onDestroy() {
        cancelCaptureNotification()
        stopping = true
        transportReconnectRunnable?.let { handler.removeCallbacks(it) }
        transportReconnectRunnable = null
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
        stopping = true
        stopSelfCleanly()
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
            Log.w(TAG, "scheduleTransportReconnect: giving up after $transportReconnectAttempts attempts")
            stopSelfCleanly()
            return
        }
        transportReconnectAttempts++
        ConnectionStateHolder.update {
            it.copy(phase = ConnectionPhase.RECONNECTING, reconnectAttempts = transportReconnectAttempts)
        }
        val delayMs = TRANSPORT_RECONNECT_BASE_DELAY_MS * (1L shl (transportReconnectAttempts - 1))
        Log.i(TAG, "scheduleTransportReconnect: attempt $transportReconnectAttempts in ${delayMs}ms")
        val runnable = Runnable {
            transportReconnectRunnable = null
            if (!stopping) beginSession(accessory)
        }
        transportReconnectRunnable = runnable
        handler.postDelayed(runnable, delayMs)
    }

    private fun stopSelfCleanly() {
        cancelCaptureNotification()
        stopping = true
        transportReconnectRunnable?.let { handler.removeCallbacks(it) }
        transportReconnectRunnable = null
        pendingProjection = null
        session?.stop()
        session = null
        sniffer?.stop()
        sniffer = null
        adbProbe?.stop()
        adbProbe = null
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "caraalink:usb-link").apply {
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
            ConnectionPhase.RECONNECTING -> getString(R.string.connection_reconnect_attempt, snapshot.reconnectAttempts)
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
        private const val MAX_TRANSPORT_RECONNECT_ATTEMPTS = 4
        private const val TRANSPORT_RECONNECT_BASE_DELAY_MS = 2_000L

        const val ACTION_START_SNIFFER = "dev.caraalink.service.action.START_SNIFFER"
        const val ACTION_START_ADB_PROBE = "dev.caraalink.service.action.START_ADB_PROBE"
        const val ACTION_STOP = "dev.caraalink.service.action.STOP"
        const val ACTION_START_SESSION = "dev.caraalink.service.action.START_SESSION"
        const val ACTION_PROJECTION_GRANTED = "dev.caraalink.service.action.PROJECTION_GRANTED"
        const val ACTION_PROJECTION_DENIED = "dev.caraalink.service.action.PROJECTION_DENIED"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
    }
}
