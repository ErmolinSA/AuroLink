package dev.aurolink.app.video

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import dev.aurolink.app.settings.AppSettings
import kotlin.math.hypot

/**
 * Low-latency direct touch router for Android Auto mode (both Direct H.264
 * Passthrough and Encoder modes). Bypasses MainLooper/Presentation/TextureView,
 * preserves CarbitLink multi-touch slot IDs, throttles MOVE events to 12 ms (~83 Hz),
 * scales touch slop to video resolution, and handles both the transparent-mode
 * 2-second top-left corner escape gesture and the non-transparent ⌂ button hit box.
 */
class AaDirectTouchRouter(
    private val onSendTouch: (pointers: List<Triple<Int, Int, Int>>, actionIndex: Int, action: Int) -> Unit,
    private val onEscapeToHome: () -> Unit,
    private val clockMs: () -> Long = { SystemClock.uptimeMillis() },
    private val scheduleDelayed: (delayMs: Long, task: Runnable) -> Unit = { delayMs, task ->
        defaultHandler.postDelayed(task, delayMs)
    },
    private val cancelScheduled: (task: Runnable) -> Unit = { task ->
        defaultHandler.removeCallbacks(task)
    },
) {

    private var carWidth = 0
    private var carHeight = 0
    private var videoWidth = 1920
    private var videoHeight = 1080
    private var widthMargin = 0
    private var heightMargin = 0
    private var fillMode = AppSettings.AaFillMode.FIT
    private var transparentMode = true
    private var homeButtonLeft = 0
    private var homeButtonTop = 0
    private var homeButtonRight = ESCAPE_ZONE_PX
    private var homeButtonBottom = ESCAPE_ZONE_PX

    private val activePointers = LinkedHashMap<Int, Pair<Int, Int>>()
    private var touchSlop = AaTouchSlop(16.0)
    private var lastMoveAtMs = 0L

    // Escape / home-button state
    private var escapePendingRunnable: Runnable? = null
    private var escapeDownX = 0
    private var escapeDownY = 0
    private var escapeSlot = -1
    private var homeButtonSlot = -1

    fun configure(
        carWidth: Int,
        carHeight: Int,
        videoWidth: Int,
        videoHeight: Int,
        widthMargin: Int,
        heightMargin: Int,
        fillMode: AppSettings.AaFillMode,
        transparentMode: Boolean,
        homeButtonPx: Int = ESCAPE_ZONE_PX,
        homeButtonLeft: Int = 0,
        homeButtonTop: Int = 0,
        homeButtonRight: Int = homeButtonPx,
        homeButtonBottom: Int = homeButtonPx,
    ) {
        var releasePointers: List<Triple<Int, Int, Int>>? = null
        synchronized(this) {
            if (activePointers.isNotEmpty()) {
                val firstSlot = activePointers.keys.first()
                releasePointers = snapshotPointersLocked(firstSlot).first
            }
            this.carWidth = carWidth
            this.carHeight = carHeight
            this.videoWidth = videoWidth.coerceAtLeast(1)
            this.videoHeight = videoHeight.coerceAtLeast(1)
            this.widthMargin = widthMargin.coerceAtLeast(0)
            this.heightMargin = heightMargin.coerceAtLeast(0)
            this.fillMode = fillMode
            this.transparentMode = transparentMode
            this.homeButtonLeft = homeButtonLeft.coerceAtLeast(0)
            this.homeButtonTop = homeButtonTop.coerceAtLeast(0)
            this.homeButtonRight = homeButtonRight.coerceAtLeast(this.homeButtonLeft + 1)
            this.homeButtonBottom = homeButtonBottom.coerceAtLeast(this.homeButtonTop + 1)
            val contentHeight = (this.videoHeight - this.heightMargin).coerceAtLeast(1)
            val slopPx = (contentHeight * 0.015).coerceIn(8.0, 24.0)
            touchSlop = AaTouchSlop(slopPx)
            resetLocked()
        }
        releasePointers?.let { onSendTouch(it, 0, 1) }
    }

    @Synchronized
    fun reset() {
        resetLocked()
    }

    private fun resetLocked() {
        cancelEscapeTimerLocked()
        activePointers.clear()
        touchSlop.reset()
        lastMoveAtMs = 0L
        homeButtonSlot = -1
    }

    private fun cancelEscapeTimerLocked() {
        escapePendingRunnable?.let { cancelScheduled(it) }
        escapePendingRunnable = null
        escapeSlot = -1
    }

    private fun mapToContent(carX: Int, carY: Int): Pair<Int, Int> {
        val cw = carWidth.coerceAtLeast(1)
        val ch = carHeight.coerceAtLeast(1)
        val contentW = (videoWidth - widthMargin).coerceAtLeast(1)
        val contentH = (videoHeight - heightMargin).coerceAtLeast(1)

        // Exact 1:1 passthrough fast path
        if (widthMargin == 0 && heightMargin == 0 && videoWidth == cw && videoHeight == ch) {
            return carX.coerceIn(0, contentW - 1) to carY.coerceIn(0, contentH - 1)
        }

        val scale = if (fillMode == AppSettings.AaFillMode.FILL) {
            maxOf(cw.toFloat() / contentW, ch.toFloat() / contentH)
        } else {
            minOf(cw.toFloat() / contentW, ch.toFloat() / contentH)
        }
        val viewW = videoWidth * scale
        val viewH = videoHeight * scale
        val viewLeft = (cw - viewW) / 2f
        val viewTop = (ch - viewH) / 2f

        val localX = carX - viewLeft
        val localY = carY - viewTop
        val fullX = (localX / viewW * videoWidth).toInt()
        val fullY = (localY / viewH * videoHeight).toInt()
        val mappedX = (fullX - widthMargin / 2).coerceIn(0, contentW - 1)
        val mappedY = (fullY - heightMargin / 2).coerceIn(0, contentH - 1)
        return mappedX to mappedY
    }

    private fun inTopLeftCorner(carX: Int, carY: Int, sizePx: Int): Boolean =
        carX in 0 until sizePx && carY in 0 until sizePx

    private fun inHomeButton(carX: Int, carY: Int): Boolean =
        carX in homeButtonLeft until homeButtonRight && carY in homeButtonTop until homeButtonBottom

    fun onTouch(action: Int, carX: Int, carY: Int, slot: Int = 0) {
        var sendPointers: List<Triple<Int, Int, Int>>? = null
        var releaseEvents: List<Triple<List<Triple<Int, Int, Int>>, Int, Int>>? = null
        var sendActionIndex = 0
        var sendAction = -1
        var triggerEscape = false

        synchronized(this) {
            if (carWidth <= 0 || carHeight <= 0) return

            // Non-transparent mode visible ⌂ button hit box
            if (!transparentMode) {
                // Recover cleanly if a previous ACTION_UP on homeButtonSlot was dropped
                if (action == MotionEvent.ACTION_DOWN && homeButtonSlot == slot) {
                    homeButtonSlot = -1
                }
                if (action == MotionEvent.ACTION_DOWN && activePointers.isEmpty() && inHomeButton(carX, carY)) {
                    homeButtonSlot = slot
                    return
                }
                if (homeButtonSlot == slot) {
                    if (action == MotionEvent.ACTION_UP) {
                        homeButtonSlot = -1
                        if (inHomeButton(carX, carY)) {
                            triggerEscape = true
                        }
                    } else if (action == MotionEvent.ACTION_CANCEL) {
                        homeButtonSlot = -1
                    }
                    if (!triggerEscape) return
                }
            }

            if (triggerEscape) {
                resetLocked()
            } else {
                val mapped = mapToContent(carX, carY)
                when (action) {
                    MotionEvent.ACTION_DOWN -> {
                        if (slot == 0 && activePointers.isNotEmpty() && 0 !in activePointers) {
                            cancelEscapeTimerLocked()
                            releaseEvents = buildReleaseSequenceLocked()
                            activePointers.clear()
                            touchSlop.reset()
                        }
                        // Recover cleanly from missed ACTION_UP on the sole active slot
                        val wasEmpty = activePointers.isEmpty() ||
                            (activePointers.size == 1 && slot in activePointers)
                        if (wasEmpty) {
                            activePointers.clear()
                            touchSlop.reset()
                        }
                        activePointers[slot] = mapped
                        if (wasEmpty) {
                            lastMoveAtMs = clockMs()
                            if (transparentMode && inTopLeftCorner(carX, carY, ESCAPE_ZONE_PX)) {
                                cancelEscapeTimerLocked()
                                escapeDownX = carX
                                escapeDownY = carY
                                escapeSlot = slot
                                val runnable = Runnable {
                                    var shouldFire = false
                                    synchronized(this@AaDirectTouchRouter) {
                                        if (escapePendingRunnable != null && escapeSlot == slot) {
                                            resetLocked()
                                            shouldFire = true
                                        }
                                    }
                                    if (shouldFire) onEscapeToHome()
                                }
                                escapePendingRunnable = runnable
                                scheduleDelayed(ESCAPE_HOLD_MS, runnable)
                            }
                        } else {
                            // Second finger cancels single-finger corner escape gesture
                            cancelEscapeTimerLocked()
                        }
                        val (rawPointers, idx) = snapshotPointersLocked(slot)
                        sendAction = if (wasEmpty) 0 else 5
                        sendActionIndex = idx
                        sendPointers = touchSlop.filter(rawPointers, idx, sendAction)
                    }

                    MotionEvent.ACTION_MOVE -> {
                        if (slot !in activePointers) return
                        if (escapeSlot == slot) {
                            val dist = hypot((carX - escapeDownX).toDouble(), (carY - escapeDownY).toDouble())
                            if (dist > ESCAPE_CANCEL_SLOP_PX) cancelEscapeTimerLocked()
                        }
                        activePointers[slot] = mapped
                        val now = clockMs()
                        if (now - lastMoveAtMs < MOVE_THROTTLE_MS) return
                        lastMoveAtMs = now
                        val (rawPointers, idx) = snapshotPointersLocked(slot)
                        sendAction = 2
                        sendActionIndex = idx
                        sendPointers = touchSlop.filter(rawPointers, idx, 2)
                    }

                    MotionEvent.ACTION_UP -> {
                        if (escapeSlot == slot) cancelEscapeTimerLocked()
                        if (slot !in activePointers) return
                        activePointers[slot] = mapped
                        val (rawPointers, idx) = snapshotPointersLocked(slot)
                        val isLast = activePointers.size == 1
                        sendAction = if (isLast) 1 else 6
                        sendActionIndex = idx
                        sendPointers = touchSlop.filter(rawPointers, idx, sendAction)
                        activePointers.remove(slot)
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        cancelEscapeTimerLocked()
                        if (activePointers.isNotEmpty()) {
                            releaseEvents = buildReleaseSequenceLocked()
                        }
                        activePointers.clear()
                        touchSlop.reset()
                    }

                    else -> Unit
                }
            }
        }

        if (triggerEscape) {
            onEscapeToHome()
            return
        }
        releaseEvents?.forEach { (pts, idx, act) -> onSendTouch(pts, idx, act) }
        val pointers = sendPointers
        if (pointers != null && sendAction >= 0) {
            onSendTouch(pointers, sendActionIndex, sendAction)
        }
    }

    /**
     * Releases all active pointers sequentially (`ACTION_POINTER_UP` = 6 for each secondary finger,
     * then final `ACTION_UP` = 1 for the last finger) so Gearhead never retains stuck pinch/scroll slots.
     */
    private fun buildReleaseSequenceLocked(): List<Triple<List<Triple<Int, Int, Int>>, Int, Int>> {
        val remaining = LinkedHashMap(activePointers)
        val events = ArrayList<Triple<List<Triple<Int, Int, Int>>, Int, Int>>(remaining.size)
        while (remaining.isNotEmpty()) {
            val keys = remaining.keys.toList()
            val slotToRelease = keys.last()
            val list = ArrayList<Triple<Int, Int, Int>>(remaining.size)
            var releaseIdx = 0
            var i = 0
            for ((slotId, pos) in remaining) {
                list += Triple(pos.first, pos.second, slotId)
                if (slotId == slotToRelease) releaseIdx = i
                i++
            }
            val act = if (remaining.size > 1) 6 else 1
            events += Triple(list, releaseIdx, act)
            remaining.remove(slotToRelease)
        }
        return events
    }

    private fun snapshotPointersLocked(triggerSlot: Int): Pair<List<Triple<Int, Int, Int>>, Int> {
        val list = ArrayList<Triple<Int, Int, Int>>(activePointers.size)
        var actionIndex = 0
        var i = 0
        for ((slotId, pos) in activePointers) {
            list += Triple(pos.first, pos.second, slotId)
            if (slotId == triggerSlot) actionIndex = i
            i++
        }
        return list to actionIndex.coerceIn(0, (list.size - 1).coerceAtLeast(0))
    }

    companion object {
        const val MOVE_THROTTLE_MS = 12L
        const val ESCAPE_ZONE_PX = 72
        const val ESCAPE_HOLD_MS = 2_000L
        const val ESCAPE_CANCEL_SLOP_PX = 24.0

        private val defaultHandler by lazy { Handler(Looper.getMainLooper()) }
    }
}
