package dev.aurolink.app.aa

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class AaAudioMixerTest {

    private fun pcm16Le(vararg samples: Int): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val s = samples[i]
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun readSamples(bytes: ByteArray): IntArray =
        IntArray(bytes.size / 2) { i ->
            (bytes[i * 2].toInt() and 0xFF) or (bytes[i * 2 + 1].toInt() shl 8)
        }

    @Test
    fun `upsamples 16kHz mono guidance to 48kHz stereo with exact 3x frame expansion`() {
        val mixer = AaAudioMixer()
        mixer.onOverlayStart(isGuidance = true)
        mixer.appendMonoPcm(
            pcm16Le(3000, 6000, 9000),
            srcRate = 16_000,
            dstRate = 48_000,
            dstChannels = 2,
            isGuidance = true,
        )

        val drained = mixer.drainOverlayPcm()
        assertNotNull(drained)
        val samples = readSamples(drained!!)
        // 3 mono input samples * 3x upsample * 2 stereo channels = 18 samples.
        assertEquals(18, samples.size)
        // Each stereo pair must have identical L/R values.
        for (f in 0 until 9) {
            assertEquals("Stereo L/R mismatch at frame $f", samples[f * 2], samples[f * 2 + 1])
        }
        assertEquals(3000, samples[0])
        assertEquals(9000, samples[16])
        assertNull(mixer.drainOverlayPcm())
    }

    @Test
    fun `mixes guidance into music with smooth ducking and restores full volume after guidance ends`() {
        val mixer = AaAudioMixer()
        mixer.onOverlayStart(isGuidance = true)
        // Queue 400 mono samples at 16 kHz = 1200 stereo frames = 2400 samples at 48 kHz stereo (~25 ms).
        val guidanceInput = IntArray(400) { 4000 }
        mixer.appendMonoPcm(
            pcm16Le(*guidanceInput),
            srcRate = 16_000,
            dstRate = 48_000,
            dstChannels = 2,
            isGuidance = true,
        )

        // Mix into a 2000-sample (~21 ms) music buffer of constant +10000 amplitude.
        val musicDuring = pcm16Le(*IntArray(2000) { 10_000 })
        mixer.mixIntoMediaPcm(musicDuring)
        val duringSamples = readSamples(musicDuring)
        // After ~960 samples ramp, music is ducked to 2500 + 4000 guidance = 6500.
        assertTrue(
            "Expected ducked music + guidance (~6500), got ${duringSamples.last()}",
            abs(duringSamples.last() - 6500) <= 10,
        )

        // Guidance ends; remaining 400 overlay samples drain, then music ramps back up to 10000.
        mixer.onOverlayStop(isGuidance = true)
        val musicAfter = pcm16Le(*IntArray(2400) { 10_000 })
        mixer.mixIntoMediaPcm(musicAfter)
        val afterSamples = readSamples(musicAfter)
        assertEquals(10_000, afterSamples.last())
        assertFalse(mixer.hasBufferedAudio())
    }

    @Test
    fun `system chimes mix without ducking music`() {
        val mixer = AaAudioMixer()
        mixer.onOverlayStart(isGuidance = false)
        mixer.appendMonoPcm(
            pcm16Le(2000, 2000, 2000, 2000),
            srcRate = 16_000,
            dstRate = 48_000,
            dstChannels = 2,
            isGuidance = false,
        )
        val music = pcm16Le(*IntArray(24) { 10_000 })
        mixer.mixIntoMediaPcm(music)
        val mixed = readSamples(music)
        // Music stays at 100% (10000) + 2000 system chime = 12000.
        assertEquals(12_000, mixed[0])
        assertEquals(12_000, mixed.last())
    }

    @Test
    fun `clamps loud mixed peaks cleanly without int16 wraparound`() {
        val mixer = AaAudioMixer()
        mixer.onOverlayStart(isGuidance = false)
        mixer.appendMonoPcm(
            pcm16Le(30_000, -30_000),
            srcRate = 16_000,
            dstRate = 48_000,
            dstChannels = 2,
            isGuidance = false,
        )
        val music = pcm16Le(*IntArray(12) { if (it < 6) 20_000 else -20_000 })
        mixer.mixIntoMediaPcm(music)
        val mixed = readSamples(music)
        assertEquals(Short.MAX_VALUE.toInt(), mixed[0])
        assertEquals(Short.MIN_VALUE.toInt(), mixed.last())
    }
}
