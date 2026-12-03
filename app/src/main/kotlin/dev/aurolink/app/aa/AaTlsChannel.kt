package dev.aurolink.app.aa

import dev.aurolink.app.diagnostics.DiagnosticLogger
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.OutputStream
import java.nio.ByteBuffer
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult

/**
 * An established AA channel over TLS: reads/writes AA frames, reassembles
 * messages, and encrypts/decrypts payloads through the [SSLEngine].
 *
 * Framing facts (aasdk, cited in full in [AaFraming]): the 2-byte frame
 * header and the frame-size field stay **plaintext**; only the payload is
 * TLS-wrapped. `MessageOutStream::compoundFrame` encrypts just the payload,
 * and `Cryptor::encrypt` appends the wrapped bytes after the already-written
 * header/size.
 */
class AaTlsChannel(
    private val engine: SSLEngine,
    private val input: DataInputStream,
    private val output: OutputStream,
    private val logger: DiagnosticLogger,
) {

    data class Message(
        val channelId: Int,
        val messageType: Int,
        val payload: ByteArray,
        val frames: Int,
    )

    private class PendingMessage(
        val messageType: Int,
        val payload: ByteArrayOutputStream = ByteArrayOutputStream(),
        var frames: Int = 0,
    )

    private val sslLock = Any()
    private val writeLock = Any()
    private var pending = ByteArray(0)
    private val inFlight = HashMap<Int, PendingMessage>()
    private val appOut = ByteBuffer.allocate(engine.session.applicationBufferSize.coerceAtLeast(64 * 1024))
    private val netOut = ByteBuffer.allocate(engine.session.packetBufferSize.coerceAtLeast(32 * 1024))

    companion object {
        private const val MAX_PLAINTEXT_CHUNK_BYTES = 0x4000
        private const val MAX_REASSEMBLED_BYTES = 4 * 1024 * 1024
        private const val MAX_TOTAL_INFLIGHT_BYTES = 8 * 1024 * 1024
        private const val MAX_PENDING_TLS_BYTES = 512 * 1024
    }

    /** Sends an ENCRYPTED control-channel message: payload is TLS-wrapped. */
    fun sendControlEncrypted(messageId: Int, body: ByteArray) =
        sendEncrypted(AaFraming.CHANNEL_CONTROL, AaFraming.MESSAGE_SPECIFIC, messageId, body)

    /**
     * Sends an ENCRYPTED message on a *service's own* channel (not the
     * CONTROL channel) using the `MessageType::CONTROL` frame flag (0x04).
     * This is how aasdk's per-service `*Service::sendChannelOpenResponse()`
     * replies to `CHANNEL_OPEN_REQUEST` -- e.g.
     * `SensorSourceService::sendChannelOpenResponse()`: ENCRYPTED, channel =
     * the service's own id, `MessageType::CONTROL`, msg id 8.
     */
    fun sendChannelControl(channelId: Int, messageId: Int, body: ByteArray) =
        sendEncrypted(channelId, AaFraming.MESSAGE_CONTROL, messageId, body)

    /**
     * Sends an ENCRYPTED, `MessageType::SPECIFIC` message on a service's own
     * channel -- how aasdk's media/sensor services answer `MEDIA_MESSAGE_*`
     * and `SENSOR_MESSAGE_*` requests (e.g.
     * `VideoMediaSinkService::sendChannelSetupResponse()`,
     * `SensorSourceService::sendSensorStartResponse()`).
     */
    fun sendChannelSpecific(channelId: Int, messageId: Int, body: ByteArray) =
        sendEncrypted(channelId, AaFraming.MESSAGE_SPECIFIC, messageId, body)

    private fun sendEncrypted(channelId: Int, messageType: Int, messageId: Int, body: ByteArray) {
        val plain = ByteArray(2 + body.size)
        AaFraming.putU16(plain, 0, messageId)
        body.copyInto(plain, 2)
        var cipherBytes = 0
        // Keep all fragments ordered under writeLock, including TLS sequence numbers.
        synchronized(writeLock) {
            if (plain.size <= MAX_PLAINTEXT_CHUNK_BYTES) {
                cipherBytes += writeEncryptedFrame(
                    channelId, messageType, AaFraming.FRAME_BULK, plain, plain.size,
                )
            } else {
                var offset = 0
                while (offset < plain.size) {
                    val end = (offset + MAX_PLAINTEXT_CHUNK_BYTES).coerceAtMost(plain.size)
                    val frameType = when {
                        offset == 0 -> AaFraming.FRAME_FIRST
                        end == plain.size -> AaFraming.FRAME_LAST
                        else -> 0
                    }
                    cipherBytes += writeEncryptedFrame(
                        channelId,
                        messageType,
                        frameType,
                        plain.copyOfRange(offset, end),
                        plain.size,
                    )
                    offset = end
                }
            }
            output.flush()
        }
        // One ack per video/audio frame is dozens of lines a second; failures are still logged by the caller.
        if (messageId != AaFraming.MSG_AV_MEDIA_ACK) {
            logger.log(
                "TX ${AaFraming.controlMessageName(messageId)} on ${AaFraming.channelName(channelId)} " +
                    "encrypted plain=${plain.size}B cipher=${cipherBytes}B",
            )
        }
    }

    private fun writeEncryptedFrame(
        channelId: Int,
        messageType: Int,
        frameType: Int,
        plain: ByteArray,
        totalSize: Int,
    ): Int {
        val cipher = wrap(plain)
        output.write(
            AaFraming.frame(
                channelId,
                frameType,
                AaFraming.ENCRYPTION_ENCRYPTED,
                messageType,
                cipher,
                totalSize,
            ),
        )
        return cipher.size
    }

    /** Sends a PLAINTEXT control-channel message. */
    fun sendControlPlain(messageId: Int, body: ByteArray) {
        val frame = AaFraming.controlMessage(messageId, body)
        synchronized(writeLock) {
            output.write(frame)
            output.flush()
        }
        logger.log("TX ${AaFraming.controlMessageName(messageId)} plain ${frame.size}B")
    }

    /**
     * Reads frames until one full message has been assembled and decrypted.
     * Maintains per-channel reassembly state so interleaved frames from other
     * channels (e.g. PING or AAC audio arriving mid-video-IDR) never corrupt
     * or truncate each other, while TLS unwrap still runs in strict wire order.
     */
    fun receiveMessage(): Message {
        while (true) {
            val frame = readFrame()
            val plain = if (frame.encryption == AaFraming.ENCRYPTION_ENCRYPTED) {
                unwrap(frame.payload)
            } else {
                frame.payload
            }

            // DiagnosticLogger.log() does a synchronous file open+append per
            // call. Video (and once active, mic) frames arrive dozens of
            // times a second; logging every one of them was the actual cause
            // of the throttled framerate/laggy touch, not phone performance
            // -- the receive loop couldn't keep up with disk I/O. Keep this
            // logging for every other (low-volume) channel.
            if (frame.channelId != AaServiceDiscovery.CHANNEL_MEDIA_SINK_VIDEO &&
                frame.channelId != AaServiceDiscovery.CHANNEL_MEDIA_SINK_MEDIA_AUDIO &&
                frame.channelId != AaServiceDiscovery.CHANNEL_MEDIA_SINK_GUIDANCE_AUDIO &&
                frame.channelId != AaServiceDiscovery.CHANNEL_MEDIA_SINK_SYSTEM_AUDIO &&
                frame.channelId != AaServiceDiscovery.CHANNEL_MEDIA_SOURCE_MICROPHONE
            ) {
                logger.log(
                    "RX frame ch=${AaFraming.channelName(frame.channelId)} " +
                        "type=${AaFraming.frameTypeName(frame.frameType)} " +
                        "${if (frame.isPlain) "PLAIN" else "ENCRYPTED"} " +
                        "size=${frame.frameSize} encrypted->${plain.size}"
                )
            }

            // Fast path: single-frame BULK message does not disturb any other
            // channel's multi-frame reassembly buffer.
            if (frame.isFirst && frame.isLast) {
                inFlight.remove(frame.channelId)
                return Message(frame.channelId, frame.messageType, plain, 1)
            }

            val entry = if (frame.isFirst) {
                PendingMessage(frame.messageType).also { inFlight[frame.channelId] = it }
            } else {
                val existing = inFlight[frame.channelId]
                if (existing == null) {
                    logger.log("Discarding orphan AA frame ch=${frame.channelId}, type=${AaFraming.frameTypeName(frame.frameType)}")
                    continue
                }
                existing
            }
            entry.frames++
            if (entry.payload.size() + plain.size > MAX_REASSEMBLED_BYTES) {
                inFlight.remove(frame.channelId)
                error("message on ch=${frame.channelId} exceeds $MAX_REASSEMBLED_BYTES plaintext bytes")
            }
            val totalInFlight = inFlight.values.sumOf { it.payload.size() } + plain.size
            if (totalInFlight > MAX_TOTAL_INFLIGHT_BYTES) {
                inFlight.clear()
                error("total in-flight AA reassembly exceeds $MAX_TOTAL_INFLIGHT_BYTES bytes")
            }
            entry.payload.write(plain)

            if (frame.isLast) {
                inFlight.remove(frame.channelId)
                return Message(frame.channelId, entry.messageType, entry.payload.toByteArray(), entry.frames)
            }
            if (entry.frames > 512) {
                inFlight.remove(frame.channelId)
                error("message on ch=${frame.channelId} did not terminate after ${entry.frames} frames")
            }
        }
    }

    /**
     * `SSLEngine` is not safe for concurrent `wrap`/`unwrap` from different
     * threads. [receiveMessage] (the session's own worker thread) calls
     * [unwrap] continuously; [sendTouch]-style sends can come from any
     * thread (e.g. [AaPreviewActivity]'s UI thread), so both [wrap] and
     * [unwrap] are synchronized on [sslLock] to serialize them.
     */
    private fun wrap(plain: ByteArray): ByteArray = synchronized(sslLock) {
        val plainBuf = ByteBuffer.wrap(plain)
        val out = ByteArrayOutputStream()
        while (plainBuf.hasRemaining()) {
            netOut.clear()
            val result = engine.wrap(plainBuf, netOut)
            check(result.status != SSLEngineResult.Status.BUFFER_OVERFLOW) { "wrap overflow" }
            if (result.status == SSLEngineResult.Status.CLOSED) {
                throw EOFException("TLS engine closed during wrap")
            }
            netOut.flip()
            if (netOut.remaining() > 0) {
                val chunk = ByteArray(netOut.remaining())
                netOut.get(chunk)
                out.write(chunk)
            }
            if (result.bytesConsumed() == 0 && result.bytesProduced() == 0) {
                throw IllegalStateException("TLS wrap made no progress: ${result.status}")
            }
        }
        out.toByteArray()
    }

    /**
     * Feeds TLS record bytes in and returns whatever plaintext comes out.
     * Unconsumed input is retained in [pending] across calls — dropping it
     * deadlocks the stream (that bug cost us a live session, see roadmap).
     */
    private fun unwrap(record: ByteArray): ByteArray = synchronized(sslLock) {
        if (pending.size + record.size > MAX_PENDING_TLS_BYTES) {
            pending = ByteArray(0)
            error("pending TLS unwrap buffer exceeds $MAX_PENDING_TLS_BYTES bytes")
        }
        pending += record
        val out = ByteArrayOutputStream()
        var closed = false
        while (pending.isNotEmpty()) {
            val buf = ByteBuffer.wrap(pending)
            appOut.clear()
            val result = engine.unwrap(buf, appOut)
            val consumed = buf.position()
            if (consumed > 0) pending = pending.copyOfRange(consumed, pending.size)
            appOut.flip()
            if (appOut.remaining() > 0) {
                val chunk = ByteArray(appOut.remaining())
                appOut.get(chunk)
                out.write(chunk)
            }
            when (result.status) {
                SSLEngineResult.Status.OK -> {
                    if (consumed == 0) break
                    if (result.bytesProduced() == 0 && pending.isEmpty()) break
                }
                SSLEngineResult.Status.BUFFER_UNDERFLOW -> break
                SSLEngineResult.Status.CLOSED -> {
                    closed = true
                    break
                }
                SSLEngineResult.Status.BUFFER_OVERFLOW ->
                    throw IllegalStateException("unwrap overflow, need a larger app buffer")
                null -> break
            }
        }
        val bytes = out.toByteArray()
        if (closed && bytes.isEmpty()) {
            throw EOFException("TLS peer closed connection")
        }
        bytes
    }

    private fun readFrame(): AaFraming.Frame {
        val header = ByteArray(2)
        input.readFully(header)
        val channelId = header[0].toInt() and 0xFF
        val flags = header[1].toInt() and 0xFF
        val frameType = flags and 0x03
        val messageType = flags and 0x04
        val encryption = flags and 0x08

        val sizeField = if (frameType == AaFraming.FRAME_FIRST) 6 else 2
        val sizeBytes = ByteArray(sizeField)
        input.readFully(sizeBytes)
        val frameSize = AaFraming.u16(sizeBytes, 0)
        val totalSize = if (sizeField == 6) AaFraming.u32(sizeBytes, 2) else frameSize

        val payload = ByteArray(frameSize)
        if (frameSize > 0) input.readFully(payload)
        return AaFraming.Frame(channelId, frameType, messageType, encryption, frameSize, totalSize, payload)
    }
}
