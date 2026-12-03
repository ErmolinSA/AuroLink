package dev.aurolink.app.link

import android.os.Process
import android.os.SystemClock
import dev.aurolink.app.connection.ConnectionStateHolder
import dev.aurolink.app.diagnostics.DiagnosticLogger
import java.io.IOException
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Direct TCP transport for CarbitLink over Wi-Fi (`EC_TRANSPORT_ANDROID_WIFI`).
 *
 * After the phone triggers [dev.aurolink.app.wifi.CarHello] on head-unit port 10930,
 * the head unit opens plain TCP connections back to ports 10922 (PXC, typically x2),
 * 10921 (Mirror control), and 10920 (Mirror video) using the exact same framing as
 * the ADB-over-AOA streams.
 *
 * Incoming data callbacks are serialized under one [dispatchLock] so [PxcChannel],
 * [MirrorControlChannel], and [MirrorDataChannel] observe the same single-threaded
 * delivery contract as [AdbTransport].
 */
class SocketTransport(
    private val logger: DiagnosticLogger,
    private val expectedCarHost: String?,
    private val handlerFor: (service: String) -> AdbTransport.StreamHandler?,
    private val onClosed: (reason: String) -> Unit,
    private val ports: List<Int> = PORTS,
    private val allowLoopbackForTest: Boolean = false,
) : CarTransport {

    private val running = AtomicBoolean(false)
    private val servers = CopyOnWriteArrayList<ServerSocket>()
    private val streams = CopyOnWriteArrayList<SocketStream>()
    private val nextId = AtomicInteger(1)
    private val dispatchLock = Any()
    private val acceptedCount = AtomicInteger(0)
    private val totalBytesRead = AtomicLong(0)
    private val totalBytesWritten = AtomicLong(0)
    private val lastBytesPublishMs = AtomicLong(0)

    val acceptedConnections: Int
        get() = acceptedCount.get()

    fun boundPortFor(requestedPort: Int): Int? =
        servers.firstOrNull { it.localPort == requestedPort }?.localPort

    fun boundPorts(): List<Int> = servers.map { it.localPort }

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return servers.size == ports.size
        val opened = ArrayList<Pair<ServerSocket, Int>>(ports.size)
        for (port in ports) {
            val server = try {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
            } catch (e: IOException) {
                logger.log("Wi-Fi TCP listen on $port failed: ${e.message} -- rolling back all listeners")
                opened.forEach { (s, _) -> runCatching { s.close() } }
                running.set(false)
                return false
            }
            val boundPort = server.localPort
            opened.add(server to if (port == 0) boundPort else port)
        }
        if (opened.isEmpty()) {
            running.set(false)
            return false
        }
        for ((server, servicePort) in opened) {
            servers += server
            Thread({ acceptLoop(server, servicePort) }, "SocketTransport-accept-${server.localPort}")
                .apply { isDaemon = true }
                .start()
        }
        logger.log("Wi-Fi TCP listening on ${servers.joinToString { it.localPort.toString() }} (expectedHost=${expectedCarHost ?: "p2p"})")
        return true
    }

    private fun publishByteCountersIfDue(force: Boolean = false) {
        val now = runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }
        val prev = lastBytesPublishMs.get()
        if (!force && now - prev < 1_000L) return
        if (!lastBytesPublishMs.compareAndSet(prev, now)) return
        val rx = totalBytesRead.get()
        val tx = totalBytesWritten.get()
        ConnectionStateHolder.update { it.copy(bytesRead = rx, bytesWritten = tx) }
    }

    override fun stop(reason: String) {
        if (!running.compareAndSet(true, false)) return
        logger.log("Wi-Fi Transport stopped: $reason")
        servers.forEach { runCatching { it.close() } }
        servers.clear()
        val activeStreams = streams.toList()
        streams.clear()
        activeStreams.forEach { it.close() }
        onClosed(reason)
    }

    private fun acceptLoop(server: ServerSocket, servicePort: Int) {
        while (running.get()) {
            val socket = try {
                server.accept()
            } catch (_: IOException) {
                break
            }
            val localIface = runCatching { NetworkInterface.getByInetAddress(socket.localAddress)?.name }.getOrNull()
            val remoteHost = socket.inetAddress?.hostAddress
            if (!isAllowedPeer(localIface, remoteHost, expectedCarHost, allowLoopbackForTest)) {
                logger.log("Wi-Fi TCP refused tcp:$servicePort from $remoteHost on iface=$localIface")
                runCatching { socket.close() }
                continue
            }
            runCatching { socket.tcpNoDelay = true }
            val serviceName = "tcp:$servicePort"
            val handler = handlerFor(serviceName)
            if (handler == null) {
                logger.log("Wi-Fi TCP no handler for $serviceName from $remoteHost")
                runCatching { socket.close() }
                continue
            }
            val count = acceptedCount.incrementAndGet()
            logger.log("Wi-Fi car connected to $serviceName from $remoteHost (iface=$localIface, total=$count)")
            val stream = SocketStream(nextId.getAndIncrement(), socket, serviceName)
            streams += stream
            Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
                readLoop(stream, handler, servicePort)
            }, "SocketTransport-read-$servicePort-${stream.localId}").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun readLoop(stream: SocketStream, handler: AdbTransport.StreamHandler, servicePort: Int) {
        synchronized(dispatchLock) {
            runCatching { handler.onOpen(stream) }
                .onFailure { logger.log("Wi-Fi handler ${stream.service} onOpen threw: $it") }
        }
        val buf = ByteArray(64 * 1024)
        var reason = "car closed tcp:$servicePort"
        try {
            val input = stream.socket.getInputStream()
            while (running.get() && !stream.closed) {
                val n = input.read(buf)
                if (n < 0) break
                if (n == 0) continue
                totalBytesRead.addAndGet(n.toLong())
                publishByteCountersIfDue()
                val chunk = buf.copyOf(n)
                synchronized(dispatchLock) {
                    runCatching { handler.onData(stream, chunk) }
                        .onFailure { logger.log("Wi-Fi handler ${stream.service} onData threw: $it") }
                }
            }
        } catch (e: IOException) {
            if (running.get() && !stream.closed) {
                reason = "read failed on tcp:$servicePort: ${e.message}"
            }
        } catch (e: Exception) {
            reason = "crash on tcp:$servicePort: ${e.message}"
        }
        logger.log("Wi-Fi stream closed: $reason (local=${stream.localId})")
        stream.close()
        streams.remove(stream)
        synchronized(dispatchLock) {
            runCatching { handler.onClose(stream) }
        }
        if (servicePort == PXC_PORT && running.get()) {
            stop(reason)
        }
    }

    inner class SocketStream(
        override val localId: Int,
        val socket: Socket,
        val service: String,
    ) : MirrorStream {
        private val queue = LinkedBlockingQueue<ByteArray>()
        private val queuedBytes = AtomicInteger(0)
        private val closedFlag = AtomicBoolean(false)
        override val closed: Boolean
            get() = closedFlag.get()

        private val writer = Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
            try {
                val out = socket.getOutputStream()
                while (!closedFlag.get()) {
                    val data = queue.take()
                    queuedBytes.addAndGet(-data.size)
                    out.write(data)
                    totalBytesWritten.addAndGet(data.size.toLong())
                    publishByteCountersIfDue()
                }
            } catch (_: InterruptedException) {
            } catch (e: IOException) {
                if (!closedFlag.get()) {
                    logger.log("Wi-Fi write failed on $service (local=$localId): ${e.message}")
                    close()
                }
            }
        }, "SocketTransport-write-$localId").apply {
            isDaemon = true
            start()
        }

        override fun write(data: ByteArray): Boolean {
            if (data.isEmpty()) return true
            if (closedFlag.get()) return false
            val nextQueued = queuedBytes.addAndGet(data.size)
            if (nextQueued > MAX_STREAM_QUEUE_BYTES) {
                queuedBytes.addAndGet(-data.size)
                logger.log("Wi-Fi stream '$service' queue cap (${MAX_STREAM_QUEUE_BYTES}B) exceeded -- dropping ${data.size}B packet")
                return false
            }
            if (!queue.offer(data)) {
                queuedBytes.addAndGet(-data.size)
                return false
            }
            return true
        }

        override fun backlogBytes(): Int = queuedBytes.get().coerceAtLeast(0)

        override fun clearBacklog() {
            while (true) {
                val dropped = queue.poll() ?: break
                queuedBytes.addAndGet(-dropped.size)
            }
            if (queuedBytes.get() < 0) queuedBytes.set(0)
        }

        fun close() {
            if (!closedFlag.compareAndSet(false, true)) return
            clearBacklog()
            writer.interrupt()
            runCatching { socket.close() }
        }
    }

    companion object {
        const val PXC_PORT = 10922
        const val MIRROR_CTRL_PORT = 10921
        const val MIRROR_DATA_PORT = 10920
        val PORTS = listOf(PXC_PORT, MIRROR_CTRL_PORT, MIRROR_DATA_PORT)
        internal const val MAX_STREAM_QUEUE_BYTES = 4 * 1024 * 1024

        /**
         * When [expectedCarHost] is known, strictly requires [remoteHost] to match it (even on
         * `p2p*`) so no other peer can connect. Only falls back to `p2p*` interface matching when
         * [expectedCarHost] is unknown.
         */
        internal fun isAllowedPeer(
            localInterfaceName: String?,
            remoteHost: String?,
            expectedCarHost: String?,
            allowLoopbackForTest: Boolean = false,
        ): Boolean {
            if (allowLoopbackForTest && (remoteHost == "127.0.0.1" || remoteHost == "::1" || localInterfaceName == "lo")) {
                return true
            }
            if (!expectedCarHost.isNullOrBlank()) {
                return remoteHost != null && remoteHost == expectedCarHost
            }
            if (localInterfaceName?.startsWith("p2p", ignoreCase = true) == true) {
                return true
            }
            return false
        }
    }
}
