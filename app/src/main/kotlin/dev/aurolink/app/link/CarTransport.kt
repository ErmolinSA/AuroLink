package dev.aurolink.app.link

/**
 * Common transport handle used by [CarSession] for both USB-AOA ([AdbTransport])
 * and Wi-Fi Direct / TCP ([SocketTransport]) links.
 */
interface CarTransport {
    fun stop(reason: String = "stopped")
}
