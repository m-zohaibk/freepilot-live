package com.mobilerun.portal.geminilive

/**
 * Deterministic, code-based workflow engine for FreePilot Live.
 *
 * Inspired by reliable computer-use agents (Sense -> Plan -> Act -> Verify):
 * instead of relying solely on LLM tool-calling guesses + overlapping regex
 * guards, clear user intents are compiled into typed, ordered [WorkflowPlan]s
 * whose steps execute sequentially with explicit verification, bounded retries,
 * cancellation checks, and clean fallback handoff to Gemini Live only when a
 * step cannot be completed deterministically.
 *
 * Kept Android-free so every parser rule, transition, and guard is unit-testable.
 */
object LiveWorkflowEngine {

    enum class WorkflowKind {
        YOUTUBE_PLAY,
        YOUTUBE_SEARCH,
        VIDEO_DOWNLOAD,
        COPY_LINK,
        OPEN_APP,
        OPEN_URL,
        QUICK_TILE,
        FLASHLIGHT,
        VOLUME,
        BRIGHTNESS,
        ALARM,
        TIMER,
        CALCULATE,
        SETTINGS,
        CAMERA_PHOTO,
        SEND_MESSAGE,
        SCREEN_DRAW,
    }

    enum class StepStatus { PENDING, RUNNING, VERIFIED, SKIPPED, FAILED }

    enum class StepOutcome { VERIFIED, NEEDS_RETRY, NEEDS_MODEL_FALLBACK, FAILED }

    data class WorkflowStep(
        val id: String,
        val label: String,
        val status: StepStatus = StepStatus.PENDING,
        val detail: String = "",
        val attempts: Int = 0,
        val maxAttempts: Int = 2,
    )

    data class WorkflowPlan(
        val kind: WorkflowKind,
        val rawInstruction: String,
        val target: String = "",
        val secondary: String = "",
        val flag: Boolean? = null,
        val number: Int? = null,
        val steps: List<WorkflowStep>,
        val createdAtMs: Long = 0L,
    ) {
        val signature: String
            get() = "${kind.name}|${target.trim().lowercase()}|${secondary.trim().lowercase()}|$flag|$number"
    }

    data class WorkflowStepResult(
        val outcome: StepOutcome,
        val message: String,
        val detail: String = "",
    )

    data class WorkflowRunResult(
        val handled: Boolean,
        val completed: Boolean,
        val cancelled: Boolean,
        val needsModelFallback: Boolean,
        val kind: WorkflowKind?,
        val summary: String,
        val statusMessage: String,
        val steps: List<WorkflowStep>,
        val stepLogs: List<String>,
    )

    /** Thread-safe snapshot of the currently running or most recently completed workflow. */
    data class TrackerSnapshot(
        val running: Boolean = false,
        val planSignature: String = "",
        val kind: WorkflowKind? = null,
        val currentStepLabel: String = "",
        val startedAtMs: Long = 0L,
        val completedAtMs: Long = 0L,
        val lastSummary: String = "",
    )

    /**
     * Thread-safe coordinator preventing duplicate workflow launches and
     * preventing Gemini Live from firing conflicting parallel taps while a
     * deterministic code-based workflow owns the screen.
     */
    class WorkflowTracker {
        private val lock = Any()
        private var state = TrackerSnapshot()

        fun begin(plan: WorkflowPlan, nowMs: Long): Boolean = synchronized(lock) {
            if (state.running && state.planSignature == plan.signature &&
                (nowMs - state.startedAtMs) in 0..15_000L
            ) {
                return false
            }
            if (!state.running && state.completedAtMs > 0L &&
                state.planSignature == plan.signature &&
                (nowMs - state.completedAtMs) in 0..3_500L
            ) {
                return false
            }
            state = TrackerSnapshot(
                running = true,
                planSignature = plan.signature,
                kind = plan.kind,
                currentStepLabel = plan.steps.firstOrNull()?.label.orEmpty(),
                startedAtMs = nowMs,
            )
            true
        }

        fun updateStep(label: String) = synchronized(lock) {
            if (state.running) {
                state = state.copy(currentStepLabel = label)
            }
        }

        fun finish(summary: String, nowMs: Long, completed: Boolean) = synchronized(lock) {
            state = TrackerSnapshot(
                running = false,
                planSignature = state.planSignature,
                kind = state.kind,
                currentStepLabel = "",
                startedAtMs = state.startedAtMs,
                completedAtMs = if (completed) nowMs else 0L,
                lastSummary = summary,
            )
        }

        fun reset() = synchronized(lock) {
            state = TrackerSnapshot()
        }

        fun snapshot(): TrackerSnapshot = synchronized(lock) { state }
        fun isRunning(): Boolean = synchronized(lock) { state.running }
    }

    /** True if the instruction looks like a question/chat rather than an action command. */
    private fun isPureQuestion(lower: String): Boolean {
        val trimmed = lower.trim()
        if (trimmed.isEmpty()) return true
        val strictQuestionStarts = listOf(
            "how ", "what ", "why ", "when ", "where ", "who ", "which ",
            "tell me", "explain", "is ", "are ", "does ", "do you",
            "kaise ", "kyun ", "kab ", "kahan ", "kon ", "kaun ", "batao",
        )
        if (strictQuestionStarts.any { trimmed.startsWith(it) }) return true
        if (trimmed.endsWith("?") && !trimmed.startsWith("can you ") && !trimmed.startsWith("could you ")) {
            return true
        }
        val wrapperStarts = listOf("can you ", "could you ", "kya ")
        if (wrapperStarts.any { trimmed.startsWith(it) }) {
            val hasExplicitRequest = listOf("kar do", "kardo", "kar sakte", "please", "play ", "open ", "turn on", "turn off")
                .any { trimmed.contains(it) }
            if (!hasExplicitRequest) return true
        }
        return false
    }

    /**
     * Compound prompt with 2+ distinct action groups joined by
     * aur/and/then/phir. Covered single-plan combos (play+download,
     * search+play, copy+paste) are not compound here.
     */
    fun isCompoundMultiAction(lower: String): Boolean {
        val joined = listOf(" aur ", " and ", " then ", " phir ", " uske baad ")
            .any { lower.contains(it) }
        if (!joined) return false
        val groups = listOf(
            listOf("whatsapp", "message bhejo", "msg bhejo", "send message"),
            listOf("torch", "flashlight"),
            listOf("alarm", "timer"),
            listOf("photo lo", "selfie", "tasveer lo", "picture lo"),
            listOf("brightness"),
            listOf("volume", "awaz barhao", "awaz kam"),
            listOf("bluetooth", "wifi", "wi-fi", "airplane", "data on", "data off"),
            listOf("download"),
            listOf("chalao", "play karo", "play ", "sunao"),
            listOf("kholo", "open "),
            listOf("search karo", "dhundo"),
            listOf("paste"),
            listOf("copy"),
            listOf("bhejo", "send karo"),
        ).count { words -> words.any { lower.contains(it) } }
        if (groups < 2) return false
        // Ek plan mein cover combos deterministic rehne do.
        val covered = (lower.contains("download") &&
            listOf("chalao", "play", "copy", "paste", "search")
                .any { lower.contains(it) } && groups <= 3 &&
            !lower.contains("whatsapp") && !lower.contains("torch") &&
            !lower.contains("flashlight") && !lower.contains("alarm")) ||
            (listOf("search", "dhundo").any { lower.contains(it) } &&
                listOf("chalao", "play").any { lower.contains(it) } &&
                groups <= 2) ||
            // "YouTube kholo aur X chalao" ek hi play plan hai.
            (lower.contains("youtube") &&
                listOf("kholo", "open ").any { lower.contains(it) } &&
                listOf("chalao", "play", "search", "download")
                    .any { lower.contains(it) } && groups <= 3 &&
                !lower.contains("whatsapp") &&
                !lower.contains("torch"))
        return !covered
    }

    /**
     * Compile a raw user utterance (English, Roman Urdu, or mixed) into a
     * typed, verified [WorkflowPlan]. Returns null when the prompt is open-ended
     * or conversational and should go straight to Gemini Live reasoning.
     */
    fun planFor(instruction: String, nowMs: Long = 0L): WorkflowPlan? {
        val raw = instruction.trim().replace(Regex("\\s+"), " ")
        if (raw.length < 3) return null
        val lower = raw.lowercase()

        // Don't hijack stop/correction utterances or pure questions.
        if (GeminiLiveProtocol.isStopInstruction(raw)) return null
        if (GeminiLiveProtocol.isCorrectionInstruction(raw)) return null
        if (isPureQuestion(lower)) return null
        // Compound multi-action prompt: pehla clause plan karke baqi
        // silently drop karna hijack hai. Aisi instruction poori
        // Gemini Live ko do (checklist se saaray steps), sirf wohi
        // combos deterministic rahen jo ek plan mein cover hain:
        // play+download, search+play, copy+paste/download.
        if (isCompoundMultiAction(lower)) return null

        // 1) Screen drawing wins before calculator/type so "write 123 on screen" never opens Calculator.
        val drawIntent = GeminiLiveProtocol.detectDrawIntent(raw)
        if (drawIntent != null && drawIntent.text.isNotBlank() && !GeminiLiveProtocol.isCalcIntent(raw)) {
            return WorkflowPlan(
                kind = WorkflowKind.SCREEN_DRAW,
                rawInstruction = raw,
                target = drawIntent.text,
                secondary = drawIntent.style,
                steps = listOf(
                    WorkflowStep("draw", "Drawing on screen", maxAttempts = 1),
                ),
                createdAtMs = nowMs,
            )
        }

        // 2) Multi-step compound prompts involving Gemini edit/attach/quiz stay with LLM + dedicated tools.
        val complexAiEdit = listOf("gemini", "chatgpt", "hairstyle", "edit", "quiz", "background remove", "remove.bg")
            .any { lower.contains(it) }
        if (complexAiEdit && !lower.startsWith("open ") && !lower.endsWith(" kholo")) {
            return null
        }

        // 3) Video/song download workflow (share -> copy link -> downloader -> verify).
        if (isVideoDownloadRequest(lower)) {
            val format = if (lower.contains("mp3") || lower.contains("audio")) "mp3" else "mp4"
            return WorkflowPlan(
                kind = WorkflowKind.VIDEO_DOWNLOAD,
                rawInstruction = raw,
                target = format,
                // Gaane/video ka naam secondary mein: target sirf
                // mp4/mp3 hai, us se har download ek jaisa lagta
                // tha aur naya gaana purane task mein merge ho
                // kar purana link lock zinda rakhta tha.
                secondary = extractYouTubeQuery(raw),
                steps = listOf(
                    WorkflowStep("copy_link", "Copying video link", maxAttempts = 2),
                    WorkflowStep("download", "Downloading $format", maxAttempts = 1),
                ),
                createdAtMs = nowMs,
            )
        }

        // 4) Explicit copy-link workflow.
        if (isCopyLinkRequest(lower)) {
            return WorkflowPlan(
                kind = WorkflowKind.COPY_LINK,
                rawInstruction = raw,
                secondary = extractYouTubeQuery(raw),
                steps = listOf(
                    WorkflowStep("copy_link", "Copying link", maxAttempts = 2),
                ),
                createdAtMs = nowMs,
            )
        }

        // 5) YouTube play workflow (open YouTube -> search once -> play best non-ad result -> verify playing).
        if (isYouTubePlayRequest(lower)) {
            val query = extractYouTubeQuery(raw)
            if (query.isNotBlank()) {
                return WorkflowPlan(
                    kind = WorkflowKind.YOUTUBE_PLAY,
                    rawInstruction = raw,
                    target = query,
                    steps = listOf(
                        WorkflowStep("open_youtube", "Opening YouTube", maxAttempts = 2),
                        WorkflowStep("search_youtube", "Searching $query", maxAttempts = 2),
                        WorkflowStep("play_result", "Playing top result", maxAttempts = 2),
                    ),
                    createdAtMs = nowMs,
                )
            }
        }

        // 6) YouTube search-only workflow.
        if (isYouTubeSearchRequest(lower)) {
            val query = extractYouTubeQuery(raw)
            if (query.isNotBlank()) {
                return WorkflowPlan(
                    kind = WorkflowKind.YOUTUBE_SEARCH,
                    rawInstruction = raw,
                    target = query,
                    steps = listOf(
                        WorkflowStep("open_youtube", "Opening YouTube", maxAttempts = 2),
                        WorkflowStep("search_youtube", "Searching $query", maxAttempts = 2),
                    ),
                    createdAtMs = nowMs,
                )
            }
        }

        // 7) WhatsApp direct send message workflow ("WhatsApp par Ali ko hello bhejo" / "send hello to Ali on WhatsApp").
        parseWhatsAppSend(raw)?.let { (contact, message) ->
            return WorkflowPlan(
                kind = WorkflowKind.SEND_MESSAGE,
                rawInstruction = raw,
                target = contact,
                secondary = message,
                steps = listOf(
                    WorkflowStep("open_whatsapp", "Opening WhatsApp", maxAttempts = 2),
                    WorkflowStep("open_chat", "Opening $contact", maxAttempts = 2),
                    WorkflowStep("type_and_send", "Sending message", maxAttempts = 2),
                ),
                createdAtMs = nowMs,
            )
        }

        // 8) Flashlight ON/OFF (never touch Bluetooth/Quick Settings!).
        parseFlashlight(lower)?.let { on ->
            return WorkflowPlan(
                kind = WorkflowKind.FLASHLIGHT,
                rawInstruction = raw,
                flag = on,
                steps = listOf(
                    WorkflowStep("flashlight", if (on) "Turning flashlight on" else "Turning flashlight off", maxAttempts = 2),
                ),
                createdAtMs = nowMs,
            )
        }

        // 9) Exact Quick Settings tile toggle (mobile data / bluetooth / airplane / wifi).
        GeminiLiveProtocol.parseQuickTileCommand(raw)?.let { cmd ->
            if (cmd.on != null) {
                val nice = when (cmd.tile) {
                    "mobile_data" -> "mobile data"
                    "bluetooth" -> "Bluetooth"
                    "airplane" -> "airplane mode"
                    "wifi" -> "Wi-Fi"
                    else -> cmd.tile
                }
                return WorkflowPlan(
                    kind = WorkflowKind.QUICK_TILE,
                    rawInstruction = raw,
                    target = cmd.tile,
                    flag = cmd.on,
                    steps = listOf(
                        WorkflowStep(
                            "toggle_tile",
                            if (cmd.on) "Turning $nice on" else "Turning $nice off",
                            maxAttempts = 2,
                        ),
                    ),
                    createdAtMs = nowMs,
                )
            }
        }

        // 10) Volume up/down/mute.
        parseVolume(lower)?.let { action ->
            return WorkflowPlan(
                kind = WorkflowKind.VOLUME,
                rawInstruction = raw,
                target = action,
                steps = listOf(
                    WorkflowStep("volume", "Adjusting volume", maxAttempts = 1),
                ),
                createdAtMs = nowMs,
            )
        }

        // 11) Brightness level or up/down.
        parseBrightness(lower)?.let { (level, direction) ->
            return WorkflowPlan(
                kind = WorkflowKind.BRIGHTNESS,
                rawInstruction = raw,
                target = direction,
                number = level,
                steps = listOf(
                    WorkflowStep("brightness", "Adjusting brightness", maxAttempts = 1),
                ),
                createdAtMs = nowMs,
            )
        }

        // 12) Timer.
        parseTimerSeconds(lower)?.let { seconds ->
            return WorkflowPlan(
                kind = WorkflowKind.TIMER,
                rawInstruction = raw,
                number = seconds,
                steps = listOf(
                    WorkflowStep("timer", "Setting timer", maxAttempts = 1),
                ),
                createdAtMs = nowMs,
            )
        }

        // 13) Alarm.
        parseAlarmTime(lower)?.let { (hour, minute) ->
            return WorkflowPlan(
                kind = WorkflowKind.ALARM,
                rawInstruction = raw,
                target = "$hour:$minute",
                number = hour * 60 + minute,
                steps = listOf(
                    WorkflowStep("alarm", "Setting alarm", maxAttempts = 1),
                ),
                createdAtMs = nowMs,
            )
        }

        // 14) Pure math calculation (avoid opening Calculator app!).
        if (GeminiLiveProtocol.isCalcIntent(raw)) {
            extractMathExpression(raw)?.let { expr ->
                return WorkflowPlan(
                    kind = WorkflowKind.CALCULATE,
                    rawInstruction = raw,
                    target = expr,
                    steps = listOf(
                        WorkflowStep("calculate", "Calculating $expr", maxAttempts = 1),
                    ),
                    createdAtMs = nowMs,
                )
            }
        }

        // 15) Camera single photo / selfie (guarded against multi-photo spam).
        if (isSingleCameraPhotoRequest(lower)) {
            val selfie = listOf("selfie", "front camera", "front cam", "samne wala").any { lower.contains(it) }
            return WorkflowPlan(
                kind = WorkflowKind.CAMERA_PHOTO,
                rawInstruction = raw,
                flag = selfie,
                steps = buildList {
                    add(WorkflowStep("open_camera", "Opening Camera", maxAttempts = 2))
                    if (selfie) add(WorkflowStep("flip_camera", "Switching to selfie", maxAttempts = 2))
                    add(WorkflowStep("take_photo", "Taking photo", maxAttempts = 1))
                },
                createdAtMs = nowMs,
            )
        }

        // 16) Open Android Settings section.
        parseSettingsSection(lower)?.let { section ->
            return WorkflowPlan(
                kind = WorkflowKind.SETTINGS,
                rawInstruction = raw,
                target = section,
                steps = listOf(
                    WorkflowStep("open_settings", "Opening $section settings", maxAttempts = 1),
                ),
                createdAtMs = nowMs,
            )
        }

        // 17) Direct URL open ("open google.com", "open https://...").
        parseOpenUrl(raw)?.let { url ->
            return WorkflowPlan(
                kind = WorkflowKind.OPEN_URL,
                rawInstruction = raw,
                target = url,
                steps = listOf(
                    WorkflowStep("open_url", "Opening $url", maxAttempts = 2),
                ),
                createdAtMs = nowMs,
            )
        }

        // 18) Simple single-app open ("open YouTube", "WhatsApp kholo", "open Instagram").
        parseSimpleOpenApp(raw)?.let { appName ->
            return WorkflowPlan(
                kind = WorkflowKind.OPEN_APP,
                rawInstruction = raw,
                target = appName,
                steps = listOf(
                    WorkflowStep("open_app", "Opening $appName", maxAttempts = 2),
                ),
                createdAtMs = nowMs,
            )
        }

        return null
    }

    /**
     * Execute a [WorkflowPlan] step-by-step with bounded retries, cancellation
     * checks, progress updates, and structured verification results.
     */
    fun execute(
        plan: WorkflowPlan,
        isCancelled: () -> Boolean,
        onProgress: (String) -> Unit,
        runStep: (WorkflowStep, WorkflowPlan) -> WorkflowStepResult,
    ): WorkflowRunResult {
        val updatedSteps = plan.steps.toMutableList()
        val logs = mutableListOf<String>()

        for (idx in updatedSteps.indices) {
            if (isCancelled()) {
                return WorkflowRunResult(
                    handled = true,
                    completed = false,
                    cancelled = true,
                    needsModelFallback = false,
                    kind = plan.kind,
                    summary = "Workflow cancelled",
                    statusMessage = "Cancelled",
                    steps = updatedSteps.toList(),
                    stepLogs = logs,
                )
            }
            var step = updatedSteps[idx]
            onProgress(step.label)
            var verified = false
            var lastMsg = ""
            while (step.attempts < step.maxAttempts && !isCancelled()) {
                step = step.copy(status = StepStatus.RUNNING, attempts = step.attempts + 1)
                updatedSteps[idx] = step
                val res = runStep(step, plan)
                lastMsg = res.message
                logs += "[${step.id}#${step.attempts}] ${res.outcome}: ${res.message}"
                when (res.outcome) {
                    StepOutcome.VERIFIED -> {
                        updatedSteps[idx] = step.copy(status = StepStatus.VERIFIED, detail = res.detail.ifBlank { res.message })
                        verified = true
                        break
                    }
                    StepOutcome.NEEDS_RETRY -> {
                        if (step.attempts >= step.maxAttempts) {
                            updatedSteps[idx] = step.copy(status = StepStatus.FAILED, detail = res.message)
                        }
                    }
                    StepOutcome.NEEDS_MODEL_FALLBACK -> {
                        updatedSteps[idx] = step.copy(status = StepStatus.FAILED, detail = res.message)
                        return WorkflowRunResult(
                            handled = true,
                            completed = false,
                            cancelled = false,
                            needsModelFallback = true,
                            kind = plan.kind,
                            summary = fallbackHandover(plan, updatedSteps, res.message),
                            statusMessage = res.message,
                            steps = updatedSteps.toList(),
                            stepLogs = logs,
                        )
                    }
                    StepOutcome.FAILED -> {
                        updatedSteps[idx] = step.copy(status = StepStatus.FAILED, detail = res.message)
                        return WorkflowRunResult(
                            handled = true,
                            completed = false,
                            cancelled = false,
                            needsModelFallback = false,
                            kind = plan.kind,
                            summary = lastMsg.ifBlank { "${step.label} failed" },
                            statusMessage = lastMsg.ifBlank { "${step.label} failed" },
                            steps = updatedSteps.toList(),
                            stepLogs = logs,
                        )
                    }
                }
            }
            if (isCancelled()) {
                return WorkflowRunResult(
                    handled = true,
                    completed = false,
                    cancelled = true,
                    needsModelFallback = false,
                    kind = plan.kind,
                    summary = "Workflow cancelled",
                    statusMessage = "Cancelled",
                    steps = updatedSteps.toList(),
                    stepLogs = logs,
                )
            }
            if (!verified) {
                return WorkflowRunResult(
                    handled = true,
                    completed = false,
                    cancelled = false,
                    needsModelFallback = true,
                    kind = plan.kind,
                    summary = fallbackHandover(plan, updatedSteps, lastMsg.ifBlank { "${step.label} could not be verified" }),
                    statusMessage = lastMsg.ifBlank { "${step.label} failed" },
                    steps = updatedSteps.toList(),
                    stepLogs = logs,
                )
            }
        }

        val summary = completedSummary(plan, updatedSteps)
        return WorkflowRunResult(
            handled = true,
            completed = true,
            cancelled = false,
            needsModelFallback = false,
            kind = plan.kind,
            summary = summary,
            statusMessage = summary,
            steps = updatedSteps.toList(),
            stepLogs = logs,
        )
    }

    /** Crisp structured handover telling Gemini exactly what already succeeded so it never repeats steps. */
    fun fallbackHandover(
        plan: WorkflowPlan,
        steps: List<WorkflowStep>,
        reason: String,
    ): String {
        val done = steps.filter { it.status == StepStatus.VERIFIED }.map { it.label }
        val remaining = steps.filter { it.status != StepStatus.VERIFIED }.map { it.label }
        return buildString {
            append("[WORKFLOW HANDOVER ${plan.kind}] Goal: ${plan.rawInstruction}")
            if (done.isNotEmpty()) append("\nAlready verified (DO NOT REPEAT): ${done.joinToString(" -> ")}")
            if (remaining.isNotEmpty()) append("\nRemaining: ${remaining.joinToString(" -> ")}")
            append("\nReason: ${reason.take(260)}")
            append("\nContinue from the remaining step on the current fresh screen.")
        }
    }

    private fun completedSummary(plan: WorkflowPlan, steps: List<WorkflowStep>): String =
        when (plan.kind) {
            WorkflowKind.YOUTUBE_PLAY -> "Playing '${plan.target}' on YouTube"
            WorkflowKind.YOUTUBE_SEARCH -> "Searched '${plan.target}' on YouTube"
            WorkflowKind.VIDEO_DOWNLOAD -> "Video download completed (${plan.target})"
            WorkflowKind.COPY_LINK -> "Link copied"
            WorkflowKind.OPEN_APP -> "Opened ${plan.target}"
            WorkflowKind.OPEN_URL -> "Opened ${plan.target}"
            WorkflowKind.QUICK_TILE -> "${plan.target.replace('_', ' ')} turned ${if (plan.flag == true) "ON" else "OFF"}"
            WorkflowKind.FLASHLIGHT -> "Flashlight turned ${if (plan.flag == true) "ON" else "OFF"}"
            WorkflowKind.VOLUME -> "Volume updated (${plan.target})"
            WorkflowKind.BRIGHTNESS -> "Brightness updated"
            WorkflowKind.ALARM -> "Alarm set for ${plan.target}"
            WorkflowKind.TIMER -> "Timer started (${plan.number}s)"
            WorkflowKind.CALCULATE -> steps.lastOrNull()?.detail?.takeIf { it.isNotBlank() } ?: "Calculated"
            WorkflowKind.SETTINGS -> "Opened ${plan.target} settings"
            WorkflowKind.CAMERA_PHOTO -> if (plan.flag == true) "Selfie taken" else "Photo taken"
            WorkflowKind.SEND_MESSAGE -> "Message sent to ${plan.target}"
            WorkflowKind.SCREEN_DRAW -> "Drawn on screen"
        }

    // ---- Intent Parsers ----

    private fun isVideoDownloadRequest(lower: String): Boolean {
        if (lower.contains("image") || lower.contains("photo") || lower.contains("tasveer")) return false
        if ((lower.contains("offline save") || lower.contains("offline download")) && lower.contains("youtube")) return false
        return listOf(
            "download video", "download this video", "video download",
            "song download", "download song", "download this song",
            "is video ko download", "ye video download",
            "download as mp3", "download mp3", "download mp4",
            "save to gallery", "save in gallery", "save this video",
            "save video", "gallery mein save", "gallery me save",
            "download from youtube", "download from chrome",
            "download in chrome", "chrome se download",
            "chrome mein download", "chrome me download",
            "download it",
            // "<gaana> download karo" generic hukum: pehle ye
            // plan hi nahi banta tha, model manual raste par
            // purana link lock utha leta tha.
            "download karo", "download kar do", "download kardo",
        ).any { lower.contains(it) } &&
            !lower.contains("app download") &&
            !lower.contains("apk")
    }

    private fun isCopyLinkRequest(lower: String): Boolean {
        if (lower.contains("download")) return false
        return listOf("copy link", "link copy", "copy video link", "copy the link", "url copy", "copy url")
            .any { lower.contains(it) }
    }

    private fun isYouTubePlayRequest(lower: String): Boolean {
        val mentionsYt = lower.contains("youtube") || lower.contains("yt")
        val hasPlay = Regex("""\b(play|chalao|chala do|lagao|laga do|suna do|sunao|bajao)\b""").containsMatchIn(lower)
        val isSearchOnly = Regex("""\b(sirf|only)\s+search\b""").containsMatchIn(lower)
        val isDownload = lower.contains("download") || lower.contains("copy link") || lower.contains("link copy")
        if (isDownload || isSearchOnly) return false
        // Reject compound multi-app commands like "play X and send WhatsApp message"
        if (listOf("whatsapp", "email", "gmail", "instagram", "tiktok", "alarm", "timer", "camera").any { lower.contains(it) }) {
            return false
        }
        return mentionsYt && hasPlay
    }

    private fun isYouTubeSearchRequest(lower: String): Boolean {
        val mentionsYt = lower.contains("youtube") || lower.contains("yt")
        val hasSearch = Regex("""\b(search|find|dhundo|talaash|talash|download|copy|link)\b""").containsMatchIn(lower)
        val isDownload = lower.contains("download") || lower.contains("copy link")
        if (isDownload) return false
        if (listOf("whatsapp", "email", "gmail", "instagram", "tiktok").any { lower.contains(it) }) return false
        return mentionsYt && hasSearch
    }

    internal fun extractYouTubeQuery(raw: String): String {
        val fromProtocol = GeminiLiveProtocol.playQuery(raw)
        var cleaned = raw.trim()
            .replace(Regex("""(?i)\b(open|kholo|go to|jao|aur|and|then|phir|karo|kar do|kardo|please|bhai|yaar|zara|ek|a|the|my|mujhe|ko|par|pe|mein|me|on|in|for|youtube|yt|video|song|gana|gaana|music|play|chalao|chala do|chala|lagao|laga do|laga|sunao|suna do|bajao|search|find|dhundo|talaash|talash|download|copy|link)\b"""), " ")
            .replace(Regex("""[,.;:!?]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        // If our stripper became empty (e.g. "play a song on YouTube"), fall back to protocol query or generic "music"
        if (cleaned.isBlank() && fromProtocol.isNotBlank()) cleaned = fromProtocol.trim()
        return cleaned
    }

    internal fun parseWhatsAppSend(raw: String): Pair<String, String>? {
        val lower = raw.lowercase()
        if (!lower.contains("whatsapp")) return null
        // Pattern 1 (English): "send <msg> to <contact> on whatsapp" / "whatsapp <contact> saying <msg>"
        val en1 = Regex("""(?i)\b(?:open\s+whatsapp\s+(?:and\s+)?)?send\s+(?:a\s+message\s+)?(.+?)\s+to\s+([a-z0-9 _'-]{2,32}?)(?:\s+on\s+whatsapp)?$""")
            .find(raw.trim())
        if (en1 != null) {
            val msg = en1.groupValues[1].trim().trim('"', '\'')
            val contact = en1.groupValues[2].trim()
            if (msg.isNotBlank() && contact.isNotBlank() && !msg.lowercase().contains("photo") && !msg.lowercase().contains("file") && !msg.lowercase().contains("document")) {
                return contact to msg
            }
        }
        // Pattern 2 (Roman Urdu): "whatsapp par/pe/mein <contact> ko <msg> bhejo/send karo"
        val ur = Regex("""(?i)whatsapp\s+(?:kholo|open\s+karo|khol\s+kar|par|pe|mein|me)?[\s,]*(?:par|pe|mein|me)?\s*([a-z0-9 _'-]{2,32}?)\s+ko\s+(?:message\s+)?(.+?)\s+(?:bhejo|bhej\s+do|send\s+karo|send\s+kar\s+do|send)$""")
            .find(raw.trim())
        if (ur != null) {
            val contact = ur.groupValues[1].trim()
            val msg = ur.groupValues[2].trim().trim('"', '\'')
            if (msg.isNotBlank() && contact.isNotBlank() && !msg.lowercase().contains("photo") && !msg.lowercase().contains("file") && !msg.lowercase().contains("document")) {
                return contact to msg
            }
        }
        return null
    }

    private fun parseFlashlight(lower: String): Boolean? {
        if (!lower.contains("flashlight") && !lower.contains("torch") && !lower.contains("flash light")) {
            return null
        }
        return when {
            Regex("""\b(off|band|disable|close)\b""").containsMatchIn(lower) -> false
            Regex("""\b(on|chalu|chalao|enable|open|jalao)\b""").containsMatchIn(lower) -> true
            else -> null
        }
    }

    private fun parseVolume(lower: String): String? {
        if (!lower.contains("volume") && !lower.contains("awaz") && !lower.contains("aawaz") && !lower.contains("mute") && !lower.contains("unmute")) {
            return null
        }
        return when {
            lower.contains("mute") -> "mute"
            Regex("""\b(up|increase|raise|barhao|badhao|tez|high|zyada|zyadah)\b""").containsMatchIn(lower) -> "up"
            Regex("""\b(down|decrease|lower|kam|slow|halki|low)\b""").containsMatchIn(lower) -> "down"
            else -> null
        }
    }

    private fun parseBrightness(lower: String): Pair<Int?, String>? {
        if (!lower.contains("brightness")) return null
        val pct = Regex("""(\d{1,3})\s*%?""").find(lower)?.groupValues?.get(1)?.toIntOrNull()
        if (pct != null && pct in 0..100) return pct to ""
        return when {
            Regex("""\b(up|increase|high|max|full|barhao|tez|zyada)\b""").containsMatchIn(lower) -> null to "up"
            Regex("""\b(down|decrease|low|min|dim|kam)\b""").containsMatchIn(lower) -> null to "down"
            else -> null
        }
    }

    private fun parseTimerSeconds(lower: String): Int? {
        if (!lower.contains("timer")) return null
        val m = Regex("""(\d+)\s*(second|seconds|sec|s|minute|minutes|min|m|hour|hours|hr|h)\b""").find(lower)
            ?: return null
        val n = m.groupValues[1].toIntOrNull() ?: return null
        val unit = m.groupValues[2]
        return when {
            unit.startsWith("h") -> n * 3600
            unit.startsWith("m") -> n * 60
            else -> n
        }.takeIf { it in 1..86_400 }
    }

    private fun parseAlarmTime(lower: String): Pair<Int, Int>? {
        if (!lower.contains("alarm")) return null
        val m = Regex("""\b(\d{1,2})(?::(\d{2}))?\s*(am|pm|a\.m\.|p\.m\.|subah|baje)?\b""").find(lower)
            ?: return null
        var hour = m.groupValues[1].toIntOrNull() ?: return null
        val minute = m.groupValues[2].toIntOrNull() ?: 0
        val mer = m.groupValues[3]
        if (minute !in 0..59) return null
        if (mer.startsWith("p") && hour in 1..11) hour += 12
        if ((mer.startsWith("a") || mer == "subah") && hour == 12) hour = 0
        if (hour !in 0..23) return null
        return hour to minute
    }

    private fun extractMathExpression(raw: String): String? {
        val normalized = raw
            .replace(Regex("""(?i)\b(multiply|times|into|zarb)\b"""), "*")
            .replace(Regex("""(?i)\b(plus|add|jama)\b"""), "+")
            .replace(Regex("""(?i)\b(minus|subtract|ghata)\b"""), "-")
            .replace(Regex("""(?i)\b(divide|divided by|by|taqseem)\b"""), "/")
            .replace('×', '*')
            .replace('÷', '/')
            .replace(Regex("""\s+[xX]\s+"""), " * ")
        val m = Regex("""(-?\d+(?:\.\d+)?(?:\s*[+\-*/%]\s*-?\d+(?:\.\d+)?)+)""").find(normalized)
        return m?.value?.replace(Regex("""\s+"""), "")
    }

    private fun isSingleCameraPhotoRequest(lower: String): Boolean {
        if (listOf("gemini", "chatgpt", "whatsapp", "edit", "send", "bhej", "share", "attach", "download", "background")
                .any { lower.contains(it) }
        ) return false
        return listOf("take a selfie", "take selfie", "selfie lo", "selfie le", "take a photo", "take photo", "photo lo", "photo kheench", "tasveer lo", "click a photo", "take a picture")
            .any { lower.contains(it) }
    }

    private fun parseSettingsSection(lower: String): String? {
        if (!lower.contains("setting")) return null
        val sections = listOf(
            "wifi", "wi-fi", "bluetooth", "display", "battery", "storage",
            "sound", "apps", "language", "notification", "privacy", "wallpaper",
            "hotspot", "location", "accessibility",
        )
        val hit = sections.firstOrNull { lower.contains(it) } ?: return null
        return if (hit == "wi-fi") "wifi" else hit
    }

    private fun parseOpenUrl(raw: String): String? {
        val trimmed = raw.trim()
        val m = Regex("""(?i)(?:open|go to|visit|kholo)\s+(https?://\S+|[a-z0-9-]+\.[a-z]{2,}(?:/\S*)?)""")
            .find(trimmed) ?: return null
        return m.groupValues[1].trimEnd('.', ',', '!', '?')
    }

    private fun parseSimpleOpenApp(raw: String): String? {
        val trimmed = raw.trim().trimEnd('.', ',', '!', '?')
        val lower = trimmed.lowercase()
        // Multi-step commands shouldn't collapse to OPEN_APP only.
        if (listOf(" and ", " aur ", " then ", " phir ", " search", " play", " send", " bhej", " download", " type", " likho", " call", " message", " setting", " photo", " selfie")
                .any { lower.contains(it) }
        ) return null
        val en = Regex("""(?i)^(?:open|launch|start)\s+(?:the\s+)?([a-z0-9][a-z0-9 ._-]{1,30}?)(?:\s+app)?$""")
            .find(trimmed)
        if (en != null) {
            val name = en.groupValues[1].trim()
            if (name.lowercase() !in setOf("this", "it", "settings", "website", "link", "url", "camera photo")) {
                return name
            }
        }
        val ur = Regex("""(?i)^([a-z0-9][a-z0-9 ._-]{1,30}?)\s+(?:app\s+)?(?:kholo|khol do|open karo)$""")
            .find(trimmed)
        if (ur != null) {
            val name = ur.groupValues[1].trim()
            if (name.lowercase() !in setOf("ye", "isay", "isko", "settings", "website")) {
                return name
            }
        }
        return null
    }
}
