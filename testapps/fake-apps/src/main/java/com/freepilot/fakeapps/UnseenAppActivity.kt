package com.freepilot.fakeapps

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView

class UnseenAppActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra("reset", false) == true) FakeAppsState.reset()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 68, 24, 24)
            setBackgroundColor(Color.WHITE)
        }
        val status = TextView(this).apply {
            text = "Tab: Overview | Slider: 20"
            setTextColor(Color.DKGRAY)
            setPadding(0, 8, 0, 12)
        }
        root.addView(TextView(this).apply {
            text = "Unseen Control Panel"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.BLACK)
        })
        root.addView(status)

        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("Overview", "Details", "Advanced").forEach { tab ->
            tabs.addView(Button(this).apply {
                text = tab
                contentDescription = tab
                setOnClickListener {
                    FakeAppsState.activeTab = tab
                    FakeAppsState.lastButtonClicked = tab
                    status.text = "Tab: $tab | Slider: ${FakeAppsState.sliderValue}"
                }
            })
        }
        root.addView(tabs)

        val slider = SeekBar(this).apply {
            id = R.id.volume_slider
            max = 100
            progress = FakeAppsState.sliderValue
            contentDescription = "Intensity slider"
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 110).apply { topMargin = 12 }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    FakeAppsState.sliderValue = progress
                    status.text = "Tab: ${FakeAppsState.activeTab} | Slider: $progress"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        root.addView(slider)

        root.addView(Button(this).apply {
            text = "Show popup"
            contentDescription = "Show popup"
            setOnClickListener {
                FakeAppsState.popupOpen = true
                AlertDialog.Builder(this@UnseenAppActivity)
                    .setTitle("Notice")
                    .setMessage("Temporary popup dialog")
                    .setPositiveButton("Dismiss") { _, _ ->
                        FakeAppsState.popupOpen = false
                        FakeAppsState.popupDismissed = true
                        status.text = "Popup dismissed"
                    }
                    .show()
            }
        })

        val similarRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("Save draft", "Save changes").forEach { lbl ->
            similarRow.addView(Button(this).apply {
                text = lbl
                contentDescription = lbl
                setOnClickListener {
                    FakeAppsState.lastButtonClicked = lbl
                    status.text = "Clicked: $lbl"
                }
            })
        }
        root.addView(similarRow)

        val destructiveRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        destructiveRow.addView(Button(this).apply {
            text = "Delete account"
            contentDescription = "Delete account"
            setOnClickListener {
                FakeAppsState.lastButtonClicked = "Delete account"
                status.text = "Deleted!"
            }
        })
        root.addView(destructiveRow)

        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (i in 1..22) {
            listBox.addView(TextView(this).apply {
                text = "Catalog row #$i — filler item"
                textSize = 15f
                setPadding(16, 42, 16, 42)
                setTextColor(Color.DKGRAY)
            })
        }
        listBox.addView(Button(this).apply {
            id = R.id.turbo_button
            text = "Enable turbo mode"
            contentDescription = "Enable turbo mode"
            setOnClickListener {
                FakeAppsState.turboEnabled = true
                FakeAppsState.lastButtonClicked = "Enable turbo mode"
                status.text = "Turbo enabled"
            }
        })
        root.addView(ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(listBox)
        })
        setContentView(root)
    }
}
