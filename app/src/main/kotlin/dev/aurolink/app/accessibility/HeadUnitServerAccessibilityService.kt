package dev.aurolink.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Automates the one step that's actually safe to automate: once Android
 * Auto's own Settings screen is in front, open its overflow menu, detect
 * whether the head unit server is currently running (menu shows "Stop...")
 * or not ("Start..."), and tap "Start" only when it's actually off --
 * confirmed live (2026-11-04) that treating this as a blind toggle could
 * tap "Stop" on an already-running, healthy server (a failed TCP probe
 * elsewhere isn't proof the server is off), killing a working AA session.
 * Once that tap lands (or there was nothing to do), a single back press
 * closes AA's Settings screen and
 * leaves the phone on whatever was actually in front before (or home, if
 * there wasn't anything) -- this used to force CarAALink's own activity to
 * the front instead, which stole phone focus from whatever the owner was
 * doing on it for a background car-screen automation. The "tap Version 10x"
 * developer-mode toggle is deliberately NOT automated here.
 *
 * CONFIRMED by decompiling PhoneAuto-beta-2027-01-19.apk (jadx, this
 * session — see claude/roadmap.md): its own
 * com.google.android.projection.sink.ui.HeadUnitServerAccessibilityService
 * does exactly this and nothing more. The Version-tap stays a one-time
 * manual step guided by that app's own on-screen instructions, not something
 * their accessibility service touches. Our first implementation tried to
 * automate that step too and that's exactly why it failed on real hardware
 * (gave up at "FIND_VERSION") -- this rewrite matches the confirmed real
 * behavior instead of guessing at a fix.
 *
 * English action strings, the overflow content-description, and the
 * arm-before-launch pattern below are taken from that decompiled source.
 * The matcher also accepts their Russian equivalents.
 */
@Suppress("DEPRECATION")
class HeadUnitServerAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "HeadUnitServerA11y"
        private const val ARM_WINDOW_MS = 20_000L
        private const val ANDROID_AUTO_PACKAGE = "com.google.android.projection.gearhead"

        private val START_TEXTS = arrayOf(
            "Start head unit server", "Start headunit server",
            "Запустить сервер головного устройства", "Запустить сервер магнитолы",
            "Запустить сервер медиасистемы",
        )
        private val STOP_TEXTS = arrayOf(
            "Stop head unit server", "Stop headunit server",
            "Остановить сервер головного устройства", "Остановить сервер магнитолы",
            "Остановить сервер медиасистемы",
        )
        private val OVERFLOW_DESCRIPTIONS = arrayOf(
            "More options", "More", "Другие параметры", "Ещё", "Еще",
            "Дополнительные параметры", "Дополнительные функции", "Другие настройки",
        )

        internal fun normalizeLabel(text: String): String =
            text.trim().lowercase(java.util.Locale.ROOT).replace('ё', 'е')

        @Volatile
        var instance: HeadUnitServerAccessibilityService? = null

        @Volatile
        private var armed = false

        @Volatile
        private var armedUntil = 0L
        @Volatile
        private var recoverIfRunning = false
        @Volatile
        private var recoveryStopTapped = false
        @Volatile
        private var recoveryMenuAttempts = 0
        @Volatile
        private var operationGeneration = 0L

        /** Call right before launching Android Auto's Settings UI. */
        fun arm(recoverIfRunning: Boolean = false) {
            operationGeneration++
            instance?.resetRuntimeState()
            armed = true
            this.recoverIfRunning = recoverIfRunning
            recoveryStopTapped = false
            recoveryMenuAttempts = 0
            armedUntil = SystemClock.uptimeMillis() + ARM_WINDOW_MS
        }

        fun disarm() {
            operationGeneration++
            armed = false
            recoverIfRunning = false
            recoveryStopTapped = false
            recoveryMenuAttempts = 0
            instance?.resetRuntimeState()
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var overflowOpened = false

    private fun resetRuntimeState() {
        operationGeneration++
        overflowOpened = false
        handler.removeCallbacksAndMessages(null)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onDestroy() {
        resetRuntimeState()
        if (instance == this) instance = null
        super.onDestroy()
    }

    override fun onInterrupt() {}

    fun backOnPhone() {
        performGlobalAction(GLOBAL_ACTION_BACK)
    }

    /**
     * Legacy phone-mirror touch replay. Intentionally no-ops unless the service config declares
     * `canPerformGestures` (kept disabled for Play Protect hygiene).
     */
    fun dispatchStroke(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val caps = serviceInfo?.capabilities ?: 0
        if (caps and android.accessibilityservice.AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES == 0) {
            return
        }
        if (!x1.isFinite() || !y1.isFinite() || !x2.isFinite() || !y2.isFinite()) return
        val safeDuration = durationMs.coerceIn(1L, 60_000L)
        val path = android.graphics.Path().apply {
            moveTo(x1.coerceAtLeast(0f), y1.coerceAtLeast(0f))
            lineTo(x2.coerceAtLeast(0f), y2.coerceAtLeast(0f))
        }
        val gesture = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, safeDuration))
            .build()
        dispatchGesture(gesture, null, null)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!armed) return
        if (SystemClock.uptimeMillis() >= armedUntil) {
            disarm()
            return
        }

        val type = event?.eventType ?: return
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            return
        }

        val root = rootInActiveWindow ?: return
        try {
            if (root.packageName?.toString() != ANDROID_AUTO_PACKAGE) return
            if (overflowOpened) {
                val startNode = findExactText(root, START_TEXTS)
                if (startNode != null) {
                    val clicked = try {
                        clickUpToAncestor(startNode, root)
                    } finally {
                        if (startNode !== root) runCatching { startNode.recycle() }
                    }
                    if (clicked) {
                        Log.i(TAG, "Head unit server was off -- tapped 'Start head unit server'")
                        deactivate(pressBackCount = 1)
                        return
                    }
                } else {
                    val stopNode = findExactText(root, STOP_TEXTS)
                    if (stopNode != null) {
                        try {
                            if (recoverIfRunning && !recoveryStopTapped) {
                                if (clickUpToAncestor(stopNode, root)) {
                                    Log.w(TAG, "Head unit server is enabled but unresponsive -- tapped Stop for one controlled restart")
                                    recoveryStopTapped = true
                                    overflowOpened = false
                                    recoveryMenuAttempts = 0
                                    handler.postDelayed(::reopenMenuForRecovery, 900L)
                                    return
                                }
                            } else if (recoveryStopTapped) {
                                return
                            } else {
                                Log.i(TAG, "Head unit server already on -- leaving it alone")
                                // First back dismisses the open overflow popup; second closes AA Settings.
                                deactivate(pressBackCount = 2)
                                return
                            }
                        } finally {
                            if (stopNode !== root) runCatching { stopNode.recycle() }
                        }
                    }
                }
            }

            if (!overflowOpened && clickByDescription(root, root, OVERFLOW_DESCRIPTIONS)) {
                Log.i(TAG, "Opened overflow menu")
                overflowOpened = true
            }
        } finally {
            runCatching { root.recycle() }
        }
    }

    private fun deactivate(pressBackCount: Int) {
        val generation = ++operationGeneration
        armed = false
        recoverIfRunning = false
        overflowOpened = false
        recoveryStopTapped = false
        recoveryMenuAttempts = 0
        handler.removeCallbacksAndMessages(null)
        if (pressBackCount >= 1) {
            handler.postDelayed({ performBackIfStillInAndroidAuto(generation) }, 300L)
        }
        if (pressBackCount >= 2) {
            handler.postDelayed({ performBackIfStillInAndroidAuto(generation) }, 750L)
        }
    }

    private fun performBackIfStillInAndroidAuto(generation: Long) {
        if (generation != operationGeneration) return
        val root = rootInActiveWindow ?: return
        try {
            if (root.packageName?.toString() == ANDROID_AUTO_PACKAGE) {
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
        } finally {
            runCatching { root.recycle() }
        }
    }

    private fun reopenMenuForRecovery() {
        if (!armed || !recoveryStopTapped) return
        if (SystemClock.uptimeMillis() >= armedUntil) {
            disarm()
            return
        }
        val root = rootInActiveWindow
        if (root != null) {
            try {
                if (root.packageName?.toString() == ANDROID_AUTO_PACKAGE &&
                    clickByDescription(root, root, OVERFLOW_DESCRIPTIONS)
                ) {
                    Log.i(TAG, "Reopened Android Auto menu to start the server after recovery")
                    overflowOpened = true
                    return
                }
            } finally {
                runCatching { root.recycle() }
            }
        }
        recoveryMenuAttempts++
        if (recoveryMenuAttempts < 8) handler.postDelayed(::reopenMenuForRecovery, 500L)
        else {
            Log.e(TAG, "Could not reopen Android Auto menu after stopping the unresponsive server")
            deactivate(pressBackCount = 1)
        }
    }

    private fun findExactText(root: AccessibilityNodeInfo, candidates: Array<String>): AccessibilityNodeInfo? {
        for (candidate in candidates) {
            val expected = normalizeLabel(candidate)
            val matches = root.findAccessibilityNodeInfosByText(candidate) ?: continue
            var found: AccessibilityNodeInfo? = null
            for (node in matches) {
                val text = node.text?.toString()
                if (found == null && text != null && normalizeLabel(text) == expected) {
                    found = node
                } else if (node !== root) {
                    runCatching { node.recycle() }
                }
            }
            if (found != null) return found
        }
        return null
    }

    private fun clickByDescription(node: AccessibilityNodeInfo, candidates: Array<String>): Boolean =
        clickByDescription(node, node, candidates)

    private fun clickByDescription(
        node: AccessibilityNodeInfo,
        root: AccessibilityNodeInfo,
        candidates: Array<String>,
    ): Boolean {
        val desc = node.contentDescription?.toString()
        if (desc != null) {
            val normalizedDesc = normalizeLabel(desc)
            if (candidates.any { normalizeLabel(it) == normalizedDesc } && clickUpToAncestor(node, root)) {
                return true
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val clicked = try {
                clickByDescription(child, root, candidates)
            } finally {
                if (child !== root) runCatching { child.recycle() }
            }
            if (clicked) return true
        }
        return false
    }

    private fun clickUpToAncestor(node: AccessibilityNodeInfo, root: AccessibilityNodeInfo? = null): Boolean {
        var target: AccessibilityNodeInfo? = node
        var hops = 0
        while (target != null && hops < 6) {
            val current = target
            if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                if (current !== node && current !== root) runCatching { current.recycle() }
                return true
            }
            val parent = current.parent
            if (current !== node && current !== root) runCatching { current.recycle() }
            target = parent
            hops++
        }
        val leftover = target
        if (leftover != null && leftover !== node && leftover !== root) runCatching { leftover.recycle() }
        return false
    }
}
