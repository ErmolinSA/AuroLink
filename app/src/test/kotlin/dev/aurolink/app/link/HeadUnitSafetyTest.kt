package dev.aurolink.app.link

import androidx.preference.PreferenceManager
import dev.aurolink.app.aa.HeadUnitVideoGuard
import dev.aurolink.app.aa.PassthroughCircuitBreaker
import dev.aurolink.app.diagnostics.DiagnosticLogger
import dev.aurolink.app.usb.UsbAccessoryConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HeadUnitSafetyTest {

    @Before
    fun resetState() {
        val app = RuntimeEnvironment.getApplication()
        PreferenceManager.getDefaultSharedPreferences(app).edit().clear().commit()
        PassthroughCircuitBreaker.reset(app)
    }

    // --- 1. HeadUnitVideoGuard ---

    @Test
    fun `accepts valid 8-bit Baseline, Main, High SPS up to level 4_2 and Annex-B frames`() {
        // 00 00 00 01 | 67 (SPS) | 42 (Baseline=66) | C0 | 2A (Level 4.2=42) | 00 00 00 01 | 68 (PPS) | CE 38 80
        val baseline42 = byteArrayOf(0, 0, 0, 1, 0x67, 66, 0xC0.toByte(), 42, 0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x38, 0x80.toByte())
        val high42 = byteArrayOf(0, 0, 0, 1, 0x67, 100, 0x00, 42, 0, 0, 0, 1, 0x68, 0xEE.toByte(), 0x3C, 0x80.toByte())
        val validIdr = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21)
        val validShortStart = byteArrayOf(0, 0, 1, 0x41, 0x9A.toByte(), 0x01)

        assertTrue(HeadUnitVideoGuard.validateFrame(baseline42, isConfig = true).ok)
        assertTrue(HeadUnitVideoGuard.validateFrame(high42, isConfig = true).ok)
        assertTrue(HeadUnitVideoGuard.validateFrame(validIdr, isConfig = false).ok)
        assertTrue(HeadUnitVideoGuard.validateFrame(validShortStart, isConfig = false).ok)
    }

    @Test
    fun `every SPS in codec config must be compatible with the head unit`() {
        val validFirst = byteArrayOf(0, 0, 0, 1, 0x67, 66, 0, 42)
        val unsupportedSecond = byteArrayOf(0, 0, 0, 1, 0x67, 110, 0, 40)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68, 1)

        val result = HeadUnitVideoGuard.validateFrame(validFirst + unsupportedSecond + pps, isConfig = true)

        assertFalse(result.ok)
    }

    @Test
    fun `rejects 10-bit High10 SPS, level above 4_2, non-Annex-B payload, and oversized frames`() {
        val high10 = byteArrayOf(0, 0, 0, 1, 0x67, 110, 0x00, 40, 0, 0, 0, 1, 0x68, 0x01)
        val level51 = byteArrayOf(0, 0, 0, 1, 0x67, 100, 0x00, 51, 0, 0, 0, 1, 0x68, 0x01)
        val avccNotAnnexB = byteArrayOf(0, 0, 0, 10, 0x65, 0x88.toByte(), 0x84.toByte())
        val oversized = ByteArray(HeadUnitVideoGuard.MAX_HU_FRAME_BYTES + 1).apply { this[3] = 1; this[4] = 0x65 }

        assertFalse(HeadUnitVideoGuard.validateFrame(high10, isConfig = true).ok)
        assertFalse(HeadUnitVideoGuard.validateFrame(level51, isConfig = true).ok)
        assertFalse(HeadUnitVideoGuard.validateFrame(avccNotAnnexB, isConfig = false).ok)
        assertFalse(HeadUnitVideoGuard.validateFrame(oversized, isConfig = false).ok)
    }

    // --- 2. PassthroughCircuitBreaker ---

    @Test
    fun `quick USB drop trips reconnect guard and second quick drop auto-disables aa_direct_h264`() {
        val app = RuntimeEnvironment.getApplication()
        assertFalse(PassthroughCircuitBreaker.shouldSkipPassthrough())

        // First quick failure (5s after start) -> skip passthrough on next reconnect, keep setting on
        val r1 = PassthroughCircuitBreaker.recordDisconnect(
            context = app,
            passthroughStartedAtMs = 1_000L,
            nowMs = 6_000L,
            reason = "read failed: EIO",
        )
        assertEquals(PassthroughCircuitBreaker.Action.SKIP_NEXT_RECONNECT, r1)
        assertTrue(PassthroughCircuitBreaker.shouldSkipPassthrough())
        assertTrue(dev.aurolink.app.settings.AppSettings.aaDirectH264(app))

        // Second quick failure (8s after start) -> auto-disables aa_direct_h264 persistently
        val r2 = PassthroughCircuitBreaker.recordDisconnect(
            context = app,
            passthroughStartedAtMs = 20_000L,
            nowMs = 28_000L,
            reason = "read failed: EIO",
        )
        assertEquals(PassthroughCircuitBreaker.Action.AUTO_DISABLED_PASSTHROUGH, r2)
        assertFalse(dev.aurolink.app.settings.AppSettings.aaDirectH264(app))
    }

    @Test
    fun `skip next reconnect is consumed by exactly one safe session`() {
        val app = RuntimeEnvironment.getApplication()
        val method = PassthroughCircuitBreaker::class.java.declaredMethods.singleOrNull {
            it.name == "consumeSkipForReconnect" && it.parameterCount == 0
        }
        assertNotNull("Safe reconnect must consume the one-shot skip", method)
        method!!.isAccessible = true
        PassthroughCircuitBreaker.recordDisconnect(app, 1_000L, 5_000L, "EIO")
        assertTrue(PassthroughCircuitBreaker.shouldSkipPassthrough())

        assertEquals(true, method.invoke(PassthroughCircuitBreaker))
        assertFalse(PassthroughCircuitBreaker.shouldSkipPassthrough())
        assertEquals(false, method.invoke(PassthroughCircuitBreaker))
    }

    @Test
    fun `stable passthrough session resets failure streak and user stop does not trip breaker`() {
        val app = RuntimeEnvironment.getApplication()

        // User-initiated stop at 3s must NOT trip breaker
        val userStop = PassthroughCircuitBreaker.recordDisconnect(app, 1_000L, 4_000L, "stopped by user")
        assertEquals(PassthroughCircuitBreaker.Action.NONE, userStop)
        assertFalse(PassthroughCircuitBreaker.shouldSkipPassthrough())

        // One quick failure followed by a 40-second stable run clears the streak
        PassthroughCircuitBreaker.recordDisconnect(app, 1_000L, 5_000L, "EIO")
        assertTrue(PassthroughCircuitBreaker.shouldSkipPassthrough())

        val stable = PassthroughCircuitBreaker.recordDisconnect(app, 10_000L, 50_000L, "eof")
        assertEquals(PassthroughCircuitBreaker.Action.NONE, stable)
        assertFalse(PassthroughCircuitBreaker.shouldSkipPassthrough())
    }

    // --- 3. Bitrate safety ceiling ---

    @Test
    fun `safeEncoderBitrate preserves normal 6 Mbps quality while capping extreme 25 Mbps override`() {
        // Default 6 Mbps on 4.2 Mbps car -> full 6 Mbps (zero quality loss)
        assertEquals(6_000_000, HeadUnitVideoGuard.safeEncoderBitrate(carBitrate = 4_194_304, settingsBitrate = 6_000_000))
        // Extreme 25 Mbps on 4.2 Mbps car -> capped at 10 Mbps safety ceiling
        assertEquals(10_000_000, HeadUnitVideoGuard.safeEncoderBitrate(carBitrate = 4_194_304, settingsBitrate = 25_000_000))
        // High 8 Mbps car with 25 Mbps override -> capped at hard 12 Mbps ceiling
        assertEquals(12_000_000, HeadUnitVideoGuard.safeEncoderBitrate(carBitrate = 8_000_000, settingsBitrate = 25_000_000))
    }

    // --- 4. PXC heartbeat anti-pileup ---

    @Test
    fun `PxcChannel skips heartbeat write when stream already has backlog`() {
        val stream = FakeStream(localId = 10)
        assertTrue(PxcChannel.shouldSendHeartbeat(stream))
        stream.write(ByteArray(16))
        // FakeStream has backlogBytes() == 0 by default; simulate backed-up stream
        val backedUp = object : MirrorStream by stream {
            override fun backlogBytes(): Int = 64
        }
        assertFalse(PxcChannel.shouldSendHeartbeat(backedUp))
    }

    // --- 5. AdbTransport stream queue cap ---

    @Test
    fun `AdbTransport reports a packet rejected by the stream queue cap`() {
        val transport = AdbTransport(
            mock(UsbAccessoryConnection::class.java),
            mock(DiagnosticLogger::class.java),
            { null },
            {},
        )
        val stream = transport.Stream(
            1,
            2,
            "tcp:10920",
            mock(AdbTransport.StreamHandler::class.java),
        )
        val write = AdbTransport.Stream::class.java.getDeclaredMethod("write", ByteArray::class.java)
            .apply { isAccessible = true }

        val accepted = write.invoke(stream, ByteArray(AdbTransport.MAX_STREAM_QUEUE_BYTES + 1))

        assertEquals(false, accepted)
    }
}
