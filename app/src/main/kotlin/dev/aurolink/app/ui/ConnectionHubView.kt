package dev.aurolink.app.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import android.view.animation.LinearInterpolator
import dev.aurolink.app.connection.ConnectionPhase

/**
 * Pure-vector OLED connection hub card matching the universal AuroLink visual language:
 * a dark glass display bezel with a luminous status ring, soft concentric waves, and
 * clean smartphone <-> car iconography (brand-agnostic).
 */
class ConnectionHubView(context: Context) : View(context) {

    private var phase: ConnectionPhase = ConnectionPhase.DISCONNECTED
    private var pulseFraction: Float = 0f
    private var pulseAnimator: ValueAnimator? = null

    private val cardRect = RectF()
    private val innerRect = RectF()
    private val iconRect = RectF()
    private val carPath = Path()
    private val wavePath = Path()

    private val cardBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val cardBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#202631")
    }
    private val innerBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#141922")
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.parseColor("#D6E0EA")
    }
    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#D6E0EA")
    }
    private val linkWavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    fun setConnectionPhase(newPhase: ConnectionPhase) {
        if (phase == newPhase) return
        phase = newPhase
        updateShaderColors()
        syncAnimation()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncAnimation()
    }

    override fun onDetachedFromWindow() {
        stopAnimation()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) syncAnimation() else stopAnimation()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val inset = dp(1f)
        cardRect.set(inset, inset, w - inset, h - inset)
        val innerInset = dp(6f)
        innerRect.set(innerInset, innerInset, w - innerInset, h - innerInset)

        cardBgPaint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            Color.parseColor("#131820"),
            Color.parseColor("#0B0E14"),
            Shader.TileMode.CLAMP,
        )
        updateShaderColors()
    }

    private fun accentColor(): Int = when (phase) {
        ConnectionPhase.STREAMING, ConnectionPhase.ATTACHED -> Color.parseColor("#34D399")
        ConnectionPhase.RECONNECTING, ConnectionPhase.SNIFFING -> Color.parseColor("#F59E0B")
        ConnectionPhase.ERROR -> Color.parseColor("#F87171")
        ConnectionPhase.DISCONNECTED -> Color.parseColor("#6E7D91")
    }

    private fun isAnimatedPhase(): Boolean =
        phase == ConnectionPhase.STREAMING ||
            phase == ConnectionPhase.ATTACHED ||
            phase == ConnectionPhase.RECONNECTING ||
            phase == ConnectionPhase.SNIFFING

    private fun updateShaderColors() {
        if (width <= 0 || height <= 0) return
        val cx = width * 0.5f
        val cy = height * 0.5f
        val accent = accentColor()
        val glowAlpha = when (phase) {
            ConnectionPhase.STREAMING, ConnectionPhase.ATTACHED -> 64
            ConnectionPhase.RECONNECTING, ConnectionPhase.SNIFFING -> 54
            ConnectionPhase.ERROR -> 46
            ConnectionPhase.DISCONNECTED -> 26
        }
        val glowRadius = minOf(width, height) * 0.48f
        glowPaint.shader = RadialGradient(
            cx, cy, glowRadius,
            intArrayOf(
                withAlpha(accent, glowAlpha),
                withAlpha(accent, glowAlpha / 3),
                Color.TRANSPARENT,
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    private fun syncAnimation() {
        if (!isAttachedToWindow || windowVisibility != VISIBLE) {
            stopAnimation()
            return
        }
        if (!isAnimatedPhase()) {
            stopAnimation()
            pulseFraction = 0f
            invalidate()
            return
        }
        if (pulseAnimator?.isRunning == true) return
        pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (phase == ConnectionPhase.RECONNECTING) 1_600L else 2_800L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                pulseFraction = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopAnimation() {
        pulseAnimator?.cancel()
        pulseAnimator = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        val cardRadius = dp(22f)
        val innerRadius = dp(17f)

        // 1. Dark glass display card + subtle double bezel
        canvas.drawRoundRect(cardRect, cardRadius, cardRadius, cardBgPaint)
        cardBorderPaint.strokeWidth = dp(1f)
        canvas.drawRoundRect(cardRect, cardRadius, cardRadius, cardBorderPaint)
        innerBorderPaint.strokeWidth = dp(1f)
        canvas.drawRoundRect(innerRect, innerRadius, innerRadius, innerBorderPaint)

        val cx = width * 0.5f
        val cy = height * 0.5f
        val baseRadius = minOf(width, height) * 0.285f
        val accent = accentColor()

        // 2. Ambient radial glow
        canvas.drawCircle(cx, cy, minOf(width, height) * 0.48f, glowPaint)

        // 3. Soft concentric ripple rings
        val rippleCount = 3
        ripplePaint.strokeWidth = dp(1f)
        for (i in 0 until rippleCount) {
            val offset = if (isAnimatedPhase()) ((pulseFraction + i.toFloat() / rippleCount) % 1f) else (i + 1f) / (rippleCount + 1f)
            val r = baseRadius + dp(8f) + offset * dp(26f)
            val alpha = ((1f - offset) * if (isAnimatedPhase()) 68f else 30f).toInt().coerceIn(0, 255)
            ripplePaint.color = withAlpha(accent, alpha)
            canvas.drawCircle(cx, cy, r, ripplePaint)
        }

        // 4. Main luminous ring with soft layered halo (hardware-accelerated)
        haloPaint.strokeWidth = dp(7f)
        haloPaint.color = withAlpha(accent, if (phase == ConnectionPhase.DISCONNECTED) 22 else 46)
        canvas.drawCircle(cx, cy, baseRadius, haloPaint)

        haloPaint.strokeWidth = dp(3.5f)
        haloPaint.color = withAlpha(accent, if (phase == ConnectionPhase.DISCONNECTED) 42 else 95)
        canvas.drawCircle(cx, cy, baseRadius, haloPaint)

        ringPaint.strokeWidth = dp(1.8f)
        ringPaint.color = withAlpha(accent, if (phase == ConnectionPhase.DISCONNECTED) 150 else 235)
        canvas.drawCircle(cx, cy, baseRadius, ringPaint)

        // 5. Smartphone <-> Car vector emblem inside the ring
        drawPhoneCarEmblem(canvas, cx, cy, baseRadius, accent)
    }

    private fun drawPhoneCarEmblem(canvas: Canvas, cx: Float, cy: Float, ringRadius: Float, accent: Int) {
        val stroke = dp(1.45f)
        val iconAlpha = if (phase == ConnectionPhase.DISCONNECTED) 185 else 240
        iconStrokePaint.strokeWidth = stroke
        iconStrokePaint.color = withAlpha(Color.parseColor("#DCE6F0"), iconAlpha)
        iconFillPaint.color = withAlpha(Color.parseColor("#DCE6F0"), iconAlpha)

        // Smartphone on the left
        val phoneW = ringRadius * 0.34f
        val phoneH = ringRadius * 0.56f
        val phoneCx = cx - ringRadius * 0.38f
        iconRect.set(phoneCx - phoneW / 2f, cy - phoneH / 2f, phoneCx + phoneW / 2f, cy + phoneH / 2f)
        canvas.drawRoundRect(iconRect, dp(4f), dp(4f), iconStrokePaint)
        // Top speaker notch & bottom gesture bar
        canvas.drawLine(
            phoneCx - phoneW * 0.16f,
            iconRect.top + phoneH * 0.13f,
            phoneCx + phoneW * 0.16f,
            iconRect.top + phoneH * 0.13f,
            iconStrokePaint,
        )
        canvas.drawLine(
            phoneCx - phoneW * 0.22f,
            iconRect.bottom - phoneH * 0.12f,
            phoneCx + phoneW * 0.22f,
            iconRect.bottom - phoneH * 0.12f,
            iconStrokePaint,
        )

        // Subtle pulse waveform between phone and car
        linkWavePaint.strokeWidth = dp(1.35f)
        linkWavePaint.color = withAlpha(accent, if (phase == ConnectionPhase.DISCONNECTED) 150 else 230)
        val waveLeft = phoneCx + phoneW / 2f + dp(4.5f)
        val waveRight = cx - dp(2.5f)
        val waveMid = (waveLeft + waveRight) * 0.5f
        val amp = dp(3.5f)
        wavePath.reset()
        wavePath.moveTo(waveLeft, cy)
        wavePath.lineTo(waveLeft + (waveMid - waveLeft) * 0.45f, cy)
        wavePath.lineTo(waveMid - dp(1.2f), cy - amp)
        wavePath.lineTo(waveMid + dp(1.2f), cy + amp)
        wavePath.lineTo(waveRight - (waveRight - waveMid) * 0.35f, cy)
        wavePath.lineTo(waveRight, cy)
        canvas.drawPath(wavePath, linkWavePaint)

        // Brand-agnostic modern car silhouette (front view) on the right
        val carW = ringRadius * 0.62f
        val carH = ringRadius * 0.40f
        val carCx = cx + ringRadius * 0.34f
        val carTop = cy - carH * 0.52f
        val carMidY = cy - carH * 0.04f
        val carBottom = cy + carH * 0.42f

        // Cabin roofline + windshield
        carPath.reset()
        carPath.moveTo(carCx - carW * 0.36f, carMidY)
        carPath.lineTo(carCx - carW * 0.24f, carTop)
        carPath.lineTo(carCx + carW * 0.24f, carTop)
        carPath.lineTo(carCx + carW * 0.36f, carMidY)
        canvas.drawPath(carPath, iconStrokePaint)

        // Lower body
        iconRect.set(carCx - carW * 0.48f, carMidY, carCx + carW * 0.48f, carBottom)
        canvas.drawRoundRect(iconRect, dp(4f), dp(4f), iconStrokePaint)

        // Subtle left & right headlights
        val lightY = (carMidY + carBottom) * 0.52f
        val lightW = carW * 0.13f
        canvas.drawLine(carCx - carW * 0.38f, lightY, carCx - carW * 0.38f + lightW, lightY, linkWavePaint)
        canvas.drawLine(carCx + carW * 0.38f - lightW, lightY, carCx + carW * 0.38f, lightY, linkWavePaint)

        // Wheels (short vertical feet)
        val wheelH = dp(3.5f)
        val wheelOffsetX = carW * 0.32f
        canvas.drawLine(carCx - wheelOffsetX, carBottom, carCx - wheelOffsetX, carBottom + wheelH, iconStrokePaint)
        canvas.drawLine(carCx + wheelOffsetX, carBottom, carCx + wheelOffsetX, carBottom + wheelH, iconStrokePaint)
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
}
