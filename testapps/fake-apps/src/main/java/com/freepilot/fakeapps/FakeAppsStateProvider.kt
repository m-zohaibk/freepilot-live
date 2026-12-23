package com.freepilot.fakeapps

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle

object FakeAppsState {
    // Notes
    @Volatile var noteTitle = ""
    @Volatile var noteBody = ""
    @Volatile var noteSearch = ""
    @Volatile var noteSaved = false

    // Quick Settings
    @Volatile var mobileDataOn = false
    @Volatile var bluetoothOn = false
    @Volatile var wifiOn = false
    @Volatile var airplaneOn = false
    @Volatile var tileClicks = ""

    // Messaging
    @Volatile var selectedContact = ""
    @Volatile var messageText = ""
    @Volatile var sentTo = ""
    @Volatile var sentText = ""
    @Volatile var sendCount = 0
    @Volatile var cameraOptionTapped = false
    @Volatile var galleryOptionTapped = false
    @Volatile var attachedPhoto = ""

    // Unseen App
    @Volatile var activeTab = "Overview"
    @Volatile var sliderValue = 20
    @Volatile var popupOpen = false
    @Volatile var popupDismissed = false
    @Volatile var turboEnabled = false
    @Volatile var lastButtonClicked = ""

    // Keyboard Test
    @Volatile var kbText = ""
    @Volatile var kbImeActionCount = 0
    @Volatile var kbLastImeAction = -1
    @Volatile var kbEnterKeyCount = 0

    fun reset() {
        noteTitle = ""; noteBody = ""; noteSearch = ""; noteSaved = false
        mobileDataOn = false; bluetoothOn = false; wifiOn = false; airplaneOn = false; tileClicks = ""
        selectedContact = ""; messageText = ""; sentTo = ""; sentText = ""; sendCount = 0
        cameraOptionTapped = false; galleryOptionTapped = false; attachedPhoto = ""
        activeTab = "Overview"; sliderValue = 20; popupOpen = false; popupDismissed = false
        turboEnabled = false; lastButtonClicked = ""
        kbText = ""; kbImeActionCount = 0; kbLastImeAction = -1; kbEnterKeyCount = 0
    }

    fun toBundle(): Bundle = Bundle().apply {
        putString("noteTitle", noteTitle)
        putString("noteBody", noteBody)
        putString("noteSearch", noteSearch)
        putBoolean("noteSaved", noteSaved)
        putBoolean("mobileDataOn", mobileDataOn)
        putBoolean("bluetoothOn", bluetoothOn)
        putBoolean("wifiOn", wifiOn)
        putBoolean("airplaneOn", airplaneOn)
        putString("tileClicks", tileClicks)
        putString("selectedContact", selectedContact)
        putString("messageText", messageText)
        putString("sentTo", sentTo)
        putString("sentText", sentText)
        putInt("sendCount", sendCount)
        putBoolean("cameraOptionTapped", cameraOptionTapped)
        putBoolean("galleryOptionTapped", galleryOptionTapped)
        putString("attachedPhoto", attachedPhoto)
        putString("activeTab", activeTab)
        putInt("sliderValue", sliderValue)
        putBoolean("popupOpen", popupOpen)
        putBoolean("popupDismissed", popupDismissed)
        putBoolean("turboEnabled", turboEnabled)
        putString("lastButtonClicked", lastButtonClicked)
        putString("kbText", kbText)
        putInt("kbImeActionCount", kbImeActionCount)
        putInt("kbLastImeAction", kbLastImeAction)
        putInt("kbEnterKeyCount", kbEnterKeyCount)
    }
}

class FakeAppsStateProvider : ContentProvider() {
    override fun onCreate(): Boolean = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? =
        when (method) {
            "reset" -> { FakeAppsState.reset(); Bundle().apply { putBoolean("ok", true) } }
            "get" -> FakeAppsState.toBundle()
            else -> null
        }

    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, v: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?): Int = 0
}
