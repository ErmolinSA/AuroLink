package dev.aurolink.app.link

import dev.aurolink.app.diagnostics.DiagnosticLogger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SocketTransportTest {

    @Test
    fun `isAllowedPeer enforces expected car host strictly even on p2p interfaces`() {
        assertTrue(SocketTransport.isAllowedPeer("p2p-wlan0-0", "192.168.49.1", null))
        assertTrue(SocketTransport.isAllowedPeer("p2p-wlan0-0", "192.168.49.1", "192.168.49.1"))
        assertFalse(SocketTransport.isAllowedPeer("p2p-wlan0-0", "192.168.49.99", "192.168.49.1"))
        assertTrue(SocketTransport.isAllowedPeer("wlan0", "192.168.0.1", "192.168.0.1"))
        assertFalse(SocketTransport.isAllowedPeer("wlan0", "192.168.1.99", "192.168.0.1"))
        assertFalse(SocketTransport.isAllowedPeer("wlan0", "192.168.1.99", null))
        assertFalse(SocketTransport.isAllowedPeer("lo", "127.0.0.1", null, allowLoopbackForTest = false))
        assertTrue(SocketTransport.isAllowedPeer("lo", "127.0.0.1", null, allowLoopbackForTest = true))
    }

    @Test
    fun `start fails and rolls back all sockets when any required port is already in use`() {
        val logger = DiagnosticLogger(RuntimeEnvironment.getApplication(), "test-sock-busy")
        ServerSocket(0).use { occupied ->
            val transport = SocketTransport(
                logger = logger,
                expectedCarHost = "127.0.0.1",
                handlerFor = { null },
                onClosed = {},
                ports = listOf(0, occupied.localPort),
                allowLoopbackForTest = true,
            )
            assertFalse(transport.start())
            assertTrue(transport.boundPorts().isEmpty())
        }
    }

    @Test
    fun `accepts loopback client, dispatches data, and writes replies`() {
        val logger = DiagnosticLogger(RuntimeEnvironment.getApplication(), "test-sock")
        val received = AtomicReference<ByteArray>()
        val openedLatch = CountDownLatch(1)
        val dataLatch = CountDownLatch(1)
        val closedLatch = CountDownLatch(1)

        val transport = SocketTransport(
            logger = logger,
            expectedCarHost = "127.0.0.1",
            handlerFor = { _ ->
                object : AdbTransport.StreamHandler {
                    override fun onOpen(stream: MirrorStream) {
                        openedLatch.countDown()
                    }

                    override fun onData(stream: MirrorStream, data: ByteArray) {
                        received.set(data)
                        stream.write("PONG".toByteArray())
                        dataLatch.countDown()
                    }
                }
            },
            onClosed = { closedLatch.countDown() },
            ports = listOf(0),
            allowLoopbackForTest = true,
        )

        assertTrue(transport.start())
        val port = transport.boundPorts().single()
        try {
            Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 2_000
                client.getOutputStream().write("PING".toByteArray())
                client.getOutputStream().flush()

                assertTrue(openedLatch.await(2, TimeUnit.SECONDS))
                assertTrue(dataLatch.await(2, TimeUnit.SECONDS))
                assertArrayEquals("PING".toByteArray(), received.get())

                val reply = ByteArray(4)
                val n = client.getInputStream().read(reply)
                assertEquals(4, n)
                assertArrayEquals("PONG".toByteArray(), reply)
            }
            assertEquals(1, transport.acceptedConnections)
        } finally {
            transport.stop("test done")
        }
        assertTrue(closedLatch.await(2, TimeUnit.SECONDS))
    }
}
