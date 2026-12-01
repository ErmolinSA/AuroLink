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
}
