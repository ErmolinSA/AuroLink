package dev.aurolink.app.aa

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import dev.aurolink.app.settings.AppSettings
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures the phone's mic and streams it to [onChunk] as raw PCM, in the
 * 16kHz/16-bit/mono format advertised in [AaServiceDiscovery]'s mic service.
 * Matches the chunking cadence of openauto's
 * `MediaSourceService::onMediaSourceDataReady` loop (read -> send -> read).
 *
 * Routing follows Settings > Android Auto > "Mic / speaker":
 * `BT_PREFERRED` explicitly selects an available Bluetooth SCO communication
 * device when Bluetooth permission is granted, with the phone as fallback.
 * The other routes select the phone. The previous communication device and
 * audio mode are restored when capture stops, including a failed start.
 */
class AaMicCapture(private val context: Context, private val onChunk: (ByteArray) -> Unit) {

    companion object {
        private const val TAG = "AaMicCapture"
        private const val SAMPLE_RATE = 16_000
        // 20ms per chunk at 16kHz/16-bit/mono.
        private const val CHUNK_BYTES = (SAMPLE_RATE / 50) * 2
        private val audioRouteLock = Any()
        private var audioRouteOwner: AaMicCapture? = null
    }

    private val running = AtomicBoolean(false)
    @Volatile private var thread: Thread? = null
    @Volatile private var record: AudioRecord? = null
    private var audioRouteManager: AudioManager? = null
    private var previousAudioMode = AudioManager.MODE_NORMAL
    private var previousScoOn = false
    private var previousSpeakerphoneOn = false
    private var legacyScoRequested = false

    private fun diag(message: String) {
        runCatching {
            val appCtx = context.applicationContext ?: context
            if (appCtx.filesDir != null) {
                dev.aurolink.app.diagnostics.DiagnosticLogger(appCtx, "aa-mic").log(message)
            }
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    @Synchronized
    fun start(): Boolean {
        if (context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "RECORD_AUDIO permission not granted; refusing to start microphone capture")
            return false
        }
        if (!running.compareAndSet(false, true)) return true
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (audioManager != null) configureAudioRoute(audioManager)
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) {
            Log.w(TAG, "getMinBufferSize failed: $minBuf")
            running.set(false)
            releaseAudioRoute()
            return false
        }
        val rec = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf.coerceAtLeast(CHUNK_BYTES * 4),
            )
        }.onFailure { Log.w(TAG, "AudioRecord creation failed", it) }.getOrNull() ?: run {
            running.set(false)
            releaseAudioRoute()
            return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "AudioRecord init failed")
            runCatching { rec.release() }
            running.set(false)
            releaseAudioRoute()
            return false
        }
        record = rec
        try {
            rec.startRecording()
        } catch (e: Exception) {
            Log.w(TAG, "AudioRecord start failed", e)
            runCatching { rec.release() }
            record = null
            running.set(false)
            releaseAudioRoute()
            return false
        }
        thread = Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
            val buf = ByteArray(CHUNK_BYTES)
            var chunks = 0L
            var nonZeroChunks = 0L
            var loggedSignal = false
            var loggedSilenceWarning = false
            try {
                while (running.get()) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) {
                        chunks++
                        val peak = peakPcm16(buf, n)
                        if (peak > 0) {
                            nonZeroChunks++
                            if (!loggedSignal) {
                                loggedSignal = true
                                diag("mic capturing live audio (chunk#$chunks peak=$peak)")
                            }
                        } else if (chunks == 50L && !loggedSignal && !loggedSilenceWarning) {
                            loggedSilenceWarning = true
                            diag("WARNING: first 50 mic chunks (~1s) are pure silence (check RECORD_AUDIO / mic FGS / BT SCO)")
                        }
                        onChunk(if (n == buf.size) buf.copyOf() else buf.copyOf(n))
                    } else if (n < 0) {
                        Log.w(TAG, "AudioRecord.read returned error $n; stopping capture")
                        diag("AudioRecord.read error=$n; stopping")
                        break
                    }
                }
            } catch (e: Exception) {
                if (running.get()) Log.w(TAG, "AudioRecord capture loop failed", e)
            } finally {
                diag("mic capture stopped (chunks=$chunks nonZero=$nonZeroChunks)")
                running.set(false)
                // Always release AudioRecord on the capture thread after read() exits
                // so native JNI read() never races AudioRecord.release().
                runCatching { rec.stop() }
                runCatching { rec.release() }
                synchronized(this@AaMicCapture) {
                    if (record === rec) record = null
                    if (thread === Thread.currentThread()) thread = null
                    releaseAudioRoute()
                }
            }
        }, "AaMicCapture").apply { isDaemon = true; start() }
        return true
    }

    @Suppress("DEPRECATION")
    private fun configureAudioRoute(audioManager: AudioManager) {
        if (audioManager.mode == AudioManager.MODE_IN_CALL) return
        synchronized(audioRouteLock) {
            val previousOwner = audioRouteOwner
            if (previousOwner != null && previousOwner !== this && Build.VERSION.SDK_INT < 31) {
                previousOwner.releaseAudioRoute()
            }
            if (previousOwner == null || Build.VERSION.SDK_INT < 31) {
                previousAudioMode = audioManager.mode
                previousScoOn = Build.VERSION.SDK_INT < 31 && audioManager.isBluetoothScoOn
                previousSpeakerphoneOn = Build.VERSION.SDK_INT < 31 && audioManager.isSpeakerphoneOn
            } else {
                previousAudioMode = previousOwner.previousAudioMode
                previousScoOn = previousOwner.previousScoOn
                previousSpeakerphoneOn = previousOwner.previousSpeakerphoneOn
            }
            legacyScoRequested = false
            audioRouteOwner = this
            audioRouteManager = audioManager
            runCatching {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                val bluetoothPreferred = AppSettings.aaAudioRoute(context) == AppSettings.AaAudioRoute.BT_PREFERRED &&
                    hasBluetoothPermission()
                if (Build.VERSION.SDK_INT >= 31) {
                    val devices = audioManager.availableCommunicationDevices
                    val target = if (bluetoothPreferred) {
                        devices.firstOrNull {
                            it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                                it.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
                        } ?: devices.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    } else {
                        devices.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    }
                    if (target != null) {
                        val accepted = audioManager.setCommunicationDevice(target)
                        Log.i(TAG, "Microphone communication device type=${target.type}, accepted=$accepted")
                        diag("mic route type=${target.type} accepted=$accepted btPreferred=$bluetoothPreferred")
                    } else {
                        Log.i(TAG, "No communication device available; using the default microphone route")
                        diag("mic route default (no communication device) btPreferred=$bluetoothPreferred")
                    }
                } else if (bluetoothPreferred) {
                    audioManager.startBluetoothSco()
                    legacyScoRequested = true
                    audioManager.isBluetoothScoOn = true
                } else {
                    audioManager.stopBluetoothSco()
                    audioManager.isBluetoothScoOn = false
                    audioManager.isSpeakerphoneOn = true
                }
            }.onFailure { Log.w(TAG, "Could not select the microphone route", it) }
        }
    }

    private fun peakPcm16(bytes: ByteArray, length: Int): Int {
        var peak = 0
        var i = 0
        while (i + 1 < length) {
            val sample = (bytes[i].toInt() and 0xFF) or (bytes[i + 1].toInt() shl 8)
            val abs = if (sample == Short.MIN_VALUE.toInt()) Short.MAX_VALUE.toInt() else kotlin.math.abs(sample)
            if (abs > peak) peak = abs
            i += 2
        }
        return peak
    }

    private fun hasBluetoothPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    private fun releaseAudioRoute() {
        synchronized(audioRouteLock) {
            if (audioRouteOwner !== this) {
                audioRouteManager = null
                return
            }
            val audioManager = audioRouteManager ?: run {
                audioRouteOwner = null
                return
            }
            if (Build.VERSION.SDK_INT >= 31) {
                runCatching { audioManager.clearCommunicationDevice() }
            } else {
                if (legacyScoRequested) runCatching { audioManager.stopBluetoothSco() }
                runCatching { audioManager.isBluetoothScoOn = previousScoOn }
                runCatching { audioManager.isSpeakerphoneOn = previousSpeakerphoneOn }
            }
            runCatching {
                if (audioManager.mode != AudioManager.MODE_IN_CALL) audioManager.mode = previousAudioMode
            }
            legacyScoRequested = false
            audioRouteManager = null
            audioRouteOwner = null
        }
    }

    fun stop() {
        val t: Thread?
        val rec: AudioRecord?
        synchronized(this) {
            running.set(false)
            t = thread
            rec = record
            // Calling stop() unblocks JNI read(); release() happens in the capture thread's finally.
            runCatching { rec?.stop() }
            t?.interrupt()
            if (t == null) {
                runCatching { rec?.release() }
                record = null
                releaseAudioRoute()
            }
        }
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(500) }
        }
    }
}
