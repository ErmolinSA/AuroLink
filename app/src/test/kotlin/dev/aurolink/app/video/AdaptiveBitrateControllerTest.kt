package dev.aurolink.app.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AdaptiveBitrateControllerTest {

    @Test
    fun `high repeat ratio lowers bitrate by one step`() {
        val controller = AdaptiveBitrateController(ceiling = 4_000_000, initialSent = 1_000, initialRepeats = 100)

        val decision = controller.update(sent = 1_100, repeats = 120)!!

        assertEquals(0.20f, decision.repeatRatio, 0.001f)
        assertEquals(3_400_000, decision.changedBitrate)
    }

    @Test
    fun `low repeat ratio restores bitrate without crossing ceiling`() {
        val controller = AdaptiveBitrateController(ceiling = 4_000_000)
        controller.update(sent = 100, repeats = 20)
        val increased = controller.update(sent = 200, repeats = 20)
        val capped = controller.update(sent = 400, repeats = 20)

        assertEquals(3_740_000, increased?.changedBitrate)
        assertEquals(4_000_000, capped?.changedBitrate)
        assertNull(controller.update(sent = 600, repeats = 20)?.changedBitrate)
    }

    @Test
    fun `dead zone and idle windows do not change bitrate`() {
        val controller = AdaptiveBitrateController(ceiling = 4_000_000, initialSent = 100, initialRepeats = 0)

        assertNull(controller.update(sent = 100, repeats = 0))
        val decision = controller.update(sent = 200, repeats = 10)!!

        assertEquals(0.10f, decision.repeatRatio, 0.001f)
        assertNull(decision.changedBitrate)
    }

    @Test
    fun `bitrate never goes below floor`() {
        val controller = AdaptiveBitrateController(ceiling = 800_000)

        assertNull(controller.update(sent = 100, repeats = 50)?.changedBitrate)
        assertEquals(800_000, controller.currentBitrate)
    }

    @Test
    fun `ceiling below default floor never inverts adaptation and ignores tiny windows or negative deltas`() {
        val controller = AdaptiveBitrateController(ceiling = 500_000, floor = 800_000)
        assertEquals(500_000, controller.currentBitrate)
        // Tiny sample window (<10 frames) does not swing bitrate
        assertNull(controller.update(sent = 1, repeats = 1))
        // High repeats never raises bitrate above ceiling
        assertNull(controller.update(sent = 50, repeats = 30)?.changedBitrate)
        assertEquals(500_000, controller.currentBitrate)
        // Negative delta repeats resets baseline without false increase
        assertNull(controller.update(sent = 60, repeats = 10))
    }
}
