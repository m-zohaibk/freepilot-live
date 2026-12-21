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
    @Volatile private var checklist: List<Pair<String, Boolean>> =
        emptyList()

    /** Cursor ke sath chhoti checklist: done tick, pending loading. */
    fun setChecklist(items: List<Pair<String, Boolean>>) {
        val clean = items.take(5)
        if (checklist == clean) return
        checklist = clean
        mainHandler.post {
            ensureWorkAnimator()
            view?.invalidate()
        }
    }

    /** Cursor ke sath chhota processing/status badge; null = gayab. */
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
        val needAnim = (working || processingText != null ||
            checklist.any { !it.second }) && view != null
        if (needAnim && workAnimator == null) {
            workAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
                duration = 900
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
            // Teal -> green -> blue, same language as the app icon.
            shader = LinearGradient(
                dp(6f), dp(6f), dp(46f), dp(56f),
                intArrayOf(
                    Color.rgb(0, 191, 166),
                    Color.rgb(46, 230, 168),
                    Color.rgb(0, 194, 255),
                ),
                null, Shader.TileMode.CLAMP,
            )
        }
        private val arrowShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(110, 5, 5, 25)
            style = Paint.Style.FILL
        }
        private val sparkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0, 229, 255)
            style = Paint.Style.FILL
        }
        private val arrowStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0, 255, 240)
            style = Paint.Style.STROKE
            strokeWidth = dp(2.2f)
            strokeJoin = Paint.Join.ROUND
        }
        private val eyeWhite = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val eyeStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(6, 40, 46)
            style = Paint.Style.STROKE
            strokeWidth = dp(1.4f)
        }
        private val pupil = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(8, 32, 38)
            style = Paint.Style.FILL
        }
        private val iris = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0, 191, 166)
            style = Paint.Style.FILL
        }
        private val highlight = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val workRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(46, 230, 168)
            style = Paint.Style.STROKE
            strokeWidth = dp(2f)
        }
        private val workDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0, 229, 255)
            style = Paint.Style.FILL
        }
        private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(232, 9, 24, 32)
            style = Paint.Style.FILL
        }
        private val pillStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(46, 230, 168)
            style = Paint.Style.STROKE
            strokeWidth = dp(1.3f)
        }
        private val pillDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(46, 230, 168)
            style = Paint.Style.FILL
        }
        private val pillText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = dp(12.5f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        private val checkText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = dp(11f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        private val checkDonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(46, 230, 168)
            style = Paint.Style.STROKE
            strokeWidth = dp(2f)
            strokeCap = Paint.Cap.ROUND
        }
        private val checkPendingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(160, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = dp(1.6f)
        }
        private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0, 229, 255)
            style = Paint.Style.STROKE
            strokeWidth = dp(3f)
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
                // Soft outer glow ring.
                ripplePaint.alpha = rippleAlpha / 3
                canvas.drawCircle(tip, tip, rippleRadius * 1.35f, ripplePaint)
            }
            if (working) {
                // Ghoomti hui chhoti ring + teen dots: kaam chal raha hai.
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
            canvas.scale(pressScale * cursorScale * 0.82f, pressScale * cursorScale * 0.82f, tip, tip) // smaller neon cursor
            // Classic arrow cursor, tip at (TIP_DP, TIP_DP).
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
            // Cute face above the cursor (eyes ki jagah poora face).
            val fx = dp(46f); val fy = dp(15f); val fr = dp(13f)
            canvas.drawCircle(fx, fy + dp(1.5f), fr, arrowShadow)
            val petId = CharacterStudio.selectedId(context)
            val pet = CharacterStudio.petFor(petId)
            val facePaint = android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG,
            ).apply { color = pet.color }
            // Ears / antenna per character.
            when (pet.ear) {
                "cat", "panda" -> {
                    canvas.drawCircle(fx - dp(9f), fy - dp(10f), dp(5f), facePaint)
                    canvas.drawCircle(fx + dp(9f), fy - dp(10f), dp(5f), facePaint)
                }
                "bunny" -> {
                    canvas.drawOval(android.graphics.RectF(fx-dp(11f),fy-dp(24f),fx-dp(4f),fy-dp(8f)), facePaint)
                    canvas.drawOval(android.graphics.RectF(fx+dp(4f),fy-dp(24f),fx+dp(11f),fy-dp(8f)), facePaint)
                }
                "frog", "owl" -> {
                    canvas.drawCircle(fx - dp(8f), fy - dp(11f), dp(4.5f), facePaint)
                    canvas.drawCircle(fx + dp(8f), fy - dp(11f), dp(4.5f), facePaint)
                }
                "bee" -> {
                    val wing = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                        .apply { color = android.graphics.Color.argb(170, 180, 240, 255) }
                    canvas.drawOval(android.graphics.RectF(fx-dp(20f),fy-dp(12f),fx-dp(8f),fy), wing)
                    canvas.drawOval(android.graphics.RectF(fx+dp(8f),fy-dp(12f),fx+dp(20f),fy), wing)
                }
                else -> {
                    canvas.drawLine(fx, fy - fr, fx, fy - fr - dp(7f), facePaint.apply{strokeWidth=dp(2.5f)})
                    canvas.drawCircle(fx, fy - fr - dp(9f), dp(3.5f), facePaint)
                }
            }
            val customBmp = if (petId == "custom") CharacterStudio.customBitmap(context) else null
            if (customBmp != null) {
                val clip = android.graphics.Path().apply {
                    addCircle(fx, fy, fr, android.graphics.Path.Direction.CW)
                }
                canvas.save(); canvas.clipPath(clip)
                canvas.drawBitmap(customBmp, null,
                    android.graphics.RectF(fx-fr, fy-fr, fx+fr, fy+fr), null)
                canvas.restore()
            } else {
                canvas.drawCircle(fx, fy, fr, facePaint)
            }
            val cheekPaint = android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG,
            ).apply { color = android.graphics.Color.argb(150, 255, 138, 128) }
            canvas.drawCircle(fx - dp(7f), fy + dp(3.5f), dp(3f), cheekPaint)
            canvas.drawCircle(fx + dp(7f), fy + dp(3.5f), dp(3f), cheekPaint)
            if (petId != "custom") drawEye(canvas, fx - dp(4.5f), fy - dp(1.5f))
            if (petId != "custom") drawEye(canvas, fx + dp(4.5f), fy - dp(1.5f))
            val smilePaint = android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG,
            ).apply {
                color = android.graphics.Color.rgb(10, 32, 39)
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = dp(1.8f)
                strokeCap = android.graphics.Paint.Cap.ROUND
            }
            canvas.drawArc(
                android.graphics.RectF(
                    fx - dp(4.5f), fy + dp(1f),
                    fx + dp(4.5f), fy + dp(8f),
                ), 20f, 140f, false, smilePaint,
            )
            canvas.restore()
            canvas.restore()

            // Skydive-style crisp status tag right beside cursor; flips left/up near edges.
            processingText?.let { raw ->
                val dots = ".".repeat(1 + ((workAngle / 120f).toInt() % 3))
                val label = raw.removeSuffix("...") + dots
                val textW = pillText.measureText(label)
                val pillW = (textW + dp(28f)).coerceAtMost(viewWidthPx - dp(6f))
                val pillH = dp(26f)
                val dm = context.resources.displayMetrics
                val screenWpx = dm.widthPixels
                val screenHpx = dm.heightPixels
                val rightX = tipOffsetX + dp(42f)
                val leftX = tipOffsetX - dp(10f) - pillW
                val rawLeft = if (tipX + dp(42f) + pillW > screenWpx - dp(6f)) leftX else rightX
                val left = rawLeft.coerceIn(dp(2f), (viewWidthPx - pillW - dp(2f)).coerceAtLeast(dp(2f)))
                val top = if (tipY + dp(42f) > screenHpx - dp(8f)) {
                    (tipOffsetY - dp(30f)).coerceAtLeast(dp(2f))
                } else {
                    (tipOffsetY + dp(6f)).coerceAtMost(viewHeightPx - pillH - dp(2f))
                }
                val rect = android.graphics.RectF(
                    left, top, left + pillW, top + pillH,
                )
                canvas.drawRoundRect(rect, pillH / 2, pillH / 2, pillPaint)
                canvas.drawRoundRect(rect, pillH / 2, pillH / 2, pillStroke)
                val pulse = 155 + (100f * kotlin.math.abs(
                    kotlin.math.sin(Math.toRadians(workAngle.toDouble())),
                )).toInt()
                pillDotPaint.alpha = pulse.coerceIn(120, 255)
                canvas.drawCircle(left + dp(11f), top + pillH / 2f, dp(3.1f), pillDotPaint)
                canvas.drawText(
                    label, left + dp(19f),
                    top + pillH / 2 - (pillText.descent() +
                        pillText.ascent()) / 2,
                    pillText,
                )
            }
            drawChecklist(canvas)
        }

        private fun drawChecklist(canvas: Canvas) {
            val items = checklist
            if (items.isEmpty()) return
            val rowH = dp(19f)
            val cardW = dp(168f)
            val cardH = rowH * items.size + dp(10f)
            val dm = context.resources.displayMetrics
            val rightX = tipOffsetX + dp(42f)
            val left = if (tipX + dp(42f) + cardW > dm.widthPixels) {
                (tipOffsetX - dp(10f) - cardW).coerceAtLeast(dp(2f))
            } else rightX
            var top = tipOffsetY + dp(38f)
            if (tipY + dp(38f) + cardH > dm.heightPixels) {
                top = (tipOffsetY - cardH - dp(6f)).coerceAtLeast(dp(2f))
            }
            val rect = android.graphics.RectF(
                left, top, left + cardW, top + cardH,
            )
            canvas.drawRoundRect(rect, dp(12f), dp(12f), pillPaint)
            canvas.drawRoundRect(rect, dp(12f), dp(12f), pillStroke)
            val firstPending = items.indexOfFirst { !it.second }
            items.forEachIndexed { i, (label, done) ->
                val cy = top + dp(5f) + rowH * i + rowH / 2
                val cx = left + dp(14f)
                when {
                    done -> {
                        // Tick
                        canvas.drawLine(
                            cx - dp(4f), cy, cx - dp(1f), cy + dp(3.5f),
                            checkDonePaint,
                        )
                        canvas.drawLine(
                            cx - dp(1f), cy + dp(3.5f),
                            cx + dp(5f), cy - dp(4f), checkDonePaint,
                        )
                    }
                    i == firstPending -> {
                        // Animated loading arc: ye step chal raha hai.
                        val arc = android.graphics.RectF(
                            cx - dp(5f), cy - dp(5f),
                            cx + dp(5f), cy + dp(5f),
                        )
                        canvas.drawArc(
                            arc, workAngle, 270f, false,
                            checkDonePaint,
                        )
                    }
                    else -> canvas.drawCircle(
                        cx, cy, dp(4.5f), checkPendingPaint,
                    )
                }
                checkText.alpha = if (done) 170 else 255
                canvas.drawText(
                    label, left + dp(26f),
                    cy - (checkText.descent() + checkText.ascent()) / 2,
                    checkText,
                )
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
