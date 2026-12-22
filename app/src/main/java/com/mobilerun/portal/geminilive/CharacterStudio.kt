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

    private fun rounded(color: Int, radius: Float = 28f): GradientDrawable =
        GradientDrawable().apply { setColor(color); cornerRadius = radius }

    private fun text(ctx: Context, s: String, size: Float, color: Int, bold: Boolean = false) =
        TextView(ctx).apply {
            text = s; textSize = size; setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    private fun buildCard(activity: Activity, apiKeyProvider: () -> String): View {
        val ctx = activity
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xfffff8f0 .toInt())
            setPadding(36, 30, 36, 30)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = 28 }
        }
        card.addView(ImageView(ctx).apply {
            setImageResource(R.drawable.fp_hero_art)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 420).apply { gravity = Gravity.CENTER }
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = "FreePilot Live characters"
        })
        card.addView(text(ctx, "Choose your pilot", 20f, 0xff191919 .toInt(), true))
        card.addView(text(ctx, "Pick a cute cursor pet, or upload your own picture.", 13f, 0xff5a5a5a .toInt()))
        val status = text(ctx, "", 13f, 0xfff06423 .toInt(), true)
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        fun refreshStatus() {
            val id = selectedId(ctx)
            status.text = if (id == "custom") "Selected: Your own character" else "Selected: ${petFor(id).name}"
        }
        PETS.forEach { pet ->
            val cell = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                setPadding(14, 14, 14, 14)
                background = rounded(pet.color, 36f)
                layoutParams = LinearLayout.LayoutParams(205, 305).apply { marginEnd = 18 }
                isClickable = true
                setOnClickListener {
                    ctx.getSharedPreferences(GeminiLiveService.PREFS, Context.MODE_PRIVATE)
                        .edit().putString(KEY_CHARACTER, pet.id).apply()
                    animate().scaleX(1.12f).scaleY(1.12f).setDuration(140)
                        .withEndAction { animate().scaleX(1f).scaleY(1f).duration = 140 }
                    refreshStatus()
                    Toast.makeText(ctx, "${pet.name} selected", Toast.LENGTH_SHORT).show()
                }
            }
            cell.addView(ImageView(ctx).apply {
                setImageResource(pet.artRes)
                layoutParams = LinearLayout.LayoutParams(150, 150)
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = pet.name
            })
            cell.addView(text(ctx, pet.name, 13f, 0xff191919 .toInt(), true).apply { gravity = Gravity.CENTER })
            cell.addView(text(ctx, pet.tagline, 10f, 0xff464646 .toInt()).apply { gravity = Gravity.CENTER })
            row.addView(cell)
        }
        // Custom character cell
        val custom = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(14, 14, 14, 14)
            background = rounded(0xff191919 .toInt(), 36f)
            layoutParams = LinearLayout.LayoutParams(215, 305)
            isClickable = true
            setOnClickListener { pickPhoto(activity, apiKeyProvider, status) }
        }
        val customImg = ImageView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(150, 150)
            scaleType = ImageView.ScaleType.CENTER_CROP
            customBitmap(ctx)?.let { setImageBitmap(it) }
        }
        custom.addView(customImg)
        custom.addView(text(ctx, "Your picture", 13f, Color.WHITE, true).apply { gravity = Gravity.CENTER })
        custom.addView(text(ctx, "Upload as cursor", 10f, Color.LTGRAY).apply { gravity = Gravity.CENTER })
        row.addView(custom)
        card.addView(HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false; addView(row)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = 20 }
        })
        refreshStatus()
        card.addView(status.apply { setPadding(0, 16, 0, 0) })
        return card
    }


    /** Privacy, guide and credit live in Settings, keeping Home clean. */
    private fun attachSettingsExtras(activity: Activity) {
        val section = activity.findViewById<ViewGroup>(R.id.section_settings) ?: return
        if (section.findViewWithTag<View>("fp_settings_extras") != null) return
        val ctx = activity
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            tag = "fp_settings_extras"
            setPadding(36, 24, 36, 24)
            background = rounded(0xfffff8f0 .toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = 24 }
        }
        val settings = wrap
        settings.addView(Button(ctx).apply {
            text = "Privacy policy"
            setOnClickListener {
                AlertDialog.Builder(activity).setTitle("Privacy policy")
                    .setMessage("FreePilot Live sends your screen and microphone only to Google Gemini, using your own API key. Data is sent nowhere else. On Google free tier, data may be used to improve Google products, so do not use banking or OTP screens. Your API key, settings, character choice and uploaded picture are stored locally on your phone. " + brand() + ".")
                    .setPositiveButton("OK", null).show()
            }
        })
        settings.addView(Button(ctx).apply {
            text = "How to get started"
            setOnClickListener { showOnboarding(activity) }
        })
        settings.addView(text(ctx, brand(), 11f, 0xfff06423 .toInt(), true).apply {
            gravity = Gravity.CENTER; setPadding(0, 14, 0, 0)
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
            Triple("Just speak", "Tap Start Live and say a task, for example: Play a song on YouTube. Watch the cursor checklist as each step finishes.", R.drawable.char_bee),
        )
        var index = 0
        val glyph = ImageView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(340, 340).apply { gravity = Gravity.CENTER }
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val title = text(activity, "", 24f, 0xff191919 .toInt(), true).apply { gravity = Gravity.CENTER }
        val body = text(activity, "", 15f, 0xff505050 .toInt()).apply { gravity = Gravity.CENTER; setPadding(20, 16, 20, 0) }
        val dots = text(activity, "", 16f, 0xfff06423 .toInt(), true).apply { gravity = Gravity.CENTER; setPadding(0, 18, 0, 0) }
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xfffff8f0 .toInt(), 40f)
            setPadding(44, 44, 44, 30)
            addView(glyph); addView(title); addView(body); addView(dots)
        }
        fun render() {
            val (t, b, g) = pages[index]
            glyph.setImageResource(g); title.text = t; body.text = b
            dots.text = pages.indices.joinToString(" ") { if (it == index) "●" else "○" }
            layout.alpha = 0f; layout.translationY = 50f
            layout.animate().alpha(1f).translationY(0f).setDuration(380).start()
            glyph.scaleX = 0.85f; glyph.scaleY = 0.85f; glyph.animate().scaleX(1f).scaleY(1f).setDuration(420).start()
        }
        render()
        val dialog = AlertDialog.Builder(activity).setView(layout)
            .setPositiveButton("Next", null)
            .setNegativeButton("Skip", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (index < pages.lastIndex) { index++; render() } else {
                    activity.getSharedPreferences(GeminiLiveService.PREFS, Context.MODE_PRIVATE)
                        .edit().putBoolean(KEY_ONBOARDED, true).apply()
                    dialog.dismiss()
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                activity.getSharedPreferences(GeminiLiveService.PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_ONBOARDED, true).apply()
                dialog.dismiss()
            }
        }
        dialog.show()
    }
}
