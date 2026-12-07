package dev.aurolink.app.aa

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AaSessionProbeEnhancementsTest {

    @Test
    fun `buildKeyEventReport encodes InputReport field 4 KeyEvent per aasdk proto`() {
        val bytes = AaSessionProbe.buildKeyEventReport(
            keyCode = KeyEvent.KEYCODE_BACK,
            down = true,
            timestampUs = 987_654L,
        )
        val report = AaProtobuf.parse(bytes)
        assertEquals(987_654L, report.first { it.number == 1 }.varint)

        val keyEvent = AaProtobuf.parse(report.first { it.number == 4 }.bytes!!)
        val key = AaProtobuf.parse(keyEvent.first { it.number == 1 }.bytes!!)
        assertEquals(KeyEvent.KEYCODE_BACK.toLong(), key.first { it.number == 1 }.varint)
        assertEquals(1L, key.first { it.number == 2 }.varint) // down = true
        assertEquals(0L, key.first { it.number == 3 }.varint) // metastate = 0
        assertEquals(0L, key.first { it.number == 4 }.varint) // longpress = false
    }

    @Test
    fun `buildBluetoothPairingResponse encodes STATUS_SUCCESS and already_paired=true`() {
        val fields = AaProtobuf.parse(AaSessionProbe.buildBluetoothPairingResponse())
        assertEquals(0L, fields.first { it.number == 1 }.varint)
        assertEquals(1L, fields.first { it.number == 2 }.varint)
    }

    @Test
    fun `Bluetooth pairing response can report that bonding is still required`() {
        val method = AaSessionProbe.Companion::class.java.declaredMethods.singleOrNull {
            it.name.startsWith("buildBluetoothPairingResponse") && it.parameterCount == 1
        }
        assertNotNull("Pairing response must reflect actual bonded state", method)
        method!!.isAccessible = true

        val bytes = method.invoke(AaSessionProbe.Companion, false) as ByteArray
        val fields = AaProtobuf.parse(bytes)
        assertEquals(0L, fields.first { it.number == 1 }.varint)
        assertEquals(0L, fields.first { it.number == 2 }.varint)
    }

    @Test
    fun `phone-direct PCM system audio is played instead of discarded`() {
        val probe = AaSessionProbe(RuntimeEnvironment.getApplication())
        val player = org.mockito.Mockito.mock(AaPcmAudioPlayer::class.java)
        AaSessionProbe::class.java.getDeclaredField("systemPlayer").apply {
            isAccessible = true
            set(probe, player)
        }
        val method = AaSessionProbe::class.java.declaredMethods.singleOrNull {
            it.name == "playPhoneDirectPcm" && it.parameterCount == 2
        }
        assertNotNull("PHONE_DIRECT needs an actual PCM playback path", method)
        method!!.isAccessible = true
        val pcm = byteArrayOf(1, 2, 3, 4)
        val completed = CountDownLatch(1)
        val completion: () -> Unit = { completed.countDown() }

        method.invoke(probe, pcm, completion)

        org.mockito.Mockito.verify(player, org.mockito.Mockito.timeout(1_000)).feed(pcm)
        assertTrue(completed.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun `attachRawVideoSink replays cached config and IDR atomically and clears decoded videoSink`() {
        val probe = AaSessionProbe(RuntimeEnvironment.getApplication())
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E)
        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte())
        AaSessionProbe::class.java.getDeclaredField("cachedCodecConfig").apply {
            isAccessible = true
            set(probe, sps)
        }
        AaSessionProbe::class.java.getDeclaredField("cachedKeyframe").apply {
            isAccessible = true
            set(probe, idr)
        }
        probe.videoSink = { _, _ -> }

        val received = mutableListOf<Triple<Boolean, ByteArray, Boolean>>()
        val latch = CountDownLatch(2)
        probe.attachRawVideoSink { isConfig, nal, isKey ->
            received += Triple(isConfig, nal, isKey)
            latch.countDown()
        }

        assertTrue("Expected cached SPS/PPS and IDR replay", latch.await(2, TimeUnit.SECONDS))
        assertNull("Decoder videoSink should be cleared when rawVideoSink is attached", probe.videoSink)
        assertEquals(2, received.size)
        assertEquals(true, received[0].first)
        assertEquals(false, received[0].third)
        assertEquals(sps.toList(), received[0].second.toList())
        assertEquals(false, received[1].first)
        assertEquals(true, received[1].third)
        assertEquals(idr.toList(), received[1].second.toList())

        probe.detachVideoSinks()
        assertNull(probe.rawVideoSink)
        assertNull(probe.videoSink)
    }

    @Test
    fun `media acknowledgement waits for queued work to finish`() {
        val probe = AaSessionProbe(RuntimeEnvironment.getApplication())
        val method = AaSessionProbe::class.java.declaredMethods.singleOrNull {
            it.name == "executeSafe" && it.parameterCount == 3
        }
        assertNotNull("Media work needs a completion callback for AV ACK", method)
        method!!.isAccessible = true
        val executor = Executors.newSingleThreadExecutor()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val acknowledged = CountDownLatch(1)
        val work: () -> Unit = {
            started.countDown()
            release.await()
        }
        val ack: () -> Unit = { acknowledged.countDown() }
        try {
            assertTrue(method.invoke(probe, executor, ack, work) as Boolean)
            assertTrue(started.await(2, TimeUnit.SECONDS))
            assertEquals("ACK must not overtake blocked media work", 1L, acknowledged.count)
            release.countDown()
            assertTrue("ACK should follow completed media work", acknowledged.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `new video codec config invalidates the previous cached keyframe`() {
        val probe = AaSessionProbe(RuntimeEnvironment.getApplication())
        val method = AaSessionProbe::class.java.declaredMethods.singleOrNull {
            it.name == "cacheVideoCodecConfig" && it.parameterCount == 1
        }
        assertNotNull("Codec config updates need to invalidate the old IDR", method)
        method!!.isAccessible = true
        val oldIdr = byteArrayOf(0, 0, 0, 1, 0x65, 1)
        val newConfig = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x2a)
        AaSessionProbe::class.java.getDeclaredField("cachedKeyframe").apply {
            isAccessible = true
            set(probe, oldIdr)
        }

        method.invoke(probe, newConfig)

        val cachedConfig = AaSessionProbe::class.java.getDeclaredField("cachedCodecConfig")
            .apply { isAccessible = true }.get(probe) as ByteArray
        val cachedKeyframe = AaSessionProbe::class.java.getDeclaredField("cachedKeyframe")
            .apply { isAccessible = true }.get(probe)
        assertEquals(newConfig.toList(), cachedConfig.toList())
        assertNull(cachedKeyframe)
    }

    @Test
    fun `microphone channel uses MEDIA_CONFIG for setup and MICROPHONE_RESPONSE with session id`() {
        assertEquals(
            AaFraming.MSG_MEDIA_CONFIG,
            AaSessionProbe.setupResponseMessageId(AaServiceDiscovery.CHANNEL_MEDIA_SOURCE_MICROPHONE),
        )
        assertEquals(
            AaFraming.MSG_MEDIA_CONFIG,
            AaSessionProbe.setupResponseMessageId(AaServiceDiscovery.CHANNEL_MEDIA_SINK_VIDEO),
        )
        assertEquals(
            AaFraming.MSG_MEDIA_MICROPHONE_RESPONSE,
            AaSessionProbe.microphoneResponseMessageId(),
        )
        assertEquals(32774, AaFraming.MSG_MEDIA_MICROPHONE_RESPONSE)

        val response = AaProtobuf.parse(AaSessionProbe.buildMicrophoneResponse(status = 0, sessionId = 3))
        assertEquals(0L, response.first { it.number == 1 }.varint)
        assertEquals(3L, response.first { it.number == 2 }.varint)
    }

    @Test
    fun `cold-start GOP cache replays SPS PPS plus IDR and subsequent P-frames without gaps`() {
        val probe = AaSessionProbe(RuntimeEnvironment.getApplication())
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x2A)
        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x01)
        val p1 = byteArrayOf(0, 0, 0, 1, 0x41, 0x02)
        val p2 = byteArrayOf(0, 0, 0, 1, 0x41, 0x03)

        probe.recordVideoCodecConfigForTest(sps)
        probe.recordVideoFrameForTest(100L, idr, isKey = true)
        probe.recordVideoFrameForTest(133L, p1, isKey = false)
        probe.recordVideoFrameForTest(166L, p2, isKey = false)

        val replayed = mutableListOf<Triple<Boolean, ByteArray, Boolean>>()
        val latch = CountDownLatch(4)
        probe.replayCachedRawVideoTo { isConfig, nal, isKey ->
            replayed += Triple(isConfig, nal, isKey)
            latch.countDown()
        }

        assertTrue("Expected full gap-free GOP replay (config + IDR + 2 P-frames)", latch.await(2, TimeUnit.SECONDS))
        assertEquals(4, replayed.size)
        assertEquals(true, replayed[0].first)
        assertEquals(sps.toList(), replayed[0].second.toList())
        assertEquals(true, replayed[1].third)
        assertEquals(idr.toList(), replayed[1].second.toList())
        assertEquals(false, replayed[2].third)
        assertEquals(p1.toList(), replayed[2].second.toList())
        assertEquals(false, replayed[3].third)
        assertEquals(p2.toList(), replayed[3].second.toList())
    }

    @Test
    fun `overflowed GOP invalidates stale IDR so attachVideoSink never replays mismatched reference frame`() {
        val probe = AaSessionProbe(RuntimeEnvironment.getApplication())
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x2A)
        val staleIdr = byteArrayOf(0, 0, 0, 1, 0x65, 0x10)
        val pFrame = byteArrayOf(0, 0, 0, 1, 0x41, 0x20)

        probe.recordVideoCodecConfigForTest(sps)
        probe.recordVideoFrameForTest(100L, staleIdr, isKey = true)
        repeat(AaSessionProbe.MAX_CACHED_GOP_FRAMES + 5) { idx ->
            probe.recordVideoFrameForTest(133L + idx * 16L, pFrame, isKey = false)
        }

        val received = mutableListOf<Pair<Long, ByteArray>>()
        val configLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(1)
        probe.attachVideoSink { ts, nal ->
            received += ts to nal
            configLatch.countDown()
        }
        // Drain mediaExecutor with a second task so any unexpected extra frames would already be delivered.
        probe.replayCachedRawVideoTo { _, _, _ -> }
        val drain = AaSessionProbe::class.java.getDeclaredField("mediaExecutor")
            .apply { isAccessible = true }.get(probe) as java.util.concurrent.ExecutorService
        drain.execute { doneLatch.countDown() }

        assertTrue(configLatch.await(2, TimeUnit.SECONDS))
        assertTrue(doneLatch.await(2, TimeUnit.SECONDS))
        assertEquals("Only SPS/PPS must be replayed once the cached GOP has overflowed", 1, received.size)
        assertEquals(sps.toList(), received[0].second.toList())
    }

    @Test
    fun `setVideoFocus sends unsolicited NATIVE and PROJECTED notifications on video channel`() {
        val probe = AaSessionProbe(RuntimeEnvironment.getApplication())
        val channel = org.mockito.Mockito.mock(AaTlsChannel::class.java)
        AaSessionProbe::class.java.getDeclaredField("activeChannel").apply {
            isAccessible = true
            set(probe, channel)
        }

        val sentPayloads = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
        val latch = CountDownLatch(2)
        org.mockito.Mockito.doAnswer { inv ->
            sentPayloads += (inv.arguments[2] as ByteArray).copyOf()
            latch.countDown()
            null
        }.`when`(channel).sendChannelSpecific(
            org.mockito.Mockito.eq(AaServiceDiscovery.CHANNEL_MEDIA_SINK_VIDEO),
            org.mockito.Mockito.eq(AaFraming.MSG_MEDIA_VIDEO_FOCUS_NOTIFICATION),
            anyByteArray(),
        )

        probe.setVideoFocus(projected = false)
        probe.setVideoFocus(projected = true)

        assertTrue("Expected NATIVE and PROJECTED focus notifications", latch.await(2, TimeUnit.SECONDS))
        assertEquals(2, sentPayloads.size)
        val nativeFields = AaProtobuf.parse(sentPayloads[0])
        assertEquals(2L, nativeFields.first { it.number == 1 }.varint)
        assertEquals(1L, nativeFields.first { it.number == 2 }.varint) // unsolicited = true
        val projectedFields = AaProtobuf.parse(sentPayloads[1])
        assertEquals(1L, projectedFields.first { it.number == 1 }.varint)
        assertEquals(1L, projectedFields.first { it.number == 2 }.varint) // unsolicited = true
        assertEquals(1, probe.videoFocusMode)
    }

    @Test
    fun `requestKeyFrame cycles NATIVE then PROJECTED when already projected and rate limits repeats`() {
        val probe = AaSessionProbe(RuntimeEnvironment.getApplication())
        val channel = org.mockito.Mockito.mock(AaTlsChannel::class.java)
        AaSessionProbe::class.java.getDeclaredField("activeChannel").apply {
            isAccessible = true
            set(probe, channel)
        }
        AaSessionProbe::class.java.getDeclaredField("running").apply {
            isAccessible = true
            (get(probe) as java.util.concurrent.atomic.AtomicBoolean).set(true)
        }

        val modes = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val latch = CountDownLatch(2)
        org.mockito.Mockito.doAnswer { inv ->
            val fields = AaProtobuf.parse(inv.arguments[2] as ByteArray)
            modes += fields.first { it.number == 1 }.varint
            latch.countDown()
            null
        }.`when`(channel).sendChannelSpecific(
            org.mockito.Mockito.eq(AaServiceDiscovery.CHANNEL_MEDIA_SINK_VIDEO),
            org.mockito.Mockito.eq(AaFraming.MSG_MEDIA_VIDEO_FOCUS_NOTIFICATION),
            anyByteArray(),
        )

        probe.requestKeyFrame()
        // Immediate duplicate call must be rate-limited.
        probe.requestKeyFrame()

        assertTrue("Expected NATIVE -> PROJECTED focus cycle", latch.await(2, TimeUnit.SECONDS))
        assertEquals(listOf(2L, 1L), modes.toList())
    }

    private fun anyByteArray(): ByteArray {
        org.mockito.Mockito.any<ByteArray>()
        return ByteArray(0)
    }
}
