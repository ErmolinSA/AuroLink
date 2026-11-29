package dev.caraalink.service

import android.Manifest
import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Looper
import dev.caraalink.connection.ConnectionPhase
import dev.caraalink.connection.ConnectionStateHolder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.verify
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowService

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [RecordingForegroundServiceShadow::class])
class UsbLinkForegroundServiceTest {

    @Before
    fun resetConnectionState() {
        ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.DISCONNECTED) }
        RecordingForegroundServiceShadow.reset()
    }

    @After
    fun clearConnectionState() {
        ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.DISCONNECTED) }
    }

    @Test
    fun `healthy streaming refills the transport reconnect budget`() {
        val controller = Robolectric.buildService(UsbLinkForegroundService::class.java).create()
        val service = controller.get()
        setReconnectAttempts(service, 3)
        try {
            ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.STREAMING) }
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(0, getReconnectAttempts(service))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `granted audio permission starts connected and microphone foreground types`() {
        val controller = startSniffer(microphoneGranted = true)

        try {
            assertEquals(
                listOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE),
                RecordingForegroundServiceShadow.startedTypes,
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    @Config(sdk = [29], shadows = [RecordingForegroundServiceShadow::class])
    fun `API 29 does not request the unavailable microphone foreground type`() {
        val controller = startSniffer(microphoneGranted = true)

        try {
            assertEquals(
                listOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE),
                RecordingForegroundServiceShadow.startedTypes,
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `microphone foreground refusal falls back to connected device`() {
        RecordingForegroundServiceShadow.refuseMicrophone = true
        val controller = startSniffer(microphoneGranted = true)

        try {
            assertEquals(
                listOf(
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                ),
                RecordingForegroundServiceShadow.startedTypes,
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `media projection start preserves connected and microphone types`() {
        val controller = Robolectric.buildService(
            UsbLinkForegroundService::class.java,
            Intent().setAction(UsbLinkForegroundService.ACTION_PROJECTION_GRANTED)
                .putExtra(UsbLinkForegroundService.EXTRA_RESULT_CODE, 1)
                .putExtra(UsbLinkForegroundService.EXTRA_RESULT_DATA, Intent()),
        ).create()
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.RECORD_AUDIO)
        UsbLinkForegroundService::class.java.getDeclaredField("session").apply {
            isAccessible = true
            set(controller.get(), mock(dev.caraalink.link.CarSession::class.java))
        }

        try {
            controller.startCommand(0, 1)

            assertEquals(
                listOf(
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                ),
                RecordingForegroundServiceShadow.startedTypes,
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `failed session start releases the newly created session`() {
        val controller = Robolectric.buildService(UsbLinkForegroundService::class.java).create()
        val accessory = mock(UsbAccessory::class.java)
        UsbLinkForegroundService::class.java.getDeclaredField("pendingAccessory").apply {
            isAccessible = true
            set(controller.get(), accessory)
        }
        try {
            mockConstruction(dev.caraalink.link.CarSession::class.java).use { construction ->
                UsbLinkForegroundService::class.java.getDeclaredMethod(
                    "beginSession",
                    UsbAccessory::class.java,
                ).apply { isAccessible = true }.invoke(controller.get(), accessory)

                verify(construction.constructed().single()).stop()
            }
        } finally {
            controller.destroy()
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "ru", shadows = [RecordingForegroundServiceShadow::class])
    fun `scheduled reconnect exposes its attempt in state and notification`() {
        val controller = Robolectric.buildService(UsbLinkForegroundService::class.java).create()
        UsbLinkForegroundService::class.java.getDeclaredField("pendingAccessory").apply {
            isAccessible = true
            set(controller.get(), mock(UsbAccessory::class.java))
        }
        try {
            UsbLinkForegroundService::class.java.getDeclaredMethod("scheduleTransportReconnect")
                .apply { isAccessible = true }
                .invoke(controller.get())

            assertEquals(ConnectionPhase.RECONNECTING, ConnectionStateHolder.snapshot.phase)
            assertEquals(1, ConnectionStateHolder.snapshot.reconnectAttempts)
            val notification = controller.get().getSystemService(android.app.NotificationManager::class.java)
                .activeNotifications.single { it.id == 1 }.notification
            assertEquals(
                "Переподключение (попытка 1)…",
                notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString(),
            )
        } finally {
            controller.destroy()
        }
    }

    private fun startSniffer(microphoneGranted: Boolean) =
        Robolectric.buildService(
            UsbLinkForegroundService::class.java,
            Intent().setAction(UsbLinkForegroundService.ACTION_START_SNIFFER)
                .putExtra(UsbManager.EXTRA_ACCESSORY, mock(UsbAccessory::class.java)),
        ).create().also {
            val permissions = shadowOf(RuntimeEnvironment.getApplication())
            if (microphoneGranted) {
                permissions.grantPermissions(Manifest.permission.RECORD_AUDIO)
            } else {
                permissions.denyPermissions(Manifest.permission.RECORD_AUDIO)
            }
        }.startCommand(0, 1)

    private fun setReconnectAttempts(service: UsbLinkForegroundService, value: Int) {
        UsbLinkForegroundService::class.java.getDeclaredField("transportReconnectAttempts").apply {
            isAccessible = true
            setInt(service, value)
        }
    }

    private fun getReconnectAttempts(service: UsbLinkForegroundService): Int =
        UsbLinkForegroundService::class.java.getDeclaredField("transportReconnectAttempts").apply {
            isAccessible = true
        }.getInt(service)
}

@Implements(Service::class)
class RecordingForegroundServiceShadow : ShadowService() {

    @Implementation
    override fun startForeground(id: Int, notification: Notification, foregroundServiceType: Int) {
        startedTypes += foregroundServiceType
        if (refuseMicrophone && foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0) {
            throw SecurityException("microphone foreground start refused")
        }
    }

    companion object {
        val startedTypes = mutableListOf<Int>()
        var refuseMicrophone = false

        fun reset() {
            startedTypes.clear()
            refuseMicrophone = false
        }
    }
}
