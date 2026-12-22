package com.mobilerun.portal.geminilive

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import com.mobilerun.portal.R
import kotlin.concurrent.thread

/**
 * Character studio, onboarding, examples and creator branding.
 * Created by Zohaib.
 */
object CharacterStudio {
    const val KEY_CHARACTER = "freepilot_character_id"
    const val KEY_ONBOARDED = "freepilot_onboarded_v1"
    const val CUSTOM_FILE = "custom_character.png"
    private const val REQ_PICK = 4719

    data class Pet(
        val id: String, val name: String, val color: Int, val ear: String,
        val tagline: String, val artRes: Int,
    )

    // HD character art lives in res/drawable-nodpi (generated images, not code-drawn).
    val PETS = listOf(
        Pet("pilot", "Pilot Bot", 0xfff06423 .toInt(), "antenna", "Warm orange robot", R.drawable.char_pilot),
        Pet("cat", "Cat Bot", 0xffffd6a5 .toInt(), "cat", "Cream cat companion", R.drawable.char_cat),
        Pet("frog", "Frog Bot", 0xff78dcaa .toInt(), "frog", "Mint frog friend", R.drawable.char_frog),
        Pet("owl", "Owl Bot", 0xff78b4ff .toInt(), "owl", "Blue owl helper", R.drawable.char_owl),
        Pet("bunny", "Bunny Bot", 0xffffaacd .toInt(), "bunny", "Pink bunny buddy", R.drawable.char_bunny),
        Pet("bee", "Bee Bot", 0xffffcd3c .toInt(), "bee", "Yellow bee worker", R.drawable.char_bee),
        Pet("panda", "Panda Bot", 0xfff5f5f5 .toInt(), "panda", "Ink panda pal", R.drawable.char_panda),
    )

    private val artCache = HashMap<Int, Bitmap?>()

    /** Decoded HD character bitmap for cursor / onboarding, cached. */
    fun artBitmap(context: Context, resId: Int): Bitmap? =
        artCache.getOrPut(resId) {
            runCatching { BitmapFactory.decodeResource(context.resources, resId) }.getOrNull()
        }

    /** Bitmap for the currently selected character (custom picture wins). */
    fun selectedBitmap(context: Context): Bitmap? {
        val id = selectedId(context)
        if (id == "custom") customBitmap(context)?.let { return it }
        return artBitmap(context, petFor(id).artRes)
    }

    // Creator branding is stored in several independent places. If one copy
    // is changed, the others restore it automatically.
    private val BRAND_PARTS = listOf("Q3JlYXRlZCBieSBab2hhaWI=", "Q3JlYXRlZCBieSBab2hhaWI=", "Q3JlYXRlZCBieSBab2hhaWI=")
    fun brand(): String {
        val decoded = BRAND_PARTS.map { String(java.util.Base64.getDecoder().decode(it)) }
        return decoded.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
            ?: "Created by Zohaib"
    }

    fun verifyAndRestoreBranding(context: Context) {
        val prefs = context.getSharedPreferences(GeminiLiveService.PREFS, Context.MODE_PRIVATE)
        val expected = brand()
        val keys = listOf("creator_credit_a", "creator_credit_b", "creator_credit_c")
        val values = keys.map { prefs.getString(it, null) }
        if (values.any { it != expected }) {
            prefs.edit().apply { keys.forEach { putString(it, expected) } }.apply()
        }
        // Hidden integrity marker in app-private storage.
        runCatching {
            val f = File(context.filesDir, ".freepilot_creator")
            if (!f.exists() || f.readText() != expected) f.writeText(expected)
        }
    }

    fun selectedId(context: Context): String =
        context.getSharedPreferences(GeminiLiveService.PREFS, Context.MODE_PRIVATE)
            .getString(KEY_CHARACTER, "pilot") ?: "pilot"

    fun petFor(id: String): Pet = PETS.firstOrNull { it.id == id } ?: PETS[0]

    fun customBitmap(context: Context): Bitmap? {
        val f = File(context.filesDir, CUSTOM_FILE)
        return if (f.exists()) BitmapFactory.decodeFile(f.absolutePath) else null
    }

    fun attach(activity: Activity, apiKeyProvider: () -> String) {
        verifyAndRestoreBranding(activity)
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        val scroll = root.getChildAt(0) as? ViewGroup ?: return
        // Insert studio card into the main scrolling column when possible.
        val column = findColumn(scroll) ?: return
        val card = buildCard(activity, apiKeyProvider)
        // Character sirf More screen par, har screen par nahi.
        card.tag = "fp_character_card"
        card.visibility = View.GONE
        column.addView(card, 2.coerceAtMost(column.childCount))
        attachSettingsExtras(activity)
        val prefs = activity.getSharedPreferences(GeminiLiveService.PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_ONBOARDED, false)) {
            Handler(Looper.getMainLooper()).postDelayed({ showOnboarding(activity) }, 450)
        }
    }

    private fun findColumn(view: View): LinearLayout? {
        if (view is ScrollView) {
            val child = view.getChildAt(0)
            if (child is LinearLayout) return child
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) findColumn(view.getChildAt(i))?.let { return it }
        }
        return null
    }

    private fun rounded(color: Int, radius: Float = 28f, strokeColor: Int? = null, strokePx: Int = 2): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius
            if (strokeColor != null) setStroke(strokePx, strokeColor)
        }

    private fun text(ctx: Context, s: String, size: Float, color: Int, bold: Boolean = false) =
        TextView(ctx).apply {
            text = s; textSize = size; setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    private fun buildCard(activity: Activity, apiKeyProvider: () -> String): View {
        val ctx = activity
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Float): Int = (v * density).toInt()
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xFF171311.toInt(), dp(24f).toFloat(), 0xFF2C241F.toInt(), dp(1f))
            setPadding(dp(18f), dp(18f), dp(18f), dp(18f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(16f) }
        }
        card.addView(text(ctx, "Choose your pilot", 16f, 0xFFFAF4EE.toInt(), true))
        card.addView(text(ctx, "Pick a cursor companion or upload your own picture.", 12.5f, 0xFFB3A498.toInt()).apply {
            setPadding(0, dp(3f), 0, 0)
        })
        val status = text(ctx, "", 12.5f, 0xFFFF9A3C.toInt(), true)
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val cellMap = LinkedHashMap<String, LinearLayout>()
        fun refreshStatus() {
            val id = selectedId(ctx)
            status.text = if (id == "custom") "Selected: Your own picture" else "Selected: ${petFor(id).name}"
            cellMap.forEach { (petId, cell) ->
                val isSel = petId == id
                cell.background = rounded(
                    if (isSel) 0xFF2B1C14.toInt() else 0xFF211B18.toInt(),
                    dp(18f).toFloat(),
                    if (isSel) 0xFFF06423.toInt() else 0xFF332A24.toInt(),
                    dp(if (isSel) 1.6f else 1f),
                )
            }
        }
        PETS.forEach { pet ->
            val cell = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                setPadding(dp(10f), dp(12f), dp(10f), dp(12f))
                layoutParams = LinearLayout.LayoutParams(dp(104f), dp(138f)).apply { marginEnd = dp(10f) }
                isClickable = true
                setOnClickListener {
                    ctx.getSharedPreferences(GeminiLiveService.PREFS, Context.MODE_PRIVATE)
                        .edit().putString(KEY_CHARACTER, pet.id).apply()
                    animate().scaleX(1.06f).scaleY(1.06f).setDuration(110)
                        .withEndAction { animate().scaleX(1f).scaleY(1f).duration = 110 }
                    refreshStatus()
                    Toast.makeText(ctx, "${pet.name} selected", Toast.LENGTH_SHORT).show()
                }
            }
            cellMap[pet.id] = cell
            cell.addView(ImageView(ctx).apply {
                setImageResource(pet.artRes)
                layoutParams = LinearLayout.LayoutParams(dp(64f), dp(64f))
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = pet.name
            })
            cell.addView(text(ctx, pet.name, 12f, 0xFFFAF4EE.toInt(), true).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(8f), 0, 0)
            })
            cell.addView(text(ctx, pet.tagline, 10f, 0xFF9F9085.toInt()).apply {
                gravity = Gravity.CENTER
                maxLines = 2
            })
            row.addView(cell)
        }
        // Custom character cell
        val custom = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(dp(10f), dp(12f), dp(10f), dp(12f))
            layoutParams = LinearLayout.LayoutParams(dp(104f), dp(138f))
            isClickable = true
            setOnClickListener { pickPhoto(activity, apiKeyProvider, status) }
        }
        cellMap["custom"] = custom
        val customImg = ImageView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(64f), dp(64f))
            scaleType = ImageView.ScaleType.CENTER_CROP
            customBitmap(ctx)?.let { setImageBitmap(it) }
                ?: setImageResource(R.drawable.fp_ic_more)
        }
        custom.addView(customImg)
        custom.addView(text(ctx, "Your photo", 12f, 0xFFFAF4EE.toInt(), true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(8f), 0, 0)
        })
        custom.addView(text(ctx, "Upload custom", 10f, 0xFF9F9085.toInt()).apply {
            gravity = Gravity.CENTER
        })
        row.addView(custom)
        card.addView(HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false; addView(row)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(14f) }
        })
        refreshStatus()
        card.addView(status.apply { setPadding(0, dp(12f), 0, 0) })
        return card
    }


    /** Privacy, guide and credit live in Settings, keeping Home clean. */
    private fun attachSettingsExtras(activity: Activity) {
        val section = activity.findViewById<ViewGroup>(R.id.section_settings) ?: return
        if (section.findViewWithTag<View>("fp_settings_extras") != null) return
        val ctx = activity
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Float): Int = (v * density).toInt()
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            tag = "fp_settings_extras"
            setPadding(0, dp(14f), 0, 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        wrap.addView(View(ctx).apply {
            setBackgroundColor(0xFF2C241F.toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1f),
            ).apply { bottomMargin = dp(14f) }
        })
        fun styledBtn(label: String, onClick: () -> Unit) =
            Button(ctx).apply {
                text = label
                isAllCaps = false
                setTextColor(0xFFFAF4EE.toInt())
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
                background = rounded(0xFF231D1A.toInt(), dp(999f).toFloat(), 0xFF3A302A.toInt(), dp(1f))
                stateListAnimator = null
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(44f),
                ).apply { bottomMargin = dp(8f) }
                setOnClickListener { onClick() }
            }
        wrap.addView(styledBtn("Privacy Policy") {
            AlertDialog.Builder(activity).setTitle("Privacy Policy")
                .setMessage("FreePilot Live sends your screen and microphone only to Google Gemini, using your own API key. Data is sent nowhere else. On Google free tier, data may be used to improve Google products, so do not use banking or OTP screens. Your API key, settings, character choice and uploaded picture are stored locally on your phone. " + brand() + ".")
                .setPositiveButton("OK", null).show()
        })
        wrap.addView(styledBtn("How to Get Started") {
            showOnboarding(activity)
        })
        wrap.addView(text(ctx, brand(), 11f, 0xFFFF9A3C.toInt(), true).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(6f), 0, 0)
        })
        section.addView(wrap)
    }

    private var pendingKeyProvider: (() -> String)? = null
    private var pendingStatus: TextView? = null

    private fun pickPhoto(activity: Activity, apiKeyProvider: () -> String, status: TextView) {
        pendingStatus = status
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "image/*"
        }
        activity.startActivityForResult(intent, REQ_PICK)
    }

    /** Call from Activity.onActivityResult. Returns true when handled. */
    fun handlePickResult(activity: Activity, requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQ_PICK) return false
        val uri: Uri = data?.data ?: return true
        if (resultCode != Activity.RESULT_OK) return true
        val status = pendingStatus
        val ok = runCatching {
            val bmp = activity.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it)
            } ?: error("Could not read picture")
            val side = minOf(bmp.width, bmp.height)
            val cropped = Bitmap.createBitmap(bmp, (bmp.width-side)/2, (bmp.height-side)/2, side, side)
            val scaled = Bitmap.createScaledBitmap(cropped, 512, 512, true)
            java.io.File(activity.filesDir, CUSTOM_FILE).outputStream().use {
                scaled.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        ok.onSuccess {
            activity.getSharedPreferences(GeminiLiveService.PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_CHARACTER, "custom").apply()
            status?.text = "Selected: Your picture"
            Toast.makeText(activity, "Your picture is now the cursor character.", Toast.LENGTH_LONG).show()
            activity.recreate()
        }.onFailure {
            Toast.makeText(activity, "Could not use that picture.", Toast.LENGTH_LONG).show()
        }
        return true
    }

    fun showOnboarding(activity: Activity) {
        val pages = listOf(
            Triple("Welcome to FreePilot Live", "Your cute pilot listens, sees the screen, and does the task for you. ${brand()}.", R.drawable.fp_logo_art),
            Triple("Get your free API key", "Open Google AI Studio, sign in, tap Get API key, create a key, and paste it in the app. Your key stays on your phone.", R.drawable.char_pilot),
            Triple("Allow permissions", "Turn on Accessibility, Display over other apps, Microphone and Photos so your pilot can see, tap and attach exact pictures.", R.drawable.char_cat),
            Triple("Choose your character", "Pick one of seven pets, or upload your own picture to use directly as the cursor character. No API generation, no bill.", R.drawable.char_bunny),
            Triple("Privacy and your data", "Your screen and microphone are sent only to Google Gemini using your own API key, nowhere else. On the free tier Google may use data to improve its products, so never use banking or OTP screens. Your key, settings and uploaded picture stay stored locally on your phone.", R.drawable.char_panda),
            Triple("Just speak", "Tap Start Live and speak right after the beep, for example: Play a song on YouTube. Watch the single status bar beside your cursor as your pilot works.", R.drawable.char_bee),
        )
        val density = activity.resources.displayMetrics.density
        fun dp(v: Float): Int = (v * density).toInt()
        var index = 0
        val glyph = ImageView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(120f), dp(120f)).apply { gravity = Gravity.CENTER }
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val title = text(activity, "", 20f, 0xFFFAF4EE.toInt(), true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(12f), 0, 0)
        }
        val body = text(activity, "", 13.5f, 0xFFB3A498.toInt()).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8f), dp(10f), dp(8f), 0)
            setLineSpacing(0f, 1.25f)
        }
        val dots = text(activity, "", 14f, 0xFFFF9A3C.toInt(), true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(16f), 0, 0)
        }
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xFF171311.toInt(), dp(24f).toFloat(), 0xFF2C241F.toInt(), dp(1f))
            setPadding(dp(22f), dp(24f), dp(22f), dp(16f))
            addView(glyph); addView(title); addView(body); addView(dots)
        }
        fun render() {
            val (t, b, g) = pages[index]
            glyph.setImageResource(g); title.text = t; body.text = b
            dots.text = pages.indices.joinToString("  ") { if (it == index) "●" else "○" }
            layout.alpha = 0f; layout.translationY = 28f
            layout.animate().alpha(1f).translationY(0f).setDuration(300).start()
            glyph.scaleX = 0.88f; glyph.scaleY = 0.88f; glyph.animate().scaleX(1f).scaleY(1f).setDuration(340).start()
        }
        render()
        val dialog = AlertDialog.Builder(activity).setView(layout)
            .setPositiveButton("Next", null)
            .setNegativeButton("Skip", null).create()
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
                setTextColor(0xFFFF9A3C.toInt())
                setOnClickListener {
                    if (index < pages.lastIndex) { index++; render() } else {
                        activity.getSharedPreferences(GeminiLiveService.PREFS, Context.MODE_PRIVATE)
                            .edit().putBoolean(KEY_ONBOARDED, true).apply()
                        dialog.dismiss()
                    }
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {
                setTextColor(0xFF9F9085.toInt())
                setOnClickListener {
                    activity.getSharedPreferences(GeminiLiveService.PREFS, Context.MODE_PRIVATE)
                        .edit().putBoolean(KEY_ONBOARDED, true).apply()
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }
}
