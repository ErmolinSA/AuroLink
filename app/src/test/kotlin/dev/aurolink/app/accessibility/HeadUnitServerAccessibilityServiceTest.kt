package dev.aurolink.app.accessibility

import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HeadUnitServerAccessibilityServiceTest {

    @Test
    fun `Russian Android Auto start and stop actions are recognized`() {
        val service = HeadUnitServerAccessibilityService()
        for (fieldName in listOf("START_TEXTS", "STOP_TEXTS")) {
            val candidates = labels(fieldName)
            val label = if (fieldName == "START_TEXTS") {
                "Запустить сервер головного устройства"
            } else {
                "Остановить сервер головного устройства"
            }
            val node = mock(AccessibilityNodeInfo::class.java)
            val root = mock(AccessibilityNodeInfo::class.java)
            `when`(root.findAccessibilityNodeInfosByText(label)).thenReturn(listOf(node))
            `when`(node.text).thenReturn(label)

            val method = HeadUnitServerAccessibilityService::class.java
                .getDeclaredMethod("findExactText", AccessibilityNodeInfo::class.java, Array<String>::class.java)
                .apply { isAccessible = true }
            assertSame(label, node, method.invoke(service, root, candidates))
        }
    }

    @Test
    fun `Russian Android Auto overflow description can be clicked`() {
        val service = HeadUnitServerAccessibilityService()
        val node = mock(AccessibilityNodeInfo::class.java)
        `when`(node.contentDescription).thenReturn("Другие параметры")
        `when`(node.isClickable).thenReturn(true)
        `when`(node.performAction(AccessibilityNodeInfo.ACTION_CLICK)).thenReturn(true)
        val method = HeadUnitServerAccessibilityService::class.java
            .getDeclaredMethod("clickByDescription", AccessibilityNodeInfo::class.java, Array<String>::class.java)
            .apply { isAccessible = true }

        assertTrue(method.invoke(service, node, labels("OVERFLOW_DESCRIPTIONS")) as Boolean)
    }

    @Test
    fun `Russian overflow description matches both Ещё and Еще without yo`() {
        val service = HeadUnitServerAccessibilityService()
        val method = HeadUnitServerAccessibilityService::class.java
            .getDeclaredMethod("clickByDescription", AccessibilityNodeInfo::class.java, Array<String>::class.java)
            .apply { isAccessible = true }
        for (desc in listOf("Ещё", "Еще", "Дополнительные функции")) {
            val node = mock(AccessibilityNodeInfo::class.java)
            `when`(node.contentDescription).thenReturn(desc)
            `when`(node.isClickable).thenReturn(true)
            `when`(node.performAction(AccessibilityNodeInfo.ACTION_CLICK)).thenReturn(true)
            assertTrue("Expected $desc to match", method.invoke(service, node, labels("OVERFLOW_DESCRIPTIONS")) as Boolean)
        }
    }

    @Test
    fun `delayed back is cancelled when another app is foreground`() {
        val service = org.mockito.Mockito.spy(HeadUnitServerAccessibilityService())
        val root = mock(AccessibilityNodeInfo::class.java)
        `when`(root.packageName).thenReturn("example.other.app")
        org.mockito.Mockito.doReturn(root).`when`(service).rootInActiveWindow
        org.mockito.Mockito.doReturn(true).`when`(service)
            .performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)

        HeadUnitServerAccessibilityService::class.java.getDeclaredMethod("deactivate", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(service, 1)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
            .idleFor(1, java.util.concurrent.TimeUnit.SECONDS)

        org.mockito.Mockito.verify(service, org.mockito.Mockito.never())
            .performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
    }

    @Suppress("UNCHECKED_CAST")
    private fun labels(fieldName: String): Array<String> =
        HeadUnitServerAccessibilityService::class.java.getDeclaredField(fieldName)
            .apply { isAccessible = true }
            .get(HeadUnitServerAccessibilityService.Companion) as Array<String>
}
