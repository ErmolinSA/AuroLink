package dev.aurolink.app.settings

import dev.aurolink.app.R
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsActivityRecreationTest {

    @Test
    fun `settings fragment survives activity recreation via fixed container id`() {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        try {
            assertNotNull(controller.get().findViewById(R.id.settings_fragment_container))
            controller.recreate()
            val recreated = controller.get()
            assertNotNull(recreated.findViewById(R.id.settings_fragment_container))
            val fragment = recreated.supportFragmentManager.findFragmentById(R.id.settings_fragment_container)
            assertTrue(
                "Expected RootPreferenceFragment restored after recreation, got $fragment",
                fragment is SettingsActivity.RootPreferenceFragment,
            )
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
