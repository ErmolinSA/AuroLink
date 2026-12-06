package dev.aurolink.app.wifi

import dev.aurolink.app.diagnostics.DiagnosticLogger
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Direct RFC 6762 mDNS PTR querier bound to the Wi-Fi Direct (`p2p*`) interface.
 *
 * Android's [android.net.nsd.NsdManager] frequently fails to query newly created `p2p-wlan0-0`
 * interfaces (which are not tracked as ConnectivityManager default networks), especially when a
 * persistent P2P group reconnects quickly and the head unit does not emit unsolicited mDNS
 * announcements. Sending direct PTR queries for `_EasyConn._tcp.local.` over `p2p*` (with both
 * QU unicast-response and best-effort multicast listener) reliably elicits the car's IP and port.
 */
class P2pMdnsQuerier(
    private val localAddress: Inet4Address,
    private val logger: DiagnosticLogger?,
    private val serviceType: String = EASYCONN_SERVICE_TYPE,
    private val mdnsTargetHost: String = MDNS_GROUP_HOST,
    private val mdnsPort: Int = MDNS_PORT,
    private val enableMulticastListener: Boolean = true,
    private val queryIntervalMs: Long = 1_500L,
    private val onResolved: (ResolvedService) -> Unit,
) {
    data class ResolvedService(
        val host: String,
        val port: Int,
        val serviceName: String,
        val packageName: String? = null,
    )

    private val stopped = AtomicBoolean(false)
    private val delivered = AtomicBoolean(false)
    @Volatile private var unicastSocket: DatagramSocket? = null
    @Volatile private var multicastSocket: MulticastSocket? = null
    private val threads = mutableListOf<Thread>()

    fun start() {
        if (stopped.get()) return
        val localHost = localAddress.hostAddress ?: return
        val targetAddr = runCatching { InetAddress.getByName(mdnsTargetHost) }.getOrNull() ?: return
        val iface = runCatching { NetworkInterface.getByInetAddress(localAddress) }.getOrNull()

        val uSock = runCatching {
            DatagramSocket(InetSocketAddress(localAddress, 0)).apply {
                soTimeout = 1_000
            }
        }.onFailure {
            logger?.log("P2P mDNS unicast socket failed on $localHost: ${it.message}")
        }.getOrNull()
        unicastSocket = uSock

        val mSock = if (enableMulticastListener) {
            runCatching {
                MulticastSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(mdnsPort))
                    soTimeout = 1_000
                    if (iface != null) {
                        runCatching { networkInterface = iface }
                        runCatching { joinGroup(InetSocketAddress(targetAddr, mdnsPort), iface) }
                    } else {
                        @Suppress("DEPRECATION")
                        runCatching { joinGroup(targetAddr) }
                    }
                }
            }.onFailure {
                logger?.log("P2P mDNS multicast socket unavailable on $localHost: ${it.message}")
            }.getOrNull()
        } else {
            null
        }
        multicastSocket = mSock

        if (uSock == null && mSock == null) return

        logger?.log("P2P mDNS querier started on $localHost (iface=${iface?.name ?: "-"}, multicast=${mSock != null})")

        if (uSock != null) {
            spawn("P2pMdns-rx-u") { receiveLoop(uSock, localHost) }
        }
        if (mSock != null) {
            spawn("P2pMdns-rx-m") { receiveLoop(mSock, localHost) }
        }
        spawn("P2pMdns-tx") { queryLoop(uSock, mSock, targetAddr) }
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        runCatching { unicastSocket?.close() }
        runCatching { multicastSocket?.close() }
        unicastSocket = null
        multicastSocket = null
        synchronized(threads) {
            threads.forEach { it.interrupt() }
            threads.clear()
        }
    }

    private fun spawn(name: String, block: () -> Unit) {
        val t = Thread(block, name).apply { isDaemon = true }
        synchronized(threads) {
            if (stopped.get()) return
            threads += t
        }
        t.start()
    }

    private fun queryLoop(uSock: DatagramSocket?, mSock: MulticastSocket?, targetAddr: InetAddress) {
        val quQuery = buildPtrQuery(serviceType, unicastResponse = true)
        val qmQuery = buildPtrQuery(serviceType, unicastResponse = false)
        var sent = 0
        while (!stopped.get() && !delivered.get()) {
            if (uSock != null) {
                runCatching { uSock.send(DatagramPacket(quQuery, quQuery.size, targetAddr, mdnsPort)) }
            }
            if (mSock != null) {
                runCatching { mSock.send(DatagramPacket(qmQuery, qmQuery.size, targetAddr, mdnsPort)) }
            }
            sent++
            if (sent == 1) {
                logger?.log("P2P mDNS query sent for $serviceType via ${localAddress.hostAddress}")
            }
            try {
                Thread.sleep(queryIntervalMs)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun receiveLoop(socket: DatagramSocket, localHost: String) {
        val buf = ByteArray(4096)
        while (!stopped.get() && !delivered.get()) {
            val packet = DatagramPacket(buf, buf.size)
            try {
                socket.receive(packet)
            } catch (_: java.net.SocketTimeoutException) {
                continue
            } catch (_: IOException) {
                break
            }
            val senderHost = packet.address?.hostAddress
            val resolved = parseResponse(packet.data, packet.length, senderHost, localHost, serviceType)
            if (resolved != null && delivered.compareAndSet(false, true)) {
                val pkgSuffix = resolved.packageName?.let { " pkg=$it" }.orEmpty()
                logger?.log("P2P mDNS resolved '${resolved.serviceName}' -> ${resolved.host}:${resolved.port} (sender=$senderHost$pkgSuffix)")
                onResolved(resolved)
                stop()
                break
            }
        }
    }

    companion object {
        const val EASYCONN_SERVICE_TYPE = "_EasyConn._tcp.local"
        const val MDNS_GROUP_HOST = "224.0.0.251"
        const val MDNS_PORT = 5353
        private const val DNS_TYPE_A = 1
        private const val DNS_TYPE_PTR = 12
        private const val DNS_TYPE_TXT = 16
        private const val DNS_TYPE_SRV = 33
        private const val DNS_CLASS_IN = 1
        private const val DNS_CLASS_QU = 0x8001
        private const val MAX_COMPRESSION_JUMPS = 16

        fun buildPtrQuery(serviceType: String = EASYCONN_SERVICE_TYPE, unicastResponse: Boolean = true): ByteArray {
            val out = ByteArrayOutputStream(64)
            val d = DataOutputStream(out)
            d.writeShort(0) // ID = 0 per RFC 6762
            d.writeShort(0) // Standard query
            d.writeShort(1) // QDCOUNT = 1
            d.writeShort(0) // ANCOUNT
            d.writeShort(0) // NSCOUNT
            d.writeShort(0) // ARCOUNT
            for (label in serviceType.trim('.').split('.').filter { it.isNotEmpty() }) {
                val bytes = label.toByteArray(Charsets.UTF_8)
                d.writeByte(bytes.size)
                d.write(bytes)
            }
            d.writeByte(0)
            d.writeShort(DNS_TYPE_PTR)
            d.writeShort(if (unicastResponse) DNS_CLASS_QU else DNS_CLASS_IN)
            return out.toByteArray()
        }

        fun parseResponse(
            data: ByteArray,
            length: Int,
            senderHost: String?,
            localP2pHost: String?,
            expectedServiceType: String = EASYCONN_SERVICE_TYPE,
        ): ResolvedService? {
            if (length < 12 || length > data.size) return null
            if (!localP2pHost.isNullOrBlank() &&
                !senderHost.isNullOrBlank() &&
                !isAcceptableP2pPeerIp(senderHost, localP2pHost)
            ) {
                return null
            }
            val flags = readU16(data, 2)
            val isResponse = (flags and 0x8000) != 0
            val rcode = flags and 0x000F
            if (!isResponse || rcode != 0) return null

            val qdCount = readU16(data, 4)
            val anCount = readU16(data, 6)
            val nsCount = readU16(data, 8)
            val arCount = readU16(data, 10)
            val totalRecords = anCount + nsCount + arCount
            if (totalRecords <= 0 || totalRecords > 128) return null

            var offset = 12
            repeat(qdCount) {
                val (_, next) = readName(data, length, offset) ?: return null
                if (next + 4 > length) return null
                offset = next + 4
            }

            val normalizedType = expectedServiceType.trim('.').lowercase(Locale.US)
            val ptrInstances = mutableListOf<String>()
            val srvRecords = mutableListOf<SrvRecord>()
            val aRecords = mutableMapOf<String, String>()
            val txtIps = mutableListOf<String>()
            var txtPackageName: String? = null

            repeat(totalRecords) {
                val (rrName, afterName) = readName(data, length, offset) ?: return null
                if (afterName + 10 > length) return null
                val type = readU16(data, afterName)
                val rdLength = readU16(data, afterName + 8)
                val rdataStart = afterName + 10
                if (rdataStart + rdLength > length) return null

                val normalizedName = rrName.trim('.').lowercase(Locale.US)
                when (type) {
                    DNS_TYPE_PTR -> {
                        val (target, _) = readName(data, length, rdataStart) ?: return null
                        if (normalizedName == normalizedType ||
                            target.trim('.').lowercase(Locale.US).endsWith(".$normalizedType")
                        ) {
                            ptrInstances += target.trim('.')
                        }
                    }
                    DNS_TYPE_SRV -> {
                        if (rdLength >= 6) {
                            val port = readU16(data, rdataStart + 4)
                            val (targetHost, _) = readName(data, length, rdataStart + 6) ?: return null
                            if (normalizedName.endsWith(".$normalizedType") ||
                                ptrInstances.any { it.equals(rrName.trim('.'), ignoreCase = true) }
                            ) {
                                srvRecords += SrvRecord(
                                    instanceName = rrName.trim('.'),
                                    port = port,
                                    targetHost = targetHost.trim('.'),
                                )
                            }
                        }
                    }
                    DNS_TYPE_A -> {
                        if (rdLength == 4) {
                            val ip = "${data[rdataStart].toInt() and 0xFF}." +
                                "${data[rdataStart + 1].toInt() and 0xFF}." +
                                "${data[rdataStart + 2].toInt() and 0xFF}." +
                                "${data[rdataStart + 3].toInt() and 0xFF}"
                            aRecords[normalizedName] = ip
                        }
                    }
                    DNS_TYPE_TXT -> {
                        if (normalizedName.endsWith(".$normalizedType") ||
                            ptrInstances.any { it.equals(rrName.trim('.'), ignoreCase = true) }
                        ) {
                            for (entry in readTxtEntries(data, rdataStart, rdLength)) {
                                val eq = entry.indexOf('=')
                                if (eq <= 0) continue
                                val key = entry.substring(0, eq).trim().lowercase(Locale.US)
                                val value = entry.substring(eq + 1).trim()
                                if (value.isEmpty()) continue
                                when (key) {
                                    "ip" -> if (isValidIpv4(value)) txtIps += value
                                    "packagename" -> if (txtPackageName == null) txtPackageName = value
                                }
                            }
                        }
                    }
                }
                offset = rdataStart + rdLength
            }

            if (ptrInstances.isEmpty() && srvRecords.isEmpty()) return null

            val chosenSrv = srvRecords.firstOrNull { srv ->
                ptrInstances.any { it.equals(srv.instanceName, ignoreCase = true) }
            } ?: srvRecords.firstOrNull()

            val serviceName = (chosenSrv?.instanceName ?: ptrInstances.firstOrNull() ?: "EasyConn")
                .substringBefore('.')
                .ifBlank { "EasyConn" }
            val port = chosenSrv?.port?.takeIf { it in 1..65535 } ?: CarHello.PORT

            val candidateIps = buildList {
                chosenSrv?.targetHost?.lowercase(Locale.US)?.let { aRecords[it]?.let(::add) }
                aRecords.values.forEach(::add)
                txtIps.forEach(::add)
                if (!senderHost.isNullOrBlank()) add(senderHost)
            }.distinct()

            val matchingIp = candidateIps.firstOrNull { candidate ->
                candidate != localP2pHost && isAcceptableP2pPeerIp(candidate, localP2pHost)
            } ?: return null

            return ResolvedService(
                host = matchingIp,
                port = port,
                serviceName = serviceName,
                packageName = txtPackageName,
            )
        }

        internal fun isAcceptableP2pPeerIp(candidateIp: String, localP2pHost: String?): Boolean {
            if (localP2pHost.isNullOrBlank()) return isValidIpv4(candidateIp)
            return isSameSubnet24(candidateIp, localP2pHost)
        }

        internal fun isSameSubnet24(ipA: String, ipB: String): Boolean {
            val a = parseIpv4(ipA) ?: return false
            val b = parseIpv4(ipB) ?: return false
            return a[0] == b[0] && a[1] == b[1] && a[2] == b[2]
        }

        internal fun isValidIpv4(ip: String): Boolean = parseIpv4(ip) != null

        internal fun parseIpv4(ip: String): IntArray? {
            val parts = ip.trim().split('.')
            if (parts.size != 4) return null
            val out = IntArray(4)
            for (i in 0 until 4) {
                val v = parts[i].toIntOrNull() ?: return null
                if (v !in 0..255) return null
                out[i] = v
            }
            return out
        }

        private data class SrvRecord(val instanceName: String, val port: Int, val targetHost: String)

        private fun readU16(data: ByteArray, offset: Int): Int =
            ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

        private fun readTxtEntries(data: ByteArray, start: Int, length: Int): List<String> {
            val out = mutableListOf<String>()
            var pos = start
            val end = (start + length).coerceAtMost(data.size)
            while (pos < end) {
                val segLen = data[pos].toInt() and 0xFF
                pos++
                if (segLen == 0) continue
                if (pos + segLen > end) break
                out += String(data, pos, segLen, Charsets.UTF_8)
                pos += segLen
            }
            return out
        }

        private fun readName(data: ByteArray, length: Int, startOffset: Int): Pair<String, Int>? {
            val sb = StringBuilder()
            var pos = startOffset
            var endOffset = -1
            var jumps = 0
            while (pos < length) {
                val len = data[pos].toInt() and 0xFF
                when {
                    len == 0 -> {
                        val next = if (endOffset >= 0) endOffset else pos + 1
                        return sb.toString() to next
                    }
                    (len and 0xC0) == 0xC0 -> {
                        if (pos + 1 >= length) return null
                        val ptr = ((len and 0x3F) shl 8) or (data[pos + 1].toInt() and 0xFF)
                        if (ptr >= length) return null
                        if (endOffset < 0) endOffset = pos + 2
                        pos = ptr
                        jumps++
                        if (jumps > MAX_COMPRESSION_JUMPS) return null
                    }
                    (len and 0xC0) != 0 -> return null
                    else -> {
                        val nextPos = pos + 1 + len
                        if (nextPos > length) return null
                        if (sb.isNotEmpty()) sb.append('.')
                        sb.append(String(data, pos + 1, len, Charsets.UTF_8))
                        pos = nextPos
                    }
                }
            }
            return null
        }
    }
}
