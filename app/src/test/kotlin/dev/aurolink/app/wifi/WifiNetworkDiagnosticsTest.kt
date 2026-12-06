package dev.aurolink.app.wifi

import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.NetworkCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import java.net.InetAddress

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WifiNetworkDiagnosticsTest {

    @Suppress("DEPRECATION")
    private fun connectedInfo(type: Int) =
        ShadowNetworkInfo.newInstance(
            android.net.NetworkInfo.DetailedState.CONNECTED,
            type,
            0,
            true,
            android.net.NetworkInfo.State.CONNECTED,
        )

    @Test
    fun `isVpnActive detects active TRANSPORT_VPN network and returns false otherwise`() {
        val app = RuntimeEnvironment.getApplication()
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val shadowCm = shadowOf(cm)
        shadowCm.clearAllNetworks()

        val wifiNet = ShadowNetwork.newInstance(101)
        val wifiCaps = ShadowNetworkCapabilities.newInstance()
        shadowOf(wifiCaps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        @Suppress("DEPRECATION")
        shadowCm.addNetwork(wifiNet, connectedInfo(ConnectivityManager.TYPE_WIFI))
        shadowCm.setNetworkCapabilities(wifiNet, wifiCaps)

        assertFalse("Expected isVpnActive=false when only Wi-Fi is active", WifiNetworkDiagnostics.isVpnActive(app))

        val vpnNet = ShadowNetwork.newInstance(102)
        val vpnCaps = ShadowNetworkCapabilities.newInstance()
        shadowOf(vpnCaps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        @Suppress("DEPRECATION")
        shadowCm.addNetwork(vpnNet, connectedInfo(ConnectivityManager.TYPE_VPN))
        shadowCm.setNetworkCapabilities(vpnNet, vpnCaps)

        assertTrue("Expected isVpnActive=true when TRANSPORT_VPN is active", WifiNetworkDiagnostics.isVpnActive(app))
    }

    @Test
    fun `findNetworkForLocalAddress selects non-VPN P2P network and skips VPN networks`() {
        val app = RuntimeEnvironment.getApplication()
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val shadowCm = shadowOf(cm)
        shadowCm.clearAllNetworks()

        val vpnNet = ShadowNetwork.newInstance(201)
        val vpnCaps = ShadowNetworkCapabilities.newInstance()
        shadowOf(vpnCaps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        val vpnLinks = LinkProperties().apply { interfaceName = "tun0" }
        @Suppress("DEPRECATION")
        shadowCm.addNetwork(vpnNet, connectedInfo(ConnectivityManager.TYPE_VPN))
        shadowCm.setNetworkCapabilities(vpnNet, vpnCaps)
        shadowCm.setLinkProperties(vpnNet, vpnLinks)

        val p2pLocal = InetAddress.getByName("192.168.49.1")
        assertNull(
            "Must never select VPN network for P2P local address",
            WifiNetworkDiagnostics.findNetworkForLocalAddress(app, p2pLocal),
        )

        val p2pNet = ShadowNetwork.newInstance(202)
        val p2pCaps = ShadowNetworkCapabilities.newInstance()
        shadowOf(p2pCaps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        val p2pLinks = LinkProperties().apply {
            interfaceName = "p2p-wlan0-0"
            val ctor = LinkAddress::class.java.getDeclaredConstructor(InetAddress::class.java, Int::class.javaPrimitiveType)
            ctor.isAccessible = true
            setLinkAddresses(listOf(ctor.newInstance(p2pLocal, 24)))
        }
        @Suppress("DEPRECATION")
        shadowCm.addNetwork(p2pNet, connectedInfo(ConnectivityManager.TYPE_WIFI))
        shadowCm.setNetworkCapabilities(p2pNet, p2pCaps)
        shadowCm.setLinkProperties(p2pNet, p2pLinks)

        val matched = WifiNetworkDiagnostics.findNetworkForLocalAddress(app, p2pLocal)
        assertNotNull("Expected matching non-VPN P2P Network", matched)
        assertEquals(p2pNet, matched)
    }

    @Test
    fun `summarizeActiveNetworks reports vpn flag and cmP2p status cleanly`() {
        val app = RuntimeEnvironment.getApplication()
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val shadowCm = shadowOf(cm)
        shadowCm.clearAllNetworks()

        val vpnNet = ShadowNetwork.newInstance(301)
        val vpnCaps = ShadowNetworkCapabilities.newInstance()
        shadowOf(vpnCaps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        @Suppress("DEPRECATION")
        shadowCm.addNetwork(vpnNet, connectedInfo(ConnectivityManager.TYPE_VPN))
        shadowCm.setNetworkCapabilities(vpnNet, vpnCaps)

        val summary = WifiNetworkDiagnostics.summarizeActiveNetworks(app)
        assertTrue("Expected vpn=true in '$summary'", summary.contains("vpn=true"))
        assertTrue("Expected cmP2p=false in '$summary'", summary.contains("cmP2p=false"))
    }
}
