package dev.aurolink.app

import android.app.AlertDialog
import android.content.Intent
import android.os.Looper
import android.widget.TextView
import androidx.preference.PreferenceManager
import com.google.android.material.button.MaterialButton
import dev.aurolink.app.connection.ConnectionPhase
import dev.aurolink.app.connection.ConnectionStateHolder
import dev.aurolink.app.connection.TransportMode
import dev.aurolink.app.service.UsbLinkForegroundService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MainActivityCtaSafetyTest {

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putBoolean("update_auto_check", false)
            .commit()
        ConnectionStateHolder.update {
            it.copy(
                phase = ConnectionPhase.DISCONNECTED,
                transportMode = TransportMode.USB,
                lastError = null,
                statusDetail = null,
            )
        }
    }

    @After
    fun tearDown() {
        ConnectionStateHolder.update {
            it.copy(
                phase = ConnectionPhase.DISCONNECTED,
                transportMode = TransportMode.USB,
                lastError = null,
                statusDetail = null,
            )
        }
    }

    @Test
    fun `tapping Minimize while streaming moves task to back without stopping service`() {
        ConnectionStateHolder.update {
            it.copy(phase = ConnectionPhase.STREAMING, transportMode = TransportMode.WIFI)
        }
        val controller = buildActivity()
        try {
            val activity = controller.get()
            shadowOf(activity).clearStartedServices()
            val primaryCta = getPrimaryCta(activity)
            assertEquals(activity.getString(R.string.main_minimize), primaryCta.text.toString())

            primaryCta.performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertNull("Minimize must NEVER stop the foreground service", shadowOf(activity).nextStartedService)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `tapping Stop while streaming asks for confirmation before sending ACTION_STOP`() {
        ConnectionStateHolder.update {
            it.copy(phase = ConnectionPhase.STREAMING, transportMode = TransportMode.WIFI)
        }
        val controller = buildActivity()
        try {
            val activity = controller.get()
            shadowOf(activity).clearStartedServices()
            val secondaryCta = getSecondaryCta(activity)
            assertEquals(activity.getString(R.string.action_stop), secondaryCta.text.toString())

            secondaryCta.performClick()
            shadowOf(Looper.getMainLooper()).idle()

            // Must NOT immediately kill an active session without confirmation!
            assertNull("Stop during live streaming should confirm first", shadowOf(activity).nextStartedService)
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            assertNotNull("Expected confirmation dialog before disconnecting active session", dialog)
            assertTrue(dialog.isShowing)

            // Confirming disconnects cleanly
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val stopIntent = shadowOf(activity).nextStartedService
            assertNotNull("Expected ACTION_STOP after user confirms", stopIntent)
            assertEquals(UsbLinkForegroundService.ACTION_STOP, stopIntent!!.action)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `tapping primary CTA immediately after active session ends is guarded against accidental QR camera launch`() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(android.Manifest.permission.NEARBY_WIFI_DEVICES)
        val wm = app.getSystemService(android.net.wifi.WifiManager::class.java)
        @Suppress("DEPRECATION")
        wm.setWifiEnabled(false)
        org.robolectric.shadows.ShadowToast.reset()

        ConnectionStateHolder.update {
            it.copy(phase = ConnectionPhase.STREAMING, transportMode = TransportMode.WIFI)
        }
        val controller = buildActivity()
        try {
            val activity = controller.get()
            val primaryCta = getPrimaryCta(activity)
            assertEquals(activity.getString(R.string.main_minimize), primaryCta.text.toString())

            // Session suddenly drops while user's finger is descending onto "Minimize"
            ConnectionStateHolder.update {
                it.copy(phase = ConnectionPhase.DISCONNECTED, transportMode = TransportMode.WIFI)
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(activity.getString(R.string.main_connect_wifi_qr), primaryCta.text.toString())

            // Tap lands immediately after state transition: startWifiQrFlow must NOT fire!
            primaryCta.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(
                "Expected transition guard to ignore accidental tap right after STREAMING -> DISCONNECTED",
                org.robolectric.shadows.ShadowToast.getLatestToast(),
            )

            // After 1 second cooldown expires, tapping primary CTA runs Wi-Fi QR flow normally.
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
            primaryCta.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(
                "Expected Wi-Fi QR CTA to respond normally after transition guard expires",
                org.robolectric.shadows.ShadowToast.getLatestToast(),
            )
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `displays statusDetail during ATTACHED phase when Wi-Fi handshake is in progress`() {
        ConnectionStateHolder.update {
            it.copy(
                phase = ConnectionPhase.ATTACHED,
                transportMode = TransportMode.WIFI,
                statusDetail = "Подключение к Android_2a6d…",
            )
        }
        val controller = buildActivity()
        try {
            val activity = controller.get()
            val subtitleView = MainActivity::class.java.getDeclaredField("statusSubtitleView")
                .apply { isAccessible = true }
                .get(activity) as TextView
            assertEquals("Подключение к Android_2a6d…", subtitleView.text.toString())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun buildActivity(): org.robolectric.android.controller.ActivityController<MainActivity> {
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent())
        controller.get().getPreferences(android.content.Context.MODE_PRIVATE).edit()
            .putBoolean("onboarding_shown", true)
            .commit()
        return controller.setup()
    }

    private fun getPrimaryCta(activity: MainActivity): MaterialButton =
        MainActivity::class.java.getDeclaredField("primaryCta").apply { isAccessible = true }.get(activity) as MaterialButton

    private fun getSecondaryCta(activity: MainActivity): TextView =
        MainActivity::class.java.getDeclaredField("secondaryCta").apply { isAccessible = true }.get(activity) as TextView
}
