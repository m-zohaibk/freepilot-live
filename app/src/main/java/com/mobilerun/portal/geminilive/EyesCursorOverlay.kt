package com.mobilerun.portal.geminilive

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.LinearGradient
import android.graphics.Path
import android.graphics.Shader
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.OvershootInterpolator
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.hypot
import kotlin.random.Random

/**
 * Visible agent pointer: a classic arrow cursor with a pair of eyes inside it.
 * The arrow TIP is the tap point. Pupils look toward the movement direction,
 * blink occasionally and on tap, and a ripple + scale press plays at the exact
 * tap moment. Non-touchable overlay; never blocks the user's touches.
 */
class EyesCursorOverlay(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    /** View size; arrow tip sits at (tipOffsetX, tipOffsetY) inside the window. */
    private val viewWidthPx = dp(360f).toInt()
    private val viewHeightPx = dp(220f).toInt()
    private val tipOffsetX = dp(155f)
    private val tipOffsetY = dp(44f)

    @Volatile
    private var tipX = 0f
    @Volatile
    private var tipY = 0f
    private var lookDx = 0f
    private var lookDy = 0f
    private var blink = 0f // 0 open, 1 closed
    private var pressScale = 1f
    private var rippleRadius = 0f
    private var rippleAlpha = 0

    @Volatile
    private var view: CursorView? = null
    private var params: WindowManager.LayoutParams? = null
    private var cursorScale: Float = 1f
    private var blinkRunnable: Runnable? = null
    @Volatile private var working = false
    @Volatile private var processingText: String? = null
    /** Checklist removed per user preference; single processing bar only. */
    @Suppress("UNUSED_PARAMETER")
    fun setChecklist(items: List<Pair<String, Boolean>>) {
        // Intentionally no-op: only the single processing bar is displayed.
    }

    /** Single compact processing/status bar beside the cursor; null = hidden. */
    fun setProcessingText(text: String?) {
        val clean = text?.let {
            GeminiLiveProtocol.sanitizeProcessingText(it)
        }
        if (processingText == clean) return
        processingText = clean
        mainHandler.post {
            ensureWorkAnimator()
            view?.invalidate()
        }
    }
    private var workAngle = 0f
    private var workAnimator: ValueAnimator? = null
    private var glideAnimator: ValueAnimator? = null
    private var pressAnimator: ValueAnimator? = null
    @Volatile private var pendingLatch: CountDownLatch? = null

    private fun ensureWorkAnimator() {
        val needAnim = (working || processingText != null) && view != null
        if (needAnim && workAnimator == null) {
            workAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
                duration = 950
                repeatCount = ValueAnimator.INFINITE
                interpolator = android.view.animation.LinearInterpolator()
                addUpdateListener {
                    workAngle = it.animatedValue as Float
                    view?.invalidate()
                }
                start()
            }
        } else if (!needAnim && workAnimator != null) {
            workAnimator?.cancel()
            workAnimator = null
        }
    }

    /** Chhoti ghoomti ring: cursor kaam par hai. Text box nahi. */
    fun setWorking(active: Boolean) {
        if (working == active) return
        working = active
        mainHandler.post {
            ensureWorkAnimator()
            view?.invalidate()
        }
    }

    val isShowing: Boolean get() = view != null

    fun show(startX: Int, startY: Int) {
        mainHandler.post {
            if (view != null) return@post
            tipX = startX.toFloat()
            tipY = startY.toFloat()
            val v = CursorView(context)
            val p = WindowManager.LayoutParams(
                viewWidthPx, viewHeightPx,
                if (Build.VERSION.SDK_INT >= 26) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE
                },
                GeminiLiveProtocol.OVERLAY_FLAGS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                alpha = GeminiLiveProtocol.OVERLAY_ALPHA
                x = (tipX - tipOffsetX).toInt()
                y = (tipY - tipOffsetY).toInt()
            }
            runCatching { windowManager.addView(v, p) }
                .onSuccess {
                    view = v
                    params = p
                    scheduleBlink()
                    ensureWorkAnimator()
                }
        }
    }

    /** Hide/show without losing position (clean screenshot capture). */
    fun setTemporarilyHidden(hidden: Boolean) {
        mainHandler.post {
            view?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        }
    }

    fun hide() {
        pendingLatch?.countDown()
        pendingLatch = null
        mainHandler.post {
            glideAnimator?.cancel()
            glideAnimator = null
            pressAnimator?.cancel()
            pressAnimator = null
            blinkRunnable?.let { mainHandler.removeCallbacks(it) }
            blinkRunnable = null
            workAnimator?.cancel()
            workAnimator = null
            view?.let { runCatching { windowManager.removeView(it) } }
            view = null
            params = null
            pendingLatch?.countDown()
            pendingLatch = null
        }
    }

    private fun scheduleBlink() {
        val runnable = object : Runnable {
            override fun run() {
                if (view == null) return
                animateBlink()
                mainHandler.postDelayed(this, Random.nextLong(2600, 4600))
            }
        }
        blinkRunnable = runnable
        mainHandler.postDelayed(runnable, Random.nextLong(1800, 3200))
    }

    private fun animateBlink() {
        ValueAnimator.ofFloat(0f, 1f, 0f).apply {
            duration = 160
            addUpdateListener {
                blink = it.animatedValue as Float
                view?.invalidate()
            }
            start()
        }
    }

    fun setCursorScale(scale: Float) {
        cursorScale = GeminiLiveProtocol.clampCursorScale(scale)
        mainHandler.post { view?.invalidate() }
    }

    private fun applyPosition() {
        val v = view ?: return
        val p = params ?: return
        p.x = (tipX - tipOffsetX).toInt()
        p.y = (tipY - tipOffsetY).toInt()
        runCatching { windowManager.updateViewLayout(v, p) }
        v.invalidate()
    }

    /**
     * Glide visibly to (x, y), then play the press ripple asynchronously so
     * taps fire right as the arrow arrives without blocking 200-750ms on the
     * ripple animation or stalling on hide().
     */
    fun moveToAndPulse(x: Int, y: Int, holdMs: Long = 0) {
        if (view == null) return
        val latch = CountDownLatch(1)
        pendingLatch?.countDown()
        pendingLatch = latch
        mainHandler.post {
            if (view == null) {
                latch.countDown()
                if (pendingLatch === latch) pendingLatch = null
                return@post
            }
            glideAnimator?.cancel()
            pressAnimator?.cancel()
            val startX = tipX
            val startY = tipY
            val dx = x - startX
            val dy = y - startY
            val distance = hypot(dx, dy)
            val glideMs = (50 + distance / 18).toLong().coerceIn(50, 110)
            if (distance > 1f) {
                lookDx = dx / distance
                lookDy = dy / distance
            }
            var released = false
            fun releaseOnce() {
                if (!released) {
                    released = true
                    latch.countDown()
                    if (pendingLatch === latch) pendingLatch = null
                }
            }
            val glide = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = glideMs
                interpolator = OvershootInterpolator(0.55f)
                addUpdateListener {
                    val f = it.animatedValue as Float
                    tipX = startX + dx * f
                    tipY = startY + dy * f
                    applyPosition()
                }
            }
            glideAnimator = glide
            glide.addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: android.animation.Animator) {
                    releaseOnce()
                }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    tipX = x.toFloat()
                    tipY = y.toFloat()
                    lookDx = 0f
                    lookDy = 0f
                    applyPosition()
                    releaseOnce()
                    if (view != null) playPress(holdMs) {}
                }
            })
            glide.start()
        }
        latch.await(300, TimeUnit.MILLISECONDS)
    }

    /** Press pulse in place (tap retry / long-press hold). */
    fun pulseOnly(holdMs: Long = 0) {
        if (view == null) return
        mainHandler.post {
            if (view != null) playPress(holdMs) {}
        }
    }

    private fun playPress(holdMs: Long, done: () -> Unit) {
        pressAnimator?.cancel()
        animateBlink()
        val press = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 110 + holdMs
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                val f = it.animatedValue as Float
                // Scale down then back up; ripple expands and fades.
                pressScale = 1f - 0.18f * kotlin.math.sin(f * Math.PI).toFloat()
                rippleRadius = dp(6f + 30f * f)
                rippleAlpha = (220 * (1f - f)).toInt()
                view?.invalidate()
            }
        }
        pressAnimator = press
        press.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationCancel(animation: android.animation.Animator) {
                pressScale = 1f
                rippleRadius = 0f
                rippleAlpha = 0
                if (pressAnimator === press) pressAnimator = null
            }
            override fun onAnimationEnd(animation: android.animation.Animator) {
                pressScale = 1f
                rippleRadius = 0f
                rippleAlpha = 0
                if (pressAnimator === press) pressAnimator = null
                view?.invalidate()
                done()
            }
        })
        press.start()
    }

    /** Glide to the swipe start, then visibly follow the swipe path. */
    fun followSwipe(x1: Int, y1: Int, x2: Int, y2: Int, swipeMs: Long = 350) {
        if (view == null) return
        moveToAndPulse(x1, y1)
        val latch = CountDownLatch(1)
        mainHandler.post {
            val dx = (x2 - x1).toFloat()
            val dy = (y2 - y1).toFloat()
            val distance = hypot(dx, dy)
            if (distance > 1f) {
                lookDx = dx / distance
                lookDy = dy / distance
            }
            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = swipeMs
                interpolator = AccelerateDecelerateInterpolator()
                addUpdateListener {
                    val f = it.animatedValue as Float
                    tipX = x1 + dx * f
                    tipY = y1 + dy * f
                    rippleRadius = dp(10f)
                    rippleAlpha = 120
                    applyPosition()
                }
            }
            var released = false
            fun releaseOnce() {
                if (!released) {
                    released = true
                    latch.countDown()
                }
            }
            if (view == null) {
                releaseOnce()
                return@post
            }
            anim.addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: android.animation.Animator) {
                    lookDx = 0f
                    lookDy = 0f
                    rippleRadius = 0f
                    rippleAlpha = 0
                    releaseOnce()
                }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    tipX = x2.toFloat()
                    tipY = y2.toFloat()
                    lookDx = 0f
                    lookDy = 0f
                    rippleRadius = 0f
                    rippleAlpha = 0
                    applyPosition()
                    releaseOnce()
                }
            })
            anim.start()
        }
        latch.await(swipeMs + 500L, TimeUnit.MILLISECONDS)
    }

    private inner class CursorView(ctx: Context) : View(ctx) {
        private val arrowFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = LinearGradient(
                dp(6f), dp(6f), dp(46f), dp(56f),
                intArrayOf(
                    Color.rgb(255, 162, 76),
                    Color.rgb(240, 100, 35),
                    Color.rgb(214, 72, 22),
                ),
                null, Shader.TileMode.CLAMP,
            )
        }
        private val arrowShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(120, 10, 6, 4)
            style = Paint.Style.FILL
        }
        private val arrowStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 226, 194)
            style = Paint.Style.STROKE
            strokeWidth = dp(2f)
            strokeJoin = Paint.Join.ROUND
        }
        private val eyeWhite = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val eyeStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(32, 20, 14)
            style = Paint.Style.STROKE
            strokeWidth = dp(1.4f)
        }
        private val pupil = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(28, 18, 12)
            style = Paint.Style.FILL
        }
        private val iris = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(240, 100, 35)
            style = Paint.Style.FILL
        }
        private val highlight = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val workRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 154, 60)
            style = Paint.Style.STROKE
            strokeWidth = dp(2f)
        }
        private val workDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 196, 120)
            style = Paint.Style.FILL
        }
        private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(236, 20, 16, 14)
            style = Paint.Style.FILL
        }
        private val pillStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(175, 240, 100, 35)
            style = Paint.Style.STROKE
            strokeWidth = dp(1.2f)
        }
        private val pillDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 154, 60)
            style = Paint.Style.FILL
        }
        private val progressTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(55, 255, 255, 255)
            style = Paint.Style.FILL
        }
        private val progressBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(240, 100, 35)
            style = Paint.Style.FILL
        }
        private val pillText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(250, 244, 238)
            textSize = dp(12f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 154, 60)
            style = Paint.Style.STROKE
            strokeWidth = dp(2.8f)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val tip = dp(TIP_DP)
            val shiftX = tipOffsetX - tip
            val shiftY = tipOffsetY - tip

            canvas.save()
            canvas.translate(shiftX, shiftY)
            // Ripple ring centered on the tap point (arrow tip).
            if (rippleAlpha > 0 && rippleRadius > 0f) {
                ripplePaint.alpha = rippleAlpha
                canvas.drawCircle(tip, tip, rippleRadius, ripplePaint)
                ripplePaint.alpha = rippleAlpha / 3
                canvas.drawCircle(tip, tip, rippleRadius * 1.35f, ripplePaint)
            }
            if (working) {
                val cx = dp(50f)
                val cy = dp(20f)
                val r = dp(11f)
                workRingPaint.alpha = 70
                canvas.drawCircle(cx, cy, r, workRingPaint)
                for (i in 0..2) {
                    val a = Math.toRadians((workAngle + i * 120f).toDouble())
                    workDotPaint.alpha = 255 - i * 70
                    canvas.drawCircle(
                        cx + (r * kotlin.math.cos(a)).toFloat(),
                        cy + (r * kotlin.math.sin(a)).toFloat(),
                        dp(2.6f - i * 0.5f), workDotPaint,
                    )
                }
            }
            canvas.save()
            canvas.scale(pressScale * cursorScale * 0.82f, pressScale * cursorScale * 0.82f, tip, tip)
            val arrow = Path().apply {
                moveTo(dp(6f), dp(6f))
                lineTo(dp(6f), dp(48f))
                lineTo(dp(19f), dp(37f))
                lineTo(dp(27f), dp(56f))
                lineTo(dp(36f), dp(52f))
                lineTo(dp(28f), dp(34f))
                lineTo(dp(46f), dp(34f))
                close()
            }
            canvas.save()
            canvas.translate(dp(1.8f), dp(2.4f))
            canvas.drawPath(arrow, arrowShadow)
            canvas.restore()
            canvas.drawPath(arrow, arrowFill)
            canvas.drawPath(arrow, arrowStroke)
            // HD character art badge above the cursor.
            val fx = dp(46f); val fy = dp(15f); val fr = dp(15f)
            canvas.drawCircle(fx, fy + dp(1.5f), fr, arrowShadow)
            val petBmp = CharacterStudio.selectedBitmap(context)
            if (petBmp != null) {
                val clip = android.graphics.Path().apply {
                    addCircle(fx, fy, fr, android.graphics.Path.Direction.CW)
                }
                canvas.save(); canvas.clipPath(clip)
                canvas.drawBitmap(
                    petBmp, null,
                    android.graphics.RectF(fx - fr, fy - fr, fx + fr, fy + fr), null,
                )
                canvas.restore()
                val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.rgb(255, 154, 60)
                    style = Paint.Style.STROKE
                    strokeWidth = dp(1.8f)
                }
                canvas.drawCircle(fx, fy, fr, ring)
            }
            canvas.restore()
            canvas.restore()

            // Single sleek processing bar beside cursor (checklist removed).
            processingText?.let { raw ->
                val dots = ".".repeat(1 + ((workAngle / 120f).toInt() % 3))
                val label = raw.removeSuffix("...") + dots
                val textW = pillText.measureText(label)
                val pillW = (textW + dp(34f)).coerceIn(dp(110f), viewWidthPx - dp(6f))
                val pillH = dp(32f)
                val dm = context.resources.displayMetrics
                val screenWpx = dm.widthPixels
                val screenHpx = dm.heightPixels
                val rightX = tipOffsetX + dp(42f)
                val leftX = tipOffsetX - dp(10f) - pillW
                val rawLeft = if (tipX + dp(42f) + pillW > screenWpx - dp(6f)) leftX else rightX
                val left = rawLeft.coerceIn(dp(2f), (viewWidthPx - pillW - dp(2f)).coerceAtLeast(dp(2f)))
                val top = if (tipY + dp(46f) > screenHpx - dp(8f)) {
                    (tipOffsetY - dp(38f)).coerceAtLeast(dp(2f))
                } else {
                    (tipOffsetY + dp(6f)).coerceAtMost(viewHeightPx - pillH - dp(2f))
                }
                val rect = android.graphics.RectF(left, top, left + pillW, top + pillH)
                canvas.drawRoundRect(rect, dp(14f), dp(14f), pillPaint)
                canvas.drawRoundRect(rect, dp(14f), dp(14f), pillStroke)

                // Pulsing live dot + single concise status label
                val pulse = 155 + (100f * kotlin.math.abs(
                    kotlin.math.sin(Math.toRadians(workAngle.toDouble())),
                )).toInt()
                pillDotPaint.alpha = pulse.coerceIn(130, 255)
                val textCenterY = top + dp(13.5f)
                canvas.drawCircle(left + dp(12f), textCenterY, dp(3.1f), pillDotPaint)
                canvas.drawText(
                    label,
                    left + dp(21f),
                    textCenterY - (pillText.descent() + pillText.ascent()) / 2f,
                    pillText,
                )

                // Sleek animated single progress bar along the bottom edge of the pill
                val barLeft = left + dp(10f)
                val barRight = left + pillW - dp(10f)
                val barTop = top + pillH - dp(6.5f)
                val barBottom = barTop + dp(3f)
                val trackRect = android.graphics.RectF(barLeft, barTop, barRight, barBottom)
                canvas.drawRoundRect(trackRect, dp(2f), dp(2f), progressTrackPaint)
                val trackW = (barRight - barLeft).coerceAtLeast(1f)
                val segW = trackW * 0.36f
                val progress = (workAngle / 360f).coerceIn(0f, 1f)
                val segStart = barLeft + (trackW - segW) * (0.5f - 0.5f * kotlin.math.cos(progress * Math.PI * 2.0)).toFloat()
                val segRect = android.graphics.RectF(segStart, barTop, segStart + segW, barBottom)
                canvas.drawRoundRect(segRect, dp(2f), dp(2f), progressBarPaint)
            }
        }

        private fun drawEye(canvas: Canvas, cx: Float, cy: Float) {
            val eyeW = dp(5.2f)
            val eyeH = dp(6.4f) * (1f - 0.88f * blink)
            canvas.drawOval(cx - eyeW, cy - eyeH, cx + eyeW, cy + eyeH, eyeWhite)
            canvas.drawOval(cx - eyeW, cy - eyeH, cx + eyeW, cy + eyeH, eyeStroke)
            if (blink < 0.7f) {
                val px = cx + lookDx * dp(2.2f)
                val py = cy + lookDy * dp(2.6f)
                canvas.drawCircle(px, py, dp(3.1f), iris)
                canvas.drawCircle(px, py, dp(2.1f), pupil)
                canvas.drawCircle(px + dp(0.9f), py - dp(0.9f), dp(0.9f), highlight)
                canvas.drawCircle(px - dp(0.8f), py + dp(0.9f), dp(0.45f), highlight)
            }
        }
    }

    companion object {
        private const val TIP_DP = 6f
    }
}
