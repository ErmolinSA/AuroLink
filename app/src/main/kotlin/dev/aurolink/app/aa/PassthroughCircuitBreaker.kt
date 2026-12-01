package dev.aurolink.app.aa

import android.content.Context
import androidx.preference.PreferenceManager

/**
 * Automatic circuit breaker preventing Direct H.264 Passthrough from repeatedly
 * crashing a head unit's Android 9 decoder across USB auto-reconnects.
 *
 * - Runs only on connect/disconnect (zero hot-path overhead during streaming).
 * - A transport error within [QUICK_FAILURE_WINDOW_MS] of starting passthrough
 *   immediately routes the next reconnect to safe ENCODER mode.
 * - [AUTO_DISABLE_THRESHOLD] consecutive quick failures persistently disable
 *   `aa_direct_h264` so the user is protected until they manually re-enable it.
 * - A stable passthrough session lasting >= [STABLE_SESSION_MS] clears the counter.
 */
object PassthroughCircuitBreaker {

    enum class Action { NONE, SKIP_NEXT_RECONNECT, AUTO_DISABLED_PASSTHROUGH }

    private const val PREFS_NAME = "hu_safety"
    private const val KEY_QUICK_FAILURES = "passthrough_quick_failures"
    const val QUICK_FAILURE_WINDOW_MS = 15_000L
    const val STABLE_SESSION_MS = 30_000L
    const val AUTO_DISABLE_THRESHOLD = 2

    @Volatile
    private var skipPassthroughInProcess = false

    fun shouldSkipPassthrough(): Boolean = skipPassthroughInProcess

    @Synchronized
    fun consumeSkipForReconnect(): Boolean {
        val skip = skipPassthroughInProcess
        skipPassthroughInProcess = false
        return skip
    }

    fun quickFailureCount(context: Context): Int =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_QUICK_FAILURES, 0)

    fun statusSummary(context: Context): String {
        val count = quickFailureCount(context)
        return "skipInProcess=$skipPassthroughInProcess quickFailures=$count/$AUTO_DISABLE_THRESHOLD"
    }

    fun reset(context: Context) {
        skipPassthroughInProcess = false
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_QUICK_FAILURES, 0)
            .apply()
    }

    fun recordDisconnect(
        context: Context,
        passthroughStartedAtMs: Long,
        nowMs: Long,
        reason: String,
    ): Action {
        if (passthroughStartedAtMs <= 0L) return Action.NONE
        if (reason == "stopped by user") return Action.NONE
        val elapsed = (nowMs - passthroughStartedAtMs).coerceAtLeast(0L)
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (elapsed >= STABLE_SESSION_MS) {
            skipPassthroughInProcess = false
            if (prefs.getInt(KEY_QUICK_FAILURES, 0) != 0) {
                prefs.edit().putInt(KEY_QUICK_FAILURES, 0).apply()
            }
            return Action.NONE
        }
        if (elapsed < QUICK_FAILURE_WINDOW_MS) {
            val failures = prefs.getInt(KEY_QUICK_FAILURES, 0) + 1
            skipPassthroughInProcess = true
            if (failures >= AUTO_DISABLE_THRESHOLD) {
                prefs.edit().putInt(KEY_QUICK_FAILURES, 0).apply()
                PreferenceManager.getDefaultSharedPreferences(appCtx)
                    .edit()
                    .putBoolean("aa_direct_h264", false)
                    .apply()
                return Action.AUTO_DISABLED_PASSTHROUGH
            }
            prefs.edit().putInt(KEY_QUICK_FAILURES, failures).apply()
            return Action.SKIP_NEXT_RECONNECT
        }
        return Action.NONE
    }
}
