package dev.aurolink.app.aa

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AaWatchdogPolicyTest {

    @Test
    fun `native focus pause is not a stalled stream`() {
        assertFalse(AaWatchdogPolicy.shouldRestart(true, true, 2, 120_000L, 60_000L, 10_000L))
    }

    @Test
    fun `reconnect backoff is not a stalled stream`() {
        assertFalse(AaWatchdogPolicy.shouldRestart(true, false, 1, 120_000L, 60_000L, 10_000L))
    }

    @Test
    fun `projected stream stalls use stream threshold`() {
        assertTrue(AaWatchdogPolicy.shouldRestart(true, true, 1, 10_001L, 60_000L, 10_000L))
    }

    @Test
    fun `startup uses startup threshold`() {
        assertFalse(AaWatchdogPolicy.shouldRestart(false, true, 1, 10_001L, 60_000L, 10_000L))
        assertTrue(AaWatchdogPolicy.shouldRestart(false, true, 1, 60_001L, 60_000L, 10_000L))
    }
}
