package dev.aurolink.app.onboarding

import android.Manifest
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class OnboardingActivityTest {

    @Test
    fun `microphone checklist item requests runtime audio permission`() {
        val controller = Robolectric.buildActivity(OnboardingActivity::class.java)
        val activity = controller.get()
        activity.getPreferences(android.content.Context.MODE_PRIVATE).edit()
            .putBoolean("intro_shown", true)
            .commit()
        shadowOf(activity).denyPermissions(Manifest.permission.RECORD_AUDIO)
        controller.setup()
        try {
            val allow = findButton(activity.findViewById(android.R.id.content), "Разрешить")
            assertNotNull("microphone permission needs an Allow action", allow)
            allow!!.performClick()

            val request = shadowOf(activity).lastRequestedPermission
            assertNotNull(request)
            assertTrue(Manifest.permission.RECORD_AUDIO in request.requestedPermissions)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `Bluetooth checklist item requests nearby device permission`() {
        val controller = Robolectric.buildActivity(OnboardingActivity::class.java)
        val activity = controller.get()
        activity.getPreferences(android.content.Context.MODE_PRIVATE).edit()
            .putBoolean("intro_shown", true)
            .commit()
        shadowOf(activity).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        controller.setup()
        try {
            val title = findTextWithSuffix(activity.findViewById(android.R.id.content), "Bluetooth автомобиля")
            assertNotNull("Bluetooth audio needs a setup item", title)
            val allow = findButton(title!!.parent as ViewGroup, "Разрешить")
            assertNotNull("Bluetooth permission needs an allow action", allow)
            allow!!.performClick()

            val request = shadowOf(activity).lastRequestedPermission
            assertNotNull(request)
            assertTrue(Manifest.permission.BLUETOOTH_CONNECT in request.requestedPermissions)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `manifest declares microphone foreground service permission`() {
        val application = RuntimeEnvironment.getApplication()
        val info = application.packageManager.getPackageInfo(
            application.packageName,
            PackageManager.GET_PERMISSIONS,
        )

        assertTrue(Manifest.permission.FOREGROUND_SERVICE_MICROPHONE in info.requestedPermissions.orEmpty())
    }

    @Test
    fun `USB link service manifest includes microphone type`() {
        val application = RuntimeEnvironment.getApplication()
        val info = application.packageManager.getPackageInfo(
            application.packageName,
            PackageManager.GET_SERVICES,
        )
        val service = info.services.single { it.name == "dev.aurolink.app.service.UsbLinkForegroundService" }

        assertTrue(service.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0)
        org.junit.Assert.assertEquals(
            0,
            service.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
        )
    }

    @Test
    fun `manifest omits high-risk spyware and dropper permissions`() {
        val application = RuntimeEnvironment.getApplication()
        org.junit.Assert.assertEquals("dev.aurolink.app", application.packageName)
        val perms = application.packageManager.getPackageInfo(
            application.packageName,
            PackageManager.GET_PERMISSIONS,
        ).requestedPermissions.orEmpty().toSet()

        org.junit.Assert.assertFalse(Manifest.permission.REQUEST_INSTALL_PACKAGES in perms)
        org.junit.Assert.assertFalse(Manifest.permission.ACCESS_FINE_LOCATION in perms)
        org.junit.Assert.assertFalse(Manifest.permission.ACCESS_COARSE_LOCATION in perms)
        org.junit.Assert.assertFalse(Manifest.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION in perms)

        val services = application.packageManager.getPackageInfo(
            application.packageName,
            PackageManager.GET_SERVICES,
        ).services.orEmpty().map { it.name }.toSet()
        org.junit.Assert.assertFalse("dev.aurolink.app.widgets.MediaListenerService" in services)
    }

    private fun findTextWithSuffix(view: View, text: String): TextView? {
        if (view is TextView && view.text.toString().endsWith(text)) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findTextWithSuffix(view.getChildAt(index), text)?.let { return it }
            }
        }
        return null
    }

    private fun findButton(view: View, text: String): Button? {
        if (view is Button && view.text.toString() == text) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findButton(view.getChildAt(index), text)?.let { return it }
            }
        }
        return null
    }
}
