package dev.aurolink.app.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {

    @Test
    fun `a newer release is an update`() {
        assertTrue(UpdateChecker.isNewer(latest = "1.2.0", installed = "1.1.0"))
        assertTrue(UpdateChecker.isNewer(latest = "1.1.1", installed = "1.1"))
    }

    @Test
    fun `an older release is not an update`() {
        assertFalse(UpdateChecker.isNewer(latest = "1.0.0", installed = "1.1.0"))
    }

    @Test
    fun `an equal release is not an update`() {
        assertFalse(UpdateChecker.isNewer(latest = "1.1.0", installed = "1.1.0"))
        assertFalse(UpdateChecker.isNewer(latest = "1.1", installed = "1.1.0"))
    }

    @Test
    fun `version segments are compared numerically`() {
        assertTrue(UpdateChecker.isNewer(latest = "1.10.0", installed = "1.9.9"))
        assertFalse(UpdateChecker.isNewer(latest = "1.9.9", installed = "1.10.0"))
    }

    @Test
    fun `a v prefix does not affect comparison`() {
        assertTrue(UpdateChecker.isNewer(latest = "v1.2.0", installed = "v1.1.0"))
        assertFalse(UpdateChecker.isNewer(latest = "v1.1.0", installed = "1.1.0"))
        assertFalse(UpdateChecker.isNewer(latest = "v1.0.0", installed = "1.1.0"))
    }
}
