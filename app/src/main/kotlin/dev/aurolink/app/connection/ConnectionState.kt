package dev.aurolink.app.connection

import android.content.Context
import dev.aurolink.app.R

/**
 * Lifecycle state of the USB link to the head unit. Shared between the
 * foreground service, the connection-diagnostics screen, and the USB
 * sniffer — all three read/update this instead of keeping their own copy.
 */
enum class ConnectionPhase {
    DISCONNECTED,
    ATTACHED,
    SNIFFING,
    STREAMING,
    RECONNECTING,
    ERROR,
}

enum class TransportMode {
    USB,
    WIFI,
}

fun ConnectionPhase.localizedName(context: Context): String = context.getString(
    when (this) {
        ConnectionPhase.DISCONNECTED -> R.string.connection_disconnected
        ConnectionPhase.ATTACHED -> R.string.connection_attached
        ConnectionPhase.SNIFFING -> R.string.connection_sniffing
        ConnectionPhase.STREAMING -> R.string.connection_streaming
        ConnectionPhase.RECONNECTING -> R.string.connection_reconnecting
        ConnectionPhase.ERROR -> R.string.connection_error
    },
)

data class ConnectionSnapshot(
    val phase: ConnectionPhase = ConnectionPhase.DISCONNECTED,
    val transportMode: TransportMode = TransportMode.USB,
    val accessoryManufacturer: String? = null,
    val accessoryModel: String? = null,
    val bytesRead: Long = 0,
    val bytesWritten: Long = 0,
    val lastError: String? = null,
    val reconnectAttempts: Int = 0,
    val statusDetail: String? = null,
)

/**
 * Process-wide holder for [ConnectionSnapshot]. No persistence, no
 * cross-process IPC — just a shared in-memory spot so the service and the UI
 * agree on current state without wiring a bound-service interface for what's
 * still an early scaffold.
 */
object ConnectionStateHolder {
    @Volatile
    var snapshot: ConnectionSnapshot = ConnectionSnapshot()
        private set

    private val listeners = mutableListOf<(ConnectionSnapshot) -> Unit>()
    private val dispatchLock = Any()
    private val pendingUpdates = ArrayDeque<Pair<ConnectionSnapshot, List<(ConnectionSnapshot) -> Unit>>>()
    private var draining = false

    fun update(transform: (ConnectionSnapshot) -> ConnectionSnapshot) {
        synchronized(this) {
            val updated = transform(snapshot)
            snapshot = updated
            pendingUpdates.addLast(updated to listeners.toList())
        }
        drainPendingUpdates()
    }

    private fun drainPendingUpdates() {
        synchronized(dispatchLock) {
            if (draining) return
            draining = true
        }
        try {
            while (true) {
                val next = synchronized(this) {
                    if (pendingUpdates.isEmpty()) null else pendingUpdates.removeFirst()
                } ?: break
                next.second.forEach { it(next.first) }
            }
        } finally {
            synchronized(dispatchLock) { draining = false }
            if (synchronized(this) { pendingUpdates.isNotEmpty() }) drainPendingUpdates()
        }
    }

    @Synchronized
    fun addListener(listener: (ConnectionSnapshot) -> Unit) {
        listeners.add(listener)
    }

    @Synchronized
    fun removeListener(listener: (ConnectionSnapshot) -> Unit) {
        listeners.remove(listener)
    }
}
