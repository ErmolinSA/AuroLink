package dev.aurolink.app.aa

import android.content.Context
import android.media.AudioManager
import android.os.Build
import java.util.concurrent.Executors

/**
 * Loopback-safe Android Auto audio focus arbitrator.
 *
 * On single-phone loopback, CarAALink, Gearhead, Spotify/Yandex Music, and Maps
 * all share one Android [AudioManager]. Calling `requestAudioFocus(AUDIOFOCUS_GAIN)`
 * from CarAALink would preempt the user's own music app in a self-kill loop.
 *
 * Instead, this controller maps AA `AudioFocusRequestType` to exact `aasdk`
 * `AudioFocusStateType` responses and monitors real phone call state via
 * [AudioManager.mode] / [AudioManager.OnModeChangedListener] (API 31+) to emit
 * unsolicited [STATE_LOSS_TRANSIENT] on incoming calls and restore [STATE_GAIN]
 * when the call ends.
 */
class AaAudioFocusController(
    context: Context,
    private val onUnsolicitedFocusState: (Int) -> Unit,
) {

    companion object {
        // AudioFocusRequestType.proto
        const val REQ_GAIN = 1
        const val REQ_GAIN_TRANSIENT = 2
        const val REQ_GAIN_TRANSIENT_MAY_DUCK = 3
        const val REQ_RELEASE = 4

        // AudioFocusStateType.proto (confirmed in aasdk)
        const val STATE_GAIN = 1
        const val STATE_GAIN_TRANSIENT = 2
        const val STATE_LOSS = 3
        const val STATE_LOSS_TRANSIENT_CAN_DUCK = 4
        const val STATE_LOSS_TRANSIENT = 5
        const val STATE_GAIN_MEDIA_ONLY = 6
        const val STATE_GAIN_TRANSIENT_GUIDANCE_ONLY = 7
    }

    private val audioManager = context.applicationContext.getSystemService(AudioManager::class.java)
    private var aaHoldsMediaFocus = false
    private var callSuspendedFocus = false
    private var modeListenerRegistered = false
    private var modeExecutor: java.util.concurrent.ExecutorService? = null
    private var legacyModeFuture: java.util.concurrent.ScheduledFuture<*>? = null
    private var modeListener: Any? = null

    private fun isCallActiveMode(mode: Int): Boolean =
        mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE

    private fun isCallActiveNow(): Boolean {
        val mode = runCatching { audioManager?.mode }.getOrNull() ?: AudioManager.MODE_NORMAL
        return isCallActiveMode(mode)
    }

    @Synchronized
    fun handleRequest(requestType: Int): Int {
        val inCall = isCallActiveNow()
        return when (requestType) {
            REQ_GAIN -> {
                aaHoldsMediaFocus = true
                if (inCall) {
                    callSuspendedFocus = true
                    STATE_LOSS_TRANSIENT
                } else {
                    callSuspendedFocus = false
                    STATE_GAIN
                }
            }
            REQ_GAIN_TRANSIENT -> {
                if (inCall) STATE_LOSS_TRANSIENT else STATE_GAIN_TRANSIENT
            }
            REQ_GAIN_TRANSIENT_MAY_DUCK -> STATE_GAIN_TRANSIENT_GUIDANCE_ONLY
            REQ_RELEASE -> {
                aaHoldsMediaFocus = false
                callSuspendedFocus = false
                STATE_LOSS
            }
            else -> if (inCall) STATE_LOSS_TRANSIENT else STATE_GAIN
        }
    }

    /** Exposed for unit tests and invoked by [AudioManager.OnModeChangedListener]. */
    @Synchronized
    fun onAudioModeChanged(mode: Int) {
        val inCall = isCallActiveMode(mode)
        if (inCall) {
            if (aaHoldsMediaFocus && !callSuspendedFocus) {
                callSuspendedFocus = true
                onUnsolicitedFocusState(STATE_LOSS_TRANSIENT)
            }
        } else if (callSuspendedFocus && aaHoldsMediaFocus) {
            callSuspendedFocus = false
            onUnsolicitedFocusState(STATE_GAIN)
        }
    }

    @Synchronized
    fun startMonitoring() {
        if (modeListenerRegistered) return
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val executor = Executors.newSingleThreadExecutor { r ->
                Thread(r, "AaAudioFocus-mode").apply { isDaemon = true }
            }
            val listener = AudioManager.OnModeChangedListener { newMode ->
                onAudioModeChanged(newMode)
            }
            runCatching {
                am.addOnModeChangedListener(executor, listener)
                modeExecutor = executor
                modeListener = listener
                modeListenerRegistered = true
            }.onFailure {
                executor.shutdownNow()
            }
        } else {
            val executor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "AaAudioFocus-legacy-mode").apply { isDaemon = true }
            }
            runCatching {
                legacyModeFuture = executor.scheduleWithFixedDelay(
                    { onAudioModeChanged(am.mode) },
                    500L,
                    500L,
                    java.util.concurrent.TimeUnit.MILLISECONDS,
                )
                modeExecutor = executor
                modeListenerRegistered = true
            }.onFailure {
                executor.shutdownNow()
            }
        }
    }

    @Synchronized
    fun stop() {
        if (modeListenerRegistered && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val listener = modeListener as? AudioManager.OnModeChangedListener
            if (listener != null) {
                runCatching { audioManager?.removeOnModeChangedListener(listener) }
            }
        }
        modeListenerRegistered = false
        modeListener = null
        legacyModeFuture?.cancel(true)
        legacyModeFuture = null
        modeExecutor?.shutdownNow()
        modeExecutor = null
        aaHoldsMediaFocus = false
        callSuspendedFocus = false
    }
}
