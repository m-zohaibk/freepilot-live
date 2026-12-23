package com.fake.youtube

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var root: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        setContentView(root)
        applyIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntent(intent)
    }

    private fun applyIntent(intent: Intent?) {
        val mode = intent?.getStringExtra("mode") ?: "search"
        val videoId = intent?.getStringExtra("video_id") ?: FakeYouTubeState.activeVideoId
        val nonEditable = intent?.getBooleanExtra("non_editable_bar", false) ?: false
        val copyFails = intent?.getBooleanExtra("copy_fails", false) ?: false
        val showResults = intent?.getBooleanExtra("show_results", false) ?: false
        val initialQuery = intent?.getStringExtra("query") ?: ""
        if (intent?.getBooleanExtra("reset", false) == true) {
            FakeYouTubeState.reset()
        }
        FakeYouTubeState.activeVideoId = videoId
        FakeYouTubeState.nonEditableBar = nonEditable
        FakeYouTubeState.copyFails = copyFails
        FakeYouTubeState.screenMode = mode
        if (mode == "player") {
            renderPlayer(videoId)
        } else {
            renderSearch(initialQuery, showResults)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun idFor(name: String): Int = name.hashCode() and 0x7fffffff

    private fun renderSearch(initialQuery: String, showResults: Boolean) {
        root.removeAllViews()
        var currentQuery = initialQuery
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(28), dp(12), dp(8))
            setBackgroundColor(Color.parseColor("#F4F4F4"))
            gravity = Gravity.CENTER_VERTICAL
        }

        val resultsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(12))
        }

        fun submitQuery(raw: String) {
            val q = raw.trim()
            if (q.isEmpty()) return
            currentQuery = q
            FakeYouTubeState.searchCount++
            FakeYouTubeState.lastQuery = q
            renderResults(resultsBox, q)
        }

        if (FakeYouTubeState.nonEditableBar) {
            val tv = TextView(this).apply {
                text = if (currentQuery.isNotBlank()) currentQuery else "Search YouTube"
                textSize = 18f
                setTextColor(Color.BLACK)
                setPadding(dp(12), dp(12), dp(12), dp(12))
                setBackgroundColor(Color.WHITE)
                contentDescription = text
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
                setOnClickListener {
                    // Clicking the bar re-opens editable search just like real YouTube!
                    FakeYouTubeState.nonEditableBar = false
                    renderSearch(currentQuery, false)
                }
            }
            topBar.addView(tv)
        } else {
            val et = EditText(this).apply {
                hint = "Search YouTube"
                setText(currentQuery)
                setSingleLine(true)
                imeOptions = EditorInfo.IME_ACTION_SEARCH
                setTextColor(Color.BLACK)
                setHintTextColor(Color.GRAY)
                setBackgroundColor(Color.WHITE)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                contentDescription = "Search YouTube"
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
                setOnEditorActionListener { _, actionId, event ->
                    if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                        actionId == EditorInfo.IME_ACTION_GO ||
                        actionId == EditorInfo.IME_ACTION_DONE ||
                        (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                    ) {
                        submitQuery(text.toString())
                        true
                    } else {
                        false
                    }
                }
                setOnKeyListener { _, keyCode, event ->
                    if (keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN) {
                        submitQuery(text.toString())
                        true
                    } else {
                        false
                    }
                }
            }
            topBar.addView(et)

            val searchBtn = Button(this).apply {
                text = "Search"
                contentDescription = "Search"
                setOnClickListener { submitQuery(et.text.toString()) }
            }
            topBar.addView(searchBtn)
        }

        val clearBtn = Button(this).apply {
            text = "Clear"
            contentDescription = "Clear"
            setOnClickListener {
                currentQuery = ""
                resultsBox.removeAllViews()
            }
        }
        topBar.addView(clearBtn)

        root.addView(topBar)
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            )
            addView(resultsBox)
        }
        root.addView(scroll)

        if (showResults && currentQuery.isNotBlank()) {
            renderResults(resultsBox, currentQuery)
        }
    }

    private fun renderResults(box: LinearLayout, query: String) {
        box.removeAllViews()
        // Autocomplete/bare query echo row that must NEVER beat video results.
        box.addView(TextView(this).apply {
            text = query
            textSize = 15f
            setTextColor(Color.DKGRAY)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isClickable = true
            contentDescription = query
            setOnClickListener {
                FakeYouTubeState.searchCount++
                FakeYouTubeState.lastQuery = query
            }
        })
        // Sponsored ad row that must NEVER be selected.
        box.addView(makeResultCard("Sponsored $query App Install") {
            FakeYouTubeState.playedIndex = 99
        })
        // First real video result below search bar.
        box.addView(makeResultCard("$query Official Video 5:29") {
            FakeYouTubeState.playedIndex = 1
            FakeYouTubeState.activeVideoId = "A"
            FakeYouTubeState.isPlaying = true
            renderPlayer("A")
        })
        // Second real video result (must NOT beat the first one).
        box.addView(makeResultCard("$query Official Audio Full Lyrics 5:29") {
            FakeYouTubeState.playedIndex = 2
            FakeYouTubeState.activeVideoId = "B"
            FakeYouTubeState.isPlaying = true
            renderPlayer("B")
        })
    }

    private fun makeResultCard(title: String, onClick: () -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(18), dp(14), dp(18))
            setBackgroundColor(Color.parseColor("#FAFAFA"))
            isClickable = true
            contentDescription = title
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(110),
            ).apply {
                setMargins(0, dp(8), 0, dp(8))
            }
            addView(TextView(this@MainActivity).apply {
                text = title
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.BLACK)
            })
            addView(TextView(this@MainActivity).apply {
                text = "FakeChannel · 1.2M views · 2 years ago"
                textSize = 13f
                setTextColor(Color.GRAY)
            })
            setOnClickListener { onClick() }
        }

    private fun renderPlayer(videoId: String) {
        root.removeAllViews()
        FakeYouTubeState.screenMode = "player"
        FakeYouTubeState.activeVideoId = videoId

        val videoTitle = if (videoId.equals("B", true)) {
            "Video B - Kesariya Official 4:28"
        } else {
            "Video A - Dil Ibadat Official 5:29"
        }

        val playerArea = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(36), dp(16), dp(16))
            setBackgroundColor(Color.parseColor("#111111"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(220),
            )
            gravity = Gravity.CENTER
            addView(TextView(this@MainActivity).apply {
                text = videoTitle
                textSize = 19f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
            })
        }
        val playPauseBtn = Button(this).apply {
            text = if (FakeYouTubeState.isPlaying) "Pause" else "Play"
            contentDescription = text
            setOnClickListener {
                FakeYouTubeState.isPlaying = !FakeYouTubeState.isPlaying
                text = if (FakeYouTubeState.isPlaying) "Pause" else "Play"
                contentDescription = text
            }
        }
        playerArea.addView(playPauseBtn)
        root.addView(playerArea)

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(16), dp(12), dp(16))
            gravity = Gravity.CENTER
        }
        val sheetPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#EEEEEE"))
            setPadding(dp(16), dp(20), dp(16), dp(24))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val statusView = TextView(this).apply {
            text = "Ready ($videoId)"
            textSize = 14f
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setTextColor(Color.DKGRAY)
        }

        val shareBtn = Button(this).apply {
            text = "Share"
            contentDescription = "Share"
            setOnClickListener {
                FakeYouTubeState.shareTapped = true
                sheetPanel.visibility = View.VISIBLE
                statusView.text = "Share sheet open"
            }
        }
        val dlBtn = Button(this).apply {
            text = "Download"
            contentDescription = "Download"
            setOnClickListener {
                FakeYouTubeState.offlineDownloadTapped = true
                statusView.text = "Offline download started (BUG)"
            }
        }
        val saveOfflineBtn = Button(this).apply {
            text = "Save offline"
            contentDescription = "Save offline"
            setOnClickListener {
                FakeYouTubeState.offlineDownloadTapped = true
                statusView.text = "Saved offline (BUG)"
            }
        }
        actionRow.addView(shareBtn)
        actionRow.addView(dlBtn)
        actionRow.addView(saveOfflineBtn)
        root.addView(actionRow)
        root.addView(statusView)

        sheetPanel.addView(TextView(this).apply {
            text = "Share video"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.BLACK)
        })
        val sheetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        sheetRow.addView(Button(this).apply {
            text = "Quick Share"
            contentDescription = "Quick Share"
            setOnClickListener {
                FakeYouTubeState.quickShareTapped = true
                statusView.text = "Quick Share tapped (BUG)"
            }
        })
        sheetRow.addView(Button(this).apply {
            text = "Copy"
            contentDescription = "Copy link"
            setOnClickListener {
                FakeYouTubeState.copyTapped = true
                if (!FakeYouTubeState.copyFails) {
                    val url = FakeYouTubeState.videoUrl(videoId)
                    val cm = getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("video_url", url))
                    FakeYouTubeState.lastClipboardWritten = url
                    statusView.text = "Copied $url"
                } else {
                    statusView.text = "Copy failed (simulated)"
                }
                sheetPanel.visibility = View.GONE
            }
        })
        sheetPanel.addView(sheetRow)
        root.addView(sheetPanel)
    }
}
