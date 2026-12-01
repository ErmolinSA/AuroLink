package dev.aurolink.app.aa

internal object AaWatchdogPolicy {
    fun shouldRestart(
        hasReceivedVideo: Boolean,
        isConnectionActive: Boolean,
        videoFocusMode: Int,
        staleMs: Long,
        startupThresholdMs: Long,
        stallThresholdMs: Long,
    ): Boolean {
        if (!isConnectionActive || videoFocusMode == 2) return false
        val threshold = if (hasReceivedVideo) stallThresholdMs else startupThresholdMs
        return staleMs > threshold
    }
}
