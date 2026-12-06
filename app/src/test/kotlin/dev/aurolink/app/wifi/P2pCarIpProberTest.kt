package dev.aurolink.app.wifi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class P2pCarIpProberTest {

    @Test
    fun `builds same-subnet candidates with preferred host first and excludes local IP`() {
        val candidates = P2pCarIpProber.buildCandidates(
            localHost = "192.168.49.1",
            preferredHost = "192.168.49.41",
        )
        assertEquals("192.168.49.41", candidates.first())
        assertFalse(candidates.contains("192.168.49.1"))
        assertEquals(253, candidates.size)
        assertEquals(253, candidates.distinct().size)
    }

    @Test
    fun `ignores out-of-subnet preferred host`() {
        val candidates = P2pCarIpProber.buildCandidates(
            localHost = "192.168.49.1",
            preferredHost = "10.0.0.41",
        )
        assertFalse(candidates.contains("10.0.0.41"))
        assertTrue(candidates.all { it.startsWith("192.168.49.") })
    }

    @Test
    fun `probes reachable TCP listener on port and reports host immediately`() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val acceptThread = Thread {
            runCatching { server.accept().close() }
        }.apply { isDaemon = true; start() }

        val found = AtomicReference<String?>()
        val latch = CountDownLatch(1)
        val prober = P2pCarIpProber(
            localAddress = InetAddress.getByName("127.0.0.1") as Inet4Address,
            preferredHost = "127.0.0.1",
            port = port,
            logger = null,
            initialDelayMs = 0L,
            fullScanDelayMs = 100L,
            connectTimeoutMs = 300,
            candidatesOverride = listOf("127.0.0.1"),
            onFound = { host ->
                found.set(host)
                latch.countDown()
            },
        )
        try {
            prober.start()
            assertTrue("Expected prober to find live listener", latch.await(3, TimeUnit.SECONDS))
            assertEquals("127.0.0.1", found.get())
        } finally {
            prober.stop()
            runCatching { server.close() }
            acceptThread.join(1_000)
        }
    }

    @Test
    fun `default worker count stays bounded for low-noise fallback scanning`() {
        assertTrue(
            "Expected default fallback worker count <= 12, got ${P2pCarIpProber.DEFAULT_WORKER_COUNT}",
            P2pCarIpProber.DEFAULT_WORKER_COUNT in 4..12,
        )
    }

    @Test
    fun `default initial and full scan delays leave room for mDNS before probing TCP 10930`() {
        assertTrue(
            "Expected initialDelayMs >= 3500ms so mDNS resolves cleanly before raw TCP probe, got ${P2pCarIpProber.DEFAULT_INITIAL_DELAY_MS}",
            P2pCarIpProber.DEFAULT_INITIAL_DELAY_MS >= 3_500L,
        )
        assertTrue(
            "Expected fullScanDelayMs >= 5000ms, got ${P2pCarIpProber.DEFAULT_FULL_SCAN_DELAY_MS}",
            P2pCarIpProber.DEFAULT_FULL_SCAN_DELAY_MS >= 5_000L,
        )
    }
}
