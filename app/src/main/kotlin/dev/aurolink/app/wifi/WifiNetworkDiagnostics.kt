package dev.aurolink.app.wifi

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import dev.aurolink.app.diagnostics.DiagnosticLogger
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket

/**
 * Inspects Android network/VPN state and binds Wi-Fi Direct sockets to the matching non-VPN
 * [Network] when [ConnectivityManager] exposes one.
 *
 * On Android 14–17, an active system VPN (`tun0`) installs UID routing rules at higher priority
 * than `local_network` (where `p2p-wlan0-0` / `192.168.49.0/24` lives). Binding a socket to the
 * P2P [Network] via [Network.bindSocket] bypasses the VPN when available; when the P2P group-owner
 * interface has no [ConnectivityManager] [Network], detecting [NetworkCapabilities.TRANSPORT_VPN]
 * lets the UI warn the user instead of silently timing out on `192.168.49.x`.
 */
object WifiNetworkDiagnostics {

    fun isVpnActive(context: Context): Boolean {
        val cm = runCatching {
            (context.applicationContext ?: context).getSystemService(ConnectivityManager::class.java)
        }.getOrNull() ?: return false
        return runCatching {
            val active = cm.activeNetwork
            if (active != null && cm.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                return@runCatching true
            }
            @Suppress("DEPRECATION")
            val all = cm.allNetworks.orEmpty()
            all.any { net ->
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        }.getOrDefault(false)
    }

    fun findNetworkForLocalAddress(context: Context, localAddress: InetAddress?): Network? {
        val cm = runCatching {
            (context.applicationContext ?: context).getSystemService(ConnectivityManager::class.java)
        }.getOrNull() ?: return null
        val targetIp = localAddress?.hostAddress
        return runCatching {
            @Suppress("DEPRECATION")
            val networks = cm.allNetworks.orEmpty()
            var p2pFallback: Network? = null
            for (net in networks) {
                val caps = cm.getNetworkCapabilities(net)
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) continue
                val lp = cm.getLinkProperties(net) ?: continue
                val hasExactIp = targetIp != null && lp.linkAddresses.any { it.address?.hostAddress == targetIp }
                if (hasExactIp) return@runCatching net
                if (p2pFallback == null && lp.interfaceName?.startsWith("p2p", ignoreCase = true) == true) {
                    p2pFallback = net
                }
            }
            p2pFallback
        }.getOrNull()
    }

    fun bindSocketToP2pNetwork(
        context: Context,
        socket: Socket,
        localAddress: InetAddress?,
        logger: DiagnosticLogger? = null,
    ): Boolean {
        val network = findNetworkForLocalAddress(context, localAddress) ?: return false
        return runCatching {
            network.bindSocket(socket)
            true
        }.onFailure { e ->
            logger?.log("P2P Network.bindSocket failed: ${e.message}")
        }.getOrDefault(false)
    }

    fun summarizeActiveNetworks(context: Context): String {
        val vpn = isVpnActive(context)
        val p2pAddr = WifiDirectConnector.findP2pIpv4Address()
        val cmP2p = findNetworkForLocalAddress(context, p2pAddr) != null
        val ifaces = runCatching {
            NetworkInterface.getNetworkInterfaces()
                ?.toList()
                .orEmpty()
                .mapNotNull { iface ->
                    val ipv4 = iface.inetAddresses.toList()
                        .filterIsInstance<Inet4Address>()
                        .firstOrNull { !it.isLoopbackAddress }
                        ?.hostAddress ?: return@mapNotNull null
                    "${iface.name}:$ipv4"
                }
                .take(6)
                .joinToString(",")
                .ifBlank { "none" }
        }.getOrDefault("unknown")
        return "vpn=$vpn cmP2p=$cmP2p ifaces=$ifaces"
    }

    fun vpnBlockedWifiErrorMessage(): String =
        "VPN блокирует локальную сеть Wi-Fi Direct с магнитолой (192.168.49.x). " +
            "Отключите VPN или добавьте AuroLink в исключения VPN."
}
