package dev.aurolink.app.aa

import androidx.preference.PreferenceManager
import dev.aurolink.app.aa.AaServiceDiscovery.AaResolution
import dev.aurolink.app.link.CarScreenInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AaServiceDiscoveryConfigTest {

    @After
    fun resetCarInfo() {
        CarScreenInfo.clearBluetoothAddress()
    }

    @Test
    fun `auto mode matches exact 1280x720 and 1920x1080 panels with zero margins and preserves 1920x720 ultrawide`() {
        val app = RuntimeEnvironment.getApplication()
        PreferenceManager.getDefaultSharedPreferences(app).edit().clear().commit()

        CarScreenInfo.update(1280, 720)
        val cfg720 = AaServiceDiscovery.configFromSettings(app)
        assertEquals(AaResolution.R1280X720, cfg720.resolution)
        assertEquals(0, cfg720.widthMargin)
        assertEquals(0, cfg720.heightMargin)
        assertEquals(AaServiceDiscovery.FPS_60, cfg720.frameRate)

        CarScreenInfo.update(1920, 1080)
        val cfg1080 = AaServiceDiscovery.configFromSettings(app)
        assertEquals(AaResolution.R1920X1080, cfg1080.resolution)
        assertEquals(0, cfg1080.widthMargin)
        assertEquals(0, cfg1080.heightMargin)

        CarScreenInfo.update(1920, 720)
        val cfgUltrawide = AaServiceDiscovery.configFromSettings(app)
        assertEquals(AaResolution.R1280X720, cfgUltrawide.resolution)
        assertEquals(0, cfgUltrawide.widthMargin)
        assertEquals(240, cfgUltrawide.heightMargin)
    }

    @Test
    fun `configFromSettings propagates car Bluetooth address only for real car sessions`() {
        val app = RuntimeEnvironment.getApplication()
        CarScreenInfo.updateBluetoothAddress("11:22:33:44:55:66")

        assertEquals("11:22:33:44:55:66", AaServiceDiscovery.configFromSettings(app, preview = false).carBluetoothAddress)
        assertNull(AaServiceDiscovery.configFromSettings(app, preview = true).carBluetoothAddress)
    }
}
