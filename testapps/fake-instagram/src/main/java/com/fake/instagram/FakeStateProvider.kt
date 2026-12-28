package com.fake.instagram

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle

object FakeInstaState {
    @Volatile var currentReelId = "REEL_ONE"
    @Volatile var currentReelUrl = "https://www.instagram.com/reel/REEL_ONE/"
    @Volatile var shareSheetOpen = false
    @Volatile var quickShareTapped = false
    @Volatile var copyLinkTapCount = 0
    @Volatile var lastCopiedUrl = ""
    @Volatile var saveCount = 0
    @Volatile var savedReelId = ""
    @Volatile var likeCount = 0
    @Volatile var commentCount = 0
    @Volatile var lastCommentText = ""
    @Volatile var lastCommentReelId = ""
    @Volatile var popupOpen = false
    @Volatile var popupDismissed = false
    @Volatile var saveLoginTapped = false

    fun reset() {
        currentReelId = "REEL_ONE"
        currentReelUrl = "https://www.instagram.com/reel/REEL_ONE/"
        shareSheetOpen = false
        quickShareTapped = false
        copyLinkTapCount = 0
        lastCopiedUrl = ""
        saveCount = 0
        savedReelId = ""
        likeCount = 0
        commentCount = 0
        lastCommentText = ""
        lastCommentReelId = ""
        popupOpen = false
        popupDismissed = false
        saveLoginTapped = false
    }

    fun toBundle(): Bundle = Bundle().apply {
        putString("currentReelId", currentReelId)
        putString("currentReelUrl", currentReelUrl)
        putBoolean("shareSheetOpen", shareSheetOpen)
        putBoolean("quickShareTapped", quickShareTapped)
        putInt("copyLinkTapCount", copyLinkTapCount)
        putString("lastCopiedUrl", lastCopiedUrl)
        putInt("saveCount", saveCount)
        putString("savedReelId", savedReelId)
        putInt("likeCount", likeCount)
        putInt("commentCount", commentCount)
        putString("lastCommentText", lastCommentText)
        putString("lastCommentReelId", lastCommentReelId)
        putBoolean("popupOpen", popupOpen)
        putBoolean("popupDismissed", popupDismissed)
        putBoolean("saveLoginTapped", saveLoginTapped)
    }
}

class FakeStateProvider : ContentProvider() {
    override fun onCreate(): Boolean = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? =
        when (method) {
            "reset" -> {
                FakeInstaState.reset()
                Bundle().apply { putBoolean("ok", true) }
            }
            "get" -> FakeInstaState.toBundle()
            else -> null
        }

    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, v: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?): Int = 0
}
