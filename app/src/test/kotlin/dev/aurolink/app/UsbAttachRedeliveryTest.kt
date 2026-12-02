package dev.aurolink.app

import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Bundle
import androidx.preference.PreferenceManager
import dev.aurolink.app.connection.ConnectionPhase
import dev.aurolink.app.connection.ConnectionStateHolder
import dev.aurolink.app.service.UsbLinkForegroundService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UsbAttachRedeliveryTest {

    @After
    fun resetConnectionState() {
        ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.DISCONNECTED) }
    }

    @Test
    fun `recreated activity ignores its old attach while streaming`() {
        val controller = activityController(attachIntent(), ConnectionPhase.STREAMING).setup(Bundle())
        try {
            assertNull(shadowOf(controller.get()).nextStartedService)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `history launch ignores its old attach while attached`() {
        val intent = attachIntent().addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        val controller = activityController(intent, ConnectionPhase.ATTACHED).setup()
        try {
            assertNull(shadowOf(controller.get()).nextStartedService)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `redelivered attach can reconnect when no session is active`() {
        val controller = activityController(attachIntent(), ConnectionPhase.DISCONNECTED).setup(Bundle())
        try {
            assertSessionStart(shadowOf(controller.get()).nextStartedService)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `explicit new attach intent reconnects even while streaming`() {
        val controller = activityController(Intent(), ConnectionPhase.STREAMING).setup()
        try {
            shadowOf(controller.get()).clearStartedServices()

            controller.newIntent(attachIntent())

            assertSessionStart(shadowOf(controller.get()).nextStartedService)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `resume reconnects to an already attached accessory when in error state`() {
        val accessory = mock(UsbAccessory::class.java)
        val usbManager = RuntimeEnvironment.getApplication().getSystemService(UsbManager::class.java)
        shadowOf(usbManager).setAttachedUsbAccessory(accessory)
        shadowOf(usbManager).grantPermission(accessory)
        val controller = activityController(Intent(), ConnectionPhase.ERROR).setup()
        try {
            assertSessionStart(shadowOf(controller.get()).nextStartedService)
        } finally {
            shadowOf(usbManager).setAttachedUsbAccessory(null)
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `resume does not reconnect or crash when attached accessory lacks permission and getSerial throws`() {
        val accessory = mock(UsbAccessory::class.java)
        org.mockito.Mockito.`when`(accessory.serial).thenThrow(SecurityException("User has not given permission"))
        val usbManager = RuntimeEnvironment.getApplication().getSystemService(UsbManager::class.java)
        shadowOf(usbManager).setAttachedUsbAccessory(accessory)
        val controller = activityController(Intent(), ConnectionPhase.DISCONNECTED).setup()
        try {
            assertNull(shadowOf(controller.get()).nextStartedService)
        } finally {
            shadowOf(usbManager).setAttachedUsbAccessory(null)
            controller.pause().stop().destroy()
        }
    }

    private fun activityController(
        intent: Intent,
        phase: ConnectionPhase,
    ): ActivityController<MainActivity> {
        val application = RuntimeEnvironment.getApplication()
        PreferenceManager.getDefaultSharedPreferences(application).edit()
            .putBoolean("update_auto_check", false)
            .commit()
        ConnectionStateHolder.update { it.copy(phase = phase) }
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent)
        controller.get().getPreferences(android.content.Context.MODE_PRIVATE).edit()
            .putBoolean("onboarding_shown", true)
            .commit()
        return controller
    }

    private fun attachIntent(): Intent =
        Intent(UsbManager.ACTION_USB_ACCESSORY_ATTACHED)
            .putExtra(UsbManager.EXTRA_ACCESSORY, mock(UsbAccessory::class.java))

    private fun assertSessionStart(intent: Intent?) {
        assertNotNull(intent)
        assertEquals(UsbLinkForegroundService.ACTION_START_SESSION, intent!!.action)
    }
}
