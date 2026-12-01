package dev.aurolink.app.aa

import dev.aurolink.app.aa.AaServiceDiscovery.AaResolution
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Headless coverage for the margin-autodetect geometry (claude/roadmap.md's
 * open per-side-vs-total question): this only tests the aspect-ratio math,
 * not which semantics AA actually gives `width_margin`/`height_margin` on
 * the wire -- that part still needs a live car (see AppSettings.aaAutoCrop).
 */
class AaServiceDiscoveryTest {

    @Test
    fun `this car (1920x720, 2point67-to-1) crops height off a 1920x1080 resolution`() {
        val (widthMargin, heightMargin) = AaServiceDiscovery.autoMargin(AaResolution.R1920X1080, carWidth = 1920, carHeight = 720)

        assertEquals(0, widthMargin)
        // desiredHeight = 1920 / (1920/720) = 720 -> margin = 1080 - 720 = 360
        assertEquals(360, heightMargin)
    }

    @Test
    fun `a resolution wider than the car crops width instead`() {
        // Contrived: a car taller for its width than any real AA resolution (aspect 1.0),
        // so a 16:9 resolution is the one that's "too wide" and needs a width crop.
        val (widthMargin, heightMargin) = AaServiceDiscovery.autoMargin(AaResolution.R1280X720, carWidth = 720, carHeight = 720)

        assertEquals(0, heightMargin)
        // desiredWidth = 720 * (720/720) = 720 -> margin = 1280 - 720 = 560
        assertEquals(560, widthMargin)
    }

    @Test
    fun `an exact aspect match needs no crop`() {
        val (widthMargin, heightMargin) = AaServiceDiscovery.autoMargin(AaResolution.R1280X720, carWidth = 1280, carHeight = 720)

        assertEquals(0, widthMargin)
        assertEquals(0, heightMargin)
    }

    @Test
    fun `phone-plays-audio mode declares only a 16 kHz mono system sink, so AA keeps music on the phone`() {
        val response = AaProtobuf.parse(AaServiceDiscovery.build(AaServiceDiscovery.Config(phoneMediaAudio = true)))
        val audioService = response.filter { it.number == 1 }.map { AaProtobuf.parse(it.bytes!!) }
            .first { svc -> svc.first { it.number == 1 }.varint == AaServiceDiscovery.CHANNEL_MEDIA_SINK_MEDIA_AUDIO.toLong() }
        val sink = AaProtobuf.parse(audioService.first { it.number == 3 }.bytes!!)
        val audioConfig = AaProtobuf.parse(sink.first { it.number == 3 }.bytes!!)

        assertEquals(AaServiceDiscovery.AUDIO_STREAM_SYSTEM.toLong(), sink.first { it.number == 2 }.varint)
        assertEquals(16_000L to 1L, audioConfig.first { it.number == 1 }.varint to audioConfig.first { it.number == 3 }.varint)
    }

    @Test
    fun `unknown car dimensions (no car connected yet) means no crop`() {
        val (widthMargin, heightMargin) = AaServiceDiscovery.autoMargin(AaResolution.R1920X1080, carWidth = 0, carHeight = 0)

        assertEquals(0, widthMargin)
        assertEquals(0, heightMargin)
    }

    @Test
    fun `default audio mode advertises media, guidance, and system audio sinks`() {
        val response = AaProtobuf.parse(AaServiceDiscovery.build(AaServiceDiscovery.Config(phoneMediaAudio = false)))
        val services = response.filter { it.number == 1 }.map { AaProtobuf.parse(it.bytes!!) }
        fun audioService(channelId: Int) = services.first { svc -> svc.first { it.number == 1 }.varint == channelId.toLong() }

        val mediaSink = AaProtobuf.parse(audioService(AaServiceDiscovery.CHANNEL_MEDIA_SINK_MEDIA_AUDIO).first { it.number == 3 }.bytes!!)
        val mediaCfg = AaProtobuf.parse(mediaSink.first { it.number == 3 }.bytes!!)
        assertEquals(AaServiceDiscovery.CODEC_AUDIO_AAC_LC.toLong(), mediaSink.first { it.number == 1 }.varint)
        assertEquals(AaServiceDiscovery.AUDIO_STREAM_MEDIA.toLong(), mediaSink.first { it.number == 2 }.varint)
        assertEquals(48_000L to 2L, mediaCfg.first { it.number == 1 }.varint to mediaCfg.first { it.number == 3 }.varint)

        val guidanceSink = AaProtobuf.parse(audioService(AaServiceDiscovery.CHANNEL_MEDIA_SINK_GUIDANCE_AUDIO).first { it.number == 3 }.bytes!!)
        val guidanceCfg = AaProtobuf.parse(guidanceSink.first { it.number == 3 }.bytes!!)
        assertEquals(AaServiceDiscovery.CODEC_AUDIO_PCM.toLong(), guidanceSink.first { it.number == 1 }.varint)
        assertEquals(AaServiceDiscovery.AUDIO_STREAM_GUIDANCE.toLong(), guidanceSink.first { it.number == 2 }.varint)
        assertEquals(16_000L to 1L, guidanceCfg.first { it.number == 1 }.varint to guidanceCfg.first { it.number == 3 }.varint)

        val systemSink = AaProtobuf.parse(audioService(AaServiceDiscovery.CHANNEL_MEDIA_SINK_SYSTEM_AUDIO).first { it.number == 3 }.bytes!!)
        val systemCfg = AaProtobuf.parse(systemSink.first { it.number == 3 }.bytes!!)
        assertEquals(AaServiceDiscovery.CODEC_AUDIO_PCM.toLong(), systemSink.first { it.number == 1 }.varint)
        assertEquals(AaServiceDiscovery.AUDIO_STREAM_SYSTEM.toLong(), systemSink.first { it.number == 2 }.varint)
        assertEquals(16_000L to 1L, systemCfg.first { it.number == 1 }.varint to systemCfg.first { it.number == 3 }.varint)
    }

    @Test
    fun `phone-plays-audio mode omits guidance and system channels 5 and 6`() {
        val response = AaProtobuf.parse(AaServiceDiscovery.build(AaServiceDiscovery.Config(phoneMediaAudio = true)))
        val channelIds = response.filter { it.number == 1 }.map { AaProtobuf.parse(it.bytes!!).first { f -> f.number == 1 }.varint }
        org.junit.Assert.assertFalse(AaServiceDiscovery.CHANNEL_MEDIA_SINK_GUIDANCE_AUDIO.toLong() in channelIds)
        org.junit.Assert.assertFalse(AaServiceDiscovery.CHANNEL_MEDIA_SINK_SYSTEM_AUDIO.toLong() in channelIds)
    }

    @Test
    fun `input source service advertises native car hardware keycodes`() {
        val response = AaProtobuf.parse(AaServiceDiscovery.build(AaServiceDiscovery.Config()))
        val inputSvc = response.filter { it.number == 1 }.map { AaProtobuf.parse(it.bytes!!) }
            .first { svc -> svc.first { it.number == 1 }.varint == AaServiceDiscovery.CHANNEL_INPUT_SOURCE.toLong() }
        val inputSource = AaProtobuf.parse(inputSvc.first { it.number == 4 }.bytes!!)
        val keycodes = inputSource.filter { it.number == 1 }.map { it.varint.toInt() }
        for (expected in listOf(3, 4, 85, 87, 88, 231)) {
            org.junit.Assert.assertTrue("Missing keycode $expected in $keycodes", expected in keycodes)
        }
    }

    @Test
    fun `bluetooth service is advertised only when car Bluetooth MAC is provided`() {
        val withoutBt = AaProtobuf.parse(AaServiceDiscovery.build(AaServiceDiscovery.Config(carBluetoothAddress = null)))
        val withoutIds = withoutBt.filter { it.number == 1 }.map { AaProtobuf.parse(it.bytes!!).first { f -> f.number == 1 }.varint }
        org.junit.Assert.assertFalse(AaServiceDiscovery.CHANNEL_BLUETOOTH.toLong() in withoutIds)

        val withBt = AaProtobuf.parse(AaServiceDiscovery.build(AaServiceDiscovery.Config(carBluetoothAddress = "AA:BB:CC:DD:EE:FF")))
        val btSvc = withBt.filter { it.number == 1 }.map { AaProtobuf.parse(it.bytes!!) }
            .first { svc -> svc.first { it.number == 1 }.varint == AaServiceDiscovery.CHANNEL_BLUETOOTH.toLong() }
        val btBody = AaProtobuf.parse(btSvc.first { it.number == 6 }.bytes!!)
        assertEquals("AA:BB:CC:DD:EE:FF", AaProtobuf.utf8(btBody.first { it.number == 1 }))
        assertEquals(AaServiceDiscovery.PAIRING_METHOD_PIN.toLong(), btBody.first { it.number == 2 }.varint)
    }
}
