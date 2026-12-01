package dev.aurolink.app.onboarding

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import dev.aurolink.app.R
import dev.aurolink.app.accessibility.HeadUnitServerLauncher

/**
 * First-run (or revisit-anytime) flow: a one-time intro screen explaining
 * what the app does, then the permission checklist for everything it needs
 * to actually survive being plugged into a car (accessibility service,
 * battery-optimization exemption, microphone, Bluetooth on API 31+, and
 * API 33+ notification permission). Each
 * checklist item shows its live status and a button that jumps straight to
 * the fix — no persuasion copy, just the facts and the shortcut.
 */
class OnboardingActivity : Activity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(dev.aurolink.app.RussianLocale.wrap(newBase))
        dev.aurolink.app.RussianLocale.applyToActivity(this)
    }

    private lateinit var root: LinearLayout
    private val mainHandler = Handler(Looper.getMainLooper())
    private var showingIntro = false
    private var startedIncomplete = false
    private var autoFinishScheduled = false

    private val autoFinishRunnable = Runnable {
        if (!isFinishing && !isDestroyed) {
            Toast.makeText(this, R.string.onboarding_all_ready_toast, Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getPreferences(MODE_PRIVATE)
        showingIntro = !prefs.getBoolean(PREF_INTRO_SHOWN, false)
        startedIncomplete = !areAllItemsDone()
        val pad = dp(24)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        setContentView(
            ScrollView(this).apply {
                fitsSystemWindows = true
                setBackgroundColor(Color.parseColor("#050608"))
                addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            },
        )
        render()
    }

    override fun onResume() {
        super.onResume()
        if (!showingIntro) render()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (!showingIntro) render()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(autoFinishRunnable)
        super.onDestroy()
    }

    private fun renderIntro() {
        root.removeAllViews()
        root.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            setTextColor(Color.parseColor("#36C9C6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            setPadding(0, dp(8), 0, dp(16))
        })
        root.addView(TextView(this).apply {
            text = getString(R.string.onboarding_intro)
            setTextColor(Color.parseColor("#C9D3DA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(0, 0, 0, dp(24))
        })
        listOf(
            getString(R.string.onboarding_mirror_title) to getString(R.string.onboarding_mirror_detail),
            getString(R.string.onboarding_aa_title) to getString(R.string.onboarding_aa_detail),
            getString(R.string.onboarding_permissions_title) to getString(R.string.onboarding_permissions_detail),
        ).forEach { (title, detail) ->
            root.addView(TextView(this).apply {
                text = "•  $title"
                setTextColor(Color.parseColor("#F2F5F7"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setPadding(0, dp(8), 0, 0)
            })
            root.addView(TextView(this).apply {
                text = detail
                setTextColor(Color.parseColor("#9AA7B2"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(dp(16), dp(2), 0, 0)
            })
        }
        root.addView(MaterialButton(this).apply {
            text = getString(R.string.onboarding_continue)
            isAllCaps = false
            textSize = 16f
            setOnClickListener {
                getPreferences(MODE_PRIVATE).edit().putBoolean(PREF_INTRO_SHOWN, true).apply()
                showingIntro = false
                render()
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply { topMargin = dp(24) }
            cornerRadius = dp(18)
            setBackgroundColor(Color.parseColor("#36C9C6"))
            setTextColor(Color.parseColor("#0A0F12"))
        })
    }

    private fun render() {
        if (showingIntro) {
            renderIntro()
            return
        }
        root.removeAllViews()

        root.addView(TextView(this).apply {
            text = getString(R.string.main_setup_checklist)
            setTextColor(Color.parseColor("#F2F5F7"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setPadding(0, 0, 0, dp(20))
        })

        addItem(
            title = getString(R.string.onboarding_accessibility_title),
            detail = getString(R.string.onboarding_accessibility_detail),
            done = isAccessibilityServiceEnabled(),
            actionLabel = getString(R.string.onboarding_accessibility_open),
            secondaryHint = if (Build.VERSION.SDK_INT >= 33 && !isAccessibilityServiceEnabled()) {
                getString(R.string.onboarding_restricted_detail)
            } else {
                null
            },
            secondaryActionLabel = if (Build.VERSION.SDK_INT >= 33 && !isAccessibilityServiceEnabled()) {
                getString(R.string.onboarding_restricted_action)
            } else {
                null
            },
            onSecondaryAction = { openAppDetailsSettings() },
        ) { HeadUnitServerLauncher.openAccessibilitySettings(this) }

        addItem(
            title = getString(R.string.onboarding_battery_title),
            detail = getString(R.string.onboarding_battery_detail),
            done = isIgnoringBatteryOptimizations(),
            actionLabel = getString(R.string.onboarding_battery_action),
        ) { requestIgnoreBatteryOptimizations() }

        addItem(
            title = getString(R.string.onboarding_microphone_title),
            detail = getString(R.string.onboarding_microphone_detail),
            done = hasMicrophonePermission(),
            actionLabel = getString(R.string.action_allow),
        ) { requestRuntimePermissionOrSettings(android.Manifest.permission.RECORD_AUDIO, REQUEST_RECORD_AUDIO) }

        if (Build.VERSION.SDK_INT >= 31) {
            addItem(
                title = getString(R.string.onboarding_bluetooth_title),
                detail = getString(R.string.onboarding_bluetooth_detail),
                done = hasBluetoothPermission(),
                actionLabel = getString(R.string.action_allow),
            ) { requestRuntimePermissionOrSettings(android.Manifest.permission.BLUETOOTH_CONNECT, REQUEST_BLUETOOTH_CONNECT) }
        }

        if (Build.VERSION.SDK_INT >= 33) {
            addItem(
                title = getString(R.string.onboarding_notifications_title),
                detail = getString(R.string.onboarding_notifications_detail),
                done = hasNotificationPermission(),
                actionLabel = getString(R.string.action_open_settings),
            ) {
                startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                )
            }
        }

        val allDone = areAllItemsDone()
        if (allDone) {
            root.addView(MaterialButton(this).apply {
                text = getString(R.string.onboarding_done_button)
                isAllCaps = false
                textSize = 15.5f
                cornerRadius = dp(27)
                elevation = 0f
                setBackgroundColor(Color.parseColor("#F2F4F7"))
                setTextColor(Color.parseColor("#090B0E"))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54)).apply {
                    topMargin = dp(8)
                }
                setOnClickListener {
                    mainHandler.removeCallbacks(autoFinishRunnable)
                    finish()
                }
            })
            if (startedIncomplete && !autoFinishScheduled) {
                autoFinishScheduled = true
                mainHandler.postDelayed(autoFinishRunnable, AUTO_FINISH_DELAY_MS)
            }
        }
    }

    internal fun areAllItemsDone(): Boolean =
        isAccessibilityServiceEnabled() &&
            isIgnoringBatteryOptimizations() &&
            hasMicrophonePermission() &&
            hasBluetoothPermission() &&
            hasNotificationPermission()

    private fun addItem(
        title: String,
        detail: String,
        done: Boolean,
        actionLabel: String,
        secondaryHint: String? = null,
        secondaryActionLabel: String? = null,
        onSecondaryAction: (() -> Unit)? = null,
        onFix: () -> Unit,
    ) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(16)
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#14161B"))
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        }
        card.addView(TextView(this).apply {
            text = (if (done) "✓  " else "○  ") + title
            setTextColor(if (done) Color.parseColor("#34D399") else Color.parseColor("#F5F7FA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        })
        card.addView(TextView(this).apply {
            text = detail
            setTextColor(Color.parseColor("#9AA7B2"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(4), 0, 0)
        })
        if (!done) {
            card.addView(MaterialButton(
                this,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle,
            ).apply {
                text = actionLabel
                isAllCaps = false
                textSize = 14.5f
                setOnClickListener { onFix() }
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply {
                    topMargin = dp(12)
                }
                cornerRadius = dp(14)
                setTextColor(Color.parseColor("#F2F5F7"))
                strokeColor = android.content.res.ColorStateList.valueOf(Color.parseColor("#34D399"))
            })
            if (!secondaryHint.isNullOrBlank()) {
                card.addView(TextView(this).apply {
                    text = secondaryHint
                    setTextColor(Color.parseColor("#7D8796"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    setPadding(0, dp(10), 0, 0)
                })
            }
            if (!secondaryActionLabel.isNullOrBlank() && onSecondaryAction != null) {
                card.addView(MaterialButton(
                    this,
                    null,
                    com.google.android.material.R.attr.materialButtonOutlinedStyle,
                ).apply {
                    text = secondaryActionLabel
                    isAllCaps = false
                    textSize = 13.5f
                    setOnClickListener { onSecondaryAction() }
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)).apply {
                        topMargin = dp(8)
                    }
                    cornerRadius = dp(14)
                    setTextColor(Color.parseColor("#C7CFD9"))
                    strokeColor = android.content.res.ColorStateList.valueOf(Color.parseColor("#2E3542"))
                })
            }
        }
        root.addView(card)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun isAccessibilityServiceEnabled(): Boolean =
        HeadUnitServerLauncher.isAccessibilityServiceEnabled(this)

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun requestIgnoreBatteryOptimizations() {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        try {
            startActivity(direct)
        } catch (e: Exception) {
            // Some OEM builds (and ones missing the exemption permission —
            // see AndroidManifest.xml) refuse the direct per-app dialog.
            // Fall back to the generic list so the user can still find and
            // exempt the app manually.
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun requestRuntimePermissionOrSettings(permission: String, requestCode: Int) {
        val prefs = getPreferences(MODE_PRIVATE)
        val askedKey = "asked_$permission"
        val askedBefore = prefs.getBoolean(askedKey, false)
        if (askedBefore && !shouldShowRequestPermissionRationale(permission)) {
            openAppDetailsSettings()
            return
        }
        prefs.edit().putBoolean(askedKey, true).apply()
        requestPermissions(arrayOf(permission), requestCode)
    }

    private fun openAppDetailsSettings() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        }
    }

    private fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun hasBluetoothPermission(): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        return ContextCompat.checkSelfPermission(this, android.Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun hasNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < 33) return true
        return ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    companion object {
        private const val PREF_INTRO_SHOWN = "intro_shown"
        private const val REQUEST_RECORD_AUDIO = 9
        private const val REQUEST_BLUETOOTH_CONNECT = 10
        private const val AUTO_FINISH_DELAY_MS = 450L
    }
}
