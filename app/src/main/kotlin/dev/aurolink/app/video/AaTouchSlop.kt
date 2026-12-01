package dev.aurolink.app.video

import kotlin.math.hypot

internal class AaTouchSlop(private val thresholdPx: Double = 18.0) {
    private val downPositions = mutableMapOf<Int, Pair<Int, Int>>()
    private val dragging = mutableSetOf<Int>()

    fun filter(
        points: List<Triple<Int, Int, Int>>,
        actionIndex: Int,
        action: Int,
    ): List<Triple<Int, Int, Int>> {
        if (action == 0 && points.size == 1) {
            downPositions.clear()
            dragging.clear()
        }
        val activeIds = points.mapTo(HashSet()) { it.third }
        downPositions.keys.retainAll(activeIds)
        dragging.retainAll(activeIds)

        val isDown = action == 0 || action == 5
        val isUp = action == 1 || action == 6
        val result = points.mapIndexed { index, point ->
            val id = point.third
            if (isDown && index == actionIndex) {
                downPositions[id] = point.first to point.second
                dragging.remove(id)
                return@mapIndexed point
            }
            val down = downPositions[id] ?: (point.first to point.second)
            val distance = hypot(
                (point.first - down.first).toDouble(),
                (point.second - down.second).toDouble(),
            )
            if (id !in dragging && distance > thresholdPx) dragging.add(id)
            if (id in dragging) point else Triple(down.first, down.second, id)
        }
        if (isUp && actionIndex in points.indices) {
            val id = points[actionIndex].third
            downPositions.remove(id)
            dragging.remove(id)
        }
        return result
    }

    fun reset() {
        downPositions.clear()
        dragging.clear()
    }
}
