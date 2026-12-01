package dev.aurolink.app.video

import android.app.Presentation
import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager
import dev.aurolink.app.R
import dev.aurolink.app.accessibility.HeadUnitServerAccessibilityService

/**
 * Owns what the car sees. One private virtual display (never seen by DeX)
 * renders into the encoder's surface and shows either the home screen or the
 * mirror view; the phone screen itself comes from a MediaProjection
 * AUTO_MIRROR display drawn into the mirror view's TextureView.
 * All work happens on the main thread.
 */
class CarDisplay(
    private val context: Context,
    private val tiles: List<CarHomePresentation.Tile>,
    private val onBack: () -> Unit,
    private val onExit: () -> Unit,
    private val homePresentationFactory: (
        Context,
        Display,
        List<CarHomePresentation.Tile>,
        (() -> Unit)?,
    ) -> CarHomePresentation = { presentationContext, display, homeTiles, onHomeExit ->
        CarHomePresentation(presentationContext, display, homeTiles, onHomeExit)
    },
) {
    enum class Mode { HOME, MIRROR, AA }

    private val main = Handler(Looper.getMainLooper())
    private var carDisplay: VirtualDisplay? = null
    private var presentation: Presentation? = null
    @Volatile private var projection: MediaProjection? = null
    private var mirrorDisplay: VirtualDisplay? = null
    @Volatile private var released = false
    private var displayListenerRegistered = false
    @Volatile var mode = Mode.HOME
        private set
    private var status = context.getString(R.string.car_connected)
    private var info = ""
    private var touchDownAt = 0L

    private var lastMirrorPortrait: Boolean? = null
    private var capturedContentSize: Pair<Int, Int>? = null
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (released || displayId != Display.DEFAULT_DISPLAY || mode != Mode.MIRROR) return
            val phone = phoneSize()
            val portrait = phone.y >= phone.x
            if (lastMirrorPortrait != null && lastMirrorPortrait == portrait) return
            lastMirrorPortrait = portrait
            if (mode == Mode.MIRROR && !released) showCurrent()
        }
    }

    private fun ensureDisplayListenerRegistered() {
        if (displayListenerRegistered || released) return
        runCatching {
            context.getSystemService(DisplayManager::class.java)?.registerDisplayListener(displayListener, main)
            displayListenerRegistered = true
        }
    }

    private fun stopMirrorProjection() {
        projection?.stop()
        projection = null
        mirrorDisplay?.release()
        mirrorDisplay = null
        capturedContentSize = null
    }

    /** Point the car display at a (new) encoder surface of [w]x[h]. */
    fun attach(surface: Surface, w: Int, h: Int, showImmediately: Boolean = true) = main.post {
        if (released) return@post
        ensureDisplayListenerRegistered()
        val dpi = (minOf(w, h) / 720f * 213).toInt().coerceIn(120, 320)
        val existing = carDisplay
        if (existing == null) {
            val dm = context.getSystemService(DisplayManager::class.java)
            carDisplay = dm.createVirtualDisplay("AuroLink", w, h, dpi, surface, 0)
        } else {
            existing.resize(w, h, dpi)
            existing.surface = surface
        }
        if (showImmediately) showCurrent()
    }

    fun setStatus(text: String) = main.post {
        if (released) return@post
        status = text
        (presentation as? CarHomePresentation)?.setStatus(text)
    }

    fun setInfo(text: String) = main.post {
        if (released) return@post
        info = text
        (presentation as? CarHomePresentation)?.setInfo(text)
    }

    fun hasProjection() = projection != null

    fun setProjection(p: MediaProjection, showMirrorNow: Boolean) = main.post {
        if (released) {
            runCatching { p.stop() }
            return@post
        }
        stopMirrorProjection()
        // Android 14+ (API 34+) requires registering a MediaProjection.Callback BEFORE createVirtualDisplay().
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                main.post {
                    if (projection === p) {
                        projection = null
                        mirrorDisplay?.release()
                        mirrorDisplay = null
                        capturedContentSize = null
                        if (!released && mode == Mode.MIRROR) showHome()
                    }
                }
            }

            override fun onCapturedContentResize(width: Int, height: Int) {
                main.post {
                    if (!released && projection === p && width > 0 && height > 0) {
                        capturedContentSize = width to height
                        if (mode == Mode.MIRROR) showCurrent()
                    }
                }
            }
        }, main)
        projection = p
        if (showMirrorNow) {
            mode = Mode.MIRROR
            showCurrent()
        }
    }

    fun showHome() = main.post {
        if (released) return@post
        if (mode == Mode.MIRROR) {
            stopMirrorProjection()
        }
        mode = Mode.HOME
        showCurrent()
    }

    /** Returns false when there's no screen-capture permission yet. */
    fun showMirror(): Boolean {
        if (projection == null) return false
        main.post {
            if (released || projection == null) return@post
            mode = Mode.MIRROR
            showCurrent()
        }
        return true
    }

    /** Detaches the VirtualDisplay & Presentation cleanly when entering Direct H.264 Passthrough. */
    fun detach() = main.post {
        if (released) return@post
        presentation?.dismiss()
        presentation = null
        carDisplay?.release()
        carDisplay = null
    }

    /** Marks display mode as AA without attaching a VirtualDisplay (used in Direct H.264 Passthrough). */
    fun setAaPassthroughMode() {
        mode = Mode.AA
        main.post {
            if (released) return@post
            if (mode == Mode.AA) {
                stopMirrorProjection()
                aaVideoSize = null
                aaOnSurface = null
                aaOnTouch = null
                presentation?.dismiss()
                presentation = null
                carDisplay?.release()
                carDisplay = null
            }
        }
    }

    fun showAa(
        videoWidth: Int,
        videoHeight: Int,
        widthMargin: Int = 0,
        heightMargin: Int = 0,
        transparentMode: Boolean = true,
        onSurface: (Surface?) -> Unit,
        onTouch: (pointers: List<Triple<Int, Int, Int>>, actionIndex: Int, action: Int) -> Unit,
    ) = main.post {
        if (released) return@post
        if (mode == Mode.MIRROR) {
            stopMirrorProjection()
        }
        aaVideoSize = videoWidth to videoHeight
        aaMargin = widthMargin to heightMargin
        aaTransparentMode = transparentMode
        aaOnSurface = onSurface
        aaOnTouch = onTouch
        mode = Mode.AA
        showCurrent()
    }

    private var aaVideoSize: Pair<Int, Int>? = null
    private var aaMargin: Pair<Int, Int> = 0 to 0
    private var aaTransparentMode: Boolean = true
    private var aaOnSurface: ((Surface?) -> Unit)? = null
    private var aaOnTouch: ((pointers: List<Triple<Int, Int, Int>>, actionIndex: Int, action: Int) -> Unit)? = null

    private fun showCurrent() {
        if (released) return
        val display = carDisplay?.display ?: return
        presentation?.dismiss()
        presentation = try {
            when {
                mode == Mode.MIRROR && projection != null -> mirrorPresentation(display)
                mode == Mode.AA && aaVideoSize != null -> aaPresentation(display)
                else -> {
                    mode = Mode.HOME
                    mirrorDisplay?.surface = null
                    homePresentationFactory(context, display, tiles, onBack).also {
                        it.show()
                        it.setStatus(status)
                        it.setInfo(info)
                    }
                }
            }.also { if (it !is CarHomePresentation) it.show() }
        } catch (e: WindowManager.InvalidDisplayException) {
            Log.e(TAG, "presentation failed", e)
            null
        }
    }

    private fun aaPresentation(display: Display): Presentation {
        val (w, h) = aaVideoSize!!
        val (wm, hm) = aaMargin
        // Capture per-presentation callbacks so a delayed surfaceDestroyed from a
        // previous presentation never invokes the newer presentation's onSurface(null).
        val surfaceCb = aaOnSurface
        val touchCb = aaOnTouch
        return AaCarPresentation(
            context, display, w, h, wm, hm,
            transparentMode = aaTransparentMode,
            onExit = onExit,
            onSurface = { s -> surfaceCb?.invoke(s) },
            onTouch = { pointers, actionIndex, action -> touchCb?.invoke(pointers, actionIndex, action) },
        )
    }

    private fun mirrorPresentation(display: Display): Presentation {
        val phone = phoneSize()
        lastMirrorPortrait = phone.y >= phone.x
        val (srcW, srcH) = capturedContentSize ?: (phone.x to phone.y)
        val mw = (srcW / 2).coerceAtLeast(16)
        val mh = (srcH / 2).coerceAtLeast(16)
        return MirrorPresentation(
            context, display, mw, mh,
            onBack = onBack,
            onExit = onExit,
            onSurface = { s -> attachMirror(s, mw, mh) },
            onPhoneStroke = { x1, y1, x2, y2, ms -> replayOnPhone(x1, y1, x2, y2, ms) },
        )
    }

    private fun attachMirror(surface: Surface?, w: Int, h: Int) {
        if (released) return
        val p = projection ?: return
        val dpi = (context.resources.displayMetrics.densityDpi / 2).coerceAtLeast(120)
        val existing = mirrorDisplay
        if (existing != null) {
            existing.resize(w, h, dpi)
            existing.surface = surface
            return
        }
        if (surface == null) return
        try {
            mirrorDisplay = p.createVirtualDisplay(
                "AuroLink-mirror", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null,
            )
        } catch (e: Exception) {
            Log.w(TAG, "createVirtualDisplay for mirror failed", e)
            stopMirrorProjection()
            if (mode == Mode.MIRROR) showHome()
        }
    }

    private fun replayOnPhone(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long) {
        val a11y = HeadUnitServerAccessibilityService.instance ?: run {
            Log.w(TAG, "touch dropped: accessibility service is off")
            return
        }
        val phone = phoneSize()
        a11y.dispatchStroke(x1 * phone.x, y1 * phone.y, x2 * phone.x, y2 * phone.y, ms)
    }

    @Suppress("DEPRECATION")
    private fun phoneSize(): Point {
        val d = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
            ?: return Point(context.resources.displayMetrics.widthPixels, context.resources.displayMetrics.heightPixels)
        return Point().also { d.getRealSize(it) }
    }

    /** Car touch in car-display pixels, delivered to whatever is on screen. */
    fun touch(action: Int, x: Float, y: Float) {
        val eventTime = SystemClock.uptimeMillis()
        main.post {
            if (released) return@post
            val view = presentation?.window?.decorView ?: return@post
            if (action == MotionEvent.ACTION_DOWN) touchDownAt = eventTime
            val ev = MotionEvent.obtain(touchDownAt, eventTime, action, x, y, 0)
            view.dispatchTouchEvent(ev)
            ev.recycle()
        }
    }

    fun release() {
        released = true
        main.removeCallbacksAndMessages(null)
        main.post {
            if (displayListenerRegistered) {
                runCatching { context.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(displayListener) }
                displayListenerRegistered = false
            }
            presentation?.dismiss()
            presentation = null
            carDisplay?.release()
            carDisplay = null
            stopMirrorProjection()
            aaOnSurface = null
            aaOnTouch = null
        }
    }

    companion object {
        private const val TAG = "CarDisplay"
    }
}
