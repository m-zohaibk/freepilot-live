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

/**
 * Deterministic Gmail-like compose screen for testing verify_fields
 * auto-detection & auto-fix of swapped To/Body email fields.
 */
class EmailComposeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra("reset", false) == true) FakeAppsState.reset()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 72, 36, 36)
            setBackgroundColor(Color.WHITE)
        }
        root.addView(TextView(this).apply {
            text = "Compose Email"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.BLACK)
        })
        val status = TextView(this).apply {
            text = "Draft"
            setTextColor(Color.DKGRAY)
            setPadding(0, 8, 0, 16)
        }
        val toField = EditText(this).apply {
            hint = "To"
            contentDescription = "To"
            setText(intent?.getStringExtra("to").orEmpty())
            FakeAppsState.emailTo = text.toString()
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 130)
            addTextChangedListener(watcher { FakeAppsState.emailTo = it })
        }
        val subjectField = EditText(this).apply {
            hint = "Subject"
            contentDescription = "Subject"
            setText(intent?.getStringExtra("subject").orEmpty())
            FakeAppsState.emailSubject = text.toString()
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 130).apply { topMargin = 16 }
            addTextChangedListener(watcher { FakeAppsState.emailSubject = it })
        }
        val bodyField = EditText(this).apply {
            hint = "Compose email"
            contentDescription = "Compose email"
            setText(intent?.getStringExtra("body").orEmpty())
            FakeAppsState.emailBody = text.toString()
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 280).apply { topMargin = 16 }
            addTextChangedListener(watcher { FakeAppsState.emailBody = it })
        }
        val sendBtn = Button(this).apply {
            id = R.id.send_button
            text = "Send"
            contentDescription = "Send"
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 130).apply { topMargin = 24 }
            setOnClickListener {
                FakeAppsState.emailSentCount++
                FakeAppsState.emailSentTo = toField.text.toString()
                FakeAppsState.emailSentSubject = subjectField.text.toString()
                FakeAppsState.emailSentBody = bodyField.text.toString()
                status.text = "Sent to ${FakeAppsState.emailSentTo}"
            }
        }
        root.addView(status)
        root.addView(toField)
        root.addView(subjectField)
        root.addView(bodyField)
        root.addView(sendBtn)
        setContentView(root)
    }

    private fun watcher(cb: (String) -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
        override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable?) { cb(s?.toString().orEmpty()) }
    }
}
