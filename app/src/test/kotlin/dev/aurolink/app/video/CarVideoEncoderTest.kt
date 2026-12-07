package dev.aurolink.app.video

import android.media.MediaCodecInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CarVideoEncoderTest {

    @Test
    fun `repeatPreviousFrameAfterUs avoids racing 30fps AA frames while beating 500ms starvation timer`() {
        val repeatUs = CarVideoEncoder.repeatPreviousFrameAfterUs(60)
        // Must be well above 33.3ms (30fps AA / CarFramePulse cadence) so GraphicBufferSource
        // does not inject synthetic frames that collide with VirtualDisplay timestamps,
        // and well below CarSession.ENCODER_STALL_MS (500ms).
        assertTrue("Expected repeat interval >= 100ms (100_000us), got $repeatUs", repeatUs >= 100_000L)
        assertTrue("Expected repeat interval < 250ms (250_000us), got $repeatUs", repeatUs < 250_000L)
    }

    @Test
    fun `levelFor picks AVCLevel42 for 1920x1080 at 60fps`() {
        assertEquals(
            MediaCodecInfo.CodecProfileLevel.AVCLevel42,
            CarVideoEncoder.levelFor(1920, 1080, 60),
        )
    }
}
