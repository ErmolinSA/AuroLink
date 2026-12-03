package dev.aurolink.app.aa

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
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
) {

    private var codec: MediaCodec? = null
    private var thread: HandlerThread? = null
    private var freeInputs = LinkedBlockingQueue<Int>()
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
     * Diagnostics only, added after an owner-reported "picture gets blocky"
     * symptom that a source comparison against PhoneAuto/LIVI could not
     * fully explain without actual receiver-side numbers (see
     * chatgpt-status.md "Priority 2"). Counting outcomes instead of
     * changing decode behavior: still submits access units in order, still
     * never drops one on purpose.
     */
    @Synchronized
    fun feed(timestampUs: Long, nal: ByteArray) {
        if (stopped) return
        val c = codec ?: return
        dev.aurolink.app.diagnostics.PerfStats.recordAaFrame(nal.size)
        dev.aurolink.app.diagnostics.PerfStats.recordAaAccessUnit()
        var index: Int? = null
        var queued = false
        try {
            index = freeInputs.poll(10, TimeUnit.MILLISECONDS)
            if (index == null) {
                dev.aurolink.app.diagnostics.PerfStats.recordAaInputBufferUnavailable()
                return
            }
            val buffer = c.getInputBuffer(index)
            if (buffer == null) {
                Log.w(TAG, "getInputBuffer($index) returned null -- access unit not submitted")
                dev.aurolink.app.diagnostics.PerfStats.recordAaDecodeException()
                return
            }
            buffer.clear()
            if (nal.size > buffer.remaining()) {
                Log.w(TAG, "NAL size ${nal.size} exceeds decoder input buffer ${buffer.remaining()} -- dropping AU")
                dev.aurolink.app.diagnostics.PerfStats.recordAaDecodeException()
                // Return unused buffer index so we never exhaust the codec's input pool.
                freeInputs.offer(index)
                queued = true
                return
            }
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
        } catch (e: Exception) {
            dev.aurolink.app.diagnostics.PerfStats.recordAaDecodeException()
            Log.w(TAG, "feed failed", e)
            if (index != null && !queued && e !is MediaCodec.CodecException && e !is IllegalStateException) {
                freeInputs.offer(index)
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

    @Synchronized
    fun stop() {
        stopped = true
        lastSubmittedPtsUs = -1L
        freeInputs.clear()
        codec?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        codec = null
        thread?.quitSafely()
        thread = null
    }

    private companion object {
        const val TAG = "AaVideoDecoder"
    }
}
