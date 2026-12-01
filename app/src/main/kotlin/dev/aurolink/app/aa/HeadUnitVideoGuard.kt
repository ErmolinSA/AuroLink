package dev.aurolink.app.aa

/**
 * Zero-overhead safety guard protecting Android 9 CarbitLink head units from
 * incompatible H.264 profiles/levels, non-Annex-B packets, oversized frames,
 * or excessive encoder bitrates.
 *
 * Hot-path video frames (!isConfig) perform only O(1) size + 3/4-byte start
 * code checks (zero allocations, zero loops). SPS profile/level parsing runs
 * only on codec-config packets, never on hot video frames.
 */
object HeadUnitVideoGuard {

    const val MAX_HU_FRAME_BYTES = 1_500_000
    private const val MAX_CONFIG_BYTES = 64 * 1024
    private const val DEFAULT_CAR_BITRATE = 3_000_000
    private const val HARD_MAX_ENCODER_BITRATE = 12_000_000
    private const val MIN_CEILING_BITRATE = 10_000_000

    // H.264 8-bit profiles universally supported by Android 9 automotive HW decoders:
    // 66 = Baseline/Constrained Baseline, 77 = Main, 88 = Extended, 100 = High (8-bit).
    // Excludes 10-bit High10 (110), High422 (122), High444 (244).
    private const val PROFILE_BASELINE = 66
    private const val PROFILE_MAIN = 77
    private const val PROFILE_EXTENDED = 88
    private const val PROFILE_HIGH = 100
    private const val MAX_LEVEL_IDC = 42 // Level 4.2 (1080p @ 60fps)

    data class Result(val ok: Boolean, val reason: String? = null)

    private val OK = Result(true, null)

    fun validateFrame(data: ByteArray, isConfig: Boolean): Result {
        if (data.size < 5) return Result(false, "frame too short (${data.size}B)")
        if (!hasAnnexBStartCode(data)) return Result(false, "missing Annex-B start code")
        if (isConfig) {
            if (data.size > MAX_CONFIG_BYTES) return Result(false, "codec config too large (${data.size}B)")
            return validateSpsProfileAndLevel(data)
        }
        if (data.size > MAX_HU_FRAME_BYTES) return Result(false, "frame exceeds ${MAX_HU_FRAME_BYTES}B (${data.size}B)")
        return OK
    }

    private fun hasAnnexBStartCode(data: ByteArray): Boolean {
        val b0 = data[0].toInt()
        val b1 = data[1].toInt()
        val b2 = data[2].toInt()
        if (b0 != 0 || b1 != 0) return false
        return b2 == 1 || (b2 == 0 && data[3].toInt() == 1)
    }

    /** Scans a tiny SPS/PPS codec-config buffer once per session to check profile_idc and level_idc. */
    private fun validateSpsProfileAndLevel(csd: ByteArray): Result {
        var i = 0
        var foundSps = false
        while (i <= csd.size - 4) {
            val is3 = csd[i].toInt() == 0 && csd[i + 1].toInt() == 0 && csd[i + 2].toInt() == 1
            val is4 = !is3 && i <= csd.size - 5 &&
                csd[i].toInt() == 0 && csd[i + 1].toInt() == 0 &&
                csd[i + 2].toInt() == 0 && csd[i + 3].toInt() == 1
            if (!is3 && !is4) {
                i++
                continue
            }
            val headerIdx = if (is3) i + 3 else i + 4
            val nalType = csd[headerIdx].toInt() and 0x1F
            if (nalType == 7) { // SPS
                if (headerIdx + 3 >= csd.size) return Result(false, "truncated SPS")
                val profileIdc = csd[headerIdx + 1].toInt() and 0xFF
                val levelIdc = csd[headerIdx + 3].toInt() and 0xFF
                val profileOk = profileIdc == PROFILE_BASELINE ||
                    profileIdc == PROFILE_MAIN ||
                    profileIdc == PROFILE_EXTENDED ||
                    profileIdc == PROFILE_HIGH
                if (!profileOk) return Result(false, "unsupported H.264 profile_idc=$profileIdc")
                if (levelIdc < 10 || levelIdc > MAX_LEVEL_IDC) {
                    return Result(false, "unsupported H.264 level_idc=$levelIdc (>42)")
                }
                foundSps = true
            }
            i = headerIdx + 1
        }
        return if (foundSps) OK else Result(false, "codec config missing SPS (NAL type 7)")
    }

    /**
     * Caps encoder bitrate so an extreme manual override (e.g. 25 Mbps) cannot
     * choke an Android 9 USB 2.0 CarbitLink head unit, while preserving full
     * default/crisp 6-10 Mbps quality with zero performance loss.
     */
    fun safeEncoderBitrate(carBitrate: Int, settingsBitrate: Int): Int {
        val baseCar = if (carBitrate > 0) carBitrate else DEFAULT_CAR_BITRATE
        val ceiling = maxOf(baseCar * 2, MIN_CEILING_BITRATE).coerceAtMost(HARD_MAX_ENCODER_BITRATE)
        return maxOf(baseCar, settingsBitrate).coerceAtMost(ceiling)
    }
}
