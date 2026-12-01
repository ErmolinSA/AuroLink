package dev.aurolink.app.settings

import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsAudioRouteTest {

    @Test
    fun `audio route changes trigger live session reconfiguration`() {
        val fragment = SettingsActivity.RootPreferenceFragment()
        val keys = SettingsActivity.RootPreferenceFragment::class.java.getDeclaredField("videoSettingKeys")
            .apply { isAccessible = true }
            .get(fragment) as Set<*>

        assertTrue("aa_audio_route" in keys)
    }
}
