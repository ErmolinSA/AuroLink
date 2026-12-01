package dev.aurolink.app.accessibility

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.preference.PreferenceManager
import android.widget.Toast

/**
 * One-click entry point: launches Android Auto's Settings screen and arms
 * the accessibility service to tap its overflow menu's "Start head unit
 * server" item, so the user doesn't have to do that part by hand every time.
 *
 * The settings-intent fallback chain and the "tap Version 10x is a one-time
 * manual step, not something to automate" design are both CONFIRMED by
 * decompiling PhoneAuto-beta-2027-01-19.apk (jadx, this session — see
 * claude/roadmap.md): its HeadUnitServerGuide.a() tries these exact intents
 * in this exact order. Our first implementation only tried the generic
 * launcher intent (step 3 below), which is why it landed on the wrong
 * screen on real hardware instead of AA's actual Settings.
 */
object HeadUnitServerLauncher {

    private const val ANDROID_AUTO_PACKAGE = "com.google.android.projection.gearhead"
    private const val PREF_VERSION_TAP_GUIDED = "head_unit_server_version_guided"

    /**
     * Tries to auto-start AA's head unit server via the accessibility
     * service. If the service isn't enabled, this used to open Accessibility
     * Settings for the user every time the "Android Auto" tile was tapped --
     * which is disruptive when tapping that tile from the car (and wrong:
     * the user may simply not want the accessibility auto-start and would
     * rather just be told to open Android Auto themselves). Now it only
     * attempts the accessibility path when that service is already enabled;
     * otherwise it just notifies, with no settings screen forced open.
     */
    fun start(context: Context) {
        launch(context, recoverIfRunning = false)
    }

    /**
     * Performs one state-aware Stop-then-Start cycle. Call only after an AA
     * protocol handshake has failed while the server is enabled; ordinary
     * Start actions remain idempotent and never stop a running server.
     */
    fun recover(context: Context) {
        launch(context, recoverIfRunning = true)
    }

    private fun launch(context: Context, recoverIfRunning: Boolean) {
        if (!isAccessibilityServiceEnabled(context)) {
            notifyOpenAndroidAutoManually(context)
            return
        }

        maybeShowOneTimeVersionTapGuide(context)

        // Arm BEFORE launching -- the service needs to be listening for the
        // very first window-state-changed event once AA's Settings appears.
        HeadUnitServerAccessibilityService.arm(recoverIfRunning)

        if (!launchAndroidAutoSettings(context)) {
            HeadUnitServerAccessibilityService.disarm()
            Toast.makeText(
                context,
                context.getString(dev.aurolink.app.R.string.head_unit_settings_error),
                Toast.LENGTH_LONG,
            ).show()
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(Uri.parse("package:$ANDROID_AUTO_PACKAGE"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }

    /**
     * CONFIRMED order and content from HeadUnitServerGuide.a() in the
     * decompiled reference app: a dedicated settings deep-link action first,
     * then an explicit settings activity component, then the generic
     * launcher intent (unreliable for AA -- see the old comment this
     * replaced), then app-info as the final fallback.
     */
    private fun launchAndroidAutoSettings(context: Context): Boolean {
        val candidates = listOf(
            Intent("com.google.android.projection.gearhead.SETTINGS").setPackage(ANDROID_AUTO_PACKAGE),
            Intent().setClassName(
                ANDROID_AUTO_PACKAGE,
                "com.google.android.projection.gearhead.companion.settings.DefaultSettingsActivity",
            ),
            context.packageManager.getLaunchIntentForPackage(ANDROID_AUTO_PACKAGE),
        )
        for (intent in candidates) {
            if (intent == null) continue
            val result = runCatching {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            if (result.isSuccess) return true
        }
        return false
    }

    private fun maybeShowOneTimeVersionTapGuide(context: Context) {
        val prefs: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)
        if (prefs.getBoolean(PREF_VERSION_TAP_GUIDED, false)) return
        prefs.edit().putBoolean(PREF_VERSION_TAP_GUIDED, true).apply()
        Toast.makeText(
            context,
            context.getString(dev.aurolink.app.R.string.head_unit_version_guide),
            Toast.LENGTH_LONG,
        ).show()
    }

    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        val masterEnabled = runCatching {
            Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        }.getOrDefault(1)
        if (masterEnabled != 1) return false
        val expected = ComponentName(context, HeadUnitServerAccessibilityService::class.java)
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == expected }
    }

    /**
     * Builds the most direct system Intent to our Accessibility Service:
     * on Samsung One UI, targets `com.samsung.accessibility.installed_service`
     * (Installed apps list directly instead of the top-level Accessibility menu),
     * and attaches standard `:settings:fragment_args_key` / `:settings:show_fragment_args`
     * extras so Android highlights/scrolls straight to AuroLink.
     */
    fun buildAccessibilitySettingsIntent(context: Context): Intent {
        val serviceKey = "${context.packageName}/${HeadUnitServerAccessibilityService::class.java.name}"
        val samsungProbe = Intent(SAMSUNG_INSTALLED_ACCESSIBILITY_ACTION)
        val action = if (context.packageManager.resolveActivity(samsungProbe, 0) != null) {
            SAMSUNG_INSTALLED_ACCESSIBILITY_ACTION
        } else {
            Settings.ACTION_ACCESSIBILITY_SETTINGS
        }
        val args = Bundle().apply {
            putString(EXTRA_FRAGMENT_ARG_KEY, serviceKey)
        }
        return Intent(action).apply {
            putExtra(EXTRA_FRAGMENT_ARG_KEY, serviceKey)
            putExtra(EXTRA_SHOW_FRAGMENT_ARGUMENTS, args)
        }
    }

    fun openAccessibilitySettings(context: Context) {
        val primary = buildAccessibilitySettingsIntent(context)
        if (runCatching { context.startActivity(primary) }.isSuccess) return
        val serviceKey = "${context.packageName}/${HeadUnitServerAccessibilityService::class.java.name}"
        val aospWithHighlight = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            putExtra(EXTRA_FRAGMENT_ARG_KEY, serviceKey)
            putExtra(
                EXTRA_SHOW_FRAGMENT_ARGUMENTS,
                Bundle().apply { putString(EXTRA_FRAGMENT_ARG_KEY, serviceKey) },
            )
        }
        if (runCatching { context.startActivity(aospWithHighlight) }.isSuccess) return
        runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
    }

    /**
     * No accessibility service means we can't flip AA's developer-mode
     * switch ourselves -- so just tell the user to open Android Auto, rather
     * than forcing Accessibility Settings open on their behalf. Posts a
     * notification (not just a Toast) since this fires from a background
     * check and the user may not be looking at the phone when it does.
     */
    fun notifyOpenAndroidAutoManually(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, context.getString(dev.aurolink.app.R.string.tile_android_auto), NotificationManager.IMPORTANCE_HIGH)
            )
        }
        val openAa = context.packageManager.getLaunchIntentForPackage(ANDROID_AUTO_PACKAGE)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val contentIntent = openAa?.let {
            PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(dev.aurolink.app.R.drawable.ic_tile_android_auto)
            .setContentTitle(context.getString(dev.aurolink.app.R.string.head_unit_open_aa))
            .setContentText(context.getString(dev.aurolink.app.R.string.head_unit_open_aa_detail))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .apply { if (contentIntent != null) setContentIntent(contentIntent) }
            .build()
        manager.notify(NOTIFICATION_ID, notification)
    }

    private const val CHANNEL_ID = "aa_manual_open"
    private const val NOTIFICATION_ID = 3
    internal const val SAMSUNG_INSTALLED_ACCESSIBILITY_ACTION = "com.samsung.accessibility.installed_service"
    internal const val EXTRA_FRAGMENT_ARG_KEY = ":settings:fragment_args_key"
    internal const val EXTRA_SHOW_FRAGMENT_ARGUMENTS = ":settings:show_fragment_args"
}
