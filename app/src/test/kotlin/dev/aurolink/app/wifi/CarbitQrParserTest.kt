package dev.aurolink.app.wifi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        assertNull(parsed.wifiPassword)
        assertEquals(raw, parsed.rawValue)
    }

    @Test
    fun `parses HTTPS easyconn URL with encoded spaces and alternate param names`() {
        val raw = "https://easyconn.net/connect?channel=12345&uuid=AbCd&huName=Car+Link%2001&action=8"
        val parsed = CarbitQrParser.parse(raw)!!

        assertEquals("Car Link 01", parsed.deviceName)
        assertEquals("AbCd", parsed.sessionSn)
        assertEquals("12345", parsed.modelId)
        assertEquals(8, parsed.action)
    }

    @Test
    fun `parses standard WIFI QR format with escaped characters`() {
        val raw = """WIFI:T:WPA;S:Android_2a6d;P:pass\;word;;"""
        val parsed = CarbitQrParser.parse(raw)!!

        assertEquals("Android_2a6d", parsed.deviceName)
        assertEquals("pass;word", parsed.wifiPassword)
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
