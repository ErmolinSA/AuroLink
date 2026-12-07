package dev.aurolink.app.video

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface

/**
 * Surface-input H.264 encoder. Whatever is drawn to [inputSurface] (our car
 * home screen or a MediaProjection mirror) comes out as Annex-B NAL units,
 * which is what the head unit's mirror data channel carries.
 */
class CarVideoEncoder(
    override val width: Int,
    override val height: Int,
    private val fps: Int,
    private val bitRate: Int,
    private val onFrame: (data: ByteArray, isConfig: Boolean, isKey: Boolean) -> Unit,
    private val onError: ((MediaCodec.CodecException) -> Unit)? = null,
) : VideoEncoder {
    private val codecLock = Any()
    private val released = java.util.concurrent.atomic.AtomicBoolean(false)
    private var thread: HandlerThread? = null
    private var codec: MediaCodec? = null
    private var emittedCodecConfig = false
    override lateinit var inputSurface: Surface
        private set

    override fun start() {
        val safeFps = fps.coerceAtLeast(1)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, safeFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, repeatPreviousFrameAfterUs(safeFps))
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            setInteger(MediaFormat.KEY_LEVEL, levelFor(width, height, safeFps))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            setInteger(MediaFormat.KEY_LATENCY, 1)
        }
        val t = HandlerThread("CarVideoEncoder").also { it.start() }
        val c: MediaCodec = try {
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        } catch (e: Throwable) {
            t.quitSafely()
            throw e
        }
        synchronized(codecLock) {
            thread = t
            codec = c
        }
        val callback = object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {}

            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                var bytes: ByteArray? = null
                var isConfig = false
                var isKey = false
                synchronized(codecLock) {
                    if (released.get() || this@CarVideoEncoder.codec !== codec) return
                    try {
                        val buf = codec.getOutputBuffer(index)
                        if (buf != null && info.size > 0) {
                            val copied = ByteArray(info.size)
                            buf.position(info.offset)
                            buf.get(copied)
                            bytes = copied
                            isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                            isKey = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                            if (isConfig) emittedCodecConfig = true
                        }
                    } catch (e: IllegalStateException) {
                        Log.w(TAG, "output after release", e)
                    } finally {
                        runCatching { codec.releaseOutputBuffer(index, false) }
                    }
                    Unit
                }
                val payload = bytes ?: return
                if (!released.get()) {
                    onFrame(payload, isConfig, isKey)
                }
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                Log.e(TAG, "encoder error", e)
                if (!released.get() && this@CarVideoEncoder.codec === codec) {
                    onError?.invoke(e)
                }
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                Log.i(TAG, "format: $format")
                if (released.get() || emittedCodecConfig) return
                val csd0 = format.getByteBuffer("csd-0")
                val csd1 = format.getByteBuffer("csd-1")
                if (csd0 != null) {
                    val out = java.io.ByteArrayOutputStream()
                    val b0 = ByteArray(csd0.remaining())
                    csd0.duplicate().get(b0)
                    out.write(b0)
                    if (csd1 != null) {
                        val b1 = ByteArray(csd1.remaining())
                        csd1.duplicate().get(b1)
                        out.write(b1)
                    }
                    val combined = out.toByteArray()
                    if (combined.isNotEmpty()) {
                        emittedCodecConfig = true
                        onFrame(combined, true, false)
                    }
                }
            }
        }
        val handler = Handler(t.looper)
        try {
            c.setCallback(callback, handler)
            try {
                c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (e: Exception) {
                Log.w(TAG, "configure with profile/level hints failed, retrying without profile/level", e)
                format.removeKey(MediaFormat.KEY_PROFILE)
                format.removeKey(MediaFormat.KEY_LEVEL)
                c.reset()
                c.setCallback(callback, handler)
                try {
                    c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                } catch (e2: Exception) {
                    Log.w(TAG, "configure with latency hints failed, retrying plain", e2)
                    format.removeKey(MediaFormat.KEY_LATENCY)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) format.removeKey(MediaFormat.KEY_LOW_LATENCY)
                    c.reset()
                    c.setCallback(callback, handler)
                    c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }
            }
            inputSurface = c.createInputSurface()
            c.start()
        } catch (e: Throwable) {
            release()
            throw e
        }
    }

    override fun requestKeyFrame() {
        synchronized(codecLock) {
            if (released.get()) return
            runCatching {
                codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
            }
        }
    }

    override fun setBitrate(bps: Int) {
        synchronized(codecLock) {
            if (released.get()) return
            runCatching {
                codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps) })
            }.onFailure { Log.w(TAG, "live bitrate change to $bps failed", it) }
        }
    }

    override fun release() {
        if (!released.compareAndSet(false, true)) return
        val t: HandlerThread?
        synchronized(codecLock) {
            codec?.let {
                runCatching { it.stop() }
                runCatching { it.release() }
            }
            codec = null
            if (::inputSurface.isInitialized) {
                runCatching { inputSurface.release() }
            }
            t = thread
            thread = null
        }
        t?.quitSafely()
    }

    companion object {
        private const val TAG = "CarVideoEncoder"
        private const val REPEAT_PREVIOUS_FRAME_AFTER_US = 100_000L

        /**
         * Static-screen keepalive interval for [MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER].
         * Must stay well above a 30fps AA / VirtualDisplay cadence (~33.3ms) so
         * GraphicBufferSource's repeat timer never injects synthetic frames between live
         * SurfaceFlinger frames (which triggered backward-timestamp drops and 65fps queue
         * flooding in ENCODER mode), yet well below CarSession's 500ms starvation threshold.
         */
        internal fun repeatPreviousFrameAfterUs(@Suppress("UNUSED_PARAMETER") fps: Int): Long =
            REPEAT_PREVIOUS_FRAME_AFTER_US

        /**
         * Confirmed from a real log (chatgpt-status.md "Level mismatch"
         * finding): CarbitLink's own CONFIG_CAPTURE asked for 1920x720 for
         * the Mirror channel -- 5400 macroblocks (1920/16 * 720/16). This
         * class was hardcoding AVCLevel31, whose H.264-spec MaxFS is 3600
         * macroblocks: every Mirror frame was ~50% over the level we told
         * the encoder we were. That mismatch, not anything content-specific,
         * is almost certainly the "blocky even on the home screen, even
         * with nothing moving" artifacting -- an encoder told it's a lower
         * level than the picture it's actually being fed doesn't reliably
         * reject that input, it can just produce corrupted macroblocks.
         * This picks the lowest standard level whose spec MaxFS/MaxMBPS
         * actually covers the resolution CarbitLink asked for, instead of
         * a single hardcoded level that happened to fit AA's 1280x720 but
         * not Mirror's 1920x720. Table values are the official H.264 Annex
         * A limits (ITU-T H.264, Table A-1), width/height already rounded
         * to the macroblock grid by [CaptureConfig.encodeWidth/Height].
         */
        internal fun levelFor(width: Int, height: Int, fps: Int): Int {
            val mbWidth = (width + 15) / 16
            val mbHeight = (height + 15) / 16
            val frameSize = mbWidth * mbHeight
            val mbps = frameSize * fps
            // level to (MaxMBPS, MaxFS), ascending.
            val table = listOf(
                MediaCodecInfo.CodecProfileLevel.AVCLevel1 to (1485 to 99),
                MediaCodecInfo.CodecProfileLevel.AVCLevel11 to (3000 to 396),
                MediaCodecInfo.CodecProfileLevel.AVCLevel12 to (6000 to 396),
                MediaCodecInfo.CodecProfileLevel.AVCLevel13 to (11880 to 396),
                MediaCodecInfo.CodecProfileLevel.AVCLevel2 to (11880 to 396),
                MediaCodecInfo.CodecProfileLevel.AVCLevel21 to (19800 to 792),
                MediaCodecInfo.CodecProfileLevel.AVCLevel22 to (20250 to 1620),
                MediaCodecInfo.CodecProfileLevel.AVCLevel3 to (40500 to 1620),
                MediaCodecInfo.CodecProfileLevel.AVCLevel31 to (108000 to 3600),
                MediaCodecInfo.CodecProfileLevel.AVCLevel32 to (216000 to 5120),
                MediaCodecInfo.CodecProfileLevel.AVCLevel4 to (245760 to 8192),
                MediaCodecInfo.CodecProfileLevel.AVCLevel41 to (245760 to 8192),
                MediaCodecInfo.CodecProfileLevel.AVCLevel42 to (522240 to 8704),
                MediaCodecInfo.CodecProfileLevel.AVCLevel5 to (589824 to 22080),
            )
            val fit = table.firstOrNull { (_, limits) ->
                val (maxMbps, maxFs) = limits
                frameSize <= maxFs && mbps <= maxMbps
            }
            if (fit == null) {
                Log.w(TAG, "levelFor: ${width}x$height@${fps}fps exceeds every standard level's table entry -- using the highest one anyway")
            }
            return (fit ?: table.last()).first
        }
    }
}
