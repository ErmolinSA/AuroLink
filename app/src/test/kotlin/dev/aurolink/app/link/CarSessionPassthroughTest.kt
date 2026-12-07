package dev.aurolink.app.link

import android.hardware.usb.UsbAccessory
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.Surface
import androidx.preference.PreferenceManager
import dev.aurolink.app.aa.AaReconnectBus
import dev.aurolink.app.aa.AaSessionProbe
import dev.aurolink.app.video.CarVideoEncoder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CarSessionPassthroughTest {

    private val accessory = mock(UsbAccessory::class.java)
    private val sessionsToRelease = mutableListOf<CarSession>()

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        PreferenceManager.getDefaultSharedPreferences(app).edit().clear().commit()
        CarScreenInfo.clearBluetoothAddress()
        AaReconnectBus.onVideoSettingsChanged = null
        AaSessionProbe.active?.stop()
    }

    @After
    fun tearDown() {
        sessionsToRelease.forEach { release(it) }
        sessionsToRelease.clear()
        AaReconnectBus.onVideoSettingsChanged = null
        AaSessionProbe.active?.stop()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun newSession(): CarSession = CarSession(
        RuntimeEnvironment.getApplication(),
        accessory,
        object : CarSession.PhoneActions {
            override fun requestScreenCapture() = Unit
            override fun back() = Unit
        },
    ) {}.also { sessionsToRelease += it }

    private fun capture(w: Int, h: Int) = CaptureConfig(
        width = w,
        height = h,
        wantFps = 0,
        wantEncoder = 2,
        bitRate = 6_000_000,
        orientation = 0,
        displayId = 0,
        supportExtendProtocol = 0,
    )

    private fun mockEncoders() = mockConstruction(CarVideoEncoder::class.java) { mock, _ ->
        `when`(mock.inputSurface).thenReturn(mock(Surface::class.java))
    }

    @Test
    fun `cold 1920x1080 capture config enters AA_PASSTHROUGH without constructing CarVideoEncoder`() {
        val session = newSession()
        mockEncoders().use { encoders ->
            session.onCaptureConfig(capture(1920, 1080))

            assertTrue("Expected zero CarVideoEncoder allocations in cold passthrough", encoders.constructed().isEmpty())
            assertEquals("AA_PASSTHROUGH", session.videoSourceModeNameForTest())
            assertTrue("onStartVideo must succeed in AA_PASSTHROUGH", session.onStartVideo())
        }
    }

    @Test
    fun `cold start with auto-start disabled and server offline falls back immediately to ENCODER`() {
        val app = RuntimeEnvironment.getApplication()
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putBoolean("auto_start_head_unit_server", false)
            .commit()
        val session = newSession()
        mockEncoders().use { encoders ->
            session.onCaptureConfig(capture(1920, 1080))

            assertEquals(1, encoders.constructed().size)
            assertEquals("ENCODER", session.videoSourceModeNameForTest())
        }
    }

    @Test
    fun `cold-start passthrough falls back to ENCODER after 6 seconds if no AA video arrives`() {
        val session = newSession()
        val fakeProbe = mock(AaSessionProbe::class.java)
        `when`(fakeProbe.isAlive).thenReturn(true)
        `when`(fakeProbe.hasReceivedVideo).thenReturn(false)
        setField(session, "ownedAaProbe", fakeProbe)
        mockEncoders().use { encoders ->
            session.onCaptureConfig(capture(1920, 1080))
            assertEquals("AA_PASSTHROUGH", session.videoSourceModeNameForTest())

            // C3: while openingAa is true, fallback defers instead of aborting Head Unit Server launch
            setField(session, "openingAa", true)
            shadowOf(Looper.getMainLooper()).idleFor(6_500, TimeUnit.MILLISECONDS)
            assertEquals("AA_PASSTHROUGH", session.videoSourceModeNameForTest())

            // Once openingAa finishes and still no video arrives after 6s, falls back to ENCODER
            setField(session, "openingAa", false)
            shadowOf(Looper.getMainLooper()).idleFor(6_500, TimeUnit.MILLISECONDS)

            assertEquals("ENCODER", session.videoSourceModeNameForTest())
            assertEquals(1, encoders.constructed().size)
        }
    }

    @Test
    fun `mid-session climate bar resize switches AA_PASSTHROUGH to ENCODER without stopping live probe`() {
        val session = newSession()
        val fakeProbe = mock(AaSessionProbe::class.java)
        `when`(fakeProbe.isAlive).thenReturn(true)
        `when`(fakeProbe.hasReceivedVideo).thenReturn(true)
        `when`(fakeProbe.negotiatedConfig).thenReturn(
            dev.aurolink.app.aa.AaServiceDiscovery.Config(
                resolution = dev.aurolink.app.aa.AaServiceDiscovery.AaResolution.R1920X1080,
                widthMargin = 0,
                heightMargin = 0,
            ),
        )
        setField(session, "ownedAaProbe", fakeProbe)
        mockEncoders().use { encoders ->
            session.onCaptureConfig(capture(1920, 1080))
            assertEquals("AA_PASSTHROUGH", session.videoSourceModeNameForTest())

            // Climate bar shrinks viewport to 1920x960 mid-session
            session.onCaptureConfig(capture(1920, 960))
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals("ENCODER", session.videoSourceModeNameForTest())
            assertEquals(1, encoders.constructed().size)
            verify(fakeProbe, never()).stop()
            // I1: live session margins must remain 0x0 from negotiatedConfig, not recomputed 120px crop
            val display = getField(session, "display") as dev.aurolink.app.video.CarDisplay
            val margin = dev.aurolink.app.video.CarDisplay::class.java.getDeclaredField("aaMargin")
                .apply { isAccessible = true }.get(display)
            assertEquals(0 to 0, margin)
        }
    }

    @Test
    fun `resize to another supported resolution still uses the live negotiated AA config`() {
        val session = newSession()
        val fakeProbe = mock(AaSessionProbe::class.java)
        `when`(fakeProbe.isAlive).thenReturn(true)
        `when`(fakeProbe.hasReceivedVideo).thenReturn(true)
        `when`(fakeProbe.negotiatedConfig).thenReturn(
            dev.aurolink.app.aa.AaServiceDiscovery.Config(
                resolution = dev.aurolink.app.aa.AaServiceDiscovery.AaResolution.R1920X1080,
                widthMargin = 0,
                heightMargin = 0,
            ),
        )
        setField(session, "ownedAaProbe", fakeProbe)
        mockEncoders().use { encoders ->
            session.onCaptureConfig(capture(1920, 1080))
            assertEquals("AA_PASSTHROUGH", session.videoSourceModeNameForTest())

            session.onCaptureConfig(capture(1280, 720))
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals("ENCODER", session.videoSourceModeNameForTest())
            assertEquals(1, encoders.constructed().size)
            verify(fakeProbe, never()).stop()
        }
    }

    @Test
    fun `active static passthrough is not restarted by the video stall watchdog`() {
        val session = newSession()
        val fakeProbe = mock(AaSessionProbe::class.java)
        `when`(fakeProbe.isAlive).thenReturn(true)
        `when`(fakeProbe.isConnectionActive).thenReturn(true)
        `when`(fakeProbe.hasReceivedVideo).thenReturn(true)
        `when`(fakeProbe.videoFocusMode).thenReturn(1)
        `when`(fakeProbe.lastVideoFrameAt).thenReturn(android.os.SystemClock.elapsedRealtime() - 11_000)
        `when`(fakeProbe.negotiatedConfig).thenReturn(
            dev.aurolink.app.aa.AaServiceDiscovery.Config(
                resolution = dev.aurolink.app.aa.AaServiceDiscovery.AaResolution.R1920X1080,
                widthMargin = 0,
                heightMargin = 0,
            ),
        )
        setField(session, "ownedAaProbe", fakeProbe)
        mockEncoders().use {
            session.onCaptureConfig(capture(1920, 1080))
            assertEquals("AA_PASSTHROUGH", session.videoSourceModeNameForTest())

            (getField(session, "aaWatchdogTick") as Runnable).run()

            verify(fakeProbe, never()).stop()
            assertFalse(getField(session, "aaRestartPending") as Boolean)
        }
    }

    @Test
    fun `Rule A never schedules starvation IDR injection during AA_PASSTHROUGH pull silence`() {
        val session = newSession()
        mockEncoders().use {
            session.onCaptureConfig(capture(1920, 1080))
            assertEquals("AA_PASSTHROUGH", session.videoSourceModeNameForTest())

            val stream = FakeStream()
            session.onDataStreamOpen(stream)
            session.onFrameRequested(stream)

            val watchdog = getField(session, "watchdog") as Handler
            val starvation = getField(session, "starvationRunnable") as Runnable
            assertFalse("Starvation IDR injection must not run in passthrough", watchdog.hasCallbacks(starvation))
        }
    }

    @Test
    fun `Rule B downgrades AA_PASSTHROUGH to ENCODER and blacklists session if no IDR arrives within 2500ms after stream reopen`() {
        val session = newSession()
        val fakeProbe = mock(AaSessionProbe::class.java)
        `when`(fakeProbe.isAlive).thenReturn(true)
        `when`(fakeProbe.hasReceivedVideo).thenReturn(true)
        setField(session, "ownedAaProbe", fakeProbe)
        mockEncoders().use { encoders ->
            session.onCaptureConfig(capture(1920, 1080))
            assertEquals("AA_PASSTHROUGH", session.videoSourceModeNameForTest())

            // Simulate mid-session reopen (at least one frame was already sent earlier)
            setField(session, "framesSent", 5L)
            val stream = FakeStream()
            session.onDataStreamOpen(stream)
            shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)

            assertEquals("ENCODER", session.videoSourceModeNameForTest())
            assertTrue(session.isPassthroughBlacklistedForTest())
            assertEquals(1, encoders.constructed().size)
            verify(fakeProbe, never()).stop()
        }
    }

    @Test
    fun `C2 cold-start onDataStreamOpen replays cached video instead of falsely blacklisting passthrough`() {
        val session = newSession()
        val fakeProbe = mock(AaSessionProbe::class.java)
        `when`(fakeProbe.isAlive).thenReturn(true)
        `when`(fakeProbe.hasReceivedVideo).thenReturn(true)
        setField(session, "ownedAaProbe", fakeProbe)
        mockEncoders().use { encoders ->
            session.onCaptureConfig(capture(1920, 1080))
            assertEquals("AA_PASSTHROUGH", session.videoSourceModeNameForTest())

            // First tcp:10920 open before any frame has been sent (framesSent == 0)
            val stream = FakeStream()
            session.onDataStreamOpen(stream)
            shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)

            assertEquals("AA_PASSTHROUGH", session.videoSourceModeNameForTest())
            assertFalse("Cold-start data stream open must not blacklist passthrough", session.isPassthroughBlacklistedForTest())
            assertTrue(encoders.constructed().isEmpty())
            verify(fakeProbe).replayCachedRawVideoTo(anyRawSink())
        }
    }

    private fun anyRawSink(): (Boolean, ByteArray, Boolean) -> Unit {
        org.mockito.Mockito.any<(Boolean, ByteArray, Boolean) -> Unit>()
        return { _, _, _ -> }
    }

    @Test
    fun `C1 dead ownedAaProbe is cleared and exitToHome clears AaReconnectBus`() {
        val session = newSession()
        val deadProbe = mock(AaSessionProbe::class.java)
        `when`(deadProbe.isAlive).thenReturn(false)
        setField(session, "ownedAaProbe", deadProbe)
        mockEncoders().use { encoders ->
            session.onCaptureConfig(capture(1920, 1080))
            // Dead probe must not trap BACK key or keep passthrough black
            session.onKey(MirrorControlChannel.KEY_BACK)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals("ENCODER", session.videoSourceModeNameForTest())
            assertEquals(1, encoders.constructed().size)
            org.junit.Assert.assertNull(AaReconnectBus.onVideoSettingsChanged)
        }
    }

    @Test
    fun `onKey forwards BACK and HOME to active AA probe in AA mode`() {
        val session = newSession()
        val fakeProbe = mock(AaSessionProbe::class.java)
        `when`(fakeProbe.isAlive).thenReturn(true)
        setField(session, "ownedAaProbe", fakeProbe)
        mockEncoders().use {
            session.onCaptureConfig(capture(1920, 1080))

            session.onKey(MirrorControlChannel.KEY_BACK)
            session.onKey(MirrorControlChannel.KEY_HOME)

            verify(fakeProbe).sendKeyEvent(KeyEvent.KEYCODE_BACK)
            verify(fakeProbe).sendKeyEvent(KeyEvent.KEYCODE_HOME)
        }
    }

    @Test
    fun `encoder callbacks arriving during start survive frame state initialization`() {
        val app = RuntimeEnvironment.getApplication()
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putBoolean("auto_start_head_unit_server", false).commit()
        val session = newSession()
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x2a)
        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 1)
        mockConstruction(CarVideoEncoder::class.java) { mock, construction ->
            @Suppress("UNCHECKED_CAST")
            val frameCallback = construction.arguments()[4] as (ByteArray, Boolean, Boolean) -> Unit
            `when`(mock.inputSurface).thenReturn(mock(Surface::class.java))
            org.mockito.Mockito.doAnswer {
                frameCallback(sps, true, false)
                frameCallback(idr, false, true)
                null
            }.`when`(mock).start()
        }.use {
            session.onCaptureConfig(capture(1920, 960))

            val actualConfig = CarSession::class.java.getDeclaredField("codecConfig")
                .apply { isAccessible = true }.get(session) as? ByteArray
            val actualKeyframe = CarSession::class.java.getDeclaredField("lastKeyFrame")
                .apply { isAccessible = true }.get(session) as? ByteArray
            assertEquals(sps.toList(), actualConfig?.toList())
            assertEquals(idr.toList(), actualKeyframe?.toList())
        }
    }

    @Test
    fun `encoder callback after release cannot mutate a new lifecycle`() {
        val app = RuntimeEnvironment.getApplication()
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putBoolean("auto_start_head_unit_server", false).commit()
        val session = newSession()
        var callback: ((ByteArray, Boolean, Boolean) -> Unit)? = null
        mockConstruction(CarVideoEncoder::class.java) { mock, construction ->
            @Suppress("UNCHECKED_CAST")
            callback = construction.arguments()[4] as (ByteArray, Boolean, Boolean) -> Unit
            `when`(mock.inputSurface).thenReturn(mock(Surface::class.java))
        }.use {
            session.onCaptureConfig(capture(1920, 960))
            release(session)

            callback!!.invoke(byteArrayOf(0, 0, 0, 1, 0x65, 9), false, true)

            assertEquals(0L, getField(session, "framesEncoded"))
            assertEquals(null, CarSession::class.java.getDeclaredField("lastKeyFrame")
                .apply { isAccessible = true }.get(session))
        }
    }

    @Test
    fun `starvation timer survives waiting for IDR with pending pull requests`() {
        val app = RuntimeEnvironment.getApplication()
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putBoolean("auto_start_head_unit_server", false).commit()
        val session = newSession()
        mockEncoders().use { encoders ->
            session.onCaptureConfig(capture(1920, 960))
            setField(session, "dataStream", FakeStream())
            setField(session, "pendingRequests", 2)
            setField(session, "waitingForKey", true)
            setField(session, "oldestPendingAtMs", android.os.SystemClock.elapsedRealtime() - 1_000)
            setField(session, "lastKeyFrameRequestMs", -1_000L)
            val watchdog = getField(session, "watchdog") as Handler
            val starvation = getField(session, "starvationRunnable") as Runnable

            starvation.run()

            assertTrue("Pending pull requests need a new starvation deadline", watchdog.hasCallbacks(starvation))
            verify(encoders.constructed().single()).requestKeyFrame()
        }
    }

    @Test
    fun `dropped USB packet does not mark codec config or frame as sent`() {
        val session = newSession()
        val stream = mock(MirrorStream::class.java)
        val config = byteArrayOf(0, 0, 0, 1, 0x67)
        val frame = byteArrayOf(0, 0, 0, 1, 0x65, 1)
        setField(session, "codecConfig", config)
        setField(session, "configSent", false)
        setField(session, "waitingForKey", false)
        setField(session, "framesSent", 10L)

        CarSession::class.java.getDeclaredMethod(
            "sendFrameLocked",
            MirrorStream::class.java,
            ByteArray::class.java,
        ).apply { isAccessible = true }.invoke(session, stream, frame)

        assertFalse(getField(session, "configSent") as Boolean)
        assertTrue(getField(session, "waitingForKey") as Boolean)
        assertTrue(getField(session, "discardingUntilKeyframe") as Boolean)
        assertEquals(10L, getField(session, "framesSent"))
    }

    @Test
    fun `new codec config discards old queued video and waits for its own IDR`() {
        val session = newSession()
        @Suppress("UNCHECKED_CAST")
        val queue = getField(session, "pullQueue") as java.util.ArrayDeque<ByteArray>
        queue.add(byteArrayOf(9))
        setField(session, "configSent", true)
        setField(session, "waitingForKey", false)
        setField(session, "discardingUntilKeyframe", false)
        setField(session, "lastKeyFrame", byteArrayOf(8))
        setField(session, "lastSentFrame", byteArrayOf(7))
        val newConfig = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x2a)

        CarSession::class.java.getDeclaredMethod(
            "deliverVideoFrame",
            ByteArray::class.java,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
            .invoke(session, newConfig, true, false, false)

        assertFalse(getField(session, "configSent") as Boolean)
        assertTrue(getField(session, "waitingForKey") as Boolean)
        assertTrue(getField(session, "discardingUntilKeyframe") as Boolean)
        assertTrue(queue.isEmpty())
        assertEquals(null, CarSession::class.java.getDeclaredField("lastKeyFrame")
            .apply { isAccessible = true }.get(session))
        assertEquals(null, CarSession::class.java.getDeclaredField("lastSentFrame")
            .apply { isAccessible = true }.get(session))
    }

    @Test
    fun `codec config arms Rule B only after passthrough streaming has started`() {
        val session = newSession()
        val config = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x2a)
        mockEncoders().use {
            session.onCaptureConfig(capture(1920, 1080))
            val watchdog = getField(session, "aaWatchdog") as Handler
            val timeout = getField(session, "passthroughIdrTimeoutRunnable") as Runnable
            val deliver = CarSession::class.java.getDeclaredMethod(
                "deliverVideoFrame",
                ByteArray::class.java,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            ).apply { isAccessible = true }

            deliver.invoke(session, config, true, false, true)
            assertFalse("Cold SPS/PPS must not arm Rule B", watchdog.hasCallbacks(timeout))

            setField(session, "dataStream", FakeStream())
            setField(session, "framesSent", 5L)
            deliver.invoke(session, config, true, false, true)
            assertTrue("An active stream needs Rule B protection", watchdog.hasCallbacks(timeout))
        }
    }

    @Test
    fun `closed stream cannot publish STREAMING after session release`() {
        val session = newSession()
        dev.aurolink.app.connection.ConnectionStateHolder.update {
            dev.aurolink.app.connection.ConnectionSnapshot()
        }
        try {
            release(session)
            val stream = FakeStream().apply { close() }

            session.onDataStreamOpen(stream)

            assertEquals(null, CarSession::class.java.getDeclaredField("dataStream")
                .apply { isAccessible = true }.get(session))
            assertFalse(
                dev.aurolink.app.connection.ConnectionStateHolder.snapshot.phase ==
                    dev.aurolink.app.connection.ConnectionPhase.STREAMING,
            )
        } finally {
            dev.aurolink.app.connection.ConnectionStateHolder.update {
                dev.aurolink.app.connection.ConnectionSnapshot()
            }
        }
    }

    @Test
    fun `state notification is delivered outside lifecycleLock`() {
        val session = newSession()
        val lifecycleLock = getField(session, "lifecycleLock")
        var holdsLock: Boolean? = null
        val listener: (dev.aurolink.app.connection.ConnectionSnapshot) -> Unit = {
            holdsLock = Thread.holdsLock(lifecycleLock)
        }
        dev.aurolink.app.connection.ConnectionStateHolder.addListener(listener)
        try {
            session.onDataStreamOpen(FakeStream())

            assertEquals(false, holdsLock)
        } finally {
            dev.aurolink.app.connection.ConnectionStateHolder.removeListener(listener)
            dev.aurolink.app.connection.ConnectionStateHolder.update {
                dev.aurolink.app.connection.ConnectionSnapshot()
            }
        }
    }

    @Test
    fun `mirror consent is single flight and denial allows a new request`() {
        var requests = 0
        val session = CarSession(
            RuntimeEnvironment.getApplication(),
            accessory,
            object : CarSession.PhoneActions {
                override fun requestScreenCapture() {
                    requests++
                }

                override fun back() = Unit
            },
        ) {}.also { sessionsToRelease += it }
        val openMirror = CarSession::class.java.getDeclaredMethod("openMirror")
            .apply { isAccessible = true }

        openMirror.invoke(session)
        openMirror.invoke(session)
        assertEquals(1, requests)

        session.cancelMirrorRequest()
        openMirror.invoke(session)
        assertEquals(2, requests)
    }

    @Test
    fun `pull queue overflow while car is paused does not blacklist passthrough until car resumes pulling`() {
        val session = newSession()
        val fakeProbe = mock(AaSessionProbe::class.java)
        `when`(fakeProbe.isAlive).thenReturn(true)
        `when`(fakeProbe.hasReceivedVideo).thenReturn(true)
        setField(session, "ownedAaProbe", fakeProbe)
        mockEncoders().use { encoders ->
            session.onCaptureConfig(capture(1920, 1080))
            val stream = FakeStream()
            session.onDataStreamOpen(stream)
            setField(session, "waitingForKey", false)
            setField(session, "pendingRequests", 0)

            val deliver = CarSession::class.java.getDeclaredMethod(
                "deliverVideoFrame",
                ByteArray::class.java,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            val pFrame = byteArrayOf(0, 0, 0, 1, 0x41, 0x01)
            // Exceed MAX_PULL_QUEUE (90) while car is paused (pendingRequests == 0)
            repeat(120) { deliver.invoke(session, pFrame, false, false, true) }

            shadowOf(Looper.getMainLooper()).idleFor(3_000, TimeUnit.MILLISECONDS)

            assertEquals("AA_PASSTHROUGH", session.videoSourceModeNameForTest())
            assertFalse(session.isPassthroughBlacklistedForTest())
            assertTrue("Expected zero encoder fallback allocations while paused", encoders.constructed().isEmpty())

            // When car resumes pulling without an IDR arriving for >2.5s, Rule B engages safely
            session.onFrameRequested(stream)
            shadowOf(Looper.getMainLooper()).idleFor(3_000, TimeUnit.MILLISECONDS)
            assertEquals("ENCODER", session.videoSourceModeNameForTest())
            assertTrue(session.isPassthroughBlacklistedForTest())
        }
    }

    @Test
    fun `natural IDR trims stale pull queue backlog without triggering Rule B`() {
        val session = newSession()
        val fakeProbe = mock(AaSessionProbe::class.java)
        `when`(fakeProbe.isAlive).thenReturn(true)
        `when`(fakeProbe.hasReceivedVideo).thenReturn(true)
        setField(session, "ownedAaProbe", fakeProbe)
        mockEncoders().use { encoders ->
            session.onCaptureConfig(capture(1920, 1080))
            val stream = FakeStream()
            session.onDataStreamOpen(stream)
            setField(session, "waitingForKey", false)
            setField(session, "pendingRequests", 0)

            val deliver = CarSession::class.java.getDeclaredMethod(
                "deliverVideoFrame",
                ByteArray::class.java,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            val pFrame = byteArrayOf(0, 0, 0, 1, 0x41, 0x01)
            val idrFrame = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte())

            repeat(20) { deliver.invoke(session, pFrame, false, false, true) }
            deliver.invoke(session, idrFrame, false, true, true)

            val pullQueue = getField(session, "pullQueue") as java.util.ArrayDeque<*>
            assertEquals("Expected IDR to trim stale backlog down to just the fresh IDR", 1, pullQueue.size)
            assertEquals(false, getField(session, "discardingUntilKeyframe"))

            shadowOf(Looper.getMainLooper()).idleFor(3_000, TimeUnit.MILLISECONDS)
            assertEquals("AA_PASSTHROUGH", session.videoSourceModeNameForTest())
            assertFalse(session.isPassthroughBlacklistedForTest())
            assertTrue(encoders.constructed().isEmpty())
        }
    }

    @Test
    fun `closing and reopening mirror data stream cycles AA video focus and requests fresh IDR`() {
        val session = newSession()
        val fakeProbe = mock(AaSessionProbe::class.java)
        `when`(fakeProbe.isAlive).thenReturn(true)
        `when`(fakeProbe.hasReceivedVideo).thenReturn(true)
        setField(session, "ownedAaProbe", fakeProbe)
        mockEncoders().use {
            session.onCaptureConfig(capture(1920, 1080))
            val firstStream = FakeStream(localId = 4)
            session.onDataStreamOpen(firstStream)
            setField(session, "framesSent", 100L)

            // Car switches away (e.g. reverse camera) -> close active tcp:10920 -> NATIVE video focus
            session.onDataStreamClosed(firstStream)
            verify(fakeProbe).setVideoFocus(false)

            // Car returns and opens a new tcp:10920 -> request fresh IDR before Rule B timeout
            val secondStream = FakeStream(localId = 6)
            session.onDataStreamOpen(secondStream)
            verify(fakeProbe).requestKeyFrame()
        }
    }

    @Test
    fun `closing a stale data stream does not pause video focus for the active stream`() {
        val session = newSession()
        val fakeProbe = mock(AaSessionProbe::class.java)
        `when`(fakeProbe.isAlive).thenReturn(true)
        `when`(fakeProbe.hasReceivedVideo).thenReturn(true)
        setField(session, "ownedAaProbe", fakeProbe)
        mockEncoders().use {
            session.onCaptureConfig(capture(1920, 1080))
            val oldStream = FakeStream(localId = 4)
            val newStream = FakeStream(localId = 6)
            session.onDataStreamOpen(oldStream)
            session.onDataStreamOpen(newStream)

            session.onDataStreamClosed(oldStream)

            verify(fakeProbe, never()).setVideoFocus(false)
        }
    }

    private fun release(session: CarSession) {
        CarSession::class.java.getDeclaredMethod("release").apply { isAccessible = true }.invoke(session)
    }

    private fun getField(session: CarSession, name: String): Any =
        CarSession::class.java.getDeclaredField(name).apply { isAccessible = true }.get(session)!!

    private fun setField(session: CarSession, name: String, value: Any?) {
        CarSession::class.java.getDeclaredField(name).apply { isAccessible = true }.set(session, value)
    }
}
