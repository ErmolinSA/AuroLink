package dev.aurolink.app.video

import android.view.MotionEvent
import dev.aurolink.app.settings.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AaDirectTouchRouterTest {

    private data class SentTouch(val pointers: List<Triple<Int, Int, Int>>, val actionIndex: Int, val action: Int)

    private class FakeScheduler {
        var nowMs = 1_000L
        private val pending = linkedMapOf<Runnable, Long>()

        fun schedule(delayMs: Long, task: Runnable) {
            pending[task] = nowMs + delayMs
        }

        fun cancel(task: Runnable) {
            pending.remove(task)
        }

        fun advanceBy(ms: Long) {
            nowMs += ms
            val ready = pending.entries.filter { it.value <= nowMs }.map { it.key }
            ready.forEach {
                pending.remove(it)
                it.run()
            }
        }
    }

    @Test
    fun `passthrough 1 to 1 mapping clamps coordinates cleanly`() {
        val sent = mutableListOf<SentTouch>()
        val sched = FakeScheduler()
        val router = AaDirectTouchRouter(
            onSendTouch = { p, idx, act -> sent += SentTouch(p, idx, act) },
            onEscapeToHome = {},
            clockMs = { sched.nowMs },
            scheduleDelayed = sched::schedule,
            cancelScheduled = sched::cancel,
        )
        router.configure(
            carWidth = 1920,
            carHeight = 1080,
            videoWidth = 1920,
            videoHeight = 1080,
            widthMargin = 0,
            heightMargin = 0,
            fillMode = AppSettings.AaFillMode.FIT,
            transparentMode = true,
        )

        router.onTouch(MotionEvent.ACTION_DOWN, 500, 400, slot = 0)
        router.onTouch(MotionEvent.ACTION_UP, 500, 400, slot = 0)

        assertEquals(2, sent.size)
        assertEquals(SentTouch(listOf(Triple(500, 400, 0)), 0, 0), sent[0])
        assertEquals(SentTouch(listOf(Triple(500, 400, 0)), 0, 1), sent[1])
    }

    @Test
    fun `fit mode with height margin maps center of 1920x720 panel into 1280x480 content space`() {
        val sent = mutableListOf<SentTouch>()
        val sched = FakeScheduler()
        val router = AaDirectTouchRouter(
            onSendTouch = { p, idx, act -> sent += SentTouch(p, idx, act) },
            onEscapeToHome = {},
            clockMs = { sched.nowMs },
            scheduleDelayed = sched::schedule,
            cancelScheduled = sched::cancel,
        )
        router.configure(
            carWidth = 1920,
            carHeight = 720,
            videoWidth = 1280,
            videoHeight = 720,
            widthMargin = 0,
            heightMargin = 240,
            fillMode = AppSettings.AaFillMode.FIT,
            transparentMode = true,
        )

        router.onTouch(MotionEvent.ACTION_DOWN, 960, 360, slot = 0)
        assertEquals(1, sent.size)
        assertEquals(Triple(640, 240, 0), sent[0].pointers.single())
    }

    @Test
    fun `multi-slot pinch emits DOWN, POINTER_DOWN, POINTER_UP out-of-order, and UP with valid actionIndex`() {
        val sent = mutableListOf<SentTouch>()
        val sched = FakeScheduler()
        val router = AaDirectTouchRouter(
            onSendTouch = { p, idx, act -> sent += SentTouch(p, idx, act) },
            onEscapeToHome = {},
            clockMs = { sched.nowMs },
            scheduleDelayed = sched::schedule,
            cancelScheduled = sched::cancel,
        )
        router.configure(1920, 1080, 1920, 1080, 0, 0, AppSettings.AaFillMode.FIT, transparentMode = true)

        router.onTouch(MotionEvent.ACTION_DOWN, 400, 500, slot = 0)
        router.onTouch(MotionEvent.ACTION_DOWN, 800, 500, slot = 1)
        // Lift first finger (slot 0) out of order while slot 1 stays down
        router.onTouch(MotionEvent.ACTION_UP, 400, 500, slot = 0)
        // Lift remaining finger (slot 1)
        router.onTouch(MotionEvent.ACTION_UP, 800, 500, slot = 1)

        assertEquals(4, sent.size)
        assertEquals(0, sent[0].action)
        assertEquals(0, sent[0].actionIndex)
        assertEquals(1, sent[0].pointers.size)

        assertEquals(5, sent[1].action)
        assertEquals(1, sent[1].actionIndex)
        assertEquals(2, sent[1].pointers.size)

        assertEquals(6, sent[2].action)
        assertEquals(0, sent[2].actionIndex)
        assertEquals(2, sent[2].pointers.size)

        assertEquals(1, sent[3].action)
        assertEquals(0, sent[3].actionIndex)
        assertEquals(1, sent[3].pointers.size)
        assertEquals(1, sent[3].pointers.single().third)
    }

    @Test
    fun `move throttling allows events at 12ms cadence and suppresses faster bursts`() {
        val sent = mutableListOf<SentTouch>()
        val sched = FakeScheduler()
        val router = AaDirectTouchRouter(
            onSendTouch = { p, idx, act -> sent += SentTouch(p, idx, act) },
            onEscapeToHome = {},
            clockMs = { sched.nowMs },
            scheduleDelayed = sched::schedule,
            cancelScheduled = sched::cancel,
        )
        router.configure(1920, 1080, 1920, 1080, 0, 0, AppSettings.AaFillMode.FIT, transparentMode = true)

        router.onTouch(MotionEvent.ACTION_DOWN, 500, 500, slot = 0)
        sched.advanceBy(5)
        router.onTouch(MotionEvent.ACTION_MOVE, 530, 500, slot = 0)
        sched.advanceBy(8) // total 13ms -> delivered
        router.onTouch(MotionEvent.ACTION_MOVE, 560, 500, slot = 0)
        sched.advanceBy(5) // 5ms since last -> suppressed
        router.onTouch(MotionEvent.ACTION_MOVE, 590, 500, slot = 0)
        sched.advanceBy(8) // 13ms since last -> delivered
        router.onTouch(MotionEvent.ACTION_MOVE, 620, 500, slot = 0)

        assertEquals(listOf(0, 2, 2), sent.map { it.action })
        assertEquals(560, sent[1].pointers.single().first)
        assertEquals(620, sent[2].pointers.single().first)
    }

    @Test
    fun `transparent mode 2-second corner hold triggers escape and moving or lifting cancels it`() {
        var escapes = 0
        val sched = FakeScheduler()
        val router = AaDirectTouchRouter(
            onSendTouch = { _, _, _ -> },
            onEscapeToHome = { escapes++ },
            clockMs = { sched.nowMs },
            scheduleDelayed = sched::schedule,
            cancelScheduled = sched::cancel,
        )
        router.configure(1920, 1080, 1920, 1080, 0, 0, AppSettings.AaFillMode.FIT, transparentMode = true)

        // Short tap -> no escape
        router.onTouch(MotionEvent.ACTION_DOWN, 20, 20, slot = 0)
        sched.advanceBy(1500)
        router.onTouch(MotionEvent.ACTION_UP, 20, 20, slot = 0)
        sched.advanceBy(1000)
        assertEquals(0, escapes)

        // Drag out of corner -> cancels escape
        router.onTouch(MotionEvent.ACTION_DOWN, 20, 20, slot = 0)
        sched.advanceBy(1000)
        router.onTouch(MotionEvent.ACTION_MOVE, 60, 60, slot = 0)
        sched.advanceBy(1500)
        router.onTouch(MotionEvent.ACTION_UP, 60, 60, slot = 0)
        assertEquals(0, escapes)

        // Full 2-second steady hold -> triggers escape once
        router.onTouch(MotionEvent.ACTION_DOWN, 20, 20, slot = 0)
        sched.advanceBy(2000)
        assertEquals(1, escapes)
    }

    @Test
    fun `non-transparent mode consumes home button tap without forwarding to AA`() {
        val sent = mutableListOf<SentTouch>()
        var escapes = 0
        val sched = FakeScheduler()
        val router = AaDirectTouchRouter(
            onSendTouch = { p, idx, act -> sent += SentTouch(p, idx, act) },
            onEscapeToHome = { escapes++ },
            clockMs = { sched.nowMs },
            scheduleDelayed = sched::schedule,
            cancelScheduled = sched::cancel,
        )
        router.configure(1920, 1080, 1920, 1080, 0, 0, AppSettings.AaFillMode.FIT, transparentMode = false, homeButtonPx = 72)

        router.onTouch(MotionEvent.ACTION_DOWN, 30, 30, slot = 0)
        router.onTouch(MotionEvent.ACTION_UP, 30, 30, slot = 0)

        assertEquals(1, escapes)
        assertTrue("Home button tap must not leak into AA", sent.isEmpty())
    }

    @Test
    fun `non-transparent custom hitbox covers 1080p dp-scaled button and recovers from missed UP`() {
        val sent = mutableListOf<SentTouch>()
        var escapes = 0
        val sched = FakeScheduler()
        val router = AaDirectTouchRouter(
            onSendTouch = { p, idx, act -> sent += SentTouch(p, idx, act) },
            onEscapeToHome = { escapes++ },
            clockMs = { sched.nowMs },
            scheduleDelayed = sched::schedule,
            cancelScheduled = sched::cancel,
        )
        router.configure(
            carWidth = 1920,
            carHeight = 1080,
            videoWidth = 1920,
            videoHeight = 1080,
            widthMargin = 0,
            heightMargin = 0,
            fillMode = AppSettings.AaFillMode.FIT,
            transparentMode = false,
            homeButtonLeft = 16,
            homeButtonTop = 16,
            homeButtonRight = 104,
            homeButtonBottom = 104,
        )

        // Tap at (95, 95) hits dp-scaled 1080p ⌂ button
        router.onTouch(MotionEvent.ACTION_DOWN, 95, 95, slot = 0)
        router.onTouch(MotionEvent.ACTION_UP, 95, 95, slot = 0)
        assertEquals(1, escapes)
        assertTrue(sent.isEmpty())

        // Missed UP on homeButtonSlot must NOT swallow subsequent DOWN outside hitbox
        router.onTouch(MotionEvent.ACTION_DOWN, 50, 50, slot = 0)
        // UP lost -> new DOWN at (500, 500) must reach AA as normal ACTION_DOWN (0)
        router.onTouch(MotionEvent.ACTION_DOWN, 500, 500, slot = 0)
        assertEquals(1, sent.size)
        assertEquals(0, sent[0].action)
    }

    @Test
    fun `missed UP on single active slot emits fresh ACTION_DOWN and configure releases held fingers`() {
        val sent = mutableListOf<SentTouch>()
        val sched = FakeScheduler()
        val router = AaDirectTouchRouter(
            onSendTouch = { p, idx, act -> sent += SentTouch(p, idx, act) },
            onEscapeToHome = {},
            clockMs = { sched.nowMs },
            scheduleDelayed = sched::schedule,
            cancelScheduled = sched::cancel,
        )
        router.configure(1920, 1080, 1920, 1080, 0, 0, AppSettings.AaFillMode.FIT, transparentMode = true)

        router.onTouch(MotionEvent.ACTION_DOWN, 300, 300, slot = 0)
        // Missed UP -> next DOWN on same single slot must emit ACTION_DOWN (0), never 1-pointer POINTER_DOWN (5)
        router.onTouch(MotionEvent.ACTION_DOWN, 400, 400, slot = 0)
        assertEquals(listOf(0, 0), sent.map { it.action })

        // Mid-session configure() while finger is down must release held pointer
        router.configure(1920, 960, 1920, 1080, 0, 0, AppSettings.AaFillMode.FIT, transparentMode = true)
        assertEquals(listOf(0, 0, 1), sent.map { it.action })
    }

    @Test
    fun `new primary DOWN releases a different slot whose UP was lost`() {
        val sent = mutableListOf<SentTouch>()
        val sched = FakeScheduler()
        val router = AaDirectTouchRouter(
            onSendTouch = { p, idx, act -> sent += SentTouch(p, idx, act) },
            onEscapeToHome = {},
            clockMs = { sched.nowMs },
            scheduleDelayed = sched::schedule,
            cancelScheduled = sched::cancel,
        )
        router.configure(1920, 1080, 1920, 1080, 0, 0, AppSettings.AaFillMode.FIT, transparentMode = true)
        router.onTouch(MotionEvent.ACTION_DOWN, 100, 100, slot = 0)
        router.onTouch(MotionEvent.ACTION_DOWN, 200, 200, slot = 1)
        router.onTouch(MotionEvent.ACTION_UP, 100, 100, slot = 0)
        sent.clear()

        router.onTouch(MotionEvent.ACTION_DOWN, 300, 300, slot = 0)

        assertEquals(listOf(1, 0), sent.map { it.action })
        assertEquals(listOf(1), sent[0].pointers.map { it.third })
        assertEquals(listOf(0), sent[1].pointers.map { it.third })
    }

    @Test
    fun `multitouch ACTION_CANCEL emits POINTER_UP for secondary finger before final UP`() {
        val sent = mutableListOf<SentTouch>()
        val sched = FakeScheduler()
        val router = AaDirectTouchRouter(
            onSendTouch = { p, idx, act -> sent += SentTouch(p, idx, act) },
            onEscapeToHome = {},
            clockMs = { sched.nowMs },
            scheduleDelayed = sched::schedule,
            cancelScheduled = sched::cancel,
        )
        router.configure(1920, 1080, 1920, 1080, 0, 0, AppSettings.AaFillMode.FIT, transparentMode = true)
        router.onTouch(MotionEvent.ACTION_DOWN, 100, 100, slot = 0)
        router.onTouch(MotionEvent.ACTION_DOWN, 200, 200, slot = 1)
        sent.clear()

        router.onTouch(MotionEvent.ACTION_CANCEL, 100, 100, slot = 0)

        assertEquals(listOf(6, 1), sent.map { it.action })
        assertEquals(listOf(0, 1), sent[0].pointers.map { it.third })
        assertEquals(1, sent[0].actionIndex)
        assertEquals(listOf(0), sent[1].pointers.map { it.third })
        assertEquals(0, sent[1].actionIndex)
    }
}
