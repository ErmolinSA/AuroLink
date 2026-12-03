package dev.aurolink.app

import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Looper
import androidx.preference.PreferenceManager
import com.google.android.material.button.MaterialButton
import dev.aurolink.app.connection.ConnectionPhase
import dev.aurolink.app.connection.ConnectionStateHolder
import dev.aurolink.app.connection.TransportMode
import dev.aurolink.app.service.RecordingForegroundServiceShadow
import dev.aurolink.app.service.UsbLinkForegroundService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [RecordingForegroundServiceShadow::class])
class UsbWiredConnectionFlowTest {

    @Before
    fun setUp() {
        RecordingForegroundServiceShadow.reset()
        ConnectionStateHolder.update {
            it.copy(
                phase = ConnectionPhase.DISCONNECTED,
                transportMode = TransportMode.USB,
                lastError = null,
                reconnectAttempts = 0,
                statusDetail = null,
            )
        }
        val usbManager = RuntimeEnvironment.getApplication().getSystemService(UsbManager::class.java)
        shadowOf(usbManager).setAttachedUsbAccessory(null)
    }

    @After
    fun tearDown() {
        val usbManager = RuntimeEnvironment.getApplication().getSystemService(UsbManager::class.java)
        shadowOf(usbManager).setAttachedUsbAccessory(null)
        ConnectionStateHolder.update {
            it.copy(
                phase = ConnectionPhase.DISCONNECTED,
                transportMode = TransportMode.USB,
                lastError = null,
                reconnectAttempts = 0,
                statusDetail = null,
            )
        }
    }

    @Test
    fun `switching from Wi-Fi error to wired USB immediately sets transportMode to USB even if openAccessory fails`() {
        val app = RuntimeEnvironment.getApplication()
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putBoolean("auto_reconnect_usb", false)
            .commit()
        ConnectionStateHolder.update {
            it.copy(
                phase = ConnectionPhase.ERROR,
                transportMode = TransportMode.WIFI,
                lastError = "Wi-Fi failed",
            )
        }
        val accessory = mock(UsbAccessory::class.java).apply {
            `when`(manufacturer).thenReturn("Carbit")
            `when`(model).thenReturn("CarbitDriverOversea")
        }
        val usbManager = app.getSystemService(UsbManager::class.java)
        shadowOf(usbManager).setAttachedUsbAccessory(accessory)
        shadowOf(usbManager).grantPermission(accessory)

        val startIntent = Intent(app, UsbLinkForegroundService::class.java)
            .setAction(UsbLinkForegroundService.ACTION_START_SESSION)
            .putExtra(UsbManager.EXTRA_ACCESSORY, accessory)
        val controller = Robolectric.buildService(UsbLinkForegroundService::class.java, startIntent).create()
        try {
            mockConstruction(dev.aurolink.app.link.CarSession::class.java).use {
                // Default mock CarSession.start() returns false (simulating openAccessory() returned null)
                controller.startCommand(0, 1)
                assertEquals(TransportMode.USB, ConnectionStateHolder.snapshot.transportMode)
            }
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `USB detach broadcast stops wired session after switching from Wi-Fi mode`() {
        val app = RuntimeEnvironment.getApplication()
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putBoolean("auto_reconnect_usb", false)
            .commit()
        ConnectionStateHolder.update {
            it.copy(
                phase = ConnectionPhase.ERROR,
                transportMode = TransportMode.WIFI,
                lastError = "Wi-Fi failed",
            )
        }
        val accessory = mock(UsbAccessory::class.java).apply {
            `when`(manufacturer).thenReturn("Carbit")
            `when`(model).thenReturn("CarbitDriverOversea")
        }
        val usbManager = app.getSystemService(UsbManager::class.java)
        shadowOf(usbManager).setAttachedUsbAccessory(accessory)
        shadowOf(usbManager).grantPermission(accessory)

        val startIntent = Intent(app, UsbLinkForegroundService::class.java)
            .setAction(UsbLinkForegroundService.ACTION_START_SESSION)
            .putExtra(UsbManager.EXTRA_ACCESSORY, accessory)
        val controller = Robolectric.buildService(UsbLinkForegroundService::class.java, startIntent).create()
        try {
            mockConstruction(dev.aurolink.app.link.CarSession::class.java) { mockSession, _ ->
                `when`(mockSession.start()).thenReturn(true)
            }.use {
                controller.startCommand(0, 1)
                assertEquals(TransportMode.USB, ConnectionStateHolder.snapshot.transportMode)

                // Now unplug USB cable
                shadowOf(usbManager).setAttachedUsbAccessory(null)
                app.sendBroadcast(Intent(UsbManager.ACTION_USB_ACCESSORY_DETACHED))
                shadowOf(Looper.getMainLooper()).idleFor(31, TimeUnit.SECONDS)

                assertEquals(ConnectionPhase.DISCONNECTED, ConnectionStateHolder.snapshot.phase)
            }
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `USB permission broadcast granted starts wired USB foreground session`() {
        val app = RuntimeEnvironment.getApplication()
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putBoolean("update_auto_check", false)
            .commit()
        val accessory = mock(UsbAccessory::class.java).apply {
            `when`(manufacturer).thenReturn("Carbit")
            `when`(model).thenReturn("CarbitDriverOversea")
        }
        val usbManager = app.getSystemService(UsbManager::class.java)
        shadowOf(usbManager).setAttachedUsbAccessory(accessory)

        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent())
        controller.get().getPreferences(android.content.Context.MODE_PRIVATE).edit()
            .putBoolean("onboarding_shown", true)
            .commit()
        controller.setup()
        try {
            shadowOf(controller.get()).clearStartedServices()
            val permIntent = Intent("${app.packageName}.USB_PERMISSION")
                .setPackage(app.packageName)
                .putExtra(UsbManager.EXTRA_ACCESSORY, accessory)
                .putExtra(UsbManager.EXTRA_PERMISSION_GRANTED, true)
            app.sendBroadcast(permIntent)
            shadowOf(Looper.getMainLooper()).idle()

            val started = shadowOf(controller.get()).nextStartedService
            assertNotNull("Expected ACTION_START_SESSION after USB permission granted", started)
            assertEquals(UsbLinkForegroundService.ACTION_START_SESSION, started!!.action)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `live USB poll detects newly attached permitted accessory and starts session`() {
        val app = RuntimeEnvironment.getApplication()
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putBoolean("update_auto_check", false)
            .putBoolean("auto_reconnect_usb", true)
            .commit()
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent())
        controller.get().getPreferences(android.content.Context.MODE_PRIVATE).edit()
            .putBoolean("onboarding_shown", true)
            .commit()
        controller.setup()
        try {
            shadowOf(controller.get()).clearStartedServices()

            // User plugs in USB cable while MainActivity is open (no ACTION_USB_ACCESSORY_ATTACHED delivered)
            val accessory = mock(UsbAccessory::class.java).apply {
                `when`(manufacturer).thenReturn("Carbit")
                `when`(model).thenReturn("CarbitDriverOversea")
            }
            val usbManager = app.getSystemService(UsbManager::class.java)
            shadowOf(usbManager).setAttachedUsbAccessory(accessory)
            shadowOf(usbManager).grantPermission(accessory)

            shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)

            val started = shadowOf(controller.get()).nextStartedService
            assertNotNull("Expected live USB poll to auto-start permitted accessory", started)
            assertEquals(UsbLinkForegroundService.ACTION_START_SESSION, started!!.action)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `unpermitted attached USB accessory shows Connect USB button instead of Wi-Fi QR`() {
        val app = RuntimeEnvironment.getApplication()
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putBoolean("update_auto_check", false)
            .commit()
        val accessory = mock(UsbAccessory::class.java).apply {
            `when`(manufacturer).thenReturn("Carbit")
            `when`(model).thenReturn("CarbitDriverOversea")
        }
        val usbManager = app.getSystemService(UsbManager::class.java)
        shadowOf(usbManager).setAttachedUsbAccessory(accessory)

        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent())
        controller.get().getPreferences(android.content.Context.MODE_PRIVATE).edit()
            .putBoolean("onboarding_shown", true)
            .commit()
        controller.setup()
        try {
            val primaryCta = MainActivity::class.java.getDeclaredField("primaryCta")
                .apply { isAccessible = true }
                .get(controller.get()) as MaterialButton
            assertEquals(controller.get().getString(R.string.main_reconnect_usb), primaryCta.text.toString())
            assertNull(shadowOf(controller.get()).nextStartedService)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `beginSession resets to DISCONNECTED when attached USB accessory lost one-time permission`() {
        val app = RuntimeEnvironment.getApplication()
        val accessory = mock(UsbAccessory::class.java).apply {
            `when`(manufacturer).thenReturn("Carbit")
            `when`(model).thenReturn("CarbitDriverOversea")
        }
        val usbManager = app.getSystemService(UsbManager::class.java)
        shadowOf(usbManager).setAttachedUsbAccessory(accessory)
        // Permission NOT granted

        ConnectionStateHolder.update {
            it.copy(phase = ConnectionPhase.RECONNECTING, transportMode = TransportMode.USB)
        }
        val controller = Robolectric.buildService(UsbLinkForegroundService::class.java).create()
        try {
            UsbLinkForegroundService::class.java
                .getDeclaredMethod("beginSession", UsbAccessory::class.java)
                .apply { isAccessible = true }
                .invoke(controller.get(), accessory)

            assertEquals(ConnectionPhase.DISCONNECTED, ConnectionStateHolder.snapshot.phase)
        } finally {
            controller.destroy()
        }
    }
}
