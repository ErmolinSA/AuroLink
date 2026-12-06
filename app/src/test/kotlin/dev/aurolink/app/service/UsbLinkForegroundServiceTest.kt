package dev.aurolink.app.service

import android.Manifest
import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Looper
import dev.aurolink.app.connection.ConnectionPhase
import dev.aurolink.app.connection.ConnectionStateHolder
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
    fun `projection intent does not request media projection foreground type`() {
        val controller = Robolectric.buildService(
            UsbLinkForegroundService::class.java,
            Intent().setAction(UsbLinkForegroundService.ACTION_PROJECTION_GRANTED)
                .putExtra(UsbLinkForegroundService.EXTRA_RESULT_CODE, 1)
                .putExtra(UsbLinkForegroundService.EXTRA_RESULT_DATA, Intent()),
        ).create()
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val mockSession = mock(dev.aurolink.app.link.CarSession::class.java)
        UsbLinkForegroundService::class.java.getDeclaredField("session").apply {
            isAccessible = true
            set(controller.get(), mockSession)
        }

        try {
            controller.startCommand(0, 1)

            org.mockito.Mockito.verify(mockSession).cancelMirrorRequest()
            assertEquals(emptyList<Int>(), RecordingForegroundServiceShadow.startedTypes)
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
            mockConstruction(dev.aurolink.app.link.CarSession::class.java).use { construction ->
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

    @Test
    fun `exhausted reconnect with no attached accessory resets state to disconnected`() {
        val controller = Robolectric.buildService(UsbLinkForegroundService::class.java).create()
        val service = controller.get()
        ConnectionStateHolder.update {
            it.copy(phase = ConnectionPhase.ERROR, lastError = "openAccessory() returned null", reconnectAttempts = 8)
        }
        UsbLinkForegroundService::class.java.getDeclaredField("pendingAccessory").apply {
            isAccessible = true
            set(service, mock(UsbAccessory::class.java))
        }
        setReconnectAttempts(service, 8)
        try {
            UsbLinkForegroundService::class.java.getDeclaredMethod("scheduleTransportReconnect")
                .apply { isAccessible = true }
                .invoke(service)

            assertEquals(ConnectionPhase.DISCONNECTED, ConnectionStateHolder.snapshot.phase)
            assertEquals(null, ConnectionStateHolder.snapshot.lastError)
            assertEquals(0, ConnectionStateHolder.snapshot.reconnectAttempts)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `beginSession refreshes stale accessory from live UsbManager accessoryList`() {
        val controller = Robolectric.buildService(UsbLinkForegroundService::class.java).create()
        val service = controller.get()
        val staleAccessory = mock(UsbAccessory::class.java)
        val liveAccessory = mock(UsbAccessory::class.java)
        val usbManager = service.getSystemService(UsbManager::class.java)
        shadowOf(usbManager).setAttachedUsbAccessory(liveAccessory)
        shadowOf(usbManager).grantPermission(liveAccessory)
        UsbLinkForegroundService::class.java.getDeclaredField("pendingAccessory").apply {
            isAccessible = true
            set(service, staleAccessory)
        }
        try {
            mockConstruction(dev.aurolink.app.link.CarSession::class.java).use {
                UsbLinkForegroundService::class.java.getDeclaredMethod(
                    "beginSession",
                    UsbAccessory::class.java,
                ).apply { isAccessible = true }.invoke(service, staleAccessory)
            }
            val actualPending = UsbLinkForegroundService::class.java.getDeclaredField("pendingAccessory").apply {
                isAccessible = true
            }.get(service)
            assertEquals(liveAccessory, actualPending)
        } finally {
            shadowOf(usbManager).setAttachedUsbAccessory(null)
            controller.destroy()
        }
    }

    @Test
    fun `beginSession stops cleanly to disconnected when attached accessory lacks USB permission`() {
        val controller = Robolectric.buildService(UsbLinkForegroundService::class.java).create()
        val service = controller.get()
        val attached = mock(UsbAccessory::class.java)
        val usbManager = service.getSystemService(UsbManager::class.java)
        shadowOf(usbManager).setAttachedUsbAccessory(attached)
        ConnectionStateHolder.update {
            it.copy(phase = ConnectionPhase.RECONNECTING, reconnectAttempts = 2, lastError = "read failed: EIO")
        }
        UsbLinkForegroundService::class.java.getDeclaredField("pendingAccessory").apply {
            isAccessible = true
            set(service, attached)
        }
        try {
            UsbLinkForegroundService::class.java.getDeclaredMethod(
                "beginSession",
                UsbAccessory::class.java,
            ).apply { isAccessible = true }.invoke(service, attached)

            assertEquals(ConnectionPhase.DISCONNECTED, ConnectionStateHolder.snapshot.phase)
            assertEquals(null, ConnectionStateHolder.snapshot.lastError)
            assertEquals(0, ConnectionStateHolder.snapshot.reconnectAttempts)
        } finally {
            shadowOf(usbManager).setAttachedUsbAccessory(null)
            controller.destroy()
        }
    }

    @Test
    fun `onTaskRemoved resets active Wi-Fi search state back to disconnected`() {
        val controller = Robolectric.buildService(UsbLinkForegroundService::class.java).create()
        val service = controller.get()
        ConnectionStateHolder.update {
            it.copy(
                phase = ConnectionPhase.RECONNECTING,
                transportMode = dev.aurolink.app.connection.TransportMode.WIFI,
                statusDetail = "Поиск Android_2a6d по Wi-Fi…",
            )
        }
        try {
            service.onTaskRemoved(Intent())
            assertEquals(ConnectionPhase.DISCONNECTED, ConnectionStateHolder.snapshot.phase)
            assertEquals(null, ConnectionStateHolder.snapshot.statusDetail)
            assertEquals(null, ConnectionStateHolder.snapshot.lastError)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `Wi-Fi transient failure schedules reconnect keeping target and stops after ACTION_STOP`() {
        val app = RuntimeEnvironment.getApplication()
        val startIntent = Intent(app, UsbLinkForegroundService::class.java)
            .setAction(UsbLinkForegroundService.ACTION_START_WIFI_SESSION)
            .putExtra(UsbLinkForegroundService.EXTRA_WIFI_TARGET_NAME, "Android_2a6d")
        val controller = Robolectric.buildService(UsbLinkForegroundService::class.java, startIntent).create()
        val service = controller.get()
        var capturedListener: dev.aurolink.app.wifi.WifiDirectConnector.Listener? = null
        try {
            mockConstruction(dev.aurolink.app.wifi.WifiDirectConnector::class.java) { mockConn, ctx ->
                capturedListener = ctx.arguments()[4] as dev.aurolink.app.wifi.WifiDirectConnector.Listener
                org.mockito.Mockito.`when`(mockConn.start()).thenReturn(true)
            }.use { construction ->
                controller.startCommand(0, 1)
                assertEquals(1, construction.constructed().size)

                // Simulate transient P2P timeout failure -> should schedule reconnect attempt 1!
                capturedListener!!.onFailed("Не удалось найти Android_2a6d по Wi-Fi.")
                assertEquals(ConnectionPhase.RECONNECTING, ConnectionStateHolder.snapshot.phase)
                assertEquals(1, ConnectionStateHolder.snapshot.reconnectAttempts)

                // Advance past 2s backoff -> second WifiDirectConnector created for the same target!
                shadowOf(Looper.getMainLooper()).idleFor(3, java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(2, construction.constructed().size)

                // Explicit ACTION_STOP cancels reconnect permanently
                val stopIntent = Intent(app, UsbLinkForegroundService::class.java)
                    .setAction(UsbLinkForegroundService.ACTION_STOP)
                service.onStartCommand(stopIntent, 0, 2)
                capturedListener!!.onFailed("Не удалось найти Android_2a6d по Wi-Fi.")
                shadowOf(Looper.getMainLooper()).idleFor(15, java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(2, construction.constructed().size)
                assertEquals(ConnectionPhase.DISCONNECTED, ConnectionStateHolder.snapshot.phase)
            }
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `Wi-Fi disabled error stops cleanly without scheduling reconnect`() {
        val app = RuntimeEnvironment.getApplication()
        val startIntent = Intent(app, UsbLinkForegroundService::class.java)
            .setAction(UsbLinkForegroundService.ACTION_START_WIFI_SESSION)
            .putExtra(UsbLinkForegroundService.EXTRA_WIFI_TARGET_NAME, "Android_2a6d")
        val controller = Robolectric.buildService(UsbLinkForegroundService::class.java, startIntent).create()
        var capturedListener: dev.aurolink.app.wifi.WifiDirectConnector.Listener? = null
        try {
            mockConstruction(dev.aurolink.app.wifi.WifiDirectConnector::class.java) { mockConn, ctx ->
                capturedListener = ctx.arguments()[4] as dev.aurolink.app.wifi.WifiDirectConnector.Listener
                org.mockito.Mockito.`when`(mockConn.start()).thenReturn(true)
            }.use { construction ->
                controller.startCommand(0, 1)
                capturedListener!!.onFailed("Wi-Fi выключен")

                shadowOf(Looper.getMainLooper()).idleFor(15, java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(1, construction.constructed().size)
                assertEquals(ConnectionPhase.ERROR, ConnectionStateHolder.snapshot.phase)
            }
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `onCarReachable does not persist car IP before CarHello confirms it`() {
        val app = RuntimeEnvironment.getApplication()
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(app).edit().clear().commit()
        val startIntent = Intent(app, UsbLinkForegroundService::class.java)
            .setAction(UsbLinkForegroundService.ACTION_START_WIFI_SESSION)
            .putExtra(UsbLinkForegroundService.EXTRA_WIFI_TARGET_NAME, "Android_2a6d")
        val controller = Robolectric.buildService(UsbLinkForegroundService::class.java, startIntent).create()
        var capturedListener: dev.aurolink.app.wifi.WifiDirectConnector.Listener? = null
        try {
            mockConstruction(dev.aurolink.app.wifi.WifiDirectConnector::class.java) { mockConn, ctx ->
                capturedListener = ctx.arguments()[4] as dev.aurolink.app.wifi.WifiDirectConnector.Listener
                org.mockito.Mockito.`when`(mockConn.start()).thenReturn(true)
            }.use {
                mockConstruction(dev.aurolink.app.link.CarSession::class.java) { mockSession, _ ->
                    org.mockito.Mockito.`when`(mockSession.start()).thenReturn(true)
                }.use {
                    controller.startCommand(0, 1)
                    capturedListener!!.onCarReachable(
                        "192.168.49.41",
                        java.net.InetAddress.getByName("192.168.49.1"),
                        "Android_2a6d",
                    )
                    assertEquals(
                        "Car IP must not be persisted before CarHello ANSWER confirms the host",
                        null,
                        dev.aurolink.app.settings.AppSettings.lastWifiCarIp(app),
                    )
                }
            }
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `Wi-Fi group-formed network failure with active VPN surfaces explicit VPN error after 1 retry`() {
        val app = RuntimeEnvironment.getApplication()
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        val shadowCm = shadowOf(cm)
        val vpnNet = org.robolectric.shadows.ShadowNetwork.newInstance(501)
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

        val startIntent = Intent(app, UsbLinkForegroundService::class.java)
            .setAction(UsbLinkForegroundService.ACTION_START_WIFI_SESSION)
            .putExtra(UsbLinkForegroundService.EXTRA_WIFI_TARGET_NAME, "Android_2a6d")
        val controller = Robolectric.buildService(UsbLinkForegroundService::class.java, startIntent).create()
        var capturedListener: dev.aurolink.app.wifi.WifiDirectConnector.Listener? = null
        try {
            mockConstruction(dev.aurolink.app.wifi.WifiDirectConnector::class.java) { mockConn, ctx ->
                capturedListener = ctx.arguments()[4] as dev.aurolink.app.wifi.WifiDirectConnector.Listener
                org.mockito.Mockito.`when`(mockConn.start()).thenReturn(true)
            }.use { construction ->
                controller.startCommand(0, 1)
                val groupTimeoutReason = "Wi-Fi группа с Android_2a6d создана, но магнитола не ответила по сети."
                // First failure allows 1 retry (attempt 1)
                capturedListener!!.onFailed(groupTimeoutReason)
                assertEquals(ConnectionPhase.RECONNECTING, ConnectionStateHolder.snapshot.phase)
                shadowOf(Looper.getMainLooper()).idleFor(3, java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(2, construction.constructed().size)

                // Second failure while VPN is still active stops and tells user about VPN!
                capturedListener!!.onFailed(groupTimeoutReason)
                assertEquals(ConnectionPhase.ERROR, ConnectionStateHolder.snapshot.phase)
                assertEquals(
                    dev.aurolink.app.wifi.WifiNetworkDiagnostics.vpnBlockedWifiErrorMessage(),
                    ConnectionStateHolder.snapshot.lastError,
                )
            }
        } finally {
            shadowCm.clearAllNetworks()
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
