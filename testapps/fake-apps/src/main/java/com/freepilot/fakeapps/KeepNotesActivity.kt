package com.freepilot.fakeapps

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Deterministic Google Keep Notes-like screen:
 *  - Grid home screen with "+" FAB (no Save button anywhere),
 *  - Editor with separate "Title" and "Note" fields,
 *  - Auto-save on Back returns to the home grid showing the saved note card.
 */
class KeepNotesActivity : Activity() {
    private lateinit var root: FrameLayout
    private var titleDraft = ""
    private var bodyDraft = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra("reset", false) == true) FakeAppsState.reset()
        root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#FFFDF7")) }
        setContentView(root)
        renderGrid()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (FakeAppsState.keepEditorOpen) {
            saveAndCloseEditor()
        } else {
            super.onBackPressed()
        }
    }

    private fun saveAndCloseEditor() {
        FakeAppsState.keepEditorOpen = false
        if (titleDraft.isNotBlank() || bodyDraft.isNotBlank()) {
            FakeAppsState.keepSavedTitle = titleDraft
            FakeAppsState.keepSavedBody = bodyDraft
            FakeAppsState.keepNoteCount++
        }
        renderGrid()
    }

    private fun renderGrid() {
        FakeAppsState.keepEditorOpen = false
        root.removeAllViews()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 72, 36, 36)
        }
        col.addView(TextView(this).apply {
            text = "Keep Notes"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.BLACK)
            setPadding(0, 0, 0, 24)
        })
        if (FakeAppsState.keepNoteCount > 0) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(28, 24, 28, 24)
                setBackgroundColor(Color.parseColor("#FFF4C2"))
            }
            card.addView(TextView(this).apply {
                text = FakeAppsState.keepSavedTitle
                textSize = 17f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.BLACK)
            })
            card.addView(TextView(this).apply {
                text = FakeAppsState.keepSavedBody
                textSize = 15f
                setTextColor(Color.DKGRAY)
                setPadding(0, 8, 0, 0)
            })
            col.addView(card)
        } else {
            col.addView(TextView(this).apply {
                text = "Notes you add appear here"
                textSize = 15f
                setTextColor(Color.GRAY)
            })
        }
        root.addView(col)

        val fab = Button(this).apply {
            text = "+"
            contentDescription = "New text note"
            textSize = 26f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#F5B400"))
            setOnClickListener { renderEditor() }
        }
        val lp = FrameLayout.LayoutParams(156, 156, Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, 48, 72)
        }
        root.addView(fab, lp)
    }

    private fun renderEditor() {
        FakeAppsState.keepEditorOpen = true
        titleDraft = ""
        bodyDraft = ""
        root.removeAllViews()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 72, 36, 36)
        }
        col.addView(Button(this).apply {
            text = "Navigate up"
            contentDescription = "Navigate up"
            setOnClickListener { saveAndCloseEditor() }
        })
        val titleEt = EditText(this).apply {
            hint = "Title"
            contentDescription = "Title"
            textSize = 20f
            setSingleLine(true)
            setTextColor(Color.BLACK)
            setPadding(16, 20, 16, 20)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { titleDraft = s?.toString().orEmpty() }
            })
        }
        val noteEt = EditText(this).apply {
            hint = "Note"
            contentDescription = "Note"
            textSize = 16f
            gravity = Gravity.TOP
            minLines = 6
            setTextColor(Color.BLACK)
            setPadding(16, 20, 16, 20)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 480,
            )
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { bodyDraft = s?.toString().orEmpty() }
            })
        }
        col.addView(titleEt)
        col.addView(noteEt)
        root.addView(col)
    }
}
