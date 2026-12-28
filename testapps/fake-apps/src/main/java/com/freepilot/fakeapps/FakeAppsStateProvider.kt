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

    // Form Test (Muse-style unlabeled neighbor labels + security skip + validation)
    @Volatile var formUrlBar = ""
    @Volatile var formFullName = ""
    @Volatile var formEmail = ""
    @Volatile var formPhone = ""
    @Volatile var formCity = ""
    @Volatile var formPassword = ""
    @Volatile var formCountry = "Select country"
    @Volatile var formTermsChecked = false
    @Volatile var formSubmitted = false
    @Volatile var formSubmitCount = 0

    // Keep Notes Test (grid + FAB + Title/Note + auto-save on Back)
    @Volatile var keepSavedTitle = ""
    @Volatile var keepSavedBody = ""
    @Volatile var keepNoteCount = 0
    @Volatile var keepEditorOpen = false

    // Real Chromium WebView Test (form + options + cookie popup + JS events)
    @Volatile var wvUrlBar = ""
    @Volatile var wvLoaded = false
    @Volatile var wvPopupDismissed = false
    @Volatile var wvFullName = ""
    @Volatile var wvEmail = ""
    @Volatile var wvPhone = ""
    @Volatile var wvCity = ""
    @Volatile var wvPassword = ""
    @Volatile var wvPlan = ""
    @Volatile var wvTermsChecked = false
    @Volatile var wvSubmitted = false
    @Volatile var wvSubmitCount = 0
    @Volatile var wvInputEvents = 0
    @Volatile var wvPastedUrl = ""
    @Volatile var wvActiveFilter = "All"
    @Volatile var wvSelectedOption = ""
    @Volatile var wvAdTrapClicked = false
    @Volatile var wvPageUrl = ""
    @Volatile var wvPageTitle = ""
    @Volatile var wvUserAgent = ""

    // Email Compose Test (verify_fields swap detection & auto-fix)
    @Volatile var emailTo = ""
    @Volatile var emailSubject = ""
    @Volatile var emailBody = ""
    @Volatile var emailSentCount = 0
    @Volatile var emailSentTo = ""
    @Volatile var emailSentSubject = ""
    @Volatile var emailSentBody = ""

    fun reset() {
        noteTitle = ""; noteBody = ""; noteSearch = ""; noteSaved = false
        mobileDataOn = false; bluetoothOn = false; wifiOn = false; airplaneOn = false; tileClicks = ""
        selectedContact = ""; messageText = ""; sentTo = ""; sentText = ""; sendCount = 0
        cameraOptionTapped = false; galleryOptionTapped = false; attachedPhoto = ""
        activeTab = "Overview"; sliderValue = 20; popupOpen = false; popupDismissed = false
        turboEnabled = false; lastButtonClicked = ""
        kbText = ""; kbImeActionCount = 0; kbLastImeAction = -1; kbEnterKeyCount = 0
        formUrlBar = ""; formFullName = ""; formEmail = ""; formPhone = ""; formCity = ""
        formPassword = ""; formCountry = "Select country"; formTermsChecked = false
        formSubmitted = false; formSubmitCount = 0
        keepSavedTitle = ""; keepSavedBody = ""; keepNoteCount = 0; keepEditorOpen = false
        wvUrlBar = ""; wvLoaded = false; wvPopupDismissed = false
        wvFullName = ""; wvEmail = ""; wvPhone = ""; wvCity = ""; wvPassword = ""
        wvPlan = ""; wvTermsChecked = false; wvSubmitted = false; wvSubmitCount = 0
        wvInputEvents = 0; wvPastedUrl = ""; wvActiveFilter = "All"; wvSelectedOption = ""
        wvAdTrapClicked = false; wvPageUrl = ""; wvPageTitle = ""; wvUserAgent = ""
        emailTo = ""; emailSubject = ""; emailBody = ""; emailSentCount = 0
        emailSentTo = ""; emailSentSubject = ""; emailSentBody = ""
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
        putString("formUrlBar", formUrlBar)
        putString("formFullName", formFullName)
        putString("formEmail", formEmail)
        putString("formPhone", formPhone)
        putString("formCity", formCity)
        putString("formPassword", formPassword)
        putString("formCountry", formCountry)
        putBoolean("formTermsChecked", formTermsChecked)
        putBoolean("formSubmitted", formSubmitted)
        putInt("formSubmitCount", formSubmitCount)
        putString("keepSavedTitle", keepSavedTitle)
        putString("keepSavedBody", keepSavedBody)
        putInt("keepNoteCount", keepNoteCount)
        putBoolean("keepEditorOpen", keepEditorOpen)
        putString("wvUrlBar", wvUrlBar)
        putBoolean("wvLoaded", wvLoaded)
        putBoolean("wvPopupDismissed", wvPopupDismissed)
        putString("wvFullName", wvFullName)
        putString("wvEmail", wvEmail)
        putString("wvPhone", wvPhone)
        putString("wvCity", wvCity)
        putString("wvPassword", wvPassword)
        putString("wvPlan", wvPlan)
        putBoolean("wvTermsChecked", wvTermsChecked)
        putBoolean("wvSubmitted", wvSubmitted)
        putInt("wvSubmitCount", wvSubmitCount)
        putInt("wvInputEvents", wvInputEvents)
        putString("wvPastedUrl", wvPastedUrl)
        putString("wvActiveFilter", wvActiveFilter)
        putString("wvSelectedOption", wvSelectedOption)
        putBoolean("wvAdTrapClicked", wvAdTrapClicked)
        putString("wvPageUrl", wvPageUrl)
        putString("wvPageTitle", wvPageTitle)
        putString("wvUserAgent", wvUserAgent)
        putString("emailTo", emailTo)
        putString("emailSubject", emailSubject)
        putString("emailBody", emailBody)
        putInt("emailSentCount", emailSentCount)
        putString("emailSentTo", emailSentTo)
        putString("emailSentSubject", emailSentSubject)
        putString("emailSentBody", emailSentBody)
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
