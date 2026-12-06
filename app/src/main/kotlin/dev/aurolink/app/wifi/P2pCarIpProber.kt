package dev.aurolink.app.wifi

import dev.aurolink.app.diagnostics.DiagnosticLogger
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Fallback direct-IP finder for a Wi-Fi Direct Group Owner (`192.168.49.1/24`).
 *
 * Every probe socket is explicitly bound to [localAddress] (the `p2p*` interface) so traffic
 * can never leak onto home Wi-Fi or cellular. First tries [preferredHost] (the car's last known
 * P2P DHCP lease on the same `/24`), then scans the remaining hosts on TCP [port] (10930) in
 * bounded parallel batches (~2.7s per full `/24` pass).
 */
class P2pCarIpProber(
    private val localAddress: Inet4Address,
    private val preferredHost: String?,
    private val port: Int = CarHello.PORT,
    private val logger: DiagnosticLogger?,
    private val initialDelayMs: Long = DEFAULT_INITIAL_DELAY_MS,
    private val fullScanDelayMs: Long = DEFAULT_FULL_SCAN_DELAY_MS,
    private val passRetryDelayMs: Long = 1_500L,
    private val maxPasses: Int = 2,
    private val workerCount: Int = DEFAULT_WORKER_COUNT,
    private val connectTimeoutMs: Int = 250,
    private val preferredTimeoutMs: Int = 450,
    private val candidatesOverride: List<String>? = null,
    private val networkBinder: ((Socket) -> Boolean)? = null,
    private val onFound: (String) -> Unit,
) {
    private val stopped = AtomicBoolean(false)
    private val found = AtomicBoolean(false)
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    @Volatile private var coordinatorThread: Thread? = null
    @Volatile private var executor: ExecutorService? = null

    fun start() {
        if (stopped.get()) return
        val localHost = localAddress.hostAddress ?: return
        val candidates = candidatesOverride ?: buildCandidates(localHost, preferredHost)
        if (candidates.isEmpty()) return

        val thread = Thread({
            runProbePlan(localHost, candidates)
        }, "P2pCarIpProber").apply { isDaemon = true }
        coordinatorThread = thread
        thread.start()
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        coordinatorThread?.interrupt()
        coordinatorThread = null
        activeSockets.forEach { runCatching { it.close() } }
        activeSockets.clear()
        executor?.shutdownNow()
        executor = null
    }

    private fun runProbePlan(localHost: String, candidates: List<String>) {
        val startedAt = System.currentTimeMillis()
        if (initialDelayMs > 0 && !sleepInterruptibly(initialDelayMs)) return

        val quickHost = preferredHost?.trim()?.takeIf {
            it.isNotEmpty() && (candidatesOverride != null || (it != localHost && P2pMdnsQuerier.isSameSubnet24(it, localHost)))
        }
        if (quickHost != null && !stopped.get() && !found.get()) {
            logger?.log("P2P IP probe: trying remembered $quickHost:$port via $localHost")
            if (probeOnce(quickHost, preferredTimeoutMs)) {
                deliverFound(quickHost, "remembered")
                return
            }
        }

        val elapsed = System.currentTimeMillis() - startedAt
        val remainingBeforeFullScan = fullScanDelayMs - elapsed
        if (remainingBeforeFullScan > 0 && !sleepInterruptibly(remainingBeforeFullScan)) return

        val pool = Executors.newFixedThreadPool(workerCount.coerceIn(1, 32)) { r ->
            Thread(r, "P2pProbe-worker").apply { isDaemon = true }
        }
        executor = pool
        try {
            for (pass in 1..maxPasses) {
                if (stopped.get() || found.get()) break
                logger?.log("P2P IP probe: scanning ${candidates.size} hosts on :$port via $localHost (pass $pass/$maxPasses)")
                val latch = CountDownLatch(candidates.size)
                for (host in candidates) {
                    if (stopped.get() || found.get()) {
                        latch.countDown()
                        continue
                    }
                    runCatching {
                        pool.execute {
                            try {
                                if (!stopped.get() && !found.get() && probeOnce(host, connectTimeoutMs)) {
                                    deliverFound(host, "subnet-scan pass $pass")
                                }
                            } finally {
                                latch.countDown()
                            }
                        }
                    }.onFailure {
                        latch.countDown()
                    }
                }
                try {
                    latch.await()
                } catch (_: InterruptedException) {
                    break
                }
                if (stopped.get() || found.get()) break
                if (pass < maxPasses && !sleepInterruptibly(passRetryDelayMs)) break
            }
        } finally {
            pool.shutdownNow()
            if (executor === pool) executor = null
        }
    }

    private fun deliverFound(host: String, source: String) {
        if (!found.compareAndSet(false, true)) return
        logger?.log("P2P IP probe: found $host:$port ($source)")
        onFound(host)
        stop()
    }

    private fun probeOnce(host: String, timeoutMs: Int): Boolean {
        if (stopped.get() || found.get()) return false
        val socket = Socket()
        activeSockets.add(socket)
        return try {
            runCatching { networkBinder?.invoke(socket) }
            socket.bind(InetSocketAddress(localAddress, 0))
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            true
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        } finally {
            activeSockets.remove(socket)
            runCatching { socket.close() }
        }
    }

    private fun sleepInterruptibly(delayMs: Long): Boolean {
        if (stopped.get() || found.get()) return false
        return try {
            Thread.sleep(delayMs)
            !stopped.get() && !found.get()
        } catch (_: InterruptedException) {
            false
        }
    }

    companion object {
        const val DEFAULT_WORKER_COUNT = 10
        const val DEFAULT_INITIAL_DELAY_MS = 4_000L
        const val DEFAULT_FULL_SCAN_DELAY_MS = 6_000L

        fun buildCandidates(localHost: String, preferredHost: String? = null): List<String> {
            val octets = P2pMdnsQuerier.parseIpv4(localHost) ?: return emptyList()
            val prefix = "${octets[0]}.${octets[1]}.${octets[2]}."
            val localLast = octets[3]
            val result = ArrayList<String>(254)
            val normalizedPreferred = preferredHost?.trim()?.takeIf {
                it.isNotEmpty() && it != localHost && P2pMdnsQuerier.isSameSubnet24(it, localHost)
            }
            if (normalizedPreferred != null) {
                result += normalizedPreferred
            }
            for (hostOctet in 2..254) {
                if (hostOctet == localLast) continue
                val ip = "$prefix$hostOctet"
                if (ip != normalizedPreferred) result += ip
            }
            if (localLast != 1) {
                val gw = "${prefix}1"
                if (gw != normalizedPreferred) result += gw
            }
            return result
        }
    }
}
