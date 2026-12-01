package dev.aurolink.app

import android.content.Context
import androidx.preference.PreferenceManager
import dev.aurolink.app.aa.AaAudioPlayer
import dev.aurolink.app.aa.AaFraming
import dev.aurolink.app.aa.AaProtobuf
import dev.aurolink.app.aa.AaTlsChannel
import dev.aurolink.app.aa.NightMode
import dev.aurolink.app.diagnostics.CrashMarker
import dev.aurolink.app.diagnostics.DiagnosticLogger
import dev.aurolink.app.link.AdbTransport
import dev.aurolink.app.link.CaptureConfig
import dev.aurolink.app.settings.CarProfiles
import dev.aurolink.app.usb.UsbAccessoryConnection
import dev.aurolink.app.widgets.NowPlayingInfo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSession

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReviewFixesRegressionTest {

    @Test
    fun `AaTlsChannel reassembles interleaved multi-channel frames without corruption`() {
        val context = RuntimeEnvironment.getApplication()
        val engine = mock(SSLEngine::class.java)
        val session = mock(SSLSession::class.java)
        `when`(engine.session).thenReturn(session)
        `when`(session.applicationBufferSize).thenReturn(65536)
        `when`(session.packetBufferSize).thenReturn(32768)

        val videoPart1 = byteArrayOf(0x00, 0x00, 0x01, 0x02, 0x03)
        val pingPayload = byteArrayOf(0x00, 0x0B, 0x08, 0x2A)
        val videoPart2 = byteArrayOf(0x04, 0x05, 0x06)

        val wire = ByteArrayOutputStream().apply {
            // Video channel (3) FIRST frame
            write(AaFraming.frame(3, AaFraming.FRAME_FIRST, AaFraming.ENCRYPTION_PLAIN, AaFraming.MESSAGE_SPECIFIC, videoPart1, videoPart1.size + videoPart2.size))
            // Interleaved CONTROL channel (0) BULK frame
            write(AaFraming.frame(0, AaFraming.FRAME_BULK, AaFraming.ENCRYPTION_PLAIN, AaFraming.MESSAGE_SPECIFIC, pingPayload))
            // Video channel (3) LAST frame
            write(AaFraming.frame(3, AaFraming.FRAME_LAST, AaFraming.ENCRYPTION_PLAIN, AaFraming.MESSAGE_SPECIFIC, videoPart2))
        }.toByteArray()

        val channel = AaTlsChannel(
            engine = engine,
            input = DataInputStream(ByteArrayInputStream(wire)),
            output = ByteArrayOutputStream(),
            logger = DiagnosticLogger(context, "test-tls"),
        )

        val firstCompleted = channel.receiveMessage()
        assertEquals(0, firstCompleted.channelId)
        assertEquals(1, firstCompleted.frames)
        assertArrayEquals(pingPayload, firstCompleted.payload)

        val secondCompleted = channel.receiveMessage()
        assertEquals(3, secondCompleted.channelId)
        assertEquals(2, secondCompleted.frames)
        assertArrayEquals(videoPart1 + videoPart2, secondCompleted.payload)
    }

    @Test
    fun `AaTlsChannel ignores orphan last frames instead of returning truncated messages`() {
        val context = RuntimeEnvironment.getApplication()
        val engine = mock(SSLEngine::class.java)
        val session = mock(SSLSession::class.java)
        `when`(engine.session).thenReturn(session)
        `when`(session.applicationBufferSize).thenReturn(65536)
        `when`(session.packetBufferSize).thenReturn(32768)
        val orphan = byteArrayOf(1, 2)
        val valid = byteArrayOf(3, 4)
        val wire = ByteArrayOutputStream().apply {
            write(AaFraming.frame(3, AaFraming.FRAME_LAST, AaFraming.ENCRYPTION_PLAIN, AaFraming.MESSAGE_SPECIFIC, orphan))
            write(AaFraming.frame(0, AaFraming.FRAME_BULK, AaFraming.ENCRYPTION_PLAIN, AaFraming.MESSAGE_SPECIFIC, valid))
        }.toByteArray()
        val channel = AaTlsChannel(
            engine,
            DataInputStream(ByteArrayInputStream(wire)),
            ByteArrayOutputStream(),
            DiagnosticLogger(context, "orphan-test"),
        )

        val message = channel.receiveMessage()

        assertEquals(0, message.channelId)
        assertArrayEquals(valid, message.payload)
    }

    @Test
    fun `AaTlsChannel fragments large encrypted messages into bounded AA frames`() {
        val context = RuntimeEnvironment.getApplication()
        val engine = mock(SSLEngine::class.java)
        val session = mock(SSLSession::class.java)
        `when`(engine.session).thenReturn(session)
        `when`(session.applicationBufferSize).thenReturn(65536)
        `when`(session.packetBufferSize).thenReturn(32768)
        org.mockito.Mockito.doAnswer { invocation ->
            val source = invocation.getArgument<ByteBuffer>(0)
            val target = invocation.getArgument<ByteBuffer>(1)
            val count = minOf(source.remaining(), target.remaining())
            val chunk = source.duplicate().apply { limit(position() + count) }
            target.put(chunk)
            source.position(source.position() + count)
            javax.net.ssl.SSLEngineResult(
                javax.net.ssl.SSLEngineResult.Status.OK,
                javax.net.ssl.SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                count,
                count,
            )
        }.`when`(engine).wrap(
            org.mockito.ArgumentMatchers.any(ByteBuffer::class.java),
            org.mockito.ArgumentMatchers.any(ByteBuffer::class.java),
        )
        val output = ByteArrayOutputStream()
        val channel = AaTlsChannel(
            engine,
            DataInputStream(ByteArrayInputStream(ByteArray(0))),
            output,
            DiagnosticLogger(context, "fragment-test"),
        )
        val body = ByteArray(0x8005) { (it % 251).toByte() }

        channel.sendChannelSpecific(3, 1234, body)

        val input = DataInputStream(ByteArrayInputStream(output.toByteArray()))
        val frameSizes = mutableListOf<Int>()
        val plaintext = ByteArrayOutputStream()
        while (input.available() > 0) {
            input.readUnsignedByte()
            val flags = input.readUnsignedByte()
            val size = input.readUnsignedShort()
            if ((flags and 0x03) == AaFraming.FRAME_FIRST) input.readInt()
            val payload = ByteArray(size)
            input.readFully(payload)
            plaintext.write(payload)
            frameSizes += size
        }
        assertEquals(listOf(0x4000, 0x4000, 7), frameSizes)
        assertArrayEquals(byteArrayOf(0x04, 0xD2.toByte()) + body, plaintext.toByteArray())
    }

    @Test
    fun `AaFraming rejects oversized payload instead of truncating its length`() {
        assertTrue(
            runCatching {
                AaFraming.frame(3, AaFraming.FRAME_BULK, AaFraming.ENCRYPTION_PLAIN, AaFraming.MESSAGE_SPECIFIC, ByteArray(65536))
            }.isFailure,
        )
    }

    @Test
    fun `AaAudioPlayer buffer size always exceeds twice prebuffer target`() {
        // Snapdragon-like small minBufferSize (8192B) vs 120ms @ 48kHz stereo (23040B)
        val buf = AaAudioPlayer.trackBufferBytes(minBufferBytes = 8192, prebufferTargetBytes = 23_040)
        assertTrue("AudioTrack buffer ($buf) must comfortably hold prebuffer before play()", buf >= 46_080)
    }

    @Test
    fun `AaProtobuf rejects overflow lengths and truncated fixed fields`() {
        // Field 1, WIRE_LENGTH (tag 0x0A), length = 0x7FFFFFFF (2^31 - 1)
        val overflow = byteArrayOf(0x0A, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x07, 0x01)
        assertTrue(runCatching { AaProtobuf.parse(overflow) }.isFailure)

        // Field 1, WIRE_FIXED64 (tag 0x09), only 3 bytes follow
        val shortFixed64 = byteArrayOf(0x09, 0x01, 0x02, 0x03)
        assertTrue(runCatching { AaProtobuf.parse(shortFixed64) }.isFailure)

        // Field 1, WIRE_FIXED32 (tag 0x0D), only 2 bytes follow
        val shortFixed32 = byteArrayOf(0x0D, 0x01, 0x02)
        assertTrue(runCatching { AaProtobuf.parse(shortFixed32) }.isFailure)
    }

    @Test
    fun `NightMode never fails on polar latitudes`() {
        val northPole = NightMode.isNight(90.0, 0.0, 1_700_000_000_000L)
        val southPole = NightMode.isNight(-90.0, 0.0, 1_700_000_000_000L)
        assertTrue(northPole != southPole)
    }

    @Test
    fun `AdbTransport headerValid rejects bogus commands and negative or huge lengths`() {
        val context = RuntimeEnvironment.getApplication()
        val conn = mock(UsbAccessoryConnection::class.java)
        val transport = AdbTransport(conn, DiagnosticLogger(context, "test-adb"), { null }, {})

        fun header(cmd: Int, len: Int): ByteArray = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(cmd).putInt(0).putInt(0).putInt(len).putInt(0).putInt(cmd xor -1).array()

        assertTrue(transport.headerValid(header(AdbTransport.CMD_WRTE, 1024)))
        assertFalse(transport.headerValid(header(AdbTransport.CMD_WRTE, -1)))
        assertFalse(transport.headerValid(header(AdbTransport.CMD_WRTE, Int.MAX_VALUE - 4)))
        assertFalse(transport.headerValid(header(0x12345678, 16)))
    }

    @Test
    fun `CaptureConfig rejects short payloads and zero dimensions`() {
        assertTrue(runCatching { CaptureConfig.parse(ByteArray(10)) }.isFailure)
        val zeroDims = ByteArray(24)
        assertTrue(runCatching { CaptureConfig.parse(zeroDims) }.isFailure)
    }

    @Test
    fun `CarProfiles clears stale keys not present in loaded profile`() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        prefs.edit().clear()
            .putString("video_resolution_mode", "auto")
            .putBoolean("aa_auto_crop", false)
            .commit()
        CarProfiles.saveProfile(context, "CarA")

        // Switch to CarB with custom width/height
        prefs.edit()
            .putString("video_resolution_mode", "custom")
            .putString("video_resolution_custom_width", "1280")
            .putString("video_resolution_custom_height", "720")
            .putBoolean("aa_auto_crop", true)
            .commit()

        assertTrue(CarProfiles.loadProfile(context, "CarA"))
        assertEquals("auto", prefs.getString("video_resolution_mode", null))
        assertFalse(prefs.getBoolean("aa_auto_crop", true))
        assertNull("Unset custom width from CarA must not remain stale", prefs.getString("video_resolution_custom_width", null))
    }

    @Test
    fun `NowPlayingInfo filters blank metadata and exposes atomic snapshot`() {
        NowPlayingInfo.update("   ", "Artist", true)
        assertNull(NowPlayingInfo.summary())
        assertFalse(NowPlayingInfo.isPlaying)

        NowPlayingInfo.update("Track", "   ", true)
        assertEquals("Track", NowPlayingInfo.summary())
        assertTrue(NowPlayingInfo.snapshot()?.isPlaying == true)

        NowPlayingInfo.clear()
        assertNull(NowPlayingInfo.snapshot())
    }

    @Test
    fun `CrashMarker persists synchronously and consumes once`() {
        val context = RuntimeEnvironment.getApplication()
        CrashMarker.recordCrash(context, "TestThread", IllegalStateException("boom"))
        val summary = CrashMarker.consumeLastCrash(context)
        assertTrue(summary != null && summary.contains("IllegalStateException: boom"))
        assertNull(CrashMarker.consumeLastCrash(context))
    }
}
