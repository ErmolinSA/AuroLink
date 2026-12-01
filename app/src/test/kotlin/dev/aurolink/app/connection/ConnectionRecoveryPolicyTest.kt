package dev.aurolink.app.connection

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionRecoveryPolicyTest {

    @Test
    fun `error notification does not stop an active session`() {
        assertFalse(ConnectionRecoveryPolicy.shouldStopDiagnosticOnError(hasSession = true, hasDiagnostic = false))
        assertFalse(ConnectionRecoveryPolicy.shouldStopDiagnosticOnError(hasSession = true, hasDiagnostic = true))
    }

    @Test
    fun `error notification still stops a diagnostic-only mode`() {
        assertTrue(ConnectionRecoveryPolicy.shouldStopDiagnosticOnError(hasSession = false, hasDiagnostic = true))
        assertFalse(ConnectionRecoveryPolicy.shouldStopDiagnosticOnError(hasSession = false, hasDiagnostic = false))
    }

    @Test
    fun `transport and open failures reconnect when enabled`() {
        listOf("read failed: EIO", "write failed: ENODEV", "openAccessory() returned null").forEach { reason ->
            assertTrue(reason, ConnectionRecoveryPolicy.shouldReconnect(reason, stopping = false, hasAccessory = true, enabled = true))
        }
    }

    @Test
    fun `clean close does not reconnect`() {
        assertFalse(ConnectionRecoveryPolicy.shouldReconnect("stopped by user", stopping = false, hasAccessory = true, enabled = true))
        assertFalse(ConnectionRecoveryPolicy.shouldReconnect("eof", stopping = false, hasAccessory = true, enabled = true))
    }

    @Test
    fun `reconnect respects setting lifecycle and accessory`() {
        assertFalse(ConnectionRecoveryPolicy.shouldReconnect("read failed", stopping = false, hasAccessory = true, enabled = false))
        assertFalse(ConnectionRecoveryPolicy.shouldReconnect("read failed", stopping = true, hasAccessory = true, enabled = true))
        assertFalse(ConnectionRecoveryPolicy.shouldReconnect("read failed", stopping = false, hasAccessory = false, enabled = true))
    }
}
