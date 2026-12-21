package com.mobilerun.portal.geminilive

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.LinearGradient
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Skydive-style voice annotation layer: text/numbers, circles, arrows and
 * lines drawn on a full-screen non-touchable overlay. Coordinates are
 * normalized 0-1000 over the full display, same system as tap(x,y).
 * Drawings stay until clear_drawings() or Live stops; touches pass through.
 */
class DrawingOverlay(private val context: Context) {

    sealed class Item {
        data class Text(val text: String, val x: Int, val y: Int, val sizeSp: Int, val color: Int, val style: String = "plain", val font: String = "bold", val rotation: Float = 0f, val animation: String = "none") : Item()
        data class Circle(val x: Int, val y: Int, val radius: Int, val color: Int) : Item()
        data class Arrow(val x1: Int, val y1: Int, val x2: Int, val y2: Int, val color: Int) : Item()
        data class Line(val x1: Int, val y1: Int, val x2: Int, val y2: Int, val color: Int) : Item()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val items = mutableListOf<Item>()
    private var view: DrawView? = null
    private var screenW = 0
    private var screenH = 0

    /**
     * Sirf size yaad karo, window ABHI mat banao. Full-screen layer har
     * waqt screen par rehne se user touch obscured/block lagta tha;
     * window sirf pehli drawing par banta hai, clear par hat jata hai.
     */
    fun show(screenW: Int, screenH: Int) {
        this.screenW = screenW
        this.screenH = screenH
    }

    private fun ensureWindow() {
        val task = Runnable {
            // Stale detached view (system ne window hata diya ho)
            // par rukna hi display band honay ki wajah tha: dobara banao.
            if (view != null && view?.isAttachedToWindow == true) {
                windowShown = true
                view?.invalidate()
                return@Runnable
            }
            view = null
            windowShown = false
            val v = DrawView(context)
            val p = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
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
                // Obscured-touch protection: alpha 1.0 full-screen layer
                // user touches drop kar deta hai (Android 12+).
                alpha = GeminiLiveProtocol.OVERLAY_ALPHA
            }
            runCatching { windowManager.addView(v, p) }
                .onSuccess { view = v; windowShown = true }
                .onFailure { windowShown = false }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run()
        } else {
            val latch = java.util.concurrent.CountDownLatch(1)
            mainHandler.post {
                try {
                    task.run()
                } finally {
                    latch.countDown()
                }
            }
            latch.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    private var animRunning = false
    private val animRunnable = object : Runnable {
        override fun run() {
            val animated = synchronized(items) {
                items.any { it is Item.Text && it.animation != "none" }
            }
            if (animated && view?.isAttachedToWindow == true) {
                view?.invalidate()
                mainHandler.postDelayed(this, 50)
            } else {
                animRunning = false
            }
        }
    }

    fun hide() {
        mainHandler.post {
            animRunning = false
            mainHandler.removeCallbacks(animRunnable)
            view?.let { runCatching { windowManager.removeView(it) } }
            view = null
            windowShown = false
            synchronized(items) { items.clear() }
        }
    }

    fun add(item: Item) {
        synchronized(items) { items.add(item) }
        ensureWindow()
        mainHandler.post {
            view?.invalidate()
            if (item is Item.Text && item.animation != "none" && !animRunning) {
                animRunning = true
                mainHandler.postDelayed(animRunnable, 50)
            }
        }
    }

    fun clear() {
        synchronized(items) { items.clear() }
        // Window hi hata do taake screen bilkul free ho jaye.
        mainHandler.post {
            animRunning = false
            mainHandler.removeCallbacks(animRunnable)
            view?.let { runCatching { windowManager.removeView(it) } }
            view = null
            windowShown = false
        }
    }

    fun count(): Int = synchronized(items) { items.size }

    /** Window asal mein screen par laga hai ya nahi (draw verify). */
    @Volatile var windowShown: Boolean = false
        private set

    /** Draw the same annotations onto a captured bitmap (save screenshot). */
    fun renderOnto(bitmap: Bitmap) {
        val canvas = Canvas(bitmap)
        val snapshot = synchronized(items) { items.toList() }
        snapshot.forEach { drawItem(canvas, it, bitmap.width, bitmap.height) }
    }

    private fun px(value: Int, size: Int): Float =
        GeminiLiveProtocol.relativeToPixel(value, size).toFloat()

    private fun drawItem(canvas: Canvas, item: Item, w: Int, h: Int) {
        val density = context.resources.displayMetrics.density
        when (item) {
            is Item.Text -> {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = item.color
                    textSize = item.sizeSp * density * (w / 1080f).coerceIn(0.5f, 1.5f)
                    isFakeBoldText = true
                    typeface = when (item.font.lowercase()) {
                        "serif" -> Typeface.create(Typeface.SERIF, Typeface.BOLD)
                        "mono" -> Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                        "cursive" -> Typeface.create("cursive", Typeface.BOLD)
                        "rounded" -> Typeface.create("sans-serif-rounded", Typeface.BOLD)
                        else -> Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                    }
                    setShadowLayer(6f, 0f, 0f, Color.BLACK)
                }
                val x = px(item.x, w)
                var y = px(item.y, h)
                // Animation: bounce/dance/pulse time offset.
                val t = System.currentTimeMillis() / 1000.0
                when (item.animation.lowercase()) {
                    "bounce", "dance" ->
                        y += (kotlin.math.sin(t * 6) *
                            paint.textSize * 0.35).toFloat()
                    "pulse" -> paint.textSize *=
                        (1f + 0.12f * kotlin.math.sin(t * 5).toFloat())
                }
                // Lamba text: wrap + screen width fit shrink.
                val maxChars = (w / (paint.textSize * 0.62f))
                    .toInt().coerceIn(8, 24)
                val lines = GeminiLiveProtocol.wrapDrawText(
                    item.text, maxChars,
                ).ifEmpty { listOf(item.text) }
                var textW = lines.maxOf { paint.measureText(it) }
                val maxW = w * 0.92f
                if (textW > maxW) {
                    paint.textSize *= maxW / textW
                    textW = lines.maxOf { paint.measureText(it) }
                }
                val lineH = paint.textSize * 1.18f
                val blockH = lineH * lines.size
                canvas.save()
                if (item.rotation != 0f) canvas.rotate(item.rotation, x, y)
                if (item.style == "box") {
                    // Box text: gehra rounded dabba + chamakti border,
                    // text andar saaf parha jaye (alpha window par bhi).
                    val padX = paint.textSize * 0.55f
                    val padY = paint.textSize * 0.42f
                    val rect = android.graphics.RectF(
                        x - textW / 2 - padX, y - blockH / 2 - padY,
                        x + textW / 2 + padX, y + blockH / 2 + padY,
                    )
                    val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.argb(235, 8, 24, 32)
                        setShadowLayer(10f, 0f, 4f, Color.BLACK)
                    }
                    canvas.drawRoundRect(rect, padY, padY, bg)
                    val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE
                        strokeWidth = (paint.textSize / 14f).coerceAtLeast(3f)
                        shader = LinearGradient(
                            rect.left, rect.top, rect.right, rect.bottom,
                            intArrayOf(
                                Color.rgb(0, 229, 255),
                                Color.rgb(46, 230, 168),
                            ), null, Shader.TileMode.CLAMP,
                        )
                    }
                    canvas.drawRoundRect(rect, padY, padY, border)
                    paint.color = Color.WHITE
                    paint.clearShadowLayer()
                }
                if (item.style == "colorful" || item.style == "3d") {
                    paint.shader = LinearGradient(
                        x - textW / 2, y - paint.textSize,
                        x + textW / 2, y + paint.textSize / 2,
                        intArrayOf(
                            Color.rgb(255, 210, 40), Color.rgb(255, 110, 200),
                            Color.rgb(0, 229, 255), Color.rgb(46, 230, 168),
                        ), null, Shader.TileMode.CLAMP,
                    )
                }
                if (item.style == "3d") {
                    // 3D asal lage: gehri extruded layers (12 step),
                    // kala outline, phir gradient face upar.
                    val depth = (paint.textSize / 5f).coerceAtLeast(6f)
                    val shadow = Paint(paint).apply {
                        shader = null
                        color = Color.rgb(10, 18, 48)
                        clearShadowLayer()
                    }
                    for (i in 12 downTo 1) {
                        lines.forEachIndexed { li, line ->
                            canvas.drawText(
                                line,
                                x - paint.measureText(line) / 2 +
                                    depth * i / 12f,
                                y - blockH / 2 + lineH * (li + 0.8f) +
                                    depth * i / 12f,
                                shadow,
                            )
                        }
                    }
                    val outline = Paint(paint).apply {
                        style = Paint.Style.STROKE
                        strokeWidth = (paint.textSize / 16f).coerceAtLeast(2f)
                        color = Color.BLACK
                        shader = null
                        clearShadowLayer()
                    }
                    lines.forEachIndexed { li, line ->
                        canvas.drawText(
                            line, x - paint.measureText(line) / 2,
                            y - blockH / 2 + lineH * (li + 0.8f), outline,
                        )
                    }
                }
                if (item.style == "outline") {
                    val outline = Paint(paint).apply {
                        style = Paint.Style.STROKE
                        strokeWidth = paint.textSize / 10f
                        color = Color.BLACK
                        shader = null
                    }
                    lines.forEachIndexed { li, line ->
                        canvas.drawText(
                            line, x - paint.measureText(line) / 2,
                            y - blockH / 2 + lineH * (li + 0.8f), outline,
                        )
                    }
                }
                // Dance rotation halka sa.
                if (item.animation.lowercase() == "dance") {
                    canvas.rotate(
                        (kotlin.math.sin(t * 6) * 10).toFloat(), x, y,
                    )
                }
                lines.forEachIndexed { li, line ->
                    canvas.drawText(
                        line, x - paint.measureText(line) / 2,
                        y - blockH / 2 + lineH * (li + 0.8f), paint,
                    )
                }
                canvas.restore()
            }
            is Item.Circle -> {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = item.color
                    style = Paint.Style.STROKE
                    strokeWidth = 6f * density * (w / 1080f).coerceIn(0.5f, 1.5f)
                    setShadowLayer(4f, 0f, 0f, Color.BLACK)
                }
                canvas.drawCircle(
                    px(item.x, w), px(item.y, h),
                    px(item.radius, w).coerceAtLeast(20f), paint,
                )
            }
            is Item.Arrow -> drawArrow(canvas, item, w, h, density, arrowHead = true)
            is Item.Line -> drawArrow(
                canvas,
                Item.Arrow(item.x1, item.y1, item.x2, item.y2, item.color),
                w, h, density, arrowHead = false,
            )
        }
    }

    private fun drawArrow(
        canvas: Canvas, item: Item.Arrow, w: Int, h: Int,
        density: Float, arrowHead: Boolean,
    ) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = item.color
            style = Paint.Style.STROKE
            strokeWidth = 6f * density * (w / 1080f).coerceIn(0.5f, 1.5f)
            strokeCap = Paint.Cap.ROUND
            setShadowLayer(4f, 0f, 0f, Color.BLACK)
        }
        val x1 = px(item.x1, w); val y1 = px(item.y1, h)
        val x2 = px(item.x2, w); val y2 = px(item.y2, h)
        canvas.drawLine(x1, y1, x2, y2, paint)
        if (arrowHead) {
            val angle = atan2(y2 - y1, x2 - x1)
            val head = 34f * density * (w / 1080f).coerceIn(0.5f, 1.5f)
            val path = Path().apply {
                moveTo(x2, y2)
                lineTo(
                    x2 - head * cos(angle - 0.45f).toFloat(),
                    y2 - head * sin(angle - 0.45f).toFloat(),
                )
                moveTo(x2, y2)
                lineTo(
                    x2 - head * cos(angle + 0.45f).toFloat(),
                    y2 - head * sin(angle + 0.45f).toFloat(),
                )
            }
            canvas.drawPath(path, paint)
        }
    }

    private inner class DrawView(ctx: Context) : View(ctx) {
        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            windowShown = true
            invalidate()
        }
        override fun onDetachedFromWindow() {
            windowShown = false
            super.onDetachedFromWindow()
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val snapshot = synchronized(items) { items.toList() }
            // View is full-screen; map 0-1000 onto view size (= display size).
            snapshot.forEach { drawItem(canvas, it, width, height) }
        }
    }

    companion object {
        fun parseColor(raw: String?): Int = when (raw?.trim()?.lowercase()) {
            "red", "lal" -> Color.rgb(255, 60, 60)
            "green", "hara" -> Color.rgb(60, 230, 120)
            "blue", "neela" -> Color.rgb(80, 160, 255)
            "white", "safed" -> Color.WHITE
            "black", "kala" -> Color.BLACK
            "pink", "gulabi" -> Color.rgb(255, 110, 200)
            "colorful", "rangeen" -> Color.rgb(255, 210, 40)
            else -> Color.rgb(255, 210, 40) // yellow, visible on camera scenes
        }
    }
}
