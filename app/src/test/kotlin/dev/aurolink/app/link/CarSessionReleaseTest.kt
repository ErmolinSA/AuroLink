package dev.aurolink.app.link

import android.content.Context
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.ParcelFileDescriptor
import android.os.Looper
import dev.aurolink.app.aa.AaReconnectBus
import dev.aurolink.app.aa.AaSessionProbe
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.spy
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CarSessionReleaseTest {

    @Before
    fun clearAndroidAutoState() {
        AaReconnectBus.onVideoSettingsChanged = null
        AaSessionProbe.active?.stop()
    }

    @After
    fun stopAndroidAutoWorkers() {
        AaReconnectBus.onVideoSettingsChanged = null
        AaSessionProbe.active?.stop()
        aaWorkers().forEach { it.interrupt() }
    }

    @Test
    fun `released session cannot reopen Android Auto`() {
        val session = newSession()
        release(session)

        openAndroidAuto(session)

        assertTrue(aaWorkers().isEmpty())
    }

    @Test
    fun `release cancels a settings reopen that is already queued`() {
        val session = newSession()
        showAaSurface(session)
        shadowOf(Looper.getMainLooper()).idle()
        AaReconnectBus.onVideoSettingsChanged!!.invoke()

        release(session)
        shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS)

        assertTrue(aaWorkers().isEmpty())
    }

    @Test
    fun `settings restart suspends the watchdog until the session reopens`() {
        val session = newSession()
        val watchdog = field(session, "aaWatchdog") as Handler
        val tick = field(session, "aaWatchdogTick") as Runnable
        showAaSurface(session)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(watchdog.hasCallbacks(tick))
        try {
            AaReconnectBus.onVideoSettingsChanged!!.invoke()

            assertFalse(watchdog.hasCallbacks(tick))
        } finally {
            watchdog.removeCallbacksAndMessages(null)
            release(session)
        }
    }

    @Test
    fun `successful attach clears the visible reconnect attempt count`() {
        val context = spy(RuntimeEnvironment.getApplication())
        val usbManager = mock(UsbManager::class.java)
        doReturn(usbManager).`when`(context).getSystemService(Context.USB_SERVICE)
        val descriptor = mock(ParcelFileDescriptor::class.java)
        org.mockito.Mockito.`when`(descriptor.fileDescriptor).thenReturn(java.io.FileDescriptor())
        org.mockito.Mockito.`when`(usbManager.openAccessory(sessionAccessory)).thenReturn(descriptor)
        dev.aurolink.app.connection.ConnectionStateHolder.update {
            dev.aurolink.app.connection.ConnectionSnapshot(
                phase = dev.aurolink.app.connection.ConnectionPhase.RECONNECTING,
                reconnectAttempts = 3,
            )
        }
        val session = newSession(context)
        try {
            mockConstruction(CarFeatures::class.java).use {
                mockConstruction(AdbTransport::class.java).use {
                    assertTrue(session.start())
                    org.junit.Assert.assertEquals(
                        0,
                        dev.aurolink.app.connection.ConnectionStateHolder.snapshot.reconnectAttempts,
                    )
                }
            }
        } finally {
            release(session)
            shadowOf(Looper.getMainLooper()).idle()
            dev.aurolink.app.connection.ConnectionStateHolder.update {
                dev.aurolink.app.connection.ConnectionSnapshot()
            }
        }
    }

    private val sessionAccessory = mock(UsbAccessory::class.java)

    private fun newSession(context: Context = RuntimeEnvironment.getApplication()): CarSession = CarSession(
        context,
        sessionAccessory,
        object : CarSession.PhoneActions {
            override fun requestScreenCapture() = Unit
            override fun back() = Unit
        },
    ) {}

    private fun release(session: CarSession) {
        CarSession::class.java.getDeclaredMethod("release").apply { isAccessible = true }.invoke(session)
    }

    private fun openAndroidAuto(session: CarSession) {
        CarSession::class.java.getDeclaredMethod("openAndroidAuto").apply { isAccessible = true }.invoke(session)
    }

    private fun showAaSurface(session: CarSession) {
        CarSession::class.java.getDeclaredMethod("showAaSurface").apply { isAccessible = true }.invoke(session)
        assertNotNull(AaReconnectBus.onVideoSettingsChanged)
    }

    private fun field(session: CarSession, name: String): Any =
        CarSession::class.java.getDeclaredField(name).apply { isAccessible = true }.get(session)!!

    private fun aaWorkers(): List<Thread> = Thread.getAllStackTraces().keys.filter {
        it.name == "AA-server-check" && it.isAlive
    }
}
