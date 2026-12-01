package dev.aurolink.app.video

import android.app.Presentation
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import dev.aurolink.app.R
import dev.aurolink.app.widgets.NowPlayingInfo
import java.io.File

/**
 * The screen the car shows when nothing is being mirrored: a big clock in
 * the middle and large tiles for a touchscreen in a moving car. Rendered on
 * our own private virtual display, so it needs no screen-capture permission
 * and Samsung DeX never sees it.
 */
class CarHomePresentation(
    context: Context,
    display: Display,
    private val tiles: List<Tile>,
    /**
     * Owner reported having no way to leave CarAALink from its own home
     * screen at all -- AA/Mirror both got a corner button for this (see
     * AaCarPresentation/MirrorPresentation), the home screen never did, on
     * the assumption that being on it already meant "home". Wired to the
     * same phone-back action as Mirror's button: it backs out on the phone
     * side rather than tearing down the whole USB session.
     */
    private val onExit: (() -> Unit)? = null,
) : Presentation(context, display) {

    data class Tile(val label: String, val iconRes: Int, val color: Int, val onTap: () -> Unit)

    private lateinit var statusView: TextView
    private lateinit var infoView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dev.aurolink.app.RussianLocale.applyToResources(context)
        val frame = FrameLayout(context).apply { setBackgroundColor(Color.parseColor("#0A0F12")) }
        val built = buildHomeContent(context, tiles, hasTopStartButton = onExit != null)
        statusView = built.statusView
        infoView = built.infoView
        frame.addView(built.root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (onExit != null) {
            fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()
            frame.addView(
                TextView(context).apply {
                    text = "‹"
                    contentDescription = context.getString(R.string.back_button)
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
                    typeface = Typeface.DEFAULT_BOLD
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.argb(200, 31, 42, 48))
                    }
                    isClickable = true
                    setOnClickListener { onExit.invoke() }
                },
                FrameLayout.LayoutParams(dp(52), dp(52), Gravity.TOP or Gravity.START).apply {
                    setMargins(dp(12), dp(12), 0, 0)
                },
            )
        }
        // Some hardware encoders emit nothing for an unchanged screen; the car
        // pulls frames continuously and gives up if they stop. A 1px view that
        // flickers between two near-identical colours keeps frames flowing.
        val ticker = android.view.View(context)
        frame.addView(ticker, FrameLayout.LayoutParams(1, 1))
        CarFramePulse(ticker)
        setContentView(frame)
    }

    fun setStatus(text: String) {
        if (::statusView.isInitialized) statusView.text = text
    }

    /** Line under the date (weather, etc.). */
    fun setInfo(text: String) {
        if (::infoView.isInitialized) infoView.text = text
    }

    companion object {
        /** Image the owner picked on the phone (Settings tab in the app). */
        fun backgroundFile(context: Context) = File(context.applicationContext.filesDir, "car_background.jpg")

        private val bgCacheLock = Any()
        private var cachedBgKey: Pair<String, Long>? = null
        private var cachedBgBitmap: android.graphics.Bitmap? = null

        internal fun cachedBackground(file: File): android.graphics.Bitmap? = synchronized(bgCacheLock) {
            val key = file.absolutePath to file.lastModified()
            if (cachedBgKey == key) cachedBgBitmap else null
        }

        internal fun loadBackgroundAsync(file: File, onLoaded: (android.graphics.Bitmap) -> Unit) {
            val key = file.absolutePath to file.lastModified()
            val cached = synchronized(bgCacheLock) {
                if (cachedBgKey == key) cachedBgBitmap else null
            }
            if (cached != null) {
                onLoaded(cached)
                return
            }
            Thread({
                val bmp = runCatching { BitmapFactory.decodeFile(file.path) }.getOrNull() ?: return@Thread
                synchronized(bgCacheLock) {
                    cachedBgKey = key
                    cachedBgBitmap = bmp
                }
                Handler(Looper.getMainLooper()).post { onLoaded(bmp) }
            }, "CarHomeBgDecode").apply { isDaemon = true }.start()
        }
    }
}

/** What [buildHomeContent] returns: the full view plus the two live-updatable pieces. */
data class CarHomeContent(val root: android.view.View, val statusView: TextView, val infoView: TextView)

/**
 * Builds the car home screen's content -- background photo, clock, tiles --
 * as a plain [android.view.View] tree, decoupled from [Presentation] so the
 * exact same screen can be shown both on the car (via [CarHomePresentation])
 * and in an on-phone preview ([dev.aurolink.app.aa.AaPreviewActivity]) without
 * two implementations drifting apart.
 */
fun buildHomeContent(
    context: Context,
    tiles: List<CarHomePresentation.Tile>,
    hasTopStartButton: Boolean = false,
): CarHomeContent {
    fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()

    fun tileView(tile: CarHomePresentation.Tile) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        background = GradientDrawable().apply {
            cornerRadius = dp(24).toFloat()
            setColor(tile.color)
        }
        isClickable = true
        setOnClickListener { tile.onTap() }
        addView(ImageView(context).apply {
            setImageResource(tile.iconRes)
            setColorFilter(Color.WHITE)
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        addView(TextView(context).apply {
            text = tile.label
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(6), 0, 0)
        })
    }

    val pad = dp(24)
    val frame = FrameLayout(context).apply { setBackgroundColor(Color.parseColor("#0A0F12")) }
    val bgView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        setColorFilter(Color.argb(90, 0, 0, 0)) // keep text readable on bright photos
        visibility = View.GONE
    }
    frame.addView(bgView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    CarHomePresentation.backgroundFile(context).takeIf { it.exists() }?.let { file ->
        CarHomePresentation.loadBackgroundAsync(file) { bmp ->
            bgView.setImageDrawable(BitmapDrawable(context.resources, bmp))
            bgView.visibility = View.VISIBLE
        }
    }

    val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad, pad, pad, pad)
    }
    val headerStartOffset = if (hasTopStartButton) dp(56) else 0
    val statusView = TextView(context).apply {
        setTextColor(Color.parseColor("#C9D3DA"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        if (headerStartOffset > 0) setPadding(headerStartOffset, 0, 0, 0)
    }
    root.addView(statusView)

    // Phone widgets: battery (always available) and now-playing (needs
    // notification access -- see MediaListenerService -- so it just shows
    // nothing when that permission isn't granted, rather than an error).
    val widgetsView = TextView(context).apply {
        setTextColor(Color.parseColor("#9AA7AE"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setPadding(headerStartOffset, dp(4), 0, 0)
    }
    root.addView(widgetsView)
    val widgetHandler = Handler(Looper.getMainLooper())
    val widgetTick = object : Runnable {
        override fun run() {
            val battery = context.getSystemService(BatteryManager::class.java)
                ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }
            val parts = mutableListOf<String>()
            if (battery != null) parts += context.getString(R.string.car_phone_battery, battery)
            NowPlayingInfo.snapshot()?.let { np ->
                np.summary()?.let {
                    parts += context.getString(if (np.isPlaying) R.string.car_playing else R.string.car_paused, it)
                }
            }
            widgetsView.text = parts.joinToString("   •   ")
            widgetHandler.postDelayed(this, 3000)
        }
    }
    widgetsView.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            widgetHandler.removeCallbacks(widgetTick)
            widgetTick.run()
        }
        override fun onViewDetachedFromWindow(v: View) { widgetHandler.removeCallbacks(widgetTick) }
    })

    val center = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
    }
    center.addView(TextClock(context).apply {
        format12Hour = "h:mm"
        format24Hour = "HH:mm"
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 84f)
        typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
    })
    center.addView(TextClock(context).apply {
        format12Hour = "EEEE, MMMM d"
        format24Hour = "EEEE, d MMMM"
        gravity = Gravity.CENTER
        setTextColor(Color.parseColor("#E3E8EC"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
    })
    val infoView = TextView(context).apply {
        gravity = Gravity.CENTER
        setTextColor(Color.parseColor("#E3E8EC"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        setPadding(0, dp(6), 0, 0)
    }
    center.addView(infoView)
    root.addView(center)

    val row = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(150))
    }
    tiles.forEachIndexed { i, tile ->
        row.addView(tileView(tile).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                if (i > 0) marginStart = dp(16)
            }
        })
    }
    root.addView(row)
    frame.addView(root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    return CarHomeContent(frame, statusView, infoView)
}
