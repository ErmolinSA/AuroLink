package dev.aurolink.app.aa

import android.content.Context
import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class AaAudioFocusControllerTest {

    @Test
    fun `maps AA audio focus requests to exact aasdk states without calling OS requestAudioFocus`() {
        val am = mock(AudioManager::class.java)
        `when`(am.mode).thenReturn(AudioManager.MODE_NORMAL)
        val ctx = mock(Context::class.java)
        `when`(ctx.applicationContext).thenReturn(ctx)
        `when`(ctx.getSystemService(AudioManager::class.java)).thenReturn(am)

        val unsolicited = mutableListOf<Int>()
        val controller = AaAudioFocusController(ctx) { unsolicited += it }

        assertEquals(AaAudioFocusController.STATE_GAIN, controller.handleRequest(AaAudioFocusController.REQ_GAIN))
        assertEquals(AaAudioFocusController.STATE_GAIN_TRANSIENT, controller.handleRequest(AaAudioFocusController.REQ_GAIN_TRANSIENT))
        assertEquals(
            AaAudioFocusController.STATE_GAIN_TRANSIENT_GUIDANCE_ONLY,
            controller.handleRequest(AaAudioFocusController.REQ_GAIN_TRANSIENT_MAY_DUCK),
        )
        assertEquals(AaAudioFocusController.STATE_LOSS, controller.handleRequest(AaAudioFocusController.REQ_RELEASE))
        assertTrue(unsolicited.isEmpty())
        verify(am, never()).requestAudioFocus(any())
    }

    @Test
    fun `phone call mode changes send unsolicited LOSS_TRANSIENT and restore GAIN on call end`() {
        val am = mock(AudioManager::class.java)
        `when`(am.mode).thenReturn(AudioManager.MODE_NORMAL)
        val ctx = mock(Context::class.java)
        `when`(ctx.applicationContext).thenReturn(ctx)
        `when`(ctx.getSystemService(AudioManager::class.java)).thenReturn(am)

        val unsolicited = mutableListOf<Int>()
        val controller = AaAudioFocusController(ctx) { unsolicited += it }
        assertEquals(AaAudioFocusController.STATE_GAIN, controller.handleRequest(AaAudioFocusController.REQ_GAIN))

        controller.onAudioModeChanged(AudioManager.MODE_RINGTONE)
        controller.onAudioModeChanged(AudioManager.MODE_IN_CALL)
        controller.onAudioModeChanged(AudioManager.MODE_NORMAL)

        assertEquals(
            listOf(AaAudioFocusController.STATE_LOSS_TRANSIENT, AaAudioFocusController.STATE_GAIN),
            unsolicited,
        )
    }

    @Test
    fun `requests during active phone call deny media GAIN with LOSS_TRANSIENT while allowing guidance`() {
        val am = mock(AudioManager::class.java)
        `when`(am.mode).thenReturn(AudioManager.MODE_IN_CALL)
        val ctx = mock(Context::class.java)
        `when`(ctx.applicationContext).thenReturn(ctx)
        `when`(ctx.getSystemService(AudioManager::class.java)).thenReturn(am)

        val controller = AaAudioFocusController(ctx) {}
        assertEquals(AaAudioFocusController.STATE_LOSS_TRANSIENT, controller.handleRequest(AaAudioFocusController.REQ_GAIN))
        assertEquals(
            AaAudioFocusController.STATE_GAIN_TRANSIENT_GUIDANCE_ONLY,
            controller.handleRequest(AaAudioFocusController.REQ_GAIN_TRANSIENT_MAY_DUCK),
        )
    }

    @Test
    fun `legacy devices poll audio mode and report call loss and restoration`() {
        val am = mock(AudioManager::class.java)
        val mode = java.util.concurrent.atomic.AtomicInteger(AudioManager.MODE_NORMAL)
        `when`(am.mode).thenAnswer { mode.get() }
        val ctx = mock(Context::class.java)
        `when`(ctx.applicationContext).thenReturn(ctx)
        `when`(ctx.getSystemService(AudioManager::class.java)).thenReturn(am)
        val completed = java.util.concurrent.CountDownLatch(2)
        val unsolicited = mutableListOf<Int>()
        val controller = AaAudioFocusController(ctx) { state ->
            unsolicited += state
            if (state == AaAudioFocusController.STATE_LOSS_TRANSIENT) mode.set(AudioManager.MODE_NORMAL)
            completed.countDown()
        }
        try {
            controller.handleRequest(AaAudioFocusController.REQ_GAIN)
            controller.startMonitoring()
            mode.set(AudioManager.MODE_RINGTONE)

            assertTrue("Legacy mode monitoring must observe call start and end", completed.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(
                listOf(AaAudioFocusController.STATE_LOSS_TRANSIENT, AaAudioFocusController.STATE_GAIN),
                unsolicited,
            )
        } finally {
            controller.stop()
        }
    }
}
