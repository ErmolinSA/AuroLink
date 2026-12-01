package dev.aurolink.app.link

import dev.aurolink.app.diagnostics.DiagnosticLogger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PxcChannelBtTest {

    private fun pxcPacket(cmd: Int, body: ByteArray = ByteArray(0), extra: Int = 0): ByteArray {
        val total = 16 + body.size
        return ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(cmd).putInt(total).putInt(cmd xor total).putInt(extra).put(body).array()
    }

    @Test
    fun `extracts valid Bluetooth MAC from CLIENT_INFO and BT_INFO packets`() {
        val logger = DiagnosticLogger(RuntimeEnvironment.getApplication(), "pxc-bt-test")
        val seen = mutableListOf<String>()
        val pxc = PxcChannel(
            logger = logger,
            onClientInfo = {},
            onBluetoothAddress = { seen += it },
        )
        val stream = FakeStream(localId = 1)
        pxc.onOpen(stream)
        // Open C2P channel
        pxc.onData(stream, pxcPacket(0x10000))
        // Valid MAC in CLIENT_INFO (0x10010)
        pxc.onData(stream, pxcPacket(PxcChannel.CLIENT_INFO, """{"HUName":"Jetour","btAddress":"aa:bb:cc:dd:ee:ff"}""".toByteArray()))
        // Valid MAC in BT_INFO (0x10400)
        pxc.onData(stream, pxcPacket(PxcChannel.BT_INFO, """{"address":"11:22:33:44:55:66"}""".toByteArray()))

        assertEquals(listOf("AA:BB:CC:DD:EE:FF", "11:22:33:44:55:66"), seen)
    }

    @Test
    fun `ignores empty, all-zero, invalid, or malformed Bluetooth MAC payloads`() {
        val logger = DiagnosticLogger(RuntimeEnvironment.getApplication(), "pxc-bt-test")
        val seen = mutableListOf<String>()
        val pxc = PxcChannel(
            logger = logger,
            onClientInfo = {},
            onBluetoothAddress = { seen += it },
        )
        val stream = FakeStream(localId = 2)
        pxc.onOpen(stream)
        pxc.onData(stream, pxcPacket(0x10000))
        pxc.onData(stream, pxcPacket(PxcChannel.CLIENT_INFO, """{"btAddress":""}""".toByteArray()))
        pxc.onData(stream, pxcPacket(PxcChannel.CLIENT_INFO, """{"btAddress":"00:00:00:00:00:00"}""".toByteArray()))
        pxc.onData(stream, pxcPacket(PxcChannel.BT_INFO, """{"address":"not-a-mac"}""".toByteArray()))
        pxc.onData(stream, pxcPacket(PxcChannel.BT_INFO, """{broken json""".toByteArray()))

        assertTrue(seen.isEmpty())
        assertFalse(CarScreenInfo.isValidBluetoothMac("00:00:00:00:00:00"))
        assertFalse(CarScreenInfo.isValidBluetoothMac(""))
        assertTrue(CarScreenInfo.isValidBluetoothMac("AB:CD:EF:01:23:45"))

        CarScreenInfo.updateBluetoothAddress("ab:cd:ef:01:23:45")
        assertEquals("AB:CD:EF:01:23:45", CarScreenInfo.bluetoothAddress)
        CarScreenInfo.updateBluetoothAddress("00:00:00:00:00:00")
        assertEquals("AB:CD:EF:01:23:45", CarScreenInfo.bluetoothAddress)
        CarScreenInfo.clearBluetoothAddress()
        assertNull(CarScreenInfo.bluetoothAddress)
    }

    @Test
    fun `logs full CLIENT_INFO JSON beyond 300 chars without truncating tail fields`() {
        val app = RuntimeEnvironment.getApplication()
        DiagnosticLogger.clearAll(app)
        val logger = DiagnosticLogger(app, "pxc-client-info-full")
        val pxc = PxcChannel(
            logger = logger,
            onClientInfo = {},
        )
        val stream = FakeStream(localId = 3)
        pxc.onOpen(stream)
        pxc.onData(stream, pxcPacket(0x10000))
        val padding = "x".repeat(600)
        val json = """{"HUName":"TestHU","pad":"$padding","wifiDirectSupported":true,"tailMarker":"END_OF_CLIENT_INFO"}"""
        pxc.onData(stream, pxcPacket(PxcChannel.CLIENT_INFO, json.toByteArray()))

        val logged = logger.latestLogFile().readText()
        assertTrue("Expected full CLIENT_INFO tailMarker in log, got: $logged", logged.contains("END_OF_CLIENT_INFO"))
        assertTrue("Expected wifiDirectSupported in log", logged.contains("wifiDirectSupported"))
    }
}
