package dev.aurolink.app.wifi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class P2pMdnsQuerierTest {

    @Test
    fun `builds valid RFC 6762 PTR query with QU and QM flags`() {
        val qu = P2pMdnsQuerier.buildPtrQuery("_EasyConn._tcp.local", unicastResponse = true)
        val qm = P2pMdnsQuerier.buildPtrQuery("_EasyConn._tcp.local", unicastResponse = false)

        // Header: id=0, flags=0, qdcount=1, ancount=0, nscount=0, arcount=0
        assertEquals(0x00, qu[4].toInt() and 0xFF)
        assertEquals(0x01, qu[5].toInt() and 0xFF)
        // Last 4 bytes: QTYPE=PTR(12), QCLASS=0x8001 (QU) or 0x0001 (QM)
        assertEquals(0x00, qu[qu.size - 4].toInt() and 0xFF)
        assertEquals(0x0C, qu[qu.size - 3].toInt() and 0xFF)
        assertEquals(0x80, qu[qu.size - 2].toInt() and 0xFF)
        assertEquals(0x01, qu[qu.size - 1].toInt() and 0xFF)

        assertEquals(0x00, qm[qm.size - 2].toInt() and 0xFF)
        assertEquals(0x01, qm[qm.size - 1].toInt() and 0xFF)
    }

    @Test
    fun `parses PTR SRV and A response with DNS name compression`() {
        val packet = buildEasyConnResponse(
            serviceName = "EasyConn",
            targetHost = "Android_2a6d.local",
            port = 10930,
            ipv4 = byteArrayOf(192.toByte(), 168.toByte(), 49, 41),
        )
        val parsed = P2pMdnsQuerier.parseResponse(
            data = packet,
            length = packet.size,
            senderHost = "192.168.49.41",
            localP2pHost = "192.168.49.1",
        )
        assertNotNull(parsed)
        assertEquals("192.168.49.41", parsed!!.host)
        assertEquals(10930, parsed.port)
        assertEquals("EasyConn", parsed.serviceName)
    }

    @Test
    fun `falls back to sender IPv4 in same subnet when A record is omitted`() {
        val packet = buildEasyConnResponse(
            serviceName = "EasyConn",
            targetHost = "Android_2a6d.local",
            port = 10930,
            ipv4 = null,
        )
        val parsed = P2pMdnsQuerier.parseResponse(
            data = packet,
            length = packet.size,
            senderHost = "192.168.49.41",
            localP2pHost = "192.168.49.1",
        )
        assertNotNull(parsed)
        assertEquals("192.168.49.41", parsed!!.host)
        assertEquals(10930, parsed.port)
    }

    @Test
    fun `rejects out-of-subnet A record and malformed compression loop`() {
        val wrongSubnet = buildEasyConnResponse(
            serviceName = "EasyConn",
            targetHost = "Other.local",
            port = 10930,
            ipv4 = byteArrayOf(10, 0, 0, 55),
        )
        assertNull(
            P2pMdnsQuerier.parseResponse(
                data = wrongSubnet,
                length = wrongSubnet.size,
                senderHost = "10.0.0.55",
                localP2pHost = "192.168.49.1",
            ),
        )

        // DNS compression pointer pointing to itself (offset 12 -> 0xC00C)
        val loopPacket = byteArrayOf(
            0x00, 0x00, 0x84.toByte(), 0x00,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00,
            0xC0.toByte(), 0x0C, 0x00, 0x0C, 0x00, 0x01,
            0x00, 0x00, 0x00, 0x78, 0x00, 0x02, 0xC0.toByte(), 0x0C,
        )
        assertNull(
            P2pMdnsQuerier.parseResponse(
                data = loopPacket,
                length = loopPacket.size,
                senderHost = "192.168.49.41",
                localP2pHost = "192.168.49.1",
            ),
        )
    }

    @Test
    fun `rejects mDNS response from off-subnet sender even when A record matches P2P subnet`() {
        val packet = buildEasyConnResponse(
            serviceName = "EasyConn",
            targetHost = "Android_2a6d.local",
            port = 10930,
            ipv4 = byteArrayOf(192.toByte(), 168.toByte(), 49, 41),
        )
        // Reproduces real-car log: packet arrived over another interface (192.168.225.218)
        // advertising a cached 192.168.49.41 A-record before p2p-wlan0-0 was ready.
        assertNull(
            "Must ignore mDNS response whose sender IP is outside the active P2P /24 subnet",
            P2pMdnsQuerier.parseResponse(
                data = packet,
                length = packet.size,
                senderHost = "192.168.225.218",
                localP2pHost = "192.168.49.1",
            ),
        )
    }

    @Test
    fun `parses TXT ip and packagename records when A record is omitted`() {
        val packet = buildEasyConnResponse(
            serviceName = "EasyConn",
            targetHost = "Android_2a6d.local",
            port = 10930,
            ipv4 = null,
            txtEntries = listOf("ip=192.168.49.41", "packagename=net.easyconn.carman.wws"),
        )
        val parsed = P2pMdnsQuerier.parseResponse(
            data = packet,
            length = packet.size,
            senderHost = "192.168.49.50",
            localP2pHost = "192.168.49.1",
        )
        assertNotNull(parsed)
        assertEquals("192.168.49.41", parsed!!.host)
        assertEquals(10930, parsed.port)
        assertEquals("net.easyconn.carman.wws", parsed.packageName)
    }

    @Test
    fun `active UDP querier resolves service from live responder`() {
        val responder = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val responderPort = responder.localPort
        val replyBytes = buildEasyConnResponse(
            serviceName = "EasyConn",
            targetHost = "Car.local",
            port = 10930,
            ipv4 = byteArrayOf(127, 0, 0, 2),
        )
        val serverThread = Thread {
            try {
                responder.soTimeout = 3_000
                val buf = ByteArray(1500)
                val req = DatagramPacket(buf, buf.size)
                responder.receive(req)
                val resp = DatagramPacket(replyBytes, replyBytes.size, req.address, req.port)
                responder.send(resp)
            } catch (_: Exception) {
            } finally {
                responder.close()
            }
        }.apply { isDaemon = true; start() }

        val found = AtomicReference<P2pMdnsQuerier.ResolvedService?>()
        val latch = CountDownLatch(1)
        val querier = P2pMdnsQuerier(
            localAddress = InetAddress.getByName("127.0.0.1") as Inet4Address,
            logger = null,
            mdnsTargetHost = "127.0.0.1",
            mdnsPort = responderPort,
            enableMulticastListener = false,
            queryIntervalMs = 200L,
            onResolved = { svc ->
                found.set(svc)
                latch.countDown()
            },
        )
        try {
            querier.start()
            assertTrue("Expected live mDNS querier to resolve service", latch.await(3, TimeUnit.SECONDS))
            assertEquals("127.0.0.2", found.get()?.host)
            assertEquals(10930, found.get()?.port)
        } finally {
            querier.stop()
            serverThread.join(1_000)
        }
    }

    private fun buildEasyConnResponse(
        serviceName: String,
        targetHost: String,
        port: Int,
        ipv4: ByteArray?,
        txtEntries: List<String> = emptyList(),
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val d = DataOutputStream(out)
        val arCount = 1 + (if (ipv4 != null) 1 else 0) + (if (txtEntries.isNotEmpty()) 1 else 0)
        // Header: QR=1, AA=1 (0x8400), QD=0, AN=1, NS=0, AR=arCount
        d.writeShort(0x0000)
        d.writeShort(0x8400)
        d.writeShort(0)
        d.writeShort(1)
        d.writeShort(0)
        d.writeShort(arCount)

        // Answer: PTR _EasyConn._tcp.local -> <serviceName>._EasyConn._tcp.local (with compression ptr!)
        val serviceTypeOffset = out.size()
        writeDnsName(d, "_EasyConn._tcp.local")
        d.writeShort(12) // PTR
        d.writeShort(1)  // IN
        d.writeInt(120)
        val ptrRdata = ByteArrayOutputStream().also { buf ->
            val dd = DataOutputStream(buf)
            val labelBytes = serviceName.toByteArray(Charsets.UTF_8)
            dd.writeByte(labelBytes.size)
            dd.write(labelBytes)
            dd.writeShort(0xC000 or serviceTypeOffset)
        }.toByteArray()
        d.writeShort(ptrRdata.size)
        val instanceOffset = out.size()
        d.write(ptrRdata)

        // Additional 1: SRV <instance> -> port, targetHost
        d.writeShort(0xC000 or instanceOffset)
        d.writeShort(33) // SRV
        d.writeShort(1)
        d.writeInt(120)
        val srvRdata = ByteArrayOutputStream().also { buf ->
            val dd = DataOutputStream(buf)
            dd.writeShort(0) // priority
            dd.writeShort(0) // weight
            dd.writeShort(port)
            writeDnsName(dd, targetHost)
        }.toByteArray()
        d.writeShort(srvRdata.size)
        val targetOffset = out.size() + 6
        d.write(srvRdata)

        // Additional 2: A <targetHost> -> ipv4
        if (ipv4 != null) {
            d.writeShort(0xC000 or targetOffset)
            d.writeShort(1) // A
            d.writeShort(1)
            d.writeInt(120)
            d.writeShort(4)
            d.write(ipv4)
        }

        // Additional 3: TXT <instance> -> length-prefixed key=value entries
        if (txtEntries.isNotEmpty()) {
            d.writeShort(0xC000 or instanceOffset)
            d.writeShort(16) // TXT
            d.writeShort(1)
            d.writeInt(120)
            val txtRdata = ByteArrayOutputStream().also { buf ->
                for (entry in txtEntries) {
                    val b = entry.toByteArray(Charsets.UTF_8)
                    buf.write(b.size)
                    buf.write(b)
                }
            }.toByteArray()
            d.writeShort(txtRdata.size)
            d.write(txtRdata)
        }
        return out.toByteArray()
    }

    private fun writeDnsName(d: DataOutputStream, name: String) {
        for (part in name.split('.').filter { it.isNotEmpty() }) {
            val bytes = part.toByteArray(Charsets.UTF_8)
            d.writeByte(bytes.size)
            d.write(bytes)
        }
        d.writeByte(0)
    }
}
