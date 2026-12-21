package com.mobilerun.portal.geminilive

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

/**
 * Premium glass answer card near the cursor: title bold, saaf body font,
 * bullet/number lines. Not-touchable, alpha 0.8 (touch block nahi),
 * auto-hide 12s, naya jawab aye to replace.
 */
class AnswerOverlay(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = context.resources.displayMetrics.density
    private var view: TextView? = null
    private var hideRunnable: Runnable? = null

    @Volatile var shown: Boolean = false
        private set

    fun show(title: String, body: String, textSp: Int): Boolean {
        shown = false
        val latch = java.util.concurrent.CountDownLatch(1)
        var addedOk = false
        mainHandler.post {
            try {
                hideRunnable?.let { mainHandler.removeCallbacks(it) }
                val formatted = GeminiLiveProtocol.formatAnswer(title, body)
                val existing = view?.takeIf { it.isAttachedToWindow }
                if (view != null && existing == null) view = null
                if (existing != null) {
                    existing.text = styled(formatted)
                    existing.setTextSize(
                        TypedValue.COMPLEX_UNIT_SP, textSp.toFloat(),
                    )
                    addedOk = true
                    shown = true
                } else {
                    val tv = TextView(context).apply {
                        text = styled(formatted)
                        setTextColor(Color.WHITE)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp.toFloat())
                        typeface = Typeface.create(
                            "sans-serif", Typeface.NORMAL,
                        )
                        setLineSpacing(0f, 1.25f)
                        val pad = (16 * density).toInt()
                        setPadding(pad, pad, pad, pad)
                        maxWidth = (context.resources.displayMetrics.widthPixels *
                            0.86f).toInt()
                        background = GradientDrawable(
                            GradientDrawable.Orientation.TL_BR,
                            intArrayOf(0xE61B1140.toInt(), 0xE60B2A4A.toInt()),
                        ).apply {
                            cornerRadius = 20 * density
                            setStroke(
                                (1.5f * density).toInt(), 0xFF00BFA6.toInt(),
                            )
                        }
                        elevation = 12 * density
                    }
                    val params = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        if (Build.VERSION.SDK_INT >= 26) {
                            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        } else {
                            @Suppress("DEPRECATION")
                            WindowManager.LayoutParams.TYPE_PHONE
                        },
                        GeminiLiveProtocol.OVERLAY_FLAGS,
                        PixelFormat.TRANSLUCENT,
                    ).apply {
                        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                        y = (90 * density).toInt()
                        alpha = GeminiLiveProtocol.OVERLAY_ALPHA
                    }
                    val ok = runCatching {
                        windowManager.addView(tv, params); true
                    }.getOrDefault(false)
                    view = if (ok) tv else null
                    addedOk = ok
                    shown = ok
                }
                if (addedOk) {
                    val hide = Runnable { hide() }
                    hideRunnable = hide
                    mainHandler.postDelayed(hide, 12_000L)
                }
            } finally {
                latch.countDown()
            }
        }
        latch.await(700, java.util.concurrent.TimeUnit.MILLISECONDS)
        return addedOk
    }

    private fun styled(formatted: String): SpannableString {
        val span = SpannableString(formatted)
        val firstLineEnd = formatted.indexOf('\n')
        if (firstLineEnd > 0) {
            span.setSpan(
                StyleSpan(Typeface.BOLD), 0, firstLineEnd,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            span.setSpan(
                RelativeSizeSpan(1.15f), 0, firstLineEnd,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            span.setSpan(
                ForegroundColorSpan(0xFF00C2FF.toInt()), 0, firstLineEnd,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        return span
    }

    fun hide() {
        mainHandler.post {
            hideRunnable?.let { mainHandler.removeCallbacks(it) }
            hideRunnable = null
            view?.let { runCatching { windowManager.removeView(it) } }
            view = null
            shown = false
        }
    }
}
