package dev.aurolink.app.wifi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WifiPeerMatcherTest {

    @Test
    fun `matches exact QR device name case-insensitively`() {
        val peers = listOf(
            DiscoveredWifiPeer("LivingRoomTV", "aa:bb:cc:dd:ee:01", "7-0050F204-1"),
            DiscoveredWifiPeer("Android_2a6d", "aa:bb:cc:dd:ee:02", "10-0050F204-5"),
        )
        val match = WifiPeerMatcher.selectBestPeer(peers, targetName = "android_2A6D")
        assertEquals("Android_2a6d", match?.name)
    }

    @Test
    fun `matches DIRECT-prefixed peer name containing QR target`() {
        val peers = listOf(
            DiscoveredWifiPeer("DIRECT-8f-Android_2a6d", "aa:bb:cc:dd:ee:02", "8-0050F204-1"),
        )
        val match = WifiPeerMatcher.selectBestPeer(peers, targetName = "Android_2a6d")
        assertEquals("DIRECT-8f-Android_2a6d", match?.name)
    }

    @Test
    fun `falls back to remembered MAC address if name changed`() {
        val peers = listOf(
            DiscoveredWifiPeer("Car_NewName", "AA:BB:CC:DD:EE:99", "8-0050F204-1"),
        )
        val match = WifiPeerMatcher.selectBestPeer(
            peers = peers,
            targetName = "Android_2a6d",
            rememberedAddress = "aa:bb:cc:dd:ee:99",
        )
        assertEquals("Car_NewName", match?.name)
    }

    @Test
    fun `does not falsely match short unrelated peer name against longer QR target`() {
        val peers = listOf(
            DiscoveredWifiPeer("Android", "11:22:33:44:55:00", "10-0050F204-5"),
        )
        assertNull(WifiPeerMatcher.selectBestPeer(peers, targetName = "Android_2a6d"))
    }

    @Test
    fun `without QR target picks Carbit head unit but ignores unrelated phones`() {
        val phonesOnly = listOf(
            DiscoveredWifiPeer("Galaxy S24", "11:22:33:44:55:66", "10-0050F204-5"),
        )
        assertNull(WifiPeerMatcher.selectBestPeer(phonesOnly, targetName = null))

        val withCar = phonesOnly + DiscoveredWifiPeer("Android_2a6d", "aa:bb:cc:dd:ee:02", "10-0050F204-5")
        assertEquals("Android_2a6d", WifiPeerMatcher.selectBestPeer(withCar, targetName = null)?.name)
    }
}
