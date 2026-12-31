package com.mobilerun.portal.geminilive

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiLiveProtocolTest {

    @Test
    fun setupMessageContainsModelToolsAndAudio() {
        val root = JSONObject(GeminiLiveProtocol.setupMessage("gemini-live-1", true))
        val setup = root.getJSONObject("setup")
        assertEquals("models/gemini-live-1", setup.getString("model"))
        // Silent default bhi AUDIO transport (live-1 TEXT timeout),
        // awaz local mute + silent instruction.
        assertEquals(
            "AUDIO",
            setup.getJSONObject("generationConfig")
                .getJSONArray("responseModalities").getString(0),
        )
        val decls = setup.getJSONArray("tools").getJSONObject(0)
            .getJSONArray("functionDeclarations")
        val names = (0 until decls.length()).map { decls.getJSONObject(it).getString("name") }
        assertTrue(names.containsAll(listOf("tap_element", "type_text", "tap_send", "press_enter", "ime_action", "done", "open_app")))
        assertTrue(setup.has("contextWindowCompression"))
        assertTrue(setup.has("sessionResumption"))
    }

    @Test
    fun setupWithoutCompressionOmitsFields() {
        val setup = JSONObject(GeminiLiveProtocol.setupMessage("models/x", false))
            .getJSONObject("setup")
        assertEquals("models/x", setup.getString("model"))
        assertFalse(setup.has("contextWindowCompression"))
    }

    @Test
    fun realtimeMessagesShape() {
        val audio = JSONObject(GeminiLiveProtocol.realtimeAudio("AAAA"))
            .getJSONObject("realtimeInput").getJSONObject("audio")
        assertEquals("audio/pcm;rate=16000", audio.getString("mimeType"))
        val video = JSONObject(GeminiLiveProtocol.realtimeVideo("BBBB"))
            .getJSONObject("realtimeInput").getJSONObject("video")
        assertEquals("image/jpeg", video.getString("mimeType"))
    }

    @Test
    fun parseToolCallsAndResponse() {
        val root = JSONObject(
            """{"toolCall":{"functionCalls":[{"id":"1","name":"tap_element","args":{"index":5}}]}}""",
        )
        val calls = GeminiLiveProtocol.parseToolCalls(root)
        assertEquals(1, calls.size)
        assertEquals("tap_element", calls[0].name)
        assertEquals(5, calls[0].args.getInt("index"))
        val resp = JSONObject(GeminiLiveProtocol.toolResponse("1", "tap_element", "tapped"))
        val fr = resp.getJSONObject("toolResponse")
            .getJSONArray("functionResponses").getJSONObject(0)
        assertEquals("tapped", fr.getJSONObject("response").getString("result"))
    }

    @Test
    fun formatElementsCompact() {
        val text = GeminiLiveProtocol.formatElements(
            listOf(
                GeminiLiveProtocol.ElementSummary(1, "Search", "android.widget.EditText", true, false),
                GeminiLiveProtocol.ElementSummary(2, "Send", "android.widget.Button", false, false),
            ),
        )
        assertTrue(text.contains("1: Search [input:SEARCH]"))
        assertTrue(text.contains("2: Send"))
    }

    @Test
    fun semanticRendererResolveLabelAndVisionOnDemand() {
        val els = listOf(
            GeminiLiveProtocol.ElementSummary(1, "Download Now", "android.widget.Button", false, false, clickable = true),
            GeminiLiveProtocol.ElementSummary(2, "Open the home page", "android.widget.Button", false, false, clickable = true),
            GeminiLiveProtocol.ElementSummary(3, "Send", "android.widget.Button", false, false, clickable = true, enabled = false),
        )
        assertEquals(1, GeminiLiveProtocol.resolveLabel("Download Now", els)?.index)
        assertEquals(1, GeminiLiveProtocol.resolveLabel("download", els)?.index)
        assertEquals(null, GeminiLiveProtocol.resolveLabel("open quiz option", els)?.index)
        assertEquals(null, GeminiLiveProtocol.resolveLabel("Send", els)?.index)
        val auto = GeminiLiveProtocol.FrameMode.AUTO
        // Rich tree: no frame stream on change; sparse tree: frame.
        assertFalse(GeminiLiveProtocol.shouldSendVisionFrame(auto, true, 500, false, false, true, 40, false))
        assertTrue(GeminiLiveProtocol.shouldSendVisionFrame(auto, true, 500, false, false, true, 5, false))
        assertTrue(GeminiLiveProtocol.shouldSendVisionFrame(auto, true, 500, false, true, true, 40, false))
        assertTrue(GeminiLiveProtocol.formatElements(els).contains("tap_by_label"))
    }

    @Test
    fun formatElementsCapsAt40AndTruncatesLabels() {
        val many = (1..60).map {
            GeminiLiveProtocol.ElementSummary(
                it, "Label number $it with a very long text here and even more words after that",
                "android.widget.Button", false, false,
            )
        }
        val text = GeminiLiveProtocol.formatElements(many)
        assertTrue(text.contains("...and 20 more"))
        assertFalse(text.contains("41:"))
        // Label truncated to 48 chars (1.1.0: poora label zyada).
        assertFalse(text.contains("even more words"))
    }

    @Test
    fun safetyKeywords() {
        // Send is direct per Zohaib: no confirmation gate.
        assertFalse(GeminiLiveProtocol.needsConfirmation("Send"))
        assertFalse(GeminiLiveProtocol.needsConfirmation("Bhej do"))
        assertTrue(GeminiLiveProtocol.needsConfirmation("Pay now"))
        assertTrue(GeminiLiveProtocol.needsConfirmation("Place order"))
        assertTrue(GeminiLiveProtocol.needsConfirmation("Delete account"))
        assertFalse(GeminiLiveProtocol.needsConfirmation("Sender name"))
        assertFalse(GeminiLiveProtocol.needsConfirmation("Search"))
        assertFalse(GeminiLiveProtocol.needsConfirmation(null))
    }

    @Test
    fun scaleRectToFrame() {
        val r = GeminiLiveProtocol.scaleRect(
            GeminiLiveProtocol.IntRect(108, 240, 540, 480), 1080, 2400, 768, 1706,
        )
        assertEquals(76, r.left)
        assertEquals(170, r.top)
        assertEquals(384, r.right)
        assertEquals(341, r.bottom)
        // Full-screen rect maps to full frame, clamped.
        val full = GeminiLiveProtocol.scaleRect(
            GeminiLiveProtocol.IntRect(0, 0, 1080, 2400), 1080, 2400, 768, 1706,
        )
        assertEquals(GeminiLiveProtocol.IntRect(0, 0, 768, 1706), full)
    }

    @Test
    fun checkIndexStaleDetection() {
        val rect = GeminiLiveProtocol.IntRect(0, 100, 500, 200)
        assertEquals(
            GeminiLiveProtocol.IndexCheck.OK,
            GeminiLiveProtocol.checkIndex("Search", rect, "Search", rect),
        )
        assertEquals(
            GeminiLiveProtocol.IndexCheck.OK,
            GeminiLiveProtocol.checkIndex(null, null, "Search", rect),
        )
        assertEquals(
            GeminiLiveProtocol.IndexCheck.LABEL_CHANGED_SAME_PLACE,
            GeminiLiveProtocol.checkIndex(
                "Search", rect, "Lofi music",
                GeminiLiveProtocol.IntRect(10, 110, 490, 210),
            ),
        )
        assertEquals(
            GeminiLiveProtocol.IndexCheck.STALE,
            GeminiLiveProtocol.checkIndex(
                "Search", rect, "Settings",
                GeminiLiveProtocol.IntRect(0, 1800, 500, 1900),
            ),
        )
    }

    @Test
    fun retryDecision() {
        // Node click claimed success, nothing changed, element still there: retry.
        assertTrue(GeminiLiveProtocol.shouldRetryWithGesture(true, false, true))
        // Screen changed: tap worked.
        assertFalse(GeminiLiveProtocol.shouldRetryWithGesture(true, true, true))
        // Element gone: tap worked (navigated away).
        assertFalse(GeminiLiveProtocol.shouldRetryWithGesture(true, false, false))
        // Completed gesture, no visual change: do not double-tap.
        assertFalse(GeminiLiveProtocol.shouldRetryWithGesture(false, false, true))
    }

    @Test
    fun relativeToPixelClamps() {
        assertEquals(0, GeminiLiveProtocol.relativeToPixel(0, 1080))
        assertEquals(540, GeminiLiveProtocol.relativeToPixel(500, 1080))
        assertEquals(1079, GeminiLiveProtocol.relativeToPixel(1000, 1080))
        assertEquals(1079, GeminiLiveProtocol.relativeToPixel(5000, 1080))
    }

    @Test
    fun setupHasVadConfigAndCanOmit() {
        val setup = JSONObject(GeminiLiveProtocol.setupMessage("gemini-live-1", true))
            .getJSONObject("setup")
        val aad = setup.getJSONObject("realtimeInputConfig")
            .getJSONObject("automaticActivityDetection")
        assertEquals("START_SENSITIVITY_HIGH", aad.getString("startOfSpeechSensitivity"))
        assertEquals(600, aad.getInt("silenceDurationMs"))
        assertEquals(500, aad.getInt("prefixPaddingMs"))
        val bare = JSONObject(
            GeminiLiveProtocol.setupMessage("gemini-live-1", false, null, false),
        ).getJSONObject("setup")
        assertFalse(bare.has("realtimeInputConfig"))
    }

    @Test
    fun clientContentContextDoesNotTriggerTurn() {
        val root = JSONObject(GeminiLiveProtocol.clientContentContext("1: Search"))
        val cc = root.getJSONObject("clientContent")
        assertFalse(cc.getBoolean("turnComplete"))
        assertFalse(root.has("realtimeInput"))
        assertTrue(
            cc.getJSONArray("turns").getJSONObject(0)
                .getJSONArray("parts").getJSONObject(0)
                .getString("text").contains("Search"),
        )
    }

    @Test
    fun elementUpdateChannelChoice() {
        assertTrue(
            GeminiLiveProtocol.shouldSendElementUpdate(
                GeminiLiveProtocol.ElementUpdateTrigger.SETUP,
            ),
        )
        assertTrue(
            GeminiLiveProtocol.shouldSendElementUpdate(
                GeminiLiveProtocol.ElementUpdateTrigger.AFTER_TOOL,
            ),
        )
        // Screen-change lists idle par band (greeting loop), lekin task
        // active ho to lazmi: naya dialog/button model ko dikhna chahiye.
        assertFalse(
            GeminiLiveProtocol.shouldSendElementUpdate(
                GeminiLiveProtocol.ElementUpdateTrigger.SCREEN_CHANGE,
            ),
        )
        assertTrue(
            GeminiLiveProtocol.shouldSendElementUpdate(
                GeminiLiveProtocol.ElementUpdateTrigger.SCREEN_CHANGE,
                taskActive = true,
            ),
        )
    }

    @Test
    fun micGateBlocksEchoDuringPlayback() {
        val gate = GeminiLiveProtocol.MicGate(tailMs = 300)
        assertTrue(gate.shouldSendMic(1000))
        // 1 second of 24kHz PCM16 = 48000 bytes, queued at t=1000.
        gate.onPlaybackChunk(48000, nowMs = 1000)
        assertTrue(gate.isGated(1500))
        assertFalse(gate.shouldSendMic(1999))
        // Playback ends 2000, tail to 2300.
        assertTrue(gate.isGated(2200))
        assertTrue(gate.shouldSendMic(2301))
        // Chunks arriving faster than realtime extend the gate.
        gate.onPlaybackChunk(48000, nowMs = 5000)
        gate.onPlaybackChunk(48000, nowMs = 5100)
        assertTrue(gate.isGated(6900))
        assertTrue(gate.shouldSendMic(7301))
        // Flush (interrupted) opens immediately; disabled gate never blocks.
        gate.onPlaybackChunk(48000, nowMs = 10000)
        gate.onPlaybackFlushed()
        assertTrue(gate.shouldSendMic(10050))
        gate.enabled = false
        gate.onPlaybackChunk(48000, nowMs = 20000)
        assertTrue(gate.shouldSendMic(20100))
    }

    @Test
    fun typeTextAutoSubmitDecision() {
        // Explicit arg wins both ways.
        assertTrue(GeminiLiveProtocol.shouldAutoSubmit(true, "Message", null))
        assertFalse(GeminiLiveProtocol.shouldAutoSubmit(false, "Search YouTube", null))
        // Search field by label/hint or view id auto-submits.
        assertTrue(GeminiLiveProtocol.shouldAutoSubmit(null, "Search", null))
        assertTrue(
            GeminiLiveProtocol.shouldAutoSubmit(
                null, "", "com.google.android.youtube:id/search_edit_text",
            ),
        )
        assertTrue(GeminiLiveProtocol.shouldAutoSubmit(null, "Talaash karo", null))
        // Ordinary fields do not submit.
        assertFalse(GeminiLiveProtocol.shouldAutoSubmit(null, "Message", null))
        assertFalse(GeminiLiveProtocol.shouldAutoSubmit(null, null, null))
    }

    @Test
    fun reconnectPolicy() {
        assertEquals(1000L, GeminiLiveProtocol.reconnectDelayMs(1, false, null))
        assertEquals(3000L, GeminiLiveProtocol.reconnectDelayMs(2, false, 1011))
        assertEquals(null, GeminiLiveProtocol.reconnectDelayMs(3, false, null))
        assertEquals(null, GeminiLiveProtocol.reconnectDelayMs(1, true, null))
        // Quota / auth: retrying cannot help.
        assertEquals(null, GeminiLiveProtocol.reconnectDelayMs(1, false, 429))
        assertEquals(null, GeminiLiveProtocol.reconnectDelayMs(1, false, 403))
        assertEquals(null, GeminiLiveProtocol.reconnectDelayMs(1, false, 401))
    }

    @Test
    fun fieldTextVerifyClearAndAppend() {
        // Clear mode: exact intended text only, old irrelevant text is a fail.
        assertTrue(GeminiLiveProtocol.fieldTextMatches("student", "student", true))
        assertTrue(GeminiLiveProtocol.fieldTextMatches("student", " Student ", true))
        assertFalse(
            GeminiLiveProtocol.fieldTextMatches(
                "student", "open whatsapp student group", true,
            ),
        )
        assertFalse(GeminiLiveProtocol.fieldTextMatches("student", "", true))
        assertFalse(GeminiLiveProtocol.fieldTextMatches("student", null, true))
        // Append mode: field must end with intended text.
        assertTrue(GeminiLiveProtocol.fieldTextMatches("world", "hello world", false))
        assertFalse(GeminiLiveProtocol.fieldTextMatches("world", "hello", false))
        // Retry once on mismatch, never a third attempt.
        assertTrue(GeminiLiveProtocol.shouldRetryTyping("student", "xyz", true, 1))
        assertFalse(GeminiLiveProtocol.shouldRetryTyping("student", "xyz", true, 2))
        assertFalse(GeminiLiveProtocol.shouldRetryTyping("student", "student", true, 1))
    }

    @Test
    fun pickInputFieldPrefersSearchThenWidest() {
        val msg = GeminiLiveProtocol.InputCandidate(
            1, "Message", "com.whatsapp:id/entry",
            GeminiLiveProtocol.IntRect(0, 2000, 800, 2150), true, false, true, true,
        )
        val search = GeminiLiveProtocol.InputCandidate(
            2, "Search", "com.whatsapp:id/search_src_text",
            GeminiLiveProtocol.IntRect(100, 100, 700, 220), true, false, true, true,
        )
        val button = GeminiLiveProtocol.InputCandidate(
            3, "Send", null,
            GeminiLiveProtocol.IntRect(820, 2000, 1000, 2150), false, false, true, true,
        )
        assertEquals(2, GeminiLiveProtocol.pickInputField(listOf(msg, search, button))?.index)
        assertEquals(1, GeminiLiveProtocol.pickInputField(listOf(msg, button))?.index)
        assertEquals(null, GeminiLiveProtocol.pickInputField(listOf(button)))
        // Focused field wins over search.
        assertEquals(
            1,
            GeminiLiveProtocol.pickInputField(
                listOf(msg.copy(focused = true), search),
            )?.index,
        )
        // Focused browser URL bar must NOT win over the page search field.
        val urlBar = GeminiLiveProtocol.InputCandidate(
            4, "Search or type URL", "id/url_bar",
            GeminiLiveProtocol.IntRect(0, 60, 1000, 180),
            editable = true, focused = true, visible = true, enabled = true,
        )
        assertEquals(
            2,
            GeminiLiveProtocol.pickInputField(listOf(urlBar, search))?.index,
        )
        // Page search field tree mein ho lekin visible flag false
        // ho (dialog animation) tab bhi URL bar nahi jeetega.
        assertEquals(
            2,
            GeminiLiveProtocol.pickInputField(
                listOf(urlBar, search.copy(visible = false)),
            )?.index,
        )
        // Downloader page input below-fold (visible=false) bhi
        // pick hoga, URL bar kabhi nahi.
        assertEquals(
            2,
            GeminiLiveProtocol.pickPageInput(
                listOf(urlBar, search.copy(visible = false)),
            )?.index,
        )
    }

    @Test
    fun sendCandidateScoring() {
        val input = GeminiLiveProtocol.IntRect(0, 2000, 800, 2150)
        val send = GeminiLiveProtocol.SendCandidate(
            5, "Send", "com.whatsapp:id/send",
            GeminiLiveProtocol.IntRect(820, 2000, 1000, 2150), true, false,
        )
        val mic = GeminiLiveProtocol.SendCandidate(
            6, "Voice message", "com.whatsapp:id/mic",
            GeminiLiveProtocol.IntRect(820, 2000, 1000, 2150), true, false,
        )
        val attach = GeminiLiveProtocol.SendCandidate(
            7, "Attach", "com.whatsapp:id/attach",
            GeminiLiveProtocol.IntRect(650, 2000, 760, 2150), true, false,
        )
        val senderName = GeminiLiveProtocol.SendCandidate(
            8, "Sender name", null,
            GeminiLiveProtocol.IntRect(0, 300, 600, 400), true, false,
        )
        val entry = GeminiLiveProtocol.SendCandidate(
            9, "Message", "com.whatsapp:id/entry", input, true, true,
        )
        assertEquals(
            5,
            GeminiLiveProtocol.pickSendCandidate(
                listOf(mic, attach, senderName, entry, send), input,
            )?.index,
        )
        // Mic alone is never a send button.
        assertEquals(
            null,
            GeminiLiveProtocol.pickSendCandidate(listOf(mic, attach, entry), input),
        )
        // Unlabelled icon in the send slot (right of input, same band) qualifies.
        val icon = GeminiLiveProtocol.SendCandidate(
            10, "ImageButton", null,
            GeminiLiveProtocol.IntRect(820, 2010, 990, 2140), true, false,
        )
        assertEquals(
            10,
            GeminiLiveProtocol.pickSendCandidate(listOf(attach, entry, icon), input)?.index,
        )
        // Same icon far from the input does not qualify.
        val farIcon = icon.copy(
            rect = GeminiLiveProtocol.IntRect(820, 100, 990, 230),
        )
        assertEquals(
            null,
            GeminiLiveProtocol.pickSendCandidate(listOf(entry, farIcon), input),
        )
    }

    @Test
    fun extraCapabilityToolsDeclared() {
        val decls = GeminiLiveProtocol.functionDeclarations()
        val names = (0 until decls.length()).map { decls.getJSONObject(it).getString("name") }
        assertTrue(
            names.containsAll(
                listOf(
                    "take_screenshot", "open_notifications", "open_quick_settings",
                    "press_recents", "press_power", "volume_up", "volume_down",
                    "volume_mute", "flashlight", "clipboard_set", "clipboard_get",
                    "paste", "select_all", "copy_selection", "pinch_zoom", "drag",
                    "drag_element", "open_url", "dial_number", "share_text",
                    "set_alarm", "set_timer", "wake_screen", "take_photo",
                    "flip_camera", "wifi_panel", "bluetooth_panel",
                ),
            ),
        )
        // type_text exposes clear (default true in service dispatch).
        val typeText = (0 until decls.length())
            .map { decls.getJSONObject(it) }
            .first { it.getString("name") == "type_text" }
        val props = typeText.getJSONObject("parameters").getJSONObject("properties")
        assertTrue(props.has("clear"))
        assertTrue(props.has("submit"))
    }

    @Test
    fun urlAlarmAndPinchHelpers() {
        assertEquals("https://youtube.com", GeminiLiveProtocol.normalizeUrl("youtube.com"))
        assertEquals(
            "https://example.com/a",
            GeminiLiveProtocol.normalizeUrl("https://example.com/a"),
        )
        assertEquals(null, GeminiLiveProtocol.normalizeUrl("  "))
        assertEquals(null, GeminiLiveProtocol.normalizeUrl("not a url"))
        assertTrue(GeminiLiveProtocol.isValidAlarm(7, 30))
        assertFalse(GeminiLiveProtocol.isValidAlarm(24, 0))
        assertFalse(GeminiLiveProtocol.isValidAlarm(7, 60))
        val zoomIn = GeminiLiveProtocol.pinchPoints(500, 1000, true)
        // Fingers start near, end far apart.
        assertTrue(zoomIn[2].first < zoomIn[0].first)
        assertTrue(zoomIn[3].first > zoomIn[1].first)
        val zoomOut = GeminiLiveProtocol.pinchPoints(500, 1000, false)
        assertTrue(zoomOut[2].first > zoomOut[0].first)
        assertTrue(zoomOut[3].first < zoomOut[1].first)
    }

    @Test
    fun systemInstructionTeachesExactTypingAndSend() {
        val text = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(text.contains("sirf 'student'"))
        assertTrue(text.contains("tap_send"))
        assertTrue(text.contains("take_screenshot"))
        assertTrue(text.contains("poori instruction KABHI nahi"))
        assertTrue(text.contains("TOOL SELECTION"))
        assertTrue(text.contains("sirf flashlight tool"))
        assertTrue(text.contains("RAMBLER TYPING"))
        assertTrue(text.contains("FEW-SHOT"))
        // Speed rule: tool first, no narration, batch independent calls.
        assertTrue(text.contains("12) SPEED"))
        assertTrue(text.contains("PEHLE tool call"))
        assertTrue(text.contains("batch"))
        assertTrue(text.contains("TASK CONTINUATION"))
        assertTrue(text.contains("done(summary)"))
        assertTrue(text.contains("IMAGE/CHATGPT"))
    }

    @Test
    fun shutterCandidateScoring() {
        val w = 1080; val h = 2400
        val shutter = GeminiLiveProtocol.CameraCandidate(
            1, "Take photo", "com.android.camera:id/shutter_button",
            GeminiLiveProtocol.IntRect(440, 2050, 640, 2250), true, false,
        )
        val flip = GeminiLiveProtocol.CameraCandidate(
            2, "Switch camera", "com.android.camera:id/camera_switch",
            GeminiLiveProtocol.IntRect(880, 2050, 1020, 2190), true, false,
        )
        val gallery = GeminiLiveProtocol.CameraCandidate(
            3, "Gallery", null,
            GeminiLiveProtocol.IntRect(60, 2050, 200, 2190), true, false,
        )
        // Unlabelled large bottom-center button is the shutter fallback.
        val unlabelled = GeminiLiveProtocol.CameraCandidate(
            4, "ImageButton", null,
            GeminiLiveProtocol.IntRect(440, 2050, 640, 2250), true, false,
        )
        assertEquals(
            1,
            GeminiLiveProtocol.pickShutter(
                listOf(flip, gallery, shutter), w, h,
            )?.index,
        )
        assertEquals(
            4,
            GeminiLiveProtocol.pickShutter(
                listOf(flip, gallery, unlabelled), w, h,
            )?.index,
        )
        // Flip/gallery alone never become the shutter.
        assertEquals(
            null,
            GeminiLiveProtocol.pickShutter(listOf(flip, gallery), w, h),
        )
    }

    @Test
    fun flipCandidateScoring() {
        val w = 1080; val h = 2400
        val shutter = GeminiLiveProtocol.CameraCandidate(
            1, "Shutter", null,
            GeminiLiveProtocol.IntRect(440, 2050, 640, 2250), true, false,
        )
        val flip = GeminiLiveProtocol.CameraCandidate(
            2, "Flip camera", null,
            GeminiLiveProtocol.IntRect(880, 2050, 1020, 2190), true, false,
        )
        val cornerIcon = GeminiLiveProtocol.CameraCandidate(
            3, "ImageButton", null,
            GeminiLiveProtocol.IntRect(900, 120, 1020, 240), true, false,
        )
        assertEquals(
            2,
            GeminiLiveProtocol.pickFlip(
                listOf(shutter, cornerIcon, flip), w, h,
            )?.index,
        )
        // Corner icon fallback when nothing is labelled.
        assertEquals(
            3,
            GeminiLiveProtocol.pickFlip(
                listOf(shutter, cornerIcon), w, h,
            )?.index,
        )
        assertEquals(
            null,
            GeminiLiveProtocol.pickFlip(listOf(shutter), w, h),
        )
    }

    @Test
    fun modelPresetsAndSetupForBoth() {
        assertEquals("gemini-live-1", GeminiLiveProtocol.DEFAULT_MODEL)
        assertEquals(
            listOf("gemini-live-1", "gemini-4-live", "gemini-3.8-live"),
            GeminiLiveProtocol.MODEL_PRESETS,
        )
        // Same BidiGenerateContent setup shape works for both models.
        for (model in GeminiLiveProtocol.MODEL_PRESETS) {
            val setup = JSONObject(
                GeminiLiveProtocol.setupMessage(model, true),
            ).getJSONObject("setup")
            assertEquals("models/$model", setup.getString("model"))
            assertTrue(setup.has("tools"))
            assertTrue(setup.has("realtimeInputConfig"))
        }
    }

    @Test
    fun noThinkingConfigAndRecap() {
        // 0.9.3 regression: thinkingLevel LOW + BLOCKING tools hung setup on
        // every model. Setup must never carry thinkingConfig.
        for (model in GeminiLiveProtocol.MODEL_PRESETS) {
            for (stageSetup in listOf(
                GeminiLiveProtocol.setupMessage(model, true),
                GeminiLiveProtocol.setupMessage(model, false),
                GeminiLiveProtocol.setupMessage(
                    model, false, withVadConfig = false, minimalTools = true,
                ),
            )) {
                val setup = JSONObject(stageSetup).getJSONObject("setup")
                assertFalse(
                    setup.getJSONObject("generationConfig").has("thinkingConfig"),
                )
            }
        }
        val recap = GeminiLiveProtocol.contextRecap(
            "com.whatsapp", "student group kholo",
            listOf("open_app: khula", "type_text: student"),
            "type_text: field mein ab hai: 'student'",
        )
        assertTrue(recap.contains("student group kholo"))
        assertTrue(recap.contains("greeting repeat mat karo"))
        assertTrue(recap.contains("com.whatsapp"))
    }

    @Test
    fun toolSchemasValidFullAndMinimal() {
        assertEquals(
            emptyList<String>(),
            GeminiLiveProtocol.toolSchemaErrors(
                GeminiLiveProtocol.functionDeclarations(),
            ),
        )
        val minimal = GeminiLiveProtocol.functionDeclarations(minimal = true)
        assertEquals(
            emptyList<String>(),
            GeminiLiveProtocol.toolSchemaErrors(minimal),
        )
        assertEquals(
            GeminiLiveProtocol.MINIMAL_TOOL_NAMES.size, minimal.length(),
        )
        assertTrue(
            GeminiLiveProtocol.functionDeclarations().length() > minimal.length(),
        )
    }

    @Test
    fun setupStageDegradeOnTimeoutAndFailure() {
        // Timeout/no-response degrades through all stages, then exhausts.
        assertEquals(1, GeminiLiveProtocol.nextSetupStage(0, false, null, true))
        assertEquals(2, GeminiLiveProtocol.nextSetupStage(1, false, null, true))
        assertEquals(3, GeminiLiveProtocol.nextSetupStage(2, false, null, true))
        assertEquals(null, GeminiLiveProtocol.nextSetupStage(3, false, null, true))
        // HTTP 400 and plain close/failure before setupComplete degrade too.
        assertEquals(1, GeminiLiveProtocol.nextSetupStage(0, false, 400, false))
        assertEquals(1, GeminiLiveProtocol.nextSetupStage(0, false, null, false))
        // Auth/quota never degrade; post-setup failures never degrade.
        assertEquals(null, GeminiLiveProtocol.nextSetupStage(0, false, 401, false))
        assertEquals(null, GeminiLiveProtocol.nextSetupStage(0, false, 403, false))
        assertEquals(null, GeminiLiveProtocol.nextSetupStage(0, false, 429, false))
        assertEquals(null, GeminiLiveProtocol.nextSetupStage(0, true, null, true))
    }

    @Test
    fun setupPayloadStagesValidJson() {
        // Stage 0: compression+resumption+VAD+full tools.
        val s0 = JSONObject(
            GeminiLiveProtocol.setupMessage("gemini-4-live", true, "handle123"),
        ).getJSONObject("setup")
        assertTrue(s0.has("contextWindowCompression"))
        assertTrue(s0.has("sessionResumption"))
        assertTrue(s0.has("realtimeInputConfig"))
        // Stage 2 bare: no VAD/compression; stage 3 minimal tools.
        val s3 = JSONObject(
            GeminiLiveProtocol.setupMessage(
                "gemini-4-live", false, withVadConfig = false,
                minimalTools = true,
            ),
        ).getJSONObject("setup")
        assertFalse(s3.has("realtimeInputConfig"))
        assertFalse(s3.has("contextWindowCompression"))
        val decls = s3.getJSONArray("tools").getJSONObject(0)
            .getJSONArray("functionDeclarations")
        assertEquals(GeminiLiveProtocol.MINIMAL_TOOL_NAMES.size, decls.length())
    }

    @Test
    fun watchdogNudgePolicy() {
        // Idle 1.8s mid-task -> nudge; before threshold -> no.
        assertFalse(GeminiLiveProtocol.shouldNudge(true, 1000, 0, false, false, false, false))
        assertTrue(GeminiLiveProtocol.shouldNudge(true, 1200, 0, false, false, false, false))
        // After open_app first nudge is quicker (1s).
        assertTrue(GeminiLiveProtocol.shouldNudge(true, 700, 0, true, false, false, false))
        // No task / speaking / confirm -> never.
        assertFalse(GeminiLiveProtocol.shouldNudge(false, 60000, 0, false, false, false, false))
        assertFalse(GeminiLiveProtocol.shouldNudge(true, 60000, 0, false, true, false, false))
        assertFalse(GeminiLiveProtocol.shouldNudge(true, 60000, 0, false, false, true, false))
        assertFalse(GeminiLiveProtocol.shouldNudge(true, 60000, 0, false, false, false, true))
        // Backoff grows and cap is 6 nudges.
        assertEquals(1200L, GeminiLiveProtocol.nudgeThresholdMs(0, false))
        assertEquals(700L, GeminiLiveProtocol.nudgeThresholdMs(0, true))
        assertTrue(
            GeminiLiveProtocol.nudgeThresholdMs(2, false) >
                GeminiLiveProtocol.nudgeThresholdMs(1, false),
        )
        assertFalse(
            GeminiLiveProtocol.shouldNudge(
                true, 60000, GeminiLiveProtocol.MAX_NUDGES_PER_TASK,
                false, false, false, false,
            ),
        )
    }

    @Test
    fun stopInstructionAndContinuationMessage() {
        assertTrue(GeminiLiveProtocol.isStopInstruction("ruk jao"))
        assertTrue(GeminiLiveProtocol.isStopInstruction("stop karo isay"))
        assertFalse(GeminiLiveProtocol.isStopInstruction("WhatsApp kholo student group"))
        val msg = GeminiLiveProtocol.continuationMessage(
            "ChatGPT mein image banao",
            listOf("open_app: opened ChatGPT"),
            "1: Message ChatGPT [input]",
        )
        assertTrue(msg.contains("Task jari hai"))
        assertTrue(msg.contains("ChatGPT mein image banao"))
        assertTrue(msg.contains("done(summary)"))
        assertTrue(msg.contains("Message ChatGPT"))
        val turn = JSONObject(GeminiLiveProtocol.clientContentTurn(msg))
        assertTrue(
            turn.getJSONObject("clientContent").getBoolean("turnComplete"),
        )
    }

    @Test
    fun smartFramePolicy() {
        val smart = GeminiLiveProtocol.FrameMode.SMART
        // Changed screen, 1s cap respected.
        assertFalse(GeminiLiveProtocol.shouldSendFrame(smart, true, 500, false, false))
        assertTrue(GeminiLiveProtocol.shouldSendFrame(smart, true, 1000, false, false, taskActive = true))
        // Unchanged: only 5s heartbeat.
        assertFalse(GeminiLiveProtocol.shouldSendFrame(smart, false, 2000, false, false))
        assertTrue(GeminiLiveProtocol.shouldSendFrame(smart, false, 5000, false, false, taskActive = true))
        // After tool / explicit check: 400ms debounce.
        assertTrue(GeminiLiveProtocol.shouldSendFrame(smart, false, 400, true, false, taskActive = true))
        assertTrue(GeminiLiveProtocol.shouldSendFrame(smart, false, 400, false, true))
        // Elements-only never sends frames.
        val el = GeminiLiveProtocol.FrameMode.ELEMENTS_ONLY
        assertFalse(GeminiLiveProtocol.shouldSendFrame(el, true, 60000, true, true))
        // FPS1: changed frame each second, heartbeat 2s.
        val fps = GeminiLiveProtocol.FrameMode.FPS1
        assertTrue(GeminiLiveProtocol.shouldSendFrame(fps, true, 1000, false, false, taskActive = true))
        assertFalse(GeminiLiveProtocol.shouldSendFrame(fps, false, 1000, false, false))
        assertTrue(GeminiLiveProtocol.shouldSendFrame(fps, false, 2000, false, false, taskActive = true))
        // Mode parse/persist round trip, default smart.
        assertEquals(GeminiLiveProtocol.FrameMode.AUTO, GeminiLiveProtocol.parseFrameMode(null))
        assertEquals(fps, GeminiLiveProtocol.parseFrameMode("fps1"))
        assertEquals(el, GeminiLiveProtocol.parseFrameMode("elements"))
        assertEquals("smart", GeminiLiveProtocol.frameModeKey(smart))
    }

    @Test
    fun actionButtonsSurviveElementCap() {
        // 60 elements, download button at overlay index 55 (past old cap 40).
        val many = (1..60).map {
            GeminiLiveProtocol.ElementSummary(
                it, if (it == 55) "Download image" else "Chat text $it",
                "android.view.View", false, it < 50,
                viewId = if (it == 55) "com.openai.chatgpt:id/download" else null,
                rect = GeminiLiveProtocol.IntRect(0, it * 30, 900, it * 30 + 28),
                clickable = it == 55,
            )
        }
        val text = GeminiLiveProtocol.formatElements(many, screenW = 1080, screenH = 2400)
        assertTrue(text.contains("55: Download image"))
        // Action label not truncated at 28 chars.
        val longAction = GeminiLiveProtocol.formatElements(
            listOf(
                GeminiLiveProtocol.ElementSummary(
                    9, "Download the generated image now please",
                    "android.widget.Button", false, false,
                    rect = GeminiLiveProtocol.IntRect(900, 1800, 1040, 1940),
                    clickable = true,
                ),
            ),
            screenW = 1080, screenH = 2400,
        )
        assertTrue(longAction.contains("Download the generated image now please"))
        assertTrue(longAction.contains("@898,779"))
    }

    @Test
    fun pickTapPointPrefersIconChildInWideSearchBar() {
        // Wide search bar container; real search icon at right edge.
        val bar = GeminiLiveProtocol.IntRect(40, 200, 1040, 340)
        val children = listOf(
            GeminiLiveProtocol.TapChild(
                GeminiLiveProtocol.IntRect(920, 220, 1020, 320), true, "Search",
            ),
            GeminiLiveProtocol.TapChild(
                GeminiLiveProtocol.IntRect(60, 220, 900, 320), true, "Search query",
            ),
        )
        val pt = GeminiLiveProtocol.pickTapPoint(bar, children, 1080, 2400)
        assertEquals(970, pt.x)
        assertEquals("icon-child", pt.source)
        // Normal button: exact center, no child games.
        val btn = GeminiLiveProtocol.IntRect(400, 1000, 680, 1120)
        val center = GeminiLiveProtocol.pickTapPoint(btn, emptyList(), 1080, 2400)
        assertEquals(540, center.x)
        assertEquals(1060, center.y)
        assertEquals("center", center.source)
    }

    @Test
    fun tapEscalationPointsDistinctAndInside() {
        val rect = GeminiLiveProtocol.IntRect(100, 200, 500, 400)
        val best = GeminiLiveProtocol.TapPoint(450, 300, "icon-child")
        val pts = GeminiLiveProtocol.tapEscalationPoints(rect, best)
        assertEquals(best, pts.first())
        assertEquals(pts.size, pts.distinctBy { it.x to it.y }.size)
        assertTrue(pts.all { it.x in 100..499 && it.y in 200..399 })
        assertTrue(pts.any { it.source == "center" })
    }

    @Test
    fun downloadCandidateScoring() {
        val dl = GeminiLiveProtocol.DownloadCandidate(
            55, "Download", "id/download_btn",
            GeminiLiveProtocol.IntRect(900, 1800, 1020, 1920), true, false,
        )
        val share = GeminiLiveProtocol.DownloadCandidate(
            56, "Share", "id/share_btn",
            GeminiLiveProtocol.IntRect(760, 1800, 880, 1920), true, false,
        )
        val plain = GeminiLiveProtocol.DownloadCandidate(
            57, "", null,
            GeminiLiveProtocol.IntRect(620, 1800, 740, 1920), true, false,
        )
        assertEquals(
            55,
            GeminiLiveProtocol.pickDownloadCandidate(
                listOf(share, plain, dl), 1080, 2400,
            )?.index,
        )
        assertEquals(
            null,
            GeminiLiveProtocol.pickDownloadCandidate(listOf(share, plain), 1080, 2400),
        )
    }

    @Test
    fun coordinateMappingExact() {
        // tap(x,y) is 0-1000 normalized over the FULL display; frame is the
        // full display downscaled (no crop), so annotation scaling is exact.
        assertEquals(0, GeminiLiveProtocol.relativeToPixel(0, 1080))
        assertEquals(1079, GeminiLiveProtocol.relativeToPixel(1000, 1080))
        val full = GeminiLiveProtocol.scaleRect(
            GeminiLiveProtocol.IntRect(0, 0, 1080, 2400), 1080, 2400, 576, 1280,
        )
        assertEquals(GeminiLiveProtocol.IntRect(0, 0, 576, 1280), full)
        // Search icon at right edge maps inside frame, not cropped away.
        val icon = GeminiLiveProtocol.scaleRect(
            GeminiLiveProtocol.IntRect(920, 220, 1020, 320), 1080, 2400, 576, 1280,
        )
        assertTrue(icon.right in 540..576 && icon.left > 480)
    }

    @Test
    fun instructionHasDownloadShareAndFidelity() {
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("download_current_image"))
        assertTrue(ins.contains("share_latest_image"))
        assertTrue(ins.contains("Link share karna MANA"))
        assertTrue(ins.contains("COMMAND FIDELITY"))
        val names = GeminiLiveProtocol.functionDeclarations()
            .let { arr -> (0 until arr.length()).map { arr.getJSONObject(it).getString("name") } }
        assertTrue(names.contains("download_current_image"))
        assertTrue(names.contains("share_latest_image"))
        assertTrue(GeminiLiveProtocol.toolSchemaErrors(
            GeminiLiveProtocol.functionDeclarations(),
        ).isEmpty())
    }

    @Test
    fun calculateExpressions() {
        assertEquals(4250.0, GeminiLiveProtocol.calculateExpression("1250*3+500")!!, 0.001)
        assertEquals(-1.0, GeminiLiveProtocol.calculateExpression("(10-12)/2")!!, 0.001)
        assertEquals(14.0, GeminiLiveProtocol.calculateExpression("2+3*4")!!, 0.001)
        assertEquals(8.0, GeminiLiveProtocol.calculateExpression("2^3")!!, 0.001)
        assertEquals(2.5, GeminiLiveProtocol.calculateExpression("10/4")!!, 0.001)
        assertEquals(null, GeminiLiveProtocol.calculateExpression("abc"))
        assertEquals(null, GeminiLiveProtocol.calculateExpression("1/0"))
        assertEquals("4250", GeminiLiveProtocol.formatCalcResult(4250.0))
        assertEquals("2.5", GeminiLiveProtocol.formatCalcResult(2.5))
    }

    @Test
    fun cursorSizeAndNoStatusPill() {
        // Cursor ke sath chhota processing text hai (Zohaib order
        // 1.0.8): asal kaam user ke alfaaz mein, aage/peeche nahi.
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertFalse(ins.contains("set_status_text_size"))
        assertTrue(ins.contains("CURSOR PROCESSING TEXT"))
        assertTrue(ins.contains("set_processing_text"))
        assertTrue(ins.contains("show_answer"))
        val names = GeminiLiveProtocol.functionDeclarations()
            .let { arr -> (0 until arr.length()).map { arr.getJSONObject(it).getString("name") } }
        assertFalse(names.contains("set_status_text_size"))
        assertTrue(names.contains("set_processing_text"))
        assertTrue(names.contains("adjust_cursor_size"))
        assertTrue(names.contains("show_answer"))
        assertEquals(1.25f, GeminiLiveProtocol.cursorScaleFor("bara", 1f), 0.001f)
        assertEquals(0.7f, GeminiLiveProtocol.cursorScaleFor("chhota", 0.8f), 0.001f)
    }

    @Test
    fun adCutDecisionUserChromeVsRedirect() {
        // User ne Google se website mangi, Chrome khula -> cut NAHI.
        val userSite = GeminiLiveProtocol.adCutDecision(
            "com.whatsapp", "com.android.chrome",
            "Google se website kholo aur song download karo",
        )
        assertFalse(userSite.cut)
        assertTrue(userSite.reason.contains("manga tha"))
        // Chrome mein search manga -> cut nahi.
        assertFalse(
            GeminiLiveProtocol.adCutDecision(
                "com.google.android.googlequicksearchbox",
                "com.android.chrome", "Chrome mein lofi search karo",
            ).cut,
        )
        // Google app se result tap, ad signals nahi -> cut nahi.
        assertFalse(
            GeminiLiveProtocol.adCutDecision(
                "com.google.android.googlequicksearchbox",
                "com.android.chrome", "ye wala result kholo",
                screenTexts = listOf("Example Site", "Welcome"),
            ).cut,
        )
        // Khud open_url se khola -> cut nahi.
        assertFalse(
            GeminiLiveProtocol.adCutDecision(
                "com.whatsapp", "com.android.chrome", "message bhejo",
                deliberateBrowser = true,
            ).cut,
        )
        // WhatsApp task mein achanak Chrome + ad signals -> cut.
        val ad = GeminiLiveProtocol.adCutDecision(
            "com.whatsapp", "com.android.chrome",
            "WhatsApp par message bhejo",
            screenTexts = listOf("Advertisement", "Install now"),
        )
        assertTrue(ad.cut)
        assertTrue(ad.reason.contains("ad/redirect signals"))
        // Bina mange browser redirect -> cut, wajah log ke liye.
        val redirect = GeminiLiveProtocol.adCutDecision(
            "com.whatsapp", "com.android.chrome", "message bhejo",
        )
        assertTrue(redirect.cut)
        assertTrue(redirect.reason.isNotBlank())
        // Browser intent pehchan.
        assertTrue(GeminiLiveProtocol.hasBrowserIntent("Google pe search karo"))
        assertTrue(GeminiLiveProtocol.hasBrowserIntent("site kholo"))
        assertFalse(GeminiLiveProtocol.hasBrowserIntent("WhatsApp kholo"))
        assertTrue(
            GeminiLiveProtocol.hasAdSignals(listOf("Sponsored", "Play now")),
        )
        assertFalse(
            GeminiLiveProtocol.hasAdSignals(listOf("Download", "Home")),
        )
    }

    @Test
    fun exactCapturedPhotoSelection() {
        val old = GeminiLiveProtocol.ImageRecord(10, "IMG_old.jpg", 1000)
        val captured = GeminiLiveProtocol.ImageRecord(11, "IMG_new.jpg", 2000)
        val records = listOf(old, captured)
        // Kheenchhi hui exact photo hi milegi, purani nahi.
        assertEquals(
            captured,
            GeminiLiveProtocol.pickCapturedImage(10, records),
        )
        // Nayi photo na ayi ho to null, purani select mat karo.
        assertEquals(
            null,
            GeminiLiveProtocol.pickCapturedImage(11, records),
        )
        assertEquals(
            captured, GeminiLiveProtocol.newestImageRecord(records),
        )
        // Same second mein do photos: bari id nayi hai.
        val sameSec = GeminiLiveProtocol.ImageRecord(12, "IMG_2.jpg", 2000)
        assertEquals(
            sameSec,
            GeminiLiveProtocol.pickCapturedImage(
                11, listOf(captured, sameSec),
            ),
        )
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("share_latest_image tool wahi exact"))
        assertTrue(ins.contains("koi aur photo select MAT karo"))
    }

    @Test
    fun searchScrollSlowSmallStep() {
        // Dhundte hue: chhota step (~35%) aur ahista duration.
        assertTrue(GeminiLiveProtocol.isSearchScroll("dhundo"))
        assertTrue(GeminiLiveProtocol.isSmallScroll("dhundo"))
        val search = GeminiLiveProtocol.verticalScrollSpec(
            "down", "dhundo", 1080, 2400,
        )
        assertTrue(search.distancePx in 1200..1450) // overlap 55%
        assertEquals(
            GeminiLiveProtocol.SCROLL_SEARCH_DURATION_MS, search.durationMs,
        )
        assertTrue(
            search.durationMs >
                GeminiLiveProtocol.scrollDurationMs("bara"),
        )
        // Aam browsing bara tez fling barkarar.
        val big = GeminiLiveProtocol.verticalScrollSpec(
            "down", "bara", 1080, 2400,
        )
        assertTrue(big.distancePx >= 2400 * 0.7)
        assertEquals(
            GeminiLiveProtocol.SCROLL_BIG_DURATION_MS, big.durationMs,
        )
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("amount='dhundo'"))
        assertTrue(ins.contains("target dikhte hi ruk jao"))
    }

    @Test
    fun multitaskAndDrawingInstructionAndTools() {
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("MULTITASKING"))
        assertTrue(ins.contains("LANGUAGE RULE"))
        assertTrue(ins.contains("split_screen"))
        assertTrue(ins.contains("calculate(expression)"))
        assertTrue(ins.contains("ek ek digit/harf tap karna MANA"))
        assertTrue(ins.contains("draw_text"))
        assertTrue(ins.contains("clear_drawings"))
        assertFalse(ins.contains("set_status_text_size"))
        val names = GeminiLiveProtocol.functionDeclarations()
            .let { arr -> (0 until arr.length()).map { arr.getJSONObject(it).getString("name") } }
        listOf(
            "split_screen", "calculate",
            "adjust_cursor_size", "draw_text", "draw_circle", "draw_arrow",
            "draw_line", "clear_drawings", "save_annotated_screenshot",
        ).forEach { assertTrue(names.contains(it)) }
        assertTrue(GeminiLiveProtocol.toolSchemaErrors(
            GeminiLiveProtocol.functionDeclarations(),
        ).isEmpty())
        // Drawing coordinates use same 0-1000 mapping as tap.
        assertEquals(540, GeminiLiveProtocol.relativeToPixel(500, 1080))
        assertEquals(720, GeminiLiveProtocol.relativeToPixel(300, 2400))
    }

    @Test
    fun micRingBufferKeepsLast3Seconds() {
        val buf = GeminiLiveProtocol.MicRingBuffer(capacityBytes = 3200)
        buf.add(ByteArray(1600) { 1 })
        buf.add(ByteArray(1600) { 2 })
        buf.add(ByteArray(1600) { 3 })
        assertEquals(100L, buf.bufferedMs())
        val drained = buf.drain()
        assertEquals(3200, drained.size)
        assertEquals(2, drained[0].toInt())
        assertEquals(3, drained[3199].toInt())
        assertEquals(0L, buf.bufferedMs())
    }

    @Test
    fun scrollViewportAvoidsKeyboardAndWordRibbon() {
        val doc = GeminiLiveProtocol.ScrollCandidate(
            1, "Document", "android.widget.ScrollView", "doc",
            GeminiLiveProtocol.IntRect(0, 200, 1080, 1900),
            scrollable = true, editable = true,
        )
        val ribbon = GeminiLiveProtocol.ScrollCandidate(
            2, "Bold Italic Underline", "android.widget.HorizontalScrollView",
            "ribbon", GeminiLiveProtocol.IntRect(0, 1950, 1080, 2150),
            scrollable = true, editable = false,
        )
        // Ribbon index manga jaye tab bhi document area milega.
        val vp = GeminiLiveProtocol.chooseScrollViewport(
            listOf(doc, ribbon), requestedIndex = 2,
            screenW = 1080, screenH = 2400, keyboardTop = 1500,
        )
        assertTrue(vp.bottom <= 1500)
        assertTrue(vp.top <= 200)
        // Koi container na ho to keyboard se upar darmiyani hissa.
        val fallback = GeminiLiveProtocol.chooseScrollViewport(
            emptyList(), requestedIndex = -1,
            screenW = 1080, screenH = 2400, keyboardTop = 1400,
        )
        assertTrue(fallback.bottom < 1400)
        assertTrue(fallback.top > 0)
        // Download fail par agli site retry, success par nahi.
        assertTrue(GeminiLiveProtocol.downloadResultRetryable(
            "PREPARING TIMEOUT: button nahi aya"))
        assertTrue(GeminiLiveProtocol.downloadResultRetryable(
            "SITE UNAVAILABLE: host"))
        assertFalse(GeminiLiveProtocol.downloadResultRetryable(
            "DOWNLOAD HO GAYA FILE VERIFY"))
        assertTrue(GeminiLiveProtocol.DOWNLOADER_SUBMIT_LABELS
            .contains("continue"))
    }

    @Test
    fun pasteEscalationOrderAndVerify() {
        assertEquals(
            listOf(
                "clipboard+ACTION_PASTE", "ACTION_SET_TEXT",
                "freepilot-ime-commit", "visible-paste-button",
                "long-press-paste-menu",
            ),
            GeminiLiveProtocol.PASTE_CHAIN,
        )
        assertTrue(GeminiLiveProtocol.pasteVerified("student", "student"))
        assertTrue(GeminiLiveProtocol.pasteVerified("1234567890", "x1234567890"))
        assertFalse(GeminiLiveProtocol.pasteVerified("student", "teacher"))
        assertFalse(GeminiLiveProtocol.pasteVerified("", "student"))
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("FreePilot Keyboard"))
        assertTrue(ins.contains("Paste chip/long-press khud pehle mat karo"))
    }

    @Test
    fun pasteFieldIdentityCopyBoundedAndFirstVideo() {
        // Paste field identity: wahi field viewId/bounds se,
        // URL bar page input nahi mana jata.
        val page = GeminiLiveProtocol.IntRect(60, 600, 1020, 720)
        val pageShifted = GeminiLiveProtocol.IntRect(60, 560, 1020, 680)
        val urlBar = GeminiLiveProtocol.IntRect(100, 80, 900, 180)
        assertTrue(GeminiLiveProtocol.sameInputField(
            null, page, null, pageShifted))
        assertFalse(GeminiLiveProtocol.sameInputField(
            null, page, null, urlBar))
        assertTrue(GeminiLiveProtocol.sameInputField(
            "id/input", page, "id/input", urlBar))

        // Copy bounded once per video/task.
        val fpA = GeminiLiveProtocol.copyScreenFingerprint(
            listOf("Dil Ibadat Official", "Share", "Download",
                "Singer Name", "1M views"))
        val fpAAfter = GeminiLiveProtocol.copyScreenFingerprint(
            listOf("Dil Ibadat Official", "Link copied",
                "Singer Name", "1M views", "Share"))
        val fpB = GeminiLiveProtocol.copyScreenFingerprint(
            listOf("Safari Song", "Other Singer", "2M views",
                "Share", "Download"))
        assertTrue(GeminiLiveProtocol.copyFingerprintMatches(fpA, fpAAfter))
        assertFalse(GeminiLiveProtocol.copyFingerprintMatches(fpA, fpB))
        val url = "https://youtu.be/abc123XYZ"
        assertTrue(GeminiLiveProtocol.copyRepeatBlock(
            url, 5L, 5L, fpA, fpAAfter, "video download karo") != null)
        // Dusri video / naya task / dobara bola: fresh copy jaiz.
        assertEquals(null, GeminiLiveProtocol.copyRepeatBlock(
            url, 5L, 5L, fpA, fpB, "video download karo"))
        assertEquals(null, GeminiLiveProtocol.copyRepeatBlock(
            url, 5L, 6L, fpA, fpAAfter, "video download karo"))
        assertEquals(null, GeminiLiveProtocol.copyRepeatBlock(
            url, 5L, 5L, fpA, fpAAfter, "dobara copy karo"))
        assertFalse(GeminiLiveProtocol.copyAttemptsExhausted(1))
        assertTrue(GeminiLiveProtocol.copyAttemptsExhausted(2))
        assertTrue(GeminiLiveProtocol.copyAttemptsExhausted(8))

        // First video: kamzor match pehli, strong match akhri,
        // pehli hi jeetegi; rect na ho to index order.
        fun el(i: Int, label: String, top: Int?) =
            GeminiLiveProtocol.ElementSummary(
                i, label, "android.view.ViewGroup", false, false,
                null,
                top?.let {
                    GeminiLiveProtocol.IntRect(0, it, 1080, it + 280)
                },
                true)
        val weakFirst = listOf(
            el(1, "Dil Tere Paas Chuma 4:20", 400),
            el(2, "Dil Ibadat Official Audio Full Lyrics 4:20", 800),
            el(3, "Dil Ibadat Tere Paas Official 4:20", 1200),
        )
        assertEquals(1, GeminiLiveProtocol.pickPlayResult(
            weakFirst, "Dil Ibadat play karo")?.index)
        val noRect = listOf(
            el(7, "Dil Tere Paas Chuma 4:20", null),
            el(9, "Dil Ibadat Official Audio Full 4:20", null),
        )
        assertEquals(7, GeminiLiveProtocol.pickPlayResult(
            noRect, "Dil Ibadat play karo")?.index)
    }

    @Test
    fun pasteProvenanceSiteUrlNeverPastes() {
        val video = "https://youtu.be/abc123XYZ"
        val site = "https://noadsdl.com/"
        // Copy exact, lekin clipboard/model mein site URL:
        // paste sirf verified video URL hoga.
        assertEquals(video, GeminiLiveProtocol.exactPasteText(
            "", video, site))
        assertEquals(video, GeminiLiveProtocol.exactPasteText(
            site, video, site))
        assertEquals(video, GeminiLiveProtocol.exactPasteText(
            "ye lo $site paste karo", video, ""))
        assertEquals("", GeminiLiveProtocol.exactPasteText(
            site, "", site))
        assertEquals("", GeminiLiveProtocol.exactPasteText(
            "", "", site))
        // VerifiedLink khud site URL ho to verified nahi.
        assertEquals("", GeminiLiveProtocol.exactPasteText(
            site, site, site))
        // Asal copied link clipboard mein ho to wahi paste.
        assertEquals(video, GeminiLiveProtocol.exactPasteText(
            "", "", video))
        assertEquals("note wala text",
            GeminiLiveProtocol.exactPasteText(
                "note wala text", video, site))
    }


    @Test
    fun verifiedLinkImmutableClipboardLock() {
        val video = "https://youtu.be/abc123XYZ"
        val insta = "https://www.instagram.com/reel/xyz789/"
        val name = "Dil Ibadat Official Song"
        val instr = "is gaane ko YouTube se download karo"
        // Sequence: link copy verify, phir naam copy, phir
        // Instagram link paste, phir naam paste — sab roka,
        // paste sirf verified link.
        assertTrue(GeminiLiveProtocol.clipboardWriteBlock(
            name, video, instr) != null)
        assertTrue(GeminiLiveProtocol.clipboardWriteBlock(
            insta, video, instr) != null)
        assertTrue(GeminiLiveProtocol.clipboardWriteBlock(
            "https://noadsdl.com/", video, instr) != null)
        assertEquals(null, GeminiLiveProtocol.clipboardWriteBlock(
            video, video, instr))
        // Verified se pehle bhi link task mein naam/unverified
        // link clipboard_set se nahi jayega.
        assertTrue(GeminiLiveProtocol.clipboardWriteBlock(
            name, "", instr) != null)
        assertTrue(GeminiLiveProtocol.clipboardWriteBlock(
            insta, "", instr) != null)
        // Aam task mein clipboard copy jaiz hai.
        assertEquals(null, GeminiLiveProtocol.clipboardWriteBlock(
            name, "", "ye naam clipboard mein copy karo"))
        // Paste: clipboard/input jo bhi ho, verified link hi.
        assertEquals(video, GeminiLiveProtocol.resolvePasteText(
            "", video, name, instr))
        assertEquals(video, GeminiLiveProtocol.resolvePasteText(
            "", video, insta, instr))
        assertEquals(video, GeminiLiveProtocol.resolvePasteText(
            insta, video, insta, instr))
        assertEquals(video, GeminiLiveProtocol.resolvePasteText(
            name, video, name, instr))
        // Verified nahi + galat platform: block, purana nahi.
        assertEquals("", GeminiLiveProtocol.resolvePasteText(
            "", "", insta, instr))
        assertEquals("", GeminiLiveProtocol.resolvePasteText(
            insta, "", insta, instr))
        // Notes wala aam paste lock se bahar hai.
        assertEquals("note wala text",
            GeminiLiveProtocol.resolvePasteText(
                "note wala text", video, name,
                "notes mein paste karo"))
        // Browser download page par naam type -> verified link;
        // chhota captcha code waisa hi.
        assertEquals(video, GeminiLiveProtocol.typeTextSubstitute(
            name, video, instr, inBrowser = true))
        assertEquals("a7K9", GeminiLiveProtocol.typeTextSubstitute(
            "a7K9", video, instr, inBrowser = true))
        assertEquals(name, GeminiLiveProtocol.typeTextSubstitute(
            name, video, instr, inBrowser = false))
    }

    @Test
    fun overlayFlagsNeverTouchable() {
        val flags = GeminiLiveProtocol.OVERLAY_FLAGS
        assertTrue(
            flags and android.view.WindowManager.LayoutParams
                .FLAG_NOT_TOUCHABLE != 0,
        )
        assertTrue(
            flags and android.view.WindowManager.LayoutParams
                .FLAG_NOT_FOCUSABLE != 0,
        )
    }

    @Test
    fun micBargeInOpensGateOnLoudSpeech() {
        val gate = GeminiLiveProtocol.MicGate()
        gate.onPlaybackChunk(48000, 1000) // 1s playback
        assertTrue(gate.isGated(1100))
        // Quiet echo does not open.
        assertFalse(gate.onMicEnergyWhileGated(500.0, 1100))
        assertFalse(gate.onMicEnergyWhileGated(500.0, 1150))
        assertTrue(gate.isGated(1200))
        // Loud user speech, 2 chunks, opens.
        assertFalse(gate.onMicEnergyWhileGated(4000.0, 1250))
        assertTrue(gate.onMicEnergyWhileGated(4000.0, 1300))
        assertFalse(gate.isGated(1300))
        // RMS helper: silence 0, loud samples high.
        assertEquals(0.0, GeminiLiveProtocol.pcm16Rms(ByteArray(100), 100), 0.1)
        val loud = ByteArray(100)
        for (i in loud.indices step 2) {
            loud[i] = 0xFF.toByte(); loud[i + 1] = 0x3F
        }
        assertTrue(GeminiLiveProtocol.pcm16Rms(loud, 100) > 10000)
    }

    @Test
    fun horizontalScrollPointsInsideContainer() {
        val rect = GeminiLiveProtocol.IntRect(0, 100, 1000, 300)
        val (from, to) = GeminiLiveProtocol.horizontalScrollPoints(
            rect, "left", 1080, 2400,
        )
        assertTrue(from.x > to.x) // finger right-to-left reveals right items
        assertEquals(200, from.y)
        assertTrue(from.x in 0..1000 && to.x in 0..1000)
        val (rf, rt) = GeminiLiveProtocol.horizontalScrollPoints(
            rect, "right", 1080, 2400,
        )
        assertTrue(rf.x < rt.x)
        val (df, _) = GeminiLiveProtocol.horizontalScrollPoints(
            null, "left", 1080, 2400,
        )
        assertEquals(240, df.y) // top-nav strip default
        assertEquals(700L, GeminiLiveProtocol.LONG_PRESS_MS)
        val names = GeminiLiveProtocol.functionDeclarations()
            .let { arr -> (0 until arr.length()).map { arr.getJSONObject(it).getString("name") } }
        assertTrue(names.contains("scroll_horizontal"))
        assertTrue(GeminiLiveProtocol.toolSchemaErrors(
            GeminiLiveProtocol.functionDeclarations(),
        ).isEmpty())
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("scroll_horizontal"))
        assertTrue(ins.contains("Teen dots"))
        assertTrue(ins.contains("LONG PRESS"))
    }

    @Test
    fun sleepModeRemovedAlwaysAwake() {
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        // Sleep/wake feature poori remove: Live ON = kabhi sleep nahi.
        assertFalse(ins.contains("WAKE/SLEEP"))
        assertFalse(ins.contains("so jao"))
        assertFalse(ins.contains("Sote hue"))
        assertTrue(ins.contains("HAMESHA JAGTA"))
        assertTrue(ins.contains("kabhi sotay nahi"))
    }

    @Test
    fun popupCandidateScoring() {
        fun cand(
            index: Int, label: String, rect: GeminiLiveProtocol.IntRect,
            viewId: String? = null,
        ) = GeminiLiveProtocol.PopupCandidate(
            index, label, viewId, rect, clickable = true, editable = false,
        )
        val skip = cand(1, "Skip ad", GeminiLiveProtocol.IntRect(850, 2100, 1040, 2200))
        val install = cand(2, "Install", GeminiLiveProtocol.IntRect(300, 1500, 780, 1650))
        val open = cand(3, "Open app", GeminiLiveProtocol.IntRect(300, 1700, 780, 1850))
        val closeX = cand(4, "Close", GeminiLiveProtocol.IntRect(950, 80, 1050, 180))
        val noThanks = cand(5, "No thanks", GeminiLiveProtocol.IntRect(350, 1800, 730, 1920))
        val notNow = cand(6, "Not now", GeminiLiveProtocol.IntRect(350, 1800, 730, 1920))
        val dontAllow = cand(
            7, "Don't allow", GeminiLiveProtocol.IntRect(350, 1800, 730, 1920),
        )
        val allow = cand(8, "Allow", GeminiLiveProtocol.IntRect(350, 1600, 730, 1720))
        val adBody = cand(9, "Close", GeminiLiveProtocol.IntRect(0, 200, 1080, 2000))
        // Skip wins; trap buttons never qualify.
        assertEquals(
            1,
            GeminiLiveProtocol.pickPopupCandidate(
                listOf(install, open, skip, allow), 1080, 2400,
            )?.index,
        )
        assertEquals(
            null,
            GeminiLiveProtocol.pickPopupCandidate(
                listOf(install, open, allow), 1080, 2400,
            ),
        )
        assertEquals(
            4,
            GeminiLiveProtocol.pickPopupCandidate(listOf(closeX, install), 1080, 2400)
                ?.index,
        )
        assertEquals(
            5,
            GeminiLiveProtocol.pickPopupCandidate(listOf(noThanks, allow), 1080, 2400)
                ?.index,
        )
        assertEquals(
            6,
            GeminiLiveProtocol.pickPopupCandidate(listOf(notNow), 1080, 2400)?.index,
        )
        assertEquals(
            7,
            GeminiLiveProtocol.pickPopupCandidate(
                listOf(dontAllow, allow), 1080, 2400,
            )?.index,
        )
        // Near-full-screen "Close" is the ad body: tapping opens the site.
        assertEquals(
            null,
            GeminiLiveProtocol.pickPopupCandidate(listOf(adBody), 1080, 2400),
        )
        // Countdown parsing.
        assertEquals(
            5, GeminiLiveProtocol.parseAdCountdownSeconds(listOf("Skip in 5")),
        )
        assertEquals(
            12,
            GeminiLiveProtocol.parseAdCountdownSeconds(
                listOf("Ad will end in 12"),
            ),
        )
        assertEquals(
            null,
            GeminiLiveProtocol.parseAdCountdownSeconds(listOf("WhatsApp", "Chats")),
        )
        // Tools + training.
        val names = GeminiLiveProtocol.functionDeclarations()
            .let { arr ->
                (0 until arr.length()).map { arr.getJSONObject(it).getString("name") }
            }
        assertTrue(names.contains("dismiss_popup"))
        assertTrue(names.contains("wait_for_download"))
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("ADS/POPUP SKIP"))
        assertTrue(ins.contains("dismiss_popup"))
        assertTrue(ins.contains("nayi site"))
        assertTrue(ins.contains("press_back"))
        assertTrue(
            GeminiLiveProtocol.continuationMessage("video chalao", emptyList(), "")
                .contains("dismiss_popup"),
        )
    }

    @Test
    fun unexpectedNavigationRecoveryRule() {
        // Ad redirect: task app WhatsApp, browser khul gaya -> recover.
        assertTrue(
            GeminiLiveProtocol.isUnexpectedNavigation(
                "com.whatsapp", "com.android.chrome",
                "WhatsApp kholo student group kholo",
            ),
        )
        // Task khud browser/site ka hai -> recover nahi.
        assertFalse(
            GeminiLiveProtocol.isUnexpectedNavigation(
                "com.whatsapp", "com.android.chrome",
                "Chrome mein website kholo example.com",
            ),
        )
        // Wahi app, ya dusri aam app, ya maloom nahi -> recover nahi.
        assertFalse(
            GeminiLiveProtocol.isUnexpectedNavigation(
                "com.whatsapp", "com.whatsapp", "message bhejo",
            ),
        )
        assertFalse(
            GeminiLiveProtocol.isUnexpectedNavigation(
                "com.whatsapp", "com.google.android.youtube", "video chalao",
            ),
        )
        assertFalse(
            GeminiLiveProtocol.isUnexpectedNavigation(
                null, "com.android.chrome", "message bhejo",
            ),
        )
        assertFalse(
            GeminiLiveProtocol.isUnexpectedNavigation(
                "com.android.chrome", "org.mozilla.firefox", "site parho",
            ),
        )
    }

    @Test
    fun downloadWaitPolicy() {
        fun obs(
            active: Int = 0, failed: Int = 0, percent: Int? = null,
            pending: Boolean = false, verified: Boolean = false,
        ) = GeminiLiveProtocol.DownloadObservation(
            active, failed, percent, pending, verified,
        )
        val timeout = 180_000L
        // Running download: wait, tap karke khush nahi.
        assertEquals(
            GeminiLiveProtocol.DownloadDecision.KEEP_WAITING,
            GeminiLiveProtocol.downloadDecision(
                obs(active = 1, percent = 40), true, 10_000, timeout,
            ),
        )
        assertEquals(
            GeminiLiveProtocol.DownloadDecision.KEEP_WAITING,
            GeminiLiveProtocol.downloadDecision(
                obs(pending = true), true, 10_000, timeout,
            ),
        )
        // Verified file hi success hai.
        assertEquals(
            GeminiLiveProtocol.DownloadDecision.COMPLETE,
            GeminiLiveProtocol.downloadDecision(
                obs(verified = true), true, 30_000, timeout,
            ),
        )
        // Shuru mein kuch nazar na aye to grace, phir bhi complete nahi.
        assertEquals(
            GeminiLiveProtocol.DownloadDecision.KEEP_WAITING,
            GeminiLiveProtocol.downloadDecision(
                obs(), false, 3_000, timeout,
            ),
        )
        // Timeout par complete ka jhoot nahi.
        assertEquals(
            GeminiLiveProtocol.DownloadDecision.TIMED_OUT,
            GeminiLiveProtocol.downloadDecision(
                obs(active = 1, percent = 90), true, timeout, timeout,
            ),
        )
        // Fail alag se.
        assertEquals(
            GeminiLiveProtocol.DownloadDecision.FAILED,
            GeminiLiveProtocol.downloadDecision(
                obs(failed = 1), true, 20_000, timeout,
            ),
        )
        assertEquals(
            "Download ho raha hai 40%",
            GeminiLiveProtocol.downloadProgressStatus(40),
        )
        assertTrue(
            GeminiLiveProtocol.downloadProgressStatus(null)
                .contains("wait"),
        )
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("DOWNLOAD SABAR"))
        assertTrue(ins.contains("wait_for_download"))
        assertTrue(ins.contains("tap karke khush mat ho"))
        assertTrue(ins.contains("result screen par verify"))
        assertTrue(
            GeminiLiveProtocol.continuationMessage(
                "video download karo", emptyList(), "",
            ).contains("wait_for_download"),
        )
    }

    @Test
    fun permissionStatusParsingAndNoAppKeyboard() {
        val pkg = "com.mobilerun.portal"
        val cls = "com.mobilerun.portal.service.MobilerunAccessibilityService"
        // Full component form.
        assertTrue(
            GeminiLiveProtocol.isAccessibilityServiceEnabled(
                "$pkg/$cls", pkg, cls,
            ),
        )
        // Short form pkg/.Class, dusri services ke sath.
        assertTrue(
            GeminiLiveProtocol.isAccessibilityServiceEnabled(
                "com.other/com.other.Svc:$pkg/.service.MobilerunAccessibilityService",
                pkg, cls,
            ),
        )
        // OFF cases: khali, null, sirf dusri app, ghalat class.
        assertFalse(
            GeminiLiveProtocol.isAccessibilityServiceEnabled("", pkg, cls),
        )
        assertFalse(
            GeminiLiveProtocol.isAccessibilityServiceEnabled(null, pkg, cls),
        )
        assertFalse(
            GeminiLiveProtocol.isAccessibilityServiceEnabled(
                "com.other/com.other.Svc", pkg, cls,
            ),
        )
        assertFalse(
            GeminiLiveProtocol.isAccessibilityServiceEnabled(
                "$pkg/.service.SomeOtherService", pkg, cls,
            ),
        )
        // FreePilot Keyboard wapas (1.0.6): training mein apna
        // keyboard + voice switch lazmi hai.
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("FreePilot Keyboard"))
        assertTrue(ins.contains("switch_keyboard"))
        assertFalse(ins.contains("app ka apna keyboard hai hi nahi"))
    }

    @Test
    fun appCacheResolutionAndAliases() {
        val apps = listOf(
            GeminiLiveProtocol.CachedApp("WhatsApp", "com.whatsapp"),
            GeminiLiveProtocol.CachedApp("YouTube", "com.google.android.youtube"),
            GeminiLiveProtocol.CachedApp(
                "YouTube Music", "com.google.android.apps.youtube.music",
            ),
            GeminiLiveProtocol.CachedApp("Facebook", "com.facebook.katana"),
            GeminiLiveProtocol.CachedApp("Instagram", "com.instagram.android"),
            GeminiLiveProtocol.CachedApp("Google Photos", "com.google.android.apps.photos"),
            GeminiLiveProtocol.CachedApp("ChatGPT", "com.openai.chatgpt"),
            GeminiLiveProtocol.CachedApp("Files by Google", "com.google.android.apps.nbu.files"),
        )
        assertEquals(
            "com.whatsapp",
            GeminiLiveProtocol.resolveApp("WhatsApp", apps)?.packageName,
        )
        assertEquals(
            "com.google.android.apps.youtube.music",
            GeminiLiveProtocol.resolveApp("YT Music", apps)?.packageName,
        )
        assertEquals(
            "com.facebook.katana",
            GeminiLiveProtocol.resolveApp("FB", apps)?.packageName,
        )
        assertEquals(
            "com.instagram.android",
            GeminiLiveProtocol.resolveApp("ig", apps)?.packageName,
        )
        assertEquals(
            "com.google.android.apps.photos",
            GeminiLiveProtocol.resolveApp("Gallery", apps)?.packageName,
        )
        assertEquals(
            "com.openai.chatgpt",
            GeminiLiveProtocol.resolveApp("chatgpt", apps)?.packageName,
        )
        assertEquals(
            null, GeminiLiveProtocol.resolveApp("NoSuchApp", apps),
        )
        assertEquals(null, GeminiLiveProtocol.resolveApp("", apps))
        val compact = GeminiLiveProtocol.compactAppList(apps, maxApps = 3)
        assertEquals("WhatsApp, YouTube, YouTube Music", compact)
    }

    @Test
    fun appFuzzyMatchingYouTubeGoldAndAGInsta() {
        // Exact YouTube/Instagram nahi, matching naam wali apps hain.
        val apps = listOf(
            GeminiLiveProtocol.CachedApp("AGInsta", "com.ag.insta"),
            GeminiLiveProtocol.CachedApp("Threads", "com.instagram.barcelona"),
            GeminiLiveProtocol.CachedApp("YouTube Gold", "app.yt.gold"),
            GeminiLiveProtocol.CachedApp(
                "YouTube Music", "com.google.android.apps.youtube.music",
            ),
            GeminiLiveProtocol.CachedApp("WhatsApp", "com.whatsapp"),
        )
        assertEquals(
            "app.yt.gold",
            GeminiLiveProtocol.resolveApp("YouTube", apps)?.packageName,
        )
        assertEquals(
            "com.ag.insta",
            GeminiLiveProtocol.resolveApp("AG Insta", apps)?.packageName,
        )
        assertEquals(
            "com.ag.insta",
            GeminiLiveProtocol.resolveApp("Instagram", apps)?.packageName,
        )
        assertEquals(
            "com.ag.insta",
            GeminiLiveProtocol.resolveApp("Insta", apps)?.packageName,
        )
        assertEquals(
            "com.google.android.apps.youtube.music",
            GeminiLiveProtocol.resolveApp("YT Music", apps)?.packageName,
        )
        assertEquals(
            null, GeminiLiveProtocol.resolveApp("NoSuchAppXYZ", apps),
        )
        assertTrue(
            GeminiLiveProtocol.nearbyAppNames("YouTub", apps)
                .any { it.contains("YouTube") },
        )
        // Saari apps model ko: 300 cap, 218 kat-ti nahi.
        val many = (1..218).map {
            GeminiLiveProtocol.CachedApp("App$it", "com.com.$it")
        }
        assertTrue(
            GeminiLiveProtocol.compactAppList(many).contains("App218"),
        )
    }

    @Test
    fun touchOverlayAlphaAndSpeedConfig() {
        // Obscured-touch: overlay alpha 0.8 se zyada nahi hona chahiye,
        // warna Android 12+ user touches drop kar deta hai.
        assertTrue(GeminiLiveProtocol.OVERLAY_ALPHA <= 0.8f)
        val flags = GeminiLiveProtocol.OVERLAY_FLAGS
        assertTrue(
            flags and android.view.WindowManager.LayoutParams
                .FLAG_NOT_TOUCHABLE != 0,
        )
        assertTrue(
            flags and android.view.WindowManager.LayoutParams
                .FLAG_NOT_FOCUSABLE != 0,
        )
        // Speed polls tez hain lekin verification wale waits maujood hain.
        assertTrue(GeminiLiveProtocol.FRAME_POLL_MS <= 150)
        assertTrue(GeminiLiveProtocol.WATCHDOG_POLL_MS <= 300)
        assertTrue(GeminiLiveProtocol.FRAME_POLL_MS <= 30)
        assertTrue(GeminiLiveProtocol.WATCHDOG_POLL_MS <= 100)
        assertTrue(GeminiLiveProtocol.TOOL_SETTLE_MS <= 20)
        assertTrue(GeminiLiveProtocol.SCROLL_SEARCH_DURATION_MS == 300L)
        assertTrue(GeminiLiveProtocol.TOOL_SETTLE_MS <= 80)
        assertTrue(GeminiLiveProtocol.SCREEN_CHANGE_POLL_MS <= 50)
        assertTrue(GeminiLiveProtocol.OPEN_APP_POLL_MS <= 50)
        // Human touch, speed compromise baghair.
        assertTrue(GeminiLiveProtocol.TAP_DURATION_MS in 80..120)
        assertTrue(GeminiLiveProtocol.CAMERA_TAP_DURATION_MS in 120..150)
        assertTrue(GeminiLiveProtocol.TAP_DRIFT_PX in 2..4)
    }

    @Test
    fun ownAppGuardDoneHonestyAndErrorText() {
        val own = "com.mobilerun.portal"
        // Camera task mein apni app kholna block.
        assertTrue(
            GeminiLiveProtocol.shouldBlockOwnApp(
                own, own,
                "Camera open karo aur selfie camera aur mere sir ke upar hand bana do",
            ),
        )
        // User specifically apni app kahe to allow.
        assertFalse(
            GeminiLiveProtocol.shouldBlockOwnApp(
                own, own, "FreePilot Live app kholo",
            ),
        )
        assertFalse(
            GeminiLiveProtocol.shouldBlockOwnApp(
                "com.whatsapp", own, "WhatsApp kholo",
            ),
        )
        // Done honesty: action task, koi successful action nahi -> reject.
        assertTrue(
            GeminiLiveProtocol.shouldRejectDone(
                "Camera open karo selfie flip karo", 0,
            ),
        )
        assertFalse(
            GeminiLiveProtocol.shouldRejectDone(
                "Camera open karo selfie flip karo", 2,
            ),
        )
        assertFalse(
            GeminiLiveProtocol.shouldRejectDone("Tumhara naam kya hai", 0),
        )
        // Error kabhi null nahi.
        assertEquals(
            "NullPointerException",
            GeminiLiveProtocol.errorText(NullPointerException()),
        )
        assertEquals(
            "asal wajah",
            GeminiLiveProtocol.errorText(IllegalStateException("asal wajah")),
        )
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("APNI APP"))
        assertTrue(ins.contains("flip_camera LAZMI"))
        assertTrue(ins.contains("hand bana do"))
    }

    @Test
    fun flipCandidateScoringBroad() {
        fun cand(
            index: Int, label: String, rect: GeminiLiveProtocol.IntRect,
            viewId: String? = null,
        ) = GeminiLiveProtocol.CameraCandidate(
            index, label, viewId, rect, clickable = true, editable = false,
        )
        val selfie = cand(
            1, "Selfie camera", GeminiLiveProtocol.IntRect(900, 2050, 1020, 2170),
        )
        val switchId = cand(
            2, "ImageButton", GeminiLiveProtocol.IntRect(60, 2050, 180, 2170),
            viewId = "com.camera:id/switch_camera",
        )
        val bottomIcon = cand(
            3, "ImageButton", GeminiLiveProtocol.IntRect(900, 2050, 1020, 2170),
        )
        val gallery = cand(
            4, "Gallery thumbnail", GeminiLiveProtocol.IntRect(60, 2050, 180, 2170),
        )
        val shutter = cand(
            5, "Capture", GeminiLiveProtocol.IntRect(440, 2000, 640, 2200),
        )
        val ranked = GeminiLiveProtocol.flipCandidatesRanked(
            listOf(gallery, shutter, bottomIcon, switchId, selfie),
            1080, 2400,
        )
        // Selfie/switch label wale pehle, gallery/shutter kabhi nahi.
        assertEquals(1, ranked.first().index)
        assertTrue(ranked.any { it.index == 2 })
        assertTrue(ranked.any { it.index == 3 })
        assertFalse(ranked.any { it.index == 4 })
        assertFalse(ranked.any { it.index == 5 })
        assertEquals(
            1,
            GeminiLiveProtocol.pickFlip(
                listOf(gallery, selfie), 1080, 2400,
            )?.index,
        )
    }

    @Test
    fun settingsIntentMappingAndExpertPlaybook() {
        assertEquals(
            "android.intent.action.SET_WALLPAPER",
            GeminiLiveProtocol.settingsActionFor("wallpaper"),
        )
        assertEquals(
            "android.settings.SOUND_SETTINGS",
            GeminiLiveProtocol.settingsActionFor("ringtone"),
        )
        assertEquals(
            "android.settings.DISPLAY_SETTINGS",
            GeminiLiveProtocol.settingsActionFor("dark mode"),
        )
        assertEquals(
            "android.settings.SETTINGS",
            GeminiLiveProtocol.settingsActionFor("kuch bhi"),
        )
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("MOBILE EXPERT"))
        assertTrue(ins.contains("open_settings"))
        assertTrue(ins.contains("One UI"))
        assertTrue(ins.contains("HyperOS"))
        assertTrue(ins.contains("Factory reset"))
        val names = GeminiLiveProtocol.functionDeclarations()
            .let { arr -> (0 until arr.length()).map { arr.getJSONObject(it).getString("name") } }
        assertTrue(names.contains("open_settings"))
        assertTrue(GeminiLiveProtocol.toolSchemaErrors(
            GeminiLiveProtocol.functionDeclarations(),
        ).isEmpty())
    }

    @Test
    fun emailFieldPurposeGuardAndVerify() {
        val to = GeminiLiveProtocol.classifyField(
            "To", null, "com.google.android.gm:id/to", 33,
        )
        val subject = GeminiLiveProtocol.classifyField(
            null, "Subject", "com.google.android.gm:id/subject", 1,
        )
        val body = GeminiLiveProtocol.classifyField(
            null, "Compose email", "com.google.android.gm:id/body", 1,
        )
        assertEquals(GeminiLiveProtocol.FieldPurpose.TO, to)
        assertEquals(GeminiLiveProtocol.FieldPurpose.SUBJECT, subject)
        assertEquals(GeminiLiveProtocol.FieldPurpose.BODY, body)
        // Address body mein / content To mein = GALAT FIELD.
        assertTrue(
            GeminiLiveProtocol.fieldMismatch(
                "zohaib@example.com", body,
            )!!.contains("GALAT FIELD"),
        )
        assertTrue(
            GeminiLiveProtocol.fieldMismatch(
                "Assalamualaikum, kal meeting hai aur report bhi " +
                    "bhej raha hun, tafseel ye hai ke kaam ho gaya",
                to,
            )!!.contains("GALAT FIELD"),
        )
        assertEquals(
            null,
            GeminiLiveProtocol.fieldMismatch("zohaib@example.com", to),
        )
        assertEquals(
            null,
            GeminiLiveProtocol.fieldMismatch("Kal meeting hai", body),
        )
        // Swapped fields detect.
        val swapped = listOf(
            GeminiLiveProtocol.EmailFieldSnapshot(
                to, "Assalamualaikum kal meeting hai tafseel ke sath",
            ),
            GeminiLiveProtocol.EmailFieldSnapshot(
                subject, "Meeting",
            ),
            GeminiLiveProtocol.EmailFieldSnapshot(
                body, "zohaib@example.com",
            ),
        )
        assertTrue(GeminiLiveProtocol.isEmailCompose(swapped))
        assertTrue(
            GeminiLiveProtocol.emailFieldIssues(swapped)
                .any { it.contains("SWAPPED") },
        )
        val good = listOf(
            GeminiLiveProtocol.EmailFieldSnapshot(
                to, "zohaib@example.com",
            ),
            GeminiLiveProtocol.EmailFieldSnapshot(subject, "Meeting"),
            GeminiLiveProtocol.EmailFieldSnapshot(
                body, "Kal meeting hai",
            ),
        )
        assertTrue(GeminiLiveProtocol.emailFieldIssues(good).isEmpty())
        // Element list mein purpose saaf ata hai.
        val text = GeminiLiveProtocol.formatElements(
            listOf(
                GeminiLiveProtocol.ElementSummary(
                    1, "To", "EditText", true, false,
                    viewId = "x:id/to", hint = "Recipients",
                ),
                GeminiLiveProtocol.ElementSummary(
                    2, "", "EditText", true, false,
                    viewId = "x:id/body", hint = "Compose email",
                ),
            ),
        )
        assertTrue(text.contains("[input:TO]"))
        assertTrue(text.contains("[input:BODY]"))
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("verify_fields"))
        assertTrue(ins.contains("GALAT FIELD"))
        val names = GeminiLiveProtocol.functionDeclarations()
            .let { arr ->
                (0 until arr.length()).map {
                    arr.getJSONObject(it).getString("name")
                }
            }
        assertTrue(names.contains("verify_fields"))
        assertTrue(names.contains("set_brightness"))
    }

    @Test
    fun appExactMatchInstagramThreadsChromeCamera() {
        val apps = listOf(
            GeminiLiveProtocol.CachedApp(
                "Threads", "com.instagram.barcelona",
            ),
            GeminiLiveProtocol.CachedApp(
                "Instagram", "com.instagram.android",
            ),
            GeminiLiveProtocol.CachedApp(
                "Chrome Beta", "com.chrome.beta",
            ),
            GeminiLiveProtocol.CachedApp(
                "Chrome", "com.android.chrome",
            ),
            GeminiLiveProtocol.CachedApp(
                "Camera", "com.motorola.camera3",
            ),
            GeminiLiveProtocol.CachedApp(
                "GCam", "com.google.android.GoogleCamera",
            ),
        )
        assertEquals(
            "com.instagram.android",
            GeminiLiveProtocol.resolveApp("Instagram", apps)?.packageName,
        )
        assertEquals(
            "com.instagram.android",
            GeminiLiveProtocol.resolveApp("IG", apps)?.packageName,
        )
        assertEquals(
            "com.instagram.barcelona",
            GeminiLiveProtocol.resolveApp("Threads", apps)?.packageName,
        )
        assertEquals(
            "com.android.chrome",
            GeminiLiveProtocol.resolveApp("Chrome", apps)?.packageName,
        )
        assertEquals(
            "com.chrome.beta",
            GeminiLiveProtocol.resolveApp("Chrome Beta", apps)?.packageName,
        )
        assertEquals(
            "com.motorola.camera3",
            GeminiLiveProtocol.resolveApp("Camera", apps)?.packageName,
        )
        assertEquals(
            "com.google.android.GoogleCamera",
            GeminiLiveProtocol.resolveApp("GCam", apps)?.packageName,
        )
        // Sirf Threads installed ho to Instagram maangne par wahi nahi milega.
        val onlyThreads = listOf(apps[0])
        assertEquals(
            null,
            GeminiLiveProtocol.resolveApp("Instagram", onlyThreads),
        )
    }

    @Test
    fun pasteSemanticsBrightnessChecklistCorrection() {
        assertEquals(
            GeminiLiveProtocol.PasteSource.SPOKEN_WORDS,
            GeminiLiveProtocol.decidePasteSource(
                "ye words likho", "ye likho paste karo ye words likho",
            ),
        )
        assertEquals(
            GeminiLiveProtocol.PasteSource.CLIPBOARD,
            GeminiLiveProtocol.decidePasteSource(
                "", "jo copy hai wo paste karo",
            ),
        )
        assertEquals(
            GeminiLiveProtocol.PasteSource.CLIPBOARD,
            GeminiLiveProtocol.decidePasteSource(
                "stale old text", "jo copy hai wo paste karo",
            ),
        )
        assertEquals(
            GeminiLiveProtocol.PasteSource.CLIPBOARD,
            GeminiLiveProtocol.decidePasteSource("", "paste karo"),
        )
        assertEquals(255, GeminiLiveProtocol.brightnessPercentToSystem(100))
        assertEquals(100, GeminiLiveProtocol.brightnessSystemToPercent(255))
        assertEquals(
            75,
            GeminiLiveProtocol.targetBrightnessPercent(null, "barhao", 50),
        )
        assertEquals(
            25,
            GeminiLiveProtocol.targetBrightnessPercent(null, "ghatao", 50),
        )
        assertEquals(
            80,
            GeminiLiveProtocol.targetBrightnessPercent(80, "", 50),
        )
        val point = GeminiLiveProtocol.brightnessSliderPoint(
            GeminiLiveProtocol.IntRect(100, 500, 900, 560), 50,
        )
        assertEquals(500, point.x)
        val checklist = GeminiLiveProtocol.splitTaskChecklist(
            "WhatsApp kholo, student group kholo aur message bhejo " +
                "phir YouTube par lofi chalao",
        )
        assertTrue(checklist.size >= 3)
        val cont = GeminiLiveProtocol.continuationMessage(
            "WhatsApp kholo, message bhejo aur phir photo download karo",
            emptyList(), "",
        )
        assertTrue(cont.contains("checklist"))
        assertTrue(
            GeminiLiveProtocol.isCorrectionInstruction(
                "nahi, ye galat kar rahe ho is tarah karo",
            ),
        )
        assertFalse(
            GeminiLiveProtocol.isCorrectionInstruction(
                "WhatsApp kholo aur message bhejo",
            ),
        )
        val update = GeminiLiveProtocol.correctionTaskUpdate(
            "email bhejo", "nahi address upar likho",
        )
        assertTrue(update.contains("first priority"))
        assertTrue(update.contains("repeat mat karo"))
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("CORRECTION FIRST PRIORITY"))
        assertTrue(ins.contains("split_screen tool LAZMI"))
        assertTrue(ins.contains("background"))
        assertTrue(ins.contains("set_brightness"))
        assertTrue(ins.contains("PASTE SOURCE"))
    }

    @Test
    fun motoFlipAndAdNavPolicy() {
        assertTrue(
            GeminiLiveProtocol.isMotoCameraPackage(
                "com.motorola.camera3",
            ),
        )
        assertFalse(
            GeminiLiveProtocol.isMotoCameraPackage(
                "com.google.android.GoogleCamera",
            ),
        )
        fun cand(
            index: Int, label: String,
            rect: GeminiLiveProtocol.IntRect,
            viewId: String? = null, pkg: String? = "com.motorola.camera3",
            clickable: Boolean = true,
        ) = GeminiLiveProtocol.CameraCandidate(
            index, label, viewId, rect, clickable, false, pkg,
        )
        val motoFlip = cand(
            1, "", GeminiLiveProtocol.IntRect(920, 2050, 1040, 2170),
            viewId = "com.motorola.camera3:id/camera_switch",
            clickable = false,
        )
        val modePhoto = cand(
            2, "Photo", GeminiLiveProtocol.IntRect(430, 1900, 650, 2000),
        )
        val gallery = cand(
            3, "Gallery", GeminiLiveProtocol.IntRect(60, 2050, 180, 2170),
        )
        val ranked = GeminiLiveProtocol.flipCandidatesRanked(
            listOf(modePhoto, gallery, motoFlip), 1080, 2400,
        )
        assertEquals(1, ranked.first().index)
        assertFalse(ranked.any { it.index == 2 })
        // Ad redirect: browser + Play Store, user browser task na ho to.
        assertTrue(
            GeminiLiveProtocol.isUnexpectedNavigation(
                "com.whatsapp", "com.android.chrome",
                "WhatsApp par message bhejo",
            ),
        )
        assertTrue(
            GeminiLiveProtocol.isUnexpectedNavigation(
                "com.whatsapp", "com.android.vending",
                "WhatsApp par message bhejo",
            ),
        )
        assertFalse(
            GeminiLiveProtocol.isUnexpectedNavigation(
                "com.whatsapp", "com.android.chrome",
                "Chrome mein website kholo example.com",
            ),
        )
        assertFalse(
            GeminiLiveProtocol.isUnexpectedNavigation(
                "com.whatsapp", "com.android.vending",
                "Play Store se app install karo",
            ),
        )
    }

    @Test
    fun languageLatestUtteranceAndHearingHints() {
        assertTrue(
            GeminiLiveProtocol.latestLanguageNote(
                "WhatsApp kholo aur student group mein message bhejo",
            ).contains("Roman Urdu"),
        )
        assertTrue(
            GeminiLiveProtocol.latestLanguageNote(
                "Now open YouTube and play lofi music please",
            ).contains("English"),
        )
        assertTrue(
            GeminiLiveProtocol.latestLanguageNote(
                "اب والیوم بڑھا دو",
            ).contains("Urdu/Arabic"),
        )
        val hints = GeminiLiveProtocol.hearingHintsContext(
            listOf("WhatsApp", "Instagram", "Threads"),
        )
        assertTrue(hints.contains("student group"))
        assertTrue(hints.contains("guess submit mat karo"))
        assertTrue(hints.contains("akhri baat wali language"))
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("LANGUAGE = AKHRI BAAT WALI"))
        assertTrue(ins.contains("Purani language par atke rehna MANA"))
        // Koi fixed languageCode lock nahi: setup auto language hai.
        val setup = GeminiLiveProtocol.setupMessage("gemini-4-live", true)
        assertFalse(setup.contains("languageCode"))
        val cont = GeminiLiveProtocol.continuationMessage(
            "Now open YouTube and play lofi", emptyList(), "",
        )
        assertTrue(cont.contains("reply in English"))
    }

    @Test
    fun ramblerGradeUnderstandingTraining() {
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("RAMBLER-GRADE SAMAJH"))
        assertTrue(ins.contains("PixelBoard Rambler"))
        assertTrue(ins.contains("dusra wala"))
        assertTrue(ins.contains("Punjabi"))
        assertTrue(ins.contains("matlab kabhi badlo mat"))
        assertTrue(ins.contains("guess karke submit mat karo"))
    }

    private fun el(
        index: Int, label: String, cx: Int, cy: Int,
        clickable: Boolean = true, viewId: String? = null,
    ) = GeminiLiveProtocol.ElementSummary(
        index = index, label = label, className = "android.widget.Button",
        editable = false, scrollable = false, viewId = viewId,
        rect = GeminiLiveProtocol.IntRect(cx - 60, cy - 30, cx + 60, cy + 30),
        clickable = clickable,
    )

    @Test
    fun screenDiffDetectsNewCenterDialog() {
        // WhatsApp: select+send ke baad center mein naya option aya.
        val prev = listOf(
            el(1, "Photo", 200, 400), el(2, "Send", 950, 2100),
        )
        val curr = listOf(
            el(1, "Photo", 200, 400), el(5, "Send to Ahmed", 540, 1200),
            el(6, "Add caption", 540, 1400),
        )
        val diff = GeminiLiveProtocol.diffElements(prev, curr, 1080, 2400)
        assertEquals(listOf(5, 6), diff.newElements.map { it.index })
        assertEquals(listOf("Send"), diff.goneLabels)
        assertEquals(5, diff.centerDialog?.index)
        val note = GeminiLiveProtocol.screenChangeNote(diff, 1080, 2400)!!
        assertTrue(note.contains("CENTER MEIN NAYA OPTION/DIALOG AYA"))
        assertTrue(note.contains("'Send to Ahmed' index 5"))
        assertTrue(note.contains("SCREEN PAR NAYA OPTION AYA"))
        assertTrue(note.contains("Yehi agla step hai"))
        val wrapped = GeminiLiveProtocol.toolResultWithScreen(
            "tapped", note, "5: Send to Ahmed @500,500",
        )
        assertTrue(wrapped.contains("--- SCREEN CHANGE ---"))
        assertTrue(wrapped.contains("--- NAYI SCREEN ---"))
    }

    @Test
    fun screenDiffNoChangeNoNoteAndEdgeButtonNotDialog() {
        val prev = listOf(el(1, "Search", 900, 200))
        val same = GeminiLiveProtocol.diffElements(prev, prev, 1080, 2400)
        assertTrue(same.newElements.isEmpty())
        assertEquals(null, GeminiLiveProtocol.screenChangeNote(same, 1080, 2400))
        // Kinare par aya naya button dialog nahi, lekin naya option hai.
        val curr = prev + el(9, "Download", 980, 300)
        val diff = GeminiLiveProtocol.diffElements(prev, curr, 1080, 2400)
        assertEquals(null, diff.centerDialog)
        val note = GeminiLiveProtocol.screenChangeNote(diff, 1080, 2400)!!
        assertTrue(note.contains("'Download' index 9"))
        assertFalse(note.contains("CENTER MEIN"))
    }

    @Test
    fun screenPushDebouncePolicy() {
        assertFalse(GeminiLiveProtocol.shouldPushScreenChange(false, true, 5000))
        assertFalse(GeminiLiveProtocol.shouldPushScreenChange(true, false, 5000))
        assertFalse(GeminiLiveProtocol.shouldPushScreenChange(true, true, 30))
        assertTrue(GeminiLiveProtocol.shouldPushScreenChange(true, true, 60))
        assertEquals(40L, GeminiLiveProtocol.SCREEN_PUSH_DEBOUNCE_MS)
    }

    @Test
    fun fastScrollSpec() {
        val big = GeminiLiveProtocol.verticalScrollSpec(
            "down", "bara", 1080, 2400,
        )
        assertEquals(170L, big.durationMs)
        assertTrue(big.distancePx >= 2400 * 70 / 100)
        assertTrue(big.from.y > big.to.y) // finger up = content down-scroll
        val small = GeminiLiveProtocol.verticalScrollSpec(
            "down", "chhota", 1080, 2400,
        )
        assertEquals(140L, small.durationMs)
        assertTrue(small.distancePx < big.distancePx)
        val up = GeminiLiveProtocol.verticalScrollSpec("up", null, 1080, 2400)
        assertTrue(up.from.y < up.to.y)
        assertEquals(170L, up.durationMs) // default bara
        // Container ke andar hi rahe.
        val rect = GeminiLiveProtocol.IntRect(0, 1000, 1080, 1600)
        val inside = GeminiLiveProtocol.verticalScrollSpec(
            "down", "bara", 1080, 2400, rect,
        )
        assertTrue(inside.from.y in 1000..1600 && inside.to.y in 1000..1600)
        // Horizontal bara zyada door jata hai chhota se.
        val (bf, bt) = GeminiLiveProtocol.horizontalScrollPoints(
            null, "left", 1080, 2400, "bara",
        )
        val (sf, st) = GeminiLiveProtocol.horizontalScrollPoints(
            null, "left", 1080, 2400, "chhota",
        )
        assertTrue(bf.x - bt.x > sf.x - st.x)
        // Tool declaration mein amount hai.
        val decls = GeminiLiveProtocol.functionDeclarations()
        val scroll = (0 until decls.length()).map { decls.getJSONObject(it) }
            .first { it.getString("name") == "scroll" }
        assertTrue(
            scroll.getJSONObject("parameters").getJSONObject("properties")
                .has("amount"),
        )
    }

    @Test
    fun watchdogAndFrameFastAfterScreenChange() {
        // Naya option aya, model chup: 800ms par nudge.
        assertFalse(
            GeminiLiveProtocol.shouldNudge(
                true, 500, 0, false, false, false, false,
                screenChanged = true,
            ),
        )
        assertTrue(
            GeminiLiveProtocol.shouldNudge(
                true, 600, 0, false, false, false, false,
                screenChanged = true,
            ),
        )
        assertEquals(
            600L, GeminiLiveProtocol.nudgeThresholdMs(3, false, true),
        )
        // Task ke doran changed frame 400ms, idle 1000ms.
        val smart = GeminiLiveProtocol.FrameMode.SMART
        assertTrue(
            GeminiLiveProtocol.shouldSendFrame(
                smart, true, 400, false, false, taskActive = true,
            ),
        )
        assertFalse(
            GeminiLiveProtocol.shouldSendFrame(
                smart, true, 400, false, false, taskActive = false,
            ),
        )
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("SCREEN CHANGE AWARENESS"))
        assertTrue(ins.contains("CENTER MEIN NAYA OPTION"))
        assertTrue(ins.contains("WhatsApp send flow"))
        assertTrue(ins.contains("amount='bara'"))
    }

    @Test
    fun checkpointAndAdLoopDetection() {
        // Link paste + search checkpoints bante hain, fail par nahi.
        assertEquals(
            "link paste ho gaya",
            GeminiLiveProtocol.checkpointForTool(
                "paste", "{text=https://example.com/v}", "paste ho gaya",
            ),
        )
        assertEquals(
            "search submit (enter) ho gaya",
            GeminiLiveProtocol.checkpointForTool(
                "press_enter", "{}", "enter pressed via ime",
            ),
        )
        assertEquals(
            null,
            GeminiLiveProtocol.checkpointForTool(
                "paste", "{text=https://x}", "paste fail",
            ),
        )
        var cps = GeminiLiveProtocol.updateCheckpoints(
            emptyList(), "link paste ho gaya",
        )
        cps = GeminiLiveProtocol.updateCheckpoints(
            cps, "search submit (enter) ho gaya",
        )
        cps = GeminiLiveProtocol.updateCheckpoints(cps, "link paste ho gaya")
        assertEquals(2, cps.size) // dedupe
        val recap = GeminiLiveProtocol.checkpointRecap(cps)
        assertTrue(recap.contains("HO CHUKA"))
        assertTrue(recap.contains("dobara NAHI"))
        // Ad recovery message: ek back, wahin se resume, repeat mana.
        val msg = GeminiLiveProtocol.adRecoveryMessage(
            "com.android.chrome", cps, 1,
        )
        assertTrue(msg.contains("AD CUT"))
        assertTrue(msg.contains("EK back"))
        assertTrue(msg.contains("WAHIN se"))
        assertTrue(msg.contains("HO CHUKA"))
        assertFalse(msg.contains("AD TRAP"))
        val msg2 = GeminiLiveProtocol.adRecoveryMessage(
            "com.android.chrome", cps, 2,
        )
        assertTrue(msg2.contains("AD TRAP LOOP"))
        assertTrue(msg2.contains("press_enter"))
        // Loop detection: wahi step ad ke baad repeat.
        val sig = GeminiLiveProtocol.toolSignature(
            "paste", "{text=https://example.com/v}",
        )
        assertTrue(
            GeminiLiveProtocol.detectStepLoop(
                listOf(sig, "tap_element:search", sig), 1,
            ),
        )
        assertFalse(
            GeminiLiveProtocol.detectStepLoop(listOf(sig, sig), 0),
        )
        assertFalse(
            GeminiLiveProtocol.detectStepLoop(
                listOf(sig, "press_enter:"), 2,
            ),
        )
        // Watchdog recap mein checkpoint ata hai.
        val cont = GeminiLiveProtocol.continuationMessage(
            "link download karo", emptyList(), "", cps,
        )
        assertTrue(cont.contains("HO CHUKA"))
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("AD LOOP / CHECKPOINT RESUME"))
        assertTrue(ins.contains("press_enter PEHLE"))
        assertTrue(ins.contains("start se dobara karna MANA"))
    }

    @Test
    fun oneShotRepeatGuard() {
        val ins = "photo kheincho aur Chrome website pe jao"
        assertFalse(
            GeminiLiveProtocol.shouldBlockRepeat("take_photo", 0, 0, ins),
        )
        assertTrue(
            GeminiLiveProtocol.shouldBlockRepeat("take_photo", 1, 1, ins),
        )
        assertTrue(
            GeminiLiveProtocol.shouldBlockRepeat("tap_send", 1, 1, ins),
        )
        // Multiple manga ho to ijazat.
        assertFalse(
            GeminiLiveProtocol.shouldBlockRepeat(
                "take_photo", 1, 1, "2 photo kheincho",
            ),
        )
        // Scroll cap raised to 8 for long pages; wait/poll tools never blocked.
        assertFalse(
            GeminiLiveProtocol.shouldBlockRepeat("scroll", 7, 7, ins),
        )
        assertTrue(
            GeminiLiveProtocol.shouldBlockRepeat("scroll", 8, 8, ins),
        )
        assertFalse(
            GeminiLiveProtocol.shouldBlockRepeat("wait", 10, 10, ins),
        )
        val msg = GeminiLiveProtocol.repeatBlockMessage(
            "take_photo", listOf("photo le li gayi"), ins,
        )
        assertTrue(msg.contains("YE HO CHUKA HAI"))
        assertTrue(msg.contains("Chrome"))
        val text = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(text.contains("ONE-SHOT, REPEAT MANA"))
        assertTrue(text.contains("gallery/thumbnail button"))
    }

    @Test
    fun flipGalleryExclusionStrict() {
        fun cand(
            index: Int, label: String, rect: GeminiLiveProtocol.IntRect,
            viewId: String? = null, cls: String = "android.widget.ImageButton",
        ) = GeminiLiveProtocol.CameraCandidate(
            index, label, viewId, rect, true, false,
            "com.motorola.camera3", cls,
        )
        // Flip left labeled, gallery right thumbnail: flip hi chuna jaye.
        val flip = cand(
            1, "Switch camera",
            GeminiLiveProtocol.IntRect(60, 2050, 180, 2170),
        )
        val gallery = cand(
            2, "Gallery thumbnail",
            GeminiLiveProtocol.IntRect(900, 2050, 1020, 2170),
        )
        val preview = cand(
            3, "Photo preview",
            GeminiLiveProtocol.IntRect(900, 2050, 1020, 2170),
        )
        val ranked = GeminiLiveProtocol.flipCandidatesRanked(
            listOf(gallery, preview, flip), 1080, 2400,
        )
        assertEquals(listOf(1), ranked.map { it.index })
        // Bina label dono kinare icon (flip+gallery pair): andaza tap nahi.
        val leftIcon = cand(
            4, "", GeminiLiveProtocol.IntRect(60, 2050, 180, 2170),
        )
        val rightIcon = cand(
            5, "", GeminiLiveProtocol.IntRect(900, 2050, 1020, 2170),
        )
        assertTrue(
            GeminiLiveProtocol.flipCandidatesRanked(
                listOf(leftIcon, rightIcon), 1080, 2400,
            ).isEmpty(),
        )
        // Thumbnail jaisi ImageView bottom par flip nahi.
        val thumb = cand(
            6, "", GeminiLiveProtocol.IntRect(900, 2050, 1020, 2170),
            cls = "android.widget.ImageView",
        )
        assertEquals(
            null, GeminiLiveProtocol.scoreFlip(thumb, 1080, 2400),
        )
    }

    @Test
    fun readScreenToolAndTraining() {
        val names = GeminiLiveProtocol.functionDeclarations()
            .let { arr ->
                (0 until arr.length()).map {
                    arr.getJSONObject(it).getString("name")
                }
            }
        assertTrue(names.contains("read_screen"))
        assertTrue(
            GeminiLiveProtocol.toolSchemaErrors(
                GeminiLiveProtocol.functionDeclarations(),
            ).isEmpty(),
        )
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("SCREEN ANALYZE + CROSS-APP"))
        assertTrue(ins.contains("read_screen"))
        assertTrue(ins.contains("YouTube"))
        assertTrue(ins.contains("guess kabhi nahi"))
    }

    @Test
    fun answerBoxFormattingAndTools() {
        val formatted = GeminiLiveProtocol.formatAnswer(
            "Song", "- Title: ABC\n* Artist: XYZ\n1. Play karo",
        )
        assertTrue(formatted.startsWith("Song\n"))
        assertTrue(formatted.contains("• Title: ABC"))
        assertTrue(formatted.contains("• Artist: XYZ"))
        assertTrue(formatted.contains("1. Play karo"))
        assertEquals(
            "jawab",
            GeminiLiveProtocol.formatAnswer("", "jawab"),
        )
        assertTrue(
            GeminiLiveProtocol.answerFileName("Song Info!", 123L)
                .startsWith("freepilot-song-info-123"),
        )
        val names = GeminiLiveProtocol.functionDeclarations()
            .let { arr ->
                (0 until arr.length()).map {
                    arr.getJSONObject(it).getString("name")
                }
            }
        assertTrue(
            names.containsAll(
                listOf("show_answer", "save_answer", "share_answer"),
            ),
        )
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("ANSWER BOX"))
        assertTrue(ins.contains("save_answer"))
        assertTrue(ins.contains("email kar do"))
        assertTrue(ins.contains("NARRATION SIRF END PAR"))
        assertTrue(ins.contains("ROKO + NAYA KAAM"))
        assertTrue(ins.contains("sirf END par ek chhoti line"))
        assertFalse(ins.contains("2-3 dafa"))
        assertTrue(ins.contains("search kar raha hun"))
    }

    @Test
    fun doneOnceThenSilenceNoIdleFrames() {
        val smart = GeminiLiveProtocol.FrameMode.SMART
        val fps = GeminiLiveProtocol.FrameMode.FPS1
        // Done ke baad idle: heartbeat frame bhi nahi, changed bhi nahi,
        // after-tool bhi nahi. Yahi har 5s 'music chala diya' bulwata tha.
        assertFalse(
            GeminiLiveProtocol.shouldSendFrame(
                smart, false, 60000, false, false, taskActive = false,
            ),
        )
        assertFalse(
            GeminiLiveProtocol.shouldSendFrame(
                smart, true, 60000, false, false, taskActive = false,
            ),
        )
        assertFalse(
            GeminiLiveProtocol.shouldSendFrame(
                smart, true, 60000, true, false, taskActive = false,
            ),
        )
        assertFalse(
            GeminiLiveProtocol.shouldSendFrame(
                fps, true, 60000, false, false, taskActive = false,
            ),
        )
        // Explicit check par idle mein bhi frame jayega.
        assertTrue(
            GeminiLiveProtocol.shouldSendFrame(
                smart, false, 400, false, true, taskActive = false,
            ),
        )
        // Watchdog done ke baad (taskActive=false) kabhi nahi.
        assertFalse(
            GeminiLiveProtocol.shouldNudge(
                false, 60000, 0, false, false, false, false,
                screenChanged = true,
            ),
        )
        // Duplicate completion jumla roko, user bolay to nahi.
        assertTrue(
            GeminiLiveProtocol.isDuplicateSpeech(
                "Music chala diya hai.", "music chala diya hai",
                5000, userSpokeSince = false,
            ),
        )
        assertTrue(
            GeminiLiveProtocol.isDuplicateSpeech(
                "Music chala diya hai", "Music chala diya hai bhai",
                5000, userSpokeSince = false,
            ),
        )
        assertFalse(
            GeminiLiveProtocol.isDuplicateSpeech(
                "Music chala diya hai", "Music chala diya hai",
                5000, userSpokeSince = true,
            ),
        )
        assertFalse(
            GeminiLiveProtocol.isDuplicateSpeech(
                "Music chala diya hai", "Volume barha diya hai",
                5000, userSpokeSince = false,
            ),
        )
        // Foran (500ms) wala repeat bhi duplicate hai (1.0.8).
        assertTrue(
            GeminiLiveProtocol.isDuplicateSpeech(
                "Music chala diya hai", "Music chala diya hai",
                500, userSpokeSince = false,
            ),
        )
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("DONE EK DAFA, PHIR KHAMOSHI"))
        assertTrue(ins.contains("har chand second baad repeat karna MANA"))
        assertTrue(ins.contains("music/video chal raha ho"))
    }

    @Test
    fun cameraTagsAndFrontBackState() {
        fun el(
            index: Int, label: String, viewId: String? = null,
        ) = GeminiLiveProtocol.ElementSummary(
            index, label, "android.widget.ImageButton", false, false,
            viewId = viewId,
            rect = GeminiLiveProtocol.IntRect(0, 2000, 160, 2160),
            clickable = true,
        )
        val flipToFront = el(3, "Switch to front camera")
        val shutter = el(4, "Take photo")
        val gallery = el(5, "Gallery thumbnail")
        assertEquals("[FLIP]", GeminiLiveProtocol.cameraTag(flipToFront))
        assertEquals("[SHUTTER]", GeminiLiveProtocol.cameraTag(shutter))
        assertEquals("[GALLERY]", GeminiLiveProtocol.cameraTag(gallery))
        // Switch TO front = abhi BACK hai.
        assertEquals(
            GeminiLiveProtocol.CameraFacing.BACK,
            GeminiLiveProtocol.cameraState(
                listOf(flipToFront, shutter, gallery),
            ).facing,
        )
        // Switch TO back = abhi FRONT hai.
        assertEquals(
            GeminiLiveProtocol.CameraFacing.FRONT,
            GeminiLiveProtocol.cameraState(
                listOf(el(3, "Switch to back camera")),
            ).facing,
        )
        assertEquals(
            GeminiLiveProtocol.CameraFacing.UNKNOWN,
            GeminiLiveProtocol.cameraState(listOf(shutter)).facing,
        )
        // Flip ke baad facing ulta, label na mile tab bhi.
        assertEquals(
            GeminiLiveProtocol.CameraFacing.FRONT,
            GeminiLiveProtocol.facingAfterFlip(
                GeminiLiveProtocol.CameraFacing.BACK, listOf(shutter),
            ).facing,
        )
        // Element list mein tag + Camera state line.
        val text = GeminiLiveProtocol.formatElements(
            listOf(flipToFront, shutter, gallery),
            screenW = 1080, screenH = 2400,
        )
        assertTrue(text.contains("[FLIP]"))
        assertTrue(text.contains("[SHUTTER]"))
        assertTrue(text.contains("[GALLERY]"))
        assertTrue(text.contains("Camera state: BACK"))
        assertTrue(text.contains("[FLIP] button index 3"))
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("CAMERA FRONT/BACK PEHCHAN"))
        assertTrue(ins.contains("do gol teer"))
        assertTrue(ins.contains("pehle se FRONT ho to flip MAT karo"))
        assertTrue(ins.contains("SELFIE BOLA JAYE TO FRONT CAMERA LAZMI KHOLO"))
        assertTrue(ins.contains("khud se announce mat karo"))
        assertTrue(ins.contains("TAB hi batao"))
    }
    @Test
    fun stopAndNewTaskExtractsNewTask() {
        assertEquals(
            "WhatsApp kholo aur student group kholo",
            GeminiLiveProtocol.extractNewTaskAfterStop(
                "Is kaam ko rok do aur WhatsApp kholo aur student group kholo",
            ),
        )
        assertEquals(
            "YouTube par music chalao",
            GeminiLiveProtocol.extractNewTaskAfterStop(
                "Stop karo, YouTube par music chalao",
            ),
        )
        assertEquals(
            null,
            GeminiLiveProtocol.extractNewTaskAfterStop("Ruk jao"),
        )
        assertEquals(
            null,
            GeminiLiveProtocol.extractNewTaskAfterStop(
                "WhatsApp kholo",
            ),
        )
    }

    @Test
    fun repetitionRootCauseOwnScreenQaWatchdogCenterAndVpnDone() {
        val own = "com.mobilerun.portal"
        // Apni app foreground: screen push/frame/diff suppress.
        assertTrue(
            GeminiLiveProtocol.shouldSuppressOwnScreen(
                own, own, "Max VPN connect karo aur whoer.net search karo",
            ),
        )
        assertFalse(
            GeminiLiveProtocol.shouldSuppressOwnScreen(
                "nexa.vpn", own, "Max VPN connect karo",
            ),
        )
        assertFalse(
            GeminiLiveProtocol.shouldSuppressOwnScreen(
                own, own, "FreePilot Live app kholo",
            ),
        )
        // Sawal-jawab action task nahi, watchdog kabhi nahi jagayega.
        assertFalse(GeminiLiveProtocol.isActionTask("Awaaz aa rahi hai meri?"))
        assertFalse(GeminiLiveProtocol.isActionTask("Tumhara naam kya hai"))
        assertTrue(
            GeminiLiveProtocol.isActionTask(
                "Max VPN connect karo aur search karo what is my location whoer.net",
            ),
        )
        assertFalse(
            GeminiLiveProtocol.shouldNudge(
                true, 60000, 0, false, false, false, false,
                screenChanged = true, actionTask = false,
            ),
        )
        assertTrue(
            GeminiLiveProtocol.shouldNudge(
                true, 60000, 0, false, false, false, false,
                screenChanged = true, actionTask = true,
            ),
        )
        // Log line / lamba text / scroll container center dialog nahi.
        val prev = listOf(el(1, "Search", 900, 200))
        val logLine = GeminiLiveProtocol.ElementSummary(
            index = 3,
            label = "Selected model: gemini-4-live | Live hamesha jagta rahega",
            className = "android.widget.TextView",
            editable = false, scrollable = true,
            rect = GeminiLiveProtocol.IntRect(40, 900, 1040, 1100),
            clickable = true,
        )
        val diffLog = GeminiLiveProtocol.diffElements(
            prev, prev + logLine, 1080, 2400,
        )
        assertEquals(null, diffLog.centerDialog)
        assertEquals(
            null,
            GeminiLiveProtocol.screenChangeNote(diffLog, 1080, 2400),
        )
        // Asal chhota center button ab bhi dialog hai.
        val diffBtn = GeminiLiveProtocol.diffElements(
            prev, prev + el(5, "Send to Ahmed", 540, 1200), 1080, 2400,
        )
        assertEquals(5, diffBtn.centerDialog?.index)
        // VPN done checklist: sirf app khulna kaafi nahi.
        val task = "Max VPN connect karo aur search karo " +
            "what is my location whoer.net website"
        assertEquals(
            listOf("VPN connect verify", "whoer.net par location search"),
            GeminiLiveProtocol.missingDoneMilestones(
                task, listOf("app khul gayi"), listOf("open_app: opened NEXA VPN"),
            ),
        )
        assertTrue(
            GeminiLiveProtocol.missingDoneMilestones(
                task,
                listOf(
                    "vpn connect button press ho gaya",
                    "whoer location search khul gaya",
                ),
                emptyList(),
            ).isEmpty(),
        )
        // Verify-fail open_app checkpoint nahi banega.
        assertEquals(
            null,
            GeminiLiveProtocol.checkpointForTool(
                "open_app", "NEXA VPN",
                "OPEN VERIFY NAHI HUA: NEXA VPN manga tha",
            ),
        )
        assertEquals(
            "vpn connect button press ho gaya",
            GeminiLiveProtocol.checkpointForTool(
                "tap_element", "index=4",
                "TAP KAAM KIYA: element 4 'Connect' tapped",
            ),
        )
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("APNI SCREEN IGNORE"))
        assertTrue(ins.contains("VPN recipe"))
        assertTrue(ins.contains("whoer.net"))
    }


    @Test
    fun browserFormCaptchaSkill() {
        fun el(
            index: Int,
            label: String,
            className: String = "android.view.View",
            editable: Boolean = false,
            checkable: Boolean = false,
            checked: Boolean = false,
            viewId: String? = null,
        ) = GeminiLiveProtocol.ElementSummary(
            index = index, label = label, className = className,
            editable = editable, scrollable = false, viewId = viewId,
            clickable = true, checkable = checkable, checked = checked,
        )
        // Captcha types.
        assertEquals(
            GeminiLiveProtocol.CaptchaKind.CHECKBOX,
            GeminiLiveProtocol.detectCaptcha(
                listOf(el(1, "I'm not a robot", checkable = true)),
            ),
        )
        assertEquals(
            GeminiLiveProtocol.CaptchaKind.IMAGE_GRID,
            GeminiLiveProtocol.detectCaptcha(
                listOf(
                    el(1, "Select all images with traffic lights"),
                    el(2, "Verify"),
                ),
            ),
        )
        assertEquals(
            GeminiLiveProtocol.CaptchaKind.TEXT,
            GeminiLiveProtocol.detectCaptcha(
                listOf(el(1, "Captcha: enter the text shown")),
            ),
        )
        assertEquals(
            GeminiLiveProtocol.CaptchaKind.SLIDER,
            GeminiLiveProtocol.detectCaptcha(
                listOf(el(1, "Slide to complete the puzzle captcha")),
            ),
        )
        assertEquals(
            GeminiLiveProtocol.CaptchaKind.MATH,
            GeminiLiveProtocol.detectCaptcha(listOf(el(1, "3 + 4 = ?"))),
        )
        assertEquals(
            GeminiLiveProtocol.CaptchaKind.NONE,
            GeminiLiveProtocol.detectCaptcha(listOf(el(1, "Home"))),
        )
        // 2 koshish ke baad user handoff.
        assertTrue(
            GeminiLiveProtocol.captchaNextStep(
                GeminiLiveProtocol.CaptchaKind.IMAGE_GRID, 3,
            ).contains("user ko bolo"),
        )
        // Loading + form tags.
        assertTrue(
            GeminiLiveProtocol.pageLoading(
                listOf(
                    el(1, "", className = "android.widget.ProgressBar"),
                ),
            ),
        )
        assertEquals(
            "[checkbox:checked]",
            GeminiLiveProtocol.webElementTag(
                el(
                    1, "Accept terms",
                    className = "android.widget.CheckBox",
                    checkable = true, checked = true,
                ),
            ),
        )
        assertEquals(
            "[checkbox:unchecked]",
            GeminiLiveProtocol.webElementTag(
                el(
                    1, "Newsletter",
                    className = "android.widget.CheckBox",
                    checkable = true,
                ),
            ),
        )
        assertEquals(
            "[DROPDOWN]",
            GeminiLiveProtocol.webElementTag(el(1, "Country dropdown")),
        )
        assertEquals(
            "[FILE-UPLOAD]",
            GeminiLiveProtocol.webElementTag(el(1, "Choose file")),
        )
        assertEquals(
            "[input:PASSWORD-user-khud]",
            GeminiLiveProtocol.webElementTag(
                el(1, "Password", editable = true),
            ),
        )
        assertEquals(
            "[input:OTP-user-se-poochho]",
            GeminiLiveProtocol.webElementTag(
                el(1, "Verification code", editable = true),
            ),
        )
        // Element list mein tag dikhta hai.
        val list = GeminiLiveProtocol.formatElements(
            listOf(
                el(
                    7, "Accept terms",
                    className = "android.widget.CheckBox",
                    checkable = true, checked = true,
                ),
            ),
            screenW = 1080, screenH = 2400,
        )
        assertTrue(list.contains("[checkbox:checked]"))
        // Option matching: exact jeet-ta hai, partial galat nahi.
        val options = listOf(
            el(1, "Pakistan"), el(2, "Pakistan (PK)"), el(3, "India"),
        )
        assertEquals(
            1,
            GeminiLiveProtocol.findOption(options, "Pakistan")?.index,
        )
        assertEquals(
            null,
            GeminiLiveProtocol.findOption(options, "Canada"),
        )
        assertEquals(
            100,
            GeminiLiveProtocol.optionMatchScore("Report.pdf", "report.pdf"),
        )
        // Browser menu keywords.
        assertTrue(
            GeminiLiveProtocol.browserMenuKeywords("desktop_site")
                .contains("desktop site"),
        )
        assertTrue(
            GeminiLiveProtocol.browserMenuKeywords("find_in_page")
                .contains("find in page"),
        )
        // Naye tools declarations mein hain, minimal mein nahi.
        val names = (0 until GeminiLiveProtocol.functionDeclarations()
            .length()).map {
            GeminiLiveProtocol.functionDeclarations()
                .getJSONObject(it).getString("name")
        }
        assertTrue(
            names.containsAll(
                listOf(
                    "wait_for_load", "select_option", "find_on_page",
                    "browser_menu", "check_captcha", "upload_file",
                ),
            ),
        )
        // Training sections.
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("BROWSER SKILL"))
        assertTrue(ins.contains("wait_for_load"))
        assertTrue(ins.contains("desktop_site"))
        assertTrue(ins.contains("FORM FILLING"))
        assertTrue(ins.contains("select_option"))
        assertTrue(ins.contains("AdMob ya AdSense"))
        assertTrue(ins.contains("CAPTCHA"))
        assertTrue(ins.contains("check_captcha"))
        assertTrue(ins.contains("Do koshish fail"))
        // Checkpoint: timeout success nahi.
        assertEquals(
            null,
            GeminiLiveProtocol.checkpointForTool(
                "wait_for_load", "", "LOAD TIMEOUT: page load ho raha",
            ),
        )
        assertEquals(
            "option select ho gaya",
            GeminiLiveProtocol.checkpointForTool(
                "select_option", "Pakistan", "OPTION SELECT HO GAYA",
            ),
        )
    }


    @Test
    fun pasteClearDefaultReplace() {
        // Default replace, append sirf user kahe to.
        assertFalse(
            GeminiLiveProtocol.wantsAppend(
                "ChatGPT mein ye prompt paste karo",
            ),
        )
        assertTrue(
            GeminiLiveProtocol.wantsAppend(
                "jo likha hai uske aage ye jod do",
            ),
        )
        assertTrue(
            GeminiLiveProtocol.wantsAppend("iske baad likho hello"),
        )
        // Purana mila hua text pass nahi hoga.
        assertTrue(
            GeminiLiveProtocol.fieldHasOnlyNewText(
                "naya prompt", "naya prompt",
            ),
        )
        assertFalse(
            GeminiLiveProtocol.fieldHasOnlyNewText(
                "naya prompt", "purana prompt naya prompt",
            ),
        )
        assertFalse(
            GeminiLiveProtocol.fieldHasOnlyNewText(
                "naya prompt", "naya prompt purana",
            ),
        )
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(!ins.contains("LEARNED MEMORY"))
        assertTrue(ins.contains("purana text hamesha clear"))
    }

    @Test
    fun keyboardSwitchVoicePehchan() {
        assertEquals(
            GeminiLiveProtocol.KeyboardTarget.USER,
            GeminiLiveProtocol.keyboardSwitchTarget(
                "mera keyboard switch kar do",
            ),
        )
        assertEquals(
            GeminiLiveProtocol.KeyboardTarget.USER,
            GeminiLiveProtocol.keyboardSwitchTarget("mera keyboard lao"),
        )
        assertEquals(
            GeminiLiveProtocol.KeyboardTarget.AGENT,
            GeminiLiveProtocol.keyboardSwitchTarget(
                "tumhara keyboard lao",
            ),
        )
        assertEquals(
            GeminiLiveProtocol.KeyboardTarget.AGENT,
            GeminiLiveProtocol.keyboardSwitchTarget(
                "freepilot keyboard select karo",
            ),
        )
        assertEquals(
            null,
            GeminiLiveProtocol.keyboardSwitchTarget(
                "youtube par music chalao",
            ),
        )
        val decl = GeminiLiveProtocol.functionDeclarations()
            .toString()
        assertTrue(decl.contains("switch_keyboard"))
        assertTrue(
            GeminiLiveProtocol.SYSTEM_INSTRUCTION
                .contains("Har keyboard par kaam hoga"),
        )
    }

    @Test
    fun screenShiftGuardKeyboardKhulnePar() {
        fun rect(y: Int) =
            GeminiLiveProtocol.IntRect(0, y, 500, y + 80)
        val sent = (1..6).associate { it to ("el$it" to rect(it * 150)) }
        // Wahi jagah: shift nahi.
        assertEquals(
            false,
            GeminiLiveProtocol.screenShiftedSinceSent(sent, sent),
        )
        // Keyboard khula, sab upar shift: stale coordinate.
        val shifted = (1..6).associate {
            it to ("el$it" to rect(it * 150 - 400))
        }
        assertEquals(
            true,
            GeminiLiveProtocol.screenShiftedSinceSent(sent, shifted),
        )
        // Ek element hila: shift nahi.
        val oneMoved = sent.toMutableMap()
        oneMoved[3] = "el3" to rect(0)
        assertEquals(
            false,
            GeminiLiveProtocol.screenShiftedSinceSent(sent, oneMoved),
        )
    }

    @Test
    fun overlapScrollAurButtonMap() {
        // dhundo = 55% step, overlap barkarar, miss nahi.
        assertEquals(0.55, GeminiLiveProtocol.scrollStepFraction("dhundo"), 0.001)
        assertEquals(0.75, GeminiLiveProtocol.scrollStepFraction("bara"), 0.001)
        val spec = GeminiLiveProtocol.verticalScrollSpec(
            "down", "dhundo", 1080, 2340, null,
        )
        assertTrue(spec.distancePx in 1200..1350)
        fun e(label: String, idx: Int, step: Int) =
            GeminiLiveProtocol.ButtonMapEntry(
                label, idx,
                GeminiLiveProtocol.IntRect(0, idx * 100, 400, idx * 100 + 80),
                step,
            )
        var map = GeminiLiveProtocol.mergeButtonMap(
            emptyList(), listOf(e("Download", 3, 0), e("Play", 5, 0)),
        )
        map = GeminiLiveProtocol.mergeButtonMap(
            map, listOf(e("Play", 7, 1), e("Share", 9, 1)),
        )
        // Dedupe label se, taaza index/step.
        assertEquals(3, map.size)
        assertEquals(7, map.first { it.label == "Play" }.index)
        val summary = GeminiLiveProtocol.buttonMapSummary(map)
        assertTrue(summary.contains("BUTTON MAP"))
        assertTrue(summary.contains("'Download' index 3"))
        assertTrue(
            GeminiLiveProtocol.SYSTEM_INSTRUCTION
                .contains("OVERLAP SCROLL"),
        )
    }

    @Test
    fun brainTrainingModelSwitchFrameAuto() {
        val ins = GeminiLiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(ins.contains("APP LIST KNOWLEDGE"))
        assertTrue(ins.contains("DOWNLOAD KAHAN JATA HAI"))
        assertTrue(ins.contains("WHATSAPP ATTACH"))
        assertTrue(ins.contains("HAR AAM KAAM BRAIN"))
        assertTrue(ins.contains("DONE IMAANDARI"))
        assertEquals("gemini-3.8-live",
            GeminiLiveProtocol.alternateModel("gemini-4-live"))
        assertEquals("gemini-4-live",
            GeminiLiveProtocol.alternateModel("gemini-3.8-live"))
        assertTrue(GeminiLiveProtocol.shouldSwitchModel(3, 0, 0))
        assertTrue(GeminiLiveProtocol.shouldSwitchModel(0, 2, 1))
        assertFalse(GeminiLiveProtocol.shouldSwitchModel(3, 0, 2))
        assertFalse(GeminiLiveProtocol.shouldSwitchModel(1, 0, 0))
        // Frame AUTO default.
        assertEquals(GeminiLiveProtocol.FrameMode.AUTO,
            GeminiLiveProtocol.parseFrameMode(null))
        assertEquals(GeminiLiveProtocol.FrameMode.AUTO,
            GeminiLiveProtocol.parseFrameMode("auto"))
        assertTrue(GeminiLiveProtocol.shouldSendFrame(
            GeminiLiveProtocol.FrameMode.AUTO, screenChanged = true,
            msSinceLastFrame = 500, afterTool = false,
            explicitCheck = false, taskActive = true))
        assertFalse(GeminiLiveProtocol.shouldSendFrame(
            GeminiLiveProtocol.FrameMode.AUTO, screenChanged = true,
            msSinceLastFrame = 10000, afterTool = false,
            explicitCheck = false, taskActive = false))
        // Done honesty: download adhoora to milestone missing.
        assertTrue(GeminiLiveProtocol.missingDoneMilestones(
            "ye file download karo", emptyList(), emptyList(),
        ).isNotEmpty())
        assertTrue(GeminiLiveProtocol.missingDoneMilestones(
            "ye file download karo",
            listOf("download complete ho gaya"), emptyList(),
        ).isEmpty())
    }

    @Test
    fun phoneticAppMatchingIconEyecon() {
        val apps = listOf(
            GeminiLiveProtocol.CachedApp("Eyecon", "com.eyecon"),
            GeminiLiveProtocol.CachedApp("WhatsApp", "com.whatsapp"),
            GeminiLiveProtocol.CachedApp("Chrome", "com.android.chrome"),
            GeminiLiveProtocol.CachedApp("Gallery", "com.gallery"),
            GeminiLiveProtocol.CachedApp("Camera", "com.camera"),
            GeminiLiveProtocol.CachedApp("Telegram", "org.telegram.messenger"),
            GeminiLiveProtocol.CachedApp("Easypaisa", "com.easypaisa"),
            GeminiLiveProtocol.CachedApp("JazzCash", "com.jazzcash"),
            GeminiLiveProtocol.CachedApp("CapCut", "com.capcut"),
            GeminiLiveProtocol.CachedApp("TikTok", "com.zhiliaoapp.musically"),
        )
        // Icon ki awaz = Eyecon ho sakta hai.
        assertEquals("com.eyecon",
            GeminiLiveProtocol.resolveApp("icon", apps)?.packageName)
        assertEquals("com.eyecon",
            GeminiLiveProtocol.resolveApp("eyecon", apps)?.packageName)
        assertEquals("com.whatsapp",
            GeminiLiveProtocol.resolveApp("whats app", apps)?.packageName)
        assertEquals("com.android.chrome",
            GeminiLiveProtocol.resolveApp("krom", apps)?.packageName)
        assertEquals("com.gallery",
            GeminiLiveProtocol.resolveApp("gallary", apps)?.packageName)
        assertEquals("com.camera",
            GeminiLiveProtocol.resolveApp("kemra", apps)?.packageName)
        assertEquals("org.telegram.messenger",
            GeminiLiveProtocol.resolveApp("teligram", apps)?.packageName)
        assertEquals("com.easypaisa",
            GeminiLiveProtocol.resolveApp("easy paisa", apps)?.packageName)
        assertEquals("com.jazzcash",
            GeminiLiveProtocol.resolveApp("jaz cash", apps)?.packageName)
        assertEquals("com.capcut",
            GeminiLiveProtocol.resolveApp("cap cut", apps)?.packageName)
        assertEquals("com.zhiliaoapp.musically",
            GeminiLiveProtocol.resolveApp("tick tock", apps)?.packageName)
        assertEquals(
            GeminiLiveProtocol.phoneticKey("icon"),
            GeminiLiveProtocol.phoneticKey("Eyecon"),
        )
        assertTrue(GeminiLiveProtocol.phoneticVariants("Eyecon")
            .contains("icon"))
        val hints = GeminiLiveProtocol.hearingHintsContext(
            listOf("Eyecon", "WhatsApp"),
        )
        assertTrue(hints.contains("icon=Eyecon"))
    }

    @Test
    fun cursorProcessingTextRules() {
        assertEquals("Video downloading...",
            GeminiLiveProtocol.processingTextFor(
                "ye video download karo", "wait_for_download"))
        assertEquals("Sending on WhatsApp...",
            GeminiLiveProtocol.processingTextFor(
                "WhatsApp par photo bhej do", "tap_send"))
        assertEquals("Song searching...",
            GeminiLiveProtocol.processingTextFor(
                "song search karke chalao"))
        assertEquals("Video downloading...",
            GeminiLiveProtocol.sanitizeProcessingText(
                "Video downloading"))
        // Aage/peeche/tap wali baat kabhi nahi.
        assertEquals(null, GeminiLiveProtocol.sanitizeProcessingText(
            "Aage ja raha hun..."))
        assertEquals(null, GeminiLiveProtocol.sanitizeProcessingText(
            "Peeche ja raha hun"))
        assertEquals(null, GeminiLiveProtocol.sanitizeProcessingText(
            "Tap kar raha hun..."))
        // Repetition: foran wala repeat bhi duplicate.
        assertTrue(GeminiLiveProtocol.isDuplicateSpeech(
            "music chala diya hai", "music chala diya hai",
            800, userSpokeSince = false))
        assertTrue(GeminiLiveProtocol.isDuplicateSpeech(
            "Ji bilkul aapki awaaz saaf aa rahi hai",
            "Ji bilkul awaaz saaf aa rahi hai",
            3000, userSpokeSince = false))
        assertFalse(GeminiLiveProtocol.isDuplicateSpeech(
            "music chala diya hai", "music chala diya hai",
            800, userSpokeSince = true))
        // Speed fastest cuts.
        assertTrue(GeminiLiveProtocol.FRAME_POLL_MS <= 15)
        assertTrue(GeminiLiveProtocol.TOOL_SETTLE_MS <= 10)
        assertTrue(GeminiLiveProtocol.WATCHDOG_POLL_MS <= 80)
        assertTrue(GeminiLiveProtocol.SCREEN_PUSH_DEBOUNCE_MS <= 40)
        // Kam bolna training mein hai.
        assertTrue(GeminiLiveProtocol.SYSTEM_INSTRUCTION
            .contains("KAM BOLO"))
        assertTrue(GeminiLiveProtocol.SYSTEM_INSTRUCTION
            .contains("Video downloading..."))
    }

    @Test
    fun audioCleanerBackgroundDabataAwazNormalize() {
        fun pcm(amplitude: Int, samples: Int = 800): ByteArray {
            val b = ByteArray(samples * 2)
            for (i in 0 until samples) {
                val v = if (i % 2 == 0) amplitude else -amplitude
                b[i * 2] = (v and 0xFF).toByte()
                b[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
            }
            return b
        }
        val cleaner = GeminiLiveProtocol.AudioCleaner()
        // Background shor (halka) dab jaye.
        val bg = pcm(200)
        val bgOut = cleaner.process(bg, bg.size)
        assertTrue(GeminiLiveProtocol.pcm16Rms(bgOut, bgOut.size) <
            GeminiLiveProtocol.pcm16Rms(bg, bg.size) * 0.5)
        // User ki halki awaz normalize ho kar tez ho.
        var speechOut = ByteArray(0)
        repeat(5) {
            val sp = pcm(2000)
            speechOut = cleaner.process(sp, sp.size)
        }
        assertTrue(GeminiLiveProtocol.pcm16Rms(speechOut, speechOut.size) > 3000)
        // Bohat tez awaz soft clip, phatay nahi (32767 se neechay).
        val loud = pcm(30000)
        val loudOut = cleaner.process(loud, loud.size)
        assertTrue(GeminiLiveProtocol.pcm16Rms(loudOut, loudOut.size) <= 32767)
    }

    @Test
    fun micGateSpeakerReferenceBargeIn() {
        val gate = GeminiLiveProtocol.MicGate()
        // Model tez bol raha hai: speaker echo (halki) barge-in nahi.
        gate.onPlaybackChunk(48000, 1000, playbackRms = 8000.0)
        assertTrue(gate.bargeInThreshold() > 6000)
        assertFalse(gate.onMicEnergyWhileGated(4000.0, 1100))
        assertFalse(gate.onMicEnergyWhileGated(4000.0, 1150))
        // User tez bolay to gate khul jaye.
        assertFalse(gate.onMicEnergyWhileGated(9000.0, 1200))
        assertTrue(gate.onMicEnergyWhileGated(9000.0, 1250))
        // Playback na ho to purana threshold.
        val gate2 = GeminiLiveProtocol.MicGate()
        gate2.onPlaybackChunk(48000, 1000)
        assertEquals(2500.0, gate2.bargeInThreshold(), 0.1)
    }

    @Test
    fun autoFrameQualityDetailSaafActionHalki() {
        val auto = GeminiLiveProtocol.FrameMode.AUTO
        // Detail task / explicit / chhotay elements: bari saaf frame.
        assertEquals(900 to 75, GeminiLiveProtocol.frameQuality(
            auto, explicitCheck = true, afterTool = false,
            screenChanged = false, smallElementRatio = 0.0,
            detailTask = false))
        assertEquals(900 to 75, GeminiLiveProtocol.frameQuality(
            auto, false, false, true, 0.6, false))
        assertTrue(GeminiLiveProtocol.isDetailTask(
            "screen par likha text parho"))
        assertTrue(GeminiLiveProtocol.isDetailTask(
            "download button dhundo"))
        assertFalse(GeminiLiveProtocol.isDetailTask("WhatsApp kholo"))
        // Aam action darmiyani, heartbeat halki.
        assertEquals(640 to 55, GeminiLiveProtocol.frameQuality(
            auto, false, true, false, 0.1, false))
        assertEquals(512 to 40, GeminiLiveProtocol.frameQuality(
            auto, false, false, false, 0.1, false))
        // SMART/FPS1 bhi explicit/detail/browser par saaf frame, ELEMENTS_ONLY fixed.
        assertEquals(900 to 75, GeminiLiveProtocol.frameQuality(
            GeminiLiveProtocol.FrameMode.SMART, true, true, true, 0.9, true))
        assertEquals(512 to 40, GeminiLiveProtocol.frameQuality(
            GeminiLiveProtocol.FrameMode.SMART, false, true, false, 0.1, false))
        assertEquals(512 to 40, GeminiLiveProtocol.frameQuality(
            GeminiLiveProtocol.FrameMode.ELEMENTS_ONLY, true, true, true, 0.9, true))
    }

    @Test
    fun unityToolUniToolHearingAurDuplicateFragment() {
        val apps = listOf(
            GeminiLiveProtocol.CachedApp("UniTool", "com.unitool"),
            GeminiLiveProtocol.CachedApp("Eyecon", "com.eyecon"),
        )
        assertEquals("UniTool",
            GeminiLiveProtocol.resolveApp("Unity Tool", apps)?.label)
        assertEquals("UniTool",
            GeminiLiveProtocol.resolveApp("unity", apps)?.label)
        assertTrue(GeminiLiveProtocol.hearingHintsContext(
            listOf("UniTool")).contains("unity"))
        // Eyecon barkarar.
        assertEquals("Eyecon",
            GeminiLiveProtocol.resolveApp("icon", apps)?.label)
        // Duplicate fragment false positive nahi.
        assertFalse(GeminiLiveProtocol.isDuplicateSpeech(
            "I am just a phone agent and I can help you with tasks",
            "I'm just a", 1000, userSpokeSince = false))
        // Asal repeat ab bhi duplicate.
        assertTrue(GeminiLiveProtocol.isDuplicateSpeech(
            "music chala diya hai", "music chala diya hai",
            5000, userSpokeSince = false))
        // Aloha browser pehchana jata hai, Chrome ki jagah adopt nahi.
        assertTrue("com.aloha.browser" in
            GeminiLiveProtocol.BROWSER_PACKAGES)
        assertFalse(GeminiLiveProtocol.adCutDecision(
            "com.android.chrome", "com.aloha.browser",
            "chrome mein website kholo").cut)
        // Setup trim: pehle 64KB tha, ab kam.
        val setup = GeminiLiveProtocol.setupMessage("gemini-4-live", true)
        assertTrue("setup size ${setup.length}",
            setup.length < 60000)
        assertTrue(GeminiLiveProtocol.SYSTEM_INSTRUCTION
            .contains("POORI SCREEN + SAHI APP VERIFY"))
        assertTrue(GeminiLiveProtocol.SYSTEM_INSTRUCTION
            .contains("random search bar"))
    }

    @org.junit.Test
    fun playResultPickSurahNoAd() {
        fun el(i: Int, label: String) =
            GeminiLiveProtocol.ElementSummary(
                i, label, "android.view.ViewGroup", false, false, null,
                GeminiLiveProtocol.IntRect(0, i * 300, 1080, i * 300 + 280),
                true)
        val els = listOf(
            el(1, "Sponsored Surah Rehman app install karo"),
            el(2, "Surah Ar-Rahman Full Tilawat | Mishary Rashid"),
            el(3, "Surah Yaseen full recitation"),
        )
        assertEquals(2, GeminiLiveProtocol.pickPlayResult(
            els, "Surah Rehman play karo")?.index)
        assertTrue(GeminiLiveProtocol.isPlayTask("Surah Rehman play"))
    }

    @org.junit.Test
    fun playSafariDeterministicPick() {
        fun el(i: Int, label: String) =
            GeminiLiveProtocol.ElementSummary(
                i, label, "android.view.ViewGroup", false, false, null,
                GeminiLiveProtocol.IntRect(0, i * 300, 1080, i * 300 + 280),
                true)
        // Play hukum pehchan, search/download par nahi.
        assertTrue(GeminiLiveProtocol.isPlayCommand("play Safari"))
        assertTrue(GeminiLiveProtocol.isPlayCommand(
            "play Safari on YouTube"))
        assertTrue(GeminiLiveProtocol.isPlayCommand("Safari chalao"))
        assertFalse(GeminiLiveProtocol.isPlayCommand(
            "search Safari on YouTube"))
        assertFalse(GeminiLiveProtocol.isPlayCommand(
            "download Safari song"))
        assertEquals("Safari", GeminiLiveProtocol.playQuery(
            "play Safari on YouTube"))
        assertEquals("Safari", GeminiLiveProtocol.playQuery(
            "play Safari on YouTube", "Safari"))
        val els = listOf(
            el(1, "Sponsored Safari travel app install"),
            el(2, "Safari song status 0:30"),
            el(3, "Safari Official Audio Song 3:42"),
            el(4, "Safari remix slowed reverb 2:10"),
            el(5, "Jungle safari animals documentary 12:05"),
        )
        val ranked = GeminiLiveProtocol.pickPlayResults(
            els, "Safari", limit = 3)
        assertEquals(3, ranked.first().index)
        assertTrue(ranked.none { it.index == 1 })
        assertEquals(3, GeminiLiveProtocol.pickPlayResult(
            els, "play Safari on YouTube")?.index)
    }

    @org.junit.Test
    fun sliderToolPillPercentPickAndThumb() {
        // Range percent / value mapping.
        assertEquals(46, GeminiLiveProtocol.rangePercent(0f, 100f, 46f))
        assertEquals(50, GeminiLiveProtocol.rangePercent(0f, 255f, 127f))
        assertEquals(null, GeminiLiveProtocol.rangePercent(5f, 5f, 5f))
        assertEquals(127.5f,
            GeminiLiveProtocol.percentToRangeValue(0f, 255f, 50))
        // Bara pill slider: thumb kinare par nahi, inset ke andar.
        val pill = GeminiLiveProtocol.IntRect(48, 120, 1032, 300)
        val x0 = GeminiLiveProtocol.sliderThumbX(pill, 0)
        val x50 = GeminiLiveProtocol.sliderThumbX(pill, 50)
        val x100 = GeminiLiveProtocol.sliderThumbX(pill, 100)
        assertTrue(x0 > pill.left && x100 < pill.right)
        assertTrue(x0 < x50 && x50 < x100)
        // Slider list mein tag + percent, pick naam se.
        fun el(i: Int, label: String, cls: String, pct: Int?) =
            GeminiLiveProtocol.ElementSummary(
                i, label, cls, false, false, null,
                GeminiLiveProtocol.IntRect(48, 120, 1032, 300),
                false, rangePercent = pct)
        val els = listOf(
            el(1, "", "android.widget.SeekBar", 0),
            el(2, "Media volume", "android.widget.SeekBar", 60),
        )
        assertTrue(GeminiLiveProtocol.formatElements(els)
            .contains("[SLIDER 0% set_slider]"))
        assertEquals(2, GeminiLiveProtocol.pickSlider(
            els, "volume", -1)?.index)
        assertEquals(1, GeminiLiveProtocol.pickSlider(
            els, "", 1)?.index)
        // Tool maujood, training mein set_slider lazmi.
        assertTrue(GeminiLiveProtocol.SYSTEM_INSTRUCTION
            .contains("set_slider"))
        // Plain TextView label mentioning "Slider" must never beat a real SeekBar.
        val labelAndSeek = listOf(
            el(3, "Tab: Details | Slider: 20", "android.widget.TextView", null),
            el(7, "Intensity slider", "android.widget.SeekBar", 20),
        )
        assertFalse(GeminiLiveProtocol.isSliderSummary(labelAndSeek[0]))
        assertTrue(GeminiLiveProtocol.isSliderSummary(labelAndSeek[1]))
        assertEquals(7, GeminiLiveProtocol.pickSlider(labelAndSeek, "", -1)?.index)
        assertEquals(7, GeminiLiveProtocol.pickSlider(labelAndSeek, "slider", -1)?.index)
    }

    @org.junit.Test
    fun buttonStrategyMarksDedupeIconVerify() {
        fun el(i: Int, label: String, l: Int, t: Int, r: Int, b: Int,
               viewId: String? = null, clickable: Boolean = true) =
            GeminiLiveProtocol.ElementSummary(
                i, label, "android.widget.ImageButton", false, false,
                viewId, GeminiLiveProtocol.IntRect(l, t, r, b), clickable)
        // Duplicate parent/child ek hi jagah ek hi label: ek bache.
        val dup = GeminiLiveProtocol.dedupeElements(listOf(
            el(1, "Search", 900, 100, 1080, 280),
            el(2, "Search", 910, 110, 1070, 270),
            el(3, "Send", 900, 2000, 1080, 2180),
        ))
        assertEquals(2, dup.size)
        // Icon matlab tag.
        assertEquals("search", GeminiLiveProtocol.iconMeaning("", "id/search_button"))
        assertEquals("send", GeminiLiveProtocol.iconMeaning("Send message", null))
        assertEquals("menu", GeminiLiveProtocol.iconMeaning("More options", null))
        assertTrue(GeminiLiveProtocol.formatElements(dup, screenW = 1080, screenH = 2340)
            .contains("[icon:search]"))
        // Marks = list top, number match.
        val many = (1..60).map { el(it, "Button $it", 0, it * 30, 200, it * 30 + 25) }
        val marks = GeminiLiveProtocol.marksIndices(many)
        assertEquals(40, marks.size)
        val listed = GeminiLiveProtocol.formatElements(many, screenW = 1080, screenH = 2340)
        marks.forEach { assertTrue(listed.contains("\n$it:")) }
        // Expect verify: galat button match nahi, sahi candidate milta hai.
        val search = el(5, "", 900, 100, 1080, 280, "id/search_icon")
        val send = el(6, "Send", 900, 2000, 1080, 2180)
        assertTrue(GeminiLiveProtocol.candidateMatches("search", search))
        assertFalse(GeminiLiveProtocol.candidateMatches("search", send))
        assertEquals(listOf(5), GeminiLiveProtocol
            .candidateSuggestions("search", listOf(search, send)).map { it.index })
        // Training core tareeqa + zoom tool maujood.
        assertTrue(GeminiLiveProtocol.SYSTEM_INSTRUCTION.contains("BUTTON CHUNNA"))
        assertTrue(GeminiLiveProtocol.SYSTEM_INSTRUCTION.contains("zoom_crop"))
        assertTrue(GeminiLiveProtocol.functionDeclarations().toString()
            .contains("zoom_crop"))
        assertTrue(GeminiLiveProtocol.functionDeclarations().toString()
            .contains("expect"))
    }

    @Test
    fun drawIntentRouting() {
        // Screen par likhna draw hai, calculator kabhi nahi.
        val a = GeminiLiveProtocol.detectDrawIntent("screen par 6 likho")
        assertEquals("6", a?.text)
        assertEquals("plain", a?.style)
        val b = GeminiLiveProtocol.detectDrawIntent("write hello on screen")
        assertEquals("hello", b?.text)
        val c = GeminiLiveProtocol.detectDrawIntent("3D mein Zohaib likho")
        assertEquals("zohaib", c?.text)
        assertEquals("3d", c?.style)
        val d = GeminiLiveProtocol.detectDrawIntent("box mein likho kaam ho gaya")
        assertEquals("box", d?.style)
        assertTrue(d!!.text.contains("kaam"))
        val e = GeminiLiveProtocol.detectDrawIntent(
            "mere sir ke upar 6 likho screen par")
        assertEquals("6", e?.text)
        assertEquals(200, e?.y)
        // Aam likhna draw nahi (WhatsApp message).
        assertEquals(null, GeminiLiveProtocol.detectDrawIntent(
            "WhatsApp par hello likho"))
        // Hisaab alag hai.
        assertTrue(GeminiLiveProtocol.isCalcIntent("25 plus 30 hisaab karo"))
        assertFalse(GeminiLiveProtocol.isCalcIntent("screen par 6 likho"))
        // Draw intent par calculator/type/app roke, camera jaiz.
        val speech = "screen par 6 likho"
        assertTrue(GeminiLiveProtocol.drawIntentBlocksTool(speech, "calculate"))
        assertTrue(GeminiLiveProtocol.drawIntentBlocksTool(speech, "type_text"))
        assertTrue(GeminiLiveProtocol.drawIntentBlocksTool(
            speech, "open_app", "Calculator"))
        assertFalse(GeminiLiveProtocol.drawIntentBlocksTool(
            speech, "open_app", "Camera"))
        assertFalse(GeminiLiveProtocol.drawIntentBlocksTool(speech, "draw_text"))
        // Training + tool mein box style maujood.
        assertTrue(GeminiLiveProtocol.SYSTEM_INSTRUCTION.contains("style=box"))
        assertTrue(GeminiLiveProtocol.functionDeclarations().toString()
            .contains("plain/3d/box"))
    }

    @Test
    fun candidateScoringAndExpect() {
        fun el(i: Int, label: String, viewId: String? = null) =
            GeminiLiveProtocol.ElementSummary(
                i, label, "android.widget.ImageButton", false, false,
                viewId, GeminiLiveProtocol.IntRect(0, i * 100, 180, i * 100 + 90),
                true)
        val els = listOf(
            el(1, "Gallery thumbnail"),
            el(2, "", "id/download_button"),
            el(3, "Share"),
        )
        val best = GeminiLiveProtocol.bestCandidates("download", els)
        assertEquals(2, best.first().first.index)
        assertTrue(best.first().second > 0)
        assertEquals(0, GeminiLiveProtocol.candidateScore("download", els[0]))
        // expect tap_element mein lazmi required hai.
        val decl = GeminiLiveProtocol.functionDeclarations().toString()
        assertTrue(decl.contains("expect LAZMI") || decl.contains("LAZMI"))
    }

    @Test
    fun silentModeDefaultAndVoiceSwitch() {
        // Default silent: AUDIO minimal-speech (Live TEXT deta nahi),
        // transcript text, playback band.
        val silent = GeminiLiveProtocol.setupMessage(
            GeminiLiveProtocol.DEFAULT_MODEL, true)
        assertTrue(silent.contains("\"AUDIO\""))
        assertFalse(silent.contains("\"TEXT\""))
        assertTrue(silent.contains("outputAudioTranscription"))
        assertTrue(silent.contains("SILENT MODE ON"))
        val audio = GeminiLiveProtocol.setupMessage(
            GeminiLiveProtocol.DEFAULT_MODEL, true, silentMode = false)
        assertTrue(audio.contains("\"AUDIO\""))
        assertTrue(audio.contains("outputAudioTranscription"))
        // Voice commands.
        assertEquals(true, GeminiLiveProtocol.silentModeCommand(
            "bolna band kar do"))
        assertEquals(true, GeminiLiveProtocol.silentModeCommand(
            "silent mode on karo"))
        assertEquals(false, GeminiLiveProtocol.silentModeCommand(
            "awaz on karo"))
        assertEquals(false, GeminiLiveProtocol.silentModeCommand(
            "ab bolo"))
        assertEquals(null, GeminiLiveProtocol.silentModeCommand(
            "YouTube kholo"))
    }

    @Test
    fun compoundStreamingFirstClause() {
        assertEquals("YouTube kholo",
            GeminiLiveProtocol.firstTaskClause(
                "YouTube kholo phir song search karo"))
        assertEquals("WhatsApp kholo",
            GeminiLiveProtocol.firstTaskClause(
                "WhatsApp kholo. Student group mein message bhejo"))
        assertEquals(null, GeminiLiveProtocol.firstTaskClause(
            "YouTube kholo"))
    }

    @Test
    fun knowledgeChunksRelevant() {
        assertTrue(GeminiLiveProtocol.selectKnowledge(
            "WhatsApp par photo bhejo").contains("KB WHATSAPP"))
        assertTrue(GeminiLiveProtocol.selectKnowledge(
            "painting app mein drawing banao").contains("KB PAINTING"))
        assertTrue(GeminiLiveProtocol.selectKnowledge(
            "website par OTP aya hai").contains("KB OTP"))
        assertEquals("", GeminiLiveProtocol.selectKnowledge("hello"))
        // Training sections painting/keyboard/OTP maujood.
        assertTrue(GeminiLiveProtocol.SYSTEM_INSTRUCTION.contains("PAINTING"))
        assertTrue(GeminiLiveProtocol.SYSTEM_INSTRUCTION.contains("OTP GMAIL"))
        assertTrue(GeminiLiveProtocol.SYSTEM_INSTRUCTION.contains(
            "HAR KEYBOARD"))
        // Keep Notes, Google Workspace, Google Apps & Muse-style batch form filling.
        val declNames = GeminiLiveProtocol.functionDeclarations().let { arr ->
            (0 until arr.length()).map { arr.getJSONObject(it).getString("name") }
        }
        assertTrue(declNames.contains("fill_form"))
        assertTrue(GeminiLiveProtocol.CORE_INSTRUCTION.contains("fill_form"))
        assertTrue(GeminiLiveProtocol.selectKnowledge("Google Keep Notes mein list banao").contains("KB GOOGLE KEEP"))
        assertTrue(GeminiLiveProtocol.selectKnowledge("Google Sheets mein formula lagao").contains("KB GOOGLE WORKSPACE"))
        assertTrue(GeminiLiveProtocol.selectKnowledge("Google Drive se file download karo").contains("KB GOOGLE WORKSPACE"))
        assertTrue(GeminiLiveProtocol.selectKnowledge("Google Calendar mein meeting add karo").contains("KB GOOGLE APPS"))
        assertTrue(GeminiLiveProtocol.selectKnowledge("browser mein form fill karo").contains("MUSE-STYLE"))
    }

    @Test
    fun songKeDoranCleanerAwazNahiDabata() {
        fun pcm(amplitude: Int): ByteArray {
            val b = ByteArray(1600)
            for (i in b.indices step 2) {
                val v = if ((i / 2) % 2 == 0) amplitude else -amplitude
                b[i] = (v and 0xFF).toByte()
                b[i + 1] = ((v shr 8) and 0xFF).toByte()
            }
            return b
        }
        val cleaner = GeminiLiveProtocol.AudioCleaner()
        // Song jaisi lagataar awaz floor ko upar le jati thi.
        repeat(60) { cleaner.process(pcm(3000), 1600) }
        val floorBefore = cleaner.noiseFloor
        val outMusic = cleaner.process(pcm(3500), 1600, musicActive = true)
        // Music par floor nahi seekhta, awaz dabti nahi (boost hoti hai).
        assertEquals(floorBefore, cleaner.noiseFloor, 0.001)
        assertTrue(GeminiLiveProtocol.pcm16Rms(outMusic, outMusic.size) >= 3500.0)
    }

    @Test
    fun silentAudioMuteSetupAurInkaarGuard() {
        val setup = JSONObject(
            GeminiLiveProtocol.setupMessage("gemini-live-1", true),
        ).getJSONObject("setup")
        assertEquals(
            "AUDIO",
            setup.getJSONObject("generationConfig")
                .getJSONArray("responseModalities").getString(0),
        )
        assertTrue(setup.has("outputAudioTranscription"))
        val ins = setup.getJSONObject("systemInstruction")
            .getJSONArray("parts").getJSONObject(0).getString("text")
        assertTrue(ins.contains("SILENT MODE ON"))
        assertTrue(ins.contains("INKAAR KABHI NAHI"))
        // Awaz on mode mein silent instruction nahi.
        val loud = JSONObject(
            GeminiLiveProtocol.setupMessage(
                "gemini-live-1", true, silentMode = false,
            ),
        ).getJSONObject("setup").getJSONObject("systemInstruction")
            .getJSONArray("parts").getJSONObject(0).getString("text")
        assertFalse(loud.contains("SILENT MODE ON"))
        // Setup size 60KB se kam.
        assertTrue(
            GeminiLiveProtocol.setupMessage("gemini-live-1", true)
                .toByteArray().size < 60000,
        )
    }

    @Test
    fun packageCaseInsensitiveAurRefusal() {
        assertTrue(GeminiLiveProtocol.samePackage(
            "com.Android.Chrome", "com.android.chrome"))
        assertTrue(GeminiLiveProtocol.samePackage(
            "com.Gold.Android.Youtube", "com.gold.android.youtube"))
        assertTrue(GeminiLiveProtocol.isBrowserPackage("com.Android.Chrome"))
        assertFalse(GeminiLiveProtocol.adCutDecision(
            "com.gold.android.youtube", "com.Gold.Android.Youtube",
            "youtube par gana chalao",
        ).cut)
        assertTrue(GeminiLiveProtocol.refusalDetected(
            "I have copied the link but I cannot download it directly. " +
                "You can paste the link into an online video downloader"))
        assertFalse(GeminiLiveProtocol.refusalDetected(
            "Video downloading hai, wait karo"))
        assertTrue(GeminiLiveProtocol.selectKnowledge(
            "youtube video download karo").contains("DOWNLOAD PLAYBOOK"))
    }

    // ---- Ad-redirect state machine scenarios (1.1.3) ----
    private fun cp(host: String, tabs: Int?) =
        GeminiLiveProtocol.PageCheckpoint(
            "com.android.chrome", host, host, "Download page", tabs,
        )

    @Test
    fun adNewTabClosePhirWahiButtonRetry() {
        val original = cp("savevideo.example.com", 3)
        val adTab = cp("popads.example.net", 4)
        val nav = GeminiLiveProtocol.classifyBrowserNav(
            original, adTab, listOf("Advertisement"),
        )
        assertEquals(GeminiLiveProtocol.BrowserNav.NEW_TAB_AD, nav)
        var state = GeminiLiveProtocol.AdRedirectState(original = original)
        assertEquals(
            GeminiLiveProtocol.AdAction.CLOSE_AD_TAB,
            GeminiLiveProtocol.nextAdAction(state, nav),
        )
        val sig = GeminiLiveProtocol.buttonSignature(
            "Download", original.host,
            GeminiLiveProtocol.IntRect(100, 900, 500, 1020),
        )
        state = GeminiLiveProtocol.recordAdRecovery(
            state, adTab.host, sig, "Download",
        )
        // Button banned nahi: back ke baad wahi dobara dabana hai.
        assertTrue(GeminiLiveProtocol.shouldRetrySameButton(state))
        val msg = GeminiLiveProtocol.adTabRecoveryMessage(
            state, nav, original.host,
        )
        assertTrue(msg.contains("USI working button"))
        assertTrue(msg.contains("ad sirf ek baar aata hai"))
        assertTrue(msg.contains("fresh/start se dobara"))
        // Retry kamyab: failures reset.
        state = GeminiLiveProtocol.recordRetrySuccess(state)
        assertFalse(GeminiLiveProtocol.shouldRetrySameButton(state))
        assertEquals(0, state.failuresOnSite)
    }

    @Test
    fun adSameTabRedirectEkBack() {
        val original = cp("downloader.example.com", 2)
        val ad = cp("casino-prize.com.xyz", 2)
        val nav = GeminiLiveProtocol.classifyBrowserNav(
            original, ad, listOf("Claim your prize"),
        )
        assertEquals(
            GeminiLiveProtocol.BrowserNav.SAME_TAB_REDIRECT_AD, nav,
        )
        assertEquals(
            GeminiLiveProtocol.AdAction.BACK_ONCE,
            GeminiLiveProtocol.nextAdAction(
                GeminiLiveProtocol.AdRedirectState(original = original),
                nav,
            ),
        )
    }

    @Test
    fun adCountdownWaitSkip() {
        val original = cp("savevideo.example.com", 1)
        val ad = cp("ads.com.net", 2)
        val nav = GeminiLiveProtocol.classifyBrowserNav(original, ad)
        assertEquals(
            GeminiLiveProtocol.AdAction.WAIT_COUNTDOWN,
            GeminiLiveProtocol.nextAdAction(
                GeminiLiveProtocol.AdRedirectState(original = original),
                nav, countdownSeconds = 5, popupDismissAvailable = true,
            ),
        )
    }

    @Test
    fun adDoDafaFailDusriSite() {
        val original = cp("trap.example.com", 1)
        var state = GeminiLiveProtocol.AdRedirectState(original = original)
        repeat(2) {
            state = GeminiLiveProtocol.recordAdRecovery(
                state, "popads.example.net", "sig", "Download",
            )
        }
        assertEquals(2, state.failuresOnSite)
        assertEquals(
            GeminiLiveProtocol.AdAction.SWITCH_SITE,
            GeminiLiveProtocol.nextAdAction(
                state, GeminiLiveProtocol.BrowserNav.NEW_TAB_AD,
            ),
        )
        assertTrue(
            GeminiLiveProtocol.adTabRecoveryMessage(
                state, GeminiLiveProtocol.BrowserNav.NEW_TAB_AD,
                original.host,
            ).contains("DUSRI SITE"),
        )
    }

    @Test
    fun asalNavigationAdNahi() {
        val original = cp("google.com", 1)
        // Same host progress.
        assertEquals(
            GeminiLiveProtocol.BrowserNav.SAME_SITE,
            GeminiLiveProtocol.classifyBrowserNav(
                original,
                GeminiLiveProtocol.PageCheckpoint(
                    "com.android.chrome", "google.com",
                    "google.com/search?q=video", "Search", 1,
                ),
            ),
        )
        // Search result site: host badla, ad saboot nahi, kaato mat.
        assertEquals(
            GeminiLiveProtocol.BrowserNav.UNKNOWN_NEW_SITE,
            GeminiLiveProtocol.classifyBrowserNav(
                original, cp("savevideo.example.com", 1),
                listOf("Paste link here", "Download MP4 720p"),
            ),
        )
        // Khud open_url: deliberate.
        assertEquals(
            GeminiLiveProtocol.BrowserNav.DELIBERATE_NEW_SITE,
            GeminiLiveProtocol.classifyBrowserNav(
                original, cp("savevideo.example.com", 2),
                deliberate = true,
            ),
        )
    }

    @Test
    fun asalDownloadButtonAdSeAlag() {
        val real = GeminiLiveProtocol.RealDownloadCandidate(
            12, "Download",
            "MP4 720p quality 24 MB video", null,
        )
        val ad = GeminiLiveProtocol.RealDownloadCandidate(
            3, "Download Now",
            "Sponsored Install play now", null,
        )
        assertTrue(GeminiLiveProtocol.realDownloadScore(real) > 0)
        assertTrue(GeminiLiveProtocol.realDownloadScore(ad) <= 0)
        assertEquals(
            12,
            GeminiLiveProtocol.pickRealDownloadButton(
                listOf(ad, real),
            )?.index,
        )
    }

    @Test
    fun pageCheckpointAddressAurTabs() {
        val elements = listOf(
            GeminiLiveProtocol.ElementSummary(
                1, "savevideo.example.com", "EditText", true, false,
                "com.android.chrome:id/url_bar",
                GeminiLiveProtocol.IntRect(100, 80, 800, 180),
            ),
            GeminiLiveProtocol.ElementSummary(
                2, "4", "Button", false, false,
                "com.android.chrome:id/tab_switcher_button",
                GeminiLiveProtocol.IntRect(850, 80, 950, 180),
                clickable = true,
            ),
        )
        val detected = GeminiLiveProtocol.detectPageCheckpoint(
            "com.android.chrome", elements,
        )
        assertEquals("savevideo.example.com", detected.host)
        assertEquals(4, detected.tabCount)
        assertEquals(
            "example.com",
            GeminiLiveProtocol.extractHost(
                "https://www.example.com/watch?v=1",
            ),
        )
        assertTrue(GeminiLiveProtocol.isAdHost("popads.example.net"))
        assertFalse(GeminiLiveProtocol.isAdHost("savevideo.example.com"))
    }

    @Test
    fun closeAdTabToolDeclaration() {
        val decls = GeminiLiveProtocol.functionDeclarations()
        val names = (0 until decls.length()).map {
            decls.getJSONObject(it).getString("name")
        }
        assertTrue(names.contains("close_ad_tab"))
    }

    @Test
    fun chromeDownloadYoutubeOfflineMana() {
        assertTrue(
            GeminiLiveProtocol.commandPlaceViolation(
                "Chrome mein jaake ye video download karo",
                "com.google.android.youtube", "Download",
            ) != null,
        )
        // Chrome ke andar download button theek hai.
        assertTrue(
            GeminiLiveProtocol.commandPlaceViolation(
                "Chrome mein jaake ye video download karo",
                "com.android.chrome", "Download",
            ) == null,
        )
        // User ne khud YouTube offline bola ho to roko mat.
        assertTrue(
            GeminiLiveProtocol.commandPlaceViolation(
                "YouTube par video offline save karo",
                "com.google.android.youtube", "Download",
            ) == null,
        )
    }

    @Test
    fun languageSettingAlagAlag() {
        assertTrue(GeminiLiveProtocol.languageInstruction("roman_urdu")
            .contains("Roman Urdu"))
        assertTrue(GeminiLiveProtocol.languageInstruction("hindi")
            .contains("Devanagari"))
        assertTrue(GeminiLiveProtocol.languageInstruction("urdu")
            .contains("Urdu script"))
        assertEquals("auto", GeminiLiveProtocol.normalizeLanguage("xyz"))
        assertTrue(GeminiLiveProtocol.selectKnowledge(
            "photo ka background remove karo").contains("remove.bg"))
        assertTrue(GeminiLiveProtocol.selectKnowledge(
            "chatgpt se image banao prompt likho")
            .contains("~10 lines"))
    }

    @Test
    fun playPauseLoopGuard() {
        assertTrue(GeminiLiveProtocol.mediaToggleBlock(
            "gana chalao", "Pause", musicActive = true) != null)
        assertTrue(GeminiLiveProtocol.mediaToggleBlock(
            "gana chalao", "Play", musicActive = false) == null)
        assertTrue(GeminiLiveProtocol.mediaToggleBlock(
            "gana band kar do", "Play", musicActive = false) != null)
        assertTrue(GeminiLiveProtocol.mediaToggleBlock(
            "gana band kar do", "Pause", musicActive = true) == null)
    }

    @Test
    fun exactWorkflows114() {
        // App vs website routing shuru se
        assertEquals(GeminiLiveProtocol.OpenRoute.APP,
            GeminiLiveProtocol.openRouteFor("WhatsApp", "WhatsApp open karo"))
        assertEquals(GeminiLiveProtocol.OpenRoute.WEBSITE,
            GeminiLiveProtocol.openRouteFor("remove.bg", "website open karo"))
        assertEquals(GeminiLiveProtocol.OpenRoute.WEBSITE,
            GeminiLiveProtocol.openRouteFor("example", "open website example"))
        // Galat recipient send block, sahi number pass
        assertTrue(GeminiLiveProtocol.recipientBlockReason(
            "03001234567 par WhatsApp bhejo",
            listOf("Ali", "03219876543")) != null)
        assertTrue(GeminiLiveProtocol.recipientBlockReason(
            "03001234567 par WhatsApp bhejo",
            listOf("+92 300 1234567", "message")) == null)
        assertTrue(GeminiLiveProtocol.recipientBlockReason(
            "student group mein bhejo", listOf("Student Group")) == null)
        // Link share banned file task mein, link manga ho to allowed
        assertTrue(GeminiLiveProtocol.linkShareBlockReason(
            "image download karke share karo",
            "https://example.com/img") != null)
        assertTrue(GeminiLiveProtocol.linkShareBlockReason(
            "link share karo", "https://example.com") == null)
        // Direct targets
        assertEquals("com.whatsapp",
            GeminiLiveProtocol.shareTargetPackage("WhatsApp"))
        assertEquals("com.google.android.apps.bard",
            GeminiLiveProtocol.shareTargetPackage("Gemini"))
        assertEquals("923001234567@s.whatsapp.net",
            GeminiLiveProtocol.whatsappJid("+92 300 1234567"))
        assertTrue(GeminiLiveProtocol.SYSTEM_INSTRUCTION
            .contains("attach_exact_image"))
        // Phonetic index: icon -> Eyecon foran
        val apps = listOf(
            GeminiLiveProtocol.CachedApp("Eyecon", "com.eyecon"),
            GeminiLiveProtocol.CachedApp("Chrome", "com.android.chrome"),
        )
        val idx = GeminiLiveProtocol.buildAppIndex(apps)
        assertEquals("Eyecon", GeminiLiveProtocol
            .resolveAppFast("icon", apps, idx)?.label)
        assertEquals("Chrome", GeminiLiveProtocol
            .resolveAppFast("krom", apps, idx)?.label)
        // Wrap + speed labels
        assertTrue(GeminiLiveProtocol.wrapDrawText(
            "ye bohat lamba text hai screen par fit hona chahiye", 14,
        ).size >= 3)
        assertTrue(GeminiLiveProtocol.speedLabelMatches("2x", "2"))
        assertTrue(GeminiLiveProtocol.speedLabelMatches("2.0x", "2"))
        assertFalse(GeminiLiveProtocol.speedLabelMatches("1.5x", "2"))
        assertTrue(GeminiLiveProtocol.speedLabelMatches("Normal", "1"))
        assertTrue(GeminiLiveProtocol.mediaRepeatBlock(
            "MX Player mein gana chalao", "type_text", true, 2) != null)
        assertTrue(GeminiLiveProtocol.mediaRepeatBlock(
            "MX Player mein gana chalao", "tap_element", true, 2,
            "Pause") != null)
        // Next/fullscreen tap jaiz hai, toggle nahi.
        assertTrue(GeminiLiveProtocol.mediaRepeatBlock(
            "MX Player mein gana chalao", "tap_element", true, 2,
            "Next") == null)
        assertTrue(GeminiLiveProtocol.mediaRepeatBlock(
            "gana band kar do", "tap_element", true, 2) == null)
        assertTrue(GeminiLiveProtocol.preferredBrowserPackage(
            listOf("com.brave.browser", "com.android.chrome"),
            "website kholo") == "com.brave.browser")
        assertTrue(GeminiLiveProtocol.preferredBrowserPackage(
            listOf("com.brave.browser", "com.android.chrome"),
            "Chrome mein kholo") == "com.android.chrome")
    }

    @Test
    fun topNavChipRow115() {
        fun chip(i: Int, label: String, left: Int) =
            GeminiLiveProtocol.ElementSummary(
                i, label, "android.widget.TextView", false, false,
                null, GeminiLiveProtocol.IntRect(left, 190, left + 220, 290),
                clickable = true,
            )
        val els = listOf(
            chip(1, "All", 20), chip(2, "Music", 260),
            chip(3, "Live", 500), chip(4, "Gaming", 740),
            GeminiLiveProtocol.ElementSummary(
                9, "Video title", "android.view.View", false, false,
                null, GeminiLiveProtocol.IntRect(0, 400, 1080, 900),
                clickable = true,
            ),
        )
        val rows = GeminiLiveProtocol.detectChipRows(els, 1080, 2340)
        assertEquals(1, rows.size)
        assertEquals(listOf("All", "Music", "Live", "Gaming"),
            rows[0].items.map { it.label })
        assertEquals("Gaming",
            GeminiLiveProtocol.findChip("gaming", els)?.label)
        assertTrue(GeminiLiveProtocol.formatElements(
            els, screenW = 1080, screenH = 2340,
        ).contains("TOP-NAV/CHIP ROW"))
        // Chip rect chhota ho to swipe poori row width par.
        val (from, to) = GeminiLiveProtocol.horizontalScrollPoints(
            GeminiLiveProtocol.IntRect(260, 190, 480, 290),
            "left", 1080, 2340,
        )
        assertTrue(from.x > 900 && to.x < 180 && from.y == 240)
    }

    @Test
    fun mediaToggleAndMusicGate115() {
        assertTrue(GeminiLiveProtocol.isPlayPauseToggle("Pause"))
        assertTrue(GeminiLiveProtocol.isPlayPauseToggle(
            "", "com.mxtech:id/play_pause"))
        assertFalse(GeminiLiveProtocol.isPlayPauseToggle(
            "Playback speed"))
        assertTrue(GeminiLiveProtocol.inferMediaPlaying(
            false, listOf("Pause", "Next")))
        assertFalse(GeminiLiveProtocol.inferMediaPlaying(
            false, listOf("Play", "Next")))
        // Gana baseline: akele gana mic nahi kholega, tez user awaz kholegi.
        val gate = GeminiLiveProtocol.MusicMicGate()
        var t = 0L
        repeat(30) { assertFalse(gate.shouldSend(2000.0, t)); t += 50 }
        // Tez ganay (baseline 2000) par aam user awaz 2600 bhi
        // khole: purana 1.45x+700=3600 namumkin tha.
        assertFalse(gate.shouldSend(2600.0, t)); t += 50
        assertTrue(gate.shouldSend(2600.0, t)); t += 50
        // Khula rehte hue halki awaz par bhi band na ho.
        assertTrue(gate.shouldSend(2300.0, t))
    }

    @Test
    fun speedSheetChip120() {
        // Screenshot wala sheet: title 1.00x, chips 0.25x..8.0x.
        fun chip(i: Int, label: String, left: Int, top: Int) =
            GeminiLiveProtocol.ElementSummary(
                i, label, "android.widget.Button", false, false,
                null, GeminiLiveProtocol.IntRect(left, top, left + 180, top + 110),
                clickable = true,
            )
        val labels = listOf(
            "0.25x", "0.5x", "0.75x", "1.0x", "1.25x",
            "1.5x", "1.75x", "2.0x", "2.5x", "3.0x",
            "4.0x", "5.0x", "6.0x", "7.0x", "8.0x",
        )
        val els = labels.mapIndexed { idx, label ->
            chip(idx + 1, label, 40 + (idx % 5) * 200, 1700 + (idx / 5) * 180)
        } + GeminiLiveProtocol.ElementSummary(
            99, "1.00x", "android.widget.TextView", false, false,
            null, GeminiLiveProtocol.IntRect(430, 1500, 650, 1600),
            clickable = false,
        )
        assertTrue(GeminiLiveProtocol.speedSheetPresent(els))
        // Exact chip 2.0x, title/slider nahi.
        assertEquals("2.0x", GeminiLiveProtocol.pickSpeedChip(
            els, "2", 1080, 2340)?.label)
        assertEquals("2.0x", GeminiLiveProtocol.pickSpeedChip(
            els, "2.00x", 1080, 2340)?.label)
        assertEquals("1.0x", GeminiLiveProtocol.pickSpeedChip(
            els, "normal", 1080, 2340)?.label)
        // Numeric match: 2 == 2.0 == 2.00, 12.0/2.5 kabhi 2 nahi.
        assertTrue(GeminiLiveProtocol.speedLabelMatches("2.00x", "2"))
        assertTrue(GeminiLiveProtocol.speedLabelMatches("2.0x", "2.00"))
        assertFalse(GeminiLiveProtocol.speedLabelMatches("12.0x", "2"))
        assertFalse(GeminiLiveProtocol.speedLabelMatches("2.5x", "2"))
        // Title verify sirf 2.00x par, chip 2.0x par nahi.
        assertTrue(GeminiLiveProtocol.currentSpeedMatches(
            listOf("Serena - Safari", "2.00x", "2.0x"), "2"))
        assertFalse(GeminiLiveProtocol.currentSpeedMatches(
            listOf("1.00x", "2.0x"), "2"))
        assertEquals("2.00x", GeminiLiveProtocol.formatSpeedValue("2"))
        assertTrue(GeminiLiveProtocol.SYSTEM_INSTRUCTION
            .contains("2b) IQ / GENERAL REASONING"))
        assertTrue(GeminiLiveProtocol.SYSTEM_INSTRUCTION
            .contains("BACK daba kar sheet band karna"))
        assertFalse(GeminiLiveProtocol.speedSheetPresent(
            listOf(chip(1, "2.0x", 40, 1700))))
    }

    @Test
    fun playerSpeedAndGif115() {
        assertTrue(GeminiLiveProtocol.speedLabelMatches("2.0×", "2"))
        assertTrue(GeminiLiveProtocol.speedLabelMatches("Speed 2x", "2"))
        assertFalse(GeminiLiveProtocol.speedLabelMatches("1.5x", "2"))
        assertTrue(GeminiLiveProtocol.isSpeedRowLabel(
            "Playback speed"))
        assertTrue(GeminiLiveProtocol.isSpeedRowLabel("Speed • Normal"))
        fun el(i: Int, label: String, top: Int, right: Int) =
            GeminiLiveProtocol.ElementSummary(
                i, label, "android.widget.ImageView", false, false,
                null, GeminiLiveProtocol.IntRect(
                    right - 100, top, right, top + 100),
                clickable = true,
            )
        // List ka more-options neeche hai, gear upar settings wala.
        val gear = GeminiLiveProtocol.pickGearCandidate(
            listOf(
                el(1, "More options", 1200, 1080),
                el(2, "Settings", 120, 1080),
            ), 2340,
        )
        assertEquals(2, gear?.index)
        assertEquals("dancing cat",
            GeminiLiveProtocol.gifSearchQuery(
                "dancing cat GIF dikhao screen par"))
        val names = GeminiLiveProtocol.functionDeclarations()
            .let { arr -> (0 until arr.length()).map {
                arr.getJSONObject(it).getString("name") } }
        assertTrue(names.contains("show_gif"))
        assertTrue(names.contains("ask_user"))
        assertTrue(GeminiLiveProtocol.SYSTEM_INSTRUCTION
            .contains("ask_user"))
        assertTrue(GeminiLiveProtocol.SYSTEM_INSTRUCTION
            .contains("show_gif"))
    }

    @Test
    fun gifSources122() {
        assertEquals(listOf("funny cat", "cat"),
            GeminiLiveProtocol.gifQueryVariants("funny cat"))
        val snap = """{"data":[{"url":"https://x/full.gif",
            "animated_preview":{"url":"https://x/prev.webp",
            "mime_type":"image/webp"}},
            {"url":"https://x/two.gif"}]}"""
        assertEquals(
            listOf("https://x/prev.webp", "https://x/full.gif",
                "https://x/two.gif"),
            GeminiLiveProtocol.parseGifSnapUrls(snap))
        val ov = """{"results":[{"url":"https://x/a.jpg"},
            {"url":"https://x/b.gif"}]}"""
        assertEquals(listOf("https://x/b.gif"),
            GeminiLiveProtocol.parseOpenverseGifUrls(ov))
        val gif = ("GIF89a" + "x".repeat(100) + "NETSCAPE2.0" +
            "y".repeat(100)).toByteArray(Charsets.ISO_8859_1)
        assertTrue(GeminiLiveProtocol.isAnimatedImageBytes(gif))
        assertTrue(!GeminiLiveProtocol.isAnimatedImageBytes(
            "GIF89a12345678901234".toByteArray()))
        assertTrue(GeminiLiveProtocol.gifContentTypeOk("image/gif"))
        assertTrue(!GeminiLiveProtocol.gifContentTypeOk("text/html"))
    }

    @Test
    fun pasteAndTarget122() {
        assertTrue(GeminiLiveProtocol.isBrowserUrlBar(
            "Search or type URL", "com.android.chrome:id/url_bar"))
        assertTrue(!GeminiLiveProtocol.isBrowserUrlBar(
            "Paste link here", null))
        assertTrue(GeminiLiveProtocol.isPastePermissionDialog(
            listOf("Allow this site to paste?", "Allow", "Block")))
        assertEquals("MP3",
            GeminiLiveProtocol.visibleTargetLabel(
                "MP3 choose karo download",
                listOf("MP4", "MP3", "WEBM")))
        assertEquals(null,
            GeminiLiveProtocol.visibleTargetLabel(
                "scroll karo", listOf("MP3")))
    }

    @Test
    fun downloadPageBrain121() {
        fun el(i: Int, label: String, top: Int = 800) =
            GeminiLiveProtocol.ElementSummary(
                i, label, "android.widget.Button", false, false,
                null, GeminiLiveProtocol.IntRect(200, top, 880, top + 140),
                clickable = true,
            )
        // Preparing: download shuru nahi, bounded wait state.
        assertEquals(
            GeminiLiveProtocol.DownloadPageState.PREPARING,
            GeminiLiveProtocol.downloadPageState(
                listOf(el(1, "Preparing your download")),
                listOf("Preparing", "Please wait"),
                "yt-downloader.com", "yt-downloader.com",
            ),
        )
        // Download Now appear: ready, exact wahi tap, ad trap nahi.
        val ready = listOf(
            el(1, "Install Now", 300), el(2, "Download Now", 900),
            el(3, "MP4 720p 24 MB", 700),
        )
        assertEquals(
            GeminiLiveProtocol.DownloadPageState.READY,
            GeminiLiveProtocol.downloadPageState(
                ready, listOf("Your link is ready"),
                "yt-downloader.com", "yt-downloader.com",
                afterPreparing = true,
            ),
        )
        assertEquals(2, GeminiLiveProtocol.pickReadyDownloadButton(
            ready, listOf("MP4 720p"), afterPreparing = true)?.index)
        // Ad page par Download Now ho tab bhi download nahi.
        assertEquals(
            GeminiLiveProtocol.DownloadPageState.AD_PAGE,
            GeminiLiveProtocol.downloadPageState(
                listOf(el(1, "Download Now")),
                listOf("Redirecting", "Install now"),
                "popads.com", "yt-downloader.com",
            ),
        )
        // YouTube task Facebook site par kabhi nahi.
        assertTrue(GeminiLiveProtocol.downloadSiteViolation(
            "YouTube video download karo Chrome mein",
            "https://fbdown.com/facebook-video-downloader",
            "google.com",
        ) != null)
        assertTrue(GeminiLiveProtocol.downloadSiteViolation(
            "YouTube video download karo",
            "https://yt-downloader.com/youtube",
            "google.com",
        ) == null)
        // Ek site par tiko, switch sirf fail ke baad.
        assertTrue(GeminiLiveProtocol.downloadSiteViolation(
            "video download karo", "https://other-downloader.com/",
            "yt-downloader.com", failuresOnSite = 0,
        ) != null)
        assertTrue(GeminiLiveProtocol.downloadSiteViolation(
            "video download karo", "https://other-downloader.com/",
            "yt-downloader.com", failuresOnSite = 2,
        ) == null)
        assertTrue(GeminiLiveProtocol.SYSTEM_INSTRUCTION
            .contains("Preparing=download"))
        assertTrue(GeminiLiveProtocol.SYSTEM_INSTRUCTION
            .contains("Insta/TikTok/Facebook saver site par kabhi nahi"))
        assertTrue(GeminiLiveProtocol.SYSTEM_INSTRUCTION
            .contains("GENERAL BRAIN HAR TASK"))
    }

    @Test
    fun workflowStateHoChukaStepDobaraNahi() {
        val cp = listOf("link paste ho gaya", "search submit (enter) ho gaya")
        // Search ho gaya, enter/search dobara roka.
        assertTrue(GeminiLiveProtocol.workflowRepeatBlock(
            "press_enter", "{}", cp, 0, "video download karo") != null)
        assertTrue(GeminiLiveProtocol.workflowRepeatBlock(
            "tap_element", "{expect:search}", cp, 0,
            "video download karo") != null)
        // Link chal gaya, wahi link paste dobara roka.
        assertTrue(GeminiLiveProtocol.workflowRepeatBlock(
            "paste", "{text:https://youtu.be/x}", cp, 0,
            "video download karo") != null)
        // Result aa gaya, refresh roka.
        assertTrue(GeminiLiveProtocol.workflowRepeatBlock(
            "browser_menu", "{action:refresh}", cp, 0,
            "video download karo") != null)
        // Wahi exact type success ke baad dobara roka (1 dafa par).
        assertTrue(GeminiLiveProtocol.workflowRepeatBlock(
            "type_text", "{text:safari}", emptyList(), 1,
            "safari search karo") != null)
        // Result title mein "search" lafz ho to tap jaiz hai.
        assertTrue(GeminiLiveProtocol.workflowRepeatBlock(
            "tap_element", "{expect:search results song}",
            cp, 0, "gana chalao") == null)
        // Naya query jaiz, user khud refresh bole to jaiz.
        assertTrue(GeminiLiveProtocol.workflowRepeatBlock(
            "type_text", "{text:lofi}", emptyList(), 0,
            "lofi search karo") == null)
        assertTrue(GeminiLiveProtocol.workflowRepeatBlock(
            "browser_menu", "{action:refresh}", cp, 0,
            "page refresh karo") == null)
        // Samne sahi download option hint + galat button guard.
        val els = listOf(
            el(3, "Download Now", 540, 1200), el(4, "MP3", 200, 900), el(5, "Install", 540, 400),
        )
        val hint = GeminiLiveProtocol.samneSahiOptionHint(
            "video download karo", cp, els, listOf("MP4 720p"))
        assertTrue(hint != null && hint.contains("index 3"))
        assertTrue(GeminiLiveProtocol.wrongDownloadTapBlock(
            "video download karo", 5, "Install", els,
            listOf("MP4 720p")) != null)
        assertTrue(GeminiLiveProtocol.wrongDownloadTapBlock(
            "video download karo", 3, "Download Now", els,
            listOf("MP4 720p")) == null)
        // MP3 quality select jaiz hai.
        assertTrue(GeminiLiveProtocol.wrongDownloadTapBlock(
            "video download karo", 4, "MP3", els,
            listOf("MP4 720p")) == null)
        assertTrue(GeminiLiveProtocol.SYSTEM_INSTRUCTION
            .contains("WORKFLOW STATE"))
    }
    @Test
    fun perSiteWorkflowNayiSitePastePehle() {
        val els = listOf(
            el(2, "Paste link here", 540, 600),
            el(3, "Submit", 540, 800),
        )
        // Nayi site: paste nahi hua, submit roka paste pehle.
        val d1 = GeminiLiveProtocol.siteWorkflowDecision(
            "video download karo", "tap_element", 3, "Submit",
            "newdownloader.com", null, els,
            fieldHasLink = false, hasInputField = true,
            taskLinkKnown = true,
        )
        assertTrue(d1.action ==
            GeminiLiveProtocol.SiteAction.PASTE_FIRST)
        // Dusri site ka paste is site par nahi gina jata.
        var states = GeminiLiveProtocol.recordSiteStep(
            emptyMap(), "site-a.com",
            GeminiLiveProtocol.SiteStep.PASTE,
        )
        states = GeminiLiveProtocol.recordSiteStep(
            states, "site-a.com",
            GeminiLiveProtocol.SiteStep.SUBMIT,
        )
        assertTrue(states["site-a.com"]!!.submitted)
        val d2 = GeminiLiveProtocol.siteWorkflowDecision(
            "video download karo", "press_enter", -1, "",
            "site-b.com", states["site-b.com"], els,
            fieldHasLink = false, hasInputField = true,
            taskLinkKnown = true,
        )
        assertTrue(d2.action ==
            GeminiLiveProtocol.SiteAction.PASTE_FIRST)
        // Refresh ke baad URL gayab: paste dobara.
        val refreshed = GeminiLiveProtocol.recordSiteStep(
            states, "site-a.com",
            GeminiLiveProtocol.SiteStep.REFRESH,
        )
        assertTrue(!refreshed["site-a.com"]!!.pasted)
        val pastedState = GeminiLiveProtocol.SiteWorkflow(
            "site-a.com", pasted = true, submitted = true,
        )
        val d3 = GeminiLiveProtocol.siteWorkflowDecision(
            "video download karo", "tap_element", 3, "Submit",
            "site-a.com", pastedState, els,
            fieldHasLink = false, hasInputField = true,
            taskLinkKnown = true,
        )
        assertTrue(d3.action ==
            GeminiLiveProtocol.SiteAction.PASTE_AGAIN)
        // Field mein link hai to submit jaiz.
        val d4 = GeminiLiveProtocol.siteWorkflowDecision(
            "video download karo", "tap_element", 3, "Submit",
            "site-a.com",
            GeminiLiveProtocol.SiteWorkflow(
                "site-a.com", pasted = true,
            ),
            els, fieldHasLink = true, hasInputField = true,
            taskLinkKnown = true,
        )
        assertTrue(d4.action == GeminiLiveProtocol.SiteAction.NONE)
    }

    @Test
    fun perSiteDownloadButtonSamneWahiClick() {
        val els = listOf(
            el(3, "Download", 540, 1200),
            el(4, "Submit", 540, 800),
            el(5, "MP3", 200, 900),
        )
        // Download button samne, purani jagah Submit click roka,
        // wahi download index milega.
        val d = GeminiLiveProtocol.siteWorkflowDecision(
            "video download karo", "tap_element", 4, "Submit",
            "downloader.com",
            GeminiLiveProtocol.SiteWorkflow(
                "downloader.com", pasted = true, submitted = true,
                resultSeen = true,
            ),
            els, listOf("MP4 720p 12 MB"),
            fieldHasLink = false, hasInputField = true,
            taskLinkKnown = true,
        )
        assertTrue(d.action ==
            GeminiLiveProtocol.SiteAction.TAP_DOWNLOAD_INSTEAD)
        assertTrue(d.downloadIndex == 3)
        // Coord tap purani jagah bhi wahi download.
        val dTap = GeminiLiveProtocol.siteWorkflowDecision(
            "video download karo", "tap", 4, "Submit",
            "downloader.com", null, els, listOf("MP4 720p"),
        )
        assertTrue(dTap.action ==
            GeminiLiveProtocol.SiteAction.TAP_DOWNLOAD_INSTEAD)
        // Sahi download tap jaiz, MP3 select jaiz.
        assertTrue(GeminiLiveProtocol.siteWorkflowDecision(
            "video download karo", "tap_element", 3, "Download",
            "downloader.com", null, els, listOf("MP4 720p"),
        ).action == GeminiLiveProtocol.SiteAction.NONE)
        assertTrue(GeminiLiveProtocol.siteWorkflowDecision(
            "video download karo", "tap_element", 5, "MP3",
            "downloader.com", null, els, listOf("MP4 720p"),
        ).action == GeminiLiveProtocol.SiteAction.NONE)
        // URL likh kar submit ho gaya: submit dobara click roka.
        val dSubmit = GeminiLiveProtocol.siteWorkflowDecision(
            "video download karo", "tap_element", 4, "Submit",
            "downloader.com",
            GeminiLiveProtocol.SiteWorkflow(
                "downloader.com", pasted = true, submitted = true,
            ),
            listOf(el(4, "Submit", 540, 800)),
            fieldHasLink = true, hasInputField = true,
            taskLinkKnown = true,
        )
        assertTrue(dSubmit.action ==
            GeminiLiveProtocol.SiteAction.BLOCK_SUBMIT_AGAIN)
        // Checklist text agla step bataye.
        val note = GeminiLiveProtocol.siteChecklistText(
            "new.com", null, taskLinkKnown = true,
        )
        assertTrue(note != null && note.contains("paste=NAHI hua") &&
            note.contains("submit abhi MANA"))
        assertTrue(GeminiLiveProtocol.SYSTEM_INSTRUCTION
            .contains("PER-SITE"))
    }

    @Test
    fun webDivButtonsListMeinAyen() {
        // Div button: clickable nahi, phir bhi action label pehchana jaye.
        assertTrue(GeminiLiveProtocol.isWebActionLabel("Download Now"))
        assertTrue(GeminiLiveProtocol.isWebActionLabel("Submit"))
        assertTrue(GeminiLiveProtocol.isWebActionLabel("Convert"))
        assertTrue(GeminiLiveProtocol.isWebActionLabel("Get Link"))
        assertTrue(GeminiLiveProtocol.isWebActionLabel("MP3"))
        assertTrue(GeminiLiveProtocol.isWebActionLabel(
            "Kuch bhi", "android.widget.Button"))
        // Lambi heading/jumla button nahi.
        assertFalse(GeminiLiveProtocol.isWebActionLabel(
            "Download your favourite videos in high quality free"))
        assertFalse(GeminiLiveProtocol.isWebActionLabel("Serena - Safari"))
        // Browser cap zyada, aam app wahi purana.
        assertEquals(90, GeminiLiveProtocol.elementListCap(true, false))
        assertEquals(60, GeminiLiveProtocol.elementListCap(true, true))
        assertEquals(40, GeminiLiveProtocol.elementListCap(false, false))
        assertEquals(25, GeminiLiveProtocol.elementListCap(false, true))
        // Web button list mein tag ke sath aur cap se bahar na gire:
        // 60 aam elements ke baad bhi Download Now top mein aye.
        val many = (1..60).map {
            GeminiLiveProtocol.ElementSummary(
                it, "Item $it", "android.view.View", false, false,
                rect = GeminiLiveProtocol.IntRect(0, it * 30, 400, it * 30 + 28),
                clickable = true,
            )
        } + GeminiLiveProtocol.ElementSummary(
            99, "Download Now", "android.view.View", false, false,
            rect = GeminiLiveProtocol.IntRect(100, 1800, 900, 1950),
            clickable = false, webAction = true,
        )
        val text = GeminiLiveProtocol.formatElements(
            many, maxItems = 90, screenW = 1080, screenH = 2340,
        )
        assertTrue(text.contains("99: Download Now"))
        assertTrue(text.contains("[web-button]"))
        assertTrue(99 in GeminiLiveProtocol.marksIndices(many, max = 90))
        // Browser frame bara/saaf, aam app wahi.
        assertEquals(900 to 75, GeminiLiveProtocol.frameQuality(
            GeminiLiveProtocol.FrameMode.AUTO,
            explicitCheck = false, afterTool = true,
            screenChanged = false, smallElementRatio = 0.0,
            detailTask = false, isBrowser = true,
        ))
        assertEquals(640 to 55, GeminiLiveProtocol.frameQuality(
            GeminiLiveProtocol.FrameMode.AUTO,
            explicitCheck = false, afterTool = true,
            screenChanged = false, smallElementRatio = 0.0,
            detailTask = false, isBrowser = false,
        ))
    }

    @org.junit.Test
    fun ytDownloadInstaTiktokSaverHarRasteRoka() {
        // "YT" boli bhi platform hai, sirf "youtube" nahi.
        assertEquals("youtube",
            GeminiLiveProtocol.downloadPlatformOf("YT ki video"))
        assertEquals("instagram",
            GeminiLiveProtocol.downloadPlatformOf("instasave.site"))
        assertEquals("tiktok",
            GeminiLiveProtocol.downloadPlatformOf("savetik.app"))
        // YT task: Insta/TikTok/Facebook saver tap/type/open roka.
        assertTrue(GeminiLiveProtocol.wrongPlatformTargetBlock(
            "YT ki video download karo",
            "Instagram Video Downloader - instasave.site",
        ) != null)
        assertTrue(GeminiLiveProtocol.wrongPlatformTargetBlock(
            "youtube video mp4 download",
            "https://savetik.app/tiktok-downloader",
        ) != null)
        assertTrue(GeminiLiveProtocol.wrongPlatformTargetBlock(
            "YT video download karo", "fbdown.com facebook saver",
        ) != null)
        // Source host youtube.com, task mein platform nahi bola.
        assertTrue(GeminiLiveProtocol.wrongPlatformTargetBlock(
            "is video ko download karo", "snapinsta.app",
            contextHost = "youtube.com",
        ) != null)
        assertTrue(GeminiLiveProtocol.downloadSiteViolation(
            "YT ki video download karo",
            "https://instasave.site/", "google.com",
        ) != null)
        // Sahi YT site jaiz, insta task par insta site jaiz.
        assertTrue(GeminiLiveProtocol.wrongPlatformTargetBlock(
            "YT video download karo", "yt-downloader.com youtube",
        ) == null)
        assertTrue(GeminiLiveProtocol.wrongPlatformTargetBlock(
            "insta reel download karo", "snapinsta.app",
        ) == null)
        // Download task na ho to guard khamosh.
        assertTrue(GeminiLiveProtocol.wrongPlatformTargetBlock(
            "instagram kholo", "instasave.site",
        ) == null)
    }

    @org.junit.Test
    fun playSearchKeBaadRandomUrlTapRoka() {
        fun el(i: Int, label: String, editable: Boolean = false) =
            GeminiLiveProtocol.ElementSummary(
                i, label, "android.view.ViewGroup", editable, false,
                null,
                GeminiLiveProtocol.IntRect(0, i * 300, 1080, i * 300 + 280),
                true)
        val els = listOf(
            el(1, "Search YouTube", editable = true),
            el(2, "Safari Official Audio Song 3:42"),
            el(3, "Home"),
        )
        // Search/URL bar tap roka, best result bataya.
        val urlBlock = GeminiLiveProtocol.playTapRedirect(
            "play Safari on YouTube", 1, "Search YouTube",
            "com.google.android.youtube:id/search_edit_text",
            true, els,
        )
        assertTrue(urlBlock != null && urlBlock.contains("index 2"))
        // Random tap roka.
        assertTrue(GeminiLiveProtocol.playTapRedirect(
            "play Safari on YouTube", 3, "Home", null, false, els,
        ) != null)
        // Best result tap jaiz.
        assertTrue(GeminiLiveProtocol.playTapRedirect(
            "play Safari on YouTube", 2,
            "Safari Official Audio Song 3:42", null, false, els,
        ) == null)
        assertTrue(GeminiLiveProtocol.isSearchBarElement(
            "youtube.com", "omnibox", true))
    }

    @org.junit.Test
    fun exactPhotoScreenshotPasteBanned() {
        val task = "camera se photo lo, Gemini mein hairstyle fix karo"
        // Asal photo maujood: screenshot/paste/picker sab roka.
        assertTrue(GeminiLiveProtocol.screenshotInsteadOfPhotoBlock(
            task, "take_screenshot", hasCapturedPhoto = true,
            capturedAgeMs = 60_000,
        ) != null)
        assertTrue(GeminiLiveProtocol.screenshotInsteadOfPhotoBlock(
            task, "paste", hasCapturedPhoto = true,
            capturedAgeMs = 60_000,
        ) != null)
        assertTrue(GeminiLiveProtocol.screenshotInsteadOfPhotoBlock(
            task, "tap_element", "Attach photo",
            hasCapturedPhoto = true, capturedAgeMs = 60_000,
        ) != null)
        // Photo na ho ya user khud screenshot mange to jaiz.
        assertTrue(GeminiLiveProtocol.screenshotInsteadOfPhotoBlock(
            task, "take_screenshot", hasCapturedPhoto = false,
            capturedAgeMs = 0,
        ) == null)
        assertTrue(GeminiLiveProtocol.screenshotInsteadOfPhotoBlock(
            "screenshot bhejo", "take_screenshot",
            hasCapturedPhoto = true, capturedAgeMs = 60_000,
        ) == null)
        // Screenshot newest ho tab bhi exact photo wahi asal wali.
        val records = listOf(
            GeminiLiveProtocol.ImageRecord(
                10, "IMG_20261220_105400.jpg", 1000),
            GeminiLiveProtocol.ImageRecord(
                11, "FreePilot_20261220_105500.png", 1060),
            GeminiLiveProtocol.ImageRecord(
                12, "Screenshot_20261220.png", 1120),
        )
        assertEquals(10L, GeminiLiveProtocol.newestRealImageRecord(
            records)?.id)
        assertEquals(10L, GeminiLiveProtocol.pickCapturedImage(
            9L, records)?.id)
        assertTrue(GeminiLiveProtocol.isScreenshotImageName(
            "Screenshot_2026.png"))
        assertFalse(GeminiLiveProtocol.isScreenshotImageName(
            "IMG_2026.jpg"))
    }

    @org.junit.Test
    fun harPasteSendPreVerifyGate() {
        val task = "Gemini mein hairstyle fix karo photo attach karke"
        // Ainvi paste: clipboard khali / field editable nahi.
        assertTrue(GeminiLiveProtocol.pastePreVerifyBlock(
            task, "", "Message", null, true,
            listOf("Attach", "Gallery"), clipboardIsImage = false,
            clipboardHasText = false, hasCapturedPhoto = true,
        ) != null)
        assertTrue(GeminiLiveProtocol.pastePreVerifyBlock(
            task, "hello", "Photo", null, false,
            listOf("Attach"), clipboardIsImage = false,
            clipboardHasText = true, hasCapturedPhoto = true,
        ) != null)
        // Photo clipboard paste ki jagah attach attempt.
        val photoPaste = GeminiLiveProtocol.pastePreVerifyBlock(
            task, "", "Ask Gemini", null, true,
            listOf("Attach", "Gallery", "Camera"),
            clipboardIsImage = true, clipboardHasText = false,
            hasCapturedPhoto = true,
        )
        assertTrue(photoPaste != null &&
            photoPaste.contains("attach_exact_image"))
        // Sahi text paste jaiz.
        assertTrue(GeminiLiveProtocol.pastePreVerifyBlock(
            "message bhejo", "Kal meeting hai", "Message", null,
            true, listOf("Send"), clipboardIsImage = false,
            clipboardHasText = true, hasCapturedPhoto = false,
        ) == null)
        // Send: photo attach verify na ho to roka, khali bhi roka.
        assertTrue(GeminiLiveProtocol.sendPreVerifyBlock(
            task, listOf("hairstyle fix karo"),
            listOf("Ask Gemini", "Send"), "Send",
            hasCapturedPhoto = true,
        ) != null)
        assertTrue(GeminiLiveProtocol.sendPreVerifyBlock(
            "message bhejo", emptyList(), listOf("Send"), "Send",
            hasCapturedPhoto = false,
        ) != null)
        // Attachment + prompt verify ho to send jaiz.
        assertTrue(GeminiLiveProtocol.sendPreVerifyBlock(
            task, listOf("hairstyle fix karo"),
            listOf("Remove attachment", "IMG_1.jpg", "Send"),
            "Send", hasCapturedPhoto = true,
        ) == null)
        assertTrue(GeminiLiveProtocol.sendPreVerifyBlock(
            "message bhejo", listOf("Kal meeting hai"),
            listOf("Send"), "Send", hasCapturedPhoto = false,
        ) == null)
        // Galat send candidate roka.
        assertTrue(GeminiLiveProtocol.sendPreVerifyBlock(
            "message bhejo", listOf("hello"), listOf("Home"),
            "Home", hasCapturedPhoto = false,
        ) != null)
    }

    @Test
    fun setupTrimmedCoreAndAutoNextModel() {
        val full = GeminiLiveProtocol.setupMessage("gemini-live-1", true)
        val minimal = GeminiLiveProtocol.setupMessage(
            "gemini-live-1", false, null, false, minimalTools = true,
        )
        // 1.2.6 log: 60084 bytes timeout. Ab core instruction.
        assertTrue(full.toByteArray().size < 36000)
        assertTrue(minimal.toByteArray().size < 20000)
        assertTrue(GeminiLiveProtocol.CORE_INSTRUCTION.length < 6000)
        assertEquals(
            "gemini-4-live",
            GeminiLiveProtocol.nextModelAfterSetupFail("gemini-live-1", 0),
        )
        assertEquals(
            "gemini-3.8-live",
            GeminiLiveProtocol.nextModelAfterSetupFail("gemini-4-live", 1),
        )
        assertTrue(
            GeminiLiveProtocol.nextModelAfterSetupFail("gemini-4-live", 5)
                == null,
        )
    }

    @Test
    fun playCandidateStopwordsMixNahi() {
        fun el(i: Int, label: String) = GeminiLiveProtocol.ElementSummary(
            i, label, "android.view.View", false, false,
            rect = GeminiLiveProtocol.IntRect(0, i * 100, 900, i * 100 + 90),
            clickable = true,
        )
        val home = listOf(el(17,
            "Mix - AASHIQUI 2 MASHUP FULL SONG - Jeet Ganguly, " +
                "Arijit Singh, Mithoon, and more - 50+ videos"))
        // Tap K: 'open/and' stopword, Mix candidate kabhi nahi.
        assertTrue(GeminiLiveProtocol.pickPlayResult(
            home, "Open YouTube and play Tap K.") == null)
        assertEquals("Tap K", GeminiLiveProtocol.playQuery(
            "Open YouTube and play Tap K."))
        assertEquals("Serena Safari", GeminiLiveProtocol.playQuery(
            "Open YouTube and play Serena Safari."))
        val results = listOf(
            el(1, "Serena Safari Official Audio 3:45"),
            el(2, "Mix - Bollywood songs and more"),
        )
        assertEquals(1, GeminiLiveProtocol.pickPlayResult(
            results, "Open YouTube and play Serena Safari.")?.index)
    }

    @Test
    fun decisionRequestAndParse() {
        val els = listOf(
            GeminiLiveProtocol.ElementSummary(
                3, "Download Now", "android.view.View",
                false, false, clickable = true),
            GeminiLiveProtocol.ElementSummary(
                5, "Install", "android.view.View",
                false, false, clickable = true),
        )
        val req = JSONObject(GeminiLiveProtocol.decisionRequest(
            "video download karo", "download", els, "aGVsbG8="))
        assertEquals("gemini-decision-2", req.getString("model"))
        val q = req.getJSONObject("questions").getJSONObject("button")
        assertEquals("choice", q.getString("type"))
        assertTrue(q.getJSONObject("criteria").has("el_3"))
        assertTrue(q.getJSONObject("criteria").has("other"))
        val input = req.getJSONArray("input")
        assertEquals("image", input.getJSONObject(1).getString("type"))
        assertEquals("image/jpeg",
            input.getJSONObject(1).getString("mime_type"))
        val pick = GeminiLiveProtocol.parseDecisionPick(
            """{"answers":{"button":{"choice":"el_3",""" +
            """"confidence":0.91,"probabilities":""" +
            """{"el_3":0.91,"el_5":0.05,"other":0.04}}}}""")
        assertEquals(3, pick?.index)
        assertTrue((pick?.probability ?: 0.0) > 0.9)
        assertTrue(GeminiLiveProtocol.parseDecisionPick(
            """{"answers":{"button":{"choice":"other",""" +
            """"confidence":0.8}}}""") == null)
        assertTrue(GeminiLiveProtocol.parseDecisionPick("bad") == null)
        // Allowed index filtering + clamped probabilities.
        assertTrue(
            GeminiLiveProtocol.parseDecisionPick(
                """{"answers":{"button":{"choice":"el_3","confidence":1.4,"probabilities":{"el_3":1.4}}}}""",
                allowedIndices = setOf(5),
            ) == null,
        )
        val clamped = GeminiLiveProtocol.parseDecisionPick(
            """{"answers":{"button":{"choice":"el_5","confidence":1.5,"probabilities":{"el_5":1.5}}}}""",
            allowedIndices = setOf(5),
        )
        assertEquals(5, clamped?.index)
        assertEquals(1.0, clamped?.probability ?: 0.0, 0.001)
    }

    @Test
    fun workflowSafetyAndAccuracyRegressions() {
        // Device toggles must not kill the session as "stop task".
        assertFalse(GeminiLiveProtocol.isStopInstruction("WiFi band karo"))
        assertFalse(GeminiLiveProtocol.isStopInstruction("flashlight band karo"))
        assertFalse(GeminiLiveProtocol.isStopInstruction("music band karo"))
        assertTrue(GeminiLiveProtocol.isStopInstruction("stop task"))

        // checkpointForTool inspects stripped header only and rejects negative phrasing.
        assertEquals(
            null,
            GeminiLiveProtocol.checkpointForTool(
                "wait_for_download", "{}", "DOWNLOAD ABHI MUKAMMAL NAHI",
            ),
        )
        assertEquals(
            null,
            GeminiLiveProtocol.checkpointForTool(
                "tap_element", """{"expect":"disconnect"}""", "tapped",
            ),
        )
        assertEquals(
            "vpn connect button press ho gaya",
            GeminiLiveProtocol.checkpointForTool(
                "tap_element", """{"expect":"connect"}""", "tapped",
            ),
        )

        // toolSignature preserves numeric/short args.
        assertNotEquals(
            GeminiLiveProtocol.toolSignature("set_slider", """{"percent":20}"""),
            GeminiLiveProtocol.toolSignature("set_slider", """{"percent":80}"""),
        )

        // Link sharing allowed when explicitly asked; banned otherwise.
        assertEquals(
            null,
            GeminiLiveProtocol.linkShareBlockReason(
                "video link bhejo Ali ko", "https://youtu.be/abc123",
            ),
        )
        assertTrue(
            GeminiLiveProtocol.linkShareBlockReason(
                "image bhejo Ali ko", "https://youtu.be/abc123",
            ) != null,
        )

        // Unnamed site: exact Brave wins over pinned Chrome.
        assertEquals(
            "com.brave.browser",
            GeminiLiveProtocol.preferredBrowserPackage(
                listOf("com.brave.browser", "com.android.chrome"),
                "download karo",
                pinned = "com.android.chrome",
            ),
        )

        // Download page state keeps PREPARING ahead of READY before preparing finishes.
        val prepWithBtn = listOf(
            GeminiLiveProtocol.ElementSummary(
                1, "Preparing download...", "android.widget.TextView", false, false,
            ),
            GeminiLiveProtocol.ElementSummary(
                2, "Download Now", "android.widget.Button", false, false, clickable = true,
            ),
        )
        assertEquals(
            GeminiLiveProtocol.DownloadPageState.PREPARING,
            GeminiLiveProtocol.downloadPageState(prepWithBtn, prepWithBtn.map { it.label }, "example.com", "example.com", afterPreparing = false),
        )

        // Play results exclude Mix/Playlist and support Unicode queries.
        val results = listOf(
            GeminiLiveProtocol.ElementSummary(
                1, "Mix - دل دل پاکستان 50+ videos", "android.view.View",
                false, false, clickable = true,
            ),
            GeminiLiveProtocol.ElementSummary(
                2, "دل دل پاکستان Official Audio 4:02", "android.view.View",
                false, false, clickable = true,
            ),
        )
        assertEquals(
            2,
            GeminiLiveProtocol.pickPlayResult(results, "دل دل پاکستان play karo")?.index,
        )

        // Speed label matching handles decimal/spaced variants.
        assertTrue(GeminiLiveProtocol.speedLabelMatches("1.25 x", "1.25"))
        assertTrue(GeminiLiveProtocol.speedLabelMatches("2x (Fast)", "2"))
        assertTrue(GeminiLiveProtocol.isExactSpeedChipLabel("Normal"))

        // Sparse vision note, reflection nudge, and stale guard.
        assertTrue(GeminiLiveProtocol.sparseTreeVisionNote(1) != null)
        assertEquals(null, GeminiLiveProtocol.sparseTreeVisionNote(10))
        assertTrue(GeminiLiveProtocol.shouldReflect(2))
        assertFalse(GeminiLiveProtocol.shouldReflect(1))
        assertFalse(
            GeminiLiveProtocol.staleCandidateAllowed(
                "ok",
                GeminiLiveProtocol.ElementSummary(
                    1, "OK", "android.widget.Button", false, false, clickable = true,
                ),
            ),
        )

        // Unmatched parens rejected; normalizeUrl rejects javascript:.
        assertEquals(null, GeminiLiveProtocol.calculateExpression("(1+2"))
        assertEquals(null, GeminiLiveProtocol.normalizeUrl("javascript:alert(1)"))
        assertEquals(null, GeminiLiveProtocol.normalizeUrl("youtube"))
        assertEquals("https://example.com", GeminiLiveProtocol.normalizeUrl("example.com"))

        // Countdown ignores "5s ago".
        assertEquals(null, GeminiLiveProtocol.parseAdCountdownSeconds(listOf("5s ago")))

        // Popup trap word cannot be bypassed by appending "close".
        val trap = GeminiLiveProtocol.PopupCandidate(
            1, "Install now or close", null,
            GeminiLiveProtocol.IntRect(10, 10, 300, 120),
            clickable = true, editable = false,
        )
        assertEquals(null, GeminiLiveProtocol.scorePopupCandidate(trap, 1080, 2400))

        // Maps "my location" does not force whoer.net.
        assertTrue(
            GeminiLiveProtocol.missingDoneMilestones(
                "Google Maps mein my location dikhao", emptyList(), emptyList(),
            ).isEmpty(),
        )
        // Message field allows sending an email address.
        assertEquals(
            null,
            GeminiLiveProtocol.fieldMismatch(
                "user@example.com", GeminiLiveProtocol.FieldPurpose.MESSAGE,
            ),
        )
    }

    @Test
    fun selfieFacingAndFlipControlLabels() {
        assertTrue(GeminiLiveProtocol.wantsFrontCamera("selfie lo camera se"))
        assertTrue(GeminiLiveProtocol.wantsFrontCamera("front camera se photo lo"))
        assertFalse(GeminiLiveProtocol.wantsFrontCamera("back camera se photo lo"))

        fun camEl(
            idx: Int,
            label: String,
            top: Int = 200,
            viewId: String? = null,
            clickable: Boolean = true,
            editable: Boolean = false,
        ) = GeminiLiveProtocol.ElementSummary(
            index = idx,
            label = label,
            className = "android.widget.ImageButton",
            editable = editable,
            scrollable = false,
            viewId = viewId,
            rect = GeminiLiveProtocol.IntRect(100, top, 240, top + 140),
            clickable = clickable,
        )

        // Toggle/switch control labeled "Front camera" means tapping switches to front -> currently BACK.
        val toggleToFront = camEl(
            1, "Front camera", viewId = "com.motorola.camera3:id/toggle_camera",
        )
        assertEquals(
            GeminiLiveProtocol.CameraFacing.BACK,
            GeminiLiveProtocol.cameraState(listOf(toggleToFront)).facing,
        )
        // Plain status label without toggle/switch/flip control preserves FRONT reading.
        assertEquals(
            GeminiLiveProtocol.CameraFacing.FRONT,
            GeminiLiveProtocol.cameraState(listOf(camEl(1, "Front camera"))).facing,
        )

        val pickerFlip = GeminiLiveProtocol.CameraCandidate(
            index = 2,
            label = "",
            viewId = "camera_picker",
            rect = GeminiLiveProtocol.IntRect(850, 1950, 990, 2090),
            clickable = true,
            editable = false,
            packageName = "com.android.camera",
            className = "android.widget.ImageView",
        )
        assertTrue(GeminiLiveProtocol.scoreFlip(pickerFlip, 1080, 2340) != null)
    }

    @Test
    fun chromeOpenTabsTitleAndHomepagePasteNotHijacked() {
        fun webEl(
            idx: Int,
            label: String,
            top: Int,
            editable: Boolean = false,
            cls: String = "android.widget.Button",
        ) = GeminiLiveProtocol.ElementSummary(
            index = idx,
            label = label,
            className = cls,
            editable = editable,
            scrollable = false,
            rect = GeminiLiveProtocol.IntRect(60, top, 980, top + 120),
            clickable = true,
        )

        val cp = GeminiLiveProtocol.detectPageCheckpoint(
            "com.android.chrome",
            listOf(
                webEl(1, "Home", 100),
                webEl(2, "2 open tabs, tap to switch tabs", 120),
                webEl(3, "y2mate.com", 110),
                webEl(4, "YouTube to MP4 Converter", 420),
            ),
        )
        assertEquals(2, cp.tabCount)
        assertEquals("y2mate.com", cp.host)
        assertEquals("YouTube to MP4 Converter", cp.title)

        // Homepage has both header "Download" link and empty input + "Convert" button:
        // before paste/submit, do NOT hijack into TAP_DOWNLOAD_INSTEAD.
        val homepageEls = listOf(
            webEl(1, "Download", 200),
            webEl(2, "Paste YouTube link", 500, editable = true, cls = "android.widget.EditText"),
            webEl(3, "Convert", 700),
        )
        val convertDecision = GeminiLiveProtocol.siteWorkflowDecision(
            "YouTube video download karo", "tap_element", 3, "Convert",
            "y2mate.com", null, homepageEls,
            screenTexts = listOf("YouTube Video Downloader"),
            fieldHasLink = false, hasInputField = true, taskLinkKnown = true,
        )
        assertEquals(GeminiLiveProtocol.SiteAction.PASTE_FIRST, convertDecision.action)
        assertEquals(
            null,
            GeminiLiveProtocol.wrongDownloadTapBlock(
                "YouTube video download karo", 3, "Convert", homepageEls,
                listOf("YouTube Video Downloader"),
            ),
        )
        assertTrue(GeminiLiveProtocol.sameBaseDomain("dl2.y2mate.com", "www.y2mate.com"))
        assertFalse(GeminiLiveProtocol.sameBaseDomain("popads.net", "y2mate.com"))
    }

    @Test
    fun geminiExactPhotoAttachAndUriPasteFallback() {
        // Screenshots remain strictly banned even after attach_exact_image attempt.
        assertTrue(
            GeminiLiveProtocol.screenshotInsteadOfPhotoBlock(
                "camera se photo lo aur Gemini mein edit karo",
                "take_screenshot", "", hasCapturedPhoto = true,
                capturedAgeMs = 5000, exactAttachAlreadyTried = true,
            ) != null,
        )
        // Generic picker tap blocked before attach_exact_image, unlocked afterwards or on exact filename.
        assertTrue(
            GeminiLiveProtocol.screenshotInsteadOfPhotoBlock(
                "photo ko Gemini mein edit karo", "tap_element", "Gallery",
                hasCapturedPhoto = true, capturedAgeMs = 5000,
                capturedPhotoName = "IMG_20260405.jpg",
                exactAttachAlreadyTried = false,
            ) != null,
        )
        assertEquals(
            null,
            GeminiLiveProtocol.screenshotInsteadOfPhotoBlock(
                "photo ko Gemini mein edit karo", "tap_element", "Gallery",
                hasCapturedPhoto = true, capturedAgeMs = 5000,
                capturedPhotoName = "IMG_20260405.jpg",
                exactAttachAlreadyTried = true,
            ),
        )
        // Captured camera MediaStore URI paste allowed, random image paste blocked.
        // Gemini Android image paste nahi karta, captured bhi nahi.
        assertTrue(
            GeminiLiveProtocol.pastePreVerifyBlock(
                "Gemini mein photo edit karo", "", "Ask Gemini",
                "composer_input", targetEditable = true,
                screenLabels = listOf("Ask Gemini"),
                clipboardIsImage = true, clipboardHasText = false,
                hasCapturedPhoto = true, clipboardIsCapturedPhoto = true,
            ) != null,
        )
        assertTrue(
            GeminiLiveProtocol.hasAttachmentIndicator(listOf("Clear attachment", "attachment_preview")),
        )
        assertTrue(
            GeminiLiveProtocol.hasAttachmentIndicator(listOf("Uploaded image")),
        )
    }

    @Test
    fun aiEditRequiresDetailedPromptAndBlocksEmptySend() {
        val task = "camera se photo lo aur Gemini mein background change karo"
        assertTrue(GeminiLiveProtocol.isAiEditOrPromptTask(task))
        val emptyPromptBlock = GeminiLiveProtocol.sendPreVerifyBlock(
            instruction = task,
            fieldTexts = listOf(""),
            screenLabels = listOf("Uploaded image", "Send"),
            sendCandidateLabel = "Send",
            hasCapturedPhoto = true,
        )
        assertTrue(emptyPromptBlock != null && emptyPromptBlock.contains("~10 lines"))
        val detailedPromptOk = GeminiLiveProtocol.sendPreVerifyBlock(
            instruction = task,
            fieldTexts = listOf(
                "Edit the attached portrait photo carefully while preserving the subject's exact face and lighting...",
            ),
            screenLabels = listOf("Uploaded image", "Send"),
            sendCandidateLabel = "Send",
            hasCapturedPhoto = true,
        )
        assertEquals(null, detailedPromptOk)
    }

    @Test
    fun strictScopeBlocksUnrequestedSocialTaps() {
        val dlTask = "YouTube se ye video download karo"
        assertTrue(
            GeminiLiveProtocol.isUnrequestedSocialActionBlock(dlTask, "Subscribe") != null,
        )
        assertTrue(
            GeminiLiveProtocol.isUnrequestedSocialActionBlock(
                dlTask, "Subscribed", "com.google.android.youtube:id/subscribe_button",
            ) != null,
        )
        assertTrue(
            GeminiLiveProtocol.isUnrequestedSocialActionBlock(dlTask, "Follow") != null,
        )
        assertEquals(
            null,
            GeminiLiveProtocol.isUnrequestedSocialActionBlock(dlTask, "Share"),
        )
        assertEquals(
            null,
            GeminiLiveProtocol.isUnrequestedSocialActionBlock(
                "YouTube channel subscribe karo", "Subscribe",
            ),
        )
    }

    @Test
    fun lowAdDownloaderHostsAndBravePriority() {
        assertEquals("cobalt.tools", GeminiLiveProtocol.extractHost("https://cobalt.tools/"))
        assertEquals("youtube", GeminiLiveProtocol.downloadPlatformOf("cobalt.tools"))
        assertEquals("youtube", GeminiLiveProtocol.downloadPlatformOf("ezmp3.cc"))
        assertEquals("youtube", GeminiLiveProtocol.downloadPlatformOf("y2down.cc"))
        assertEquals("youtube", GeminiLiveProtocol.downloadPlatformOf("ymp4.download"))
        assertEquals("com.brave.browser", GeminiLiveProtocol.ADBLOCK_BROWSERS.first())
        val installed = listOf("com.android.chrome", "com.brave.browser")
        assertEquals(
            "com.brave.browser",
            GeminiLiveProtocol.preferredBrowserPackage(installed, "YouTube video download karo"),
        )
        assertEquals(
            "com.android.chrome",
            GeminiLiveProtocol.preferredBrowserPackage(installed, "Chrome mein YouTube video download karo"),
        )
    }

    @Test
    fun siteOpeningBraveUnnamedNamedLiteral() {
        val installed = listOf("com.android.chrome", "com.brave.browser")
        // Unnamed download/site: exact Brave even if Chrome pinned/foreground.
        assertEquals(
            "com.brave.browser",
            GeminiLiveProtocol.chooseBrowserForSite(
                installed, "YouTube video download karo gallery mein",
                pinned = "com.android.chrome",
            ),
        )
        assertEquals(
            "com.brave.browser",
            GeminiLiveProtocol.preferredBrowserPackage(
                installed, "ye site kholo",
                pinned = "com.android.chrome",
                foreground = "com.android.chrome",
            ),
        )
        // Named browser literal.
        assertEquals(
            "com.android.chrome",
            GeminiLiveProtocol.chooseBrowserForSite(installed, "Chrome mein site kholo"),
        )
        assertEquals(
            "com.brave.browser",
            GeminiLiveProtocol.chooseBrowserForSite(installed, "Brave mein site kholo"),
        )
        // Named but not installed: no silent substitute.
        assertEquals(
            null,
            GeminiLiveProtocol.chooseBrowserForSite(
                listOf("com.brave.browser"), "Chrome mein site kholo",
            ),
        )
    }

    @Test
    fun recommendNextActionsWorkflowAndFastFallback() {
        fun el(
            idx: Int,
            label: String,
            top: Int = 400,
            editable: Boolean = false,
            clickable: Boolean = true,
            enabled: Boolean = true,
        ) = GeminiLiveProtocol.ElementSummary(
            index = idx,
            label = label,
            className = if (editable) "android.widget.EditText" else "android.widget.Button",
            editable = editable,
            scrollable = false,
            rect = GeminiLiveProtocol.IntRect(60, top, 980, top + 120),
            clickable = clickable,
            enabled = enabled,
        )

        val kbTip = GeminiLiveProtocol.recommendNextActions(
            instruction = "YouTube video download karo",
            packageName = "com.brave.browser",
            elements = listOf(el(1, "Paste YouTube URL", top = 500, editable = true)),
            keyboardOpen = true,
        )
        assertTrue(
            kbTip != null &&
                kbTip.contains("[AI RECOMMEND]") &&
                kbTip.contains("Soft keyboard"),
        )

        val needAttach = GeminiLiveProtocol.recommendNextActions(
            instruction = "camera se photo lo aur Gemini mein background change karo",
            packageName = "com.google.android.apps.bard",
            elements = listOf(
                el(1, "Add image", top = 1900),
                el(2, "Ask Gemini", top = 2000, editable = true),
            ),
        )
        assertTrue(needAttach != null && needAttach.contains("Photo abhi attach nahi dikhi"))

        val readyToSend = GeminiLiveProtocol.recommendNextActions(
            instruction = "camera se photo lo aur Gemini mein background change karo",
            packageName = "com.google.android.apps.bard",
            elements = listOf(
                el(1, "Uploaded image", top = 1600, clickable = false),
                el(
                    2,
                    "Replace the background with a sunlit forest while preserving natural face detail and shadows.",
                    top = 1800,
                    editable = true,
                ),
                el(3, "Send", top = 1950),
            ),
        )
        assertTrue(readyToSend != null && readyToSend.contains("Photo aur prompt ready hain"))

        val preparingTip = GeminiLiveProtocol.recommendNextActions(
            instruction = "YouTube video download karo",
            packageName = "com.brave.browser",
            elements = listOf(
                el(1, "clipto.com", top = 110),
                el(2, "Preparing video, please wait", top = 700, clickable = false),
            ),
            screenTexts = listOf("clipto.com", "Preparing video, please wait"),
        )
        assertTrue(preparingTip != null && preparingTip.contains("Preparing/Converting"))

        val readyDlTip = GeminiLiveProtocol.recommendNextActions(
            instruction = "YouTube video download karo",
            packageName = "com.brave.browser",
            elements = listOf(
                el(1, "clipto.com", top = 110),
                el(2, "Download Video MP4 720p", top = 700),
            ),
            screenTexts = listOf("clipto.com", "Download Video MP4 720p"),
        )
        assertTrue(
            readyDlTip != null &&
                readyDlTip.contains("Best verified Download button: index 2"),
        )

        val siteFailTip = GeminiLiveProtocol.recommendNextActions(
            instruction = "YouTube video download karo",
            packageName = "com.brave.browser",
            elements = listOf(el(1, "clipto.com", top = 110), el(2, "Download", top = 700)),
            screenTexts = listOf("clipto.com", "Download"),
            consecutiveFailures = 1,
            siteFailures = 2,
        )
        assertTrue(
            siteFailTip != null &&
                siteFailTip.contains("FAST FALLBACK") &&
                siteFailTip.contains("savefrom"),
        )
    }

    @Test
    fun duplicateSubmitAndTruncatedUrlGuards() {
        assertTrue(GeminiLiveProtocol.isDuplicateSubmit("surah rehman", "Surah Rehman ", 1500))
        assertFalse(GeminiLiveProtocol.isDuplicateSubmit("surah rehman", "surah yaseen", 1500))
        assertFalse(GeminiLiveProtocol.isDuplicateSubmit("surah rehman", "surah rehman", 9000))
        assertFalse(GeminiLiveProtocol.isDuplicateSubmit("", "surah rehman", 500))

        assertTrue(GeminiLiveProtocol.looksTruncatedUrl("https://youtu.be/1OA..."))
        assertTrue(GeminiLiveProtocol.looksTruncatedUrl("https://www.youtube.com/watch?v=abc…"))
        assertFalse(GeminiLiveProtocol.looksTruncatedUrl("https://youtu.be/1OAbcdefghijk"))
        assertFalse(GeminiLiveProtocol.looksTruncatedUrl("please wait..."))
    }

    @Test
    fun siteWorkflowDecisionAllowsFormatScrollForMp3() {
        val resultEls = listOf(
            GeminiLiveProtocol.ElementSummary(
                1, "Download Video MP4 720p", "android.widget.Button",
                editable = false, scrollable = false,
                rect = GeminiLiveProtocol.IntRect(60, 700, 980, 820),
                clickable = true,
            ),
            GeminiLiveProtocol.ElementSummary(
                2, "Format Options", "android.widget.HorizontalScrollView",
                editable = false, scrollable = true,
                rect = GeminiLiveProtocol.IntRect(60, 500, 980, 620),
                clickable = false,
            ),
        )
        val mp3Scroll = GeminiLiveProtocol.siteWorkflowDecision(
            instruction = "YouTube video ko MP3 audio mein download karo",
            toolName = "scroll",
            tappedIndex = -1,
            tappedLabel = "",
            host = "clipto.com",
            state = null,
            elements = resultEls,
            screenTexts = listOf("Ready to download", "Download Video MP4 720p"),
            fieldHasLink = false,
            hasInputField = false,
            taskLinkKnown = true,
        )
        assertEquals(GeminiLiveProtocol.SiteAction.NONE, mp3Scroll.action)

        val mp4ScrollHijack = GeminiLiveProtocol.siteWorkflowDecision(
            instruction = "YouTube video download karo",
            toolName = "scroll",
            tappedIndex = -1,
            tappedLabel = "",
            host = "clipto.com",
            state = null,
            elements = resultEls,
            screenTexts = listOf("Ready to download", "Download Video MP4 720p"),
            fieldHasLink = false,
            hasInputField = false,
            taskLinkKnown = true,
        )
        assertEquals(GeminiLiveProtocol.SiteAction.TAP_DOWNLOAD_INSTEAD, mp4ScrollHijack.action)
    }

    @org.junit.Test fun v142RootFixes() {
        assertTrue(GeminiLiveProtocol.shouldSkipLive1(1000, 2000))
        assertTrue(!GeminiLiveProtocol.shouldSkipLive1(0, 2000))
        assertEquals(1, GeminiLiveProtocol.copyLinkIndex(listOf("Quick Share","Copy link")))
        // YouTube sheet par sirf "Copy" likha hota hai, wahi exact copy hai.
        assertEquals(1, GeminiLiveProtocol.copyLinkIndex(listOf("Quick Share","Copy")))
        assertTrue(GeminiLiveProtocol.isCopyLinkLabel("Copy"))
        assertTrue(!GeminiLiveProtocol.isCopyLinkLabel("Quick Share"))
        assertTrue(GeminiLiveProtocol.pressBackBlock("Play song on YouTube", listOf("Search")) != null)
        assertTrue(GeminiLiveProtocol.pressBackBlock("Play song", listOf("Skip ad")) == null)
        assertTrue(GeminiLiveProtocol.retypeBlock("play x","https://youtu.be/x","com.gold.android.youtube",true) != null)
        assertTrue(GeminiLiveProtocol.commandPlaceViolation("video download karo","com.gold.android.youtube","Download") != null)
        val decl = GeminiLiveProtocol.functionDeclarations().toString()
        assertTrue(decl.contains("copy_video_link") && decl.contains("download_video") && decl.contains("solve_quiz"))
    }

    @org.junit.Test fun v143PhoneReports() {
        val els = listOf(
            el(1, "Download another video", 500, 1900),
            el(2, "Download", 500, 1500),
            el(3, "Download our app", 500, 1200),
            el(4, "Get the app on Google Play", 500, 1000),
        )
        val countdownTexts = listOf(
            "Your download is ready!",
            "Download available in 3 seconds.",
            "Serena - Safari MP4 360p",
        )
        assertEquals(3, GeminiLiveProtocol.downloadCountdownSeconds(countdownTexts))
        assertTrue(GeminiLiveProtocol.isPreparingText(countdownTexts))
        // Countdown par koi button ready nahi, another-video trap hai.
        assertTrue(GeminiLiveProtocol.pickReadyDownloadButton(els, countdownTexts, true) == null)
        val ready = GeminiLiveProtocol.pickReadyDownloadButton(
            els, listOf("Your download is ready MP4 360p"), true,
        )
        assertEquals("Download", ready?.label)
        assertTrue(GeminiLiveProtocol.wrongDownloadTapBlock(
            "video download karo", 1, "Download another video", els, countdownTexts,
        )?.contains("COUNTDOWN") == true)
        val decision = GeminiLiveProtocol.siteWorkflowDecision(
            "video download karo", "tap_element", 1,
            "Download another video", "y2mate.is", null, els,
            countdownTexts, fieldHasLink = false,
            hasInputField = false, taskLinkKnown = true,
        )
        assertEquals(GeminiLiveProtocol.SiteAction.WAIT_COUNTDOWN, decision.action)
        // Gemini prompt khud, calculator, photo count, cursor text.
        assertTrue(GeminiLiveProtocol.geminiEditPromptFor(
            "selfie lo phir Gemini mein clothes change karo",
        ).contains("same face"))
        assertTrue(GeminiLiveProtocol.isMathExpressionText("12+34*5"))
        assertTrue(GeminiLiveProtocol.isCalculatorPackage("com.google.android.calculator"))
        assertEquals(1, GeminiLiveProtocol.requestedPhotoCount("selfie lo"))
        assertEquals(3, GeminiLiveProtocol.requestedPhotoCount("teen photo lo"))
        assertEquals("Video downloading...",
            GeminiLiveProtocol.processingTextFor("video download", "download_video"))
        assertEquals("Image attaching...",
            GeminiLiveProtocol.processingTextFor("gemini edit", "attach_exact_image"))
        assertTrue(GeminiLiveProtocol.isUrlOrSearchBarTap("Search or type URL", null))
    }

    @Test
    fun geminiAttachCameraLoopAndEmptyPromptBlocked() {
        // Attach menu: exact Photos, Camera kabhi nahi.
        val menu = listOf("Camera", "Photos", "Files")
        assertEquals(1, GeminiLiveProtocol.pickAttachSourceIndex(menu))
        assertTrue(GeminiLiveProtocol.isAttachMenuOnScreen(menu))
        assertTrue(GeminiLiveProtocol.isCameraAttachOption("Camera"))
        assertTrue(GeminiLiveProtocol.isCameraAttachOption("Take photo"))
        assertTrue(!GeminiLiveProtocol.isCameraAttachOption("Photos"))
        assertEquals(-1, GeminiLiveProtocol.pickAttachSourceIndex(
            listOf("Camera", "Files", "Drive")))
        assertEquals(0, GeminiLiveProtocol.pickAttachSourceIndex(
            listOf("Gallery", "Camera")))
        // Photo ho chuki, edit task: camera reopen loop roka.
        val task = "selfie lo phir Gemini mein clothes change karo"
        assertTrue(GeminiLiveProtocol.cameraReopenBlock(
            task, "com.motorola.camera2 Camera", 1, 1,
        )?.contains("CAMERA LOOP ROKA") == true)
        assertTrue(GeminiLiveProtocol.cameraReopenBlock(
            task, "com.motorola.camera2 Camera", 0, 1) == null)
        assertTrue(GeminiLiveProtocol.cameraReopenBlock(
            "dobara photo lo gemini edit", "camera", 1, 1) == null)
        assertTrue(GeminiLiveProtocol.cameraReopenBlock(
            task, "com.google.android.apps.bard Gemini", 1, 1) == null)
        // Khaali prompt: hint text content nahi, attachment ke sath
        // bhi prompt lazmi.
        assertTrue(GeminiLiveProtocol.isComposerHintText("Ask Gemini"))
        assertTrue(GeminiLiveProtocol.isComposerHintText(""))
        assertTrue(!GeminiLiveProtocol.isComposerHintText(
            "Edit the attached photo: change clothes"))
        assertTrue(GeminiLiveProtocol.sendPreVerifyBlock(
            task, listOf("Ask Gemini"),
            listOf("Remove attachment", "Send"), "Send",
            hasCapturedPhoto = true,
        )?.contains("prompt khaali") == true)
        assertTrue(GeminiLiveProtocol.sendPreVerifyBlock(
            task, listOf("Ask Gemini"), listOf("Send"), "Send",
            hasCapturedPhoto = false,
        ) != null)
        assertTrue(GeminiLiveProtocol.sendPreVerifyBlock(
            task,
            listOf("Edit the attached photo: change only clothes"),
            listOf("Remove attachment", "Send"), "Send",
            hasCapturedPhoto = true,
        ) == null)
        // Send har tap raste par pehchana jaye.
        assertTrue(GeminiLiveProtocol.isSendTapTarget("Send", null))
        assertTrue(GeminiLiveProtocol.isSendTapTarget(
            "", "com.google.android.apps.bard:id/send_button"))
        assertTrue(!GeminiLiveProtocol.isSendTapTarget("Photos", null))
        assertTrue(!GeminiLiveProtocol.isSendTapTarget("Submit", null))
    }

    @Test
    fun downloaderTrapsDownloadAnotherAndDownloadAppBlocked() {
        assertTrue(GeminiLiveProtocol.isDownloaderTrapOrReset("Download another video"))
        assertTrue(GeminiLiveProtocol.isDownloaderTrapOrReset("Convert another video"))
        assertTrue(GeminiLiveProtocol.isDownloaderTrapOrReset("Download Clipto App"))
        assertTrue(GeminiLiveProtocol.isDownloaderTrapOrReset("Download our app"))
        assertTrue(GeminiLiveProtocol.isDownloaderTrapOrReset("Download for Android"))
        assertFalse(GeminiLiveProtocol.isDownloaderTrapOrReset("Download MP4 720p"))
        assertFalse(GeminiLiveProtocol.isDownloaderTrapOrReset("Download Video"))

        val trapElements = listOf(
            GeminiLiveProtocol.ElementSummary(
                1, "Preparing your video, please wait...", "android.widget.TextView",
                editable = false, scrollable = false,
                rect = GeminiLiveProtocol.IntRect(60, 400, 980, 500),
                clickable = false,
            ),
            GeminiLiveProtocol.ElementSummary(
                2, "Download another video", "android.widget.Button",
                editable = false, scrollable = false,
                rect = GeminiLiveProtocol.IntRect(60, 620, 980, 740),
                clickable = true,
            ),
            GeminiLiveProtocol.ElementSummary(
                3, "Download Y2Mate App", "android.widget.Button",
                editable = false, scrollable = false,
                rect = GeminiLiveProtocol.IntRect(60, 820, 980, 940),
                clickable = true,
            ),
        )
        assertEquals(
            null,
            GeminiLiveProtocol.pickReadyDownloadButton(
                trapElements,
                listOf("Preparing your video", "Download another video", "Download Y2Mate App"),
                afterPreparing = true,
            ),
        )
        assertTrue(
            GeminiLiveProtocol.wrongDownloadTapBlock(
                "YouTube video download karo", 2, "Download another video",
                trapElements, listOf("Preparing your video"),
            ) != null,
        )
        assertTrue(
            GeminiLiveProtocol.wrongDownloadTapBlock(
                "YouTube video download karo", 3, "Download Y2Mate App",
                trapElements, listOf("Download another video"),
            ) != null,
        )
    }


    @Test
    fun recentSubmitBarCooldownAndPlaySuggestionExclusion() {
        val cand = GeminiLiveProtocol.ElementSummary(
            3, "Surah Rehman Official Full HD 12:30", "android.view.ViewGroup",
            editable = false, scrollable = false,
            rect = GeminiLiveProtocol.IntRect(40, 520, 1040, 880),
            clickable = true,
        )
        val blockBar = GeminiLiveProtocol.recentSubmitBarTapBlock(
            instruction = "YouTube par surah rehman chalao",
            targetLabel = "surah rehman",
            targetViewId = "com.google.android.youtube:id/search_edit_text",
            targetEditable = true,
            elapsedSinceSubmitMs = 1200L,
            lastSubmittedText = "surah rehman",
            bestCandidate = cand,
        )
        assertTrue(blockBar != null && blockBar.contains("index 3"))

        val blockUrl = GeminiLiveProtocol.recentSubmitBarTapBlock(
            instruction = "clipto.com open karo",
            targetLabel = "https://clipto.com",
            targetViewId = "com.brave.browser:id/url_bar",
            targetEditable = true,
            elapsedSinceSubmitMs = 900L,
            lastSubmittedText = "https://clipto.com",
        )
        assertTrue(blockUrl != null && blockUrl.contains("SUBMIT HO CHUKA HAI"))

        assertEquals(
            null,
            GeminiLiveProtocol.recentSubmitBarTapBlock(
                instruction = "YouTube par surah rehman chalao",
                targetLabel = "surah rehman",
                targetViewId = "com.google.android.youtube:id/search_edit_text",
                targetEditable = true,
                elapsedSinceSubmitMs = 31000L,
                lastSubmittedText = "surah rehman",
            ),
        )
        assertEquals(
            null,
            GeminiLiveProtocol.recentSubmitBarTapBlock(
                instruction = "YouTube par surah rehman chalao",
                targetLabel = "Surah Rehman Official Full HD 12:30",
                targetViewId = "com.google.android.youtube:id/video_item",
                targetEditable = false,
                elapsedSinceSubmitMs = 800L,
                lastSubmittedText = "surah rehman",
            ),
        )

        val suggestionVsVideo = listOf(
            GeminiLiveProtocol.ElementSummary(
                1, "surah rehman", "android.widget.TextView",
                editable = false, scrollable = false,
                viewId = "com.google.android.youtube:id/search_suggestion",
                rect = GeminiLiveProtocol.IntRect(40, 260, 1000, 360),
                clickable = true,
            ),
            cand,
        )
        val picked = GeminiLiveProtocol.pickPlayResults(suggestionVsVideo, "surah rehman")
        assertEquals(listOf(3), picked.map { it.index })
    }


    @Test
    fun quickShareGuardAndFirstResult() {
        // YouTube download task: Quick Share hamesha redirect,
        // chahe sheet mein Copy link abhi dikhe ya na.
        assertTrue(GeminiLiveProtocol.quickShareRedirect(
            "gaane ko download karo YouTube se", "Quick Share",
            listOf("Quick Share", "WhatsApp")))
        assertTrue(GeminiLiveProtocol.quickShareRedirect(
            "video share karo", "Nearby Share",
            listOf("Copy link", "Nearby Share")))
        // User khud Quick Share mange to allowed.
        assertFalse(GeminiLiveProtocol.quickShareRedirect(
            "quick share se bhej do", "Quick Share",
            listOf("Copy link")))
        assertTrue(GeminiLiveProtocol.shareTapIsCopyTask(
            "song download karo", "Share"))
        assertFalse(GeminiLiveProtocol.shareTapIsCopyTask(
            "WhatsApp par share karo", "Share"))
        // Pehli video original: dusri Official wali score se
        // pehli ko nahi harayegi, bar ke neeche topmost pehle.
        fun el(i: Int, label: String, top: Int) =
            GeminiLiveProtocol.ElementSummary(
                i, label, "android.view.ViewGroup", false, false,
                null, GeminiLiveProtocol.IntRect(0, top, 1080, top + 280),
                true)
        val els = listOf(
            el(1, "Dil Ibadat Tere Paas Chuma 4:20", 400),
            el(2, "Dil Ibadat Official Audio Full Lyrics 4:20", 800),
            el(3, "Go to channel Dil Ibadat", 350),
        )
        assertEquals(1, GeminiLiveProtocol.pickPlayResult(
            els, "Dil Ibadat play karo")?.index)
        // Status/short pehli ho to official baad wali jeetegi.
        val els2 = listOf(
            el(1, "Safari song status 0:30", 400),
            el(2, "Safari Official Audio 3:42", 800),
        )
        assertEquals(2, GeminiLiveProtocol.pickPlayResult(
            els2, "Safari play")?.index)
    }

    @Test
    fun quickTileExactLabelsAndWrongTileGuard() {
        assertEquals("mobile_data", GeminiLiveProtocol
            .parseQuickTileCommand("data connection on karo")?.tile)
        assertEquals(true, GeminiLiveProtocol
            .parseQuickTileCommand("data connection on karo")?.on)
        assertEquals("bluetooth", GeminiLiveProtocol
            .parseQuickTileCommand("bluetooth band karo")?.tile)
        assertEquals(false, GeminiLiveProtocol
            .parseQuickTileCommand("bluetooth band karo")?.on)
        assertEquals("airplane", GeminiLiveProtocol
            .parseQuickTileCommand("airplane mode on karo")?.tile)
        assertEquals("wifi", GeminiLiveProtocol
            .parseQuickTileCommand("wifi off karo")?.tile)
        // Data bola, Bluetooth tap = roka. Sahi tile allowed.
        assertTrue(GeminiLiveProtocol.wrongQuickTileBlock(
            "data connection on karo", "Bluetooth, Off") != null)
        assertEquals(null, GeminiLiveProtocol.wrongQuickTileBlock(
            "data connection on karo", "Mobile data, Off"))
        assertTrue(GeminiLiveProtocol.wrongQuickTileBlock(
            "airplane mode off karo", "Wi-Fi, On") != null)
        // Internet tile Mobile data nahi mana jata.
        assertFalse(GeminiLiveProtocol.quickTileLabelMatches(
            "mobile_data", "Internet"))
        assertTrue(GeminiLiveProtocol.quickTileLabelMatches(
            "mobile_data", "Mobile data, On"))
        assertEquals(true, GeminiLiveProtocol.quickTileState(
            "Bluetooth, On", false, false))
        assertEquals(false, GeminiLiveProtocol.quickTileState(
            "Airplane mode, Off", false, false))
        assertEquals(null, GeminiLiveProtocol.quickTileState(
            "Mobile data", false, false))
    }

    @Test
    fun exactLinkResultZoneAndDownloadLock() {
        val exact = "https://youtu.be/abc123XYZ"
        assertEquals(exact, GeminiLiveProtocol.exactPasteText(
            "https://example.com/video", exact, "https://example.com/x"))
        // Blank paste = live clipboard (user ne abhi jo copy kiya),
        // purana taskLink usay override nahi karega.
        assertEquals("https://youtu.be/other999",
            GeminiLiveProtocol.exactPasteText(
                "", exact, "https://youtu.be/other999"))
        assertEquals("note wala text",
            GeminiLiveProtocol.exactPasteText(
                "note wala text", exact, "https://youtu.be/other999"))
        // Model ka hallucinated URL kabhi paste nahi.
        assertEquals(exact, GeminiLiveProtocol.exactPasteText(
            "https://youtu.be/hallucinated1", exact, ""))
        assertEquals("", GeminiLiveProtocol.exactPasteText(
            "https://example.com/video", "", ""))
        assertTrue(GeminiLiveProtocol.isPlaceholderUrl(
            "https://www.example.com/watch?v=1"))
        // Result search bar ke neeche hi, bar zone wala nahi
        val els = listOf(
            GeminiLiveProtocol.ElementSummary(
                1, "dil ibadat", "android.widget.EditText",
                editable = true, scrollable = false,
                viewId = "id/search_edit_text",
                rect = GeminiLiveProtocol.IntRect(40, 100, 1000, 220),
                clickable = true),
            GeminiLiveProtocol.ElementSummary(
                2, "Dil Ibadat Tere Paas Chuma Official 4:20",
                "android.view.ViewGroup", editable = false,
                scrollable = false,
                rect = GeminiLiveProtocol.IntRect(40, 150, 1000, 330),
                clickable = true),
            GeminiLiveProtocol.ElementSummary(
                3, "Dil Ibadat Tere Paas Chuma Official 4:20",
                "android.view.ViewGroup", editable = false,
                scrollable = false,
                rect = GeminiLiveProtocol.IntRect(40, 500, 1000, 800),
                clickable = true),
        )
        assertEquals(listOf(3),
            GeminiLiveProtocol.pickPlayResults(els, "dil ibadat")
                .map { it.index })
        // Lock sirf observed progress par, click/time guess par nahi.
        // Two-stage: pehla Download, Preparing, phir dusra button
        // allowed; Downloading/percent dikhe tab lock.
        assertTrue(GeminiLiveProtocol.downloadTapAllowed(false))
        assertEquals(false,
            GeminiLiveProtocol.downloadTapAllowed(true))
        assertEquals(false, GeminiLiveProtocol.observedDownloading(
            listOf("Download", "MP4 720p")))
        assertEquals(false, GeminiLiveProtocol.observedDownloading(
            listOf("Preparing your download", "Please wait")))
        assertEquals(false, GeminiLiveProtocol.observedDownloading(
            listOf("Download available in 3 seconds")))
        assertEquals(false, GeminiLiveProtocol.observedDownloading(
            listOf("Download complete", "Open")))
        assertTrue(GeminiLiveProtocol.observedDownloading(
            listOf("Downloading file...")))
        assertTrue(GeminiLiveProtocol.observedDownloading(
            listOf("Downloading", "42%")))
        assertTrue(GeminiLiveProtocol.observedDownloading(
            listOf("2.5 MB / 10 MB")))
        assertTrue(GeminiLiveProtocol.observedDownloading(
            emptyList(), activeCount = 1))
        assertTrue(GeminiLiveProtocol.observedDownloading(
            emptyList(), pendingFileSeen = true))
        assertTrue(GeminiLiveProtocol.observedDownloading(
            emptyList(), progressPercent = 42))
        assertEquals(false, GeminiLiveProtocol.observedDownloading(
            emptyList(), progressPercent = 100))
    }

    @Test
    fun geminiAttachmentCameraBlockAndPlaceholderPromptBlock() {
        val sheetEls = listOf(
            GeminiLiveProtocol.ElementSummary(
                1, "Camera", "android.widget.Button",
                editable = false, scrollable = false,
                rect = GeminiLiveProtocol.IntRect(60, 1600, 320, 1800),
                clickable = true,
            ),
            GeminiLiveProtocol.ElementSummary(
                2, "Gallery", "android.widget.Button",
                editable = false, scrollable = false,
                rect = GeminiLiveProtocol.IntRect(360, 1600, 620, 1800),
                clickable = true,
            ),
        )
        val safeOpt = GeminiLiveProtocol.pickAttachmentPickerOption(sheetEls)
        assertEquals(2, safeOpt?.index)

        val camBlock = GeminiLiveProtocol.wrongCameraAttachBlock(
            instruction = "camera se photo lo aur Gemini mein background change karo",
            currentPackage = "com.google.android.apps.bard",
            tappedLabel = "Camera",
            photoCapturedThisTask = true,
            bestPickerOption = safeOpt,
        )
        assertTrue(camBlock != null && camBlock.contains("index 2"))

        val placeholderSendBlock = GeminiLiveProtocol.sendPreVerifyBlock(
            instruction = "camera se photo lo aur Gemini mein background change karo",
            fieldTexts = listOf("Ask Gemini about anything"),
            screenLabels = listOf("Uploaded image", "Ask Gemini about anything", "Send"),
            sendCandidateLabel = "Send",
            hasCapturedPhoto = true,
        )
        assertTrue(placeholderSendBlock != null && placeholderSendBlock.contains("khali"))

        val recWithPlaceholder = GeminiLiveProtocol.recommendNextActions(
            instruction = "camera se photo lo aur Gemini mein background change karo",
            packageName = "com.google.android.apps.bard",
            elements = listOf(
                GeminiLiveProtocol.ElementSummary(
                    1, "Uploaded image", "android.widget.ImageView",
                    editable = false, scrollable = false,
                    rect = GeminiLiveProtocol.IntRect(60, 1500, 260, 1700),
                    clickable = false,
                ),
                GeminiLiveProtocol.ElementSummary(
                    2, "Ask Gemini about anything", "android.widget.EditText",
                    editable = true, scrollable = false,
                    rect = GeminiLiveProtocol.IntRect(60, 1800, 880, 1950),
                    clickable = true,
                ),
                GeminiLiveProtocol.ElementSummary(
                    3, "Send", "android.widget.Button",
                    editable = false, scrollable = false,
                    rect = GeminiLiveProtocol.IntRect(900, 1800, 1020, 1950),
                    clickable = true,
                ),
            ),
            actualFieldTexts = emptyList(),
            photoCaptured = true,
        )
        assertTrue(
            recWithPlaceholder != null &&
                recWithPlaceholder.contains("prompt box index 2") &&
                !recWithPlaceholder.contains("Photo aur prompt ready"),
        )
    }


    @Test
    fun calculatorPackageTokenizationAndKeypadMatching() {
        assertTrue(GeminiLiveProtocol.isCalculatorPackage("com.google.android.calculator"))
        assertFalse(GeminiLiveProtocol.isCalculatorPackage("com.zohaib.freepilotlive"))
        assertEquals(
            listOf("2", "5", "*", "4", "+", "1", "0"),
            GeminiLiveProtocol.calculatorTokens("25 × 4 + 10"),
        )
        assertTrue(
            GeminiLiveProtocol.calculatorButtonMatches(
                "*", "×", "com.google.android.calculator:id/op_mul",
            ),
        )
        assertTrue(
            GeminiLiveProtocol.calculatorButtonMatches(
                "=", "=", "com.google.android.calculator:id/eq",
            ),
        )
        assertFalse(
            GeminiLiveProtocol.calculatorButtonMatches(
                "=", "=", "com.google.android.calculator:id/formula",
            ),
        )
        val calcTip = GeminiLiveProtocol.recommendNextActions(
            instruction = "25 times 4 calculate karo",
            packageName = "com.google.android.calculator",
            elements = listOf(
                GeminiLiveProtocol.ElementSummary(
                    1, "25×4", "android.widget.EditText",
                    editable = true, scrollable = false,
                    viewId = "com.google.android.calculator:id/formula",
                    rect = GeminiLiveProtocol.IntRect(40, 200, 1040, 400),
                    clickable = false,
                ),
                GeminiLiveProtocol.ElementSummary(
                    2, "=", "android.widget.Button",
                    editable = false, scrollable = false,
                    viewId = "com.google.android.calculator:id/eq",
                    rect = GeminiLiveProtocol.IntRect(800, 1800, 1020, 2020),
                    clickable = true,
                ),
            ),
        )
        assertTrue(calcTip != null && calcTip.contains("index 2"))
    }


    @Test
    fun skydiveCursorStatusBadgeLabels() {
        assertEquals(
            "Loading...",
            GeminiLiveProtocol.processingTextFor("google.com kholo", "open_url"),
        )
        assertEquals(
            "Preparing...",
            GeminiLiveProtocol.processingTextFor("video download karo", "wait"),
        )
        assertEquals(
            "Processing...",
            GeminiLiveProtocol.processingTextFor("app open karo", "tap_element"),
        )
        assertEquals(
            "Capturing...",
            GeminiLiveProtocol.processingTextFor("photo lo", "take_photo"),
        )
    }

    @Test
    fun attachPreviewAndShutterCooldownAndUrlTap() {
        // Preview ya prompt ek bhi verify na ho to send band.
        assertTrue(!GeminiLiveProtocol.attachSendAllowed(false, true))
        assertTrue(!GeminiLiveProtocol.attachSendAllowed(true, false))
        assertTrue(GeminiLiveProtocol.attachSendAllowed(true, true))
        // Photo task mein attachment na ho to prompt akela send nahi,
        // captured flag false ho tab bhi (permission wala case).
        assertTrue(GeminiLiveProtocol.sendPreVerifyBlock(
            "selfie lo Gemini mein clothes change karo",
            listOf("Edit the attached photo: change clothes"),
            listOf("Ask Gemini", "Send"), "Send",
            hasCapturedPhoto = false,
        ) != null)
        // Attach source contains labels, Camera kabhi nahi.
        assertEquals(1, GeminiLiveProtocol.pickAttachSourceIndex(
            listOf("Camera", "Gallery - recent photos", "Files")))
        assertEquals(-1, GeminiLiveProtocol.pickAttachSourceIndex(
            listOf("Take photo", "Files", "Drive")))
        // Shutter har raste par: coordinate point rect ke andar.
        assertTrue(GeminiLiveProtocol.isShutterTapTarget("", null, true))
        assertTrue(GeminiLiveProtocol.isShutterTapTarget(
            "Capture", null, false))
        assertTrue(!GeminiLiveProtocol.isShutterTapTarget(
            "Flip camera", null, false))
        assertTrue(!GeminiLiveProtocol.isShutterTapTarget(
            "Gallery thumbnail", null, false))
        // Cooldown: task reset (count 0) par bhi dusri photo band,
        // dobara bolne par ijazat, 3 photo mangi hon to beech jaiz.
        val now = 1_000_000L
        assertTrue(GeminiLiveProtocol.shutterCooldownBlock(
            "selfie lo Gemini edit", 0, 1, now - 5_000, now) != null)
        assertTrue(GeminiLiveProtocol.shutterCooldownBlock(
            "dobara photo lo Gemini edit", 0, 1, now - 5_000, now) == null)
        assertTrue(GeminiLiveProtocol.shutterCooldownBlock(
            "teen photo lo", 1, 3, now - 5_000, now) == null)
        assertTrue(GeminiLiveProtocol.shutterCooldownBlock(
            "teen photo lo", 3, 3, now - 5_000, now) != null)
        assertTrue(GeminiLiveProtocol.shutterCooldownBlock(
            "selfie lo", 0, 1, now - 200_000, now) == null)
        // Knowledge: Gemini paste nahi, + Photos picker.
        val kb = GeminiLiveProtocol.selectKnowledge(
            "selfie lo Gemini mein clothes change karo")
        assertTrue(kb.contains("PASTE nahi hoti"))
        assertTrue(kb.contains("Gallery/Photos"))
    }

    @Test
    fun generatedImageDownloadBeforeWhatsAppAndSearchOnce() {
        // Generated mangi: original share band, pehle download.
        assertTrue(GeminiLiveProtocol.wantsGeneratedImage(
            "generated image mere WhatsApp number par bhej do"))
        assertTrue(GeminiLiveProtocol.wantsGeneratedImage(
            "jo image bani hai download karke WhatsApp bhej do"))
        assertTrue(!GeminiLiveProtocol.wantsGeneratedImage(
            "meri photo WhatsApp par bhej do"))
        assertEquals(
            GeminiLiveProtocol.GeneratedShareAction.BLOCK_ORIGINAL,
            GeminiLiveProtocol.generatedShareAction(
                true, true, null, 10L, 10L))
        assertEquals(
            GeminiLiveProtocol.GeneratedShareAction.DOWNLOAD_FIRST,
            GeminiLiveProtocol.generatedShareAction(
                false, true, null, 10L, null))
        assertEquals(
            GeminiLiveProtocol.GeneratedShareAction.SHARE_GENERATED,
            GeminiLiveProtocol.generatedShareAction(
                true, true, 11L, 10L, 10L))
        assertEquals(
            GeminiLiveProtocol.GeneratedShareAction.NORMAL,
            GeminiLiveProtocol.generatedShareAction(
                false, false, null, 10L, 10L))
        assertTrue(GeminiLiveProtocol.isGeneratedDownload(11L, 10L, 10L))
        assertTrue(!GeminiLiveProtocol.isGeneratedDownload(10L, 10L, 9L))
        // Gemini download icon clickable na ho tab bhi candidate,
        // bara prose text nahi.
        val icon = GeminiLiveProtocol.DownloadCandidate(
            1, "Download", null,
            GeminiLiveProtocol.IntRect(900, 400, 1020, 520),
            clickable = false, editable = false)
        assertEquals(1, GeminiLiveProtocol.pickDownloadCandidate(
            listOf(icon), 1080, 2340)?.index)
        val prose = GeminiLiveProtocol.DownloadCandidate(
            2, "Download", null,
            GeminiLiveProtocol.IntRect(40, 400, 1040, 900),
            clickable = false, editable = false)
        assertTrue(GeminiLiveProtocol.pickDownloadCandidate(
            listOf(prose), 1080, 2340) == null)
        // Search ek dafa: wahi query 5s baad dobara type band,
        // mukhtalif query jaiz, blank enter duplicate.
        assertTrue(GeminiLiveProtocol.sameQueryRetypeBlock(
            "Dil Ibadat", "dil ibadat", 5000) != null)
        assertTrue(GeminiLiveProtocol.sameQueryRetypeBlock(
            "Dil Ibadat song", "dil ibadat", 5000) == null)
        assertTrue(GeminiLiveProtocol.sameQueryRetypeBlock(
            "Dil Ibadat", "dil ibadat", 31000) == null)
        assertTrue(GeminiLiveProtocol.duplicateSearchSubmit(
            "dil ibadat", "", 1000))
        assertTrue(GeminiLiveProtocol.duplicateSearchSubmit(
            "dil ibadat", "Dil Ibadat", 5000))
        assertTrue(!GeminiLiveProtocol.duplicateSearchSubmit(
            "dil ibadat", "nayi query", 1000))
        // Results par search bar query dikhata hai: wahi tap band.
        assertTrue(GeminiLiveProtocol.isUrlOrSearchBarTap(
            "Dil Ibadat", null, "dil ibadat"))
        assertTrue(!GeminiLiveProtocol.isUrlOrSearchBarTap(
            "Dil Ibadat official video", null, "dil ibadat"))
        // Knowledge: generated WhatsApp ek call, original kabhi nahi.
        val kb = GeminiLiveProtocol.selectKnowledge(
            "Gemini generated image WhatsApp bhej do")
        assertTrue(kb.contains("original se alag"))
    }

    @Test
    fun checklistOnceIdentityAndPageInputPaste() {
        val items = GeminiLiveProtocol.taskChecklist(
            "selfie lo Gemini edit generated image WhatsApp bhej do",
            listOf("photo le li gayi", "gemini attach prompt send ho gaya"),
        )
        assertTrue(items.first { it.first == "Photo" }.second)
        assertTrue(items.first { it.first == "Gemini attach" }.second)
        assertTrue(!items.first { it.first == "WhatsApp send" }.second)
        assertTrue(items.size <= 5)
        // Once identity: wahi attach/copy dobara band, dobara bolne par jaiz.
        assertTrue(GeminiLiveProtocol.onceOnlyIdentityBlock(
            "attach_exact_image", 1, "gemini edit karo") != null)
        // Copy/download dobara jaiz: dusri video ka fresh copy lazmi.
        assertTrue(GeminiLiveProtocol.onceOnlyIdentityBlock(
            "copy_video_link", 1, "link copy karo") == null)
        assertTrue(GeminiLiveProtocol.onceOnlyIdentityBlock(
            "download_video", 1, "video download karo") == null)
        assertTrue(GeminiLiveProtocol.onceOnlyIdentityBlock(
            "attach_exact_image", 1, "dobara photo lo edit karo") == null)
        assertTrue(GeminiLiveProtocol.onceOnlyIdentityBlock(
            "tap_element", 3, "button dabao") == null)
        // Page input: focused URL bar haar jata hai, andar wala input jeet-ta hai.
        val urlBar = GeminiLiveProtocol.InputCandidate(
            1, "clipto.com", "com.android.chrome:id/url_bar",
            GeminiLiveProtocol.IntRect(100, 80, 900, 180),
            editable = true, focused = true, visible = true, enabled = true)
        val pageInput = GeminiLiveProtocol.InputCandidate(
            2, "Paste video link here", null,
            GeminiLiveProtocol.IntRect(60, 600, 1020, 720),
            editable = true, focused = false, visible = true, enabled = true)
        assertEquals(2, GeminiLiveProtocol.pickPageInput(
            listOf(urlBar, pageInput))?.index)
        assertTrue(GeminiLiveProtocol.pickPageInput(
            listOf(urlBar)) == null)
    }

    @org.junit.Test fun v149SearchBackAndSiteUnavailable() {
        // Search task (play nahi) par bhi back roka: YT/TikTok dono.
        assertTrue(GeminiLiveProtocol.pressBackBlock(
            "Search Dil Ibadat on YouTube", listOf("Results")) != null)
        assertTrue(GeminiLiveProtocol.pressBackBlock(
            "TikTok par naam search karo", listOf("Users")) != null)
        // Search submit ke foran baad kisi bhi task mein back roka,
        // keyboard khula dikhe tab bhi (IME animation race).
        assertTrue(GeminiLiveProtocol.pressBackBlock(
            "video dekho", listOf("Results"),
            msSinceSearchSubmit = 800, keyboardOpen = true) != null)
        // Purani search + khula keyboard: back sirf keyboard band karega.
        assertTrue(GeminiLiveProtocol.pressBackBlock(
            "search karo", listOf("Results"),
            msSinceSearchSubmit = 60_000, keyboardOpen = true) == null)
        // Ad par back jaiz, aam task par back jaiz.
        assertTrue(GeminiLiveProtocol.pressBackBlock(
            "search karo", listOf("Skip ad")) == null)
        assertTrue(GeminiLiveProtocol.pressBackBlock(
            "settings kholo", listOf("Wi-Fi")) == null)
        // Site unavailable pehchan + refresh block + agli site.
        val err = listOf("This site can't be reached", "Reload")
        assertTrue(GeminiLiveProtocol.isSiteUnavailableText(err))
        assertTrue(!GeminiLiveProtocol.isSiteUnavailableText(
            listOf("Paste video link here", "Download")))
        assertTrue(GeminiLiveProtocol.refreshTapBlock("Reload", err) != null)
        assertTrue(GeminiLiveProtocol.refreshTapBlock(
            "Reload", listOf("Download video")) == null)
        assertEquals(
            GeminiLiveProtocol.DownloadPageState.SITE_UNAVAILABLE,
            GeminiLiveProtocol.downloadPageState(
                emptyList(), err, "clipto.com", "clipto.com"))
        val next = GeminiLiveProtocol.nextDownloaderSite(
            "mp4", setOf("noadsdl.com"))
        assertTrue(next != null && next.contains("yout.com"))
        assertTrue(GeminiLiveProtocol.downloaderSites("mp3")
            .first().contains("noadsdl"))
        assertTrue(GeminiLiveProtocol.nextDownloaderSite(
            "mp4",
            setOf("noadsdl.com", "yout.com", "en.loader.to",
                "clipconverter.cc", "en.savefrom.net")) == null)
    }

    @Test fun quickShareKabhiCopyNahi() {
        assertTrue(GeminiLiveProtocol.isQuickShareLabel("Quick Share"))
        assertTrue(GeminiLiveProtocol.isQuickShareLabel("Nearby Share"))
        assertTrue(!GeminiLiveProtocol.isQuickShareLabel("Copy link"))
        assertTrue(GeminiLiveProtocol.downloaderSites("mp4")
            .first().contains("noadsdl"))
        assertTrue(GeminiLiveProtocol.downloaderSites("mp4")
            .none { it.contains("cobalt") })
        assertTrue(GeminiLiveProtocol.downloaderSites("mp4")
            .last().contains("savefrom"))
        assertTrue(GeminiLiveProtocol.downloaderSites("mp4")
            .any { it.contains("yout.com") })

        assertTrue(GeminiLiveProtocol.downloaderSites("mp4")
            .none { it.contains("clipto") || it.contains("vidssave") })
    }

    @org.junit.Test fun characterStudioSevenPetsPromptAndBrand() {
        org.junit.Assert.assertEquals(7, CharacterStudio.PETS.size)
        org.junit.Assert.assertEquals("Created by Zohaib", CharacterStudio.brand())
        org.junit.Assert.assertEquals("pilot", CharacterStudio.PETS[0].id)
    }

    @Test fun searchSubmitVerifiedAurBarGuard() {
        // TikTok: sirf naam likha, suggestion list = submit NAHI.
        assertTrue(!GeminiLiveProtocol.searchResultsVerified(
            listOf("dil ibadat", "Search"),
            listOf("dil ibadat", "dil ibadat song", "Search"),
            "dil ibadat"))
        // Results tabs aa gaye = submit verified.
        assertTrue(GeminiLiveProtocol.searchResultsVerified(
            listOf("dil ibadat", "Search"),
            listOf("Top", "Users", "Videos", "Sounds",
                "Dil Ibadat Tere Paas Official Video"),
            "dil ibadat"))
        // YouTube results title = verified.
        assertTrue(GeminiLiveProtocol.searchResultsVerified(
            listOf("lofi", "Search"),
            listOf("All", "Videos", "Shorts",
                "lofi hip hop radio beats to relax study"),
            "lofi"))
        assertTrue(GeminiLiveProtocol.isVerifiedSearchApp(
            "com.zhiliaoapp.musically"))
        assertTrue(GeminiLiveProtocol.isVerifiedSearchApp(
            "com.google.android.youtube"))
        // Search bar dobara tap 20s baad bhi roka (pehle 6s tha).
        assertTrue(GeminiLiveProtocol.recentSubmitBarTapBlock(
            "play lofi", "lofi", "com.google.android.youtube:id/search_edit",
            true, 20_000, "lofi") != null)
        assertTrue(GeminiLiveProtocol.isSearchBarElement(
            "lofi", "id/search_query_text", true))
    }

    @Test fun singleSearchGuardAndYouTubeResultCues() {
        assertTrue(GeminiLiveProtocol.sameNormalizedQuery("  Kesariya  Song ", "kesariya song"))
        assertFalse(GeminiLiveProtocol.sameNormalizedQuery("kesariya", "tum hi ho"))
        assertTrue(GeminiLiveProtocol.wantsSearchAgain("search again for kesariya"))
        assertFalse(GeminiLiveProtocol.wantsSearchAgain("play kesariya on YouTube"))

        // Already submitted via playSearchSubmittedAtMs even if lastEnterAtMs was not yet set
        assertTrue(
            GeminiLiveProtocol.isSearchAlreadySubmittedForTask(
                lastEnterText = "",
                lastEnterAtMs = 0L,
                playSearchQuery = "kesariya",
                playSearchSubmittedAtMs = 10_000L,
                instruction = "play kesariya on YouTube",
                targetQuery = "Kesariya",
                nowMs = 45_000L,
            ),
        )
        // Different song query is allowed
        assertFalse(
            GeminiLiveProtocol.isSearchAlreadySubmittedForTask(
                lastEnterText = "kesariya",
                lastEnterAtMs = 10_000L,
                playSearchQuery = "kesariya",
                playSearchSubmittedAtMs = 10_000L,
                instruction = "play tum hi ho on YouTube",
                targetQuery = "tum hi ho",
                nowMs = 20_000L,
            ),
        )
        // Explicit "search again" overrides duplicate block
        assertFalse(
            GeminiLiveProtocol.isSearchAlreadySubmittedForTask(
                lastEnterText = "kesariya",
                lastEnterAtMs = 10_000L,
                playSearchQuery = "kesariya",
                playSearchSubmittedAtMs = 10_000L,
                instruction = "search again kesariya",
                targetQuery = "kesariya",
                nowMs = 20_000L,
            ),
        )
        // Optional extended window on sameQueryRetypeBlock blocks retype at 60s for play tasks
        assertTrue(
            GeminiLiveProtocol.sameQueryRetypeBlock(
                "kesariya", "kesariya", elapsedMs = 60_000L, windowMs = 90_000L,
            ) != null,
        )
        // YouTube result metadata cues (duration + views/ago) verify results on first submit
        assertTrue(
            GeminiLiveProtocol.searchResultsVerified(
                beforeLabels = listOf("kesariya", "Search"),
                afterLabels = listOf("kesariya", "4:28", "1.2M views", "2 years ago"),
                query = "kesariya",
            ),
        )
        // MicRingBuffer holds full 5s by default so instant-beep speech isn't clipped
        val buf = GeminiLiveProtocol.MicRingBuffer()
        buf.add(ByteArray(128_000))
        assertEquals(4000L, buf.bufferedMs())
    }

    @Test fun finalSearchBarGuardBypassRoutes() {
        // YouTube Gold style bar: viewId mein search/query nahi,
        // label sirf submitted query hai.
        val bar = GeminiLiveProtocol.ElementSummary(
            1, "kesariya song", "android.widget.EditText",
            editable = true, scrollable = false,
            viewId = "com.gold.android.youtube:id/input_field",
            rect = GeminiLiveProtocol.IntRect(120, 80, 900, 200),
            clickable = true,
        )
        val clearChild = GeminiLiveProtocol.ElementSummary(
            2, "Clear", "android.widget.ImageView",
            editable = false, scrollable = false,
            rect = GeminiLiveProtocol.IntRect(820, 100, 890, 180),
            clickable = true,
        )
        val result = GeminiLiveProtocol.ElementSummary(
            3, "Kesariya Song Official Video 4:28",
            "android.view.ViewGroup",
            editable = false, scrollable = false,
            rect = GeminiLiveProtocol.IntRect(40, 300, 1040, 700),
            clickable = true,
        )
        val els = listOf(bar, clearChild, result)
        fun block(
            label: String, editable: Boolean,
            rect: GeminiLiveProtocol.IntRect?,
            x: Int?, y: Int?,
            instruction: String = "play kesariya song on YouTube",
            elapsed: Long = 5000L,
        ) = GeminiLiveProtocol.finalSearchBarTapBlock(
            instruction, label, null, editable, rect, x, y, els,
            elapsed, "kesariya song",
        )
        // Bar khud (label == query, viewId mukhtalif) roka.
        assertTrue(block("kesariya song", true, bar.rect, 500, 140) != null)
        // Bar ke andar clear child icon roka.
        assertTrue(block("Clear", false, clearChild.rect, 855, 140) != null)
        // Coordinate tap point bar ke andar roka.
        assertTrue(block("", false, null, 500, 140) != null)
        // Bar ke neeche pehla result allowed hai.
        assertEquals(null, block(result.label, false, result.rect, 500, 500))
        // Explicit dobara search allowed, window ke baad allowed.
        assertEquals(null, block(
            "kesariya song", true, bar.rect, 500, 140,
            instruction = "search again kesariya song",
        ))
        assertEquals(null, block(
            "kesariya song", true, bar.rect, 500, 140, elapsed = 31000L,
        ))
    }

    @Test
    fun staleLinkNeverPastesForNewSong() {
        val yt = "com.google.android.youtube"
        // Baseline parha nahi gaya aur candidate purana verified
        // link hai jo dusri video ke liye stale hai: reject.
        assertEquals(null, GeminiLiveProtocol.acceptCopiedUrl(
            "", "https://youtu.be/oldSong1", yt,
            staleUrl = "https://youtu.be/oldSong1"))
        // Nayi video ka asal naya link accept hoga.
        assertEquals("https://youtu.be/newSong2",
            GeminiLiveProtocol.acceptCopiedUrl(
                "", "https://youtu.be/newSong2", yt,
                staleUrl = "https://youtu.be/oldSong1"))
        // Manual Copy lock: browser par lagega, video app par
        // nayi video (title evidence nahi) par nahi lagega,
        // wahi video (title shared) par lagega.
        assertTrue(GeminiLiveProtocol.manualCopyLockApplies(
            "https://youtu.be/oldSong1", true, false, true,
            onVideoApp = false))
        assertFalse(GeminiLiveProtocol.manualCopyLockApplies(
            "https://youtu.be/oldSong1", true, false, true,
            onVideoApp = true, sameVideoEvidence = false))
        assertTrue(GeminiLiveProtocol.manualCopyLockApplies(
            "https://youtu.be/oldSong1", true, false, true,
            onVideoApp = true, sameVideoEvidence = true))
        assertTrue(GeminiLiveProtocol.fingerprintSharesTitle(
            "balo batiyan official song|channel name",
            "share video|balo batiyan official song|copy"))
        assertFalse(GeminiLiveProtocol.fingerprintSharesTitle(
            "balo batiyan official song|channel name",
            "share video|dusra gaana official|copy"))
        // Sheet fingerprint title se wahi video pehchanta hai,
        // dusri video se match nahi karta.
        assertTrue(GeminiLiveProtocol.copyFingerprintMatches(
            "video b kesariya official|share video|copy",
            "video b kesariya official|channel name|ready"))
        assertFalse(GeminiLiveProtocol.copyFingerprintMatches(
            "video b kesariya official|share video|copy",
            "video a dil ibadat official|channel name|ready"))
        // Wahi download hukum dobara + purana verified link =
        // naya kaam. Transcript extension naya kaam nahi.
        assertTrue(GeminiLiveProtocol.repeatLinkRequestIsNewTask(
            true, true, "download karo", "download karo", true))
        assertTrue(GeminiLiveProtocol.repeatLinkRequestIsNewTask(
            true, true, "balo batiyan download karo",
            "dusra gaana download karo", true))
        assertFalse(GeminiLiveProtocol.repeatLinkRequestIsNewTask(
            true, true, "download karo",
            "download karo mp3 mein", true))
        assertFalse(GeminiLiveProtocol.repeatLinkRequestIsNewTask(
            true, true, "download karo", "download karo", false))
        // Download plan mein gaane ka naam secondary hai, sirf
        // mp4 target se har gaana ek jaisa nahi lagega.
        val planA = LiveWorkflowEngine.planFor(
            "Balo Batiyan download karo")
        val planB = LiveWorkflowEngine.planFor(
            "Dusra Gaana download karo")
        assertTrue(planA != null && planB != null)
        assertTrue(
            planA!!.secondary.lowercase() !=
                planB!!.secondary.lowercase())
    }

    @Test
    fun linkProvenanceAndGuardSimplification() {
        val yt = "com.google.android.youtube"
        // Stale unrelated clipboard pehle se tha, copy fail/unchanged:
        // purana link accept nahi hoga.
        assertEquals(null, GeminiLiveProtocol.acceptCopiedUrl(
            "https://example.com/old", "https://example.com/old", yt))
        assertEquals(null, GeminiLiveProtocol.acceptCopiedUrl(
            "https://youtu.be/oldVideo1", "https://youtu.be/oldVideo1", yt))
        // Clipboard badla + YouTube host = verified.
        assertEquals("https://youtu.be/newVideo2",
            GeminiLiveProtocol.acceptCopiedUrl(
                "https://youtu.be/oldVideo1",
                "https://youtu.be/newVideo2", yt))
        // Downloader/model URL source link nahi ban sakta.
        assertEquals(null, GeminiLiveProtocol.acceptCopiedUrl(
            "", "https://noadsdl.com", yt))
        assertEquals(null, GeminiLiveProtocol.acceptCopiedUrl(
            "", "https://example.com/video", yt))
        assertEquals(null, GeminiLiveProtocol.acceptCopiedUrl(
            "", "https://youtu.be/abc...", yt))
        // Video A -> B: B ka link hi accept, A stale nahi.
        assertEquals("https://www.youtube.com/watch?v=B2",
            GeminiLiveProtocol.acceptCopiedUrl(
                "https://www.youtube.com/watch?v=A1",
                "https://www.youtube.com/watch?v=B2", yt))
        // Generic location par whoer lazmi nahi; explicit whoer par hai.
        assertTrue(GeminiLiveProtocol.missingDoneMilestones(
            "my location search karo", emptyList(), emptyList(),
        ).isEmpty())
        assertTrue(GeminiLiveProtocol.missingDoneMilestones(
            "whoer.net par location search karo", emptyList(), emptyList(),
        ).isNotEmpty())
        // Compound prompt workflow hijack nahi karega.
        assertTrue(LiveWorkflowEngine.isCompoundMultiAction(
            "whatsapp par ali ko hello bhejo aur torch on karo"))
        assertEquals(null, LiveWorkflowEngine.planFor(
            "WhatsApp par Ali ko hello bhejo aur torch on karo"))
        // Notes body field title/search par jeet-ta hai.
        val title = GeminiLiveProtocol.InputCandidate(
            1, "Title", "id/title",
            GeminiLiveProtocol.IntRect(40, 100, 1000, 200),
            editable = true, focused = false, visible = true, enabled = true)
        val body = GeminiLiveProtocol.InputCandidate(
            2, "Note", "id/note_body",
            GeminiLiveProtocol.IntRect(40, 240, 1000, 1200),
            editable = true, focused = false, visible = true, enabled = true)
        assertEquals(2, GeminiLiveProtocol.pickInputField(
            listOf(title, body))?.index)
        // Named Brave absent: choose null (service ruk kar batayega,
        // default substitute nahi). Unnamed Brave absent: ad-block
        // fallback, phir Chrome.
        assertEquals(null, GeminiLiveProtocol.chooseBrowserForSite(
            listOf("com.android.chrome"), "Brave mein site kholo"))
        assertEquals("org.mozilla.firefox",
            GeminiLiveProtocol.chooseBrowserForSite(
                listOf("org.mozilla.firefox", "com.android.chrome"),
                "site kholo"))
        assertEquals("com.android.chrome",
            GeminiLiveProtocol.chooseBrowserForSite(
                listOf("com.android.chrome"), "site kholo"))
    }

    @Test
    fun emulatorRound2Regressions() {
        // "display" must NOT substring-match "play" and block Back in Settings.
        assertEquals(
            null,
            GeminiLiveProtocol.pressBackBlock(
                "Display settings kholo, neeche scroll karo, phir Wi-Fi settings kholo",
                listOf("Navigate up", "Loading…"),
                msSinceSearchSubmit = 999_999L,
                keyboardOpen = false,
                currentPackage = "com.android.settings",
            ),
        )
        // Real play/search tasks on YouTube still protect results.
        assertTrue(
            GeminiLiveProtocol.pressBackBlock(
                "YouTube par gaana play karo",
                listOf("Video 1"),
                msSinceSearchSubmit = 10_000L,
                keyboardOpen = false,
                currentPackage = "com.google.android.youtube",
            ) != null,
        )
        // GDPR/cookie banner "Reject all" dismisses safely while "Accept tracking" stays ignored.
        val reject = GeminiLiveProtocol.PopupCandidate(
            7, "Reject all", null, GeminiLiveProtocol.IntRect(40, 480, 260, 560),
            clickable = true, editable = false,
        )
        val accept = GeminiLiveProtocol.PopupCandidate(
            8, "Accept tracking", null, GeminiLiveProtocol.IntRect(280, 480, 540, 560),
            clickable = true, editable = false,
        )
        assertEquals(
            7,
            GeminiLiveProtocol.pickPopupCandidate(listOf(accept, reject), 1080, 2400)?.index,
        )
        // Long text accidentally pasted into hint="To" still classifies as FieldPurpose.TO.
        assertEquals(
            GeminiLiveProtocol.FieldPurpose.TO,
            GeminiLiveProtocol.classifyField(
                label = "Hello Ali please review the attached quarterly report before Friday morning",
                hint = "To",
                viewId = null,
                inputType = 0,
            ),
        )
        // Universal social chrome buttons excluded so Reel 1 and Reel 2 get distinct fingerprints.
        val fp1 = GeminiLiveProtocol.copyScreenFingerprint(
            listOf("Like", "Comment", "Save", "Share", "@travel_pk • Sunset", "https://www.instagram.com/reel/REEL_ONE/"),
        )
        val fp2 = GeminiLiveProtocol.copyScreenFingerprint(
            listOf("Like", "Comment", "Save", "Share", "@chef_ali • Biryani", "https://www.instagram.com/reel/REEL_TWO/"),
        )
        assertTrue(!GeminiLiveProtocol.copyFingerprintMatches(fp1, fp2))
        // Even with many shared player chrome labels, a single changed video title means a DIFFERENT video.
        val ytA = GeminiLiveProtocol.copyScreenFingerprint(
            listOf("YouTube", "Ready (A)", "Channel", "Video A - Tum Hi Ho", "Save offline", "Share", "4:12"),
        )
        val ytB = GeminiLiveProtocol.copyScreenFingerprint(
            listOf("YouTube", "Ready (A)", "Channel", "Video B - Kesariya", "Save offline", "Share", "4:28"),
        )
        assertTrue(!GeminiLiveProtocol.copyFingerprintMatches(ytA, ytB))
        // Specific resolution "1080p HD" must NOT let generic "hd" hijack filter chip "HD Only".
        assertEquals(
            null,
            GeminiLiveProtocol.visibleTargetLabel(
                "best 1080p HD option select karo",
                listOf("All", "Top Rated", "HD Only", "Install App"),
            ),
        )
        assertEquals(
            "Select 1080p HD",
            GeminiLiveProtocol.visibleTargetLabel(
                "best 1080p HD option select karo",
                listOf("HD Only", "Select 1080p HD"),
            ),
        )
        // Clipped 4px sliver of previous reel's Share button must lose to full-height Share button.
        val sliverShare = GeminiLiveProtocol.ElementSummary(
            index = 8, label = "Share", className = "android.widget.Button",
            editable = false, scrollable = false, viewId = null,
            rect = GeminiLiveProtocol.IntRect(750, 280, 960, 286),
            clickable = true, enabled = true,
        )
        val fullShare = GeminiLiveProtocol.ElementSummary(
            index = 14, label = "Share", className = "android.widget.Button",
            editable = false, scrollable = false, viewId = null,
            rect = GeminiLiveProtocol.IntRect(750, 2060, 960, 2186),
            clickable = true, enabled = true,
        )
        assertEquals(
            14,
            GeminiLiveProtocol.resolveLabel("Share", listOf(sliverShare, fullShare))?.index,
        )
    }
}
