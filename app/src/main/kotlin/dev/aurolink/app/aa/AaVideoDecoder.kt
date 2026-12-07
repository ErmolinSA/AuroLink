package dev.aurolink.app.aa

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Minimal H.264 Annex-B decoder for the AA video channel's raw NAL bytes,
 * rendering straight to a [Surface]. Standard [MediaCodec] usage (not part
 * of any reverse-engineered protocol) -- each [feed] call is one AA
 * `MEDIA_MESSAGE_DATA` frame's payload after the 8-byte timestamp is
 * stripped (see [AaSessionProbe.videoSink]). A frame containing inline
 * SPS/PPS + IDR NALs (AA's first frame) initializes the decoder without
 * needing CSD buffers, same as any Annex-B keyframe.
 *
 * Async mode (MediaCodec.Callback on its own [HandlerThread]) so each frame
 * renders the instant it's decoded instead of waiting for the next [feed]
 * call to drain output -- contributed upstream (see PR #21) after a
 * confirmed "video feels a beat behind" symptom.
 */
class AaVideoDecoder(
    private val width: Int,
    private val height: Int,
    private val onFatalError: ((MediaCodec.CodecException) -> Unit)? = null,
    private val onKeyFrameNeeded: (() -> Unit)? = null,
) {

    internal class SyncFrameGate(
        private val maxWaitMs: Long = MAX_KEYFRAME_WAIT_MS,
    ) {
        enum class Action { SUBMIT, DROP_AND_REQUEST_IDR }

        var waitingForKeyFrame: Boolean = true
            private set
        private var waitingSinceMs: Long = 0L

        fun reset(nowMs: Long) {
            waitingForKeyFrame = true
            waitingSinceMs = nowMs
        }

        fun onFrameDropped(nowMs: Long) {
            if (!waitingForKeyFrame) {
                waitingForKeyFrame = true
                waitingSinceMs = nowMs
            }
        }

        fun onAccessUnit(nal: ByteArray, nowMs: Long): Action {
            val summary = inspectAnnexB(nal)
            if (summary.hasIdr) {
                waitingForKeyFrame = false
                return Action.SUBMIT
            }
            if (summary.isConfigOnly) {
                return Action.SUBMIT
            }
            if (!waitingForKeyFrame) {
                return Action.SUBMIT
            }
            if (nowMs - waitingSinceMs >= maxWaitMs) {
                waitingForKeyFrame = false
                return Action.SUBMIT
            }
            return Action.DROP_AND_REQUEST_IDR
        }
    }

    private var codec: MediaCodec? = null
    private var thread: HandlerThread? = null
    @Volatile
    private var freeInputs = LinkedBlockingQueue<Int>()
    private val syncGate = SyncFrameGate()
    private var feedCount = 0
    private var lastSubmittedPtsUs = -1L
    @Volatile
    private var stopped = true

    @Synchronized
    fun start(surface: Surface) {
        stop()
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        var c: MediaCodec? = null
        var t: HandlerThread? = null
        try {
            c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                c.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
            ) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            val inputs = LinkedBlockingQueue<Int>()
            t = HandlerThread("AaVideoDecoder").also { it.start() }
            val activeCodec = c
            activeCodec.setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                    if (!stopped && this@AaVideoDecoder.codec === activeCodec) {
                        inputs.offer(index)
                    }
                }

                override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    if (stopped || this@AaVideoDecoder.codec !== activeCodec) return
                    val rendered = runCatching { codec.releaseOutputBuffer(index, true) }.isSuccess
                    if (rendered) {
                        dev.aurolink.app.diagnostics.PerfStats.recordAaFrameRendered()
                    }
                }

                override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                    dev.aurolink.app.diagnostics.PerfStats.recordAaDecodeException()
                    Log.w(TAG, "decoder error", e)
                    if (!stopped && this@AaVideoDecoder.codec === activeCodec) {
                        onFatalError?.invoke(e)
                    }
                }

                override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {}
            }, Handler(t.looper))
            activeCodec.configure(format, surface, null, 0)
            syncGate.reset(nowMs())
            stopped = false
            codec = activeCodec
            thread = t
            freeInputs = inputs
            activeCodec.start()
        } catch (e: Throwable) {
            stopped = true
            codec = null
            thread = null
            runCatching { c?.stop() }
            runCatching { c?.release() }
            t?.quitSafely()
            throw e
        }
    }

    /**
     * Submits one Annex-B H.264 access unit to the async [MediaCodec] decoder.
     * Guards against DPB reference corruption: drops dangling P-frames before the
     * first IDR or after a missed frame and requests a clean IDR instead of
     * datamoshing against a mismatched reference picture.
     */
    fun feed(timestampUs: Long, nal: ByteArray) {
        var needKeyFrame = false
        synchronized(this) {
            if (stopped) return
            val c = codec ?: return
            dev.aurolink.app.diagnostics.PerfStats.recordAaFrame(nal.size)
            dev.aurolink.app.diagnostics.PerfStats.recordAaAccessUnit()
            val now = nowMs()
            if (syncGate.onAccessUnit(nal, now) == SyncFrameGate.Action.DROP_AND_REQUEST_IDR) {
                needKeyFrame = true
            } else {
                var index: Int? = null
                var queued = false
                try {
                    index = freeInputs.poll(INPUT_BUFFER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    if (stopped || index == STOP_SENTINEL) {
                        return
                    }
                    if (index == null) {
                        dev.aurolink.app.diagnostics.PerfStats.recordAaInputBufferUnavailable()
                        if (!inspectAnnexB(nal).isConfigOnly) {
                            syncGate.onFrameDropped(nowMs())
                            needKeyFrame = true
                        }
                    } else {
                        val buffer = c.getInputBuffer(index)
                        if (buffer == null) {
                            Log.w(TAG, "getInputBuffer($index) returned null -- access unit not submitted")
                            dev.aurolink.app.diagnostics.PerfStats.recordAaDecodeException()
                            if (!inspectAnnexB(nal).isConfigOnly) {
                                syncGate.onFrameDropped(nowMs())
                                needKeyFrame = true
                            }
                        } else {
                            buffer.clear()
                            if (nal.size > buffer.remaining()) {
                                Log.w(TAG, "NAL size ${nal.size} exceeds decoder input buffer ${buffer.remaining()} -- dropping AU")
                                dev.aurolink.app.diagnostics.PerfStats.recordAaDecodeException()
                                // Return unused buffer index so we never exhaust the codec's input pool.
                                freeInputs.offer(index)
                                queued = true
                                if (!inspectAnnexB(nal).isConfigOnly) {
                                    syncGate.onFrameDropped(nowMs())
                                    needKeyFrame = true
                                }
                            } else {
                                buffer.put(nal)
                                val safePtsUs = if (lastSubmittedPtsUs >= 0L && timestampUs <= lastSubmittedPtsUs) {
                                    lastSubmittedPtsUs + 1L
                                } else {
                                    timestampUs.coerceAtLeast(0L)
                                }
                                lastSubmittedPtsUs = safePtsUs
                                c.queueInputBuffer(index, 0, nal.size, safePtsUs, 0)
                                queued = true
                                dev.aurolink.app.diagnostics.PerfStats.recordAaSubmitted()
                            }
                        }
                    }
                } catch (e: Exception) {
                    dev.aurolink.app.diagnostics.PerfStats.recordAaDecodeException()
                    Log.w(TAG, "feed failed", e)
                    if (!inspectAnnexB(nal).isConfigOnly) {
                        syncGate.onFrameDropped(nowMs())
                        needKeyFrame = true
                    }
                    if (index != null && index != STOP_SENTINEL && !queued && e !is MediaCodec.CodecException && e !is IllegalStateException) {
                        freeInputs.offer(index)
                    }
                }
            }
            // Low-rate summary (every ~150 frames, ~5s at 30fps) so the counts
            // are visible even with the debug HUD off, without logging every
            // single frame.
            feedCount++
            if (feedCount % 150 == 0) {
                Log.i(TAG, dev.aurolink.app.diagnostics.PerfStats.aaDecodeSummary())
            }
        }
        if (needKeyFrame) {
            onKeyFrameNeeded?.invoke()
        }
    }

    fun stop() {
        stopped = true
        freeInputs.offer(STOP_SENTINEL)
        synchronized(this) {
            lastSubmittedPtsUs = -1L
            syncGate.reset(nowMs())
            freeInputs.clear()
            codec?.let {
                runCatching { it.stop() }
                runCatching { it.release() }
            }
            codec = null
            thread?.quitSafely()
            thread = null
        }
    }

    private fun nowMs(): Long = runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }

    private data class AnnexBSummary(val hasIdr: Boolean, val hasConfig: Boolean, val hasNonIdrSlice: Boolean) {
        val isConfigOnly: Boolean get() = hasConfig && !hasNonIdrSlice && !hasIdr
    }

    internal companion object {
        private const val TAG = "AaVideoDecoder"
        private const val STOP_SENTINEL = -1
        private const val NAL_TYPE_IDR = 5
        private const val NAL_TYPE_SPS = 7
        private const val NAL_TYPE_PPS = 8
        internal const val INPUT_BUFFER_TIMEOUT_MS = 150L
        private const val MAX_KEYFRAME_WAIT_MS = 2_000L

        private fun inspectAnnexB(nal: ByteArray): AnnexBSummary {
            var hasIdr = false
            var hasConfig = false
            var hasNonIdrSlice = false
            var i = 0
            while (i <= nal.size - 4) {
                val is3 = nal[i] == 0.toByte() && nal[i + 1] == 0.toByte() && nal[i + 2] == 1.toByte()
                val is4 = !is3 && i <= nal.size - 5 &&
                    nal[i] == 0.toByte() && nal[i + 1] == 0.toByte() &&
                    nal[i + 2] == 0.toByte() && nal[i + 3] == 1.toByte()
                if (!is3 && !is4) {
                    i++
                    continue
                }
                val headerAt = if (is3) i + 3 else i + 4
                val nalType = nal[headerAt].toInt() and 0x1F
                when (nalType) {
                    NAL_TYPE_IDR -> hasIdr = true
                    NAL_TYPE_SPS, NAL_TYPE_PPS -> hasConfig = true
                    1, 2, 3, 4 -> hasNonIdrSlice = true
                }
                i = headerAt + 1
            }
            return AnnexBSummary(hasIdr, hasConfig, hasNonIdrSlice)
        }
    }
}
