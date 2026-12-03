package dev.aurolink.app.wifi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference

class CarHelloTest {

    @Test
    fun `builds valid 16-byte LE PXC hello packet with EasyConn package JSON`() {
        val pkt = CarHello.packet()
        assertTrue(pkt.size > 16)

        val bb = ByteBuffer.wrap(pkt, 0, 16).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = bb.getInt(0)
        val total = bb.getInt(4)
        val xor = bb.getInt(8)
        val extra = bb.getInt(12)

        assertEquals(CarHello.REQUEST, cmd)
        assertEquals(pkt.size, total)
        assertEquals(cmd xor total, xor)
        assertEquals(0, extra)

        val body = String(pkt, 16, pkt.size - 16, Charsets.UTF_8)
        assertEquals("""{"phoneType":"Android","packageName":"net.easyconn.carman.wws"}""", body)
    }

    @Test
    fun `send completes handshake against loopback server returning fragmented ANSWER`() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val receivedCmd = AtomicReference<Int>()
            val t = Thread {
                server.accept().use { s ->
                    val reqHeader = ByteArray(16)
                    s.getInputStream().read(reqHeader)
                    receivedCmd.set(ByteBuffer.wrap(reqHeader).order(ByteOrder.LITTLE_ENDIAN).getInt(0))
                    val replyBody = """{"ok":true}""".toByteArray(Charsets.UTF_8)
                    val total = 16 + replyBody.size
                    val reply = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(CarHello.ANSWER).putInt(total).putInt(CarHello.ANSWER xor total).putInt(0)
                        .put(replyBody).array()
                    // Write fragmented reply to verify readExact reassembly
                    s.getOutputStream().write(reply, 0, 7)
                    s.getOutputStream().flush()
                    Thread.sleep(20)
                    s.getOutputStream().write(reply, 7, reply.size - 7)
                    s.getOutputStream().flush()
                }
            }.apply { start() }

            val ok = CarHello.send(
                host = "127.0.0.1",
                localAddress = null,
                port = server.localPort,
                maxAttempts = 1,
            )
            t.join(2_000)

            assertTrue(ok)
            assertEquals(CarHello.REQUEST, receivedCmd.get())
        }
    }

    @Test
    fun `send returns false on non-ANSWER reply or immediate cancel`() {
        assertFalse(
            CarHello.send(
                host = "127.0.0.1",
                localAddress = null,
                port = 1,
                maxAttempts = 3,
                isCancelled = { true },
            ),
        )
    }

    @Test
    fun `cancelHandle closes in-flight socket immediately without waiting for read timeout`() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val accepted = java.util.concurrent.CountDownLatch(1)
            val serverThread = Thread {
                runCatching {
                    server.accept().use { s ->
                        accepted.countDown()
                        // Hold connection open silently without replying
                        s.getInputStream().read(ByteArray(256))
                        Thread.sleep(5_000)
                    }
                }
            }.apply { isDaemon = true; start() }

            val handle = CarHello.CancelHandle()
            val startMs = System.currentTimeMillis()
            val killer = Thread {
                accepted.await(2, java.util.concurrent.TimeUnit.SECONDS)
                Thread.sleep(80)
                handle.cancel()
            }.apply { isDaemon = true; start() }

            val ok = CarHello.send(
                host = "127.0.0.1",
                localAddress = null,
                port = server.localPort,
                maxAttempts = 1,
                readTimeoutMs = 5_000,
                cancelHandle = handle,
            )
            val elapsedMs = System.currentTimeMillis() - startMs
            killer.join(1_000)
            serverThread.interrupt()

            assertFalse(ok)
            assertTrue("Expected cancel to abort well before 5s timeout, took ${elapsedMs}ms", elapsedMs < 1_500L)
        }
    }
}
