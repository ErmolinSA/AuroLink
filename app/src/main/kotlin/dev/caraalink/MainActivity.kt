package dev.caraalink

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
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
import dev.caraalink.aa.AaSessionProbe
import dev.caraalink.aa.AaTlsReceiver
import dev.caraalink.aa.AaVersionProbe
import dev.caraalink.accessibility.HeadUnitServerLauncher
import dev.caraalink.connection.ConnectionPhase
import dev.caraalink.connection.ConnectionSnapshot
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.link.CarSession
import dev.caraalink.onboarding.OnboardingActivity
import dev.caraalink.service.UsbLinkForegroundService
import dev.caraalink.settings.AppSettings
import dev.caraalink.settings.SettingsActivity

/**
 * Entry point for USB attach intents and the flagship OLED companion UI.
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
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastUsbStartAttemptMs = 0L
    private var usbPermissionReceiverRegistered = false

    private fun usbPermissionAction(): String = "$packageName$ACTION_USB_PERMISSION_SUFFIX"

    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != usbPermissionAction()) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            val accessory = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
                ?: attachedAccessory()
            Log.i(TAG, "usbPermissionReceiver: granted=$granted accessory=${accessory?.manufacturer}/${accessory?.model}")
            if (granted && accessory != null) {
                startUsbSession(accessory)
            }
        }
    }
    private var carImageView: ImageView? = null
    private var colorSwatchDot: View? = null
    private var colorSwatchLabel: TextView? = null
    private var statusDot: View? = null
    private var statusTitleView: TextView? = null
    private var statusSubtitleView: TextView? = null
    private var fpsBadgeView: TextView? = null
    private var streamBadgeView: TextView? = null
    private var debugBadgeView: TextView? = null
    private var debugHeaderBtn: FrameLayout? = null
    private var debugHeaderIcon: ImageView? = null
    private var serverRowIcon: TextView? = null
    private var serverRowStatus: TextView? = null
    private var btRowIcon: TextView? = null
    private var btRowStatus: TextView? = null
    private var permsRowIcon: TextView? = null
    private var permsRowStatus: TextView? = null
    private var primaryCta: MaterialButton? = null
    private var secondaryCta: TextView? = null

    @Volatile private var serverListening: Boolean? = null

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
        registerUsbPermissionReceiver()
        dev.caraalink.diagnostics.CrashMarker.consumeLastCrash(this)?.let { summary ->
            Toast.makeText(this, getString(R.string.main_restarted_after_crash, summary), Toast.LENGTH_LONG).show()
        }
        render()
        maybeShowOnboarding()
        maybeAutoStartOnAttach(intent, recreated = savedInstanceState != null)
        maybeStartAaTls(intent)
        val updateDownloadPending = dev.caraalink.update.UpdateChecker.resumePendingDownload(this)
        if (!updateDownloadPending) {
            if (intent?.getBooleanExtra(dev.caraalink.update.UpdateChecker.EXTRA_CHECK_UPDATE, false) == true) {
                dev.caraalink.update.UpdateChecker.checkNow(this, manual = false)
            } else {
                dev.caraalink.update.UpdateChecker.checkIfDue(this)
            }
        }
    }

    override fun onDestroy() {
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
        applyCarColor(AppSettings.carBodyColor(this))
        updateModeBadges()
        updateConnectionUi(ConnectionStateHolder.snapshot)
        refreshReadiness()
        if (AppSettings.autoReconnectUsb(this)) {
            maybeConnectAttachedAccessory(requestPermissionIfNeeded = false)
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
        val serviceIntent = Intent(this, UsbLinkForegroundService::class.java)
            .setAction(UsbLinkForegroundService.ACTION_START_SESSION)
            .putExtra(UsbManager.EXTRA_ACCESSORY, accessory)
        startForegroundService(serviceIntent)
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
            startUsbSession(accessory)
            true
        } else if (requestPermissionIfNeeded) {
            Log.i(TAG, "maybeConnectAttachedAccessory: requesting USB permission for ${accessory.manufacturer}/${accessory.model}")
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
        startUsbSession(accessory)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        Log.i(TAG, "onNewIntent: action=${intent.action}")
        maybeAutoStartOnAttach(intent)
        maybeStartAaTls(intent)
        if (!dev.caraalink.update.UpdateChecker.resumePendingDownload(this) &&
            intent.getBooleanExtra(dev.caraalink.update.UpdateChecker.EXTRA_CHECK_UPDATE, false)
        ) {
            dev.caraalink.update.UpdateChecker.checkNow(this, manual = false)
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
        val oledBlack = Color.parseColor("#050608")
        val cardColor = Color.parseColor("#14161B")
        val textPrimary = Color.parseColor("#F5F7FA")
        val textSecondary = Color.parseColor("#8C96A4")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(oledBlack)
            setPadding(dp(22), dp(18), dp(22), dp(24))
        }

        // 1. Top Header: AuroLink + Jetour Dashing on left, circular Settings gear on right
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(textPrimary)
        })
        titleCol.addView(TextView(this).apply {
            text = getString(R.string.main_car_model)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(textSecondary)
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleCol)

        val debugBtn = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(10) }
            contentDescription = getString(R.string.debug_open_console_cd)
            isClickable = true
            isFocusable = true
            setOnClickListener { open(dev.caraalink.diagnostics.DeveloperToolsActivity::class.java) }
        }.also { debugHeaderBtn = it }
        debugHeaderIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_debug_logs)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            layoutParams = FrameLayout.LayoutParams(dp(21), dp(21), Gravity.CENTER)
        }.also { debugBtn.addView(it) }
        header.addView(debugBtn)

        val settingsBtn = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(cardColor)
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
            layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
        })
        header.addView(settingsBtn)
        root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 2. Hero Jetour Dashing studio render seamlessly on OLED black (tappable for color picker)
        val heroContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
                bottomMargin = dp(6)
            }
            isClickable = true
            isFocusable = true
            contentDescription = getString(R.string.main_choose_car_color)
            setOnClickListener { showCarColorDialog() }
        }
        val carImage = ImageView(this).apply {
            setImageResource(R.drawable.img_jetour_hero)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(200), Gravity.CENTER)
        }.also { carImageView = it }
        heroContainer.addView(carImage)

        // Subtle color-swatch pill in bottom-right corner of the hero area
        val swatchPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(5), dp(11), dp(5))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.argb(210, 20, 22, 27))
                setStroke(dp(1), Color.parseColor("#252932"))
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END,
            ).apply {
                bottomMargin = dp(4)
                marginEnd = dp(4)
            }
            setOnClickListener { showCarColorDialog() }
        }
        colorSwatchDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(11), dp(11)).apply { marginEnd = dp(6) }
        }.also { swatchPill.addView(it) }
        colorSwatchLabel = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#C7CFD9"))
        }.also { swatchPill.addView(it) }
        heroContainer.addView(swatchPill)
        root.addView(heroContainer)

        // 3. Live Status Block
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) }
        }.also { statusRow.addView(it) }
        statusTitleView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(textPrimary)
        }.also { statusRow.addView(it) }
        root.addView(statusRow)

        statusSubtitleView = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(textSecondary)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }.also { root.addView(it) }

        // 3 understated feature pills
        val badgeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(14)
                bottomMargin = dp(20)
            }
        }
        fpsBadgeView = makeBadgePill().also { badgeRow.addView(it) }
        streamBadgeView = makeBadgePill().also {
            (it.layoutParams as LinearLayout.LayoutParams).marginStart = dp(8)
            badgeRow.addView(it)
        }
        makeBadgePill(getString(R.string.main_badge_guard)).also {
            (it.layoutParams as LinearLayout.LayoutParams).marginStart = dp(8)
            badgeRow.addView(it)
        }
        debugBadgeView = makeBadgePill(getString(R.string.main_badge_logs_on)).apply {
            (layoutParams as LinearLayout.LayoutParams).marginStart = dp(8)
            setTextColor(Color.parseColor("#34D399"))
            isClickable = true
            setOnClickListener { open(dev.caraalink.diagnostics.DeveloperToolsActivity::class.java) }
        }.also { badgeRow.addView(it) }
        root.addView(badgeRow)

        // 4. Elevated Readiness Card (style #2) with clickable live rows
        val readinessCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(cardColor)
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        readinessCard.addView(TextView(this).apply {
            text = getString(R.string.main_readiness_title)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(textSecondary)
            setPadding(0, 0, 0, dp(10))
        })

        val (srvRow, srvIcon, srvStatus) = buildReadinessRow(getString(R.string.main_ready_server)) {
            HeadUnitServerLauncher.start(this)
            mainHandler.postDelayed({ refreshReadiness() }, 1_800L)
        }
        serverRowIcon = srvIcon
        serverRowStatus = srvStatus
        readinessCard.addView(srvRow)
        readinessCard.addView(rowDivider())

        val (btRow, btIcon, btStatus) = buildReadinessRow(getString(R.string.main_ready_bluetooth)) {
            runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        }
        btRowIcon = btIcon
        btRowStatus = btStatus
        readinessCard.addView(btRow)
        readinessCard.addView(rowDivider())

        val (permRow, permIcon, permStatus) = buildReadinessRow(getString(R.string.main_ready_permissions)) {
            open(OnboardingActivity::class.java)
        }
        permsRowIcon = permIcon
        permsRowStatus = permStatus
        readinessCard.addView(permRow)

        root.addView(readinessCard)

        // Flexible spacer pushes bottom action controls cleanly toward thumb zone
        root.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(22), 1f)
        })

        // 5. High-contrast warm-white pill CTA + subtle secondary link
        primaryCta = MaterialButton(this).apply {
            isAllCaps = false
            textSize = 15.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            cornerRadius = dp(27)
            elevation = 0f
            setBackgroundColor(Color.parseColor("#F2F4F7"))
            setTextColor(Color.parseColor("#090B0E"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54))
        }.also { root.addView(it) }

        secondaryCta = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(textSecondary)
            setPadding(dp(16), dp(14), dp(16), dp(6))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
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
        dev.caraalink.diagnostics.PerfStats.attachHud(this, frame)
        setContentView(frame)

        applyCarColor(AppSettings.carBodyColor(this))
        updateModeBadges()
        updateConnectionUi(ConnectionStateHolder.snapshot)
        refreshReadiness()
    }

    private fun makeBadgePill(label: String = ""): TextView = TextView(this).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        setTextColor(Color.parseColor("#AEB7C4"))
        setPadding(dp(9), dp(5), dp(9), dp(5))
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(Color.parseColor("#14161B"))
        }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun buildReadinessRow(title: String, onClick: () -> Unit): Triple<LinearLayout, TextView, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        val icon = TextView(this).apply {
            text = "✓"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(22), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(10)
            }
        }
        val titleView = TextView(this).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.parseColor("#EDF1F5"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val statusText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        row.addView(icon)
        row.addView(titleView)
        row.addView(statusText)
        return Triple(row, icon, statusText)
    }

    private fun rowDivider(): View = View(this).apply {
        setBackgroundColor(Color.parseColor("#1F232B"))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun updateModeBadges() {
        fpsBadgeView?.text = getString(R.string.main_badge_fps, AppSettings.frameRate(this))
        streamBadgeView?.text = getString(
            if (AppSettings.aaDirectH264(this)) R.string.main_badge_direct else R.string.main_badge_safe,
        )
        val debugOn = AppSettings.debugMode(this)
        debugBadgeView?.visibility = if (debugOn) View.VISIBLE else View.GONE
        debugHeaderBtn?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#14161B"))
            if (debugOn) setStroke(dp(1), Color.parseColor("#34D399"))
        }
        debugHeaderIcon?.setColorFilter(Color.parseColor(if (debugOn) "#34D399" else "#C7CFD9"))
    }

    private fun updateConnectionUi(snapshot: ConnectionSnapshot) {
        val active = snapshot.phase == ConnectionPhase.STREAMING ||
            snapshot.phase == ConnectionPhase.ATTACHED ||
            snapshot.phase == ConnectionPhase.RECONNECTING

        val dotHex = when (snapshot.phase) {
            ConnectionPhase.STREAMING, ConnectionPhase.ATTACHED -> "#34D399"
            ConnectionPhase.RECONNECTING, ConnectionPhase.SNIFFING -> "#F59E0B"
            ConnectionPhase.ERROR -> "#EF4444"
            ConnectionPhase.DISCONNECTED -> "#64748B"
        }
        statusDot?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(dotHex))
        }

        statusTitleView?.text = when (snapshot.phase) {
            ConnectionPhase.STREAMING -> getString(R.string.main_state_active)
            ConnectionPhase.ATTACHED -> getString(R.string.main_state_attached)
            ConnectionPhase.RECONNECTING -> getString(R.string.main_state_reconnecting)
            ConnectionPhase.ERROR -> getString(R.string.main_state_error)
            ConnectionPhase.SNIFFING -> getString(R.string.connection_sniffing)
            ConnectionPhase.DISCONNECTED -> getString(R.string.main_state_waiting)
        }

        statusSubtitleView?.text = when (snapshot.phase) {
            ConnectionPhase.STREAMING, ConnectionPhase.ATTACHED -> getString(R.string.main_subtitle_active)
            ConnectionPhase.RECONNECTING -> getString(R.string.connection_reconnect_attempt, snapshot.reconnectAttempts.coerceAtLeast(1))
            ConnectionPhase.ERROR -> snapshot.lastError ?: getString(R.string.connection_unknown_error)
            else -> getString(R.string.main_subtitle_waiting)
        }

        if (active) {
            primaryCta?.text = getString(R.string.main_minimize)
            primaryCta?.setOnClickListener { moveTaskToBack(true) }
            secondaryCta?.text = getString(R.string.action_stop)
            secondaryCta?.setOnClickListener {
                startService(Intent(this, UsbLinkForegroundService::class.java).setAction(UsbLinkForegroundService.ACTION_STOP))
            }
        } else {
            if (attachedAccessory() != null) {
                primaryCta?.text = getString(R.string.main_reconnect_usb)
                primaryCta?.setOnClickListener {
                    maybeConnectAttachedAccessory(requestPermissionIfNeeded = true, respectCooldown = false)
                }
            } else {
                primaryCta?.text = getString(R.string.main_start_head_unit_server)
                primaryCta?.setOnClickListener {
                    HeadUnitServerLauncher.start(this)
                    mainHandler.postDelayed({ refreshReadiness() }, 1_800L)
                }
            }
            secondaryCta?.text = getString(R.string.main_setup_checklist)
            secondaryCta?.setOnClickListener { open(OnboardingActivity::class.java) }
        }
    }

    private fun refreshReadiness() {
        val okGreen = Color.parseColor("#34D399")
        val warnAmber = Color.parseColor("#F59E0B")
        val muted = Color.parseColor("#8C96A4")

        // 1. Bluetooth media output check
        val btConnected = isBluetoothCarConnected()
        btRowIcon?.text = if (btConnected) "✓" else "•"
        btRowIcon?.setTextColor(if (btConnected) okGreen else muted)
        btRowStatus?.text = getString(if (btConnected) R.string.main_ready_connected else R.string.main_ready_connect_action)
        btRowStatus?.setTextColor(if (btConnected) okGreen else muted)

        // 2. Permissions & battery check
        val permsOk = areCorePermissionsReady()
        permsRowIcon?.text = if (permsOk) "✓" else "!"
        permsRowIcon?.setTextColor(if (permsOk) okGreen else warnAmber)
        permsRowStatus?.text = getString(if (permsOk) R.string.main_ready_ok else R.string.main_ready_setup_action)
        permsRowStatus?.setTextColor(if (permsOk) okGreen else warnAmber)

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
        val okGreen = Color.parseColor("#34D399")
        val warnAmber = Color.parseColor("#F59E0B")
        serverRowIcon?.text = if (listening) "✓" else "•"
        serverRowIcon?.setTextColor(if (listening) okGreen else warnAmber)
        serverRowStatus?.text = getString(if (listening) R.string.main_ready_ok else R.string.main_ready_start_action)
        serverRowStatus?.setTextColor(if (listening) okGreen else warnAmber)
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

    private fun carColorDrawable(color: AppSettings.CarBodyColor): Int = when (color) {
        AppSettings.CarBodyColor.GRAPHITE -> R.drawable.img_jetour_hero
        AppSettings.CarBodyColor.BLACK -> R.drawable.img_jetour_hero_black
        AppSettings.CarBodyColor.WHITE -> R.drawable.img_jetour_hero_white
        AppSettings.CarBodyColor.SILVER -> R.drawable.img_jetour_hero_silver
        AppSettings.CarBodyColor.GREEN -> R.drawable.img_jetour_hero_green
        AppSettings.CarBodyColor.BLUE -> R.drawable.img_jetour_hero_blue
        AppSettings.CarBodyColor.RED -> R.drawable.img_jetour_hero_red
    }

    private fun carColorLabel(color: AppSettings.CarBodyColor): String = getString(
        when (color) {
            AppSettings.CarBodyColor.GRAPHITE -> R.string.car_color_graphite
            AppSettings.CarBodyColor.BLACK -> R.string.car_color_black
            AppSettings.CarBodyColor.WHITE -> R.string.car_color_white
            AppSettings.CarBodyColor.SILVER -> R.string.car_color_silver
            AppSettings.CarBodyColor.GREEN -> R.string.car_color_green
            AppSettings.CarBodyColor.BLUE -> R.string.car_color_blue
            AppSettings.CarBodyColor.RED -> R.string.car_color_red
        },
    )

    private fun applyCarColor(color: AppSettings.CarBodyColor) {
        val img = carImageView ?: return
        img.clearColorFilter()
        img.setImageResource(carColorDrawable(color))
        colorSwatchDot?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(color.swatchHex))
            setStroke(dp(1), Color.parseColor("#55FFFFFF"))
        }
        colorSwatchLabel?.text = carColorLabel(color)
    }

    private fun showCarColorDialog() {
        val colors = AppSettings.CarBodyColor.values()
        val current = AppSettings.carBodyColor(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        var dialog: AlertDialog? = null
        for (item in colors) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
                if (item == current) {
                    background = GradientDrawable().apply {
                        cornerRadius = dp(14).toFloat()
                        setColor(Color.parseColor("#1E242E"))
                    }
                }
                isClickable = true
                setOnClickListener {
                    AppSettings.setCarBodyColor(this@MainActivity, item)
                    applyCarColor(item)
                    dialog?.dismiss()
                }
            }
            row.addView(View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor(item.swatchHex))
                    setStroke(dp(1), Color.parseColor("#66FFFFFF"))
                }
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(14) }
            })
            row.addView(TextView(this).apply {
                text = carColorLabel(item)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(Color.parseColor("#F5F7FA"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (item == current) {
                row.addView(TextView(this).apply {
                    text = "✓"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setTextColor(Color.parseColor("#34D399"))
                })
            }
            container.addView(row)
        }
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.main_choose_car_color)
            .setView(container)
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun open(activity: Class<*>) {
        startActivity(Intent(this, activity))
    }
}
