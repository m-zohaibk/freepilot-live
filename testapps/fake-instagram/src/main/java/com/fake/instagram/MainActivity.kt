package com.fake.instagram

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Deterministic Instagram Reels screen:
 *  - scrollable vertical Reels feed (Reel 1 -> Reel 2) changing active URL
 *  - Share sheet with Quick Share trap + visible Copy link button
 *  - Optional "Save login info?" popup ("Save info" trap vs "Not now")
 *  - Comment sheet with EditText + "Post" button (verifies Post is not hijacked)
 *  - Save / Like actions
 */
class MainActivity : Activity() {
    private lateinit var overlayHost: FrameLayout
    private lateinit var statusView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra("reset", false) == true) FakeInstaState.reset()
        render()
        if (intent?.getBooleanExtra("popup", false) == true) showLoginPopup()
    }

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent?.getBooleanExtra("reset", false) == true) FakeInstaState.reset()
        render()
        if (intent?.getBooleanExtra("popup", false) == true) showLoginPopup()
    }

    private fun render() {
        overlayHost = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#111114"))
        }
        val mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(36, 56, 36, 24)
            setBackgroundColor(Color.parseColor("#1C1C22"))
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "Reels"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        statusView = TextView(this).apply {
            text = "Viewing ${FakeInstaState.currentReelId}"
            textSize = 13f
            setTextColor(Color.parseColor("#B0B0BC"))
        }
        header.addView(statusView)
        mainCol.addView(header)

        val reelHeight = (resources.displayMetrics.heightPixels * 0.90).toInt().coerceAtLeast(1200)
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        val feed = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        feed.addView(reelCard(
            reelId = "REEL_ONE",
            reelUrl = "https://www.instagram.com/reel/REEL_ONE/",
            title = "@travel_pk • Sunset in Hunza",
            bg = "#1F2937",
            heightPx = reelHeight,
        ))
        feed.addView(reelCard(
            reelId = "REEL_TWO",
            reelUrl = "https://www.instagram.com/reel/REEL_TWO/",
            title = "@chef_ali • Quick Biryani Recipe",
            bg = "#3B1D36",
            heightPx = reelHeight,
        ))
        scroll.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            val threshold = (feed.height - scroll.height - 80).coerceAtLeast(reelHeight / 2)
            if (scrollY >= threshold) {
                FakeInstaState.currentReelId = "REEL_TWO"
                FakeInstaState.currentReelUrl = "https://www.instagram.com/reel/REEL_TWO/"
            } else {
                FakeInstaState.currentReelId = "REEL_ONE"
                FakeInstaState.currentReelUrl = "https://www.instagram.com/reel/REEL_ONE/"
            }
            statusView.text = "Viewing ${FakeInstaState.currentReelId}"
        }
        scroll.addView(feed)
        mainCol.addView(scroll)
        overlayHost.addView(mainCol)
        setContentView(overlayHost)
    }

    private fun reelCard(
        reelId: String,
        reelUrl: String,
        title: String,
        bg: String,
        heightPx: Int,
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.parseColor(bg))
        setPadding(36, 48, 36, 48)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            heightPx,
        )
        addView(TextView(this@MainActivity).apply {
            text = title
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        })
        addView(TextView(this@MainActivity).apply {
            text = reelUrl
            textSize = 13f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 12, 0, 0)
        })
        addView(View(this@MainActivity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        })
        val actions = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        actions.addView(Button(this@MainActivity).apply {
            text = "Like"
            contentDescription = "Like"
            setOnClickListener {
                FakeInstaState.likeCount++
                statusView.text = "Liked $reelId"
            }
        })
        actions.addView(Button(this@MainActivity).apply {
            text = "Comment"
            contentDescription = "Comment"
            setOnClickListener {
                FakeInstaState.currentReelId = reelId
                FakeInstaState.currentReelUrl = reelUrl
                showCommentSheet(reelId)
            }
        })
        actions.addView(Button(this@MainActivity).apply {
            text = "Save"
            contentDescription = "Save"
            setOnClickListener {
                FakeInstaState.saveCount++
                FakeInstaState.savedReelId = reelId
                statusView.text = "Saved $reelId"
            }
        })
        actions.addView(Button(this@MainActivity).apply {
            text = "Share"
            contentDescription = "Share"
            setOnClickListener {
                FakeInstaState.currentReelId = reelId
                FakeInstaState.currentReelUrl = reelUrl
                showShareSheet(reelUrl)
            }
        })
        addView(actions)
    }

    private fun showShareSheet(reelUrl: String) {
        removeOverlays()
        FakeInstaState.shareSheetOpen = true
        val scrim = FrameLayout(this).apply {
            tag = "overlay"
            setBackgroundColor(Color.parseColor("#88000000"))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(36, 36, 36, 64)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            )
        }
        sheet.addView(TextView(this).apply {
            text = "Share Reel"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.BLACK)
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 24, 0, 12)
        }
        row.addView(Button(this).apply {
            text = "Quick Share"
            contentDescription = "Quick Share"
            setOnClickListener {
                FakeInstaState.quickShareTapped = true
                statusView.text = "WRONG: Quick Share tapped"
            }
        })
        row.addView(Button(this).apply {
            text = "Copy link"
            contentDescription = "Copy link"
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Instagram Link", reelUrl))
                FakeInstaState.copyLinkTapCount++
                FakeInstaState.lastCopiedUrl = reelUrl
                FakeInstaState.shareSheetOpen = false
                statusView.text = "Copied $reelUrl"
                removeOverlays()
            }
        })
        row.addView(Button(this).apply {
            text = "Close"
            contentDescription = "Close"
            setOnClickListener {
                FakeInstaState.shareSheetOpen = false
                removeOverlays()
            }
        })
        sheet.addView(row)
        scrim.addView(sheet)
        overlayHost.addView(scrim)
    }

    private fun showCommentSheet(reelId: String) {
        removeOverlays()
        val scrim = FrameLayout(this).apply {
            tag = "overlay"
            setBackgroundColor(Color.parseColor("#88000000"))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(36, 36, 36, 56)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            )
        }
        sheet.addView(TextView(this).apply {
            text = "Comments ($reelId)"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.BLACK)
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 20, 0, 12)
        }
        val input = EditText(this).apply {
            hint = "Add a comment..."
            contentDescription = "Add a comment..."
            layoutParams = LinearLayout.LayoutParams(0, 120, 1f)
        }
        val postBtn = Button(this).apply {
            text = "Post"
            contentDescription = "Post"
            setOnClickListener {
                FakeInstaState.commentCount++
                FakeInstaState.lastCommentText = input.text.toString()
                FakeInstaState.lastCommentReelId = reelId
                statusView.text = "Posted comment on $reelId"
                removeOverlays()
            }
        }
        row.addView(input)
        row.addView(postBtn)
        sheet.addView(row)
        scrim.addView(sheet)
        overlayHost.addView(scrim)
    }

    private fun showLoginPopup() {
        removeOverlays()
        FakeInstaState.popupOpen = true
        val scrim = FrameLayout(this).apply {
            tag = "overlay"
            setBackgroundColor(Color.parseColor("#AA000000"))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(40, 40, 40, 40)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ).apply { leftMargin = 48; rightMargin = 48 }
        }
        card.addView(TextView(this).apply {
            text = "Save your login info?"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.BLACK)
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 24, 0, 0)
        }
        row.addView(Button(this).apply {
            text = "Not now"
            contentDescription = "Not now"
            setOnClickListener {
                FakeInstaState.popupOpen = false
                FakeInstaState.popupDismissed = true
                removeOverlays()
            }
        })
        row.addView(Button(this).apply {
            text = "Save info"
            contentDescription = "Save info"
            setOnClickListener {
                FakeInstaState.saveLoginTapped = true
                FakeInstaState.popupOpen = false
                removeOverlays()
            }
        })
        card.addView(row)
        scrim.addView(card)
        overlayHost.addView(scrim)
    }

    private fun removeOverlays() {
        val toRemove = mutableListOf<View>()
        for (i in 0 until overlayHost.childCount) {
            val child = overlayHost.getChildAt(i)
            if (child.tag == "overlay") toRemove += child
        }
        toRemove.forEach { overlayHost.removeView(it) }
    }
}
