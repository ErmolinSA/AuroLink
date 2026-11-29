package dev.caraalink.diagnostics

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.preference.PreferenceManager
import dev.caraalink.settings.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class DebugModeAndReportTest {

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        PreferenceManager.getDefaultSharedPreferences(app).edit().clear().commit()
        DiagnosticLogger.clearAll(app)
    }

    @Test
    fun `debug mode defaults to true and persists toggle changes`() {
        val app = RuntimeEnvironment.getApplication()
        assertTrue(AppSettings.debugMode(app))
        assertFalse(AppSettings.verboseLogging(app))
        assertFalse(AppSettings.debugOverlay(app))

        AppSettings.setDebugMode(app, false)
        AppSettings.setVerboseLogging(app, true)
        AppSettings.setDebugOverlay(app, true)

        assertFalse(AppSettings.debugMode(app))
        assertTrue(AppSettings.verboseLogging(app))
        assertTrue(AppSettings.debugOverlay(app))
    }

    @Test
    fun `diagnostic logger records markers, ring buffer, and full merged report`() {
        val app = RuntimeEnvironment.getApplication()
        val logger = DiagnosticLogger(app, "test-sub")
        logger.log("first diagnostic line")
        val marker1 = DiagnosticLogger.recordMarker(app, "audio-glitch")
        val marker2 = DiagnosticLogger.recordMarker(app)

        assertEquals(1, marker1)
        assertEquals(2, marker2)

        val recent = DiagnosticLogger.recentLines(50)
        assertTrue(recent.any { it.contains("[test-sub] first diagnostic line") })
        assertTrue(recent.any { it.contains("USER MARKER #1 note=audio-glitch") })
        assertTrue(recent.any { it.contains("USER MARKER #2") })

        val report = DiagnosticLogger.createFullReportFile(app)
        assertTrue(report.exists())
        assertTrue(report.name.startsWith("aurolink-report-"))
        val content = report.readText()
        assertTrue(content.contains("AUROLINK DIAGNOSTIC REPORT"))
        assertTrue(content.contains("debugMode=true"))
        assertTrue(content.contains("first diagnostic line"))
        assertTrue(content.contains("USER MARKER #1 note=audio-glitch"))
    }

    @Test
    fun `messenger export resolves Telegram and MAX packages and falls back cleanly when absent`() {
        val app = RuntimeEnvironment.getApplication()
        val logger = DiagnosticLogger(app, "export") { file ->
            Uri.parse("content://dev.caraalink.fileprovider/internal_logs/${file.name}")
        }
        logger.log("line for messenger export")
        val report = DiagnosticLogger.createFullReportFile(app)

        // Neither installed -> null
        assertNull(logger.resolveMessengerPackage(DiagnosticLogger.MessengerTarget.TELEGRAM))
        assertNull(logger.resolveMessengerPackage(DiagnosticLogger.MessengerTarget.MAX))
        assertNull(logger.shareFileToMessengerIntent(report, DiagnosticLogger.MessengerTarget.TELEGRAM))
        assertNull(logger.shareFileToMessengerIntent(report, DiagnosticLogger.MessengerTarget.MAX))

        val shadowPm = Shadows.shadowOf(app.packageManager)
        val sendFilter = IntentFilter(Intent.ACTION_SEND).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addDataType("text/plain")
        }

        // Register Telegram Direct (.web) and MAX (ru.oneme.app)
        val tgComponent = ComponentName("org.telegram.messenger.web", "org.telegram.ui.LaunchActivity")
        shadowPm.addActivityIfNotPresent(tgComponent)
        shadowPm.addIntentFilterForActivity(tgComponent, sendFilter)

        val maxComponent = ComponentName("ru.oneme.app", "ru.oneme.app.ShareActivity")
        shadowPm.addActivityIfNotPresent(maxComponent)
        shadowPm.addIntentFilterForActivity(maxComponent, sendFilter)

        val builtTg = logger.shareFileToMessengerIntent(report, DiagnosticLogger.MessengerTarget.TELEGRAM, "Test TG")
        assertNotNull(builtTg)
        assertEquals("org.telegram.messenger.web", builtTg!!.`package`)
        assertEquals(Intent.ACTION_SEND, builtTg.action)
        assertEquals("text/plain", builtTg.type)
        assertEquals("Test TG", builtTg.getStringExtra(Intent.EXTRA_TEXT))
        assertNotNull(builtTg.clipData)
        assertTrue((builtTg.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)

        val builtMax = logger.shareFileToMessengerIntent(report, DiagnosticLogger.MessengerTarget.MAX, "Test MAX")
        assertNotNull(builtMax)
        assertEquals("ru.oneme.app", builtMax!!.`package`)
        assertEquals(Intent.ACTION_SEND, builtMax.action)
        assertNotNull(builtMax.clipData)
        assertTrue((builtMax.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
    }

    @Test
    fun `concurrent report exports use unique completed files`() {
        val app = RuntimeEnvironment.getApplication()
        DiagnosticLogger(app, "export").log("concurrent report body")
        val start = java.util.concurrent.CountDownLatch(1)
        val reports = java.util.Collections.synchronizedList(mutableListOf<java.io.File>())
        val threads = (0 until 8).map {
            Thread {
                start.await()
                reports += DiagnosticLogger.createFullReportFile(app)
            }
        }
        threads.forEach { it.start() }
        start.countDown()
        threads.forEach { it.join(5_000) }

        assertEquals(8, reports.size)
        assertEquals(8, reports.map { it.name }.toSet().size)
        val retained = reports.filter { it.exists() }
        assertTrue(retained.isNotEmpty())
        assertTrue(retained.size <= 3)
        assertTrue(retained.all { it.length() > 0L })
        assertTrue(retained.all { it.readText().contains("concurrent report body") })
    }

    @Test
    fun `debug console renders Russian controls and Telegram MAX buttons`() {
        val controller = Robolectric.buildActivity(DeveloperToolsActivity::class.java).setup()
        try {
            val text = visibleText(controller.get().findViewById(android.R.id.content))
            assertTrue(text, text.contains("Журнал и отладка"))
            assertTrue(text, text.contains("Режим отладки и логов"))
            assertTrue(text, text.contains("Текущее состояние"))
            assertTrue(text, text.contains("Поставить метку в журнале"))
            assertTrue(text, text.contains("Отправить в Telegram"))
            assertTrue(text, text.contains("Отправить в MAX"))
            assertTrue(text, text.contains("Журнал событий"))
            assertTrue(text, text.contains("Очистить журналы"))
            val telegram = findTextView(controller.get().findViewById(android.R.id.content), "Отправить в Telegram")
            assertNotNull(telegram)
            assertEquals(ViewGroup.LayoutParams.WRAP_CONTENT, telegram!!.layoutParams.height)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun findTextView(view: View, text: String): TextView? {
        if (view is TextView && view.text.toString() == text) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findTextView(view.getChildAt(index), text)?.let { return it }
            }
        }
        return null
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
