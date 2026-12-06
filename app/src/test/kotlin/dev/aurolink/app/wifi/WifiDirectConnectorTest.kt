package dev.aurolink.app.wifi

import android.content.Context
import android.net.nsd.NsdManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Looper
import dev.aurolink.app.diagnostics.DiagnosticLogger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.atLeast
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WifiDirectConnectorTest {

    private var activeConnector: WifiDirectConnector? = null

    @After
    fun tearDown() {
        activeConnector?.stop(removeGroup = false)
        activeConnector = null
    }

    @Test
    fun `restarts NsdManager mDNS discovery when P2P group forms after initial start`() {
        val env = createConnector(targetName = "Android_2a6d")
        env.startConnector()

        // Initial mDNS start happened before P2P group formed.
        verify(env.nsd, times(1)).discoverServices(anyString(), anyInt(), any(NsdManager.DiscoveryListener::class.java))

        // Group forms with phone as Group Owner.
        env.deliverConnectionInfo(groupFormed = true, isGroupOwner = true, ownerIp = "192.168.49.1", preExistingMatch = true)

        // NsdManager MUST be stopped and restarted now that p2p interface exists.
        verify(env.nsd, times(1)).stopServiceDiscovery(any(NsdManager.DiscoveryListener::class.java))
        verify(env.nsd, times(2)).discoverServices(anyString(), anyInt(), any(NsdManager.DiscoveryListener::class.java))

        // Duplicate WIFI_P2P_CONNECTION_CHANGED callback must NOT needlessly restart mDNS a third time.
        env.deliverConnectionInfo(groupFormed = true, isGroupOwner = true, ownerIp = "192.168.49.1", preExistingMatch = true)
        verify(env.nsd, times(2)).discoverServices(anyString(), anyInt(), any(NsdManager.DiscoveryListener::class.java))
    }

    @Test
    fun `stops rescanning and never calls connect on already-connected peer after pre-existing group matches`() {
        val env = createConnector(targetName = "Android_2a6d")
        env.startConnector()
        verify(env.p2p, times(1)).discoverPeers(any(), any())

        // Pre-existing group already contains Android_2a6d.
        env.deliverConnectionInfo(groupFormed = true, isGroupOwner = true, ownerIp = "192.168.49.1", preExistingMatch = true)

        // Advance time by 7s (past RESCAN_INTERVAL_MS=6s, before stale-group reset at 8s).
        shadowOf(Looper.getMainLooper()).idleFor(7, TimeUnit.SECONDS)
        verify(env.p2p, times(1)).discoverPeers(any(), any())

        // Even if a stale peer list arrives with Android_2a6d status=CONNECTED (0), connect() must NOT be called.
        env.deliverPeerList("Android_2a6d", "a6:04:50:9a:76:1f", WifiP2pDevice.CONNECTED)
        verify(env.p2p, never()).connect(any(), any(WifiP2pConfig::class.java), any())
    }

    @Test
    fun `resets stale pre-existing P2P group and restarts discovery if car never responds`() {
        val env = createConnector(targetName = "Android_2a6d")
        doAnswer { inv ->
            val listener = inv.getArgument<WifiP2pManager.ActionListener>(1)
            listener.onSuccess()
            null
        }.`when`(env.p2p).removeGroup(any(), any())

        env.startConnector()
        env.deliverConnectionInfo(groupFormed = true, isGroupOwner = true, ownerIp = "192.168.49.1", preExistingMatch = true)

        // Advance past stale pre-existing group reset window (8s + 1.5s restart delay).
        shadowOf(Looper.getMainLooper()).idleFor(11, TimeUnit.SECONDS)

        verify(env.p2p, times(1)).removeGroup(any(), any())
        verify(env.p2p, atLeast(2)).discoverPeers(any(), any())
        assertTrue("Connector should not have failed yet during stale-group recovery", env.failedReasons.isEmpty())
    }

    @Test
    fun `reports distinct group-formed timeout error instead of peer-not-found`() {
        val env = createConnector(targetName = "Android_2a6d")
        doAnswer { inv ->
            inv.getArgument<WifiP2pManager.ActionListener>(1).onSuccess()
            null
        }.`when`(env.p2p).removeGroup(any(), any())

        env.startConnector()
        // First P2P connect -> groupFormed (not pre-existing)
        env.deliverPeerList("Android_2a6d", "a6:04:50:9a:76:1f", WifiP2pDevice.AVAILABLE)
        env.deliverConnectionInfo(groupFormed = true, isGroupOwner = true, ownerIp = "192.168.49.1", preExistingMatch = false)

        // Stale group reset runs after 12s + 1.2s settle -> re-forms group -> car still silent
        shadowOf(Looper.getMainLooper()).idleFor(15, TimeUnit.SECONDS)
        env.deliverPeerList("Android_2a6d", "a6:04:50:9a:76:1f", WifiP2pDevice.AVAILABLE)
        env.deliverConnectionInfo(groupFormed = true, isGroupOwner = true, ownerIp = "192.168.49.1", preExistingMatch = false)

        // Advance past post-reset timeout (30s)
        shadowOf(Looper.getMainLooper()).idleFor(35, TimeUnit.SECONDS)

        assertEquals(1, env.failedReasons.size)
        assertTrue(
            "Expected group-formed network error, got: ${env.failedReasons.first()}",
            env.failedReasons.first().contains("группа", ignoreCase = true) ||
                env.failedReasons.first().contains("сети", ignoreCase = true),
        )
    }

    @Test
    @Suppress("DEPRECATION")
    fun `NsdManager ignores resolved service IP outside active P2P subnet when group is formed`() {
        val env = createConnector(targetName = "Android_2a6d")
        var capturedListener: NsdManager.DiscoveryListener? = null
        doAnswer { inv ->
            capturedListener = inv.getArgument(2)
            null
        }.`when`(env.nsd).discoverServices(anyString(), anyInt(), any(NsdManager.DiscoveryListener::class.java))

        doAnswer { inv ->
            val info = inv.getArgument<android.net.nsd.NsdServiceInfo>(0)
            val resolveListener = inv.getArgument<NsdManager.ResolveListener>(1)
            resolveListener.onServiceResolved(info)
            null
        }.`when`(env.nsd).resolveService(any(), any())

        env.startConnector()
        env.deliverConnectionInfo(groupFormed = true, isGroupOwner = true, ownerIp = "192.168.49.1", preExistingMatch = true)

        val rogueInfo = android.net.nsd.NsdServiceInfo().apply {
            serviceName = "EasyConn"
            serviceType = "_EasyConn._tcp."
            @Suppress("DEPRECATION")
            host = InetAddress.getByName("10.0.0.55")
            port = 10930
        }
        capturedListener!!.onServiceFound(rogueInfo)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(
            "Expected out-of-subnet mDNS service 10.0.0.55 to be ignored while on 192.168.49.1/24",
            env.reachableHosts.isEmpty(),
        )

        val validInfo = android.net.nsd.NsdServiceInfo().apply {
            serviceName = "EasyConn"
            serviceType = "_EasyConn._tcp."
            @Suppress("DEPRECATION")
            host = InetAddress.getByName("192.168.49.41")
            port = 10930
        }
        capturedListener!!.onServiceFound(validInfo)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf("192.168.49.41"), env.reachableHosts)
    }

    @Test
    fun `stop cancels pending P2P connect invitation when group has not formed`() {
        val env = createConnector(targetName = "Android_2a6d")
        env.startConnector()
        env.deliverPeerList("Android_2a6d", "a6:04:50:9a:76:1f", WifiP2pDevice.AVAILABLE)

        // Timed out or stopped while connect() invitation is still in flight (groupFormed=false).
        env.connector.stop(removeGroup = true)

        verify(env.p2p, times(1)).cancelConnect(any(), any())
    }

    @Test
    fun `extends discovery timeout when P2P group forms late in discovery window`() {
        val env = createConnector(targetName = "Android_2a6d")
        env.startConnector()

        // Peer appears at 38s into the 45s initial discovery window, and group forms right after.
        shadowOf(Looper.getMainLooper()).idleFor(38, TimeUnit.SECONDS)
        env.deliverPeerList("Android_2a6d", "a6:04:50:9a:76:1f", WifiP2pDevice.AVAILABLE)
        env.deliverConnectionInfo(groupFormed = true, isGroupOwner = true, ownerIp = "192.168.49.1", preExistingMatch = false)

        // Advance 10 more seconds (48s total, past original 45s deadline): group must NOT be killed prematurely!
        shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)

        assertTrue(
            "Expected newly formed group to get its own IP discovery budget instead of failing at 45s; got: ${env.failedReasons}",
            env.failedReasons.isEmpty(),
        )
    }

    @Test
    fun `recovers from discoverPeers BUSY by cancelling stale P2P connect once`() {
        val env = createConnector(targetName = "Android_2a6d")
        var discoverCalls = 0
        doAnswer { inv ->
            discoverCalls++
            val listener = inv.getArgument<WifiP2pManager.ActionListener>(1)
            if (discoverCalls == 1) {
                listener.onFailure(WifiP2pManager.BUSY)
            } else {
                listener.onSuccess()
            }
            null
        }.`when`(env.p2p).discoverPeers(any(), any())
        doAnswer { inv ->
            inv.getArgument<WifiP2pManager.ActionListener>(1).onSuccess()
            null
        }.`when`(env.p2p).cancelConnect(any(), any())

        env.startConnector()
        shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS)

        verify(env.p2p, times(1)).cancelConnect(any(), any())
        verify(env.p2p, atLeast(2)).discoverPeers(any(), any())
    }

    private class TestEnv(
        val connector: WifiDirectConnector,
        val p2p: WifiP2pManager,
        val nsd: NsdManager,
        val failedReasons: MutableList<String>,
        val reachableHosts: MutableList<String>,
        private val onStart: () -> Unit,
        private val onConnInfo: (Boolean, Boolean, String, Boolean) -> Unit,
        private val onPeerList: (String, String, Int) -> Unit,
    ) {
        fun startConnector() = onStart()
        fun deliverConnectionInfo(
            groupFormed: Boolean,
            isGroupOwner: Boolean,
            ownerIp: String,
            preExistingMatch: Boolean,
        ) = onConnInfo(groupFormed, isGroupOwner, ownerIp, preExistingMatch)

        fun deliverPeerList(name: String, addr: String, devStatus: Int) = onPeerList(name, addr, devStatus)
    }

    private fun createConnector(targetName: String): TestEnv {
        val app = RuntimeEnvironment.getApplication()
        val p2p = mock(WifiP2pManager::class.java)
        val nsd = mock(NsdManager::class.java)
        val channel = mock(WifiP2pManager.Channel::class.java)
        `when`(p2p.initialize(any(Context::class.java), any(Looper::class.java), any())).thenReturn(channel)

        var pendingGroupCallback: WifiP2pManager.GroupInfoListener? = null
        doAnswer { inv ->
            pendingGroupCallback = inv.getArgument(1)
            null
        }.`when`(p2p).requestGroupInfo(any(), any())

        val failedReasons = mutableListOf<String>()
        val reachableHosts = mutableListOf<String>()
        val logger = DiagnosticLogger(app, "wifi-test")
        val connector = WifiDirectConnector(
            context = app,
            targetName = targetName,
            rememberedAddress = null,
            logger = logger,
            listener = object : WifiDirectConnector.Listener {
                override fun onStatusUpdate(detail: String) = Unit
                override fun onPeerConnected(peerName: String, peerAddress: String?) = Unit
                override fun onCarReachable(host: String, localAddress: InetAddress?, carName: String) {
                    reachableHosts += host
                }
                override fun onGroupLost() = Unit
                override fun onFailed(reason: String) {
                    failedReasons += reason
                }
            },
            rememberedIp = null,
            p2pManagerOverride = p2p,
            nsdManagerOverride = nsd,
            localP2pAddressProvider = { InetAddress.getByName("192.168.49.1") as Inet4Address },
            enableActiveP2pProbing = false,
            skipPermissionAndWifiChecksForTest = true,
        )
        activeConnector = connector

        val onConnInfoMethod = WifiDirectConnector::class.java
            .getDeclaredMethod("onConnectionInfo", WifiP2pInfo::class.java)
            .apply { isAccessible = true }
        val onPeerListMethod = WifiDirectConnector::class.java
            .getDeclaredMethod("onPeerList", WifiP2pDeviceList::class.java)
            .apply { isAccessible = true }

        return TestEnv(
            connector = connector,
            p2p = p2p,
            nsd = nsd,
            failedReasons = failedReasons,
            reachableHosts = reachableHosts,
            onStart = { assertTrue(connector.start()) },
            onConnInfo = { formed, isGo, ownerIp, preExistingMatch ->
                val info = WifiP2pInfo().apply {
                    groupFormed = formed
                    isGroupOwner = isGo
                    groupOwnerAddress = InetAddress.getByName(ownerIp)
                }
                onConnInfoMethod.invoke(connector, info)
                val cb = pendingGroupCallback
                pendingGroupCallback = null
                if (cb != null) {
                    val group = mock(WifiP2pGroup::class.java)
                    val client = WifiP2pDevice().apply {
                        deviceName = if (preExistingMatch) targetName else "OtherDevice"
                        deviceAddress = "a6:04:50:9a:76:1f"
                    }
                    `when`(group.clientList).thenReturn(listOf(client))
                    cb.onGroupInfoAvailable(group)
                }
            },
            onPeerList = { name, addr, devStatus ->
                val dev = WifiP2pDevice().apply {
                    deviceName = name
                    deviceAddress = addr
                    status = devStatus
                }
                val list = mock(WifiP2pDeviceList::class.java)
                `when`(list.deviceList).thenReturn(listOf(dev))
                onPeerListMethod.invoke(connector, list)
            },
        )
    }
}
