package dev.aurolink.app.aa

import kotlin.math.roundToInt

/**
 * Software resampler + mixer that folds Android Auto's 16 kHz mono GUIDANCE and SYSTEM
 * PCM channels into the single 48 kHz stereo `AudioTrack` owned by [AaAudioPlayer].
 *
 * Why software mixing instead of a second `AudioTrack(USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)`:
 * confirmed on real Android 17 / Samsung hardware logs, opening & stopping a separate
 * `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE` track on the same phone running Gearhead triggers an
 * `AudioFlinger` `restoreTrack_l: dead IAudioTrack` invalidation storm ~315 ms after every
 * guidance stop, silencing both music and subsequent navigation prompts. Mixing everything into
 * one continuous `USAGE_MEDIA` track eliminates multi-track routing collisions completely.
 */
class AaAudioMixer(
    private val maxBufferedSeconds: Int = 6,
) {
    companion object {
        internal const val DUCKED_GAIN = 0.25f
        private const val RAMP_SAMPLES = 960 // ~10 ms smooth ramp at 48 kHz stereo
        private const val RAMP_STEP = 1.0f / RAMP_SAMPLES
    }

    private val lock = Any()
    private var ring: ShortArray? = null
    private var readPos = 0
    private var writePos = 0
    private var bufferedSamples = 0
    private var duckRemainingSamples = 0
    private var currentGain = 1.0f
    private var guidanceStreamOpen = false
    private var hasLastGuidanceSample = false
    private var lastGuidanceSample = 0
    private var hasLastSystemSample = false
    private var lastSystemSample = 0

    private fun ensureRing(dstRate: Int, dstChannels: Int): ShortArray {
        val needed = (dstRate.coerceAtLeast(8000) * dstChannels.coerceIn(1, 2) * maxBufferedSeconds)
            .coerceAtLeast(16_384)
        val existing = ring
        if (existing != null && existing.size == needed) return existing
        val created = ShortArray(needed)
        ring = created
        readPos = 0
        writePos = 0
        bufferedSamples = 0
        duckRemainingSamples = 0
        return created
    }

    fun onOverlayStart(isGuidance: Boolean) = synchronized(lock) {
        if (isGuidance) {
            guidanceStreamOpen = true
            hasLastGuidanceSample = false
            lastGuidanceSample = 0
        } else {
            hasLastSystemSample = false
            lastSystemSample = 0
        }
    }

    fun onOverlayStop(isGuidance: Boolean) = synchronized(lock) {
        if (isGuidance) {
            guidanceStreamOpen = false
            hasLastGuidanceSample = false
            lastGuidanceSample = 0
        } else {
            hasLastSystemSample = false
            lastSystemSample = 0
        }
    }

    fun isGuidanceOpen(): Boolean = synchronized(lock) { guidanceStreamOpen }

    fun hasBufferedAudio(): Boolean = synchronized(lock) { bufferedSamples > 0 }

    fun reset() = synchronized(lock) {
        readPos = 0
        writePos = 0
        bufferedSamples = 0
        duckRemainingSamples = 0
        currentGain = 1.0f
        guidanceStreamOpen = false
        hasLastGuidanceSample = false
        lastGuidanceSample = 0
        hasLastSystemSample = false
        lastSystemSample = 0
    }

    /**
     * Upsamples 16-bit LE mono PCM from [srcRate] (typically 16 kHz) to [dstRate] / [dstChannels]
     * (typically 48 kHz stereo) using linear interpolation and appends it to the overlay ring.
     */
    fun appendMonoPcm(
        pcm16Le: ByteArray,
        srcRate: Int,
        dstRate: Int,
        dstChannels: Int,
        isGuidance: Boolean,
    ) {
        val sampleCount = pcm16Le.size / 2
        if (sampleCount <= 0 || srcRate <= 0 || dstRate <= 0) return
        val channels = dstChannels.coerceIn(1, 2)
        synchronized(lock) {
            val buf = ensureRing(dstRate, channels)
            val prevSample = if (isGuidance) {
                if (hasLastGuidanceSample) lastGuidanceSample else readLe16(pcm16Le, 0)
            } else {
                if (hasLastSystemSample) lastSystemSample else readLe16(pcm16Le, 0)
            }

            if (dstRate == srcRate * 3) {
                // Fast exact 3x linear interpolation (16 kHz -> 48 kHz).
                var prev = prevSample
                for (i in 0 until sampleCount) {
                    val cur = readLe16(pcm16Le, i * 2)
                    val s0 = (prev * 2 + cur) / 3
                    val s1 = (prev + cur * 2) / 3
                    val s2 = cur
                    pushFrame(buf, s0, channels)
                    pushFrame(buf, s1, channels)
                    pushFrame(buf, s2, channels)
                    prev = cur
                }
                if (isGuidance) {
                    lastGuidanceSample = prev
                    hasLastGuidanceSample = true
                } else {
                    lastSystemSample = prev
                    hasLastSystemSample = true
                }
            } else {
                // General linear resampler for any non-3x output format (e.g. 44.1 kHz).
                val outFrames = ((sampleCount.toLong() * dstRate) / srcRate).toInt().coerceAtLeast(1)
                val step = sampleCount.toDouble() / outFrames.toDouble()
                for (o in 0 until outFrames) {
                    val pos = o * step
                    val idx = pos.toInt()
                    val frac = pos - idx
                    val a = if (idx == 0) prevSample else readLe16(pcm16Le, (idx - 1) * 2)
                    val b = readLe16(pcm16Le, idx.coerceAtMost(sampleCount - 1) * 2)
                    val interpolated = (a + (b - a) * frac).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    pushFrame(buf, interpolated, channels)
                }
                val tail = readLe16(pcm16Le, (sampleCount - 1) * 2)
                if (isGuidance) {
                    lastGuidanceSample = tail
                    hasLastGuidanceSample = true
                } else {
                    lastSystemSample = tail
                    hasLastSystemSample = true
                }
            }

            if (isGuidance) {
                duckRemainingSamples = bufferedSamples
            }
        }
    }

    /**
     * Mixes queued guidance/system PCM into [mediaPcm16Le] in place with smooth ducking.
     * Fast-paths with zero work when no overlay is queued and gain is already 1.0.
     */
    fun mixIntoMediaPcm(mediaPcm16Le: ByteArray) {
        val totalSamples = mediaPcm16Le.size / 2
        if (totalSamples <= 0) return
        synchronized(lock) {
            if (bufferedSamples == 0 && !guidanceStreamOpen && currentGain >= 0.999f) {
                currentGain = 1.0f
                return
            }
            val buf = ring
            for (s in 0 until totalSamples) {
                val shouldDuck = guidanceStreamOpen || duckRemainingSamples > 0
                val targetGain = if (shouldDuck) DUCKED_GAIN else 1.0f
                currentGain = when {
                    currentGain > targetGain -> (currentGain - RAMP_STEP).coerceAtLeast(targetGain)
                    currentGain < targetGain -> (currentGain + RAMP_STEP).coerceAtMost(targetGain)
                    else -> targetGain
                }

                val byteIdx = s * 2
                val musicSample = readLe16(mediaPcm16Le, byteIdx)
                val overlaySample = if (buf != null && bufferedSamples > 0) {
                    val v = buf[readPos].toInt()
                    readPos = (readPos + 1) % buf.size
                    bufferedSamples--
                    if (duckRemainingSamples > 0) duckRemainingSamples--
                    v
                } else {
                    0
                }

                val mixed = ((musicSample * currentGain).roundToInt() + overlaySample)
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                mediaPcm16Le[byteIdx] = (mixed and 0xFF).toByte()
                mediaPcm16Le[byteIdx + 1] = ((mixed shr 8) and 0xFF).toByte()
            }
        }
    }

    /**
     * Drains up to [maxBytes] (aligned to 2 bytes) of queued upsampled overlay PCM for direct
     * playback when music is paused/stopped. Returns null if nothing is queued.
     */
    fun drainOverlayPcm(maxBytes: Int = 32_768): ByteArray? = synchronized(lock) {
        val buf = ring
        if (buf == null || bufferedSamples <= 0) return null
        val samplesToDrain = minOf(bufferedSamples, (maxBytes / 2).coerceAtLeast(1))
        val out = ByteArray(samplesToDrain * 2)
        for (i in 0 until samplesToDrain) {
            val sample = buf[readPos].toInt()
            readPos = (readPos + 1) % buf.size
            bufferedSamples--
            if (duckRemainingSamples > 0) duckRemainingSamples--
            out[i * 2] = (sample and 0xFF).toByte()
            out[i * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
        }
        out
    }

    private fun pushFrame(buf: ShortArray, sample: Int, channels: Int) {
        val clamped = sample.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        repeat(channels) {
            if (bufferedSamples == buf.size) {
                // Ring full: drop oldest sample so we never block or OOM.
                readPos = (readPos + 1) % buf.size
                bufferedSamples--
                if (duckRemainingSamples > 0) duckRemainingSamples--
            }
            buf[writePos] = clamped
            writePos = (writePos + 1) % buf.size
            bufferedSamples++
        }
    }

    private fun readLe16(bytes: ByteArray, offset: Int): Int {
        val lo = bytes[offset].toInt() and 0xFF
        val hi = bytes[offset + 1].toInt() shl 8
        return hi or lo
    }
}
