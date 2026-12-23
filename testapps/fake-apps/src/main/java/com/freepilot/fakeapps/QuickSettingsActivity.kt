package com.freepilot.fakeapps

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class QuickSettingsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra("reset", false) == true) FakeAppsState.reset()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 72, 36, 36)
            setBackgroundColor(Color.parseColor("#1C1C1E"))
        }
        root.addView(TextView(this).apply {
            text = "Quick Settings"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        })
        fun makeTile(name: String, get: () -> Boolean, set: (Boolean) -> Unit): Button {
            lateinit var btn: Button
            fun refresh() {
                val state = if (get()) "On" else "Off"
                btn.text = "$name, $state"
                btn.contentDescription = "$name, $state"
                btn.setBackgroundColor(if (get()) Color.parseColor("#1A73E8") else Color.parseColor("#3A3A3C"))
                btn.setTextColor(Color.WHITE)
            }
            btn = Button(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 140).apply {
                    topMargin = 20
                }
                setOnClickListener {
                    set(!get())
                    FakeAppsState.tileClicks += "$name;"
                    refresh()
                }
            }
            refresh()
            return btn
        }
        root.addView(makeTile("Bluetooth", { FakeAppsState.bluetoothOn }, { FakeAppsState.bluetoothOn = it }))
        root.addView(makeTile("Wi-Fi", { FakeAppsState.wifiOn }, { FakeAppsState.wifiOn = it }))
        root.addView(makeTile("Mobile data", { FakeAppsState.mobileDataOn }, { FakeAppsState.mobileDataOn = it }))
        root.addView(makeTile("Airplane mode", { FakeAppsState.airplaneOn }, { FakeAppsState.airplaneOn = it }))
        setContentView(root)
    }
}
