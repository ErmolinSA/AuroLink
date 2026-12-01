package dev.aurolink.app.video

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Looper
import android.view.Display
import android.view.Surface
import dev.aurolink.app.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class CarDisplayTest {

    @Test
    @Config(sdk = [34], qualifiers = "ru")
    fun `restored home status is localized`() {
        val display = CarDisplay(
            context = RuntimeEnvironment.getApplication(),
            tiles = emptyList(),
            onBack = {},
            onExit = {},
        )

        val status = CarDisplay::class.java.getDeclaredField("status")
            .apply { isAccessible = true }
            .get(display)
        assertEquals("Подключено", status)
    }

    @Test
    fun `home exit invokes phone back instead of reopening home`() {
        val context = mock(Context::class.java)
        val displayManager = mock(DisplayManager::class.java)
        val virtualDisplay = mock(VirtualDisplay::class.java)
        val androidDisplay = mock(Display::class.java)
        val homePresentation = mock(CarHomePresentation::class.java)
        `when`(context.getSystemService(DisplayManager::class.java)).thenReturn(displayManager)
        `when`(context.getString(R.string.car_connected)).thenReturn("Connected")
        `when`(
            displayManager.createVirtualDisplay(anyString(), anyInt(), anyInt(), anyInt(), any(), anyInt()),
        ).thenReturn(virtualDisplay)
        `when`(virtualDisplay.display).thenReturn(androidDisplay)

        var homeExit: (() -> Unit)? = null
        var backCalls = 0
        val display = CarDisplay(
            context = context,
            tiles = emptyList(),
            onBack = { backCalls++ },
            onExit = {},
            homePresentationFactory = { _, _, _, onExit ->
                homeExit = onExit
                homePresentation
            },
        )

        display.attach(mock(Surface::class.java), 1920, 720)
        shadowOf(Looper.getMainLooper()).idle()
        checkNotNull(homeExit).invoke()

        assertEquals(1, backCalls)
    }
}
