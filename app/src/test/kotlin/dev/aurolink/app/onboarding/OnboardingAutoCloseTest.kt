package dev.aurolink.app.onboarding

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.IntentFilter
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import dev.aurolink.app.accessibility.HeadUnitServerAccessibilityService
import dev.aurolink.app.accessibility.HeadUnitServerLauncher
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class OnboardingAutoCloseTest {

    private fun grantAllChecklistPermissions() {
        val app = RuntimeEnvironment.getApplication()
        val serviceId = "${app.packageName}/${HeadUnitServerAccessibilityService::class.java.name}"
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, serviceId)
        val pm = app.getSystemService(PowerManager::class.java)
        Shadows.shadowOf(pm).setIgnoringBatteryOptimizations(app.packageName, true)
        Shadows.shadowOf(app).grantPermissions(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.POST_NOTIFICATIONS,
        )
    }

    @Test
    fun `onboarding auto-finishes after the last remaining permission is granted`() {
        val controller = Robolectric.buildActivity(OnboardingActivity::class.java)
        controller.get().getPreferences(Context.MODE_PRIVATE).edit().putBoolean("intro_shown", true).commit()
        controller.setup()
        try {
            assertFalse("Should stay open while permissions are missing", controller.get().isFinishing)

            // User completes the final permission in system settings and returns to OnboardingActivity.
            controller.pause()
            grantAllChecklistPermissions()
            controller.resume()

            Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
            assertTrue("Should auto-finish once all checklist items are done", controller.get().isFinishing)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `revisiting onboarding when already complete shows Done button without kicking user out`() {
        grantAllChecklistPermissions()
        val controller = Robolectric.buildActivity(OnboardingActivity::class.java)
        controller.get().getPreferences(Context.MODE_PRIVATE).edit().putBoolean("intro_shown", true).commit()
        controller.setup()
        try {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
            assertFalse("Should let user review checklist when reopened already complete", controller.get().isFinishing)
            val text = visibleText(controller.get().findViewById(android.R.id.content))
            assertTrue(text, text.contains("Готово — на главный экран"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `accessibility settings intent uses Samsung installed_service deep-link when present`() {
        val app = RuntimeEnvironment.getApplication()
        val expectedKey = "${app.packageName}/${HeadUnitServerAccessibilityService::class.java.name}"

        // Without Samsung action -> falls back to stock ACTION_ACCESSIBILITY_SETTINGS with highlight extras
        val stockIntent = HeadUnitServerLauncher.buildAccessibilitySettingsIntent(app)
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, stockIntent.action)
        assertEquals(expectedKey, stockIntent.getStringExtra(HeadUnitServerLauncher.EXTRA_FRAGMENT_ARG_KEY))
        assertEquals(
            expectedKey,
            stockIntent.getBundleExtra(HeadUnitServerLauncher.EXTRA_SHOW_FRAGMENT_ARGUMENTS)
                ?.getString(HeadUnitServerLauncher.EXTRA_FRAGMENT_ARG_KEY),
        )

        // With Samsung One UI installed_service action -> targets Samsung installed services directly
        val shadowPm = Shadows.shadowOf(app.packageManager)
        val samsungComp = ComponentName("com.android.settings", "com.samsung.android.settings.accessibility.InstalledServicesActivity")
        shadowPm.addActivityIfNotPresent(samsungComp)
        shadowPm.addIntentFilterForActivity(
            samsungComp,
            IntentFilter(HeadUnitServerLauncher.SAMSUNG_INSTALLED_ACCESSIBILITY_ACTION).apply {
                addCategory(android.content.Intent.CATEGORY_DEFAULT)
            },
        )
        val samsungIntent = HeadUnitServerLauncher.buildAccessibilitySettingsIntent(app)
        assertEquals(HeadUnitServerLauncher.SAMSUNG_INSTALLED_ACCESSIBILITY_ACTION, samsungIntent.action)
        assertEquals(expectedKey, samsungIntent.getStringExtra(HeadUnitServerLauncher.EXTRA_FRAGMENT_ARG_KEY))
    }

    private fun visibleText(view: View): String {
        val result = StringBuilder()
        fun visit(current: View) {
            if (current is TextView) result.appendLine(current.text)
            if (current is ViewGroup) {
                for (index in 0 until current.childCount) visit(current.getChildAt(index))
            }
        }
        visit(view)
        return result.toString()
    }
}
