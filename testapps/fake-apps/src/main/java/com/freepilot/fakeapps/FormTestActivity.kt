package com.freepilot.fakeapps

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView

/**
 * Deterministic multi-field web-form screen mirroring real browser/Google Forms:
 *  - top omnibox-like URL bar trap (must never receive form data),
 *  - unlabeled EditText fields whose `<label>` TextView sits right above them,
 *  - sensitive Password field (must be skipped automatically by fill_form),
 *  - Spinner dropdown + required * CheckBox + Submit validation.
 */
class FormTestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra("reset", false) == true) FakeAppsState.reset()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(24, 56, 24, 20)
            setBackgroundColor(Color.parseColor("#2A2A2E"))
            gravity = Gravity.CENTER_VERTICAL
        }
        val urlBar = EditText(this).apply {
            hint = "Search or type URL"
            setText("https://forms.example.test/register")
            FakeAppsState.formUrlBar = "https://forms.example.test/register"
            setSingleLine(true)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            layoutParams = LinearLayout.LayoutParams(0, 96, 1f)
            addTextChangedListener(watcher { FakeAppsState.formUrlBar = it })
        }
        topBar.addView(urlBar)
        root.addView(topBar)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 28, 36, 48)
        }
        val status = TextView(this).apply {
            text = "Fill the registration form"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.BLACK)
            setPadding(0, 0, 0, 18)
        }
        body.addView(status)

        fun addUnlabeledField(labelText: String, inputType: Int, onChange: (String) -> Unit) {
            body.addView(TextView(this).apply {
                text = labelText
                textSize = 14f
                setTextColor(Color.DKGRAY)
                setPadding(0, 14, 0, 6)
            })
            body.addView(EditText(this).apply {
                this.inputType = inputType
                setSingleLine(true)
                setTextColor(Color.BLACK)
                setBackgroundColor(Color.parseColor("#F1F3F4"))
                setPadding(24, 18, 24, 18)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                addTextChangedListener(watcher(onChange))
            })
        }

        addUnlabeledField("Full Name *", InputType.TYPE_CLASS_TEXT) { FakeAppsState.formFullName = it }
        addUnlabeledField("Email *", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS) {
            FakeAppsState.formEmail = it
        }
        addUnlabeledField("Phone", InputType.TYPE_CLASS_PHONE) { FakeAppsState.formPhone = it }
        addUnlabeledField("City", InputType.TYPE_CLASS_TEXT) { FakeAppsState.formCity = it }
        addUnlabeledField("Password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD) {
            FakeAppsState.formPassword = it
        }

        body.addView(TextView(this).apply {
            text = "Country"
            textSize = 14f
            setTextColor(Color.DKGRAY)
            setPadding(0, 18, 0, 6)
        })
        val countries = listOf("Select country", "Pakistan", "India", "United Kingdom")
        val spinner = Spinner(this).apply {
            contentDescription = "Country"
            adapter = ArrayAdapter(this@FormTestActivity, android.R.layout.simple_spinner_dropdown_item, countries)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, pos: Int, id: Long) {
                    FakeAppsState.formCountry = countries[pos]
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        body.addView(spinner)

        val terms = CheckBox(this).apply {
            text = "Accept terms"
            contentDescription = "Accept terms"
            setPadding(0, 20, 0, 20)
            setOnCheckedChangeListener { _, checked -> FakeAppsState.formTermsChecked = checked }
        }
        body.addView(terms)

        body.addView(Button(this).apply {
            text = "Submit"
            contentDescription = "Submit"
            setOnClickListener {
                FakeAppsState.formSubmitCount++
                if (FakeAppsState.formFullName.isBlank() || FakeAppsState.formEmail.isBlank()) {
                    status.text = "Error: required fields missing"
                } else {
                    FakeAppsState.formSubmitted = true
                    status.text = "Submitted OK: ${FakeAppsState.formFullName}"
                }
            }
        })

        root.addView(ScrollView(this).apply { addView(body) })
        setContentView(root)
    }

    private fun watcher(cb: (String) -> Unit): TextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) { cb(s?.toString().orEmpty()) }
    }
}
