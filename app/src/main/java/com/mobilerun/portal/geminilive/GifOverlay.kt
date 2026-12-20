package com.mobilerun.portal.geminilive

import android.content.Context
import android.graphics.ImageDecoder
import android.graphics.PixelFormat
import android.graphics.drawable.AnimatedImageDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.ImageView
import java.nio.ByteBuffer

/**
 * Asal animated GIF screen par chalao (emoji sticker nahi).
 * Not-touchable overlay, alpha 0.8, auto-hide 20s.
 */
class GifOverlay(private val context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var view: ImageView? = null
    private var hideRunnable: Runnable? = null
    @Volatile var shown: Boolean = false
        private set

    fun showGif(bytes: ByteArray): Boolean {
        if (Build.VERSION.SDK_INT < 28) return false
        val drawable = runCatching {
            val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
            ImageDecoder.decodeDrawable(source)
        }.getOrNull() ?: return false
        shown = false
        val latch = java.util.concurrent.CountDownLatch(1)
        mainHandler.post {
            try {
                hideInternal()
                val dm = context.resources.displayMetrics
                val size = (dm.widthPixels * 0.62f).toInt()
                val iv = ImageView(context).apply {
                    setImageDrawable(drawable)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    adjustViewBounds = true
                }
                val params = WindowManager.LayoutParams(
                    size, size,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    GeminiLiveProtocol.OVERLAY_FLAGS,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.CENTER
                    alpha = GeminiLiveProtocol.OVERLAY_ALPHA
                }
                val ok = runCatching {
                    windowManager.addView(iv, params); true
                }.getOrDefault(false)
                shown = ok
                if (ok) {
                    view = iv
                    (drawable as? AnimatedImageDrawable)?.start()
                    val hide = Runnable { hide() }
                    hideRunnable = hide
                    mainHandler.postDelayed(hide, 20_000L)
                }
            } finally {
                latch.countDown()
            }
        }
        latch.await(1, java.util.concurrent.TimeUnit.SECONDS)
        return shown
    }

    private fun hideInternal() {
        hideRunnable?.let { mainHandler.removeCallbacks(it) }
        hideRunnable = null
        view?.let {
            runCatching { (it.drawable as? AnimatedImageDrawable)?.stop() }
            runCatching { windowManager.removeView(it) }
        }
        view = null
        shown = false
    }

    fun hide() {
        mainHandler.post { hideInternal() }
    }
}
