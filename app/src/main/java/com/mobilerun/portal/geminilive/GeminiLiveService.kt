package com.mobilerun.portal.geminilive

import android.accessibilityservice.AccessibilityService
import com.mobilerun.portal.input.FreePilotKeyboardIME
import android.accessibilityservice.GestureDescription
import android.app.AlertDialog
import android.app.DownloadManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Environment
import android.os.PowerManager
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.MediaScannerConnection
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Base64
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import com.mobilerun.portal.R
import com.mobilerun.portal.config.ConfigManager
import com.mobilerun.portal.model.ElementNode
import com.mobilerun.portal.service.GestureController
import com.mobilerun.portal.service.MobilerunAccessibilityService
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** In-memory log shared between the Live service and its activity. */
object GeminiLiveLog {
    private val lines = CopyOnWriteArrayList<String>()
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()

    @Volatile
    var running: Boolean = false

    @Volatile
    var listening: Boolean = false

    fun log(message: String) {
        val line = message.take(500)
        synchronized(lines) {
            lines.add(line)
            while (lines.size > 200) lines.removeAt(0)
        }
        listeners.forEach { runCatching { it(line) } }
    }

    fun snapshot(): List<String> = lines.toList()
    fun addListener(l: (String) -> Unit) = listeners.add(l)
    fun removeListener(l: (String) -> Unit) = listeners.remove(l)
}

/**
 * Foreground service running a Gemini Live session: screen frames (MediaProjection,
 * 1 fps JPEG) + microphone PCM go up over one WebSocket; model audio plays back and
 * model tool calls are executed through Portal's accessibility service.
 */
class GeminiLiveService : Service() {

    companion object {
        const val ACTION_STOP = "com.mobilerun.portal.geminilive.STOP"
        const val ACTION_UPDATE_CONFIG = "com.mobilerun.portal.geminilive.UPDATE_CONFIG"
        internal const val ACTION_TEST_HARNESS_START =
            "com.mobilerun.portal.geminilive.TEST_HARNESS_START"
        @Volatile internal var debugHarnessInstance: GeminiLiveService? = null
        @Volatile internal var debugConfirmAutoResponse: Boolean? = null
        @Volatile internal var lastDebugConfirmMessage: String = ""
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        const val PREFS = "gemini_live_prefs"
        const val KEY_API_KEY = "gemini_api_key"
        const val KEY_MODEL = "gemini_live_model"
        const val KEY_WARNED = "gemini_live_warned"
        const val KEY_SHOW_BOXES = "gemini_live_show_boxes"
        const val KEY_ECHO_GATE = "gemini_live_echo_gate"
        const val KEY_SHOW_CURSOR = "gemini_live_show_cursor"
        const val KEY_RESUMPTION_HANDLE = "gemini_live_resumption_handle"
        const val KEY_RESUMPTION_AT = "gemini_live_resumption_at"
        const val KEY_MODEL_MIGRATED = "gemini_live_model_migrated_v1"
        const val KEY_LIVE1_TIMEOUT_AT = "live1_setup_timeout_at"
        const val KEY_FRAME_MODE = "gemini_live_frame_mode"
        const val KEY_CURSOR_SCALE = "gemini_live_cursor_scale"
        const val KEY_LEARNED_MEMORY = "gemini_live_learned_memory"
        const val KEY_SILENT_MODE = "gemini_live_silent_mode"
        const val KEY_LANGUAGE = "gemini_live_language"
        private const val NOTIF_ID = 4711
        private const val CHANNEL_ID = "gemini_live"
        private const val WS_BASE =
            "wss://generativelanguage.googleapis.com/ws/" +
                "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val toolExecutor = Executors.newSingleThreadExecutor()
    private val audioExecutor = Executors.newSingleThreadExecutor()
    private val running = AtomicBoolean(false)
    private val setupDone = AtomicBoolean(false)
    private val taskEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    private val playbackEpoch = java.util.concurrent.atomic.AtomicInteger(0)
    private val screenEventSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private val screenEventLock = Object()

    /** Accessibility event aya: waiters ko foran jagao, poll nahi. */
    private fun signalScreenEvent(dirty: Boolean = true) {
        screenEventSeq.incrementAndGet()
        if (dirty) screenEventDirty = true
        synchronized(screenEventLock) { screenEventLock.notifyAll() }
    }
    private val speechLock = Any()
    private val stateLock = Any()
    private val memoryLock = Any()

    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var httpClient: OkHttpClient? = null
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private val frameLock = Any()
    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile private var audioTrack: AudioTrack? = null

    @Volatile private var apiKey: String = ""
    @Volatile private var model: String = GeminiLiveProtocol.DEFAULT_MODEL
    // Setup degradation stage: 0 = compression+resumption+VAD+full tools,
    // 1 = no compression/resumption, 2 = bare (no VAD), 3 = bare + minimal
    // core tools.
    @Volatile private var setupStage = 0
    @Volatile private var setupModelSwitches = 0
    @Volatile private var setupSentAtMs = 0L
    @Volatile private var firstServerMessageLogged = false
    @Volatile private var setupTimeoutRunnable: Runnable? = null
    @Volatile private var resumptionHandle: String? = null
    @Volatile private var reconnectAttempts = 0
    private val socketGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var lastServerMessageType: String = "none"
    @Volatile
    private var userStopped = false
    private val micGate = GeminiLiveProtocol.MicGate()
    private val micBuffer = GeminiLiveProtocol.MicRingBuffer()
    @Volatile private var cursor: EyesCursorOverlay? = null
    @Volatile private var answerBox: AnswerOverlay? = null
    @Volatile private var gifOverlay: GifOverlay? = null
    @Volatile private var lastAnswerTitle: String = ""
    @Volatile private var lastAnswerText: String = ""
    @Volatile private var drawing: DrawingOverlay? = null
    @Volatile private var cursorScale = 1f
    private var showCursor = true
    private var previousAudioMode: Int? = null
    @Volatile private var sessionStartMs = 0L
    @Volatile private var lastUserInstruction: String = ""
    @Volatile private var userSpeechBuffer: String = ""
    private val stepsDone = CopyOnWriteArrayList<String>()
    // Ad-loop checkpoint resume: ho chukay steps + loop pehchan.
    @Volatile private var checkpoints: List<String> = emptyList()
    // Per-site workflow (1.2.4): har website ki alag checklist.
    @Volatile private var siteWorkflows:
        Map<String, GeminiLiveProtocol.SiteWorkflow> = emptyMap()
    @Volatile private var taskLink: String = ""
    @Volatile private var taskBrowserPackage: String? = null
    @Volatile private var taskMediaStarted = false
    @Volatile private var adRecoveriesThisTask = 0
    // Ad-redirect state machine (1.1.3): original page checkpoint,
    // banned ad button, new-tab ad close karke wapas.
    @Volatile private var adState = GeminiLiveProtocol.AdRedirectState()
    @Volatile private var lastTappedButtonSignature = ""
    @Volatile private var lastTappedButtonLabel = ""
    @Volatile private var adRecoveryRunning = false
    @Volatile private var lastBrowserNavCheckMs = 0L
    private val recentToolSignatures = CopyOnWriteArrayList<String>()
    private val toolSuccessCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val signatureSuccessCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val workflowTracker = LiveWorkflowEngine.WorkflowTracker()
    private val workflowLock = Any()
    @Volatile private var pendingWorkflowRunnable: Runnable? = null
    @Volatile private var lastToolResult: String = ""
    @Volatile private var everConnected = false
    @Volatile private var awaitingAudioSinceMs = 0L
    @Volatile private var lastFrameBytes = 0
    @Volatile private var lastTtfaMs = -1L
    private val turnToolLatencies = CopyOnWriteArrayList<Long>()
    // Task continuation watchdog state.
    @Volatile private var taskActive = false

    private val readyCuePlayed = AtomicBoolean(false)
    @Volatile private var beepSuppressUntilMs = 0L

    /** Play instant ready beep + short haptic once per session when mic begins listening. */
    private fun triggerReadyCueOnce() {
        if (!readyCuePlayed.compareAndSet(false, true)) return
        beepSuppressUntilMs = System.currentTimeMillis() + 130L
        GeminiLiveLog.log("Speak now — listening")
        runCatching {
            val vibrator = getSystemService(android.os.Vibrator::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator?.vibrate(
                    android.os.VibrationEffect.createOneShot(
                        55, android.os.VibrationEffect.DEFAULT_AMPLITUDE,
                    ),
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(55)
            }
        }
        runCatching {
            val tg = android.media.ToneGenerator(
                AudioManager.STREAM_NOTIFICATION, 70,
            )
            tg.startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 90)
            mainHandler.postDelayed({ runCatching { tg.release() } }, 200L)
        }
    }

    /** Task state + cursor working indicator ek sath. */
    private fun setTaskActive(active: Boolean) {
        taskActive = active
        cursor?.setWorking(active)
        if (!active) {
            cursor?.setProcessingText(null)
            cursor?.setChecklist(emptyList())
        }
    }

    /** Checklist removed per user preference: single processing bar only. */
    private fun updateCursorChecklist() {
        cursor?.setChecklist(emptyList())
    }

    /** Cursor processing text asal kaam ke hisaab se badlo. */
    private fun updateProcessingText(
        toolName: String? = null, toolArg: String = "",
    ) {
        if (!taskActive) return
        val text = GeminiLiveProtocol.processingTextFor(
            taskInstruction, toolName, toolArg,
        )
        cursor?.setProcessingText(text)
        updateCursorChecklist()
    }
    // Watchdog/screen-push sirf action task par; sawal-jawab par nahi.
    @Volatile private var actionTaskActive = false
    @Volatile private var lastOwnRecoveryMs = 0L
    @Volatile private var successfulActionsThisTask = 0
    @Volatile private var awaitingUserAnswer = false
    @Volatile private var taskInstruction = ""
    @Volatile private var lastKeyboardSwitchSpeech = ""
    @Volatile private var lastLocalDrawSpeech = ""
    // Silent mode DEFAULT ON (Zohaib: bolna default band). Awaz sirf
    // user bole/toggle kare tab on.
    @Volatile private var silentMode = true
    @Volatile private var languageSetting = "auto"
    @Volatile private var silentAudioFallbackTried = false
    @Volatile private var lastSilentCommandSpeech = ""
    @Volatile private var taskStartedMs = 0L
    @Volatile private var streamedFirstClause = ""
    @Volatile private var lastKnowledgeTask = ""
    @Volatile private var scrollButtonMap: List<GeminiLiveProtocol.ButtonMapEntry> =
        emptyList()
    @Volatile private var scrollStepCount = 0
    @Volatile private var consecutiveToolFailures = 0
    @Volatile private var doneRejectsThisTask = 0
    private val modelSwitchesThisTask = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var lastActivityMs = 0L
    @Volatile private var nudgesUsed = 0
    @Volatile private var lastToolWasOpenApp = false
    @Volatile private var confirmDialogOpen = false
    private val toolRunning = AtomicBoolean(false)
    // Deterministic play: ek result ek dafa (60s), loop nahi.
    private val playAttemptedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    // Play search submit ho chuki: is ke baad search/URL bar ya
    // random tap code se roka jata hai, best result hi chalega.
    @Volatile private var playSearchSubmittedAtMs = 0L
    @Volatile private var playSearchQuery = ""
    @Volatile private var playSearchDoneForTask = ""
    @Volatile private var lastEnterText = ""
    @Volatile private var lastEnterAtMs = 0L
    @Volatile private var photoTaskKey = ""
    @Volatile private var photoCountThisTask = 0
    @Volatile private var finishingGeminiAttach = false
    // App the current task belongs to; a browser redirect away from it
    // (ad click) auto-recovers with press_back. Null = unknown, no recovery.
    @Volatile private var expectedPackage: String? = null
    @Volatile private var lastAdRecoveryMs = 0L
    // Khud khola hua browser (open_url) ad redirect nahi hai.
    @Volatile private var deliberateBrowserUntilMs = 0L
    // Kheenchhi/download hui exact photo ki pehchan (id+naam+time),
    // taake send/share par koi aur photo select na ho jaye.
    @Volatile private var capturedImage:
        GeminiLiveProtocol.ImageRecord? = null
    @Volatile private var capturedImageAtMs = 0L
    // Gemini edit pending: original id yaad, generated alag. Share par
    // original kabhi generated ki jagah nahi jayegi. Task reset se
    // nahi mitta (naya hukum "generated WhatsApp bhej do" alag task
    // ban sakta hai), sirf nayi edit/photo par badalta hai.
    @Volatile private var originalImageId: Long? = null
    @Volatile private var geminiEditSentAtMs = 0L
    @Volatile private var generatedImage:
        GeminiLiveProtocol.ImageRecord? = null
    @Volatile private var generatedImageAtMs = 0L
    // Link copy ek dafa identity: task reset par bhi yaad, wahi
    // link dobara copy nahi hoga.
    @Volatile private var lastCopiedLink = ""
    @Volatile private var lastCopiedLinkAtMs = 0L
    // Copy bounded-once state: verified link + task epoch + video
    // screen fingerprint. Wahi video is task mein dobara copy
    // nahi (8 dafa copy loop), dusri video par fresh copy.
    @Volatile private var copyVerifiedUrl = ""
    @Volatile private var copyVerifiedEpoch = -1L
    @Volatile private var copyVerifiedFingerprint = ""
    @Volatile private var copyAttemptsThisTask = 0
    @Volatile private var copyAttemptFingerprint = ""
    @Volatile private var copyPendingFingerprint = ""
    @Volatile private var copyPendingEpoch = -1L
    // Download lock sirf observed progress par lagta hai (screen
    // par Downloading/percent ya upar notification/DownloadManager
    // active). Click ya time guess par lock nahi, taake two-stage
    // sites ka dusra button allowed rahe.
    @Volatile private var downloadLockKey = ""
    @Volatile private var lastDownloadTapAtMs = 0L
    @Volatile private var observedDownloadNotifTitle: String = ""
    @Volatile private var lastPhotoTakenAtMs = 0L
    // Shutter cooldown task reset se nahi mitta: reset par count 0
    // ho kar dobara photo ho jati thi (multiple captures).
    @Volatile private var lastShutterAtMs = 0L
    @Volatile private var exactAttachAttemptedAtMs = 0L
    @Volatile private var capturedImageClipboardUri: String = ""
    @Volatile private var recentDownloadNotifAtMs = 0L
    @Volatile private var recentDownloadNotifTitle: String = ""
    @Volatile private var downloadNotifListener:
        ((com.mobilerun.portal.events.model.PortalEvent) -> Unit)? = null
    @Volatile private var sessionCameraFacing:
        GeminiLiveProtocol.CameraFacing = GeminiLiveProtocol.CameraFacing.UNKNOWN
    @Volatile private var sessionCameraPkg: String = ""
    // Chrome/browser se download hui exact file (share aage wahi jaye).
    @Volatile private var downloadedFileUri: Uri? = null
    @Volatile private var downloadedFileName: String = ""
    @Volatile private var downloadedFileMime: String = "*/*"
    @Volatile private var downloadedFileAtMs = 0L
    @Volatile private var correctionInterruptUntilMs = 0L
    @Volatile private var pendingCorrection: String = ""

    private fun isClipboardCapturedPhoto(): Boolean {
        val expected = capturedImageClipboardUri
        if (expected.isBlank()) return false
        return runCatching {
            val clip = getSystemService(ClipboardManager::class.java)?.primaryClip
            clip != null && clip.itemCount > 0 &&
                clip.getItemAt(0)?.uri?.toString() == expected
        }.getOrDefault(false)
    }

    private fun isTaskCancelled(): Boolean =
        !running.get() || userStopped || Thread.currentThread().isInterrupted

    private fun sleepCancellable(ms: Long): Boolean {
        if (ms <= 0L) return !isTaskCancelled()
        val deadline = System.currentTimeMillis() + ms
        while (!isTaskCancelled()) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0L) return true
            try {
                Thread.sleep(minOf(left, 100L))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return false
    }

    /** Reset all per-task state atomically so stale checklists/guards never leak across tasks. */
    private fun resetTaskState(clearInstruction: Boolean = true) {
        synchronized(stateLock) {
            taskEpoch.incrementAndGet()
            checkpoints = emptyList()
            siteWorkflows = emptyMap()
            taskLink = ""
            taskBrowserPackage = null
            taskMediaStarted = false
            successfulActionsThisTask = 0
            awaitingUserAnswer = false
            adRecoveriesThisTask = 0
            adState = GeminiLiveProtocol.AdRedirectState()
            lastTappedButtonSignature = ""
            lastTappedButtonLabel = ""
            adRecoveryRunning = false
            lastBrowserNavCheckMs = 0L
            recentToolSignatures.clear()
            toolSuccessCounts.clear()
            signatureSuccessCounts.clear()
            stepsDone.clear()
            lastToolResult = ""
            scrollButtonMap = emptyList()
            scrollStepCount = 0
            consecutiveToolFailures = 0
            doneRejectsThisTask = 0
            lastToolWasOpenApp = false
            expectedPackage = null
            lastAdRecoveryMs = 0L
            lastOwnRecoveryMs = 0L
            deliberateBrowserUntilMs = 0L
            playAttemptedAt.clear()
            playSearchSubmittedAtMs = 0L
            playSearchQuery = ""
            playSearchDoneForTask = ""
            lastEnterText = ""
            lastEnterAtMs = 0L
            captchaAttempts = 0
            awaitingAudioSinceMs = 0L
            pendingCorrection = ""
            correctionInterruptUntilMs = 0L
            exactAttachAttemptedAtMs = 0L
            recentDownloadNotifAtMs = 0L
            recentDownloadNotifTitle = ""
            sessionCameraFacing = GeminiLiveProtocol.CameraFacing.UNKNOWN
            sessionCameraPkg = ""
            photoCountThisTask = 0
            photoTaskKey = ""
            nudgesUsed = 0
            cancelPendingWorkflow()
            workflowTracker.reset()
            lastCopiedLink = ""
            lastCopiedLinkAtMs = 0L
            copyVerifiedUrl = ""
            copyVerifiedEpoch = -1L
            copyVerifiedFingerprint = ""
            copyAttemptsThisTask = 0
            copyAttemptFingerprint = ""
            copyPendingFingerprint = ""
            copyPendingEpoch = -1L
            downloadLockKey = ""
            observedDownloadNotifTitle = ""
            lastDownloadTapAtMs = 0L
            redirectingDownload = false
            if (clearInstruction) {
                taskInstruction = ""
                lastKnowledgeTask = ""
                streamedFirstClause = ""
                lastPhotoTakenAtMs = 0L
            }
        }
    }

    @Volatile private var redirectingDownload = false

    /** Live clipboard text (read-only; kabhi taskLink nahi banata). */
    private fun clipboardTextNow(): String = runCatching {
        getSystemService(ClipboardManager::class.java)?.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
    }.getOrDefault("")

    /**
     * Android 13/14+ background clipboard read deny karta hai jab apni app
     * focused na ho (ClipboardService: "application is not in focus").
     * Us waqt OS ka apna SystemUI ClipboardOverlay chip windows list mein
     * copied text dikhata hai. Sirf com.android.systemui ki clipboard
     * overlay window trust hoti hai — random app text kabhi nahi.
     */
    private fun clipboardOverlayTextNow(): String = runCatching {
        val ws = MobilerunAccessibilityService.getInstance()?.windows ?: return@runCatching ""
        var found = ""
        for (w in ws) {
            if (found.isBlank()) {
                val root = runCatching { w.root }.getOrNull()
                if (root != null) {
                    val wPkg = root.packageName?.toString().orEmpty()
                    val title = w.title?.toString().orEmpty()
                    if (wPkg == "com.android.systemui") {
                        val titleMatches = title.contains("clipboard", ignoreCase = true)
                        val texts = mutableListOf<String>()
                        var idMatches = false
                        fun walk(node: android.view.accessibility.AccessibilityNodeInfo?, depth: Int) {
                            if (node == null || depth > 8) return
                            val vid = node.viewIdResourceName?.toString()?.lowercase().orEmpty()
                            if (vid.contains("clipboard") || vid.contains("text_preview")) {
                                idMatches = true
                            }
                            val txt = node.text?.toString()?.trim().orEmpty()
                            if (txt.isNotBlank()) texts.add(txt)
                            val desc = node.contentDescription?.toString()?.trim().orEmpty()
                            if (desc.isNotBlank() && desc != txt) texts.add(desc)
                            for (i in 0 until node.childCount) {
                                val ch = runCatching { node.getChild(i) }.getOrNull()
                                if (ch != null) {
                                    walk(ch, depth + 1)
                                    runCatching { ch.recycle() }
                                }
                            }
                        }
                        walk(root, 0)
                        if (titleMatches || idMatches) {
                            val urlCandidate = texts.firstOrNull {
                                GeminiLiveProtocol.extractFirstUrl(it).isNotBlank()
                            } ?: texts.firstOrNull {
                                val joined = it.replace(Regex("\\s*\\n\\s*"), "")
                                GeminiLiveProtocol.extractFirstUrl(joined).isNotBlank()
                            }?.replace(Regex("\\s*\\n\\s*"), "")
                            if (!urlCandidate.isNullOrBlank()) {
                                found = urlCandidate
                            }
                        }
                    }
                    runCatching { root.recycle() }
                }
            }
            runCatching { w.recycle() }
        }
        found
    }.getOrDefault("")

    private fun clipboardTextOrOverlayNow(): String =
        clipboardTextNow().ifBlank { clipboardOverlayTextNow() }

    private fun describeSystemUiOverlayWindows(): String = runCatching {
        val ws = MobilerunAccessibilityService.getInstance()?.windows ?: return@runCatching "no_windows"
        val parts = mutableListOf<String>()
        for (w in ws) {
            val root = runCatching { w.root }.getOrNull()
            val wPkg = root?.packageName?.toString().orEmpty()
            val title = w.title?.toString().orEmpty()
            if (wPkg == "com.android.systemui" || title.contains("clipboard", ignoreCase = true)) {
                val ids = mutableSetOf<String>()
                fun collectIds(node: android.view.accessibility.AccessibilityNodeInfo?, depth: Int) {
                    if (node == null || depth > 5 || ids.size >= 6) return
                    node.viewIdResourceName?.toString()?.substringAfterLast('/')?.let {
                        if (it.isNotBlank()) ids.add(it)
                    }
                    for (i in 0 until node.childCount) {
                        val ch = runCatching { node.getChild(i) }.getOrNull()
                        if (ch != null) {
                            collectIds(ch, depth + 1)
                            runCatching { ch.recycle() }
                        }
                    }
                }
                if (root != null) collectIds(root, 0)
                parts.add("t=${w.type}:pkg=$wPkg:title=$title:ids=${ids.joinToString(",")}")
            }
            runCatching { root?.recycle() }
            runCatching { w.recycle() }
        }
        parts.joinToString(" | ").take(240).ifBlank { "none" }
    }.getOrDefault("err")

    /**
     * Sirf user ke apne bole hue instruction mein diya gaya URL hi
     * verified taskLink ban sakta hai. Model args, random clipboard
     * ya downloader-site URL kabhi nahi (purana poisoning rasta band).
     */
    private fun adoptUserInstructionLink(instruction: String) {
        val url = GeminiLiveProtocol.extractFirstUrl(instruction)
        if (url.isNotBlank() &&
            !GeminiLiveProtocol.isPlaceholderUrl(url) &&
            !GeminiLiveProtocol.looksTruncatedUrl(url) &&
            !GeminiLiveProtocol.isDownloaderHost(url)
        ) {
            taskLink = url
            copyVerifiedUrl = url
            copyVerifiedEpoch = taskEpoch.get()
            GeminiLiveLog.log("User instruction link verified: ${url.take(80)}")
        }
    }

    private fun cancelPendingWorkflow() {
        synchronized(workflowLock) {
            pendingWorkflowRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingWorkflowRunnable = null
        }
    }

    /**
     * Schedule a deterministic code-based workflow after speech settles (900ms stable utterance)
     * or immediately on turnComplete. Cancels if user speaks further, stops,
     * corrects, or if Gemini already starts executing tools.
     */
    private fun scheduleWorkflowFromSpeech(instruction: String, immediate: Boolean = false) {
        val clean = instruction.trim()
        if (clean.length < 3 || !running.get() || userStopped) return
        val plan = LiveWorkflowEngine.planFor(clean, System.currentTimeMillis()) ?: return
        val epoch = taskEpoch.get()
        cancelPendingWorkflow()
        val runnable = Runnable {
            synchronized(workflowLock) { pendingWorkflowRunnable = null }
            if (!running.get() || userStopped || taskEpoch.get() != epoch) return@Runnable
            if (workflowTracker.isRunning()) return@Runnable
            if (!workflowTracker.begin(plan, System.currentTimeMillis())) return@Runnable
            toolExecutor.execute {
                runWorkflowPlan(plan, epoch)
            }
        }
        synchronized(workflowLock) { pendingWorkflowRunnable = runnable }
        val delayMs = if (immediate) 40L else 900L
        mainHandler.postDelayed(runnable, delayMs)
    }

    /** Run a typed [LiveWorkflowEngine.WorkflowPlan] sequentially with verified transitions. */
    private fun runWorkflowPlan(plan: LiveWorkflowEngine.WorkflowPlan, epochAtStart: Long) {
        if (!toolRunning.compareAndSet(false, true)) {
            workflowTracker.finish("busy", System.currentTimeMillis(), completed = false)
            return
        }
        val started = System.currentTimeMillis()
        GeminiLiveLog.log("Workflow start: ${plan.kind} target='${plan.target}' steps=${plan.steps.size}")
        setTaskActive(true)
        actionTaskActive = true
        var result: LiveWorkflowEngine.WorkflowRunResult? = null
        try {
            result = LiveWorkflowEngine.execute(
                plan = plan,
                isCancelled = { userStopped || !running.get() || taskEpoch.get() != epochAtStart },
                onProgress = { label ->
                    workflowTracker.updateStep(label)
                    cursor?.setProcessingText(label)
                    GeminiLiveLog.log("Workflow step: $label")
                },
                runStep = { step, activePlan ->
                    lastActivityMs = System.currentTimeMillis()
                    executeWorkflowStep(step, activePlan)
                },
            )
            result.stepLogs.forEach { GeminiLiveLog.log("Workflow $it") }
            val elapsed = System.currentTimeMillis() - started
            if (result.cancelled) {
                GeminiLiveLog.log("Workflow cancelled (${plan.kind}) [${elapsed}ms]")
            } else if (result.completed) {
                successfulActionsThisTask++
                consecutiveToolFailures = 0
                taskCompletedAtMs = System.currentTimeMillis()
                lastToolResult = "WORKFLOW OK: ${result.summary}"
                stepsDone.add(lastToolResult)
                cursor?.setProcessingText(result.summary.take(48))
                setTaskActive(false)
                actionTaskActive = false
                nudgesUsed = GeminiLiveProtocol.MAX_NUDGES_PER_TASK
                frameAfterTool = false
                frameExplicitCheck = false
                GeminiLiveLog.log("Workflow done: ${result.summary} [${elapsed}ms]")
                webSocket?.send(
                    GeminiLiveProtocol.clientContentContext(
                        "[WORKFLOW OK - code ne task mukammal karke verify kar diya hai. " +
                            "Dobara steps repeat mat karo, silent/short 1-line summary: ${result.summary}]",
                    ),
                )
            } else if (result.needsModelFallback) {
                GeminiLiveLog.log("Workflow handover (${plan.kind}): ${result.statusMessage} [${elapsed}ms]")
                cursor?.setProcessingText("Continuing...")
                val snapText = runCatching { compactListText(summaries(captureSnapshotFresh())) }
                    .getOrDefault("")
                webSocket?.send(
                    GeminiLiveProtocol.clientContentTurn(
                        result.summary + if (snapText.isNotBlank()) "\nFRESH SCREEN:\n$snapText" else "",
                    ),
                )
            } else {
                GeminiLiveLog.log("Workflow failed (${plan.kind}): ${result.statusMessage} [${elapsed}ms]")
                cursor?.setProcessingText(result.statusMessage.take(48))
                setTaskActive(false)
                actionTaskActive = false
                webSocket?.send(
                    GeminiLiveProtocol.clientContentContext(
                        "[WORKFLOW FAIL: ${result.statusMessage}. Do not retry blindly.]",
                    ),
                )
            }
        } catch (e: Exception) {
            GeminiLiveLog.log("Workflow exception (${plan.kind}): ${GeminiLiveProtocol.errorText(e)}")
        } finally {
            toolRunning.set(false)
            lastActivityMs = System.currentTimeMillis()
            workflowTracker.finish(
                summary = result?.summary.orEmpty(),
                nowMs = System.currentTimeMillis(),
                completed = result?.completed == true,
            )
        }
    }

    private fun executeWorkflowStep(
        step: LiveWorkflowEngine.WorkflowStep,
        plan: LiveWorkflowEngine.WorkflowPlan,
    ): LiveWorkflowEngine.WorkflowStepResult {
        fun fromTool(raw: String, fallbackOnFail: Boolean = true): LiveWorkflowEngine.WorkflowStepResult {
            val failed = GeminiLiveProtocol.isToolFailureOrBlock(raw)
            return when {
                !failed -> LiveWorkflowEngine.WorkflowStepResult(
                    LiveWorkflowEngine.StepOutcome.VERIFIED, raw.take(180),
                )
                fallbackOnFail -> LiveWorkflowEngine.WorkflowStepResult(
                    LiveWorkflowEngine.StepOutcome.NEEDS_MODEL_FALLBACK, raw.take(220),
                )
                else -> LiveWorkflowEngine.WorkflowStepResult(
                    LiveWorkflowEngine.StepOutcome.FAILED, raw.take(220),
                )
            }
        }
        return when (step.id) {
            "open_youtube" -> {
                if (currentPackage()?.lowercase()?.contains("youtube") == true) {
                    return LiveWorkflowEngine.WorkflowStepResult(
                        LiveWorkflowEngine.StepOutcome.VERIFIED, "YouTube already open",
                    )
                }
                val r = openApp("YouTube")
                if (currentPackage()?.lowercase()?.contains("youtube") == true || r.startsWith("opened ", true)) {
                    sleepCancellable(250)
                    LiveWorkflowEngine.WorkflowStepResult(LiveWorkflowEngine.StepOutcome.VERIFIED, "YouTube open")
                } else {
                    LiveWorkflowEngine.WorkflowStepResult(LiveWorkflowEngine.StepOutcome.NEEDS_RETRY, r.take(180))
                }
            }
            "search_youtube" -> {
                val query = plan.target.trim()
                if (query.isBlank()) {
                    return LiveWorkflowEngine.WorkflowStepResult(
                        LiveWorkflowEngine.StepOutcome.NEEDS_MODEL_FALLBACK, "Empty YouTube query",
                    )
                }
                if (GeminiLiveProtocol.isSearchAlreadySubmittedForTask(
                        lastEnterText = lastEnterText,
                        lastEnterAtMs = lastEnterAtMs,
                        playSearchQuery = playSearchQuery,
                        playSearchSubmittedAtMs = playSearchSubmittedAtMs,
                        instruction = plan.rawInstruction,
                        targetQuery = query,
                        nowMs = System.currentTimeMillis(),
                    )
                ) {
                    return LiveWorkflowEngine.WorkflowStepResult(
                        LiveWorkflowEngine.StepOutcome.VERIFIED, "Already searched '$query'",
                    )
                }
                val r = deterministicPlaySearchStart()
                when {
                    r.contains("PLAY HO GAYA", true) -> {
                        taskMediaStarted = true
                        LiveWorkflowEngine.WorkflowStepResult(
                            LiveWorkflowEngine.StepOutcome.VERIFIED, "Searched and started playing '$query'",
                        )
                    }
                    lastEnterAtMs > 0L || playSearchSubmittedAtMs > 0L || !GeminiLiveProtocol.isToolFailureOrBlock(r) ->
                        LiveWorkflowEngine.WorkflowStepResult(
                            LiveWorkflowEngine.StepOutcome.VERIFIED, "Searched '$query'",
                        )
                    else -> LiveWorkflowEngine.WorkflowStepResult(
                        LiveWorkflowEngine.StepOutcome.NEEDS_RETRY, r.take(180),
                    )
                }
            }
            "play_result" -> {
                if (taskMediaStarted && mediaPlayingState().first) {
                    return LiveWorkflowEngine.WorkflowStepResult(
                        LiveWorkflowEngine.StepOutcome.VERIFIED, "Already playing '${plan.target}'",
                    )
                }
                val r = deterministicPlayAfterSearch(plan.target, true)
                if (r.contains("PLAY HO GAYA", true) || mediaPlayingState().first) {
                    taskMediaStarted = true
                    LiveWorkflowEngine.WorkflowStepResult(
                        LiveWorkflowEngine.StepOutcome.VERIFIED, "Playing '${plan.target}'",
                    )
                } else {
                    LiveWorkflowEngine.WorkflowStepResult(
                        LiveWorkflowEngine.StepOutcome.NEEDS_MODEL_FALLBACK,
                        r.ifBlank { "No verified playable result yet" }.take(200),
                    )
                }
            }
            "copy_link" -> {
                val r = copyVideoLink()
                if (r.startsWith("LINK COPY VERIFY") || r.startsWith("LINK PEHLE SE")) {
                    LiveWorkflowEngine.WorkflowStepResult(
                        LiveWorkflowEngine.StepOutcome.VERIFIED, "Copied $taskLink",
                    )
                } else {
                    LiveWorkflowEngine.WorkflowStepResult(
                        LiveWorkflowEngine.StepOutcome.NEEDS_RETRY, r.take(180),
                    )
                }
            }
            "download" -> fromTool(downloadVideo(plan.target.ifBlank { "mp4" }), fallbackOnFail = true)
            "open_app" -> {
                val r = openApp(plan.target)
                if (r.startsWith("opened ", true)) {
                    LiveWorkflowEngine.WorkflowStepResult(LiveWorkflowEngine.StepOutcome.VERIFIED, "Opened ${plan.target}")
                } else {
                    LiveWorkflowEngine.WorkflowStepResult(LiveWorkflowEngine.StepOutcome.NEEDS_RETRY, r.take(180))
                }
            }
            "open_url" -> fromTool(openUrl(plan.target), fallbackOnFail = true)
            "toggle_tile" -> {
                val r = toggleQuickSetting(plan.target, plan.flag)
                if (r.startsWith("QUICK TILE VERIFY") || r.startsWith("QUICK TILE:")) {
                    LiveWorkflowEngine.WorkflowStepResult(LiveWorkflowEngine.StepOutcome.VERIFIED, r.take(160))
                } else {
                    LiveWorkflowEngine.WorkflowStepResult(LiveWorkflowEngine.StepOutcome.NEEDS_MODEL_FALLBACK, r.take(180))
                }
            }
            "flashlight" -> fromTool(setFlashlight(plan.flag ?: true), fallbackOnFail = false)
            "volume" -> {
                val dir = when (plan.target) {
                    "down" -> AudioManager.ADJUST_LOWER
                    "mute" -> AudioManager.ADJUST_TOGGLE_MUTE
                    else -> AudioManager.ADJUST_RAISE
                }
                fromTool(adjustVolume(dir, "volume ${plan.target}"), fallbackOnFail = false)
            }
            "brightness" -> fromTool(setBrightness(plan.number, plan.target), fallbackOnFail = false)
            "timer" -> fromTool(setTimer(plan.number ?: 60, ""), fallbackOnFail = false)
            "alarm" -> {
                val parts = plan.target.split(":")
                val h = parts.getOrNull(0)?.toIntOrNull() ?: 7
                val m = parts.getOrNull(1)?.toIntOrNull() ?: 0
                fromTool(setAlarm(h, m, ""), fallbackOnFail = false)
            }
            "calculate" -> {
                val r = calculate(plan.target)
                if (!GeminiLiveProtocol.isToolFailureOrBlock(r)) {
                    LiveWorkflowEngine.WorkflowStepResult(LiveWorkflowEngine.StepOutcome.VERIFIED, r.take(160), detail = r.take(120))
                } else {
                    LiveWorkflowEngine.WorkflowStepResult(LiveWorkflowEngine.StepOutcome.NEEDS_MODEL_FALLBACK, r.take(160))
                }
            }
            "open_settings" -> fromTool(openSettings(plan.target), fallbackOnFail = false)
            "draw" -> {
                val intent = GeminiLiveProtocol.detectDrawIntent(plan.rawInstruction)
                if (intent == null) {
                    LiveWorkflowEngine.WorkflowStepResult(
                        LiveWorkflowEngine.StepOutcome.NEEDS_MODEL_FALLBACK, "Draw intent unavailable",
                    )
                } else {
                    fromTool(
                        drawText(
                            JSONObject()
                                .put("text", intent.text)
                                .put("x", intent.x)
                                .put("y", intent.y)
                                .put("size", intent.size)
                                .put("style", intent.style),
                        ),
                        fallbackOnFail = false,
                    )
                }
            }
            "open_camera" -> {
                if (GeminiLiveProtocol.isCameraPackage(currentPackage())) {
                    return LiveWorkflowEngine.WorkflowStepResult(
                        LiveWorkflowEngine.StepOutcome.VERIFIED, "Camera already open",
                    )
                }
                val r = openApp("Camera")
                if (GeminiLiveProtocol.isCameraPackage(currentPackage()) || r.startsWith("opened ", true)) {
                    sleepCancellable(350)
                    LiveWorkflowEngine.WorkflowStepResult(LiveWorkflowEngine.StepOutcome.VERIFIED, "Camera open")
                } else {
                    LiveWorkflowEngine.WorkflowStepResult(LiveWorkflowEngine.StepOutcome.NEEDS_RETRY, r.take(180))
                }
            }
            "flip_camera" -> fromTool(flipCamera(), fallbackOnFail = true)
            "take_photo" -> fromTool(takePhoto(), fallbackOnFail = true)
            "open_whatsapp" -> {
                if (currentPackage()?.lowercase()?.contains("whatsapp") == true) {
                    return LiveWorkflowEngine.WorkflowStepResult(
                        LiveWorkflowEngine.StepOutcome.VERIFIED, "WhatsApp already open",
                    )
                }
                val r = openApp("WhatsApp")
                if (currentPackage()?.lowercase()?.contains("whatsapp") == true || r.startsWith("opened ", true)) {
                    sleepCancellable(300)
                    LiveWorkflowEngine.WorkflowStepResult(LiveWorkflowEngine.StepOutcome.VERIFIED, "WhatsApp open")
                } else {
                    LiveWorkflowEngine.WorkflowStepResult(LiveWorkflowEngine.StepOutcome.NEEDS_RETRY, r.take(180))
                }
            }
            "open_chat" -> {
                val contact = plan.target.trim()
                val snap = captureSnapshotFresh()
                val searchBtn = snap.firstOrNull { e ->
                    val l = e.label.trim().lowercase()
                    val v = (e.node.nodeInfo.viewIdResourceName ?: "").lowercase()
                    !e.node.nodeInfo.isEditable && e.node.nodeInfo.isEnabled &&
                        (l == "search" || l.startsWith("search ") || v.contains("menuitem_search"))
                }
                if (searchBtn != null) {
                    performTap(searchBtn, false, "WhatsApp search")
                    sleepCancellable(250)
                }
                val typed = typeText(contact, submitArg = false, clear = true)
                if (GeminiLiveProtocol.isToolFailureOrBlock(typed)) {
                    return LiveWorkflowEngine.WorkflowStepResult(
                        LiveWorkflowEngine.StepOutcome.NEEDS_MODEL_FALLBACK, typed.take(180),
                    )
                }
                sleepCancellable(450)
                val fresh = captureSnapshotFresh()
                val row = fresh.firstOrNull { e ->
                    !e.node.nodeInfo.isEditable && e.node.nodeInfo.isEnabled &&
                        e.label.contains(contact, ignoreCase = true)
                } ?: return LiveWorkflowEngine.WorkflowStepResult(
                    LiveWorkflowEngine.StepOutcome.NEEDS_MODEL_FALLBACK,
                    "Contact '$contact' not uniquely matched",
                )
                val tapRes = tapResolvedElement(row, fresh, contact, longPress = false)
                sleepCancellable(250)
                val composerReady = focusedEditable(MobilerunAccessibilityService.getInstance()!!) != null ||
                    captureSnapshotFresh().any { it.node.nodeInfo.isEditable }
                if (!GeminiLiveProtocol.isToolFailureOrBlock(tapRes) && composerReady) {
                    LiveWorkflowEngine.WorkflowStepResult(LiveWorkflowEngine.StepOutcome.VERIFIED, "Chat '$contact' open")
                } else {
                    LiveWorkflowEngine.WorkflowStepResult(
                        LiveWorkflowEngine.StepOutcome.NEEDS_MODEL_FALLBACK,
                        "Chat composer not verified for '$contact'",
                    )
                }
            }
            "type_and_send" -> {
                val msg = plan.secondary.trim()
                val typed = typeText(msg, submitArg = false, clear = true)
                if (GeminiLiveProtocol.isToolFailureOrBlock(typed)) {
                    return LiveWorkflowEngine.WorkflowStepResult(
                        LiveWorkflowEngine.StepOutcome.NEEDS_MODEL_FALLBACK, typed.take(180),
                    )
                }
                fromTool(tapSend(), fallbackOnFail = true)
            }
            else -> LiveWorkflowEngine.WorkflowStepResult(
                LiveWorkflowEngine.StepOutcome.NEEDS_MODEL_FALLBACK, "Unknown step ${step.id}",
            )
        }
    }

    private fun clearResumptionPrefs() {
        resumptionHandle = null
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_RESUMPTION_HANDLE)
            .remove(KEY_RESUMPTION_AT)
            .apply()
    }

    private fun flushPlaybackAudioNow() {
        playbackEpoch.incrementAndGet()
        modelSpeakingUntilMs = 0L
        micGate.onPlaybackFlushed()
        audioExecutor.execute {
            runCatching {
                audioTrack?.pause()
                audioTrack?.flush()
                audioTrack?.play()
            }
        }
    }
    // Installed launchable apps cache (UI mein show nahi, sirf fast open).
    @Volatile private var appCache: List<GeminiLiveProtocol.CachedApp> =
        emptyList()
    // Pehli load par phonetic index tayyar, UI mein list nahi dikhti.
    @Volatile private var appIndex:
        Map<String, GeminiLiveProtocol.CachedApp> = emptyMap()
    private var packageReceiver: BroadcastReceiver? = null
    @Volatile private var userTouchPauseUntilMs = 0L
    @Volatile private var lastAgentGestureMs = 0L
    @Volatile private var lastUserSpeechMs = 0L
    @Volatile private var modelSpeakingUntilMs = 0L
    @Volatile private var lastRefusalNudgeMs = 0L
    // Done ek dafa, phir khamoshi (1.0.2): done ke baad watchdog,
    // screen-change push aur frame heartbeat sab band jab tak user
    // naya task na bolay. Duplicate completion jumla bhi roka jata hai.
    @Volatile private var taskCompletedAtMs = 0L
    @Volatile private var lastSpokenText = ""
    @Volatile private var lastSpokenAtMs = 0L
    @Volatile private var userSpokeSinceLastModelSpeech = true
    @Volatile private var modelTurnCompletedSinceSpeech = false
    // Poora turn jama karke pichle turn se compare: fragment par
    // guard dhoka kha jata tha, repetition phir aa jati thi.
    @Volatile private var currentTurnSpeech = ""
    @Volatile private var lastCompletedSpeech = ""
    @Volatile private var lastCompletedSpeechAtMs = 0L
    // Screen-awareness state (1.0.0): model ko akhri dafa jo elements
    // bataye, un se diff karke naya option wazeh kiya jata hai.
    @Volatile private var lastKnownSummaries:
        List<GeminiLiveProtocol.ElementSummary> = emptyList()
    @Volatile private var lastScreenPushMs = 0L
    @Volatile private var lastScreenChangeMs = 0L
    @Volatile private var screenEventDirty = true
    @Volatile private var snapshotCache: List<SnapshotElement> = emptyList()
    @Volatile private var snapshotCacheAtMs = 0L
    @Volatile private var frameMode = GeminiLiveProtocol.FrameMode.SMART
    @Volatile private var frameAfterTool = false
    @Volatile private var frameExplicitCheck = false
    @Volatile private var framesSent = 0
    @Volatile private var framesSkipped = 0
    private var screenW = 1080
    private var screenH = 2400
    private var showBoxesOnScreen = false
    private var previousOverlayVisible: Boolean? = null

    /** What the model last saw: index -> (label, rect), for stale-index checks. */
    @Volatile
    private var lastSentSnapshot: Map<Int, Pair<String, GeminiLiveProtocol.IntRect>> =
        emptyMap()

    @Volatile private var testHarnessMode = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (com.mobilerun.portal.BuildConfig.DEBUG &&
            intent?.action == ACTION_TEST_HARNESS_START
        ) {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            (getSystemService(WINDOW_SERVICE) as WindowManager)
                .defaultDisplay.getRealMetrics(metrics)
            screenW = metrics.widthPixels.coerceAtLeast(1)
            screenH = metrics.heightPixels.coerceAtLeast(1)
            resetTaskState(clearInstruction = true)
            refreshAppCache()
            testHarnessMode = true
            userStopped = false
            running.set(true)
            MobilerunAccessibilityService.screenChangeListener = {
                signalScreenEvent()
            }
            debugHarnessInstance = this
            GeminiLiveLog.log("Debug test harness started (${screenW}x$screenH, apps=${appCache.size})")
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_STOP) {
            userStopped = true
            if (running.get()) GeminiLiveLog.log("Live stop kiya gaya.")
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_UPDATE_CONFIG) {
            if (!running.get()) return START_NOT_STICKY
            val prefsNow = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val newLang = GeminiLiveProtocol.normalizeLanguage(
                prefsNow.getString(KEY_LANGUAGE, "auto"),
            )
            if (newLang != languageSetting) {
                languageSetting = newLang
                GeminiLiveLog.log("Live language updated: $newLang")
                webSocket?.send(
                    GeminiLiveProtocol.clientContentContext(
                        GeminiLiveProtocol.languageInstruction(newLang),
                    ),
                )
            }
            val newEcho = prefsNow.getBoolean(KEY_ECHO_GATE, true)
            micGate.enabled = newEcho
            val newBoxes = prefsNow.getBoolean(KEY_SHOW_BOXES, false)
            if (newBoxes != showBoxesOnScreen) {
                showBoxesOnScreen = newBoxes
                MobilerunAccessibilityService.getInstance()?.setOverlayVisible(newBoxes)
            }
            val newCursor = prefsNow.getBoolean(KEY_SHOW_CURSOR, true)
            if (newCursor != showCursor) {
                showCursor = newCursor
                if (newCursor) {
                    if (cursor == null) {
                        cursor = EyesCursorOverlay(this).also {
                            it.setCursorScale(cursorScale)
                            it.show(screenW / 2, screenH / 2)
                        }
                    }
                } else {
                    cursor?.hide()
                    cursor = null
                }
            }
            val newSilent = prefsNow.getBoolean(KEY_SILENT_MODE, true)
            if (newSilent != silentMode) {
                switchSilentMode(newSilent, "settings toggle")
            }
            return START_NOT_STICKY
        }
        if (running.get()) return START_NOT_STICKY

        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // Learned memory feature deleted hai (user order): purani
        // saved memory model ko kabhi nahi jayegi, yahin clear.
        if (prefs.contains(KEY_LEARNED_MEMORY)) {
            prefs.edit().remove(KEY_LEARNED_MEMORY).apply()
            GeminiLiveLog.log("Purani learned memory clear kar di")
        }
        apiKey = prefs.getString(KEY_API_KEY, "")?.trim().orEmpty()
        model = prefs.getString(KEY_MODEL, GeminiLiveProtocol.DEFAULT_MODEL)
            ?.trim().ifNullOrEmpty { GeminiLiveProtocol.DEFAULT_MODEL }
        if (model == "gemini-live-1" && GeminiLiveProtocol.shouldSkipLive1(
                prefs.getLong(KEY_LIVE1_TIMEOUT_AT, 0L), System.currentTimeMillis())) {
            model = "gemini-4-live"
            GeminiLiveLog.log("Live1 pichli dafa setup timeout (quota hang), seedha 4-live se shuru, 5s zaya nahi")
        }
        if (apiKey.isEmpty()) {
            GeminiLiveLog.log("Gemini API key nahi mili. Pehle key save karo.")
            stopSelf()
            return START_NOT_STICKY
        }
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra(EXTRA_DATA)
        if (data == null) {
            GeminiLiveLog.log("Screen recording permission nahi mili.")
            stopSelf()
            return START_NOT_STICKY
        }

        setupStage = 0
        setupModelSwitches = 0
        micBuffer.clear()
        resetTaskState(clearInstruction = true)
        silentMode = prefs.getBoolean(KEY_SILENT_MODE, true)
        languageSetting = GeminiLiveProtocol.normalizeLanguage(
            prefs.getString(KEY_LANGUAGE, "auto"),
        )
        GeminiLiveLog.log("Language setting: $languageSetting")
        GeminiLiveLog.log(
            "Selected model: $model, silent mode=" +
                if (silentMode) "ON (bolna band, sirf kaam+text, playback off)" else "OFF (awaz on)",
        )
        // Resumption handle persisted across reconnects/restarts (10 min TTL;
        // a stale handle just makes setup step down a stage and retry).
        val savedHandle = prefs.getString(KEY_RESUMPTION_HANDLE, null)
        val savedAt = prefs.getLong(KEY_RESUMPTION_AT, 0L)
        if (!savedHandle.isNullOrEmpty() &&
            System.currentTimeMillis() - savedAt < 10 * 60 * 1000L
        ) {
            resumptionHandle = savedHandle
        }
        // User khud touch kare to agent taps 2s ruk jayen (apne gesture
        // ko user touch na samjho: tool chal raha ho ya abhi gesture
        // bheja ho to ignore).
        MobilerunAccessibilityService.userTouchListener = {
            val now = System.currentTimeMillis()
            if (!toolRunning.get() && now - lastAgentGestureMs > 600) {
                userTouchPauseUntilMs = now + 2000
                GeminiLiveLog.log("User touch, ruk gaya (2s)")
                lastActivityMs = now
            }
        }
        MobilerunAccessibilityService.screenChangeListener = {
            signalScreenEvent()
        }
        downloadNotifListener?.let { com.mobilerun.portal.events.EventHub.unsubscribe(it) }
        val notifCb: (com.mobilerun.portal.events.model.PortalEvent) -> Unit = { ev ->
            if (ev.type == com.mobilerun.portal.events.model.EventType.NOTIFICATION_POSTED ||
                ev.type == com.mobilerun.portal.events.model.EventType.NOTIFICATION
            ) {
                val p = ev.payload as? org.json.JSONObject ?: org.json.JSONObject()
                val srcPkg = p.optString("package").lowercase()
                val isOngoing = p.optBoolean("is_ongoing", true)
                val title = p.optString("title")
                val text = p.optString("text")
                val combined = "$title $text".lowercase()
                val fromBrowserOrDm = GeminiLiveProtocol.isBrowserPackage(srcPkg) ||
                    srcPkg.contains("downloads") || srcPkg.contains("download")
                val isDone = !isOngoing && listOf(
                    "download complete", "file downloaded", "downloaded",
                    "1 download complete", "downloads complete",
                ).any { combined.contains(it) } &&
                    !listOf("fail", "error", "couldn't", "cannot", "cancel", "paused")
                        .any { combined.contains(it) }
                val isProgress = isOngoing && fromBrowserOrDm &&
                    GeminiLiveProtocol.observedDownloading(
                        listOf(title, text),
                    )
                if (isProgress) {
                    // Upar notification mein asal progress dikh raha
                    // hai: ab lock observed hai, guess nahi.
                    observedDownloadNotifTitle =
                        title.ifBlank { text }.take(120)
                    if (downloadLockKey.isBlank()) {
                        downloadLockKey = taskLink.ifBlank { "observed" }
                        GeminiLiveLog.log(
                            "Download lock observed notification: " +
                                observedDownloadNotifTitle,
                        )
                    }
                }
                if (fromBrowserOrDm && isDone) {
                    observedDownloadNotifTitle = ""
                    downloadLockKey = ""
                    recentDownloadNotifAtMs = System.currentTimeMillis()
                    recentDownloadNotifTitle = title.ifBlank { text }.take(120)
                    GeminiLiveLog.log(
                        "Notif download complete ($srcPkg): $recentDownloadNotifTitle",
                    )
                }
            }
        }
        downloadNotifListener = notifCb
        com.mobilerun.portal.events.EventHub.subscribe(notifCb)
        startForegroundWithNotification()
        readyCuePlayed.set(false)
        beepSuppressUntilMs = 0L
        GeminiLiveLog.listening = false
        running.set(true)
        GeminiLiveLog.running = true
        sessionStartMs = System.currentTimeMillis()

        // Boxes are drawn onto the captured frame copy only, so the user's own
        // screen stays clean. Visible overlay only if he opted in via the toggle.
        showBoxesOnScreen = prefs.getBoolean(KEY_SHOW_BOXES, false)
        // Sleep mode removed (Zohaib order): Live ON ho to kabhi sleep nahi,
        // hamesha sunta/dekhta rahe jab tak user Stop na kare.
        expectedPackage = null
        GeminiLiveLog.log("Live hamesha jagta rahega, sleep mode nahi hai.")
        micGate.enabled = prefs.getBoolean(KEY_ECHO_GATE, true)
        runCatching {
            val am = getSystemService(AudioManager::class.java)
            previousAudioMode = am.mode
            am.mode = AudioManager.MODE_IN_COMMUNICATION
        }
        runCatching {
            val config = ConfigManager.getInstance(this)
            previousOverlayVisible = if (showBoxesOnScreen) config.overlayVisible else false
            MobilerunAccessibilityService.getInstance()
                ?.setOverlayVisible(showBoxesOnScreen)
        }

        showCursor = prefs.getBoolean(KEY_SHOW_CURSOR, true)
        frameMode = GeminiLiveProtocol.parseFrameMode(
            prefs.getString(KEY_FRAME_MODE, "auto"),
        )
        GeminiLiveLog.log("Frame mode: $frameMode (auto = kaam ke hisaab se khud switch)")
        // Touch audit log: overlay flags/alpha + accessibility flags, taake
        // screenshot se hi wajah pakri jaye agar touch block lage.
        val a11yFlags = runCatching {
            MobilerunAccessibilityService.getInstance()?.serviceInfo?.flags
        }.getOrNull()
        GeminiLiveLog.log(
            "Touch audit: overlayFlags=${GeminiLiveProtocol.OVERLAY_FLAGS} " +
                "(NOT_TOUCHABLE+NOT_FOCUSABLE) overlayAlpha=" +
                "${GeminiLiveProtocol.OVERLAY_ALPHA} cursor=64dp " +
                "drawing=lazy-fullscreen a11yFlags=$a11yFlags " +
                "touchExploration=OFF",
        )
        refreshAppCacheAsync()
        registerPackageReceiver()
        try {
            // Start mic + WebSocket first so the beep and audio capture happen immediately.
            startMicThread()
            connectWebSocket()
            startProjection(resultCode, data)
            cursorScale = GeminiLiveProtocol.clampCursorScale(
                prefs.getFloat(KEY_CURSOR_SCALE, 1f),
            )
            if (showCursor) {
                cursor = EyesCursorOverlay(this).also {
                    it.setCursorScale(cursorScale)
                    it.show(screenW / 2, screenH / 2)
                }
                GeminiLiveLog.log("Cursor (arrow+eyes) on hai.")
            }
            GeminiLiveLog.log(
                "Display overlay permission: canDrawOverlays=" +
                    Settings.canDrawOverlays(this),
            )
            drawing = DrawingOverlay(this).also { it.show(screenW, screenH) }
            answerBox = AnswerOverlay(this)
            gifOverlay = GifOverlay(this)
            startAudioPlayback()
            startFrameThread()
            startWatchdogThread()
            GeminiLiveLog.log("Live session shuru ho raha hai (model: $model)...")
        } catch (e: Exception) {
            GeminiLiveLog.log("Live start fail: ${GeminiLiveProtocol.errorText(e)}")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun String?.ifNullOrEmpty(fallback: () -> String): String =
        if (this.isNullOrEmpty()) fallback() else this

    private fun startForegroundWithNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "FreePilot Live", NotificationManager.IMPORTANCE_LOW),
        )
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, GeminiLiveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("FreePilot Live chal raha hai")
            .setContentText("Screen aur mic Gemini ko ja rahe hain")
            .setSmallIcon(R.drawable.ic_stat_freepilot)
            .addAction(Notification.Action.Builder(null, "Stop", stopIntent).build())
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(
                NOTIF_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } else if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIF_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun startProjection(resultCode: Int, data: Intent) {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        screenW = metrics.widthPixels
        screenH = metrics.heightPixels
        // 900 capture (1.2.5): website ke chhote button saaf dikhen,
        // aam frame isi se downscale ho kar halki jati hai.
        val captureW = 900
        val captureH = (900f * screenH / screenW).toInt().coerceAtLeast(1)
        // Geometry audit (0.9.6): frame is the FULL real display downscaled,
        // no crop. Accessibility bounds are raw display pixels; annotation
        // scales display->frame; tap_element uses raw bounds, never frame px.
        GeminiLiveLog.log(
            "Geometry: display=${screenW}x$screenH projection/frame=" +
                "${captureW}x$captureH scaleX=${"%.3f".format(captureW.toFloat() / screenW)} " +
                "scaleY=${"%.3f".format(captureH.toFloat() / screenH)} " +
                "densityDpi=${metrics.densityDpi} crop=none(full display)",
        )

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val proj = mpm.getMediaProjection(resultCode, data)
            ?: throw IllegalStateException("MediaProjection nahi mila")
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (running.get()) {
                    GeminiLiveLog.log("Screen recording band ho gayi.")
                    stopSelf()
                }
            }
        }, mainHandler)

        val reader = ImageReader.newInstance(captureW, captureH, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = proj.createVirtualDisplay(
            "FreePilotLive", captureW, captureH, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, null,
        )
    }

    private fun startAudioPlayback() {
        val minBuf = AudioTrack.getMinBufferSize(
            24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(24000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        audioTrack?.play()
    }

    private fun connectWebSocket() {
        setupDone.set(false)
        val generation = socketGeneration.incrementAndGet()
        // No OkHttp ping: Google's Live server does not reliably pong during
        // setup, and the 20s ping timeout killed the socket before
        // setupComplete (0.9.3 log). Liveness = setup timeout + goAway.
        val client = httpClient ?: OkHttpClient.Builder()
            .pingInterval(0, TimeUnit.SECONDS)
            .build().also { httpClient = it }
        val request = Request.Builder().url("$WS_BASE?key=$apiKey").build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (generation != socketGeneration.get()) return
                val minimal = setupStage >= 3
                val setup = GeminiLiveProtocol.setupMessage(
                    model,
                    withCompressionAndResumption = setupStage == 0,
                    resumptionHandle = if (setupStage == 0) resumptionHandle else null,
                    withVadConfig = setupStage < 2,
                    minimalTools = minimal,
                    silentMode = silentMode,
                )
                val toolCount = GeminiLiveProtocol.functionDeclarations(minimal).length()
                setupSentAtMs = System.currentTimeMillis()
                firstServerMessageLogged = false
                GeminiLiveLog.log(
                    "WS open, setup bheja (stage $setupStage, " +
                        "${setup.toByteArray().size} bytes, $toolCount tools, model $model, " +
                        "mode=" + (if (silentMode) "AUDIO-silent-minimal-speech" else "AUDIO") + ")",
                )
                ws.send(setup)
                scheduleSetupTimeout(generation)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (generation == socketGeneration.get()) handleServerMessage(text)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                if (generation == socketGeneration.get()) {
                    handleServerMessage(bytes.utf8())
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                // Ignore callbacks from a socket we already replaced (resume /
                // reconnect): the old socket closing must not kill the new one.
                if (generation != socketGeneration.get() || !running.get()) return
                val code = response?.code
                GeminiLiveLog.log(
                    "Live connection fail" + (if (code != null) " (HTTP $code)" else "") +
                        ": ${GeminiLiveProtocol.errorText(t)} (last server message: $lastServerMessageType)",
                )
                handleConnectionLost(httpCode = code, closeCode = null, reason = t.message)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (generation != socketGeneration.get() || !running.get()) return
                GeminiLiveLog.log(
                    "Live connection band (code $code) $reason " +
                        "(last server message: $lastServerMessageType)",
                )
                handleConnectionLost(httpCode = null, closeCode = code, reason = reason)
            }
        })
    }


    /**
     * Silent minimal-speech hai, TEXT setup kabhi try nahi hota
     * (conversational Live TEXT deta nahi, 32s timeout zaya),
     * awaz wala fallback silent mein kabhi nahi.
     */
    private fun silentAudioFallback(): Boolean = false

    /** Voice/toggle silent switch: pref save + session reconnect. */
    private fun switchSilentMode(silent: Boolean, source: String) {
        if (silentMode == silent) return
        silentMode = silent
        silentAudioFallbackTried = false
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_SILENT_MODE, silent).apply()
        GeminiLiveLog.log(
            "Silent mode ${if (silent) "ON (bolna band)" else "OFF (awaz on)"} " +
                "($source), session dobara connect kar raha hun",
        )
        micGate.onPlaybackFlushed()
        audioExecutor.execute {
            runCatching {
                audioTrack?.pause(); audioTrack?.flush(); audioTrack?.play()
            }
        }
        setupTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        resumptionHandle = null
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_RESUMPTION_HANDLE)
            .remove(KEY_RESUMPTION_AT)
            .apply()
        setupStage = 0
        socketGeneration.incrementAndGet()
        runCatching { webSocket?.cancel() }
        webSocket = null
        connectWebSocket()
    }

    /**
     * Setup fail/timeout par khud next model (1.2.7): manual
     * Start dobara kabhi nahi. live-1 timeout -> 4-live foran.
     */
    private fun autoNextModelAfterSetupFail(reason: String): Boolean {
        val next = GeminiLiveProtocol.nextModelAfterSetupFail(
            model, setupModelSwitches,
        ) ?: return false
        val old = model
        setupModelSwitches++
        model = next
        setupStage = GeminiLiveProtocol.setupStageForSwitch(
            setupModelSwitches,
        )
        clearResumptionPrefs()
        setupTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        setupDone.set(false)
        socketGeneration.incrementAndGet()
        runCatching { webSocket?.cancel() }
        webSocket = null
        GeminiLiveLog.log(
            "Setup fail ($reason) $old: auto next model $model " +
                "par switch (koshish $setupModelSwitches/5, " +
                "manual Start nahi)",
        )
        connectWebSocket()
        return true
    }

    /** 5s without setupComplete = hung: khud next model, fast. */
    private fun scheduleSetupTimeout(generation: Int) {
        setupTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            if (generation != socketGeneration.get() || !running.get() ||
                setupDone.get() || userStopped
            ) return@Runnable
            GeminiLiveLog.log(
                "Setup timeout: 8s mein setupComplete nahi aya " +
                    "(stage $setupStage, model $model, last server " +
                    "message: $lastServerMessageType)",
            )
            if (model == "gemini-live-1") getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putLong(KEY_LIVE1_TIMEOUT_AT, System.currentTimeMillis()).apply()
            socketGeneration.incrementAndGet()
            runCatching { webSocket?.cancel() }
            webSocket = null
            if (!autoNextModelAfterSetupFail("timeout")) {
                GeminiLiveLog.log(
                    "Setup har model par fail. Network/key check " +
                        "karke Start Live dabao.",
                )
                stopSelf()
            }
        }
        setupTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, 8000)
    }

    /**
     * A dropped socket is not the end: reconnect up to 2 times (1s, 3s) with
     * the resumption handle when we have one. Capture (projection + mic
     * threads) keeps running across reconnects; sending pauses immediately
     * (setupDone = false) so audio buffers instead of dropping.
     */
    private fun handleConnectionLost(httpCode: Int?, closeCode: Int?, reason: String?) {
        if (!running.get() || userStopped) return
        val wasSetupDone = setupDone.getAndSet(false)
        awaitingAudioSinceMs = 0L
        setupTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        // Any failure before setupComplete (400, close, failure): auto next model.
        if (!wasSetupDone && httpCode != 401 && httpCode != 403 &&
            httpCode != 429
        ) {
            if (autoNextModelAfterSetupFail(
                    "connection fail HTTP $httpCode",
                )
            ) return
            GeminiLiveLog.log(
                "Setup har model par fail. Network/key check karo.",
            )
            stopSelf()
            return
        }
        if (httpCode == 429) {
            // Limit khatam: auto next model, kaam ruke nahi.
            if (modelSwitchesThisTask.getAndIncrement() < 2) {
                val oldModel = model
                model = GeminiLiveProtocol.alternateModel(model)
                clearResumptionPrefs()
                setupStage = 0
                socketGeneration.incrementAndGet()
                runCatching { webSocket?.cancel() }
                webSocket = null
                GeminiLiveLog.log(
                    "Model limit (429) $oldModel: auto next model " +
                        "$model par switch, kaam continue",
                )
                connectWebSocket()
            } else {
                GeminiLiveLog.log(
                    "Free quota khatam (HTTP 429) har model par. " +
                        "Thodi dair baad dobara Start karo.",
                )
                stopSelf()
            }
            return
        }
        if (httpCode == 401 || httpCode == 403) {
            GeminiLiveLog.log("API key reject hui (HTTP $httpCode). Key check karo.")
            stopSelf()
            return
        }
        reconnectAttempts++
        val delay = GeminiLiveProtocol.reconnectDelayMs(
            attempt = reconnectAttempts,
            userStopped = userStopped,
            httpCode = httpCode,
        )
        if (delay == null) {
            GeminiLiveLog.log(
                "Reconnect ki koshishein khatam. Dobara Start Live dabao. " +
                    "Session time: ${if (sessionStartMs > 0) (System.currentTimeMillis() - sessionStartMs) / 1000 else 0}s",
            )
            stopSelf()
            return
        }
        val expectedGen = socketGeneration.incrementAndGet()
        runCatching { webSocket?.cancel() }
        webSocket = null
        GeminiLiveLog.log(
            "Dobara connect kar raha hun (${delay / 1000}s mein, " +
                "koshish $reconnectAttempts/2" +
                (if (resumptionHandle != null) ", session resume ke sath" else "") + ")...",
        )
        mainHandler.postDelayed({
            if (expectedGen == socketGeneration.get() && running.get() && !userStopped) {
                connectWebSocket()
            }
        }, delay)
    }

    private fun handleServerMessage(text: String) {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return
        if (!firstServerMessageLogged) {
            firstServerMessageLogged = true
            GeminiLiveLog.log(
                "Pehla server message: " +
                    listOf(
                        "setupComplete", "serverContent", "toolCall",
                        "toolCallCancellation", "goAway",
                        "sessionResumptionUpdate", "error",
                    ).firstOrNull { root.has(it) } +
                    " (${System.currentTimeMillis() - setupSentAtMs}ms baad)",
            )
        }
        lastServerMessageType = listOf(
            "setupComplete", "serverContent", "toolCall", "toolCallCancellation",
            "goAway", "sessionResumptionUpdate", "error",
        ).firstOrNull { root.has(it) } ?: "unknown"
        when {
            root.has("setupComplete") -> {
                setupDone.set(true)
                reconnectAttempts = 0
                setupModelSwitches = 0
                val isReconnect = everConnected
                everConnected = true
                GeminiLiveLog.log(
                    "Live connected ✅ setupComplete " +
                        "${System.currentTimeMillis() - setupSentAtMs}ms mein " +
                        "(stage $setupStage). Bol kar task do.",
                )
                if (isReconnect &&
                    (lastUserInstruction.isNotBlank() || stepsDone.isNotEmpty())
                ) {
                    val app = runCatching {
                        MobilerunAccessibilityService.getInstance()
                            ?.getPhoneState()?.packageName
                    }.getOrNull()
                    webSocket?.send(
                        GeminiLiveProtocol.clientContentContext(
                            GeminiLiveProtocol.contextRecap(
                                app, lastUserInstruction,
                                stepsDone.toList(), lastToolResult,
                            ),
                        ),
                    )
                    GeminiLiveLog.log("Context recap bheja (reconnect).")
                }
                val startupContext = buildString {
                    append(GeminiLiveProtocol.hearingHintsContext(appCache.map { it.label }))
                    append('\n')
                    append(GeminiLiveProtocol.languageInstruction(languageSetting))
                    if (appCache.isNotEmpty()) {
                        append("\n[installed apps - sirf maloomat hai, jawab mat do, ")
                        append("open_app inhi naamon se foran khulega] ")
                        append(GeminiLiveProtocol.compactAppList(appCache))
                    }
                }
                webSocket?.send(
                    GeminiLiveProtocol.clientContentContext(startupContext),
                )
                GeminiLiveLog.log(
                    "Startup context + language ($languageSetting) + " +
                        "${appCache.size} apps ek batch mein bheja",
                )
                // Flush speech captured during connect after single startup context
                // so the beginning of the first sentence is not lost.
                val buffered = micBuffer.drain()
                if (buffered.isNotEmpty()) {
                    var offset = 0
                    while (offset < buffered.size) {
                        val end = minOf(offset + 1600, buffered.size)
                        webSocket?.send(
                            GeminiLiveProtocol.realtimeAudio(
                                Base64.encodeToString(
                                    buffered.copyOfRange(offset, end),
                                    Base64.NO_WRAP,
                                ),
                            ),
                        )
                        offset = end
                    }
                    GeminiLiveLog.log(
                        "Mic buffer flush: ${buffered.size / 32}ms audio bheja " +
                            "(connect ke doran boli baat)",
                    )
                }
                GeminiLiveLog.listening = true
                triggerReadyCueOnce()
                GeminiLiveLog.log("Connected — listening now")
                sendElementList(
                    GeminiLiveProtocol.ElementUpdateTrigger.SETUP, force = true,
                )
            }
            root.has("toolCall") -> {
                val calls = GeminiLiveProtocol.parseToolCalls(root)
                cancelPendingWorkflow()
                nudgesUsed = 0
                lastActivityMs = System.currentTimeMillis()
                toolExecutor.execute {
                    val activeCorrection = pendingCorrection.takeIf {
                        it.isNotBlank() && System.currentTimeMillis() < correctionInterruptUntilMs
                    }
                    if (activeCorrection != null) pendingCorrection = ""
                    calls.forEach { call ->
                        if (workflowTracker.isRunning() &&
                            call.name !in setOf("get_screen_elements", "read_screen")
                        ) {
                            val stepNow = workflowTracker.snapshot().currentStepLabel
                            GeminiLiveLog.log("Workflow active: skipping parallel Gemini call ${call.name} ($stepNow)")
                            webSocket?.send(
                                GeminiLiveProtocol.toolResponse(
                                    call.id, call.name,
                                    "WORKFLOW RUNNING: '$stepNow' in progress — do not repeat.",
                                ),
                            )
                            return@forEach
                        }
                        if (activeCorrection != null &&
                            call.name !in setOf(
                                "done", "verify_fields",
                                "get_screen_elements",
                            )
                        ) {
                            GeminiLiveLog.log(
                                "Correction priority: purana queued tool " +
                                    call.name + " skip kiya, corrected " +
                                    "tareeqa chalega",
                            )
                            webSocket?.send(
                                GeminiLiveProtocol.toolResponse(
                                    call.id, call.name,
                                    "CORRECTION: user ne beech mein " +
                                        "correction di hai: " +
                                        activeCorrection.take(300) +
                                        ". Ye purana step cancel hai, " +
                                        "wahi galat kaam repeat mat karo, " +
                                        "corrected tareeqay se karo.",
                                ),
                            )
                            return@forEach
                        }
                        if (userStopped || !running.get()) {
                            GeminiLiveLog.log(
                                "Live stop: tool ${call.name} cancel kiya, " +
                                    "execute nahi hoga",
                            )
                            return@forEach
                        }
                        updateProcessingText(
                            call.name,
                            call.args.optString("name")
                                .ifBlank { call.args.optString("text") },
                        )
                        val started = System.currentTimeMillis()
                        val epochAtStart = taskEpoch.get()
                        synchronized(speechLock) {
                            if (userSpeechBuffer.isNotBlank()) {
                                lastUserInstruction = userSpeechBuffer
                                userSpeechBuffer = ""
                            }
                        }
                        val sig = GeminiLiveProtocol.toolSignature(
                            call.name, call.args.toString(),
                        )
                        val siteHostBefore = siteHostNow()
                        val perSiteAllows = perSiteAllowsStep(
                            call.name, call.args.toString(),
                            siteHostBefore,
                        )
                        val onceBlock = GeminiLiveProtocol
                            .onceOnlyIdentityBlock(
                                call.name,
                                signatureSuccessCounts[sig] ?: 0,
                                taskInstruction,
                            )
                        val workflowBlock = if (onceBlock != null) {
                            GeminiLiveLog.log(
                                "Identity loop breaker: ${call.name} " +
                                    "wahi identity dobara roka",
                            )
                            onceBlock
                        } else if (perSiteAllows) null else
                            GeminiLiveProtocol.workflowRepeatBlock(
                                call.name, call.args.toString(),
                                checkpoints,
                                signatureSuccessCounts[sig] ?: 0,
                                taskInstruction,
                            )
                        var result = if (workflowBlock != null) {
                            GeminiLiveLog.log(
                                "Workflow state: ${call.name} ho " +
                                    "chuka step dobara roka",
                            )
                            workflowBlock
                        } else if (!perSiteAllows &&
                            GeminiLiveProtocol.shouldBlockRepeat(
                                call.name,
                                toolSuccessCounts[call.name] ?: 0,
                                signatureSuccessCounts[sig] ?: 0,
                                taskInstruction,
                            )
                        ) {
                            GeminiLiveLog.log(
                                "Repeat guard: ${call.name} ho chuka hai, " +
                                    "dobara roka, agla subtask",
                            )
                            GeminiLiveProtocol.repeatBlockMessage(
                                call.name, checkpoints, taskInstruction,
                            )
                        } else if (call.name == "done" &&
                            (GeminiLiveProtocol.shouldRejectDone(
                                taskInstruction, successfulActionsThisTask,
                            ) || GeminiLiveProtocol.missingDoneMilestones(
                                taskInstruction, checkpoints,
                                stepsDone.toList(),
                            ).isNotEmpty())
                        ) {
                            val missing =
                                GeminiLiveProtocol.missingDoneMilestones(
                                    taskInstruction, checkpoints,
                                    stepsDone.toList(),
                                )
                            doneRejectsThisTask++
                            GeminiLiveLog.log(
                                "Done reject: task adhoora hai, bacha " +
                                    "hua: ${missing.joinToString(", ")}",
                            )
                            "DONE NAHI: task abhi adhoora hai. Bacha " +
                                "hua kaam: " +
                                missing.joinToString(", ")
                                    .ifBlank { "asal kaam" } +
                                ". Pehle wo mukammal karke verify " +
                                "karo, phir done bolo. Jhoota done " +
                                "mat bolo."
                        } else {
                            executeTool(call.name, call.args)
                        }
                        val rawResult = result
                        val repeatBlocked =
                            rawResult.startsWith("YE HO CHUKA HAI")
                        val toolSucceeded = call.name != "done" &&
                            !repeatBlocked &&
                            !GeminiLiveProtocol.isToolFailureOrBlock(rawResult)
                        val sameTask = taskEpoch.get() == epochAtStart
                        if (call.name != "done" &&
                            call.name != "get_screen_elements"
                        ) {
                            result = appendFreshScreen(rawResult)
                        }
                        if (sameTask && toolSucceeded) {
                            successfulActionsThisTask++
                            nudgesUsed = 0
                            toolSuccessCounts.merge(call.name, 1, Int::plus)
                            signatureSuccessCounts.merge(sig, 1, Int::plus)
                        }
                        if (sameTask) {
                            maybeRecoverUnexpectedNav(call.name)?.let { note ->
                                result = "$result\n$note"
                            }
                        }
                        if (sameTask && toolSucceeded) {
                            val cp = GeminiLiveProtocol.checkpointForTool(
                                call.name, call.args.toString(),
                                GeminiLiveProtocol.toolResultHeader(result),
                            )
                            if (cp != null) {
                                checkpoints =
                                    GeminiLiveProtocol.updateCheckpoints(
                                        checkpoints, cp,
                                    )
                                GeminiLiveLog.log(
                                    "Checkpoint: $cp | HO CHUKA: " +
                                        checkpoints.joinToString("; "),
                                )
                                updateCursorChecklist()
                            }
                            updateSiteWorkflow(
                                call.name, call.args, siteHostBefore,
                            )
                        }
                        if (sameTask) {
                            recentToolSignatures.add(sig)
                            while (recentToolSignatures.size > 10) {
                                recentToolSignatures.removeAt(0)
                            }
                            if (GeminiLiveProtocol.detectStepLoop(
                                    recentToolSignatures.toList(),
                                    adRecoveriesThisTask,
                                )
                            ) {
                                GeminiLiveLog.log(
                                    "Loop pehchana: wahi step repeat, " +
                                        "tareeqa badalne ki hidayat bheji",
                                )
                                result = result + "\n" +
                                    GeminiLiveProtocol.loopAdvice(
                                        adRecoveriesThisTask,
                                    ) + "\n" +
                                    GeminiLiveProtocol.checkpointRecap(
                                        checkpoints,
                                    )
                            }
                        }
                        lastActivityMs = System.currentTimeMillis()
                        lastToolWasOpenApp = call.name == "open_app"
                        frameAfterTool = call.name != "done"
                        if (call.name == "done" &&
                            !result.startsWith("DONE NAHI")
                        ) {
                            setTaskActive(false)
                            actionTaskActive = false
                            taskCompletedAtMs = System.currentTimeMillis()
                            resetTaskState(clearInstruction = true)
                            nudgesUsed = GeminiLiveProtocol.MAX_NUDGES_PER_TASK
                            frameAfterTool = false
                            frameExplicitCheck = false
                            lastScreenChangeMs = 0L
                            GeminiLiveLog.log(
                                "Task mukammal (done tool). Ab khamoshi: " +
                                    "watchdog/screen-push/frame band jab " +
                                    "tak user naya task na bolay.",
                            )
                        } else if (sameTask) {
                            if (toolSucceeded) {
                                consecutiveToolFailures = 0
                            } else if (call.name != "done") {
                                consecutiveToolFailures++
                                if (GeminiLiveProtocol.shouldReflect(consecutiveToolFailures)) {
                                    result += "\n[REFLECT: lagataar $consecutiveToolFailures fail/block hue hain — " +
                                        "wahi action repeat mat karo. Screen parh kar dusra rasta/tool chuno.]"
                                }
                            }
                            lastToolResult = "${call.name}: $result"
                            stepsDone.add(lastToolResult)
                            while (stepsDone.size > 12) stepsDone.removeAt(0)
                        }
                        val toolMs = System.currentTimeMillis() - started
                        turnToolLatencies.add(toolMs)
                        GeminiLiveLog.log(
                            "Tool ${call.name} -> $result [${toolMs}ms]",
                        )
                        webSocket?.send(
                            GeminiLiveProtocol.toolResponse(call.id, call.name, result),
                        )
                        if (taskActive &&
                            GeminiLiveProtocol.shouldSwitchModel(
                                consecutiveToolFailures,
                                doneRejectsThisTask,
                                modelSwitchesThisTask.get(),
                            )
                        ) {
                            modelSwitchesThisTask.incrementAndGet()
                            consecutiveToolFailures = 0
                            doneRejectsThisTask = 0
                            val oldModel = model
                            model = GeminiLiveProtocol.alternateModel(model)
                            clearResumptionPrefs()
                            setupTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                            setupStage = 0
                            setupDone.set(false)
                            socketGeneration.incrementAndGet()
                            val oldWs = webSocket
                            webSocket = null
                            runCatching { oldWs?.close(1000, "model switch") }
                            GeminiLiveLog.log(
                                "Model auto-switch: $oldModel atak gaya, " +
                                    "ab $model par session switch karke " +
                                    "kaam continue (user ko end par " +
                                    "bataya jayega)",
                            )
                            mainHandler.postDelayed({
                                if (running.get() && !userStopped) {
                                    connectWebSocket()
                                }
                            }, 600)
                            return@execute
                        }
                    }
                }
            }
            root.has("toolCallCancellation") ->
                GeminiLiveLog.log("Tool call cancel ho gaya (barge-in).")
            root.has("goAway") -> {
                GeminiLiveLog.log(
                    "Server session band kar raha hai (goAway, free session limit). " +
                        "Resume karke dobara connect karta hun...",
                )
                // Bump generation first so the old socket's onClosed is ignored.
                socketGeneration.incrementAndGet()
                runCatching { webSocket?.close(1000, "resume") }
                handleConnectionLost(httpCode = null, closeCode = null, reason = "goAway")
            }
            root.has("sessionResumptionUpdate") -> {
                val update = root.optJSONObject("sessionResumptionUpdate")
                val handle = update?.optString("newHandle").orEmpty()
                if (handle.isNotEmpty()) {
                    resumptionHandle = handle
                    getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putString(KEY_RESUMPTION_HANDLE, handle)
                        .putLong(KEY_RESUMPTION_AT, System.currentTimeMillis())
                        .apply()
                }
            }
            root.has("serverContent") -> {
                val content = root.optJSONObject("serverContent") ?: return
                content.optJSONObject("inputTranscription")?.optString("text")
                    ?.takeIf { it.isNotBlank() }
                    ?.let {
                        GeminiLiveLog.log("Tum: $it")
                        userSpeechBuffer = when {
                            userSpeechBuffer.isBlank() -> it
                            it.startsWith(userSpeechBuffer) -> it
                            userSpeechBuffer.endsWith(it) -> userSpeechBuffer
                            else -> "$userSpeechBuffer $it"
                        }.take(300)
                        if (awaitingAudioSinceMs == 0L) {
                            awaitingAudioSinceMs = System.currentTimeMillis()
                        }
                        lastUserSpeechMs = System.currentTimeMillis()
                        userSpokeSinceLastModelSpeech = true
                        // CORRECTION FIRST PRIORITY: kaam ke doran user
                        // bolay to model playback flush, repetition roko,
                        // correction task checklist update banao.
                        if (taskActive &&
                            GeminiLiveProtocol.isCorrectionInstruction(
                                userSpeechBuffer,
                            )
                        ) {
                            pendingCorrection = userSpeechBuffer
                            correctionInterruptUntilMs =
                                System.currentTimeMillis() + 4000
                            micGate.onPlaybackFlushed()
                            audioExecutor.execute {
                                runCatching {
                                    audioTrack?.pause()
                                    audioTrack?.flush()
                                    audioTrack?.play()
                                }
                            }
                            GeminiLiveLog.log(
                                "Correction interrupt: user ne correction " +
                                    "di, purana galat kaam rok kar nayi " +
                                    "baat first priority: " +
                                    userSpeechBuffer.take(160),
                            )
                            webSocket?.send(
                                GeminiLiveProtocol.clientContentContext(
                                    GeminiLiveProtocol.correctionTaskUpdate(
                                        taskInstruction, userSpeechBuffer,
                                    ),
                                ),
                            )
                            nudgesUsed = 0
                        } else {
                        }
                        lastActivityMs = System.currentTimeMillis()
                        // KEYBOARD VOICE SWITCH: "mera keyboard switch
                        // kar do" sunte hi foran, model ka wait nahi.
                        val kbTarget = GeminiLiveProtocol
                            .keyboardSwitchTarget(userSpeechBuffer)
                        if (kbTarget != null &&
                            userSpeechBuffer != lastKeyboardSwitchSpeech
                        ) {
                            lastKeyboardSwitchSpeech = userSpeechBuffer
                            val to = if (kbTarget ==
                                GeminiLiveProtocol.KeyboardTarget.USER
                            ) "user" else "agent"
                            GeminiLiveLog.log(
                                "Keyboard voice switch: $to " +
                                    "(${userSpeechBuffer.take(80)})",
                            )
                            toolExecutor.execute {
                                runCatching { switchKeyboard(to) }
                            }
                        }
                        // COMPOUND STREAMING: pehli line mukammal hote
                        // hi pehla step shuru, baaki lines sunte hue
                        // Note: do not fire premature mid-speech clientContentTurn via firstTaskClause,
                        // because native audio turn completion keeps multi-step commands intact
                        // (e.g. "take selfie phir Gemini mein edit karo").
                        // SILENT VOICE SWITCH: "bolna band kar do" /
                        // "awaz on karo" foran, model ka wait nahi.
                        val silentCmd = GeminiLiveProtocol
                            .silentModeCommand(userSpeechBuffer)
                        if (silentCmd != null &&
                            userSpeechBuffer != lastSilentCommandSpeech
                        ) {
                            lastSilentCommandSpeech = userSpeechBuffer
                            switchSilentMode(silentCmd, "voice command")
                        }
                        // TASK KE DORAN USER KI AWAZ SAB SE PEHLE:
                        // Sirf wazeh correction/stop bolay tab hi purani queue
                        // cancel karo; random fragment/echo par task mat roko.
                        val explicitCorrectionOrStop =
                            GeminiLiveProtocol.isCorrectionInstruction(userSpeechBuffer) ||
                                GeminiLiveProtocol.isStopInstruction(userSpeechBuffer)
                        if (taskActive && taskInstruction.isNotBlank() &&
                            explicitCorrectionOrStop &&
                            userSpeechBuffer.trim().length >= 5 &&
                            userSpeechBuffer != taskInstruction &&
                            !taskInstruction.contains(userSpeechBuffer, ignoreCase = true) &&
                            !userSpeechBuffer.startsWith(taskInstruction, ignoreCase = true) &&
                            System.currentTimeMillis() - taskStartedMs > 1500 &&
                            pendingCorrection != userSpeechBuffer
                        ) {
                            pendingCorrection = userSpeechBuffer
                            correctionInterruptUntilMs =
                                System.currentTimeMillis() + 4000
                            micGate.onPlaybackFlushed()
                            audioExecutor.execute {
                                runCatching {
                                    audioTrack?.pause()
                                    audioTrack?.flush()
                                    audioTrack?.play()
                                }
                            }
                            GeminiLiveLog.log(
                                "User beech mein bola, sab se pehle " +
                                    "sun raha hun, purani queue cancel: " +
                                    userSpeechBuffer.take(160),
                            )
                            webSocket?.send(
                                GeminiLiveProtocol.clientContentContext(
                                    GeminiLiveProtocol.correctionTaskUpdate(
                                        taskInstruction, userSpeechBuffer,
                                    ),
                                ),
                            )
                            nudgesUsed = 0
                        }
                        // DRAW INTENT local deterministic: "screen par
                        // likho/3D/box" sunte hi khud draw karo, model
                        // calculator/type ki taraf ja hi nahi sakta.
                        val drawIntent = GeminiLiveProtocol
                            .detectDrawIntent(userSpeechBuffer)
                        if (drawIntent != null &&
                            drawIntent.text.isNotBlank() &&
                            !GeminiLiveProtocol.isCalcIntent(
                                userSpeechBuffer,
                            ) &&
                            userSpeechBuffer != lastLocalDrawSpeech
                        ) {
                            lastLocalDrawSpeech = userSpeechBuffer
                            GeminiLiveLog.log(
                                "Draw intent local: '${drawIntent.text}' " +
                                    "style=${drawIntent.style} " +
                                    "@(${drawIntent.x},${drawIntent.y}) " +
                                    "size=${drawIntent.size} " +
                                    "(calculator/type route band)",
                            )
                            toolExecutor.execute {
                                runCatching {
                                    drawText(
                                        JSONObject()
                                            .put("text", drawIntent.text)
                                            .put("x", drawIntent.x)
                                            .put("y", drawIntent.y)
                                            .put("size", drawIntent.size)
                                            .put("style", drawIntent.style),
                                    )
                                }
                            }
                            webSocket?.send(
                                GeminiLiveProtocol.clientContentContext(
                                    "DRAW INTENT: screen par " +
                                        "'${drawIntent.text}' style=" +
                                        "${drawIntent.style} mein likh " +
                                        "diya gaya hai. Calculator, " +
                                        "type_text ya koi app mat kholo. " +
                                        "Bas ek chhoti line mein bata " +
                                        "do ke likh diya, phir done.",
                                ),
                            )
                        }
                        val newTaskAfterStop =
                            GeminiLiveProtocol.extractNewTaskAfterStop(
                                userSpeechBuffer,
                            )
                        if (newTaskAfterStop != null && taskActive) {
                            resetTaskState(clearInstruction = false)
                            pendingCorrection = newTaskAfterStop
                            correctionInterruptUntilMs =
                                System.currentTimeMillis() + 4000
                            flushPlaybackAudioNow()
                            taskInstruction = newTaskAfterStop
                            adoptUserInstructionLink(newTaskAfterStop)
                            lastUserInstruction = newTaskAfterStop
                            taskStartedMs = System.currentTimeMillis()
                            actionTaskActive =
                                GeminiLiveProtocol.isActionTask(newTaskAfterStop)
                            setTaskActive(actionTaskActive)
                            updateProcessingText()
                            nudgesUsed = 0
                            GeminiLiveLog.log(
                                "Purana kaam roka, naya kaam: " +
                                    newTaskAfterStop.take(120),
                            )
                            webSocket?.send(
                                GeminiLiveProtocol.clientContentContext(
                                    "USER NE PURANA KAAM ROK DIYA. " +
                                        "Purana task/checklist cancel, " +
                                        "us par wapis mat jao. Naya " +
                                        "kaam sirf ye hai: " +
                                        newTaskAfterStop.take(500),
                                ),
                            )
                        } else if (GeminiLiveProtocol.isStopInstruction(
                                userSpeechBuffer,
                            )
                        ) {
                            if (taskActive) {
                                GeminiLiveLog.log("Task band (user ne rukne ko kaha).")
                            }
                            flushPlaybackAudioNow()
                            resetTaskState(clearInstruction = true)
                            pendingCorrection = userSpeechBuffer
                            correctionInterruptUntilMs =
                                System.currentTimeMillis() + 4000
                            setTaskActive(false)
                            actionTaskActive = false
                        } else if (userSpeechBuffer.isNotBlank()) {
                            val incoming = userSpeechBuffer.trim()
                            val prev = taskInstruction.trim()
                            val isExplicitSwitch =
                                GeminiLiveProtocol.isStopInstruction(incoming) ||
                                    GeminiLiveProtocol.isCorrectionInstruction(incoming)
                            val prevPlan = if (prev.isNotBlank()) LiveWorkflowEngine.planFor(prev) else null
                            val incomingPlan = LiveWorkflowEngine.planFor(incoming)
                            val isDistinctNewCommand = taskActive && prev.isNotEmpty() &&
                                incomingPlan != null &&
                                (prevPlan == null ||
                                    prevPlan.kind != incomingPlan.kind ||
                                    (incomingPlan.target.isNotBlank() &&
                                        !GeminiLiveProtocol.sameNormalizedQuery(
                                            prevPlan.target, incomingPlan.target,
                                        )) ||
                                    // Download target sirf mp4/mp3 hai:
                                    // gaane ka naam secondary mein hai,
                                    // wahi badlay to naya kaam hai.
                                    (incomingPlan.secondary.isNotBlank() &&
                                        prevPlan.secondary.isNotBlank() &&
                                        !GeminiLiveProtocol.sameNormalizedQuery(
                                            prevPlan.secondary,
                                            incomingPlan.secondary,
                                        )) ||
                                    // Wahi download/copy hukum dobara
                                    // jab purana link verified hai:
                                    // nayi video ka naya kaam, purana
                                    // lock reset hoga warna har gaane
                                    // par wahi purana link paste hota.
                                    GeminiLiveProtocol
                                        .repeatLinkRequestIsNewTask(
                                            prevPlan?.kind ==
                                                LiveWorkflowEngine
                                                    .WorkflowKind
                                                    .VIDEO_DOWNLOAD ||
                                                prevPlan?.kind ==
                                                LiveWorkflowEngine
                                                    .WorkflowKind.COPY_LINK,
                                            incomingPlan.kind ==
                                                LiveWorkflowEngine
                                                    .WorkflowKind
                                                    .VIDEO_DOWNLOAD ||
                                                incomingPlan.kind ==
                                                LiveWorkflowEngine
                                                    .WorkflowKind.COPY_LINK,
                                            prev, incoming,
                                            copyVerifiedUrl.isNotBlank() ||
                                                taskLink.isNotBlank(),
                                        ))
                            val isExtensionOrFragment = taskActive && prev.isNotEmpty() &&
                                !isExplicitSwitch && !isDistinctNewCommand &&
                                (incoming.startsWith(prev, ignoreCase = true) ||
                                    prev.startsWith(incoming, ignoreCase = true) ||
                                    prev.contains(incoming, ignoreCase = true))
                            val isNewTask = !taskActive || isExplicitSwitch || isDistinctNewCommand
                            if (isNewTask) {
                                GeminiLiveLog.log(
                                    "Task active: ${incoming.take(120)}" +
                                        if (isDistinctNewCommand) " (new command reset)" else "",
                                )
                                resetTaskState(clearInstruction = false)
                                taskStartedMs = System.currentTimeMillis()
                                taskInstruction = incoming
                                lastUserInstruction = incoming
                                adoptUserInstructionLink(incoming)
                            } else if (incoming.startsWith(prev, ignoreCase = true) ||
                                incoming.contains(prev, ignoreCase = true)
                            ) {
                                taskInstruction = incoming
                                lastUserInstruction = incoming
                            } else if (!isExtensionOrFragment) {
                                val wordCount = incoming.split(Regex("\\s+"))
                                    .count { it.isNotBlank() }
                                if (wordCount >= 2 || incoming.length >= 6) {
                                    val merged = "$prev $incoming".take(600)
                                    taskInstruction = merged
                                    lastUserInstruction = merged
                                    GeminiLiveLog.log(
                                        "Task detail jora (state safe): " +
                                            incoming.take(100),
                                    )
                                }
                            }
                            val activeInstr = taskInstruction.ifBlank { incoming }
                            actionTaskActive =
                                GeminiLiveProtocol.isActionTask(activeInstr)
                            if (activeInstr != lastKnowledgeTask &&
                                (isNewTask || activeInstr.length >= prev.length + 12)
                            ) {
                                lastKnowledgeTask = activeInstr
                                val kb = GeminiLiveProtocol.selectKnowledge(activeInstr)
                                if (kb.isNotBlank()) {
                                    GeminiLiveLog.log("Knowledge chunk bheja task ke liye")
                                    webSocket?.send(
                                        GeminiLiveProtocol.clientContentContext(kb),
                                    )
                                }
                            }
                            setTaskActive(actionTaskActive)
                            updateProcessingText()
                            nudgesUsed = 0
                            // Trigger deterministic code-based workflow once speech settles (550ms).
                            if (actionTaskActive && !workflowTracker.isRunning()) {
                                scheduleWorkflowFromSpeech(activeInstr, immediate = false)
                            } else {
                                Unit
                            }
                        } else {
                            // khali speech: kuch nahi
                        }
                    }
                content.optJSONObject("outputTranscription")?.optString("text")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { spoken ->
                        GeminiLiveLog.log(
                            if (silentMode) "Gemini (silent text): $spoken"
                            else "Gemini: $spoken",
                        )
                        if (silentMode && !workflowTracker.isRunning()) {
                            cursor?.setProcessingText(
                                spoken.trim().take(60),
                            )
                        }
                        // Inkaar pakro: model download/kaam se mana
                        // kare ya user ko karne ko kahe to foran
                        // continuation: khud karo playbook se.
                        if (taskActive && actionTaskActive &&
                            GeminiLiveProtocol.refusalDetected(
                                currentTurnSpeech + spoken,
                            ) && System.currentTimeMillis() -
                            lastRefusalNudgeMs > 8000
                        ) {
                            lastRefusalNudgeMs =
                                System.currentTimeMillis()
                            GeminiLiveLog.log(
                                "Inkaar roka: model ne kaam se mana " +
                                    "kiya, khud karne ka order bheja",
                            )
                            webSocket?.send(
                                GeminiLiveProtocol.clientContentTurn(
                                    "[INKAAR MANA HAI] Ye kaam tum " +
                                        "khud karo, user ko karne ko " +
                                        "mat bolo. Download hai to YouTube " +
                                        "offline Save/Download kabhi mat dabao — " +
                                        "link copy karke Chrome mein clean site kholo " +
                                        "(noadsdl.com, yout.com, en.loader.to/4, " +
                                        "clipconverter.cc, en.savefrom.net; fail/ads " +
                                        "par next site), link paste, quality, download, " +
                                        "wait_for_download se Gallery/Downloads verify. " +
                                        "Abhi agla tool call karo, bolo mat.",
                                ),
                            )
                        }
                        val nowMs = System.currentTimeMillis()
                        // Duplicate completion guard: wahi jumla
                        // ('music chala diya hai') user ke bolay baghair
                        // dobara aye to playback flush, chup karao.
                        currentTurnSpeech =
                            (currentTurnSpeech + spoken).take(600)
                        if (modelTurnCompletedSinceSpeech &&
                            (GeminiLiveProtocol.isDuplicateSpeech(
                                lastCompletedSpeech, currentTurnSpeech,
                                nowMs - lastCompletedSpeechAtMs,
                                userSpokeSinceLastModelSpeech,
                            ) || GeminiLiveProtocol.isDuplicateSpeech(
                                lastSpokenText, spoken,
                                nowMs - lastSpokenAtMs,
                                userSpokeSinceLastModelSpeech,
                            ))
                        ) {
                            GeminiLiveLog.log(
                                "Duplicate speech roki: wahi jumla " +
                                    "dobara bola ja raha tha, playback " +
                                    "flush, ab khamoshi",
                            )
                            micGate.onPlaybackFlushed()
                            audioExecutor.execute {
                                runCatching {
                                    audioTrack?.pause()
                                    audioTrack?.flush()
                                    audioTrack?.play()
                                }
                            }
                        } else {
                            lastSpokenText = spoken
                            lastSpokenAtMs = nowMs
                            userSpokeSinceLastModelSpeech = false
                            modelTurnCompletedSinceSpeech = false
                        }
                    }
                if (content.optBoolean("turnComplete")) {
                    modelTurnCompletedSinceSpeech = true
                    if (currentTurnSpeech.isNotBlank()) {
                        lastCompletedSpeech = currentTurnSpeech
                        lastCompletedSpeechAtMs =
                            System.currentTimeMillis()
                        currentTurnSpeech = ""
                    }
                    // Sawal-jawab khatam: jawab ek dafa, phir khamoshi;
                    // processing text bhi gayab.
                    if (!actionTaskActive && !workflowTracker.isRunning()) {
                        cursor?.setProcessingText(null)
                    }
                    val tools = turnToolLatencies.toList()
                    GeminiLiveLog.log(
                        "Speed: ttfa=${if (lastTtfaMs >= 0) "${lastTtfaMs}ms" else "n/a"} " +
                            "tools=${tools.size} toolMs=${tools.sum()} " +
                            "frame=${lastFrameBytes}B model=$model",
                    )
                    turnToolLatencies.clear()
                    lastTtfaMs = -1L
                    synchronized(speechLock) {
                        if (userSpeechBuffer.isNotBlank()) {
                            lastUserInstruction = userSpeechBuffer
                            userSpeechBuffer = ""
                        }
                    }
                    if (actionTaskActive && tools.isEmpty() &&
                        successfulActionsThisTask == 0 &&
                        !workflowTracker.isRunning()) {
                        val finalInstr = taskInstruction.ifBlank { lastUserInstruction }
                        if (finalInstr.isNotBlank()) {
                            scheduleWorkflowFromSpeech(finalInstr, immediate = true)
                        }
                    }
                }
                if (content.optBoolean("interrupted")) {
                    micGate.onPlaybackFlushed()
                    audioExecutor.execute {
                        runCatching {
                            audioTrack?.pause(); audioTrack?.flush(); audioTrack?.play()
                        }
                    }
                }
                val parts = content.optJSONObject("modelTurn")?.optJSONArray("parts")
                if (parts != null) {
                    for (i in 0 until parts.length()) {
                        // Silent mode: jawab text mein, processing/end
                        // text cursor par dikhao, awaz bilkul nahi.
                        val textPart = parts.optJSONObject(i)
                            ?.optString("text").orEmpty()
                        if (textPart.isNotBlank()) {
                            GeminiLiveLog.log("Gemini (text): $textPart")
                            cursor?.setProcessingText(
                                textPart.trim().take(60),
                            )
                            lastActivityMs = System.currentTimeMillis()
                            continue
                        }
                        val inline = parts.optJSONObject(i)?.optJSONObject("inlineData")
                            ?: continue
                        val data = inline.optString("data")
                        if (data.isNotEmpty()) {
                            val pcm = runCatching {
                                Base64.decode(data, Base64.DEFAULT)
                            }.getOrNull() ?: continue
                            // Gate the mic for the duration of this playback
                            // chunk (+ tail) so speaker echo cannot barge in.
                            if (awaitingAudioSinceMs != 0L) {
                                lastTtfaMs =
                                    System.currentTimeMillis() - awaitingAudioSinceMs
                                GeminiLiveLog.log(
                                    "Time to first audio: ${lastTtfaMs}ms",
                                )
                                awaitingAudioSinceMs = 0L
                            }
                            if (!silentMode) {
                                micGate.onPlaybackChunk(
                                    pcm.size, System.currentTimeMillis(),
                                    playbackRms = GeminiLiveProtocol.pcm16Rms(pcm, pcm.size),
                                )
                                modelSpeakingUntilMs = maxOf(
                                    modelSpeakingUntilMs,
                                    System.currentTimeMillis(),
                                ) + pcm.size / 48
                            }
                            lastActivityMs = System.currentTimeMillis()
                            if (!silentMode) {
                                val chunkEpoch = playbackEpoch.get()
                                audioExecutor.execute {
                                    if (playbackEpoch.get() == chunkEpoch && !silentMode) {
                                        runCatching {
                                            audioTrack?.write(pcm, 0, pcm.size)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            root.has("error") -> {
                val err = root.optJSONObject("error")
                val errMsg = err?.optString("message").orEmpty()
                val errStatus = err?.optString("status").orEmpty()
                GeminiLiveLog.log("Gemini error: $errMsg ($errStatus)")
                if (running.get() && !userStopped) {
                    val code = when {
                        errStatus.contains("RESOURCE_EXHAUSTED", ignoreCase = true) -> 429
                        errStatus.contains("UNAUTHENTICATED", ignoreCase = true) -> 401
                        errStatus.contains("PERMISSION_DENIED", ignoreCase = true) -> 403
                        else -> 400
                    }
                    if (!setupDone.get() || code == 429 || code == 401 || code == 403) {
                        setupTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                        socketGeneration.incrementAndGet()
                        runCatching { webSocket?.cancel() }
                        webSocket = null
                        handleConnectionLost(httpCode = code, closeCode = null, reason = errMsg)
                    }
                }
            }
        }
    }

    private fun startMicThread() {
        thread(name = "gemini-live-mic", isDaemon = true) {
            val minBuf = AudioRecord.getMinBufferSize(
                16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            )
            @Suppress("MissingPermission")
            val record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, 3200),
            )
            audioRecord = record
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                GeminiLiveLog.log("Mic start nahi hua. Mic permission check karo.")
                return@thread
            }
            // Hardware echo cancellation + noise suppression on top of the
            // VOICE_COMMUNICATION source and the half-duplex mic gate.
            val aec = runCatching {
                if (AcousticEchoCanceler.isAvailable()) {
                    AcousticEchoCanceler.create(record.audioSessionId)?.apply {
                        enabled = true
                    }
                } else null
            }.getOrNull()
            val ns = runCatching {
                if (NoiseSuppressor.isAvailable()) {
                    NoiseSuppressor.create(record.audioSessionId)?.apply {
                        enabled = true
                    }
                } else null
            }.getOrNull()
            // AGC: door/qareeb ki awaz ek level par. VOICE_COMMUNICATION
            // source + AEC (speaker echo reference) + NS + AGC, upar
            // software AudioCleaner background dabata hai.
            val agc = runCatching {
                if (AutomaticGainControl.isAvailable()) {
                    AutomaticGainControl.create(record.audioSessionId)?.apply {
                        enabled = true
                    }
                } else null
            }.getOrNull()
            val cleaner = GeminiLiveProtocol.AudioCleaner()
            GeminiLiveLog.log(
                "Mic saaf awaz: AEC=${if (aec != null) "on" else "n/a"} " +
                    "NS=${if (ns != null) "on" else "n/a"} " +
                    "AGC=${if (agc != null) "on" else "n/a"} " +
                    "cleaner=on gate=${if (micGate.enabled) "on" else "off"} " +
                    "(speaker awaz user nahi samjhi jayegi)",
            )
            record.startRecording()
            GeminiLiveLog.listening = true
            triggerReadyCueOnce()
            val buffer = ByteArray(1600) // 50ms of 16kHz PCM16 mono
            val silenceB64 = Base64.encodeToString(ByteArray(buffer.size), Base64.NO_WRAP)
            var wasGated = false
            // Song/media chalte hue sunna: gate sirf model ki awaz par
            // hai, song par mic kabhi band nahi. Lekin tez song mein
            // user ki awaz dab jati thi (AEC/NS + server VAD), is liye
            // user bolay to song duck (volume kam) karke suno.
            val audioManager = getSystemService(AudioManager::class.java)
            var duckRequest: AudioFocusRequest? = null
            var duckUntilMs = 0L
            var lastDuckAttemptMs = 0L
            var musicWasActive = false
            var lastMusicCheckMs = 0L
            var musicActive = false
            var loudOverMusic = 0
            val musicMicGate = GeminiLiveProtocol.MusicMicGate()
            // Gate khulne se pehle ke alfaaz: pre-roll ring.
            val musicPreRoll = ArrayDeque<ByteArray>()
            var musicGateWasOpen = false
            try {
                while (running.get()) {
                    val read = record.read(buffer, 0, buffer.size)
                    if (read <= 0) {
                        Thread.sleep(20L)
                        continue
                    }
                    // Skip the short ready beep tone so it doesn't bleed into Gemini audio.
                    if (System.currentTimeMillis() < beepSuppressUntilMs) {
                        continue
                    }
                    // Song state pehle check karo: music par cleaner bypass
                    // (warna song background ban kar user awaz daba deta tha).
                    val nowMusic = System.currentTimeMillis()
                    if (nowMusic - lastMusicCheckMs > 500) {
                        lastMusicCheckMs = nowMusic
                        musicActive = runCatching {
                            audioManager?.isMusicActive == true
                        }.getOrDefault(false)
                        if (musicActive != musicWasActive) {
                            musicWasActive = musicActive
                            GeminiLiveLog.log(
                                if (musicActive) {
                                    "Song/media chal raha hai: mic KHULA, " +
                                        "cleaner bypass, gate=" +
                                        micGate.isGated(nowMusic) +
                                        ", bolne par song duck hoga"
                                } else {
                                    "Song/media band: mic aam halat mein, " +
                                        "gate=" + micGate.isGated(nowMusic)
                                },
                            )
                        }
                    }
                    val cleaned = cleaner.process(buffer, read, musicActive = musicActive)
                    val chunkBytes = if (cleaned.size == read) cleaned else cleaned.copyOf(read)
                    if (!setupDone.get()) {
                        // Connect ke doran boli baat buffer mein, setupComplete
                        // par flush hogi — start ke alfaaz zaya nahi honge.
                        micBuffer.add(chunkBytes)
                        continue
                    }
                    val gated = micGate.isGated(System.currentTimeMillis())
                    if (gated != wasGated) {
                        wasGated = gated
                        GeminiLiveLog.log(
                            if (gated) {
                                "Mic gate band: wajah=" + micGate.gateReason(System.currentTimeMillis()) + " (barge-in on hai, song par gate nahi)"
                            } else {
                                "Mic gate: mic khul gaya, bolo (song chal raha ho tab bhi khula)"
                            },
                        )
                    }
                    // Barge-in: model boltay hue user bolay to gate khul
                    // jaye, mic band na rahe. AEC+NS echo ko dabate hain,
                    // tez awaz lagatar aye to wo user hi hai.
                    var sendChunk = !gated
                    val rawRms = GeminiLiveProtocol.pcm16Rms(buffer, read)
                    if (gated && micGate.onMicEnergyWhileGated(
                            rawRms,
                            System.currentTimeMillis(),
                        )
                    ) {
                        sendChunk = true
                        wasGated = false
                        GeminiLiveLog.log(
                            "Mic barge-in: user bol raha hai, mic khul gaya",
                        )
                        flushPlaybackAudioNow()
                    }
                    // Music VAD flood roko: gana server ko jata tha,
                    // VAD usay user samajhta, response band. User ki
                    // awaz baseline se tez ho tab hi mic khulega.
                    var musicSpeechOpen = true
                    if (musicActive && sendChunk) {
                        musicSpeechOpen = musicMicGate.shouldSend(
                            rawRms, System.currentTimeMillis(),
                        )
                        if (!musicSpeechOpen) {
                            musicGateWasOpen = false
                            musicPreRoll.addLast(chunkBytes)
                            while (musicPreRoll.size > 6) {
                                musicPreRoll.removeFirst()
                            }
                            // Silence bhejo, stream zinda, VAD saaf.
                            val sil = if (read == buffer.size) silenceB64
                            else Base64.encodeToString(ByteArray(read), Base64.NO_WRAP)
                            webSocket?.send(GeminiLiveProtocol.realtimeAudio(sil))
                            sendChunk = false
                        } else if (!musicGateWasOpen) {
                            musicGateWasOpen = true
                            GeminiLiveLog.log(
                                "Music mic khula: user awaz rms=" +
                                    rawRms.toInt() + " baseline=" +
                                    musicMicGate.baseline.toInt() +
                                    ", pre-roll " + musicPreRoll.size +
                                    " chunks, song duck hoga",
                            )
                            // Pehle alfaaz zaya na hon: pre-roll bhejo.
                            while (musicPreRoll.isNotEmpty()) {
                                webSocket?.send(
                                    GeminiLiveProtocol.realtimeAudio(
                                        Base64.encodeToString(
                                            musicPreRoll.removeFirst(),
                                            Base64.NO_WRAP,
                                        ),
                                    ),
                                )
                            }
                        }
                    }
                    // Song ducking: media chal raha ho aur mic par tez
                    // awaz aye (user bol raha hai) to transient duck
                    // focus lo, song halka ho jayega, baat saaf sunegi.
                    val nowDuck = System.currentTimeMillis()
                    if (musicActive && !gated && musicSpeechOpen) {
                        loudOverMusic++
                        if (duckRequest == null &&
                            Build.VERSION.SDK_INT >= 26 &&
                            nowDuck - lastDuckAttemptMs > 2000L
                        ) {
                            lastDuckAttemptMs = nowDuck
                            val req = AudioFocusRequest.Builder(
                                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
                            ).setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                                    .setContentType(
                                        AudioAttributes.CONTENT_TYPE_SPEECH,
                                    ).build(),
                            ).build()
                            if (audioManager?.requestAudioFocus(req) ==
                                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                            ) {
                                duckRequest = req
                                GeminiLiveLog.log(
                                    "Song duck: user bol raha hai, song " +
                                        "halka karke sun raha hun",
                                )
                            }
                            duckUntilMs = nowDuck + 4000
                        } else if (duckRequest != null) {
                            duckUntilMs = nowDuck + 4000
                        }
                    }
                    if (duckRequest != null && nowDuck > duckUntilMs) {
                        if (Build.VERSION.SDK_INT >= 26) {
                            runCatching {
                                audioManager?.abandonAudioFocusRequest(
                                    duckRequest!!,
                                )
                            }
                        }
                        duckRequest = null
                        GeminiLiveLog.log("Song duck khatam: volume wapas")
                    }
                    if (sendChunk) {
                        webSocket?.send(
                            GeminiLiveProtocol.realtimeAudio(
                                Base64.encodeToString(chunkBytes, Base64.NO_WRAP),
                            ),
                        )
                    }
                }
            } finally {
                if (duckRequest != null && Build.VERSION.SDK_INT >= 26) {
                    runCatching { audioManager?.abandonAudioFocusRequest(duckRequest!!) }
                    duckRequest = null
                }
                runCatching { aec?.release() }
                runCatching { ns?.release() }
                runCatching { agc?.release() }
                runCatching { record.stop(); record.release() }
            }
        }
    }

    /**
     * One screen thread: frame + element snapshot are captured together so the
     * annotated indices in the JPEG, the text list, and tap_element resolution
     * all describe the same snapshot.
     */
    private fun startFrameThread() {
        thread(name = "gemini-live-frames", isDaemon = true) {
            var lastSentElementHash = 0
            var lastJpegHash = 0
            var lastRawDHash = 0L
            var hasRawDHash = false
            var secureScreenNotified = false
            var lastSentMs = 0L
            var minuteStartMs = System.currentTimeMillis()
            var sentThisMinute = 0
            var skippedThisMinute = 0
            var lastSnapshotCheckMs = 0L
            var lastHandledSeq = -1L
            while (running.get()) {
                // Event-driven: accessibility window/content event aye to
                // foran snapshot, warna 300ms par check. Har 50ms poora
                // element tree scan karna slow tha.
                Thread.sleep(GeminiLiveProtocol.FRAME_POLL_MS)
                if (!setupDone.get()) continue
                // AD SITE INSTANT CUT: har poll par foreground
                // package check (tool na chal raha ho); ad/browser/Play Store
                // redirect aate hi foran back.
                if (taskActive && !confirmDialogOpen && !toolRunning.get() && !adRecoveryRunning) {
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastAdRecoveryMs > 1500) {
                        val current = currentPackage()
                        val decision = GeminiLiveProtocol.adCutDecision(
                            expectedPackage, current, taskInstruction,
                            screenTexts = if (
                                current != null && !GeminiLiveProtocol.samePackage(current, expectedPackage)
                            ) {
                                allElementTexts()
                            } else {
                                emptyList()
                            },
                            deliberateBrowser =
                                nowMs < deliberateBrowserUntilMs,
                        )
                        if (!decision.cut && current != null &&
                            GeminiLiveProtocol.isBrowserPackage(current) &&
                            !GeminiLiveProtocol.isBrowserPackage(expectedPackage)
                        ) {
                            // Mangi hui / khud kholi hui site hai:
                            // usay task app maan lo, baar baar check
                            // karke kaatne ki koshish mat karo.
                            GeminiLiveLog.log(
                                "Browser site rakhi, cut nahi: $current " +
                                    "(${decision.reason})",
                            )
                            expectedPackage = current
                        }
                        if (decision.cut) {
                            lastAdRecoveryMs = nowMs
                            adRecoveriesThisTask++
                            GeminiLiveLog.log(
                                "Ad instant cut #$adRecoveriesThisTask: " +
                                    "$current khul gaya (task app " +
                                    "$expectedPackage), wajah: " +
                                    "${decision.reason}, sirf ek back, " +
                                    "checkpoint se resume",
                            )
                            GestureController.performGlobalAction(
                                AccessibilityService.GLOBAL_ACTION_BACK,
                            )
                            webSocket?.send(
                                GeminiLiveProtocol.clientContentContext(
                                    "[" + GeminiLiveProtocol
                                        .adRecoveryMessage(
                                            current, checkpoints,
                                            adRecoveriesThisTask,
                                        ) + "]",
                                ),
                            )
                            lastScreenChangeMs = nowMs
                        }
                    }
                }
                // BROWSER AD TAB INSTANT: tool na chal raha ho to
                // host/tab badalte hi ad tab close/back + wahi button
                // retry, model ke dobara website kholne ka wait nahi.
                if (taskActive && !toolRunning.get() && !adRecoveryRunning &&
                    GeminiLiveProtocol.isBrowserPackage(currentPackage()) &&
                    adState.original?.host != null &&
                    System.currentTimeMillis() - lastBrowserNavCheckMs > 700
                ) {
                    lastBrowserNavCheckMs = System.currentTimeMillis()
                    val currentCp = currentPageCheckpoint()
                    val nav = GeminiLiveProtocol.classifyBrowserNav(
                        adState.original, currentCp, allElementTexts(),
                        deliberate = System.currentTimeMillis() <
                            deliberateBrowserUntilMs,
                    )
                    if (nav == GeminiLiveProtocol.BrowserNav.NEW_TAB_AD ||
                        nav == GeminiLiveProtocol.BrowserNav
                            .SAME_TAB_REDIRECT_AD
                    ) {
                        val msg = recoverBrowserAd(nav, currentCp)
                        if (msg != null) {
                            webSocket?.send(
                                GeminiLiveProtocol.clientContentContext(
                                    "[$msg]",
                                ),
                            )
                            lastScreenChangeMs =
                                System.currentTimeMillis()
                        }
                    }
                }
                // APNI APP SCREEN IGNORE: foreground apni package ho to
                // screen-change push/frame/element diff model ko bilkul
                // nahi (log scroll apni hi khabar ban raha tha). Task
                // app maloom ho to wahin wapas bhi jao.
                if (ownScreenSuppressed()) {
                    maybeReturnToTaskApp()
                    continue
                }
                val checkNow = System.currentTimeMillis()
                val curSeq = screenEventSeq.get()
                if (!screenEventDirty && curSeq == lastHandledSeq &&
                    !frameAfterTool && !frameExplicitCheck &&
                    checkNow - lastSnapshotCheckMs < 300
                ) {
                    continue
                }
                screenEventDirty = false
                lastHandledSeq = curSeq
                lastSnapshotCheckMs = checkNow
                val snapshot = runCatching { captureSnapshot() }.getOrNull()
                    ?: emptyList()
                var elementHash = snapshot.size
                for (el in snapshot) {
                    elementHash = elementHash * 31 + el.index
                    elementHash = elementHash * 31 + el.label.hashCode()
                    val r = el.node.rect
                    elementHash = elementHash * 31 + r.left
                    elementHash = elementHash * 31 + r.top
                    elementHash = elementHash * 31 + r.right
                    elementHash = elementHash * 31 + r.bottom
                }
                val now = System.currentTimeMillis()
                if (now - minuteStartMs >= 60000) {
                    GeminiLiveLog.log(
                        "Frames last minute: sent=$sentThisMinute " +
                            "skipped=$skippedThisMinute mode=$frameMode",
                    )
                    minuteStartMs = now
                    sentThisMinute = 0
                    skippedThisMinute = 0
                }
                val changed = elementHash != lastSentElementHash
                // SCREEN CHANGE PUSH: task active ho aur screen badli ho
                // to debounce 300ms mein diff note + compact list silent
                // context mein bhejo. Naya dialog/button model ko foran
                // pata lage, frame ka wait na kare.
                if (changed && taskActive && actionTaskActive) {
                    lastScreenChangeMs = now
                    if (GeminiLiveProtocol.shouldPushScreenChange(
                            taskActive, true, now - lastScreenPushMs,
                        )
                    ) {
                        pushScreenChange(snapshot)
                    }
                }
                val afterTool = frameAfterTool
                val explicit = frameExplicitCheck
                if (!GeminiLiveProtocol.shouldSendVisionFrame(
                        frameMode, changed, now - lastSentMs, afterTool,
                        explicit, taskActive, snapshot.size,
                        GeminiLiveProtocol.isDetailTask(taskInstruction),
                    )
                ) {
                    if (changed) { skippedThisMinute++; framesSkipped++ }
                    continue
                }
                val wsQueue = webSocket?.queueSize() ?: 0L
                if (wsQueue > 262_144L && !explicit) {
                    skippedThisMinute++; framesSkipped++
                    continue
                }
                val smallRatio = if (snapshot.isEmpty()) 0.0 else
                    snapshot.count {
                        (it.node.rect.bottom - it.node.rect.top) < 90
                    }.toDouble() / snapshot.size
                val (frameW, frameQ) = GeminiLiveProtocol.frameQuality(
                    frameMode, explicit, afterTool, changed, smallRatio,
                    GeminiLiveProtocol.isDetailTask(taskInstruction),
                    isBrowser = GeminiLiveProtocol.isBrowserPackage(
                        currentPackage(),
                    ),
                )
                val skipHash = if (!explicit && !afterTool && !changed && hasRawDHash) {
                    lastRawDHash
                } else null
                val capture = captureCleanJpeg(
                    snapshot, frameW, frameQ, skipIfSimilarTo = skipHash,
                )
                val (jpeg, rawDHash) = when (capture) {
                    is FrameCaptureResult.Black -> {
                        if (!secureScreenNotified) {
                            secureScreenNotified = true
                            GeminiLiveLog.log(
                                "FLAG_SECURE / black frame detect hui: sensitive screen frame nahi bheja ja raha",
                            )
                            webSocket?.send(
                                GeminiLiveProtocol.clientContentContext(
                                    "[FLAG_SECURE: screen black/protected hai (banking, password ya DRM). " +
                                        "Is screen par repeat/retry mat karo; agar login/OTP/payment hai to user ko hand control do.]",
                                ),
                            )
                        }
                        skippedThisMinute++; framesSkipped++
                        continue
                    }
                    is FrameCaptureResult.Unchanged, is FrameCaptureResult.Empty -> {
                        if (capture is FrameCaptureResult.Unchanged) {
                            lastSentElementHash = elementHash
                            lastSentMs = now
                        }
                        skippedThisMinute++; framesSkipped++
                        continue
                    }
                    is FrameCaptureResult.Encoded -> capture.jpeg to capture.dHash
                }
                secureScreenNotified = false
                val jpegHash = jpeg.contentHashCode()
                if (jpegHash == lastJpegHash && !explicit) {
                    // Identical frame: skip upload, but remember elements seen.
                    lastSentElementHash = elementHash
                    lastRawDHash = rawDHash
                    hasRawDHash = true
                    skippedThisMinute++; framesSkipped++
                    continue
                }
                if (afterTool) frameAfterTool = false
                if (explicit) frameExplicitCheck = false
                lastSentElementHash = elementHash
                lastRawDHash = rawDHash
                hasRawDHash = true
                lastJpegHash = jpegHash
                lastSentMs = now
                lastFrameBytes = jpeg.size
                framesSent++; sentThisMinute++
                lastSentSnapshot = snapshot.associate {
                    it.index to (it.label to it.intRect())
                }
                lastKnownSummaries = summaries(snapshot)
                webSocket?.send(
                    GeminiLiveProtocol.realtimeVideo(
                        Base64.encodeToString(jpeg, Base64.NO_WRAP),
                    ),
                )
                if (changed && taskActive) {
                    GeminiLiveProtocol.sparseTreeVisionNote(snapshot.size)?.let { note ->
                        webSocket?.send(GeminiLiveProtocol.clientContentContext("[$note]"))
                    }
                }
                // NO element-list send here: lists as realtime text triggered a
                // fresh model greeting on every screen change. The annotated
                // frame carries the indices; the text list goes out silently
                // at setup, after tools, and in watchdog nudges.
            }
        }
    }

    /**
     * Task continuation watchdog: if a task is active but the model produced
     * no tool call and no audio for the threshold, it went idle mid-task
     * (turn ended after a tool; silent context cannot wake it). Send a real
     * continuation turn with recap + fresh elements. Max 6 nudges, backoff,
     * reset on any tool call; never while user/model speaking or confirm open.
     */
    private fun startWatchdogThread() {
        thread(name = "gemini-live-watchdog", isDaemon = true) {
            while (running.get()) {
                Thread.sleep(GeminiLiveProtocol.WATCHDOG_POLL_MS)
                if (!setupDone.get() || userStopped) continue
                val now = System.currentTimeMillis()
                // Screen change ke baad model ko 800ms do, phir jagao:
                // naya option aya aur model chup hai to wait nahi.
                val changedAfterActivity =
                    lastScreenChangeMs > lastActivityMs
                val idleMs = if (changedAfterActivity) {
                    now - lastScreenChangeMs
                } else {
                    now - lastActivityMs
                }
                val userSpeaking = now - lastUserSpeechMs < 1500
                val modelSpeaking = now < modelSpeakingUntilMs
                if (toolRunning.get() || awaitingUserAnswer) continue
                // Done ho chuka aur user ne us ke baad kuch nahi bola:
                // watchdog kabhi na jagaye (music chal raha ho tab bhi).
                if (taskCompletedAtMs > lastUserSpeechMs) continue
                if (taskActive &&
                    GeminiLiveProtocol.isPlayTask(taskInstruction) &&
                    taskMediaStarted &&
                    !modelSpeaking && !userSpeaking &&
                    idleMs >= 2500L &&
                    mediaPlayingState().first
                ) {
                    GeminiLiveLog.log(
                        "Watchdog: play task verified playing, auto-finalize taake speech repeat na ho",
                    )
                    taskCompletedAtMs = now
                    setTaskActive(false)
                    actionTaskActive = false
                    nudgesUsed = GeminiLiveProtocol.MAX_NUDGES_PER_TASK
                    continue
                }
                if (ownScreenSuppressed()) {
                    maybeReturnToTaskApp()
                    continue
                }
                if (!GeminiLiveProtocol.shouldNudge(
                        taskActive, idleMs, nudgesUsed, lastToolWasOpenApp,
                        userSpeaking, modelSpeaking, confirmDialogOpen,
                        changedAfterActivity,
                        actionTask = actionTaskActive,
                    )
                ) continue
                // Play hukum + results samne + model atka:
                // deterministic play khud, nudge ka wait nahi.
                if (GeminiLiveProtocol.isPlayCommand(
                        taskInstruction,
                    ) && !toolRunning.get() &&
                    currentPackage()?.lowercase()
                        ?.contains("youtube") == true &&
                    playSearchDoneForTask !=
                        taskInstruction.lowercase()
                ) {
                    // Serena Safari wala rukna: open_app ke baad
                    // model search hi na kare to code khud search
                    // icon + query submit + play karega.
                    if (toolRunning.compareAndSet(false, true)) {
                        try {
                            val r = deterministicPlaySearchStart()
                            GeminiLiveLog.log(
                                "Watchdog deterministic play search: $r",
                            )
                            if (r.contains("PLAY HO GAYA")) {
                                lastActivityMs =
                                    System.currentTimeMillis()
                                continue
                            }
                        } finally {
                            toolRunning.set(false)
                        }
                    }
                }
                if (GeminiLiveProtocol.isPlayCommand(
                        taskInstruction,
                    ) && !toolRunning.get() &&
                    playSearchDoneForTask ==
                        taskInstruction.lowercase()
                ) {
                    val snap0 = runCatching {
                        captureSnapshotFresh()
                    }.getOrDefault(emptyList())
                    val cand0 = GeminiLiveProtocol.pickPlayResult(
                        summaries(snap0),
                        GeminiLiveProtocol.playQuery(
                            taskInstruction,
                        ),
                    )
                    if (cand0 != null && toolRunning.compareAndSet(false, true)) {
                        try {
                            val r = deterministicPlayAfterSearch("")
                            GeminiLiveLog.log(
                                "Watchdog deterministic play: $r",
                            )
                            if (r.contains("PLAY HO GAYA")) {
                                lastActivityMs =
                                    System.currentTimeMillis()
                                continue
                            }
                        } finally {
                            toolRunning.set(false)
                        }
                    }
                }
                nudgesUsed++
                lastActivityMs = now
                val snap = runCatching { captureSnapshot() }
                    .getOrDefault(emptyList())
                if (snap.isNotEmpty()) lastKnownSummaries = summaries(snap)
                val elements = runCatching {
                    elementListText(snap)
                }.getOrDefault("")
                GeminiLiveLog.log(
                    "Watchdog: model ${idleMs}ms se ruka hua tha, " +
                        "continuation nudge $nudgesUsed/" +
                        "${GeminiLiveProtocol.MAX_NUDGES_PER_TASK} bhej raha hun",
                )
                // Play task search par atka ho to best result ka
                // number khud batao, model andaza na lagaye.
                val playNote = if (
                    GeminiLiveProtocol.isPlayTask(taskInstruction) &&
                    playSearchDoneForTask ==
                        taskInstruction.lowercase()
                ) {
                    GeminiLiveProtocol.pickPlayResult(
                        summaries(snap),
                        GeminiLiveProtocol.playQuery(taskInstruction),
                    )?.let { cand ->
                        GeminiLiveLog.log(
                            "Watchdog play candidate: index=" +
                                "${cand.index} '${cand.label}'")
                        "\nPLAY ABHI KARO: search results mein best " +
                            "result index ${cand.index} hai " +
                            "('${cand.label}'), ad nahi hai. Usi ko " +
                            "tap_element(expect='play') karo, phir " +
                            "playing verify karke done. Search par " +
                            "rukna mana hai."
                    } ?: ""
                } else ""
                val recNote = if (elements.contains("[AI RECOMMEND]")) {
                    ""
                } else {
                    buildRecommendationNote(summaries(snap))?.let { "\n$it" } ?: ""
                }
                webSocket?.send(
                    GeminiLiveProtocol.clientContentTurn(
                        GeminiLiveProtocol.continuationMessage(
                            taskInstruction, stepsDone.toList(), elements,
                            checkpoints,
                        ) + playNote + recNote,
                    ),
                )
                frameExplicitCheck = true
            }
        }
    }

    private sealed class FrameCaptureResult {
        object Empty : FrameCaptureResult()
        object Unchanged : FrameCaptureResult()
        object Black : FrameCaptureResult()
        data class Encoded(val jpeg: ByteArray, val dHash: Long) : FrameCaptureResult()
    }

    /** Fast 9x8 luma sampling on raw bitmap: returns (dHash64, isPitchBlack). */
    private fun computeDHashAndBlack(bitmap: Bitmap): Pair<Long, Boolean> {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return 0L to true
        var maxLuma = 0
        val grid = IntArray(9 * 8)
        for (y in 0 until 8) {
            val py = ((y + 0.5) * h / 8.0).toInt().coerceIn(0, h - 1)
            for (x in 0 until 9) {
                val px = ((x + 0.5) * w / 9.0).toInt().coerceIn(0, w - 1)
                val c = bitmap.getPixel(px, py)
                val luma = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
                if (luma > maxLuma) maxLuma = luma
                grid[y * 9 + x] = luma
            }
        }
        if (maxLuma <= 4) {
            // Confirm not just dark margins: sample center cross before flagging FLAG_SECURE.
            val cx = w / 2
            val cy = h / 2
            val probes = intArrayOf(
                bitmap.getPixel(cx, cy),
                bitmap.getPixel(cx, (h * 0.25).toInt().coerceIn(0, h - 1)),
                bitmap.getPixel(cx, (h * 0.75).toInt().coerceIn(0, h - 1)),
                bitmap.getPixel((w * 0.25).toInt().coerceIn(0, w - 1), cy),
                bitmap.getPixel((w * 0.75).toInt().coerceIn(0, w - 1), cy),
            )
            val centerMax = probes.maxOf { c ->
                (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
            }
            if (centerMax <= 4) return 0L to true
        }
        var hash = 0L
        var bit = 0
        for (y in 0 until 8) {
            val rowOffset = y * 9
            for (x in 0 until 8) {
                if (grid[rowOffset + x] > grid[rowOffset + x + 1]) {
                    hash = hash or (1L shl bit)
                }
                bit++
            }
        }
        return hash to false
    }

    private fun captureVisualDHash(): Long? {
        val bmp = captureFrameBitmap() ?: return null
        return try {
            val (hash, isBlack) = computeDHashAndBlack(bmp)
            if (isBlack) null else hash
        } finally {
            bmp.recycle()
        }
    }

    private fun captureCleanJpeg(
        snapshot: List<SnapshotElement>,
        targetWidth: Int = 512,
        quality: Int = 40,
        skipIfSimilarTo: Long? = null,
        maxHammingDelta: Int = 2,
    ): FrameCaptureResult {
        val bitmap = captureFrameBitmap() ?: return FrameCaptureResult.Empty
        var scaled: Bitmap? = null
        try {
            val (dHash, isBlack) = computeDHashAndBlack(bitmap)
            if (isBlack) return FrameCaptureResult.Black
            if (skipIfSimilarTo != null &&
                java.lang.Long.bitCount(dHash xor skipIfSimilarTo) <= maxHammingDelta
            ) {
                return FrameCaptureResult.Unchanged
            }
            // New renderer: clean frame, no numbered marks. Semantic
            // list carries targets; vision only reads the real screen.
            val outBitmap = if (bitmap.width > targetWidth) {
                val h = (targetWidth.toFloat() * bitmap.height / bitmap.width)
                    .toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bitmap, targetWidth, h, true)
                    .also { scaled = it }
            } else bitmap
            val out = ByteArrayOutputStream()
            if (!outBitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                return FrameCaptureResult.Empty
            }
            return FrameCaptureResult.Encoded(out.toByteArray(), dHash)
        } catch (e: Exception) {
            return FrameCaptureResult.Empty
        } finally {
            scaled?.recycle()
            bitmap.recycle()
        }
    }

    private fun captureFrameBitmap(): Bitmap? = synchronized(frameLock) {
        val image = runCatching { imageReader?.acquireLatestImage() }.getOrNull()
            ?: return null
        var bitmap: Bitmap? = null
        var cropped: Bitmap? = null
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width
            bitmap = Bitmap.createBitmap(
                image.width + rowPadding / pixelStride, image.height,
                Bitmap.Config.ARGB_8888,
            )
            bitmap.copyPixelsFromBuffer(buffer)
            if (rowPadding == 0) {
                val out = bitmap
                bitmap = null
                return out
            }
            cropped = Bitmap.createBitmap(bitmap, 0, 0, image.width, image.height)
            // Mutable copy so Canvas annotation works on it.
            return cropped.copy(Bitmap.Config.ARGB_8888, true)
        } catch (_: Exception) {
            return null
        } finally {
            cropped?.recycle()
            bitmap?.recycle()
            image.close()
        }
    }

    private var lastElementList = ""

    /** One interactive element from a snapshot, index = Portal overlay index. */
    private class SnapshotElement(
        val index: Int,
        val label: String,
        val node: ElementNode,
    ) {
        fun intRect() = GeminiLiveProtocol.IntRect(
            node.rect.left, node.rect.top, node.rect.right, node.rect.bottom,
        )
    }

    private class SnapshotCache(
        val elements: List<SnapshotElement>,
        val capturedAtMs: Long,
        val seq: Long,
    )

    @Volatile private var snapshotState = SnapshotCache(emptyList(), 0L, -1L)

    /**
     * Flatten the element tree (getVisibleElements returns ROOTS only; indices are
     * assigned to every node) and keep interactive elements. This was the tap bug:
     * the model saw overlay numbers that the old root-only lookup never found.
     */
    private fun captureSnapshot(): List<SnapshotElement> {
        val now = System.currentTimeMillis()
        val seq = screenEventSeq.get()
        val cached = snapshotState
        if (!screenEventDirty && cached.seq == seq && cached.elements.isNotEmpty() &&
            now - cached.capturedAtMs < 120
        ) {
            return cached.elements
        }
        val fresh = captureSnapshotFresh()
        snapshotState = SnapshotCache(fresh, now, seq)
        snapshotCache = fresh
        snapshotCacheAtMs = now
        return fresh
    }

    private fun captureSnapshotFresh(): List<SnapshotElement> {
        val roots = MobilerunAccessibilityService.getInstance()?.getVisibleElements()
            ?: return emptyList()
        val flat = mutableListOf<ElementNode>()
        val visited = Collections.newSetFromMap(IdentityHashMap<ElementNode, Boolean>())
        fun collect(node: ElementNode) {
            if (!visited.add(node)) return
            flat.add(node)
            node.children.forEach { collect(it) }
        }
        roots.forEach { collect(it) }
        val suppressOwn = ownScreenSuppressed()
        return flat
            .filter {
                // Apni app ke elements (log screen samait) snapshot mein
                // kabhi nahi, warna wahi model ko naya option lagtay hain.
                (!suppressOwn ||
                    !GeminiLiveProtocol.samePackage(
                        it.nodeInfo.packageName?.toString(), packageName,
                    )) &&
                    it.overlayIndex > 0 && (isInteractive(it) ||
                    isSliderNode(it) || isWebActionLabelled(it) ||
                    isCameraFlipLabelled(it) || isWebSignalLabelled(it) ||
                    isVideoResultLabelled(it))
            }
            .sortedBy { it.overlayIndex }
            .map { SnapshotElement(it.overlayIndex, elementLabel(it), it) }
    }

    /** Moto camera flip icon aksar khud clickable nahi, parent hota hai. */
    private fun isCameraFlipLabelled(el: ElementNode): Boolean {
        val hay = (el.text + " " +
            (el.nodeInfo.contentDescription?.toString() ?: "") + " " +
            (el.nodeInfo.viewIdResourceName ?: "")).lowercase()
        val r = el.rect
        return listOf(
            "flip", "switch camera", "front camera", "back camera",
            "selfie", "switch_camera", "camera_switch", "front_back",
        ).any { hay.contains(it) } && r.width() in 20..360 &&
            r.height() in 20..360
    }

    /**
     * Loading spinner / captcha aksar clickable nahi hote, phir bhi
     * snapshot mein chahiye warna model ko pata hi nahi chalta page
     * load ho raha hai ya captcha aya hai.
     */
    private fun isWebSignalLabelled(el: ElementNode): Boolean {
        val hay = (el.text + " " +
            (el.nodeInfo.contentDescription?.toString() ?: "") + " " +
            (el.nodeInfo.viewIdResourceName ?: "") + " " +
            el.className).lowercase()
        val r = el.rect
        if (r.width() !in 10..screenW || r.height() !in 10..600) {
            return false
        }
        return listOf(
            "progressbar", "captcha", "recaptcha", "hcaptcha",
            "turnstile", "not a robot", "verify you are human",
            "loading", "please wait",
        ).any { hay.contains(it) }
    }

    /** YouTube result title aksar clickable nahi hota, parent cell
     *  hota hai. Title node snapshot mein na ho to deterministic
     *  play ko result milta hi nahi aur list mein atak jata hai. */
    private fun isVideoResultLabelled(el: ElementNode): Boolean {
        val pkg = el.nodeInfo.packageName?.toString()?.lowercase()
            ?: return false
        if (!pkg.contains("youtube")) return false
        if (el.nodeInfo.isEditable || el.nodeInfo.isScrollable) {
            return false
        }
        val r = el.rect
        if (r.width() < 280 || r.height() !in 36..520) return false
        val label = elementLabel(el).trim()
        if (label.length < 8) return false
        val low = label.lowercase()
        return listOf(
            "search", "home", "shorts", "subscriptions", "library",
            "history", "settings", "sign in",
        ).none { low == it }
    }

    private fun isInteractive(el: ElementNode): Boolean {
        val n = el.nodeInfo
        if (n.isClickable || n.isLongClickable || n.isCheckable ||
            n.isEditable || n.isScrollable
        ) return true
        val r = el.rect
        val screenArea = screenW.toLong() * screenH.toLong()
        val area = r.width().toLong() * r.height().toLong()
        if (r.width() < 22 || r.height() < 22 ||
            (screenArea > 0L && area >= (screenArea * 9L) / 10L)
        ) return false
        if (n.actionList.any {
                it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK.id
            }
        ) return true
        if (GeminiLiveProtocol.isBrowserPackage(n.packageName?.toString())) {
            val role = n.extras
                ?.getCharSequence("AccessibilityNodeInfo.roleDescription")
                ?.toString()?.trim()?.lowercase().orEmpty()
            if (role == "button" || role == "link" || role == "tab" ||
                role == "menuitem" || role == "menu item" ||
                role == "switch" || role == "checkbox" ||
                role == "radio" || role == "radio button"
            ) return true
            if (n.isFocusable &&
                r.width() < (screenW * 0.92).toInt() &&
                r.height() in 22..260
            ) {
                val lbl = elementLabel(el).lowercase()
                val shortCls = el.className.substringAfterLast('.').lowercase()
                if (lbl.isNotEmpty() && lbl != shortCls) return true
            }
        }
        return false
    }

    /**
     * Website div button (1.2.5): clickable mark nahi hota lekin
     * label action/format pill wala aur size button jaisa hai. Sirf
     * browser mein, warna har app ki heading list mein bhar jayegi.
     * Tap is par coordinate gesture se hoga (performTap).
     */
    private fun isWebActionLabelled(el: ElementNode): Boolean {
        if (!GeminiLiveProtocol.isBrowserPackage(
                el.nodeInfo.packageName?.toString(),
            )
        ) return false
        val n = el.nodeInfo
        if (n.isEditable || n.isScrollable) return false
        val r = el.rect
        if (r.width() !in 22..(screenW * 0.98).toInt() ||
            r.height() !in 20..300
        ) return false
        val label = elementLabel(el)
        if (GeminiLiveProtocol.isWebActionLabel(label, el.className)) return true
        return when (label.trim().lowercase()) {
            "mp3", "mp4", "360p", "480p", "720p", "1080p", "hd", "4k",
            "get", "paste", "convert", "save", "skip", "close",
            "accept", "agree", "allow", "ok",
            -> true
            else -> false
        }
    }

    /**
     * Bara pill slider (Display brightness) aksar clickable nahi
     * hota, sirf rangeInfo/ACTION_SET_PROGRESS hota hai; pehle ye
     * snapshot se bahar gir jata tha, model ko dikhta hi nahi tha.
     */
    private fun isSliderNode(el: ElementNode): Boolean {
        val n = el.nodeInfo
        val cls = el.className.substringAfterLast('.').lowercase()
        val hay = (el.text + " " +
            (n.contentDescription?.toString() ?: "") + " " +
            (n.viewIdResourceName ?: "")).lowercase()
        val r = el.rect
        if (r.width() < 80 || r.height() < 16) return false
        val isPlainText = cls == "textview"
        return n.rangeInfo != null || cls.contains("seekbar") ||
            cls.contains("slider") || (!isPlainText && hay.contains("slider")) ||
            n.actionList.any {
                it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id
            }
    }

    private fun rangePercentOf(el: ElementNode): Int? {
        val ri = el.nodeInfo.rangeInfo ?: return null
        return GeminiLiveProtocol.rangePercent(ri.min, ri.max, ri.current)
    }

    /** Own text (preferring contentDescription when text is empty or just a symbol like +/×/⋮), hintText, child text, tooltip/paneTitle, ya readable viewId. */
    private fun elementLabel(el: ElementNode): String {
        val own = el.text.trim()
        val desc = el.nodeInfo.contentDescription?.toString()?.trim().orEmpty()
        val classShort = el.className.substringAfterLast('.')
        if (own.length <= 2 && own.none { it.isLetterOrDigit() } &&
            desc.isNotEmpty() && desc != classShort
        ) {
            return desc
        }
        if (own.isNotEmpty() && own != classShort) return own
        if (desc.isNotEmpty() && desc != classShort) return desc
        val hint = el.nodeInfo.hintText?.toString()?.trim()
        if (!hint.isNullOrEmpty() && hint != classShort) return hint
        val queue = ArrayDeque(el.children)
        while (queue.isNotEmpty()) {
            val child = queue.removeFirst()
            val t = child.text.trim()
            if (t.isNotEmpty() && t != child.className.substringAfterLast('.')) return t
            queue.addAll(child.children)
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            val extraLabel = el.nodeInfo.tooltipText?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() && it != classShort }
                ?: el.nodeInfo.paneTitle?.toString()?.trim()
                    ?.takeIf { it.isNotEmpty() && it != classShort }
            if (extraLabel != null) return extraLabel
        }
        val rawRes = el.nodeInfo.viewIdResourceName
            ?.substringAfterLast('/')
            ?.replace('_', ' ')
            ?.replace('-', ' ')
            ?.trim()
        if (!rawRes.isNullOrEmpty() && rawRes.length >= 3) {
            val low = rawRes.lowercase()
            if (low != "icon" && low != "image" && low != "container" &&
                low != "root" && low != "content" && low != "text" &&
                low != "view" && low != "button" && low != "label" &&
                low != "layout" && low != "frame"
            ) {
                return rawRes
            }
        }
        return own.ifEmpty { classShort }
    }

    private fun summaries(
        snapshot: List<SnapshotElement>,
    ): List<GeminiLiveProtocol.ElementSummary> = snapshot.map {
        GeminiLiveProtocol.ElementSummary(
            index = it.index,
            label = it.label,
            className = it.node.className,
            editable = it.node.nodeInfo.isEditable,
            scrollable = it.node.nodeInfo.isScrollable,
            viewId = it.node.nodeInfo.viewIdResourceName,
            rect = it.intRect(),
            clickable = it.node.nodeInfo.isClickable ||
                it.node.nodeInfo.actionList.any { a ->
                    a.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK.id
                },
            hint = it.node.nodeInfo.hintText?.toString(),
            inputType = it.node.nodeInfo.inputType,
            checkable = it.node.nodeInfo.isCheckable,
            checked = it.node.nodeInfo.isChecked,
            rangePercent = rangePercentOf(it.node),
            webAction = isWebActionLabelled(it.node),
            enabled = it.node.nodeInfo.isEnabled,
            selected = it.node.nodeInfo.isSelected,
            packageName = it.node.nodeInfo.packageName?.toString(),
        )
    }

    private fun isSoftKeyboardOpen(): Boolean {
        return try {
        val ws = MobilerunAccessibilityService.getInstance()?.windows ?: return false
        val open = ws.any {
            it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD
        }
        ws.forEach { runCatching { it.recycle() } }
        open
        } catch (_: Exception) {
            false
        }
    }

    /** Khulay keyboard ka top edge; scroll is se neeche kabhi nahi. */
    private fun keyboardTop(): Int? {
        return try {
            val ws = MobilerunAccessibilityService.getInstance()
                ?.windows ?: return null
            var top: Int? = null
            ws.forEach { w ->
                if (w.type ==
                    android.view.accessibility.AccessibilityWindowInfo
                        .TYPE_INPUT_METHOD
                ) {
                    val r = Rect()
                    w.getBoundsInScreen(r)
                    if (!r.isEmpty && r.top in 1 until screenH) {
                        top = minOf(top ?: r.top, r.top)
                    }
                }
                runCatching { w.recycle() }
            }
            top
        } catch (_: Exception) {
            null
        }
    }

    private fun buildRecommendationNote(
        sums: List<GeminiLiveProtocol.ElementSummary>,
    ): String? = GeminiLiveProtocol.recommendNextActions(
        instruction = taskInstruction.ifBlank { lastUserInstruction },
        packageName = currentPackage(),
        elements = sums,
        screenTexts = sums.map { it.label },
        checkpoints = checkpoints,
        consecutiveFailures = consecutiveToolFailures,
        keyboardOpen = isSoftKeyboardOpen(),
        siteFailures = adState.failuresOnSite,
    )

    private fun elementListText(snapshot: List<SnapshotElement>): String {
        val sums = summaries(snapshot)
        val base = GeminiLiveProtocol.formatElements(
            sums,
            maxItems = GeminiLiveProtocol.elementListCap(
                GeminiLiveProtocol.isBrowserPackage(currentPackage()),
                compact = false,
            ),
            screenW = screenW, screenH = screenH,
        )
        val formLabelHint = run {
            val unlabeled = sums.filter {
                it.editable && SemanticScreenEngine.isGenericInputLabel(it.label) &&
                    SemanticScreenEngine.isGenericInputLabel(it.hint)
            }
            if (unlabeled.isEmpty()) {
                null
            } else {
                val all = allNodesForFormLabels()
                val mapped = unlabeled.mapNotNull { f ->
                    val lbl = SemanticScreenEngine.nearbyLabelFor(f, all)
                    if (lbl.isNotBlank()) "${f.index}->'$lbl'" else null
                }
                if (mapped.isNotEmpty()) {
                    "[FORM LABELS] ${mapped.joinToString(", ")} (batch fill: fill_form)"
                } else {
                    null
                }
            }
        }
        val rec = buildRecommendationNote(sums)
        return listOfNotNull(base, formLabelHint, rec).joinToString("\n")
    }

    private fun compactListText(
        sums: List<GeminiLiveProtocol.ElementSummary>,
    ): String = GeminiLiveProtocol.formatElements(
        sums,
        maxItems = GeminiLiveProtocol.elementListCap(
            GeminiLiveProtocol.isBrowserPackage(currentPackage()),
            compact = true,
        ),
        screenW = screenW, screenH = screenH,
    )

    /**
     * Tool ke baad fresh screen: diff note + compact list result ke sath.
     * Dialog animation ke baad aye to screen-change push usay pakrega.
     */
    private fun appendFreshScreen(result: String): String {
        if (ownScreenSuppressed()) {
            maybeReturnToTaskApp()
            return result + "\nAPNI APP SAMNE HAI: ye task ki screen " +
                "nahi hai, is ke buttons tap mat karo aur done mat " +
                "bolo. Task wali app par wapas ja kar adhoora kaam " +
                "continue karo."
        }
        val snapshot = runCatching { captureSnapshotFresh() }
            .getOrDefault(emptyList())
        if (snapshot.isEmpty()) return result
        snapshotState = SnapshotCache(snapshot, System.currentTimeMillis(), screenEventSeq.get())
        val sums = summaries(snapshot)
        val prevSums = lastKnownSummaries
        val diff = GeminiLiveProtocol.diffElements(
            prevSums, sums, screenW, screenH,
        )
        val note = GeminiLiveProtocol.screenChangeNote(diff, screenW, screenH)
        if (note != null) {
            GeminiLiveLog.log(
                "Screen change (tool ke baad): " +
                    note.replace("\n", " | ").take(220),
            )
            lastScreenChangeMs = System.currentTimeMillis()
        }
        val delta = SemanticScreenEngine.delta(prevSums, sums)
        val fullList = SemanticScreenEngine.needsFullList(
            prevSums, sums, delta,
        )
        GeminiLiveLog.log(
            "Semantic delta: +${delta.added.size} -${delta.removed.size} " +
                "~${delta.changed.size} moved=${delta.moved.size} " +
                "same=${delta.unchangedCount} full=$fullList",
        )
        lastKnownSummaries = sums
        lastSentSnapshot = snapshot.associate {
            it.index to (it.label to it.intRect())
        }
        lastElementList = elementListText(snapshot)
        frameAfterTool = true
        val hint = GeminiLiveProtocol.samneSahiOptionHint(
            taskInstruction, checkpoints, sums,
            sums.map { it.label },
        )
        if (hint != null) {
            GeminiLiveLog.log("Samne sahi option: $hint")
        }
        // Per-site checklist har tool result ke sath (1.2.4).
        var siteNote: String? = null
        if (GeminiLiveProtocol.isBrowserPackage(currentPackage())) {
            val page = GeminiLiveProtocol.detectPageCheckpoint(
                currentPackage(), sums, sums.map { it.label },
            )
            val host = page.host
            if (host != null) {
                if (GeminiLiveProtocol.pickReadyDownloadButton(
                        sums, sums.map { it.label },
                        afterPreparing = true,
                    ) != null
                ) {
                    siteWorkflows = GeminiLiveProtocol.recordSiteStep(
                        siteWorkflows, host,
                        GeminiLiveProtocol.SiteStep.RESULT,
                    )
                }
                siteNote = GeminiLiveProtocol.siteChecklistText(
                    host, siteWorkflows[host], taskLink.isNotBlank(),
                )
                if (siteNote != null) {
                    GeminiLiveLog.log("Site checklist: $siteNote")
                }
            }
        }
        val recNote = buildRecommendationNote(sums)
        val sparseNote = GeminiLiveProtocol.sparseTreeVisionNote(snapshot.size)
        val withNotes = listOfNotNull(
            result, hint, siteNote, recNote, sparseNote,
        ).joinToString("\n")
        return GeminiLiveProtocol.toolResultWithScreen(
            withNotes,
            if (fullList) note else null,
            if (fullList) {
                compactListText(sums)
            } else {
                SemanticScreenEngine.formatDelta(delta)
            },
        )
    }

    /** Task-active screen change: silent diff push, debounce caller par. */
    private fun pushScreenChange(snapshot: List<SnapshotElement>) {
        if (!running.get() || userStopped || !setupDone.get()) return
        val sums = summaries(snapshot)
        val prevSums = lastKnownSummaries
        val diff = GeminiLiveProtocol.diffElements(
            prevSums, sums, screenW, screenH,
        )
        val note = GeminiLiveProtocol.screenChangeNote(diff, screenW, screenH)
        val delta = SemanticScreenEngine.delta(prevSums, sums)
        val fullList = SemanticScreenEngine.needsFullList(
            prevSums, sums, delta,
        )
        lastKnownSummaries = sums
        lastScreenPushMs = System.currentTimeMillis()
        if (note == null && delta.isEmpty) return
        lastSentSnapshot = snapshot.associate {
            it.index to (it.label to it.intRect())
        }
        GeminiLiveLog.log(
            "Screen change push: " +
                (note ?: "delta").replace("\n", " | ").take(220) +
                " delta=+${delta.added.size}/-${delta.removed.size}" +
                "/~${delta.changed.size} full=$fullList",
        )
        val recSuffix = buildRecommendationNote(sums)?.let { "\n$it" } ?: ""
        val screenText = if (fullList) {
            compactListText(sums)
        } else {
            SemanticScreenEngine.formatDelta(delta)
        }
        webSocket?.send(
            GeminiLiveProtocol.clientContentContext(
                "[screen change - task jari hai, jawab narrate mat karo, " +
                    "naya option agla step hai to foran wahi tap karo]\n" +
                    listOfNotNull(note, screenText).joinToString("\n") +
                    recSuffix,
            ),
        )
    }

    private fun sendElementList(
        snapshot: List<SnapshotElement>,
        trigger: GeminiLiveProtocol.ElementUpdateTrigger,
        force: Boolean,
    ) {
        if (!setupDone.get()) return
        if (ownScreenSuppressed()) return
        if (!GeminiLiveProtocol.shouldSendElementUpdate(trigger, taskActive)) {
            return
        }
        val text = elementListText(snapshot)
        if (!force && text == lastElementList) return
        lastElementList = text
        lastKnownSummaries = summaries(snapshot)
        lastSentSnapshot = snapshot.associate { it.index to (it.label to it.intRect()) }
        // clientContent turnComplete=false: context only, no model turn, so
        // the model does not speak a greeting for every screen update.
        webSocket?.send(
            GeminiLiveProtocol.clientContentContext(
                "[screen elements - sirf maloomat hai, is par jawab mat do]\n$text",
            ),
        )
    }

    private fun sendElementList(
        trigger: GeminiLiveProtocol.ElementUpdateTrigger,
        force: Boolean,
    ) {
        val snapshot = runCatching { captureSnapshot() }.getOrNull() ?: return
        sendElementList(snapshot, trigger, force)
    }

    private val bareClockTextRx = Regex("^\\d{1,2}:\\d{2}(?::\\d{2})?$")

    /** Lightweight numeric hash of screen state (including visible status text) to verify a tap changed the screen. */
    private fun screenHash(): Int {
        val service = MobilerunAccessibilityService.getInstance()
        val pkg = runCatching {
            service?.getPhoneState()?.packageName
        }.getOrNull().orEmpty()
        val roots = runCatching { service?.getVisibleElements() }.getOrNull().orEmpty()
        val suppressOwn = ownScreenSuppressed()
        val visited = Collections.newSetFromMap(IdentityHashMap<ElementNode, Boolean>())
        var h = pkg.hashCode()
        var textCount = 0
        fun walk(el: ElementNode) {
            if (!visited.add(el)) return
            if (suppressOwn && GeminiLiveProtocol.samePackage(
                    el.nodeInfo.packageName?.toString(), packageName,
                )
            ) {
                return
            }
            if (el.overlayIndex > 0 && (isInteractive(el) ||
                    isSliderNode(el) || isWebActionLabelled(el) ||
                    isCameraFlipLabelled(el) || isWebSignalLabelled(el) ||
                    isVideoResultLabelled(el))
            ) {
                h = h * 31 + el.overlayIndex
                h = h * 31 + elementLabel(el).hashCode()
                val r = el.rect
                h = h * 31 + r.left
                h = h * 31 + r.top
                h = h * 31 + r.right
                h = h * 31 + r.bottom
            } else if (textCount < 80) {
                val txt = el.text.trim()
                if (txt.isNotEmpty() && !bareClockTextRx.matches(txt)) {
                    h = h * 31 + txt.hashCode()
                    textCount++
                }
            }
            el.children.forEach { walk(it) }
        }
        roots.forEach { walk(it) }
        return h
    }

    // ---- Tools ----

    /**
     * Type/paste/search se pehle foreground verify: matluba app
     * samne na ho to pehle wahan jao. Random search bar (battery/
     * settings) mein paste kabhi nahi. Null = aage barho.
     */
    private fun foregroundGuard(toolName: String): String? {
        if (toolName !in setOf(
                "type_text", "paste", "fill_form", "press_enter", "ime_action",
                "tap_send", "select_option", "find_on_page",
            )
        ) return null
        if (!taskActive) return null
        val expected = expectedPackage ?: return null
        val current = currentPackage() ?: return null
        if (GeminiLiveProtocol.samePackage(current, expected) ||
            GeminiLiveProtocol.samePackage(current, packageName)
        ) return null
        // Picker/share/permission system screens jaiz hain.
        if (current in setOf(
                "com.android.documentsui",
                "com.google.android.documentsui",
                "com.android.intentresolver",
                "com.google.android.photopicker",
                "android", "com.android.permissioncontroller",
                "com.google.android.permissioncontroller",
            )
        ) return null
        GeminiLiveLog.log(
            "Foreground guard: $toolName roka, samne $current hai " +
                "matluba $expected nahi. Sahi app par wapas ja raha hun",
        )
        val intent = packageManager.getLaunchIntentForPackage(expected)
        if (intent != null) {
            intent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION,
            )
            runCatching { startActivity(intent) }
            val deadline = System.currentTimeMillis() + 2000
            while (System.currentTimeMillis() < deadline && !isTaskCancelled()) {
                if (GeminiLiveProtocol.samePackage(currentPackage(), expected)) break
                sleepCancellable(50)
            }
        }
        return if (GeminiLiveProtocol.samePackage(currentPackage(), expected)) {
            null
        } else {
            "GALAT APP SAMNE HAI: samne $current hai, matluba app " +
                "$expected nahi. $toolName nahi kiya, random search " +
                "bar mein type/paste kabhi mat karo. Pehle open_app " +
                "se sahi app kholo, poori screen parho, phir kaam karo."
        }
    }


    /** Media asal chal raha hai: playback configs (USAGE_MEDIA) + isMusicActive + Pause icon. */
    private fun mediaPlayingState(
        snapshot: List<SnapshotElement>? = null,
    ): Pair<Boolean, String> {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val music = am?.isMusicActive == true
        var configActive = false
        if (Build.VERSION.SDK_INT >= 26) {
            configActive = runCatching {
                am?.activePlaybackConfigurations?.any { cfg ->
                    cfg.audioAttributes.usage == AudioAttributes.USAGE_MEDIA
                } == true
            }.getOrDefault(false)
        }
        val labels = (snapshot ?: runCatching { captureSnapshot() }.getOrDefault(emptyList()))
            .map { it.label }
        val playing = GeminiLiveProtocol.inferMediaPlaying(
            music || configActive, labels,
        )
        return playing to "isMusicActive=$music playbackCfg=$configActive " +
            "pauseIcon=${labels.any { it.trim().equals("pause", true) }}"
    }

    /**
     * Play task YouTube khulne ke baad atka ho (search hi nahi
     * hua) to code khud: search icon tap, query type+submit,
     * phir deterministic play.
     */
    private fun deterministicPlaySearchStart(): String {
        val task = taskInstruction.ifBlank { lastUserInstruction }
        val query = GeminiLiveProtocol.playQuery(task)
        if (query.isBlank()) return "query khali"
        if (GeminiLiveProtocol.isSearchAlreadySubmittedForTask(
                lastEnterText = lastEnterText,
                lastEnterAtMs = lastEnterAtMs,
                playSearchQuery = playSearchQuery,
                playSearchSubmittedAtMs = playSearchSubmittedAtMs,
                instruction = task,
                targetQuery = query,
                nowMs = System.currentTimeMillis(),
            )
        ) {
            GeminiLiveLog.log(
                "Deterministic play search skipped: '$query' pehle hi search ho chuka hai",
            )
            return deterministicPlayAfterSearch(
                lastEnterText.ifBlank { playSearchQuery.ifBlank { query } },
                true,
            )
        }
        val snap = captureSnapshotFresh()
        val searchBtn = snap.firstOrNull { e ->
            val l = e.label.lowercase()
            val v = e.node.nodeInfo.viewIdResourceName?.lowercase() ?: ""
            !e.node.nodeInfo.isEditable &&
                e.node.nodeInfo.isClickable &&
                e.node.nodeInfo.isEnabled &&
                e.node.nodeInfo.isVisibleToUser &&
                !l.contains("voice") && !l.contains("clear") &&
                (l == "search" || l.startsWith("search ") ||
                    (v.contains("search") && !v.contains("box") && !v.contains("voice") && !v.contains("clear")))
        }
        if (searchBtn != null) {
            GeminiLiveLog.log(
                "Deterministic play search: search icon " +
                    "index=${searchBtn.index} tap, query='$query'",
            )
            val tapRes = performTap(searchBtn, false, "Play search icon")
            if (!GeminiLiveProtocol.isToolFailureOrBlock(tapRes)) {
                sleepCancellable(500)
            }
        }
        return typeText(query, true, true)
    }

    private fun playAttemptKey(task: String, label: String): String =
        task.lowercase() + "|" + label.lowercase().trim()

    /**
     * PLAY hukum deterministic: search submit ke baad results aate hi best non-ad result
     * khud tap, playing verify; na chale to play button ek dafa, phir dusra result.
     */
    /** Search submit ke baad keyboard band: keyboard results ko
     *  dhak deta hai, model phir URL/search bar par click karta hai.
     *  FreePilot IME khud chhupe, user keyboard par ek back sirf
     *  jab IME window asal mein khula ho. */
    private fun hideKeyboardIfOpen(): Boolean {
        val ime = FreePilotKeyboardIME.getInstance()
        if (ime != null && FreePilotKeyboardIME.isSelected(this)) {
            val ok = ime.hideSelf()
            GeminiLiveLog.log("Keyboard band (FreePilot IME): $ok")
            if (ok) waitForCondition(350) { !isSoftKeyboardOpen() }
            return ok
        }
        if (!isSoftKeyboardOpen()) return false
        // Search submit par YouTube/TikTok keyboard khud band karte
        // hain, lekin IME window animation mein ~300ms aur dikhta
        // hai. Usi waqt back dabao to back app ko lagta hai aur
        // results band ho jate hain (user report: search ke baad
        // back press). Pehle grace wait: keyboard khud band ho
        // jaye to back bilkul nahi; phir bhi khula ho tab ek back.
        if (waitForCondition(600) { !isSoftKeyboardOpen() }) {
            GeminiLiveLog.log(
                "Keyboard khud band ho gaya (search submit), " +
                    "back nahi dabaya",
            )
            return true
        }
        val ok = GestureController.performGlobalAction(
            AccessibilityService.GLOBAL_ACTION_BACK,
        )
        sleepCancellable(450)
        val closed = !isSoftKeyboardOpen()
        GeminiLiveLog.log(
            "Keyboard band (back): ok=$ok closed=$closed",
        )
        return closed
    }

    /**
     * Search submit ke baad code khud keyboard band karke results
     * settle honay ka wait karta hai, tab tool return hota hai.
     * Pehle tool foran return ho jata tha, model purani suggestions
     * screen par URL/search bar click kar deta tha aur 5s baad
     * wahi query dobara type kar deta tha.
     */
    private fun waitSearchSettle(query: String) {
        hideKeyboardIfOpen()
        val started = System.currentTimeMillis()
        var lastHash = screenHash()
        var stableSince = started
        while (System.currentTimeMillis() - started < 5000 &&
            !isTaskCancelled()
        ) {
            sleepCancellable(250)
            val h = screenHash()
            if (h != lastHash) {
                lastHash = h
                stableSince = System.currentTimeMillis()
            }
            val elapsed = System.currentTimeMillis() - started
            val stableFor = System.currentTimeMillis() - stableSince
            if (elapsed >= 1000 && stableFor >= 750) break
        }
        GeminiLiveLog.log(
            "Search settle: query='$query' " +
                "${System.currentTimeMillis() - started}ms wait, " +
                "results screen stable",
        )
    }

    private fun deterministicPlayAfterSearch(
        typedText: String, searchSubmitted: Boolean = false,
    ): String {
        val task = taskInstruction.ifBlank { lastUserInstruction }
        if (!GeminiLiveProtocol.isPlayCommand(task)) return ""
        val pkg = currentPackage()?.lowercase() ?: ""
        if (!pkg.contains("youtube")) return ""
        val query = GeminiLiveProtocol.playQuery(task, typedText)
        if (query.isBlank()) return ""
        if (!searchSubmitted &&
            playSearchDoneForTask != task.lowercase() &&
            playSearchSubmittedAtMs == 0L &&
            lastEnterAtMs == 0L
        ) return ""
        playSearchDoneForTask = task.lowercase()
        val nowSubmit = System.currentTimeMillis()
        // Har naye submit par timestamp refresh: pehle wahi gana
        // dobara chalane par purana timestamp rehta tha, 30s
        // window expire ho chuki hoti thi, guards band thay.
        if (searchSubmitted || playSearchSubmittedAtMs == 0L ||
            !GeminiLiveProtocol.sameNormalizedQuery(playSearchQuery, query)
        ) {
            playSearchSubmittedAtMs = nowSubmit
        }
        playSearchQuery = query
        if (searchSubmitted || lastEnterAtMs == 0L ||
            !GeminiLiveProtocol.sameNormalizedQuery(lastEnterText, query)
        ) {
            lastEnterText = query
            lastEnterAtMs = nowSubmit
        }
        GeminiLiveLog.log(
            "Deterministic play: query='$query' pkg=$pkg, " +
                "results ka wait karke best result khud tap karunga",
        )
        hideKeyboardIfOpen()
        var candidates: List<GeminiLiveProtocol.ElementSummary> = emptyList()
        var scrolledForResults = false
        val startedAt = System.currentTimeMillis()
        val deadline = startedAt + 10000
        while (System.currentTimeMillis() < deadline && !isTaskCancelled()) {
            lastActivityMs = System.currentTimeMillis()
            val snap = captureSnapshotFresh()
            val sums = summaries(snap)
            val rawCandidates = GeminiLiveProtocol.pickPlayResults(
                sums, query, limit = 3, screenH = screenH,
            ).filterNot { cand ->
                GeminiLiveProtocol.isLikelyQueryDisplayBar(cand, query, screenH)
            }
            candidates = rawCandidates.filter { cand ->
                val key = playAttemptKey(task, cand.label)
                val at = playAttemptedAt[key] ?: 0L
                System.currentTimeMillis() - at > 60000
            }
            if (candidates.isNotEmpty()) break
            // Results hain lekin sab try ho chuke: 6s wait bekaar.
            if (rawCandidates.isNotEmpty()) break
            // Result keyboard/chips ke neeche dhaka ho sakta hai:
            // ek chhota scroll, phir dobara dekho. List mein atka
            // rehna aur URL tap karna yahin khatam.
            if (!scrolledForResults &&
                System.currentTimeMillis() - startedAt > 2000
            ) {
                scrolledForResults = true
                hideKeyboardIfOpen()
                GeminiLiveLog.log(
                    "Deterministic play: result nahi mila, " +
                        "ek chhota scroll karke dobara dekh raha hun",
                )
                runCatching { scrollTool("down", -1, "chhota") }
                continue
            }
            Thread.sleep(150)
        }
        if (candidates.isEmpty()) {
            GeminiLiveLog.log(
                "Deterministic play: '$query' ka koi non-ad " +
                    "result nahi mila",
            )
            return " PLAY ABHI BAAKI: '$query' ka best non-ad " +
                "result khud tap karke playing verify karo, " +
                "search par rukna mana hai."
        }
        for ((attempt, cand) in candidates.withIndex()) {
            if (isTaskCancelled()) break
            val snap = captureSnapshotFresh()
            // Stale index fallback nahi: index kisi aur (akhri)
            // video ka ho sakta hai. Label+bounds, warna unique
            // label, warna ye candidate skip.
            val sameLabel = snap.filter {
                it.label.equals(cand.label, ignoreCase = true)
            }
            val element = sameLabel.firstOrNull {
                it.intRect() == cand.rect
            } ?: sameLabel.singleOrNull() ?: continue
            val elSummary = GeminiLiveProtocol.ElementSummary(
                index = element.index,
                label = element.label,
                className = element.node.nodeInfo.className?.toString().orEmpty(),
                editable = element.node.nodeInfo.isEditable,
                scrollable = element.node.nodeInfo.isScrollable,
                viewId = element.node.nodeInfo.viewIdResourceName,
                rect = element.intRect(),
                clickable = element.node.nodeInfo.isClickable,
                enabled = element.node.nodeInfo.isEnabled,
            )
            if (GeminiLiveProtocol.isLikelyQueryDisplayBar(elSummary, query, screenH)) {
                GeminiLiveLog.log(
                    "Deterministic play: skip query display bar index=${element.index} '${element.label}'",
                )
                continue
            }
            val key = playAttemptKey(task, cand.label)
            playAttemptedAt[key] = System.currentTimeMillis()
            GeminiLiveLog.log(
                "Deterministic play attempt ${attempt + 1}: " +
                    "index=${element.index} '${element.label}' tap",
            )
            val tapResult = performTap(
                element, false, "Deterministic play result",
                freshSnapshot = snap,
            )
            if (GeminiLiveProtocol.isToolFailureOrBlock(tapResult)) {
                GeminiLiveLog.log(
                    "Deterministic play attempt ${attempt + 1} tap fail: '$tapResult'",
                )
                continue
            }
            // Video khulne + autoplay ka wait, fast 150ms media state verify.
            var playing = false
            var evidence = ""
            val playDeadline = System.currentTimeMillis() + 3500
            while (System.currentTimeMillis() < playDeadline && !isTaskCancelled()) {
                lastActivityMs = System.currentTimeMillis()
                val state = mediaPlayingState()
                playing = state.first
                evidence = state.second
                if (playing) break
                sleepCancellable(150)
            }
            if (!playing && !isTaskCancelled()) {
                // Paused khula hai to play button EK dafa.
                val playBtn = captureSnapshotFresh().firstOrNull {
                    GeminiLiveProtocol.isPlayPauseToggle(
                        it.label,
                        it.node.nodeInfo.viewIdResourceName,
                    ) && it.label.trim().lowercase()
                        .startsWith("play")
                }
                if (playBtn != null) {
                    GeminiLiveLog.log(
                        "Deterministic play: paused hai, play " +
                            "button index=${playBtn.index} ek dafa tap",
                    )
                    val playTapRes = performTap(playBtn, false, "Deterministic play button")
                    if (!GeminiLiveProtocol.isToolFailureOrBlock(playTapRes)) {
                        val retryDeadline = System.currentTimeMillis() + 2600
                        while (System.currentTimeMillis() < retryDeadline && !isTaskCancelled()) {
                            val state = mediaPlayingState()
                            playing = state.first
                            evidence = state.second
                            if (playing) break
                            sleepCancellable(150)
                        }
                    }
                }
            }
            if (playing) {
                taskMediaStarted = true
                GeminiLiveLog.log(
                    "Deterministic play VERIFY: '${cand.label}' " +
                        "chal raha hai ($evidence)",
                )
                return " PLAY HO GAYA VERIFY: best result " +
                    "'${cand.label}' khud tap kiya, media chal " +
                    "raha hai ($evidence). Dobara tap mat karo, " +
                    "done bolo."
            }
            GeminiLiveLog.log(
                "Deterministic play attempt ${attempt + 1} fail: " +
                    "tap='$tapResult' playing=false $evidence",
            )
            // Pehli video khul gayi lekin playing verify nahi hua
            // to back karke dusri/akhri video chalana galat hai
            // (user report: last video play hoti hai). Results
            // screen par wapas hon tab hi agla candidate; video
            // page par hon to wahin ruk kar play verify karo.
            val afterSnap = captureSnapshotFresh()
            val stillResults = GeminiLiveProtocol.pickPlayResults(
                summaries(afterSnap), query, 1, screenH,
            ).isNotEmpty() && afterSnap.none {
                GeminiLiveProtocol.isPlayPauseToggle(
                    it.label, it.node.nodeInfo.viewIdResourceName,
                )
            }
            if (!stillResults) {
                GeminiLiveLog.log(
                    "Deterministic play: pehla result khula hai, " +
                        "playing verify nahi hua, back/next nahi " +
                        "karunga (last video loop rok diya)",
                )
                return " PLAY PEHLA RESULT KHULA: '${cand.label}' " +
                    "khul gaya hai lekin playing verify nahi hua. " +
                    "Back karke dusri video mat chalao; isi video " +
                    "par play button ek dafa tap karke verify karo."
            }
            if (attempt < candidates.lastIndex && !isTaskCancelled()) {
                GestureController.performGlobalAction(
                    AccessibilityService.GLOBAL_ACTION_BACK,
                )
                val backDeadline = System.currentTimeMillis() + 900
                while (System.currentTimeMillis() < backDeadline && !isTaskCancelled()) {
                    sleepCancellable(120)
                    val backSums = summaries(captureSnapshotFresh())
                    if (GeminiLiveProtocol.pickPlayResults(backSums, query, 1, screenH).isNotEmpty()) break
                }
            }
        }
        return " PLAY VERIFY NAHI HUA: best results khud tap " +
            "kiye lekin media chalna verify nahi hua. Screen " +
            "dekh kar play button ek dafa tap karo ya dusra " +
            "result kholo, search dobara mat karo."
    }

    private val gifCache = object : LinkedHashMap<String, ByteArray>(
        8, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, ByteArray>,
        ) = size > 8
    }

    private fun gifDiskCache(query: String): java.io.File {
        val dir = java.io.File(cacheDir, "gif-cache").apply { mkdirs() }
        val normalized = query.trim().lowercase()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(16)
        val slug = normalized.replace(Regex("[^a-z0-9]+"), "-").trim('-').take(24)
        val name = if (slug.isEmpty()) "gif-$digest" else "$slug-$digest"
        return java.io.File(dir, "$name.gif")
    }

    /** Asal animated GIF: GifSnap -> Openverse -> Wikimedia. */
    private fun showGifTool(queryRaw: String): String {
        val query = GeminiLiveProtocol.gifSearchQuery(queryRaw)
        // Cache pehle (memory phir disk).
        val cached = synchronized(gifCache) { gifCache[query] }
            ?: runCatching {
                val f = gifDiskCache(query)
                if (f.exists() && f.length() in 1..6_000_000) {
                    f.readBytes().takeIf {
                        GeminiLiveProtocol.isAnimatedImageBytes(it)
                    }
                } else null
            }.getOrNull()
        if (cached != null && gifOverlay?.showGif(cached) == true) {
            GeminiLiveLog.log("Show GIF cache hit '$query' " +
                "bytes=${cached.size} shown=true")
            return "ASAL ANIMATED GIF screen par chala diya " +
                "('$query', cache, verify shown=true). Done bolo."
        }
        val tried = mutableListOf<String>()
        for (variant in GeminiLiveProtocol.gifQueryVariants(query)) {
            if (isTaskCancelled()) break
            val sourceFetchers = listOf<Pair<String, () -> List<String>>>(
                "gifsnap" to {
                    val q = java.net.URLEncoder.encode(variant, "UTF-8")
                    val json = httpGetText(
                        "https://gifsnap.com/api/v1/gifs/search" +
                            "?q=$q&page=1&limit=25")
                    GeminiLiveProtocol.parseGifSnapUrls(json)
                },
                "openverse" to {
                    val q = java.net.URLEncoder.encode(variant, "UTF-8")
                    val json = httpGetText(
                        "https://api.openverse.org/v1/images/?q=$q" +
                            "&extension=gif&filter_dead=false" +
                            "&page_size=20")
                    GeminiLiveProtocol.parseOpenverseGifUrls(json)
                },
                "wikimedia" to {
                    val q = java.net.URLEncoder.encode(
                        "$variant filetype:gif", "UTF-8")
                    val json = httpGetText(
                        "https://commons.wikimedia.org/w/api.php" +
                            "?action=query&generator=search" +
                            "&gsrsearch=$q&gsrnamespace=6&gsrlimit=20" +
                            "&prop=imageinfo&iiprop=url|mime&format=json")
                    val urls = mutableListOf<String>()
                    val pages = JSONObject(json).optJSONObject("query")
                        ?.optJSONObject("pages")
                    pages?.keys()?.forEach { k ->
                        val info = pages.getJSONObject(k)
                            .optJSONArray("imageinfo")?.optJSONObject(0)
                        val u = info?.optString("url").orEmpty()
                        val mime = info?.optString("mime").orEmpty().lowercase()
                        if (mime == "image/gif" && u.isNotBlank()) urls.add(u)
                    }
                    urls
                },
            )
            for ((source, fetcher) in sourceFetchers) {
                if (isTaskCancelled()) break
                val urls = try {
                    fetcher()
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw ie
                } catch (e: Exception) {
                    GeminiLiveLog.log("Show GIF $source fail '$variant': ${e.message}")
                    continue
                }
                GeminiLiveLog.log("Show GIF source=$source " +
                    "variant='$variant' candidates=${urls.size}")
                for (url in urls.take(8)) {
                    if (isTaskCancelled()) break
                    if (url in tried) continue
                    tried.add(url)
                    val got = try {
                        httpGetBytesTyped(url, 6_000_000)
                    } catch (ie: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw ie
                    } catch (_: Exception) {
                        continue
                    }
                    val (bytes, contentType) = got
                    if (!GeminiLiveProtocol
                            .gifContentTypeOk(contentType)) continue
                    if (!GeminiLiveProtocol
                            .isAnimatedImageBytes(bytes)) {
                        GeminiLiveLog.log("Show GIF static reject " +
                            "source=$source url=$url")
                        continue
                    }
                    val shown = gifOverlay?.showGif(bytes) == true
                    GeminiLiveLog.log("Show GIF source=$source " +
                        "url=$url bytes=${bytes.size} " +
                        "type=$contentType shown=$shown")
                    if (shown) {
                        synchronized(gifCache) {
                            gifCache[query] = bytes
                        }
                        runCatching {
                            gifDiskCache(query).writeBytes(bytes)
                        }
                        return "ASAL ANIMATED GIF screen par " +
                            "chala diya ('$query', source=$source, " +
                            "${bytes.size} bytes, verify shown=true). " +
                            "Emoji sticker nahi hai. Done bolo."
                    }
                }
            }
        }
        GeminiLiveLog.log("Show GIF FAIL '$query' " +
            "tried=${tried.size} sources=gifsnap,openverse,wikimedia")
        return "GIF NAHI MILA: '$query' ki asal animated GIF " +
            "3 sources (GifSnap/Openverse/Wikimedia) aur query " +
            "variants par bhi nahi mili/chali. Dusra query try " +
            "karo ya user ko batao, emoji sticker ko GIF mat bolo."
    }

    private fun httpGetText(url: String): String =
        String(httpGetBytes(url, 2_000_000), Charsets.UTF_8)

    private fun httpGetBytesTyped(
        url: String, maxBytes: Int,
    ): Pair<ByteArray, String?> {
        val conn = java.net.URL(url).openConnection()
            as java.net.HttpURLConnection
        try {
            conn.connectTimeout = 8000
            conn.readTimeout = 12000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty(
                "User-Agent",
                "FreePilotLive/1.4 (+https://github.com/m-zohaibk/freepilot-live)",
            )
            conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            conn.setRequestProperty("Accept",
                "image/gif,image/webp,*/*")
            val code = conn.responseCode
            if (code !in 200..299) {
                throw java.io.IOException("HTTP $code")
            }
            val type = conn.contentType
            val bytes = conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16384)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    if (out.size() + n > maxBytes) {
                        throw java.io.IOException("response too large > $maxBytes")
                    }
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            return bytes to type
        } finally {
            conn.disconnect()
        }
    }

    private fun httpGetBytes(url: String, maxBytes: Int): ByteArray {
        val conn = java.net.URL(url).openConnection()
            as java.net.HttpURLConnection
        try {
            conn.connectTimeout = 8000
            conn.readTimeout = 12000
            conn.setRequestProperty(
                "User-Agent",
                "FreePilotLive/1.4 (+https://github.com/m-zohaibk/freepilot-live)",
            )
            conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            conn.setRequestProperty("Accept",
                "image/gif,image/webp,application/json,*/*")
            val code = conn.responseCode
            if (code !in 200..299) {
                throw java.io.IOException("HTTP $code")
            }
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16384)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    if (out.size() + n > maxBytes) {
                        throw java.io.IOException("response too large > $maxBytes")
                    }
                    out.write(buf, 0, n)
                }
                return out.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Confusion par sawal screen box mein, guess nahi. */
    private fun askUserTool(question: String, options: String): String {
        if (question.isBlank()) return "sawal khali hai"
        val body = if (options.isNotBlank()) {
            question.trim() + "\n\nOptions: " + options.trim() +
                "\nBol kar jawab do."
        } else {
            question.trim() + "\n\nBol kar jawab do."
        }
        val shown = answerBox?.show("Sawal", body, 16) == true
        GeminiLiveLog.log(
            "Ask user box: shown=$shown ${question.take(120)}")
        if (!shown) return "SAWAL BOX DISPLAY NAHI HUA: overlay " +
            "permission check karo (canDrawOverlays=" +
            Settings.canDrawOverlays(this) + "), sawal bol kar poochho: " +
            question
        awaitingUserAnswer = true
        return "SAWAL SCREEN BOX MEIN DIKHA DIYA: '$question' " +
            "Ab ruk jao, guess mat karo, user ke bol kar jawab ka " +
            "wait karo. Jawab aye tab hi aage kaam karo."
    }

    /**
     * Top-nav/chips row side scroll asal: row pehchano, semantic
     * scroll ya poori row drag, items badle verify, target chip
     * dhund kar tap. Purana blind swipe feed par lagta tha.
     */
    private fun horizontalScrollTool(
        direction: String, index: Int, amount: String, target: String,
    ): String {
        val dir = if (direction.trim().lowercase() == "right") {
            "right"
        } else "left"
        fun targetRow(snap: List<SnapshotElement>) =
            GeminiLiveProtocol.detectChipRows(
                summaries(snap), screenW, screenH,
            ).let { rows ->
                rows.firstOrNull { r ->
                    r.index == index || r.items.any { it.index == index }
                } ?: rows.firstOrNull()
            }
        fun rowItems(snap: List<SnapshotElement>): List<String> =
            targetRow(snap)?.items?.map { it.label } ?: emptyList()
        fun swipeRowOnce(): Boolean {
            val snap = captureSnapshot()
            val row = targetRow(snap)
            val beforeItems = row?.items?.map { it.label } ?: emptyList()
            // Semantic scroll pehle (container node).
            val container = row?.let { r ->
                snap.firstOrNull {
                    it.index == r.index && it.node.nodeInfo.isScrollable
                }
            }
            if (container != null) {
                val action = if (dir == "left") {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                } else {
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
                val ok = runCatching {
                    container.node.nodeInfo.performAction(action)
                }.getOrDefault(false)
                sleepCancellable(350)
                val after = rowItems(captureSnapshotFresh())
                GeminiLiveLog.log(
                    "Top-nav row semantic scroll dir=$dir ok=$ok " +
                        "itemsBefore=$beforeItems itemsAfter=$after",
                )
                if (ok && after != beforeItems) return true
            }
            // Gesture: poori row par ahista drag (fling nahi).
            val rect = row?.rect ?: if (index > 0) {
                snap.firstOrNull { it.index == index }?.intRect()
            } else null
            val (from, to) = GeminiLiveProtocol.horizontalScrollPoints(
                rect, dir, screenW, screenH, amount,
            )
            val beforeHash = screenHash()
            cursor?.followSwipe(from.x, from.y, to.x, to.y, 340)
            val ok = dispatchGestureAwait(from.x, from.y, to.x, to.y, 340)
            sleepCancellable(350)
            val after = rowItems(captureSnapshotFresh())
            GeminiLiveLog.log(
                "Top-nav row swipe dir=$dir rowIndex=${row?.index} " +
                    "y=${from.y} ok=$ok itemsBefore=$beforeItems " +
                    "itemsAfter=$after",
            )
            return ok && (
                after != beforeItems ||
                    (beforeItems.isEmpty() && screenHash() != beforeHash)
                )
        }
        if (target.isNotBlank()) {
            var noMoveStreak = 0
            for (step in 0 until 7) {
                if (isTaskCancelled()) break
                val snap = captureSnapshotFresh()
                val chip = GeminiLiveProtocol.findChip(
                    target, summaries(snap),
                )
                val chipEl = chip?.let { c ->
                    snap.firstOrNull { it.index == c.index }
                }
                if (chip != null && chipEl != null) {
                    val r = performTap(
                        chipEl, false, "Chip target '${chip.label}'",
                    )
                    GeminiLiveLog.log(
                        "Top-nav target '$target' step=$step " +
                            "chip=${chip.index}:'${chip.label}' tap=$r",
                    )
                    return if (GeminiLiveProtocol.isToolFailureOrBlock(r)) {
                        "TOP-NAV CHIP '${chip.label}' tap fail: $r"
                    } else {
                        "TOP-NAV CHIP '${chip.label}' mil gaya " +
                            "(${step} scroll baad) aur tap kiya: $r " +
                            "Fresh list se verify karo sahi category " +
                            "khuli, phir agla kaam karo."
                    }
                }
                if (!swipeRowOnce()) {
                    noMoveStreak++
                    GeminiLiveLog.log(
                        "Top-nav target '$target' step=$step row " +
                            "nahi hili ($noMoveStreak/2)",
                    )
                    if (noMoveStreak >= 2) break
                } else {
                    noMoveStreak = 0
                }
            }
            val items = rowItems(captureSnapshotFresh())
            return "CHIP '$target' nahi mila (noMove=$noMoveStreak). " +
                "Ab dikhne wale chips: $items. Dusri direction ya " +
                "search use karo, vertical scroll mat karo."
        }
        var moved = swipeRowOnce()
        if (!moved && !isTaskCancelled()) moved = swipeRowOnce()
        val items = rowItems(captureSnapshotFresh())
        return if (moved) {
            "side scrolled $dir, naye chips: $items. " +
                "Matluba chip tap karo expect ke sath."
        } else {
            "SIDE SCROLL NAHI HUA: row nahi hili. Chips ab: $items. " +
                "scroll_horizontal(target='<chip naam>') use karo."
        }
    }


    /** Browser ho to maujooda host, warna null (per-site state). */
    private fun siteHostNow(): String? {
        if (!GeminiLiveProtocol.isBrowserPackage(currentPackage())) {
            return null
        }
        return runCatching { currentPageCheckpoint().host }.getOrNull()
    }

    /**
     * Per-site bypass: nayi site par paste (state nahi/paste nahi)
     * ya paste ke baad submit (submitted nahi) global ho-chuka
     * repeat se nahi rukega. Refresh ke baad paste bhi jaiz hai
     * kyunki executeTool guard field khali dekh kar sambhalega;
     * yahan sirf paste tool ko global block se bachao jab site
     * ka paste record nahi ya result nahi aya.
     */
    private fun perSiteAllowsStep(
        toolName: String,
        argsText: String,
        host: String?,
    ): Boolean {
        if (host.isNullOrBlank()) return false
        val st = siteWorkflows[host]
        val args = argsText.lowercase()
        if (toolName in setOf("paste", "type_text") &&
            args.contains("http")
        ) {
            return st == null || !st.pasted || !st.resultSeen
        }
        if (toolName in setOf("press_enter", "ime_action")) {
            return st != null && st.pasted && !st.submitted
        }
        return false
    }

    /** Successful tool ke baad per-site checklist update. */
    private fun updateSiteWorkflow(
        toolName: String,
        args: JSONObject,
        hostBefore: String?,
    ) {
        val argsText = args.toString()
        // taskLink yahan KABHI set nahi hota. Pehle paste/type args,
        // random clipboard ya instruction ka pehla URL taskLink ko
        // poison kar deta tha (downloader/model URL asal video link
        // ban jata tha). Verified link sirf do raston se aata hai:
        // acceptCopiedUrl (Copy tap ke baad change+source verify) ya
        // adoptUserInstructionLink (user ke apne bole hue URL).
        val host = when (toolName) {
            "open_url" -> GeminiLiveProtocol.extractHost(
                args.optString("url"),
            ) ?: hostBefore
            else -> hostBefore ?: siteHostNow()
        } ?: return
        val label = args.optString("expect", "").lowercase()
        val hasHttp = argsText.lowercase().contains("http") ||
            (toolName == "paste" && taskLink.isNotBlank())
        val step = when {
            toolName == "type_text" &&
                args.optBoolean("submit", false) ->
                GeminiLiveProtocol.SiteStep.SUBMIT
            toolName in setOf("paste", "type_text") && hasHttp ->
                GeminiLiveProtocol.SiteStep.PASTE
            toolName in setOf("press_enter", "ime_action") ->
                GeminiLiveProtocol.SiteStep.SUBMIT
            toolName == "browser_menu" &&
                argsText.lowercase().let {
                    it.contains("refresh") || it.contains("reload")
                } -> GeminiLiveProtocol.SiteStep.REFRESH
            toolName in setOf("tap_by_label", "tap_element", "tap") &&
                label.contains("download") &&
                GeminiLiveProtocol.hasReadyDownloadCues(
                    allElementTexts(),
                ) ->
                GeminiLiveProtocol.SiteStep.DOWNLOAD_CLICK
            toolName in setOf("tap_by_label", "tap_element", "tap") &&
                GeminiLiveProtocol.isSubmitLike(toolName, label) ->
                GeminiLiveProtocol.SiteStep.SUBMIT
            else -> null
        } ?: return
        siteWorkflows = GeminiLiveProtocol.recordSiteStep(
            siteWorkflows, host, step,
        )
        // type submit=true par paste+submit dono record karo.
        if (toolName == "type_text" && args.optBoolean("submit", false) && hasHttp) {
            siteWorkflows = GeminiLiveProtocol.recordSiteStep(
                siteWorkflows, host,
                GeminiLiveProtocol.SiteStep.PASTE,
            )
        }
        GeminiLiveLog.log(
            "Site workflow $host step=$step checklist=" +
                siteWorkflows[host].toString(),
        )
    }

    private fun executeTool(name: String, args: JSONObject): String {
        // User khud screen touch kar raha ho to agent ke taps ruk jayen.
        val pauseLeft = userTouchPauseUntilMs - System.currentTimeMillis()
        if (pauseLeft > 0) {
            GeminiLiveLog.log("User touch: agent ${pauseLeft}ms ruk gaya")
            sleepCancellable(minOf(pauseLeft, 2000L))
        }
        if (!toolRunning.compareAndSet(false, true)) {
            return "ek tool pehle se chal raha hai, thora intezar karo"
        }
        updateProcessingText(
            name,
            args.optString("name").ifBlank {
                args.optString("label").ifBlank {
                    args.optString("text")
                }
            },
        )
        val service = MobilerunAccessibilityService.getInstance()
        var toolResult = ""
        val result = try {
            val snapOnce by lazy { captureSnapshot() }
            // Draw intent par calculator/type/app route band (1.1.1):
            // "write on screen" par calculator khulna yahin rukega.
            if (GeminiLiveProtocol.drawIntentBlocksTool(
                    taskInstruction, name, args.optString("name"),
                )
            ) {
                val intent = GeminiLiveProtocol.detectDrawIntent(taskInstruction)
                GeminiLiveLog.log(
                    "Draw route guard: $name roka, task screen par " +
                        "likhna hai ('${intent?.text}' style=${intent?.style})",
                )
                return "ROKA: user ne screen par likhne ko kaha hai, " +
                    "$name nahi chalega. draw_text use karo: text=" +
                    "'${intent?.text}' style=${intent?.style} " +
                    "x=${intent?.x} y=${intent?.y} size=${intent?.size}. " +
                    "Calculator/type/app kabhi nahi is kaam mein."
            }
            // Media chal raha ho to type/tap repeat roko (MX/any player).
            run {
                val targetLabel = if (name == "tap_element") {
                    snapOnce.firstOrNull {
                        it.index == args.optInt("index", -1)
                    }?.label ?: args.optString("expect", "")
                } else ""
                GeminiLiveProtocol.mediaRepeatBlock(
                    taskInstruction, name, mediaPlayingState(snapOnce).first,
                    successfulActionsThisTask, targetLabel,
                    taskMediaStarted = taskMediaStarted,
                )?.let { block ->
                    GeminiLiveLog.log("Media repeat guard: $name roka")
                    return block
                }
            }
            foregroundGuard(name)?.let { return it }
            // Shutter guard HAR tap raste par: pehle guard sirf
            // take_photo tool mein tha, model tap_by_label/tap se
            // shutter 4 dafa daba deta tha. Ab shutter tap seedha
            // deterministic take_photo mein jata hai (ek hi photo).
            if (name in setOf("tap_by_label", "tap_element", "tap")) {
                val pkgNow = currentPackage()?.lowercase().orEmpty()
                val isCamera = pkgNow.contains("camera")
                if (isCamera) {
                    val snap = snapOnce
                    val target = when (name) {
                        "tap_by_label" -> GeminiLiveProtocol.resolveLabel(
                            args.optString("label", ""), summaries(snap),
                        )?.let { t -> snap.firstOrNull { it.index == t.index } }
                        "tap_element" -> snap.firstOrNull {
                            it.index == args.optInt("index", -1)
                        }
                        else -> {
                            val tx = GeminiLiveProtocol.relativeToPixel(
                                args.optInt("x"), screenW,
                            )
                            val ty = GeminiLiveProtocol.relativeToPixel(
                                args.optInt("y"), screenH,
                            )
                            snap.firstOrNull {
                                val r = it.intRect()
                                tx in r.left..r.right && ty in r.top..r.bottom
                            }
                        }
                    }
                    val shutter = GeminiLiveProtocol.pickShutter(
                        cameraCandidates(snap), screenW, screenH,
                    )
                    val targetText = (target?.label ?: "") + " " +
                        args.optString("label", "") + " " +
                        args.optString("expect", "")
                    val pointInShutter = if (name == "tap" &&
                        shutter != null
                    ) {
                        val tx = GeminiLiveProtocol.relativeToPixel(
                            args.optInt("x"), screenW,
                        )
                        val ty = GeminiLiveProtocol.relativeToPixel(
                            args.optInt("y"), screenH,
                        )
                        val r = shutter.rect
                        tx in r.left..r.right && ty in r.top..r.bottom
                    } else false
                    val isShutter = (shutter != null &&
                        target != null && target.index == shutter.index) ||
                        GeminiLiveProtocol.isShutterTapTarget(
                            targetText,
                            target?.node?.nodeInfo?.viewIdResourceName,
                            pointInShutter,
                        )
                    if (isShutter) {
                        GeminiLiveLog.log(
                            "Shutter guard: $name -> take_photo deterministic",
                        )
                        return takePhoto()
                    }
                }
            }
            // Attach-menu Camera + send bypass HAR tap raste par:
            // model tap_by_label('Camera') se Gemini menu mein
            // Camera daba kar loop banata tha, aur tap_by_label
            // ('Send') se khaali prompt bhej deta tha. Dono code
            // khud deterministic raste par le jata hai.
            if (name in setOf("tap_by_label", "tap_element", "tap") &&
                !finishingGeminiAttach
            ) {
                val snap = snapOnce
                val target = when (name) {
                    "tap_by_label" -> GeminiLiveProtocol.resolveLabel(
                        args.optString("label", ""), summaries(snap),
                    )?.let { t -> snap.firstOrNull { it.index == t.index } }
                    "tap_element" -> snap.firstOrNull {
                        it.index == args.optInt("index", -1)
                    }
                    else -> {
                        val tx = GeminiLiveProtocol.relativeToPixel(
                            args.optInt("x"), screenW,
                        )
                        val ty = GeminiLiveProtocol.relativeToPixel(
                            args.optInt("y"), screenH,
                        )
                        snap.firstOrNull {
                            val r = it.intRect()
                            tx in r.left..r.right && ty in r.top..r.bottom
                        }
                    }
                }
                val instr = taskInstruction.ifBlank { lastUserInstruction }
                val labels = snap.map { it.label }
                val pkgNow = currentPackage()?.lowercase().orEmpty()
                val attachContext =
                    GeminiLiveProtocol.isAttachMenuOnScreen(labels) ||
                        pkgNow.contains("bard") ||
                        pkgNow.contains("chatgpt") ||
                        pkgNow.contains("googlequicksearchbox")
                if (target != null && attachContext &&
                    GeminiLiveProtocol.isCameraAttachOption(target.label) &&
                    (GeminiLiveProtocol.isPhotoAttachTask(instr) ||
                        GeminiLiveProtocol.isAiEditOrPromptTask(instr) ||
                        photoCountThisTask > 0)
                ) {
                    GeminiLiveLog.log(
                        "Attach Camera guard: $name '${target.label}' " +
                            "roka, exact Photos deterministic",
                    )
                    finishingGeminiAttach = true
                    try {
                        val prompt = GeminiLiveProtocol
                            .geminiEditPromptFor(instr, "")
                        return if (selectPhotosAndUpload("photo")) {
                            finishGeminiAttach(prompt, "photo")
                        } else {
                            "CAMERA OPTION ROKA: photo pehle se hai, " +
                                "attachment mein sirf Photos/Gallery. " +
                                "attach_exact_image('gemini') call karo."
                        }
                    } finally {
                        finishingGeminiAttach = false
                    }
                }
                if (target != null &&
                    !target.node.nodeInfo.isEditable &&
                    GeminiLiveProtocol.isSendTapTarget(
                        target.label,
                        target.node.nodeInfo.viewIdResourceName,
                    )
                ) {
                    GeminiLiveLog.log(
                        "Send gate: $name '${target.label}' tap_send " +
                            "pre-verify se guzrega",
                    )
                    return tapSend()
                }
            }
            // Platform guard har raste par (1.2.6): YT download
            // task mein Insta/TikTok/Facebook saver site search
            // result tap, address-bar type/paste, kisi raste se
            // nahi khulegi. Pehle sirf open_url par guard tha.
            if (name in setOf(
                    "tap_by_label", "tap_element", "tap", "type_text", "paste",
                )
            ) {
                val targetText = when (name) {
                    "type_text", "paste" -> args.optString("text")
                    "tap_element" -> snapOnce.firstOrNull {
                        it.index == args.optInt("index", -1)
                    }?.label ?: args.optString("expect", "")
                    else -> {
                        val tx = GeminiLiveProtocol.relativeToPixel(
                            args.optInt("x"), screenW,
                        )
                        val ty = GeminiLiveProtocol.relativeToPixel(
                            args.optInt("y"), screenH,
                        )
                        snapOnce.firstOrNull {
                            val r = it.intRect()
                            tx in r.left..r.right &&
                                ty in r.top..r.bottom
                        }?.label ?: ""
                    }
                }
                GeminiLiveProtocol.wrongPlatformTargetBlock(
                    taskInstruction.ifBlank { lastUserInstruction },
                    targetText, adState.original?.host,
                )?.let { block ->
                    GeminiLiveLog.log(
                        "Download site guard: $name roka, $block",
                    )
                    return block
                }
            }
            // Play guard (1.2.6): search submit ke baad YouTube
            // par search/URL bar ya random tap roka, code khud
            // best result tap karke play verify karega. Model ka
            // URL tap + 5s enter wala delay khatam.
            if (name in setOf(
                    "tap_by_label", "tap_element", "tap",
                    "long_press_element",
                ) &&
                GeminiLiveProtocol.isPlayCommand(
                    taskInstruction.ifBlank { lastUserInstruction },
                ) &&
                (currentPackage()?.lowercase()?.contains("youtube")
                    == true) &&
                System.currentTimeMillis() - playSearchSubmittedAtMs
                    in 0..90_000 &&
                !mediaPlayingState(snapOnce).first
            ) {
                val snap = snapOnce
                val tapped = if (name == "tap_by_label") {
                    GeminiLiveProtocol.resolveLabel(
                        args.optString("label", ""), summaries(snap),
                    )?.let { t -> snap.firstOrNull { it.index == t.index } }
                } else if (name == "tap_element" ||
                    name == "long_press_element"
                ) {
                    snap.firstOrNull {
                        it.index == args.optInt("index", -1)
                    }
                } else {
                    val tx = GeminiLiveProtocol.relativeToPixel(
                        args.optInt("x"), screenW,
                    )
                    val ty = GeminiLiveProtocol.relativeToPixel(
                        args.optInt("y"), screenH,
                    )
                    snap.firstOrNull {
                        val r = it.intRect()
                        tx in r.left..r.right && ty in r.top..r.bottom
                    }
                }
                if (tapped != null) {
                    val sums = summaries(snap)
                    val candidate = GeminiLiveProtocol
                        .pickPlayResult(
                            sums,
                            GeminiLiveProtocol.playQuery(
                                taskInstruction.ifBlank {
                                    lastUserInstruction
                                },
                            ),
                        )
                    val candidateAttempted = candidate?.let { cand ->
                        val key = playAttemptKey(taskInstruction, cand.label)
                        System.currentTimeMillis() -
                            (playAttemptedAt[key] ?: 0L) <= 60000
                    } ?: false
                    val tappedIsBar = GeminiLiveProtocol.isSearchBarElement(
                        tapped.label,
                        tapped.node.nodeInfo.viewIdResourceName,
                        tapped.node.nodeInfo.isEditable,
                    ) || tapped.label.equals(playSearchQuery, true)
                    if (!candidateAttempted || tappedIsBar) {
                        GeminiLiveProtocol.playTapRedirect(
                            taskInstruction.ifBlank {
                                lastUserInstruction
                            },
                            tapped.index, tapped.label,
                            tapped.node.nodeInfo.viewIdResourceName,
                            tapped.node.nodeInfo.isEditable, sums,
                        )?.let { redirect ->
                            GeminiLiveLog.log(
                                "Play guard: random/URL tap roka " +
                                    "index=${tapped.index} " +
                                    "'${tapped.label}', best " +
                                    "result khud tap kar raha hun",
                            )
                            return redirect +
                                deterministicPlayAfterSearch(
                                    playSearchQuery, true,
                                )
                        }
                    }
                }
            }
            // Exact photo guard (1.2.6): camera photo maujood ho
            // to Gemini hairstyle/edit mein screenshot paste ya
            // picker se choose MANA, exact photo attach hogi.
            if (name in setOf(
                    "take_screenshot", "paste", "tap_by_label", "tap_element", "tap",
                )
            ) {
                val tappedLabel = if (name == "tap_element") {
                    snapOnce.firstOrNull {
                        it.index == args.optInt("index", -1)
                    }?.label ?: args.optString("expect", "")
                } else ""
                val pkgNow = currentPackage()?.lowercase() ?: ""
                val pickerContext = pkgNow.contains("bard") ||
                    pkgNow.contains("chatgpt") ||
                    pkgNow.contains("documentsui") ||
                    pkgNow.contains("photopicker")
                val clipboardImage = name == "paste" &&
                    args.optString("text").isEmpty() &&
                    runCatching {
                        val cm = getSystemService(
                            ClipboardManager::class.java,
                        )
                        val desc = cm.primaryClipDescription
                        desc != null && (0 until desc.mimeTypeCount)
                            .any {
                                desc.getMimeType(it)
                                    .startsWith("image/")
                            }
                    }.getOrDefault(false)
                val clipIsCaptured = name == "paste" && isClipboardCapturedPhoto()
                if (name == "take_screenshot" || clipboardImage ||
                    (name in setOf("tap_by_label", "tap_element", "tap") &&
                        pickerContext)
                ) {
                    val nowMs = System.currentTimeMillis()
                    val latestPhotoMs = maxOf(capturedImageAtMs, lastPhotoTakenAtMs)
                    val photoAgeMs = nowMs - latestPhotoMs
                    val hasFreshPhoto =
                        (capturedImage != null || lastPhotoTakenAtMs > 0L) &&
                            photoAgeMs in 0..300_000L
                    val exactTriedRecently = capturedImage == null ||
                        (exactAttachAttemptedAtMs > 0L &&
                            nowMs - exactAttachAttemptedAtMs in 0..180_000L)
                    GeminiLiveProtocol.screenshotInsteadOfPhotoBlock(
                        taskInstruction.ifBlank {
                            lastUserInstruction
                        },
                        name, tappedLabel,
                        hasCapturedPhoto = hasFreshPhoto,
                        capturedAgeMs = photoAgeMs,
                        capturedPhotoName = capturedImage?.name.orEmpty(),
                        exactAttachAlreadyTried = exactTriedRecently,
                        clipboardIsCapturedPhoto = clipIsCaptured,
                    )?.let { block ->
                        GeminiLiveLog.log(
                            "Exact photo guard: $name roka, " +
                                "screenshot/picker ki jagah exact " +
                                "captured photo attach hogi",
                        )
                        return block
                    }
                }
            }
            // Strict scope guard: YouTube Subscribe/Unsubscribe/Follow
            // jaisi unrequested social actions par tap roko.
            if (name == "tap_element") {
                val tappedSocial = snapOnce.firstOrNull {
                    it.index == args.optInt("index", -1)
                }
                GeminiLiveProtocol.isUnrequestedSocialActionBlock(
                    taskInstruction.ifBlank { lastUserInstruction },
                    tappedSocial?.label ?: args.optString("expect", ""),
                    tappedSocial?.node?.nodeInfo?.viewIdResourceName,
                )?.let { block ->
                    GeminiLiveLog.log("Social scope guard: $block")
                    return block
                }
            }
            // Send bypass band: send button direct tap / keyboard
            // send bhi tap_send pre-verify gate se guzrega.
            if (name == "tap_element") {
                val tapped = snapOnce.firstOrNull {
                    it.index == args.optInt("index", -1)
                }
                val l = tapped?.label?.trim()?.lowercase() ?: ""
                val v = (tapped?.node?.nodeInfo
                    ?.viewIdResourceName ?: "").lowercase()
                if (tapped != null &&
                    !tapped.node.nodeInfo.isEditable &&
                    (l in setOf("send", "bhejo", "send message") ||
                        l.contains("[icon:send]") ||
                        v.contains("send_button") ||
                        v.endsWith(":id/send"))
                ) {
                    GeminiLiveLog.log(
                        "Send pre-verify gate: direct send tap " +
                            "tap_send se verify kar raha hun",
                    )
                    return tapSend()
                }
            }
            if (name == "ime_action" &&
                args.optString("action", "").lowercase() == "send"
            ) {
                GeminiLiveLog.log(
                    "Send pre-verify gate: keyboard send tap_send " +
                        "se verify kar raha hun",
                )
                return tapSend()
            }
            // Quick Share guard HAR app mein, har tap raste par.
            // Pehle ye sirf browser-package block ke andar tha:
            // YouTube share sheet mein guard chalta hi nahi tha,
            // model Quick Share dabakar wahin atak jata tha.
            // Coordinate tap bhi point ke neeche sab se chhote
            // node se pehchana jata hai.
            if (name in setOf(
                    "tap_element", "tap_by_label", "tap",
                    "long_press_element",
                )
            ) {
                val qsSnap = snapOnce
                val qsEl = qsSnap.firstOrNull {
                    it.index == args.optInt("index", -1)
                } ?: GeminiLiveProtocol.resolveLabel(
                    args.optString("label"), summaries(qsSnap),
                )?.let { t -> qsSnap.firstOrNull { it.index == t.index } }
                    ?: qsSnap.firstOrNull {
                        it.label.equals(
                            args.optString("label"), true,
                        ) || it.label.equals(
                            args.optString("expect"), true,
                        )
                    } ?: if (name == "tap") {
                        val tx = GeminiLiveProtocol.relativeToPixel(
                            args.optInt("x"), screenW,
                        )
                        val ty = GeminiLiveProtocol.relativeToPixel(
                            args.optInt("y"), screenH,
                        )
                        qsSnap.filter {
                            val r = it.intRect()
                            tx in r.left..r.right &&
                                ty in r.top..r.bottom
                        }.minByOrNull {
                            val r = it.intRect()
                            (r.right - r.left).toLong() *
                                (r.bottom - r.top).toLong()
                        }
                    } else null
                val qsLabel = qsEl?.label
                    ?: args.optString("label")
                        .ifBlank { args.optString("expect") }
                val qsTask = taskInstruction
                    .ifBlank { lastUserInstruction }
                if (GeminiLiveProtocol.quickShareRedirect(
                        qsTask, qsLabel, qsSnap.map { it.label },
                    )
                ) {
                    GeminiLiveLog.log(
                        "Quick Share guard: '$qsLabel' roka " +
                            "(tool=$name pkg=${currentPackage()}), " +
                            "exact Copy link khud",
                    )
                    return copyLinkFromSheet(clipboardTextOrOverlayNow(), currentPackage())
                }
                if (GeminiLiveProtocol.isCopyLinkLabel(qsLabel)) {
                    // Manual copy ki identity isi screen ki hai:
                    // capture verified fingerprint yahi set karega,
                    // purani video ka fingerprint nahi bachega.
                    copyPendingFingerprint = currentCopyFingerprint()
                    copyPendingEpoch = taskEpoch.get()
                    // Verified link lock: browser/downloader par
                    // jaane ke baad fingerprint badal jata hai,
                    // phir bhi manual Copy (naam/title menu) tap
                    // clipboard overwrite nahi karega.
                    val lockVerified = copyVerifiedUrl
                        .ifBlank { taskLink }
                    val explicitRecopy = listOf(
                        "dobara copy", "copy again", "phir copy",
                        "dusri video", "next video", "agli video",
                    ).any { qsTask.lowercase().contains(it) }
                    val onVideoAppNow = currentPackage()
                        ?.lowercase().orEmpty().let { pkg ->
                            pkg.contains("youtube") ||
                                pkg.contains("instagram") ||
                                pkg.contains("tiktok")
                        }
                    val sameVideoEvidence =
                        GeminiLiveProtocol.fingerprintSharesTitle(
                            copyVerifiedFingerprint,
                            currentCopyFingerprint(),
                        )
                    if (onVideoAppNow && !sameVideoEvidence &&
                        lockVerified.isNotBlank() && !explicitRecopy
                    ) {
                        // Video app ke share sheet mein Copy asal
                        // fresh-copy hai. Purana lock yahan lagana
                        // nayi video par bhi purana link return
                        // karta tha. Purana clear, fresh copy hoga;
                        // copy fail ho to purana paste nahi hoga.
                        GeminiLiveLog.log(
                            "Manual Copy video app par: purana " +
                                "verified lock clear, fresh copy",
                        )
                        taskLink = ""
                        copyVerifiedUrl = ""
                        copyVerifiedEpoch = -1L
                        copyVerifiedFingerprint = ""
                    }
                    if (GeminiLiveProtocol.manualCopyLockApplies(
                            lockVerified,
                            copyVerifiedEpoch == taskEpoch.get(),
                            explicitRecopy,
                            GeminiLiveProtocol
                                .isLinkWorkflowInstruction(qsTask),
                            onVideoAppNow,
                            sameVideoEvidence,
                        )
                    ) {
                        GeminiLiveLog.log(
                            "Clipboard lock: manual Copy tap " +
                                "roka, verified link wapas " +
                                "clipboard par",
                        )
                        setClipboardVerified(lockVerified)
                        return "LINK COPY VERIFY: $lockVerified " +
                            "is task mein lock hai, dobara Copy/" +
                            "naam copy nahi hoga. Agla step karo."
                    }
                    copyRepeatNow(qsTask)?.let { block ->
                        GeminiLiveLog.log(
                            "Copy repeat guard: manual Copy tap roka, " +
                                "link pehle se verified hai",
                        )
                        return block
                    }
                }
                if (GeminiLiveProtocol.shareTapIsCopyTask(
                        qsTask, qsLabel,
                    )
                ) {
                    GeminiLiveLog.log(
                        "Share tap download/copy task mein: " +
                            "deterministic copyVideoLink khud",
                    )
                    return copyVideoLink()
                }
                // Galat quick tile: data bola, Bluetooth dab raha.
                GeminiLiveProtocol.wrongQuickTileBlock(
                    qsTask, qsLabel,
                )?.let { block ->
                    GeminiLiveLog.log("Wrong tile guard: $block")
                    val cmd = GeminiLiveProtocol
                        .parseQuickTileCommand(qsTask)
                    return if (cmd != null) {
                        val tileRes = toggleQuickSetting(cmd.tile, cmd.on)
                        if (tileRes.startsWith("QUICK TILE VERIFY") || tileRes.startsWith("QUICK TILE:")) {
                            "AUTO-REDIRECT OK: $tileRes"
                        } else {
                            "$block $tileRes"
                        }
                    } else block
                }
            }
            if (name in setOf("tap_element", "tap_by_label", "tap")) {
                val dlLabel = args.optString("label")
                    .ifBlank { args.optString("expect") }
                    .lowercase()
                val elDl = snapOnce.firstOrNull {
                    it.index == args.optInt("index", -1)
                }?.label?.lowercase().orEmpty()
                if (listOf(dlLabel, elDl).any {
                        it.contains("download")
                    }
                ) {
                    // Lock sirf tab jab screen/notification par asal
                    // download progress dikhe. Sirf button dikhna ya
                    // pehla click ho jana lock nahi: two-stage site
                    // ka dusra Download button allowed hai.
                    val observed = observedDownloadingNow(
                        snapOnce.map { it.label } + allElementTexts(),
                    )
                    if (!GeminiLiveProtocol.downloadTapAllowed(observed)) {
                        GeminiLiveLog.log(
                            "Download lock observed: screen/notification " +
                                "par progress dikh raha hai, model " +
                                "download tap roka",
                        )
                        return "DOWNLOAD LOCK: screen par download " +
                            "hota dikh raha hai, Download/Downloading " +
                            "dobara tap mat karo. wait_for_download " +
                            "se file verify karo."
                    }
                    downloadLockKey = ""
                    lastDownloadTapAtMs = System.currentTimeMillis()
                }
            }
            // Per-site workflow guard (1.2.4): download button
            // samne ho to code khud wahi tap; nayi site/refresh
            // ke baad submit se pehle code khud paste.
            if (name in setOf(
                    "tap_by_label", "tap_element", "tap", "press_enter",
                    "ime_action", "scroll", "browser_menu",
                    "type_text",
                ) && GeminiLiveProtocol.isBrowserPackage(
                    currentPackage(),
                )
            ) {
                val snap = snapOnce
                val sums = summaries(snap)
                val page = GeminiLiveProtocol.detectPageCheckpoint(
                    currentPackage(), sums, snap.map { it.label },
                )
                val host = page.host
                val tappedEl = if (name == "tap_element") {
                    snap.firstOrNull {
                        it.index == args.optInt("index", -1)
                    }
                } else if (name == "tap") {
                    val tx = GeminiLiveProtocol.relativeToPixel(
                        args.optInt("x"), screenW,
                    )
                    val ty = GeminiLiveProtocol.relativeToPixel(
                        args.optInt("y"), screenH,
                    )
                    snap.firstOrNull {
                        val r = it.intRect()
                        tx in r.left..r.right && ty in r.top..r.bottom
                    }
                } else null
                val inputs = sums.filter {
                    it.editable && !(it.viewId ?: "").lowercase()
                        .let { v ->
                            v.contains("url") || v.contains("omnibox")
                        }
                }
                val fieldHasLink = inputs.any {
                    it.label.contains("http", ignoreCase = true) ||
                        (taskLink.isNotBlank() &&
                            it.label.contains(
                                taskLink.take(30), ignoreCase = true,
                            ))
                }
                val decisionTool =
                    if (name == "type_text" &&
                        args.optBoolean("submit", false)
                    ) "press_enter" else name
                val decision = GeminiLiveProtocol.siteWorkflowDecision(
                    taskInstruction, decisionTool,
                    tappedEl?.index ?: args.optInt("index", -1),
                    tappedEl?.label ?: args.optString("expect", ""),
                    host, host?.let { siteWorkflows[it] },
                    sums, snap.map { it.label },
                    fieldHasLink = fieldHasLink,
                    hasInputField = inputs.isNotEmpty(),
                    taskLinkKnown = taskLink.isNotBlank(),
                )
                when (decision.action) {
                    GeminiLiveProtocol.SiteAction.TAP_DOWNLOAD_INSTEAD -> {
                        if (observedDownloadingNow(snap.map { it.label } + allElementTexts())) {
                            GeminiLiveLog.log(
                                "Per-site guard: download progress observed, TAP_DOWNLOAD_INSTEAD skipped",
                            )
                        } else {
                            GeminiLiveLog.log(
                                "Per-site guard: purani jagah click roka, " +
                                    "samne download index=" +
                                    decision.downloadIndex,
                            )
                            val r = tapElement(
                                decision.downloadIndex, longPress = false,
                                expect = "download",
                            )
                            if (!GeminiLiveProtocol.isToolFailureOrBlock(r)) {
                                siteWorkflows =
                                    GeminiLiveProtocol.recordSiteStep(
                                        siteWorkflows, host,
                                        GeminiLiveProtocol.SiteStep
                                            .DOWNLOAD_CLICK,
                                    )
                            }
                            return decision.message + " Tap result: " + r +
                                " Ab wait_for_download se file verify karo, " +
                                "purani jagah dobara click MANA hai."
                        }
                    }
                    GeminiLiveProtocol.SiteAction.PASTE_FIRST,
                    GeminiLiveProtocol.SiteAction.PASTE_AGAIN -> {
                        GeminiLiveLog.log(
                            "Per-site guard: ${decision.action} " +
                                "host=$host taskLink=" +
                                taskLink.isNotBlank(),
                        )
                        if (taskLink.isBlank()) {
                            return decision.message +
                                " Pehle URL paste karo page ke input " +
                                "box mein, phir submit dabao."
                        }
                        val r = pasteIntoField(taskLink)
                        val ok = !GeminiLiveProtocol.isToolFailureOrBlock(r)
                        if (ok) {
                            siteWorkflows =
                                GeminiLiveProtocol.recordSiteStep(
                                    siteWorkflows, host,
                                    GeminiLiveProtocol.SiteStep.PASTE,
                                )
                        }
                        return decision.message +
                            " Code ne khud URL paste kar diya: " + r +
                            " Ab submit/search dabao, refresh MANA hai."
                    }
                    GeminiLiveProtocol.SiteAction.BLOCK_SUBMIT_AGAIN -> {
                        GeminiLiveLog.log(
                            "Per-site guard: submit dobara roka " +
                                "host=$host",
                        )
                        return decision.message
                    }
                    GeminiLiveProtocol.SiteAction.WAIT_COUNTDOWN -> {
                        val secs = decision.downloadIndex
                            .coerceIn(1, 15)
                        GeminiLiveLog.log(
                            "Countdown wait: ${secs}s, koi tap nahi, " +
                                "phir asal download button khud",
                        )
                        cursor?.setProcessingText("Video downloading...")
                        sleepCancellable((secs + 1) * 1000L)
                        return decision.message + " " +
                            waitForDownload(90, "")
                    }
                    GeminiLiveProtocol.SiteAction.NONE -> Unit
                }
                if (name == "tap_element" || name == "tap_by_label") {
                    GeminiLiveProtocol.wrongDownloadTapBlock(
                        taskInstruction,
                        args.optInt("index", -1),
                        tappedEl?.label ?: args.optString("expect", ""),
                        sums, snap.map { it.label },
                    )?.let { block ->
                        GeminiLiveLog.log("Galat button roka: $block")
                        return block
                    }
                    val qsLabel = tappedEl?.label
                        ?: args.optString("label")
                            .ifBlank { args.optString("expect") }
                    if (GeminiLiveProtocol.isQuickShareLabel(qsLabel) &&
                        listOf("copy", "link", "download")
                            .any { taskInstruction.lowercase().contains(it) }
                    ) {
                        GeminiLiveLog.log(
                            "Quick Share guard: '$qsLabel' roka, " +
                                "exact Copy link khud",
                        )
                        return copyLinkFromSheet(clipboardTextOrOverlayNow(), currentPackage())
                    }
                    GeminiLiveProtocol.refreshTapBlock(
                        tappedEl?.label
                            ?: args.optString("label")
                                .ifBlank { args.optString("expect") },
                        snap.map { it.label },
                        if (taskInstruction.lowercase()
                                .contains("mp3")
                        ) "mp3" else "mp4",
                    )?.let { block ->
                        GeminiLiveLog.log("Refresh loop roka: $block")
                        return block
                    }
                }
            }
            // Model search/enter button khud tap kare to bhi submit
            // record karo, warna URL tap + retype guard ko pata hi
            // nahi chalta tha ke search ho chuki hai. Dobara search
            // button bhi roka.
            if (name in setOf("tap_element", "tap_by_label", "tap")) {
                val targetLabel = args.optString("label")
                    .ifBlank { args.optString("expect") }
                val tappedSnapEl = snapOnce.firstOrNull {
                    it.index == args.optInt("index", -1)
                } ?: GeminiLiveProtocol.resolveLabel(
                    targetLabel, summaries(snapOnce),
                )?.let { t -> snapOnce.firstOrNull { it.index == t.index } }
                val elLabel = tappedSnapEl?.label.orEmpty()
                val elViewId = (tappedSnapEl?.node?.nodeInfo
                    ?.viewIdResourceName ?: "").lowercase()
                val fieldNow = snapOnce.firstOrNull {
                    it.node.nodeInfo.isEditable &&
                        it.label.isNotBlank()
                }?.label?.trim().orEmpty()
                // Suggestion row tap bhi submit hai: pehle sirf
                // exact search/enter label record hota tha, model
                // suggestion tap karke results par jata to guards
                // ko submit ka pata hi nahi chalta tha.
                val suggestionTap = tappedSnapEl != null &&
                    !tappedSnapEl.node.nodeInfo.isEditable &&
                    fieldNow.isNotBlank() &&
                    (elViewId.contains("suggestion") ||
                        elViewId.contains("autocomplete") ||
                        GeminiLiveProtocol.sameNormalizedQuery(elLabel, fieldNow) ||
                        (isSoftKeyboardOpen() &&
                            !GeminiLiveProtocol.hasVideoResultMetadata(elLabel) &&
                            elLabel.startsWith(fieldNow, true)))
                val searchBtn = suggestionTap ||
                    listOf(targetLabel, elLabel).any {
                        it.trim().lowercase() in setOf(
                            "search", "enter", "go", "search button",
                        )
                    }
                if (searchBtn) {
                    val fieldText = fieldNow.ifBlank {
                        if (suggestionTap) elLabel.trim() else ""
                    }
                    val since = System.currentTimeMillis() - lastEnterAtMs
                    if (GeminiLiveProtocol.duplicateSearchSubmit(
                            lastEnterText, fieldText, since,
                        )
                    ) {
                        GeminiLiveLog.log(
                            "Search button dobara roka: submit ke " +
                                "${since}ms baad",
                        )
                        return "SEARCH DOBARA ROKA: '$lastEnterText' " +
                            "search submit ho chuki hai. Results ka " +
                            "wait karo, URL/search par dobara tap ya " +
                            "wahi query type mat karo."
                    }
                    if (fieldText.isNotBlank()) {
                        lastEnterText = fieldText
                        lastEnterAtMs = System.currentTimeMillis()
                        GeminiLiveLog.log(
                            "Search button tap record: query='$fieldText'",
                        )
                    }
                }
            }
            // recentSubmitBarTapBlock asal mein call karo (pehle
            // bana hua tha, call nahi hota tha: YouTube bar dobara
            // khul kar atak jata tha).
            if (name in setOf(
                    "tap_element", "tap_by_label", "tap",
                    "long_press_element",
                )
            ) {
                val submitAt = maxOf(lastEnterAtMs, playSearchSubmittedAtMs)
                val submittedText = lastEnterText.ifBlank { playSearchQuery }
                val el = snapOnce.firstOrNull {
                    it.index == args.optInt("index", -1)
                } ?: GeminiLiveProtocol.resolveLabel(
                    args.optString("label"), summaries(snapOnce),
                )?.let { s -> snapOnce.firstOrNull { it.index == s.index } }
                    ?: if (name == "tap") {
                        val tx = GeminiLiveProtocol.relativeToPixel(
                            args.optInt("x"), screenW,
                        )
                        val ty = GeminiLiveProtocol.relativeToPixel(
                            args.optInt("y"), screenH,
                        )
                        snapOnce.filter {
                            val r = it.intRect()
                            tx in r.left..r.right && ty in r.top..r.bottom
                        }.minByOrNull {
                            val r = it.intRect()
                            (r.right - r.left).toLong() *
                                (r.bottom - r.top).toLong()
                        }
                    } else null
                val argLabel = args.optString("label")
                    .ifBlank { args.optString("expect") }
                val barEl = el ?: snapOnce.firstOrNull {
                    (it.node.nodeInfo.isEditable &&
                        (it.label.equals(submittedText, true) ||
                            GeminiLiveProtocol.isSearchBarElement(
                                it.label,
                                it.node.nodeInfo.viewIdResourceName,
                                true,
                            ))) ||
                        GeminiLiveProtocol.isLikelyQueryDisplayBar(
                            GeminiLiveProtocol.ElementSummary(
                                index = it.index,
                                label = it.label,
                                className = it.node.nodeInfo.className?.toString().orEmpty(),
                                editable = it.node.nodeInfo.isEditable,
                                scrollable = it.node.nodeInfo.isScrollable,
                                viewId = it.node.nodeInfo.viewIdResourceName,
                                rect = it.intRect(),
                                clickable = it.node.nodeInfo.isClickable,
                                enabled = it.node.nodeInfo.isEnabled,
                            ),
                            submittedText, screenH,
                        )
                }
                val coordInBar = if (name == "tap" && barEl != null) {
                    val tx = GeminiLiveProtocol.relativeToPixel(
                        args.optInt("x"), screenW,
                    )
                    val ty = GeminiLiveProtocol.relativeToPixel(
                        args.optInt("y"), screenH,
                    )
                    val br = barEl.intRect()
                    tx in br.left..br.right && ty in br.top..br.bottom
                } else false
                if (submitAt > 0 && barEl != null &&
                    (el != null || coordInBar ||
                        argLabel.equals(submittedText, true) ||
                        argLabel.equals("search", true))
                ) {
                    GeminiLiveProtocol.recentSubmitBarTapBlock(
                        taskInstruction.ifBlank { lastUserInstruction },
                        barEl.label,
                        barEl.node.nodeInfo.viewIdResourceName,
                        barEl.node.nodeInfo.isEditable,
                        System.currentTimeMillis() - submitAt,
                        submittedText,
                        GeminiLiveProtocol.pickPlayResult(
                            summaries(snapOnce), submittedText, screenH,
                        ),
                        targetRect = barEl.intRect(),
                        screenH = screenH,
                    )?.let { block ->
                        GeminiLiveLog.log("Search bar guard: $block")
                        val playRes = deterministicPlayAfterSearch(submittedText, false)
                        return if (playRes.contains("PLAY HO GAYA", true)) {
                            "AUTO-REDIRECT OK: $playRes"
                        } else {
                            block + playRes
                        }
                    }
                }
            }
            // Search submit ke foran baad URL/search bar par tap
            // wahi second mein purana chakkar hai: roko, results
            // ka wait / deterministic play khud hoga.
            if (name in setOf(
                    "tap_element", "tap_by_label", "tap",
                    "long_press_element",
                )
            ) {
                val tappedEl = snapOnce.firstOrNull {
                    it.index == args.optInt("index", -1)
                } ?: GeminiLiveProtocol.resolveLabel(
                    args.optString("label"), summaries(snapOnce),
                )?.let { t ->
                    snapOnce.firstOrNull { it.index == t.index }
                } ?: snapOnce.firstOrNull {
                    it.label.equals(
                        args.optString("label"), ignoreCase = true,
                    ) || it.label.equals(
                        args.optString("expect"), ignoreCase = true,
                    )
                } ?: if (name == "tap") {
                    // Coordinate (mouse) tap: point ke neeche sab se
                    // chhota node. Pehle ye guard se nikal jata tha
                    // aur URL par dobara click ho jata tha.
                    val tx = GeminiLiveProtocol.relativeToPixel(
                        args.optInt("x"), screenW,
                    )
                    val ty = GeminiLiveProtocol.relativeToPixel(
                        args.optInt("y"), screenH,
                    )
                    snapOnce.filter {
                        val r = it.intRect()
                        tx in r.left..r.right && ty in r.top..r.bottom
                    }.minByOrNull {
                        val r = it.intRect()
                        (r.right - r.left).toLong() *
                            (r.bottom - r.top).toLong()
                    }
                } else null
                // YouTube offline download/save block across ALL tap routes
                // (including coordinate taps) -> redirect directly to Chrome -> Gallery.
                val ytDlLabel = tappedEl?.label
                    ?: args.optString("label").ifBlank { args.optString("expect") }
                val ytDlViewId = tappedEl?.node?.nodeInfo?.viewIdResourceName
                maybeRedirectYouTubeOfflineDownload(ytDlLabel, ytDlViewId)?.let { return it }
                val sinceEnter = System.currentTimeMillis() - lastEnterAtMs
                if (tappedEl != null && lastEnterAtMs > 0 &&
                    sinceEnter in 0..30000 &&
                    (tappedEl.node.nodeInfo.isEditable ||
                        GeminiLiveProtocol.isUrlOrSearchBarTap(
                            tappedEl.label,
                            tappedEl.node.nodeInfo.viewIdResourceName,
                            lastEnterText,
                        ) ||
                        GeminiLiveProtocol.isLikelyQueryDisplayBar(
                            GeminiLiveProtocol.ElementSummary(
                                index = tappedEl.index,
                                label = tappedEl.label,
                                className = tappedEl.node.nodeInfo.className?.toString().orEmpty(),
                                editable = tappedEl.node.nodeInfo.isEditable,
                                scrollable = tappedEl.node.nodeInfo.isScrollable,
                                viewId = tappedEl.node.nodeInfo.viewIdResourceName,
                                rect = tappedEl.intRect(),
                                clickable = tappedEl.node.nodeInfo.isClickable,
                                enabled = tappedEl.node.nodeInfo.isEnabled,
                            ),
                            lastEnterText.ifBlank { playSearchQuery },
                            screenH,
                        ) ||
                        args.optString("label").equals(
                            lastEnterText, ignoreCase = true,
                        ) ||
                        args.optString("expect").equals(
                            lastEnterText, ignoreCase = true,
                        ))
                ) {
                    GeminiLiveLog.log(
                        "URL bar tap roka: search submit ke " +
                            "${sinceEnter}ms baad '${tappedEl.label}'",
                    )
                    val playStep = deterministicPlayAfterSearch(
                        lastEnterText.ifBlank { playSearchQuery }, false,
                    )
                    return if (playStep.contains("PLAY HO GAYA", true)) {
                        "AUTO-REDIRECT OK: $playStep"
                    } else {
                        "URL/SEARCH BAR TAP ROKA: search ho " +
                            "chuki hai, dobara URL par tap mat karo. " +
                            "Results ka wait karo, best result tap karo." +
                            playStep
                    }
                }
            }
            toolResult = when (name) {
                "tap_by_label" -> {
                    val label = args.optString("label", "")
                    var fresh = captureSnapshotFresh()
                    var resolution = SemanticScreenEngine.resolveSemantic(
                        label, summaries(fresh),
                    )
                    // Target button below-fold ho to slow scroll
                    // karke dhundo, foran LABEL NAHI MILA mat bolo
                    // (1080p option find_on_page ke baad bhi miss).
                    val scrollSearchWanted =
                        GeminiLiveProtocol.visibleTargetLabel(
                            taskInstruction, listOf(label),
                        ) != null ||
                            label.lowercase().startsWith("select ")
                    if (resolution is
                        SemanticScreenEngine.SemanticResolution.NotFound &&
                        scrollSearchWanted
                    ) {
                        repeat(4) {
                            if (resolution !is
                                SemanticScreenEngine.SemanticResolution.NotFound
                            ) return@repeat
                            runCatching {
                                scrollTool(
                                    "down", -1, "dhundo",
                                    allowTargetTap = false,
                                )
                            }
                            sleepCancellable(450)
                            fresh = captureSnapshotFresh()
                            resolution =
                                SemanticScreenEngine.resolveSemantic(
                                    label, summaries(fresh),
                                )
                        }
                    }
                    val finalResolution = resolution
                    val target = when (finalResolution) {
                        is SemanticScreenEngine.SemanticResolution.Found -> {
                            if (finalResolution.ambiguousCount > 1) {
                                GeminiLiveLog.log(
                                    "Semantic resolve: '$label' ke " +
                                        "${finalResolution.ambiguousCount} exact " +
                                        "match, sab se upar wala " +
                                        "${finalResolution.element.index}",
                                )
                            }
                            finalResolution.element
                        }
                        is SemanticScreenEngine.SemanticResolution.Ambiguous -> {
                            GeminiLiveLog.log(
                                "Semantic resolve: '$label' ambiguous " +
                                    "${finalResolution.candidates.size} match, " +
                                    "tap roka",
                            )
                            return "AMBIGUOUS: '$label' ke " +
                                "${finalResolution.candidates.size} button hain, " +
                                "galat wala nahi dabaoon ga. FRESH " +
                                "SEMANTIC LIST:\n" +
                                compactListText(summaries(fresh))
                        }
                        SemanticScreenEngine.SemanticResolution.NotFound ->
                            null
                    }
                    if (target == null) {
                        GeminiLiveLog.log(
                            "tap_by_label: '$label' fresh tree mein safe match nahi",
                        )
                        "LABEL NAHI MILA: '$label' fresh screen par safe match nahi, tap nahi kiya. FRESH SEMANTIC LIST:\n" +
                            compactListText(summaries(fresh))
                    } else {
                        val el = fresh.firstOrNull { it.index == target.index }
                        if (el == null) {
                            "LABEL NAHI MILA: '$label' disappear ho gaya. FRESH SEMANTIC LIST:\n" +
                                compactListText(summaries(fresh))
                        } else {
                            GeminiLiveLog.log(
                                "tap_by_label: '$label' -> ${target.index}:'${target.label}'",
                            )
                            tapResolvedElement(el, fresh, label, longPress = false)
                        }
                    }
                }
                "tap_element" -> tapElement(
                    args.optInt("index", -1), longPress = false,
                    expect = args.optString("expect", ""),
                )
                "zoom_crop" -> zoomCrop(args.optInt("index", -1))
                "long_press_element" -> tapElement(args.optInt("index", -1), longPress = true)
                "tap" -> run {
                    if (!args.has("x") || !args.has("y")) {
                        return@run "tap fail: x aur y coordinates zaroori hain"
                    }
                    val freshMap = snapOnce.associate {
                        it.index to (it.label to it.intRect())
                    }
                    if (GeminiLiveProtocol.screenShiftedSinceSent(
                            lastSentSnapshot, freshMap,
                        )
                    ) {
                        GeminiLiveLog.log(
                            "Coord tap roka: keyboard/screen shift se " +
                                "purani jagah stale hai, fresh list bheji",
                        )
                        sendElementList(
                            GeminiLiveProtocol.ElementUpdateTrigger
                                .SCREEN_CHANGE, force = true,
                        )
                        return@run "screen shift ho gayi hai (keyboard " +
                            "khula hoga), purane coordinate par tap nahi " +
                            "kiya. Fresh element list dekh kar index se " +
                            "tap karo"
                    }
                    // Frame is the full real display (incl. status/nav bars), so
                    // 0-1000 maps directly onto screenW/screenH pixels.
                    val x = GeminiLiveProtocol.relativeToPixel(args.optInt("x"), screenW)
                    val y = GeminiLiveProtocol.relativeToPixel(args.optInt("y"), screenH)
                    val nodeAt = snapOnce.filter { val r = it.intRect(); x in r.left..r.right && y in r.top..r.bottom }
                        .minByOrNull { val r = it.intRect(); (r.right - r.left).toLong() * (r.bottom - r.top).toLong() }
                    nodeAt?.let {
                        maybeRedirectYouTubeOfflineDownload(
                            it.label, it.node.nodeInfo.viewIdResourceName,
                        )?.let { redir -> return@run redir }
                    }
                    // FINAL layer: reuse already-captured snapshot AND resolved nodeAt.
                    finalSearchBarBlock(nodeAt, x, y, snapOnce)?.let { block ->
                        GeminiLiveLog.log("Final search bar guard: $block")
                        val playRes = deterministicPlayAfterSearch(
                            lastEnterText.ifBlank { playSearchQuery }, false,
                        )
                        return@run if (playRes.contains("PLAY HO GAYA", true)) {
                            "AUTO-REDIRECT OK: $playRes"
                        } else {
                            block + playRes
                        }
                    }
                    val before = screenHash()
                    cursor?.moveToAndPulse(x, y)
                    var ok = nodeAt?.let {
                        runCatching { it.node.nodeInfo.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                    } ?: false
                    if (!ok) ok = dispatchGestureAwait(x, y, x, y, GeminiLiveProtocol.TAP_DURATION_MS)
                    if (!ok) {
                        Thread.sleep(60)
                        ok = dispatchGestureAwait(x, y, x, y, GeminiLiveProtocol.TAP_DURATION_MS)
                    }
                    val changed = if (ok) waitForScreenChange(before, 280) else false
                    GeminiLiveLog.log(
                        "Tap coord (${args.optInt("x")},${args.optInt("y")}) -> " +
                            "px($x,$y) gesture=${if (ok) "completed" else "cancelled"} " +
                            "screenChanged=$changed",
                    )
                    if (ok) "tapped" else "tap failed (gesture cancelled)"
                }
                "type_text" -> {
                    val typedArg = args.optString("text")
                    val activeTask = taskInstruction.ifBlank { lastUserInstruction }
                    val lastQ = lastEnterText.ifBlank { playSearchQuery }
                    val lastAt = maxOf(lastEnterAtMs, playSearchSubmittedAtMs)
                    val window = if (GeminiLiveProtocol.isPlayCommand(activeTask)) 90_000L else 30_000L
                    GeminiLiveProtocol.sameQueryRetypeBlock(
                        typedArg, lastQ, System.currentTimeMillis() - lastAt,
                        windowMs = window,
                    ) ?: GeminiLiveProtocol.retypeBlock(
                        activeTask, typedArg, currentPackage(),
                        playSearchSubmittedAtMs > 0 || lastEnterAtMs > 0,
                    ) ?: typeText(
                        typedArg,
                        if (args.has("submit")) args.optBoolean("submit") else null,
                        if (args.has("clear")) args.optBoolean("clear") else true,
                    )
                }
                "tap_send" -> tapSend()
                "press_enter" -> {
                    val enterRes = pressEnter("search")
                    if (GeminiLiveProtocol.isToolFailureOrBlock(enterRes)) enterRes
                    else enterRes + deterministicPlayAfterSearch("", true)
                }
                "ime_action" -> {
                    val action = args.optString("action", "search")
                    val enterRes = pressEnter(action)
                    if (GeminiLiveProtocol.isToolFailureOrBlock(enterRes)) enterRes
                    else enterRes + deterministicPlayAfterSearch("", true)
                }
                "scroll" -> scrollTool(
                    args.optString("direction", "down"), args.optInt("index", -1),
                    args.optString("amount", "bara"),
                )
                "open_settings" -> openSettings(args.optString("section"))
                "scroll_horizontal" -> horizontalScrollTool(
                    args.optString("direction", "left"),
                    args.optInt("index", -1),
                    args.optString("amount", "bara"),
                    args.optString("target", ""),
                )
                "show_gif" -> showGifTool(args.optString("query"))
                "ask_user" -> askUserTool(
                    args.optString("question"),
                    args.optString("options"),
                )
                "swipe" -> {
                    if (!args.has("x1") || !args.has("y1") ||
                        !args.has("x2") || !args.has("y2")
                    ) {
                        "swipe fail: x1, y1, x2, y2 coordinates zaroori hain"
                    } else {
                        val x1 = GeminiLiveProtocol.relativeToPixel(args.optInt("x1"), screenW)
                        val y1 = GeminiLiveProtocol.relativeToPixel(args.optInt("y1"), screenH)
                        val x2 = GeminiLiveProtocol.relativeToPixel(args.optInt("x2"), screenW)
                        val y2 = GeminiLiveProtocol.relativeToPixel(args.optInt("y2"), screenH)
                        cursor?.followSwipe(x1, y1, x2, y2, 180)
                        val ok = dispatchGestureAwait(x1, y1, x2, y2, 200)
                        if (ok) "swiped" else "swipe failed"
                    }
                }
                "press_back" -> GeminiLiveProtocol.pressBackBlock(
                    taskInstruction.ifBlank { lastUserInstruction },
                    captureSnapshotFresh().map { it.label },
                    msSinceSearchSubmit =
                        System.currentTimeMillis() - lastEnterAtMs,
                    keyboardOpen = isSoftKeyboardOpen(),
                    currentPackage = currentPackage(),
                )
                    ?: if (GestureController.performGlobalAction(
                            AccessibilityService.GLOBAL_ACTION_BACK,
                        )
                    ) "back pressed" else "back failed"
                "press_home" ->
                    if (GestureController.performGlobalAction(
                            AccessibilityService.GLOBAL_ACTION_HOME,
                        )
                    ) "home pressed" else "home failed"
                "open_app" -> openApp(args.optString("name"))

                "copy_video_link" -> copyVideoLink()
                "download_video" -> downloadVideo(args.optString("format","mp4"))
                "solve_quiz" -> solveQuiz(args.optString("question"), args.optString("options"))
                "get_screen_elements" -> {
                    if (ownScreenSuppressed()) {
                        maybeReturnToTaskApp()
                        "APNI APP SAMNE HAI: ye task ki screen nahi, " +
                            "is ke elements ignore karo. Task wali app " +
                            "khol kar wahin kaam continue karo, done " +
                            "mat bolo."
                    } else {
                        frameExplicitCheck = true
                        elementListText(captureSnapshotFresh())
                    }
                }
                "wait" -> {
                    // Download page par khali wait mana: Preparing ke
                    // baad Download Now khud tap + file verify.
                    val dl = taskInstruction.lowercase().let {
                        it.contains("download") || it.contains("video save")
                    }
                    if (dl && GeminiLiveProtocol.isBrowserPackage(
                            currentPackage(),
                        )
                    ) {
                        waitForDownload(60, "")
                    } else {
                        sleepCancellable(
                            args.optInt("seconds", 2).coerceIn(1, 10) * 1000L,
                        )
                        "waited"
                    }
                }
                "take_screenshot" -> takeScreenshot()
                "open_notifications" -> globalAction(
                    AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS, "notifications",
                )
                "open_quick_settings" -> globalAction(
                    AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS, "quick settings",
                )
                "press_recents" -> globalAction(
                    AccessibilityService.GLOBAL_ACTION_RECENTS, "recents",
                )
                "press_power" -> lockScreen()
                "verify_fields" -> verifyFields()
                "fill_form" -> fillForm(args.optString("fields"))
                "set_brightness" -> setBrightness(
                    if (args.has("level")) args.optInt("level") else null,
                    args.optString("direction"),
                )
                "set_slider" -> setSliderTool(
                    args.optInt("percent", -1),
                    args.optString("name"), args.optInt("index", -1),
                )
                "volume_up" -> adjustVolume(AudioManager.ADJUST_RAISE, "volume up")
                "volume_down" -> adjustVolume(AudioManager.ADJUST_LOWER, "volume down")
                "volume_mute" -> adjustVolume(AudioManager.ADJUST_TOGGLE_MUTE, "mute toggle")
                "flashlight" -> setFlashlight(args.optBoolean("on", true))
                "clipboard_set" -> clipboardSet(args.optString("text"))
                "clipboard_get" -> clipboardGet()
                "paste" -> GeminiLiveProtocol.sameQueryRetypeBlock(
                    args.optString("text"),
                    lastEnterText.ifBlank { playSearchQuery },
                    System.currentTimeMillis() - maxOf(lastEnterAtMs, playSearchSubmittedAtMs),
                    windowMs = if (GeminiLiveProtocol.isPlayCommand(
                            taskInstruction.ifBlank { lastUserInstruction },
                        )
                    ) 90_000L else 30_000L,
                ) ?: pasteIntoField(args.optString("text"))
                "select_all" -> selectAllInField()
                "copy_selection" -> fieldAction(
                    AccessibilityNodeInfo.ACTION_COPY, "copy selection",
                )
                "pinch_zoom" -> pinchZoom(args)
                "drag" -> dragCoords(args)
                "drag_element" -> dragElement(
                    args.optInt("index", -1), args.optString("direction", "down"),
                )
                "open_url" -> openUrl(args.optString("url"))
                "dial_number" -> dialNumber(args.optString("number"))
                "share_text" -> shareText(args.optString("text"))
                "set_alarm" -> setAlarm(
                    args.optInt("hour", -1), args.optInt("minute", -1),
                    args.optString("label"),
                )
                "set_timer" -> setTimer(
                    args.optInt("seconds", 0), args.optString("label"),
                )
                "wake_screen" -> wakeScreen()
                "toggle_quick_setting" -> toggleQuickSetting(
                    args.optString("tile"),
                    if (args.has("on")) args.optBoolean("on") else null,
                )
                "wifi_panel" -> openWifiPanel()
                "bluetooth_panel" -> openBluetoothPanel()
                "dismiss_popup" -> dismissPopup()
                "close_ad_tab" -> closeAdTabTool()
                "wait_for_load" -> waitForLoad(
                    args.optInt("timeout_sec", 15),
                )
                "select_option" -> selectOption(
                    args.optString("option"), args.optInt("index", -1),
                )
                "find_on_page" -> findOnPage(args.optString("text"))
                "browser_menu" -> browserMenu(args.optString("action"))
                "check_captcha" -> checkCaptcha()
                "upload_file" -> uploadFile(args.optString("name"))
                "wait_for_download" -> waitForDownload(
                    args.optInt("timeout_sec", 120),
                    args.optString("name_hint"),
                )
                "download_current_image" -> downloadCurrentImage()
                "share_latest_image" -> shareLatestImage(
                    args.optString("app"), args.optString("to"),
                    args.optString("text"),
                )
                "attach_exact_image" -> shareLatestImage(
                    args.optString("app"), args.optString("to"),
                    args.optString("prompt"), exactPhotoOnly = true,
                )
                "take_photo" -> takePhoto()
                "flip_camera" -> flipCamera()
                "split_screen" -> splitScreen()
                "calculate" -> calculate(args.optString("expression"))
                "read_screen" -> readScreenTool()
                "show_answer" -> showAnswerTool(
                    args.optString("text"), args.optString("title"),
                )
                "save_answer" -> saveAnswerTool()
                "share_answer" -> shareAnswerTool()
                "adjust_cursor_size" -> adjustCursorSize(args.optString("direction"))
                "draw_text" -> drawText(args)
                "player_speed" -> playerSpeed(args.optString("value", "2"))
                "draw_circle" -> drawCircle(args)
                "draw_arrow" -> drawArrowLine(args, arrow = true)
                "draw_line" -> drawArrowLine(args, arrow = false)
                "clear_drawings" -> {
                    drawing?.clear()
                    gifOverlay?.hide()
                    "drawing mita di"
                }
                "save_annotated_screenshot" -> saveAnnotatedScreenshot()
                "switch_keyboard" -> switchKeyboard(args.optString("to", "user"))
                "set_processing_text" -> {
                    val clean = GeminiLiveProtocol
                        .sanitizeProcessingText(args.optString("text"))
                    if (clean != null) {
                        cursor?.setProcessingText(clean)
                        "processing text: $clean"
                    } else {
                        "processing text reject: aage/peeche/tap wali " +
                            "baat nahi, asal kaam likho jaisay " +
                            "'Video downloading...'"
                    }
                }
                "done" -> "done: ${args.optString("summary")}"
                else -> "unknown tool: $name"
            }
            toolResult
        } catch (e: Exception) {
            toolResult = "error: ${GeminiLiveProtocol.errorText(e)}"
            toolResult
        } finally {
            if (service == null && name != "done" && name != "wait") {
                // result already reflects failure paths; nothing extra
            }
            // No blind settle sleep: performTap/workflows verify their
            // own postcondition event-driven, and appendFreshScreen
            // captures the fresh tree immediately. A dialog arriving
            // later is caught by the screen-change event push.
            toolRunning.set(false)
            // Fresh screen caller toolResponse ke sath bhejta hai
            // (appendFreshScreen); yahan silent duplicate nahi bhejna.
        }
        return result
    }

    /**
     * Event-driven screen-change wait: only walks the accessibility tree when
     * an accessibility event arrived (screenEventSeq changed), the foreground
     * package changed, or a 90ms fallback interval elapsed. Cuts ~90% of
     * redundant Binder IPC while detecting real UI changes immediately.
     */
    private fun waitForScreenChange(beforeHash: Int, timeoutMs: Long): Boolean {
        val startMs = System.currentTimeMillis()
        val startPkg = currentPackage()
        var seenSeq = screenEventSeq.get()
        while (true) {
            val elapsed = System.currentTimeMillis() - startMs
            if (elapsed >= timeoutMs) break
            // Sleep on the event lock: an accessibility event wakes us
            // immediately; the bounded fallback only covers apps that
            // emit no event (canvas/WebView).
            val waitMs = SemanticScreenEngine.nextWaitMs(
                eventArrived = false,
                elapsedMs = elapsed,
                timeoutMs = timeoutMs,
            )
            synchronized(screenEventLock) {
                if (screenEventSeq.get() == seenSeq && waitMs > 0L) {
                    runCatching { screenEventLock.wait(waitMs) }
                }
            }
            if (currentPackage() != startPkg) return true
            val seqNow = screenEventSeq.get()
            val eventArrived = seqNow != seenSeq
            seenSeq = seqNow
            if (eventArrived ||
                System.currentTimeMillis() - startMs >= timeoutMs
            ) {
                if (screenHash() != beforeHash) return true
                if (!eventArrived) break
            } else if (screenHash() != beforeHash) {
                // Fallback interval elapsed with no event: one tree
                // check, then keep waiting on events.
                return true
            }
        }
        return screenHash() != beforeHash
    }

    /**
     * Condition wait on accessibility events (browser-grade): check
     * the real postcondition when an event arrives, bounded fallback
     * for event-less apps, hard cap at timeoutMs. Replaces blind
     * settle sleeps where the success signal is observable.
     */
    private fun waitForCondition(
        timeoutMs: Long,
        condition: () -> Boolean,
    ): Boolean {
        val startMs = System.currentTimeMillis()
        var seenSeq = screenEventSeq.get()
        while (true) {
            if (runCatching { condition() }.getOrDefault(false)) {
                return true
            }
            val elapsed = System.currentTimeMillis() - startMs
            if (elapsed >= timeoutMs || isTaskCancelled()) break
            val waitMs = SemanticScreenEngine.nextWaitMs(
                eventArrived = false,
                elapsedMs = elapsed,
                timeoutMs = timeoutMs,
            )
            synchronized(screenEventLock) {
                if (screenEventSeq.get() == seenSeq && waitMs > 0L) {
                    runCatching { screenEventLock.wait(waitMs) }
                }
            }
            seenSeq = screenEventSeq.get()
        }
        return runCatching { condition() }.getOrDefault(false)
    }

    /** Settings section direct kholo, fallback Settings home + search hint. */
    private fun openSettings(section: String): String {
        expectedPackage = "com.android.settings"
        val action = GeminiLiveProtocol.settingsActionFor(section)
        val ok = runCatching {
            startActivity(
                Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            true
        }.getOrDefault(false)
        if (ok) {
            GeminiLiveLog.log("Tool open_settings $section -> $action")
            waitForCondition(1200) {
                currentPackage()?.contains("settings") == true &&
                    captureSnapshot().isNotEmpty()
            }
            return "$section settings khul gayi, screen dekh kar agla " +
                "option chuno; na mile to Settings search mein " +
                "'$section' likho"
        }
        val fallback = runCatching {
            startActivity(
                Intent(android.provider.Settings.ACTION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            true
        }.getOrDefault(false)
        GeminiLiveLog.log(
            "Tool open_settings $section fail, fallback settings home=$fallback",
        )
        return if (fallback) {
            "Settings khul gayi, upar search bar mein '$section' likh kar dhundo"
        } else {
            "settings kholna fail"
        }
    }

    /**
     * Fast scroll: default 'bara' fling ~75% screen 200ms mein, 'chhota'
     * ~35% 160ms. Pehle 40% distance 300ms tha, isi liye slow lagta tha.
     * Repeated scroll bina lamba wait: screen-change check sirf 150ms.
     */
    private fun scrollTool(
        direction: String,
        index: Int,
        amount: String = "bara",
        allowTargetTap: Boolean = true,
    ): String {
        val dir = direction.trim().lowercase()
        // Target option (MP3 waghera) samne ho to scroll band,
        // exact tap. Scroll karte rehne se select nahi hota tha.
        if (allowTargetTap) run {
            val snap = captureSnapshot()
            val targetLabel = GeminiLiveProtocol.visibleTargetLabel(
                taskInstruction, snap.map { it.label })
            val target = targetLabel?.let { tl ->
                snap.firstOrNull {
                    it.label == tl && it.node.nodeInfo.isClickable && it.node.nodeInfo.isEnabled
                }
            }
            if (target != null) {
                val blocked = GeminiLiveProtocol.commandPlaceViolation(
                    taskInstruction, currentPackage(), target.label,
                ) ?: GeminiLiveProtocol.wrongDownloadTapBlock(
                    taskInstruction, target.index, target.label, summaries(snap),
                ) ?: GeminiLiveProtocol.wrongPlatformTargetBlock(
                    taskInstruction, target.label, adState.original?.host,
                )
                if (blocked != null) {
                    GeminiLiveLog.log("Scroll target guard roka: $blocked")
                    return blocked
                }
                if (GeminiLiveProtocol.needsConfirmation(target.label) &&
                    !confirmWithUser("Ye action confirm karo: \"${target.label}\" tap karun?")
                ) {
                    return "user ne mana kar diya"
                }
                GeminiLiveLog.log(
                    "Scroll roka: target '${target.label}' samne " +
                        "hai index ${target.index}, exact tap")
                val tap = performTap(
                    target, longPress = false,
                    logPrefix = "Target option")
                return "TARGET SAMNE THA, scroll nahi kiya, " +
                    "'${target.label}' exact tap kiya: $tap. " +
                    "Ab verify karo select hua ya nahi."
            }
        }
        val started = System.currentTimeMillis()
        // Safe scroll area: keyboard ke buttons aur bottom toolbar/
        // ribbon (MS Word options) par swipe kabhi nahi. Requested
        // index chhota button/toolbar ho to asal content area chuno.
        val scrollSnap = captureSnapshotFresh()
        val kbTop = keyboardTop()
        val viewport = GeminiLiveProtocol.chooseScrollViewport(
            scrollSnap.map {
                GeminiLiveProtocol.ScrollCandidate(
                    index = it.index,
                    label = it.label,
                    className = it.node.className,
                    viewId = it.node.nodeInfo.viewIdResourceName,
                    rect = it.intRect(),
                    scrollable = it.node.nodeInfo.isScrollable,
                    editable = it.node.nodeInfo.isEditable,
                )
            },
            requestedIndex = index,
            screenW = screenW,
            screenH = screenH,
            keyboardTop = kbTop,
        )
        val rect = viewport
        GeminiLiveLog.log(
            "Scroll viewport=$viewport keyboardTop=$kbTop " +
                "requestedIndex=$index",
        )
        if (dir == "left" || dir == "right") {
            val horizRect = if (index > 0 &&
                (kbTop == null || rect.centerY < kbTop)
            ) rect else GeminiLiveProtocol.IntRect(
                rect.left, rect.centerY - 40, rect.right,
                rect.centerY + 40,
            )
            val (from, to) = GeminiLiveProtocol.horizontalScrollPoints(
                horizRect, dir, screenW, screenH, amount,
            )
            val duration = GeminiLiveProtocol.scrollDurationMs(amount)
            val before = screenHash()
            cursor?.followSwipe(from.x, from.y, to.x, to.y, duration)
            val ok = dispatchGestureAwait(from.x, from.y, to.x, to.y, duration)
            val changed = waitForScreenChange(before, 150)
            val dist = kotlin.math.abs(to.x - from.x)
            GeminiLiveLog.log(
                "Side scroll $dir amount=$amount dist=${dist}px " +
                    "gesture=${duration}ms total=" +
                    "${System.currentTimeMillis() - started}ms ok=$ok " +
                    "screenChanged=$changed",
            )
            return if (ok) {
                "side scrolled $dir amount=$amount (screenChanged=$changed), " +
                    "nayi element list se matluba tab/option chuno"
            } else {
                "side scroll fail"
            }
        }
        val rawSpec = GeminiLiveProtocol.verticalScrollSpec(
            dir, amount, screenW, screenH, rect,
        )
        // OVERLAP SCROLL button map: dhundo step se pehle ke buttons
        // bhi map mein, taake koi part miss na ho.
        val searchScroll = GeminiLiveProtocol.isSearchScroll(amount)
        // Browser / downloader / search scroll par WebView fling
        // Download ya Convert button miss kara deta hai; ahista 32-38%
        // step aur 430ms duration se OverScroller fling rukti hai.
        val lowInst = (taskInstruction.ifBlank { lastUserInstruction }).lowercase()
        val explicitFast = amount?.trim()?.lowercase() in setOf("tez", "fast", "quick") ||
            lowInst.contains("tez scroll") || lowInst.contains("fast scroll")
        val gentleNeeded = !explicitFast && (
            GeminiLiveProtocol.isBrowserPackage(currentPackage()) ||
                searchScroll ||
                lowInst.contains("download") ||
                lowInst.contains("save") ||
                GeminiLiveProtocol.downloadPlatformOf(lowInst) != null
            )
        val spec = if (gentleNeeded) {
            val containerH = (rect?.let { it.bottom - it.top } ?: screenH)
                .coerceAtLeast(12)
            val maxFrac = if (GeminiLiveProtocol.isSmallScroll(amount)) 0.32 else 0.38
            val clampedDist = (containerH * maxFrac).toInt()
                .coerceAtLeast(12).coerceAtMost(rawSpec.distancePx)
            val midY = (rawSpec.from.y + rawSpec.to.y) / 2
            val down = rawSpec.to.y < rawSpec.from.y
            val newFromY = if (down) midY + clampedDist / 2 else midY - clampedDist / 2
            val newToY = if (down) midY - clampedDist / 2 else midY + clampedDist / 2
            GeminiLiveProtocol.ScrollSpec(
                GeminiLiveProtocol.TapPoint(rawSpec.from.x, newFromY, "scroll"),
                GeminiLiveProtocol.TapPoint(rawSpec.to.x, newToY, "scroll"),
                maxOf(rawSpec.durationMs, 430L),
                kotlin.math.abs(newToY - newFromY),
            )
        } else {
            rawSpec
        }
        if (searchScroll) {
            scrollButtonMap = GeminiLiveProtocol.mergeButtonMap(
                scrollButtonMap,
                captureSnapshot().map {
                    GeminiLiveProtocol.ButtonMapEntry(
                        it.label, it.index, it.intRect(), scrollStepCount,
                    )
                },
            )
        }
        val before = screenHash()
        cursor?.followSwipe(
            spec.from.x, spec.from.y, spec.to.x, spec.to.y, spec.durationMs,
        )
        val ok = dispatchGestureAwait(
            spec.from.x, spec.from.y, spec.to.x, spec.to.y, spec.durationMs,
        )
        val changed = waitForScreenChange(before, 150)
        GeminiLiveLog.log(
            "Scroll $dir amount=$amount dist=${spec.distancePx}px " +
                "gesture=${spec.durationMs}ms total=" +
                "${System.currentTimeMillis() - started}ms ok=$ok " +
                "screenChanged=$changed",
        )
        if (searchScroll && ok) {
            scrollStepCount++
            scrollButtonMap = GeminiLiveProtocol.mergeButtonMap(
                scrollButtonMap,
                captureSnapshot().map {
                    GeminiLiveProtocol.ButtonMapEntry(
                        it.label, it.index, it.intRect(), scrollStepCount,
                    )
                },
            )
            GeminiLiveLog.log(
                "Overlap scroll step $scrollStepCount, button map " +
                    "${scrollButtonMap.size} buttons",
            )
        }
        var changedNow = changed
        if (ok && !changedNow) {
            // Gesture register na ho (Word ribbon/keyboard area jaisi
            // jagah) to asal scrollable container par ACTION_SCROLL.
            val node = scrollSnap
                .filter { it.node.nodeInfo.isScrollable }
                .maxByOrNull {
                    it.intRect().width.toLong() *
                        it.intRect().height.toLong()
                }?.node?.nodeInfo
            if (node != null) {
                val action = if (dir == "up") {
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                } else {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                }
                val acted = runCatching { node.performAction(action) }
                    .getOrDefault(false)
                changedNow = acted && waitForScreenChange(before, 350)
                GeminiLiveLog.log(
                    "Scroll gesture register nahi hua, " +
                        "ACTION_SCROLL acted=$acted changed=$changedNow",
                )
            }
        }
        return if (ok && changedNow) {
            "scrolled $dir amount=$amount (screenChanged=true)" +
                if (searchScroll) {
                    ". " + GeminiLiveProtocol.buttonMapSummary(
                        scrollButtonMap,
                    )
                } else {
                    ""
                }
        } else if (ok) {
            "SCROLL NAHI HUA: screen nahi badli (list ke akhir par " +
                "ho sakta hai ya ye area scrollable nahi). Wahi " +
                "swipe repeat mat karo; fresh screen par asal " +
                "content area ya dusra tareeqa chuno."
        } else {
            "scroll failed"
        }
    }

    /**
     * Paste/type se pehle purana text remove karke verify karo ke
     * field khali hai. Zohaib report: purana prompt rehta tha aur
     * naya usi ke sath paste ho jata tha, input galat ho jata tha.
     */
    private fun clearFieldVerified(
        service: MobilerunAccessibilityService,
        node: AccessibilityNodeInfo,
    ): Boolean {
        val before = effectiveFieldText(node)
        if (before.isEmpty()) return true
        // Select-all + set-text khali, phir read-back.
        runCatching {
            node.performAction(
                AccessibilityNodeInfo.ACTION_SET_SELECTION,
                android.os.Bundle().apply {
                    putInt(
                        AccessibilityNodeInfo
                            .ACTION_ARGUMENT_SELECTION_START_INT, 0,
                    )
                    putInt(
                        AccessibilityNodeInfo
                            .ACTION_ARGUMENT_SELECTION_END_INT,
                        before.length,
                    )
                },
            )
        }
        setTextOnNode(node, "")
        Thread.sleep(120)
        var actual = readBackFieldText(service, node)
        if (actual.isNotEmpty()) {
            // Fallback: select-all + cut.
            runCatching {
                node.performAction(
                    AccessibilityNodeInfo.ACTION_SET_SELECTION,
                    android.os.Bundle().apply {
                        putInt(
                            AccessibilityNodeInfo
                                .ACTION_ARGUMENT_SELECTION_START_INT, 0,
                        )
                        putInt(
                            AccessibilityNodeInfo
                                .ACTION_ARGUMENT_SELECTION_END_INT,
                            actual.length,
                        )
                    },
                )
            }
            runCatching {
                node.performAction(AccessibilityNodeInfo.ACTION_CUT)
            }
            Thread.sleep(120)
            actual = readBackFieldText(service, node)
        }
        val cleared = actual.isEmpty()
        GeminiLiveLog.log(
            "Field clear: purana '${before.take(50)}' remove " +
                "verify=$cleared ab='${actual.take(50)}'",
        )
        return cleared
    }

    /**
     * Paste escalation: 1) screen par Paste button dikhe to tap,
     * 2) field long press -> Paste menu option, 3) clipboard ACTION_PASTE,
     * 4) ACTION_SET_TEXT. Har step ke baad field verify, status asal step.
     * intended khali ho to maujooda clipboard (field badla = kamyabi).
     */
    /** Website paste permission Allow dialog aye to khud Allow tap. */
    private fun handlePastePermission(): Boolean {
        val snap = captureSnapshot()
        val labels = snap.map { it.label }
        if (!GeminiLiveProtocol.isPastePermissionDialog(labels)) {
            return false
        }
        val allow = snap.firstOrNull {
            it.label.trim().lowercase() in
                setOf("allow", "allow paste") &&
                it.node.nodeInfo.isClickable
        } ?: return false
        GeminiLiveLog.log(
            "Paste permission dialog: Allow tap index ${allow.index}")
        performTap(allow, longPress = false, logPrefix = "Paste Allow")
        Thread.sleep(400)
        return true
    }

    private fun pasteEscalation(
        service: MobilerunAccessibilityService,
        target: AccessibilityNodeInfo,
        intended: String,
    ): String? {
        val appendMode =
            GeminiLiveProtocol.wantsAppend(taskInstruction)
        fun verified(): Boolean = waitPasteVerified(
            service, target, intended, appendMode, 450L,
        )
        fun result(how: String): String =
            "$how paste ho gaya, field mein ab hai: " +
                "'${readBackFieldText(service, target)}'"
        val beforeText = effectiveFieldText(target)
        // 1) Direct field paste pehle (har keyboard): clipboard set,
        // selection replace, ACTION_PASTE, read-back. Paste chip ya
        // long-press pehle karne se selection/keyboard disturb hota
        // tha, is liye wo akhri fallback hain.
        if (intended.isNotEmpty()) {
            GeminiLiveLog.log("Paste 1: direct clipboard ACTION_PASTE")
            if (pasteExactText(
                    service, target, intended, appendMode = appendMode,
                )
            ) return result("direct")
            // 2) ACTION_SET_TEXT exact, fresh focused node par:
            // keyboard jo bhi ho (Gboard/Samsung/FreePilot) ye
            // rasta keyboard par depend nahi karta.
            GeminiLiveLog.log("Paste 2: ACTION_SET_TEXT fresh focused")
            val setTarget = focusInputNode(service, target)
            val finalText = if (appendMode && beforeText.isNotEmpty()) {
                beforeText + intended
            } else {
                intended
            }
            if (setTextOnNode(setTarget, finalText) && verified()) {
                return result("set-text se")
            }
            // 3) FreePilot keyboard selected ho to IME commitText,
            // lekin sirf jab input connection usi field ka ho:
            // pehle focus verify, warna commit galat field mein.
            val ime = FreePilotKeyboardIME.getInstance()
            if (ime != null && FreePilotKeyboardIME.isSelected(this) &&
                ime.hasInputConnection()
            ) {
                val imeTarget = focusInputNode(service, target)
                if (imeTarget.isFocused) {
                    GeminiLiveLog.log("Paste 3: FreePilot IME commit")
                    val outcome = ime.inputTextAttempt(
                        intended, clear = !appendMode,
                    )
                    if (outcome == "verified" || verified()) {
                        return result("FreePilot keyboard se")
                    }
                } else {
                    GeminiLiveLog.log(
                        "Paste 3 skip: IME field focus verify nahi",
                    )
                }
            }
        } else {
            // Maujooda clipboard: fresh focused field par
            // direct ACTION_PASTE pehle.
            val clipTarget = focusInputNode(service, target)
            val ok = runCatching {
                clipTarget.performAction(
                    AccessibilityNodeInfo.ACTION_PASTE)
            }.getOrDefault(false)
            if (ok && verified()) return result("direct clipboard")
        }
        // 4) Visible Paste button/chip.
        val pasteBtn = captureSnapshot().firstOrNull {
            val l = it.label.trim().lowercase()
            (l == "paste" || l.startsWith("paste ") ||
                l.contains("chipka")) &&
                it.node.nodeInfo.isClickable
        }
        if (pasteBtn != null) {
            GeminiLiveLog.log(
                "Paste 4: paste button index ${pasteBtn.index} tap")
            performTap(pasteBtn, longPress = false,
                logPrefix = "Paste button")
            sleepCancellable(300)
            if (handlePastePermission()) {
                sleepCancellable(300)
                if (!verified()) {
                    captureSnapshot().firstOrNull {
                        it.label.trim().lowercase() == "paste" &&
                            it.node.nodeInfo.isClickable
                    }?.let {
                        performTap(it, longPress = false,
                            logPrefix = "Paste button dobara")
                        sleepCancellable(300)
                    }
                }
            }
            if (verified()) return result("paste button se")
        }
        // 5) Long-press Paste menu, akhri fallback, fresh bounds.
        val bounds = Rect()
        (freshInputNode(service, target) ?: target)
            .getBoundsInScreen(bounds)
        if (!bounds.isEmpty) {
            cursor?.moveToAndPulse(
                bounds.centerX(), bounds.centerY(), holdMs = 500)
            dispatchGestureAwait(
                bounds.centerX(), bounds.centerY(),
                bounds.centerX(), bounds.centerY(),
                GeminiLiveProtocol.LONG_PRESS_MS,
            )
            sleepCancellable(350)
            val snapMenu = captureSnapshot()
            val menuPaste = snapMenu.firstOrNull {
                val l = it.label.trim().lowercase()
                (l == "paste" || l.startsWith("paste")) &&
                    it.node.nodeInfo.isClickable
            }
            if (menuPaste != null) {
                performTap(menuPaste, longPress = false,
                    logPrefix = "Paste menu")
                sleepCancellable(200)
                if (verified()) return result("long press Paste se")
            } else if (snapMenu.any {
                    it.label.trim().lowercase() in
                        setOf("copy", "cut", "select all", "autofill")
                }
            ) {
                runCatching {
                    GestureController.performGlobalAction(
                        AccessibilityService.GLOBAL_ACTION_BACK)
                }
                sleepCancellable(200)
            }
        }
        return null
    }

    /**
     * Dispatch a gesture and AWAIT its result callback. The old path used a 50ms
     * stroke and trusted dispatchGesture's return value, which only means the
     * gesture was accepted, not that it completed or registered.
     */
    private fun dispatchGestureAwait(
        x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long,
    ): Boolean {
        lastAgentGestureMs = System.currentTimeMillis()
        val service = MobilerunAccessibilityService.getInstance() ?: return false
        val maxX = (screenW - 1).coerceAtLeast(0)
        val maxY = (screenH - 1).coerceAtLeast(0)
        val cx1 = x1.coerceIn(0, maxX)
        val cy1 = y1.coerceIn(0, maxY)
        val cx2 = x2.coerceIn(0, maxX)
        val cy2 = y2.coerceIn(0, maxY)
        // Pinpoint tap for crisp UI/web accuracy; keep natural drift only on camera shutter/flip taps.
        val drift = if (cx1 == cx2 && cy1 == cy2 &&
            durationMs >= GeminiLiveProtocol.CAMERA_TAP_DURATION_MS
        ) {
            GeminiLiveProtocol.TAP_DRIFT_PX
        } else {
            0
        }
        val path = Path().apply {
            moveTo((cx1 - drift).coerceIn(0, maxX).toFloat(), (cy1 - drift).coerceIn(0, maxY).toFloat())
            if (cx1 != cx2 || cy1 != cy2 || drift > 0) {
                lineTo((cx2 + drift).coerceIn(0, maxX).toFloat(), (cy2 + drift).coerceIn(0, maxY).toFloat())
            }
        }
        if (drift > 0) {
            GeminiLiveLog.log(
                "Gesture tap: duration=${durationMs}ms drift=${drift}px " +
                    "at=($cx1,$cy1)",
            )
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        val latch = CountDownLatch(1)
        var completed = false
        val dispatched = runCatching {
            service.dispatchGesture(
                gesture,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(g: GestureDescription?) {
                        completed = true
                        latch.countDown()
                    }

                    override fun onCancelled(g: GestureDescription?) {
                        completed = false
                        latch.countDown()
                    }
                },
                mainHandler,
            )
        }.getOrDefault(false)
        if (!dispatched) return false
        latch.await(durationMs + 1200, TimeUnit.MILLISECONDS)
        return completed
    }


    /** Chhota/unclear button: us hisse ki bari crop frame model ko. */
    private fun zoomCrop(index: Int): String {
        val snapshot = captureSnapshot()
        val element = snapshot.firstOrNull { it.index == index }
            ?: return "element $index nahi mila, get_screen_elements se dekho"
        val bitmap = captureFrameBitmap() ?: return "frame nahi mila"
        var crop: Bitmap? = null
        var scaledCrop: Bitmap? = null
        try {
            // Accessibility bounds are raw display pixels (screenW x screenH),
            // whereas the projection bitmap is downscaled (e.g., 768 x 1706).
            val r = GeminiLiveProtocol.scaleRect(
                element.intRect(), screenW, screenH, bitmap.width, bitmap.height,
            )
            val padX = (r.width * 1.2f).toInt().coerceAtLeast(100)
            val padY = (r.height * 1.2f).toInt().coerceAtLeast(100)
            val left = (r.left - padX).coerceIn(0, (bitmap.width - 1).coerceAtLeast(0))
            val top = (r.top - padY).coerceIn(0, (bitmap.height - 1).coerceAtLeast(0))
            val right = (r.right + padX).coerceIn((left + 1).coerceAtMost(bitmap.width), bitmap.width)
            val bottom = (r.bottom + padY).coerceIn((top + 1).coerceAtMost(bitmap.height), bitmap.height)
            val cropW = (right - left).coerceAtLeast(1)
            val cropH = (bottom - top).coerceAtLeast(1)
            crop = Bitmap.createBitmap(bitmap, left, top, cropW, cropH)
            val scale = 768f / maxOf(cropW, cropH).coerceAtLeast(1)
            val targetW = (cropW * scale).toInt().coerceIn(1, 768)
            val targetH = (cropH * scale).toInt().coerceIn(1, 768)
            scaledCrop = if (targetW == cropW && targetH == cropH) {
                crop
            } else {
                Bitmap.createScaledBitmap(crop, targetW, targetH, true)
            }
            val out = ByteArrayOutputStream()
            scaledCrop.compress(Bitmap.CompressFormat.JPEG, 80, out)
            webSocket?.send(
                GeminiLiveProtocol.realtimeVideo(
                    Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP),
                ),
            )
            GeminiLiveLog.log(
                "Zoom crop: index $index '${element.label}' bara karke bheja",
            )
            return "zoom crop bhej diya index $index '${element.label}' ka. " +
                "Bari tasveer dekh kar faisla karo yehi button hai ya " +
                "dusra candidate tap karo."
        } catch (e: Exception) {
            return "zoom crop fail: ${e.message}"
        } finally {
            if (scaledCrop !== crop && scaledCrop !== bitmap) scaledCrop?.recycle()
            if (crop !== bitmap) crop?.recycle()
            bitmap.recycle()
        }
    }

    @Volatile private var lastDecisionAtMs = 0L
    @Volatile private var decisionFailUntilMs = 0L
    @Volatile private var decisionHttpClient: OkHttpClient? = null

    private fun sharedDecisionClient(): OkHttpClient {
        decisionHttpClient?.let { return it }
        val base = httpClient ?: OkHttpClient()
        return base.newBuilder()
            .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
            .build()
            .also { decisionHttpClient = it }
    }

    /**
     * Decisions API se sahi button (gemini-decision-2): screen
     * image + goal + options, probability se pick. Same API key.
     * Fail/timeout/low-confidence par null = purana tareeqa.
     * RPM 200 hai, phir bhi 300ms gap + fail par 60s band.
     */
    private fun decisionPickButton(
        snapshot: List<SnapshotElement>, expect: String,
    ): Pair<SnapshotElement, GeminiLiveProtocol.DecisionPick>? {
        val now = System.currentTimeMillis()
        if (apiKey.isBlank() || now < decisionFailUntilMs) return null
        if (now - lastDecisionAtMs < 300) return null
        lastDecisionAtMs = now
        return runCatching {
            val sums = summaries(snapshot)
            val allowed = sums.map { it.index }.toSet()
            val frame = captureCleanJpeg(snapshot, 900, 60)
            val b64 = (frame as? FrameCaptureResult.Encoded)?.let {
                Base64.encodeToString(it.jpeg, Base64.NO_WRAP)
            }
            val body = GeminiLiveProtocol.decisionRequest(
                taskInstruction.ifBlank { lastUserInstruction },
                expect.ifBlank { taskInstruction }, sums, b64,
            )
            val client = sharedDecisionClient()
            val req = Request.Builder()
                .url(GeminiLiveProtocol.DECISION_ENDPOINT)
                .header("x-goog-api-key", apiKey)
                .header("Content-Type", "application/json")
                .post(body.toRequestBody(
                    "application/json".toMediaType()))
                .build()
            val started = System.currentTimeMillis()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    GeminiLiveLog.log(
                        "Decision API fail HTTP ${resp.code}, " +
                            "purana tareeqa chalega",
                    )
                    decisionFailUntilMs =
                        System.currentTimeMillis() + 60_000
                    return@runCatching null
                }
                val pick = GeminiLiveProtocol
                    .parseDecisionPick(text, allowedIndices = allowed)
                GeminiLiveLog.log(
                    "Decision API: pick=${pick?.index} " +
                        "prob=${pick?.probability} " +
                        "conf=${pick?.confidence} " +
                        "(${System.currentTimeMillis() - started}ms)",
                )
                if (pick == null || pick.confidence < 0.5) {
                    return@runCatching null
                }
                val el = snapshot.firstOrNull {
                    it.index == pick.index
                } ?: return@runCatching null
                val sum = sums.firstOrNull { it.index == pick.index }
                if (sum != null && !GeminiLiveProtocol.staleCandidateAllowed(expect, sum)) {
                    GeminiLiveLog.log("Decision API pick rejected (disabled/nav-escape): ${el.index} '${el.label}'")
                    return@runCatching null
                }
                el to pick
            }
        }.getOrElse {
            GeminiLiveLog.log(
                "Decision API error: ${it.message}, purana tareeqa",
            )
            decisionFailUntilMs = System.currentTimeMillis() + 60_000
            null
        }
    }

    /** Decision pick ko guards ke sath tap karo. */
    private fun tapDecisionPick(
        snapshot: List<SnapshotElement>, expect: String,
        reason: String,
    ): String? {
        val (el, pick) = decisionPickButton(snapshot, expect)
            ?: return null
        val (playing, _) = mediaPlayingState(snapshot)
        GeminiLiveProtocol.mediaToggleBlock(
            taskInstruction,
            el.label + " " +
                (el.node.nodeInfo.viewIdResourceName ?: ""),
            playing,
        )?.let { return it }
        maybeRedirectYouTubeOfflineDownload(
            el.label, el.node.nodeInfo.viewIdResourceName,
        )?.let { return it }
        GeminiLiveProtocol.wrongDownloadTapBlock(
            taskInstruction, el.index, el.label, summaries(snapshot),
        )?.let { return it }
        if (GeminiLiveProtocol.needsConfirmation(el.label) &&
            !confirmWithUser(
                "Ye action confirm karo: \"${el.label}\" tap karun?",
            )
        ) return "user ne mana kar diya"
        val r = performTap(el, false, "Decision pick ${el.index}")
        return "$reason Decision API (gemini-decision-2) ne " +
            "probability ${"%.2f".format(pick.probability)} se " +
            "sahi button ${el.index} '${el.label}' chuna, " +
            "khud tap kiya: $r"
    }

    private fun tapElement(
        index: Int,
        longPress: Boolean,
        expect: String = "",
    ): String {
        if (index <= 0) return "invalid index"
        // Re-resolve against a FRESH flattened snapshot at execution time.
        val snapshot = captureSnapshotFresh()
        val element = snapshot.firstOrNull { it.index == index }
            ?: run {
                val freshSums = summaries(snapshot)
                val cand = if (expect.isNotBlank()) {
                    GeminiLiveProtocol.bestCandidates(expect, freshSums)
                        .firstOrNull { GeminiLiveProtocol.staleCandidateAllowed(expect, it.first) }
                } else null
                val candElement = cand?.let { c ->
                    snapshot.firstOrNull { it.index == c.first.index }
                }
                GeminiLiveLog.log(
                    "Tap index $index stale: fresh list li" +
                        (cand?.let {
                            ", expect '$expect' ka candidate " +
                                "${it.first.index}:'${it.first.label}'"
                        } ?: ", koi candidate nahi"),
                )
                if (cand != null && candElement != null && !longPress) {
                    val (playing, _) = mediaPlayingState(snapshot)
                    GeminiLiveProtocol.mediaToggleBlock(
                        taskInstruction,
                        candElement.label + " " +
                            (candElement.node.nodeInfo.viewIdResourceName ?: ""),
                        playing,
                    )?.let { return it }
                    maybeRedirectYouTubeOfflineDownload(
                        candElement.label, candElement.node.nodeInfo.viewIdResourceName,
                    )?.let { return it }
                    GeminiLiveProtocol.wrongDownloadTapBlock(
                        taskInstruction, candElement.index, candElement.label, freshSums,
                    )?.let { return it }
                    if (GeminiLiveProtocol.needsConfirmation(candElement.label) &&
                        !confirmWithUser(
                            "Ye action confirm karo: \"${candElement.label}\" tap karun?",
                        )
                    ) {
                        return "user ne mana kar diya"
                    }
                    val r = performTap(
                        candElement, false,
                        "Tap stale-recovery candidate ${cand.first.index}",
                    )
                    return "Index $index stale tha, fresh screen se " +
                        "sahi button ${cand.first.index} " +
                        "'${cand.first.label}' khud tap kiya: $r"
                }
                lastSentSnapshot = snapshot.associate {
                    it.index to (it.label to it.intRect())
                }
                return "STALE INDEX: screen badal gayi, purana number " +
                    "$index mar gaya. FRESH LIST ye hai, isi se naya " +
                    "number expect ke sath tap karo:\n" +
                    compactListText(freshSums)
            }
        val sent = lastSentSnapshot[index]
        when (
            GeminiLiveProtocol.checkIndex(
                sent?.first, sent?.second, element.label, element.intRect(),
            )
        ) {
            GeminiLiveProtocol.IndexCheck.STALE -> {
                GeminiLiveLog.log(
                    "Tap index $index: stale (model ne '${sent?.first}' dekha tha, " +
                        "ab '${element.label}' hai aur jagah bhi badal gayi) - tap nahi kiya",
                )
                val freshSums = summaries(snapshot)
                lastSentSnapshot = snapshot.associate {
                    it.index to (it.label to it.intRect())
                }
                return "STALE: screen badal gayi, purana number mar " +
                    "gaya. FRESH LIST:\n" + compactListText(freshSums) +
                    "\nIsi se sahi number expect ke sath tap karo."
            }
            GeminiLiveProtocol.IndexCheck.LABEL_CHANGED_SAME_PLACE ->
                GeminiLiveLog.log(
                    "Tap index $index: label badla '${sent?.first}' -> " +
                        "'${element.label}', jagah wahi hai, tap kar raha hun",
                )
            GeminiLiveProtocol.IndexCheck.OK -> Unit
        }
        if (!element.node.nodeInfo.isEnabled) {
            GeminiLiveLog.log("Tap roka: index $index '${element.label}' disabled hai")
            return "DISABLED BUTTON: index $index '${element.label}' disabled hai, " +
                "tap nahi kiya. Pehle prerequisite step poora karo ya page state check karo."
        }
        if (!element.node.nodeInfo.isVisibleToUser) {
            GeminiLiveLog.log(
                "Tap index $index '${element.label}': visible=false, stale check",
            )
            val freshSums = summaries(snapshot)
            lastSentSnapshot = snapshot.associate {
                it.index to (it.label to it.intRect())
            }
            return "STALE INDEX: index $index screen par visible nahi hai. FRESH LIST:\n" +
                compactListText(freshSums)
        }
        // Tap se pehle verify: expect LAZMI (label ho to baghair
        // expect tap nahi), expect se match na ho to galat button mat
        // dabao, score ke hisaab se sahi candidates bata kar roko.
        val sums = summaries(snapshot)
        val mine = sums.firstOrNull { it.index == index }
        if (expect.isBlank() && element.label.isNotBlank() && !longPress) {
            // Task words se local scoring: chuna button best candidate
            // ho tab hi baghair expect chalega, warna roko.
            val best = GeminiLiveProtocol
                .bestCandidates(taskInstruction, sums)
            val myScore = mine?.let {
                GeminiLiveProtocol.candidateScore(taskInstruction, it)
            } ?: 0
            val bestScore = best.firstOrNull()?.second ?: 0
            if (myScore <= 0 || myScore < bestScore) {
                val cands = best.joinToString(", ") {
                    "${it.first.index}:'${it.first.label}'(score ${it.second})"
                }
                GeminiLiveLog.log(
                    "Tap roka: expect lazmi hai, index $index " +
                        "'${element.label}' score=$myScore best=$bestScore. " +
                        "Candidates: $cands",
                )
                tapDecisionPick(
                    snapshot, taskInstruction,
                    "Expect khali tha.",
                )?.let { return it }
                return "EXPECT LAZMI: tap_element mein expect likho " +
                    "(button ka kaam/label). Index $index " +
                    "'${element.label}' task se match nahi lagta. " +
                    "Best candidates: " +
                    (cands.ifEmpty { "koi nahi, pehle zoom_crop karo" }) +
                    ". Sahi index expect ke sath tap karo, unclear ho " +
                    "to pehle zoom_crop(index) karo."
            }
            GeminiLiveLog.log(
                "Tap baghair expect: index $index '${element.label}' " +
                    "task score=$myScore best hai, tap kar raha hun",
            )
        }
        if (expect.isNotBlank() && mine != null &&
            !GeminiLiveProtocol.candidateMatches(expect, mine)
        ) {
            val best = GeminiLiveProtocol.bestCandidates(expect, sums)
            val cands = best.joinToString(", ") {
                "${it.first.index}:'${it.first.label}'(score ${it.second})"
            }
            GeminiLiveLog.log(
                "Tap roka: index $index '${element.label}' expect " +
                    "'$expect' se match nahi. Candidates: $cands",
            )
            tapDecisionPick(
                snapshot, expect,
                "Galat button $index roka.",
            )?.let { return it }
            return "GALAT BUTTON: index $index '${element.label}' hai, " +
                "'$expect' nahi. Tap nahi kiya. Sahi candidates: " +
                (cands.ifEmpty {
                    "koi nahi, pehle zoom_crop($index) karke bara dekho, " +
                        "phir scroll karo"
                }) +
                ". Un mein se best index expect='$expect' ke sath tap karo."
        }
        // Working button yaad rakho: is par ad aye to back ke baad
        // WAHI button dobara dabega (ad ek baar aata hai).
        val tapSignature = GeminiLiveProtocol.buttonSignature(
            element.label, adState.original?.host, element.intRect(),
        )
        // Play/pause toggle loop guard: state verify karke roko.
        run {
            val (playing, evidence) = mediaPlayingState(snapshot)
            GeminiLiveProtocol.mediaToggleBlock(
                taskInstruction,
                element.label + " " +
                    (element.node.nodeInfo.viewIdResourceName ?: ""),
                playing,
            )?.let { block ->
                GeminiLiveLog.log(
                    "Media toggle guard: playing=$playing $evidence " +
                        "label='${element.label}'",
                )
                return block
            }
        }
        // Command ki jagah guard: Chrome download bola ho to
        // YouTube offline tap roko, Chrome -> Gallery route par bhejo.
        maybeRedirectYouTubeOfflineDownload(
            element.label, element.node.nodeInfo.viewIdResourceName,
        )?.let { return it }
        GeminiLiveProtocol.isUnrequestedSocialActionBlock(
            taskInstruction.ifBlank { lastUserInstruction },
            element.label,
            element.node.nodeInfo.viewIdResourceName,
        )?.let { block ->
            GeminiLiveLog.log("Tap social guard: $block")
            return block
        }
        val isEditableTap = element.node.nodeInfo.isEditable
        val pkgAtTap = currentPackage()?.lowercase().orEmpty()
        val isBrowserOrAiEditableTap = isEditableTap && (
            GeminiLiveProtocol.isBrowserPackage(pkgAtTap) ||
                pkgAtTap.contains("bard") ||
                pkgAtTap.contains("chatgpt") ||
                pkgAtTap.contains("googlequicksearchbox")
            )
        lastTappedButtonSignature = tapSignature
        lastTappedButtonLabel = element.label
        // Working button dabane se pehle original page checkpoint:
        // ad aye to back karke USI page USI button par wapas ana hai,
        // website fresh dobara nahi kholni. Active downloader site par
        // redirect page ko original mat banao.
        if (GeminiLiveProtocol.isBrowserPackage(currentPackage())) {
            val cp = currentPageCheckpoint()
            val prevOrig = adState.original
            val origHost = prevOrig?.host
            val onSameOrNoOrig = origHost == null ||
                GeminiLiveProtocol.sameBaseDomain(cp.host, origHost)
            val prevActiveDownloader = origHost != null &&
                siteWorkflows[origHost]?.let {
                    it.pasted || it.submitted || it.downloadClicked
                } == true
            val canUpdateOriginal = onSameOrNoOrig ||
                (!prevActiveDownloader && !GeminiLiveProtocol.hasAdSignals(allElementTexts()))
            if (cp.host != null && !GeminiLiveProtocol.isAdHost(cp.host) &&
                canUpdateOriginal
            ) {
                adState = adState.copy(original = cp)
                GeminiLiveLog.log(
                    "Page checkpoint: host=${cp.host} " +
                        "address=${cp.address} tabs=${cp.tabCount} " +
                        "button='${element.label}'",
                )
            }
        }
        if (GeminiLiveProtocol.needsConfirmation(element.label)) {
            if (!confirmWithUser("Ye action confirm karo: \"${element.label}\" tap karun?")) {
                return "user ne mana kar diya"
            }
        }
        val copyBaseline = if (element.label.contains("copy", ignoreCase = true)) {
            clipboardTextOrOverlayNow()
        } else {
            ""
        }
        val copySourcePkg = currentPackage()
        val result = performTap(element, longPress, "Tap index $index")
        if (!GeminiLiveProtocol.isToolFailureOrBlock(result) &&
            element.label.contains("copy", ignoreCase = true)
        ) {
            captureClipboardUrlWithRetry(copyBaseline, copySourcePkg, 800L)
        }
        val keyboardShiftNote = if (isBrowserOrAiEditableTap) {
            Thread.sleep(260)
            "\n[KEYBOARD VIEWPORT SHIFT] Soft keyboard khulne se browser/screen " +
                "layout upar-niche shift ho jata hai. Pehle type_text/paste karo; " +
                "agar Convert/Download/Send button keyboard ke peeche chhup jaye " +
                "to press_back se keyboard band karke ya ahista scroll se dekho."
        } else {
            ""
        }
        // Expected change na ho to dusra best candidate khud try karo
        // (ek dafa), safety/confirm guards pass karke.
        if (!longPress && expect.isNotBlank() &&
            result.startsWith("TAP KAAM NAHI") &&
            !(expect.contains("download", ignoreCase = true) &&
                observedDownloadingNow(allElementTexts()))
        ) {
            val fresh = captureSnapshotFresh()
            val freshSums = summaries(fresh)
            val expectLow = expect.lowercase()
            val blockedAlternateWords = listOf(
                "subscribe", "unsubscribe", "follow", "share", "login", "sign in",
            )
            val next = GeminiLiveProtocol
                .bestCandidates(expect, freshSums)
                .firstOrNull { cand ->
                    val lowCand = cand.first.label.lowercase()
                    cand.first.index != index &&
                        !(expectLow.contains("download now") && !lowCand.contains("now")) &&
                        GeminiLiveProtocol.staleCandidateAllowed(expect, cand.first) &&
                        !blockedAlternateWords.any { w ->
                            lowCand.contains(w) && !expectLow.contains(w)
                        } &&
                        GeminiLiveProtocol.isUnrequestedSocialActionBlock(
                            taskInstruction.ifBlank { lastUserInstruction },
                            cand.first.label,
                            null,
                        ) == null
                }
            val nextElement = next?.let { n ->
                fresh.firstOrNull { it.index == n.first.index }
            }
            if (next != null && nextElement != null) {
                val (playing, _) = mediaPlayingState(fresh)
                val blocked = GeminiLiveProtocol.mediaToggleBlock(
                    taskInstruction,
                    nextElement.label + " " +
                        (nextElement.node.nodeInfo.viewIdResourceName ?: ""),
                    playing,
                ) ?: maybeRedirectYouTubeOfflineDownload(
                    nextElement.label, nextElement.node.nodeInfo.viewIdResourceName,
                ) ?: GeminiLiveProtocol.isUnrequestedSocialActionBlock(
                    taskInstruction.ifBlank { lastUserInstruction },
                    nextElement.label,
                    nextElement.node.nodeInfo.viewIdResourceName,
                ) ?: GeminiLiveProtocol.wrongDownloadTapBlock(
                    taskInstruction, nextElement.index, nextElement.label, freshSums,
                )
                if (blocked != null) return "$result Retry roka: $blocked"
                if (GeminiLiveProtocol.needsConfirmation(nextElement.label) &&
                    !confirmWithUser("Ye action confirm karo: \"${nextElement.label}\" tap karun?")
                ) {
                    return "user ne mana kar diya"
                }
                GeminiLiveLog.log(
                    "Tap expected change nahi hua: dusra candidate " +
                        "${next.first.index}:'${next.first.label}' " +
                        "score=${next.second} khud try kar raha hun",
                )
                val second = performTap(
                    nextElement, false,
                    "Tap dusra candidate ${next.first.index}",
                )
                return "$result Dusra candidate try kiya: $second$keyboardShiftNote"
            }
        }
        return "$result$keyboardShiftNote"
    }

    /**
     * Cursor glide + node click/gesture + screen-change verification + one
     * gesture retry. Shared by tap_element and tap_send.
     */
    /**
     * Final execution-layer search-bar check, fresh snapshot ke
     * sath. Dispatch guards purani snapshot par thay, asal tap
     * fresh element/point par lagta tha.
     */
    /**
     * Direct tap on a freshly-resolved element (used by tap_by_label and
     * LiveWorkflowEngine). Reuses the already-captured fresh snapshot instead
     * of re-walking the tree or rejecting the element against stale index maps.
     */
    private fun tapResolvedElement(
        element: SnapshotElement,
        freshSnapshot: List<SnapshotElement>,
        expectLabel: String,
        longPress: Boolean = false,
    ): String {
        if (!element.node.nodeInfo.isEnabled) {
            return "DISABLED BUTTON: '${element.label}' disabled hai, tap nahi kiya."
        }
        val (playing, _) = mediaPlayingState(freshSnapshot)
        GeminiLiveProtocol.mediaToggleBlock(
            taskInstruction,
            element.label + " " + (element.node.nodeInfo.viewIdResourceName ?: ""),
            playing,
        )?.let { return it }
        maybeRedirectYouTubeOfflineDownload(
            element.label, element.node.nodeInfo.viewIdResourceName,
        )?.let { return it }
        GeminiLiveProtocol.isUnrequestedSocialActionBlock(
            taskInstruction.ifBlank { lastUserInstruction },
            element.label,
            element.node.nodeInfo.viewIdResourceName,
        )?.let { return it }
        if (GeminiLiveProtocol.needsConfirmation(element.label) &&
            !confirmWithUser("Ye action confirm karo: \"${element.label}\" tap karun?")
        ) {
            return "user ne mana kar diya"
        }
        lastTappedButtonSignature = GeminiLiveProtocol.buttonSignature(
            element.label, adState.original?.host, element.intRect(),
        )
        lastTappedButtonLabel = element.label
        val copyBaseline2 = if (element.label.contains("copy", ignoreCase = true)) {
            clipboardTextOrOverlayNow()
        } else {
            ""
        }
        val copySourcePkg2 = currentPackage()
        val result = performTap(
            element, longPress, "Tap index ${element.index}",
            freshSnapshot = freshSnapshot,
        )
        if (!GeminiLiveProtocol.isToolFailureOrBlock(result) &&
            element.label.contains("copy", ignoreCase = true)
        ) {
            captureClipboardUrlWithRetry(copyBaseline2, copySourcePkg2, 480L)
        }
        val isEditableTap = element.node.nodeInfo.isEditable
        val pkgAtTap = currentPackage()?.lowercase().orEmpty()
        if (isEditableTap && (
                GeminiLiveProtocol.isBrowserPackage(pkgAtTap) ||
                    pkgAtTap.contains("bard") ||
                    pkgAtTap.contains("chatgpt") ||
                    pkgAtTap.contains("googlequicksearchbox")
                )
        ) {
            sleepCancellable(220)
            return "$result\n[KEYBOARD VIEWPORT SHIFT] Type/paste first; if submit is hidden behind keyboard, dismiss keyboard or scroll."
        }
        return result
    }

    /**
     * Block any YouTube offline Save/Download tap and redirect immediately to
     * the Chrome downloader -> Gallery flow unless user explicitly asked for
     * offline YouTube saving.
     */
    private fun maybeRedirectYouTubeOfflineDownload(
        label: String,
        viewId: String?,
    ): String? {
        if (redirectingDownload) return null
        val instr = taskInstruction.ifBlank { lastUserInstruction }
        val violation = GeminiLiveProtocol.commandPlaceViolation(
            instr, currentPackage(), label, viewId,
        ) ?: return null
        GeminiLiveLog.log("Command place guard (redirect to Chrome): $violation")
        val lower = instr.lowercase()
        val format = if (lower.contains("mp3") || lower.contains("audio")) "mp3" else "mp4"
        redirectingDownload = true
        return try {
            val dlRes = downloadVideo(format)
            if (dlRes.startsWith("DOWNLOAD MUKAMMAL", ignoreCase = true)) {
                "AUTO-REDIRECT OK: Chrome -> Gallery se download kiya. $dlRes"
            } else {
                "$violation Chrome redirect attempt: $dlRes"
            }
        } finally {
            redirectingDownload = false
        }
    }

    /** Trigger Android MediaStore indexing so downloaded videos appear in Gallery immediately. */
    private fun scanFileIntoGallery(file: StoredFile?) {
        if (file == null) return
        val path = runCatching {
            val u = file.uri
            when {
                u != null && u.scheme == "file" -> u.path
                file.name.isNotBlank() -> {
                    val f = java.io.File(
                        Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS,
                        ),
                        file.name,
                    )
                    if (f.exists()) f.absolutePath else null
                }
                else -> null
            }
        }.getOrNull() ?: return
        runCatching {
            val mime = file.mime.takeIf { it.isNotBlank() && it != "*/*" }
            MediaScannerConnection.scanFile(
                this,
                arrayOf(path),
                mime?.let { arrayOf(it) },
            ) { scannedPath, uri ->
                GeminiLiveLog.log("Gallery scan indexed: $scannedPath -> $uri")
            }
        }
    }

    /**
     * Copy tap ke baad clipboard poll: sirf wahi URL verified hai jo
     * baseline se BADLA ho aur source app ke host se match kare.
     * Purana/stale clipboard URL kabhi accept nahi — copy fail ho
     * to khali return, caller failure report karega.
     */
    private fun captureClipboardUrlWithRetry(
        baselineClipboard: String,
        sourcePackage: String?,
        maxWaitMs: Long = 1200L,
    ): String {
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() <= deadline) {
            val primary = clipboardTextNow()
            val candidate = primary.ifBlank { clipboardOverlayTextNow() }
            val source = if (primary.isNotBlank()) "primaryClip" else "ClipboardOverlay"
            val staleForOtherVideo =
                if (copyVerifiedUrl.isNotBlank() &&
                    copyPendingFingerprint.isNotBlank() &&
                    !GeminiLiveProtocol.copyFingerprintMatches(
                        copyVerifiedFingerprint,
                        copyPendingFingerprint,
                    )
                ) copyVerifiedUrl else ""
            val url = GeminiLiveProtocol.acceptCopiedUrl(
                baselineClipboard, candidate, sourcePackage,
                staleUrl = staleForOtherVideo,
            )
            if (url != null) {
                taskLink = url
                lastCopiedLink = url
                lastCopiedLinkAtMs = System.currentTimeMillis()
                copyVerifiedUrl = url
                copyVerifiedEpoch = taskEpoch.get()
                copyVerifiedFingerprint =
                    copyPendingFingerprint.ifBlank {
                        copyAttemptFingerprint
                    }
                GeminiLiveLog.log(
                    "Copy state VERIFIED epoch=${taskEpoch.get()} " +
                        "attempts=$copyAttemptsThisTask, dobara " +
                        "copy is video par nahi hoga",
                )
                GeminiLiveLog.log(
                    "LINK COPY VERIFY provenance: source=$source baseline badla, " +
                        "pkg=$sourcePackage url=${url.take(80)}",
                )
                return url
            }
            sleepCancellable(80)
        }
        val sysUiDebug = describeSystemUiOverlayWindows()
        GeminiLiveLog.log(
            "LINK COPY VERIFY NAHI: clipboard baseline se nahi badla " +
                "ya source host match nahi (source=$sourcePackage, " +
                "sysUi=$sysUiDebug), purana link use nahi hoga",
        )
        return ""
    }

    private fun finalSearchBarBlock(
        element: SnapshotElement?,
        pointX: Int?,
        pointY: Int?,
        freshSnapshot: List<SnapshotElement>? = null,
    ): String? {
        val submitAt = maxOf(lastEnterAtMs, playSearchSubmittedAtMs)
        if (submitAt <= 0L) return null
        val elapsed = System.currentTimeMillis() - submitAt
        if (elapsed !in 0..30000L) return null
        val fresh = freshSnapshot ?: captureSnapshotFresh()
        return GeminiLiveProtocol.finalSearchBarTapBlock(
            instruction = taskInstruction.ifBlank { lastUserInstruction },
            targetLabel = element?.label ?: "",
            targetViewId = element?.node?.nodeInfo?.viewIdResourceName,
            targetEditable = element?.node?.nodeInfo?.isEditable == true,
            targetRect = element?.intRect(),
            pointX = pointX,
            pointY = pointY,
            elements = summaries(fresh),
            elapsedSinceSubmitMs = elapsed,
            lastSubmittedText = lastEnterText.ifBlank { playSearchQuery },
            screenH = screenH,
        )
    }

    private fun performTap(
        element: SnapshotElement,
        longPress: Boolean,
        logPrefix: String,
        freshSnapshot: List<SnapshotElement>? = null,
    ): String {
        if (logPrefix.startsWith("Tap ") ||
            logPrefix.startsWith("Decision pick")
        ) {
            val r0 = effectiveRect(element)
            finalSearchBarBlock(
                element, r0.centerX(), r0.centerY(), freshSnapshot,
            )?.let { block ->
                GeminiLiveLog.log(
                    "Final search bar guard: $logPrefix " +
                        "'${element.label}' roka",
                )
                return block
            }
        }
        val index = element.index
        val rect = effectiveRect(element)
        val intRect = GeminiLiveProtocol.IntRect(
            rect.left, rect.top, rect.right, rect.bottom,
        )
        val children = element.node.getAllDescendants().map { child ->
            GeminiLiveProtocol.TapChild(
                rect = GeminiLiveProtocol.IntRect(
                    child.rect.left, child.rect.top,
                    child.rect.right, child.rect.bottom,
                ),
                clickable = child.nodeInfo.isClickable,
                label = elementLabel(child),
            )
        }
        val best = GeminiLiveProtocol.pickTapPoint(intRect, children, screenW, screenH)
        val points = GeminiLiveProtocol.tapEscalationPoints(intRect, best)
        val before = screenHash()
        val beforeChecked = element.node.nodeInfo.isChecked
        val action = if (longPress) {
            AccessibilityNodeInfo.ACTION_LONG_CLICK
        } else {
            AccessibilityNodeInfo.ACTION_CLICK
        }
        val attempts = mutableListOf<String>()
        var changed = false
        var anyGestureCompleted = false

        var nodeOk = false
        if (longPress) {
            cursor?.moveToAndPulse(best.x, best.y, holdMs = 450)
            val done = dispatchGestureAwait(
                best.x, best.y, best.x, best.y,
                GeminiLiveProtocol.LONG_PRESS_MS,
            )
            anyGestureCompleted = done
            changed = if (done) waitForScreenChange(before, 350) else false
            attempts.add("long-gesture(done=$done,changed=$changed)")
            if (!changed) {
                nodeOk = runCatching {
                    element.node.nodeInfo.performAction(action)
                }.getOrDefault(false)
                changed = if (nodeOk) waitForScreenChange(before, 350) else false
                attempts.add("node-long-click(ok=$nodeOk,changed=$changed)")
            }
        } else if (!element.node.nodeInfo.isClickable &&
            element.node.nodeInfo.actionList.none {
                it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK.id
            }
        ) {
            // Website div button / non-clickable row: fire coordinate gesture directly.
            cursor?.moveToAndPulse(best.x, best.y, holdMs = 0)
            attempts.add("web-button-coordinate")
            GeminiLiveLog.log(
                "$logPrefix '${element.label}' web-button hai, " +
                    "coordinate tap (${best.x},${best.y})",
            )
        } else {
            // Attempt 1: fast accessibility ACTION_CLICK; only wait if accepted!
            cursor?.moveToAndPulse(best.x, best.y, holdMs = 0)
            nodeOk = runCatching {
                element.node.nodeInfo.performAction(action)
            }.getOrDefault(false)
            changed = if (nodeOk) waitForScreenChange(before, 240) else false
            attempts.add("node(ok=$nodeOk,changed=$changed)")
        }
        GeminiLiveLog.log(
            "$logPrefix '${element.label}' attempt=node center=" +
                "(${rect.centerX()},${rect.centerY()}) best=(${best.x},${best.y}/" +
                "${best.source}) bounds=${rect.left},${rect.top}," +
                "${rect.right},${rect.bottom} nodeOk=$nodeOk screenChanged=$changed",
        )

        if (!longPress && !changed && element.node.nodeInfo.isEditable) {
            runCatching { element.node.nodeInfo.refresh() }
            if (element.node.nodeInfo.isFocused) {
                attempts.add("editable-focused")
                GeminiLiveLog.log(
                    "$logPrefix '${element.label}' editable field already/now focused, skipping extra retries",
                )
                return "TAP KAAM KIYA: input field '${element.label}' focused hai, " +
                    "seedha type_text ya paste karo. Attempts: ${attempts.joinToString(" ")}"
            }
        }

        // Separate checkable switches/checkboxes from media play/pause toggles.
        val isMediaToggle = !longPress && GeminiLiveProtocol.isPlayPauseToggle(
            element.label, element.node.nodeInfo.viewIdResourceName,
        )
        val isCheckableToggle = !longPress && !isMediaToggle && element.node.nodeInfo.isCheckable
        if (isMediaToggle) {
            if (!nodeOk) {
                cursor?.moveToAndPulse(best.x, best.y)
                val done = dispatchGestureAwait(
                    best.x, best.y, best.x, best.y,
                    GeminiLiveProtocol.TAP_DURATION_MS,
                )
                attempts.add("toggle-gesture(done=$done)")
            }
            sleepCancellable(550)
            val (playing, evidence) = mediaPlayingState()
            GeminiLiveLog.log(
                "Toggle tap ek dafa: '${element.label}' " +
                    "playing=$playing $evidence attempts=$attempts",
            )
            return "TAP KAAM KIYA: toggle '${element.label}' EK " +
                "dafa tap, media state verify: " +
                (if (playing) "PLAYING chal raha hai" else "PAUSED hai") +
                " ($evidence). Dobara tap KABHI mat karo, " +
                "warna ulta ho jayega. Kaam ho to done bolo."
        }
        if (isCheckableToggle) {
            if (!nodeOk) {
                cursor?.moveToAndPulse(best.x, best.y)
                val done = dispatchGestureAwait(
                    best.x, best.y, best.x, best.y,
                    GeminiLiveProtocol.TAP_DURATION_MS,
                )
                attempts.add("switch-gesture(done=$done)")
                if (done) waitForScreenChange(before, 260)
            }
            runCatching { element.node.nodeInfo.refresh() }
            val afterChecked = element.node.nodeInfo.isChecked
            val flipped = afterChecked != beforeChecked
            GeminiLiveLog.log(
                "Switch tap ek dafa: '${element.label}' checked=$beforeChecked->$afterChecked flipped=$flipped",
            )
            return "TAP KAAM KIYA: switch '${element.label}' tapped " +
                "(state=${if (afterChecked) "ON" else "OFF"}, changed=${flipped || changed}). " +
                "Dobara tap mat karo jab tak state ulta na ho."
        }

        // Fast bounded gesture escalation (only if screen did not change).
        if (!changed && !longPress) {
            for ((i, pt) in points.take(3).withIndex()) {
                if (isTaskCancelled()) break
                if (i > 0) {
                    val stillSame = captureSnapshotFresh().any {
                        it.index == index &&
                            it.label == element.label &&
                            it.intRect() == element.intRect()
                    }
                    if (!stillSame) {
                        changed = true
                        break
                    }
                }
                cursor?.moveToAndPulse(pt.x, pt.y)
                val done = dispatchGestureAwait(
                    pt.x, pt.y, pt.x, pt.y,
                    GeminiLiveProtocol.TAP_DURATION_MS,
                )
                anyGestureCompleted = anyGestureCompleted || done
                changed = if (done) waitForScreenChange(before, 240) else false
                attempts.add("gesture${i + 1}:${pt.source}(done=$done,changed=$changed)")
                GeminiLiveLog.log(
                    "$logPrefix '${element.label}' attempt=gesture${i + 1} " +
                        "point=(${pt.x},${pt.y}/${pt.source}) completed=$done " +
                        "screenChanged=$changed",
                )
                if (changed) break
                if (element.node.nodeInfo.isEditable) {
                    runCatching { element.node.nodeInfo.refresh() }
                    if (element.node.nodeInfo.isFocused) {
                        attempts.add("editable-focused")
                        return "TAP KAAM KIYA: input field '${element.label}' focused hai, " +
                            "seedha type_text ya paste karo. Attempts: ${attempts.joinToString(" ")}"
                    }
                }
            }
        }

        return if (changed) {
            val options = if (longPress) {
                val labels = captureSnapshot()
                    .map { "${it.index}:${it.label}" }
                    .filter { it.length > 3 }
                    .take(18)
                " Naye options: ${labels.joinToString(", ")}. " +
                    "Sahi option ka index tap karo."
            } else {
                ""
            }
            "TAP KAAM KIYA: element $index '${element.label}' " +
                "${if (longPress) "long-pressed" else "tapped"}, screen badal gayi. " +
                "Attempts: ${attempts.joinToString(" ")}$options"
        } else if (nodeOk || anyGestureCompleted) {
            "TAP KAAM NAHI KIYA: element $index '${element.label}' par " +
                "${attempts.size} attempts ke baad bhi screen nahi badli. " +
                "Wahi index dobara mat tap karo. get_screen_elements se sahi " +
                "chhota icon/button wala index chuno ya dedicated tool use karo. " +
                "Attempts: ${attempts.joinToString(" ")}"
        } else {
            "TAP FAIL: element $index '${element.label}' tap register nahi hua. " +
                "Attempts: ${attempts.joinToString(" ")}"
        }
    }

    /**
     * Type EXACT text: clear first (default), ACTION_SET_TEXT on the target
     * node, then READ BACK the field and verify. The old path appended
     * (inputText(text, clear=false)), so stale/irrelevant text stayed in the
     * field and the search went wrong. toolResponse reports actual content.
     */

    /**
     * Keyboard switch: user ka apna ya FreePilot Keyboard.
     * Android baghair user tap ke dusri app ka keyboard zabardasti
     * select nahi karne deta; agent keyboard selected na ho to picker
     * khulta hai, user ek tap mein FreePilot Keyboard chunta hai.
     * User ka keyboard wapas: switchToPreviousInputMethod foran.
     */
    private fun switchKeyboard(to: String): String {
        // Agent keyboard par switch sirf user ke kehne par; model
        // khud task ke beech mein keyboard nahi badlega.
        val wantsAgent = !to.lowercase().startsWith("user") &&
            !to.lowercase().startsWith("mera")
        if (wantsAgent) {
            val instr = taskInstruction.ifBlank { lastUserInstruction }
                .lowercase()
            val userAsked = listOf(
                "tumhara keyboard", "apna keyboard", "freepilot keyboard",
                "chhota keyboard", "chhoti patti",
            ).any { instr.contains(it) }
            if (!userAsked) {
                return "keyboard switch nahi kiya: jo keyboard " +
                    "selected hai usi par type/paste/enter hoga, " +
                    "FreePilot Keyboard lazmi nahi"
            }
        }
        val ime = FreePilotKeyboardIME.getInstance()
        return if (to.lowercase().startsWith("user") ||
            to.lowercase().startsWith("mera")
        ) {
            if (!FreePilotKeyboardIME.isSelected(this)) {
                "user ka keyboard pehle se selected hai"
            } else if (ime?.switchToUserKeyboard() == true) {
                GeminiLiveLog.log("Keyboard switch: user ka keyboard lao")
                "user ka apna keyboard switch kar diya"
            } else {
                "keyboard picker khol diya, user apna keyboard chune"
            }
        } else {
            when {
                FreePilotKeyboardIME.isSelected(this) ->
                    "FreePilot Keyboard pehle se selected hai"
                !FreePilotKeyboardIME.isEnabled(this) -> {
                    runCatching {
                        startActivity(
                            Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                    "FreePilot Keyboard pehle Settings mein ON karo: " +
                        "Settings khol di hai, FreePilot Keyboard enable " +
                        "karke phir select karo (Android ek dafa user " +
                        "tap mangta hai)"
                }
                else -> {
                    val imm = getSystemService(
                        Context.INPUT_METHOD_SERVICE,
                    ) as? android.view.inputmethod.InputMethodManager
                    runCatching { imm?.showInputMethodPicker() }
                    "keyboard picker khol diya, FreePilot Keyboard " +
                        "tap karke select karo (Android baghair user " +
                        "tap ke switch nahi karne deta)"
                }
            }
        }
    }

    private fun findCalculatorButton(
        snap: List<SnapshotElement>,
        token: String,
    ): SnapshotElement? = snap.firstOrNull { el ->
        val n = el.node.nodeInfo
        !n.isEditable && n.isEnabled &&
            GeminiLiveProtocol.calculatorButtonMatches(
                token, el.label, n.viewIdResourceName,
            )
    }

    private fun clickCalculatorNodeFast(el: SnapshotElement): Boolean {
        val node = el.node.nodeInfo
        val okNode = runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }.getOrDefault(false)
        if (okNode) return true
        val r = effectiveRect(el)
        return dispatchGestureAwait(
            r.centerX(), r.centerY(), r.centerX(), r.centerY(),
            GeminiLiveProtocol.TAP_DURATION_MS,
        )
    }

    private fun readCalculatorDisplay(snap: List<SnapshotElement>): String {
        fun matchVid(el: SnapshotElement, vararg keys: String): String? {
            val v = (el.node.nodeInfo.viewIdResourceName ?: "").lowercase()
            return if (keys.any { v.contains(it) }) el.label.trim().takeIf { it.isNotEmpty() } else null
        }
        return snap.firstNotNullOfOrNull { matchVid(it, "result_final", "result") }
            ?: snap.firstNotNullOfOrNull { matchVid(it, "result_preview") }
            ?: snap.firstNotNullOfOrNull { matchVid(it, "formula", "display") }
            ?: snap.firstOrNull { it.node.nodeInfo.isEditable }?.label?.trim().orEmpty()
    }

    private fun pressCalculatorEquals(): String? {
        if (!GeminiLiveProtocol.isCalculatorPackage(currentPackage())) return null
        val snap = captureSnapshotFresh()
        val eqEl = findCalculatorButton(snap, "=") ?: return null
        val rect = effectiveRect(eqEl)
        cursor?.moveToAndPulse(rect.centerX(), rect.centerY(), holdMs = 0)
        val clicked = clickCalculatorNodeFast(eqEl)
        sleepCancellable(220)
        val afterSnap = captureSnapshotFresh()
        val resultText = readCalculatorDisplay(afterSnap)
        GeminiLiveLog.log("Calculator '=' clicked=$clicked result='$resultText'")
        return if (clicked) {
            "Calculator '=' press kar diya, nateeja: '${resultText.ifBlank { "check screen" }}'"
        } else {
            "Calculator '=' button press fail"
        }
    }

    private fun performCalculatorExpression(
        expr: String,
        clearFirst: Boolean,
        pressEquals: Boolean,
    ): String? {
        if (!GeminiLiveProtocol.isCalculatorPackage(currentPackage())) return null
        val tokens = GeminiLiveProtocol.calculatorTokens(expr) ?: return null
        val snap = captureSnapshotFresh()
        if (clearFirst) {
            findCalculatorButton(snap, "C")?.let { clr ->
                val cur = readCalculatorDisplay(snap)
                if (cur.isNotEmpty()) {
                    clickCalculatorNodeFast(clr)
                    sleepCancellable(80)
                }
            }
        }
        var currentSnap = captureSnapshotFresh()
        val keyList = if (pressEquals && tokens.lastOrNull() != "=") {
            tokens + "="
        } else {
            tokens
        }
        for (tok in keyList) {
            val btn = findCalculatorButton(currentSnap, tok) ?: run {
                val refreshed = captureSnapshotFresh()
                currentSnap = refreshed
                findCalculatorButton(refreshed, tok)
            }
            if (btn == null) {
                val localVal = GeminiLiveProtocol.calculateExpression(expr)?.let {
                    GeminiLiveProtocol.formatCalcResult(it)
                }
                GeminiLiveLog.log("Calculator button '$tok' nahi mila, local fallback=$localVal")
                return localVal?.let {
                    "Calculator button '$tok' nahi mila, local calculate se nateeja: $expr = $it"
                }
            }
            if (tok == "=") {
                val r = effectiveRect(btn)
                cursor?.moveToAndPulse(r.centerX(), r.centerY(), holdMs = 0)
            }
            clickCalculatorNodeFast(btn)
            sleepCancellable(45)
        }
        sleepCancellable(180)
        val after = captureSnapshotFresh()
        val display = readCalculatorDisplay(after)
        val localCalc = GeminiLiveProtocol.calculateExpression(expr.removeSuffix("="))?.let {
            GeminiLiveProtocol.formatCalcResult(it)
        }
        GeminiLiveLog.log(
            "Calculator expression='$expr' keys=${keyList.size} display='$display' local=$localCalc",
        )
        return "Calculator mein '$expr' keypad se type" +
            (if (keyList.lastOrNull() == "=") " aur '=' press" else "") +
            " ho gaya, result: '${display.ifBlank { localCalc ?: "done" }}'"
    }

    private fun typeText(text: String, submitArg: Boolean?, clear: Boolean): String {
        performCalculatorExpression(text, clearFirst = clear, pressEquals = submitArg != false)?.let { return it }
        if (text.isEmpty()) return "empty text"
        // Poora URL type karna ho to wahi provenance gate jo paste
        // par hai: model ka hallucinated/example link kabhi type
        // nahi, sirf verified copied link ya clipboard wala URL.
        // Browser download page par naam/title type ho raha ho
        // to verified link hi type hoga, naam kabhi nahi.
        val typeVerified = copyVerifiedUrl.ifBlank { taskLink }
        val substituted = GeminiLiveProtocol.typeTextSubstitute(
            text, typeVerified,
            taskInstruction.ifBlank { lastUserInstruction },
            GeminiLiveProtocol.isBrowserPackage(currentPackage()),
        )
        if (substituted != text) {
            GeminiLiveLog.log(
                "Type lock: '${text.take(60)}' ki jagah " +
                    "verified copied link type hoga",
            )
            return typeText(substituted, submitArg, clear)
        }
        val wholeUrl = GeminiLiveProtocol.extractFirstUrl(text.trim())
        if (wholeUrl.isNotBlank() && wholeUrl == text.trim()) {
            val exact = GeminiLiveProtocol.resolvePasteText(
                text, typeVerified, clipboardTextNow(),
                taskInstruction.ifBlank { lastUserInstruction },
            )
            if (exact.isBlank()) {
                return "PASTE ROKA: ye unverified/example link hai, " +
                    "type nahi hoga. Pehle copy_video_link se asal " +
                    "link copy karo."
            }
            if (exact != text.trim()) return typeText(exact, submitArg, clear)
        }
        val service = MobilerunAccessibilityService.getInstance()
            ?: return "accessibility service off hai"

        var target = focusedEditable(service)
        // Focused browser URL bar ho aur page ka apna input maujood ho
        // to query page field mein jayegi, omnibox mein nahi.
        // Page input abhi tree mein na ho (search dialog band) to
        // page ka Search affordance tap karke input kholo; warna
        // query url_bar mein chali jati thi (Wikipedia live fail).
        val focusedIsUrlBar = target != null &&
            GeminiLiveProtocol.isBrowserUrlBar(
                (target.hintText?.toString().orEmpty() + " " +
                    target.text?.toString().orEmpty()),
                target.viewIdResourceName,
            )
        val searchIntent = listOf("search", "dhund", "dhoond")
            .any { taskInstruction.lowercase().contains(it) }
        if (focusedIsUrlBar || (target == null && searchIntent)) {
            var snap = captureSnapshotFresh()
            var waitPage = 0
            while (waitPage < 8 && snap.none {
                    it.node.nodeInfo.isEditable &&
                        !GeminiLiveProtocol.isBrowserUrlBar(
                            it.label, it.node.nodeInfo.viewIdResourceName,
                        )
                }
            ) {
                Thread.sleep(200)
                snap = captureSnapshotFresh()
                waitPage++
            }
            var hasPageInput = snap.any {
                it.node.nodeInfo.isEditable &&
                    !GeminiLiveProtocol.isBrowserUrlBar(
                        it.label, it.node.nodeInfo.viewIdResourceName,
                    )
            }
            if (!hasPageInput) {
                val affordance = snap.firstOrNull { el ->
                    val n = el.node.nodeInfo
                    !n.isEditable && n.isClickable &&
                        el.label.lowercase().contains("search") &&
                        !GeminiLiveProtocol.isBrowserUrlBar(
                            el.label, n.viewIdResourceName,
                        )
                }
                if (affordance != null) {
                    GeminiLiveLog.log(
                        "Type: page input nahi, Search affordance " +
                            "'${affordance.label}' tap karke khol raha hun",
                    )
                    val clicked = runCatching {
                        affordance.node.nodeInfo.performAction(
                            AccessibilityNodeInfo.ACTION_CLICK,
                        )
                    }.getOrDefault(false)
                    if (!clicked) {
                        dispatchGestureAwait(
                            affordance.node.rect.centerX(),
                            affordance.node.rect.centerY(),
                            affordance.node.rect.centerX(),
                            affordance.node.rect.centerY(), 100,
                        )
                    }
                    var waitDialog = 0
                    while (waitDialog < 20 && !hasPageInput) {
                        Thread.sleep(200)
                        snap = captureSnapshotFresh()
                        hasPageInput = snap.any {
                            it.node.nodeInfo.isEditable &&
                                !GeminiLiveProtocol.isBrowserUrlBar(
                                    it.label,
                                    it.node.nodeInfo.viewIdResourceName,
                                )
                        }
                        waitDialog++
                    }
                }
            }
            if (hasPageInput) {
                GeminiLiveLog.log(
                    "Type: focused URL bar chhoda, page input istemal hoga",
                )
                target = null
            }
        }
        if (target == null) {
            // No focused field: find the visible input (search field first),
            // tap it with the cursor, wait for focus.
            val snapshot = captureSnapshot()
            val pick = GeminiLiveProtocol.pickInputField(
                snapshot.map {
                    GeminiLiveProtocol.InputCandidate(
                        index = it.index,
                        label = it.label,
                        viewId = it.node.nodeInfo.viewIdResourceName,
                        rect = it.intRect(),
                        editable = it.node.nodeInfo.isEditable,
                        focused = it.node.nodeInfo.isFocused,
                        visible = it.node.nodeInfo.isVisibleToUser,
                        enabled = it.node.nodeInfo.isEnabled,
                    )
                },
            )
            val element = pick?.let { pk -> snapshot.firstOrNull { it.index == pk.index } }
            if (element != null) {
                GeminiLiveLog.log(
                    "Type: focused field nahi tha, input index ${element.index} " +
                        "'${element.label}' tap karke focus kar raha hun",
                )
                cursor?.moveToAndPulse(
                    element.node.rect.centerX(), element.node.rect.centerY(),
                )
                // Pehle sirf FOCUS: click se bara user keyboard khul
                // kar jagah shift kar deta hai. Set-text/IME focus
                // se hi likh deta hai, keyboard ki zaroorat nahi.
                val focusedOk = runCatching {
                    element.node.nodeInfo.performAction(
                        AccessibilityNodeInfo.ACTION_FOCUS,
                    )
                }.getOrDefault(false)
                Thread.sleep(200)
                val clicked = if (focusedEditable(service) != null ||
                    focusedOk
                ) {
                    true
                } else {
                    runCatching {
                        element.node.nodeInfo.performAction(
                            AccessibilityNodeInfo.ACTION_CLICK,
                        )
                    }.getOrDefault(false)
                }
                if (!clicked) {
                    dispatchGestureAwait(
                        element.node.rect.centerX(), element.node.rect.centerY(),
                        element.node.rect.centerX(), element.node.rect.centerY(), 100,
                    )
                }
                var focused: AccessibilityNodeInfo? = null
                val focusDeadline = System.currentTimeMillis() + 450
                while (System.currentTimeMillis() < focusDeadline) {
                    Thread.sleep(90)
                    focused = focusedEditable(service)?.takeIf {
                        sameFieldNode(element.node.nodeInfo, it)
                    }
                    if (focused != null) break
                }
                target = focused
                    ?: element.node.nodeInfo.takeIf { it.isEditable }
                    ?: element.node.getAllDescendants()
                        .firstOrNull { it.nodeInfo.isEditable }?.nodeInfo
                    ?: element.node.nodeInfo
            }
        }
        var node = target ?: return "type failed: koi input field nahi mila, " +
            "pehle search/message field tap karo"

        // FORM FIELD GUARD: email address body mein / lamba content To
        // mein likhna roko; node.text (user ka purana text) ko field
        // ki identity mein shamil mat karo warna wrong mismatch hota hai.
        run {
            val purpose = GeminiLiveProtocol.classifyField(
                node.contentDescription?.toString(),
                node.hintText?.toString(),
                node.viewIdResourceName, node.inputType,
            )
            val mismatch = GeminiLiveProtocol.fieldMismatch(text, purpose)
            if (mismatch != null) {
                val wanted = when {
                    GeminiLiveProtocol.isOnlyEmail(text) ->
                        GeminiLiveProtocol.FieldPurpose.TO
                    text.length > 40 || text.contains('\n') ->
                        GeminiLiveProtocol.FieldPurpose.BODY
                    else -> null
                }
                val correct = wanted?.let { w ->
                    captureSnapshot().firstOrNull { el ->
                        el.node.nodeInfo.isEditable &&
                            GeminiLiveProtocol.classifyField(
                                el.node.nodeInfo.contentDescription?.toString()
                                    ?: el.label,
                                el.node.nodeInfo.hintText?.toString(),
                                el.node.nodeInfo.viewIdResourceName,
                                el.node.nodeInfo.inputType,
                            ) == w
                    }
                }
                if (correct != null) {
                    GeminiLiveLog.log(
                        "Field guard: $purpose field galat tha, sahi " +
                            "$wanted field index ${correct.index} par " +
                            "khud ja raha hun",
                    )
                    cursor?.moveToAndPulse(
                        correct.node.rect.centerX(),
                        correct.node.rect.centerY(),
                    )
                    runCatching {
                        correct.node.nodeInfo.performAction(
                            AccessibilityNodeInfo.ACTION_CLICK,
                        )
                    }
                    Thread.sleep(250)
                    node = focusedEditable(service) ?: correct.node.nodeInfo
                } else {
                    GeminiLiveLog.log("Field guard rok diya: $mismatch")
                    return mismatch + " Sahi field tap karke phir type karo, " +
                        "galat field mein submit mat karo."
                }
            }
        }

        // Confirm gate looks at the field's identity, not its current text
        // (typing the word "pay" in a message must not trigger it).
        val fieldLabel = listOfNotNull(
            node.hintText?.toString(),
            node.contentDescription?.toString(),
            node.viewIdResourceName,
        ).joinToString(" ")
        if (GeminiLiveProtocol.needsConfirmation(fieldLabel)) {
            if (!confirmWithUser("Is field mein type karun? \"$fieldLabel\"")) {
                return "user ne mana kar diya"
            }
        }
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (!bounds.isEmpty) cursor?.moveToAndPulse(bounds.centerX(), bounds.centerY())

        // Default REPLACE: model clear=false bhej de tab bhi purana
        // clear hoga, append sirf user ke wazeh kehne par.
        val effectiveClear = clear ||
            !GeminiLiveProtocol.wantsAppend(taskInstruction)
        if (effectiveClear) clearFieldVerified(service, node)
        val pkgNow = currentPackage().orEmpty().lowercase()
        val preferPasteOverSetText =
            GeminiLiveProtocol.isBrowserPackage(pkgNow) ||
                pkgNow.contains("bard") ||
                pkgNow.contains("chatgpt") ||
                pkgNow.contains("googlequicksearchbox")
        var actual: String? = null
        var attempt = 0
        while (true) {
            attempt++
            val current = effectiveFieldText(node)
            val finalText = if (effectiveClear) text else current + text
            var method = "set-text"
            var setOk = false
            val ime = FreePilotKeyboardIME.getInstance()
            val imeFocused = focusedEditable(service)
            val imeMatchesNode = imeFocused != null &&
                sameFieldNode(node, imeFocused)
            if (ime != null && FreePilotKeyboardIME.isSelected(this) &&
                ime.hasInputConnection() && imeMatchesNode
            ) {
                method = "freepilot-ime"
                val imeClear = effectiveClear || current.isEmpty()
                val imeText = if (imeClear) finalText else text
                val imeOutcome = ime.inputTextAttempt(imeText, clear = imeClear)
                if (imeOutcome == "verified") {
                    setOk = true
                } else if (imeOutcome == "unverified") {
                    Thread.sleep(180)
                    val readAfterIme = readBackFieldText(service, node)
                    if (GeminiLiveProtocol.fieldTextMatches(
                            text, readAfterIme, effectiveClear,
                        )
                    ) {
                        setOk = true
                    } else if (readAfterIme.isNotEmpty()) {
                        GeminiLiveLog.log(
                            "IME unverified mismatch: '${readAfterIme.take(40)}'",
                        )
                    }
                }
            }
            if (!setOk && preferPasteOverSetText) {
                method = "clipboard-paste"
                setOk = pasteExactText(
                    service, node, finalText,
                    appendMode = !effectiveClear,
                )
            }
            if (!setOk) {
                method = "set-text"
                if (setTextOnNode(node, finalText)) {
                    Thread.sleep(120)
                    val readAfterSet = readBackFieldText(service, node)
                    setOk = GeminiLiveProtocol.fieldTextMatches(
                        text, readAfterSet, effectiveClear,
                    )
                }
            }
            if (!setOk && !preferPasteOverSetText) {
                method = "clipboard-paste"
                setOk = pasteExactText(
                    service, node, finalText,
                    appendMode = !effectiveClear,
                )
            }
            Thread.sleep(150)
            actual = readBackFieldText(service, node)
            GeminiLiveLog.log(
                "Type attempt $attempt method=$method clear=$effectiveClear " +
                    "intended='$text' actual='${actual ?: ""}' setOk=$setOk",
            )
            if (!GeminiLiveProtocol.shouldRetryTyping(text, actual, effectiveClear, attempt)) break
            // Mismatch: clear and set the exact text again.
            GeminiLiveLog.log("Type mismatch, clear karke dobara type kar raha hun")
            if (effectiveClear) clearFieldVerified(service, node) else setTextOnNode(node, "")
            Thread.sleep(120)
        }
        val verified = GeminiLiveProtocol.fieldTextMatches(text, actual, effectiveClear)
        if (!verified) {
            return "type verify fail: field mein ab '${actual ?: ""}' hai, " +
                "chahiye tha '$text'. Clear karke dobara type karo."
        }
        val taskTextForSubmit = taskInstruction.ifBlank { lastUserInstruction }
        val alreadySearchedThisQuery = GeminiLiveProtocol.isSearchAlreadySubmittedForTask(
            lastEnterText = lastEnterText,
            lastEnterAtMs = lastEnterAtMs,
            playSearchQuery = playSearchQuery,
            playSearchSubmittedAtMs = playSearchSubmittedAtMs,
            instruction = taskTextForSubmit,
            targetQuery = actual ?: text,
            nowMs = System.currentTimeMillis(),
        )
        val autoSubmit = !alreadySearchedThisQuery && (
            GeminiLiveProtocol.shouldAutoSubmit(
                submitArg, fieldLabel, node.viewIdResourceName,
            ) || (GeminiLiveProtocol.isVerifiedSearchApp(currentPackage()) &&
                GeminiLiveProtocol.isSearchField(
                    fieldLabel, node.viewIdResourceName,
                ))
        )
        if (!autoSubmit) {
            if (alreadySearchedThisQuery) {
                GeminiLiveLog.log("Auto-submit skipped: '$text' pehle hi search ho chuka hai")
                return "already searched '$text' — dobara search mat karo, results mein se sahi item tap karo." +
                    deterministicPlayAfterSearch(text, false)
            }
            // Calculator mein expression paste/type ho to = khud
            // dabao, warna hal nahi hota.
            if (GeminiLiveProtocol.isCalculatorPackage(currentPackage()) &&
                GeminiLiveProtocol.isMathExpressionText(text) &&
                !text.trim().endsWith("=")
            ) {
                val eq = tapLabelExact("=") ||
                    tapLabelExact("Equals") || tapLabelExact("equal")
                GeminiLiveLog.log("Calculator equals khud dabaya: $eq")
                sleepCancellable(500)
                val resultText = allScreenLabels().take(6)
                    .joinToString(" | ")
                return "typed ('${actual ?: text}') + equals " +
                    "dabaya=$eq. Screen: $resultText. Jawab bata do."
            }
            return "typed, field mein ab hai: '${actual ?: text}' field='$fieldLabel'"
        }
        Thread.sleep(150)
        val submitAction = if (GeminiLiveProtocol.isBrowserUrlBar(
                fieldLabel, node.viewIdResourceName,
            )
        ) {
            "go"
        } else {
            "search"
        }
        val submitResult = pressEnter(submitAction, actual ?: text)
        GeminiLiveLog.log("Search auto-submit: $submitResult")
        // Play hukum ho to deterministic: results aate hi best
        // result khud tap + playing verify, model wait nahi.
        val playStep = deterministicPlayAfterSearch(text, true)
            .ifBlank {
                if (GeminiLiveProtocol.isPlayTask(taskTextForSubmit)) {
                    " SEARCH HO GAYI, AB RUKNA MANA: results " +
                        "load hotay hi best non-ad result tap " +
                        "karke play karo, playing verify tab done."
                } else ""
            }
        return "typed ('${actual ?: text}') + search submit: " +
            "$submitResult$playStep"
    }

    private fun focusedEditable(
        service: MobilerunAccessibilityService,
    ): AccessibilityNodeInfo? {
        val focused = runCatching {
            service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }.getOrNull() ?: return null
        return if (focused.isEditable) focused else null
    }

    /** Field text with the hint treated as empty (some apps mirror hint in text). */
    private fun effectiveFieldText(node: AccessibilityNodeInfo): String {
        runCatching { node.refresh() }
        val text = node.text?.toString().orEmpty()
        val hint = node.hintText?.toString().orEmpty()
        return if (hint.isNotEmpty() && text == hint) "" else text
    }

    private fun setTextOnNode(node: AccessibilityNodeInfo, value: String): Boolean {
        val args = android.os.Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value,
            )
        }
        return runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }.getOrDefault(false)
    }

    /**
     * Read-back sirf usi field se: focused field koi aur ho (title/
     * search) to us ka text paste ko galat pass/fail karta tha.
     * ViewId ya bounds match ho tab hi focused node mano.
     */
    private fun nodeRectOf(node: AccessibilityNodeInfo):
        GeminiLiveProtocol.IntRect {
        val r = Rect()
        runCatching { node.getBoundsInScreen(r) }
        return GeminiLiveProtocol.IntRect(r.left, r.top, r.right, r.bottom)
    }

    private fun sameFieldNode(
        a: AccessibilityNodeInfo, b: AccessibilityNodeInfo,
    ): Boolean = GeminiLiveProtocol.sameInputField(
        a.viewIdResourceName, nodeRectOf(a),
        b.viewIdResourceName, nodeRectOf(b),
    )

    /**
     * Paste/type target har attempt par fresh: purana snapshot
     * node stale ho jata hai (keyboard shift/WebView rerender),
     * ACTION_PASTE/SET_TEXT usi par fail hota tha dono keyboards
     * par. Focused wahi field pehle, phir snapshot mein wahi
     * viewId/bounds wala editable, phir focused/pickInputField.
     */
    private fun freshInputNode(
        service: MobilerunAccessibilityService,
        original: AccessibilityNodeInfo?,
    ): AccessibilityNodeInfo? {
        val focused = focusedEditable(service)
        if (original != null && focused != null &&
            sameFieldNode(original, focused)
        ) return focused
        val snap = captureSnapshotFresh()
        if (original != null) {
            snap.firstOrNull { el ->
                el.node.nodeInfo.isEditable &&
                    el.node.nodeInfo.isVisibleToUser &&
                    GeminiLiveProtocol.sameInputField(
                        original.viewIdResourceName,
                        nodeRectOf(original),
                        el.node.nodeInfo.viewIdResourceName,
                        el.intRect(),
                    )
            }?.let { return it.node.nodeInfo }
            // Never redirect an explicit target field onto an unrelated
            // focused input (e.g. browser url_bar / omnibox / Title).
            runCatching { original.refresh() }
            return original
        }
        if (focused != null) return focused
        val pick = GeminiLiveProtocol.pickInputField(
            snap.map {
                GeminiLiveProtocol.InputCandidate(
                    index = it.index, label = it.label,
                    viewId = it.node.nodeInfo.viewIdResourceName,
                    rect = it.intRect(),
                    editable = it.node.nodeInfo.isEditable,
                    focused = it.node.nodeInfo.isFocused,
                    visible = it.node.nodeInfo.isVisibleToUser,
                    enabled = it.node.nodeInfo.isEnabled,
                )
            },
        )
        return pick?.let { pk ->
            snap.firstOrNull { it.index == pk.index }?.node?.nodeInfo
        }
    }

    /**
     * Field ko asal focus do aur verify karo: ACTION_FOCUS ->
     * ACTION_CLICK -> center gesture, har step par focused
     * editable poll. Bina focus ACTION_PASTE aksar no-op hai,
     * keyboard jo bhi ho. Explicit target ko kabhi kisi aur
     * focused field (jaise url_bar) par swap nahi karta.
     */
    private fun focusInputNode(
        service: MobilerunAccessibilityService,
        original: AccessibilityNodeInfo,
    ): AccessibilityNodeInfo {
        fun focusedSame(): AccessibilityNodeInfo? =
            focusedEditable(service)?.takeIf {
                sameFieldNode(original, it)
            }
        focusedSame()?.let { return it }
        var node = freshInputNode(service, original) ?: original
        runCatching { node.refresh() }
        if (node.isFocused && sameFieldNode(original, node)) return node
        runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        }
        repeat(3) {
            sleepCancellable(70)
            focusedSame()?.let { return it }
        }
        node = freshInputNode(service, original) ?: node
        runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        repeat(3) {
            sleepCancellable(80)
            focusedSame()?.let { return it }
        }
        val r = nodeRectOf(node)
        if (r.right > r.left && r.bottom > r.top) {
            dispatchGestureAwait(
                (r.left + r.right) / 2, (r.top + r.bottom) / 2,
                (r.left + r.right) / 2, (r.top + r.bottom) / 2, 100,
            )
            repeat(3) {
                sleepCancellable(80)
                focusedSame()?.let { return it }
            }
        }
        val result = freshInputNode(service, original) ?: node
        GeminiLiveLog.log(
            "Paste focus: focused=${result.isFocused} " +
                "editable=${result.isEditable} " +
                "viewId=${result.viewIdResourceName}",
        )
        return result
    }

    /**
     * Read-back sirf usi field se, fresh node se: purana node
     * stale text deta tha, paste ho kar bhi fail mana jata tha
     * aur model dobara paste/copy loop mein jata tha.
     */
    private fun readBackFieldText(
        service: MobilerunAccessibilityService,
        node: AccessibilityNodeInfo,
    ): String {
        val fresh = freshInputNode(service, node)
        if (fresh != null && sameFieldNode(node, fresh)) {
            return effectiveFieldText(fresh)
        }
        return effectiveFieldText(node)
    }

    /** Paste verify poll: WebView/async field der se update hota hai. */
    private fun waitPasteVerified(
        service: MobilerunAccessibilityService,
        target: AccessibilityNodeInfo,
        intended: String,
        appendMode: Boolean,
        timeoutMs: Long = 700L,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val actual = readBackFieldText(service, target)
            val ok = if (intended.isNotEmpty()) {
                if (appendMode) {
                    GeminiLiveProtocol.pasteVerified(intended, actual)
                } else {
                    GeminiLiveProtocol.fieldHasOnlyNewText(
                        intended, actual,
                    )
                }
            } else {
                actual.isNotBlank()
            }
            if (ok) return true
            if (System.currentTimeMillis() >= deadline) return false
            sleepCancellable(90)
        }
    }

    /** Screen ke editable fields purpose ke sath parho. */
    private fun emailFieldNodes(): List<Pair<
        GeminiLiveProtocol.EmailFieldSnapshot, AccessibilityNodeInfo,
        >> = captureSnapshotFresh()
        .filter { it.node.nodeInfo.isEditable }
        .map { el ->
            val n = el.node.nodeInfo
            GeminiLiveProtocol.EmailFieldSnapshot(
                purpose = GeminiLiveProtocol.classifyField(
                    el.label, n.hintText?.toString(),
                    n.viewIdResourceName, n.inputType,
                ),
                text = effectiveFieldText(n),
                label = el.label,
            ) to n
        }

    /** Collect all visible elements (including non-clickable label TextViews) for nearby `<label>` association. */
    private fun allNodesForFormLabels(): List<GeminiLiveProtocol.ElementSummary> {
        val roots = MobilerunAccessibilityService.getInstance()
            ?.getVisibleElements() ?: return emptyList()
        val out = mutableListOf<GeminiLiveProtocol.ElementSummary>()
        val visited = Collections.newSetFromMap(IdentityHashMap<ElementNode, Boolean>())
        val suppressOwn = ownScreenSuppressed()
        var autoIdx = 10000
        fun walk(el: ElementNode) {
            if (!visited.add(el)) return
            val n = el.nodeInfo
            val pkg = n.packageName?.toString()
            if (suppressOwn && GeminiLiveProtocol.samePackage(pkg, packageName)) return
            val txt = el.text.trim().ifBlank { n.contentDescription?.toString()?.trim().orEmpty() }
            val clickable = n.isClickable ||
                n.actionList.any { a -> a.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK.id }
            if (n.isVisibleToUser && (n.isEditable || txt.isNotEmpty())) {
                out.add(
                    GeminiLiveProtocol.ElementSummary(
                        index = if (el.overlayIndex > 0) el.overlayIndex else autoIdx++,
                        label = txt.ifBlank { elementLabel(el) },
                        className = el.className,
                        editable = n.isEditable,
                        scrollable = n.isScrollable,
                        viewId = n.viewIdResourceName,
                        rect = GeminiLiveProtocol.IntRect(
                            el.rect.left, el.rect.top, el.rect.right, el.rect.bottom,
                        ),
                        clickable = clickable,
                        hint = n.hintText?.toString(),
                        inputType = n.inputType,
                        enabled = n.isEnabled,
                        packageName = pkg,
                    ),
                )
            }
            el.children.forEach { walk(it) }
        }
        roots.forEach { walk(it) }
        return out
    }

    private fun isPasswordInputNode(n: AccessibilityNodeInfo): Boolean {
        val variation = n.inputType and 0x00000ff0
        return n.isPassword ||
            variation == 0x80 || // TYPE_TEXT_VARIATION_PASSWORD
            variation == 0x90 || // TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            variation == 0xe0    // TYPE_TEXT_VARIATION_WEB_PASSWORD
    }

    private fun formFieldCandidates(
        snap: List<SnapshotElement>,
    ): List<Pair<SemanticScreenEngine.FormFieldCandidate, SnapshotElement>> {
        val allForLabels = allNodesForFormLabels()
        return snap.filter { it.node.nodeInfo.isEditable && it.node.nodeInfo.isVisibleToUser }
            .map { el ->
                val n = el.node.nodeInfo
                val ownLabel = el.label
                val hint = n.hintText?.toString()?.trim()
                val desc = n.contentDescription?.toString()?.trim()
                val vid = n.viewIdResourceName
                val rect = el.intRect()
                val summary = GeminiLiveProtocol.ElementSummary(
                    index = el.index,
                    label = ownLabel,
                    className = el.node.className,
                    editable = true,
                    scrollable = false,
                    viewId = vid,
                    rect = rect,
                    hint = hint,
                    inputType = n.inputType,
                    enabled = n.isEnabled,
                )
                val nearby = if (SemanticScreenEngine.isGenericInputLabel(desc) &&
                    SemanticScreenEngine.isGenericInputLabel(hint) &&
                    SemanticScreenEngine.isGenericInputLabel(ownLabel)
                ) {
                    SemanticScreenEngine.nearbyLabelFor(summary, allForLabels)
                } else {
                    ""
                }
                val bestLabelRaw = nearby.ifBlank { hint.orEmpty() }
                    .ifBlank { desc.orEmpty() }
                    .ifBlank { ownLabel }
                val isUrlBar = GeminiLiveProtocol.isBrowserUrlBar(
                    listOfNotNull(ownLabel, hint, desc).joinToString(" "),
                    vid,
                )
                val isPwd = SemanticScreenEngine.isSensitiveCredentialField(
                    bestLabelRaw, hint, vid, isPasswordInputNode(n),
                )
                SemanticScreenEngine.FormFieldCandidate(
                    index = el.index,
                    label = ownLabel,
                    inferredLabel = nearby,
                    hint = hint,
                    viewId = vid,
                    rect = rect,
                    enabled = n.isEnabled,
                    isUrlBar = isUrlBar,
                    isPassword = isPwd,
                    required = SemanticScreenEngine.isRequiredFieldLabel(bestLabelRaw) ||
                        SemanticScreenEngine.isRequiredFieldLabel(desc),
                    currentText = effectiveFieldText(n),
                ) to el
            }
    }

    /**
     * Muse-style atomic batch form filler: matches every requested key
     * against label/hint/viewId/nearby `<label>`, fills via fast
     * ACTION_SET_TEXT (no keyboard bounce between fields) with
     * clipboard+ACTION_PASTE fallback, read-back verifies every field,
     * and refuses password/PIN/card/OTP fields and the browser URL bar.
     */
    private fun fillForm(rawFields: String): String {
        val entries = SemanticScreenEngine.parseFormFieldsSpec(rawFields)
        if (entries.isEmpty()) {
            return "FORM FILL FAIL: fields khali ya invalid hain. JSON object bhejo, e.g. {\"Full Name\":\"Ali\",\"Email\":\"a@b.com\"}"
        }
        val service = MobilerunAccessibilityService.getInstance()
            ?: return "accessibility service off hai"
        val snap = captureSnapshotFresh()
        val pairs = formFieldCandidates(snap)
        if (pairs.isEmpty()) {
            return "FORM FILL FAIL: screen par koi editable input field nahi mila. Page load wait karo ya scroll karke inputs dikhao."
        }
        val candidates = pairs.map { it.first }
        val byIndex = pairs.associate { it.first.index to it.second }
        val used = mutableSetOf<Int>()
        val filled = mutableListOf<String>()
        val skippedSensitive = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val missing = mutableListOf<String>()
        val verifiedLink = copyVerifiedUrl.ifBlank { taskLink }
        val instr = taskInstruction.ifBlank { lastUserInstruction }

        for ((rawKey, rawValue) in entries) {
            if (SemanticScreenEngine.isSensitiveCredentialField(rawKey)) {
                skippedSensitive += rawKey
                continue
            }
            val match = SemanticScreenEngine.matchFormField(rawKey, candidates, used)
            if (match == null) {
                missing += rawKey
                continue
            }
            if (match.isPassword) {
                skippedSensitive += "$rawKey(${match.bestLabel})"
                continue
            }
            val valueToWrite = if (GeminiLiveProtocol.isLinkWorkflowInstruction(instr) &&
                verifiedLink.isNotBlank() &&
                GeminiLiveProtocol.extractFirstUrl(rawValue).isNotBlank()
            ) {
                GeminiLiveProtocol.resolvePasteText(rawValue, verifiedLink, "", instr)
            } else {
                rawValue
            }
            val el = byIndex[match.index] ?: continue
            used += match.index
            val targetNode = freshInputNode(service, el.node.nodeInfo) ?: el.node.nodeInfo
            // Try fast ACTION_SET_TEXT first (no soft-keyboard jumping between fields).
            var ok = setTextOnNode(targetNode, valueToWrite)
            var actual = ""
            if (ok) {
                sleepCancellable(90)
                actual = readBackFieldText(service, targetNode)
                ok = GeminiLiveProtocol.fieldHasOnlyNewText(valueToWrite, actual)
            }
            if (!ok) {
                // Fallback for React/WebView inputs requiring focus + ACTION_PASTE.
                val focusedTarget = focusInputNode(service, el.node.nodeInfo)
                if (match.isUrlBar || !GeminiLiveProtocol.isBrowserUrlBar(
                        focusedTarget.hintText?.toString().orEmpty(),
                        focusedTarget.viewIdResourceName,
                    )
                ) {
                    ok = pasteExactText(service, focusedTarget, valueToWrite, appendMode = false)
                    actual = readBackFieldText(service, focusedTarget)
                }
            }
            if (ok) {
                filled += "$rawKey='${actual.take(40)}'"
            } else {
                failed += "$rawKey(got='${actual.take(30)}')"
            }
        }
        GeminiLiveLog.log(
            "fillForm: filled=${filled.size} missing=${missing.size} " +
                "sensitive=${skippedSensitive.size} failed=${failed.size}",
        )
        val parts = mutableListOf<String>()
        if (filled.isNotEmpty()) {
            parts += "FORM FILL HO GAYA (${filled.size}/${entries.size} verified): ${filled.joinToString(", ")}"
        }
        if (skippedSensitive.isNotEmpty()) {
            parts += "SECURITY SKIP (user khud bhare): ${skippedSensitive.joinToString(", ")}"
        }
        if (missing.isNotEmpty()) {
            val avail = candidates.filter { !it.isUrlBar && !it.isPassword }
                .joinToString(", ") { "'${it.bestLabel.take(28)}'" }
            parts += "MISSING/UNMATCHED: ${missing.joinToString(", ")} (available: $avail — scroll ya select_option try karo)"
        }
        if (failed.isNotEmpty()) {
            parts += "FILL FAIL: ${failed.joinToString(", ")}"
        }
        if (parts.isEmpty()) return "FORM FILL FAIL: koi field fill nahi hua."
        return parts.joinToString(" | ")
    }

    /**
     * Send/submit se pehle To/Subject/Body verify; ulta likha ho to
     * khud theek karo (address To mein, content Body mein), phir batao.
     * Non-email forms (browser/Keep/Contacts) par har field label,
     * value aur empty required * warnings deta hai.
     */
    private fun verifyFields(): String {
        val pairs = emailFieldNodes()
        val fields = pairs.map { it.first }
        if (!GeminiLiveProtocol.isEmailCompose(fields)) {
            val formPairs = formFieldCandidates(captureSnapshotFresh())
                .filter { !it.first.isUrlBar }
            if (formPairs.isEmpty()) {
                return "FIELDS CHECK: koi form input field nahi dikha. Submit se pehle screen parh kar verify karo."
            }
            val missingReq = mutableListOf<String>()
            val summary = formPairs.joinToString("; ") { (c, _) ->
                val shownVal = when {
                    c.isPassword -> if (c.currentText.isNotBlank()) "***" else "EMPTY(password)"
                    c.currentText.isBlank() -> "EMPTY"
                    else -> "'${c.currentText.take(40)}'"
                }
                if (c.required && c.currentText.isBlank()) missingReq += c.bestLabel
                val reqMark = if (c.required) "*" else ""
                "${c.bestLabel}$reqMark=$shownVal"
            }
            return if (missingReq.isNotEmpty()) {
                "GALAT FIELDS, REQUIRED KHALI: ${missingReq.joinToString(", ")}. All fields: $summary"
            } else {
                "FIELDS CHECK OK: $summary"
            }
        }
        var issues = GeminiLiveProtocol.emailFieldIssues(fields)
        if (issues.isEmpty()) {
            val to = fields.firstOrNull {
                it.purpose == GeminiLiveProtocol.FieldPurpose.TO
            }?.text.orEmpty()
            GeminiLiveLog.log("Verify fields: sab sahi, To=$to")
            return "FIELDS SAHI HAIN: To='$to', Subject/Body theek " +
                "jagah par hain. Ab send/submit kar sakte ho."
        }
        // Khud fix: swapped address/content sahi fields mein daalo.
        val toPair = pairs.firstOrNull {
            it.first.purpose == GeminiLiveProtocol.FieldPurpose.TO
        }
        val bodyPair = pairs.firstOrNull {
            it.first.purpose == GeminiLiveProtocol.FieldPurpose.BODY
        }
        val subjectPair = pairs.firstOrNull {
            it.first.purpose == GeminiLiveProtocol.FieldPurpose.SUBJECT
        }
        var fixed = false
        if (toPair != null && bodyPair != null) {
            val toText = toPair.first.text
            val bodyText = bodyPair.first.text
            when {
                GeminiLiveProtocol.isOnlyEmail(bodyText) &&
                    !GeminiLiveProtocol.looksLikeEmail(toText) &&
                    (toText.isBlank() || toText.length > 30 || toText.contains(' ')) -> {
                    val ok1 = setTextOnNode(toPair.second, bodyText.trim())
                    val ok2 = setTextOnNode(bodyPair.second, toText)
                    fixed = ok1 && ok2
                }
                bodyText.isBlank() && toText.length > 80 &&
                    !GeminiLiveProtocol.isOnlyEmail(toText) -> {
                    val email = Regex(
                        """[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""",
                    ).find(toText)?.value.orEmpty()
                    if (email.isNotEmpty()) {
                        runCatching { bodyPair.second.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
                        val okBody = setTextOnNode(
                            bodyPair.second,
                            toText.replace(email, "").trim(),
                        )
                        runCatching { toPair.second.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
                        val okTo = setTextOnNode(toPair.second, email)
                        fixed = okBody && okTo
                    }
                }
            }
        }
        if (subjectPair != null &&
            GeminiLiveProtocol.isOnlyEmail(subjectPair.first.text) &&
            toPair != null && !GeminiLiveProtocol.looksLikeEmail(
                toPair.first.text,
            )
        ) {
            val ok1 = setTextOnNode(toPair.second, subjectPair.first.text.trim())
            val ok2 = setTextOnNode(subjectPair.second, "")
            fixed = ok1 && ok2
        }
        sleepCancellable(200)
        issues = GeminiLiveProtocol.emailFieldIssues(
            emailFieldNodes().map { it.first },
        )
        GeminiLiveLog.log(
            "Verify fields: issues=$issues autoFixed=$fixed",
        )
        return if (issues.isEmpty()) {
            "FIELDS THEEK KAR DIYE (khud fix): address To mein, content " +
                "Body mein hai. Ab send/submit karo."
        } else {
            "GALAT FIELDS, SUBMIT MAT KARO: " + issues.joinToString("; ") +
                ". Sahi field mein sahi cheez likho, phir verify_fields " +
                "dobara call karo."
        }
    }

    /**
     * Brightness asal mein badlo aur verify karo: pehle
     * Settings.System (write allowed ho to), warna quick settings
     * slider drag exact position par.
     */
    private fun setBrightness(level: Int?, direction: String): String {
        val resolver = contentResolver
        val currentSystem = runCatching {
            Settings.System.getInt(
                resolver, Settings.System.SCREEN_BRIGHTNESS,
            )
        }.getOrDefault(128)
        val currentPercent =
            GeminiLiveProtocol.brightnessSystemToPercent(currentSystem)
        val target = GeminiLiveProtocol.targetBrightnessPercent(
            level, direction, currentPercent,
        )
        val targetSystem =
            GeminiLiveProtocol.brightnessPercentToSystem(target)
        if (Settings.System.canWrite(this)) {
            runCatching {
                Settings.System.putInt(
                    resolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
                )
                Settings.System.putInt(
                    resolver, Settings.System.SCREEN_BRIGHTNESS,
                    targetSystem,
                )
            }
            sleepCancellable(200)
            val after = runCatching {
                Settings.System.getInt(
                    resolver, Settings.System.SCREEN_BRIGHTNESS,
                )
            }.getOrDefault(-1)
            if (after >= 0) {
                val afterPercent =
                    GeminiLiveProtocol.brightnessSystemToPercent(after)
                GeminiLiveLog.log(
                    "Brightness: $currentPercent% -> target $target% " +
                        "system=$targetSystem verify=$afterPercent%",
                )
                if (kotlin.math.abs(afterPercent - target) <= 3) {
                    return "BRIGHTNESS HO GAYI: $afterPercent% (verify ho " +
                        "gaya, pehle $currentPercent% thi)."
                }
            }
        }
        // Screen par pehle se brightness slider ho to wahi set karo.
        val visible = setSliderTool(target, "brightness", -1)
        if (visible.startsWith("SLIDER HO GAYA")) return visible
        // Write permission nahi: quick settings slider drag karo.
        GeminiLiveLog.log(
            "Brightness: system write allowed nahi, quick settings " +
                "slider drag kar raha hun target $target%",
        )
        val qsRes = globalAction(
            AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS,
            "quick settings",
        )
        val qsOpened = !GeminiLiveProtocol.isToolFailureOrBlock(qsRes)
        if (!qsOpened) {
            return "BRIGHTNESS NAHI HUI: quick settings nahi khul saki. " +
                "Settings > Display > Brightness khol kar set_slider karo."
        }
        sleepCancellable(600)
        val snapshot = captureSnapshotFresh()
        val slider = snapshot.firstOrNull { el ->
            val hay = (el.label + " " +
                (el.node.nodeInfo.viewIdResourceName ?: "")).lowercase()
            hay.contains("brightness") &&
                el.node.rect.width() > el.node.rect.height()
        }
        if (slider == null) {
            GestureController.performGlobalAction(
                AccessibilityService.GLOBAL_ACTION_BACK,
            )
            return "BRIGHTNESS NAHI HUI: quick settings mein brightness slider nahi mila. " +
                "Settings > Display > Brightness mein ja kar slider drag karo."
        }
        val rect = slider.intRect()
        val startX = GeminiLiveProtocol.sliderThumbX(rect, currentPercent)
        val point = GeminiLiveProtocol.brightnessSliderPoint(rect, target)
        cursor?.followSwipe(startX, rect.centerY, point.x, point.y, 250)
        val dragged = dispatchGestureAwait(
            startX, rect.centerY, point.x, point.y, 300,
        )
        sleepCancellable(300)
        val after = runCatching {
            Settings.System.getInt(
                resolver, Settings.System.SCREEN_BRIGHTNESS,
            )
        }.getOrDefault(-1)
        GestureController.performGlobalAction(
            AccessibilityService.GLOBAL_ACTION_BACK,
        )
        if (after < 0) {
            return "BRIGHTNESS UNVERIFIED: slider drag=$dragged target $target%, system value parhi nahi gayi."
        }
        val afterPercent =
            GeminiLiveProtocol.brightnessSystemToPercent(after)
        GeminiLiveLog.log(
            "Brightness slider drag target=$target% dragged=$dragged " +
                "verify=$afterPercent%",
        )
        return if (dragged && kotlin.math.abs(afterPercent - target) <= 12) {
            "BRIGHTNESS HO GAYI: takreeban $afterPercent% (slider drag, " +
                "verify ho gaya)."
        } else {
            "BRIGHTNESS slider drag kiya target $target% lekin verify " +
                "$afterPercent% hai, dobara set_brightness call karo."
        }
    }

    /**
     * Har slider exact percent par: pehle semantic
     * ACTION_SET_PROGRESS, na ho to thumb drag (current percent se
     * target tak, inset wala usable hissa). Brightness par adaptive
     * on rokay to pehle adaptive off. Aakhir mein fresh percent
     * parh kar verify, jhoota done nahi.
     */
    private fun setSliderTool(percent: Int, name: String, index: Int): String {
        if (percent !in 0..100) return "SLIDER NAHI HUA: percent 0-100 do"
        val target = percent
        fun freshSlider(): Pair<List<SnapshotElement>, SnapshotElement>? {
            screenEventDirty = true
            screenEventSeq.incrementAndGet()
            val snap = captureSnapshotFresh()
            val pick = GeminiLiveProtocol.pickSlider(
                summaries(snap), name, index,
            ) ?: return null
            val el = snap.firstOrNull { it.index == pick.index } ?: return null
            return snap to el
        }
        fun currentPercent(snap: List<SnapshotElement>, el: SnapshotElement): Int? {
            rangePercentOf(el.node)?.let { return it }
            val texts = mutableListOf<String>()
            el.node.nodeInfo.stateDescription?.toString()?.let { texts += it }
            texts += el.label
            // Tightly bounded vertical window (140px) so status-bar battery % isn't picked.
            val sr = el.intRect()
            snap.filter { other ->
                val r = other.intRect()
                kotlin.math.abs(r.centerY - sr.centerY) < 140 &&
                    r.left < sr.right && r.right > sr.left
            }.forEach { texts += it.label }
            return texts.firstNotNullOfOrNull { t ->
                Regex("""(\d{1,3})\s*%""").find(t)
                    ?.groupValues?.get(1)?.toIntOrNull()
                    ?.takeIf { it in 0..100 }
            }
        }
        val firstPair = freshSlider()
            ?: return "SLIDER NAHI MILA: screen par slider nahi dikha, " +
                "pehle wo page kholo jahan slider hai phir set_slider karo"
        var snapNow = firstPair.first
        var slider = firstPair.second
        val before = currentPercent(snapNow, slider)
        // Adaptive brightness value rokta hai: sirf brightness task par off karo.
        if (name.contains("bright", ignoreCase = true) ||
            slider.label.contains("bright", ignoreCase = true)) {
            val adaptive = snapNow.firstOrNull { el ->
                val l = el.label.lowercase()
                l.contains("adaptive") && l.contains("bright") &&
                    el.node.nodeInfo.isCheckable &&
                    el.node.nodeInfo.isChecked
            }
            if (adaptive != null) {
                GeminiLiveLog.log("Slider: adaptive brightness ON tha, pehle off")
                runCatching {
                    adaptive.node.nodeInfo.performAction(
                        AccessibilityNodeInfo.ACTION_CLICK)
                }
                sleepCancellable(350)
                freshSlider()?.let { snapNow = it.first; slider = it.second }
            }
        }
        fun attempt(el: SnapshotElement, forceDrag: Boolean = false): String {
            val ri = el.node.nodeInfo.rangeInfo
            if (!forceDrag && ri != null) {
                val value = GeminiLiveProtocol.percentToRangeValue(
                    ri.min, ri.max, target)
                val args = Bundle().apply {
                    putFloat(
                        AccessibilityNodeInfo
                            .ACTION_ARGUMENT_PROGRESS_VALUE, value)
                }
                val ok = runCatching {
                    el.node.nodeInfo.performAction(
                        AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args)
                }.getOrDefault(false)
                GeminiLiveLog.log(
                    "Slider semantic set: index=${el.index} " +
                        "label='${el.label}' target=$target% " +
                        "value=$value range=${ri.min}..${ri.max} ok=$ok")
                if (ok) return "semantic"
            }
            // Drag fallback: thumb current jagah se target tak.
            val rect = el.intRect()
            val fromPercent = before ?: 50
            val fromX = GeminiLiveProtocol.sliderThumbX(rect, fromPercent)
            val toX = GeminiLiveProtocol.sliderThumbX(rect, target)
            cursor?.followSwipe(fromX, rect.centerY, toX, rect.centerY, 350)
            val ok = dispatchGestureAwait(
                fromX, rect.centerY, toX, rect.centerY, 450)
            GeminiLiveLog.log(
                "Slider drag: index=${el.index} from=$fromPercent% " +
                    "to=$target% x=$fromX->$toX y=${rect.centerY} ok=$ok")
            return if (ok) "drag" else "fail"
        }
        var method = attempt(slider)
        sleepCancellable(350)
        var afterPair = freshSlider()
        var after = afterPair?.let { currentPercent(it.first, it.second) }
        // Retry with drag fallback if semantic set didn't move the slider.
        if (after == null || kotlin.math.abs(after - target) > 5) {
            afterPair?.let { method = attempt(it.second, forceDrag = method == "semantic") }
            sleepCancellable(350)
            afterPair = freshSlider()
            after = afterPair?.let { currentPercent(it.first, it.second) }
        }
        GeminiLiveLog.log(
            "Slider verify: target=$target% before=$before after=$after " +
                "method=$method")
        return if (after != null && kotlin.math.abs(after - target) <= 5) {
            "SLIDER HO GAYA: ${slider.label.ifBlank { name }} " +
                "$before% -> $after% (target $target%, $method, verify)"
        } else {
            "SLIDER ADHOORA: target $target% tha, ab ${after ?: -1}% hai " +
                "($method). Dobara set_slider($target) karo ya " +
                "ask_user se poochho."
        }
    }

    /**
     * Deterministic Send: find the send button in the snapshot (label/view-id
     * "send", else the icon button right of the input field) and tap it with
     * cursor + verified-tap logic. No confirmation: Zohaib ordered direct send.
     */
    private fun tapSend(): String {
        GeminiLiveProtocol.recipientBlockReason(
            taskInstruction.ifBlank { lastUserInstruction },
            allElementTexts(),
        )?.let { reason ->
            GeminiLiveLog.log("Tap send ROKA recipient guard: $reason")
            return "SEND ROK DIYA: $reason"
        }
        val fieldPairs = runCatching { emailFieldNodes() }
            .getOrDefault(emptyList())
        if (GeminiLiveProtocol.isEmailCompose(fieldPairs.map { it.first })) {
            val verdict = verifyFields()
            if (verdict.startsWith("GALAT FIELDS")) {
                return "SEND ROK DIYA: $verdict"
            }
            GeminiLiveLog.log("Tap send se pehle fields verify: $verdict")
        }
        val service = MobilerunAccessibilityService.getInstance()
            ?: return "accessibility service off hai"
        val snapshot = captureSnapshotFresh()
        val inputRect = focusedEditable(service)?.let { node ->
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.isEmpty) null
            else GeminiLiveProtocol.IntRect(r.left, r.top, r.right, r.bottom)
        } ?: GeminiLiveProtocol.pickInputField(
            snapshot.map {
                GeminiLiveProtocol.InputCandidate(
                    index = it.index,
                    label = it.label,
                    viewId = it.node.nodeInfo.viewIdResourceName,
                    rect = it.intRect(),
                    editable = it.node.nodeInfo.isEditable,
                    focused = it.node.nodeInfo.isFocused,
                    visible = it.node.nodeInfo.isVisibleToUser,
                    enabled = it.node.nodeInfo.isEnabled,
                )
            },
        )?.rect
        val pick = GeminiLiveProtocol.pickSendCandidate(
            snapshot.map {
                GeminiLiveProtocol.SendCandidate(
                    index = it.index,
                    label = it.label,
                    viewId = it.node.nodeInfo.viewIdResourceName,
                    rect = it.intRect(),
                    clickable = it.node.nodeInfo.isClickable,
                    editable = it.node.nodeInfo.isEditable,
                )
            },
            inputRect,
        ) ?: run {
            GeminiLiveLog.log("Tap send: send button nahi mila")
            return "send button nahi mila, get_screen_elements se dekho " +
                "phir tap_element se send tap karo"
        }
        val element = snapshot.first { it.index == pick.index }
        val photoFresh = (capturedImage != null ||
            lastPhotoTakenAtMs > 0L) &&
            System.currentTimeMillis() -
            maxOf(capturedImageAtMs, lastPhotoTakenAtMs) < 1_800_000L
        run {
            val fieldTexts = fieldPairs.map { it.first.text } + snapshot
                .filter { it.node.nodeInfo.isEditable }
                .map { it.label }
            val previewLabels = allElementTexts() + snapshot.flatMap { el ->
                val vid = el.node.nodeInfo.viewIdResourceName.orEmpty()
                if (vid.isBlank()) listOf(el.label) else listOf(el.label, vid)
            }
            GeminiLiveProtocol.sendPreVerifyBlock(
                taskInstruction.ifBlank { lastUserInstruction },
                fieldTexts, previewLabels,
                pick.label, hasCapturedPhoto = photoFresh,
            )?.let { block ->
                GeminiLiveLog.log("Send pre-verify gate: $block")
                return block
            }
            GeminiLiveLog.log(
                "Send pre-verify gate: OK content/attachment " +
                    "verify, send candidate '${pick.label}'",
            )
        }
        GeminiLiveLog.log(
            "Tap send: candidate index ${pick.index} '${pick.label}' " +
                "viewId=${pick.viewId ?: "-"} bounds=${pick.rect}",
        )
        // Single-shot tap via node click first (never fire 3x retries that double-send).
        val beforeHash = screenHash()
        val rect = effectiveRect(element)
        cursor?.moveToAndPulse(rect.centerX(), rect.centerY(), holdMs = 0)
        var ok = runCatching {
            element.node.nodeInfo.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }.getOrDefault(false)
        if (!ok) {
            ok = dispatchGestureAwait(
                rect.centerX(), rect.centerY(), rect.centerX(), rect.centerY(),
                GeminiLiveProtocol.TAP_DURATION_MS,
            )
        }
        val changed = waitForScreenChange(beforeHash, 600)
        val inputCleared = runCatching {
            focusedEditable(service)?.let { effectiveFieldText(it).isBlank() } ?: false
        }.getOrDefault(false)
        return if (ok && (changed || inputCleared)) {
            "message send ho gaya (index ${pick.index} '${pick.label}', verified=${changed || inputCleared})"
        } else if (ok) {
            "message send tap ho gaya (index ${pick.index} '${pick.label}'), screen verify karo dobara tap mat karo"
        } else {
            "send tap fail: button click/gesture reject hua"
        }
    }

    /**
     * Press Enter / keyboard action on the focused field.
     * Order: FreePilotKeyboardIME.performEditorAction(actionId) ->
     * ACTION_IME_ENTER (API 30+) -> search button tap (only for action='search').
     */
    private fun pressEnter(
        actionName: String,
        expectedText: String? = null,
    ): String {
        val normalized = actionName.trim().lowercase().ifEmpty { "search" }
        val actionId = when (normalized) {
            "go" -> EditorInfo.IME_ACTION_GO
            "done" -> EditorInfo.IME_ACTION_DONE
            "send" -> EditorInfo.IME_ACTION_SEND
            "next" -> EditorInfo.IME_ACTION_NEXT
            else -> EditorInfo.IME_ACTION_SEARCH
        }
        fun focusedNode(): AccessibilityNodeInfo? = runCatching {
            MobilerunAccessibilityService.getInstance()
                ?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }.getOrNull()
        val focused0 = focusedNode()
        val focusedText = if (focused0 != null && !focused0.isShowingHintText) {
            focused0.text?.toString()?.trim()
        } else null
        runCatching { focused0?.recycle() }
        val textToSubmit = expectedText?.trim()?.takeIf { it.isNotEmpty() }
            ?: focusedText.orEmpty()
        val now = System.currentTimeMillis()
        val isSearch = normalized == "search" || normalized == "go"
        val taskText = taskInstruction.ifBlank { lastUserInstruction }
        val alreadySubmittedForPlay = isSearch &&
            GeminiLiveProtocol.isSearchAlreadySubmittedForTask(
                lastEnterText = lastEnterText,
                lastEnterAtMs = lastEnterAtMs,
                playSearchQuery = playSearchQuery,
                playSearchSubmittedAtMs = playSearchSubmittedAtMs,
                instruction = taskText,
                targetQuery = textToSubmit.ifBlank { playSearchQuery.ifBlank { lastEnterText } },
                nowMs = now,
            )
        if (alreadySubmittedForPlay ||
            (isSearch && GeminiLiveProtocol.duplicateSearchSubmit(
                lastEnterText, textToSubmit, now - lastEnterAtMs,
            )) ||
            GeminiLiveProtocol.isDuplicateSubmit(
                lastEnterText, textToSubmit, now - lastEnterAtMs,
            )
        ) {
            val prevQuery = textToSubmit.ifBlank { lastEnterText.ifBlank { playSearchQuery } }
            GeminiLiveLog.log("Press enter blocked (duplicate submit): '$prevQuery'")
            return "already submitted '$prevQuery' — dobara press_enter mat karo, " +
                "screen/results par agla step dekho."
        }
        val verifiedApp = GeminiLiveProtocol.isVerifiedSearchApp(currentPackage())
        val beforeLabels = runCatching {
            captureSnapshotFresh().map { it.label }
        }.getOrDefault(emptyList())
        val before = screenHash()

        // Verified submit chain, dono keyboards par: FreePilot IME
        // ho ya user ka apna, har qadam ke baad results verify.
        // Enter dabne ke baad agar screen transition/keyboard band
        // ho jaye ya results aa jayen to agli fallback kabhi mat
        // chalao (warna YouTube par dobara search ho jati thi).
        val attempts = mutableListOf<Pair<String, () -> Boolean>>()
        attempts += "freepilot-ime-$normalized" to {
            val ime = FreePilotKeyboardIME.getInstance()
            ime != null && ime.hasInputConnection() &&
                ime.performEditorAction(actionId)
        }
        // Har keyboard par: ACTION_IME_ENTER focused field par
        // chalta hai chahe Gboard/Samsung/FreePilot koi bhi ho.
        // Pehle ye sirf search par tha, is liye user keyboard par
        // done/send/next/newline enter fail hota tha.
        attempts += "ime-enter-action" to {
            if (Build.VERSION.SDK_INT < 30) false else {
                val f = focusedNode()
                val ok = f != null && runCatching {
                    f.performAction(
                        AccessibilityNodeInfo.AccessibilityAction
                            .ACTION_IME_ENTER.id,
                    )
                }.getOrDefault(false)
                runCatching { f?.recycle() }
                ok
            }
        }
        if (isSearch) {
            attempts += "ime-enter-key" to {
                FreePilotKeyboardIME.getInstance()?.sendEnterKey() == true
            }
            attempts += "search-button-tap" to {
                val btn = captureSnapshotFresh().firstOrNull { el ->
                    val v = (el.node.nodeInfo.viewIdResourceName ?: "")
                        .lowercase()
                    val l = el.label.trim().lowercase()
                    !el.node.nodeInfo.isEditable &&
                        el.node.nodeInfo.isClickable &&
                        el.node.nodeInfo.isEnabled &&
                        (l == "search" || l == "enter" ||
                            v.contains("search_button") ||
                            v.contains("search_icon") ||
                            v.endsWith(":id/search"))
                }
                btn != null && !GeminiLiveProtocol.isToolFailureOrBlock(
                    performTap(btn, false, "Press enter fallback"),
                )
            }
        }
        var method: String? = null
        var verified = false
        var transitionedLoading = false
        for ((name, attempt) in attempts) {
            val dispatched = runCatching { attempt() }.getOrDefault(false)
            if (!dispatched) continue
            if (method == null) method = name
            if (!isSearch) { verified = true; method = name; break }
            // Results settle ka mauqa do (2.2s tak), phir verify.
            val deadline = System.currentTimeMillis() + 2200
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(220)
                val afterSnap = runCatching { captureSnapshotFresh() }
                    .getOrDefault(emptyList())
                val after = afterSnap.map { it.label }
                if (GeminiLiveProtocol.searchResultsVerified(
                        beforeLabels, after, textToSubmit,
                    )
                ) { verified = true; break }
                val hashChanged = screenHash() != before
                val stillFocusedEditable = runCatching {
                    val f = focusedNode()
                    val isEd = f?.isEditable == true
                    runCatching { f?.recycle() }
                    isEd
                }.getOrDefault(false)
                if (!verifiedApp && hashChanged && after != beforeLabels) {
                    verified = true
                    break
                }
                // YouTube/TikTok search submit ho chuka aur app loading /
                // results screen par chali gayi (keyboard band ya focus
                // editable field se hat gaya): dobara submit bilkul mat karo.
                if (verifiedApp && hashChanged && (!isSoftKeyboardOpen() || !stillFocusedEditable)) {
                    transitionedLoading = true
                }
            }
            if (!verified && transitionedLoading) {
                verified = true
            }
            GeminiLiveLog.log(
                "Search submit attempt $name verified=$verified " +
                    "loadingTransition=$transitionedLoading pkg=${currentPackage()}",
            )
            if (verified) { method = name; break }
        }
        val changed = screenHash() != before
        if (verified || (isSearch && method != null && changed)) {
            if (textToSubmit.isNotBlank()) lastEnterText = textToSubmit
            lastEnterAtMs = System.currentTimeMillis()
            if (isSearch) waitSearchSettle(lastEnterText)
        }
        GeminiLiveLog.log(
            "Press enter ($normalized) method=${method ?: "fail"} " +
                "verified=$verified screenChanged=$changed",
        )
        return when {
            verified || (isSearch && method != null && changed) ->
                "enter pressed via $method, search verified " +
                    "(screenChanged=$changed)"
            method != null -> "SEARCH VERIFY NAHI HUA: enter bheja " +
                "($method) lekin results nahi aye. Submit record " +
                "nahi kiya, dobara press_enter ya screen wala " +
                "Search button tap karo, query dobara type mat karo."
            else -> "enter fail: focused field nahi mila ya keyboard " +
                "action support nahi"
        }
    }


    // ---- Extra capability tools (screenshot, system, clipboard, intents) ----

    private fun globalAction(action: Int, label: String): String {
        val ok = GestureController.performGlobalAction(action)
        GeminiLiveLog.log("Tool $label: ${if (ok) "ok" else "fail"}")
        return if (ok) "$label khul gaya" else "$label fail"
    }

    private fun lockScreen(): String {
        if (Build.VERSION.SDK_INT < 28) return "lock screen is Android version par support nahi"
        val ok = GestureController.performGlobalAction(
            AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN,
        )
        GeminiLiveLog.log("Tool lock screen: ${if (ok) "ok" else "fail"}")
        return if (ok) "screen lock ho gayi" else "lock fail"
    }

    private fun adjustVolume(direction: Int, label: String): String {
        val am = getSystemService(AudioManager::class.java)
        am.adjustStreamVolume(
            AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI,
        )
        val level = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        GeminiLiveLog.log("Tool $label: level $level/$max")
        return "$label ho gaya, volume $level/$max"
    }

    /**
     * Torch via CameraManager ONLY (never quick-settings tiles, which the
     * model guessed wrong: flashlight command turned on Bluetooth).
     * Verified with TorchCallback: reports the ACTUAL torch state.
     */
    private fun setFlashlight(on: Boolean): String {
        val cm = getSystemService(CameraManager::class.java)
        val cameraId = try {
            cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id)
                    .get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        } catch (e: Exception) {
            null
        } ?: return "flashlight wala camera nahi mila"

        val latch = CountDownLatch(1)
        val actualStateRef = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
        val unavailableRef = java.util.concurrent.atomic.AtomicBoolean(false)
        val callback = object : CameraManager.TorchCallback() {
            override fun onTorchModeChanged(id: String, enabled: Boolean) {
                if (id == cameraId) {
                    actualStateRef.set(enabled)
                    if (enabled == on) latch.countDown()
                }
            }
            override fun onTorchModeUnavailable(id: String) {
                if (id == cameraId) {
                    unavailableRef.set(true)
                    latch.countDown()
                }
            }
        }
        return try {
            cm.registerTorchCallback(callback, mainHandler)
            // Initial callback reports current state; give it a moment, then set.
            Thread.sleep(150)
            if (unavailableRef.get()) {
                return "flashlight unavailable hai (camera use mein hai?)"
            }
            if (actualStateRef.get() == on) {
                GeminiLiveLog.log("Tool flashlight: pehle se ${if (on) "on" else "off"} (verified)")
                return "flashlight pehle se ${if (on) "on" else "off"} hai (verified)"
            }
            cm.setTorchMode(cameraId, on)
            val confirmed = latch.await(1500, TimeUnit.MILLISECONDS) &&
                actualStateRef.get() == on
            GeminiLiveLog.log(
                "Tool flashlight: requested=${if (on) "on" else "off"} " +
                    "actual=${actualStateRef.get()} verified=$confirmed " +
                    "unavailable=${unavailableRef.get()}",
            )
            when {
                confirmed ->
                    "flashlight ${if (on) "on" else "off"} ho gayi (verified)"
                unavailableRef.get() ->
                    "flashlight unavailable hai (camera use mein hai?)"
                else ->
                    "flashlight command bheja lekin state verify nahi hua " +
                        "(actual=${actualStateRef.get() ?: "unknown"})"
            }
        } catch (e: Exception) {
            "flashlight fail: ${GeminiLiveProtocol.errorText(e)} (camera use mein ho sakta hai)"
        } finally {
            runCatching { cm.unregisterTorchCallback(callback) }
        }
    }

    /**
     * Mobile data/Bluetooth/Airplane/Wi-Fi exact tile toggle.
     * Pehle koi deterministic tool nahi tha, model Quick Settings
     * mein icon guess karke data ki jagah Bluetooth on kar deta
     * tha. Ab exact label, state pehle parho, zaroorat ho tab tap,
     * phir fresh state verify. Guess kabhi nahi.
     */
    private fun toggleQuickSetting(
        tileArg: String, onArg: Boolean?,
    ): String {
        val task = taskInstruction.ifBlank { lastUserInstruction }
        val parsed = GeminiLiveProtocol.parseQuickTileCommand(task)
        val tile = tileArg.trim().lowercase()
            .ifBlank { parsed?.tile ?: "" }
        val desired = onArg ?: parsed?.on
        if (tile !in setOf(
                "mobile_data", "bluetooth", "airplane", "wifi",
            )
        ) return "toggle_quick_setting: tile mobile_data/bluetooth/" +
            "airplane/wifi mein se do"
        fun findTile(): SnapshotElement? =
            captureSnapshotFresh().firstOrNull {
                GeminiLiveProtocol.quickTileLabelMatches(tile, it.label)
            }
        var el: SnapshotElement? = findTile()
        if (el == null) {
            // Pehla swipe notifications, dusra poori tiles. Tile na
            // mile to side page swipe, phir bhi na mile to saaf fail,
            // dusra tile kabhi nahi dabega.
            for (attempt in 0 until 4) {
                if (attempt < 2) {
                    GestureController.performGlobalAction(
                        AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS,
                    )
                } else {
                    dispatchGestureAwait(
                        (screenW * 0.85).toInt(), (screenH * 0.3).toInt(),
                        (screenW * 0.15).toInt(), (screenH * 0.3).toInt(),
                        350,
                    )
                }
                sleepCancellable(700)
                el = findTile()
                if (el != null) break
            }
        }
        val tileEl = el ?: return "QUICK TILE NAHI MILA: exact " +
            "'$tile' label wala tile Quick Settings mein nahi dikha, " +
            "guess karke dusra tile nahi dabaya. Tile add karke " +
            "phir bolo."
        fun stateOf(e: SnapshotElement): Boolean? =
            GeminiLiveProtocol.quickTileState(
                e.label, e.node.nodeInfo.isCheckable,
                e.node.nodeInfo.isChecked,
            )
        val before = stateOf(tileEl)
        GeminiLiveLog.log(
            "Quick tile exact: '$tile' label='${tileEl.label}' " +
                "stateBefore=$before desired=$desired",
        )
        if (desired != null && before == desired) {
            return "QUICK TILE VERIFY: $tile pehle se " +
                (if (desired) "ON" else "OFF") +
                " hai ('${tileEl.label}'), tap nahi kiya"
        }
        val tapRes = performTap(tileEl, false, "Quick tile $tile")
        if (GeminiLiveProtocol.isToolFailureOrBlock(tapRes)) {
            return "QUICK TILE TAP FAIL: $tile '$tapRes'"
        }
        var afterEl: SnapshotElement? = null
        var after: Boolean? = null
        val pollDeadline = System.currentTimeMillis() + 1000L
        while (System.currentTimeMillis() <= pollDeadline && !isTaskCancelled()) {
            sleepCancellable(120)
            afterEl = findTile()
            after = afterEl?.let { stateOf(it) }
            if ((desired != null && after == desired) ||
                (desired == null && after != null && before != null && after != before)
            ) {
                break
            }
        }
        GeminiLiveLog.log(
            "Quick tile after: label='${afterEl?.label}' state=$after",
        )
        return when {
            desired != null && after == desired ->
                "QUICK TILE VERIFY: $tile ab " +
                    (if (desired) "ON" else "OFF") +
                    " hai ('${afterEl?.label}')"
            desired == null && after != null ->
                "QUICK TILE VERIFY: $tile ab " +
                    (if (after) "ON" else "OFF") +
                    " hai ('${afterEl?.label}')"
            after != null && before != null && after != before ->
                "QUICK TILE: $tile state badal gaya " +
                    "$before -> $after ('${afterEl?.label}')"
            else ->
                "QUICK TILE TAP HUA lekin state verify nahi hua: " +
                    "$tile label='${afterEl?.label}' state=$after, " +
                    "dobara guess tap mat karo"
        }
    }

    private fun openWifiPanel(): String {
        val action = if (Build.VERSION.SDK_INT >= 29) {
            Settings.Panel.ACTION_WIFI
        } else {
            Settings.ACTION_WIFI_SETTINGS
        }
        return try {
            startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            GeminiLiveLog.log("Tool wifi_panel: khula")
            "Wi-Fi panel khul gaya, label parh kar Wi-Fi switch tap karo " +
                "aur state verify karo"
        } catch (e: Exception) {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_WIFI_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                "Wi-Fi settings khul gayi, labeled switch tap karo"
            }.getOrElse { "Wi-Fi panel khul nahi saka: ${GeminiLiveProtocol.errorText(e)}" }
        }
    }

    private fun openBluetoothPanel(): String {
        return try {
            startActivity(
                Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            GeminiLiveLog.log("Tool bluetooth_panel: khula")
            "Bluetooth settings khul gayi, label parh kar Bluetooth switch " +
                "tap karo aur state verify karo"
        } catch (e: Exception) {
            "Bluetooth settings khul nahi saki: ${GeminiLiveProtocol.errorText(e)}"
        }
    }

    private fun takeScreenshot(): String {
        // Hide cursor briefly so the saved shot is clean, wait a frame.
        cursor?.setTemporarilyHidden(true)
        Thread.sleep(200)
        val bitmap = try {
            captureFrameBitmap()
        } finally {
            cursor?.setTemporarilyHidden(false)
        } ?: return "screenshot fail: frame nahi mila"
        val name = "FreePilot_" +
            java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
                .format(java.util.Date()) + ".png"
        return try {
            val saved = savePngToPictures(bitmap, name)
            GeminiLiveLog.log("Tool screenshot: $saved")
            "screenshot save ho gaya: $saved"
        } catch (e: Exception) {
            "screenshot save fail: ${GeminiLiveProtocol.errorText(e)}"
        } finally {
            bitmap.recycle()
        }
    }

    private fun savePngToPictures(bitmap: Bitmap, name: String): String {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_PICTURES + "/FreePilot",
                )
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values,
            ) ?: throw IllegalStateException("MediaStore insert fail")
            return try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                        throw IllegalStateException("PNG compress fail")
                    }
                } ?: throw IllegalStateException("output stream nahi mila")
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                "Pictures/FreePilot/$name"
            } catch (e: Exception) {
                runCatching { contentResolver.delete(uri, null, null) }
                throw e
            }
        }
        val dir = java.io.File(
            getExternalFilesDir(Environment.DIRECTORY_PICTURES), "FreePilot",
        )
        dir.mkdirs()
        val file = java.io.File(dir, name)
        java.io.FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        return file.absolutePath
    }

    private fun setClipboardVerified(text: String): Boolean {
        val cm = getSystemService(ClipboardManager::class.java) ?: return false
        val setOk = runCatching {
            cm.setPrimaryClip(ClipData.newPlainText("FreePilot", text))
        }.isSuccess
        if (!setOk) {
            GeminiLiveLog.log("Clipboard set fail")
            return false
        }
        // Read-back jahan allowed ho; background restriction par khali
        // aa sakta hai, tab bhi paste try hoga aur field verify karega.
        val back = runCatching {
            cm.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        }.getOrDefault("")
        val ok = back == text
        GeminiLiveLog.log(
            "Clipboard set: ${text.length} chars readBack=" +
                if (ok) "match" else "khali/alag (background restriction?)",
        )
        return ok
    }

    private fun clipboardSet(text: String): String {
        if (text.isEmpty()) return "empty text"
        // Verified link immutable: naam/title, Instagram link,
        // site URL ya koi bhi dusri cheez clipboard_set se usay
        // overwrite nahi karegi. Pehle sirf downloader URL
        // rukta tha, is liye copy ke baad naam copy ho jata tha
        // aur phir wahi/galat link paste hota tha.
        val lockVerified = copyVerifiedUrl.ifBlank { taskLink }
        GeminiLiveProtocol.clipboardWriteBlock(
            text, lockVerified,
            taskInstruction.ifBlank { lastUserInstruction },
        )?.let { block ->
            GeminiLiveLog.log(
                "Clipboard lock: '${text.take(60)}' roka, " +
                    "verified link clipboard par wapas",
            )
            if (lockVerified.isNotBlank()) {
                setClipboardVerified(lockVerified)
            }
            return block
        }
        val verified = setClipboardVerified(text)
        return if (verified) {
            "clipboard mein copy ho gaya (verify ho gaya)"
        } else {
            "clipboard mein copy kar diya, read-back verify nahi hua " +
                "(background restriction ho sakti hai), paste karke field check karo"
        }
    }

    private fun clipboardGet(): String {
        // Read-only: clipboard parhna taskLink ko kabhi set/overwrite
        // nahi karta (identity lock wala purana rasta stale link ko
        // permanent bana deta tha).
        val text = clipboardTextNow()
        GeminiLiveLog.log("Tool clipboard_get: ${text.length} chars")
        return if (text.isEmpty()) {
            "clipboard khali hai ya background mein parhna allowed nahi"
        } else {
            "clipboard text: $text"
        }
    }

    /**
     * Exact text paste chain: clipboard set (verify) -> focus -> ACTION_PASTE
     * -> field read-back. Poora text ek sath, digit-by-digit kabhi nahi.
     * User ka apna keyboard chalega, app keyboard lazmi nahi.
     */
    private fun pasteExactText(
        service: MobilerunAccessibilityService,
        node: AccessibilityNodeInfo,
        text: String,
        appendMode: Boolean = false,
    ): Boolean {
        val clipVerified = setClipboardVerified(text)
        val target = focusInputNode(service, node)
        val beforeLen = effectiveFieldText(target).length
        runCatching {
            target.performAction(
                AccessibilityNodeInfo.ACTION_SET_SELECTION,
                android.os.Bundle().apply {
                    putInt(
                        AccessibilityNodeInfo
                            .ACTION_ARGUMENT_SELECTION_START_INT,
                        if (appendMode) beforeLen else 0,
                    )
                    putInt(
                        AccessibilityNodeInfo
                            .ACTION_ARGUMENT_SELECTION_END_INT,
                        beforeLen,
                    )
                },
            )
        }
        val ok = runCatching {
            target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }.getOrDefault(false)
        val verified = waitPasteVerified(
            service, target, text, appendMode,
        )
        // Internal paste ke liye clipboard istemal hua tha:
        // verified link wapas clipboard par, taake agla paste
        // naam/galat text na utha le.
        val lockLink = copyVerifiedUrl.ifBlank { taskLink }
        if (lockLink.isNotBlank() && text.trim() != lockLink) {
            setClipboardVerified(lockLink)
            GeminiLiveLog.log(
                "Clipboard lock restore: verified link wapas",
            )
        }
        GeminiLiveLog.log(
            "Paste chain clipboard+ACTION_PASTE ok=$ok " +
                "verified=$verified clipReadBack=$clipVerified " +
                "focused=${target.isFocused} append=$appendMode " +
                "intended='${text.take(60)}' " +
                "actual='${readBackFieldText(service, target).take(60)}'",
        )
        return verified
    }

    private fun pasteIntoField(text: String): String {
        val trimmedInput = text.trim()
        val nonTruncatedText = if (GeminiLiveProtocol.looksTruncatedUrl(trimmedInput)) {
            when {
                taskLink.isNotBlank() && !GeminiLiveProtocol.looksTruncatedUrl(taskLink) -> {
                    GeminiLiveLog.log("Paste substituted truncated '$trimmedInput' -> taskLink")
                    taskLink
                }
                else -> {
                    val clip = runCatching {
                        val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                            as? android.content.ClipboardManager
                        cm?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
                    }.getOrNull()
                    if (!clip.isNullOrBlank() && !GeminiLiveProtocol.looksTruncatedUrl(clip)) {
                        GeminiLiveLog.log("Paste substituted truncated '$trimmedInput' -> clipboard")
                        ""
                    } else {
                        return "paste fail: link truncated hai ('$trimmedInput'). " +
                            "Pehle Share -> Copy Link se poora URL clipboard mein copy karo."
                    }
                }
            }
        } else {
            text
        }
        val source = GeminiLiveProtocol.decidePasteSource(
            nonTruncatedText, taskInstruction,
        )
        val clipNow = runCatching {
            getSystemService(ClipboardManager::class.java)?.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        }.getOrDefault("")
        // "jo copy hai" bola ho to live clipboard sach hai, lekin
        // downloading website ka URL clipboard mein aa gaya ho to
        // wo kabhi paste nahi hoga: sirf verified copied video
        // URL (copyVerifiedUrl/taskLink) paste hoga. Pehle ye
        // branch exactPasteText ko bypass karke site URL paste
        // kar deti thi, copy exact honay ke bawajood.
        val verifiedPasteLink = copyVerifiedUrl.ifBlank { taskLink }
        val pasteInstr = taskInstruction.ifBlank { lastUserInstruction }
        // Lock: link workflow mein clipboard/input mein naam,
        // Instagram link ya site URL jo bhi ho, paste sirf
        // verified copied link hoga. Pehle CLIPBOARD branch
        // clipNow ko seedha trust karti thi (sirf site URL
        // rukta tha), is liye galat platform link paste hua.
        val pkgForPaste = currentPackage()?.lowercase().orEmpty()
        val spokenTextApp = listOf(
            "whatsapp", "telegram", "bard", "gemini",
            "chatgpt", "gmail", "messaging",
        ).any { pkgForPaste.contains(it) }
        val exactText = if (
            source == GeminiLiveProtocol.PasteSource.SPOKEN_WORDS &&
            spokenTextApp &&
            GeminiLiveProtocol.extractFirstUrl(nonTruncatedText)
                .isBlank()
        ) {
            // Message/prompt app mein bola hua text exact hai,
            // link lock sirf link field/clipboard paste par hai.
            nonTruncatedText.trim()
        } else if (
            source == GeminiLiveProtocol.PasteSource.CLIPBOARD
        ) {
            GeminiLiveProtocol.resolvePasteText(
                "", verifiedPasteLink, clipNow, pasteInstr,
            )
        } else {
            GeminiLiveProtocol.resolvePasteText(
                nonTruncatedText, verifiedPasteLink, clipNow,
                pasteInstr,
            )
        }
        if (exactText.isNotBlank() &&
            exactText != clipNow.trim() &&
            exactText == verifiedPasteLink
        ) {
            GeminiLiveLog.log(
                "Paste lock: clipboard/input " +
                    "'${clipNow.take(60)}' ki jagah verified " +
                    "copied link paste hoga",
            )
        }
        // Site URL paste block: effective text downloader host
        // ka ho to ruk jao, field mein kabhi nahi jayega.
        if (exactText.isNotBlank() &&
            GeminiLiveProtocol.isDownloaderHost(
                GeminiLiveProtocol.extractFirstUrl(exactText),
            )
        ) {
            return "PASTE ROKA: ye downloading website ka URL " +
                "hai, copied video link nahi. Pehle copy_video_link " +
                "se asal video link copy karo, phir wahi paste hoga."
        }
        if (exactText.isBlank() &&
            GeminiLiveProtocol.isLinkWorkflowInstruction(pasteInstr)
        ) {
            return "PASTE ROKA: verified copied link nahi hai ya " +
                "clipboard/input galat platform ka link hai, " +
                "purana/naam paste nahi hoga. Pehle " +
                "copy_video_link se asal link copy+verify karo."
        }
        if (exactText.isBlank() &&
            (GeminiLiveProtocol.isPlaceholderUrl(nonTruncatedText) ||
                GeminiLiveProtocol.extractFirstUrl(nonTruncatedText)
                    .isNotBlank())
        ) {
            return "PASTE ROKA: ye example/fake ya unverified link " +
                "hai, exact copied link nahi. Pehle copy_video_link " +
                "se asal link copy karo, phir paste hoga."
        }
        // Effective text clipboard mein set+verify karke paste hota
        // hai (har keyboard par ACTION_PASTE/set-text chalta hai).
        val effectiveText = when {
            exactText.isNotBlank() -> {
                setClipboardVerified(exactText)
                exactText
            }
            else -> ""
        }
        if (exactText != nonTruncatedText.trim()) {
            GeminiLiveLog.log(
                "Exact link paste: model/clipboard text ki jagah " +
                    "taskLink paste hoga",
            )
        }
        GeminiLiveLog.log(
            "Paste source: $source (textArg=${text.length} chars, " +
                "effective=${effectiveText.length}, instruction='${taskInstruction.take(80)}')",
        )
        val service = MobilerunAccessibilityService.getInstance()
            ?: return "accessibility service off hai"
        var node = focusedEditable(service)
        // Focus URL bar par ho aur page input maujood ho to page
        // input hi target hai, link address bar mein kabhi nahi.
        if (node != null && GeminiLiveProtocol.isBrowserUrlBar(
                node.text?.toString().orEmpty() + " " +
                    (node.hintText?.toString().orEmpty()),
                node.viewIdResourceName,
            ) && !taskInstruction.lowercase().contains("address bar") &&
            !taskInstruction.lowercase().contains("url bar")
        ) {
            GeminiLiveLog.log(
                "Paste target URL bar tha, page input dhund raha hun")
            node = null
        }
        // Video link downloading page ke ANDAR paste hoga, top URL
        // bar mein kabhi nahi. Focus URL bar par ho tab bhi page
        // input hi target; na mile to scroll karke dhundo, phir bhi
        // na mile to paste roko (URL bar wala ghalat paste nahi).
        val pasteIsLink = effectiveText.contains("http") ||
            (effectiveText.isBlank() && taskLink.isNotBlank())
        val screenHasUrlBar = pasteIsLink && captureSnapshotFresh().any {
            val n = it.node.nodeInfo
            n.isEditable && GeminiLiveProtocol.isBrowserUrlBar(
                listOfNotNull(
                    it.label, n.text?.toString(), n.hintText?.toString(),
                ).joinToString(" "),
                n.viewIdResourceName,
            )
        }
        val isBrowserOrWebShell = GeminiLiveProtocol.isBrowserPackage(currentPackage()) ||
            screenHasUrlBar
        if (pasteIsLink && isBrowserOrWebShell &&
            !taskInstruction.lowercase().contains("address bar") &&
            !taskInstruction.lowercase().contains("url bar")
        ) {
            var pageEl: SnapshotElement? = null
            repeat(6) { attempt ->
                val snap = captureSnapshotFresh()
                val pick = GeminiLiveProtocol.pickPageInput(
                    snap.map {
                        GeminiLiveProtocol.InputCandidate(
                            index = it.index,
                            label = it.label,
                            viewId = it.node.nodeInfo.viewIdResourceName,
                            rect = it.intRect(),
                            editable = it.node.nodeInfo.isEditable,
                            focused = it.node.nodeInfo.isFocused,
                            visible = it.node.nodeInfo.isVisibleToUser,
                            enabled = it.node.nodeInfo.isEnabled,
                        )
                    },
                )
                pageEl = pick?.let { pk ->
                    snap.firstOrNull { it.index == pk.index }
                }
                if (pageEl == null && attempt < 5) {
                    GeminiLiveLog.log(
                        "Page input nahi mila, scroll karke dhund raha hun",
                    )
                    runCatching { scrollTool("down", -1, "chhota") }
                    sleepCancellable(600)
                }
            }
            if (pageEl == null) {
                return "PASTE ROKA: downloading page ke andar link " +
                    "wala input nahi mila, top URL bar mein paste " +
                    "nahi karna. Page scroll karke input dhundo, " +
                    "phir paste karo."
            }
            GeminiLiveLog.log(
                "Paste page input exact: index=${pageEl!!.index} " +
                    "'${pageEl!!.label}' (URL bar nahi)",
            )
            cursor?.moveToAndPulse(
                pageEl!!.node.rect.centerX(),
                pageEl!!.node.rect.centerY(),
            )
            node = focusInputNode(service, pageEl!!.node.nodeInfo)
                .takeIf {
                    !GeminiLiveProtocol.isBrowserUrlBar(
                        it.text?.toString().orEmpty() + " " +
                            (it.hintText?.toString().orEmpty()),
                        it.viewIdResourceName,
                    )
                } ?: pageEl!!.node.nodeInfo
        }
        handlePastePermission()
        if (node == null) {
            // Focused field nahi: visible input dhund kar tap/focus karo.
            val snapshot = captureSnapshot()
            val pick = GeminiLiveProtocol.pickInputField(
                snapshot.map {
                    GeminiLiveProtocol.InputCandidate(
                        index = it.index,
                        label = it.label,
                        viewId = it.node.nodeInfo.viewIdResourceName,
                        rect = it.intRect(),
                        editable = it.node.nodeInfo.isEditable,
                        focused = it.node.nodeInfo.isFocused,
                        visible = it.node.nodeInfo.isVisibleToUser,
                        enabled = it.node.nodeInfo.isEnabled,
                    )
                },
            )
            val element = pick?.let { pk ->
                snapshot.firstOrNull { it.index == pk.index }
            }
            if (element != null) {
                cursor?.moveToAndPulse(
                    element.node.rect.centerX(), element.node.rect.centerY(),
                )
                node = focusInputNode(service, element.node.nodeInfo)
            }
        }
        val target = node ?: return "paste fail: koi input field nahi mila"
        if (pasteIsLink && isBrowserOrWebShell &&
            !taskInstruction.lowercase().contains("address bar") &&
            !taskInstruction.lowercase().contains("url bar") &&
            GeminiLiveProtocol.isBrowserUrlBar(
                target.text?.toString().orEmpty() + " " + target.hintText?.toString().orEmpty(),
                target.viewIdResourceName,
            )
        ) {
            return "PASTE ROKA: target browser URL bar tha, page input par focus nahi laga. Page scroll/tap karke input focus karo."
        }
        // HAR paste pre-verify gate (har app): sahi field/content/
        // attach option analyze, ainvi paste mana.
        run {
            val activeInstr = taskInstruction.ifBlank { lastUserInstruction }
            if (effectiveText.isEmpty() && capturedImage != null &&
                System.currentTimeMillis() - capturedImageAtMs in 0..300_000L &&
                GeminiLiveProtocol.isPhotoAttachTask(activeInstr) &&
                !isClipboardCapturedPhoto()
            ) {
                latestImageUri()?.let { (capUri, _) ->
                    runCatching {
                        val cm = getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(
                            ClipData.newUri(contentResolver, "Captured photo", capUri),
                        )
                        capturedImageClipboardUri = capUri.toString()
                    }
                }
            }
            val cm = getSystemService(ClipboardManager::class.java)
            val desc = runCatching { cm?.primaryClipDescription }
                .getOrNull()
            val clipImage = desc != null &&
                (0 until desc.mimeTypeCount).any {
                    desc.getMimeType(it).startsWith("image/")
                }
            val clipText = desc != null &&
                (0 until desc.mimeTypeCount).any {
                    desc.getMimeType(it).startsWith("text/")
                }
            val clipIsCaptured = isClipboardCapturedPhoto()
            val photoAgeMs = System.currentTimeMillis() - capturedImageAtMs
            GeminiLiveProtocol.pastePreVerifyBlock(
                activeInstr,
                effectiveText,
                listOfNotNull(
                    target.hintText?.toString(),
                    target.contentDescription?.toString(),
                    target.text?.toString(),
                ).joinToString(" "),
                target.viewIdResourceName, target.isEditable,
                captureSnapshot().map { it.label },
                clipboardIsImage = clipImage,
                clipboardHasText = clipText,
                hasCapturedPhoto = capturedImage != null && photoAgeMs in 0..300_000L,
                clipboardIsCapturedPhoto = clipIsCaptured,
            )?.let { block ->
                GeminiLiveLog.log("Paste pre-verify gate: $block")
                return block
            }
            GeminiLiveLog.log(
                "Paste pre-verify gate: OK field=" +
                    "'${target.hintText ?: target.viewIdResourceName}'",
            )
        }
        if (effectiveText.isEmpty() && isClipboardCapturedPhoto()) {
            // Gemini Android mein image paste nahi hoti. Paste try
            // karna hi atakne ki wajah tha: seedha +/Gallery picker.
            GeminiLiveLog.log(
                "Photo paste roka: Gemini mein paste nahi hoti, " +
                    "+/Gallery se attach hoga",
            )
            return "PHOTO PASTE NAHI HOTI: Gemini Android mein image " +
                "paste nahi hoti, attach karni padti hai. " +
                "attach_exact_image('gemini') call karo, code '+' se " +
                "Gallery/Photos picker khol kar exact photo attach " +
                "karega, thumbnail verify ke baad prompt+send."
        }
        val appendMode = GeminiLiveProtocol.wantsAppend(taskInstruction)
        if (effectiveText.isNotEmpty()) {
            pasteEscalation(service, target, effectiveText)?.let { return it }
            // App ka apna keyboard hai hi nahi; akhri fallback exact
            // ACTION_SET_TEXT hai (har keyboard par chalta hai).
            val beforeSet = effectiveFieldText(target)
            if (!appendMode && beforeSet.isNotEmpty()) {
                clearFieldVerified(service, target)
            }
            val finalSet = if (appendMode && beforeSet.isNotEmpty()) {
                beforeSet + effectiveText
            } else {
                effectiveText
            }
            if (setTextOnNode(target, finalSet)) {
                sleepCancellable(150)
                val actualSet = readBackFieldText(service, target)
                if (if (appendMode) {
                        GeminiLiveProtocol.pasteVerified(effectiveText, actualSet)
                    } else {
                        GeminiLiveProtocol.fieldHasOnlyNewText(effectiveText, actualSet)
                    }
                ) {
                    return "paste set-text se ho gaya, field mein ab hai: '$actualSet'"
                }
            }
            return "paste fail: field mein ab " +
                "'${readBackFieldText(service, target)}' hai, type_text try karo"
        }
        // Bina text: maujooda clipboard, escalation se paste karo.
        // Purana pehle clear (append sirf user kahe to).
        val beforeClip = effectiveFieldText(target)
        if (!appendMode && beforeClip.isNotEmpty()) {
            clearFieldVerified(service, target)
        }
        pasteEscalation(service, target, "")?.let { return it }
        val clip = runCatching {
            getSystemService(ClipboardManager::class.java)?.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        }.getOrDefault("")
        if (clip.isNotEmpty()) {
            // Clipboard parh sakay to set-text fallback se wahi likh do.
            val before = effectiveFieldText(target)
            if (!appendMode && before.isNotEmpty()) clearFieldVerified(service, target)
            val toWrite = if (appendMode && before.isNotEmpty()) before + clip else clip
            if (setTextOnNode(target, toWrite)) {
                sleepCancellable(150)
                val actual = readBackFieldText(service, target)
                return "paste set-text se ho gaya, field mein ab hai: '$actual'"
            }
            return "paste fail, field mein ab '${readBackFieldText(service, target)}' hai"
        }
        return "paste fail: clipboard khali hai ya background mein parhna " +
            "allowed nahi, text de kar paste karo ya type_text use karo"
    }

    private fun fieldAction(action: Int, label: String): String {
        val service = MobilerunAccessibilityService.getInstance()
            ?: return "accessibility service off hai"
        val node = focusedEditable(service)
            ?: return "$label fail: pehle field focus karo"
        val ok = runCatching { node.performAction(action) }.getOrDefault(false)
        GeminiLiveLog.log("Tool $label: ok=$ok")
        return if (ok) "$label ho gaya" else "$label fail (selection hai?)"
    }

    private fun dispatchPinch(
        p: List<Pair<Int, Int>>, durationMs: Long,
    ): Boolean {
        val service = MobilerunAccessibilityService.getInstance() ?: return false
        fun stroke(from: Pair<Int, Int>, to: Pair<Int, Int>) =
            GestureDescription.StrokeDescription(
                Path().apply {
                    moveTo(from.first.toFloat(), from.second.toFloat())
                    lineTo(to.first.toFloat(), to.second.toFloat())
                },
                0, durationMs,
            )
        val gesture = GestureDescription.Builder()
            .addStroke(stroke(p[0], p[2]))
            .addStroke(stroke(p[1], p[3]))
            .build()
        val latch = CountDownLatch(1)
        var completed = false
        val dispatched = runCatching {
            service.dispatchGesture(
                gesture,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(g: GestureDescription?) {
                        completed = true; latch.countDown()
                    }
                    override fun onCancelled(g: GestureDescription?) {
                        completed = false; latch.countDown()
                    }
                },
                mainHandler,
            )
        }.getOrDefault(false)
        if (!dispatched) return false
        latch.await(durationMs + 2000, TimeUnit.MILLISECONDS)
        return completed
    }

    private fun pinchZoom(args: JSONObject): String {
        val zoomIn = args.optString("direction", "in") != "out"
        val cx = if (args.has("x")) {
            GeminiLiveProtocol.relativeToPixel(args.optInt("x"), screenW)
        } else screenW / 2
        val cy = if (args.has("y")) {
            GeminiLiveProtocol.relativeToPixel(args.optInt("y"), screenH)
        } else screenH / 2
        cursor?.moveToAndPulse(cx, cy)
        val ok = dispatchPinch(
            GeminiLiveProtocol.pinchPoints(cx, cy, zoomIn), 350,
        )
        GeminiLiveLog.log("Tool pinch_zoom ${if (zoomIn) "in" else "out"}: ok=$ok")
        return if (ok) "zoom ${if (zoomIn) "in" else "out"} ho gaya" else "zoom fail"
    }

    private fun dragCoords(args: JSONObject): String {
        val x1 = GeminiLiveProtocol.relativeToPixel(args.optInt("from_x"), screenW)
        val y1 = GeminiLiveProtocol.relativeToPixel(args.optInt("from_y"), screenH)
        val x2 = GeminiLiveProtocol.relativeToPixel(args.optInt("to_x"), screenW)
        val y2 = GeminiLiveProtocol.relativeToPixel(args.optInt("to_y"), screenH)
        cursor?.followSwipe(x1, y1, x2, y2, 400)
        // Long duration = drag (pick up, move, drop) rather than a fling.
        val ok = dispatchGestureAwait(x1, y1, x2, y2, 700)
        GeminiLiveLog.log("Tool drag ($x1,$y1)->($x2,$y2): ok=$ok")
        return if (ok) "drag ho gaya" else "drag fail"
    }

    private fun dragElement(index: Int, direction: String): String {
        val element = captureSnapshot().firstOrNull { it.index == index }
            ?: return "element $index nahi mila, get_screen_elements se dekho"
        val cx = element.node.rect.centerX()
        val cy = element.node.rect.centerY()
        val dist = (screenH * 0.35).toInt()
        val (tx, ty) = when (direction.lowercase()) {
            "up" -> cx to (cy - dist)
            "left" -> (cx - dist) to cy
            "right" -> (cx + dist) to cy
            else -> cx to (cy + dist)
        }
        cursor?.followSwipe(cx, cy, tx, ty, 400)
        val ok = dispatchGestureAwait(cx, cy, tx, ty, 700)
        GeminiLiveLog.log(
            "Tool drag_element $index '${element.label}' $direction: ok=$ok",
        )
        return if (ok) "element drag ho gaya" else "drag fail"
    }

    private fun openUrl(raw: String): String {
        // 'open this' app hai, website nahi: domain na ho aur app
        // list mein naam ho to app hi kholo, browser nahi.
        if (GeminiLiveProtocol.openRouteFor(
                raw, taskInstruction,
            ) == GeminiLiveProtocol.OpenRoute.APP &&
            GeminiLiveProtocol.resolveApp(raw, appCache) != null
        ) {
            GeminiLiveLog.log("Open route: '$raw' app list se khol raha hun")
            return openApp(raw)
        }
        val url = GeminiLiveProtocol.normalizeUrl(raw)
            ?: return "url samajh nahi aya: '$raw'"
        GeminiLiveProtocol.downloadSiteViolation(
            taskInstruction.ifBlank { lastUserInstruction }, url,
            adState.original?.host, adState.failuresOnSite,
        )?.let { violation ->
            GeminiLiveLog.log("Download site guard: $violation")
            return violation
        }
        return try {
            val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val instr = taskInstruction.ifBlank { lastUserInstruction }
            val browsers = GeminiLiveProtocol.ADBLOCK_BROWSERS +
                "com.android.chrome"
            val installedBrowsers = browsers.filter {
                packageManager.getLaunchIntentForPackage(it) != null
            }
            // Named browser literal; unnamed exact Brave first.
            // Download/gallery words never force Chrome.
            val chosenBrowser = GeminiLiveProtocol.chooseBrowserForSite(
                installedBrowsers, instr,
                pinned = taskBrowserPackage,
            )
            // Named browser installed nahi: default browser mein
            // chup chaap substitute kabhi nahi, ruk kar batao.
            val namedPkg = GeminiLiveProtocol.namedBrowserPackage(instr)
            if (namedPkg != null && chosenBrowser == null) {
                return "BROWSER NAHI HAI: tumne jis browser ka naam " +
                    "liya wo phone mein installed nahi hai, is liye " +
                    "site nahi kholi. Dusra browser bolo ya pehle " +
                    "wo install karo."
            }
            chosenBrowser?.let { browserPkg ->
                viewIntent.setPackage(browserPkg)
                GeminiLiveLog.log("Browser priority: $browserPkg")
            }
            startActivity(viewIntent)
            // Khud kholi hui site hai, ad redirect samajh kar mat kaato.
            // Commit expectedPackage/taskBrowserPackage only after startActivity succeeds.
            chosenBrowser?.let {
                taskBrowserPackage = it
                expectedPackage = it
            }
            deliberateBrowserUntilMs =
                System.currentTimeMillis() + 20_000
            if (expectedPackage == null ||
                !GeminiLiveProtocol.isBrowserPackage(expectedPackage)
            ) {
                expectedPackage = null
            }
            adState = adState.copy(
                original = GeminiLiveProtocol.PageCheckpoint(
                    expectedPackage, GeminiLiveProtocol.extractHost(url),
                    url, "", null,
                ),
                failuresOnSite = 0, adSeenForButton = false,
            )
            GeminiLiveLog.log("Tool open_url: $url (deliberate browser)")
            "browser mein khul gaya: $url"
        } catch (e: Exception) {
            "url khul nahi saka: ${GeminiLiveProtocol.errorText(e)}"
        }
    }

    private fun dialNumber(number: String): String {
        val clean = number.filter { it.isDigit() || it == '+' || it == '#' || it == '*' }
        if (clean.isEmpty()) return "number khali hai"
        return try {
            startActivity(
                Intent(Intent.ACTION_DIAL, Uri.parse("tel:$clean"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            GeminiLiveLog.log("Tool dial_number: dialer khula (call nahi ki)")
            "dialer khul gaya number ke sath, call button tabhi tap karo " +
                "jab user ne call karo kaha ho"
        } catch (e: Exception) {
            "dialer khul nahi saka: ${GeminiLiveProtocol.errorText(e)}"
        }
    }

    private fun shareText(text: String): String {
        if (text.isEmpty()) return "empty text"
        GeminiLiveProtocol.linkShareBlockReason(
            taskInstruction.ifBlank { lastUserInstruction }, text,
        )?.let { reason ->
            GeminiLiveLog.log("Share text ROKA link guard")
            return reason
        }
        return try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            startActivity(
                Intent.createChooser(send, "Share")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            GeminiLiveLog.log("Tool share_text: sheet khuli")
            "share sheet khul gayi, app chuno"
        } catch (e: Exception) {
            "share fail: ${GeminiLiveProtocol.errorText(e)}"
        }
    }

    private fun setAlarm(hour: Int, minute: Int, label: String): String {
        if (!GeminiLiveProtocol.isValidAlarm(hour, minute)) {
            return "alarm time ghalat hai: $hour:$minute"
        }
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour)
                putExtra(AlarmClock.EXTRA_MINUTES, minute)
                if (label.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            GeminiLiveLog.log("Tool set_alarm: $hour:$minute")
            "alarm set karne ki screen khul gayi $hour:$minute, save/confirm tap karo"
        } catch (e: Exception) {
            "alarm fail: ${GeminiLiveProtocol.errorText(e)}"
        }
    }

    private fun setTimer(seconds: Int, label: String): String {
        if (seconds <= 0) return "timer seconds ghalat hain"
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                if (label.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            GeminiLiveLog.log("Tool set_timer: ${seconds}s")
            "timer screen khul gayi ${seconds}s, start tap karo"
        } catch (e: Exception) {
            "timer fail: ${GeminiLiveProtocol.errorText(e)}"
        }
    }

    private fun wakeScreen(): String {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isInteractive) return "screen pehle se on hai"
        @Suppress("DEPRECATION")
        val lock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                PowerManager.ACQUIRE_CAUSES_WAKEUP,
            "FreePilotLive:wake",
        )
        lock.acquire(3000)
        GeminiLiveLog.log("Tool wake_screen: wake lock liya")
        return "screen wake kar di"
    }


    /** Element bounds, falling back to parent bounds for tiny/zero rects. */
    private fun effectiveRect(element: SnapshotElement): Rect {
        val r = element.node.rect
        if (r.width() >= 8 && r.height() >= 8) return r
        val parent = element.node.parent?.rect
        return if (parent != null && parent.width() >= 8 && parent.height() >= 8) {
            parent
        } else {
            r
        }
    }

    private fun selectAllInField(): String {
        val service = MobilerunAccessibilityService.getInstance()
            ?: return "accessibility service off hai"
        val node = focusedEditable(service)
            ?: return "select all fail: pehle field focus karo"
        val len = effectiveFieldText(node).length
        val args = android.os.Bundle().apply {
            putInt(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0,
            )
            putInt(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len,
            )
        }
        val ok = runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
        }.getOrDefault(false)
        GeminiLiveLog.log("Tool select_all: ok=$ok len=$len")
        return if (ok) "select all ho gaya" else "select all fail"
    }

    private fun cameraCandidates(
        snapshot: List<SnapshotElement>,
    ): List<GeminiLiveProtocol.CameraCandidate> = snapshot.map {
        GeminiLiveProtocol.CameraCandidate(
            index = it.index,
            label = it.label,
            viewId = it.node.nodeInfo.viewIdResourceName,
            rect = it.intRect(),
            clickable = it.node.nodeInfo.isClickable,
            editable = it.node.nodeInfo.isEditable,
            packageName = it.node.nodeInfo.packageName?.toString()
                ?: currentPackage(),
            className = it.node.className,
        )
    }

    /** Nayi tareen images ki pehchan (id, naam, dateAdded), latest pehle. */
    private fun latestImageRecords(
        limit: Int = 10,
    ): List<GeminiLiveProtocol.ImageRecord> = runCatching {
        val out = mutableListOf<GeminiLiveProtocol.ImageRecord>()
        contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.DATE_ADDED,
            ),
            null, null,
            MediaStore.Images.Media.DATE_ADDED + " DESC, " +
                MediaStore.Images.Media._ID + " DESC",
        )?.use { cursor ->
            while (cursor.moveToNext() && out.size < limit) {
                out.add(
                    GeminiLiveProtocol.ImageRecord(
                        id = cursor.getLong(0),
                        name = cursor.getString(1) ?: "image",
                        dateAddedSec = cursor.getLong(2),
                    ),
                )
            }
        }
        out
    }.getOrDefault(emptyList())

    private fun rememberCapturedImage(
        record: GeminiLiveProtocol.ImageRecord,
        source: String,
    ) {
        capturedImage = record
        capturedImageAtMs = System.currentTimeMillis()
        exactAttachAttemptedAtMs = 0L
        capturedImageClipboardUri = ""
        GeminiLiveLog.log(
            "Exact photo yaad kar li ($source): ${record.name} " +
                "id=${record.id} dateAdded=${record.dateAddedSec}",
        )
    }

    /** Latest image DATE_ADDED (seconds) in MediaStore, or null if unreadable. */
    private fun latestImageTimestamp(): Long? = runCatching {
        contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Images.Media.DATE_ADDED),
            null, null,
            MediaStore.Images.Media.DATE_ADDED + " DESC",
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else null
        }
    }.getOrNull()

    /**
     * Real gesture tap at a point with cursor animation. Camera custom views
     * often ignore node ACTION_CLICK, so camera tools never use it.
     */
    private fun gestureTapAt(
        x: Int,
        y: Int,
        logPrefix: String,
        durationMs: Long = GeminiLiveProtocol.TAP_DURATION_MS,
    ): Boolean {
        cursor?.moveToAndPulse(x, y)
        var ok = dispatchGestureAwait(x, y, x, y, durationMs)
        if (!ok) ok = dispatchGestureAwait(x, y, x, y, durationMs)
        GeminiLiveLog.log(
            "$logPrefix gesture px($x,$y) ${if (ok) "completed" else "cancelled"}",
        )
        return ok
    }

    private fun pollPhotoVerified(
        beforeHash: Int, beforeTs: Long?, timeoutMs: Long,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (screenHash() != beforeHash ||
                (latestImageTimestamp() ?: 0) > (beforeTs ?: 0)
            ) return true
            Thread.sleep(100)
        }
        return screenHash() != beforeHash ||
            (latestImageTimestamp() ?: 0) > (beforeTs ?: 0)
    }

    private fun currentPackage(): String? = runCatching {
        MobilerunAccessibilityService.getInstance()?.getPhoneState()?.packageName
    }.getOrNull()

    /** Apni app samne hai aur user ne apni app mangi nahi: screen ignore. */
    private fun ownScreenSuppressed(): Boolean =
        GeminiLiveProtocol.shouldSuppressOwnScreen(
            currentPackage(), packageName,
            taskInstruction.ifBlank { lastUserInstruction },
        )

    /**
     * Task ke doran apni app samne aa jaye (VPN launch foreground na
     * hua, system wapas le aya) to task app dobara khol kar wahin
     * continue karo. Throttle taake loop na bane.
     */
    private fun maybeReturnToTaskApp(): Boolean {
        if (!running.get() || userStopped) return false
        if (!taskActive || !actionTaskActive) return false
        val expected = expectedPackage ?: return false
        if (GeminiLiveProtocol.samePackage(expected, packageName)) return false
        if (!ownScreenSuppressed()) return false
        val now = System.currentTimeMillis()
        if (now - lastOwnRecoveryMs < 4000) return false
        lastOwnRecoveryMs = now
        val intent = packageManager.getLaunchIntentForPackage(expected)
            ?: return false
        intent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or
                Intent.FLAG_ACTIVITY_NO_ANIMATION,
        )
        GeminiLiveLog.log(
            "Apni app samne aa gayi, task app $expected par wapas " +
                "ja raha hun, kaam wahin continue hoga",
        )
        runCatching { startActivity(intent) }
        return true
    }

    /**
     * Ad redirect recovery: task ke doran browser/ad site khul jaye to
     * press_back karke asal app par wapas, phir kaam continue. Sirf jab
     * task app maloom ho aur instruction khud browser/site ki na ho.
     * Returns a note for the tool result, or null when nothing happened.
     */
    private fun maybeRecoverUnexpectedNav(toolName: String): String? {
        if (!taskActive) return null
        if (toolName in setOf(
                "open_app", "open_url", "open_settings", "share_text",
                "share_latest_image", "dial_number", "press_home",
                "press_recents", "dismiss_popup", "close_ad_tab",
            )
        ) {
            return null
        }
        val currentPkg = currentPackage()
        val texts = allElementTexts()
        // Browser ke andar redirect ad (new tab / same tab).
        if (GeminiLiveProtocol.isBrowserPackage(currentPkg) &&
            adState.original?.host != null
        ) {
            val orig = adState.original!!
            val origHost = orig.host!!
            val currentPage = currentPageCheckpoint()
            val deliberate = System.currentTimeMillis() <
                deliberateBrowserUntilMs
            val nav = GeminiLiveProtocol.classifyBrowserNav(
                orig, currentPage, texts,
                deliberate = deliberate,
            )
            val isSearchHost = listOf(
                "google.", "bing.", "duckduckgo.", "yahoo.", "youtube.", "youtu.be",
            ).any { origHost.contains(it, ignoreCase = true) }
            val activeDownloader = !isSearchHost && (
                siteWorkflows[origHost]?.let {
                    it.pasted || it.submitted || it.downloadClicked
                } == true ||
                    lastTappedButtonLabel.lowercase().let { lbl ->
                        lbl.contains("download") || lbl.contains("convert") ||
                            lbl.contains("get link") || lbl.contains("mp3") ||
                            lbl.contains("mp4")
                    }
                )
            val unlistedForeignRedirect = !deliberate &&
                nav == GeminiLiveProtocol.BrowserNav.UNKNOWN_NEW_SITE &&
                currentPage.host != null &&
                !GeminiLiveProtocol.sameBaseDomain(currentPage.host, origHost) &&
                activeDownloader
            if (nav == GeminiLiveProtocol.BrowserNav.NEW_TAB_AD ||
                nav == GeminiLiveProtocol.BrowserNav.SAME_TAB_REDIRECT_AD ||
                unlistedForeignRedirect
            ) {
                val effectiveNav = if (unlistedForeignRedirect) {
                    val tabGrew = orig.tabCount != null &&
                        currentPage.tabCount != null &&
                        currentPage.tabCount > orig.tabCount
                    if (tabGrew) GeminiLiveProtocol.BrowserNav.NEW_TAB_AD
                    else GeminiLiveProtocol.BrowserNav.SAME_TAB_REDIRECT_AD
                } else {
                    nav
                }
                return recoverBrowserAd(effectiveNav, currentPage)
            }
            if (currentPage.host != null &&
                !GeminiLiveProtocol.isAdHost(currentPage.host) &&
                nav != GeminiLiveProtocol.BrowserNav.UNKNOWN_NEW_SITE
            ) {
                adState = adState.copy(original = currentPage)
            } else if (nav ==
                GeminiLiveProtocol.BrowserNav.UNKNOWN_NEW_SITE &&
                currentPage.host != null &&
                !activeDownloader &&
                !GeminiLiveProtocol.isAdHost(currentPage.host) &&
                !GeminiLiveProtocol.hasAdSignals(texts)
            ) {
                adState = adState.copy(
                    original = currentPage, failuresOnSite = 0,
                )
            }
        }
        val decision = GeminiLiveProtocol.adCutDecision(
            expectedPackage, currentPkg, taskInstruction,
            screenTexts = texts,
            deliberateBrowser =
                System.currentTimeMillis() < deliberateBrowserUntilMs,
        )
        if (!decision.cut) {
            if (currentPkg != null &&
                GeminiLiveProtocol.isBrowserPackage(currentPkg) &&
                !GeminiLiveProtocol.isBrowserPackage(expectedPackage)
            ) {
                GeminiLiveLog.log(
                    "Browser site rakhi, cut nahi: $currentPkg " +
                        "(${decision.reason})",
                )
                expectedPackage = currentPkg
            }
            return null
        }
        adRecoveriesThisTask++
        GeminiLiveLog.log(
            "Ad redirect #$adRecoveriesThisTask: $currentPkg khul gaya " +
                "(task app $expectedPackage tha), wajah: " +
                "${decision.reason}, sirf ek back, checkpoint se resume",
        )
        val backed = GestureController.performGlobalAction(
            AccessibilityService.GLOBAL_ACTION_BACK,
        )
        if (!sleepCancellable(600)) return null
        var after = currentPackage()
        if (GeminiLiveProtocol.samePackage(after, currentPkg)) {
            GestureController.performGlobalAction(
                AccessibilityService.GLOBAL_ACTION_BACK,
            )
            if (!sleepCancellable(600)) return null
            after = currentPackage()
        }
        GeminiLiveLog.log(
            "Ad redirect recovery: back=$backed ab package=$after " +
                "(expected $expectedPackage)",
        )
        return GeminiLiveProtocol.adRecoveryMessage(
            currentPkg, checkpoints, adRecoveriesThisTask,
        ) + " Ab package=$after hai."
    }

    /** Har element ka text (non-interactive bhi), ad countdown parhne ke liye. */
    private fun allElementTexts(): List<String> {
        val roots = MobilerunAccessibilityService.getInstance()
            ?.getVisibleElements() ?: return emptyList()
        val texts = mutableListOf<String>()
        val visited = Collections.newSetFromMap(
            IdentityHashMap<ElementNode, Boolean>(),
        )
        fun collect(node: ElementNode) {
            if (!visited.add(node)) return
            if (node.text.isNotBlank()) texts.add(node.text)
            runCatching {
                node.nodeInfo.contentDescription?.toString()
                    ?.takeIf { it.isNotBlank() }?.let { texts.add(it) }
            }
            try {
                node.children.forEach { collect(it) }
            } finally {
                visited.remove(node)
            }
        }
        roots.forEach { collect(it) }
        return if (ownScreenSuppressed()) emptyList() else texts
    }

    // ---- Browser skill tools (1.0.5) ----

    @Volatile private var captchaAttempts = 0
    @Volatile private var lastCaptchaKind = GeminiLiveProtocol.CaptchaKind.NONE

    /**
     * Smart load wait: spinner/progress khatam + screen 2 poll stable.
     * Fixed sleep nahi; page jaldi load ho to foran wapis.
     */
    private fun waitForLoad(timeoutSec: Int): String {
        val timeoutMs = timeoutSec.coerceIn(2, 30) * 1000L
        val started = System.currentTimeMillis()
        var lastHash = Int.MIN_VALUE
        var stablePolls = 0
        while (System.currentTimeMillis() - started < timeoutMs && !isTaskCancelled()) {
            val sums = summaries(captureSnapshotFresh())
            val loading = GeminiLiveProtocol.pageLoading(sums)
            var hash = sums.size
            for (s in sums) {
                hash = hash * 31 + s.index
                hash = hash * 31 + s.label.hashCode()
            }
            if (!loading && hash == lastHash) {
                stablePolls++
                if (stablePolls >= 2) {
                    val captcha = GeminiLiveProtocol.detectCaptcha(sums)
                    val took = System.currentTimeMillis() - started
                    GeminiLiveLog.log(
                        "WaitForLoad: load ho gaya ${took}ms " +
                            "captcha=$captcha",
                    )
                    return "PAGE LOAD HO GAYA (${took}ms, screen " +
                        "stable hai)." + if (
                        captcha != GeminiLiveProtocol.CaptchaKind.NONE
                    ) {
                        " CAPTCHA dikh raha hai, check_captcha call karo."
                    } else {
                        " Ab page parh kar agla step karo."
                    }
                }
            } else {
                stablePolls = 0
            }
            lastHash = hash
            sleepCancellable(150)
        }
        GeminiLiveLog.log("WaitForLoad: timeout ${timeoutMs}ms")
        return "LOAD TIMEOUT: page abhi bhi load ho raha hai ya " +
            "screen badal rahi hai. Screen parh kar faisla karo, " +
            "loading par tap mat karo; zaroorat ho to wait_for_load " +
            "dobara call karo."
    }

    /** Snapshot mein label se behtar element (option/file/menu). */
    private fun findByLabel(
        query: String,
        minScore: Int = 60,
    ): SnapshotElement? {
        val snapshot = captureSnapshot()
        val best = GeminiLiveProtocol.findOption(
            summaries(snapshot), query, minScore,
        ) ?: return null
        return snapshot.firstOrNull { it.index == best.index }
    }

    /**
     * Dropdown/select: option dikhe to tap, na dikhe to dropdown
     * khol kar list mein dhundo scroll karke exact option tap+verify.
     */
    private fun selectOption(option: String, index: Int): String {
        val wanted = option.trim()
        if (wanted.isEmpty()) return "option khali hai"
        fun findFresh(): Pair<SnapshotElement, List<SnapshotElement>>? {
            val snap = captureSnapshotFresh()
            val best = GeminiLiveProtocol.findOption(summaries(snap), wanted, 60) ?: return null
            val el = snap.firstOrNull { it.index == best.index } ?: return null
            return el to snap
        }
        var hit = findFresh()
        if (hit == null && index > 0) {
            val snapNow = captureSnapshotFresh()
            val trigger = snapNow.firstOrNull { it.index == index }
            if (trigger != null) {
                GeminiLiveLog.log("SelectOption: dropdown index $index '${trigger.label}' khol raha hun")
                tapResolvedElement(trigger, snapNow, trigger.label, longPress = false)
                sleepCancellable(450)
                hit = findFresh()
            }
        }
        var scrolls = 0
        while (hit == null && scrolls < 4 && !isTaskCancelled()) {
            scrollTool("down", -1, "dhundo", allowTargetTap = false)
            sleepCancellable(250)
            hit = findFresh()
            scrolls++
        }
        val (el, freshSnap) = hit ?: return "OPTION NAHI MILA: '$wanted' list " +
            "mein nahi dikha. Screen parh kar exact option naam " +
            "dekho, phir select_option dobara call karo."
        val result = tapResolvedElement(el, freshSnap, wanted, longPress = false)
        if (GeminiLiveProtocol.isToolFailureOrBlock(result)) {
            return "OPTION SELECT FAIL: '$wanted' tap nahi hua: $result"
        }
        sleepCancellable(350)
        val after = summaries(captureSnapshotFresh())
        val verified = GeminiLiveProtocol.findOption(after, wanted) !=
            null || after.any {
            it.checked &&
                GeminiLiveProtocol.optionMatchScore(it.label, wanted) >= 60
        }
        GeminiLiveLog.log(
            "SelectOption: '$wanted' index ${el.index} " +
                "tap=$result verified=$verified",
        )
        return "OPTION SELECT HO GAYA: '$wanted' tap ho gaya" +
            if (verified) {
                ", screen par verify bhi ho gaya."
            } else {
                ". Screen parh kar confirm karo value lag gayi hai."
            }
    }

    /** Page par text dhundo chhote dhundo scroll steps mein (clickable + plain text). */
    private fun findOnPage(text: String): String {
        val wanted = text.trim()
        if (wanted.isEmpty()) return "text khali hai"
        fun locate(): Pair<Int, String>? {
            val fresh = captureSnapshotFresh()
            GeminiLiveProtocol.findOption(summaries(fresh), wanted, 60)?.let {
                return it.index to it.label
            }
            val plain = allNodesForFormLabels()
            GeminiLiveProtocol.findOption(plain, wanted, 60)?.let {
                return it.index to it.label
            }
            return null
        }
        var hit = locate()
        var scrolls = 0
        while (hit == null && scrolls < 6 && !isTaskCancelled()) {
            scrollTool("down", -1, "dhundo", allowTargetTap = false)
            sleepCancellable(250)
            hit = locate()
            scrolls++
        }
        val (idx, label) = hit ?: return "PAGE PAR NAHI MILA: '$wanted' " +
            "$scrolls scroll ke baad bhi nahi dikha. browser_menu" +
            "(find_in_page) try karo ya desktop_site on karke dekho."
        GeminiLiveLog.log(
            "FindOnPage: '$wanted' index $idx scrolls=$scrolls",
        )
        return "PAGE PAR MIL GAYA: '${label.take(60)}' index " +
            "$idx par hai ($scrolls scroll lage). Ab wahi " +
            "tap/parho jo kaam hai."
    }

    /** Chrome three-dots menu action exact option tap karke. */
    private fun browserMenu(action: String): String {
        val keywords = GeminiLiveProtocol.browserMenuKeywords(action)
        fun findMenuOption(): SnapshotElement? {
            for (kw in keywords) {
                findByLabel(kw, minScore = 60)?.let { return it }
            }
            return null
        }
        var option = findMenuOption()
        if (option == null) {
            val snapshot = captureSnapshot()
            val menu = snapshot.firstOrNull { el ->
                val hay = (el.label + " " +
                    (el.node.nodeInfo.viewIdResourceName ?: ""))
                    .lowercase()
                hay.contains("more options") || hay.contains("more_options") ||
                    hay.contains("/menu") || el.label.trim() == "⋮"
            } ?: return "BROWSER MENU NAHI MILA: three dots (⋮) " +
                "button screen par nahi dikha. Screen parh kar menu " +
                "button ka index tap karo, phir browser_menu dobara."
            GeminiLiveLog.log(
                "BrowserMenu: menu index ${menu.index} khol raha hun",
            )
            tapElement(menu.index, longPress = false)
            sleepCancellable(450)
            option = findMenuOption()
        }
        val el = option ?: run {
            pressBackQuiet()
            return "MENU OPTION NAHI MILA: '$action' menu mein nahi " +
                "dikha, menu band kar diya. Screen parh kar sahi " +
                "option chuno."
        }
        val wasChecked = el.node.nodeInfo.isChecked
        val result = tapElement(el.index, longPress = false)
        if (GeminiLiveProtocol.isToolFailureOrBlock(result)) {
            return "BROWSER MENU FAIL: '$action' tap nahi hua: $result"
        }
        sleepCancellable(400)
        GeminiLiveLog.log(
            "BrowserMenu: $action -> '${el.label}' tap=$result " +
                "wasChecked=$wasChecked",
        )
        return "BROWSER MENU HO GAYA: '$action' (${el.label.take(50)}) " +
            "tap ho gaya" + if (action.contains("desktop")) {
            if (wasChecked) {
                ", desktop site OFF ho gaya, wait_for_load karo."
            } else {
                ", desktop site ON ho gaya, wait_for_load karo."
            }
        } else {
            ". Screen parh kar agla step karo."
        }
    }

    private fun pressBackQuiet() {
        runCatching {
            GestureController.performGlobalAction(
                AccessibilityService.GLOBAL_ACTION_BACK,
            )
        }
        sleepCancellable(300)
    }

    /** Captcha type pehchano + koshish gin kar agla step batao. */
    private fun checkCaptcha(): String {
        val sums = summaries(captureSnapshot())
        val kind = GeminiLiveProtocol.detectCaptcha(sums)
        if (kind == GeminiLiveProtocol.CaptchaKind.NONE) {
            captchaAttempts = 0
            lastCaptchaKind = kind
            return GeminiLiveProtocol.captchaNextStep(kind, 0)
        }
        if (kind != lastCaptchaKind) {
            captchaAttempts = 1
            lastCaptchaKind = kind
        } else {
            captchaAttempts++
        }
        GeminiLiveLog.log(
            "CheckCaptcha: kind=$kind attempt=$captchaAttempts",
        )
        return GeminiLiveProtocol.captchaNextStep(kind, captchaAttempts)
    }

    /** File picker mein exact file chuno, galat file kabhi nahi. */
    private fun uploadFile(name: String): String {
        var wanted = name.trim()
        // Exact wahi file jo capture/download ki: naam na diya ho ya
        // 'latest/exact' bola ho to yaad wali file ka naam lazmi.
        if (wanted.isEmpty() || wanted.lowercase() in
            setOf("latest", "exact", "photo", "image", "file")
        ) {
            wanted = downloadedFileName.ifBlank {
                capturedImage?.name ?: ""
            }
            if (wanted.isNotBlank()) {
                GeminiLiveLog.log("Upload exact file naam: $wanted")
            }
        }
        val hasRecentPhotoNoPerm = downloadedFileName.isBlank() &&
            capturedImage == null && lastPhotoTakenAtMs > 0L
        if (wanted.isEmpty() && !hasRecentPhotoNoPerm) {
            return "file naam khali hai"
        }
        // Exact naam lazmi: partial match par galat file uth sakti hai.
        var target = if (wanted.isNotBlank()) {
            findByLabel(wanted, minScore = 80)
        } else {
            null
        }
        var scrolls = 0
        while (target == null && wanted.isNotBlank() &&
            scrolls < 4 && !isTaskCancelled()
        ) {
            scrollTool("down", -1, "dhundo")
            sleepCancellable(250)
            target = findByLabel(wanted, minScore = 80)
            scrolls++
        }
        if (target == null) {
            val pkgLow = currentPackage().orEmpty().lowercase()
            val isSystemPicker = pkgLow.contains("photopicker") ||
                pkgLow.contains("media.module") ||
                pkgLow.contains("documentsui")
            val isPhotoTask = downloadedFileName.isBlank() &&
                (capturedImage != null || lastPhotoTakenAtMs > 0L)
            if (isSystemPicker && isPhotoTask) {
                val snap = captureSnapshot()
                target = snap.filter { el ->
                    val lbl = el.label.lowercase()
                    val vid = (el.node.nodeInfo.viewIdResourceName ?: "").lowercase()
                    val r = el.intRect()
                    val excluded = listOf(
                        "screenshot", "camera", "cancel", "done", "add",
                        "folder", "album", "browse", "search", "cloud",
                        "settings", "collections", "photos", "videos", "close",
                    ).any { lbl.contains(it) || vid.contains(it) }
                    val photoTile = lbl.contains("photo taken") ||
                        lbl.contains("image") ||
                        vid.contains("thumb") ||
                        vid.contains("thumbnail") ||
                        vid.contains("grid_item") ||
                        (r.width in 150..650 && r.height in 150..650)
                    el.node.nodeInfo.isClickable && !excluded && photoTile &&
                        r.top >= 220 && r.width >= 100 && r.height >= 100
                }.minWithOrNull(
                    compareBy<SnapshotElement> { it.intRect().top / 200 }
                        .thenBy { it.intRect().left },
                )
                if (target != null) {
                    GeminiLiveLog.log(
                        "UploadFile photo picker fallback: index ${target.index} '${target.label.take(40)}'",
                    )
                }
            }
        }
        val el = target ?: return "FILE NAHI MILI: '${wanted.ifBlank { "latest photo" }}' picker " +
            "mein nahi dikhi. Galat file select mat karo; picker " +
            "mein folder/Downloads/Recent dekh kar sahi jagah jao, " +
            "phir upload_file dobara call karo."
        val result = tapElement(el.index, longPress = false)
        if (GeminiLiveProtocol.isToolFailureOrBlock(result)) {
            return "FILE SELECT FAIL: '${el.label.take(60)}' tap nahi hua: $result"
        }
        sleepCancellable(500)
        val after = summaries(captureSnapshotFresh())
        val afterPkgLow = currentPackage().orEmpty().lowercase()
        val stillInSysPicker = afterPkgLow.contains("photopicker") ||
            afterPkgLow.contains("media.module") ||
            afterPkgLow.contains("documentsui")
        val stillPicker = if (wanted.isNotBlank()) {
            after.any { GeminiLiveProtocol.optionMatchScore(it.label, wanted) >= 80 } ||
                stillInSysPicker
        } else {
            stillInSysPicker
        }
        GeminiLiveLog.log(
            "UploadFile: '${wanted.ifBlank { "latest-photo" }}' index ${el.index} " +
                "tap=$result stillPicker=$stillPicker",
        )
        return "FILE SELECT HO GAYI: '${el.label.take(60)}' tap ho " +
            "gayi." + if (stillPicker) {
            " Picker abhi khula lagta hai, Add/Done/Open/Select button " +
                "screen parh kar tap karo."
        } else {
            " Upload progress wait_for_load se verify karo, phir " +
                "submit se pehle file naam/prompt check karo."
        }
    }


    /** Browser screen ka maujooda page checkpoint. */
    private fun currentPageCheckpoint():
        GeminiLiveProtocol.PageCheckpoint {
        val snapshot = runCatching { captureSnapshot() }
            .getOrDefault(emptyList())
        return GeminiLiveProtocol.detectPageCheckpoint(
            currentPackage(), summaries(snapshot), allElementTexts(),
        )
    }

    /**
     * close_ad_tab tool: redirect ad new tab mein ho to tab close,
     * same tab ho to ek back, phir USI page USI working button par
     * dobara tap. Website fresh dobara kabhi nahi kholni.
     */
    private fun closeAdTabTool(): String {
        val current = currentPageCheckpoint()
        val original = adState.original
        if (original?.host == null) {
            // Checkpoint nahi: ek back, phir wahi button retry hidayat.
            GestureController.performGlobalAction(
                AccessibilityService.GLOBAL_ACTION_BACK,
            )
            Thread.sleep(700)
            val after = currentPageCheckpoint()
            GeminiLiveLog.log(
                "CloseAdTab: checkpoint nahi tha, ek back, " +
                    "ab host=${after.host}",
            )
            return "AD BACK HO GAYA: ek back kar diya, ab " +
                "host=${after.host ?: "?"}. Website fresh dobara mat " +
                "kholo. USI page par USI working button" +
                (if (lastTappedButtonLabel.isNotBlank()) {
                    " ('$lastTappedButtonLabel')"
                } else "") +
                " ko dobara tap karo, ad ek baar aata hai dusri " +
                "dafa asal kaam hoga. Screen parh kar wahin se continue."
        }
        val nav = GeminiLiveProtocol.classifyBrowserNav(
            original, current, allElementTexts(),
        )
        if (nav == GeminiLiveProtocol.BrowserNav.SAME_PAGE ||
            nav == GeminiLiveProtocol.BrowserNav.SAME_SITE
        ) {
            return "AD TAB NAHI HAI: abhi original page " +
                "${current.host} par hi ho. USI working button" +
                (if (lastTappedButtonLabel.isNotBlank()) {
                    " ('$lastTappedButtonLabel')"
                } else "") +
                " dobara tap karo, website fresh mat kholo."
        }
        return recoverBrowserAd(
            if (nav == GeminiLiveProtocol.BrowserNav.UNKNOWN_NEW_SITE) {
                GeminiLiveProtocol.BrowserNav.SAME_TAB_REDIRECT_AD
            } else {
                nav
            },
            current,
        ) ?: "AD RECOVERY: screen parh kar original tab chuno, " +
            "website fresh mat kholo."
    }

    /**
     * Ad-redirect state machine chalao: countdown wait, new tab close
     * ya ek back, original page verify, phir wahi working button
     * khud dobara tap (ad ek baar). Dusri dafa bhi ad aye to ek aur
     * back, phir dusri site ki hidayat. Fresh open kabhi nahi.
     */
    private fun recoverBrowserAd(
        nav: GeminiLiveProtocol.BrowserNav,
        current: GeminiLiveProtocol.PageCheckpoint,
    ): String? {
        if (adRecoveryRunning) return null
        adRecoveryRunning = true
        try {
            val original = adState.original ?: return null
            val countdown = GeminiLiveProtocol.parseAdCountdownSeconds(
                allElementTexts(),
            )
            val popupAvailable = GeminiLiveProtocol.pickPopupCandidate(
                captureSnapshot().map {
                    GeminiLiveProtocol.PopupCandidate(
                        it.index, it.label,
                        it.node.nodeInfo.viewIdResourceName,
                        it.intRect(), it.node.nodeInfo.isClickable,
                        it.node.nodeInfo.isEditable,
                    )
                },
                screenW, screenH,
            ) != null
            val action = GeminiLiveProtocol.nextAdAction(
                adState, nav, countdown, popupAvailable,
            )
            adState = GeminiLiveProtocol.recordAdRecovery(
                adState, current.host, lastTappedButtonSignature,
                lastTappedButtonLabel,
            )
            adRecoveriesThisTask++
            GeminiLiveLog.log(
                "Ad state machine: nav=$nav action=$action " +
                    "original=${original.host} ad=${current.host} " +
                    "tabs ${original.tabCount}->${current.tabCount} " +
                    "button='$lastTappedButtonLabel' " +
                    "failures=${adState.failuresOnSite}",
            )
            if (action == GeminiLiveProtocol.AdAction.WAIT_COUNTDOWN &&
                countdown != null
            ) {
                GeminiLiveLog.log(
                    "Ad countdown ${countdown}s wait, phir Skip",
                )
                var left = countdown.coerceAtMost(30)
                while (left > 0 && running.get() && !userStopped) {
                    lastActivityMs = System.currentTimeMillis()
                    Thread.sleep(1000)
                    left--
                }
                dismissPopup()
            }
            var returned = currentPageCheckpoint()
            if (!GeminiLiveProtocol.sameBaseDomain(returned.host, original.host)) {
                val origTabs = original.tabCount
                val retTabs = returned.tabCount
                val grewTabCount = origTabs != null && retTabs != null && retTabs > origTabs
                val isNewTabAd = nav == GeminiLiveProtocol.BrowserNav.NEW_TAB_AD || grewTabCount
                var triedGridClose = false
                if (isNewTabAd) {
                    // Fresh pop-under / new tab par pehle 1x BACK: Chrome/Brave
                    // khud new tab band karke original tab par le aate hain,
                    // Tab Grid kholne aur purane tabs chhedne ki zaroorat hi nahi.
                    GestureController.performGlobalAction(
                        AccessibilityService.GLOBAL_ACTION_BACK,
                    )
                    Thread.sleep(750)
                    returned = currentPageCheckpoint()
                    GeminiLiveLog.log(
                        "Ad recovery new-tab back: ab host=${returned.host} " +
                            "(original ${original.host})",
                    )
                }
                if (!GeminiLiveProtocol.sameBaseDomain(returned.host, original.host) &&
                    isNewTabAd
                ) {
                    triedGridClose = true
                    tryCloseAdTab(original, current)
                    returned = currentPageCheckpoint()
                }
                if (!GeminiLiveProtocol.sameBaseDomain(returned.host, original.host)) {
                    // Same-tab redirect ya remaining redirect chain ke liye ek back.
                    GestureController.performGlobalAction(
                        AccessibilityService.GLOBAL_ACTION_BACK,
                    )
                    Thread.sleep(750)
                    returned = currentPageCheckpoint()
                    GeminiLiveLog.log(
                        "Ad recovery ek back: ab host=${returned.host} " +
                            "(original ${original.host})",
                    )
                }
                if (!GeminiLiveProtocol.sameBaseDomain(returned.host, original.host)) {
                    GestureController.performGlobalAction(
                        AccessibilityService.GLOBAL_ACTION_BACK,
                    )
                    Thread.sleep(750)
                    returned = currentPageCheckpoint()
                    GeminiLiveLog.log(
                        "Ad recovery dusra back (chain): " +
                            "ab host=${returned.host}",
                    )
                }
                if (!triedGridClose &&
                    !GeminiLiveProtocol.sameBaseDomain(returned.host, original.host) &&
                    !original.host.isNullOrBlank() &&
                    (nav == GeminiLiveProtocol.BrowserNav.NEW_TAB_AD ||
                        ((original.tabCount ?: 0) > 0 &&
                            (returned.tabCount ?: 0) > (original.tabCount ?: 0)))
                ) {
                    tryCloseAdTab(original, current)
                    returned = currentPageCheckpoint()
                }
            }
            val backOnOriginal = GeminiLiveProtocol.sameBaseDomain(
                returned.host, original.host,
            )
            var retryNote = ""
            if (backOnOriginal &&
                GeminiLiveProtocol.shouldRetrySameButton(adState)
            ) {
                retryNote = retrySameWorkingButton(original)
            }
            val msg = GeminiLiveProtocol.adTabRecoveryMessage(
                adState, nav, returned.host,
            ) + if (backOnOriginal) {
                " Original page par wapas verify ho gaya."
            } else {
                " Original host abhi verify nahi hua " +
                    "(ab ${returned.host ?: "?"}): tabs button se " +
                    "original tab (${original.host}) chuno, website " +
                    "fresh/start se dobara MAT kholo, paste/search " +
                    "dobara mat karo."
            } + retryNote + "\n" +
                GeminiLiveProtocol.checkpointRecap(checkpoints)
            GeminiLiveLog.log(
                "Ad recovery mukammal: returned=${returned.host} " +
                    "original=${original.host} retry='$retryNote'",
            )
            return msg
        } finally {
            adRecoveryRunning = false
            lastAdRecoveryMs = System.currentTimeMillis()
        }
    }

    /**
     * Back ke baad USI page USI working button par dobara tap.
     * Ad sirf ek baar aata hai, dusri dafa asal kaam hota hai.
     */
    private fun retrySameWorkingButton(
        original: GeminiLiveProtocol.PageCheckpoint,
    ): String {
        val label = adState.retryButtonLabel
        if (label.isBlank()) return ""
        Thread.sleep(400)
        val snapshot = captureSnapshot()
        val target = snapshot.firstOrNull {
            GeminiLiveProtocol.buttonSignature(
                it.label, original.host, it.intRect(),
            ) == adState.retryButtonSignature
        } ?: snapshot.firstOrNull {
            it.label.equals(label, ignoreCase = true)
        } ?: findByLabel(label, minScore = 80)
        if (target == null) {
            return " Wahi button ('$label') abhi screen par nahi " +
                "dikha: scroll karke USI button ko dobara tap karo, " +
                "website fresh mat kholo."
        }
        GeminiLiveLog.log(
            "Ad ke baad wahi button retry: index ${target.index} " +
                "'${target.label}' (ad ek baar aata hai)",
        )
        val result = performTap(
            target, false, "Ad-retry wahi button ${target.index}",
        )
        Thread.sleep(600)
        val after = currentPageCheckpoint()
        val navAfter = GeminiLiveProtocol.classifyBrowserNav(
            original, after, allElementTexts(),
        )
        val onOrigAfter = GeminiLiveProtocol.sameBaseDomain(
            after.host, original.host,
        )
        return if (navAfter == GeminiLiveProtocol.BrowserNav.NEW_TAB_AD ||
            navAfter ==
            GeminiLiveProtocol.BrowserNav.SAME_TAB_REDIRECT_AD ||
            (!onOrigAfter && after.host != null &&
                !GeminiLiveProtocol.hasReadyDownloadCues(allElementTexts()))
        ) {
            adState = GeminiLiveProtocol.recordAdRecovery(
                adState, after.host, lastTappedButtonSignature,
                lastTappedButtonLabel,
            )
            " Wahi button dobara dabane par phir ad aya " +
                "(host=${after.host}): close_ad_tab phir call karo, " +
                "ek back karke phir wahi button, ya 2 dafa ho gaya " +
                "ho to dusri site khud try karo. Fresh website " +
                "start se mat kholo."
        } else {
            adState = GeminiLiveProtocol.recordRetrySuccess(adState)
            if (after.host != null &&
                !GeminiLiveProtocol.isAdHost(after.host)
            ) {
                adState = adState.copy(original = after)
            }
            " WAHI BUTTON DOBARA DABA DIYA ('${target.label}'): $result " +
                "Ab host=${after.host ?: original.host}, ad dobara " +
                "nahi aya, asal kaam aage barhao. Download ho to " +
                "wait_for_download se file verify karo."
        }
    }

    /**
     * New tab ad ko tab grid se band karo: ek hi trip mein ad tab close X
     * tap karke original tab par wapas jao. Original tab kabhi close nahi karna.
     */
    private fun tryCloseAdTab(
        original: GeminiLiveProtocol.PageCheckpoint,
        adPage: GeminiLiveProtocol.PageCheckpoint,
    ): Boolean {
        if (isTaskCancelled()) return false
        fun isTabsBtn(el: SnapshotElement): Boolean {
            val vid = (el.node.nodeInfo.viewIdResourceName ?: "").lowercase()
            val lbl = el.label.lowercase()
            return vid.contains("tab_switcher") || vid.contains("tabs_button") ||
                vid.contains("tab_toggle") ||
                lbl.contains("switch or close tabs") ||
                lbl.contains("tabs open") ||
                lbl.contains("open tab") ||
                Regex("""\b\d+\s+(?:open\s+)?tabs?\b""").containsMatchIn(lbl)
        }
        val snapshot = captureSnapshot()
        val tabsButton = snapshot.firstOrNull(::isTabsBtn) ?: return false
        GeminiLiveLog.log(
            "Ad tab close: tabs button index ${tabsButton.index} " +
                "'${tabsButton.label}'",
        )
        if (GeminiLiveProtocol.isToolFailureOrBlock(performTap(tabsButton, false, "Tabs button"))) {
            return false
        }
        if (!sleepCancellable(650)) return false
        var grid = captureSnapshot()
        val genericTabLabels = setOf(
            "new tab", "tabs", "home", "download", "video", "audio", "search",
            "youtube", "google", "chrome", "brave", "firefox", "untitled",
            "about:blank", "redirect", "loading", "ad", "privacy", "shorts",
            "downloads", "history", "bookmarks", "incognito", "settings",
        )
        fun matchesStrictHost(text: String, host: String?): Boolean {
            val l = text.lowercase()
            val h = host?.lowercase()?.removePrefix("www.")?.takeIf { it.isNotBlank() }
                ?: return false
            return Regex("""(?<![a-z0-9])${Regex.escape(h)}(?![a-z0-9])""")
                .containsMatchIn(l)
        }
        fun matchesStrictPage(text: String, host: String?, title: String): Boolean {
            if (matchesStrictHost(text, host)) return true
            val l = text.lowercase()
            val cleanTitle = title.lowercase().trim()
                .replace(Regex("""\s+"""), " ")
            if (cleanTitle.length >= 6 && cleanTitle !in genericTabLabels &&
                l.contains(cleanTitle.take(36))
            ) {
                return true
            }
            return false
        }
        fun cardFor(host: String?, title: String): SnapshotElement? =
            grid.firstOrNull { el ->
                val lbl = el.label.lowercase()
                val vid = (el.node.nodeInfo.viewIdResourceName ?: "").lowercase()
                !lbl.startsWith("close ") && !vid.contains("close") &&
                    matchesStrictPage(el.label, host, title)
            }
        fun isTabCloseBtn(el: SnapshotElement): Boolean {
            val vid = (el.node.nodeInfo.viewIdResourceName ?: "").lowercase()
            val lbl = el.label.lowercase()
            return !lbl.contains("close all") &&
                (vid.contains("close") ||
                    lbl.contains("close tab") ||
                    (lbl.startsWith("close ") && lbl.contains("tab")))
        }
        val closeButtons = grid.filter(::isTabCloseBtn)
        val origClose = closeButtons.firstOrNull {
            matchesStrictPage(it.label, original.host, original.title)
        }
        val origCard = cardFor(original.host, original.title)
        val selectedAdCard = grid.firstOrNull { el ->
            val lbl = el.label.lowercase()
            val vid = (el.node.nodeInfo.viewIdResourceName ?: "").lowercase()
            el.node.nodeInfo.isSelected &&
                !lbl.startsWith("close ") && !vid.contains("close") &&
                !matchesStrictPage(el.label, original.host, original.title)
        }
        val adCard = cardFor(adPage.host, adPage.title) ?: selectedAdCard
        val adRect = adCard?.intRect()
        val origRect = origCard?.intRect()

        fun isOrigCloseBtn(el: SnapshotElement): Boolean {
            if (el == origClose ||
                matchesStrictPage(el.label, original.host, original.title)
            ) {
                return true
            }
            val r = el.intRect()
            return origRect != null &&
                r.centerX in (origRect.left - 24)..(origRect.right + 24) &&
                r.centerY in (origRect.top - 24)..(origRect.bottom + 24)
        }

        val tabCountGrewByOne = original.tabCount != null && adPage.tabCount != null &&
            adPage.tabCount == original.tabCount + 1

        // 1) Sirf strict ad tab ka close X dabao: purane tabs kabhi nahi chhedne.
        val closeForAd = closeButtons.firstOrNull { el ->
            !isOrigCloseBtn(el) &&
                matchesStrictPage(el.label, adPage.host, adPage.title)
        } ?: if (adRect != null) {
            closeButtons.filter { el ->
                val r = el.intRect()
                !isOrigCloseBtn(el) &&
                    r.centerX in (adRect.left - 32)..(adRect.right + 32) &&
                    r.centerY in (adRect.top - 32)..(adRect.bottom + 32)
            }.minByOrNull { el ->
                val r = el.intRect()
                val dx = r.centerX - adRect.right
                val dy = r.centerY - adRect.top
                dx * dx + dy * dy
            }
        } else if (tabCountGrewByOne && (origClose != null || origRect != null)) {
            val foreignClose = closeButtons.filter { !isOrigCloseBtn(it) }
            // Sirf jab exactly 1 non-original close button ho (2-tab case), warna guess mat karo.
            if (foreignClose.size == 1) foreignClose.first() else null
        } else {
            null
        }

        if (closeForAd != null) {
            GeminiLiveLog.log(
                "Ad tab close X tap: index ${closeForAd.index} '${closeForAd.label}'",
            )
            performTap(closeForAd, false, "Ad tab close X")
            if (!sleepCancellable(550)) return false
            val afterClose = currentPageCheckpoint()
            if (GeminiLiveProtocol.sameBaseDomain(afterClose.host, original.host)) {
                GeminiLiveLog.log(
                    "Ad tab closed, seedha original tab (${afterClose.host}) par wapas",
                )
                return true
            }
            grid = captureSnapshot()
        }

        // 2) Original card strictly match ho tabhi tap karo; random old tab kabhi nahi.
        val originalCardNow = cardFor(original.host, original.title)
        if (originalCardNow != null) {
            val tapOrig = performTap(originalCardNow, false, "Original tab card")
            if (!GeminiLiveProtocol.isToolFailureOrBlock(tapOrig) &&
                sleepCancellable(650)
            ) {
                val now = currentPageCheckpoint()
                if (GeminiLiveProtocol.sameBaseDomain(now.host, original.host)) {
                    GeminiLiveLog.log(
                        "Ad tab close: original tab par wapas (${now.host})",
                    )
                    return true
                }
            }
        }

        GestureController.performGlobalAction(
            AccessibilityService.GLOBAL_ACTION_BACK,
        )
        sleepCancellable(500)
        GeminiLiveLog.log(
            "Ad tab close: card/back check host=${currentPageCheckpoint().host}",
        )
        return GeminiLiveProtocol.sameBaseDomain(
            currentPageCheckpoint().host, original.host,
        )
    }

    /**
     * Ad/popup band karo: Skip/Close/X/No thanks/Not now/Don't allow exact
     * chhote button par tap, countdown ho to wait karke Skip, verify popup
     * gaya. Install/Open/Allow wala trap button kabhi nahi.
     */
    private fun dismissPopup(): String {
        var lastLabel = ""
        for (round in 1..4) {
            val snapshot = captureSnapshot()
            val pick = GeminiLiveProtocol.pickPopupCandidate(
                snapshot.map {
                    GeminiLiveProtocol.PopupCandidate(
                        index = it.index,
                        label = it.label,
                        viewId = it.node.nodeInfo.viewIdResourceName,
                        rect = it.intRect(),
                        clickable = it.node.nodeInfo.isClickable,
                        editable = it.node.nodeInfo.isEditable,
                    )
                },
                screenW, screenH,
            )
            if (pick == null) {
                val countdown = GeminiLiveProtocol.parseAdCountdownSeconds(
                    allElementTexts() + snapshot.map { it.label },
                )
                if (countdown != null && round < 4) {
                    GeminiLiveLog.log(
                        "Tool dismiss_popup: ad countdown ${countdown}s, " +
                            "wait karke Skip karunga",
                    )
                    var left = countdown.coerceAtMost(30)
                    while (left > 0 && running.get()) {
                        lastActivityMs = System.currentTimeMillis()
                        Thread.sleep(1000)
                        left--
                    }
                    Thread.sleep(400)
                    continue
                }
                val list = snapshot.take(20).joinToString(", ") {
                    "${it.index}:'${it.label}'"
                }
                GeminiLiveLog.log("Tool dismiss_popup: dismiss button nahi mila")
                return "POPUP BUTTON NAHI MILA. Screen par Skip/Close/X " +
                    "nazar nahi aya. Agar nayi site/app khul gayi hai to " +
                    "press_back karke asal kaam par wapas jao. Elements: $list"
            }
            val element = snapshot.first { it.index == pick.index }
            val rect = effectiveRect(element)
            lastLabel = pick.label
            GeminiLiveLog.log(
                "Tool dismiss_popup round=$round candidate index " +
                    "${pick.index} '${pick.label}' bounds=${pick.rect}",
            )
            val beforeHash = screenHash()
            cursor?.moveToAndPulse(rect.centerX(), rect.centerY())
            runCatching {
                element.node.nodeInfo.performAction(
                    AccessibilityNodeInfo.ACTION_CLICK,
                )
            }
            var changed = waitForScreenChange(beforeHash, 600)
            if (!changed) {
                gestureTapAt(rect.centerX(), rect.centerY(), "Dismiss popup")
                changed = waitForScreenChange(beforeHash, 600)
            }
            // Verify: wahi dismiss candidate ab bhi wahi jagah hai ya gaya.
            val stillThere = captureSnapshot().any {
                it.index == pick.index && it.label == pick.label &&
                    it.intRect() == pick.rect
            }
            GeminiLiveLog.log(
                "Tool dismiss_popup: '${pick.label}' changed=$changed " +
                    "stillThere=$stillThere",
            )
            if (!stillThere) {
                return "POPUP/AD BAND HO GAYA ('$lastLabel' tap kiya, " +
                    "verify ho gaya). Ab asal task wahi se continue karo."
            }
            // Still there: countdown khatam honay ka wait ya agli round.
            val countdown = GeminiLiveProtocol.parseAdCountdownSeconds(
                allElementTexts(),
            )
            if (countdown != null && round < 4) {
                var left = countdown.coerceAtMost(30)
                while (left > 0 && running.get()) {
                    lastActivityMs = System.currentTimeMillis()
                    Thread.sleep(1000)
                    left--
                }
            } else {
                Thread.sleep(500)
            }
        }
        return "POPUP BAND NAHI HUA: '$lastLabel' par tap ke baad bhi popup " +
            "wahi hai. get_screen_elements se dekho, chhota X/Close wala " +
            "index tap karo, ya press_back karke asal kaam par wapas jao. " +
            "Install/Open/Allow mat tap karna."
    }

    private data class StoredFile(
        val name: String,
        val addedSec: Long,
        val size: Long,
        val pending: Boolean,
        val uri: Uri? = null,
        val mime: String = "*/*",
    )

    /** Newest files across Downloads/Images/Video/Audio (best effort). */
    private fun recentStoredFiles(): List<StoredFile> {
        val collections = mutableListOf<Uri>(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
        )
        if (Build.VERSION.SDK_INT >= 29) {
            collections.add(MediaStore.Downloads.EXTERNAL_CONTENT_URI)
        }
        val out = mutableListOf<StoredFile>()
        for (uri in collections) {
            runCatching {
                val projection = if (Build.VERSION.SDK_INT >= 29) {
                    arrayOf(
                        MediaStore.MediaColumns.DISPLAY_NAME,
                        MediaStore.MediaColumns.DATE_ADDED,
                        MediaStore.MediaColumns.SIZE,
                        MediaStore.MediaColumns.IS_PENDING,
                        MediaStore.MediaColumns._ID,
                        MediaStore.MediaColumns.MIME_TYPE,
                    )
                } else {
                    arrayOf(
                        MediaStore.MediaColumns.DISPLAY_NAME,
                        MediaStore.MediaColumns.DATE_ADDED,
                        MediaStore.MediaColumns.SIZE,
                        MediaStore.MediaColumns._ID,
                        MediaStore.MediaColumns.MIME_TYPE,
                    )
                }
                contentResolver.query(
                    uri, projection, null, null,
                    MediaStore.MediaColumns.DATE_ADDED + " DESC, " +
                        MediaStore.MediaColumns._ID + " DESC",
                )?.use { cursor ->
                    var rows = 0
                    while (cursor.moveToNext() && rows < 15) {
                        rows++
                        out.add(
                            StoredFile(
                                name = cursor.getString(0) ?: "",
                                addedSec = cursor.getLong(1),
                                size = cursor.getLong(2),
                                pending = Build.VERSION.SDK_INT >= 29 &&
                                    cursor.getInt(3) != 0,
                                uri = android.content.ContentUris
                                    .withAppendedId(
                                        uri,
                                        cursor.getLong(
                                            if (Build.VERSION.SDK_INT >= 29) {
                                                4
                                            } else {
                                                3
                                            },
                                        ),
                                    ),
                                mime = cursor.getString(
                                    if (Build.VERSION.SDK_INT >= 29) 5 else 4,
                                ) ?: "*/*",
                            ),
                        )
                    }
                }
            }
        }
        runCatching {
            val dlDir = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS,
            )
            dlDir?.listFiles()
                ?.filter {
                    it.isFile && it.length() > 0 &&
                        !it.name.endsWith(".crdownload", ignoreCase = true) &&
                        !it.name.endsWith(".part", ignoreCase = true) &&
                        !it.name.endsWith(".tmp", ignoreCase = true)
                }
                ?.sortedByDescending { it.lastModified() }
                ?.take(15)
                ?.forEach { file ->
                    val existing = out.any {
                        it.name.equals(file.name, ignoreCase = true) &&
                            it.size == file.length()
                    }
                    if (!existing) {
                        val lowerName = file.name.lowercase()
                        val guessedMime = when {
                            lowerName.endsWith(".mp4") || lowerName.endsWith(".mkv") ||
                                lowerName.endsWith(".webm") -> "video/*"
                            lowerName.endsWith(".mp3") || lowerName.endsWith(".m4a") ||
                                lowerName.endsWith(".wav") -> "audio/*"
                            lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg") ||
                                lowerName.endsWith(".png") || lowerName.endsWith(".webp") -> "image/*"
                            else -> "*/*"
                        }
                        out.add(
                            StoredFile(
                                name = file.name,
                                addedSec = file.lastModified() / 1000L,
                                size = file.length(),
                                pending = false,
                                uri = Uri.fromFile(file),
                                mime = guessedMime,
                            ),
                        )
                    }
                }
        }
        return out
    }

    /**
     * Download sabar: tap karke khush nahi hona. DownloadManager + storage
     * (Downloads/Images/Video/Audio, pending flag) poll karo, progress
     * log mein, success sirf file verify honay par.
     */
    /**
     * Asal download observed hai ya nahi: screen text progress,
     * upar ongoing notification, DownloadManager active/pending row,
     * ya pending MediaStore file. Click/time se guess nahi hota.
     * DM/file rows sirf aakhri download tap ke baad wali ginni jati
     * hain taake purani unrelated download lock na ban jaye.
     */
    private fun observedDownloadingNow(
        screenTexts: List<String> = emptyList(),
    ): Boolean {
        if (observedDownloadNotifTitle.isNotBlank()) return true
        if (GeminiLiveProtocol.observedDownloading(screenTexts)) {
            return true
        }
        val sinceMs = lastDownloadTapAtMs
        if (sinceMs <= 0L) return false
        val dmActive = runCatching {
            val dm = getSystemService(DownloadManager::class.java)
            var found = false
            dm?.query(DownloadManager.Query())?.use { cursor ->
                val statusIdx = cursor.getColumnIndex(
                    DownloadManager.COLUMN_STATUS,
                )
                val modIdx = cursor.getColumnIndex(
                    DownloadManager.COLUMN_LAST_MODIFIED_TIMESTAMP,
                )
                while (!found && cursor.moveToNext()) {
                    val modified = if (modIdx >= 0) {
                        cursor.getLong(modIdx)
                    } else 0L
                    if (modified > 0 && modified < sinceMs - 5_000L) {
                        continue
                    }
                    found = statusIdx >= 0 &&
                        cursor.getInt(statusIdx) in setOf(
                            DownloadManager.STATUS_RUNNING,
                            DownloadManager.STATUS_PENDING,
                            DownloadManager.STATUS_PAUSED,
                        )
                }
            }
            found
        }.getOrDefault(false)
        if (dmActive) return true
        val sinceSec = sinceMs / 1000 - 5
        return recentStoredFiles().any {
            it.pending && it.addedSec >= sinceSec
        }
    }

    private fun waitForDownload(timeoutSec: Int, nameHint: String): String {
        val timeoutMs = timeoutSec.coerceIn(10, 120) * 1000L
        val startMs = System.currentTimeMillis()
        val startSec = startMs / 1000
        val hint = nameHint.trim().lowercase()
        fun hintMatches(name: String): Boolean =
            hint.isEmpty() || name.lowercase().contains(hint)
        val baseline = recentStoredFiles()
        val baselineKeys = baseline.map {
            "${it.uri}|${it.name}|${it.addedSec}|${it.size}|${it.pending}"
        }.toSet()
        val dm = getSystemService(DownloadManager::class.java)
        var sawActiveOrPending = false
        val pendingUrisSeen = mutableSetOf<String>()
        var lastPercent: Int? = null
        var lastStatusMs = 0L
        var stableFile: StoredFile? = null
        var stablePolls = 0
        var preparingStartMs = 0L
        var preparingAccumMs = 0L
        var sawPreparing = false
        var readyTapSignature = ""
        var readyTapAtMs = 0L
        var adPageHandled = false
        var confirmDialogTapped = false
        var chromeSnackbarDone = false
        GeminiLiveLog.log(
            "Tool wait_for_download: timeout=${timeoutMs / 1000}s " +
                "hint='${nameHint}' baselineFiles=${baseline.size}",
        )
        while (!isTaskCancelled()) {
            val nowLoop = System.currentTimeMillis()
            val elapsed = nowLoop - startMs
            lastActivityMs = nowLoop
            chromeSnackbarDone = false
            if (GeminiLiveProtocol.isBrowserPackage(currentPackage())) {
                val snap = runCatching { captureSnapshot() }
                    .getOrDefault(emptyList())
                val sums = summaries(snap)
                val texts = allElementTexts()
                val lowerTexts = texts.joinToString(" ").lowercase()
                if (!confirmDialogTapped) {
                    val isConfirmPrompt = listOf(
                        "download file again", "download again",
                        "do you want to download", "want to download",
                        "file might be harmful", "file can harm",
                        "download anyway",
                    ).any { lowerTexts.contains(it) }
                    if (isConfirmPrompt) {
                        val confirmBtn = snap.firstOrNull { el ->
                            val lbl = el.label.trim().lowercase()
                            el.node.nodeInfo.isClickable && el.node.nodeInfo.isEnabled &&
                                lbl in setOf(
                                    "download", "download again", "download anyway",
                                    "keep", "ok", "allow",
                                )
                        }
                        if (confirmBtn != null) {
                            confirmDialogTapped = true
                            GeminiLiveLog.log(
                                "Download confirm dialog: tapping '${confirmBtn.label}' index ${confirmBtn.index}",
                            )
                            lastDownloadTapAtMs =
                                System.currentTimeMillis()
                            performTap(confirmBtn, false, "Download confirm ${confirmBtn.index}")
                            if (!sleepCancellable(700)) break
                            continue
                        }
                    }
                }
                val hasOpenAction = snap.any {
                    it.label.trim().equals("open", ignoreCase = true)
                }
                val hasDoneCue = listOf(
                    "file downloaded", "download complete",
                    "1 download complete", "downloads complete",
                ).any { lowerTexts.contains(it) } ||
                    (hasOpenAction && lowerTexts.contains("downloaded"))
                val hasFailureCue = listOf(
                    "fail", "couldn't", "cannot", "harmful",
                    "download anyway", "downloading file",
                ).any { lowerTexts.contains(it) }
                if (hasDoneCue && hasOpenAction && !hasFailureCue) {
                    chromeSnackbarDone = true
                }
                val page = currentPageCheckpoint()
                val state = GeminiLiveProtocol.downloadPageState(
                    sums, texts, page.host, adState.original?.host,
                    afterPreparing = sawPreparing,
                )
                when (state) {
                    GeminiLiveProtocol.DownloadPageState.SITE_UNAVAILABLE -> {
                        GeminiLiveLog.log(
                            "Download wait: SITE UNAVAILABLE " +
                                "host=${page.host}, refresh nahi, " +
                                "dusri site switch",
                        )
                        return "SITE UNAVAILABLE: ye downloader " +
                            "website khul nahi rahi (host=${page.host}). " +
                            "Refresh/reload mat karo, wahi error " +
                            "ayega. Dusri verified downloader site " +
                            "kholo aur link wahan page ke andar " +
                            "paste karo. Done mat bolo."
                    }
                    GeminiLiveProtocol.DownloadPageState.AD_PAGE -> {
                        if (!adPageHandled) {
                            adPageHandled = true
                            GeminiLiveLog.log(
                                "Download wait: AD PAGE hai " +
                                    "host=${page.host}, download nahi, " +
                                    "original par wapas",
                            )
                            val nav = GeminiLiveProtocol
                                .classifyBrowserNav(
                                    adState.original, page, texts,
                                )
                            val note = recoverBrowserAd(
                                if (nav == GeminiLiveProtocol.BrowserNav
                                        .UNKNOWN_NEW_SITE
                                ) {
                                    GeminiLiveProtocol.BrowserNav
                                        .SAME_TAB_REDIRECT_AD
                                } else nav,
                                page,
                            )
                            return note ?: ("AD PAGE: ye download " +
                                "nahi hai. close_ad_tab karke original " +
                                "page par wahi button dobara tap karo, " +
                                "phir wait_for_download. Done mat bolo.")
                        }
                    }
                    GeminiLiveProtocol.DownloadPageState.PREPARING -> {
                        sawPreparing = true
                        if (preparingStartMs == 0L) {
                            preparingStartMs = nowLoop
                            GeminiLiveLog.log(
                                "Download page Preparing: bounded " +
                                    "wait, Download Now ate hi tap",
                            )
                        } else if (preparingAccumMs + (nowLoop - preparingStartMs) >= 20_000) {
                            GeminiLiveLog.log(
                                "Download page Preparing timeout 20s",
                            )
                            return "PREPARING TIMEOUT: 20 second se " +
                                "Preparing hai, Download Now nahi aya, " +
                                "download shuru NAHI hua. Screen parh " +
                                "kar scroll karke button dhundo ya " +
                                "quality dobara chuno; phir bhi na aye " +
                                "to dusri sahi platform site wajah ke " +
                                "sath. Ruke mat raho, done mat bolo."
                        }
                    }
                    GeminiLiveProtocol.DownloadPageState.READY -> {
                        if (preparingStartMs > 0L) {
                            preparingAccumMs += nowLoop - preparingStartMs
                            preparingStartMs = 0L
                        }
                        val pick = GeminiLiveProtocol
                            .pickReadyDownloadButton(
                                sums, texts, sawPreparing,
                            )
                        val target = pick?.let { pk ->
                            snap.firstOrNull { it.index == pk.index }
                        }
                        if (target != null) {
                            // Two-stage allowed: pehla submit/preparing
                            // ke baad dusra button tab tak tap ho sakta
                            // hai jab tak screen/notification par asal
                            // download progress observed na ho. Click
                            // ya time guess par lock nahi.
                            val observed = sawActiveOrPending ||
                                observedDownloadingNow(
                                    texts + snap.map { it.label },
                                )
                            if (observed) {
                                if (downloadLockKey.isBlank()) {
                                    downloadLockKey =
                                        taskLink.ifBlank { "observed" }
                                    GeminiLiveLog.log(
                                        "Download lock observed: " +
                                            "progress dikh raha hai, " +
                                            "ready button dobara nahi",
                                    )
                                }
                            } else if (GeminiLiveProtocol
                                    .downloadTapAllowed(observed)
                            ) {
                                GeminiLiveLog.log(
                                    "Download page READY: " +
                                        "'${target.label}' index " +
                                        "${target.index} khud tap " +
                                        "(preparing=$sawPreparing, " +
                                        "observed progress nahi, " +
                                        "lock nahi)",
                                )
                                lastDownloadTapAtMs =
                                    System.currentTimeMillis()
                                val tapRes = performTap(
                                    target, false,
                                    "Ready download ${target.index}",
                                )
                                if (!GeminiLiveProtocol
                                        .isToolFailureOrBlock(tapRes)
                                ) {
                                    readyTapSignature =
                                        GeminiLiveProtocol
                                            .buttonSignature(
                                                target.label, page.host,
                                                target.intRect(),
                                            )
                                    readyTapAtMs =
                                        System.currentTimeMillis()
                                    preparingAccumMs = 0L
                                    // Tap ke baad guess lock nahi:
                                    // screen/notification/DM par
                                    // asal progress dekho. Dikhe to
                                    // lock, na dikhe to aglay loop
                                    // mein button phir allowed hai.
                                    var seen = false
                                    repeat(4) {
                                        if (!seen &&
                                            sleepCancellable(600)
                                        ) {
                                            seen =
                                                observedDownloadingNow(
                                                    allElementTexts() +
                                                        captureSnapshot()
                                                            .map {
                                                                it.label
                                                            },
                                                )
                                        }
                                    }
                                    if (seen) {
                                        downloadLockKey =
                                            taskLink.ifBlank {
                                                "observed"
                                            }
                                        GeminiLiveLog.log(
                                            "Download lock observed " +
                                                "tap ke baad: progress " +
                                                "screen/notification " +
                                                "par dikha",
                                        )
                                    } else {
                                        GeminiLiveLog.log(
                                            "Download tap ke baad " +
                                                "progress abhi observed " +
                                                "nahi, lock nahi lagaya",
                                        )
                                    }
                                }
                            }
                        }
                    }
                    GeminiLiveProtocol.DownloadPageState.UNKNOWN -> {
                        // Accumulate rather than zeroing so PREPARING<->UNKNOWN flicker
                        // cannot bypass the 20s Preparing timeout indefinitely.
                        if (preparingStartMs > 0L) {
                            preparingAccumMs += nowLoop - preparingStartMs
                            preparingStartMs = 0L
                        }
                    }
                }
            }
            // DownloadManager rows filtered to task hint / recent window.
            var active = 0
            var failed = 0
            var percent: Int? = null
            var activeTitle: String? = null
            runCatching {
                dm?.query(DownloadManager.Query())?.use { cursor ->
                    val statusIdx = cursor.getColumnIndex(
                        DownloadManager.COLUMN_STATUS,
                    )
                    if (statusIdx < 0) return@use
                    val doneIdx = cursor.getColumnIndex(
                        DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR,
                    )
                    val totalIdx = cursor.getColumnIndex(
                        DownloadManager.COLUMN_TOTAL_SIZE_BYTES,
                    )
                    val titleIdx = cursor.getColumnIndex(
                        DownloadManager.COLUMN_TITLE,
                    )
                    val modIdx = cursor.getColumnIndex(
                        DownloadManager.COLUMN_LAST_MODIFIED_TIMESTAMP,
                    )
                    while (cursor.moveToNext()) {
                        val modified = if (modIdx >= 0) {
                            cursor.getLong(modIdx)
                        } else {
                            0L
                        }
                        if (modified > 0 && modified < startMs - 60_000L) {
                            continue
                        }
                        val rowTitle = if (titleIdx >= 0) {
                            cursor.getString(titleIdx).orEmpty()
                        } else {
                            ""
                        }
                        if (hint.isNotEmpty() && rowTitle.isNotEmpty() &&
                            !hintMatches(rowTitle)
                        ) {
                            continue
                        }
                        when (cursor.getInt(statusIdx)) {
                            DownloadManager.STATUS_RUNNING,
                            DownloadManager.STATUS_PENDING,
                            DownloadManager.STATUS_PAUSED,
                            -> {
                                active++
                                if (activeTitle == null && rowTitle.isNotEmpty()) {
                                    activeTitle = rowTitle
                                }
                                val done = if (doneIdx >= 0) {
                                    cursor.getLong(doneIdx)
                                } else {
                                    -1L
                                }
                                val total = if (totalIdx >= 0) {
                                    cursor.getLong(totalIdx)
                                } else {
                                    -1L
                                }
                                if (done >= 0 && total > 0 && percent == null) {
                                    percent = (done * 100 / total).toInt()
                                }
                            }
                            DownloadManager.STATUS_FAILED -> {
                                if (modified >= startMs - 10_000L) failed++
                            }
                        }
                    }
                }
            }
            val files = recentStoredFiles()
            val pendingFiles = files.filter {
                it.pending && it.addedSec >= startSec - 600 &&
                    hintMatches(it.name)
            }
            pendingFiles.forEach { pendingUrisSeen.add(it.uri?.toString() ?: it.name) }
            // Verified file: pending tha ab complete, ya baseline se nayi
            // complete file, size stable do polls.
            var verified: StoredFile? = null
            val candidates = files.filter {
                val key = "${it.uri}|${it.name}|${it.addedSec}|${it.size}|${it.pending}"
                val uriKey = it.uri?.toString() ?: it.name
                !it.pending && it.size > 0 && hintMatches(it.name) &&
                    (uriKey in pendingUrisSeen ||
                        (key !in baselineKeys && it.addedSec >= startSec - 5))
            }
            val candidate = candidates.maxByOrNull { it.addedSec }
            if (candidate != null && active == 0 && pendingFiles.isEmpty()) {
                if (stableFile?.name == candidate.name &&
                    stableFile?.size == candidate.size
                ) {
                    stablePolls++
                } else {
                    stableFile = candidate
                    stablePolls = 1
                }
                if (stablePolls >= 2) verified = candidate
            } else {
                stableFile = null
                stablePolls = 0
            }
            if (active > 0 || pendingFiles.isNotEmpty()) {
                if (!sawActiveOrPending) {
                    GeminiLiveLog.log(
                        "Download lock observed system: active=" +
                            "$active pending=${pendingFiles.size} " +
                            "percent=${percent ?: -1}",
                    )
                }
                sawActiveOrPending = true
                downloadLockKey = taskLink.ifBlank { "observed" }
            }
            val notifVerified = recentDownloadNotifAtMs >= startMs - 2000L
            if (verified == null && active == 0 && pendingFiles.isEmpty() &&
                (notifVerified || chromeSnackbarDone)
            ) {
                val label = recentDownloadNotifTitle.ifBlank { "File downloaded" }
                if (recentDownloadNotifTitle.isNotBlank() &&
                    !recentDownloadNotifTitle.lowercase().contains("download complete")
                ) {
                    downloadedFileName = recentDownloadNotifTitle
                    downloadedFileAtMs = System.currentTimeMillis()
                    scanFileIntoGallery(
                        StoredFile(
                            name = recentDownloadNotifTitle,
                            addedSec = System.currentTimeMillis() / 1000L,
                            size = 0L,
                            pending = false,
                            uri = null,
                            mime = if (recentDownloadNotifTitle.endsWith(".mp3", true)) "audio/*" else "video/*",
                        ),
                    )
                }
                GeminiLiveLog.log(
                    "Tool wait_for_download: COMPLETE via notif=$notifVerified " +
                        "snackbar=$chromeSnackbarDone label='$label' elapsed=${elapsed / 1000}s",
                )
                return "DOWNLOAD MUKAMMAL HO GAYA (Chrome/Gallery verification: " +
                    "$label, ${elapsed / 1000}s lage). Ab agla step karo ya " +
                    "user ko bata kar done bolo."
            }
            val obs = GeminiLiveProtocol.DownloadObservation(
                activeCount = active,
                failedCount = failed,
                progressPercent = percent,
                pendingFileSeen = pendingFiles.isNotEmpty(),
                newFileVerified = verified != null,
            )
            val decision = GeminiLiveProtocol.downloadDecision(
                obs, sawActiveOrPending, elapsed, timeoutMs,
            )
            if (percent != lastPercent ||
                System.currentTimeMillis() - lastStatusMs >= 5000
            ) {
                lastPercent = percent
                lastStatusMs = System.currentTimeMillis()
                GeminiLiveLog.log(
                    "Download wait: active=$active pending=" +
                        "${pendingFiles.size} percent=${percent ?: -1} " +
                        "elapsed=${elapsed / 1000}s title=${activeTitle ?: "-"}",
                )
            }
            when (decision) {
                GeminiLiveProtocol.DownloadDecision.COMPLETE -> {
                    val f = verified
                    if (f?.uri != null) {
                        downloadedFileUri = f.uri
                        downloadedFileName = f.name
                        downloadedFileMime = f.mime
                        downloadedFileAtMs = System.currentTimeMillis()
                        scanFileIntoGallery(f)
                        GeminiLiveLog.log(
                            "Exact downloaded file yaad + Gallery scan: ${f.name} " +
                                "mime=${f.mime}",
                        )
                    }
                    GeminiLiveLog.log(
                        "Tool wait_for_download: COMPLETE file=${f?.name} " +
                            "size=${f?.size} elapsed=${elapsed / 1000}s",
                    )
                    return "DOWNLOAD MUKAMMAL HO GAYA (verified in Downloads/Gallery: " +
                        "${f?.name ?: "maloom nahi"}, " +
                        "${(f?.size ?: 0) / 1024} KB, " +
                        "${elapsed / 1000}s lage). Ab agla step karo ya " +
                        "user ko bata kar done bolo."
                }
                GeminiLiveProtocol.DownloadDecision.FAILED -> {
                    GeminiLiveLog.log("Tool wait_for_download: FAILED")
                    return "DOWNLOAD FAIL HO GAYA. Screen dekh kar wajah " +
                        "batao, ek dafa dobara download try karo, phir " +
                        "wait_for_download call karo. Done mat bolo."
                }
                GeminiLiveProtocol.DownloadDecision.TIMED_OUT -> {
                    GeminiLiveLog.log(
                        "Tool wait_for_download: timeout, active=$active " +
                            "pending=${pendingFiles.size}",
                    )
                    return "DOWNLOAD ABHI MUKAMMAL NAHI HUA " +
                        "(${timeoutMs / 1000}s wait kiya, " +
                        "progress=${percent?.toString() ?: "maloom nahi"}%). " +
                        "Dobara wait_for_download call karo, done mat bolo."
                }
                GeminiLiveProtocol.DownloadDecision.KEEP_WAITING -> {
                    if (!sawActiveOrPending && verified == null &&
                        elapsed >= 20_000
                    ) {
                        GeminiLiveLog.log(
                            "Tool wait_for_download: 20s mein koi download " +
                                "nazar nahi aya",
                        )
                        return "KOI DOWNLOAD NAZAR NAHI AYA: 20 second " +
                            "mein na active download mila na nayi file. " +
                            "Screen dekh kar verify karo download shuru " +
                            "hua tha ya nahi; nahi hua to download button " +
                            "dobara tap karke phir wait_for_download call " +
                            "karo. Done mat bolo."
                    }
                }
            }
            if (!sleepCancellable(400)) break
        }
        return "download wait band ho gaya (Live stop)"
    }

    /**
     * ChatGPT generated-image flow: tap the download/save button (dedicated
     * candidate scoring, real gesture, escalation points) and verify a new
     * image actually landed in MediaStore. Never substitutes a link.
     */
    private fun downloadCurrentImage(): String {
        val snapshot = captureSnapshot()
        val candidates = snapshot.map {
            GeminiLiveProtocol.DownloadCandidate(
                index = it.index,
                label = it.label,
                viewId = it.node.nodeInfo.viewIdResourceName,
                rect = it.intRect(),
                clickable = it.node.nodeInfo.isClickable,
                editable = it.node.nodeInfo.isEditable,
            )
        }
        val pick = GeminiLiveProtocol.pickDownloadCandidate(
            candidates, screenW, screenH,
        ) ?: run {
            val list = snapshot.take(25).joinToString(", ") {
                "${it.index}:'${it.label}'"
            }
            GeminiLiveLog.log("Tool download_current_image: button nahi mila")
            return "DOWNLOAD BUTTON NAHI MILA. Image shayad abhi ban rahi hai " +
                "ya screen par download button nahi. get_screen_elements se " +
                "dekho, generation mukammal ho to dobara download_current_image " +
                "call karo. Link share mat karo. Elements: $list"
        }
        val element = snapshot.first { it.index == pick.index }
        val rect = effectiveRect(element)
        val beforeTs = latestImageTimestamp()
        val beforeId = latestImageRecords(1).firstOrNull()?.id
        val beforeHash = screenHash()
        GeminiLiveLog.log(
            "Tool download_current_image: candidate index ${pick.index} " +
                "'${pick.label}' viewId=${pick.viewId ?: "-"} bounds=${pick.rect}",
        )
        // Node click first, then gesture escalation points, verifying the
        // MediaStore timestamp (download may not change the screen at all).
        val intRect = GeminiLiveProtocol.IntRect(
            rect.left, rect.top, rect.right, rect.bottom,
        )
        val best = GeminiLiveProtocol.TapPoint(
            rect.centerX(), rect.centerY(), "center",
        )
        cursor?.moveToAndPulse(best.x, best.y)
        runCatching {
            element.node.nodeInfo.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        var verified = pollPhotoVerified(beforeHash, beforeTs, 1200)
        var attempts = 1
        if (!verified) {
            for (pt in GeminiLiveProtocol.tapEscalationPoints(intRect, best).take(3)) {
                attempts++
                gestureTapAt(pt.x, pt.y, "Download image ${pt.source}")
                verified = pollPhotoVerified(beforeHash, beforeTs, 1200)
                if (verified) break
            }
        }
        val newTs = latestImageTimestamp()
        val newRecord = GeminiLiveProtocol.pickCapturedImage(
            beforeId, latestImageRecords(),
        )
        // Sirf timestamp nahi: nayi id original se bhi alag ho.
        // Pehle download original par overwrite ho jata tha aur
        // pehchan kho jati thi ke konsi generated hai.
        val downloaded = (newTs ?: 0) > (beforeTs ?: 0) &&
            GeminiLiveProtocol.isGeneratedDownload(
                newRecord?.id, originalImageId, beforeId,
            )
        if (downloaded && newRecord != null) {
            generatedImage = newRecord
            generatedImageAtMs = System.currentTimeMillis()
            GeminiLiveLog.log(
                "Generated image download verify: ${newRecord.name} " +
                    "id=${newRecord.id} originalId=$originalImageId",
            )
        }
        GeminiLiveLog.log(
            "Tool download_current_image: attempts=$attempts " +
                "mediaStoreNew=$downloaded screenChanged=${screenHash() != beforeHash}",
        )
        return when {
            downloaded ->
                "GENERATED IMAGE DOWNLOAD HO GAYI (verified, nayi id=" +
                    "${generatedImage?.id}, original se alag). Share kaha " +
                    "ho to ab share_latest_image wahi generated file " +
                    "bhejega, original nahi."
            verified ->
                "Download button tap kiya, screen badli lekin gallery mein " +
                    "nayi image verify nahi hui. Ek dafa phir " +
                    "download_current_image try karo, link share mat karo."
            else ->
                "DOWNLOAD KAAM NAHI KIYA: button '${pick.label}' par " +
                    "$attempts attempts ke baad bhi image download verify " +
                    "nahi hui. get_screen_elements se dobara dekho."
        }
    }

    /**
     * Share/send ke liye exact photo: pehle kheenchhi/download hui
     * yaad wali photo (id se), warna sab se nayi. Gallery grid se
     * andazay se select karna hi galti thi, is liye file yahin se jati hai.
     */
    private fun latestImageUri(): Pair<android.net.Uri, String>? {
        val captured = capturedImage
        if (captured != null) {
            val uri = android.content.ContentUris.withAppendedId(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, captured.id,
            )
            val exists = runCatching {
                contentResolver.query(
                    uri, arrayOf(MediaStore.Images.Media._ID),
                    null, null, null,
                )?.use { it.moveToFirst() } ?: false
            }.getOrDefault(false)
            if (exists) {
                GeminiLiveLog.log(
                    "Share exact captured photo: ${captured.name} " +
                        "id=${captured.id} dateAdded=" +
                        "${captured.dateAddedSec}",
                )
                return uri to captured.name
            }
            GeminiLiveLog.log(
                "Yaad wali photo ${captured.name} id=${captured.id} " +
                    "gallery mein nahi mili, sab se nayi le raha hun",
            )
        }
        // Fallback bhi asal photo hi, screenshot kabhi nahi.
        val newest = GeminiLiveProtocol.newestRealImageRecord(
            latestImageRecords(),
        ) ?: return null
        val uri = android.content.ContentUris.withAppendedId(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, newest.id,
        )
        return uri to newest.name
    }

    /**
     * Share the exact captured/downloaded image FILE via ACTION_SEND
     * chooser. Never a link, never a random gallery pick.
     */
    /**
     * Exact file share/attach: app+to diya ho to DIRECT usi app/usi
     * banday ko (WhatsApp exact number jid, Gmail exact email, Gemini
     * image+prompt attach), chooser se random contact kabhi nahi.
     * File wahi jo capture/download ki (downloaded file nayi ho to
     * wahi, warna exact photo). Link kabhi nahi.
     */
    /**
     * Gemini attach ka akhri hissa CODE khud karta hai, model par
     * nahi: preview ka wait (6s poll), na dikhe to paste phir
     * +/Gallery picker, prompt type+verify, send+verify.
     * Pehle zero-permission branch model ko instructions de kar
     * chhod deta tha, wahi atakne ki wajah thi.
     */
    /**
     * Attach menu se exact Photos/Gallery select + picker se exact
     * photo. Camera option kabhi tap nahi hota. Menu pehle se khula
     * ho to seedha Photos, warna "+" phir menu ka wait phir Photos.
     */
    /** Composer mein attachment thumbnail asal mein dikha? */
    private fun attachmentPreviewNow(): Boolean {
        val snap = runCatching { captureSnapshotFresh() }
            .getOrDefault(emptyList())
        val labels = snap.flatMap { el ->
            val vid = el.node.nodeInfo.viewIdResourceName.orEmpty()
            if (vid.isBlank()) listOf(el.label)
            else listOf(el.label, vid)
        }
        return GeminiLiveProtocol.hasAttachmentIndicator(labels)
    }

    private fun waitAttachmentPreview(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (attachmentPreviewNow()) return true
            sleepCancellable(450)
        }
        return attachmentPreviewNow()
    }

    /**
     * Gemini Android attach ka asal tareeqa: composer "+" ->
     * Gallery/Photos (Android Photo Picker) -> sab se naya exact
     * photo -> thumbnail preview verify. Image PASTE nahi hoti,
     * clipboard route yahan hai hi nahi. Camera option kabhi nahi.
     * Return true SIRF jab preview verify ho jaye. Pehle ye
     * function Photos tap par hi true de deta tha, preview check
     * hue baghair prompt send ho jata tha.
     */
    private fun selectPhotosAndUpload(fileName: String): Boolean {
        fun labelsNow(): Pair<List<SnapshotElement>, List<String>> {
            val snap = runCatching { captureSnapshotFresh() }
                .getOrDefault(emptyList())
            return snap to snap.map { it.label }
        }
        var (snap, labels) = labelsNow()
        if (!GeminiLiveProtocol.isAttachMenuOnScreen(labels) &&
            GeminiLiveProtocol.pickAttachSourceIndex(labels) < 0
        ) {
            // "+" button label aksar khali/icon hota hai: label
            // variants, phir composer ke left wala chhota button.
            var opened = tapLabelExact("+") ||
                tapLabelExact("Add image") ||
                tapLabelExact("Upload image") ||
                tapLabelExact("Attach") ||
                tapLabelExact("Add attachment") ||
                tapLabelExact("Attach file")
            if (!opened) {
                val plus = snap.filter { el ->
                    val r = el.intRect()
                    val vid = (el.node.nodeInfo.viewIdResourceName
                        ?: "").lowercase()
                    el.node.nodeInfo.isClickable &&
                        !el.node.nodeInfo.isEditable &&
                        r.left < screenW / 4 &&
                        r.top > screenH * 2 / 3 &&
                        (r.right - r.left) in 40..220 &&
                        (r.bottom - r.top) in 40..220 &&
                        (vid.contains("attach") || vid.contains("add") ||
                            vid.contains("plus") || el.label.isBlank() ||
                            el.label == "+")
                }.maxByOrNull { it.intRect().top }
                if (plus != null) {
                    GeminiLiveLog.log(
                        "Attach + button index ${plus.index} " +
                            "'${plus.label}' tap",
                    )
                    opened = !GeminiLiveProtocol.isToolFailureOrBlock(
                        tapElement(plus.index, false, "attach +"),
                    )
                }
            }
            val deadline = System.currentTimeMillis() + 4000
            while (System.currentTimeMillis() < deadline) {
                sleepCancellable(400)
                val r = labelsNow(); snap = r.first; labels = r.second
                if (GeminiLiveProtocol.isAttachMenuOnScreen(labels) ||
                    GeminiLiveProtocol.pickAttachSourceIndex(labels) >= 0
                ) break
            }
            GeminiLiveLog.log("Attach menu khula=$opened labels=" +
                labels.filter { it.isNotBlank() }.take(12))
        }
        val idx = GeminiLiveProtocol.pickAttachSourceIndex(labels)
        if (idx < 0) {
            GeminiLiveLog.log(
                "Attach menu: Photos/Gallery nahi mila, Camera " +
                    "nahi dabayenge. labels=" +
                    labels.filter { it.isNotBlank() }.take(12),
            )
            return false
        }
        GeminiLiveLog.log(
            "Attach menu: exact '${labels[idx]}' select, Camera band",
        )
        tapElement(snap[idx].index, false, labels[idx])
        sleepCancellable(1200)
        val up = uploadFile(fileName.ifBlank { "photo" })
        GeminiLiveLog.log("Attach picker upload: $up")
        if (GeminiLiveProtocol.isToolFailureOrBlock(up) ||
            up.startsWith("FILE NAHI MILI") ||
            up.startsWith("FILE SELECT FAIL")
        ) {
            return false
        }
        sleepCancellable(800)
        // Picker mein Add/Done confirm ho to wahi, Camera kabhi nahi.
        val (snap2, labels2) = labelsNow()
        val confirmIdx = labels2.indexOfFirst {
            it.trim().lowercase() in setOf("add", "done", "select", "open")
        }
        if (confirmIdx >= 0 &&
            GeminiLiveProtocol.pickAttachSourceIndex(labels2) < 0 &&
            !attachmentPreviewNow()
        ) {
            tapElement(snap2[confirmIdx].index, false, labels2[confirmIdx])
            sleepCancellable(800)
        }
        val preview = waitAttachmentPreview(6000)
        GeminiLiveLog.log(
            "Attach preview verify=$preview (upload=$up)",
        )
        return preview
    }

    private fun finishGeminiAttach(promptText: String, fileName: String): String {
        // Preview pehle: ACTION_SEND se attach hua ho to thumbnail
        // dikhega. Na dikhe to +/Gallery picker deterministic.
        // Paste route nahi hai: Gemini Android image paste nahi
        // karta, attach karni padti hai.
        var attached = waitAttachmentPreview(6000)
        if (!attached) {
            attached = selectPhotosAndUpload(fileName)
        }
        if (!attached) {
            return "ATTACH FAIL: Gemini mein photo preview nahi aya, " +
                "prompt/send nahi kiya. Fresh screen dekho, dobara " +
                "photo mat lo, attach_exact_image('gemini') ek dafa phir."
        }
        val prompt = promptText.ifBlank {
            GeminiLiveProtocol.geminiEditPromptFor(
                taskInstruction.ifBlank { lastUserInstruction }, "",
            )
        }
        var typed = typeText(prompt, false, true)
        sleepCancellable(600)
        var promptVisible = allElementTexts().any {
            it.contains(prompt.take(24), ignoreCase = true)
        }
        if (!promptVisible) {
            // Prompt TEXT paste jaiz hai, image paste nahi.
            runCatching {
                val cm = getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("prompt", prompt))
            }
            pasteIntoField(prompt)
            sleepCancellable(600)
            typed += " +paste-fallback"
            promptVisible = allElementTexts().any {
                it.contains(prompt.take(24), ignoreCase = true)
            }
        }
        // Send se pehle dono dobara verify: preview + prompt.
        attached = attachmentPreviewNow()
        if (!GeminiLiveProtocol.attachSendAllowed(
                attached, promptVisible,
            )
        ) {
            GeminiLiveLog.log(
                "Gemini finish: send ROKA attached=$attached " +
                    "promptVisible=$promptVisible",
            )
            return "SEND ROKA: attachment preview=$attached, " +
                "prompt verify=$promptVisible. Photo ke baghair " +
                "prompt send nahi hoga. attach_exact_image('gemini') " +
                "dobara, photo dobara mat lo."
        }
        val sent = tapSend()
        sleepCancellable(900)
        val stillThere = allElementTexts().any {
            it.contains(prompt.take(24), ignoreCase = true)
        }
        val sent2 = if (stillThere &&
            GeminiLiveProtocol.attachSendAllowed(
                attachmentPreviewNow(), true,
            )
        ) tapSend() else ""
        GeminiLiveLog.log(
            "Gemini finish: attached=$attached typed=$typed " +
                "send=$sent retry=$sent2 stillThere=$stillThere",
        )
        // Edit bhej diya: ab generated pending hai. Original id band
        // kar do taake share par wahi purani photo na chali jaye.
        originalImageId = capturedImage?.id
        geminiEditSentAtMs = System.currentTimeMillis()
        generatedImage = null
        generatedImageAtMs = 0L
        GeminiLiveLog.log(
            "Gemini edit pending: originalId=$originalImageId, " +
                "generated download verify hue baghair share band",
        )
        return "GEMINI ATTACH+PROMPT+SEND HO GAYA: preview verify, " +
            "prompt type/paste verify, send=$sent" +
            (if (sent2.isNotBlank()) " retry=$sent2" else "") +
            ". Result ka wait karo, download_current_image se verify karo."
    }


    /**
     * Generated image pehle Gemini se download+verify, phir share.
     * Pehle model seedha share_latest_image call kar deta tha aur
     * code original captured photo bhej deta tha, download hota hi
     * nahi tha. Ab ye chain code khud chalata hai: Gemini samne
     * lao, generation ka wait, download button, nayi MediaStore id
     * original se alag verify. Fail ho to share band, original
     * kabhi nahi jayegi.
     */
    private fun ensureGeneratedDownloaded(): String? {
        generatedImage?.takeIf { it.id != originalImageId }?.let {
            return null
        }
        // User/model pehle hi download kar chuka ho: edit bhejne ke
        // baad ki sab se nayi asal image, original se alag, wahi
        // generated hai.
        if (geminiEditSentAtMs > 0) {
            val newest = GeminiLiveProtocol.newestRealImageRecord(
                latestImageRecords(),
            )
            if (newest != null && newest.id != originalImageId &&
                newest.dateAddedSec * 1000L >= geminiEditSentAtMs - 5000
            ) {
                generatedImage = newest
                generatedImageAtMs = System.currentTimeMillis()
                GeminiLiveLog.log(
                    "Generated pehle se downloaded mili: ${newest.name} " +
                        "id=${newest.id}",
                )
                return null
            }
        }
        val pkgNow = currentPackage()?.lowercase().orEmpty()
        if (!pkgNow.contains("bard") &&
            !pkgNow.contains("googlequicksearchbox") &&
            !pkgNow.contains("chatgpt")
        ) {
            GeminiLiveLog.log(
                "Generated download: Gemini samne nahi ($pkgNow), khol raha hun",
            )
            openApp("Gemini")
            sleepCancellable(1500)
        }
        cursor?.setProcessingText("Image downloading...")
        val deadline = System.currentTimeMillis() + 45_000
        var lastResult = ""
        while (System.currentTimeMillis() < deadline && !isTaskCancelled()) {
            lastActivityMs = System.currentTimeMillis()
            lastResult = downloadCurrentImage()
            if (generatedImage != null &&
                generatedImage!!.id != originalImageId
            ) {
                GeminiLiveLog.log(
                    "Generated download chain OK: id=${generatedImage!!.id}",
                )
                return null
            }
            // Generation chal rahi ho sakti hai: wait karke dobara
            // download button dekho, original share kabhi nahi.
            sleepCancellable(2500)
        }
        GeminiLiveLog.log(
            "Generated download chain fail: $lastResult",
        )
        return "GENERATED IMAGE DOWNLOAD NAHI HUI, SHARE ROKA: " +
            "original photo generated ki jagah nahi bhejni. Gemini " +
            "mein image ban jaye to download button dabao, phir " +
            "share_latest_image dobara. Last: $lastResult"
    }

    /**
     * WhatsApp share preview par send code khud dabata hai jab exact
     * number jid se chat khuli ho (jid hi recipient proof hai, screen
     * par number dikhna zaroori nahi). Number na ho to "Message
     * yourself" self-chat chunta hai. Ek hi tap, dobara nahi.
     */
    private fun finishWhatsAppShare(exactNumber: String): String {
        if (exactNumber.isBlank()) {
            val deadline = System.currentTimeMillis() + 6000
            var picked = false
            while (System.currentTimeMillis() < deadline && !picked) {
                val snap = runCatching { captureSnapshotFresh() }
                    .getOrDefault(emptyList())
                val self = snap.firstOrNull { el ->
                    val l = el.label.trim().lowercase()
                    l.contains("message yourself") || l.endsWith("(you)")
                }
                if (self != null) {
                    GeminiLiveLog.log(
                        "WhatsApp self-chat select: '${self.label}'",
                    )
                    performTap(self, false, "WhatsApp self chat")
                    picked = true
                    sleepCancellable(1200)
                } else {
                    sleepCancellable(500)
                }
            }
            if (!picked) {
                return "WHATSAPP PREVIEW KHULA: exact number nahi mila " +
                    "aur self-chat bhi nahi dikhi, random contact ko " +
                    "send nahi kiya. Sahi chat khud chuno phir tap_send."
            }
        }
        val deadline = System.currentTimeMillis() + 8000
        while (System.currentTimeMillis() < deadline && !isTaskCancelled()) {
            val snap = runCatching { captureSnapshotFresh() }
                .getOrDefault(emptyList())
            val pick = GeminiLiveProtocol.pickSendCandidate(
                snap.map {
                    GeminiLiveProtocol.SendCandidate(
                        index = it.index,
                        label = it.label,
                        viewId = it.node.nodeInfo.viewIdResourceName,
                        rect = it.intRect(),
                        clickable = it.node.nodeInfo.isClickable,
                        editable = it.node.nodeInfo.isEditable,
                    )
                },
                null,
            )
            if (pick != null) {
                val el = snap.first { it.index == pick.index }
                val before = screenHash()
                val rect = effectiveRect(el)
                cursor?.moveToAndPulse(rect.centerX(), rect.centerY())
                var ok = runCatching {
                    el.node.nodeInfo.performAction(
                        AccessibilityNodeInfo.ACTION_CLICK,
                    )
                }.getOrDefault(false)
                if (!ok) {
                    ok = dispatchGestureAwait(
                        rect.centerX(), rect.centerY(),
                        rect.centerX(), rect.centerY(),
                        GeminiLiveProtocol.TAP_DURATION_MS,
                    )
                }
                val changed = waitForScreenChange(before, 1500)
                GeminiLiveLog.log(
                    "WhatsApp generated send: ok=$ok changed=$changed " +
                        "number=...${exactNumber.takeLast(4)}",
                )
                return if (ok && changed) {
                    "GENERATED IMAGE WHATSAPP PAR BHEJ DI (exact file " +
                        "id=${generatedImage?.id}, send verify screen " +
                        "badli). Done bolo."
                } else if (ok) {
                    "WhatsApp send tap ho gaya, screen verify karo, " +
                        "dobara tap mat karo."
                } else {
                    "WhatsApp send tap fail, preview screen par hai, " +
                        "tap_send ek dafa try karo."
                }
            }
            sleepCancellable(500)
        }
        return "WHATSAPP PREVIEW KHULA lekin send button nahi mila, " +
            "fresh screen dekh kar tap_send karo, dobara share mat karo."
    }

    private fun shareLatestImage(
        app: String = "", to: String = "", text: String = "",
        exactPhotoOnly: Boolean = false,
    ): String {
        val isAiApp = app.lowercase().let {
            it.contains("gemini") || it.contains("chatgpt") ||
                it.contains("bard")
        }
        val promptText = if (isAiApp) {
            GeminiLiveProtocol.geminiEditPromptFor(
                taskInstruction.ifBlank { lastUserInstruction }, text,
            )
        } else text
        // Generated share deterministic: Gemini edit pending ho ya
        // user generated mange, pehle download+verify, phir wahi
        // file. Original captured photo is raste se kabhi nahi.
        val instrAll = taskInstruction.ifBlank { lastUserInstruction }
        // Attach ek dafa identity: wahi photo Gemini bhej chuki ho
        // to dobara attach/photo nahi, generated download/share agla.
        if (isAiApp && geminiEditSentAtMs > 0 &&
            System.currentTimeMillis() - geminiEditSentAtMs < 1_800_000L &&
            originalImageId != null &&
            capturedImage?.id == originalImageId &&
            !instrAll.lowercase().let {
                it.contains("dobara") || it.contains("again") ||
                    it.contains("nayi photo")
            }
        ) {
            GeminiLiveLog.log(
                "Attach identity loop breaker: photo id=" +
                    "$originalImageId pehle Gemini ja chuki",
            )
            return "ATTACH HO CHUKA HAI: wahi photo Gemini bhej di " +
                "thi, dobara attach/photo mat lo. Result ban jaye " +
                "to download_current_image ya share_latest_image se " +
                "generated bhejo."
        }
        val wantsGenerated = !isAiApp && !exactPhotoOnly &&
            GeminiLiveProtocol.wantsGeneratedImage(instrAll, text)
        val editPending = !isAiApp && !exactPhotoOnly &&
            geminiEditSentAtMs > 0 &&
            System.currentTimeMillis() - geminiEditSentAtMs < 1_800_000L &&
            (instrAll.lowercase().let {
                it.contains("whatsapp") || it.contains("bhej") ||
                    it.contains("send") || it.contains("share") ||
                    it.contains("download")
            })
        var forcedGenerated: Pair<Uri, String>? = null
        if (wantsGenerated || editPending) {
            ensureGeneratedDownloaded()?.let { return it }
            val gen = generatedImage
            if (gen == null || gen.id == originalImageId) {
                return "SHARE ROKA: generated image verify nahi hui, " +
                    "original photo nahi bhejni."
            }
            forcedGenerated = android.content.ContentUris
                .withAppendedId(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, gen.id,
                ) to gen.name
            GeminiLiveLog.log(
                "Share generated exact: ${gen.name} id=${gen.id} " +
                    "originalId=$originalImageId app=$app",
            )
        }
        // attach_exact_image: asal captured photo hi jayegi,
        // baad ki downloaded file/screenshot uski jagah nahi.
        val useDownloaded = !exactPhotoOnly &&
            downloadedFileUri != null &&
            downloadedFileAtMs >= capturedImageAtMs &&
            runCatching {
                contentResolver.query(
                    downloadedFileUri!!, arrayOf(MediaStore.MediaColumns._ID),
                    null, null, null,
                )?.use { it.moveToFirst() } ?: false
            }.getOrDefault(false)
        val pkg = GeminiLiveProtocol.shareTargetPackage(app)
        val pkgCandidates = when (pkg) {
            "com.google.android.apps.bard" ->
                listOf("com.google.android.apps.bard", "com.google.android.googlequicksearchbox")
            null -> emptyList()
            else -> listOf(pkg)
        }
        val uri: Uri
        val name: String
        val mime: String
        if (forcedGenerated != null) {
            uri = forcedGenerated.first
            name = forcedGenerated.second
            mime = "image/*"
        } else if (useDownloaded) {
            uri = downloadedFileUri!!
            name = downloadedFileName
            mime = downloadedFileMime
        } else {
            val pair = latestImageUri()
            if (pair == null) {
                val aiOrPhotoAttach = exactPhotoOnly ||
                    pkg in setOf(
                        "com.google.android.apps.bard",
                        "com.openai.chatgpt",
                    )
                if (aiOrPhotoAttach) {
                    exactAttachAttemptedAtMs = System.currentTimeMillis()
                    val launchPkg = pkgCandidates.firstOrNull { cand ->
                        packageManager.getLaunchIntentForPackage(cand) != null
                    }
                    val launchIntent = launchPkg?.let {
                        packageManager.getLaunchIntentForPackage(it)
                    }
                    if (launchPkg != null && launchIntent != null) {
                        launchIntent.addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED,
                        )
                        startActivity(launchIntent)
                        expectedPackage = launchPkg
                        sleepCancellable(750)
                        GeminiLiveLog.log(
                            "Tool attach/share zero-perm picker mode: launched $launchPkg for $app",
                        )
                        sleepCancellable(1200)
                        return finishGeminiAttach(promptText, "photo")
                    } else if (pkg == "com.google.android.apps.bard") {
                        val webRes = openUrl("https://gemini.google.com/app")
                        GeminiLiveLog.log(
                            "Tool attach/share zero-perm web Gemini fallback ($webRes)",
                        )
                        sleepCancellable(2000)
                        return finishGeminiAttach(promptText, "photo")
                    }
                }
                return "SHARE FAIL: app ke paas files/photos ki permission nahi hai. " +
                    "Target app khol kar '+' / Gallery (System Photo Picker) se " +
                    "photo chuno."
            }
            uri = pair.first
            name = pair.second
            mime = "image/*"
        }
        if (exactPhotoOnly || !useDownloaded) {
            exactAttachAttemptedAtMs = System.currentTimeMillis()
            // Image clipboard mein nahi: Gemini paste nahi karta,
            // attach +/Gallery picker ya ACTION_SEND se hota hai.
        }
        return try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri("FreePilot file", uri)
                if (promptText.isNotBlank()) putExtra(Intent.EXTRA_TEXT, promptText)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val resolvedPkg = pkgCandidates.firstOrNull { cand ->
                val probe = Intent(send).setPackage(cand)
                packageManager.resolveActivity(probe, 0) != null ||
                    packageManager.getLaunchIntentForPackage(cand) != null
            }
            if (resolvedPkg != null) {
                send.setPackage(resolvedPkg)
                runCatching {
                    grantUriPermission(
                        resolvedPkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
                // WhatsApp exact number (incl. WhatsApp Business): jid se seedha usi chat mein.
                var whatsappNumber = ""
                if (resolvedPkg == "com.whatsapp" || resolvedPkg == "com.whatsapp.w4b") {
                    val number = to.ifBlank {
                        GeminiLiveProtocol.extractPhoneDigits(
                            taskInstruction,
                        ).firstOrNull() ?: ""
                    }
                    whatsappNumber = number
                    GeminiLiveProtocol.whatsappJid(number)?.let { jid ->
                        send.putExtra("jid", jid)
                        GeminiLiveLog.log(
                            "Share direct WhatsApp exact jid number=" +
                                number.takeLast(4).padStart(
                                    number.length, '*',
                                ),
                        )
                    }
                }
                if (resolvedPkg == "com.google.android.gm" &&
                    to.contains("@")
                ) {
                    send.putExtra(Intent.EXTRA_EMAIL, arrayOf(to.trim()))
                }
                startActivity(
                    send.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                expectedPackage = resolvedPkg
                sleepCancellable(750)
                val afterSnap = runCatching { captureSnapshot() }.getOrDefault(emptyList())
                val afterPreviewLabels = afterSnap.flatMap { el ->
                    val vid = el.node.nodeInfo.viewIdResourceName.orEmpty()
                    if (vid.isBlank()) listOf(el.label) else listOf(el.label, vid)
                }
                val attachedVisible =
                    GeminiLiveProtocol.hasAttachmentIndicator(afterPreviewLabels)
                GeminiLiveLog.log(
                    "Tool share/attach direct: app=$app pkg=$resolvedPkg " +
                        "file=$name to=${to.take(24)} previewVisible=$attachedVisible",
                )
                // Generated WhatsApp: preview par send bhi code khud,
                // model ke tap_send bharosay nahi (wahi original bhej
                // deta tha / atak jata tha).
                if (forcedGenerated != null &&
                    (resolvedPkg == "com.whatsapp" ||
                        resolvedPkg == "com.whatsapp.w4b")
                ) {
                    return finishWhatsAppShare(whatsappNumber)
                }
                if (attachedVisible ||
                    (resolvedPkg != "com.google.android.apps.bard" &&
                        resolvedPkg != "com.google.android.googlequicksearchbox" &&
                        resolvedPkg != "com.openai.chatgpt")
                ) {
                    if (isAiApp && promptText.isNotBlank()) {
                        return finishGeminiAttach(promptText, name)
                    }
                    "EXACT FILE $app MEIN ATTACH HO GAYI (file: $name" +
                        (if (to.isNotBlank()) ", to: $to" else "") +
                        (if (promptText.isNotBlank()) {
                            ", prompt/caption sath hai"
                        } else {
                            ""
                        }) +
                        "). Screen par file attach dikhna verify karo, " +
                        "recipient wahi hai jo user ne bola tha, phir " +
                        "tap_send karo. Sirf prompt paste mat karo, image " +
                        "attach lazmi hai. Result/download aye to " +
                        "download_current_image ya wait_for_download se " +
                        "verify karo, link share mat karo."
                } else if (isAiApp && promptText.isNotBlank()) {
                    finishGeminiAttach(promptText, name)
                } else {
                    "ATTACH preview verify nahi hua file=$name, fresh screen dekho."
                }
            } else if (pkg == "com.google.android.apps.bard") {
                val webRes = openUrl("https://gemini.google.com/app")
                GeminiLiveLog.log(
                    "Tool attach_exact_image: Gemini app nahi mili, web khol diya ($webRes)",
                )
                sleepCancellable(2000)
                finishGeminiAttach(promptText, name)
            } else {
                startActivity(
                    Intent.createChooser(send, "Image share karo")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                GeminiLiveLog.log(
                    "Tool share_latest_image: sheet khuli, file=$name",
                )
                "IMAGE SHARE SHEET KHUL GAYI (exact file: $name, link " +
                    "nahi, koi aur photo nahi). Ab sahi app/contact " +
                    "chuno jo user ne kaha tha, phir send tap karo. " +
                    "Gallery se dobara photo select mat karo."
            }
        } catch (e: Exception) {
            "share fail: ${GeminiLiveProtocol.errorText(e)}"
        }
    }

    private fun splitScreen(): String {
        val ok = GestureController.performGlobalAction(
            AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN,
        )
        GeminiLiveLog.log("Tool split_screen: ok=$ok")
        return if (ok) {
            "SPLIT SCREEN on ho gaya. Ab dusri app chuno jo sath chalani hai, " +
                "phir dono mein bari bari kaam karo."
        } else {
            "SPLIT SCREEN nahi hua (is app/device par support nahi). " +
                "Sequential tareeqa use karo: ek app ka kaam poora karke dusri kholo."
        }
    }

    private fun calculate(expression: String): String {
        val value = GeminiLiveProtocol.calculateExpression(expression)
            ?: return "hisaab samajh nahi aya: '$expression'. " +
                "Expression numbers aur + - * / ke sath dobara bhejo."
        val result = GeminiLiveProtocol.formatCalcResult(value)
        GeminiLiveLog.log("Tool calculate: $expression = $result")
        return "HISAAB: $expression = $result. User ko jawab bol kar bata do."
    }

    private fun adjustCursorSize(direction: String): String {
        cursorScale = GeminiLiveProtocol.cursorScaleFor(direction, cursorScale)
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putFloat(KEY_CURSOR_SCALE, cursorScale).apply()
        cursor?.setCursorScale(cursorScale)
        GeminiLiveLog.log("Tool adjust_cursor_size: scale=$cursorScale")
        return "cursor size scale $cursorScale ho gaya"
    }

    private fun drawText(args: JSONObject): String {
        val text = args.optString("text")
        if (text.isBlank()) return "draw fail: text khali hai"
        val x = args.optInt("x", 500).coerceIn(0, 1000)
        val y = args.optInt("y", 300).coerceIn(0, 1000)
        val size = args.optInt("size", 30).coerceIn(18, 64)
        val style = args.optString("style", "plain").lowercase()
        val font = args.optString("font", "bold").lowercase()
        val rotation = args.optDouble("rotation", 0.0).toFloat()
            .coerceIn(-180f, 180f)
        val orientation = runCatching {
            @Suppress("DEPRECATION")
            (getSystemService(WINDOW_SERVICE) as WindowManager)
                .defaultDisplay.rotation
        }.getOrDefault(0)
        drawing?.add(
            DrawingOverlay.Item.Text(
                text, x, y, size,
                DrawingOverlay.parseColor(args.optString("color")),
                style, font, rotation,
                args.optString("animation", "none").lowercase(),
            ),
        )
        // Draw verify: window laga + item count, taake "likh diya"
        // jhoota na ho. Window async banta hai, thoda wait karke check.
        var shown = false
        val deadline = System.currentTimeMillis() + 600
        while (System.currentTimeMillis() < deadline) {
            if (drawing?.windowShown == true) { shown = true; break }
            Thread.sleep(30)
        }
        val count = drawing?.count() ?: 0
        GeminiLiveLog.log(
            "Tool draw_text: '$text' @($x,$y) size=$size style=$style " +
                "font=$font rotation=$rotation displayRotation=$orientation " +
                "windowShown=$shown items=$count",
        )
        return if (shown && count > 0) {
            "screen par '$text' likh diya ($x,$y par, style=$style, " +
                "verify windowShown=true items=$count). User ko bata do."
        } else {
            "DRAW VERIFY FAIL: '$text' overlay window nahi laga " +
                "(windowShown=$shown items=$count). Overlay permission " +
                "check karo, dobara draw_text try karo."
        }
    }

    /** Screen ke saare text labels (non-clickable title samait). */
    private fun allScreenLabels(): List<String> {
        val roots = MobilerunAccessibilityService.getInstance()
            ?.getVisibleElements() ?: return emptyList()
        val out = mutableListOf<String>()
        val visited = Collections.newSetFromMap(
            IdentityHashMap<ElementNode, Boolean>(),
        )
        fun collect(node: ElementNode) {
            if (!visited.add(node)) return
            try {
                val label = elementLabel(node).trim()
                if (label.isNotEmpty()) out.add(label)
                node.children.forEach { collect(it) }
            } finally {
                visited.remove(node)
            }
        }
        roots.forEach { collect(it) }
        return out
    }

    /**
     * Player speed: controls 2-3s mein gayab, reveal+gear atomic.
     * Speed sheet khul jaye (chips 0.25x..8.0x) to BACK KABHI NAHI:
     * exact chip tap lazmi, slider se pehle chip, title "2.00x"
     * verify, phir sheet band. Purana bug: speed row tap ke baad
     * poll purane menu ko hi ready samajhta, chip na milne par
     * back daba kar sheet band kar deta tha, 2x hota hi nahi tha.
     */
    private fun playerSpeed(value: String): String {
        val targetLabel = GeminiLiveProtocol.formatSpeedValue(value)
        if (GeminiLiveProtocol.speedValueNumber(value) == null) {
            return "PLAYER SPEED value samajh nahi ayi: '$value'. " +
                "2 ya 1.5 jaisi value bhejo, done mat bolo."
        }

        fun sheetOpen(snap: List<SnapshotElement>): Boolean =
            GeminiLiveProtocol.speedSheetPresent(summaries(snap))

        /** Sheet band karo sirf verify ke baad. */
        fun closeSheetVerified(): Boolean {
            repeat(2) {
                if (!sheetOpen(captureSnapshot())) return true
                runCatching {
                    GestureController.performGlobalAction(
                        AccessibilityService.GLOBAL_ACTION_BACK,
                    )
                }
                Thread.sleep(450)
            }
            return !sheetOpen(captureSnapshot())
        }

        /**
         * Sheet khula hai: exact chip tap + title verify. Chip
         * maujood ho to back kabhi nahi, retry bhi chip par hi.
         * Returns result string, ya null agar sheet hi nahi.
         */
        fun handleSpeedSheet(): String? {
            var snap = captureSnapshot()
            if (!sheetOpen(snap)) return null
            repeat(4) { chipAttempt ->
                snap = captureSnapshot()
                if (!sheetOpen(snap)) return null
                val chipSum = GeminiLiveProtocol.pickSpeedChip(
                    summaries(snap), value, screenW, screenH,
                )
                if (chipSum == null) {
                    // Sheet hai lekin exact chip snapshot mein nahi
                    // (animation/cap): wait karo, back kabhi nahi.
                    GeminiLiveLog.log(
                        "Player speed sheet khula, exact chip " +
                            "'$targetLabel' abhi nahi mila, wait " +
                            "${chipAttempt + 1}/4 labels=" +
                            snap.filter {
                                GeminiLiveProtocol
                                    .isExactSpeedChipLabel(it.label)
                            }.joinToString { it.label },
                    )
                    Thread.sleep(500)
                    return@repeat
                }
                val chip = snap.firstOrNull { it.index == chipSum.index }
                    ?: return@repeat
                val r = effectiveRect(chip)
                cursor?.moveToAndPulse(r.centerX(), r.centerY())
                val semantic = chip.node.nodeInfo.isClickable &&
                    runCatching {
                        chip.node.nodeInfo.performAction(
                            AccessibilityNodeInfo.ACTION_CLICK,
                        )
                    }.getOrDefault(false)
                if (!semantic) {
                    gestureTapAt(
                        r.centerX(), r.centerY(), "Speed chip $value",
                    )
                }
                GeminiLiveLog.log(
                    "Player speed chip tap: label='${chip.label}' " +
                        "index=${chip.index} semantic=$semantic " +
                        "attempt=${chipAttempt + 1}",
                )
                // Title "2.00x" verify, sheet khula rehte hue.
                val deadline = System.currentTimeMillis() + 1400
                var verified = false
                while (System.currentTimeMillis() < deadline) {
                    if (GeminiLiveProtocol.currentSpeedMatches(
                            allScreenLabels(), value,
                        )
                    ) { verified = true; break }
                    Thread.sleep(160)
                }
                GeminiLiveLog.log(
                    "Player speed VERIFY: target=$targetLabel " +
                        "verified=$verified attempt=${chipAttempt + 1}",
                )
                if (verified) {
                    val closed = closeSheetVerified()
                    return "VIDEO SPEED $targetLabel set ho gayi " +
                        "(exact chip '${chip.label}' tap, title " +
                        "$targetLabel verify=true, sheet band=$closed). " +
                        "Done bolo, controls dobara mat chhedo."
                }
                // Verify nahi: fresh snapshot se wahi chip dobara,
                // back kabhi nahi jab sheet/chip maujood hai.
                Thread.sleep(350)
            }
            return "PLAYER SPEED SHEET KHULA HAI lekin $targetLabel " +
                "verify nahi hua. Sheet band mat karo, back mat " +
                "dabao; player_speed dobara call karo, done mat bolo."
        }

        /** Sheet khulne ka wait: purana speed-row menu ready nahi. */
        fun pollSpeedSheet(timeoutMs: Long): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (sheetOpen(captureSnapshot())) return true
                Thread.sleep(180)
            }
            return sheetOpen(captureSnapshot())
        }

        fun pollMenu(timeoutMs: Long): List<SnapshotElement> {
            val deadline = System.currentTimeMillis() + timeoutMs
            var snap = captureSnapshot()
            while (System.currentTimeMillis() < deadline) {
                val has = snap.any {
                    GeminiLiveProtocol.isSpeedRowLabel(it.label)
                } || sheetOpen(snap)
                if (has) return snap
                Thread.sleep(180)
                snap = captureSnapshot()
            }
            return snap
        }

        repeat(3) { attempt ->
            // Sheet pehle se khula (screenshot wala hal): seedha chip.
            handleSpeedSheet()?.let { return it }
            var snap = captureSnapshot()
            var gearSum = GeminiLiveProtocol.pickGearCandidate(
                summaries(snap), screenH,
            )
            if (gearSum == null) {
                // Reveal: video ke upar wale hisse tap, center
                // nahi (center play/pause toggle hai).
                gestureTapAt(
                    screenW / 2, (screenH * 0.16).toInt(),
                    "Player reveal",
                )
                Thread.sleep(300)
                handleSpeedSheet()?.let { return it }
                snap = captureSnapshot()
                gearSum = GeminiLiveProtocol.pickGearCandidate(
                    summaries(snap), screenH,
                )
            }
            val gear = gearSum?.let { g ->
                snap.firstOrNull { it.index == g.index }
            }
            if (gear != null) {
                val r = effectiveRect(gear)
                gestureTapAt(r.centerX(), r.centerY(), "Player gear")
            } else {
                gestureTapAt(
                    (screenW * 0.92).toInt(),
                    (screenH * 0.08).toInt(), "Player gear known",
                )
            }
            var menu = pollMenu(1600)
            handleSpeedSheet()?.let { return it }
            val speedRow = menu.firstOrNull {
                GeminiLiveProtocol.isSpeedRowLabel(it.label)
            }
            if (speedRow != null) {
                val r = effectiveRect(speedRow)
                gestureTapAt(
                    r.centerX(), r.centerY(), "Playback speed",
                )
                // Sheet animation ka asal wait: purana menu/speed
                // row ready nahi, chips aane tak ruko, back nahi.
                if (pollSpeedSheet(2200)) {
                    handleSpeedSheet()?.let { return it }
                }
                menu = captureSnapshot()
            }
            // Chip pehle, slider sirf jab chips hon hi na.
            handleSpeedSheet()?.let { return it }
            val slider = menu.firstOrNull {
                it.node.className.contains("SeekBar", ignoreCase = true) ||
                    it.node.nodeInfo.viewIdResourceName
                        ?.contains("speed", ignoreCase = true) == true
            }
            if (slider != null && !sheetOpen(menu)) {
                val r = effectiveRect(slider)
                val target = GeminiLiveProtocol
                    .speedValueNumber(value) ?: 2.0
                // YouTube slider 0.25x..8x log scale jaisa hai;
                // chip na ho tab hi ye rasta, verify lazmi.
                val frac = ((kotlin.math.ln(target / 0.25) /
                    kotlin.math.ln(8.0 / 0.25))).coerceIn(0.0, 1.0)
                val x = r.left + (r.width() * frac).toInt()
                gestureTapAt(x, r.centerY(), "Speed slider")
                Thread.sleep(600)
                val verified = GeminiLiveProtocol.currentSpeedMatches(
                    allScreenLabels(), value,
                )
                GeminiLiveLog.log(
                    "Player speed slider: value=$value " +
                        "verified=$verified attempt=${attempt + 1}",
                )
                if (verified) {
                    val closed = closeSheetVerified()
                    return "VIDEO SPEED $targetLabel slider se set " +
                        "ho gayi (title verify=true, sheet " +
                        "band=$closed). Done bolo."
                }
                handleSpeedSheet()?.let { return it }
            }
            GeminiLiveLog.log(
                "Player speed attempt ${attempt + 1}: gear/menu/" +
                    "sheet nahi mila labels=" +
                    captureSnapshot().take(14).joinToString {
                        it.label.take(24)
                    },
            )
            // Back sirf tab jab sheet khula NA ho.
            if (!sheetOpen(captureSnapshot())) {
                runCatching {
                    GestureController.performGlobalAction(
                        AccessibilityService.GLOBAL_ACTION_BACK,
                    )
                }
                Thread.sleep(400)
            } else {
                handleSpeedSheet()?.let { return it }
            }
        }
        return "PLAYER SPEED NAHI HUI: 3 dafa reveal+gear+menu try " +
            "kiya. ask_user se user ko batao ya screen dekh kar " +
            "gear khud tap karo, done mat bolo."
    }

    private fun drawCircle(args: JSONObject): String {
        val x = args.optInt("x", 500).coerceIn(0, 1000)
        val y = args.optInt("y", 500).coerceIn(0, 1000)
        val radius = args.optInt("radius", 120).coerceIn(20, 500)
        drawing?.add(
            DrawingOverlay.Item.Circle(
                x, y, radius, DrawingOverlay.parseColor(args.optString("color")),
            ),
        )
        GeminiLiveLog.log("Tool draw_circle: @($x,$y) r=$radius")
        return "screen par circle bana diya ($x,$y par)"
    }

    private fun drawArrowLine(args: JSONObject, arrow: Boolean): String {
        val x1 = args.optInt("from_x", 200).coerceIn(0, 1000)
        val y1 = args.optInt("from_y", 500).coerceIn(0, 1000)
        val x2 = args.optInt("to_x", 800).coerceIn(0, 1000)
        val y2 = args.optInt("to_y", 500).coerceIn(0, 1000)
        val color = DrawingOverlay.parseColor(args.optString("color"))
        drawing?.add(
            if (arrow) {
                DrawingOverlay.Item.Arrow(x1, y1, x2, y2, color)
            } else {
                DrawingOverlay.Item.Line(x1, y1, x2, y2, color)
            },
        )
        GeminiLiveLog.log(
            "Tool ${if (arrow) "draw_arrow" else "draw_line"}: ($x1,$y1)->($x2,$y2)",
        )
        return "screen par ${if (arrow) "arrow" else "line"} bana diya"
    }

    private fun saveAnnotatedScreenshot(): String {
        cursor?.setTemporarilyHidden(true)
        sleepCancellable(200)
        val bitmap = try {
            captureFrameBitmap()
        } finally {
            cursor?.setTemporarilyHidden(false)
        } ?: return "save fail: screen frame nahi mila"
        var insertedUri: Uri? = null
        return try {
            drawing?.renderOnto(bitmap)
            val name = "FreePilot_draw_" +
                java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
                    .format(java.util.Date()) + ".png"
            val values = android.content.ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                if (Build.VERSION.SDK_INT >= 29) {
                    put(
                        MediaStore.Images.Media.RELATIVE_PATH,
                        "Pictures/FreePilot",
                    )
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val uri = contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values,
            ) ?: throw IllegalStateException("MediaStore insert fail")
            insertedUri = uri
            val outStream = contentResolver.openOutputStream(uri)
                ?: throw IllegalStateException("MediaStore openOutputStream fail")
            outStream.use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    throw IllegalStateException("PNG compress fail")
                }
            }
            if (Build.VERSION.SDK_INT >= 29) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
            }
            insertedUri = null
            GeminiLiveLog.log("Tool save_annotated_screenshot: $name")
            "drawing ke sath screenshot save ho gaya: Pictures/FreePilot/$name"
        } catch (e: Exception) {
            insertedUri?.let { runCatching { contentResolver.delete(it, null, null) } }
            "save fail: ${GeminiLiveProtocol.errorText(e)}"
        } finally {
            bitmap.recycle()
        }
    }

    private fun detectFlipChanged(
        beforeSnap: List<SnapshotElement>,
        beforeHash: Int,
        beforeDHash: Long?,
        timeoutMs: Long,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(140)
            if (screenHash() != beforeHash || flipLabelChanged(beforeSnap)) return true
            if (beforeDHash != null) {
                val afterDHash = captureVisualDHash()
                if (afterDHash != null &&
                    java.lang.Long.bitCount(afterDHash xor beforeDHash) >= 6
                ) {
                    return true
                }
            }
        }
        return screenHash() != beforeHash || flipLabelChanged(beforeSnap)
    }

    private fun syncSessionCameraPkg(): String {
        val pkg = currentPackage().orEmpty()
        if (pkg != sessionCameraPkg) {
            sessionCameraPkg = pkg
            sessionCameraFacing = GeminiLiveProtocol.CameraFacing.UNKNOWN
        }
        return pkg
    }

    private fun takePhoto(): String {
        val taskKey = taskInstruction.ifBlank { lastUserInstruction }
        // Count per task epoch (resetTaskState), NOT per instruction
        // text: compound task ki dusri line append honay se text
        // badalta tha aur count reset ho kar 4 photo ho jati thin.
        photoTaskKey = taskKey
        val wanted = GeminiLiveProtocol.requestedPhotoCount(taskKey)
        GeminiLiveProtocol.shutterCooldownBlock(
            taskKey, photoCountThisTask, wanted,
            lastShutterAtMs, System.currentTimeMillis(),
        )?.let { block ->
            GeminiLiveLog.log("TakePhoto cooldown roka: $block")
            return block
        }
        if (photoCountThisTask >= wanted) {
            GeminiLiveLog.log(
                "TakePhoto repeat roka: is task mein " +
                    "$photoCountThisTask/$wanted photo ho chuki",
            )
            return "PHOTO HO CHUKI HAI: is task mein $wanted " +
                "photo le li gayi hai, dobara shutter mat dabao. " +
                "Agla step karo (attach/edit/send jo bola tha)."
        }
        syncSessionCameraPkg()
        var snapshot = captureSnapshot()
        val activeInstr = taskInstruction.ifBlank { lastUserInstruction }
        val preCamState = GeminiLiveProtocol.cameraState(summaries(snapshot))
        if (preCamState.facing != GeminiLiveProtocol.CameraFacing.UNKNOWN) {
            sessionCameraFacing = preCamState.facing
        }
        if (GeminiLiveProtocol.wantsFrontCamera(activeInstr)) {
            val needFlipToFront = preCamState.facing ==
                GeminiLiveProtocol.CameraFacing.BACK ||
                (preCamState.facing == GeminiLiveProtocol.CameraFacing.UNKNOWN &&
                    sessionCameraFacing != GeminiLiveProtocol.CameraFacing.FRONT)
            if (needFlipToFront) {
                GeminiLiveLog.log(
                    "TakePhoto selfie auto-flip: facing=${preCamState.facing} " +
                        "session=$sessionCameraFacing -> flipping to FRONT",
                )
                val flipMsg = flipCamera()
                if (flipMsg.contains("FLIP HO GAYA")) {
                    sleepCancellable(700)
                }
                snapshot = captureSnapshot()
            }
        }
        val pick = GeminiLiveProtocol.pickShutter(
            cameraCandidates(snapshot), screenW, screenH,
        )
        val beforeHash = screenHash()
        val beforeTs = latestImageTimestamp()
        val beforeId = latestImageRecords(1).firstOrNull()?.id
        var method = "fallback-coordinate"
        var tapped = false
        if (pick != null) {
            val element = snapshot.first { it.index == pick.index }
            val rect = effectiveRect(element)
            GeminiLiveLog.log(
                "Tool take_photo: shutter candidate index ${pick.index} " +
                    "'${pick.label}' viewId=${pick.viewId ?: "-"} bounds=${pick.rect}",
            )
            method = "gesture-element"
            // Attempt pehle count: gesture cancelled report ho lekin
            // touch lag gaya ho to retry dusri photo banata tha.
            photoCountThisTask++
            lastShutterAtMs = System.currentTimeMillis()
            lastPhotoTakenAtMs = lastShutterAtMs
            tapped = dispatchGestureAwait(
                rect.centerX(), rect.centerY(),
                rect.centerX(), rect.centerY(),
                GeminiLiveProtocol.CAMERA_TAP_DURATION_MS,
            )
            cursor?.moveToAndPulse(rect.centerX(), rect.centerY())
        } else {
            GeminiLiveLog.log("Tool take_photo: shutter candidate nahi mila")
        }
        var verified = pollPhotoVerified(beforeHash, beforeTs, 2200)
        if (!verified && !tapped) {
            // Sirf tab fallback jab pehla tap register hi nahi hua.
            val fx = screenW / 2
            val fy = (screenH * 0.885).toInt()
            GeminiLiveLog.log(
                "Tool take_photo: tap register nahi, fallback ($fx,$fy)",
            )
            method += "+fallback-coordinate"
            photoCountThisTask++
            lastShutterAtMs = System.currentTimeMillis()
            lastPhotoTakenAtMs = lastShutterAtMs
            tapped = dispatchGestureAwait(
                fx, fy, fx, fy,
                GeminiLiveProtocol.CAMERA_TAP_DURATION_MS,
            )
            cursor?.moveToAndPulse(fx, fy)
            verified = pollPhotoVerified(beforeHash, beforeTs, 2200)
        }
        // Exact nayi photo ki pehchan yaad karo taake send/share par
        // wahi file jaye, gallery se koi aur select na ho.
        var captured: GeminiLiveProtocol.ImageRecord? = null
        if (verified) {
            val mediaPerm = if (Build.VERSION.SDK_INT >= 33) {
                android.Manifest.permission.READ_MEDIA_IMAGES
            } else {
                android.Manifest.permission.READ_EXTERNAL_STORAGE
            }
            val hasMediaPerm = androidx.core.content.ContextCompat.checkSelfPermission(
                this, mediaPerm,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (hasMediaPerm) {
                val deadline = System.currentTimeMillis() + 2500
                while (System.currentTimeMillis() < deadline) {
                    captured = GeminiLiveProtocol.pickCapturedImage(
                        beforeId, latestImageRecords(),
                    )
                    if (captured != null) break
                    Thread.sleep(150)
                }
            } else {
                // Photos permission nahi mili: 2.5s MediaStore poll
                // se bach kar sirf 350ms shutter write settle do.
                // Attach phir +/Gallery picker se hoga.
                Thread.sleep(350)
                captured = GeminiLiveProtocol.pickCapturedImage(
                    beforeId, latestImageRecords(),
                )
            }
            captured?.let { rememberCapturedImage(it, "take_photo") }
        }
        GeminiLiveLog.log(
            "Tool take_photo: method=$method tapped=$tapped " +
                "verified=$verified file=${captured?.name ?: "-"} " +
                "id=${captured?.id ?: -1} lastPhotoMs=$lastPhotoTakenAtMs",
        )
        return if (verified) {
            "photo le li gayi (verified, method=$method" +
                (captured?.let {
                    ", exact file ${it.name} id=${it.id} yaad kar li hai; " +
                        "send/share karna ho to share_latest_image ya " +
                        "attach_exact_image use karo, gallery se koi aur " +
                        "photo select mat karo"
                } ?: ", zero-permission mode mein capture verified hai; edit/attach ke liye " +
                    "attach_exact_image('gemini') call karo ya '+'/Gallery (System Photo Picker) " +
                    "se sab se naya photo chuno") + ")"
        } else if (tapped) {
            "shutter tap kiya lekin capture verify nahi hua, " +
                "screen dekh kar batao photo hui ya nahi"
        } else {
            "photo fail: shutter tap register nahi hua"
        }
    }

    /** Flip ke baad front/back label badla? (preview hash ka proxy) */
    private fun flipLabelChanged(before: List<SnapshotElement>): Boolean {
        val beforeLabels = before.map { it.label.lowercase() }.toSet()
        val afterLabels = captureSnapshot()
            .map { it.label.lowercase() }.toSet()
        val flipWords = listOf(
            "front", "back", "selfie", "rear",
        )
        return flipWords.any { w ->
            beforeLabels.any { it.contains(w) } !=
                afterLabels.any { it.contains(w) }
        }
    }

    private fun flipCamera(): String {
        syncSessionCameraPkg()
        val snapshot = captureSnapshot()
        val activeInstr = taskInstruction.ifBlank { lastUserInstruction }
        val beforeState = GeminiLiveProtocol.cameraState(summaries(snapshot))
        if (beforeState.facing != GeminiLiveProtocol.CameraFacing.UNKNOWN) {
            sessionCameraFacing = beforeState.facing
        }
        GeminiLiveLog.log(
            "Tool flip_camera: pehle camera state=" +
                "${beforeState.facing} session=$sessionCameraFacing " +
                "(${beforeState.evidence})",
        )
        val wantSelfie = GeminiLiveProtocol.wantsFrontCamera(activeInstr)
        val alreadyFront = beforeState.facing == GeminiLiveProtocol.CameraFacing.FRONT ||
            (beforeState.facing == GeminiLiveProtocol.CameraFacing.UNKNOWN &&
                sessionCameraFacing == GeminiLiveProtocol.CameraFacing.FRONT)
        if (wantSelfie && alreadyFront) {
            return "CAMERA PEHLE SE FRONT (SELFIE) PAR HAI (flip ki zaroorat nahi). " +
                "Ab seedha take_photo karo."
        }
        val ranked = GeminiLiveProtocol.flipCandidatesRanked(
            cameraCandidates(snapshot), screenW, screenH,
        )
        val attempts = mutableListOf<String>()
        // Top candidates bari bari: node click ke baad visual dHash + label check,
        // double-flip kabhi nahi.
        for (pick in ranked.take(3)) {
            val element = snapshot.firstOrNull { it.index == pick.index }
                ?: continue
            val rect = effectiveRect(element)
            val beforeHash = screenHash()
            val beforeDHash = captureVisualDHash()
            cursor?.moveToAndPulse(rect.centerX(), rect.centerY())
            val nodeOk = runCatching {
                element.node.nodeInfo.performAction(
                    AccessibilityNodeInfo.ACTION_CLICK,
                )
            }.getOrDefault(false)
            var changed = if (nodeOk) {
                detectFlipChanged(snapshot, beforeHash, beforeDHash, 850)
            } else {
                false
            }
            attempts.add(
                "index${pick.index}'${pick.label}' node(ok=$nodeOk," +
                    "changed=$changed)",
            )
            GeminiLiveLog.log(
                "Tool flip_camera attempt: index ${pick.index} " +
                    "'${pick.label}' viewId=${pick.viewId ?: "-"} " +
                    "bounds=${pick.rect} method=node ok=$nodeOk changed=$changed",
            )
            // Only fall back to gesture tap when ACTION_CLICK returned false,
            // or when we actually measured beforeDHash and visual/UI did not change.
            // Never blindly double-tap if nodeOk succeeded and dHash was unavailable.
            if (!changed && (!nodeOk || beforeDHash != null)) {
                val tapped = gestureTapAt(
                    rect.centerX(), rect.centerY(), "Flip camera",
                    GeminiLiveProtocol.CAMERA_TAP_DURATION_MS,
                )
                changed = if (tapped) {
                    detectFlipChanged(snapshot, beforeHash, beforeDHash, 850) ||
                        nodeOk.not()
                } else {
                    false
                }
                attempts.add(
                    "index${pick.index} gesture(done=$tapped," +
                        "changed=$changed)",
                )
                GeminiLiveLog.log(
                    "Tool flip_camera attempt: index ${pick.index} " +
                        "method=gesture center=(${rect.centerX()}," +
                        "${rect.centerY()}) changed=$changed",
                )
            } else if (!changed && nodeOk && beforeDHash == null) {
                changed = true
                attempts.add("index${pick.index} node-trusted")
            }
            // Galat gallery/photo khul gaya to back karke sahi flip try.
            val nowPkg = currentPackage().orEmpty().lowercase()
            if (nowPkg.contains("gallery") || nowPkg.contains("photos") ||
                nowPkg.contains("photo")
            ) {
                GeminiLiveLog.log(
                    "Flip galat gallery khul gaya ($nowPkg), back karke " +
                        "sahi flip dhund raha hun",
                )
                GestureController.performGlobalAction(
                    AccessibilityService.GLOBAL_ACTION_BACK,
                )
                Thread.sleep(500)
                attempts.add("gallery-recovery-back")
                continue
            }
            if (changed) {
                val effectiveBefore = if (beforeState.facing !=
                    GeminiLiveProtocol.CameraFacing.UNKNOWN
                ) {
                    beforeState.facing
                } else {
                    sessionCameraFacing
                }
                var afterState = GeminiLiveProtocol.facingAfterFlip(
                    effectiveBefore,
                    summaries(captureSnapshot()),
                )
                if (afterState.facing == GeminiLiveProtocol.CameraFacing.UNKNOWN &&
                    wantSelfie &&
                    effectiveBefore == GeminiLiveProtocol.CameraFacing.UNKNOWN
                ) {
                    afterState = GeminiLiveProtocol.CameraState(
                        GeminiLiveProtocol.CameraFacing.FRONT,
                        "selfie flip verified visually/UI",
                    )
                }
                if (afterState.facing != GeminiLiveProtocol.CameraFacing.UNKNOWN) {
                    sessionCameraFacing = afterState.facing
                }
                GeminiLiveLog.log(
                    "Tool flip_camera: ab camera state=" +
                        "${afterState.facing} (${afterState.evidence})",
                )
                return "CAMERA FLIP HO GAYA (index ${pick.index} " +
                    "'${pick.label}', screen badal gayi). " +
                    "Pehle camera ${beforeState.facing} tha, " +
                    "AB CAMERA ${afterState.facing} HAI" +
                    if (afterState.facing ==
                        GeminiLiveProtocol.CameraFacing.FRONT
                    ) {
                        " (selfie/front). "
                    } else if (afterState.facing ==
                        GeminiLiveProtocol.CameraFacing.BACK
                    ) {
                        " (back/rear). "
                    } else {
                        " (pakka pata nahi, preview dekho: chehra " +
                            "dikhe to front, manzar dikhe to back). "
                    } +
                    "Ye state SIRF andar ki maloomat hai: user ko " +
                    "khud se mat batao konsa camera hai, sirf pooche " +
                    "tab batao. Selfie manga tha to FRONT verify " +
                    "karke hi aage ka kaam karo. Matluba camera yahi " +
                    "ho to flip dobara mat karo, agla step karo. " +
                    "Attempts: ${attempts.joinToString(" ")}"
            }
        }
        // Blind coordinate fallback HATA diya: kinare par gallery
        // thumbnail hota hai, andazay se tap karne par photo khul jati
        // thi (Zohaib report). Label/viewId wala flip na mile to model
        // frame dekh kar pehchan kar tap kare, gallery nahi.
        GeminiLiveLog.log(
            "Tool flip_camera: label wala flip candidate nahi mila, " +
                "blind corner tap nahi karunga (gallery risk)",
        )
        return "FLIP NAHI HUA: label/viewId wala flip button nahi mila. " +
            "Abhi camera state ${beforeState.facing} hai. " +
            "Frame mein do gol teer (circular arrows) wala flip/selfie " +
            "icon pehchano, shutter ke side par hota hai (gallery " +
            "thumbnail NAHI, wo photo preview hai, [GALLERY] tag wala " +
            "kabhi mat dabao) aur wahan tap(x,y) karo. " +
            "Kinare wale icon andazay se mat dabao. Camera mein hi raho. " +
            "Attempts: ${attempts.joinToString(" ")}.\n" +
            GeminiLiveProtocol.formatElements(
                summaries(snapshot), maxItems = 20,
                screenW = screenW, screenH = screenH,
            )
    }

    private fun showAnswerTool(text: String, title: String): String {
        if (text.isBlank()) return "jawab khali hai, pehle jawab banao"
        lastAnswerTitle = title.trim()
        lastAnswerText = text.trim()
        val shown = answerBox?.show(
            lastAnswerTitle, lastAnswerText,
            13,
        ) == true
        GeminiLiveLog.log(
            "Answer box dikhaya: shown=$shown title='$lastAnswerTitle' " +
                "chars=${lastAnswerText.length}",
        )
        if (!shown) return "ANSWER BOX DISPLAY NAHI HUA: overlay " +
            "permission check karo (canDrawOverlays=" +
            Settings.canDrawOverlays(this) + "), jawab bol kar bata do."
        return "jawab box mein dikha diya (verify shown=true). " +
            "User save/send/email bolay " +
            "to yehi jawab use karo, dobara mat poochho."
    }

    private fun saveAnswerTool(): String {
        if (lastAnswerText.isBlank()) {
            return "save karne ke liye koi jawab nahi hai, pehle " +
                "show_answer se jawab do"
        }
        val name = GeminiLiveProtocol.answerFileName(
            lastAnswerTitle, System.currentTimeMillis(),
        )
        val content = GeminiLiveProtocol.formatAnswer(
            lastAnswerTitle, lastAnswerText,
        )
        val dir = java.io.File(
            getExternalFilesDir(android.os.Environment.DIRECTORY_DOCUMENTS),
            "FreePilot",
        )
        val ok = runCatching {
            dir.mkdirs()
            java.io.File(dir, name).writeText(content)
            true
        }.getOrDefault(false)
        GeminiLiveLog.log("Answer save: ok=$ok file=$name dir=$dir")
        return if (ok) {
            "jawab save ho gaya: Documents/FreePilot/$name"
        } else {
            "jawab save fail ho gaya"
        }
    }

    private fun shareAnswerTool(): String {
        if (lastAnswerText.isBlank()) {
            return "share karne ke liye koi jawab nahi hai"
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, lastAnswerTitle)
            putExtra(
                Intent.EXTRA_TEXT,
                GeminiLiveProtocol.formatAnswer(
                    lastAnswerTitle, lastAnswerText,
                ),
            )
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val ok = runCatching {
            startActivity(
                Intent.createChooser(send, "Jawab share karo")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            true
        }.getOrDefault(false)
        return if (ok) {
            "share sheet khul gayi, user app/contact chune ya tum " +
                "screen dekh kar sahi option tap karo"
        } else {
            "share fail ho gaya"
        }
    }

    /**
     * Screen analyze: visible text + elements model ko do, frame bhi
     * foran bhejo. Sawal ka jawab screen parh kar, cross-app fact
     * (song title) checkpoint mein yaad.
     */
    private fun readScreenTool(): String {
        if (ownScreenSuppressed()) {
            maybeReturnToTaskApp()
            return "APNI APP SAMNE HAI: ye task ki screen nahi hai, " +
                "log/buttons ignore karo. Task wali app par wapas ja " +
                "kar wahin se screen parho."
        }
        frameExplicitCheck = true
        val snapshot = captureSnapshot()
        val texts = allElementTexts().distinct()
            .filter { it.length in 2..200 }.take(60)
        val pkg = currentPackage().orEmpty()
        GeminiLiveLog.log(
            "Tool read_screen: pkg=$pkg texts=${texts.size} " +
                "elements=${snapshot.size}",
        )
        return "SCREEN ANALYZE (app=$pkg). Screen par dikhai dene wala " +
            "text:\n" + texts.joinToString("\n") { "- $it" } +
            "\nElements:\n" + compactListText(summaries(snapshot)) +
            "\nIsi screen ko parh kar jawab do, guess mat karo. Song " +
            "play karna ho to title+artist yahin se le kar YouTube/YT " +
            "Music mein exact search karke play karo."
    }

    /** Launchable apps cache background mein; UI mein kabhi show nahi. */
    private fun refreshAppCacheAsync() {
        thread(name = "gemini-live-appcache", isDaemon = true) {
            refreshAppCache()
        }
    }

    private fun refreshAppCache(): List<GeminiLiveProtocol.CachedApp> {
        val started = System.currentTimeMillis()
        val apps = runCatching {
            val launchIntent = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
            packageManager.queryIntentActivities(launchIntent, 0)
                .map {
                    GeminiLiveProtocol.CachedApp(
                        label = it.loadLabel(packageManager).toString(),
                        packageName = it.activityInfo.packageName,
                    )
                }
                .filter { it.label.isNotBlank() }
                .distinctBy { it.packageName }
                .sortedBy { it.label.lowercase() }
        }.getOrDefault(emptyList())
        if (apps.isNotEmpty()) {
            appCache = apps
            appIndex = GeminiLiveProtocol.buildAppIndex(apps)
            GeminiLiveLog.log(
                "App cache tayyar: ${apps.size} apps, phonetic index " +
                    "${appIndex.size} keys " +
                    "(${System.currentTimeMillis() - started}ms, " +
                    "background, UI mein list nahi)",
            )
        }
        return appCache
    }

    private fun registerPackageReceiver() {
        if (packageReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                GeminiLiveLog.log("Package change, app cache refresh")
                refreshAppCacheAsync()
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                this, receiver, filter,
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.onSuccess {
            packageReceiver = receiver
        }.onFailure {
            GeminiLiveLog.log("Package receiver register fail: ${it.message}")
        }
    }


    private fun tapLabelExact(label: String): Boolean {
        val fresh = captureSnapshotFresh()
        val t = GeminiLiveProtocol.resolveLabel(label, summaries(fresh)) ?: return false
        return !GeminiLiveProtocol.isToolFailureOrBlock(tapElement(t.index,false,label))
    }
    /**
     * Share sheet se exact Copy tap. Copy button Share tap par
     * samne aa jata hai, swipe zaroorat nahi: pehle sheet settle
     * ka wait karke visible Copy/Copy link snapshot mein dhundo,
     * exact bounds par performTap, clipboard verify. Swipe sirf
     * tab jab Copy asal mein absent ho, ek slow swipe, phir
     * snapshot settle, max 2 swipe. Pehle loop har dafa
     * down/side swipe karta tha aur "Copy" label pehchana hi
     * nahi jata tha, sheet tez scroll hoti rehti thi.
     */
    private fun foregroundVisibleTexts(): List<String> {
        val fgPkg = currentPackage()
        val roots = MobilerunAccessibilityService.getInstance()
            ?.getVisibleElements() ?: return emptyList()
        val texts = mutableListOf<String>()
        val visited = Collections.newSetFromMap(IdentityHashMap<ElementNode, Boolean>())
        fun collect(node: ElementNode) {
            if (!visited.add(node)) return
            val n = node.nodeInfo
            val pkg = n.packageName?.toString()
            val sameApp = fgPkg.isNullOrBlank() || GeminiLiveProtocol.samePackage(pkg, fgPkg)
            val r = node.rect
            val onScreen = r.bottom > 0 && r.top < screenH && r.right > 0 && r.left < screenW
            if (sameApp && n.isVisibleToUser && onScreen) {
                if (node.text.isNotBlank()) texts.add(node.text)
                runCatching {
                    n.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { texts.add(it) }
                }
            }
            node.children.forEach { collect(it) }
        }
        roots.forEach { collect(it) }
        return texts
    }

    private fun currentCopyFingerprint(): String =
        GeminiLiveProtocol.copyScreenFingerprint(foregroundVisibleTexts())

    /** Wahi video is task mein verified copy ho chuka hai? */
    private fun copyRepeatNow(instruction: String): String? =
        GeminiLiveProtocol.copyRepeatBlock(
            copyVerifiedUrl, copyVerifiedEpoch, taskEpoch.get(),
            copyVerifiedFingerprint, currentCopyFingerprint(),
            instruction,
        )

    private fun copyLinkFromSheet(
        baselineClipboard: String,
        sourcePackage: String?,
    ): String {
        fun visibleCopy(): SnapshotElement? {
            val snap = captureSnapshotFresh()
            return snap.firstOrNull { el ->
                val r = el.intRect()
                el.node.nodeInfo.isEnabled &&
                    el.node.nodeInfo.isVisibleToUser &&
                    r.right > r.left && r.bottom > r.top &&
                    r.left >= 0 && r.top >= 0 &&
                    r.right <= screenW && r.bottom <= screenH &&
                    (GeminiLiveProtocol.isCopyLinkLabel(el.label) ||
                        (el.node.nodeInfo.viewIdResourceName ?: "")
                            .lowercase().let {
                                it.contains("copy_link") ||
                                    it.contains("copy_url")
                            })
            }
        }
        var swipes = 0
        while (true) {
            // Sheet animation settle: Copy dikhne tak poll, swipe nahi.
            var copyEl: SnapshotElement? = null
            val settleDeadline = System.currentTimeMillis() + 1800
            while (System.currentTimeMillis() < settleDeadline) {
                copyEl = visibleCopy()
                if (copyEl != null) break
                sleepCancellable(200)
            }
            if (copyEl != null) {
                copyRepeatNow(
                    taskInstruction.ifBlank { lastUserInstruction },
                )?.let { block ->
                    GeminiLiveLog.log(
                        "Copy repeat guard: sheet Copy tap roka, " +
                            "link verified hai",
                    )
                    return block
                }
                if (GeminiLiveProtocol.copyAttemptsExhausted(
                        copyAttemptsThisTask)
                ) {
                    return "LINK COPY FAIL: is video par copy " +
                        "2 dafa try ho chuka hai, loop band. " +
                        "Purana link paste nahi hoga, user ko batao."
                }
                copyAttemptsThisTask++
                GeminiLiveLog.log(
                    "Copy attempt $copyAttemptsThisTask/2 is video par",
                )
                GeminiLiveLog.log(
                    "Copy link visible: '${copyEl.label}' index=" +
                        "${copyEl.index} bounds=${copyEl.intRect()}, " +
                        "swipe baghair exact tap",
                )
                val effBaseline = baselineClipboard.ifBlank { clipboardTextOrOverlayNow() }
                performTap(copyEl, false, "Copy link exact")
                val copied = captureClipboardUrlWithRetry(
                    effBaseline, sourcePackage, 2000L,
                )
                return if (copied.isNotBlank()) {
                    "LINK COPY VERIFY: $copied agla step karo"
                } else {
                    "LINK COPY FAIL: Copy tap ke baad clipboard " +
                        "baseline se nahi badla ya source link nahi " +
                        "aya. Purana link paste nahi hoga. Share " +
                        "sheet dobara khol kar exact Copy tap karo."
                }
            }
            if (swipes >= 2) break
            // Copy asal mein absent hai: EK slow side swipe sheet
            // row par, phir settle snapshot. Tez repeat swipe nahi.
            swipes++
            GeminiLiveLog.log(
                "Copy link visible nahi, slow swipe $swipes/2",
            )
            dispatchGestureAwait(
                (screenW * 0.82).toInt(), (screenH * 0.84).toInt(),
                (screenW * 0.30).toInt(), (screenH * 0.84).toInt(),
                650,
            )
            sleepCancellable(700)
        }
        return "Copy link sheet mein nahi mila, Quick Share mat " +
            "dabao, sheet mein exact Copy dhundo"
    }
    private fun copyVideoLink(): String {
        // Bounded once per video/task: wahi video verified copy
        // ho chuka ho to Share dobara nahi khulega (8 dafa copy
        // loop). Dusri video (fingerprint alag) ya naya task
        // (epoch alag) ho to fresh copy lazmi hai, stale link
        // kabhi reuse nahi.
        val instruction = taskInstruction.ifBlank {
            lastUserInstruction
        }
        val fingerprint = currentCopyFingerprint()
        copyRepeatNow(instruction)?.let { block ->
            GeminiLiveLog.log(
                "Copy repeat guard: copyVideoLink roka, " +
                    "verified link maujood hai",
            )
            taskLink = copyVerifiedUrl
            return block
        }
        if (!GeminiLiveProtocol.copyFingerprintMatches(
                copyAttemptFingerprint, fingerprint)
        ) {
            // Nayi video/screen: attempts reset, fresh copy.
            copyAttemptsThisTask = 0
            copyAttemptFingerprint = fingerprint
        }
        if (GeminiLiveProtocol.copyAttemptsExhausted(
                copyAttemptsThisTask)
        ) {
            GeminiLiveLog.log(
                "Copy attempts exhausted: $copyAttemptsThisTask/2, " +
                    "Share dobara nahi khulega",
            )
            return "LINK COPY FAIL: is video par copy 2 dafa " +
                "try ho chuka hai, loop band. Purana link paste " +
                "nahi hoga, user ko batao ya dusri video kholo."
        }
        if (copyVerifiedUrl.isNotBlank() &&
            !GeminiLiveProtocol.copyFingerprintMatches(
                copyVerifiedFingerprint, fingerprint,
            )
        ) {
            // Dusri video/gaana: purana verified link is screen
            // ka nahi hai. Share na mile ya copy fail ho, purana
            // link paste honay ka rasta band.
            GeminiLiveLog.log(
                "Copy nayi video par: purana verified link clear",
            )
            taskLink = ""
            copyVerifiedUrl = ""
            copyVerifiedEpoch = -1L
            copyVerifiedFingerprint = ""
            lastCopiedLink = ""
            lastCopiedLinkAtMs = 0L
        }
        copyPendingFingerprint = fingerprint
        copyPendingEpoch = taskEpoch.get()
        val sourcePackage = currentPackage()
        val baseline = clipboardTextOrOverlayNow()
        if (!tapLabelExact("Share")) {
            return "Share button nahi mila, fresh screen dekho"
        }
        val result = copyLinkFromSheet(baseline, sourcePackage)
        if (!result.startsWith("LINK COPY VERIFY")) {
            // Copy fail: purana verified link bhi is video ka
            // saboot nahi. taskLink ke sath copyVerifiedUrl bhi
            // clear, warna paste purana link pehle utha leta tha.
            taskLink = ""
            copyVerifiedUrl = ""
            copyVerifiedEpoch = -1L
            copyVerifiedFingerprint = ""
            lastCopiedLink = ""
            lastCopiedLinkAtMs = 0L
        } else if (copyVerifiedUrl.isNotBlank()) {
            taskLink = copyVerifiedUrl
        }
        return result
    }
    private fun downloadVideo(format: String): String {
        // YouTube (ya kisi video app) par hon to hamesha current
        // video ka fresh copy; browser mein pehle se verified link
        // ho to wahi reuse (dobara copy ki zaroorat nahi).
        val pkgNow = currentPackage()?.lowercase().orEmpty()
        val onVideoApp = pkgNow.contains("youtube") ||
            pkgNow.contains("instagram") || pkgNow.contains("tiktok")
        if (onVideoApp || taskLink.isBlank()) {
            val r = copyVideoLink()
            // Copy verify na ho to purana taskLink kabhi paste
            // nahi hoga, chahe wo kisi wajah se bacha ho.
            if (!r.startsWith("LINK COPY VERIFY") ||
                taskLink.isBlank()
            ) return r
        }
        // Ek site unavailable ho to refresh loop nahi: agli verified
        // site Brave (named ho to wahi browser) mein khulegi.
        val tried = mutableSetOf<String>()
        var lastResult = ""
        for (site in GeminiLiveProtocol.downloaderSites(format)) {
            if (isTaskCancelled()) break
            val host = GeminiLiveProtocol.extractHost(site) ?: site
            tried += host
            GeminiLiveLog.log("Download site try: $site")
            val openRes = openUrl(site)
            if (openRes.startsWith("BROWSER NAHI HAI") ||
                openRes.contains("khul nahi saka")
            ) {
                return "DOWNLOAD NAHI HUA: $openRes"
            }
            // Poll intelligently until an editable input box or unavailable error appears.
            var texts: List<String> = emptyList()
            val loadDeadline = System.currentTimeMillis() + 8000L
            while (System.currentTimeMillis() < loadDeadline && !isTaskCancelled()) {
                val snapNow = captureSnapshotFresh()
                texts = allElementTexts() + snapNow.map { it.label }
                val hasInput = snapNow.any {
                    it.node.nodeInfo.isEditable &&
                        !(it.node.nodeInfo.viewIdResourceName ?: "").lowercase().let { v ->
                            v.contains("url_bar") || v.contains("omnibox")
                        }
                }
                if (hasInput || GeminiLiveProtocol.isSiteUnavailableText(texts)) break
                sleepCancellable(150)
            }
            if (GeminiLiveProtocol.isSiteUnavailableText(texts)) {
                GeminiLiveLog.log(
                    "Download site unavailable: $host, " +
                        "refresh nahi, agli site",
                )
                lastResult = "SITE UNAVAILABLE: $host"
                continue
            }
            val pasteRes = pasteIntoField(taskLink)
            if (!pasteRes.contains(taskLink.take(30))) {
                GeminiLiveLog.log(
                    "Download paste read-back exact nahi: $pasteRes",
                )
                lastResult = "PASTE EXACT NAHI: $pasteRes"
                continue
            }
            // Submit click par lock nahi lagta. Lock sirf tab jab
            // screen/notification par asal download progress dikhe,
            // taake preparing ke baad dusra button allowed rahe.
            downloadLockKey = ""
            lastDownloadTapAtMs = System.currentTimeMillis()
            // Format pehle chuno agar site par dikhe (MP4/MP3).
            val fmt = format.trim().lowercase()
            if (fmt == "mp3" || fmt == "mp4") {
                tapLabelExact(fmt.uppercase())
            }
            // Submit labels ranked; Continue/Search/Go wali sites
            // pehle miss ho jati theen kyunki sirf Convert/Download
            // dhunda jata tha.
            val submitted = GeminiLiveProtocol
                .DOWNLOADER_SUBMIT_LABELS
                .firstOrNull { tapLabelExact(it) }
            GeminiLiveLog.log(
                "Download submit tap: ${submitted ?: "koi label nahi"} " +
                    "site=$host format=$format",
            )
            if (submitted == null) {
                // Button na mile to page input mein Enter submit.
                pressEnter("go", taskLink)
            }
            cursor?.setProcessingText("Video downloading...")
            val result = waitForDownload(120, "")
            if (!GeminiLiveProtocol.downloadResultRetryable(result)) {
                return result
            }
            // Ek site fail/preparing-timeout/ad par rukna nahi:
            // agli verified site par wahi exact link.
            lastResult = result
            GeminiLiveLog.log(
                "Download site fail submit ke baad: $host, " +
                    "agli site switch (${result.take(80)})",
            )
        }
        return "DOWNLOAD NAHI HUA: saari downloader sites " +
            "unavailable nikli (${tried.joinToString(", ")}), " +
            "refresh nahi kiya. Thodi dair baad dobara try karo " +
            "ya dusri site ka naam bata do. Last: $lastResult"
    }
    private fun solveQuiz(question: String, options: String): String {
        val snap = captureSnapshotFresh()
        val opts = options.lines().map{it.trim()}.filter{it.isNotBlank()}
        // Decisions API ko question+options goal bana kar do
        val saved = taskInstruction
        val pick = decisionPickButton(snap, "Quiz sahi jawab: $question Options: ${opts.joinToString(" | ")}")
        if (pick == null) return "QUIZ: Decisions API se sahi option confirm nahi hua, guess mat karo. Question: $question Options: $options Fresh list:\n"+elementListText(snap)
        val (el, p) = pick
        performTap(el,false,"quiz option")
        sleepCancellable(600)
        val checked = tapLabelExact("Check Answer") || tapLabelExact("Submit") || tapLabelExact("Next")
        return "QUIZ SOLVE: option '${el.label}' tap, probability ${"%.2f".format(p.probability)}, check/submit=$checked. Result verify karke agla question solve_quiz se karo."
    }

    private fun openApp(name: String): String {
        if (name.isBlank()) return "app name khali hai"
        // 'open website'/domain bola ho to browser hi jayega.
        if (GeminiLiveProtocol.openRouteFor(
                name, taskInstruction,
            ) == GeminiLiveProtocol.OpenRoute.WEBSITE
        ) {
            GeminiLiveLog.log("Open route: '$name' website, browser")
            return openUrl(name)
        }
        val started = System.currentTimeMillis()
        var cacheHit = true
        val instr = taskInstruction.ifBlank { lastUserInstruction }
        val genericBrowserReq = name.trim().lowercase() in setOf(
            "chrome", "google chrome", "browser", "internet",
            "web browser", "samsung internet",
        )
        var match: GeminiLiveProtocol.CachedApp? = null
        if (genericBrowserReq) {
            val cacheNow = appCache.ifEmpty {
                cacheHit = false
                refreshAppCache()
            }
            val prefPkg = GeminiLiveProtocol.preferredBrowserPackage(
                cacheNow.map { it.packageName },
                instr,
                foreground = currentPackage(),
            )
            if (prefPkg != null) {
                match = cacheNow.firstOrNull {
                    GeminiLiveProtocol.samePackage(it.packageName, prefPkg)
                } ?: GeminiLiveProtocol.CachedApp(prefPkg, prefPkg)
                GeminiLiveLog.log(
                    "Ad-block browser priority: open_app('$name') -> ${match.label} ($prefPkg)",
                )
            }
        }
        if (match == null) {
            match = GeminiLiveProtocol.resolveAppFast(name, appCache, appIndex)
        }
        if (match == null) {
            // Cache miss: ek dafa fresh scan karke cache update + resolve.
            cacheHit = false
            match = GeminiLiveProtocol.resolveApp(name, refreshAppCache())
        }
        val app = match ?: run {
            val nearby = GeminiLiveProtocol.nearbyAppNames(name, appCache)
            return "app \"$name\" nahi mila, matching naam bhi nahi. " +
                if (nearby.isEmpty()) {
                    "Phone mein ye app nahi hai."
                } else {
                    "Qareebi naam: ${nearby.joinToString(", ")}. " +
                        "User ko ye batao, khud andaza mat lagao."
                }
        }
        val pkg = app.packageName
        GeminiLiveProtocol.cameraReopenBlock(
            instr, pkg + " " + app.label, photoCountThisTask,
            GeminiLiveProtocol.requestedPhotoCount(instr),
        )?.let { block ->
            GeminiLiveLog.log("Camera reopen guard: $block")
            if (!finishingGeminiAttach) {
                finishingGeminiAttach = true
                try {
                    return shareLatestImage(
                        "gemini", "", "", exactPhotoOnly = true,
                    )
                } finally {
                    finishingGeminiAttach = false
                }
            }
            return block
        }
        if (GeminiLiveProtocol.shouldBlockOwnApp(
                pkg, packageName, taskInstruction,
            )
        ) {
            GeminiLiveLog.log(
                "Own-app guard: '$name' apni app hai, kholna block kiya",
            )
            return "APNI APP MAT KHOLO: FreePilot Live apni app hai. " +
                "Task wali app mein raho aur wahi kaam continue karo."
        }
        val intent = packageManager.getLaunchIntentForPackage(pkg)
            ?: return "app \"$name\" launch nahi ho sakta"
        intent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or
                Intent.FLAG_ACTIVITY_NO_ANIMATION,
        )
        expectedPackage = pkg
        runCatching { startActivity(intent) }.onFailure { e ->
            return "app \"$name\" launch fail: ${GeminiLiveProtocol.errorText(e)}"
        }
        GeminiLiveLog.log(
            "Tool open_app '$name' -> ${app.label} ($pkg) " +
                "cache=${if (cacheHit) "hit" else "miss-refresh"} " +
                "resolveMs=${System.currentTimeMillis() - started}",
        )
        // Poll until the app is actually foreground (max ~1.5s).
        var deadline = System.currentTimeMillis() + 1500
        while (System.currentTimeMillis() < deadline && !isTaskCancelled()) {
            if (GeminiLiveProtocol.samePackage(currentPackage(), pkg)) break
            sleepCancellable(GeminiLiveProtocol.OPEN_APP_POLL_MS)
        }
        var foreground = currentPackage()
        if (!GeminiLiveProtocol.samePackage(foreground, pkg) && !isTaskCancelled()) {
            // Cold-start slow ho to destructive BACK na dabao, seedha ek retry launch.
            GeminiLiveLog.log(
                "Open app verify retry: '$name' ke liye $pkg chahiye " +
                    "tha, foreground=$foreground",
            )
            sleepCancellable(350)
            runCatching { startActivity(intent) }
            deadline = System.currentTimeMillis() + 2500
            while (System.currentTimeMillis() < deadline && !isTaskCancelled()) {
                if (GeminiLiveProtocol.samePackage(currentPackage(), pkg)) break
                sleepCancellable(GeminiLiveProtocol.OPEN_APP_POLL_MS)
            }
            foreground = currentPackage()
        }
        return if (GeminiLiveProtocol.samePackage(foreground, pkg)) {
            expectedPackage = pkg
            "opened ${app.label} (verify: $pkg foreground hai). FRESH SCREEN:\n" + elementListText(captureSnapshotFresh())
        } else {
            "OPEN VERIFY NAHI HUA: ${app.label} ($pkg) manga tha, " +
                "foreground ab $foreground hai. Ye app khuli NAHI hai, " +
                "checkpoint/done mat samjho. Sahi app dobara kholo, " +
                "apni ya milti julti app par kaam mat karo."
        }
    }

    @Volatile private var activeConfirmDialog: AlertDialog? = null

    /** Blocking confirm dialog on overlay window; false on timeout/denial. */
    private fun confirmWithUser(message: String): Boolean {
        if (com.mobilerun.portal.BuildConfig.DEBUG && testHarnessMode) {
            lastDebugConfirmMessage = message
            debugConfirmAutoResponse?.let { return it }
        }
        confirmDialogOpen = true
        val latch = CountDownLatch(1)
        val approved = java.util.concurrent.atomic.AtomicBoolean(false)
        val localDialog = java.util.concurrent.atomic.AtomicReference<AlertDialog?>(null)
        mainHandler.post {
            try {
                val dialog = AlertDialog.Builder(this)
                    .setTitle("FreePilot Live - confirm karo")
                    .setMessage(message)
                    .setPositiveButton("Haan, karo") { _, _ ->
                        approved.set(true); latch.countDown()
                    }
                    .setNegativeButton("Nahi") { _, _ -> latch.countDown() }
                    .setOnCancelListener { latch.countDown() }
                    .create()
                dialog.window?.setType(
                    if (Build.VERSION.SDK_INT >= 26) {
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    } else {
                        @Suppress("DEPRECATION")
                        WindowManager.LayoutParams.TYPE_PHONE
                    },
                )
                localDialog.set(dialog)
                activeConfirmDialog = dialog
                dialog.show()
            } catch (e: Exception) {
                GeminiLiveLog.log("Confirm dialog nahi khula: ${GeminiLiveProtocol.errorText(e)}")
                latch.countDown()
            }
        }
        val deadline = System.currentTimeMillis() + 60_000L
        while (System.currentTimeMillis() < deadline && running.get() && !userStopped) {
            if (latch.await(500, TimeUnit.MILLISECONDS)) break
        }
        // Timeout ya stop par dialog lazmi band karo, invisible window reh jaye to
        // touch block lagta hai.
        val toDismiss = localDialog.get()
        mainHandler.post {
            runCatching { toDismiss?.dismiss() }
            if (activeConfirmDialog === toDismiss) activeConfirmDialog = null
        }
        confirmDialogOpen = false
        lastActivityMs = System.currentTimeMillis()
        return approved.get()
    }

    internal fun setTaskInstructionForHarness(instruction: String, reset: Boolean = true) {
        if (!com.mobilerun.portal.BuildConfig.DEBUG || !testHarnessMode) return
        if (reset) resetTaskState(clearInstruction = true)
        taskInstruction = instruction
        lastUserInstruction = instruction
        adoptUserInstructionLink(instruction)
        actionTaskActive = GeminiLiveProtocol.isActionTask(instruction)
        taskActive = actionTaskActive
        taskStartedMs = System.currentTimeMillis()
        lastDebugConfirmMessage = ""
        refreshAppCache()
    }

    internal fun resetForHarness() {
        if (!com.mobilerun.portal.BuildConfig.DEBUG || !testHarnessMode) return
        resetTaskState(clearInstruction = true)
        lastDebugConfirmMessage = ""
    }

    internal fun dumpScreenForHarness(): String {
        if (!com.mobilerun.portal.BuildConfig.DEBUG || !testHarnessMode) return ""
        val snap = captureSnapshotFresh()
        lastSentSnapshot = snap.associate { it.index to (it.label to it.intRect()) }
        return "pkg=${currentPackage()}\n" + elementListText(snap)
    }

    internal fun deterministicPlayForHarness(typedText: String, submitted: Boolean): String {
        if (!com.mobilerun.portal.BuildConfig.DEBUG || !testHarnessMode) return "disabled"
        return deterministicPlayAfterSearch(typedText, submitted)
    }

    internal fun snapshotStateForHarness(): JSONObject {
        if (!com.mobilerun.portal.BuildConfig.DEBUG || !testHarnessMode) return JSONObject()
        return JSONObject()
            .put("taskInstruction", taskInstruction)
            .put("taskLink", taskLink)
            .put("taskBrowserPackage", taskBrowserPackage ?: "")
            .put("currentPackage", currentPackage() ?: "")
            .put("playSearchQuery", playSearchQuery)
            .put("playSearchSubmittedAtMs", playSearchSubmittedAtMs)
            .put("lastEnterText", lastEnterText)
            .put("lastEnterAtMs", lastEnterAtMs)
            .put("downloadLockKey", downloadLockKey)
            .put("successfulActionsThisTask", successfulActionsThisTask)
            .put("doneRejectsThisTask", doneRejectsThisTask)
            .put("lastDebugConfirmMessage", lastDebugConfirmMessage)
            .put("checkpoints", org.json.JSONArray(checkpoints))
            .put("stepsDone", org.json.JSONArray(stepsDone))
            .put("clipboard", clipboardTextNow())
            .put("screenW", screenW)
            .put("screenH", screenH)
    }

    internal fun invokeToolFromHarness(name: String, args: JSONObject): String {
        if (!com.mobilerun.portal.BuildConfig.DEBUG || !testHarnessMode) return "disabled"
        val snap = captureSnapshotFresh()
        if (lastSentSnapshot.isEmpty() && snap.isNotEmpty()) {
            lastSentSnapshot = snap.associate { it.index to (it.label to it.intRect()) }
        }
        val epochAtStart = taskEpoch.get()
        val sig = GeminiLiveProtocol.toolSignature(name, args.toString())
        val siteHostBefore = siteHostNow()
        val perSiteAllows = perSiteAllowsStep(name, args.toString(), siteHostBefore)
        val onceBlock = GeminiLiveProtocol.onceOnlyIdentityBlock(
            name, signatureSuccessCounts[sig] ?: 0, taskInstruction,
        )
        val workflowBlock = onceBlock ?: if (perSiteAllows) null else
            GeminiLiveProtocol.workflowRepeatBlock(
                name, args.toString(), checkpoints,
                signatureSuccessCounts[sig] ?: 0, taskInstruction,
            )
        val rawResult = if (workflowBlock != null) {
            workflowBlock
        } else if (!perSiteAllows && GeminiLiveProtocol.shouldBlockRepeat(
                name, toolSuccessCounts[name] ?: 0,
                signatureSuccessCounts[sig] ?: 0, taskInstruction,
            )
        ) {
            GeminiLiveProtocol.repeatBlockMessage(name, checkpoints, taskInstruction)
        } else if (name == "done" && (
                GeminiLiveProtocol.shouldRejectDone(taskInstruction, successfulActionsThisTask) ||
                    GeminiLiveProtocol.missingDoneMilestones(
                        taskInstruction, checkpoints, stepsDone.toList(),
                    ).isNotEmpty()
                )
        ) {
            val missing = GeminiLiveProtocol.missingDoneMilestones(
                taskInstruction, checkpoints, stepsDone.toList(),
            )
            doneRejectsThisTask++
            "DONE NAHI: task abhi adhoora hai. Bacha hua kaam: " +
                missing.joinToString(", ").ifBlank { "asal kaam" }
        } else {
            executeTool(name, args)
        }
        val repeatBlocked = rawResult.startsWith("YE HO CHUKA HAI")
        val toolSucceeded = name != "done" &&
            !repeatBlocked &&
            !GeminiLiveProtocol.isToolFailureOrBlock(rawResult)
        val sameTask = taskEpoch.get() == epochAtStart
        if (sameTask && toolSucceeded) {
            successfulActionsThisTask++
            toolSuccessCounts.merge(name, 1, Int::plus)
            signatureSuccessCounts.merge(sig, 1, Int::plus)
            val cp = GeminiLiveProtocol.checkpointForTool(
                name, args.toString(), GeminiLiveProtocol.toolResultHeader(rawResult),
            )
            if (cp != null) {
                checkpoints = GeminiLiveProtocol.updateCheckpoints(checkpoints, cp)
            }
            updateSiteWorkflow(name, args, siteHostBefore)
        }
        if (name != "done" && name != "get_screen_elements") {
            val after = captureSnapshotFresh()
            if (after.isNotEmpty()) {
                lastSentSnapshot = after.associate { it.index to (it.label to it.intRect()) }
            }
        }
        return rawResult
    }

    override fun onDestroy() {
        if (debugHarnessInstance === this) debugHarnessInstance = null
        testHarnessMode = false
        cancelPendingWorkflow()
        workflowTracker.reset()
        MobilerunAccessibilityService.userTouchListener = null
        MobilerunAccessibilityService.screenChangeListener = null
        downloadNotifListener?.let { com.mobilerun.portal.events.EventHub.unsubscribe(it) }
        downloadNotifListener = null
        packageReceiver?.let { runCatching { unregisterReceiver(it) } }
        packageReceiver = null
        userStopped = true
        socketGeneration.incrementAndGet()
        setupTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        setupTimeoutRunnable = null
        val pendingDialog = activeConfirmDialog
        activeConfirmDialog = null
        if (pendingDialog != null) {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                runCatching { pendingDialog.dismiss() }
            } else {
                mainHandler.post { runCatching { pendingDialog.dismiss() } }
            }
        }
        mainHandler.removeCallbacksAndMessages(null)
        previousAudioMode?.let { prev ->
            runCatching { getSystemService(AudioManager::class.java).mode = prev }
        }
        previousAudioMode = null
        cursor?.hide()
        cursor = null
        answerBox?.hide()
        answerBox = null
        gifOverlay?.hide()
        gifOverlay = null
        drawing?.hide()
        drawing = null
        // Restore whatever overlay state the user had before Live.
        previousOverlayVisible?.let { prev ->
            runCatching {
                MobilerunAccessibilityService.getInstance()?.setOverlayVisible(prev)
            }
        }
        previousOverlayVisible = null
        running.set(false)
        setupDone.set(false)
        readyCuePlayed.set(false)
        beepSuppressUntilMs = 0L
        GeminiLiveLog.listening = false
        GeminiLiveLog.running = false
        runCatching { webSocket?.close(1000, "stop") }
        webSocket = null
        toolExecutor.shutdownNow()
        audioExecutor.shutdownNow()
        runCatching { audioExecutor.awaitTermination(300, TimeUnit.MILLISECONDS) }
        synchronized(frameLock) {
            runCatching { virtualDisplay?.release() }
            virtualDisplay = null
            runCatching { imageReader?.close() }
            imageReader = null
            runCatching { projection?.stop() }
            projection = null
        }
        runCatching { audioTrack?.stop(); audioTrack?.release() }
        audioTrack = null
        httpClient?.let { client ->
            runCatching { client.dispatcher.executorService.shutdown() }
            runCatching { client.connectionPool.evictAll() }
        }
        httpClient = null
        decisionHttpClient?.let { client ->
            runCatching { client.dispatcher.executorService.shutdown() }
            runCatching { client.connectionPool.evictAll() }
        }
        decisionHttpClient = null
        // audioRecord released by mic thread when it sees running=false
        // sessionStartMs=0 matlab session shuru hi nahi hua tha
        // (Stop dobara aya): 1797721848s jaisa galat time mat likho.
        if (sessionStartMs > 0L) {
            GeminiLiveLog.log(
                "Live band. Session time: " +
                    "${(System.currentTimeMillis() - sessionStartMs) / 1000}s",
            )
            sessionStartMs = 0L
        }
        super.onDestroy()
    }
}
