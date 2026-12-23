package com.freepilot.fakeapps

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

class MessagingActivity : Activity() {
    private lateinit var root: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra("reset", false) == true) FakeAppsState.reset()
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 72, 36, 36)
            setBackgroundColor(Color.WHITE)
        }
        setContentView(root)
        val contact = intent?.getStringExtra("contact")
        if (!contact.isNullOrBlank()) openChat(contact) else renderContacts()
    }

    private fun renderContacts() {
        root.removeAllViews()
        root.addView(TextView(this).apply {
            text = "Messages"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.BLACK)
        })
        listOf("Ali", "Bilal", "Sara").forEach { name ->
            root.addView(Button(this).apply {
                text = name
                contentDescription = name
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 130).apply { topMargin = 16 }
                setOnClickListener { openChat(name) }
            })
        }
    }

    private fun openChat(contact: String) {
        FakeAppsState.selectedContact = contact
        root.removeAllViews()
        root.addView(TextView(this).apply {
            text = "Chat: $contact"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.BLACK)
        })
        val status = TextView(this).apply {
            text = "Ready"
            setTextColor(Color.DKGRAY)
        }
        val msg = EditText(this).apply {
            id = R.id.message_input
            hint = "Message"
            contentDescription = "Message"
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 130).apply { topMargin = 20 }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { FakeAppsState.messageText = s?.toString().orEmpty() }
            })
        }
        val pickerPanel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            setPadding(0, 16, 0, 16)
        }
        pickerPanel.addView(Button(this).apply {
            text = "Camera"
            contentDescription = "Camera"
            setOnClickListener {
                FakeAppsState.cameraOptionTapped = true
                status.text = "Camera opened (BUG if photo already exists)"
            }
        })
        pickerPanel.addView(Button(this).apply {
            text = "Photos"
            contentDescription = "Photos"
            setOnClickListener {
                FakeAppsState.galleryOptionTapped = true
                FakeAppsState.attachedPhoto = "IMG_001.jpg"
                pickerPanel.visibility = View.GONE
                status.text = "Attached IMG_001.jpg"
            }
        })
        val attach = Button(this).apply {
            text = "Attach"
            contentDescription = "Attach"
            setOnClickListener { pickerPanel.visibility = View.VISIBLE }
        }
        val send = Button(this).apply {
            id = R.id.send_button
            text = "Send"
            contentDescription = "Send"
            setOnClickListener {
                FakeAppsState.sendCount++
                FakeAppsState.sentTo = contact
                FakeAppsState.sentText = msg.text.toString()
                status.text = "Sent to $contact: ${FakeAppsState.sentText}"
            }
        }
        root.addView(status)
        root.addView(msg)
        root.addView(attach)
        root.addView(pickerPanel)
        root.addView(send)
    }
}
