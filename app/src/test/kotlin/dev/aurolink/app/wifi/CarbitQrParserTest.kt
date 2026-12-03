package dev.aurolink.app.wifi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarbitQrParserTest {

    @Test
    fun `parses real CarbitLink head unit QR URL`() {
        val raw = "http://www.carbit.com.cn/down5/227?modelid=39005&sn=gUaQ&action=8&name=Android_2a6d"
        val parsed = CarbitQrParser.parse(raw)!!

        assertEquals("Android_2a6d", parsed.deviceName)
        assertEquals("gUaQ", parsed.sessionSn)
        assertEquals("39005", parsed.modelId)
        assertEquals(8, parsed.action)
        assertEquals(raw, parsed.rawValue)
    }

    @Test
    fun `parses HTTPS easyconn URL with encoded spaces and redacts secret params`() {
        val raw = "https://easyconn.net/connect?channel=12345&uuid=AbCd&huName=Car+Link%2001&action=8&pwd=superSecret123&psk=mykey"
        val parsed = CarbitQrParser.parse(raw)!!

        assertEquals("Car Link 01", parsed.deviceName)
        assertEquals("AbCd", parsed.sessionSn)
        assertEquals("12345", parsed.modelId)
        assertEquals(8, parsed.action)
        assertFalse(parsed.rawValue.contains("superSecret123"))
        assertFalse(parsed.rawValue.contains("mykey"))
        assertTrue(parsed.rawValue.contains("pwd=***"))
        assertTrue(parsed.rawValue.contains("psk=***"))
    }

    @Test
    fun `rejects unimplemented SoftAP WIFI QR codes and sanitizes WIFI passwords for logs`() {
        val raw = """WIFI:T:WPA;S:Android_2a6d;P:pass\;word;;"""
        assertNull(CarbitQrParser.parse(raw))

        val sanitized = CarbitQrParser.sanitizeForLog(raw)
        assertFalse(sanitized.contains("pass"))
        assertTrue(sanitized.contains(";P:***;"))
    }

    @Test
    fun `rejects unrelated URLs and empty payloads`() {
        assertNull(CarbitQrParser.parse(null))
        assertNull(CarbitQrParser.parse("   "))
        assertNull(CarbitQrParser.parse("https://example.com/hello?name=foo"))
        assertNull(CarbitQrParser.parse("http://www.carbit.com.cn/down5/227?modelid=39005&action=8"))
        assertNull(CarbitQrParser.parse("not-a-qr-url"))
    }
}
