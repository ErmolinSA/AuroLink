package dev.aurolink.app

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.preference.PreferenceManager
import dev.aurolink.app.connection.ConnectionPhase
import dev.aurolink.app.connection.ConnectionSnapshot
import dev.aurolink.app.connection.ConnectionStateHolder
import dev.aurolink.app.onboarding.OnboardingActivity
import dev.aurolink.app.service.RecordingForegroundServiceShadow
import dev.aurolink.app.service.UsbLinkForegroundService
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.w3c.dom.Element

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru", shadows = [RecordingForegroundServiceShadow::class])
class RussianLocalizationTest {

    @Test
    fun `russian resources cover all default resources`() {
        val defaultStrings = resourceNames("values/strings.xml", "string")
        val russianStrings = resourceNames("values-ru/strings.xml", "string")
        assertEquals("Missing or extra Russian strings", defaultStrings, russianStrings)
        assertEquals(
            "Missing or extra Russian arrays",
            resourceNames("values/arrays.xml", "string-array"),
            resourceNames("values-ru/arrays.xml", "string-array"),
        )

        val defaultStringsMap = stringValues("values/strings.xml")
        val russianStringsMap = stringValues("values-ru/strings.xml")
        val placeholderRegex = Regex("""%\d+\$[sd]|%%""")
        for ((key, enValue) in defaultStringsMap) {
            val ruValue = russianStringsMap[key] ?: continue
            val enPlaceholders = placeholderRegex.findAll(enValue).map { it.value }.sorted().toList()
            val ruPlaceholders = placeholderRegex.findAll(ruValue).map { it.value }.sorted().toList()
            assertEquals("Format placeholders mismatch for $key", enPlaceholders, ruPlaceholders)
        }
        val untranslated = russianStringsMap
            .filterKeys { it !in setOf("app_name", "tile_android_auto", "weather_temperature", "main_car_model", "main_brand_subtitle") }
            .filterValues { !it.contains(Regex("[А-Яа-яЁё]")) }
        assertTrue("Strings without Russian text: $untranslated", untranslated.isEmpty())
        val nodes = parse("xml/root_preferences.xml").getElementsByTagName("*")
        for (index in 0 until nodes.length) {
            val element = nodes.item(index) as Element
            for (attribute in listOf("android:title", "android:summary")) {
                val reference = element.getAttribute(attribute)
                if (reference.isEmpty()) continue
                assertTrue("$attribute must use a string resource: $reference", reference.startsWith("@string/"))
                assertTrue(reference, reference.removePrefix("@string/") in defaultStrings)
            }
        }
        assertTrue(resourceNames("values/strings.xml", "plurals").contains("connection_byte_count"))
        assertEquals(
            resourceNames("values/strings.xml", "plurals"),
            resourceNames("values-ru/strings.xml", "plurals"),
        )
    }

    @Test
    fun `main and onboarding screens render Russian controls`() {
        val application = RuntimeEnvironment.getApplication()
        PreferenceManager.getDefaultSharedPreferences(application).edit()
            .putBoolean("update_auto_check", false).commit()
        val main = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val text = visibleText(main.get().findViewById(android.R.id.content))
            assertTrue(text, text.contains("AuroLink"))
            assertTrue(text, text.contains("Ожидание подключения"))
            assertTrue(text, text.contains("Подключить по Wi-Fi (QR)"))
            assertTrue(text, text.contains("Готовность"))
            assertFalse(text, text.contains("Waiting for connection"))
            assertFalse(text, text.contains("Setup checklist"))
        } finally {
            main.pause().stop().destroy()
        }

        val onboarding = Robolectric.buildActivity(OnboardingActivity::class.java)
        onboarding.get().getPreferences(Context.MODE_PRIVATE).edit().putBoolean("intro_shown", true).commit()
        onboarding.setup()
        try {
            val text = visibleText(onboarding.get().findViewById(android.R.id.content))
            assertTrue(text, text.contains("Микрофон"))
            assertTrue(text, text.contains("Разрешить"))
            assertFalse(text, text.contains("Battery optimization"))
        } finally {
            onboarding.pause().stop().destroy()
        }
    }

    @Test
    fun `connection notifications are localized`() {
        val controller = Robolectric.buildService(UsbLinkForegroundService::class.java).create()
        val manager = controller.get().getSystemService(NotificationManager::class.java)
        try {
            val expected = linkedMapOf(
                ConnectionSnapshot(phase = ConnectionPhase.DISCONNECTED) to "Отключено",
                ConnectionSnapshot(phase = ConnectionPhase.ATTACHED) to "USB подключён",
                ConnectionSnapshot(phase = ConnectionPhase.SNIFFING, bytesRead = 42) to
                    "Диагностика USB (42 байта)",
                ConnectionSnapshot(phase = ConnectionPhase.STREAMING) to "Передача изображения",
                ConnectionSnapshot(phase = ConnectionPhase.RECONNECTING, reconnectAttempts = 2) to
                    "Переподключение (попытка 2)…",
                ConnectionSnapshot(phase = ConnectionPhase.ERROR, lastError = "test") to "Ошибка: test",
            )
            for ((snapshot, status) in expected) {
                ConnectionStateHolder.update { snapshot }
                val notification = manager.activeNotifications.single { it.id == 1 }.notification
                assertEquals(status, notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
                assertEquals("Остановить", notification.actions.single().title.toString())
            }
        } finally {
            controller.destroy()
            ConnectionStateHolder.update { ConnectionSnapshot() }
        }
    }

    @Test
    fun `settings diagnostics and preview resolve Russian resources`() {
        val settings = Robolectric.buildActivity(dev.aurolink.app.settings.SettingsActivity::class.java).setup()
        try {
            val fragment = settings.get().supportFragmentManager.fragments
                .filterIsInstance<dev.aurolink.app.settings.SettingsActivity.RootPreferenceFragment>()
                .single()
            val preferences = mutableListOf<androidx.preference.Preference>()
            fun collect(group: androidx.preference.PreferenceGroup) {
                for (index in 0 until group.preferenceCount) {
                    val preference = group.getPreference(index)
                    preferences += preference
                    if (preference is androidx.preference.PreferenceGroup) collect(preference)
                }
            }
            collect(fragment.preferenceScreen)
            for (preference in preferences) {
                val title = preference.title?.toString().orEmpty()
                assertTrue("Untranslated preference: ${preference.key} / $title",
                    title == "Android Auto" || title.contains(Regex("[А-Яа-яЁё]")))
                val summary = preference.summary?.toString().orEmpty()
                assertTrue("Untranslated summary: ${preference.key} / $summary",
                    summary.isEmpty() || summary.contains(Regex("[А-Яа-яЁё]")))
            }
            val audioRoutes = fragment.findPreference<androidx.preference.ListPreference>("aa_audio_route")!!
            assertTrue(audioRoutes.entries.isNotEmpty())
            assertTrue(audioRoutes.entries.all { it.toString().contains(Regex("[А-Яа-яЁё]")) })
        } finally {
            settings.pause().stop().destroy()
        }

        val tools = Robolectric.buildActivity(dev.aurolink.app.diagnostics.DeveloperToolsActivity::class.java).setup()
        try {
            val text = visibleText(tools.get().findViewById(android.R.id.content))
            assertTrue(text, text.contains("Журнал и отладка"))
            assertTrue(text, text.contains("Очистить журналы"))
        } finally {
            tools.pause().stop().destroy()
        }

        val preview = Robolectric.buildActivity(dev.aurolink.app.aa.AaPreviewActivity::class.java).setup()
        try {
            val text = visibleText(preview.get().findViewById(android.R.id.content))
            assertTrue(text, text.contains("Экран телефона"))
            assertTrue(text, text.contains("Настройки"))
        } finally {
            preview.pause().stop().destroy()
        }

        val diagnostics = Robolectric.buildActivity(dev.aurolink.app.diagnostics.ConnectionDiagnosticsActivity::class.java).setup()
        try {
            val text = visibleText(diagnostics.get().findViewById(android.R.id.content))
            assertTrue(text, text.contains("Состояние:"))
            assertTrue(text, text.contains("Прочитано байт:"))
        } finally {
            diagnostics.pause().stop().destroy()
        }
        assertEquals("Нет активной передачи", dev.aurolink.app.diagnostics.PerfStats.summary(RuntimeEnvironment.getApplication()))
    }

    @Test
    fun `Russian byte quantities use the correct grammatical forms`() {
        val context = RuntimeEnvironment.getApplication()
        val id = context.resources.getIdentifier("connection_byte_count", "plurals", context.packageName)
        assertTrue("Missing byte-count plurals", id != 0)
        val expected = mapOf(1 to "1 байт", 2 to "2 байта", 5 to "5 байт", 21 to "21 байт", 22 to "22 байта")
        for ((count, text) in expected) {
            assertEquals(text, context.resources.getQuantityString(id, count, count))
        }
    }

    @Test
    fun `weather descriptions have Russian translations`() {
        val describe = dev.aurolink.app.video.WeatherProvider::class.java
            .getDeclaredMethod("describe", Context::class.java, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val provider = dev.aurolink.app.video.WeatherProvider
        val context = RuntimeEnvironment.getApplication()
        assertEquals("Ясно", describe.invoke(provider, context, 0))
        assertEquals("Гроза", describe.invoke(provider, context, 95))
        assertEquals("Снег", describe.invoke(provider, context, 71))
    }

    @Test
    @Config(sdk = [34], qualifiers = "en", shadows = [RecordingForegroundServiceShadow::class])
    fun `english system locale still renders Russian UI and notifications`() {
        val application = RuntimeEnvironment.getApplication()
        PreferenceManager.getDefaultSharedPreferences(application).edit()
            .putBoolean("update_auto_check", false).commit()
        val main = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val text = visibleText(main.get().findViewById(android.R.id.content))
            assertTrue("Expected Russian status on en locale, got:\n$text", text.contains("Ожидание подключения"))
            assertTrue(text, text.contains("Подключить по Wi-Fi (QR)"))
            assertTrue(text, text.contains("Готовность"))
            assertFalse(text, text.contains("Setup checklist"))
        } finally {
            main.pause().stop().destroy()
        }

        val controller = Robolectric.buildService(UsbLinkForegroundService::class.java).create()
        val manager = controller.get().getSystemService(NotificationManager::class.java)
        try {
            ConnectionStateHolder.update { ConnectionSnapshot(phase = ConnectionPhase.DISCONNECTED) }
            val notification = manager.activeNotifications.single { it.id == 1 }.notification
            assertEquals("Отключено", notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
            assertEquals("Остановить", notification.actions.single().title.toString())
        } finally {
            controller.destroy()
            ConnectionStateHolder.update { ConnectionSnapshot() }
        }
    }

    @Test
    fun `native AA defaults and new preferences are localized and persisted in car profiles`() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = PreferenceManager.getDefaultSharedPreferences(app)
        prefs.edit().clear().commit()

        assertTrue(dev.aurolink.app.settings.AppSettings.aaAutoLaunch(app))
        assertEquals(60, dev.aurolink.app.settings.AppSettings.frameRate(app))
        assertTrue(dev.aurolink.app.settings.AppSettings.aaTransparentMode(app))
        assertTrue(dev.aurolink.app.settings.AppSettings.aaDirectH264(app))
        assertEquals(dev.aurolink.app.settings.AppSettings.CarBodyColor.GRAPHITE, dev.aurolink.app.settings.AppSettings.carBodyColor(app))
        dev.aurolink.app.settings.AppSettings.setCarBodyColor(app, dev.aurolink.app.settings.AppSettings.CarBodyColor.GREEN)
        assertEquals(dev.aurolink.app.settings.AppSettings.CarBodyColor.GREEN, dev.aurolink.app.settings.AppSettings.carBodyColor(app))

        prefs.edit()
            .putBoolean("aa_transparent_mode", false)
            .putBoolean("aa_direct_h264", false)
            .commit()
        dev.aurolink.app.settings.CarProfiles.saveProfile(app, "Jetour")
        prefs.edit().clear().commit()
        assertTrue(dev.aurolink.app.settings.CarProfiles.loadProfile(app, "Jetour"))
        assertFalse(dev.aurolink.app.settings.AppSettings.aaTransparentMode(app))
        assertFalse(dev.aurolink.app.settings.AppSettings.aaDirectH264(app))

        val settings = Robolectric.buildActivity(dev.aurolink.app.settings.SettingsActivity::class.java).setup()
        try {
            val fragment = settings.get().supportFragmentManager.fragments
                .filterIsInstance<dev.aurolink.app.settings.SettingsActivity.RootPreferenceFragment>()
                .single()
            val audioPref = fragment.findPreference<androidx.preference.ListPreference>("aa_audio_route")
            val debugPref = fragment.findPreference<androidx.preference.SwitchPreferenceCompat>("debug_mode")
            val logsPref = fragment.findPreference<androidx.preference.Preference>("developer_tools")
            assertTrue(audioPref != null && audioPref.title.toString().contains(Regex("[А-Яа-яЁё]")))
            assertTrue(debugPref != null && debugPref.title.toString().contains(Regex("[А-Яа-яЁё]")))
            assertTrue(logsPref != null && logsPref.title.toString().contains(Regex("[А-Яа-яЁё]")))
            // Technical video knobs are intentionally hidden so the settings screen stays approachable
            assertEquals(null, fragment.findPreference<androidx.preference.Preference>("video_resolution_custom_width"))
            assertEquals(null, fragment.findPreference<androidx.preference.Preference>("video_bitrate_kbps"))
            assertEquals(null, fragment.findPreference<androidx.preference.Preference>("video_dpi_manual"))
            assertEquals(null, fragment.findPreference<androidx.preference.Preference>("video_downscale_720p"))
        } finally {
            settings.pause().stop().destroy()
        }
    }

    private fun resourceNames(path: String, tag: String): Set<String> {
        val document = parse(path)
        val nodes = document.getElementsByTagName(tag)
        return (0 until nodes.length).mapTo(linkedSetOf()) {
            (nodes.item(it) as Element).getAttribute("name")
        }
    }

    private fun stringValues(path: String): Map<String, String> {
        val nodes = parse(path).getElementsByTagName("string")
        return (0 until nodes.length).associate {
            val element = nodes.item(it) as Element
            element.getAttribute("name") to element.textContent
        }
    }

    private fun parse(path: String): org.w3c.dom.Document {
        val file = File("src/main/res", path)
        assertTrue("Missing resource file: ${file.absolutePath}", file.isFile)
        return DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
    }

    private fun visibleText(view: View): String {
        val result = StringBuilder()
        fun visit(current: View) {
            if (current is TextView) result.appendLine(current.text)
            if (current is ViewGroup) {
                for (index in 0 until current.childCount) visit(current.getChildAt(index))
            }
        }
        visit(view)
        return result.toString()
    }
}
