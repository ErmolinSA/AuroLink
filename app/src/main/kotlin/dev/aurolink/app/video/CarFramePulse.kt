package dev.aurolink.app.video

import android.view.View

/**
 * Toggles a 1px view's background between two near-identical colors at ~30 Hz
 * so hardware surface encoders keep emitting frames on static screens.
 * Uses [View.postOnAnimationDelayed] rather than ValueAnimator so every tick
 * genuinely flips colors and continues working when ANIMATOR_DURATION_SCALE = 0.
 */
internal class CarFramePulse(
    private val view: View,
    private val intervalMs: Long = 1000L / 30,
) {
    private var toggle = false
    internal var running = false
        private set

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            toggle = !toggle
            view.setBackgroundColor(if (toggle) COLOR_A else COLOR_B)
            view.postOnAnimationDelayed(this, intervalMs)
        }
    }

    init {
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = start()
            override fun onViewDetachedFromWindow(v: View) = stop()
        })
        if (view.isAttachedToWindow) start()
    }

    private fun start() {
        if (running) return
        running = true
        view.removeCallbacks(tick)
        view.postOnAnimation(tick)
    }

    private fun stop() {
        running = false
        view.removeCallbacks(tick)
    }

    companion object {
        internal const val COLOR_A = 0xFF0A0F12.toInt()
        internal const val COLOR_B = 0xFF0A0F13.toInt()
    }
}
