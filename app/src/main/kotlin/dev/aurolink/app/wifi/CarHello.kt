package dev.aurolink.app.wifi

import dev.aurolink.app.diagnostics.DiagnosticLogger
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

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
     * failures up to [maxAttempts] times and stops early if [isCancelled] or [hasCarConnected].
     */
    fun send(
        host: String,
        localAddress: InetAddress?,
        logger: DiagnosticLogger? = null,
        packageName: String = CARBITLINK_PACKAGE,
        port: Int = PORT,
        maxAttempts: Int = 10,
        retryDelayMs: Long = 1_000L,
        connectTimeoutMs: Int = 3_000,
        readTimeoutMs: Int = 5_000,
        isCancelled: () -> Boolean = { false },
        hasCarConnected: () -> Boolean = { false },
    ): Boolean {
        val payload = packet(packageName)
        repeat(maxAttempts) { index ->
            if (isCancelled() || hasCarConnected()) return hasCarConnected()
            val attempt = index + 1
            val socket = connectSocket(host, port, localAddress, connectTimeoutMs, logger, attempt)
            if (socket == null) {
                if (attempt < maxAttempts && !isCancelled() && !hasCarConnected()) {
                    try {
                        Thread.sleep(retryDelayMs)
                    } catch (_: InterruptedException) {
                        return false
                    }
                }
                return@repeat
            }
            return socket.use { s ->
                try {
                    s.soTimeout = readTimeoutMs
                    s.tcpNoDelay = true
                    s.getOutputStream().write(payload)
                    s.getOutputStream().flush()
                    logger?.log("CarHello TX -> $host:$port (attempt $attempt, ${payload.size}B)")
                    val reply = readReply(s.getInputStream())
                    if (reply == null) {
                        logger?.log("CarHello RX EOF from $host:$port")
                        false
                    } else {
                        val preview = String(reply.body, Charsets.UTF_8)
                            .replace(Regex("\\s+"), " ")
                            .take(200)
                        logger?.log("CarHello RX cmd=0x${"%08X".format(reply.command)} total=${reply.totalLen} body='$preview'")
                        reply.command == ANSWER
                    }
                } catch (e: IOException) {
                    logger?.log("CarHello I/O error with $host:$port: ${e.message}")
                    false
                }
            }
        }
        return hasCarConnected()
    }

    private fun connectSocket(
        host: String,
        port: Int,
        localAddress: InetAddress?,
        timeoutMs: Int,
        logger: DiagnosticLogger?,
        attempt: Int,
    ): Socket? {
        if (localAddress != null) {
            val bound = Socket()
            try {
                bound.bind(InetSocketAddress(localAddress, 0))
                bound.connect(InetSocketAddress(host, port), timeoutMs)
                return bound
            } catch (e: IOException) {
                runCatching { bound.close() }
                logger?.log("CarHello connect attempt $attempt via ${localAddress.hostAddress} -> $host:$port failed: ${e.message}")
            }
        }
        val unbound = Socket()
        return try {
            unbound.connect(InetSocketAddress(host, port), timeoutMs)
            unbound
        } catch (e: IOException) {
            runCatching { unbound.close() }
            if (localAddress == null) {
                logger?.log("CarHello connect attempt $attempt -> $host:$port failed: ${e.message}")
            }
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
