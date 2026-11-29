package dev.caraalink

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.preference.PreferenceManager
import dev.caraalink.connection.ConnectionPhase
import dev.caraalink.connection.ConnectionSnapshot
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.onboarding.OnboardingActivity
import dev.caraalink.service.RecordingForegroundServiceShadow
import dev.caraalink.service.UsbLinkForegroundService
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
            .filterKeys { it !in setOf("app_name", "tile_android_auto", "weather_temperature", "main_car_model") }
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
            assertTrue(text, text.contains("Ожидание USB"))
            assertTrue(text, text.contains("Запустить Android Auto"))
            assertTrue(text, text.contains("Готовность"))
            assertFalse(text, text.contains("Waiting for USB"))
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
        val settings = Robolectric.buildActivity(dev.caraalink.settings.SettingsActivity::class.java).setup()
        try {
            val fragment = settings.get().supportFragmentManager
                .findFragmentById(android.R.id.content) as dev.caraalink.settings.SettingsActivity.RootPreferenceFragment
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
            val frameRates = fragment.findPreference<androidx.preference.ListPreference>("video_frame_rate")!!
            assertEquals(listOf("30 к/с", "60 к/с"), frameRates.entries.map(CharSequence::toString))
        } finally {
            settings.pause().stop().destroy()
        }

        val tools = Robolectric.buildActivity(dev.caraalink.diagnostics.DeveloperToolsActivity::class.java).setup()
        try {
            val text = visibleText(tools.get().findViewById(android.R.id.content))
            assertTrue(text, text.contains("Журнал и отладка"))
            assertTrue(text, text.contains("Очистить журналы"))
        } finally {
            tools.pause().stop().destroy()
        }

        val preview = Robolectric.buildActivity(dev.caraalink.aa.AaPreviewActivity::class.java).setup()
        try {
            val text = visibleText(preview.get().findViewById(android.R.id.content))
            assertTrue(text, text.contains("Экран телефона"))
            assertTrue(text, text.contains("Настройки"))
        } finally {
            preview.pause().stop().destroy()
        }

        val diagnostics = Robolectric.buildActivity(dev.caraalink.diagnostics.ConnectionDiagnosticsActivity::class.java).setup()
        try {
            val text = visibleText(diagnostics.get().findViewById(android.R.id.content))
            assertTrue(text, text.contains("Состояние:"))
            assertTrue(text, text.contains("Прочитано байт:"))
        } finally {
            diagnostics.pause().stop().destroy()
        }
        assertEquals("Нет активной передачи", dev.caraalink.diagnostics.PerfStats.summary(RuntimeEnvironment.getApplication()))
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
        val describe = dev.caraalink.video.WeatherProvider::class.java
            .getDeclaredMethod("describe", Context::class.java, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val provider = dev.caraalink.video.WeatherProvider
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
            assertTrue("Expected Russian status on en locale, got:\n$text", text.contains("Ожидание USB"))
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

        assertTrue(dev.caraalink.settings.AppSettings.aaAutoLaunch(app))
        assertEquals(60, dev.caraalink.settings.AppSettings.frameRate(app))
        assertTrue(dev.caraalink.settings.AppSettings.aaTransparentMode(app))
        assertTrue(dev.caraalink.settings.AppSettings.aaDirectH264(app))
        assertEquals(dev.caraalink.settings.AppSettings.CarBodyColor.GRAPHITE, dev.caraalink.settings.AppSettings.carBodyColor(app))
        dev.caraalink.settings.AppSettings.setCarBodyColor(app, dev.caraalink.settings.AppSettings.CarBodyColor.GREEN)
        assertEquals(dev.caraalink.settings.AppSettings.CarBodyColor.GREEN, dev.caraalink.settings.AppSettings.carBodyColor(app))

        prefs.edit()
            .putBoolean("aa_transparent_mode", false)
            .putBoolean("aa_direct_h264", false)
            .commit()
        dev.caraalink.settings.CarProfiles.saveProfile(app, "Jetour")
        prefs.edit().clear().commit()
        assertTrue(dev.caraalink.settings.CarProfiles.loadProfile(app, "Jetour"))
        assertFalse(dev.caraalink.settings.AppSettings.aaTransparentMode(app))
        assertFalse(dev.caraalink.settings.AppSettings.aaDirectH264(app))

        val settings = Robolectric.buildActivity(dev.caraalink.settings.SettingsActivity::class.java).setup()
        try {
            val fragment = settings.get().supportFragmentManager
                .findFragmentById(android.R.id.content) as dev.caraalink.settings.SettingsActivity.RootPreferenceFragment
            val transparentPref = fragment.findPreference<androidx.preference.SwitchPreferenceCompat>("aa_transparent_mode")
            val directPref = fragment.findPreference<androidx.preference.SwitchPreferenceCompat>("aa_direct_h264")
            assertTrue(transparentPref != null && transparentPref.title.toString().contains(Regex("[А-Яа-яЁё]")))
            assertTrue(directPref != null && directPref.title.toString().contains(Regex("[А-Яа-яЁё]")))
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
