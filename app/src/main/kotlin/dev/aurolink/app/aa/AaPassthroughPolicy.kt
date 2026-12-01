package dev.aurolink.app.aa

import dev.aurolink.app.link.CaptureConfig

/**
 * Pure eligibility policy deciding whether Android Auto's Annex-B H.264 stream
 * can bypass [AaVideoDecoder] + [dev.aurolink.app.video.CarDisplay] +
 * [dev.aurolink.app.video.CarVideoEncoder] and flow straight into CarbitLink's
 * [dev.aurolink.app.link.MirrorDataChannel].
 */
object AaPassthroughPolicy {

    fun isEligible(
        enabled: Boolean,
        blacklistedForSession: Boolean,
        captureConfig: CaptureConfig?,
        aaConfig: AaServiceDiscovery.Config,
        transparentMode: Boolean,
        debugOverlayEnabled: Boolean,
    ): Boolean {
        if (!enabled || blacklistedForSession) return false
        if (!transparentMode || debugOverlayEnabled) return false
        val capture = captureConfig ?: return false
        if (aaConfig.widthMargin != 0 || aaConfig.heightMargin != 0) return false
        return aaConfig.resolution.width == capture.encodeWidth &&
            aaConfig.resolution.height == capture.encodeHeight
    }
}
