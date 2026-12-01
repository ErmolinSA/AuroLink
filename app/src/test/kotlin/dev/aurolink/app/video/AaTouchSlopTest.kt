package dev.aurolink.app.video

import org.junit.Assert.assertEquals
import org.junit.Test

class AaTouchSlopTest {

    @Test
    fun `move below threshold stays at down position`() {
        val filter = AaTouchSlop(thresholdPx = 18.0)
        filter.filter(listOf(Triple(100, 100, 0)), 0, 0)

        assertEquals(
            listOf(Triple(100, 100, 0)),
            filter.filter(listOf(Triple(105, 103, 0)), 0, 2),
        )
    }

    @Test
    fun `move beyond threshold is forwarded and pointer up clears state`() {
        val filter = AaTouchSlop(thresholdPx = 18.0)
        filter.filter(listOf(Triple(100, 100, 0)), 0, 0)

        assertEquals(
            listOf(Triple(120, 100, 0)),
            filter.filter(listOf(Triple(120, 100, 0)), 0, 2),
        )
        filter.filter(listOf(Triple(120, 100, 0)), 0, 1)
        assertEquals(
            listOf(Triple(120, 100, 0)),
            filter.filter(listOf(Triple(120, 100, 0)), 0, 0),
        )
    }

    @Test
    fun `reset drops every pointer origin and drag state`() {
        val filter = AaTouchSlop(thresholdPx = 18.0)
        filter.filter(listOf(Triple(100, 100, 0), Triple(300, 300, 1)), 0, 0)
        filter.filter(listOf(Triple(100, 100, 0), Triple(300, 300, 1)), 1, 0)

        filter.reset()

        assertEquals(
            listOf(Triple(110, 110, 0), Triple(310, 310, 1)),
            filter.filter(listOf(Triple(110, 110, 0), Triple(310, 310, 1)), 0, 2),
        )
    }

    @Test
    fun `second pointer down does not reset first pointer origin`() {
        val filter = AaTouchSlop(thresholdPx = 18.0)
        filter.filter(listOf(Triple(100, 100, 0)), 0, 0)
        filter.filter(listOf(Triple(100, 100, 0), Triple(300, 300, 1)), 1, 0)

        assertEquals(
            listOf(Triple(100, 100, 0), Triple(300, 300, 1)),
            filter.filter(listOf(Triple(105, 100, 0), Triple(300, 300, 1)), 0, 2),
        )
    }

    @Test
    fun `AA protocol pointer down 5 and pointer up 6 track secondary finger independently`() {
        val filter = AaTouchSlop(thresholdPx = 18.0)
        filter.filter(listOf(Triple(100, 100, 0)), 0, 0)
        filter.filter(listOf(Triple(100, 100, 0), Triple(400, 400, 1)), 1, 5)

        // Small jitter on both stays pinned to each finger's down origin
        assertEquals(
            listOf(Triple(100, 100, 0), Triple(400, 400, 1)),
            filter.filter(listOf(Triple(106, 104, 0), Triple(405, 396, 1)), 0, 2),
        )
        // Secondary finger lifts with PointerAction.POINTER_UP (6)
        filter.filter(listOf(Triple(106, 104, 0), Triple(405, 396, 1)), 1, 6)
        // Next new primary touch clears stale state cleanly
        assertEquals(
            listOf(Triple(250, 250, 0)),
            filter.filter(listOf(Triple(250, 250, 0)), 0, 0),
        )
    }
}
