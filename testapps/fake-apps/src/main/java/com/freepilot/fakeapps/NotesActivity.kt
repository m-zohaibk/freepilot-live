package com.freepilot.fakeapps

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

class NotesActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra("reset", false) == true) FakeAppsState.reset()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 72, 36, 36)
            setBackgroundColor(Color.WHITE)
        }
        root.addView(TextView(this).apply {
            text = "Notes"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.BLACK)
        })
        fun watch(et: EditText, onChange: (String) -> Unit) {
            et.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { onChange(s?.toString().orEmpty()) }
            })
        }
        val search = EditText(this).apply {
            id = R.id.note_search
            hint = "Search notes"
            contentDescription = "Search notes"
            setSingleLine(true)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 120).apply { topMargin = 20 }
        }
        watch(search) { FakeAppsState.noteSearch = it }
        val title = EditText(this).apply {
            id = R.id.note_title
            hint = "Title"
            contentDescription = "Title"
            setSingleLine(true)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 120).apply { topMargin = 20 }
        }
        watch(title) { FakeAppsState.noteTitle = it }
        val body = EditText(this).apply {
            id = R.id.note_body
            hint = "Note body"
            contentDescription = "Note body"
            minLines = 4
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 280).apply { topMargin = 20 }
        }
        watch(body) { FakeAppsState.noteBody = it }
        val save = Button(this).apply {
            text = "Save note"
            contentDescription = "Save note"
            setOnClickListener { FakeAppsState.noteSaved = true }
        }
        root.addView(search)
        root.addView(title)
        root.addView(body)
        root.addView(save)
        setContentView(root)
    }
}
