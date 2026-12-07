package dev.aurolink.app.aa

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dev.aurolink.app.diagnostics.DiagnosticLogger
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLException

/**
 * Rungs 1-2 of the Android Auto receiver: plaintext version exchange, then the
 * TLS handshake carried *inside* PLAIN control messages.
 *
 * Rung 1 is confirmed on hardware (S25 Ultra, AA 18.0.664244):
 *
 * ```
 * TX 00 03 00 06 00 01 00 01 00 06
 * RX 00 02 00 01 00 07 00 00   -> VERSION_RESPONSE 1.7, status 0
 * ```
 *
 * Rung 2 follows `ControlServiceChannel::sendHandshake()` /
 * `receive()` in aasdk: the head unit is the TLS *client*, and each TLS
 * record is shipped as a PLAIN control message with id
 * `MESSAGE_ENCAPSULATED_SSL` (3). That is why raw TLS on the socket never
 * worked — the socket only ever carries AA frames.
 *
 * Java has no socket to hand to JSSE here, so this uses [SSLEngine], which
 * does the same job over memory buffers: wrap -> send as an encapsulated-SSL
 * message, receive -> unwrap. Nothing above TLS is interpreted.
 */
class AaSessionProbe(
    context: Context,
    private val config: Config = Config(),
) {

    data class Config(
        val host: String = "127.0.0.1",
        val port: Int = 5277,
        val connectTimeoutMs: Int = 5_000,
        val readTimeoutMs: Int = 15_000,
        // Discovery + audio focus + one CHANNEL_OPEN_REQUEST per registered
        // service already uses ~10 messages before any media setup happens;
        // the old default of 10 made the probe hang up on itself (closing the
        // socket in its own `finally`) right as the real session began --
        // gearhead's reader thread logged "end of stream received" at that
        // exact point, which looked like a protocol rejection but wasn't one.
        val maxMessages: Int = 2_000,
        /** Overrides the version we advertise; null uses AaFraming.PROTOCOL_MAJOR/MINOR. */
        val versionMajor: Int? = null,
        val versionMinor: Int? = null,
        // Confirmed from a real log: AA's head-unit-server can still be
        // ECONNREFUSED almost 20s after the accessibility-driven toggle
        // fires (it takes a while to actually bind), but 3 attempts * 2s
        // gave up after ~6s -- well short of that, forcing the owner to
        // keep manually re-tapping the AA tile until a later attempt
        // happened to land after it was finally ready.
        val maxAttempts: Int = 8,
        val retryDelayMs: Long = 2_000,
        /** Maximum delay after repeated failures following an established session. */
        val maxReconnectDelayMs: Long = 60_000,
        /** A connection lasting this long resets the post-session failure backoff. */
        val reconnectBackoffResetAfterMs: Long = 60_000,
        /** True only for the on-phone Car Preview session -- see AaServiceDiscovery.configFromSettings(). */
        val preview: Boolean = false,
    )

    companion object {
        private const val TAG = "AaSessionProbe"
        private const val SHUTDOWN_ACK_TIMEOUT_MS = 1_200L
        private const val SENSOR_NIGHT_MODE = 10L
        internal const val MAX_CACHED_GOP_FRAMES = 60
        private const val MAX_CACHED_GOP_BYTES = 2 * 1024 * 1024
        private const val KEYFRAME_REQUEST_COOLDOWN_MS = 3_000L
        private const val KEYFRAME_FOCUS_CYCLE_MS = 150L
        private const val VIDEO_FOCUS_PROJECTED = 1
        private const val VIDEO_FOCUS_NATIVE = 2

        @android.annotation.SuppressLint("StaticFieldLeak") // holds applicationContext only
        @Volatile
        var active: AaSessionProbe? = null
            private set

        internal fun createSocket(): Socket = Socket().apply { tcpNoDelay = true }

        internal fun maxUnackedForChannel(channelId: Int): Int = when (channelId) {
            AaServiceDiscovery.CHANNEL_MEDIA_SINK_VIDEO -> 10
            AaServiceDiscovery.CHANNEL_MEDIA_SOURCE_MICROPHONE -> 1
            else -> 16
        }

        /** All media channels (including microphone source) answer MEDIA_SETUP with MEDIA_CONFIG (0x8003). */
        internal fun setupResponseMessageId(@Suppress("UNUSED_PARAMETER") channelId: Int): Int =
            AaFraming.MSG_MEDIA_CONFIG

        /** Replies to MicrophoneRequest (0x8005) must use MicrophoneResponse (0x8006). */
        internal fun microphoneResponseMessageId(): Int = AaFraming.MSG_MEDIA_MICROPHONE_RESPONSE

        /** Encodes `MicrophoneResponse { status = 1, session_id = 2 }`. */
        internal fun buildMicrophoneResponse(status: Int, sessionId: Int): ByteArray =
            AaProtobuf.Writer()
                .int(1, status)
                .int(2, sessionId)
                .build()

        /**
         * Encodes `InputReport` (`timestamp=1`, `key_event=4 { keys=1 (repeated) {
         * keycode=1, down=2, metastate=3, longpress=4 } }`) per aasdk `InputReport.proto`.
         */
        internal fun buildKeyEventReport(
            keyCode: Int,
            down: Boolean,
            timestampUs: Long = System.nanoTime() / 1000,
        ): ByteArray {
            val key = AaProtobuf.Writer()
                .int(1, keyCode)
                .bool(2, down)
                .int(3, 0)
                .bool(4, false)
                .build()
            val keyEvent = AaProtobuf.Writer()
                .message(1, key)
                .build()
            return AaProtobuf.Writer()
                .varint(1, timestampUs)
                .message(4, keyEvent)
                .build()
        }

        /** Encodes `BluetoothPairingResponse` with the actual bonded state. */
        internal fun buildBluetoothPairingResponse(alreadyPaired: Boolean = true): ByteArray =
            AaProtobuf.Writer()
                .int(1, 0)
                .bool(2, alreadyPaired)
                .build()
    }

    private val context: Context = context.applicationContext
    private val logger = DiagnosticLogger(this.context, "aa-session")
    private val running = AtomicBoolean(false)
    val isPreview: Boolean get() = config.preview
    /** True while this probe's worker loop is still running. */
    val isAlive: Boolean get() = running.get()
    /** Invoked once when the probe's worker loop exits permanently (e.g. AA Exit or exhausted retries). */
    @Volatile
    var onStopped: (() -> Unit)? = null
    /** Return true to replace a failed first handshake with a controlled server recovery. */
    @Volatile
    var onInitialConnectionFailure: ((Throwable) -> Boolean)? = null
    /** Discovery configuration actually negotiated with Gearhead for the current live session. */
    @Volatile
    var negotiatedConfig: AaServiceDiscovery.Config? = null
        private set
    @Volatile
    private var socket: Socket? = null
    @Volatile
    private var worker: Thread? = null

    /**
     * Called for each `MEDIA_MESSAGE_DATA` (id 0) frame on the video channel,
     * with the raw H.264 Annex-B NAL bytes (the 8-byte big-endian timestamp
     * aasdk's `Timestamp`/`handleMediaWithTimestampIndication()` prefixes
     * each frame with is already stripped). Set before [start]; null means
     * frames are just logged and discarded.
     */
    @Volatile
    var videoSink: ((timestampUs: Long, nal: ByteArray) -> Unit)? = null

    /**
     * Raw H.264 Annex-B sink for Direct Passthrough mode. When non-null, frames
     * flow straight to CarbitLink without decoding via [videoSink].
     */
    @Volatile
    var rawVideoSink: ((isConfig: Boolean, nal: ByteArray, isKey: Boolean) -> Unit)? = null

    // The phone sends SPS/PPS exactly once per session (MEDIA_MESSAGE_CODEC_CONFIG,
    // right after setup), not on every attach. A fresh MediaCodec decoder needs
    // it to initialize -- without this, closing and reopening AaPreviewActivity
    // while the same session is still running attaches a brand-new decoder that
    // never gets parameter sets and just stays black. Cache it and replay it to
    // every new sink.
    @Volatile
    private var cachedCodecConfig: ByteArray? = null

    // SPS/PPS alone isn't enough to produce a picture: a brand-new decoder
    // still needs an actual IDR (keyframe) frame to decode from, and the
    // stream's own next keyframe can be many seconds away (H.264 GOP
    // interval, not something we control). Confirmed live: codec config was
    // being replayed correctly on reattach, a new MediaCodec did
    // initialize, DATA frames kept arriving the whole time, and the
    // preview still stayed black -- because every frame arriving in that
    // window was a P-frame referencing a decoder state the new instance
    // never had. Caching the last IDR and replaying it right after the
    // codec config gives a fresh attach a self-contained starting point
    // instead of waiting on the stream's own schedule.
    @Volatile
    private var cachedKeyframe: ByteArray? = null

    // Gap-free GOP cache from the latest IDR through up to MAX_CACHED_GOP_FRAMES / 2MB,
    // mutated and read exclusively on [mediaExecutor] so replays never duplicate or skip
    // live frames and stale IDRs from minutes ago are never paired with mismatched P-frames.
    private val cachedGop = ArrayDeque<Pair<Long, ByteArray>>()
    private var cachedGopBytes = 0
    private var cachedGopComplete = false
    private var cachedGopOverflowed = false

    private val focusLock = Any()
    private val focusGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private var keyFrameCycleInFlight = false
    @Volatile
    private var lastKeyFrameRequestAtMs = Long.MIN_VALUE

    /** Monotonic elapsedRealtime of the last video DATA frame actually received -- the watchdog's stall signal. */
    @Volatile
    var lastVideoFrameAt: Long = 0L
    /** True only while an authenticated AA control/media session is active, not during reconnect backoff. */
    @Volatile
    var isConnectionActive: Boolean = false
        private set
    @Volatile
    var videoFocusMode: Int = VIDEO_FOCUS_PROJECTED
        private set
    @Volatile var hasReceivedVideo: Boolean = false
        private set

    /**
     * Atomically installs [sink] and replays cached SPS/PPS + complete GOP (if still gap-free)
     * on [mediaExecutor]. Once the GOP has moved past the cache cap, never replays a stale IDR
     * (which would datamosh against live P-frames); instead requests a fresh IDR from Gearhead.
     */
    fun attachVideoSink(sink: (timestampUs: Long, nal: ByteArray) -> Unit) {
        if (!executeSafe(mediaExecutor) {
                rawVideoSink = null
                videoSink = sink
                cachedCodecConfig?.let { sink(0L, it) }
                if (cachedGopComplete && cachedGop.isNotEmpty()) {
                    for ((ts, nal) in cachedGop) {
                        sink(ts, nal)
                    }
                } else if (!cachedGopOverflowed) {
                    cachedKeyframe?.let { sink(0L, it) }
                } else if (hasReceivedVideo) {
                    requestKeyFrame()
                }
            }
        ) {
            rawVideoSink = null
            videoSink = sink
        }
    }

    /**
     * Atomically installs [sink] for Direct H.264 Passthrough, clears any decoded
     * [videoSink], and replays cached SPS/PPS + complete GOP on [mediaExecutor].
     */
    fun attachRawVideoSink(sink: (isConfig: Boolean, nal: ByteArray, isKey: Boolean) -> Unit) {
        if (!executeSafe(mediaExecutor) {
                videoSink = null
                rawVideoSink = sink
                replayCachedRawOnMediaThread(sink)
            }
        ) {
            videoSink = null
            rawVideoSink = sink
        }
    }

    fun detachVideoSinks() {
        videoSink = null
        rawVideoSink = null
        executeSafe(mediaExecutor) {
            videoSink = null
            rawVideoSink = null
        }
    }

    /** Replays cached SPS/PPS and gap-free GOP to [sink] on [mediaExecutor] (used on cold tcp:10920 open). */
    fun replayCachedRawVideoTo(sink: (isConfig: Boolean, nal: ByteArray, isKey: Boolean) -> Unit) {
        executeSafe(mediaExecutor) {
            replayCachedRawOnMediaThread(sink)
        }
    }

    private fun replayCachedRawOnMediaThread(sink: (isConfig: Boolean, nal: ByteArray, isKey: Boolean) -> Unit) {
        cachedCodecConfig?.let { sink(true, it, false) }
        if (cachedGopComplete && cachedGop.isNotEmpty()) {
            var first = true
            for ((_, nal) in cachedGop) {
                sink(false, nal, first)
                first = false
            }
        } else if (!cachedGopOverflowed) {
            cachedKeyframe?.let { sink(false, it, true) }
        }
    }

    internal fun recordVideoCodecConfigForTest(config: ByteArray) {
        if (!executeSafe(mediaExecutor) { cacheVideoCodecConfig(config) }) {
            cacheVideoCodecConfig(config)
        }
    }

    internal fun recordVideoFrameForTest(timestampUs: Long, frame: ByteArray, isKey: Boolean) {
        if (!executeSafe(mediaExecutor) { cacheVideoFrame(timestampUs, frame, isKey) }) {
            cacheVideoFrame(timestampUs, frame, isKey)
        }
    }

    /** True if [nal] (one or more Annex-B NAL units) contains an IDR slice (type 5). */
    private fun containsIdr(nal: ByteArray): Boolean {
        var i = 0
        while (i < nal.size - 4) {
            if (nal[i] == 0.toByte() && nal[i + 1] == 0.toByte() &&
                (nal[i + 2] == 1.toByte() || (nal[i + 2] == 0.toByte() && i + 3 < nal.size && nal[i + 3] == 1.toByte()))
            ) {
                val headerAt = if (nal[i + 2] == 1.toByte()) i + 3 else i + 4
                if (headerAt < nal.size && (nal[headerAt].toInt() and 0x1F) == 5) return true
                i = headerAt
            } else {
                i++
            }
        }
        return false
    }

    @Volatile
    private var activeChannel: AaTlsChannel? = null

    // Set by stop() before `running` clears, so the read loop keeps going until the phone answers the ShutdownRequest.
    @Volatile
    private var draining = false

    // Set from service discovery; when true the audio channel only carries system sounds.
    private var phoneMediaAudio = false
    private val shutdownAcked = CountDownLatch(1)

    @Volatile
    private var micCapture: AaMicCapture? = null

    private var micSessionSeq = 0
    @Volatile
    private var activeMicSessionId = 0
    @Volatile
    private var activeMicMaxUnacked = 2
    @Volatile
    private var micCredits: java.util.concurrent.Semaphore? = null

    @Volatile
    private var audioPlayer: AaAudioPlayer? = null

    @Volatile
    private var systemPlayer: AaPcmAudioPlayer? = null

    @Volatile
    private var audioFocusController: AaAudioFocusController? = null

    // AVMediaAckIndication (0x8004) flow control, confirmed from
    // mrmees/open-android-auto's protocol docs (GPL-3.0, paraphrased facts
    // only -- field numbers/names, not their prose): each MEDIA_SETUP
    // response grants a bounded window (10 for video, 16 for audio sinks,
    // 1 for the microphone source), and every
    // received media buffer is acknowledged. The phone tracks unacked AV
    // frames against that limit and stops sending more once it is hit.
    // That's exactly the observed symptom: one audio MEDIA_CODEC_CONFIG,
    // then silence forever. `session` comes from each channel's own
    // MEDIA_START (AVChannelStartIndication) and must be echoed back.
    private val avAckSession = java.util.concurrent.ConcurrentHashMap<Int, Int>()

    private fun cacheVideoCodecConfig(config: ByteArray) {
        cachedCodecConfig = config
        cachedKeyframe = null
        cachedGop.clear()
        cachedGopBytes = 0
        cachedGopComplete = false
        cachedGopOverflowed = false
    }

    private fun cacheVideoFrame(timestampUs: Long, frame: ByteArray, isKey: Boolean) {
        if (isKey) {
            cachedKeyframe = frame
            cachedGop.clear()
            cachedGop.addLast(timestampUs to frame)
            cachedGopBytes = frame.size
            cachedGopComplete = true
            cachedGopOverflowed = false
        } else if (cachedGopComplete) {
            if (cachedGop.size < MAX_CACHED_GOP_FRAMES && cachedGopBytes + frame.size <= MAX_CACHED_GOP_BYTES) {
                cachedGop.addLast(timestampUs to frame)
                cachedGopBytes += frame.size
            } else {
                // GOP exceeded cache budget; drop stale IDR so a new decoder never decodes
                // live P-frames against an unrelated old reference frame.
                cachedGop.clear()
                cachedGopBytes = 0
                cachedGopComplete = false
                cachedGopOverflowed = true
                cachedKeyframe = null
            }
        }
    }

    private fun clearVideoCache() {
        cachedCodecConfig = null
        cachedKeyframe = null
        cachedGop.clear()
        cachedGopBytes = 0
        cachedGopComplete = false
        cachedGopOverflowed = false
    }

    @Suppress("DEPRECATION")
    private fun isCarBluetoothPaired(): Boolean {
        val expected = dev.aurolink.app.link.CarScreenInfo.bluetoothAddress ?: return false
        if (android.os.Build.VERSION.SDK_INT >= 31 &&
            context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter() ?: return false
        return runCatching {
            adapter.bondedDevices.any { it.address.equals(expected, ignoreCase = true) }
        }.getOrDefault(false)
    }

    private fun playPhoneDirectPcm(pcm: ByteArray, after: () -> Unit) {
        executeSafe(guidanceExecutor, after = after) {
            getOrCreateSystemPlayer().feed(pcm)
        }
    }

    private fun sendAvAck(channel: AaTlsChannel, channelId: Int) {
        val session = avAckSession[channelId] ?: 0
        // Field 2 is how many frames this ack covers, not a running total. AA drops the session above 4096.
        val ack = AaProtobuf.Writer().int(1, session).int(2, 1).build()
        runCatching { channel.sendChannelSpecific(channelId, AaFraming.MSG_AV_MEDIA_ACK, ack) }
            .onFailure { logger.log("AV_MEDIA_ACK send failed on ch$channelId: $it") }
    }

    // sendTouch() is called from whatever thread owns the preview UI (not
    // this session's own worker thread) -- a raw socket write there would
    // throw NetworkOnMainThreadException on the UI thread. One background
    // thread serializes all touch sends; AaTlsChannel's send/wrap/unwrap are
    // themselves @Synchronized so this doesn't race the worker thread's reads.
    private val touchExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "AaSessionProbe-touch").apply { isDaemon = true } }

    // Video/audio decode used to run inline on this probe's single message-
    // receive thread (the same thread doing TLS unwrap and replying to every
    // other control message) -- any decode/render stall there delayed ping
    // replies and every other channel too, which is a real, confirmed-live
    // "choppy video + delayed touch feedback" cause: the backlog isn't on
    // the touch SEND path (already its own thread), it's that frames render
    // behind real-time, so the screen's response to a touch lags along with
    // the video itself. A dedicated thread keeps the protocol loop free to
    // keep up with pings/control traffic regardless of how decode is doing.
    private val mediaExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "AaSessionProbe-media").apply { isDaemon = true } }

    // Confirmed live: video "struggling" (heavy frames, thermal throttling)
    // and choppy audio were reported happening at the same time -- audio
    // feed() calls were queued on the SAME single mediaExecutor thread as
    // video decode, so a video backlog delayed audio right along with it.
    // A separate thread at real-time audio priority means heavy navigation
    // rendering or video bursts cannot starve music playback.
    private val audioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
            r.run()
        }, "AaSessionProbe-audio").apply { isDaemon = true }
    }

    // Dedicated thread for PCM guidance/system chimes so navigation prompts are
    // never delayed behind music AAC decoding.
    private val guidanceExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
            r.run()
        }, "AaSessionProbe-guidance").apply { isDaemon = true }
    }

    /**
     * Sends one touch event on the INPUT_SOURCE channel: `InputReport{
     * timestamp=1, touch_event=3 {touch_location=1 (repeated) [{x,y,
     * pointer_id}], action_index=2, action=3}}`, `INPUT_MESSAGE_INPUT_REPORT`
     * (32769), ENCRYPTED/SPECIFIC -- cited from aasdk's
     * `InputSourceService::sendInputReport()`, field numbers/repetition
     * cross-checked against mrmees/open-android-auto's
     * `docs/protocol-reference.md` (TouchEvent `wcj` / TouchLocation `wci`,
     * GPL-3.0, paraphrased facts only). No-op if no channel is established
     * (e.g. still mid-handshake, or no session running).
     *
     * [pointers] lists every currently-down finger (x, y, pointerId) -- for
     * a single-finger tap/drag that's one entry; for pinch/rotate it's two.
     * [actionIndex] is which entry in [pointers] triggered this particular
     * event (which finger went down/up/moved); [action] is a `PointerAction`:
     * DOWN=0, UP=1, MOVED=2.
     */
    private fun executeSafe(
        executor: java.util.concurrent.ExecutorService,
        after: (() -> Unit)? = null,
        task: () -> Unit,
    ): Boolean {
        if (executor.isShutdown) return false
        return runCatching {
            executor.execute {
                try {
                    task()
                } finally {
                    after?.invoke()
                }
            }
            true
        }.getOrDefault(false)
    }

    fun sendTouch(pointers: List<Triple<Int, Int, Int>>, actionIndex: Int, action: Int) {
        val channel = activeChannel ?: return
        if (pointers.isEmpty()) return
        executeSafe(touchExecutor) {
            val touchEventWriter = AaProtobuf.Writer()
            for ((x, y, pointerId) in pointers) {
                val pointer = AaProtobuf.Writer().int(1, x).int(2, y).int(3, pointerId).build()
                touchEventWriter.message(1, pointer)
            }
            val touchEvent = touchEventWriter
                .int(2, actionIndex)
                .int(3, action)
                .build()
            val report = AaProtobuf.Writer()
                .varint(1, System.nanoTime() / 1000) // timestamp (us)
                .message(3, touchEvent)
                .build()
            runCatching {
                channel.sendChannelSpecific(AaServiceDiscovery.CHANNEL_INPUT_SOURCE, AaFraming.MSG_INPUT_REPORT, report)
            }.onFailure { Log.w(TAG, "sendTouch failed", it) }
        }
    }

    /** Single-finger convenience overload -- same as `sendTouch(listOf(Triple(x,y,pointerId)), 0, action)`. */
    fun sendTouch(x: Int, y: Int, action: Int, pointerId: Int = 0) {
        sendTouch(listOf(Triple(x, y, pointerId)), 0, action)
    }

    /**
     * Notifies Android Auto whether the car screen is currently displaying projected video
     * ([projected] = true -> VIDEO_FOCUS_PROJECTED) or native car UI such as reverse camera / menu
     * ([projected] = false -> VIDEO_FOCUS_NATIVE). Independent of audio focus.
     */
    fun setVideoFocus(projected: Boolean) {
        val channel = activeChannel ?: return
        val mode = if (projected) VIDEO_FOCUS_PROJECTED else VIDEO_FOCUS_NATIVE
        synchronized(focusLock) {
            focusGeneration.incrementAndGet()
            keyFrameCycleInFlight = false
            val previous = videoFocusMode
            videoFocusMode = mode
            if (projected && previous == VIDEO_FOCUS_NATIVE) {
                lastVideoFrameAt = monotonicNowMs()
            }
        }
        executeSafe(touchExecutor) {
            sendUnsolicitedVideoFocus(channel, mode)
        }
    }

    /**
     * Requests a fresh H.264 IDR keyframe from Android Auto without tearing down the session.
     * Restoring PROJECTED from NATIVE prompts Gearhead to emit SPS/PPS + IDR; if already
     * PROJECTED, performs a brief rate-limited NATIVE -> PROJECTED focus cycle.
     */
    fun requestKeyFrame() {
        val channel = activeChannel ?: return
        val now = monotonicNowMs()
        val gen: Int
        val restoreFromNativeOnly: Boolean
        synchronized(focusLock) {
            if (keyFrameCycleInFlight) return
            if (videoFocusMode == VIDEO_FOCUS_NATIVE) {
                lastKeyFrameRequestAtMs = now
                focusGeneration.incrementAndGet()
                videoFocusMode = VIDEO_FOCUS_PROJECTED
                lastVideoFrameAt = now
                restoreFromNativeOnly = true
                gen = 0
            } else {
                if (lastKeyFrameRequestAtMs != Long.MIN_VALUE && now - lastKeyFrameRequestAtMs < KEYFRAME_REQUEST_COOLDOWN_MS) {
                    return
                }
                lastKeyFrameRequestAtMs = now
                keyFrameCycleInFlight = true
                gen = focusGeneration.incrementAndGet()
                restoreFromNativeOnly = false
            }
        }
        if (restoreFromNativeOnly) {
            executeSafe(touchExecutor) {
                sendUnsolicitedVideoFocus(channel, VIDEO_FOCUS_PROJECTED)
            }
            return
        }
        val queued = executeSafe(touchExecutor) {
            try {
                if (focusGeneration.get() != gen || activeChannel !== channel) return@executeSafe
                sendUnsolicitedVideoFocus(channel, VIDEO_FOCUS_NATIVE)
                try {
                    Thread.sleep(KEYFRAME_FOCUS_CYCLE_MS)
                } catch (_: InterruptedException) {
                    return@executeSafe
                }
                if (focusGeneration.get() != gen || activeChannel !== channel || !running.get()) return@executeSafe
                synchronized(focusLock) {
                    if (focusGeneration.get() != gen) return@executeSafe
                    videoFocusMode = VIDEO_FOCUS_PROJECTED
                    lastVideoFrameAt = monotonicNowMs()
                }
                sendUnsolicitedVideoFocus(channel, VIDEO_FOCUS_PROJECTED)
            } finally {
                synchronized(focusLock) {
                    if (focusGeneration.get() == gen) keyFrameCycleInFlight = false
                }
            }
        }
        if (!queued) {
            synchronized(focusLock) {
                if (focusGeneration.get() == gen) keyFrameCycleInFlight = false
            }
        }
    }

    private fun monotonicNowMs(): Long =
        runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }

    private fun sendUnsolicitedVideoFocus(channel: AaTlsChannel, mode: Int) {
        val focus = AaProtobuf.Writer().int(1, mode).bool(2, true).build()
        runCatching {
            channel.sendChannelSpecific(
                AaServiceDiscovery.CHANNEL_MEDIA_SINK_VIDEO,
                AaFraming.MSG_MEDIA_VIDEO_FOCUS_NOTIFICATION,
                focus,
            )
        }.onFailure { Log.w(TAG, "sendUnsolicitedVideoFocus($mode) failed", it) }
    }

    /** Sends one hardware key press (down + up) on INPUT_SOURCE. */
    fun sendKeyEvent(keyCode: Int) {
        val channel = activeChannel ?: return
        executeSafe(touchExecutor) {
            val downReport = buildKeyEventReport(keyCode, down = true)
            val upReport = buildKeyEventReport(keyCode, down = false)
            runCatching {
                channel.sendChannelSpecific(AaServiceDiscovery.CHANNEL_INPUT_SOURCE, AaFraming.MSG_INPUT_REPORT, downReport)
                channel.sendChannelSpecific(AaServiceDiscovery.CHANNEL_INPUT_SOURCE, AaFraming.MSG_INPUT_REPORT, upReport)
            }.onFailure { Log.w(TAG, "sendKeyEvent($keyCode) failed", it) }
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) {
            Log.w(TAG, "start: already running")
            return
        }
        logger.log("=== AA session probe ${config.host}:${config.port}")
        Log.i(TAG, "start")
        lastVideoFrameAt = SystemClock.elapsedRealtime()
        val t = Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
            run()
        }, "AaSessionProbe").apply { isDaemon = true }
        worker = t
        active = this
        t.start()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) {
            return
        }
        val ch = activeChannel
        val activeSock = socket
        draining = ch != null
        logger.log("=== session probe stopped")
        if (active === this) active = null
        val closedSocket = AtomicBoolean(false)
        val forceCloseSocket = {
            if (closedSocket.compareAndSet(false, true)) {
                draining = false
                runCatching { activeSock?.close() }
                runCatching { socket?.close() }
                socket = null
                worker?.interrupt()
                worker = null
            }
        }
        // Hard-deadline guard: even if sendControlEncrypted() blocks forever on AaTlsChannel.writeLock
        // against a wedged TCP peer, force-close the socket so teardown can never hang.
        if (ch != null) {
            Thread({
                try {
                    Thread.sleep(SHUTDOWN_ACK_TIMEOUT_MS + 500L)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                if (!closedSocket.get()) {
                    logger.log("graceful teardown exceeded deadline -- force-closing socket")
                    forceCloseSocket()
                }
            }, "AaSessionProbe-stop-guard").apply { isDaemon = true }.start()
        }
        // Executors are shut down in run()'s finally AFTER the receive loop exits,
        // preventing RejectedExecutionException races from late UI touches or final frames.
        Thread({
            if (ch != null) {
                val sent = runCatching {
                    val reason = AaProtobuf.Writer().int(1, 1).build() // ShutdownReason.USER_SELECTION
                    ch.sendControlEncrypted(AaFraming.MSG_SHUTDOWN_REQUEST, reason)
                }.onFailure { logger.log("graceful ShutdownRequest send failed (continuing teardown): $it") }.isSuccess
                if (sent && !shutdownAcked.await(SHUTDOWN_ACK_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    logger.log("no SHUTDOWN_RESPONSE within ${SHUTDOWN_ACK_TIMEOUT_MS}ms -- closing anyway")
                }
            }
            forceCloseSocket()
        }, "AaSessionProbe-stop").apply { isDaemon = true }.start()
    }

    /**
     * Set once a real session establishes (service discovery accepted). After
     * that point `run()` keeps reconnecting indefinitely rather than giving
     * up after [Config.maxAttempts] -- a dropped link (car power cycle, phone
     * screen lock, etc.) should auto-recover, not need a manual retrigger.
     * Bounded retries still apply before the *first* successful session, so a
     * genuinely absent/dead head-unit-server doesn't get hammered forever.
     */
    @Volatile
    private var everEstablished = false

    private fun run() {
        // The gearhead's head unit server appears to service one connection at
        // a time and goes deaf to the next one after a session dies uncleanly
        // (observed: attempt at 16:54:18 answered instantly, the one at
        // 16:55:17 got no reply at all). Retry on a fresh socket rather than
        // reporting a protocol failure that is really a stale-session artefact.
        // Gearhead logs also show several post-session retries establishing
        // projection before hitting EOF within seconds. Avoid reopening those
        // sessions every 2s while Gearhead is still tearing down the prior one.
        var attempt = 0
        var consecutiveReconnectFailures = 0
        try {
            while (running.get() && (everEstablished || attempt < config.maxAttempts)) {
                attempt++
                logger.log(
                    if (everEstablished) "--- reconnecting (auto-reconnect, session was live before)"
                    else "--- attempt $attempt/${config.maxAttempts}",
                )
                val attemptStartedAt = SystemClock.elapsedRealtime()
                val attemptCompleted = attemptOnce()
                if (!running.get()) return
                var delayMs = config.retryDelayMs
                if (everEstablished) {
                    val sessionDurationMs = SystemClock.elapsedRealtime() - attemptStartedAt
                    if (sessionDurationMs >= config.reconnectBackoffResetAfterMs) {
                        if (consecutiveReconnectFailures > 0) {
                            logger.log("AA connection lasted ${sessionDurationMs}ms -- resetting reconnect backoff")
                        }
                        consecutiveReconnectFailures = 0
                    } else if (!attemptCompleted) {
                        consecutiveReconnectFailures++
                    }
                    val multiplier = 1L shl consecutiveReconnectFailures.coerceAtMost(10)
                    delayMs = (config.retryDelayMs * multiplier).coerceAtMost(config.maxReconnectDelayMs)
                    if (delayMs > config.retryDelayMs) {
                        logger.log("post-session reconnect failed $consecutiveReconnectFailures time(s); retrying in ${delayMs}ms")
                    }
                    attempt = 0
                }
                // stop() interrupts this worker thread -- if that lands
                // while it's sleeping here between retries, Thread.sleep()
                // throws InterruptedException, which was uncaught anywhere
                // in run() and crashed the ENTIRE APP. Confirmed from a real
                // crash log: toggling "Start Head Unit Server" while a probe
                // was mid-retry did exactly this. A stop mid-sleep is just
                // stop() doing its job, not a real error -- treat it as one.
                try {
                    Thread.sleep(delayMs)
                } catch (e: InterruptedException) {
                    logger.log("sleep interrupted (stop() requested) -- ending retry loop")
                    return
                }
            }
            logger.log("gave up after $attempt attempt(s)")
        } finally {
            running.set(false)
            runCatching { socket?.close() }
            socket = null
            if (active === this) active = null
            // This probe owns these executors for its full lifetime. Shut
            // them down only after its receive loop exits so an in-flight
            // final frame cannot race shutdown and throw RejectedExecutionException.
            touchExecutor.shutdownNow()
            mediaExecutor.shutdownNow()
            audioExecutor.shutdownNow()
            guidanceExecutor.shutdownNow()
            runCatching { onStopped?.invoke() }
        }
    }

    /** @return true if a full session ran (handshake + observation) rather than failing. */
    private fun attemptOnce(): Boolean {
        hasReceivedVideo = false
        synchronized(focusLock) {
            videoFocusMode = VIDEO_FOCUS_PROJECTED
            focusGeneration.incrementAndGet()
            keyFrameCycleInFlight = false
            lastKeyFrameRequestAtMs = Long.MIN_VALUE
        }
        if (!executeSafe(mediaExecutor) { clearVideoCache() }) clearVideoCache()
        avAckSession.clear()
        micSessionSeq = 0
        activeMicSessionId = 0
        micCredits = null
        return try {
            val identity = AaIdentity.load(context)
            val s = createSocket().apply {
                connect(InetSocketAddress(config.host, config.port), config.connectTimeoutMs)
                soTimeout = config.readTimeoutMs
            }
            socket = s
            val input = DataInputStream(s.getInputStream())
            val output = s.getOutputStream()
            logger.log("tcp connected ${s.localSocketAddress} -> ${s.remoteSocketAddress}")

            // --- rung 1: version exchange ---
            val request = AaFraming.versionRequest(
                major = config.versionMajor ?: AaFraming.PROTOCOL_MAJOR,
                minor = config.versionMinor ?: AaFraming.PROTOCOL_MINOR,
            )
            logger.logBytes("TX", request, request.size)
            output.write(request); output.flush()

            val response = readFrame(input)
            logFrame(1, response)
            val versionId = AaFraming.controlMessageId(response.payload)
            if (versionId != AaFraming.MSG_VERSION_RESPONSE || response.payload.size < 6) {
                logger.log("unexpected first reply ${AaFraming.controlMessageName(versionId ?: -1)} (${response.payload.size}B)")
                return false
            }
            val major = AaFraming.u16(response.payload, 2)
            val minor = AaFraming.u16(response.payload, 4)
            val status = if (response.payload.size >= 8) AaFraming.u16(response.payload, 6) else 0
            logger.log("VERSION_RESPONSE $major.$minor status=$status")
            if (status != 0) {
                logger.log("VERSION_RESPONSE rejected with status=$status")
                return false
            }

            // --- rung 2: TLS inside encapsulated-SSL control messages ---
            val engine = identity.sslContextLeafOnly.createSSLEngine(config.host, config.port).apply {
                useClientMode = true
                // Reference app pins TLSv1.2 only (`enabled=[TLSv1.2]`); offering
                // 1.3 as well made our ClientHello 233B vs their 138B. Match it.
                enabledProtocols = arrayOf("TLSv1.2")
                beginHandshake()
            }
            logger.log("TLS engine: client mode, ${engine.session.protocol} max=${engine.session.packetBufferSize}")
            handshake(engine, input, output)
            if (!running.get()) return true

            val session = engine.session
            logger.log("TLS ESTABLISHED ${session.protocol} ${session.cipherSuite}")
            Log.i(TAG, "TLS established ${session.protocol} ${session.cipherSuite}")
            logPeer(engine)

            // --- rung 3: control channel is live, wait for the phone ---
            val channel = AaTlsChannel(engine, input, output, logger)

            // Send AUTH_COMPLETE before publishing activeChannel so touch events
            // cannot race ahead of authentication completion.
            val authResponse = AaProtobuf.Writer()
                .int(1, 0) // AuthResponse.status = MessageStatus::STATUS_SUCCESS
                .build()
            logger.log("TX AUTH_COMPLETE status=0")
            channel.sendControlPlain(AaFraming.MSG_AUTH_COMPLETE, authResponse)
            activeChannel = channel
            lastVideoFrameAt = SystemClock.elapsedRealtime()
            isConnectionActive = true
            val focusController = AaAudioFocusController(context) { unsolicitedState ->
                logger.log("TX unsolicited AUDIO_FOCUS_NOTIFICATION state=$unsolicitedState")
                executeSafe(touchExecutor) {
                    val notification = AaProtobuf.Writer().int(1, unsolicitedState).build()
                    runCatching { channel.sendControlEncrypted(AaFraming.MSG_AUDIO_FOCUS_NOTIFICATION, notification) }
                        .onFailure { logger.log("unsolicited AUDIO_FOCUS_NOTIFICATION failed: $it") }
                }
            }.also {
                audioFocusController = it
                it.startMonitoring()
            }

            var index = 0
            var lastPingSentAt = SystemClock.elapsedRealtime()
            var nightSensorStarted = false
            var nightSent: Boolean? = null
            fun sendNightIfChanged() {
                val night = NightMode.current(context) ?: return
                if (night == nightSent) return
                nightSent = night
                logger.log("TX SENSOR_EVENT night=$night")
                val batch = AaProtobuf.Writer().message(10, AaProtobuf.Writer().bool(1, night).build()).build() // night_mode
                runCatching { channel.sendChannelSpecific(AaServiceDiscovery.CHANNEL_SENSOR, AaFraming.MSG_SENSOR_EVENT_INDICATION, batch) }
                    .onFailure { logger.log("SENSOR_EVENT send failed: $it") }
            }
            fun maybeSendProactivePing() {
                val now = SystemClock.elapsedRealtime()
                if (now - lastPingSentAt > 5_000) {
                    lastPingSentAt = now
                    val ping = AaProtobuf.Writer().varint(1, System.currentTimeMillis() * 1000).int(2, 0).build()
                    runCatching { channel.sendControlEncrypted(AaFraming.MSG_PING_REQUEST, ping) }
                        .onFailure { logger.log("proactive PING_REQUEST send failed: $it") }
                    if (nightSensorStarted) sendNightIfChanged()
                }
            }
            var consecutiveIdleTimeouts = 0
            while ((running.get() || draining) && (everEstablished || index < config.maxMessages)) {
                index++
                maybeSendProactivePing()
                val message = try {
                    channel.receiveMessage().also { consecutiveIdleTimeouts = 0 }
                } catch (e: java.net.SocketTimeoutException) {
                    // During videoFocusMode == 2 (NATIVE), Gearhead intentionally stops sending video frames.
                    // Send a proactive ping and allow brief idle timeouts instead of dropping a healthy session.
                    if (videoFocusMode == 2 && ++consecutiveIdleTimeouts <= 2 && running.get()) {
                        maybeSendProactivePing()
                        continue
                    }
                    throw e
                }
                if (message.channelId != AaFraming.CHANNEL_CONTROL) {
                    val chId = AaFraming.controlMessageId(message.payload)
                    val chBody = if (message.payload.size >= 2) message.payload.copyOfRange(2, message.payload.size) else ByteArray(0)
                    val sniffing = dev.aurolink.app.settings.AppSettings.verboseLogging(context)
                    val isHighVolumeAck = chId == AaFraming.MSG_AV_MEDIA_ACK &&
                        message.channelId == AaServiceDiscovery.CHANNEL_MEDIA_SOURCE_MICROPHONE
                    if ((chId != AaFraming.MSG_MEDIA_DATA && !isHighVolumeAck) || sniffing) {
                        val hex = if (sniffing) " " + dev.aurolink.app.diagnostics.ProtocolSniffer.hexPreview(chBody) else ""
                        logger.log(
                            "MESSAGE on ${AaFraming.channelName(message.channelId)} " +
                                "${AaFraming.controlMessageName(chId ?: -1)} (${chBody.size}B)$hex",
                        )
                    }
                    if (chId == AaFraming.MSG_CHANNEL_OPEN_REQUEST) {
                        val fields = runCatching { AaProtobuf.parse(chBody) }.getOrElse {
                            logger.log("malformed CHANNEL_OPEN_REQUEST: ${it.message}")
                            emptyList()
                        }
                        val priority = fields.firstOrNull { it.number == 1 }?.varint
                        val serviceId = fields.firstOrNull { it.number == 2 }?.varint
                        logger.log(
                            "RX CHANNEL_OPEN_REQUEST on ${AaFraming.channelName(message.channelId)} " +
                                "priority=$priority service_id=$serviceId",
                        )
                        val channelOpenResponse = AaProtobuf.Writer().int(1, 0).build() // status = STATUS_SUCCESS
                        channel.sendChannelControl(message.channelId, AaFraming.MSG_CHANNEL_OPEN_RESPONSE, channelOpenResponse)
                    } else if (chId == AaFraming.MSG_MEDIA_SETUP) {
                        val maxUnacked = maxUnackedForChannel(message.channelId)
                        val config = AaProtobuf.Writer()
                            .int(1, 2) // status = STATUS_READY
                            .int(2, maxUnacked)
                            .int(3, 0) // configuration_indices[0]
                            .build()
                        val responseId = setupResponseMessageId(message.channelId)
                        channel.sendChannelSpecific(message.channelId, responseId, config)
                        if (message.channelId == AaServiceDiscovery.CHANNEL_MEDIA_SINK_VIDEO) {
                            videoFocusMode = 1
                            lastVideoFrameAt = SystemClock.elapsedRealtime()
                            val focus = AaProtobuf.Writer().int(1, 1).bool(2, false).build()
                            channel.sendChannelSpecific(message.channelId, AaFraming.MSG_MEDIA_VIDEO_FOCUS_NOTIFICATION, focus)
                        }
                    } else if (chId == AaFraming.MSG_MEDIA_VIDEO_FOCUS_REQUEST) {
                        val fields = runCatching { AaProtobuf.parse(chBody) }.getOrElse {
                            logger.log("malformed VIDEO_FOCUS_REQUEST: ${it.message}")
                            emptyList()
                        }
                        val focusMode = fields.firstOrNull { it.number == 2 }?.varint ?: 1L
                        val focusReason = fields.firstOrNull { it.number == 3 }?.varint ?: 0L
                        logger.log("RX VIDEO_FOCUS_REQUEST on ${AaFraming.channelName(message.channelId)} " +
                            "mode=$focusMode reason=$focusReason")
                        synchronized(focusLock) {
                            val previousFocusMode = videoFocusMode
                            focusGeneration.incrementAndGet()
                            keyFrameCycleInFlight = false
                            videoFocusMode = focusMode.toInt()
                            if (previousFocusMode == 2 && videoFocusMode != 2) {
                                lastVideoFrameAt = SystemClock.elapsedRealtime()
                            }
                        }
                        val indication = AaProtobuf.Writer().int(1, focusMode.toInt()).bool(2, false).build()
                        channel.sendChannelSpecific(message.channelId, AaFraming.MSG_MEDIA_VIDEO_FOCUS_NOTIFICATION, indication)
                    } else if (chId == AaFraming.MSG_MEDIA_START &&
                        (message.channelId == AaServiceDiscovery.CHANNEL_MEDIA_SINK_VIDEO ||
                            message.channelId == AaServiceDiscovery.CHANNEL_MEDIA_SINK_MEDIA_AUDIO ||
                            message.channelId == AaServiceDiscovery.CHANNEL_MEDIA_SINK_GUIDANCE_AUDIO ||
                            message.channelId == AaServiceDiscovery.CHANNEL_MEDIA_SINK_SYSTEM_AUDIO)
                    ) {
                        val mediaSession = runCatching { AaProtobuf.parse(chBody) }.getOrNull()
                            ?.firstOrNull { it.number == 1 }?.varint?.toInt() ?: 0
                        avAckSession[message.channelId] = mediaSession
                        logger.log("RX MEDIA_START on ${AaFraming.channelName(message.channelId)} session=$mediaSession")
                        if (phoneMediaAudio && message.channelId == AaServiceDiscovery.CHANNEL_MEDIA_SINK_MEDIA_AUDIO) {
                            val sp = getOrCreateSystemPlayer()
                            executeSafe(guidanceExecutor) { sp.onStreamStart() }
                        } else if (!phoneMediaAudio && message.channelId == AaServiceDiscovery.CHANNEL_MEDIA_SINK_MEDIA_AUDIO) {
                            val ap = getOrCreateAudioPlayer()
                            executeSafe(audioExecutor) { ap.onMediaStart() }
                        } else if (!phoneMediaAudio && message.channelId == AaServiceDiscovery.CHANNEL_MEDIA_SINK_GUIDANCE_AUDIO) {
                            val ap = getOrCreateAudioPlayer()
                            executeSafe(guidanceExecutor) { ap.onOverlayStart(isGuidance = true) }
                        } else if (!phoneMediaAudio && message.channelId == AaServiceDiscovery.CHANNEL_MEDIA_SINK_SYSTEM_AUDIO) {
                            val ap = getOrCreateAudioPlayer()
                            executeSafe(guidanceExecutor) { ap.onOverlayStart(isGuidance = false) }
                        }
                    } else if (chId == AaFraming.MSG_MEDIA_STOP &&
                        (message.channelId == AaServiceDiscovery.CHANNEL_MEDIA_SINK_MEDIA_AUDIO ||
                            message.channelId == AaServiceDiscovery.CHANNEL_MEDIA_SINK_GUIDANCE_AUDIO ||
                            message.channelId == AaServiceDiscovery.CHANNEL_MEDIA_SINK_SYSTEM_AUDIO ||
                            message.channelId == AaServiceDiscovery.CHANNEL_MEDIA_SOURCE_MICROPHONE)
                    ) {
                        logger.log("RX MEDIA_STOP on ${AaFraming.channelName(message.channelId)}")
                        when (message.channelId) {
                            AaServiceDiscovery.CHANNEL_MEDIA_SINK_MEDIA_AUDIO ->
                                if (phoneMediaAudio) {
                                    executeSafe(guidanceExecutor) { systemPlayer?.pauseAndReset() }
                                } else {
                                    executeSafe(audioExecutor) { audioPlayer?.pauseAndReset() }
                                }
                            AaServiceDiscovery.CHANNEL_MEDIA_SINK_GUIDANCE_AUDIO ->
                                executeSafe(guidanceExecutor) { audioPlayer?.onOverlayStop(isGuidance = true) }
                            AaServiceDiscovery.CHANNEL_MEDIA_SINK_SYSTEM_AUDIO ->
                                executeSafe(guidanceExecutor) { audioPlayer?.onOverlayStop(isGuidance = false) }
                            AaServiceDiscovery.CHANNEL_MEDIA_SOURCE_MICROPHONE -> {
                                stopMicCapture()
                            }
                        }
                    } else if (chId == AaFraming.MSG_MEDIA_DATA && message.channelId == AaServiceDiscovery.CHANNEL_MEDIA_SINK_VIDEO) {
                        if (chBody.size > 8) {
                            var ts = 0L
                            for (i in 0 until 8) ts = (ts shl 8) or (chBody[i].toLong() and 0xFF)
                            val frame = chBody.copyOfRange(8, chBody.size)
                            val isKey = containsIdr(frame)
                            lastVideoFrameAt = SystemClock.elapsedRealtime()
                            hasReceivedVideo = true
                            executeSafe(mediaExecutor, task = {
                                cacheVideoFrame(ts, frame, isKey)
                                val raw = rawVideoSink
                                if (raw != null) raw(false, frame, isKey) else videoSink?.invoke(ts, frame)
                            }, after = { sendAvAck(channel, message.channelId) })
                        } else {
                            sendAvAck(channel, message.channelId)
                        }
                    } else if (chId == AaFraming.MSG_MEDIA_CODEC_CONFIG && message.channelId == AaServiceDiscovery.CHANNEL_MEDIA_SINK_VIDEO) {
                        logger.log("RX MEDIA_CODEC_CONFIG on MEDIA_SINK_VIDEO (${chBody.size}B)")
                        if (chBody.isNotEmpty()) {
                            executeSafe(mediaExecutor, task = {
                                cacheVideoCodecConfig(chBody)
                                val raw = rawVideoSink
                                if (raw != null) raw(true, chBody, false) else videoSink?.invoke(0L, chBody)
                            }, after = { sendAvAck(channel, message.channelId) })
                        } else {
                            sendAvAck(channel, message.channelId)
                        }
                    } else if (message.channelId == AaServiceDiscovery.CHANNEL_MEDIA_SINK_MEDIA_AUDIO &&
                        (chId == AaFraming.MSG_MEDIA_CODEC_CONFIG || chId == AaFraming.MSG_MEDIA_DATA)
                    ) {
                        var acknowledgeInline = true
                        if (phoneMediaAudio) {
                            if (chId == AaFraming.MSG_MEDIA_DATA && chBody.size > 8) {
                                val pcm = chBody.copyOfRange(8, chBody.size)
                                acknowledgeInline = false
                                playPhoneDirectPcm(pcm) { sendAvAck(channel, message.channelId) }
                            }
                        } else if (chId == AaFraming.MSG_MEDIA_CODEC_CONFIG) {
                            logger.log("RX MEDIA_CODEC_CONFIG on MEDIA_SINK_MEDIA_AUDIO (${chBody.size}B)")
                            if (chBody.isNotEmpty()) {
                                val player = getOrCreateAudioPlayer()
                                acknowledgeInline = false
                                executeSafe(audioExecutor, task = { player.setCodecConfig(chBody) },
                                    after = { sendAvAck(channel, message.channelId) })
                            }
                        } else if (chBody.size > 8) {
                            val compressedAudio = chBody.copyOfRange(8, chBody.size)
                            acknowledgeInline = false
                            executeSafe(audioExecutor, task = { audioPlayer?.feed(compressedAudio) },
                                after = { sendAvAck(channel, message.channelId) })
                        }
                        if (acknowledgeInline) sendAvAck(channel, message.channelId)
                    } else if ((message.channelId == AaServiceDiscovery.CHANNEL_MEDIA_SINK_GUIDANCE_AUDIO ||
                            message.channelId == AaServiceDiscovery.CHANNEL_MEDIA_SINK_SYSTEM_AUDIO) &&
                        (chId == AaFraming.MSG_MEDIA_CODEC_CONFIG || chId == AaFraming.MSG_MEDIA_DATA)
                    ) {
                        var acknowledgeInline = true
                        if (!phoneMediaAudio && chId == AaFraming.MSG_MEDIA_DATA && chBody.size > 8) {
                            val pcm = chBody.copyOfRange(8, chBody.size)
                            val isGuidance = message.channelId == AaServiceDiscovery.CHANNEL_MEDIA_SINK_GUIDANCE_AUDIO
                            val player = getOrCreateAudioPlayer()
                            acknowledgeInline = false
                            executeSafe(guidanceExecutor, task = {
                                player.feedOverlayPcm(pcm, srcSampleRate = 16_000, isGuidance = isGuidance)
                            }, after = { sendAvAck(channel, message.channelId) })
                        }
                        if (acknowledgeInline) sendAvAck(channel, message.channelId)
                    } else if (message.channelId == AaServiceDiscovery.CHANNEL_BLUETOOTH &&
                        chId == AaFraming.MSG_BLUETOOTH_PAIRING_REQUEST
                    ) {
                        val paired = isCarBluetoothPaired()
                        logger.log("RX BLUETOOTH_PAIRING_REQUEST -> replying already_paired=$paired")
                        channel.sendChannelSpecific(
                            message.channelId,
                            AaFraming.MSG_BLUETOOTH_PAIRING_RESPONSE,
                            buildBluetoothPairingResponse(paired),
                        )
                    } else if (chId == AaFraming.MSG_AV_MEDIA_ACK &&
                        message.channelId == AaServiceDiscovery.CHANNEL_MEDIA_SOURCE_MICROPHONE
                    ) {
                        val fields = runCatching { AaProtobuf.parse(chBody) }.getOrNull().orEmpty()
                        val ackSessionId = fields.firstOrNull { it.number == 1 }?.varint?.toInt()
                        if (ackSessionId == null || ackSessionId == activeMicSessionId) {
                            val tsCount = fields.count { it.number == 3 }
                            val ackCount = if (tsCount > 0) {
                                tsCount
                            } else {
                                fields.firstOrNull { it.number == 2 }?.varint?.toInt()?.coerceIn(1, 32) ?: 1
                            }
                            val credits = micCredits
                            if (credits != null) {
                                val headroom = (activeMicMaxUnacked - credits.availablePermits()).coerceAtLeast(0)
                                val toRelease = ackCount.coerceAtMost(headroom)
                                if (toRelease > 0) credits.release(toRelease)
                            }
                        }
                    } else if (chId == AaFraming.MSG_MEDIA_MICROPHONE_REQUEST &&
                        message.channelId == AaServiceDiscovery.CHANNEL_MEDIA_SOURCE_MICROPHONE
                    ) {
                        val fields = runCatching { AaProtobuf.parse(chBody) }.getOrNull().orEmpty()
                        val open = fields.firstOrNull { it.number == 1 }?.varint == 1L
                        val maxUnacked = fields.firstOrNull { it.number == 4 }?.varint?.toInt()?.coerceIn(1, 32) ?: 2
                        logger.log("RX MICROPHONE_REQUEST open=$open maxUnacked=$maxUnacked")
                        if (open) {
                            stopMicCapture()
                            val sessionId = ++micSessionSeq
                            activeMicSessionId = sessionId
                            activeMicMaxUnacked = maxUnacked
                            val credits = java.util.concurrent.Semaphore(maxUnacked)
                            micCredits = credits
                            val responseSent = CountDownLatch(1)
                            lateinit var capture: AaMicCapture
                            capture = AaMicCapture(context) { pcm ->
                                if (!responseSent.await(2, TimeUnit.SECONDS)) return@AaMicCapture
                                if (micCapture !== capture) return@AaMicCapture
                                // Strictly respect phone's max_unacked ACKs; drop stale PCM chunk on timeout
                                // rather than flooding Gearhead without credit.
                                val acquired = runCatching { credits.tryAcquire(250, TimeUnit.MILLISECONDS) }.getOrDefault(false)
                                if (!acquired || micCapture !== capture) return@AaMicCapture
                                val payload = ByteArray(8 + pcm.size)
                                var ts = SystemClock.elapsedRealtime() * 1000L
                                for (i in 7 downTo 0) { payload[i] = (ts and 0xFF).toByte(); ts = ts shr 8 }
                                pcm.copyInto(payload, 8)
                                runCatching {
                                    channel.sendChannelSpecific(message.channelId, AaFraming.MSG_MEDIA_DATA, payload)
                                }.onFailure { logger.log("mic uplink send failed: $it") }
                            }
                            val started = capture.start()
                            val micStatus = if (started) {
                                micCapture = capture
                                0 // STATUS_SUCCESS
                            } else {
                                micCapture = null
                                micCredits = null
                                logger.log("MICROPHONE_REQUEST rejected: microphone capture failed or permission denied")
                                -1 // STATUS_INTERNAL_ERROR
                            }
                            // Send MicrophoneResponse (0x8006) strictly BEFORE releasing PCM uplink frames.
                            channel.sendChannelSpecific(
                                message.channelId,
                                microphoneResponseMessageId(),
                                buildMicrophoneResponse(micStatus, sessionId),
                            )
                            responseSent.countDown()
                        } else {
                            val sessionId = activeMicSessionId
                            stopMicCapture()
                            channel.sendChannelSpecific(
                                message.channelId,
                                microphoneResponseMessageId(),
                                buildMicrophoneResponse(0, sessionId),
                            )
                        }
                    } else if (chId == AaFraming.MSG_INPUT_BINDING_REQUEST && message.channelId == AaServiceDiscovery.CHANNEL_INPUT_SOURCE) {
                        logger.log("RX INPUT_BINDING_REQUEST -> OK")
                        channel.sendChannelSpecific(message.channelId, AaFraming.MSG_INPUT_BINDING_RESPONSE, AaProtobuf.Writer().int(1, 0).build())
                    } else if (chId == AaFraming.MSG_SENSOR_REQUEST && message.channelId == AaServiceDiscovery.CHANNEL_SENSOR) {
                        val fields = runCatching { AaProtobuf.parse(chBody) }.getOrElse {
                            logger.log("malformed SENSOR_REQUEST: ${it.message}")
                            emptyList()
                        }
                        val sensorType = fields.firstOrNull { it.number == 1 }?.varint
                        logger.log("RX SENSOR_MESSAGE_REQUEST on SENSOR type=$sensorType")
                        val sensorResponse = AaProtobuf.Writer().int(1, 0).build() // status = STATUS_SUCCESS
                        channel.sendChannelSpecific(message.channelId, AaFraming.MSG_SENSOR_RESPONSE, sensorResponse)
                        if (sensorType == AaServiceDiscovery.SENSOR_DRIVING_STATUS_DATA.toLong()) {
                            val drivingStatus = AaProtobuf.Writer().int(1, 0).build() // status = UNRESTRICTED
                            val event = AaProtobuf.Writer()
                                .message(AaServiceDiscovery.SENSOR_DRIVING_STATUS_DATA, drivingStatus)
                                .build()
                            channel.sendChannelSpecific(message.channelId, AaFraming.MSG_SENSOR_EVENT_INDICATION, event)
                            logger.log("TX SENSOR_EVENT_INDICATION DrivingStatus=UNRESTRICTED")
                        }
                        if (sensorType == SENSOR_NIGHT_MODE) {
                            nightSensorStarted = true
                            sendNightIfChanged()
                        }
                    }
                    continue
                }
                if (message.payload.size < 2) {
                    logger.log("ignoring empty/short control message (${message.payload.size}B)")
                    continue
                }
                val id = AaFraming.controlMessageId(message.payload)
                val body = message.payload.copyOfRange(2, message.payload.size)
                logger.log("MESSAGE ${AaFraming.controlMessageName(id ?: -1)} (${body.size}B, ${message.frames} frame(s))")
                logger.logBytes("RXBODY", body, minOf(body.size, 256))
                when (id) {
                    AaFraming.MSG_SERVICE_DISCOVERY_REQUEST -> {
                        decodeDiscoveryRequest(body)
                        logger.log("rung 3 reached -- phone asked for service discovery")
                        everEstablished = true
                        val discoveryConfig = AaServiceDiscovery.configFromSettings(context, preview = config.preview)
                        negotiatedConfig = discoveryConfig
                        phoneMediaAudio = discoveryConfig.phoneMediaAudio
                        val discoveryResponse = AaServiceDiscovery.build(discoveryConfig)
                        logger.log("TX SERVICE_DISCOVERY_RESPONSE ${discoveryResponse.size}B (${AaServiceDiscovery.describe(discoveryConfig)})")
                        logger.logBytes("TXBODY", discoveryResponse, discoveryResponse.size)
                        channel.sendControlEncrypted(AaFraming.MSG_SERVICE_DISCOVERY_RESPONSE, discoveryResponse)
                    }
                    AaFraming.MSG_PING_REQUEST -> channel.sendControlEncrypted(AaFraming.MSG_PING_RESPONSE, body)
                    AaFraming.MSG_SHUTDOWN_REQUEST -> {
                        val reason = runCatching { AaProtobuf.parse(body) }.getOrNull()
                            ?.firstOrNull { it.number == 1 }?.varint
                        logger.log("RX SHUTDOWN_REQUEST reason=$reason -- acking and ending session (no auto-reconnect)")
                        channel.sendControlEncrypted(AaFraming.MSG_SHUTDOWN_RESPONSE, ByteArray(0))
                        running.set(false)
                    }
                    AaFraming.MSG_SHUTDOWN_RESPONSE -> {
                        logger.log("RX SHUTDOWN_RESPONSE -- phone closed the session cleanly")
                        draining = false
                        shutdownAcked.countDown()
                    }
                    AaFraming.MSG_AUDIO_FOCUS_REQUEST -> {
                        val requestType = runCatching { AaProtobuf.parse(body) }.getOrNull()
                            ?.firstOrNull { it.number == 1 }?.varint?.toInt() ?: AaAudioFocusController.REQ_GAIN
                        val focusState = focusController.handleRequest(requestType)
                        logger.log("RX AUDIO_FOCUS_REQUEST type=$requestType -> focus_state=$focusState")
                        val notification = AaProtobuf.Writer().int(1, focusState).build()
                        channel.sendControlEncrypted(AaFraming.MSG_AUDIO_FOCUS_NOTIFICATION, notification)
                    }
                    AaFraming.MSG_NAV_FOCUS_REQUEST -> {
                        val requestType = runCatching { AaProtobuf.parse(body) }.getOrNull()
                            ?.firstOrNull { it.number == 1 }?.varint
                        logger.log("RX NAV_FOCUS_REQUEST type=$requestType -> granting projected")
                        channel.sendControlEncrypted(AaFraming.MSG_NAV_FOCUS_NOTIFICATION, AaProtobuf.Writer().int(1, 2).build())
                    }
                }
            }
            true
        } catch (e: Exception) {
            logger.log("failed: ${e.javaClass.simpleName}: ${e.message}")
            Log.w(TAG, "session failed", e)
            if (!everEstablished && running.get() && e is java.io.IOException) {
                val recoveryStarted = runCatching { onInitialConnectionFailure?.invoke(e) == true }
                    .onFailure { logger.log("initial-failure recovery callback failed: $it") }
                    .getOrDefault(false)
                if (recoveryStarted) {
                    logger.log("initial AA handshake failed; controlled head-unit-server recovery requested")
                    running.set(false)
                }
            }
            false
        } finally {
            isConnectionActive = false
            activeChannel = null
            negotiatedConfig = null
            synchronized(focusLock) {
                focusGeneration.incrementAndGet()
                keyFrameCycleInFlight = false
                videoFocusMode = VIDEO_FOCUS_PROJECTED
            }
            if (!executeSafe(mediaExecutor) { clearVideoCache() }) clearVideoCache()
            hasReceivedVideo = false
            avAckSession.clear()
            audioFocusController?.stop()
            audioFocusController = null
            stopMicCapture()
            systemPlayer?.stop()
            systemPlayer = null
            audioPlayer?.setDucked(false)
            audioPlayer?.stop()
            audioPlayer = null
            runCatching { socket?.close() }
            socket = null
        }
    }

    private fun stopMicCapture() {
        val current = micCapture
        micCapture = null
        micCredits?.release(32)
        micCredits = null
        current?.stop()
    }

    private fun getOrCreateAudioPlayer(): AaAudioPlayer =
        audioPlayer ?: AaAudioPlayer(
            context = context,
            sampleRate = 48_000,
            channelCount = 2,
            preview = config.preview,
        ).also { audioPlayer = it }

    private fun getOrCreateSystemPlayer(): AaPcmAudioPlayer =
        systemPlayer ?: AaPcmAudioPlayer(
            context = context,
            sampleRate = 16_000,
            channelCount = 1,
            usage = android.media.AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
            contentType = android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION,
            preview = config.preview,
        ).also { systemPlayer = it }

    /**
     * Drives [SSLEngine] over AA frames. Each `wrap()` output becomes the body
     * of a PLAIN `MESSAGE_ENCAPSULATED_SSL` message; each such message we
     * receive is fed back into `unwrap()`.
     *
     * Important detail: one AA message can carry several TLS records, and
     * `unwrap` may stop mid-buffer. Leftover bytes are kept in [pending] and
     * fed back in before reading another frame — discarding them deadlocks
     * the handshake (first hardware run did exactly that: ServerHello
     * arrived, unwrap said NEED_UNWRAP, and we blocked waiting for data we
     * had already been given).
     */
    private fun handshake(engine: SSLEngine, input: DataInputStream, output: java.io.OutputStream) {
        val app = ByteBuffer.allocate(engine.session.applicationBufferSize)
        val netOut = ByteBuffer.allocate(engine.session.packetBufferSize)
        val empty = ByteBuffer.allocate(0)
        var pending = ByteArray(0)

        fun send(record: ByteArray) {
            if (record.isEmpty()) return
            val message = AaFraming.controlMessage(AaFraming.MSG_ENCAPSULATED_SSL, record)
            logger.log("TX ENCAPSULATED_SSL (${record.size}B)")
            logger.logBytes("TX", record, minOf(record.size, 64))
            output.write(message)
            output.flush()
        }

        /** Next encapsulated-SSL record body (reassembling fragmented AA frames if split), skipping anything else. */
        fun nextRecord(): ByteArray {
            while (true) {
                val first = readFrame(input)
                val id = AaFraming.controlMessageId(first.payload)
                if (id == AaFraming.MSG_ENCAPSULATED_SSL) {
                    val out = java.io.ByteArrayOutputStream()
                    out.write(first.payload, 2, first.payload.size - 2)
                    var last = first.isLast
                    var frames = 1
                    while (!last && frames++ < 64) {
                        val cont = readFrame(input)
                        if (cont.channelId == first.channelId) {
                            out.write(cont.payload)
                            last = cont.isLast
                        }
                    }
                    val record = out.toByteArray()
                    logger.log("RX ENCAPSULATED_SSL (${record.size}B)")
                    return record
                }
                logger.log("skipping ${AaFraming.controlMessageName(id ?: -1)} during handshake")
                logFrame(-1, first)
            }
        }

        var rounds = 0
        while (running.get() && rounds++ < 120) {
            when (engine.handshakeStatus) {
                SSLEngineResult.HandshakeStatus.NEED_TASK -> engine.delegatedTask?.run()

                SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                    netOut.clear()
                    val result = engine.wrap(empty, netOut)
                    netOut.flip()
                    val record = ByteArray(netOut.remaining())
                    netOut.get(record)
                    logger.log("wrap ${result.status} -> ${record.size}B")
                    send(record)
                }

                SSLEngineResult.HandshakeStatus.NEED_UNWRAP -> {
                    var progressed = false
                    while (true) {
                        if (pending.isEmpty()) {
                            pending = nextRecord()
                        }
                        val buf = ByteBuffer.wrap(pending)
                        app.clear()
                        val result = engine.unwrap(buf, app)
                        val consumed = buf.position()
                        if (consumed > 0) {
                            pending = pending.copyOfRange(consumed, pending.size)
                            progressed = true
                        }
                        logger.log(
                            "unwrap ${result.status}/${result.handshakeStatus} " +
                                "consumed=$consumed produced=${result.bytesProduced()} left=${pending.size}"
                        )
                        if (result.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                            pending += nextRecord()
                            continue
                        }
                        if (result.status == SSLEngineResult.Status.CLOSED) {
                            throw SSLException("engine closed during handshake")
                        }
                        if (engine.handshakeStatus != SSLEngineResult.HandshakeStatus.NEED_UNWRAP) break
                        if (consumed == 0 && pending.isNotEmpty()) break
                    }
                    if (!progressed && pending.isEmpty()) {
                        throw SSLException("handshake stalled with nothing buffered")
                    }
                }

                SSLEngineResult.HandshakeStatus.FINISHED,
                SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING -> return

                null -> return
            }
        }
        throw SSLException("handshake did not complete in $rounds rounds")
    }

    /** ServiceDiscoveryRequest.proto: label_text=4, device_name=5, phone_info=6. */
    private fun decodeDiscoveryRequest(body: ByteArray) {
        val fields = runCatching { AaProtobuf.parse(body) }.getOrElse {
            logger.log("  could not parse discovery request: ${it.message}")
            return
        }
        for (f in fields) {
            when (f.number) {
                4 -> logger.log("  label_text='${AaProtobuf.utf8(f)}'")
                5 -> logger.log("  device_name='${AaProtobuf.utf8(f)}'")
                6 -> logger.log("  phone_info (${f.bytes?.size ?: 0}B)")
                1, 2, 3 -> logger.log("  icon field ${f.number} (${f.bytes?.size ?: 0}B)")
            }
        }
    }

    private fun logPeer(engine: SSLEngine) {
        val session = engine.session
        val peer = runCatching { session.peerCertificates }.getOrNull()
        if (peer.isNullOrEmpty()) {
            logger.log("  peer: no certificate (phone does not authenticate us at TLS layer)")
        } else {
            peer.forEachIndexed { i, cert ->
                (cert as? X509Certificate)?.let {
                    logger.log("  peer[$i] '${it.subjectX500Principal.name}' sha256=${AaIdentity.fingerprint(it)}")
                }
            }
        }
        runCatching { session.localCertificates }.getOrNull()?.forEachIndexed { i, cert ->
            (cert as? X509Certificate)?.let {
                logger.log("  local[$i] '${it.subjectX500Principal.name}'")
            }
        }
    }

    private fun readFrame(input: DataInputStream): AaFraming.Frame {
        val header = ByteArray(2)
        input.readFully(header)
        val channelId = header[0].toInt() and 0xFF
        val flags = header[1].toInt() and 0xFF
        val frameType = flags and 0x03
        val messageType = flags and 0x04
        val encryption = flags and 0x08

        val sizeField = if (frameType == AaFraming.FRAME_FIRST) 6 else 2
        val sizeBytes = ByteArray(sizeField)
        input.readFully(sizeBytes)
        val frameSize = AaFraming.u16(sizeBytes, 0)
        val totalSize = if (sizeField == 6) AaFraming.u32(sizeBytes, 2) else frameSize

        val payload = ByteArray(frameSize)
        if (frameSize > 0) input.readFully(payload)
        return AaFraming.Frame(channelId, frameType, messageType, encryption, frameSize, totalSize, payload)
    }

    private fun logFrame(index: Int, f: AaFraming.Frame) {
        val enc = if (f.isPlain) "PLAIN" else "ENCRYPTED"
        val mtype = if (f.messageType == AaFraming.MESSAGE_CONTROL) "CONTROL" else "SPECIFIC"
        val named = if (f.channelId == AaFraming.CHANNEL_CONTROL && f.isPlain) {
            AaFraming.controlMessageId(f.payload)?.let { " ${AaFraming.controlMessageName(it)}" } ?: ""
        } else ""
        logger.log(
            "RX #$index ch=${AaFraming.channelName(f.channelId)}(${f.channelId}) " +
                "type=${AaFraming.frameTypeName(f.frameType)} $enc $mtype size=${f.frameSize}$named"
        )
        if (f.payload.isNotEmpty()) logger.logBytes("RX", f.payload, minOf(f.payload.size, 256))
    }
}
