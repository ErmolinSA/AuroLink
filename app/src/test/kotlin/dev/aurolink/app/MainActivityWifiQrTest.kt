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
    fun `diagnostic snapshot includes live USB accessories, Wi-Fi Direct permission, and VPN network summary`() {
        val snapshot = DiagnosticLogger.buildDiagnosticSnapshot(RuntimeEnvironment.getApplication())
        assertTrue(snapshot.contains("usbAccessories: none"))
        assertTrue(snapshot.contains("wifiDirect="))
        assertTrue(snapshot.contains("transport=USB"))
        assertTrue("Expected network/VPN summary in diagnostic snapshot", snapshot.contains("network: vpn="))
    }

    @Test
    fun `starting saved Wi-Fi reconnect while VPN is active shows VPN warning dialog with continue option`() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(android.Manifest.permission.NEARBY_WIFI_DEVICES)
        val wm = app.getSystemService(android.net.wifi.WifiManager::class.java)
        @Suppress("DEPRECATION")
        wm.setWifiEnabled(true)

        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        val shadowCm = shadowOf(cm)
        val vpnNet = org.robolectric.shadows.ShadowNetwork.newInstance(401)
        val vpnCaps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
        shadowOf(vpnCaps).addTransportType(android.net.NetworkCapabilities.TRANSPORT_VPN)
        @Suppress("DEPRECATION")
        val vpnInfo = org.robolectric.shadows.ShadowNetworkInfo.newInstance(
            android.net.NetworkInfo.DetailedState.CONNECTED,
            android.net.ConnectivityManager.TYPE_VPN,
            0,
            true,
            android.net.NetworkInfo.State.CONNECTED,
        )
        shadowCm.addNetwork(vpnNet, vpnInfo)
        shadowCm.setNetworkCapabilities(vpnNet, vpnCaps)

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

            MainActivity::class.java.getDeclaredMethod("startSavedWifiReconnect", String::class.java)
                .apply { isAccessible = true }
                .invoke(activity, "Android_2a6d")
            shadowOf(android.os.Looper.getMainLooper()).idle()

            assertNull("Must warn about active VPN before silently starting Wi-Fi", shadowOf(activity).nextStartedService)
            val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertNotNull("Expected VPN warning dialog when VPN is active", dialog)
            assertTrue(dialog.isShowing)

            // Tapping "Continue anyway" (NEUTRAL button) still starts the Wi-Fi session
            dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).performClick()
            shadowOf(android.os.Looper.getMainLooper()).idle()
            val started = shadowOf(activity).nextStartedService
            assertNotNull("Expected Wi-Fi service to start after user taps Continue anyway", started)
            assertEquals(UsbLinkForegroundService.ACTION_START_WIFI_SESSION, started!!.action)
        } finally {
            shadowCm.clearAllNetworks()
            controller.pause().stop().destroy()
        }
    }
}
