package dev.aurolink.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.IntentCompat
import com.google.android.material.button.MaterialButton
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import dev.aurolink.app.aa.AaSessionProbe
import dev.aurolink.app.aa.AaTlsReceiver
import dev.aurolink.app.aa.AaVersionProbe
import dev.aurolink.app.accessibility.HeadUnitServerLauncher
import dev.aurolink.app.connection.ConnectionPhase
import dev.aurolink.app.connection.ConnectionSnapshot
import dev.aurolink.app.connection.ConnectionStateHolder
import dev.aurolink.app.connection.TransportMode
import dev.aurolink.app.diagnostics.DiagnosticLogger
import dev.aurolink.app.link.CarSession
import dev.aurolink.app.onboarding.OnboardingActivity
import dev.aurolink.app.service.UsbLinkForegroundService
import dev.aurolink.app.settings.AppSettings
import dev.aurolink.app.settings.SettingsActivity
import dev.aurolink.app.ui.ConnectionHubView
import dev.aurolink.app.wifi.CarbitQrParser
import dev.aurolink.app.wifi.WifiPermissions

/**
 * Entry point for USB attach intents and the universal OLED companion UI.
 * All streaming work runs inside [UsbLinkForegroundService], so the user can
 * minimize this screen or lock the phone while Android Auto stays active.
 */
class MainActivity : Activity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(RussianLocale.wrap(newBase))
        RussianLocale.applyToActivity(this)
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val PREF_ONBOARDING_SHOWN = "onboarding_shown"
        private const val ACTION_USB_PERMISSION_SUFFIX = ".USB_PERMISSION"
        private const val USB_RECONNECT_COOLDOWN_MS = 3_000L
        private const val USB_POLL_INTERVAL_MS = 2_000L
        private const val CTA_TRANSITION_GUARD_MS = 750L
        private const val REQ_WIFI_PERMISSION = 4201
    }

    private enum class PendingWifiAction { SCAN_QR, RECONNECT_SAVED }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val usbLogger by lazy { DiagnosticLogger(this, "usb-ui") }
    private var lastUsbStartAttemptMs = 0L
    private var usbPermissionReceiverRegistered = false
    private var lastObservedUsbSignature: String? = null
    private var awaitingUsbPermissionResult = false
    private var pendingWifiAction: PendingWifiAction? = null
    private var isActivityResumed = false
    private var wasActiveUi = false
    private var activeToIdleAtMs = 0L
    private var stopConfirmDialog: AlertDialog? = null

    private val usbPollRunnable = object : Runnable {
        override fun run() {
            if (!isActivityResumed || isDestroyed || isFinishing) return
            val phase = ConnectionStateHolder.snapshot.phase
            if (phase == ConnectionPhase.DISCONNECTED || phase == ConnectionPhase.ERROR) {
                observeUsbState("poll")
            }
            mainHandler.postDelayed(this, USB_POLL_INTERVAL_MS)
        }
    }

    private val postPermissionRetryRunnable = Runnable {
        if (!isDestroyed && !isFinishing && AppSettings.autoReconnectUsb(this)) {
            observeUsbState("post-perm")
            maybeConnectAttachedAccessory(requestPermissionIfNeeded = false, respectCooldown = false)
        }
    }

    private var connectionHubView: ConnectionHubView? = null
    private var statusTitleView: TextView? = null
    private var statusSubtitleView: TextView? = null
    private var debugHeaderBtn: FrameLayout? = null
    private var debugHeaderIcon: ImageView? = null
    private var serverRowStatus: TextView? = null
    private var btRowStatus: TextView? = null
    private var permsRowStatus: TextView? = null
    private var primaryCta: MaterialButton? = null
    private var secondaryCta: TextView? = null

    @Volatile private var serverListening: Boolean? = null

    private fun usbPermissionAction(): String = "$packageName$ACTION_USB_PERMISSION_SUFFIX"

    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != usbPermissionAction()) return
            val accessory = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
                ?: attachedAccessory()
            val usbManager = getSystemService(UsbManager::class.java)
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) ||
                (accessory != null && usbManager?.hasPermission(accessory) == true)
            Log.i(TAG, "usbPermissionReceiver: granted=$granted accessory=${accessory?.manufacturer}/${accessory?.model}")
            usbLogger.log("usbPermissionReceiver: granted=$granted accessory=${accessory?.manufacturer}/${accessory?.model}")
            awaitingUsbPermissionResult = false
            mainHandler.removeCallbacks(postPermissionRetryRunnable)
            if (granted && accessory != null) {
                startUsbSession(accessory)
            } else {
                updateConnectionUi(ConnectionStateHolder.snapshot)
            }
        }
    }

    private val stateListener: (ConnectionSnapshot) -> Unit = { snapshot ->
        mainHandler.post {
            if (!isDestroyed && !isFinishing) {
                updateConnectionUi(snapshot)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(TAG, "onCreate: launch intent action=${intent?.action} extras=${intent?.extras}")
        usbLogger.log("onCreate: action=${intent?.action} recreated=${savedInstanceState != null} phase=${ConnectionStateHolder.snapshot.phase}")
        registerUsbPermissionReceiver()
        dev.aurolink.app.diagnostics.CrashMarker.consumeLastCrash(this)?.let { summary ->
            Toast.makeText(this, getString(R.string.main_restarted_after_crash, summary), Toast.LENGTH_LONG).show()
        }
        render()
        maybeShowOnboarding()
        maybeAutoStartOnAttach(intent, recreated = savedInstanceState != null)
        maybeStartAaTls(intent)
        val updateDownloadPending = dev.aurolink.app.update.UpdateChecker.resumePendingDownload(this)
        if (!updateDownloadPending) {
            if (intent?.getBooleanExtra(dev.aurolink.app.update.UpdateChecker.EXTRA_CHECK_UPDATE, false) == true) {
                dev.aurolink.app.update.UpdateChecker.checkNow(this, manual = false)
            } else {
                dev.aurolink.app.update.UpdateChecker.checkIfDue(this)
            }
        }
    }

    override fun onDestroy() {
        stopConfirmDialog?.dismiss()
        stopConfirmDialog = null
        mainHandler.removeCallbacks(usbPollRunnable)
        mainHandler.removeCallbacks(postPermissionRetryRunnable)
        if (usbPermissionReceiverRegistered) {
            usbPermissionReceiverRegistered = false
            runCatching { unregisterReceiver(usbPermissionReceiver) }
        }
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        ConnectionStateHolder.addListener(stateListener)
    }

    override fun onStop() {
        ConnectionStateHolder.removeListener(stateListener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        isActivityResumed = true
        updateDebugButtonState()
        observeUsbState("resume")
        updateConnectionUi(ConnectionStateHolder.snapshot)
        refreshReadiness()
        if (AppSettings.autoReconnectUsb(this)) {
            maybeConnectAttachedAccessory(requestPermissionIfNeeded = false)
        }
        if (awaitingUsbPermissionResult) {
            awaitingUsbPermissionResult = false
            mainHandler.removeCallbacks(postPermissionRetryRunnable)
            mainHandler.postDelayed(postPermissionRetryRunnable, 350L)
            mainHandler.postDelayed(postPermissionRetryRunnable, 950L)
        }
        mainHandler.removeCallbacks(usbPollRunnable)
        mainHandler.postDelayed(usbPollRunnable, USB_POLL_INTERVAL_MS)
    }

    override fun onPause() {
        isActivityResumed = false
        mainHandler.removeCallbacks(usbPollRunnable)
        super.onPause()
    }

    private fun observeUsbState(source: String) {
        val usbManager = runCatching { getSystemService(UsbManager::class.java) }.getOrNull()
        val acc = runCatching { usbManager?.accessoryList?.firstOrNull() }.getOrNull()
        val hasPerm = acc != null && runCatching { usbManager?.hasPermission(acc) == true }.getOrDefault(false)
        val sig = if (acc != null) "${acc.manufacturer}/${acc.model}:perm=$hasPerm" else "none"
        if (sig != lastObservedUsbSignature) {
            lastObservedUsbSignature = sig
            usbLogger.log("usbState($source): $sig phase=${ConnectionStateHolder.snapshot.phase}")
            updateConnectionUi(ConnectionStateHolder.snapshot)
            if (source == "poll" && hasPerm && AppSettings.autoReconnectUsb(this)) {
                maybeConnectAttachedAccessory(requestPermissionIfNeeded = false)
            }
        }
    }

    private fun registerUsbPermissionReceiver() {
        if (usbPermissionReceiverRegistered) return
        val filter = IntentFilter(usbPermissionAction())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbPermissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(usbPermissionReceiver, filter)
        }
        usbPermissionReceiverRegistered = true
    }

    private fun attachedAccessory(): UsbAccessory? =
        runCatching { getSystemService(UsbManager::class.java)?.accessoryList?.firstOrNull() }.getOrNull()

    private fun startUsbSession(accessory: UsbAccessory) {
        lastUsbStartAttemptMs = SystemClock.elapsedRealtime()
        usbLogger.log("startUsbSession: ${accessory.manufacturer}/${accessory.model}")
        val serviceIntent = Intent(this, UsbLinkForegroundService::class.java)
            .setAction(UsbLinkForegroundService.ACTION_START_SESSION)
            .putExtra(UsbManager.EXTRA_ACCESSORY, accessory)
        runCatching { startForegroundService(serviceIntent) }
            .onFailure {
                Log.w(TAG, "startUsbSession: failed to start foreground service", it)
                usbLogger.log("startUsbSession failed: ${it.message}")
            }
    }

    internal fun maybeConnectAttachedAccessory(
        requestPermissionIfNeeded: Boolean,
        respectCooldown: Boolean = true,
    ): Boolean {
        val phase = ConnectionStateHolder.snapshot.phase
        if (phase != ConnectionPhase.DISCONNECTED && phase != ConnectionPhase.ERROR) return false
        val usbManager = getSystemService(UsbManager::class.java) ?: return false
        val accessory = attachedAccessory() ?: return false
        val now = SystemClock.elapsedRealtime()
        if (respectCooldown && lastUsbStartAttemptMs > 0L && now - lastUsbStartAttemptMs < USB_RECONNECT_COOLDOWN_MS) {
            return false
        }
        return if (usbManager.hasPermission(accessory)) {
            Log.i(TAG, "maybeConnectAttachedAccessory: reconnecting to attached ${accessory.manufacturer}/${accessory.model}")
            usbLogger.log("maybeConnectAttachedAccessory: hasPermission=true -> starting session")
            startUsbSession(accessory)
            true
        } else if (requestPermissionIfNeeded) {
            Log.i(TAG, "maybeConnectAttachedAccessory: requesting USB permission for ${accessory.manufacturer}/${accessory.model}")
            usbLogger.log("maybeConnectAttachedAccessory: requesting USB permission for ${accessory.manufacturer}/${accessory.model}")
            awaitingUsbPermissionResult = true
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(
                this,
                0,
                Intent(usbPermissionAction()).setPackage(packageName),
                flags,
            )
            usbManager.requestPermission(accessory, pi)
            true
        } else {
            false
        }
    }

    private fun startWifiQrFlow() {
        usbLogger.log("wifiQr: button tapped")
        if (!WifiPermissions.hasPermission(this)) {
            pendingWifiAction = PendingWifiAction.SCAN_QR
            val perms = WifiPermissions.requiredPermissions()
            usbLogger.log("wifiQr: requesting permissions ${perms.joinToString()}")
            requestPermissions(perms, REQ_WIFI_PERMISSION)
            return
        }
        if (!WifiPermissions.isWifiEnabled(this)) {
            usbLogger.log("wifiQr: Wi-Fi disabled")
            Toast.makeText(this, R.string.wifi_qr_wifi_off, Toast.LENGTH_LONG).show()
            return
        }
        confirmIfVpnActive { launchQrScanner() }
    }

    private fun startSavedWifiReconnect(savedName: String) {
        usbLogger.log("wifiReconnect: tapped for '$savedName'")
        if (!WifiPermissions.hasPermission(this)) {
            pendingWifiAction = PendingWifiAction.RECONNECT_SAVED
            requestPermissions(WifiPermissions.requiredPermissions(), REQ_WIFI_PERMISSION)
            return
        }
        if (!WifiPermissions.isWifiEnabled(this)) {
            Toast.makeText(this, R.string.wifi_qr_wifi_off, Toast.LENGTH_LONG).show()
            return
        }
        confirmIfVpnActive {
            startWifiSession(
                targetName = savedName,
                targetAddress = AppSettings.lastWifiCarAddress(this),
                targetSn = null,
                rawQr = null,
            )
        }
    }

    private fun confirmIfVpnActive(onContinue: () -> Unit) {
        if (!dev.aurolink.app.wifi.WifiNetworkDiagnostics.isVpnActive(this)) {
            onContinue()
            return
        }
        usbLogger.log("wifi: active VPN detected before Wi-Fi Direct start")
        if (isDestroyed || isFinishing) return
        AlertDialog.Builder(this)
            .setTitle(R.string.wifi_vpn_warning_title)
            .setMessage(R.string.wifi_vpn_warning_message)
            .setPositiveButton(R.string.wifi_vpn_open_settings) { _, _ ->
                runCatching { startActivity(Intent(Settings.ACTION_VPN_SETTINGS)) }
                    .onFailure {
                        runCatching { startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) }
                    }
            }
            .setNeutralButton(R.string.wifi_vpn_continue_anyway) { _, _ ->
                usbLogger.log("wifi: user chose to continue despite active VPN")
                onContinue()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun launchQrScanner() {
        val options = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .enableAutoZoom()
            .build()
        runCatching {
            GmsBarcodeScanning.getClient(this, options)
                .startScan()
                .addOnSuccessListener { barcode ->
                    handleScannedQr(barcode.rawValue)
                }
                .addOnCanceledListener {
                    usbLogger.log("wifiQr: scanner cancelled")
                }
                .addOnFailureListener { error ->
                    handleScannerFailure(error)
                }
        }.onFailure { error ->
            handleScannerFailure(error)
        }
    }

    internal fun handleScannedQr(rawValue: String?) {
        val parsed = CarbitQrParser.parse(rawValue)
        if (parsed == null) {
            usbLogger.log("wifiQr: invalid QR payload len=${rawValue?.length ?: 0}")
            Toast.makeText(this, R.string.wifi_qr_invalid, Toast.LENGTH_LONG).show()
            return
        }
        usbLogger.log(
            "wifiQr: parsed deviceName='${parsed.deviceName}' sn='${parsed.sessionSn ?: "-"}' " +
                "modelId='${parsed.modelId ?: "-"}' action=${parsed.action}",
        )
        AppSettings.saveLastWifiCar(this, parsed.deviceName, null)
        Toast.makeText(this, getString(R.string.wifi_qr_connecting_toast, parsed.deviceName), Toast.LENGTH_SHORT).show()
        startWifiSession(
            targetName = parsed.deviceName,
            targetAddress = null,
            targetSn = parsed.sessionSn,
            rawQr = CarbitQrParser.sanitizeForLog(parsed.rawValue),
        )
    }

    private fun handleScannerFailure(error: Throwable) {
        val msg = error.message ?: error.javaClass.simpleName
        usbLogger.log("wifiQr: scanner failed: $msg")
        if (isDestroyed || isFinishing) return
        AlertDialog.Builder(this)
            .setTitle(R.string.wifi_qr_scanner_fallback_title)
            .setMessage(getString(R.string.wifi_qr_scanner_fallback_message, msg))
            .setPositiveButton(R.string.wifi_qr_scanner_fallback_action) { _, _ ->
                startWifiSession(
                    targetName = AppSettings.lastWifiCarName(this),
                    targetAddress = AppSettings.lastWifiCarAddress(this),
                    targetSn = null,
                    rawQr = null,
                )
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun startWifiSession(
        targetName: String?,
        targetAddress: String?,
        targetSn: String?,
        rawQr: String?,
    ) {
        usbLogger.log("startWifiSession: name='${targetName ?: "*"}' addr='${targetAddress ?: "-"}'")
        val serviceIntent = Intent(this, UsbLinkForegroundService::class.java)
            .setAction(UsbLinkForegroundService.ACTION_START_WIFI_SESSION)
            .apply {
                if (!targetName.isNullOrBlank()) putExtra(UsbLinkForegroundService.EXTRA_WIFI_TARGET_NAME, targetName)
                if (!targetAddress.isNullOrBlank()) putExtra(UsbLinkForegroundService.EXTRA_WIFI_TARGET_ADDRESS, targetAddress)
                if (!targetSn.isNullOrBlank()) putExtra(UsbLinkForegroundService.EXTRA_WIFI_TARGET_SN, targetSn)
                if (!rawQr.isNullOrBlank()) putExtra(UsbLinkForegroundService.EXTRA_WIFI_RAW_QR, rawQr)
            }
        runCatching { startForegroundService(serviceIntent) }
            .onFailure {
                Log.w(TAG, "startWifiSession: failed to start foreground service", it)
                usbLogger.log("startWifiSession failed: ${it.message}")
            }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_WIFI_PERMISSION) return
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        val action = pendingWifiAction
        pendingWifiAction = null
        usbLogger.log("wifiQr: permission result granted=$granted pending=$action")
        if (!granted) {
            Toast.makeText(this, R.string.wifi_qr_permission_denied, Toast.LENGTH_LONG).show()
            return
        }
        when (action) {
            PendingWifiAction.SCAN_QR -> startWifiQrFlow()
            PendingWifiAction.RECONNECT_SAVED -> {
                AppSettings.lastWifiCarName(this)?.let { startSavedWifiReconnect(it) }
            }
            null -> Unit
        }
    }

    private fun maybeStartAaTls(intent: Intent?) {
        val probe = intent?.getStringExtra("aa_probe")
        if (probe != null) {
            if ((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
                when (probe) {
                    "stop" -> { AaVersionProbe.active?.stop(); AaSessionProbe.active?.stop() }
                    "session" -> if (AaSessionProbe.active == null) {
                        val cfg = AaSessionProbe.Config(
                            versionMajor = intent.getIntExtra("aa_vmajor", -1).takeIf { it >= 0 },
                            versionMinor = intent.getIntExtra("aa_vminor", -1).takeIf { it >= 0 },
                        )
                        AaSessionProbe(this, cfg).start()
                    }
                    else -> if (AaVersionProbe.active == null) AaVersionProbe(this).start()
                }
            }
            return
        }

        val op = intent?.getStringExtra("aa_tls") ?: return
        val debuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) {
            Log.w(TAG, "aa_tls='$op' ignored: not a debuggable build")
            return
        }

        if (op == "stop") {
            Log.i(TAG, "aa_tls: stopping receiver")
            AaTlsReceiver.active?.stop()
            Toast.makeText(this, R.string.main_tls_stopped, Toast.LENGTH_SHORT).show()
            return
        }

        if (AaTlsReceiver.active != null) {
            Log.w(TAG, "aa_tls: receiver already running, ignoring '$op'")
            Toast.makeText(this, R.string.main_tls_already_running, Toast.LENGTH_SHORT).show()
            return
        }

        val mode = when (intent.getStringExtra("aa_mode")?.lowercase()) {
            "listen" -> AaTlsReceiver.Mode.LISTEN
            else -> AaTlsReceiver.Mode.DIAL
        }
        val role = when (intent.getStringExtra("aa_role")?.lowercase()) {
            "server" -> AaTlsReceiver.TlsRole.SERVER
            "client" -> AaTlsReceiver.TlsRole.CLIENT
            else -> AaTlsReceiver.TlsRole.AUTO
        }
        val config = AaTlsReceiver.Config(
            mode = mode,
            host = intent.getStringExtra("aa_host") ?: "127.0.0.1",
            port = intent.getIntExtra("aa_port", 5277),
            tlsRole = role,
        )
        Log.i(TAG, "aa_tls: starting receiver $config")
        AaTlsReceiver(this, config).start()
        Toast.makeText(this, getString(R.string.main_tls_started, mode.name, role.name), Toast.LENGTH_SHORT).show()
    }

    /** Starts the car session only when the user chose the app for this USB attach. */
    private fun maybeAutoStartOnAttach(intent: Intent?, recreated: Boolean = false) {
        if (intent?.action != UsbManager.ACTION_USB_ACCESSORY_ATTACHED) return
        val fromHistory = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (recreated || fromHistory) {
            when (ConnectionStateHolder.snapshot.phase) {
                ConnectionPhase.ATTACHED,
                ConnectionPhase.SNIFFING,
                ConnectionPhase.STREAMING,
                ConnectionPhase.RECONNECTING -> {
                    Log.i(TAG, "maybeAutoStartOnAttach: ignoring redelivered attach with an active USB link")
                    return
                }
                else -> Unit
            }
        }
        @Suppress("DEPRECATION")
        val accessory = intent.getParcelableExtra<UsbAccessory>(UsbManager.EXTRA_ACCESSORY) ?: return
        Log.i(TAG, "maybeAutoStartOnAttach: launched via attach intent, starting car session")
        usbLogger.log("maybeAutoStartOnAttach: starting session for ${accessory.manufacturer}/${accessory.model}")
        startUsbSession(accessory)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        Log.i(TAG, "onNewIntent: action=${intent.action}")
        usbLogger.log("onNewIntent: action=${intent.action}")
        maybeAutoStartOnAttach(intent)
        maybeStartAaTls(intent)
        if (!dev.aurolink.app.update.UpdateChecker.resumePendingDownload(this) &&
            intent.getBooleanExtra(dev.aurolink.app.update.UpdateChecker.EXTRA_CHECK_UPDATE, false)
        ) {
            dev.aurolink.app.update.UpdateChecker.checkNow(this, manual = false)
        }
    }

    private fun maybeShowOnboarding(): Boolean {
        val prefs = getPreferences(MODE_PRIVATE)
        if (prefs.getBoolean(PREF_ONBOARDING_SHOWN, false)) return false
        prefs.edit().putBoolean(PREF_ONBOARDING_SHOWN, true).apply()
        startActivity(Intent(this, OnboardingActivity::class.java))
        return true
    }

    private fun render() {
        val oledBlack = Color.parseColor("#06080B")
        val cardColor = Color.parseColor("#11141A")
        val cardStroke = Color.parseColor("#1E242E")
        val textPrimary = Color.parseColor("#F5F7FA")
        val textSecondary = Color.parseColor("#8B96A5")
        val textMuted = Color.parseColor("#6E7887")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(oledBlack)
            setPadding(dp(22), dp(18), dp(22), dp(24))
        }

        // 1. Header: AuroLink + Android Auto · CarbitLink, with Logs & Settings circular buttons
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = -0.02f
            setTextColor(textPrimary)
        })
        titleCol.addView(TextView(this).apply {
            text = getString(R.string.main_brand_subtitle)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(textMuted)
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleCol)

        val debugBtn = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(10) }
            contentDescription = getString(R.string.debug_open_console_cd)
            isClickable = true
            isFocusable = true
            setOnClickListener { open(dev.aurolink.app.diagnostics.DeveloperToolsActivity::class.java) }
        }.also { debugHeaderBtn = it }
        debugHeaderIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_debug_logs)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
        }.also { debugBtn.addView(it) }
        header.addView(debugBtn)

        val settingsBtn = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(cardColor)
                setStroke(dp(1), cardStroke)
            }
            contentDescription = getString(R.string.tile_settings)
            isClickable = true
            isFocusable = true
            setOnClickListener { open(SettingsActivity::class.java) }
        }
        settingsBtn.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_tile_settings)
            setColorFilter(Color.parseColor("#C7CFD9"))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
        })
        header.addView(settingsBtn)
        root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 2. Universal OLED Connection Hub Card (Phone <-> Car with luminous ring)
        connectionHubView = ConnectionHubView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(206)).apply {
                topMargin = dp(20)
                bottomMargin = dp(22)
            }
        }.also { root.addView(it) }

        // 3. Live Status Title & Subtitle
        statusTitleView = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = -0.025f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }.also { root.addView(it) }

        statusSubtitleView = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextColor(textSecondary)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }.also { root.addView(it) }

        // 4. Readiness Card with pill badges
        val readinessCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(cardColor)
                setStroke(dp(1), cardStroke)
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(24)
            }
        }
        readinessCard.addView(TextView(this).apply {
            text = getString(R.string.main_readiness_title)
            isAllCaps = true
            letterSpacing = 0.08f
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(textMuted)
            setPadding(0, 0, 0, dp(6))
        })

        val (srvRow, srvStatus) = buildReadinessRow(getString(R.string.main_ready_server)) {
            HeadUnitServerLauncher.start(this)
            mainHandler.postDelayed({ refreshReadiness() }, 1_800L)
        }
        serverRowStatus = srvStatus
        readinessCard.addView(srvRow)
        readinessCard.addView(rowDivider())

        val (btRow, btStatus) = buildReadinessRow(getString(R.string.main_ready_bluetooth)) {
            runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        }
        btRowStatus = btStatus
        readinessCard.addView(btRow)
        readinessCard.addView(rowDivider())

        val (permRow, permStatus) = buildReadinessRow(getString(R.string.main_ready_permissions)) {
            open(OnboardingActivity::class.java)
        }
        permsRowStatus = permStatus
        readinessCard.addView(permRow)

        root.addView(readinessCard)

        // Flexible spacer pushes bottom action controls cleanly toward thumb zone
        root.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(20), 1f)
        })

        // 5. High-contrast warm-white pill CTA + subtle secondary link
        primaryCta = MaterialButton(this).apply {
            isAllCaps = false
            textSize = 15.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            cornerRadius = dp(28)
            elevation = 0f
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = dp(10)
            iconSize = dp(20)
            iconTint = ColorStateList.valueOf(Color.parseColor("#090B0E"))
            setBackgroundColor(Color.parseColor("#F3F5F8"))
            setTextColor(Color.parseColor("#090B0E"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56))
        }.also { root.addView(it) }

        secondaryCta = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(textSecondary)
            setPadding(dp(16), dp(14), dp(16), dp(8))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(18)
            }
        }.also { root.addView(it) }

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(oledBlack)
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val frame = FrameLayout(this).apply {
            fitsSystemWindows = true
            setBackgroundColor(oledBlack)
        }
        frame.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        dev.aurolink.app.diagnostics.PerfStats.attachHud(this, frame)
        setContentView(frame)

        updateDebugButtonState()
        updateConnectionUi(ConnectionStateHolder.snapshot)
        refreshReadiness()
    }

    private fun buildReadinessRow(title: String, onClick: () -> Unit): Pair<LinearLayout, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            setPadding(0, dp(10), 0, dp(10))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        val titleView = TextView(this).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.parseColor("#EDF1F5"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12)
            }
        }
        val statusPill = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            gravity = Gravity.CENTER
        }
        row.addView(titleView)
        row.addView(statusPill)
        return row to statusPill
    }

    private fun applyStatusPill(view: TextView?, label: String, tone: PillTone) {
        view ?: return
        val (bgHex, fgHex) = when (tone) {
            PillTone.OK -> "#1F34D399" to "#4ADE80"
            PillTone.WARN -> "#1FF59E0B" to "#FBBF24"
            PillTone.NEUTRAL -> "#1B212C" to "#9AA6B6"
        }
        view.text = label
        view.setTextColor(Color.parseColor(fgHex))
        view.background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(Color.parseColor(bgHex))
        }
    }

    private enum class PillTone { OK, WARN, NEUTRAL }

    private fun rowDivider(): View = View(this).apply {
        setBackgroundColor(Color.parseColor("#1B202A"))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun updateDebugButtonState() {
        val debugOn = AppSettings.debugMode(this)
        debugHeaderBtn?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#11141A"))
            setStroke(dp(1), Color.parseColor(if (debugOn) "#34D399" else "#1E242E"))
        }
        debugHeaderIcon?.setColorFilter(Color.parseColor(if (debugOn) "#34D399" else "#C7CFD9"))
    }

    private fun updateConnectionUi(snapshot: ConnectionSnapshot) {
        val active = snapshot.phase == ConnectionPhase.STREAMING ||
            snapshot.phase == ConnectionPhase.ATTACHED ||
            snapshot.phase == ConnectionPhase.RECONNECTING
        val isWifi = snapshot.transportMode == TransportMode.WIFI
        val attached = if (!active) attachedAccessory() else null

        connectionHubView?.setConnectionPhase(snapshot.phase)

        statusTitleView?.text = when (snapshot.phase) {
            ConnectionPhase.STREAMING -> getString(R.string.main_state_active)
            ConnectionPhase.ATTACHED -> getString(if (isWifi) R.string.main_state_wifi_attached else R.string.main_state_attached)
            ConnectionPhase.RECONNECTING -> getString(if (isWifi) R.string.main_state_wifi_searching else R.string.main_state_reconnecting)
            ConnectionPhase.ERROR -> getString(R.string.main_state_error)
            ConnectionPhase.SNIFFING -> getString(R.string.connection_sniffing)
            ConnectionPhase.DISCONNECTED -> getString(R.string.main_state_waiting)
        }

        statusSubtitleView?.text = when (snapshot.phase) {
            ConnectionPhase.STREAMING -> getString(R.string.main_subtitle_active)
            ConnectionPhase.ATTACHED -> snapshot.statusDetail ?: getString(R.string.main_subtitle_active)
            ConnectionPhase.RECONNECTING -> snapshot.statusDetail
                ?: getString(R.string.connection_reconnect_attempt, snapshot.reconnectAttempts.coerceAtLeast(1))
            ConnectionPhase.ERROR -> snapshot.lastError ?: getString(R.string.connection_unknown_error)
            else -> if (attached != null) {
                val modelLabel = listOfNotNull(attached.model, attached.manufacturer)
                    .firstOrNull { it.isNotBlank() }
                    ?: "USB"
                getString(R.string.main_subtitle_usb_needs_permission, modelLabel)
            } else {
                getString(R.string.main_subtitle_waiting)
            }
        }

        if (wasActiveUi && !active) {
            activeToIdleAtMs = SystemClock.elapsedRealtime()
            stopConfirmDialog?.dismiss()
            stopConfirmDialog = null
        }
        wasActiveUi = active

        if (active) {
            primaryCta?.icon = null
            primaryCta?.text = getString(R.string.main_minimize)
            primaryCta?.setOnClickListener {
                usbLogger.log("cta: minimize tapped (phase=${snapshot.phase})")
                moveTaskToBack(true)
            }
            secondaryCta?.text = getString(R.string.action_stop)
            secondaryCta?.setOnClickListener {
                val livePhase = ConnectionStateHolder.snapshot.phase
                if (livePhase == ConnectionPhase.STREAMING || livePhase == ConnectionPhase.ATTACHED) {
                    confirmStopActiveSession(livePhase)
                } else {
                    usbLogger.log("cta: stop tapped (phase=$livePhase)")
                    sendStopToService()
                }
            }
        } else {
            if (attached != null) {
                primaryCta?.icon = null
                primaryCta?.text = getString(R.string.main_reconnect_usb)
                primaryCta?.setOnClickListener {
                    maybeConnectAttachedAccessory(requestPermissionIfNeeded = true, respectCooldown = false)
                }
                secondaryCta?.text = getString(R.string.main_connect_wifi_qr)
                secondaryCta?.setOnClickListener { startWifiQrFlow() }
            } else {
                primaryCta?.setIconResource(R.drawable.ic_qr_scan)
                primaryCta?.text = getString(R.string.main_connect_wifi_qr)
                primaryCta?.setOnClickListener {
                    if (isCtaTransitionGuarded()) {
                        usbLogger.log("cta: wifiQr ignored during transition guard")
                        return@setOnClickListener
                    }
                    startWifiQrFlow()
                }
                val savedWifiCar = AppSettings.lastWifiCarName(this)
                if (savedWifiCar != null) {
                    secondaryCta?.text = getString(R.string.main_reconnect_wifi_saved, savedWifiCar)
                    secondaryCta?.setOnClickListener { startSavedWifiReconnect(savedWifiCar) }
                } else {
                    secondaryCta?.text = getString(R.string.main_setup_checklist)
                    secondaryCta?.setOnClickListener { open(OnboardingActivity::class.java) }
                }
            }
        }
    }

    private fun isCtaTransitionGuarded(): Boolean {
        val transitionAt = activeToIdleAtMs
        if (transitionAt <= 0L) return false
        return SystemClock.elapsedRealtime() - transitionAt < CTA_TRANSITION_GUARD_MS
    }

    private fun confirmStopActiveSession(phase: ConnectionPhase) {
        if (isDestroyed || isFinishing) return
        usbLogger.log("cta: stop confirm shown (phase=$phase)")
        stopConfirmDialog?.dismiss()
        stopConfirmDialog = AlertDialog.Builder(this)
            .setTitle(R.string.main_stop_confirm_title)
            .setMessage(R.string.main_stop_confirm_message)
            .setPositiveButton(R.string.main_stop_confirm_action) { _, _ ->
                usbLogger.log("cta: stop confirmed")
                sendStopToService()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .setOnDismissListener { stopConfirmDialog = null }
            .show()
    }

    private fun sendStopToService() {
        startService(Intent(this, UsbLinkForegroundService::class.java).setAction(UsbLinkForegroundService.ACTION_STOP))
    }

    private fun refreshReadiness() {
        // 1. Bluetooth media output check
        val btConnected = isBluetoothCarConnected()
        applyStatusPill(
            btRowStatus,
            getString(if (btConnected) R.string.main_ready_connected else R.string.main_ready_connect_action),
            if (btConnected) PillTone.OK else PillTone.NEUTRAL,
        )

        // 2. Background & core permissions check
        val permsOk = areCorePermissionsReady()
        applyStatusPill(
            permsRowStatus,
            getString(if (permsOk) R.string.main_ready_active else R.string.main_ready_setup_action),
            if (permsOk) PillTone.OK else PillTone.WARN,
        )

        // 3. Head unit server TCP 5277 check (off main thread)
        applyServerRowState(serverListening == true)
        Thread({
            val listening = CarSession.isListening(5277)
            serverListening = listening
            mainHandler.post {
                if (!isDestroyed && !isFinishing) applyServerRowState(listening)
            }
        }, "MainServerCheck").apply { isDaemon = true }.start()
    }

    private fun applyServerRowState(listening: Boolean) {
        applyStatusPill(
            serverRowStatus,
            getString(if (listening) R.string.main_ready_ok else R.string.main_ready_start_action),
            if (listening) PillTone.OK else PillTone.WARN,
        )
    }

    private fun isBluetoothCarConnected(): Boolean {
        val am = getSystemService(AudioManager::class.java) ?: return false
        val outputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull() ?: return false
        return outputs.any { dev ->
            dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    (dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET || dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER))
        }
    }

    private fun areCorePermissionsReady(): Boolean {
        val a11y = HeadUnitServerLauncher.isAccessibilityServiceEnabled(this)
        val battery = getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val bt = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        val notify = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        return a11y && battery && mic && bt && notify
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun open(activity: Class<*>) {
        startActivity(Intent(this, activity))
    }
}
