package dev.aurolink.app.wifi

import java.util.Locale

/**
 * Pure-Kotlin reconnect policy for Wi-Fi Direct / CarbitLink wireless sessions,
 * analogous to [dev.aurolink.app.connection.ConnectionRecoveryPolicy] for USB.
 */
object WifiReconnectPolicy {

    const val MAX_ATTEMPTS = 5
    private const val BASE_DELAY_MS = 2_000L
    private const val MAX_DELAY_MS = 10_000L

    enum class FailureKind {
        USER_STOP,
        WIFI_DISABLED,
        PERMISSION_MISSING,
        UNSUPPORTED,
        GROUP_LOST,
        SESSION_DROPPED,
        DISCOVERY_TIMEOUT,
    }

    fun classify(reason: String, groupLost: Boolean = false): FailureKind {
        val lower = reason.lowercase(Locale.US)
        if (lower == "stopped by user") return FailureKind.USER_STOP
        if (lower.contains("wi-fi выключен") || lower.contains("включите wi-fi")) {
            return FailureKind.WIFI_DISABLED
        }
        if (lower.contains("нет разрешения") || lower.contains("permission")) {
            return FailureKind.PERMISSION_MISSING
        }
        if (lower.contains("не поддерживается") ||
            lower.contains("не удалось инициализировать") ||
            lower.contains("не удалось открыть wi-fi tcp порты")
        ) {
            return FailureKind.UNSUPPORTED
        }
        if (groupLost || lower.contains("group lost")) {
            return FailureKind.GROUP_LOST
        }
        if (lower.contains("carhello") ||
            lower.contains("connect back") ||
            lower.contains("car closed tcp") ||
            lower.contains("read failed")
        ) {
            return FailureKind.SESSION_DROPPED
        }
        return FailureKind.DISCOVERY_TIMEOUT
    }

    fun shouldReconnect(
        reason: String,
        stopping: Boolean,
        hasTarget: Boolean,
        attemptSoFar: Int,
        groupLost: Boolean = false,
    ): Boolean {
        if (stopping || !hasTarget || attemptSoFar >= MAX_ATTEMPTS) return false
        return when (classify(reason, groupLost)) {
            FailureKind.GROUP_LOST,
            FailureKind.SESSION_DROPPED,
            FailureKind.DISCOVERY_TIMEOUT -> true
            FailureKind.USER_STOP,
            FailureKind.WIFI_DISABLED,
            FailureKind.PERMISSION_MISSING,
            FailureKind.UNSUPPORTED -> false
        }
    }

    /** Clears cached car IP when CarHello / TCP connect-back fails so next attempt rediscovers cleanly. */
    fun shouldClearCachedIp(reason: String): Boolean {
        val lower = reason.lowercase(Locale.US)
        return lower.contains("carhello") || lower.contains("connect back")
    }

    fun backoffDelayMs(attempt: Int): Long {
        val shift = (attempt - 1).coerceIn(0, 4)
        return (BASE_DELAY_MS * (1L shl shift)).coerceAtMost(MAX_DELAY_MS)
    }
}
