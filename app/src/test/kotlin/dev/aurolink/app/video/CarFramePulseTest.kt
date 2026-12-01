package dev.aurolink.app.video

import android.app.Activity
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class CarFramePulseTest {

    @Test
    fun `pulse alternates colors while attached and stops on detach`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        activity.setContentView(root)
        val ticker = View(activity)
        val pulse = CarFramePulse(ticker, intervalMs = 33L)

        assertFalse(pulse.running)
        root.addView(ticker)
        assertTrue(pulse.running)

        ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
        val firstColor = (ticker.background as ColorDrawable).color
        ShadowLooper.idleMainLooper(35, TimeUnit.MILLISECONDS)
        val secondColor = (ticker.background as ColorDrawable).color
        assertNotEquals("Pulse must genuinely alternate background colors across ticks", firstColor, secondColor)
        assertTrue(firstColor == CarFramePulse.COLOR_A || firstColor == CarFramePulse.COLOR_B)
        assertTrue(secondColor == CarFramePulse.COLOR_A || secondColor == CarFramePulse.COLOR_B)

        root.removeView(ticker)
        assertFalse(pulse.running)
        val colorAtDetach = (ticker.background as ColorDrawable).color
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)
        assertEquals(colorAtDetach, (ticker.background as ColorDrawable).color)

        root.addView(ticker)
        assertTrue(pulse.running)
    }
}
