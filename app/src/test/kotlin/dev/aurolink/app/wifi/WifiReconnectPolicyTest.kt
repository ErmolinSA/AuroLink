package dev.aurolink.app.wifi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiReconnectPolicyTest {

    @Test
    fun `transient group loss, discovery timeout, and CarHello failures are retryable up to max attempts`() {
        val retryableReasons = listOf(
            "Wi-Fi Direct group lost",
            "car closed tcp:10922",
            "read failed on tcp:10922: Connection reset",
            "Wi-Fi: CarHello on 192.168.49.41:10930 failed",
            "Wi-Fi: head unit did not connect back on TCP 10922",
            "Wi-Fi группа с Android_2a6d создана, но магнитола не ответила по сети.",
            "Не удалось найти Android_2a6d по Wi-Fi.",
        )
        for (reason in retryableReasons) {
            assertTrue(
                "Expected '$reason' to reconnect on attempt 0",
                WifiReconnectPolicy.shouldReconnect(
                    reason = reason,
                    stopping = false,
                    hasTarget = true,
                    attemptSoFar = 0,
                ),
            )
            assertFalse(
                "Expected '$reason' to stop after MAX_ATTEMPTS",
                WifiReconnectPolicy.shouldReconnect(
                    reason = reason,
                    stopping = false,
                    hasTarget = true,
                    attemptSoFar = WifiReconnectPolicy.MAX_ATTEMPTS,
                ),
            )
        }
    }

    @Test
    fun `explicit stop, disabled Wi-Fi, missing permission, and busy ports never reconnect`() {
        val nonRetryable = listOf(
            "stopped by user",
            "Wi-Fi выключен",
            "Включите Wi-Fi на телефоне",
            "Нет разрешения на поиск устройств по Wi-Fi",
            "Wi-Fi Direct не поддерживается устройством",
            "Не удалось инициализировать Wi-Fi Direct",
            "Не удалось открыть Wi-Fi TCP порты",
        )
        for (reason in nonRetryable) {
            assertFalse(
                "Expected '$reason' NOT to reconnect",
                WifiReconnectPolicy.shouldReconnect(
                    reason = reason,
                    stopping = false,
                    hasTarget = true,
                    attemptSoFar = 0,
                ),
            )
        }
        assertFalse(
            WifiReconnectPolicy.shouldReconnect(
                reason = "Wi-Fi Direct group lost",
                stopping = true,
                hasTarget = true,
                attemptSoFar = 0,
            ),
        )
        assertFalse(
            WifiReconnectPolicy.shouldReconnect(
                reason = "Wi-Fi Direct group lost",
                stopping = false,
                hasTarget = false,
                attemptSoFar = 0,
            ),
        )
    }

    @Test
    fun `exponential backoff grows cleanly and caps at max delay`() {
        assertEquals(2_000L, WifiReconnectPolicy.backoffDelayMs(1))
        assertEquals(4_000L, WifiReconnectPolicy.backoffDelayMs(2))
        assertEquals(8_000L, WifiReconnectPolicy.backoffDelayMs(3))
        assertEquals(10_000L, WifiReconnectPolicy.backoffDelayMs(4))
        assertEquals(10_000L, WifiReconnectPolicy.backoffDelayMs(5))
    }

    @Test
    fun `clears cached IP only on CarHello or connect-back failure`() {
        assertTrue(WifiReconnectPolicy.shouldClearCachedIp("Wi-Fi: CarHello on 192.168.49.41:10930 failed"))
        assertTrue(WifiReconnectPolicy.shouldClearCachedIp("Wi-Fi: head unit did not connect back on TCP 10922"))
        assertFalse(WifiReconnectPolicy.shouldClearCachedIp("Wi-Fi Direct group lost"))
        assertFalse(WifiReconnectPolicy.shouldClearCachedIp("stopped by user"))
    }

    @Test
    fun `caps retries to 1 attempt on CarHello or group-formed failure when VPN is active`() {
        val reason = "Wi-Fi: CarHello on 192.168.49.41:10930 failed"
        assertTrue(
            "Should still allow 1 quick retry in case user excluded AuroLink in VPN",
            WifiReconnectPolicy.shouldReconnect(
                reason = reason,
                stopping = false,
                hasTarget = true,
                attemptSoFar = 0,
                vpnActive = true,
            ),
        )
        assertFalse(
            "Should stop after 1 retry when VPN is active so user immediately sees VPN guidance",
            WifiReconnectPolicy.shouldReconnect(
                reason = reason,
                stopping = false,
                hasTarget = true,
                attemptSoFar = 1,
                vpnActive = true,
            ),
        )
    }
}
