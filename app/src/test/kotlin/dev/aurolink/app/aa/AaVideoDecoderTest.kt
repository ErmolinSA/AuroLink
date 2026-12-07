package dev.aurolink.app.aa

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AaVideoDecoderTest {

    private val spsPps = byteArrayOf(
        0, 0, 0, 1, 0x67, 0x42, 0x00, 0x2A,
        0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x38, 0x80.toByte(),
    )
    private val idrFrame = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21)
    private val pFrame = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x01, 0x02)
    private val inlineConfigAndIdr = spsPps + idrFrame

    @Test
    fun `input buffer wait timeout accommodates full 60fps and 30fps hardware decode jitter`() {
        assertTrue(
            "10ms timeout dropped P-frames under normal 16-33ms decode jitter; expected >= 100ms",
            AaVideoDecoder.INPUT_BUFFER_TIMEOUT_MS >= 100L,
        )
    }

    @Test
    fun `sync gate passes codec config but drops dangling P-frames until first IDR`() {
        val gate = AaVideoDecoder.SyncFrameGate()
        gate.reset(nowMs = 1_000L)

        // SPS/PPS must always pass to initialize MediaCodec, without clearing wait-for-IDR.
        assertEquals(AaVideoDecoder.SyncFrameGate.Action.SUBMIT, gate.onAccessUnit(spsPps, nowMs = 1_010L))
        assertTrue(gate.waitingForKeyFrame)

        // P-frame before any IDR would corrupt/datamosh the decoder -> drop & request IDR.
        assertEquals(AaVideoDecoder.SyncFrameGate.Action.DROP_AND_REQUEST_IDR, gate.onAccessUnit(pFrame, nowMs = 1_020L))
        assertTrue(gate.waitingForKeyFrame)

        // First IDR opens the gate.
        assertEquals(AaVideoDecoder.SyncFrameGate.Action.SUBMIT, gate.onAccessUnit(idrFrame, nowMs = 1_050L))
        assertFalse(gate.waitingForKeyFrame)

        // Subsequent P-frames flow normally.
        assertEquals(AaVideoDecoder.SyncFrameGate.Action.SUBMIT, gate.onAccessUnit(pFrame, nowMs = 1_080L))
    }

    @Test
    fun `inline SPS PPS plus IDR opens sync gate immediately`() {
        val gate = AaVideoDecoder.SyncFrameGate()
        gate.reset(nowMs = 1_000L)

        assertEquals(AaVideoDecoder.SyncFrameGate.Action.SUBMIT, gate.onAccessUnit(inlineConfigAndIdr, nowMs = 1_010L))
        assertFalse(gate.waitingForKeyFrame)
        assertEquals(AaVideoDecoder.SyncFrameGate.Action.SUBMIT, gate.onAccessUnit(pFrame, nowMs = 1_040L))
    }

    @Test
    fun `dropped frame re-arms sync gate to prevent reference corruption until next IDR`() {
        val gate = AaVideoDecoder.SyncFrameGate()
        gate.reset(nowMs = 1_000L)
        assertEquals(AaVideoDecoder.SyncFrameGate.Action.SUBMIT, gate.onAccessUnit(idrFrame, nowMs = 1_010L))

        gate.onFrameDropped(nowMs = 2_000L)
        assertTrue(gate.waitingForKeyFrame)

        // Next P-frame must not be decoded against a desynchronized DPB.
        assertEquals(AaVideoDecoder.SyncFrameGate.Action.DROP_AND_REQUEST_IDR, gate.onAccessUnit(pFrame, nowMs = 2_033L))
        // Fresh IDR recovers cleanly.
        assertEquals(AaVideoDecoder.SyncFrameGate.Action.SUBMIT, gate.onAccessUnit(idrFrame, nowMs = 2_200L))
        assertFalse(gate.waitingForKeyFrame)
    }

    @Test
    fun `sync gate releases automatically after safety timeout so screen never freezes forever`() {
        val gate = AaVideoDecoder.SyncFrameGate(maxWaitMs = 2_000L)
        gate.reset(nowMs = 1_000L)

        assertEquals(AaVideoDecoder.SyncFrameGate.Action.DROP_AND_REQUEST_IDR, gate.onAccessUnit(pFrame, nowMs = 2_500L))
        assertTrue(gate.waitingForKeyFrame)

        // Once maxWaitMs elapses with no IDR, release the gate rather than staying black indefinitely.
        assertEquals(AaVideoDecoder.SyncFrameGate.Action.SUBMIT, gate.onAccessUnit(pFrame, nowMs = 3_001L))
        assertFalse(gate.waitingForKeyFrame)
    }
}
