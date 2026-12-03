package dev.aurolink.app.aa

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import dev.aurolink.app.settings.AppSettings
import java.nio.ByteBuffer

/**
 * Plays the AA media-sink audio channel's AAC-LC stream out the phone's own
 * speaker (or paired Bluetooth A2DP / LE Audio device when BT_PREFERRED is
 * selected).
 */
class AaAudioPlayer(
    context: Context,
    private var sampleRate: Int,
    private var channelCount: Int,
    /** True only for the on-phone Car Preview session -- see AaServiceDiscovery.configFromSettings(). */
    private val preview: Boolean = false,
) {

    companion object {
        private const val TAG = "AaAudioPlayer"
        private const val DUCKED_GAIN = 0.25f
        internal const val PREBUFFER_MS = 200
        internal const val REBUFFER_COOLDOWN_MS = 2_000L
        private const val MEDIA_ACTIVE_WINDOW_MS = 350L

        internal fun gainForDucked(ducked: Boolean): Float = if (ducked) DUCKED_GAIN else 1.0f

        internal fun trackBufferBytes(minBufferBytes: Int, prebufferTargetBytes: Int): Int =
            maxOf(minBufferBytes.coerceAtLeast(4096) * 2, prebufferTargetBytes * 2)
    }

    private val appContext = context.applicationContext
    private val mixer = AaAudioMixer()
    private var codec: MediaCodec? = null
    @Volatile
    private var track: AudioTrack? = null
    private var trackStarted = false
    private var ducked = false
    @Volatile
    private var mediaStreamOpen = false
    @Volatile
    private var lastMediaFeedMs = 0L
    @Volatile
    private var released = false
    private val prebuffer = java.io.ByteArrayOutputStream()
    private var prebufferTargetBytes = 0
    private var lastUnderrunCount = 0
    private var lastRebufferAtMs = 0L
    private var droppedInputFrames = 0L
    private val bufferInfo = MediaCodec.BufferInfo()
    private var lastCsd0: ByteArray? = null
    private val logger = dev.aurolink.app.diagnostics.DiagnosticLogger(appContext, "aa-audio")
    private var deviceCallbackRegistered = false
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            refreshRouting()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            refreshRouting()
        }
    }

    /**
     * No-ops if [csd0] matches what's already configured and a decoder is
     * already running. AA can resend codec config defensively (e.g. a short
     * voice-prompt stream starting while music is already playing) even
     * when nothing actually changed.
     */
    @Synchronized
    fun setCodecConfig(csd0: ByteArray) {
        if (released) return
        if (codec != null && track != null && csd0.contentEquals(lastCsd0)) return
        lastCsd0 = csd0.copyOf()
        codec?.let { runCatching { it.stop() }; runCatching { it.release() } }
        codec = null
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channelCount).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
        }
        val c = runCatching {
            MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(format, null, null, 0)
                start()
            }
        }.onFailure {
            Log.w(TAG, "decoder init failed", it)
            logger.log("AAC decoder init failed: $it")
        }.getOrNull() ?: return

        val existingTrack = track
        val t = existingTrack ?: createTrack(sampleRate, channelCount) ?: run {
            runCatching { c.stop() }
            runCatching { c.release() }
            return
        }

        codec = c
        track = t
        if (existingTrack == null) {
            trackStarted = false
        }
        lastUnderrunCount = safeUnderrunCount(t)
        lastRebufferAtMs = 0L
        prebuffer.reset()
        prebufferTargetBytes = computePrebufferTarget(sampleRate, channelCount)
        registerDeviceCallbackIfNeeded()
    }

    private fun computePrebufferTarget(sr: Int, ch: Int): Int =
        sr.coerceAtLeast(8000) * ch.coerceIn(1, 2) * 2 * PREBUFFER_MS / 1000

    private fun safeUnderrunCount(t: AudioTrack): Int =
        runCatching { t.underrunCount }.getOrDefault(0)

    private fun createTrack(sr: Int, ch: Int): AudioTrack? {
        val channelMask = if (ch >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuf = AudioTrack.getMinBufferSize(sr, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        val targetPrebuffer = computePrebufferTarget(sr, ch)
        val bufferSize = trackBufferBytes(minBuf, targetPrebuffer)
        val t = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sr)
                        .setChannelMask(channelMask)
                        .build(),
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.onFailure {
            Log.w(TAG, "AudioTrack build failed", it)
            logger.log("AudioTrack build failed: $it")
        }.getOrNull() ?: return null

        applyPreferredRoute(t)
        runCatching { t.setVolume(gainForDucked(ducked)) }
        runCatching {
            val am = appContext.getSystemService(AudioManager::class.java)
            val vol = am?.getStreamVolume(AudioManager.STREAM_MUSIC)
            val max = am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            logger.log("AA audio: STREAM_MUSIC volume = $vol/$max (sr=$sr ch=$ch buf=${bufferSize}B)")
        }
        return t
    }

    private fun recoverDeadAudioTrack(failed: AudioTrack) {
        if (released || track !== failed) return
        Log.w(TAG, "AudioTrack died; rebuilding the media output track")
        runCatching { failed.stop() }
        runCatching { failed.release() }
        track = null
        trackStarted = false
        lastUnderrunCount = 0
        prebuffer.reset()
        createTrack(sampleRate, channelCount)?.let {
            track = it
            lastUnderrunCount = safeUnderrunCount(it)
        }
    }

    private fun applyPreferredRoute(t: AudioTrack) {
        val am = appContext.getSystemService(AudioManager::class.java)
        val devices = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        if (preview) {
            val speaker = devices?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            if (speaker != null) {
                if (t.preferredDevice?.id != speaker.id) {
                    runCatching { t.preferredDevice = speaker }
                    logger.log("AA audio (preview) -> built-in speaker (forced)")
                }
            } else {
                logger.log("AA audio (preview) -> default routing (no built-in speaker device found)")
            }
            return
        }

        val btTarget = if (AppSettings.aaAudioRoute(appContext) == AppSettings.AaAudioRoute.BT_PREFERRED) {
            devices?.firstOrNull { isBluetoothMediaOutput(it) }
        } else null
        when {
            btTarget != null -> {
                if (t.preferredDevice?.id != btTarget.id) {
                    runCatching { t.preferredDevice = btTarget }
                    logger.log("AA audio -> Bluetooth (${btTarget.productName}, type=${btTarget.type})")
                }
            }
            else -> {
                val speaker = devices?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (speaker != null) {
                    if (t.preferredDevice?.id != speaker.id) {
                        runCatching { t.preferredDevice = speaker }
                        logger.log("AA audio -> built-in speaker (no Bluetooth media device found/wanted)")
                    }
                } else {
                    logger.log("AA audio -> default routing (no built-in speaker device found)")
                }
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

    /** Smoothly ducks or restores media playback volume when AA Guidance speaks. */
    @Synchronized
    fun setDucked(duck: Boolean) {
        if (ducked == duck) return
        ducked = duck
        if (!released) {
            track?.let { runCatching { it.setVolume(gainForDucked(duck)) } }
        }
    }

    /** Marks the media AAC channel active (called on MSG_MEDIA_START). */
    @Synchronized
    fun onMediaStart() {
        mediaStreamOpen = true
        lastMediaFeedMs = SystemClock.elapsedRealtime()
        track?.let { lastUnderrunCount = safeUnderrunCount(it) }
    }

    /** Marks a guidance or system PCM overlay active without opening a second AudioTrack. */
    fun onOverlayStart(isGuidance: Boolean) {
        if (released) return
        mixer.onOverlayStart(isGuidance)
    }

    /**
     * Feeds 16-bit LE mono PCM from AA GUIDANCE or SYSTEM channel into the software mixer.
     * When music is actively playing, this only queues resampled samples for sample-accurate
     * mixing inside [feed] (zero AudioTrack calls). When music is idle/paused, writes directly
     * to the same single `USAGE_MEDIA` AudioTrack so navigation prompts always speak cleanly.
     */
    fun feedOverlayPcm(pcm16Le: ByteArray, srcSampleRate: Int = 16_000, isGuidance: Boolean = true) {
        if (released || pcm16Le.isEmpty()) return
        mixer.appendMonoPcm(
            pcm16Le = pcm16Le,
            srcRate = srcSampleRate,
            dstRate = sampleRate,
            dstChannels = channelCount,
            isGuidance = isGuidance,
        )
        if (isMediaActivelyStreaming()) return
        drainOverlayDirect()
    }

    /** Marks a guidance or system PCM overlay ended without stopping the shared AudioTrack. */
    fun onOverlayStop(isGuidance: Boolean) {
        mixer.onOverlayStop(isGuidance)
        if (released || isMediaActivelyStreaming()) return
        drainOverlayDirect(appendTailSilence = true)
    }

    private fun isMediaActivelyStreaming(): Boolean {
        if (!mediaStreamOpen) return false
        val last = lastMediaFeedMs
        return last != 0L && (SystemClock.elapsedRealtime() - last) < MEDIA_ACTIVE_WINDOW_MS
    }

    @Synchronized
    private fun drainOverlayDirect(appendTailSilence: Boolean = false) {
        if (released || isMediaActivelyStreaming()) return
        val t = track ?: createTrack(sampleRate, channelCount)?.also {
            track = it
            lastUnderrunCount = safeUnderrunCount(it)
            registerDeviceCallbackIfNeeded()
        } ?: return
        while (!released && !isMediaActivelyStreaming()) {
            val chunk = mixer.drainOverlayPcm() ?: break
            if (!writeDirectPcm(t, chunk)) return
        }
        if (appendTailSilence && trackStarted && !released && !isMediaActivelyStreaming()) {
            // Pad ~160 ms of silence so Bluetooth A2DP finishes speaking the final syllable
            // cleanly without calling AudioTrack.stop() (which triggers Android 17 invalidation).
            val silenceBytes = sampleRate.coerceAtLeast(8000) * channelCount.coerceIn(1, 2) * 2 * 160 / 1000
            writeDirectPcm(t, ByteArray(silenceBytes))
        }
    }

    private fun writeDirectPcm(t: AudioTrack, pcm: ByteArray): Boolean {
        return try {
            if (!trackStarted) {
                val written = t.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING)
                if (written == AudioTrack.ERROR_DEAD_OBJECT) {
                    recoverDeadAudioTrack(t)
                    return false
                }
                t.play()
                trackStarted = true
                lastUnderrunCount = safeUnderrunCount(t)
                if (written >= 0 && written < pcm.size) {
                    val rem = t.write(pcm, written, pcm.size - written)
                    if (rem == AudioTrack.ERROR_DEAD_OBJECT) {
                        recoverDeadAudioTrack(t)
                        return false
                    }
                }
            } else {
                val written = t.write(pcm, 0, pcm.size)
                if (written == AudioTrack.ERROR_DEAD_OBJECT) {
                    recoverDeadAudioTrack(t)
                    return false
                }
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "direct overlay PCM write failed", e)
            false
        }
    }

    /** Called on AA MSG_MEDIA_STOP to pause/flush playback and avoid stale prebuffer bleed. */
    @Synchronized
    fun pauseAndReset() {
        mediaStreamOpen = false
        runCatching { codec?.flush() }
        val t = track
        if (t != null && trackStarted && !mixer.isGuidanceOpen() && !mixer.hasBufferedAudio()) {
            runCatching { t.pause() }
            runCatching { t.flush() }
            trackStarted = false
        }
        lastUnderrunCount = t?.let(::safeUnderrunCount) ?: 0
        lastRebufferAtMs = 0L
        prebuffer.reset()
    }

    @Synchronized
    fun feed(aacFrame: ByteArray) {
        if (released) return
        mediaStreamOpen = true
        lastMediaFeedMs = SystemClock.elapsedRealtime()
        val c = codec ?: return
        var t = track ?: createTrack(sampleRate, channelCount)?.also {
            track = it
            lastUnderrunCount = safeUnderrunCount(it)
        } ?: return
        try {
            var inIndex = c.dequeueInputBuffer(10_000)
            if (inIndex < 0) {
                // Drain decoded PCM first so MediaCodec can recycle input buffers
                // under heavy CPU/map load instead of silently dropping AAC frames.
                t = drainOutputs(c, t) ?: return
                inIndex = c.dequeueInputBuffer(20_000)
            }
            if (inIndex >= 0) {
                val buffer = c.getInputBuffer(inIndex) ?: return
                buffer.clear()
                if (aacFrame.size <= buffer.remaining()) {
                    buffer.put(aacFrame)
                    c.queueInputBuffer(inIndex, 0, aacFrame.size, 0, 0)
                } else {
                    c.queueInputBuffer(inIndex, 0, 0, 0, 0)
                }
            } else {
                droppedInputFrames++
                if (droppedInputFrames == 1L || droppedInputFrames % 25L == 0L) {
                    logger.log("AA audio: dropped AAC input frame (totalDrops=$droppedInputFrames)")
                }
            }
            drainOutputs(c, t)
        } catch (e: Exception) {
            Log.w(TAG, "feed failed", e)
        }
    }

    /**
     * Drains all currently available decoded PCM buffers from [c] into [initialTrack].
     * Returns the active [AudioTrack] (which may be rebuilt on output format change) or
     * null if the track died/failed and playback needs to recover on the next call.
     */
    private fun drainOutputs(c: MediaCodec, initialTrack: AudioTrack): AudioTrack? {
        var t = initialTrack
        var outIndex = c.dequeueOutputBuffer(bufferInfo, 0)
        while (outIndex >= 0 || outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val fmt = c.outputFormat
                val newRate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else sampleRate
                val newCh = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else channelCount
                if (newRate > 0 && newCh > 0 && (newRate != sampleRate || newCh != channelCount)) {
                    logger.log("AA audio output format changed: ${sampleRate}Hz/${channelCount}ch -> ${newRate}Hz/${newCh}ch")
                    sampleRate = newRate
                    channelCount = newCh
                    runCatching { t.stop() }
                    runCatching { t.release() }
                    val rebuilt = createTrack(newRate, newCh)
                    track = rebuilt
                    trackStarted = false
                    lastUnderrunCount = rebuilt?.let(::safeUnderrunCount) ?: 0
                    prebuffer.reset()
                    prebufferTargetBytes = computePrebufferTarget(newRate, newCh)
                    t = rebuilt ?: return null
                }
                outIndex = c.dequeueOutputBuffer(bufferInfo, 0)
                continue
            }
            val out = c.getOutputBuffer(outIndex)
            if (out != null && bufferInfo.size > 0) {
                out.position(bufferInfo.offset)
                out.limit(bufferInfo.offset + bufferInfo.size)
                val pcm = ByteArray(bufferInfo.size)
                out.get(pcm)
                mixer.mixIntoMediaPcm(pcm)
                if (trackStarted) {
                    // If AudioTrack ran dry under heavy navigation/BT jitter, rebuild the
                    // prebuffer cushion once (rate-limited) instead of staying stuck at
                    // 0 ms buffer fullness and stuttering continuously.
                    val underruns = safeUnderrunCount(t)
                    if (underruns > lastUnderrunCount) {
                        lastUnderrunCount = underruns
                        val now = SystemClock.elapsedRealtime()
                        if (lastRebufferAtMs == 0L || now - lastRebufferAtMs >= REBUFFER_COOLDOWN_MS) {
                            lastRebufferAtMs = now
                            logger.log("AA audio underrun (count=$underruns); re-buffering ${PREBUFFER_MS}ms cushion")
                            runCatching { t.pause() }
                            trackStarted = false
                            prebuffer.reset()
                        }
                    }
                }
                if (!trackStarted) {
                    prebuffer.write(pcm)
                    val target = prebufferTargetBytes.coerceAtLeast(1)
                    if (prebuffer.size() >= target) {
                        val buffered = prebuffer.toByteArray()
                        prebuffer.reset()
                        // Non-blocking initial fill + play() before blocking remainder
                        // guarantees AudioTrack.write() can never deadlock a stopped track.
                        val written = t.write(buffered, 0, buffered.size, AudioTrack.WRITE_NON_BLOCKING)
                        if (written == AudioTrack.ERROR_DEAD_OBJECT) {
                            runCatching { c.releaseOutputBuffer(outIndex, false) }
                            recoverDeadAudioTrack(t)
                            return null
                        }
                        t.play()
                        trackStarted = true
                        lastUnderrunCount = safeUnderrunCount(t)
                        if (written >= 0 && written < buffered.size) {
                            val rem = t.write(buffered, written, buffered.size - written)
                            if (rem == AudioTrack.ERROR_DEAD_OBJECT) {
                                runCatching { c.releaseOutputBuffer(outIndex, false) }
                                recoverDeadAudioTrack(t)
                                return null
                            }
                            if (rem < 0) Log.w(TAG, "AudioTrack remainder write error: $rem")
                        } else if (written < 0) {
                            Log.w(TAG, "AudioTrack initial write error: $written")
                        }
                    }
                } else {
                    val written = t.write(pcm, 0, pcm.size)
                    if (written == AudioTrack.ERROR_DEAD_OBJECT) {
                        runCatching { c.releaseOutputBuffer(outIndex, false) }
                        recoverDeadAudioTrack(t)
                        return null
                    }
                    if (written < 0) {
                        Log.w(TAG, "AudioTrack write error: $written")
                    }
                }
            }
            c.releaseOutputBuffer(outIndex, false)
            outIndex = c.dequeueOutputBuffer(bufferInfo, 0)
        }
        return t
    }

    private fun stopInternal(clearCsd: Boolean) {
        codec?.let { runCatching { it.stop() }; runCatching { it.release() } }
        codec = null
        track?.let { runCatching { it.stop() }; runCatching { it.release() } }
        track = null
        trackStarted = false
        mediaStreamOpen = false
        lastMediaFeedMs = 0L
        lastUnderrunCount = 0
        lastRebufferAtMs = 0L
        droppedInputFrames = 0L
        prebuffer.reset()
        mixer.reset()
        if (clearCsd) lastCsd0 = null
    }

    /** Stops and permanently marks this player released so late queued tasks cannot leak resources. */
    fun stop() {
        released = true
        // Unblock any AudioTrack.write() currently inside @Synchronized feed() before acquiring this monitor.
        track?.let { active ->
            runCatching { active.pause() }
            runCatching { active.flush() }
            runCatching { active.stop() }
        }
        synchronized(this) {
            unregisterDeviceCallback()
            stopInternal(clearCsd = true)
        }
    }
}
