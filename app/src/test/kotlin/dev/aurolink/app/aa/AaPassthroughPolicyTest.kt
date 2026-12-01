package dev.aurolink.app.aa

import dev.aurolink.app.aa.AaServiceDiscovery.AaResolution
import dev.aurolink.app.link.CaptureConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AaPassthroughPolicyTest {

    private fun capture(w: Int, h: Int) = CaptureConfig(
        width = w,
        height = h,
        wantFps = 0,
        wantEncoder = 1,
        bitRate = 6_000_000,
        orientation = 0,
        displayId = 0,
        supportExtendProtocol = 0,
    )

    @Test
    fun `1920x1080 exact match with zero margins and transparent mode is eligible`() {
        val aaConfig = AaServiceDiscovery.Config(
            resolution = AaResolution.R1920X1080,
            widthMargin = 0,
            heightMargin = 0,
        )
        assertTrue(
            AaPassthroughPolicy.isEligible(
                enabled = true,
                blacklistedForSession = false,
                captureConfig = capture(1920, 1080),
                aaConfig = aaConfig,
                transparentMode = true,
                debugOverlayEnabled = false,
            ),
        )
    }

    @Test
    fun `1280x720 exact match is eligible`() {
        val aaConfig = AaServiceDiscovery.Config(
            resolution = AaResolution.R1280X720,
            widthMargin = 0,
            heightMargin = 0,
        )
        assertTrue(
            AaPassthroughPolicy.isEligible(
                enabled = true,
                blacklistedForSession = false,
                captureConfig = capture(1280, 720),
                aaConfig = aaConfig,
                transparentMode = true,
                debugOverlayEnabled = false,
            ),
        )
    }

    @Test
    fun `climate bar viewport 1920x960 disqualifies passthrough`() {
        val aaConfig = AaServiceDiscovery.Config(
            resolution = AaResolution.R1920X1080,
            widthMargin = 0,
            heightMargin = 120,
        )
        assertFalse(
            AaPassthroughPolicy.isEligible(
                enabled = true,
                blacklistedForSession = false,
                captureConfig = capture(1920, 960),
                aaConfig = aaConfig,
                transparentMode = true,
                debugOverlayEnabled = false,
            ),
        )
    }

    @Test
    fun `non-zero margins, disabled setting, blacklist, debug HUD, non-transparent mode, or null capture disqualify passthrough`() {
        val exactAa = AaServiceDiscovery.Config(resolution = AaResolution.R1920X1080)
        val marginedAa = exactAa.copy(heightMargin = 240)
        val cap = capture(1920, 1080)

        assertFalse(AaPassthroughPolicy.isEligible(true, false, cap, marginedAa, true, false))
        assertFalse(AaPassthroughPolicy.isEligible(false, false, cap, exactAa, true, false))
        assertFalse(AaPassthroughPolicy.isEligible(true, true, cap, exactAa, true, false))
        assertFalse(AaPassthroughPolicy.isEligible(true, false, cap, exactAa, false, false))
        assertFalse(AaPassthroughPolicy.isEligible(true, false, cap, exactAa, true, true))
        assertFalse(AaPassthroughPolicy.isEligible(true, false, null, exactAa, true, false))
    }
}
