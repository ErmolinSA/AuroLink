package dev.aurolink.app.wifi

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import dev.aurolink.app.diagnostics.DiagnosticLogger
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

data class DiscoveredWifiPeer(
    val name: String,
    val address: String,
    val primaryDeviceType: String? = null,
    val status: Int = 0,
) {
    val isCarLikeType: Boolean
        get() = primaryDeviceType?.substringBefore('-') in setOf("7", "8")
}

/** Pure-Kotlin peer matcher so Wi-Fi Direct target selection is unit-tested on JVM. */
object WifiPeerMatcher {
    fun selectBestPeer(
        peers: List<DiscoveredWifiPeer>,
        targetName: String?,
        rememberedAddress: String? = null,
    ): DiscoveredWifiPeer? {
        if (peers.isEmpty()) return null
        val normalizedTarget = targetName?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedTarget != null) {
            peers.firstOrNull { it.name.equals(normalizedTarget, ignoreCase = true) }?.let { return it }
            // Allow DIRECT-XX-<targetName> prefixes, but never match a short unrelated peer
            // like "Android" against a specific target like "Android_2a6d".
            if (normalizedTarget.length >= 4) {
                peers.firstOrNull { it.name.contains(normalizedTarget, ignoreCase = true) }?.let { return it }
            }
        }
        val normalizedAddr = rememberedAddress?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedAddr != null) {
            peers.firstOrNull { it.address.equals(normalizedAddr, ignoreCase = true) }?.let { return it }
        }
        // Only auto-pick without an explicit QR target name when we recognize a car-like peer.
        if (normalizedTarget == null) {
            peers.firstOrNull { looksLikeCarbitHeadUnit(it.name) }?.let { return it }
            val carTypes = peers.filter { it.isCarLikeType }
            if (carTypes.size == 1) return carTypes.first()
        }
        return null
    }

    internal fun nameMatchesTarget(candidateName: String?, targetName: String?): Boolean {
        val target = targetName?.trim()?.takeIf { it.isNotEmpty() } ?: return true
        val candidate = candidateName?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (candidate.equals(target, ignoreCase = true)) return true
        return target.length >= 4 && candidate.contains(target, ignoreCase = true)
    }

    internal fun looksLikeCarbitHeadUnit(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        return lower.startsWith("android_") ||
            lower.contains("carbit") ||
            lower.contains("easyconn") ||
            lower.startsWith("ec-")
    }
}

/**
 * Discovers and connects to a CarbitLink head unit over Wi-Fi Direct (`WifiP2pManager`)
 * and resolves its IPv4 address via restarted `NsdManager`, direct `p2p*` RFC 6762 mDNS PTR
 * queries ([P2pMdnsQuerier]), and P2P-bound TCP 10930 probing ([P2pCarIpProber]).
 */
@SuppressLint("MissingPermission")
class WifiDirectConnector(
    private val context: Context,
    private val targetName: String?,
    private val rememberedAddress: String?,
    private val logger: DiagnosticLogger,
    private val listener: Listener,
    private val rememberedIp: String? = null,
    private val p2pManagerOverride: WifiP2pManager? = null,
    private val nsdManagerOverride: NsdManager? = null,
    private val localP2pAddressProvider: () -> Inet4Address? = { findP2pIpv4Address() },
    private val enableActiveP2pProbing: Boolean = true,
    private val skipPermissionAndWifiChecksForTest: Boolean = false,
) {

    interface Listener {
        fun onStatusUpdate(detail: String)
        fun onPeerConnected(peerName: String, peerAddress: String?)
        fun onCarReachable(host: String, localAddress: InetAddress?, carName: String)
        fun onGroupLost()
        fun onFailed(reason: String)
    }

    private val appCtx = context.applicationContext ?: context
    private val main = Handler(Looper.getMainLooper())
    private val manager: WifiP2pManager? = p2pManagerOverride ?: appCtx.getSystemService(WifiP2pManager::class.java)
    private var channel: WifiP2pManager.Channel? = null
    private val nsd: NsdManager? = nsdManagerOverride ?: appCtx.getSystemService(NsdManager::class.java)
    private var multicastLock: WifiManager.MulticastLock? = null

    private var nsdListener: NsdManager.DiscoveryListener? = null
    private var p2pMdnsQuerier: P2pMdnsQuerier? = null
    private var p2pIpProber: P2pCarIpProber? = null
    private var p2pDiscoveryStarted = false
    private var p2pDiscoveryLocalHost: String? = null
    private var groupResetAttempted = false
    private var staleResetInProgress = false
    private var busyCancelAttempted = false

    private val seenDevices = HashMap<String, WifiP2pDevice>()
    private var receiverRegistered = false
    private var scanning = false
    private var connectingAddress: String? = null
    private var connectedPeerName: String? = null
    private var groupFormed = false
    private var carReported = false
    private var closed = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (closed) return
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                    logger.log("Wi-Fi Direct state changed: state=$state (enabled=${state == WifiP2pManager.WIFI_P2P_STATE_ENABLED})")
                    if (state != WifiP2pManager.WIFI_P2P_STATE_ENABLED) {
                        listener.onFailed("Wi-Fi выключен")
                    }
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    if (groupFormed || carReported) return
                    val ch = channel ?: return
                    runCatching { manager?.requestPeers(ch, ::onPeerList) }
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    val ch = channel ?: return
                    runCatching { manager?.requestConnectionInfo(ch, ::onConnectionInfo) }
                }
            }
        }
    }

    private val rescanRunnable: Runnable = object : Runnable {
        override fun run() {
            if (!scanning || closed || carReported || groupFormed) return
            val self = this
            val ch = channel ?: return
            runCatching {
                manager?.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        logger.log("Wi-Fi discoverPeers: ok")
                    }

                    override fun onFailure(reason: Int) {
                        logger.log("Wi-Fi discoverPeers failed: reason=$reason")
                        if (reason == WifiP2pManager.BUSY &&
                            !closed && !carReported && !groupFormed &&
                            connectingAddress == null && !busyCancelAttempted
                        ) {
                            busyCancelAttempted = true
                            logger.log("Wi-Fi discoverPeers BUSY -- cancelling stale P2P connect invitation")
                            runCatching {
                                manager.cancelConnect(ch, object : WifiP2pManager.ActionListener {
                                    override fun onSuccess() {
                                        logger.log("Wi-Fi cancelConnect(busy-recovery): ok")
                                        if (!closed && !carReported && !groupFormed && scanning) {
                                            main.removeCallbacks(self)
                                            main.postDelayed(self, BUSY_RECOVERY_RETRY_MS)
                                        }
                                    }

                                    override fun onFailure(cancelReason: Int) {
                                        logger.log("Wi-Fi cancelConnect(busy-recovery) failed: reason=$cancelReason")
                                    }
                                })
                            }.onFailure {
                                logger.log("Wi-Fi cancelConnect(busy-recovery) threw: ${it.message}")
                            }
                        }
                    }
                })
            }.onFailure {
                logger.log("discoverPeers threw: ${it.message}")
            }
            main.postDelayed(self, RESCAN_INTERVAL_MS)
        }
    }

    private val p2pIpRetryRunnable = object : Runnable {
        override fun run() {
            if (closed || carReported || !groupFormed) return
            val localP2p = localP2pAddressProvider()
            if (localP2p != null) {
                startActiveP2pIpDiscovery(localP2p)
            } else {
                main.postDelayed(this, P2P_IFACE_RETRY_MS)
            }
        }
    }

    private val staleGroupResetRunnable = Runnable {
        if (closed || carReported || !groupFormed || groupResetAttempted) return@Runnable
        val ch = channel ?: return@Runnable
        groupResetAttempted = true
        staleResetInProgress = true
        logger.log(
            "Wi-Fi P2P group formed (local=${p2pDiscoveryLocalHost ?: "-"}) but car did not answer -- removing stale group and reconnecting",
        )
        listener.onStatusUpdate("Сброс зависшей Wi-Fi группы и переподключение…")
        stopActiveP2pIpDiscovery()
        stopMdnsDiscovery()
        groupFormed = false
        p2pDiscoveryStarted = false
        p2pDiscoveryLocalHost = null
        connectingAddress = null

        val resumed = AtomicBoolean(false)
        val resumeDiscovery = object : Runnable {
            override fun run() {
                if (!resumed.compareAndSet(false, true)) return
                staleResetInProgress = false
                if (closed || carReported) return
                startMdnsDiscovery()
                scanning = true
                main.removeCallbacks(rescanRunnable)
                rescanRunnable.run()
                rescheduleDiscoveryTimeout(POST_RESET_TIMEOUT_MS)
            }
        }
        runCatching {
            manager?.removeGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    logger.log("Wi-Fi removeGroup(stale-reset): ok")
                    main.postDelayed(resumeDiscovery, STALE_RESET_SETTLE_MS)
                }

                override fun onFailure(reason: Int) {
                    logger.log("Wi-Fi removeGroup(stale-reset) failed: reason=$reason")
                    main.postDelayed(resumeDiscovery, STALE_RESET_SETTLE_MS)
                }
            })
        }.onFailure {
            logger.log("Wi-Fi removeGroup(stale-reset) threw: ${it.message}")
            main.postDelayed(resumeDiscovery, STALE_RESET_SETTLE_MS)
        }
        // Fallback in case Android never invokes removeGroup's ActionListener.
        main.postDelayed(resumeDiscovery, STALE_RESET_CALLBACK_FALLBACK_MS)
    }

    private val discoveryTimeoutRunnable = Runnable {
        if (!closed && !carReported) {
            val label = targetName ?: "автомобиль"
            logger.log(
                "Wi-Fi Direct timeout after waiting for '$label' " +
                    "(groupFormed=$groupFormed, connecting=${connectingAddress != null}, seen=${seenDevices.size})",
            )
            val reason = when {
                groupFormed ->
                    "Wi-Fi группа с $label создана, но магнитола не ответила по сети. Переоткройте экран CarbitLink и попробуйте снова."
                connectingAddress != null ->
                    "$label найден, но не удалось установить Wi-Fi Direct соединение. Подтвердите подключение на экране магнитолы или переоткройте CarbitLink."
                else ->
                    "Не удалось найти $label по Wi-Fi. Убедитесь, что экран CarbitLink открыт и Wi-Fi/геолокация включены."
            }
            listener.onFailed(reason)
        }
    }

    fun start(): Boolean {
        if (closed) return false
        if (!skipPermissionAndWifiChecksForTest) {
            if (!WifiPermissions.hasPermission(appCtx)) {
                logger.log("Wi-Fi Direct start aborted: missing permission ${WifiPermissions.requiredPermission()}")
                listener.onFailed("Нет разрешения на поиск устройств по Wi-Fi")
                return false
            }
            if (!WifiPermissions.isWifiEnabled(appCtx)) {
                logger.log("Wi-Fi Direct start aborted: Wi-Fi is disabled")
                listener.onFailed("Включите Wi-Fi на телефоне")
                return false
            }
        }
        val mgr = manager
        if (mgr == null) {
            logger.log("Wi-Fi Direct start aborted: WifiP2pManager unavailable")
            listener.onFailed("Wi-Fi Direct не поддерживается устройством")
            return false
        }
        val ch = mgr.initialize(appCtx, Looper.getMainLooper()) {
            logger.log("Wi-Fi Direct channel disconnected")
        }
        if (ch == null) {
            logger.log("Wi-Fi Direct initialize returned null channel")
            listener.onFailed("Не удалось инициализировать Wi-Fi Direct")
            return false
        }
        channel = ch

        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appCtx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            appCtx.registerReceiver(receiver, filter)
        }
        receiverRegistered = true

        logger.log(
            "Wi-Fi Direct start: targetName='${targetName ?: "*"}' " +
                "rememberedAddr='${rememberedAddress ?: "-"}' rememberedIp='${rememberedIp ?: "-"}'",
        )
        listener.onStatusUpdate(
            if (!targetName.isNullOrBlank()) "Поиск $targetName по Wi-Fi…" else "Поиск автомобиля по Wi-Fi…",
        )

        // Check if already connected to a Wi-Fi Direct group before waiting for discovery.
        runCatching { mgr.requestConnectionInfo(ch, ::onConnectionInfo) }
        // Start mDNS alongside P2P in case phone is already on the car's Wi-Fi / SoftAP.
        startMdnsDiscovery()
        scanning = true
        rescanRunnable.run()
        rescheduleDiscoveryTimeout(DISCOVERY_TIMEOUT_MS)
        return true
    }

    private fun rescheduleDiscoveryTimeout(delayMs: Long) {
        main.removeCallbacks(discoveryTimeoutRunnable)
        if (!closed && !carReported) {
            main.postDelayed(discoveryTimeoutRunnable, delayMs)
        }
    }

    fun stop(removeGroup: Boolean = false) {
        if (closed) return
        val hadPendingConnect = connectingAddress != null && !groupFormed
        closed = true
        scanning = false
        main.removeCallbacks(rescanRunnable)
        main.removeCallbacks(p2pIpRetryRunnable)
        main.removeCallbacks(staleGroupResetRunnable)
        main.removeCallbacks(discoveryTimeoutRunnable)
        stopActiveP2pIpDiscovery()
        stopMdnsDiscovery()
        if (receiverRegistered) {
            receiverRegistered = false
            runCatching { appCtx.unregisterReceiver(receiver) }
        }
        val ch = channel
        channel = null
        if (ch == null) return
        val channelClosed = AtomicBoolean(false)
        val closeChannel = {
            if (channelClosed.compareAndSet(false, true) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                runCatching { ch.close() }
            }
        }
        if (hadPendingConnect) {
            runCatching {
                manager?.cancelConnect(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        logger.log("Wi-Fi cancelConnect: ok")
                        closeChannel()
                    }

                    override fun onFailure(reason: Int) {
                        logger.log("Wi-Fi cancelConnect failed: reason=$reason")
                        closeChannel()
                    }
                })
            }.onFailure {
                logger.log("Wi-Fi cancelConnect threw: ${it.message}")
                closeChannel()
            }
            main.postDelayed({ closeChannel() }, REMOVE_GROUP_CLOSE_FALLBACK_MS)
        } else if (removeGroup) {
            runCatching {
                manager?.removeGroup(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        logger.log("Wi-Fi removeGroup: ok")
                        closeChannel()
                    }

                    override fun onFailure(reason: Int) {
                        logger.log("Wi-Fi removeGroup failed: reason=$reason")
                        closeChannel()
                    }
                })
            }.onFailure {
                logger.log("Wi-Fi removeGroup threw: ${it.message}")
                closeChannel()
            }
            main.postDelayed({ closeChannel() }, REMOVE_GROUP_CLOSE_FALLBACK_MS)
        } else {
            closeChannel()
        }
    }

    private fun onPeerList(list: WifiP2pDeviceList) {
        if (closed || carReported || groupFormed) return
        val peers = list.deviceList.mapNotNull { dev ->
            val name = dev.deviceName?.trim().orEmpty()
            if (name.isEmpty()) return@mapNotNull null
            seenDevices[dev.deviceAddress] = dev
            logger.log("Wi-Fi peer: '$name' addr=${dev.deviceAddress} type=${dev.primaryDeviceType} status=${dev.status}")
            DiscoveredWifiPeer(
                name = name,
                address = dev.deviceAddress,
                primaryDeviceType = dev.primaryDeviceType,
                status = dev.status,
            )
        }
        if (connectingAddress != null) return
        val match = WifiPeerMatcher.selectBestPeer(peers, targetName, rememberedAddress) ?: return
        if (match.status == WifiP2pDevice.CONNECTED) {
            logger.log("Wi-Fi peer '${match.name}' is already CONNECTED -- requesting connection info instead of connect()")
            val ch = channel ?: return
            runCatching { manager?.requestConnectionInfo(ch, ::onConnectionInfo) }
            return
        }
        connectToPeer(match)
    }

    private fun connectToPeer(peer: DiscoveredWifiPeer) {
        val ch = channel ?: return
        val dev = seenDevices[peer.address]
        connectingAddress = peer.address
        connectedPeerName = peer.name
        scanning = false
        main.removeCallbacks(rescanRunnable)
        rescheduleDiscoveryTimeout(CONNECT_STAGE_TIMEOUT_MS)
        val config = WifiP2pConfig().apply {
            deviceAddress = peer.address
            groupOwnerIntent = 0 // least inclined to become GO; prefers head unit as Group Owner
            if (dev == null || dev.wpsPbcSupported()) {
                wps.setup = WpsInfo.PBC
            }
        }
        logger.log("Wi-Fi connecting to '${peer.name}' (${peer.address}), wps=${config.wps.setup}")
        listener.onStatusUpdate("Подключение к ${peer.name}…")
        listener.onPeerConnected(peer.name, peer.address)
        runCatching {
            manager?.connect(ch, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    logger.log("Wi-Fi connect('${peer.name}') initiated ok")
                }

                override fun onFailure(reason: Int) {
                    logger.log("Wi-Fi connect('${peer.name}') failed: reason=$reason")
                    connectingAddress = null
                    if (!closed && !carReported && !groupFormed) {
                        scanning = true
                        main.postDelayed(rescanRunnable, 2_000L)
                    }
                }
            })
        }.onFailure {
            logger.log("Wi-Fi connect threw: ${it.message}")
            connectingAddress = null
        }
    }

    private fun onConnectionInfo(info: WifiP2pInfo) {
        if (closed) return
        if (info.groupFormed) {
            if (groupFormed && carReported) return
            val ch = channel
            val needsGroupVerification = !groupFormed && !targetName.isNullOrBlank() && connectingAddress == null && ch != null
            if (needsGroupVerification) {
                // Verify pre-existing P2P group belongs to the scanned target before using it.
                runCatching {
                    manager?.requestGroupInfo(ch) { group: WifiP2pGroup? ->
                        if (closed || carReported) return@requestGroupInfo
                        val matches = groupMatchesTarget(group, targetName)
                        logger.log(
                            "Wi-Fi pre-existing group check: owner='${group?.owner?.deviceName}' " +
                                "clients=${group?.clientList?.map { it.deviceName }} target='$targetName' matches=$matches",
                        )
                        if (matches) {
                            proceedWithFormedGroup(info, fromPreExistingGroup = true)
                        } else {
                            logger.log("Wi-Fi ignoring unrelated pre-existing P2P group while waiting for '$targetName'")
                        }
                    }
                }.onFailure {
                    logger.log("Wi-Fi requestGroupInfo failed: ${it.message}")
                }
                return
            }
            proceedWithFormedGroup(info, fromPreExistingGroup = false)
        } else if (groupFormed) {
            groupFormed = false
            p2pDiscoveryStarted = false
            p2pDiscoveryLocalHost = null
            main.removeCallbacks(p2pIpRetryRunnable)
            main.removeCallbacks(staleGroupResetRunnable)
            stopActiveP2pIpDiscovery()
            if (carReported) {
                logger.log("Wi-Fi Direct group lost")
                listener.onGroupLost()
            } else if (!staleResetInProgress) {
                logger.log("Wi-Fi Direct group dropped before car became reachable -- resuming discovery")
                connectingAddress = null
                scanning = true
                main.removeCallbacks(rescanRunnable)
                main.postDelayed(rescanRunnable, 1_500L)
            }
        }
    }

    private fun groupMatchesTarget(group: WifiP2pGroup?, expectedName: String?): Boolean {
        if (expectedName.isNullOrBlank()) return true
        if (group == null) return false
        if (WifiPeerMatcher.nameMatchesTarget(group.owner?.deviceName, expectedName)) return true
        if (group.clientList?.any { WifiPeerMatcher.nameMatchesTarget(it.deviceName, expectedName) } == true) return true
        return WifiPeerMatcher.nameMatchesTarget(group.networkName, expectedName)
    }

    private fun proceedWithFormedGroup(info: WifiP2pInfo, fromPreExistingGroup: Boolean) {
        if (closed || carReported) return
        val ownerHost = info.groupOwnerAddress?.hostAddress
        val localP2p = localP2pAddressProvider()
        val localHost = localP2p?.hostAddress
        val alreadyActiveForSameIface = groupFormed && p2pDiscoveryStarted &&
            (localHost == null || localHost == p2pDiscoveryLocalHost)
        if (alreadyActiveForSameIface) {
            return
        }

        groupFormed = true
        scanning = false
        main.removeCallbacks(rescanRunnable)
        logger.log(
            "Wi-Fi group formed: isGroupOwner=${info.isGroupOwner} owner=$ownerHost " +
                "localP2p=$localHost preExisting=$fromPreExistingGroup",
        )
        if (!info.isGroupOwner && !ownerHost.isNullOrBlank()) {
            reportCarReachable(ownerHost, localP2p, connectedPeerName ?: targetName ?: "CarbitLink")
            return
        }

        // Phone owns the P2P group: restart NsdManager now that p2p-wlan0-0 exists,
        // and launch active p2p-bound mDNS + TCP 10930 discovery in parallel.
        p2pDiscoveryStarted = true
        p2pDiscoveryLocalHost = localHost
        rescheduleDiscoveryTimeout(GROUP_IP_DISCOVERY_TIMEOUT_MS)
        listener.onStatusUpdate("Поиск IP магнитолы в Wi-Fi группе…")
        restartMdnsDiscovery()
        if (localP2p != null) {
            startActiveP2pIpDiscovery(localP2p)
        } else {
            main.removeCallbacks(p2pIpRetryRunnable)
            main.postDelayed(p2pIpRetryRunnable, P2P_IFACE_RETRY_MS)
        }

        if (!groupResetAttempted) {
            val resetDelayMs = if (fromPreExistingGroup) {
                STALE_PREEXISTING_GROUP_RESET_MS
            } else {
                STALE_FORMED_GROUP_RESET_MS
            }
            main.removeCallbacks(staleGroupResetRunnable)
            main.postDelayed(staleGroupResetRunnable, resetDelayMs)
        }
    }

    private fun startActiveP2pIpDiscovery(localP2p: Inet4Address) {
        if (!enableActiveP2pProbing || closed || carReported) return
        p2pDiscoveryLocalHost = localP2p.hostAddress
        stopActiveP2pIpDiscovery()

        val carLabel = connectedPeerName ?: targetName ?: "CarbitLink"
        val querier = P2pMdnsQuerier(
            localAddress = localP2p,
            logger = logger,
            onResolved = { svc ->
                main.post {
                    reportCarReachable(
                        host = svc.host,
                        localAddress = localP2p,
                        carName = carLabel,
                    )
                }
            },
        )
        p2pMdnsQuerier = querier
        querier.start()

        val prober = P2pCarIpProber(
            localAddress = localP2p,
            preferredHost = rememberedIp,
            logger = logger,
            networkBinder = { socket ->
                WifiNetworkDiagnostics.bindSocketToP2pNetwork(appCtx, socket, localP2p, logger)
            },
            onFound = { host ->
                main.post {
                    reportCarReachable(
                        host = host,
                        localAddress = localP2p,
                        carName = carLabel,
                    )
                }
            },
        )
        p2pIpProber = prober
        prober.start()
    }

    private fun stopActiveP2pIpDiscovery() {
        p2pMdnsQuerier?.stop()
        p2pMdnsQuerier = null
        p2pIpProber?.stop()
        p2pIpProber = null
    }

    private fun restartMdnsDiscovery() {
        stopMdnsDiscovery()
        startMdnsDiscovery()
    }

    private fun startMdnsDiscovery() {
        if (nsdListener != null || closed) return
        val nsdManager = nsd ?: return
        acquireMulticastLock()
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                logger.log("mDNS discovery started: $serviceType")
            }

            override fun onDiscoveryStopped(serviceType: String) {}

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                logger.log("mDNS start failed: code=$errorCode")
                nsdListener = null
                releaseMulticastLock()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (closed || carReported) return
                logger.log("mDNS found: '${serviceInfo.serviceName}' type=${serviceInfo.serviceType}")
                @Suppress("DEPRECATION")
                nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                        logger.log("mDNS resolve failed for '${info.serviceName}': code=$errorCode")
                    }

                    override fun onServiceResolved(info: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        val host = info.host?.hostAddress ?: return
                        val svcName = info.serviceName?.takeIf { it.isNotBlank() }
                        logger.log("mDNS resolved: '$svcName' -> $host:${info.port}")
                        if (!closed && !carReported) {
                            val localP2p = localP2pAddressProvider()
                            val localHost = localP2p?.hostAddress
                            if (groupFormed && localHost != null &&
                                (host == localHost || !P2pMdnsQuerier.isAcceptableP2pPeerIp(host, localHost))
                            ) {
                                logger.log("mDNS ignored out-of-subnet service '$svcName' -> $host (localP2p=$localHost)")
                                return
                            }
                            val expected = targetName?.trim()?.takeIf { it.isNotEmpty() }
                            if (groupFormed || expected == null || WifiPeerMatcher.nameMatchesTarget(svcName, expected)) {
                                main.post {
                                    reportCarReachable(
                                        host = host,
                                        localAddress = localP2p,
                                        carName = connectedPeerName ?: expected ?: svcName ?: "CarbitLink",
                                    )
                                }
                            }
                        }
                    }
                })
            }
        }
        nsdListener = l
        runCatching {
            nsdManager.discoverServices(EASYCONN_MDNS_TYPE, NsdManager.PROTOCOL_DNS_SD, l)
        }.onFailure {
            logger.log("mDNS discoverServices threw: ${it.message}")
            nsdListener = null
            releaseMulticastLock()
        }
    }

    private fun stopMdnsDiscovery() {
        val l = nsdListener
        nsdListener = null
        if (l != null) {
            runCatching { nsd?.stopServiceDiscovery(l) }
        }
        releaseMulticastLock()
    }

    private fun acquireMulticastLock() {
        if (multicastLock?.isHeld == true) return
        runCatching {
            val wm = appCtx.getSystemService(WifiManager::class.java) ?: return
            val lock = wm.createMulticastLock("aurolink:mdns").apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
            logger.log("mDNS MulticastLock acquired")
        }.onFailure {
            logger.log("mDNS MulticastLock unavailable: ${it.message}")
        }
    }

    private fun releaseMulticastLock() {
        multicastLock?.let { lock ->
            runCatching { if (lock.isHeld) lock.release() }
        }
        multicastLock = null
    }

    private fun reportCarReachable(host: String, localAddress: InetAddress?, carName: String) {
        if (closed || carReported) return
        carReported = true
        scanning = false
        main.removeCallbacks(rescanRunnable)
        main.removeCallbacks(p2pIpRetryRunnable)
        main.removeCallbacks(staleGroupResetRunnable)
        main.removeCallbacks(discoveryTimeoutRunnable)
        stopActiveP2pIpDiscovery()
        stopMdnsDiscovery()
        logger.log("Wi-Fi car reachable: host=$host local=${localAddress?.hostAddress} name='$carName'")
        listener.onCarReachable(host, localAddress, carName)
    }

    companion object {
        private const val EASYCONN_MDNS_TYPE = "_EasyConn._tcp."
        private const val RESCAN_INTERVAL_MS = 6_000L
        private const val BUSY_RECOVERY_RETRY_MS = 1_500L
        private const val DISCOVERY_TIMEOUT_MS = 45_000L
        private const val CONNECT_STAGE_TIMEOUT_MS = 25_000L
        private const val GROUP_IP_DISCOVERY_TIMEOUT_MS = 30_000L
        private const val POST_RESET_TIMEOUT_MS = 30_000L
        private const val P2P_IFACE_RETRY_MS = 500L
        private const val STALE_PREEXISTING_GROUP_RESET_MS = 8_000L
        private const val STALE_FORMED_GROUP_RESET_MS = 12_000L
        private const val STALE_RESET_SETTLE_MS = 1_200L
        private const val STALE_RESET_CALLBACK_FALLBACK_MS = 2_500L
        private const val REMOVE_GROUP_CLOSE_FALLBACK_MS = 1_500L

        /** Returns the phone's IPv4 address on the Wi-Fi Direct (`p2p*`) interface, if active. */
        fun findP2pIpv4Address(): Inet4Address? = runCatching {
            NetworkInterface.getNetworkInterfaces()
                ?.toList()
                .orEmpty()
                .filter { it.name.startsWith("p2p", ignoreCase = true) }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress }
        }.getOrNull()
    }
}
