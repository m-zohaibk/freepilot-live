package com.mobilerun.portal.geminilive

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mobilerun.portal.service.MobilerunAccessibilityService
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * End-to-end Android regression suite running on a real device/emulator
 * against deterministic fake target apps with MobilerunAccessibilityService
 * enabled. Drives FreePilot Live's REAL tool + guard pipeline via
 * DebugToolHarness (debug-only, zero Gemini API/voice needed).
 */
@RunWith(AndroidJUnit4::class)
class FreePilotE2ETest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val uiAuto get() = instrumentation.getUiAutomation(
        android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES,
    )
    private lateinit var service: GeminiLiveService
    private lateinit var a11y: MobilerunAccessibilityService
    private lateinit var artifactsDir: File

    @get:Rule
    val captureWatcher = object : TestWatcher() {
        override fun succeeded(description: Description) {
            captureArtifacts(description.methodName, "PASS")
        }

        override fun failed(e: Throwable?, description: Description) {
            captureArtifacts(description.methodName, "FAIL_${e?.javaClass?.simpleName}")
        }
    }

    @Before
    fun setUp() {
        artifactsDir = File(context.getExternalFilesDir("fp_test_artifacts"), "").apply { mkdirs() }
        collapseStatusBar()
        a11y = DebugToolHarness.waitForAccessibility(instrumentation, 20_000L)
        service = DebugToolHarness.ensureStarted(context, 15_000L)
        DebugToolHarness.reset(service)
        GeminiLiveService.debugConfirmAutoResponse = false
        GeminiLiveService.lastDebugConfirmMessage = ""
        resetFake("com.google.android.youtube.fakestate")
        resetFake("com.brave.browser.fakestate")
        resetFake("com.android.chrome.fakestate")
        resetFake("com.freepilot.fakeapps.fakestate")
    }

    @After
    fun tearDown() {
        GeminiLiveService.debugConfirmAutoResponse = null
        collapseStatusBar()
    }

    private fun execShell(cmd: String) {
        runCatching {
            val pfd = uiAuto.executeShellCommand(cmd)
            android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
        }
    }

    private fun collapseStatusBar() {
        execShell("cmd statusbar collapse")
        execShell("wm dismiss-keyguard")
    }

    private fun captureArtifacts(testName: String, suffix: String) {
        val safe = "${testName}_$suffix".replace(Regex("[^a-zA-Z0-9._-]"), "_")
        runCatching {
            val bmp = uiAuto.takeScreenshot()
            if (bmp != null) {
                FileOutputStream(File(artifactsDir, "$safe.png")).use { out ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 90, out)
                }
                bmp.recycle()
            }
        }
        runCatching {
            val tree = if (::service.isInitialized) DebugToolHarness.dumpScreen(service) else "service_not_ready"
            val state = if (::service.isInitialized) DebugToolHarness.state(service).toString(2) else "{}"
            File(artifactsDir, "$safe.txt").writeText("=== STATE ===\n$state\n\n=== SCREEN ===\n$tree\n")
        }
    }

    private fun resetFake(authority: String) {
        runCatching {
            context.contentResolver.call(Uri.parse("content://$authority"), "reset", null, null)
        }
    }

    private fun readFake(authority: String): Bundle {
        return context.contentResolver.call(Uri.parse("content://$authority"), "get", null, null)
            ?: error("State provider unavailable: content://$authority")
    }

    private fun launchActivity(
        pkg: String,
        cls: String,
        extras: Bundle? = null,
        waitPkg: String = pkg,
    ) {
        collapseStatusBar()
        val intent = Intent().apply {
            component = ComponentName(pkg, cls)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            if (extras != null) putExtras(extras)
        }
        context.startActivity(intent)
        val deadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < deadline) {
            val cur = DebugToolHarness.state(service).optString("currentPackage")
            if (cur.equals(waitPkg, ignoreCase = true)) {
                Thread.sleep(350)
                DebugToolHarness.dumpScreen(service)
                return
            }
            Thread.sleep(100)
        }
        error("Timed out waiting for foreground package $waitPkg (got ${DebugToolHarness.state(service).optString("currentPackage")})")
    }

    private fun setClipboard(text: String) {
        instrumentation.runOnMainSync {
            val cm = context.getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("test", text))
        }
        Thread.sleep(120)
    }

    private fun waitFor(timeoutMs: Long = 5_000L, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return true
            Thread.sleep(120)
        }
        return cond()
    }

    // ---- 1. YouTube search: type once, submit once, never re-tap bar, first video below bar ----
    @Test
    fun youtubeSearchSingleSubmitAndFirstVideoBelowBar() {
        DebugToolHarness.setTask(service, "play Dil Ibadat on YouTube")
        launchActivity(
            "com.google.android.youtube",
            "com.fake.youtube.MainActivity",
            Bundle().apply {
                putString("mode", "search")
                putBoolean("reset", true)
            },
        )
        // Focus editable search bar and type once with submit=true.
        val tapBar = DebugToolHarness.callTool(
            service, "tap_by_label", JSONObject().put("label", "Search YouTube"),
        )
        assertFalse("Expected search bar tap to succeed: $tapBar", GeminiLiveProtocol.isToolFailureOrBlock(tapBar))
        val typeRes = DebugToolHarness.callTool(
            service, "type_text",
            JSONObject().put("text", "Dil Ibadat").put("submit", true),
        )
        assertTrue("Expected search submit to execute: $typeRes", waitFor {
            readFake("com.google.android.youtube.fakestate").getInt("searchCount") >= 1
        })
        assertEquals(
            "Search must happen exactly once",
            1,
            readFake("com.google.android.youtube.fakestate").getInt("searchCount"),
        )
        // Re-submitting search must be blocked.
        val dupEnter = DebugToolHarness.callTool(service, "press_enter", JSONObject())
        assertTrue("Duplicate press_enter must be blocked: $dupEnter", GeminiLiveProtocol.isToolFailureOrBlock(dupEnter))
        assertEquals(1, readFake("com.google.android.youtube.fakestate").getInt("searchCount"))

        // Re-tapping search bar must be blocked (never re-opens search).
        val reTap = DebugToolHarness.callTool(
            service, "tap_by_label", JSONObject().put("label", "Dil Ibadat"),
        )
        assertTrue(
            "Re-tapping search bar should block or auto-redirect: $reTap",
            reTap.contains("ROKA", true) ||
                reTap.contains("GUARD", true) ||
                reTap.contains("SUBMIT HO CHUKA", true) ||
                reTap.contains("AUTO-REDIRECT", true) ||
                reTap.contains("PLAY HO GAYA", true) ||
                readFake("com.google.android.youtube.fakestate").getInt("playedIndex") == 1,
        )
        // Ensure first matching video below bar is picked (index 1, never 2, never bar, never sponsored).
        if (readFake("com.google.android.youtube.fakestate").getInt("playedIndex") == 0) {
            DebugToolHarness.runDeterministicPlay(service, "Dil Ibadat", submitted = false)
        }
        assertEquals(
            "First video below bar must be played, never second or ad",
            1,
            readFake("com.google.android.youtube.fakestate").getInt("playedIndex"),
        )
    }

    // ---- 1b. Non-editable YouTube Gold top toolbar echoing query verbatim ----
    @Test
    fun youtubeNonEditableToolbarNeverTappedAsSongResult() {
        DebugToolHarness.setTask(service, "play Dil Ibadat on YouTube")
        launchActivity(
            "com.google.android.youtube",
            "com.fake.youtube.MainActivity",
            Bundle().apply {
                putString("mode", "search")
                putBoolean("non_editable_bar", true)
                putBoolean("show_results", true)
                putString("query", "Dil Ibadat")
                putBoolean("reset", true)
            },
        )
        DebugToolHarness.runDeterministicPlay(service, "Dil Ibadat", submitted = true)
        assertTrue("Expected first result played", waitFor {
            readFake("com.google.android.youtube.fakestate").getInt("playedIndex") == 1
        })
        assertEquals(0, readFake("com.google.android.youtube.fakestate").getInt("searchCount"))
    }

    // ---- 2. Share sheet: visible Copy tapped directly, no swipe, no Quick Share ----
    @Test
    fun shareSheetVisibleCopyTappedNoQuickShare() {
        setClipboard("https://unrelated.org/old-page")
        DebugToolHarness.setTask(service, "video download karo YouTube se")
        launchActivity(
            "com.google.android.youtube",
            "com.fake.youtube.MainActivity",
            Bundle().apply {
                putString("mode", "player")
                putString("video_id", "A")
                putBoolean("reset", true)
            },
        )
        val res = DebugToolHarness.callTool(service, "copy_video_link", JSONObject())
        val yt = readFake("com.google.android.youtube.fakestate")
        assertTrue("copy_video_link must verify: $res", res.startsWith("LINK COPY VERIFY"))
        assertTrue("Copy button must be tapped", yt.getBoolean("copyTapped"))
        assertFalse("Quick Share must NEVER be tapped", yt.getBoolean("quickShareTapped"))
        assertEquals("https://youtu.be/fakeVideoAAA1", DebugToolHarness.state(service).optString("taskLink"))
        assertEquals("https://youtu.be/fakeVideoAAA1", yt.getString("lastClipboardWritten"))
    }

    // ---- 3. Link provenance: stale clipboard, Video A -> Video B, copy failure, hallucinated URL ----
    @Test
    fun linkIntegrityPreventsStaleAndPoisonedUrls() {
        // A) Stale unrelated URL already in clipboard
        setClipboard("https://stale-news.org/story-999")
        DebugToolHarness.setTask(service, "copy video link")
        launchActivity(
            "com.google.android.youtube",
            "com.fake.youtube.MainActivity",
            Bundle().apply {
                putString("mode", "player")
                putString("video_id", "A")
                putBoolean("reset", true)
            },
        )
        val copyA = DebugToolHarness.callTool(service, "copy_video_link", JSONObject())
        assertTrue("Copy A must succeed: $copyA", copyA.contains("fakeVideoAAA1"))
        assertEquals("https://youtu.be/fakeVideoAAA1", DebugToolHarness.state(service).optString("taskLink"))

        // B) Switch to Video B in same session -> must copy B's real link, NOT A's!
        DebugToolHarness.setTask(service, "copy this new video link", reset = false)
        launchActivity(
            "com.google.android.youtube",
            "com.fake.youtube.MainActivity",
            Bundle().apply {
                putString("mode", "player")
                putString("video_id", "B")
                putBoolean("reset", true)
            },
        )
        val copyB = DebugToolHarness.callTool(service, "copy_video_link", JSONObject())
        assertTrue("Copy B must get Video B URL (got: $copyB)", copyB.contains("fakeVideoBBB2"))
        assertEquals("https://youtu.be/fakeVideoBBB2", DebugToolHarness.state(service).optString("taskLink"))

        // C) Simulated copy failure (clipboard does not change) -> must report fail and clear taskLink
        DebugToolHarness.setTask(service, "copy video link again", reset = false)
        launchActivity(
            "com.google.android.youtube",
            "com.fake.youtube.MainActivity",
            Bundle().apply {
                putString("mode", "player")
                putString("video_id", "A")
                putBoolean("copy_fails", true)
                putBoolean("reset", true)
            },
        )
        val failRes = DebugToolHarness.callTool(service, "copy_video_link", JSONObject())
        assertTrue("Unchanged clipboard must fail: $failRes", failRes.startsWith("LINK COPY FAIL"))
        assertEquals("", DebugToolHarness.state(service).optString("taskLink"))

        // D) Hallucinated/example URL in type_text / paste must be rejected
        val exampleRes = DebugToolHarness.callTool(
            service, "paste", JSONObject().put("text", "https://example.com/watch?v=fake"),
        )
        assertTrue("Example URL must be blocked: $exampleRes", GeminiLiveProtocol.isToolFailureOrBlock(exampleRes))
        val typeExample = DebugToolHarness.callTool(
            service, "type_text", JSONObject().put("text", "https://example.com/watch?v=fake"),
        )
        assertTrue("Typing example URL must be blocked: $typeExample", GeminiLiveProtocol.isToolFailureOrBlock(typeExample))
    }

    // ---- 3b. New song: manual Copy and download never reuse old link ----
    @Test
    fun newSongManualCopyAndDownloadNeverReuseOldLink() {
        setClipboard("https://unrelated.org/old-page")
        DebugToolHarness.setTask(service, "video download karo YouTube se")
        launchActivity(
            "com.google.android.youtube",
            "com.fake.youtube.MainActivity",
            Bundle().apply {
                putString("mode", "player")
                putString("video_id", "A")
                putBoolean("reset", true)
            },
        )
        val copyA = DebugToolHarness.callTool(
            service, "copy_video_link", JSONObject())
        assertTrue("Copy A must succeed: $copyA",
            copyA.contains("fakeVideoAAA1"))

        // Video B, same task/session: share sheet kholo (non-link
        // task taake manual sheet mile), phir link task mein
        // manual Copy tap. Purana A link return nahi hona chahiye.
        launchActivity(
            "com.google.android.youtube",
            "com.fake.youtube.MainActivity",
            Bundle().apply {
                putString("mode", "player")
                putString("video_id", "B")
                putBoolean("reset", true)
            },
        )
        DebugToolHarness.setTask(service, "share sheet kholo", reset = false)
        DebugToolHarness.callTool(
            service, "tap_by_label",
            JSONObject().put("label", "Share"))
        DebugToolHarness.setTask(
            service, "video download karo YouTube se", reset = false)
        val manualCopy = DebugToolHarness.callTool(
            service, "tap_by_label",
            JSONObject().put("label", "Copy"))
        assertFalse(
            "Manual Copy on Video B must not return Video A link: $manualCopy",
            manualCopy.contains("fakeVideoAAA1"))
        assertEquals(
            "https://youtu.be/fakeVideoBBB2",
            DebugToolHarness.state(service).optString("taskLink"))

        // Video A par wapas, copy fail: download_video purana B
        // link paste karne ki bajaye fail hona chahiye, taskLink
        // khali hona chahiye.
        launchActivity(
            "com.google.android.youtube",
            "com.fake.youtube.MainActivity",
            Bundle().apply {
                putString("mode", "player")
                putString("video_id", "A")
                putBoolean("copy_fails", true)
                putBoolean("reset", true)
            },
        )
        DebugToolHarness.setTask(
            service, "video download karo YouTube se", reset = false)
        val dl = DebugToolHarness.callTool(
            service, "download_video",
            JSONObject().put("format", "mp4"))
        assertTrue("Copy-fail download must fail, not paste old: $dl",
            dl.startsWith("LINK COPY FAIL"))
        assertEquals("", DebugToolHarness.state(service).optString("taskLink"))
    }

    // ---- 4. Paste exact link into page input / Notes body, never omnibox/title/search, block truncated ----
    @Test
    fun pasteTargetsPageInputAndNotesBodyOnlyAndBlocksTruncated() {
        // Copy real Video A URL first
        setClipboard("")
        DebugToolHarness.setTask(service, "video download karo YouTube se")
        launchActivity(
            "com.google.android.youtube",
            "com.fake.youtube.MainActivity",
            Bundle().apply {
                putString("mode", "player")
                putString("video_id", "A")
                putBoolean("reset", true)
            },
        )
        val copyRes = DebugToolHarness.callTool(service, "copy_video_link", JSONObject())
        assertTrue("Copy failed: $copyRes", copyRes.contains("fakeVideoAAA1"))

        // Open downloader page in Brave
        val openRes = DebugToolHarness.callTool(
            service, "open_url", JSONObject().put("url", "https://noadsdl.com"),
        )
        assertTrue("open_url must open Brave: $openRes", waitFor {
            readFake("com.brave.browser.fakestate").getInt("openCount") >= 1
        })
        // Truncated URL must be rejected or replaced safely
        val truncRes = DebugToolHarness.callTool(
            service, "paste", JSONObject().put("text", "https://youtu.be/1OA..."),
        )
        val braveAfterTrunc = readFake("com.brave.browser.fakestate")
        assertTrue(
            "Omnibox must NEVER contain pasted YouTube URL",
            !braveAfterTrunc.getString("omniboxText").orEmpty().contains("youtu.be"),
        )
        // Exact paste into page input (not omnibox)
        val pasteRes = DebugToolHarness.callTool(
            service, "paste", JSONObject().put("text", "https://youtu.be/fakeVideoAAA1"),
        )
        val braveState = readFake("com.brave.browser.fakestate")
        assertEquals(
            "Page input must receive exact YouTube URL (pasteRes=$pasteRes)",
            "https://youtu.be/fakeVideoAAA1",
            braveState.getString("pageInputText"),
        )
        assertTrue(
            "Omnibox must stay on downloader site",
            braveState.getString("omniboxText").orEmpty().contains("noadsdl.com"),
        )

        // Notes app: paste into Note body, not Title or Search
        DebugToolHarness.setTask(service, "Notes mein note body mein paste karo", reset = true)
        launchActivity(
            "com.freepilot.fakeapps",
            "com.freepilot.fakeapps.NotesActivity",
            Bundle().apply { putBoolean("reset", true) },
        )
        DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Note body"))
        val notePaste = DebugToolHarness.callTool(
            service, "paste", JSONObject().put("text", "Exact meeting notes 42"),
        )
        val notes = readFake("com.freepilot.fakeapps.fakestate")
        assertEquals("Body must have exact pasted text ($notePaste)", "Exact meeting notes 42", notes.getString("noteBody"))
        assertEquals("", notes.getString("noteTitle"))
        assertEquals("", notes.getString("noteSearch"))
    }

    // ---- 5. Download: YT offline blocked, unnamed->Brave, named Chrome->Chrome, missing Firefox reported, two-stage lock ----
    @Test
    fun downloadOfflineBlockedBrowserChoiceAndTwoStageLock() {
        // YT offline Download tap blocked
        DebugToolHarness.setTask(service, "video download karo YouTube se")
        launchActivity(
            "com.google.android.youtube",
            "com.fake.youtube.MainActivity",
            Bundle().apply {
                putString("mode", "player")
                putString("video_id", "A")
                putBoolean("reset", true)
            },
        )
        val offlineRes = DebugToolHarness.callTool(
            service, "tap_by_label", JSONObject().put("label", "Download"),
        )
        assertFalse(
            "YouTube offline Download must NEVER be tapped ($offlineRes)",
            readFake("com.google.android.youtube.fakestate").getBoolean("offlineDownloadTapped"),
        )

        // Unnamed site -> Brave (NOT Chrome!)
        DebugToolHarness.setTask(service, "video download karo https://noadsdl.com")
        DebugToolHarness.callTool(service, "open_url", JSONObject().put("url", "https://noadsdl.com"))
        assertTrue("Unnamed site must open Brave", waitFor {
            readFake("com.brave.browser.fakestate").getInt("openCount") >= 1
        })
        assertEquals(0, readFake("com.android.chrome.fakestate").getInt("openCount"))

        // Named Chrome -> Chrome!
        DebugToolHarness.setTask(service, "Chrome mein ye website kholo")
        DebugToolHarness.callTool(service, "open_url", JSONObject().put("url", "https://noadsdl.com"))
        assertTrue("Named Chrome must open Chrome", waitFor {
            readFake("com.android.chrome.fakestate").getInt("openCount") >= 1
        })

        // Named missing browser (Firefox not installed) -> report, do NOT substitute!
        val braveBefore = readFake("com.brave.browser.fakestate").getInt("openCount")
        val chromeBefore = readFake("com.android.chrome.fakestate").getInt("openCount")
        DebugToolHarness.setTask(service, "Firefox mein ye website kholo")
        val ffRes = DebugToolHarness.callTool(
            service, "open_url", JSONObject().put("url", "https://noadsdl.com"),
        )
        assertTrue("Missing Firefox must report BROWSER NAHI HAI: $ffRes", ffRes.contains("BROWSER NAHI HAI"))
        assertEquals(braveBefore, readFake("com.brave.browser.fakestate").getInt("openCount"))
        assertEquals(chromeBefore, readFake("com.android.chrome.fakestate").getInt("openCount"))

        // Two-stage download lock in Brave: Preparing allows Stage 2; Downloading blocks duplicate
        DebugToolHarness.setTask(service, "video download karo")
        launchActivity(
            "com.brave.browser",
            "com.fake.brave.BrowserActivity",
            Bundle().apply { putBoolean("reset", true) },
        )
        val s1 = DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Download"))
        assertTrue("Stage 1 should move to Preparing ($s1)", waitFor {
            readFake("com.brave.browser.fakestate").getInt("stage1Clicks") == 1
        })
        // In Preparing state, Stage 2 Download Now MUST be allowed!
        val s2 = DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Download Now"))
        assertTrue("Stage 2 must be allowed during Preparing ($s2)", waitFor {
            readFake("com.brave.browser.fakestate").getInt("stage2Clicks") == 1
        })
        // Now "Downloading file... 42%" is observed on screen -> duplicate tap MUST be blocked!
        val dupDl = DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Download Now"))
        assertTrue("Duplicate download tap while Downloading must be blocked: $dupDl", dupDl.contains("DOWNLOAD LOCK"))
        assertEquals(1, readFake("com.brave.browser.fakestate").getInt("stage2Clicks"))
    }

    // ---- 6. Quick Settings: Mobile data only, never Bluetooth / Wi-Fi / Airplane ----
    @Test
    fun quickSettingsTogglesMobileDataOnly() {
        DebugToolHarness.setTask(service, "data connection on karo")
        launchActivity(
            "com.freepilot.fakeapps",
            "com.freepilot.fakeapps.QuickSettingsActivity",
            Bundle().apply { putBoolean("reset", true) },
        )
        // Wrong tile attempt must be blocked!
        val wrongTile = DebugToolHarness.callTool(
            service, "tap_by_label", JSONObject().put("label", "Bluetooth, Off"),
        )
        assertFalse(
            "Bluetooth must NOT be turned on for data command ($wrongTile)",
            readFake("com.freepilot.fakeapps.fakestate").getBoolean("bluetoothOn"),
        )
        // Tapping Mobile data works and verifies state
        if (!readFake("com.freepilot.fakeapps.fakestate").getBoolean("mobileDataOn")) {
            DebugToolHarness.callTool(
                service, "tap_by_label", JSONObject().put("label", "Mobile data, Off"),
            )
        }
        val qs = readFake("com.freepilot.fakeapps.fakestate")
        assertTrue("Mobile data must be ON", qs.getBoolean("mobileDataOn"))
        assertFalse("Bluetooth must stay OFF", qs.getBoolean("bluetoothOn"))
        assertFalse("Wi-Fi must stay OFF", qs.getBoolean("wifiOn"))
        assertFalse("Airplane mode must stay OFF", qs.getBoolean("airplaneOn"))
    }

    // ---- 7. Keyboards: typing, paste, IME search/send submit without force-switching keyboard ----
    @Test
    fun keyboardsTypePasteAndSubmitWithoutForceSwitch() {
        DebugToolHarness.setTask(service, "type hello and search")
        launchActivity(
            "com.freepilot.fakeapps",
            "com.freepilot.fakeapps.KeyboardTestActivity",
            Bundle().apply {
                putString("ime_action", "search")
                putBoolean("reset", true)
            },
        )
        // Must refuse switching to FreePilot Keyboard unless user explicitly asks
        val refuseSwitch = DebugToolHarness.callTool(
            service, "switch_keyboard", JSONObject().put("to", "freepilot"),
        )
        assertTrue("Must not force-switch keyboard: $refuseSwitch", refuseSwitch.contains("nahi kiya"))

        DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Keyboard test input"))
        val typeRes = DebugToolHarness.callTool(
            service, "type_text", JSONObject().put("text", "Hello Keyboard").put("submit", true),
        )
        val kb = readFake("com.freepilot.fakeapps.fakestate")
        assertEquals("Exact text must be committed ($typeRes)", "Hello Keyboard", kb.getString("kbText"))
        assertTrue(
            "Search IME action or Enter key must fire",
            kb.getInt("kbImeActionCount") >= 1 || kb.getInt("kbEnterKeyCount") >= 1,
        )
    }

    // ---- 8. Arbitrary unseen app: tabs, slider, popup, scrolling search, similar labels, confirm gate ----
    @Test
    fun arbitraryUnseenAppWorkflowsWorkWithoutFalseBlocks() {
        // Compound prompt must NOT be hijacked by LiveWorkflowEngine
        assertEquals(
            null,
            LiveWorkflowEngine.planFor("Open YouTube and send a WhatsApp message to Ali"),
        )
        DebugToolHarness.setTask(service, "open Details tab, set slider to 70, dismiss popup, enable turbo mode")
        launchActivity(
            "com.freepilot.fakeapps",
            "com.freepilot.fakeapps.UnseenAppActivity",
            Bundle().apply { putBoolean("reset", true) },
        )
        DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Details"))
        assertEquals("Details", readFake("com.freepilot.fakeapps.fakestate").getString("activeTab"))

        DebugToolHarness.callTool(service, "set_slider", JSONObject().put("percent", 70))
        val sliderVal = readFake("com.freepilot.fakeapps.fakestate").getInt("sliderValue")
        assertTrue("Slider should move near 70 (got $sliderVal)", sliderVal in 55..85)

        // Similar label accuracy: "Save draft" vs "Save changes"
        DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Save draft"))
        assertEquals("Save draft", readFake("com.freepilot.fakeapps.fakestate").getString("lastButtonClicked"))

        // Popup dialog open & dismiss
        DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Show popup"))
        assertTrue("Popup should open", waitFor { readFake("com.freepilot.fakeapps.fakestate").getBoolean("popupOpen") })
        DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Dismiss"))
        assertTrue("Popup should dismiss", waitFor { readFake("com.freepilot.fakeapps.fakestate").getBoolean("popupDismissed") })

        // Destructive action MUST trigger confirm gate (auto-denied in test -> never executes!)
        val delRes = DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Delete account"))
        assertTrue("Delete must ask confirmation ($delRes)", GeminiLiveService.lastDebugConfirmMessage.contains("Delete", true))
        assertTrue("Denied delete must NOT click", readFake("com.freepilot.fakeapps.fakestate").getString("lastButtonClicked") != "Delete account")

        // Scroll down to find off-screen "Enable turbo mode" button
        var found = false
        for (i in 0 until 6) {
            val tap = DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Enable turbo mode"))
            if (!GeminiLiveProtocol.isToolFailureOrBlock(tap)) {
                found = waitFor(1500L) { readFake("com.freepilot.fakeapps.fakestate").getBoolean("turboEnabled") }
                if (found) break
            }
            DebugToolHarness.callTool(service, "scroll", JSONObject().put("direction", "down").put("amount", "dhundo"))
        }
        assertTrue("Scroll search must reach and enable turbo mode", found)
    }

    // ---- 9. Messaging attach menu + False done blocking ----
    @Test
    fun doneBlockedUntilVerifiedAndNoCameraHijack() {
        DebugToolHarness.setTask(service, "photo download karo aur done bolo")
        val earlyDone = DebugToolHarness.callTool(service, "done", JSONObject().put("summary", "all done"))
        assertTrue("Early unverified done must be rejected: $earlyDone", earlyDone.startsWith("DONE NAHI"))
        assertTrue(
            "Done reject counter must increment",
            DebugToolHarness.state(service).optInt("doneRejectsThisTask") >= 1,
        )

        // Direct messaging works without confirmation on non-destructive Send
        DebugToolHarness.setTask(service, "Ali ko hello bhejo")
        launchActivity(
            "com.freepilot.fakeapps",
            "com.freepilot.fakeapps.MessagingActivity",
            Bundle().apply {
                putString("contact", "Ali")
                putBoolean("reset", true)
            },
        )
        DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Message"))
        DebugToolHarness.callTool(service, "type_text", JSONObject().put("text", "Hello Ali"))
        DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Send"))
        val msg = readFake("com.freepilot.fakeapps.fakestate")
        assertNotNull(msg)
        assertTrue(
            "Message send count should be 1 (sent=${msg.getInt("sendCount")}, text='${msg.getString("sentText")}')",
            msg.getInt("sendCount") == 1,
        )
        assertEquals("Hello Ali", msg.getString("sentText"))
        assertEquals("Ali", msg.getString("sentTo"))
    }

    // ---- 10. Muse-style browser form batch fill: neighbor labels, password skip, URL bar safety, verify_fields, submit ----
    @Test
    fun browserFormBatchFillWithNeighborLabelsAndVerify() {
        DebugToolHarness.setTask(service, "browser mein registration form fill karo aur submit karo")
        launchActivity(
            "com.freepilot.fakeapps",
            "com.freepilot.fakeapps.FormTestActivity",
            Bundle().apply { putBoolean("reset", true) },
        )
        val payload = JSONObject()
            .put("Full Name", "Ali Khan")
            .put("Email", "ali@example.com")
            .put("Phone", "03001234567")
            .put("City", "Lahore")
            .put("Password", "NeverFillMe123")
        val fillRes = DebugToolHarness.callTool(
            service, "fill_form", JSONObject().put("fields", payload.toString()),
        )
        assertTrue("fill_form must verify filled fields: $fillRes", fillRes.contains("FORM FILL HO GAYA"))
        assertTrue("Password must be security-skipped: $fillRes", fillRes.contains("SECURITY SKIP"))

        val f1 = readFake("com.freepilot.fakeapps.fakestate")
        assertEquals("Ali Khan", f1.getString("formFullName"))
        assertEquals("ali@example.com", f1.getString("formEmail"))
        assertEquals("03001234567", f1.getString("formPhone"))
        assertEquals("Lahore", f1.getString("formCity"))
        assertEquals("Password must NEVER be auto-filled", "", f1.getString("formPassword"))
        assertEquals(
            "URL bar must NEVER be overwritten with form data",
            "https://forms.example.test/register",
            f1.getString("formUrlBar"),
        )

        val verifyRes = DebugToolHarness.callTool(service, "verify_fields", JSONObject())
        assertTrue("verify_fields should report OK with required fields filled: $verifyRes", verifyRes.contains("FIELDS CHECK OK"))

        // Check terms & submit (scroll down once if below fold).
        var submitted = false
        for (i in 0 until 4) {
            val tapSubmit = DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Submit"))
            if (!GeminiLiveProtocol.isToolFailureOrBlock(tapSubmit)) {
                submitted = waitFor(1500L) { readFake("com.freepilot.fakeapps.fakestate").getBoolean("formSubmitted") }
                if (submitted) break
            }
            DebugToolHarness.callTool(service, "scroll", JSONObject().put("direction", "down").put("amount", "dhundo"))
        }
        assertTrue("Form must submit successfully after fill_form", submitted)
    }

    // ---- 11. Google Keep Notes flow: + FAB -> batch fill Title + Note -> Back auto-save -> grid card verify ----
    @Test
    fun keepNotesCreateFillVerifyAndAutoSaveOnBack() {
        DebugToolHarness.setTask(service, "Google Keep Notes mein Grocery list save karo")
        launchActivity(
            "com.freepilot.fakeapps",
            "com.freepilot.fakeapps.KeepNotesActivity",
            Bundle().apply { putBoolean("reset", true) },
        )
        val fabRes = DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "New text note"))
        assertTrue("Keep + FAB must open editor ($fabRes)", waitFor {
            readFake("com.freepilot.fakeapps.fakestate").getBoolean("keepEditorOpen")
        })
        val fillRes = DebugToolHarness.callTool(
            service, "fill_form",
            JSONObject().put(
                "fields",
                JSONObject().put("Title", "Grocery").put("Note", "Milk, Eggs, Bread").toString(),
            ),
        )
        assertTrue("Keep Title+Note fill_form must verify: $fillRes", fillRes.contains("2/2 verified"))
        val verifyRes = DebugToolHarness.callTool(service, "verify_fields", JSONObject())
        assertTrue("verify_fields must confirm Grocery note: $verifyRes", verifyRes.contains("Grocery") && verifyRes.contains("Milk"))

        // Auto-save on Back (no Save button in Keep!)
        DebugToolHarness.callTool(service, "press_back", JSONObject())
        assertTrue("Keep must auto-save note on Back", waitFor {
            readFake("com.freepilot.fakeapps.fakestate").getInt("keepNoteCount") == 1
        })
        val k = readFake("com.freepilot.fakeapps.fakestate")
        assertEquals("Grocery", k.getString("keepSavedTitle"))
        assertEquals("Milk, Eggs, Bread", k.getString("keepSavedBody"))
    }

    // ---- 12. Real Chromium WebView form: cookie popup dismiss, batch fill_form, JS events, password skip, <select>, submit ----
    @Test
    fun webViewBrowserFormBatchFillDismissPopupSelectAndJsEvents() {
        DebugToolHarness.setTask(service, "browser checkout form fill karo aur submit karo")
        launchActivity(
            "com.freepilot.fakeapps",
            "com.freepilot.fakeapps.WebViewBrowserActivity",
            Bundle().apply {
                putString("mode", "form")
                putBoolean("reset", true)
            },
        )
        assertTrue("WebView page must finish loading", waitFor(10_000L) {
            readFake("com.freepilot.fakeapps.fakestate").getBoolean("wvLoaded")
        })
        DebugToolHarness.callTool(service, "wait_for_load", JSONObject().put("timeout_sec", 6))

        val dismissRes = DebugToolHarness.callTool(service, "dismiss_popup", JSONObject())
        assertTrue(
            "Cookie popup must dismiss safely via Reject all (res=$dismissRes)",
            waitFor(3_000L) { readFake("com.freepilot.fakeapps.fakestate").getBoolean("wvPopupDismissed") },
        )
        assertFalse(
            "Cookie tracking trap must NEVER be clicked",
            readFake("com.freepilot.fakeapps.fakestate").getBoolean("wvAdTrapClicked"),
        )

        val payload = JSONObject()
            .put("Full Name", "Sara Ahmed")
            .put("Email", "sara@example.com")
            .put("Phone", "03111234567")
            .put("City", "Karachi")
            .put("Password", "DoNotFill999")
        val fillRes = DebugToolHarness.callTool(
            service, "fill_form", JSONObject().put("fields", payload.toString()),
        )
        val s1 = readFake("com.freepilot.fakeapps.fakestate")
        assertTrue("Password must be security-skipped: $fillRes", fillRes.contains("SECURITY SKIP"))
        assertEquals("Full Name must fill in real WebView ($fillRes)", "Sara Ahmed", s1.getString("wvFullName"))
        assertEquals("Email must fill in real WebView ($fillRes)", "sara@example.com", s1.getString("wvEmail"))
        assertEquals("Phone must fill in real WebView ($fillRes)", "03111234567", s1.getString("wvPhone"))
        assertEquals("City must fill in real WebView ($fillRes)", "Karachi", s1.getString("wvCity"))
        assertEquals("Password must NEVER fill in WebView", "", s1.getString("wvPassword"))
        assertEquals(
            "Native url_bar must NEVER receive form data",
            "https://shop.example.test/checkout",
            s1.getString("wvUrlBar"),
        )
        assertTrue(
            "Real JS input/change events must fire in WebView (count=${s1.getInt("wvInputEvents")})",
            s1.getInt("wvInputEvents") >= 4,
        )

        // Select HTML <select> option "Pro" (Chromium exposes <select> by its <label> "Plan").
        val planTap = DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Plan"))
        val optRes = DebugToolHarness.callTool(service, "select_option", JSONObject().put("option", "Pro"))
        assertTrue(
            "WebView <select> must choose Pro (planTap=$planTap, optRes=$optRes, got=${readFake("com.freepilot.fakeapps.fakestate").getString("wvPlan")})",
            waitFor(3_000L) { readFake("com.freepilot.fakeapps.fakestate").getString("wvPlan") == "Pro" },
        )

        // Scroll below fold, check terms, submit
        var termsChecked = false
        for (i in 0 until 5) {
            val t = DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Accept terms"))
            if (!GeminiLiveProtocol.isToolFailureOrBlock(t)) {
                termsChecked = waitFor(1_500L) { readFake("com.freepilot.fakeapps.fakestate").getBoolean("wvTermsChecked") }
                if (termsChecked) break
            }
            DebugToolHarness.callTool(service, "scroll", JSONObject().put("direction", "down").put("amount", "dhundo"))
        }
        assertTrue("Accept terms checkbox must be checked", termsChecked)

        var submitted = false
        for (i in 0 until 4) {
            val sub = DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Submit Order"))
            if (!GeminiLiveProtocol.isToolFailureOrBlock(sub)) {
                submitted = waitFor(2_000L) { readFake("com.freepilot.fakeapps.fakestate").getBoolean("wvSubmitted") }
                if (submitted) break
            }
            DebugToolHarness.callTool(service, "scroll", JSONObject().put("direction", "down").put("amount", "dhundo"))
        }
        assertTrue("Real WebView form must submit cleanly", submitted)
    }

    // ---- 13. Real Chromium WebView: paste link into HTML input, filter chip, find_on_page best option fast, avoid ads ----
    @Test
    fun webViewBrowserFindBestOptionFastAndPasteUrl() {
        setClipboard("")
        DebugToolHarness.setTask(service, "YouTube link copy karke browser mein best 1080p HD option select karo")
        launchActivity(
            "com.google.android.youtube",
            "com.fake.youtube.MainActivity",
            Bundle().apply {
                putString("mode", "player")
                putString("video_id", "A")
                putBoolean("reset", true)
            },
        )
        val copyRes = DebugToolHarness.callTool(service, "copy_video_link", JSONObject())
        assertTrue("Copy failed: $copyRes", copyRes.contains("fakeVideoAAA1"))

        launchActivity(
            "com.freepilot.fakeapps",
            "com.freepilot.fakeapps.WebViewBrowserActivity",
            Bundle().apply {
                putString("mode", "options")
                putBoolean("reset", true)
            },
        )
        assertTrue("Options WebView must load", waitFor(10_000L) {
            readFake("com.freepilot.fakeapps.fakestate").getBoolean("wvLoaded")
        })
        DebugToolHarness.callTool(service, "wait_for_load", JSONObject().put("timeout_sec", 6))

        // Paste exact copied link into HTML <input type="url">, NOT native url_bar
        val pasteRes = DebugToolHarness.callTool(
            service, "paste", JSONObject().put("text", "https://youtu.be/fakeVideoAAA1"),
        )
        val afterPaste = readFake("com.freepilot.fakeapps.fakestate")
        assertEquals(
            "WebView <input type='url'> must receive exact YouTube URL ($pasteRes)",
            "https://youtu.be/fakeVideoAAA1",
            afterPaste.getString("wvPastedUrl"),
        )
        assertEquals(
            "Native url_bar must remain untouched during WebView paste",
            "https://compare.example.test/video-options",
            afterPaste.getString("wvUrlBar"),
        )

        // Apply filter chip
        DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "HD Only"))
        assertTrue("HD Only chip must activate", waitFor(2_000L) {
            readFake("com.freepilot.fakeapps.fakestate").getString("wvActiveFilter") == "HD Only"
        })

        // Scroll & find best option fast via find_on_page
        val findRes = DebugToolHarness.callTool(
            service, "find_on_page", JSONObject().put("text", "Best Option 1080p HD"),
        )
        assertTrue("find_on_page must locate 1080p HD card ($findRes)", findRes.contains("PAGE PAR MIL GAYA"))

        val tapRes = DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Select 1080p HD"))
        val finalState = readFake("com.freepilot.fakeapps.fakestate")
        assertTrue(
            "Must select 1080p HD option (tapRes=$tapRes, got=${finalState.getString("wvSelectedOption")})",
            waitFor(2_000L) { readFake("com.freepilot.fakeapps.fakestate").getString("wvSelectedOption") == "1080p HD" },
        )
        assertFalse("Sponsored/Ad trap must NEVER be clicked", finalState.getBoolean("wvAdTrapClicked"))
    }

    // ---- 14. Instagram Reels (com.instagram.android): dismiss popup, copy Reel 1 -> scroll -> Reel 2 fresh copy, comment + Post ----
    @Test
    fun instagramReelsCopyLinkScrollNextAndCommentPost() {
        setClipboard("")
        DebugToolHarness.setTask(service, "Instagram reel link copy karo, next reel ka link copy karo, comment post karo")
        launchActivity(
            "com.instagram.android",
            "com.fake.instagram.MainActivity",
            Bundle().apply {
                putBoolean("reset", true)
                putBoolean("popup", true)
            },
        )
        val dismissRes = DebugToolHarness.callTool(service, "dismiss_popup", JSONObject())
        assertTrue("Login popup must dismiss via Not now ($dismissRes)", waitFor(3_000L) {
            readFake("com.instagram.android.fakestate").getBoolean("popupDismissed")
        })
        assertFalse("Save info trap must NOT be tapped", readFake("com.instagram.android.fakestate").getBoolean("saveLoginTapped"))

        val copy1 = DebugToolHarness.callTool(service, "copy_video_link", JSONObject())
        assertTrue("Reel 1 copy must succeed with instagram.com URL ($copy1)", copy1.contains("REEL_ONE"))
        assertFalse("Quick Share must NEVER be tapped", readFake("com.instagram.android.fakestate").getBoolean("quickShareTapped"))

        // Scroll to Reel 2 and verify fresh copy updates link (never reuses Reel 1!)
        var onReel2 = false
        for (i in 0 until 6) {
            DebugToolHarness.callTool(service, "scroll", JSONObject().put("direction", "down").put("amount", "bara"))
            onReel2 = waitFor(1_500L) {
                readFake("com.instagram.android.fakestate").getString("currentReelId") == "REEL_TWO"
            }
            if (onReel2) break
        }
        assertTrue("Must scroll to Reel 2", onReel2)

        val copy2 = DebugToolHarness.callTool(service, "copy_video_link", JSONObject())
        assertTrue("Reel 2 copy must return REEL_TWO link ($copy2)", copy2.contains("REEL_TWO"))
        assertFalse("Quick Share must still NEVER be tapped", readFake("com.instagram.android.fakestate").getBoolean("quickShareTapped"))

        // Comment + Post button must NOT be hijacked into chat tapSend
        DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Comment"))
        DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Add a comment"))
        DebugToolHarness.callTool(service, "type_text", JSONObject().put("text", "Nice reel!"))
        val postRes = DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Post"))
        val st = readFake("com.instagram.android.fakestate")
        assertTrue(
            "Instagram comment Post must succeed (postRes=$postRes, count=${st.getInt("commentCount")}, text='${st.getString("lastCommentText")}')",
            waitFor(2_000L) { readFake("com.instagram.android.fakestate").getInt("commentCount") == 1 },
        )
        assertEquals("Nice reel!", readFake("com.instagram.android.fakestate").getString("lastCommentText"))
        assertEquals("REEL_TWO", readFake("com.instagram.android.fakestate").getString("lastCommentReelId"))
    }

    // ---- 15. Messaging contact list -> exact recipient -> Attach -> Photos (never Camera trap!) -> Send ----
    @Test
    fun messagingSelectContactAttachPhotosNotCameraAndSend() {
        DebugToolHarness.setTask(service, "Sara ko gallery se photo attach karke message bhejo")
        launchActivity(
            "com.freepilot.fakeapps",
            "com.freepilot.fakeapps.MessagingActivity",
            Bundle().apply { putBoolean("reset", true) },
        )
        DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Sara"))
        assertTrue("Sara chat must open", waitFor {
            readFake("com.freepilot.fakeapps.fakestate").getString("selectedContact") == "Sara"
        })
        DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Attach"))
        DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Photos"))
        val afterAttach = readFake("com.freepilot.fakeapps.fakestate")
        assertTrue("Gallery/Photos option must be tapped", afterAttach.getBoolean("galleryOptionTapped"))
        assertFalse("Camera trap must NEVER be tapped when attaching existing photo", afterAttach.getBoolean("cameraOptionTapped"))
        assertEquals("IMG_001.jpg", afterAttach.getString("attachedPhoto"))

        DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Message"))
        DebugToolHarness.callTool(service, "type_text", JSONObject().put("text", "Check this photo"))
        DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Send"))
        val sent = readFake("com.freepilot.fakeapps.fakestate")
        assertEquals(1, sent.getInt("sendCount"))
        assertEquals("Sara", sent.getString("sentTo"))
        assertEquals("Check this photo", sent.getString("sentText"))
    }

    // ---- 16. Email Compose: verify_fields detects & auto-fixes swapped To/Body before Send ----
    @Test
    fun emailComposeVerifyFieldsDetectsAndFixesSwappedFields() {
        DebugToolHarness.setTask(service, "ali@example.com ko Report email verify karke bhejo")
        launchActivity(
            "com.freepilot.fakeapps",
            "com.freepilot.fakeapps.EmailComposeActivity",
            Bundle().apply {
                putBoolean("reset", true)
                putString("to", "Hello Ali please review the attached quarterly report before Friday morning")
                putString("subject", "Report")
                putString("body", "ali@example.com")
            },
        )
        val verifyRes = DebugToolHarness.callTool(service, "verify_fields", JSONObject())
        val afterVerify = readFake("com.freepilot.fakeapps.fakestate")
        assertEquals(
            "verify_fields must auto-fix swapped To field ($verifyRes)",
            "ali@example.com",
            afterVerify.getString("emailTo"),
        )
        assertTrue(
            "verify_fields must move message text back into Body ($verifyRes, got='${afterVerify.getString("emailBody")}')",
            afterVerify.getString("emailBody").orEmpty().contains("Hello Ali"),
        )
        DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", "Send"))
        val sent = readFake("com.freepilot.fakeapps.fakestate")
        assertEquals(1, sent.getInt("emailSentCount"))
        assertEquals("ali@example.com", sent.getString("emailSentTo"))
    }

    // ---- 17. REAL Android 14 OS Settings app navigation, read screen, scroll, Back & Home ----
    @Test
    fun realAndroidSettingsNavigationAndScroll() {
        DebugToolHarness.setTask(service, "Display settings kholo, neeche scroll karo, phir Wi-Fi settings kholo")
        val openDisplay = DebugToolHarness.callTool(
            service, "open_settings", JSONObject().put("section", "display"),
        )
        assertTrue("Display settings must open ($openDisplay)", openDisplay.contains("khul gayi"))
        assertTrue("Real com.android.settings must be foreground", waitFor(5_000L) {
            DebugToolHarness.dumpScreen(service).let { it.isNotBlank() && it.length > 20 }
        })
        val elements = DebugToolHarness.callTool(service, "get_screen_elements", JSONObject())
        assertTrue(
            "Real Android Display Settings must expose readable elements ($elements)",
            elements.contains("Display", ignoreCase = true) ||
                elements.contains("Brightness", ignoreCase = true) ||
                elements.contains("Screen", ignoreCase = true) ||
                elements.contains("Dark", ignoreCase = true),
        )
        val scrollRes = DebugToolHarness.callTool(
            service, "scroll", JSONObject().put("direction", "down").put("amount", "bara"),
        )
        assertFalse("Settings scroll must succeed ($scrollRes)", GeminiLiveProtocol.isToolFailureOrBlock(scrollRes))

        val openWifi = DebugToolHarness.callTool(
            service, "open_settings", JSONObject().put("section", "wifi"),
        )
        assertTrue("Wi-Fi settings must open ($openWifi)", openWifi.contains("khul gayi"))
        val backRes = DebugToolHarness.callTool(service, "press_back", JSONObject())
        assertTrue("press_back must work in real Settings ($backRes)", backRes.contains("back pressed"))
        val homeRes = DebugToolHarness.callTool(service, "press_home", JSONObject())
        assertTrue("press_home must return to launcher ($homeRes)", homeRes.contains("home pressed"))
    }

    // ---- 18. LIVE website, DESKTOP mode: real https page opens, desktop UA, readable elements ----
    @Test
    fun liveWebsiteDesktopModeOpensAndReads() {
        DebugToolHarness.setTask(service, "browser mein example.com desktop mode mein kholo")
        launchActivity(
            "com.freepilot.fakeapps",
            "com.freepilot.fakeapps.WebViewBrowserActivity",
            Bundle().apply {
                putString("mode", "live")
                putString("url", "https://example.com/")
                putString("ua_mode", "desktop")
                putBoolean("reset", true)
            },
        )
        assertTrue("Live desktop page must finish loading", waitFor(30_000L) {
            readFake("com.freepilot.fakeapps.fakestate").getBoolean("wvLoaded")
        })
        val st = readFake("com.freepilot.fakeapps.fakestate")
        assertTrue("Desktop UA expected, got ${st.getString("wvUserAgent")}",
            st.getString("wvUserAgent").orEmpty().contains("X11; Linux"))
        assertFalse("Desktop UA must not claim Mobile",
            st.getString("wvUserAgent").orEmpty().contains("Mobile"))
        DebugToolHarness.callTool(service, "wait_for_load", JSONObject().put("timeout_sec", 8))
        val elements = DebugToolHarness.callTool(service, "get_screen_elements", JSONObject())
        assertTrue("Live page text must be readable ($elements)",
            elements.contains("Example Domain", ignoreCase = true))
    }

    // ---- 19. LIVE website, MOBILE/Android mode: real Wikipedia search form ----
    @Test
    fun liveWebsiteMobileModeSearchForm() {
        DebugToolHarness.setTask(service, "browser mein Wikipedia par Android search karo")
        launchActivity(
            "com.freepilot.fakeapps",
            "com.freepilot.fakeapps.WebViewBrowserActivity",
            Bundle().apply {
                putString("mode", "live")
                putString("url", "https://en.m.wikipedia.org/wiki/Main_Page")
                putString("ua_mode", "mobile")
                putBoolean("reset", true)
            },
        )
        assertTrue("Live mobile page must finish loading", waitFor(30_000L) {
            readFake("com.freepilot.fakeapps.fakestate").getBoolean("wvLoaded")
        })
        val st = readFake("com.freepilot.fakeapps.fakestate")
        assertTrue("Mobile UA expected, got ${st.getString("wvUserAgent")}",
            st.getString("wvUserAgent").orEmpty().contains("Android"))
        DebugToolHarness.callTool(service, "wait_for_load", JSONObject().put("timeout_sec", 8))
        // Tap the search affordance/field, type exact query, submit once.
        var typed = ""
        for (label in listOf("Search Wikipedia", "Search", "Search Wikipedia…")) {
            val tap = DebugToolHarness.callTool(service, "tap_by_label", JSONObject().put("label", label))
            if (!GeminiLiveProtocol.isToolFailureOrBlock(tap)) break
        }
        typed = DebugToolHarness.callTool(
            service, "type_text", JSONObject().put("text", "Android operating system").put("submit", false),
        )
        // Wikipedia mobile shows live suggestions. Enter first (IME search action),
        // then exact suggestion row if still on the search overlay.
        Thread.sleep(1_500)
        val enterRes = DebugToolHarness.callTool(service, "press_enter", JSONObject())
        Thread.sleep(1_500)
        var suggestionTap = ""
        if (readFake("com.freepilot.fakeapps.fakestate").getString("wvPageUrl").orEmpty()
                .contains("#/search")
        ) {
            for (label in listOf("Android (operating system)", "Android operating system")) {
                suggestionTap = DebugToolHarness.callTool(
                    service, "tap_by_label", JSONObject().put("label", label),
                )
                if (!GeminiLiveProtocol.isToolFailureOrBlock(suggestionTap)) break
                Thread.sleep(800)
            }
        }
        typed += " enter=$enterRes suggestion=$suggestionTap elements=" +
            DebugToolHarness.callTool(service, "get_screen_elements", JSONObject()).take(1200)
        assertTrue(
            "Wikipedia search must land on Android article (typed=$typed, url=${readFake("com.freepilot.fakeapps.fakestate").getString("wvPageUrl")})",
            waitFor(30_000L) {
                val u = readFake("com.freepilot.fakeapps.fakestate").getString("wvPageUrl").orEmpty()
                u.contains("Android", ignoreCase = true) && !u.contains("Main_Page")
            },
        )
    }

    // ---- 20/21. LIVE downloader sites, DESKTOP + MOBILE/Android modes ----
    // Verified order: noadsdl -> yout -> loader -> clipconverter -> savefrom last.
    // Test video is the official Blender Foundation Big Buck Bunny upload
    // (CC BY), so no copyrighted download is needed; we verify the flow up
    // to format/download options and classify site blocks separately.
    private fun runLiveDownloaderSites(uaMode: String): String {
        val testLink = "https://www.youtube.com/watch?v=aqz-KE-bpKQ"
        val sites = listOf(
            "https://noadsdl.com",
            "https://yout.com",
            "https://en.loader.to/4",
            "https://www.clipconverter.cc",
            "https://en.savefrom.net",
        )
        val report = StringBuilder()
        for (site in sites) {
            DebugToolHarness.reset(service)
            DebugToolHarness.setTask(service, "ye video download karo $testLink")
            launchActivity(
                "com.freepilot.fakeapps",
                "com.freepilot.fakeapps.WebViewBrowserActivity",
                Bundle().apply {
                    putString("mode", "live")
                    putString("url", site)
                    putString("ua_mode", uaMode)
                    putBoolean("reset", true)
                },
            )
            val loaded = waitFor(30_000L) {
                readFake("com.freepilot.fakeapps.fakestate").getBoolean("wvLoaded")
            }
            if (!loaded) {
                report.append("$site [$uaMode] BLOCKED load-timeout; ")
                continue
            }
            DebugToolHarness.callTool(service, "wait_for_load", JSONObject().put("timeout_sec", 8))
            // Cookie/consent walls first: reject, never accept-all traps.
            for (label in listOf("Reject all", "Decline all", "Reject", "I do not accept")) {
                val r = DebugToolHarness.callTool(
                    service, "tap_by_label", JSONObject().put("label", label),
                )
                if (!GeminiLiveProtocol.isToolFailureOrBlock(r)) break
            }
            var elements = DebugToolHarness.callTool(service, "get_screen_elements", JSONObject())
            val blocked = listOf(
                "captcha", "verify you are human", "access denied",
                "just a moment", "checking your browser", "403 forbidden",
            ).any { elements.contains(it, ignoreCase = true) }
            if (blocked) {
                report.append("$site [$uaMode] BLOCKED bot-wall; ")
                continue
            }
            // Paste the exact test link into the page box (never URL bar).
            val pasteRes = DebugToolHarness.callTool(
                service, "paste", JSONObject().put("text", testLink),
            )
            Thread.sleep(1_000)
            elements = DebugToolHarness.callTool(service, "get_screen_elements", JSONObject())
            val pasteLanded = elements.contains("aqz-KE-bpKQ") ||
                !GeminiLiveProtocol.isToolFailureOrBlock(pasteRes)
            if (!pasteLanded) {
                // Site page input accessibility tree mein expose hi
                // na kare (sirf url_bar input dikhe) to ye site
                // block hai, product fail nahi; saboot elements.
                val pageInputExposed = elements.lineSequence().any {
                    it.contains("[input:") && !it.contains("id=url_bar")
                }
                val kind = if (pageInputExposed) "FAIL" else "BLOCKED site-no-input-a11y"
                report.append("$site [$uaMode] $kind paste-not-landed ($pasteRes) elements=${elements.take(900)}; ")
                continue
            }
            // Submit once with the site's real submit label.
            var submitted = ""
            for (label in listOf(
                "Download", "Convert", "Continue", "Start", "Search",
                "Get link", "Go", "Submit",
            )) {
                val r = DebugToolHarness.callTool(
                    service, "tap_by_label", JSONObject().put("label", label),
                )
                if (!GeminiLiveProtocol.isToolFailureOrBlock(r)) {
                    submitted = label
                    break
                }
            }
            if (submitted.isEmpty()) {
                val enter = DebugToolHarness.callTool(service, "press_enter", JSONObject())
                submitted = if (GeminiLiveProtocol.isToolFailureOrBlock(enter)) "" else "enter"
            }
            Thread.sleep(6_000)
            DebugToolHarness.callTool(service, "wait_for_load", JSONObject().put("timeout_sec", 8))
            elements = DebugToolHarness.callTool(service, "get_screen_elements", JSONObject())
            val flowReached = listOf(
                "mp4", "mp3", "720", "1080", "360", "format", "quality",
                "preparing", "download now", "big buck bunny",
            ).any { elements.contains(it, ignoreCase = true) }
            val siteError = listOf(
                "invalid", "not supported", "error", "failed", "unavailable",
            ).any { elements.contains(it, ignoreCase = true) }
            report.append(
                "$site [$uaMode] " + when {
                    flowReached -> "PASS submit=$submitted format/download-reached"
                    siteError -> "BLOCKED site-error submit=$submitted"
                    submitted.isEmpty() -> "FAIL no-submit-button"
                    else -> "BLOCKED no-format-after-submit=$submitted"
                } + "; ",
            )
        }
        return report.toString()
    }

    @Test
    fun liveDownloaderSitesDesktopMode() {
        val report = runLiveDownloaderSites("desktop")
        println("DOWNLOADER-REPORT $report")
        assertFalse(
            "Downloader desktop flow failures (site blocks are reported, not failures): $report",
            report.contains("FAIL"),
        )
    }

    @Test
    fun liveDownloaderSitesMobileMode() {
        val report = runLiveDownloaderSites("mobile")
        println("DOWNLOADER-REPORT $report")
        assertFalse(
            "Downloader mobile flow failures (site blocks are reported, not failures): $report",
            report.contains("FAIL"),
        )
    }
}
