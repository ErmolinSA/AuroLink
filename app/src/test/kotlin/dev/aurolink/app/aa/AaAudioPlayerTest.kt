package dev.aurolink.app.aa

import android.media.MediaCodec
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AaAudioPlayerTest {

    @Test
    fun `media stop flushes pending AAC decoder frames`() {
        val player = AaAudioPlayer(RuntimeEnvironment.getApplication(), 48_000, 2)
        val codec = mock(MediaCodec::class.java)
        AaAudioPlayer::class.java.getDeclaredField("codec").apply {
            isAccessible = true
            set(player, codec)
        }
        try {
            player.pauseAndReset()

            verify(codec).flush()
        } finally {
            player.stop()
        }
    }

    @Test
    fun `dead audio track is released so playback can recover`() {
        val player = AaAudioPlayer(RuntimeEnvironment.getApplication(), 48_000, 2)
        val codec = mock(MediaCodec::class.java)
        val track = org.mockito.Mockito.mock(android.media.AudioTrack::class.java)
        AaAudioPlayer::class.java.getDeclaredField("codec").apply {
            isAccessible = true
            set(player, codec)
        }
        AaAudioPlayer::class.java.getDeclaredField("track").apply {
            isAccessible = true
            set(player, track)
        }
        player.javaClass.getDeclaredField("trackStarted").apply {
            isAccessible = true
            setBoolean(player, true)
        }
        org.mockito.Mockito.`when`(codec.dequeueInputBuffer(org.mockito.ArgumentMatchers.anyLong()))
            .thenReturn(-1)
        var outputCalls = 0
        org.mockito.Mockito.`when`(
            codec.dequeueOutputBuffer(
                org.mockito.ArgumentMatchers.any(MediaCodec.BufferInfo::class.java),
                org.mockito.ArgumentMatchers.anyLong(),
            ),
        ).thenAnswer { invocation ->
            if (outputCalls++ == 0) {
                invocation.getArgument<MediaCodec.BufferInfo>(0).apply {
                    offset = 0
                    size = 4
                }
                0
            } else {
                -1
            }
        }
        org.mockito.Mockito.`when`(codec.getOutputBuffer(0))
            .thenReturn(java.nio.ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4)))
        org.mockito.Mockito.`when`(
            track.write(
                org.mockito.ArgumentMatchers.any(ByteArray::class.java),
                org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt(),
            ),
        ).thenReturn(android.media.AudioTrack.ERROR_DEAD_OBJECT)
        try {
            player.feed(byteArrayOf(1))

            verify(track).release()
        } finally {
            player.stop()
        }
    }

    @Test
    fun `drains pending outputs and retries input buffer instead of dropping AAC frame`() {
        val player = AaAudioPlayer(RuntimeEnvironment.getApplication(), 48_000, 2)
        val codec = mock(MediaCodec::class.java)
        val track = mock(android.media.AudioTrack::class.java)
        AaAudioPlayer::class.java.getDeclaredField("codec").apply { isAccessible = true; set(player, codec) }
        AaAudioPlayer::class.java.getDeclaredField("track").apply { isAccessible = true; set(player, track) }
        AaAudioPlayer::class.java.getDeclaredField("trackStarted").apply { isAccessible = true; setBoolean(player, true) }

        var inputAttempts = 0
        org.mockito.Mockito.`when`(codec.dequeueInputBuffer(org.mockito.ArgumentMatchers.anyLong()))
            .thenAnswer { if (inputAttempts++ == 0) -1 else 3 }
        val inputBuf = java.nio.ByteBuffer.allocate(32)
        org.mockito.Mockito.`when`(codec.getInputBuffer(3)).thenReturn(inputBuf)

        var outputCalls = 0
        org.mockito.Mockito.`when`(
            codec.dequeueOutputBuffer(
                org.mockito.ArgumentMatchers.any(MediaCodec.BufferInfo::class.java),
                org.mockito.ArgumentMatchers.anyLong(),
            ),
        ).thenAnswer { invocation ->
            if (outputCalls++ == 0) {
                invocation.getArgument<MediaCodec.BufferInfo>(0).apply { offset = 0; size = 4 }
                0
            } else {
                -1
            }
        }
        org.mockito.Mockito.`when`(codec.getOutputBuffer(0))
            .thenReturn(java.nio.ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4)))
        org.mockito.Mockito.`when`(
            track.write(
                org.mockito.ArgumentMatchers.any(ByteArray::class.java),
                org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt(),
            ),
        ).thenReturn(4)

        try {
            player.feed(byteArrayOf(0x11, 0x22, 0x33))

            verify(codec).queueInputBuffer(3, 0, 3, 0, 0)
        } finally {
            player.stop()
        }
    }

    @Test
    fun `underrun mid-playback pauses track and rebuilds prebuffer cushion`() {
        val player = AaAudioPlayer(RuntimeEnvironment.getApplication(), 48_000, 2)
        val codec = mock(MediaCodec::class.java)
        val track = mock(android.media.AudioTrack::class.java)
        AaAudioPlayer::class.java.getDeclaredField("codec").apply { isAccessible = true; set(player, codec) }
        AaAudioPlayer::class.java.getDeclaredField("track").apply { isAccessible = true; set(player, track) }
        AaAudioPlayer::class.java.getDeclaredField("trackStarted").apply { isAccessible = true; setBoolean(player, true) }
        AaAudioPlayer::class.java.getDeclaredField("prebufferTargetBytes").apply { isAccessible = true; setInt(player, 100) }

        org.mockito.Mockito.`when`(codec.dequeueInputBuffer(org.mockito.ArgumentMatchers.anyLong())).thenReturn(0)
        org.mockito.Mockito.`when`(codec.getInputBuffer(0)).thenReturn(java.nio.ByteBuffer.allocate(16))
        var outputCalls = 0
        org.mockito.Mockito.`when`(
            codec.dequeueOutputBuffer(
                org.mockito.ArgumentMatchers.any(MediaCodec.BufferInfo::class.java),
                org.mockito.ArgumentMatchers.anyLong(),
            ),
        ).thenAnswer { invocation ->
            if (outputCalls++ == 0) {
                invocation.getArgument<MediaCodec.BufferInfo>(0).apply { offset = 0; size = 4 }
                0
            } else {
                -1
            }
        }
        org.mockito.Mockito.`when`(codec.getOutputBuffer(0))
            .thenReturn(java.nio.ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4)))
        org.mockito.Mockito.`when`(track.underrunCount).thenReturn(1)

        try {
            player.feed(byteArrayOf(0x55))

            verify(track).pause()
            val started = AaAudioPlayer::class.java.getDeclaredField("trackStarted").apply { isAccessible = true }.getBoolean(player)
            org.junit.Assert.assertFalse("Track should pause to rebuild prebuffer cushion after underrun", started)
        } finally {
            player.stop()
        }
    }

    @Test
    fun `guidance overlay while music is streaming never stops or recreates AudioTrack`() {
        val player = AaAudioPlayer(RuntimeEnvironment.getApplication(), 48_000, 2)
        val track = mock(android.media.AudioTrack::class.java)
        AaAudioPlayer::class.java.getDeclaredField("track").apply { isAccessible = true; set(player, track) }
        AaAudioPlayer::class.java.getDeclaredField("trackStarted").apply { isAccessible = true; setBoolean(player, true) }
        try {
            player.onMediaStart()
            player.onOverlayStart(isGuidance = true)
            player.feedOverlayPcm(byteArrayOf(0x10, 0x05, 0x20, 0x05), srcSampleRate = 16_000, isGuidance = true)
            player.onOverlayStop(isGuidance = true)

            org.mockito.Mockito.verify(track, org.mockito.Mockito.never()).stop()
            org.mockito.Mockito.verify(track, org.mockito.Mockito.never()).pause()
            org.mockito.Mockito.verify(track, org.mockito.Mockito.never()).release()
        } finally {
            player.stop()
        }
    }
}
