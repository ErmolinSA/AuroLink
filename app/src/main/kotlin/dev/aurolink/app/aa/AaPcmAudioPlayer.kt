package dev.aurolink.app.aa

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import dev.aurolink.app.settings.AppSettings

/**
 * Lightweight raw 16-bit LE PCM player for Android Auto GUIDANCE/SYSTEM sinks,
 * including the phone-direct SYSTEM channel. No MediaCodec required; shares dynamic Bluetooth
 * A2DP / LE Audio routing with [AaAudioPlayer] and notifies [onPlaybackActiveChanged]
 * so the media channel can duck locally during turn-by-turn announcements.
 */
class AaPcmAudioPlayer(
    context: Context,
    private val sampleRate: Int = 16_000,
    private val channelCount: Int = 1,
    private val usage: Int,
    private val contentType: Int,
    private val preview: Boolean = false,
    private val onPlaybackActiveChanged: (Boolean) -> Unit = {},
) {

    companion object {
        private const val TAG = "AaPcmAudioPlayer"
    }

    private val appContext = context.applicationContext
    @Volatile
    private var track: AudioTrack? = null
    private var trackStarted = false
    private var playbackActive = false
    @Volatile
    private var released = false
    private var deviceCallbackRegistered = false
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            refreshRouting()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            refreshRouting()
        }
    }

    private fun setPlaybackActive(active: Boolean) {
        if (playbackActive == active) return
        playbackActive = active
        runCatching { onPlaybackActiveChanged(active) }
    }

    @Synchronized
    fun onStreamStart() {
        if (released) return
        ensureTrack() ?: return
        setPlaybackActive(true)
    }

    @Synchronized
    fun feed(pcm: ByteArray) {
        if (released || pcm.isEmpty()) return
        val t = ensureTrack() ?: return
        setPlaybackActive(true)
        try {
            if (!trackStarted) {
                val written = t.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING)
                if (written == AudioTrack.ERROR_DEAD_OBJECT) {
                    recoverDeadTrack(t)
                    return
                }
                t.play()
                trackStarted = true
                if (written >= 0 && written < pcm.size) {
                    val rem = t.write(pcm, written, pcm.size - written)
                    if (rem == AudioTrack.ERROR_DEAD_OBJECT) {
                        recoverDeadTrack(t)
                        return
                    }
                    if (rem < 0) Log.w(TAG, "PCM remainder write error: $rem")
                }
            } else {
                val written = t.write(pcm, 0, pcm.size)
                if (written == AudioTrack.ERROR_DEAD_OBJECT) {
                    recoverDeadTrack(t)
                    return
                }
                if (written < 0) Log.w(TAG, "PCM write error: $written")
            }
        } catch (e: Exception) {
            Log.w(TAG, "PCM feed failed", e)
        }
    }

    @Synchronized
    fun pauseAndReset() {
        val t = track
        if (t != null && trackStarted) {
            // AudioTrack.stop() drains the remaining buffered speech tail instead of
            // truncating the last syllable like pause()+flush().
            runCatching { t.stop() }
        }
        trackStarted = false
        setPlaybackActive(false)
    }

    fun stop() {
        released = true
        // Wake any feed() currently blocked inside AudioTrack.write() BEFORE taking the monitor
        // so teardown can never deadlock against AudioFlinger.
        track?.let { active ->
            runCatching { active.pause() }
            runCatching { active.flush() }
            runCatching { active.stop() }
        }
        synchronized(this) {
            unregisterDeviceCallback()
            track?.let {
                runCatching { it.stop() }
                runCatching { it.release() }
            }
            track = null
            trackStarted = false
            setPlaybackActive(false)
        }
    }

    private fun ensureTrack(): AudioTrack? {
        track?.let { return it }
        val channelMask = if (channelCount >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(2048)
        val bufferSize = maxOf(minBuf * 2, sampleRate * channelCount * 2 * 100 / 1000)
        val built = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(contentType)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .build(),
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.onFailure { Log.w(TAG, "PCM AudioTrack build failed", it) }.getOrNull() ?: return null

        applyPreferredRoute(built)
        registerDeviceCallbackIfNeeded()
        track = built
        trackStarted = false
        return built
    }

    private fun recoverDeadTrack(failed: AudioTrack) {
        if (released || track !== failed) return
        Log.w(TAG, "PCM AudioTrack died; releasing it for recreation")
        runCatching { failed.stop() }
        runCatching { failed.release() }
        track = null
        trackStarted = false
    }

    private fun applyPreferredRoute(t: AudioTrack) {
        val am = appContext.getSystemService(AudioManager::class.java)
        val devices = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        if (preview) {
            devices?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.let {
                runCatching { t.preferredDevice = it }
            }
            return
        }
        val btTarget = if (AppSettings.aaAudioRoute(appContext) == AppSettings.AaAudioRoute.BT_PREFERRED) {
            devices?.firstOrNull { isBluetoothMediaOutput(it) }
        } else null
        if (btTarget != null) {
            runCatching { t.preferredDevice = btTarget }
        } else {
            devices?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.let {
                runCatching { t.preferredDevice = it }
            }
        }
    }

    private fun isBluetoothMediaOutput(device: AudioDeviceInfo): Boolean {
        if (device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (device.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                device.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
            ) {
                return true
            }
        }
        return false
    }

    private fun registerDeviceCallbackIfNeeded() {
        if (preview || deviceCallbackRegistered) return
        val am = appContext.getSystemService(AudioManager::class.java) ?: return
        runCatching {
            am.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
            deviceCallbackRegistered = true
        }
    }

    private fun unregisterDeviceCallback() {
        if (!deviceCallbackRegistered) return
        val am = appContext.getSystemService(AudioManager::class.java)
        runCatching { am?.unregisterAudioDeviceCallback(deviceCallback) }
        deviceCallbackRegistered = false
    }

    private fun refreshRouting() {
        if (released) return
        val t = track ?: return
        applyPreferredRoute(t)
    }
}
