package com.fake.youtube

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle

object FakeYouTubeState {
    @Volatile var searchCount = 0
    @Volatile var lastQuery = ""
    @Volatile var playedIndex = 0
    @Volatile var activeVideoId = "A"
    @Volatile var quickShareTapped = false
    @Volatile var copyTapped = false
    @Volatile var offlineDownloadTapped = false
    @Volatile var shareTapped = false
    @Volatile var lastClipboardWritten = ""
    @Volatile var isPlaying = false
    @Volatile var screenMode = "search"
    @Volatile var nonEditableBar = false
    @Volatile var copyFails = false

    fun reset() {
        searchCount = 0
        lastQuery = ""
        playedIndex = 0
        activeVideoId = "A"
        quickShareTapped = false
        copyTapped = false
        offlineDownloadTapped = false
        shareTapped = false
        lastClipboardWritten = ""
        isPlaying = false
        screenMode = "search"
        nonEditableBar = false
        copyFails = false
    }

    fun videoUrl(id: String): String =
        if (id.equals("B", ignoreCase = true)) {
            "https://youtu.be/fakeVideoBBB2"
        } else {
            "https://youtu.be/fakeVideoAAA1"
        }

    fun toBundle(): Bundle = Bundle().apply {
        putInt("searchCount", searchCount)
        putString("lastQuery", lastQuery)
        putInt("playedIndex", playedIndex)
        putString("activeVideoId", activeVideoId)
        putBoolean("quickShareTapped", quickShareTapped)
        putBoolean("copyTapped", copyTapped)
        putBoolean("offlineDownloadTapped", offlineDownloadTapped)
        putBoolean("shareTapped", shareTapped)
        putString("lastClipboardWritten", lastClipboardWritten)
        putBoolean("isPlaying", isPlaying)
        putString("screenMode", screenMode)
        putBoolean("nonEditableBar", nonEditableBar)
        putBoolean("copyFails", copyFails)
    }
}

class FakeStateProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        return when (method) {
            "reset" -> {
                FakeYouTubeState.reset()
                Bundle().apply { putBoolean("ok", true) }
            }
            "get" -> FakeYouTubeState.toBundle()
            else -> null
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}
