package dev.aurolink.app.wifi

import dev.aurolink.app.diagnostics.DiagnosticLogger
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * CarbitLink Wi-Fi init handshake (`ECP_PXC_MDNS_RESPOND`) on head-unit TCP port 10930.
 *
 * Uses the same 16-byte little-endian PXC framing (`cmd, totalLen, cmd ^ totalLen, 0` + JSON body)
 * as port 10922. Receiving [ANSWER] (`0x70000011`) confirms the head unit accepted the phone and
 * will connect back to the phone's TCP listeners on 10922, 10921, and 10920.
 */
object CarHello {
    const val PORT = 10930
    const val REQUEST = 0x70000010
    const val ANSWER = 0x70000011
    const val CARBITLINK_PACKAGE = "net.easyconn.carman.wws"
    private const val MAX_REPLY_BYTES = 64 * 1024
    private val STATUS_FALSE_REGEX = Regex(""""status"\s*:\s*false""", RegexOption.IGNORE_CASE)

    /** Thread-safe cancellation handle that immediately closes any in-flight TCP socket. */
    class CancelHandle {
        private val cancelledFlag = AtomicBoolean(false)
        private val activeSocket = AtomicReference<Socket?>(null)

        val isCancelled: Boolean
            get() = cancelledFlag.get()

        internal fun track(socket: Socket) {
            activeSocket.set(socket)
            if (cancelledFlag.get()) {
                runCatching { socket.close() }
            }
        }

        internal fun untrack(socket: Socket) {
            activeSocket.compareAndSet(socket, null)
        }

        fun cancel() {
            cancelledFlag.set(true)
            activeSocket.getAndSet(null)?.let { runCatching { it.close() } }
        }
    }

    fun packet(packageName: String = CARBITLINK_PACKAGE): ByteArray {
        val safePkg = packageName.replace("\"", "")
        val body = """{"phoneType":"Android","packageName":"$safePkg"}""".toByteArray(Charsets.UTF_8)
        val total = 16 + body.size
        return ByteBuffer.allocate(total)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(REQUEST)
            .putInt(total)
            .putInt(REQUEST xor total)
            .putInt(0)
            .put(body)
            .array()
    }

    data class Reply(val command: Int, val totalLen: Int, val body: ByteArray)

    fun readReply(input: InputStream): Reply? {
        val header = readExact(input, 16) ?: return null
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = bb.getInt(0)
        val total = bb.getInt(4)
        val bodyLen = (total - 16).coerceIn(0, MAX_REPLY_BYTES)
        val body = if (bodyLen > 0) readExact(input, bodyLen) ?: ByteArray(0) else ByteArray(0)
        return Reply(cmd, total, body)
    }

    /**
     * Sends the CarbitLink hello to [host]:[port] (binding to [localAddress] when available so
     * Android routes via the Wi-Fi Direct interface rather than cellular). Retries connect
     * failures up to [maxAttempts] times and stops early if cancelled or [hasCarConnected].
     */
    fun send(
        host: String,
        localAddress: InetAddress?,
        logger: DiagnosticLogger? = null,
        packageName: String = CARBITLINK_PACKAGE,
        port: Int = PORT,
        maxAttempts: Int = 12,
        retryDelayMs: Long = 1_000L,
        connectTimeoutMs: Int = 2_000,
        readTimeoutMs: Int = 4_000,
        maxTotalDurationMs: Long = 20_000L,
        networkBinder: ((Socket) -> Boolean)? = null,
        cancelHandle: CancelHandle? = null,
        isCancelled: () -> Boolean = { false },
        hasCarConnected: () -> Boolean = { false },
    ): Boolean {
        val payload = packet(packageName)
        val stopped = { isCancelled() || cancelHandle?.isCancelled == true }
        val deadlineNs = if (maxTotalDurationMs > 0L) {
            System.nanoTime() + maxTotalDurationMs * 1_000_000L
        } else {
            Long.MAX_VALUE
        }
        repeat(maxAttempts) { index ->
            if (stopped() || hasCarConnected()) return hasCarConnected()
            val remainingMs = remainingBudgetMs(deadlineNs)
            if (index > 0 && remainingMs <= 0L) {
                logger?.log("CarHello budget (${maxTotalDurationMs}ms) exhausted after $index attempts to $host:$port")
                return hasCarConnected()
            }
            val attempt = index + 1
            val effectiveConnectMs = if (maxTotalDurationMs > 0L) {
                connectTimeoutMs.coerceAtMost(remainingMs.coerceAtLeast(200L).toInt())
            } else {
                connectTimeoutMs
            }
            val socket = connectSocket(
                host = host,
                port = port,
                localAddress = localAddress,
                timeoutMs = effectiveConnectMs,
                logger = logger,
                attempt = attempt,
                cancelHandle = cancelHandle,
                networkBinder = networkBinder,
            )
            if (socket != null) {
                val ok = try {
                    socket.use { s ->
                        try {
                            s.soTimeout = readTimeoutMs
                            s.tcpNoDelay = true
                            s.getOutputStream().write(payload)
                            s.getOutputStream().flush()
                            logger?.log("CarHello TX -> $host:$port (attempt $attempt/$maxAttempts, ${payload.size}B)")
                            val reply = readReply(s.getInputStream())
                            if (reply == null) {
                                logger?.log("CarHello RX EOF from $host:$port (attempt $attempt/$maxAttempts)")
                                false
                            } else {
                                val preview = String(reply.body, Charsets.UTF_8)
                                    .replace(Regex("\\s+"), " ")
                                    .take(200)
                                logger?.log("CarHello RX cmd=0x${"%08X".format(reply.command)} total=${reply.totalLen} body='$preview'")
                                reply.command == ANSWER && !STATUS_FALSE_REGEX.containsMatchIn(preview)
                            }
                        } catch (e: IOException) {
                            logger?.log("CarHello I/O error with $host:$port (attempt $attempt/$maxAttempts): ${e.message}")
                            false
                        }
                    }
                } finally {
                    cancelHandle?.untrack(socket)
                }
                if (ok || hasCarConnected()) return true
            }
            if (attempt < maxAttempts && !stopped() && !hasCarConnected()) {
                val afterAttemptRemainingMs = remainingBudgetMs(deadlineNs)
                if (afterAttemptRemainingMs <= 0L) {
                    logger?.log("CarHello budget (${maxTotalDurationMs}ms) exhausted after attempt $attempt to $host:$port")
                    return hasCarConnected()
                }
                val sleepMs = if (maxTotalDurationMs > 0L) retryDelayMs.coerceAtMost(afterAttemptRemainingMs) else retryDelayMs
                try {
                    Thread.sleep(sleepMs)
                } catch (_: InterruptedException) {
                    return hasCarConnected()
                }
            }
        }
        return hasCarConnected()
    }

    private fun remainingBudgetMs(deadlineNs: Long): Long {
        if (deadlineNs == Long.MAX_VALUE) return Long.MAX_VALUE
        return ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
    }

    private fun connectSocket(
        host: String,
        port: Int,
        localAddress: InetAddress?,
        timeoutMs: Int,
        logger: DiagnosticLogger?,
        attempt: Int,
        cancelHandle: CancelHandle?,
        networkBinder: ((Socket) -> Boolean)?,
    ): Socket? {
        if (localAddress != null) {
            val bound = Socket()
            cancelHandle?.track(bound)
            runCatching { networkBinder?.invoke(bound) }
            try {
                bound.bind(InetSocketAddress(localAddress, 0))
            } catch (e: BindException) {
                cancelHandle?.untrack(bound)
                runCatching { bound.close() }
                logger?.log("CarHello local bind ${localAddress.hostAddress} failed (not falling back to default network): ${e.message}")
                return null
            } catch (e: IOException) {
                cancelHandle?.untrack(bound)
                runCatching { bound.close() }
                logger?.log("CarHello bind error on ${localAddress.hostAddress}: ${e.message}")
                return null
            }
            return try {
                bound.connect(InetSocketAddress(host, port), timeoutMs)
                bound
            } catch (e: IOException) {
                cancelHandle?.untrack(bound)
                runCatching { bound.close() }
                logger?.log("CarHello connect attempt $attempt via ${localAddress.hostAddress} -> $host:$port failed: ${e.message}")
                // Do NOT fall back to unbound default network (cellular/LAN) on connect failure.
                null
            }
        }
        return connectUnbound(host, port, timeoutMs, logger, attempt, cancelHandle, networkBinder)
    }

    private fun connectUnbound(
        host: String,
        port: Int,
        timeoutMs: Int,
        logger: DiagnosticLogger?,
        attempt: Int,
        cancelHandle: CancelHandle?,
        networkBinder: ((Socket) -> Boolean)?,
    ): Socket? {
        val unbound = Socket()
        cancelHandle?.track(unbound)
        runCatching { networkBinder?.invoke(unbound) }
        return try {
            unbound.connect(InetSocketAddress(host, port), timeoutMs)
            unbound
        } catch (e: IOException) {
            cancelHandle?.untrack(unbound)
            runCatching { unbound.close() }
            logger?.log("CarHello connect attempt $attempt -> $host:$port failed: ${e.message}")
            null
        }
    }

    private fun readExact(input: InputStream, count: Int): ByteArray? {
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = try {
                input.read(out, offset, count - offset)
            } catch (_: EOFException) {
                return null
            }
            if (n < 0) return null
            offset += n
        }
        return out
    }
}
