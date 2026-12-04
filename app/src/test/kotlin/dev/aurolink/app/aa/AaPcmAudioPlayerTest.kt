package dev.aurolink.app.aa

import android.media.AudioAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AaPcmAudioPlayerTest {

    @Test
    fun `guidance playback active callback fires once on start and resets on pause and stop`() {
        val transitions = mutableListOf<Boolean>()
        val player = AaPcmAudioPlayer(
            context = RuntimeEnvironment.getApplication(),
            sampleRate = 16_000,
            channelCount = 1,
            usage = AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
            contentType = AudioAttributes.CONTENT_TYPE_SPEECH,
            preview = true,
            onPlaybackActiveChanged = { transitions += it },
        )

        player.onStreamStart()
        player.onStreamStart()
        player.pauseAndReset()
        player.pauseAndReset()
        player.onStreamStart()
        player.stop()
        player.stop()

        assertEquals(listOf(true, false, true, false), transitions)
    }

    @Test
    fun `failed guidance track creation never activates ducking`() {
        val transitions = mutableListOf<Boolean>()
        val player = AaPcmAudioPlayer(
            context = RuntimeEnvironment.getApplication(),
            usage = AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
            contentType = AudioAttributes.CONTENT_TYPE_SPEECH,
            preview = true,
            onPlaybackActiveChanged = { transitions += it },
        )
        try {
            org.mockito.Mockito.mockConstruction(android.media.AudioTrack.Builder::class.java).use {
                player.onStreamStart()
            }

            assertTrue(transitions.none { it })
        } finally {
            player.stop()
        }
    }

    @Test
    fun `dead PCM track is released and recreated on the next input`() {
        val player = AaPcmAudioPlayer(
            RuntimeEnvironment.getApplication(),
            usage = AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
            contentType = AudioAttributes.CONTENT_TYPE_SPEECH,
            preview = true,
        )
        val track = org.mockito.Mockito.mock(android.media.AudioTrack::class.java)
        AaPcmAudioPlayer::class.java.getDeclaredField("track").apply {
            isAccessible = true
            set(player, track)
        }
        AaPcmAudioPlayer::class.java.getDeclaredField("trackStarted").apply {
            isAccessible = true
            setBoolean(player, true)
        }
        org.mockito.Mockito.`when`(
            track.write(
                org.mockito.ArgumentMatchers.any(ByteArray::class.java),
                org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt(),
            ),
        ).thenReturn(android.media.AudioTrack.ERROR_DEAD_OBJECT)
        try {
            player.feed(byteArrayOf(1, 2))

            org.mockito.Mockito.verify(track).release()
        } finally {
            player.stop()
        }
    }

    @Test
    fun `media audio player gain scales cleanly between normal and ducked states`() {
        assertEquals(0.25f, AaAudioPlayer.gainForDucked(true), 0.001f)
        assertEquals(1.0f, AaAudioPlayer.gainForDucked(false), 0.001f)
    }

    @Test
    fun `stop unblocks a feed call stuck inside blocking AudioTrack write`() {
        val player = AaPcmAudioPlayer(
            RuntimeEnvironment.getApplication(),
            usage = AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
            contentType = AudioAttributes.CONTENT_TYPE_SPEECH,
            preview = true,
        )
        val track = org.mockito.Mockito.mock(android.media.AudioTrack::class.java)
        AaPcmAudioPlayer::class.java.getDeclaredField("track").apply {
            isAccessible = true
            set(player, track)
        }
        AaPcmAudioPlayer::class.java.getDeclaredField("trackStarted").apply {
            isAccessible = true
            setBoolean(player, true)
        }

        val writeEntered = java.util.concurrent.CountDownLatch(1)
        val writeUnblocked = java.util.concurrent.CountDownLatch(1)
        org.mockito.Mockito.doAnswer {
            writeUnblocked.countDown()
            null
        }.`when`(track).pause()
        org.mockito.Mockito.doAnswer {
            writeUnblocked.countDown()
            null
        }.`when`(track).stop()
        org.mockito.Mockito.`when`(
            track.write(
                org.mockito.ArgumentMatchers.any(ByteArray::class.java),
                org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt(),
            ),
        ).thenAnswer {
            writeEntered.countDown()
            writeUnblocked.await(3, java.util.concurrent.TimeUnit.SECONDS)
            0
        }

        val feedThread = Thread { player.feed(byteArrayOf(1, 2, 3, 4)) }.apply { isDaemon = true; start() }
        assertTrue("feed should enter blocking write()", writeEntered.await(1, java.util.concurrent.TimeUnit.SECONDS))

        val stopDone = java.util.concurrent.CountDownLatch(1)
        val stopThread = Thread {
            player.stop()
            stopDone.countDown()
        }.apply { isDaemon = true; start() }

        val stoppedCleanly = stopDone.await(1, java.util.concurrent.TimeUnit.SECONDS)
        writeUnblocked.countDown()
        feedThread.join(1_000)
        stopThread.join(1_000)

        assertTrue("stop() deadlocked waiting for blocking AudioTrack.write()", stoppedCleanly)
        org.mockito.Mockito.verify(track).release()
    }
}
