package com.fake.chrome

import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

object FakeChromeState {
    @Volatile var openCount = 0
    @Volatile var lastIntentUrl = ""
    @Volatile var omniboxText = ""
    @Volatile var pageInputText = ""

    fun reset() {
        openCount = 0
        lastIntentUrl = ""
        omniboxText = ""
        pageInputText = ""
    }

    fun toBundle(): Bundle = Bundle().apply {
        putString("browserName", "chrome")
        putInt("openCount", openCount)
        putString("lastIntentUrl", lastIntentUrl)
        putString("omniboxText", omniboxText)
        putString("pageInputText", pageInputText)
    }
}

class ChromeStateProvider : ContentProvider() {
    override fun onCreate(): Boolean = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? =
        when (method) {
            "reset" -> {
                FakeChromeState.reset()
                Bundle().apply { putBoolean("ok", true) }
            }
            "get" -> FakeChromeState.toBundle()
            else -> null
        }

    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, v: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?): Int = 0
}

class BrowserActivity : Activity() {
    private lateinit var urlBar: EditText
    private lateinit var pageInput: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(24, 64, 24, 20)
            setBackgroundColor(Color.parseColor("#1A73E8"))
            gravity = Gravity.CENTER_VERTICAL
        }
        urlBar = EditText(this).apply {
            id = R.id.url_bar
            hint = "Search or type URL"
            contentDescription = "Address bar"
            setSingleLine(true)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            layoutParams = LinearLayout.LayoutParams(0, 110, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    FakeChromeState.omniboxText = s?.toString().orEmpty()
                }
            })
        }
        topBar.addView(urlBar)
        root.addView(topBar)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 48, 36, 36)
        }
        body.addView(TextView(this).apply {
            text = "Chrome Test Browser"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.BLACK)
        })
        pageInput = EditText(this).apply {
            id = R.id.page_url_input
            hint = "Paste link here"
            contentDescription = "Paste link here"
            setSingleLine(true)
            setBackgroundColor(Color.parseColor("#F1F3F4"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 130,
            ).apply { topMargin = 32 }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    FakeChromeState.pageInputText = s?.toString().orEmpty()
                }
            })
        }
        body.addView(pageInput)
        root.addView(body)
        setContentView(root)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.getBooleanExtra("reset", false) == true) {
            FakeChromeState.reset()
        }
        val url = intent?.dataString ?: "https://google.com"
        FakeChromeState.openCount++
        FakeChromeState.lastIntentUrl = url
        urlBar.setText(url)
        pageInput.setText("")
    }
}
