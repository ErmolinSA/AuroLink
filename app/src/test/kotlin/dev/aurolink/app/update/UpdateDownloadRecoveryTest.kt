package dev.aurolink.app.update

import android.content.Context
import androidx.preference.PreferenceManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateDownloadRecoveryTest {

    @Test
    fun `stale persisted download is cleared so a retry is possible`() {
        val method = UpdateChecker::class.java.declaredMethods.singleOrNull {
            it.name == "resumePendingDownload" && it.parameterCount == 1
        }
        assertNotNull("Download completion must survive process death", method)
        method!!.isAccessible = true
        val app = RuntimeEnvironment.getApplication()
        val prefs = PreferenceManager.getDefaultSharedPreferences(app)
        prefs.edit()
            .putLong("update_download_id", 41L)
            .putString("update_download_path", java.io.File(app.cacheDir, "missing-update.apk").path)
            .putString("update_download_title", "Update")
            .commit()

        val resumed = method.invoke(UpdateChecker, app) as Boolean

        assertFalse(resumed)
        assertFalse(prefs.contains("update_download_id"))
        assertFalse(prefs.contains("update_download_path"))
    }
}
