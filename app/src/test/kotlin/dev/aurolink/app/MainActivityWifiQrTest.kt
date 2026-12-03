package dev.aurolink.app

import android.content.Intent
import androidx.preference.PreferenceManager
import dev.aurolink.app.connection.ConnectionPhase
import dev.aurolink.app.connection.ConnectionStateHolder
import dev.aurolink.app.diagnostics.DiagnosticLogger
import dev.aurolink.app.service.UsbLinkForegroundService
import dev.aurolink.app.settings.AppSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MainActivityWifiQrTest {

    @After
    fun cleanup() {
        ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.DISCONNECTED, statusDetail = null) }
    }

    @Test
    fun `scanning valid CarbitLink QR starts Wi-Fi service and saves remembered car name`() {
        val app = RuntimeEnvironment.getApplication()
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putBoolean("update_auto_check", false)
            .commit()
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent())
        controller.get().getPreferences(android.content.Context.MODE_PRIVATE).edit()
            .putBoolean("onboarding_shown", true)
            .commit()
        controller.setup()
        try {
            val activity = controller.get()
            shadowOf(activity).clearStartedServices()

            val qr = "http://www.carbit.com.cn/down5/227?modelid=39005&sn=gUaQ&action=8&name=Android_2a6d"
            activity.handleScannedQr(qr)

            val started = shadowOf(activity).nextStartedService
            assertNotNull(started)
            assertEquals(UsbLinkForegroundService.ACTION_START_WIFI_SESSION, started.action)
            assertEquals("Android_2a6d", started.getStringExtra(UsbLinkForegroundService.EXTRA_WIFI_TARGET_NAME))
            assertEquals("gUaQ", started.getStringExtra(UsbLinkForegroundService.EXTRA_WIFI_TARGET_SN))
            assertEquals(qr, started.getStringExtra(UsbLinkForegroundService.EXTRA_WIFI_RAW_QR))
            assertEquals("Android_2a6d", AppSettings.lastWifiCarName(app))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `scanning invalid QR does not start foreground service`() {
        val app = RuntimeEnvironment.getApplication()
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putBoolean("update_auto_check", false)
            .commit()
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent())
        controller.get().getPreferences(android.content.Context.MODE_PRIVATE).edit()
            .putBoolean("onboarding_shown", true)
            .commit()
        controller.setup()
        try {
            val activity = controller.get()
            shadowOf(activity).clearStartedServices()

            activity.handleScannedQr("https://google.com")

            assertNull(shadowOf(activity).nextStartedService)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `diagnostic snapshot includes live USB accessories and Wi-Fi Direct permission status`() {
        val snapshot = DiagnosticLogger.buildDiagnosticSnapshot(RuntimeEnvironment.getApplication())
        assertTrue(snapshot.contains("usbAccessories: none"))
        assertTrue(snapshot.contains("wifiDirect="))
        assertTrue(snapshot.contains("transport=USB"))
    }
}
