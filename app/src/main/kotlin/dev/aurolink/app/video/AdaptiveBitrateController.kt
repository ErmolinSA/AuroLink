package dev.aurolink.app.video

internal class AdaptiveBitrateController(
    ceiling: Int,
    initialSent: Long = 0,
    initialRepeats: Long = 0,
    floor: Int = 800_000,
) {
    data class Decision(val changedBitrate: Int?, val repeatRatio: Float)

    private val effectiveCeiling = ceiling.coerceAtLeast(1)
    private val effectiveFloor = floor.coerceIn(1, effectiveCeiling)

    var currentBitrate: Int = effectiveCeiling
        private set
    private var lastSent = initialSent
    private var lastRepeats = initialRepeats

    fun update(sent: Long, repeats: Long): Decision? {
        val deltaSent = sent - lastSent
        val deltaRepeats = repeats - lastRepeats
        if (deltaSent < 0L || deltaRepeats < 0L) {
            lastSent = sent
            lastRepeats = repeats
            return null
        }
        if (deltaSent < MIN_SAMPLE_FRAMES) return null
        lastSent = sent
        lastRepeats = repeats

        val repeatRatio = (deltaRepeats.toFloat() / deltaSent).coerceIn(0f, 1f)
        val next = when {
            repeatRatio > HIGH_REPEAT_RATIO -> maxOf(effectiveFloor, (currentBitrate * DOWN_FACTOR).toInt())
            repeatRatio < LOW_REPEAT_RATIO -> minOf(effectiveCeiling, (currentBitrate * UP_FACTOR).toInt())
            else -> currentBitrate
        }
        val changed = if (next == currentBitrate) null else next
        currentBitrate = next
        return Decision(changed, repeatRatio)
    }

    private companion object {
        const val MIN_SAMPLE_FRAMES = 10L
        const val HIGH_REPEAT_RATIO = 0.15f
        const val LOW_REPEAT_RATIO = 0.03f
        const val DOWN_FACTOR = 0.85f
        const val UP_FACTOR = 1.1f
    }
}
