package dev.aurolink.app.connection

internal object ConnectionRecoveryPolicy {
    fun shouldStopDiagnosticOnError(hasSession: Boolean, hasDiagnostic: Boolean): Boolean =
        !hasSession && hasDiagnostic

    fun shouldReconnect(
        reason: String,
        stopping: Boolean,
        hasAccessory: Boolean,
        enabled: Boolean,
    ): Boolean {
        if (stopping || !hasAccessory || !enabled) return false
        return reason.contains("read failed", ignoreCase = true) ||
            reason.contains("write failed", ignoreCase = true) ||
            reason.contains("openAccessory() returned null", ignoreCase = true)
    }
}
