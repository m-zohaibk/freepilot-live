package com.mobilerun.portal.geminilive

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.sin

/**
 * Modern living voice centerpiece replacing the old static speaker/mic button.
 * Renders a layered warm-obsidian & liquid-amber halo, rotating glass orbital ring,
 * and smooth harmonic equalizer bars reflecting READY / CONNECTING / LISTENING states.
 */
class PilotWaveOrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    enum class OrbState { READY, CONNECTING, LISTENING, SILENT }

    private var state: OrbState = OrbState.READY
    private var phase = 0f
    private var pressScale = 1f
    private var animator: ValueAnimator? = null
    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
    }
    private val outerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.2f)
    }
    private val sweepArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(2.4f)
    }
    private val glassSpecPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val barRect = RectF()
    private val arcRect = RectF()
    private var cachedSize = 0

    init {
        isClickable = true
        isFocusable = true
        contentDescription = "Start or stop Live"
    }

    fun setState(newState: OrbState) {
        if (state == newState) return
        state = newState
        cachedSize = 0 // refresh gradients for active accent nuance
        invalidate()
    }

    fun getState(): OrbState = state

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startLoop()
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        super.onDetachedFromWindow()
    }

    fun resumeLoop() {
        if (isAttachedToWindow) startLoop()
    }

    fun pauseLoop() {
        animator?.pause()
    }

    private fun startLoop() {
        if (animator != null) {
            if (animator?.isPaused == true) animator?.resume()
            return
        }
        animator = ValueAnimator.ofFloat(0f, (Math.PI * 2.0).toFloat()).apply {
            duration = 3200L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopLoop() {
        animator?.cancel()
        animator = null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                animate().scaleX(0.94f).scaleY(0.94f).setDuration(90L).start()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
            }
        }
        return super.onTouchEvent(event)
    }

    private fun ensureShaders(cx: Float, cy: Float, minDim: Int) {
        if (cachedSize == minDim && minDim > 0) return
        cachedSize = minDim
        val outerR = minDim * 0.49f
        val coreR = minDim * 0.28f

        val haloPeak = when (state) {
            OrbState.LISTENING -> Color.argb(125, 255, 130, 48)
            OrbState.CONNECTING -> Color.argb(105, 255, 178, 74)
            OrbState.SILENT -> Color.argb(95, 240, 100, 35)
            OrbState.READY -> Color.argb(80, 240, 100, 35)
        }
        haloPaint.shader = RadialGradient(
            cx, cy, outerR,
            intArrayOf(haloPeak, Color.argb(26, 240, 100, 35), Color.TRANSPARENT),
            floatArrayOf(0.25f, 0.65f, 1f),
            Shader.TileMode.CLAMP,
        )

        val coreTop = when (state) {
            OrbState.LISTENING -> Color.rgb(255, 166, 74)
            OrbState.CONNECTING -> Color.rgb(255, 186, 86)
            OrbState.SILENT -> Color.rgb(218, 106, 46)
            OrbState.READY -> Color.rgb(44, 34, 28)
        }
        val coreMid = when (state) {
            OrbState.LISTENING -> Color.rgb(240, 100, 35)
            OrbState.CONNECTING -> Color.rgb(228, 108, 34)
            OrbState.SILENT -> Color.rgb(168, 68, 26)
            OrbState.READY -> Color.rgb(28, 22, 19)
        }
        val coreBot = when (state) {
            OrbState.LISTENING -> Color.rgb(156, 46, 16)
            OrbState.CONNECTING -> Color.rgb(138, 52, 18)
            OrbState.SILENT -> Color.rgb(74, 30, 16)
            OrbState.READY -> Color.rgb(18, 14, 12)
        }
        corePaint.shader = RadialGradient(
            cx - coreR * 0.25f, cy - coreR * 0.35f, coreR * 1.45f,
            intArrayOf(coreTop, coreMid, coreBot),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )

        rimPaint.shader = LinearGradient(
            cx - coreR, cy - coreR, cx + coreR, cy + coreR,
            intArrayOf(
                if (state == OrbState.READY) Color.argb(180, 255, 154, 60)
                else Color.argb(230, 255, 226, 194),
                Color.argb(60, 240, 100, 35),
                Color.argb(130, 255, 154, 60),
            ),
            null,
            Shader.TileMode.CLAMP,
        )

        sweepArcPaint.shader = SweepGradient(
            cx, cy,
            intArrayOf(
                Color.TRANSPARENT,
                Color.argb(165, 255, 154, 60),
                Color.argb(255, 255, 224, 186),
                Color.TRANSPARENT,
            ),
            floatArrayOf(0f, 0.14f, 0.26f, 0.42f),
        )

        glassSpecPaint.shader = LinearGradient(
            cx, cy - coreR, cx, cy,
            intArrayOf(Color.argb(58, 255, 255, 255), Color.TRANSPARENT),
            null,
            Shader.TileMode.CLAMP,
        )

        barPaint.shader = LinearGradient(
            cx, cy - coreR * 0.48f, cx, cy + coreR * 0.48f,
            intArrayOf(
                Color.rgb(255, 248, 240),
                if (state == OrbState.READY) Color.rgb(255, 154, 60)
                else Color.rgb(255, 214, 170),
            ),
            null,
            Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val minDim = minOf(width, height)
        if (minDim <= 0) return
        val cx = w / 2f
        val cy = h / 2f
        ensureShaders(cx, cy, minDim)

        val breathSpeed = when (state) {
            OrbState.LISTENING -> 2.0f
            OrbState.CONNECTING -> 3.0f
            OrbState.SILENT -> 1.0f
            OrbState.READY -> 1.0f
        }
        val breath = (sin(phase * breathSpeed) * 0.5f + 0.5f)
        val coreR = minDim * 0.275f * (1f + breath * when (state) {
            OrbState.LISTENING -> 0.055f
            OrbState.CONNECTING -> 0.03f
            else -> 0.02f
        }) * pressScale

        // Ambient liquid-amber halo
        canvas.save()
        val haloScale = 0.96f + breath * (if (state == OrbState.LISTENING) 0.14f else 0.06f)
        canvas.scale(haloScale, haloScale, cx, cy)
        canvas.drawCircle(cx, cy, minDim * 0.49f, haloPaint)
        canvas.restore()

        // Outer subtle concentric orbit rings
        outerRingPaint.color = Color.argb(
            if (state == OrbState.LISTENING) 72 else 36,
            255, 168, 88,
        )
        canvas.drawCircle(cx, cy, minDim * (0.43f + breath * 0.02f), outerRingPaint)

        outerRingPaint.color = Color.argb(
            if (state == OrbState.LISTENING) 105 else 56,
            240, 100, 35,
        )
        val midRingR = minDim * (0.355f + breath * 0.018f)
        canvas.drawCircle(cx, cy, midRingR, outerRingPaint)

        // Rotating specular orbital arc (faster when connecting/listening)
        canvas.save()
        val deg = Math.toDegrees(phase.toDouble()).toFloat() * when (state) {
            OrbState.CONNECTING -> 2.0f
            OrbState.LISTENING -> 1.3f
            else -> 0.5f
        }
        canvas.rotate(deg, cx, cy)
        arcRect.set(cx - midRingR, cy - midRingR, cx + midRingR, cy + midRingR)
        canvas.drawArc(arcRect, 0f, 150f, false, sweepArcPaint)
        canvas.restore()

        // Core liquid glass orb
        canvas.drawCircle(cx, cy, coreR, corePaint)
        canvas.drawCircle(cx, cy, coreR, rimPaint)

        // Top subtle specular highlight arc inside the orb
        val specW = coreR * 0.68f
        val specH = coreR * 0.36f
        canvas.drawOval(
            cx - specW,
            cy - coreR * 0.84f,
            cx + specW,
            cy - coreR * 0.84f + specH * 2f,
            glassSpecPaint,
        )

        // 7 sleek harmonic soundwave bars in the center (no static speaker/mic icon!)
        val barCount = 7
        val barWidth = dp(4.8f)
        val barGap = dp(5.8f)
        val totalW = barCount * barWidth + (barCount - 1) * barGap
        val startX = cx - totalW / 2f
        val maxBarH = coreR * 0.92f
        val baseWeights = floatArrayOf(0.32f, 0.58f, 0.84f, 1.0f, 0.84f, 0.58f, 0.32f)

        for (i in 0 until barCount) {
            val wave = when (state) {
                OrbState.LISTENING -> {
                    val v1 = sin(phase * 3.0f + i * 0.95f) * 0.5f + 0.5f
                    val v2 = cos(phase * 2.0f - i * 0.65f) * 0.5f + 0.5f
                    0.34f + 0.66f * (0.6f * v1 + 0.4f * v2)
                }
                OrbState.CONNECTING -> {
                    val travel = sin(phase * 3.0f - i * 0.8f) * 0.5f + 0.5f
                    0.24f + 0.56f * travel
                }
                OrbState.SILENT -> {
                    val gentle = sin(phase * 1.5f + i * 0.7f) * 0.5f + 0.5f
                    0.22f + 0.28f * gentle
                }
                OrbState.READY -> {
                    val idle = sin(phase * 1.0f + i * 0.65f) * 0.5f + 0.5f
                    0.26f + 0.30f * idle
                }
            }
            val barH = (maxBarH * baseWeights[i] * wave).coerceAtLeast(dp(6f))
            val left = startX + i * (barWidth + barGap)
            barRect.set(left, cy - barH / 2f, left + barWidth, cy + barH / 2f)
            canvas.drawRoundRect(barRect, barWidth / 2f, barWidth / 2f, barPaint)
        }
    }
}
