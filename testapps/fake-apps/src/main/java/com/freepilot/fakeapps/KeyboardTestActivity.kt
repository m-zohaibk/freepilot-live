package com.freepilot.fakeapps

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

class KeyboardTestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra("reset", false) == true) FakeAppsState.reset()
        val actionMode = intent?.getStringExtra("ime_action") ?: "search"
        val imeAction = when (actionMode.lowercase()) {
            "send" -> EditorInfo.IME_ACTION_SEND
            "go" -> EditorInfo.IME_ACTION_GO
            "done" -> EditorInfo.IME_ACTION_DONE
            else -> EditorInfo.IME_ACTION_SEARCH
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 72, 36, 36)
            setBackgroundColor(Color.WHITE)
        }
        root.addView(TextView(this).apply {
            text = "Keyboard Test ($actionMode)"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.BLACK)
        })
        val status = TextView(this).apply {
            text = "Waiting for input"
            setTextColor(Color.DKGRAY)
        }
        val input = EditText(this).apply {
            id = R.id.ime_input
            hint = "Type here"
            contentDescription = "Keyboard test input"
            setSingleLine(true)
            imeOptions = imeAction
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 130).apply { topMargin = 24 }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { FakeAppsState.kbText = s?.toString().orEmpty() }
            })
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == imeAction || actionId == EditorInfo.IME_ACTION_SEARCH ||
                    actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_GO ||
                    actionId == EditorInfo.IME_ACTION_DONE
                ) {
                    FakeAppsState.kbImeActionCount++
                    FakeAppsState.kbLastImeAction = actionId
                    status.text = "IME action=$actionId text=${text}"
                    true
                } else if (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN) {
                    FakeAppsState.kbEnterKeyCount++
                    status.text = "ENTER key text=${text}"
                    true
                } else false
            }
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN) {
                    FakeAppsState.kbEnterKeyCount++
                    status.text = "ENTER key text=${text}"
                    true
                } else false
            }
        }
        root.addView(input)
        root.addView(status)
        setContentView(root)
    }
}
