package com.mobilerun.portal.geminilive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveWorkflowEngineTest {

    @Test
    fun parsesYouTubePlayAndSearchInEnglishAndRomanUrdu() {
        val playEn = LiveWorkflowEngine.planFor("Play Kesariya on YouTube")
        assertNotNull(playEn)
        assertEquals(LiveWorkflowEngine.WorkflowKind.YOUTUBE_PLAY, playEn!!.kind)
        assertEquals("Kesariya", playEn.target)
        assertEquals(listOf("open_youtube", "search_youtube", "play_result"), playEn.steps.map { it.id })

        val playUr = LiveWorkflowEngine.planFor("YouTube kholo aur Dil Ibadat chalao")
        assertNotNull(playUr)
        assertEquals(LiveWorkflowEngine.WorkflowKind.YOUTUBE_PLAY, playUr!!.kind)
        assertEquals("Dil Ibadat", playUr.target)

        val searchOnly = LiveWorkflowEngine.planFor("Search lofi beats on YouTube")
        assertNotNull(searchOnly)
        assertEquals(LiveWorkflowEngine.WorkflowKind.YOUTUBE_SEARCH, searchOnly!!.kind)
        assertEquals("lofi beats", searchOnly.target)
        assertEquals(listOf("open_youtube", "search_youtube"), searchOnly.steps.map { it.id })
    }

    @Test
    fun parsesDeviceControlsQuickTilesAndApps() {
        val torch = LiveWorkflowEngine.planFor("turn on flashlight")
        assertEquals(LiveWorkflowEngine.WorkflowKind.FLASHLIGHT, torch?.kind)
        assertEquals(true, torch?.flag)

        val torchOff = LiveWorkflowEngine.planFor("torch band karo")
        assertEquals(LiveWorkflowEngine.WorkflowKind.FLASHLIGHT, torchOff?.kind)
        assertEquals(false, torchOff?.flag)

        val dataOn = LiveWorkflowEngine.planFor("mobile data on karo")
        assertEquals(LiveWorkflowEngine.WorkflowKind.QUICK_TILE, dataOn?.kind)
        assertEquals("mobile_data", dataOn?.target)
        assertEquals(true, dataOn?.flag)

        val btOff = LiveWorkflowEngine.planFor("turn off bluetooth")
        assertEquals(LiveWorkflowEngine.WorkflowKind.QUICK_TILE, btOff?.kind)
        assertEquals("bluetooth", btOff?.target)
        assertEquals(false, btOff?.flag)

        val vol = LiveWorkflowEngine.planFor("volume up")
        assertEquals(LiveWorkflowEngine.WorkflowKind.VOLUME, vol?.kind)
        assertEquals("up", vol?.target)

        val bright = LiveWorkflowEngine.planFor("set brightness to 75%")
        assertEquals(LiveWorkflowEngine.WorkflowKind.BRIGHTNESS, bright?.kind)
        assertEquals(75, bright?.number)

        val timer = LiveWorkflowEngine.planFor("set timer for 5 minutes")
        assertEquals(LiveWorkflowEngine.WorkflowKind.TIMER, timer?.kind)
        assertEquals(300, timer?.number)

        val alarm = LiveWorkflowEngine.planFor("set alarm for 7:30 am")
        assertEquals(LiveWorkflowEngine.WorkflowKind.ALARM, alarm?.kind)
        assertEquals("7:30", alarm?.target)

        val calc = LiveWorkflowEngine.planFor("calculate 25 * 4")
        assertEquals(LiveWorkflowEngine.WorkflowKind.CALCULATE, calc?.kind)
        assertEquals("25*4", calc?.target)

        val settings = LiveWorkflowEngine.planFor("open wifi settings")
        assertEquals(LiveWorkflowEngine.WorkflowKind.SETTINGS, settings?.kind)
        assertEquals("wifi", settings?.target)

        val url = LiveWorkflowEngine.planFor("open https://example.com")
        assertEquals(LiveWorkflowEngine.WorkflowKind.OPEN_URL, url?.kind)
        assertEquals("https://example.com", url?.target)

        val app = LiveWorkflowEngine.planFor("open Instagram")
        assertEquals(LiveWorkflowEngine.WorkflowKind.OPEN_APP, app?.kind)
        assertEquals("Instagram", app?.target)
    }

    @Test
    fun parsesWhatsAppSendAndCameraAndDownload() {
        val waEn = LiveWorkflowEngine.planFor("send hello bro to Ali on WhatsApp")
        assertEquals(LiveWorkflowEngine.WorkflowKind.SEND_MESSAGE, waEn?.kind)
        assertEquals("Ali", waEn?.target)
        assertEquals("hello bro", waEn?.secondary)

        val waUr = LiveWorkflowEngine.planFor("WhatsApp par Sara ko salam bhejo")
        assertEquals(LiveWorkflowEngine.WorkflowKind.SEND_MESSAGE, waUr?.kind)
        assertEquals("Sara", waUr?.target)
        assertEquals("salam", waUr?.secondary)

        val selfie = LiveWorkflowEngine.planFor("take a selfie")
        assertEquals(LiveWorkflowEngine.WorkflowKind.CAMERA_PHOTO, selfie?.kind)
        assertEquals(true, selfie?.flag)
        assertEquals(listOf("open_camera", "flip_camera", "take_photo"), selfie?.steps?.map { it.id })

        val dl = LiveWorkflowEngine.planFor("download this video as mp3")
        assertEquals(LiveWorkflowEngine.WorkflowKind.VIDEO_DOWNLOAD, dl?.kind)
        assertEquals("mp3", dl?.target)

        val copy = LiveWorkflowEngine.planFor("copy video link")
        assertEquals(LiveWorkflowEngine.WorkflowKind.COPY_LINK, copy?.kind)
    }

    @Test
    fun ignoresPureQuestionsStopCorrectionsAndAiEditTasks() {
        assertNull(LiveWorkflowEngine.planFor("how do I play music on YouTube?"))
        assertNull(LiveWorkflowEngine.planFor("stop"))
        assertNull(LiveWorkflowEngine.planFor("nahi galat kar rahe ho"))
        assertNull(LiveWorkflowEngine.planFor("take a selfie and edit it in Gemini with new hairstyle"))
    }

    @Test
    fun executorHandlesRetryVerificationFallbackAndCancellation() {
        val plan = LiveWorkflowEngine.planFor("Play Kesariya on YouTube")!!
        val progress = mutableListOf<String>()
        var searchAttempts = 0
        val ok = LiveWorkflowEngine.execute(
            plan = plan,
            isCancelled = { false },
            onProgress = { progress += it },
            runStep = { step, _ ->
                if (step.id == "search_youtube") {
                    searchAttempts++
                    if (searchAttempts == 1) {
                        LiveWorkflowEngine.WorkflowStepResult(LiveWorkflowEngine.StepOutcome.NEEDS_RETRY, "retry once")
                    } else {
                        LiveWorkflowEngine.WorkflowStepResult(LiveWorkflowEngine.StepOutcome.VERIFIED, "searched")
                    }
                } else {
                    LiveWorkflowEngine.WorkflowStepResult(LiveWorkflowEngine.StepOutcome.VERIFIED, "ok")
                }
            },
        )
        assertTrue(ok.completed)
        assertFalse(ok.needsModelFallback)
        assertEquals(2, searchAttempts)
        assertEquals(3, progress.size)
        assertTrue(ok.steps.all { it.status == LiveWorkflowEngine.StepStatus.VERIFIED })

        val fallback = LiveWorkflowEngine.execute(
            plan = plan,
            isCancelled = { false },
            onProgress = {},
            runStep = { step, _ ->
                if (step.id == "play_result") {
                    LiveWorkflowEngine.WorkflowStepResult(LiveWorkflowEngine.StepOutcome.NEEDS_MODEL_FALLBACK, "no matching video")
                } else {
                    LiveWorkflowEngine.WorkflowStepResult(LiveWorkflowEngine.StepOutcome.VERIFIED, "ok")
                }
            },
        )
        assertFalse(fallback.completed)
        assertTrue(fallback.needsModelFallback)
        assertTrue(fallback.summary.contains("DO NOT REPEAT"))
        assertTrue(fallback.summary.contains("Opening YouTube"))

        val cancelled = LiveWorkflowEngine.execute(
            plan = plan,
            isCancelled = { true },
            onProgress = {},
            runStep = { _, _ -> LiveWorkflowEngine.WorkflowStepResult(LiveWorkflowEngine.StepOutcome.VERIFIED, "ok") },
        )
        assertTrue(cancelled.cancelled)
        assertFalse(cancelled.completed)
    }

    @Test
    fun workflowTrackerDeduplicatesActiveAndRecentlyCompletedPlans() {
        val tracker = LiveWorkflowEngine.WorkflowTracker()
        val plan = LiveWorkflowEngine.planFor("open YouTube")!!
        assertTrue(tracker.begin(plan, 1_000L))
        assertTrue(tracker.isRunning())
        assertFalse(tracker.begin(plan, 2_000L))
        tracker.updateStep("Verifying")
        assertEquals("Verifying", tracker.snapshot().currentStepLabel)
        tracker.finish("Opened YouTube", 3_000L, completed = true)
        assertFalse(tracker.isRunning())
        assertFalse(tracker.begin(plan, 4_500L)) // cooldown dedupe
        assertTrue(tracker.begin(plan, 8_000L)) // allowed later
    }

    @Test
    fun resolveLabelStripsSemanticTagsAndFailureClassifierHandlesNewStates() {
        val els = listOf(
            GeminiLiveProtocol.ElementSummary(
                index = 1, label = "[icon:search] Search", className = "android.widget.Button",
                editable = false, scrollable = false, rect = GeminiLiveProtocol.IntRect(10, 10, 100, 100), clickable = true,
            ),
            GeminiLiveProtocol.ElementSummary(
                index = 2, label = "Copy\nlink", className = "android.widget.Button",
                editable = false, scrollable = false, rect = GeminiLiveProtocol.IntRect(10, 120, 140, 200), clickable = true,
            ),
        )
        assertEquals(1, GeminiLiveProtocol.resolveLabel("Search", els)?.index)
        assertEquals(1, GeminiLiveProtocol.resolveLabel("[icon:search] Search", els)?.index)
        assertEquals(2, GeminiLiveProtocol.resolveLabel("Copy link", els)?.index)

        assertFalse(GeminiLiveProtocol.isToolFailureOrBlock("AUTO-REDIRECT OK: PLAY HO GAYA VERIFY"))
        assertFalse(GeminiLiveProtocol.isToolFailureOrBlock("WORKFLOW OK: Playing Kesariya"))
        assertFalse(GeminiLiveProtocol.isToolFailureOrBlock("QUICK TILE VERIFY: mobile_data ab ON hai"))
        assertTrue(GeminiLiveProtocol.isToolFailureOrBlock("DOWNLOAD LOCK: active progress"))
        assertTrue(GeminiLiveProtocol.isToolFailureOrBlock("FINAL SEARCH BAR GUARD: blocked"))
        assertTrue(GeminiLiveProtocol.isToolFailureOrBlock("GALAT JAGAH: download Chrome website se karke Gallery mein save hoga"))
        assertTrue(GeminiLiveProtocol.isToolFailureOrBlock("GALAT WEBSITE: wrong downloader"))
        assertTrue(GeminiLiveProtocol.isToolFailureOrBlock("WEBSITE SWITCH ROKA: stay on site"))
        assertTrue(GeminiLiveProtocol.isToolFailureOrBlock("WORKFLOW RUNNING: 'Opening YouTube'"))
        assertTrue(GeminiLiveProtocol.isToolFailureOrBlock("QUICK TILE NAHI MILA: mobile_data"))
    }

    @Test
    fun nonEditableYouTubeSearchBarIsNeverSelectedOrTappedAsSongResult() {
        val nonEditableBar = GeminiLiveProtocol.ElementSummary(
            index = 1,
            label = "dil ibadat",
            className = "android.widget.TextView",
            editable = false,
            scrollable = false,
            viewId = "com.gold.android.youtube:id/toolbar_title",
            rect = GeminiLiveProtocol.IntRect(120, 90, 900, 195),
            clickable = true,
        )
        val bareAutocomplete = GeminiLiveProtocol.ElementSummary(
            index = 2,
            label = "dil ibadat",
            className = "android.widget.TextView",
            editable = false,
            scrollable = false,
            viewId = null,
            rect = GeminiLiveProtocol.IntRect(40, 260, 980, 360),
            clickable = true,
        )
        val realVideo = GeminiLiveProtocol.ElementSummary(
            index = 3,
            label = "Dil Ibadat Kar Raha Hai | KK | Official Video 5:29",
            className = "android.view.ViewGroup",
            editable = false,
            scrollable = false,
            viewId = null,
            rect = GeminiLiveProtocol.IntRect(0, 420, 1080, 960),
            clickable = true,
        )
        val els = listOf(nonEditableBar, bareAutocomplete, realVideo)
        assertTrue(GeminiLiveProtocol.isLikelyQueryDisplayBar(nonEditableBar, "dil ibadat", screenH = 2400))
        assertFalse(GeminiLiveProtocol.isLikelyQueryDisplayBar(realVideo, "dil ibadat", screenH = 2400))
        assertEquals(3, GeminiLiveProtocol.pickPlayResult(els, "play dil ibadat on YouTube", screenH = 2400)?.index)
        assertTrue(
            GeminiLiveProtocol.finalSearchBarTapBlock(
                "play dil ibadat on YouTube",
                nonEditableBar.label,
                nonEditableBar.viewId,
                false,
                nonEditableBar.rect,
                500,
                140,
                els,
                4000L,
                "dil ibadat",
                screenH = 2400,
            ) != null,
        )
        assertEquals(
            null,
            GeminiLiveProtocol.finalSearchBarTapBlock(
                "play dil ibadat on YouTube",
                realVideo.label,
                realVideo.viewId,
                false,
                realVideo.rect,
                500,
                650,
                els,
                4000L,
                "dil ibadat",
                screenH = 2400,
            ),
        )
        assertTrue(
            GeminiLiveProtocol.recentSubmitBarTapBlock(
                "play dil ibadat on YouTube",
                nonEditableBar.label,
                nonEditableBar.viewId,
                false,
                4000L,
                "dil ibadat",
                realVideo,
                targetRect = nonEditableBar.rect,
                screenH = 2400,
            ) != null,
        )
        assertTrue(
            GeminiLiveProtocol.playTapRedirect(
                "play dil ibadat on YouTube",
                nonEditableBar.index,
                nonEditableBar.label,
                nonEditableBar.viewId,
                false,
                els,
                screenH = 2400,
            ) != null,
        )
        assertEquals(
            null,
            GeminiLiveProtocol.playTapRedirect(
                "play dil ibadat on YouTube",
                realVideo.index,
                realVideo.label,
                realVideo.viewId,
                false,
                els,
                screenH = 2400,
            ),
        )
    }

    @Test
    fun youtubeOfflineDownloadBlockedAndGalleryPhrasingTriggersWorkflow() {
        assertTrue(
            GeminiLiveProtocol.commandPlaceViolation(
                "download this video", "com.google.android.youtube", "Download",
            ) != null,
        )
        assertTrue(
            GeminiLiveProtocol.commandPlaceViolation(
                "save to gallery", "com.google.android.youtube", "", "com.google.android.youtube:id/download_button",
            ) != null,
        )
        assertTrue(
            GeminiLiveProtocol.commandPlaceViolation(
                "download as mp3", "com.gold.android.youtube", "Save offline",
            ) != null,
        )
        assertEquals(
            null,
            GeminiLiveProtocol.commandPlaceViolation(
                "save this video offline on YouTube", "com.google.android.youtube", "Download",
            ),
        )
        assertEquals(LiveWorkflowEngine.WorkflowKind.VIDEO_DOWNLOAD, LiveWorkflowEngine.planFor("save this video to gallery")?.kind)
        assertEquals(LiveWorkflowEngine.WorkflowKind.VIDEO_DOWNLOAD, LiveWorkflowEngine.planFor("download from YouTube in Chrome")?.kind)
        assertEquals("mp3", LiveWorkflowEngine.planFor("download this video as mp3")?.target)
        assertEquals(null, LiveWorkflowEngine.planFor("offline save this video on YouTube"))
    }
}
