package dev.aurolink.app.diagnostics

import android.content.Context
import dev.aurolink.app.usb.UsbAccessoryConnection
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AdbHandshakeProbeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `readLoop resyncs past valid-magic header with invalid dataLength and still answers CNXN`() {
        val app = RuntimeEnvironment.getApplication()
        val probe = AdbHandshakeProbe(app)

        // 1. Corrupt header with valid magic (cmd xor -1) but absurd dataLength > MAX_ADB_PAYLOAD.
        val wrteCmd = ('W'.code) or ('R'.code shl 8) or ('T'.code shl 16) or ('E'.code shl 24)
        val badHeader = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(wrteCmd)
            .putInt(1)
            .putInt(1)
            .putInt(100_000_000) // > MAX_ADB_PAYLOAD (2 MiB)
            .putInt(0)
            .putInt(wrteCmd xor -1)
            .array()

        // 2. Real valid CNXN message right after the corrupt header.
        val cnxnCmd = ('C'.code) or ('N'.code shl 8) or ('X'.code shl 16) or ('N'.code shl 24)
        val banner = "host::test".toByteArray(Charsets.US_ASCII)
        val validCnxn = ByteBuffer.allocate(24 + banner.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(cnxnCmd)
            .putInt(0x01000000)
            .putInt(4096)
            .putInt(banner.size)
            .putInt(banner.sumOf { it.toInt() and 0xFF })
            .putInt(cnxnCmd xor -1)
            .put(banner)
            .array()

        val wireBytes = badHeader + validCnxn
        val inFile = tmp.newFile("adb-in.bin").apply { writeBytes(wireBytes) }
        val outFile = tmp.newFile("adb-out.bin")
        val conn = mock(UsbAccessoryConnection::class.java)
        FileInputStream(inFile).use { fis ->
            FileOutputStream(outFile).use { fos ->
                `when`(conn.input).thenReturn(fis)
                `when`(conn.output).thenReturn(fos)

                val runningField = AdbHandshakeProbe::class.java.getDeclaredField("running").apply { isAccessible = true }
                (runningField.get(probe) as AtomicBoolean).set(true)

                val readLoopMethod = AdbHandshakeProbe::class.java
                    .getDeclaredMethod("readLoop", UsbAccessoryConnection::class.java)
                    .apply { isAccessible = true }
                readLoopMethod.invoke(probe, conn)
            }
        }

        val sent = outFile.readBytes()
        assertTrue(
            "Expected probe to skip bad-length header and send CNXN reply, got ${sent.size} bytes",
            sent.size >= 24 && ByteBuffer.wrap(sent, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int == cnxnCmd,
        )
    }
}
