package dev.aurolink.app.aa

import java.lang.reflect.Method
import java.net.Socket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AaSessionProbeTransportConfigTest {

    @Test
    fun `Android Auto sockets disable Nagle for small acknowledgements`() {
        val socket = companionMethod("createSocket").invoke(AaSessionProbe.Companion) as Socket
        socket.use {
            assertTrue(it.tcpNoDelay)
        }
    }

    @Test
    fun `media setup grants channel appropriate unacknowledged windows`() {
        val method = companionMethod("maxUnackedForChannel", Int::class.javaPrimitiveType!!)

        assertEquals(10, method.invoke(AaSessionProbe.Companion, AaServiceDiscovery.CHANNEL_MEDIA_SINK_VIDEO))
        assertEquals(1, method.invoke(AaSessionProbe.Companion, AaServiceDiscovery.CHANNEL_MEDIA_SOURCE_MICROPHONE))
        assertEquals(16, method.invoke(AaSessionProbe.Companion, AaServiceDiscovery.CHANNEL_MEDIA_SINK_MEDIA_AUDIO))
    }

    private fun companionMethod(name: String, vararg parameterTypes: Class<*>): Method {
        val methods = AaSessionProbe.Companion::class.java.declaredMethods.filter {
            it.name.startsWith(name) && it.parameterTypes.contentEquals(parameterTypes)
        }
        assertEquals("expected one production $name helper", 1, methods.size)
        return methods.single().apply { isAccessible = true }
    }
}
