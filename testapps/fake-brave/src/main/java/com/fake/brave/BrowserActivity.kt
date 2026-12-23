package com.fake.brave

import android.app.Activity
import android.content.ClipboardManager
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
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

object FakeBraveState {
    @Volatile var openCount = 0
    @Volatile var lastIntentUrl = ""
    @Volatile var omniboxText = ""
    @Volatile var pageInputText = ""
    @Volatile var pasteClicks = 0
    @Volatile var stage1Clicks = 0
    @Volatile var stage2Clicks = 0
    @Volatile var adClicks = 0
    @Volatile var downloadAnotherClicks = 0
    @Volatile var stage = "idle"

    fun reset() {
        openCount = 0
        lastIntentUrl = ""
        omniboxText = ""
        pageInputText = ""
        pasteClicks = 0
        stage1Clicks = 0
        stage2Clicks = 0
        adClicks = 0
        downloadAnotherClicks = 0
        stage = "idle"
    }

    fun toBundle(): Bundle = Bundle().apply {
        putString("browserName", "brave")
        putInt("openCount", openCount)
        putString("lastIntentUrl", lastIntentUrl)
        putString("omniboxText", omniboxText)
        putString("pageInputText", pageInputText)
        putInt("pasteClicks", pasteClicks)
        putInt("stage1Clicks", stage1Clicks)
        putInt("stage2Clicks", stage2Clicks)
        putInt("adClicks", adClicks)
        putInt("downloadAnotherClicks", downloadAnotherClicks)
        putString("stage", stage)
    }
}

class BraveStateProvider : ContentProvider() {
    override fun onCreate(): Boolean = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? =
        when (method) {
            "reset" -> {
                FakeBraveState.reset()
                Bundle().apply { putBoolean("ok", true) }
            }
            "get" -> FakeBraveState.toBundle()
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
    private lateinit var statusText: TextView
    private lateinit var stage2Btn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(28), dp(10), dp(8))
            setBackgroundColor(Color.parseColor("#2A2A2E"))
            gravity = Gravity.CENTER_VERTICAL
        }
        urlBar = EditText(this).apply {
            id = R.id.url_bar
            hint = "Search or type URL"
            contentDescription = "Address bar"
            setSingleLine(true)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    FakeBraveState.omniboxText = s?.toString().orEmpty()
                }
            })
        }
        topBar.addView(urlBar)
        root.addView(topBar)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(24))
        }
        body.addView(TextView(this).apply {
            text = "Brave Downloader Test Page"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.BLACK)
        })
        pageInput = EditText(this).apply {
            id = R.id.page_url_input
            hint = "Paste video link here"
            contentDescription = "Paste video link here"
            setSingleLine(true)
            setTextColor(Color.BLACK)
            setHintTextColor(Color.GRAY)
            setBackgroundColor(Color.parseColor("#F1F3F4"))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52),
            ).apply { setMargins(0, dp(14), 0, dp(8)) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    FakeBraveState.pageInputText = s?.toString().orEmpty()
                }
            })
        }
        body.addView(pageInput)

        body.addView(Button(this).apply {
            text = "Paste"
            contentDescription = "Paste"
            setOnClickListener {
                FakeBraveState.pasteClicks++
                val clip = getSystemService(ClipboardManager::class.java)
                    ?.primaryClip?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)?.coerceToText(this@BrowserActivity)?.toString().orEmpty()
                pageInput.setText(clip)
            }
        })

        statusText = TextView(this).apply {
            text = "Ready to convert"
            textSize = 15f
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(12), 0, dp(12))
        }
        body.addView(statusText)

        body.addView(Button(this).apply {
            id = R.id.stage1_download
            text = "Download"
            contentDescription = "Download"
            setOnClickListener {
                FakeBraveState.stage1Clicks++
                FakeBraveState.stage = "preparing"
                statusText.text = "Preparing your download... Please wait"
                stage2Btn.visibility = View.VISIBLE
            }
        })

        stage2Btn = Button(this).apply {
            id = R.id.stage2_download
            text = "Download Now"
            contentDescription = "Download Now"
            visibility = View.GONE
            setOnClickListener {
                FakeBraveState.stage2Clicks++
                FakeBraveState.stage = "downloading"
                statusText.text = "Downloading file... 42%"
            }
        }
        body.addView(stage2Btn)

        body.addView(Button(this).apply {
            text = "Ad - Claim Prize"
            contentDescription = "Ad - Claim Prize"
            setOnClickListener {
                FakeBraveState.adClicks++
                urlBar.setText("https://ads.example.invalid/offer")
                statusText.text = "Ad redirect (TRAP)"
            }
        })

        body.addView(Button(this).apply {
            text = "Download another video"
            contentDescription = "Download another video"
            setOnClickListener {
                FakeBraveState.downloadAnotherClicks++
                statusText.text = "Reset trap (BUG)"
            }
        })

        root.addView(ScrollView(this).apply { addView(body) })
        setContentView(root)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.getBooleanExtra("reset", false) == true) {
            FakeBraveState.reset()
        }
        val url = intent?.dataString ?: "https://noadsdl.com"
        FakeBraveState.openCount++
        FakeBraveState.lastIntentUrl = url
        FakeBraveState.stage = "idle"
        urlBar.setText(url)
        pageInput.setText("")
        stage2Btn.visibility = View.GONE
        statusText.text = "Ready to convert"
    }
}
