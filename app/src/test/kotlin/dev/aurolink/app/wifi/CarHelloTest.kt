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

    @Test
    fun `send does not fall back to unbound default network when localAddress bind fails`() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val accepted = java.util.concurrent.atomic.AtomicInteger(0)
            val serverThread = Thread {
                runCatching {
                    server.soTimeout = 1_000
                    server.accept().use { s ->
                        accepted.incrementAndGet()
                        val replyBody = """{"status":true}""".toByteArray(Charsets.UTF_8)
                        val total = 16 + replyBody.size
                        val reply = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
                            .putInt(CarHello.ANSWER).putInt(total).putInt(CarHello.ANSWER xor total).putInt(0)
                            .put(replyBody).array()
                        s.getOutputStream().write(reply)
                        s.getOutputStream().flush()
                    }
                }
            }.apply { isDaemon = true; start() }

            // Non-local RFC 5737 address triggers BindException when attempting socket.bind(localAddress, 0).
            val unbindableLocal = InetAddress.getByName("203.0.113.1")
            val ok = CarHello.send(
                host = "127.0.0.1",
                localAddress = unbindableLocal,
                port = server.localPort,
                maxAttempts = 1,
                connectTimeoutMs = 500,
            )
            serverThread.join(1_500)

            assertFalse("CarHello must not succeed via unbound fallback when explicit localAddress cannot bind", ok)
            assertEquals("CarHello must not connect over unbound default route", 0, accepted.get())
        }
    }

    @Test
    fun `send retries after Connection reset and EOF until head unit returns ANSWER`() {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            val attemptsSeen = java.util.concurrent.atomic.AtomicInteger(0)
            val serverThread = Thread {
                runCatching {
                    server.soTimeout = 3_000
                    repeat(3) { idx ->
                        server.accept().use { s ->
                            attemptsSeen.incrementAndGet()
                            s.getInputStream().read(ByteArray(256))
                            when (idx) {
                                0 -> {
                                    // Simulate immediate TCP RST ("Connection reset") during early P2P init
                                    s.setSoLinger(true, 0)
                                }
                                1 -> {
                                    // Simulate clean EOF without reply
                                }
                                else -> {
                                    val replyBody = """{"status":true}""".toByteArray(Charsets.UTF_8)
                                    val total = 16 + replyBody.size
                                    val reply = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
                                        .putInt(CarHello.ANSWER).putInt(total).putInt(CarHello.ANSWER xor total).putInt(0)
                                        .put(replyBody).array()
                                    s.getOutputStream().write(reply)
                                    s.getOutputStream().flush()
                                }
                            }
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            val ok = CarHello.send(
                host = "127.0.0.1",
                localAddress = null,
                port = server.localPort,
                maxAttempts = 4,
                retryDelayMs = 20L,
            )
            serverThread.join(3_000)

            assertTrue("Expected CarHello to retry after RST/EOF and succeed on attempt 3", ok)
            assertEquals(3, attemptsSeen.get())
        }
    }

    @Test
    fun `send retries when head unit replies ANSWER with status false`() {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            val attemptsSeen = java.util.concurrent.atomic.AtomicInteger(0)
            val serverThread = Thread {
                runCatching {
                    server.soTimeout = 3_000
                    repeat(2) { idx ->
                        server.accept().use { s ->
                            attemptsSeen.incrementAndGet()
                            s.getInputStream().read(ByteArray(256))
                            val body = if (idx == 0) """{"status":false}""" else """{"status":true}"""
                            val replyBody = body.toByteArray(Charsets.UTF_8)
                            val total = 16 + replyBody.size
                            val reply = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
                                .putInt(CarHello.ANSWER).putInt(total).putInt(CarHello.ANSWER xor total).putInt(0)
                                .put(replyBody).array()
                            s.getOutputStream().write(reply)
                            s.getOutputStream().flush()
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            val ok = CarHello.send(
                host = "127.0.0.1",
                localAddress = null,
                port = server.localPort,
                maxAttempts = 3,
                retryDelayMs = 20L,
            )
            serverThread.join(3_000)

            assertTrue("Expected CarHello to retry after status=false and succeed on attempt 2", ok)
            assertEquals(2, attemptsSeen.get())
        }
    }

    @Test
    fun `send invokes networkBinder before connecting and stops when maxTotalDurationMs expires`() {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            val boundCalls = java.util.concurrent.atomic.AtomicInteger(0)
            val serverThread = Thread {
                runCatching {
                    server.soTimeout = 2_000
                    server.accept().use { s ->
                        s.getInputStream().read(ByteArray(256))
                        val replyBody = """{"status":true}""".toByteArray(Charsets.UTF_8)
                        val total = 16 + replyBody.size
                        val reply = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
                            .putInt(CarHello.ANSWER).putInt(total).putInt(CarHello.ANSWER xor total).putInt(0)
                            .put(replyBody).array()
                        s.getOutputStream().write(reply)
                        s.getOutputStream().flush()
                    }
                }
            }.apply { isDaemon = true; start() }

            val ok = CarHello.send(
                host = "127.0.0.1",
                localAddress = InetAddress.getByName("127.0.0.1"),
                port = server.localPort,
                maxAttempts = 2,
                networkBinder = { socket ->
                    assertFalse("networkBinder must be invoked before socket connects", socket.isConnected)
                    boundCalls.incrementAndGet()
                    true
                },
            )
            serverThread.join(2_000)
            assertTrue(ok)
            assertEquals(1, boundCalls.get())
        }

        // Verify total wall-clock budget stops retries well before 10 * 500ms = 5s.
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val startedMs = System.currentTimeMillis()
        val okExpired = CarHello.send(
            host = "127.0.0.1",
            localAddress = null,
            port = closedPort,
            maxAttempts = 20,
            retryDelayMs = 400L,
            connectTimeoutMs = 200,
            maxTotalDurationMs = 350L,
        )
        val elapsedMs = System.currentTimeMillis() - startedMs
        assertFalse(okExpired)
        assertTrue("Expected CarHello to stop within budget (~350ms), took ${elapsedMs}ms", elapsedMs < 1_500L)
    }
}
