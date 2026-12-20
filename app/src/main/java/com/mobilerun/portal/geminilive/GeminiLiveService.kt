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

    fun log(message: String) {
        val line = message.take(500)
        lines.add(line)
        if (lines.size > 200) lines.removeAt(0)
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

    private var webSocket: WebSocket? = null
    private var httpClient: OkHttpClient? = null
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private val frameLock = Any()
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null

    private var apiKey: String = ""
    private var model: String = GeminiLiveProtocol.DEFAULT_MODEL
    // Setup degradation stage: 0 = compression+resumption+VAD+full tools,
    // 1 = no compression/resumption, 2 = bare (no VAD), 3 = bare + minimal
    // core tools. Stepped down on ANY pre-setupComplete failure: HTTP 400,
    // socket close/failure, or 8s setup timeout with no server message
    // (0.9.3 hung exactly like that on every model).
    private var setupStage = 0
    private var setupModelSwitches = 0
    @Volatile private var setupSentAtMs = 0L
    @Volatile private var firstServerMessageLogged = false
    private var setupTimeoutRunnable: Runnable? = null
    private var resumptionHandle: String? = null
    private var reconnectAttempts = 0
    private val socketGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var lastServerMessageType: String = "none"
    @Volatile
    private var userStopped = false
    private val micGate = GeminiLiveProtocol.MicGate()
    private val micBuffer = GeminiLiveProtocol.MicRingBuffer()
    private var cursor: EyesCursorOverlay? = null
    private var answerBox: AnswerOverlay? = null
    private var gifOverlay: GifOverlay? = null
    @Volatile private var lastAnswerTitle: String = ""
    @Volatile private var lastAnswerText: String = ""
    private var drawing: DrawingOverlay? = null
    @Volatile private var cursorScale = 1f
    private var showCursor = true
    private var previousAudioMode: Int? = null
    private var sessionStartMs = 0L
    @Volatile private var lastUserInstruction: String = ""
    @Volatile private var userSpeechBuffer: String = ""
    private val stepsDone = CopyOnWriteArrayList<String>()
    // Ad-loop checkpoint resume: ho chukay steps + loop pehchan.
    @Volatile private var checkpoints: List<String> = emptyList()
    // Per-site workflow (1.2.4): har website ki alag checklist.
    @Volatile private var siteWorkflows:
        Map<String, GeminiLiveProtocol.SiteWorkflow> = emptyMap()
    @Volatile private var taskLink: String = ""
    // Copy ek dafa (1.3.4): verified copy dobara nahi, fail try
    // bhi had mein (5 dafa copy repeat ho raha tha).
    @Volatile private var copiedLinkVerified = false
    @Volatile private var copyLinkFailures = 0
    @Volatile private var copyLinkFailPackage: String? = null
    @Volatile private var adRecoveriesThisTask = 0
    // Ad-redirect state machine (1.1.3): original page checkpoint,
    // banned ad button, new-tab ad close karke wapas.
    @Volatile private var adState = GeminiLiveProtocol.AdRedirectState()
    @Volatile private var lastTappedButtonSignature = ""
    @Volatile private var lastTappedButtonLabel = ""
    @Volatile private var adRecoveryRunning = false
    @Volatile private var lastBrowserNavCheckMs = 0L
    private val recentToolSignatures = CopyOnWriteArrayList<String>()
    // Trajectory summary (1.3.2): ho chukay steps ka chhota record.
    private val trajectory = CopyOnWriteArrayList<String>()
    private val toolSuccessCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val signatureSuccessCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    @Volatile private var lastToolResult: String = ""
    @Volatile private var everConnected = false
    @Volatile private var awaitingAudioSinceMs = 0L
    @Volatile private var lastFrameBytes = 0
    @Volatile private var lastTtfaMs = -1L
    private val turnToolLatencies = CopyOnWriteArrayList<Long>()
    // Task continuation watchdog state.
    @Volatile private var taskActive = false

    /**
     * 1.2.9: naya task/session = purani checklist/state bilkul saaf.
     * Purana download checklist play task mein leak hona aur
     * expectedPackage Brave reh jana isi se tha: state session
     * start/done/stop par clear hi nahi hoti thi.
     */
    private fun resetTaskState(clearInstruction: Boolean = true) {
        checkpoints = emptyList()
        siteWorkflows = emptyMap()
        taskLink = ""
        copiedLinkVerified = false
        copyLinkFailures = 0
        copyLinkFailPackage = null
        stepsDone.clear()
        recentToolSignatures.clear()
        trajectory.clear()
        toolSuccessCounts.clear()
        signatureSuccessCounts.clear()
        repeatBlockCounts.clear()
        downloadStartedForLink = ""
        downloadedForLink = ""
        successfulActionsThisTask = 0
        awaitingUserAnswer = false
        adRecoveriesThisTask = 0
        adState = GeminiLiveProtocol.AdRedirectState()
        expectedPackage = null
        taskBrowserPackage = null
        deliberateBrowserUntilMs = 0L
        playAttemptedAt.clear()
        playSearchSubmittedAtMs = 0L
        playSearchQuery = ""
        playSearchDoneForTask = ""
        doneRejectsThisTask = 0
        consecutiveToolFailures = 0
        lastToolResult = ""
        lastKnowledgeTask = ""
        streamedFirstClause = ""
        if (clearInstruction) {
            taskInstruction = ""
            lastUserInstruction = ""
            userSpeechBuffer = ""
        }
    }

    /** Task state + cursor working indicator ek sath. */
    private fun setTaskActive(active: Boolean) {
        taskActive = active
        cursor?.setWorking(active)
        if (!active) cursor?.setProcessingText(null)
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
    private var scrollButtonMap: List<GeminiLiveProtocol.ButtonMapEntry> =
        emptyList()
    private var scrollStepCount = 0
    private var consecutiveToolFailures = 0
    private var doneRejectsThisTask = 0
    private var modelSwitchesThisTask = 0
    @Volatile private var lastActivityMs = 0L
    @Volatile private var nudgesUsed = 0
    @Volatile private var lastToolWasOpenApp = false
    @Volatile private var confirmDialogOpen = false
    @Volatile private var toolRunning = false
    // Deterministic play: ek result ek dafa (60s), loop nahi.
    private val playAttemptedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    // Play search submit ho chuki: is ke baad search/URL bar ya
    // random tap code se roka jata hai, best result hi chalega.
    @Volatile private var playSearchSubmittedAtMs = 0L
    @Volatile private var playSearchQuery = ""
    @Volatile private var playSearchDoneForTask = ""
    // App the current task belongs to; a browser redirect away from it
    // (ad click) auto-recovers with press_back. Null = unknown, no recovery.
    @Volatile private var expectedPackage: String? = null
    @Volatile private var lastAdRecoveryMs = 0L
    // Khud khola hua browser (open_url) ad redirect nahi hai.
    @Volatile private var deliberateBrowserUntilMs = 0L
    // 1.2.9: ek task/session mein ek hi browser pin.
    @Volatile private var taskBrowserPackage: String? = null
    // Ek download ek dafa (1.3.0): wahi link dobara download nahi.
    @Volatile private var downloadStartedForLink: String = ""
    @Volatile private var downloadedForLink: String = ""
    private val repeatBlockCounts =
        java.util.concurrent.ConcurrentHashMap<String, Int>()
    // Kheenchhi/download hui exact photo ki pehchan (id+naam+time),
    // taake send/share par koi aur photo select na ho jaye.
    @Volatile private var capturedImage:
        GeminiLiveProtocol.ImageRecord? = null
    @Volatile private var capturedImageAtMs = 0L
    // Chrome/browser se download hui exact file (share aage wahi jaye).
    @Volatile private var downloadedFileUri: Uri? = null
    @Volatile private var downloadedFileName: String = ""
    @Volatile private var downloadedFileMime: String = "*/*"
    @Volatile private var downloadedFileAtMs = 0L
    @Volatile private var correctionInterruptUntilMs = 0L
    @Volatile private var pendingCorrection: String = ""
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

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            userStopped = true
            if (running.get()) GeminiLiveLog.log("Live stop kiya gaya.")
            stopSelf()
            return START_NOT_STICKY
        }
        if (running.get()) return START_NOT_STICKY

        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        apiKey = prefs.getString(KEY_API_KEY, "")?.trim().orEmpty()
        model = prefs.getString(KEY_MODEL, GeminiLiveProtocol.DEFAULT_MODEL)
            ?.trim().ifNullOrEmpty { GeminiLiveProtocol.DEFAULT_MODEL }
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
        silentMode = prefs.getBoolean(KEY_SILENT_MODE, true)
        languageSetting = GeminiLiveProtocol.normalizeLanguage(
            prefs.getString(KEY_LANGUAGE, "auto"),
        )
        GeminiLiveLog.log("Language setting: $languageSetting")
        silentAudioFallbackTried = false
        GeminiLiveLog.log(
            "Selected model: $model, silent mode=" +
                if (silentMode) "ON (bolna band, sirf kaam+text, playback off)" else "OFF (awaz on)",
        )
        // 1.2.9: manual Start = bilkul fresh session. Purana
        // resumption handle purana task context (download checklist)
        // naye play task mein le ata tha, is liye manual start par
        // resume kabhi nahi; reconnect isi session ke andar hi hoga.
        // Learned memory save/send hata diya gaya hai (Zohaib order):
        // purani saved memory bhi delete, model ko kabhi nahi jayegi.
        resetTaskState()
        everConnected = false
        resumptionHandle = null
        prefs.edit()
            .remove(KEY_RESUMPTION_HANDLE)
            .remove(KEY_RESUMPTION_AT)
            .remove(KEY_LEARNED_MEMORY)
            .apply()
        // User khud touch kare to agent taps 2s ruk jayen (apne gesture
        // ko user touch na samjho: tool chal raha ho ya abhi gesture
        // bheja ho to ignore).
        MobilerunAccessibilityService.userTouchListener = {
            val now = System.currentTimeMillis()
            if (!toolRunning && now - lastAgentGestureMs > 600) {
                userTouchPauseUntilMs = now + 2000
                GeminiLiveLog.log("User touch, ruk gaya (2s)")
                lastActivityMs = now
            }
        }
        MobilerunAccessibilityService.screenChangeListener = {
            screenEventDirty = true
        }
        startForegroundWithNotification()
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
            previousOverlayVisible = config.overlayVisible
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
            connectWebSocket()
            startMicThread()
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
        resumptionHandle = null
        setupTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        setupDone.set(false)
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
                "Setup timeout: 5s mein setupComplete nahi aya " +
                    "(stage $setupStage, model $model, last server " +
                    "message: $lastServerMessageType)",
            )
            socketGeneration.incrementAndGet()
            runCatching { webSocket?.cancel() }
            if (!autoNextModelAfterSetupFail("timeout")) {
                GeminiLiveLog.log(
                    "Setup har model par fail. Network/key check " +
                        "karke Start Live dabao.",
                )
                stopSelf()
            }
        }
        setupTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, 5000)
    }

    /**
     * A dropped socket is not the end: reconnect up to 2 times (1s, 3s) with
     * the resumption handle when we have one. Capture (projection + mic
     * threads) keeps running across reconnects; only sending pauses while
     * setupDone is false, so no new screen-recording consent is needed.
     */
    private fun handleConnectionLost(httpCode: Int?, closeCode: Int?, reason: String?) {
        if (!running.get() || userStopped) return
        // Any failure before setupComplete (400, close, failure): step the
        // setup down a stage and retry immediately.
        if (!setupDone.get() && httpCode != 401 && httpCode != 403 &&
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
        // Silent TEXT har stage fail: AUDIO wapas (429 quota par nahi).
        if (!setupDone.get() && httpCode != 429 && silentAudioFallback()) {
            return
        }
        if (httpCode == 429) {
            // Limit khatam: auto next model, kaam ruke nahi.
            if (modelSwitchesThisTask < 2) {
                modelSwitchesThisTask++
                val oldModel = model
                model = GeminiLiveProtocol.alternateModel(model)
                resumptionHandle = null
                getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .remove(KEY_RESUMPTION_HANDLE)
                    .remove(KEY_RESUMPTION_AT)
                    .apply()
                setupTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                setupStage = 0
                setupDone.set(false)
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
        GeminiLiveLog.log(
            "Dobara connect kar raha hun (${delay / 1000}s mein, " +
                "koshish $reconnectAttempts/2" +
                (if (resumptionHandle != null) ", session resume ke sath" else "") + ")...",
        )
        mainHandler.postDelayed({
            if (running.get() && !userStopped) connectWebSocket()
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
                // Flush speech captured during connect so the beginning of
                // the first sentence is not lost.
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
                GeminiLiveLog.log("Ab bolo, sun raha hun")
                runCatching {
                    val vibrator = getSystemService(
                        android.os.Vibrator::class.java,
                    )
                    if (Build.VERSION.SDK_INT >= 26) {
                        vibrator?.vibrate(
                            android.os.VibrationEffect.createOneShot(
                                80, android.os.VibrationEffect.DEFAULT_AMPLITUDE,
                            ),
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        vibrator?.vibrate(80)
                    }
                }
                runCatching {
                    android.media.ToneGenerator(
                        AudioManager.STREAM_NOTIFICATION, 60,
                    ).startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 120)
                }
                webSocket?.send(
                    GeminiLiveProtocol.clientContentContext(
                        GeminiLiveProtocol.hearingHintsContext(
                            appCache.map { it.label },
                            languageSetting,
                        ),
                    ),
                )
                webSocket?.send(
                    GeminiLiveProtocol.clientContentContext(
                        GeminiLiveProtocol.languageInstruction(
                            languageSetting,
                        ),
                    ),
                )
                GeminiLiveLog.log(
                    "Hearing hints + language lock bheja: " +
                        languageSetting,
                )
                if (appCache.isNotEmpty()) {
                    webSocket?.send(
                        GeminiLiveProtocol.clientContentContext(
                            "[installed apps - sirf maloomat hai, jawab mat " +
                                "do, open_app inhi naamon se foran khulega] " +
                                GeminiLiveProtocol.compactAppList(appCache),
                        ),
                    )
                    GeminiLiveLog.log(
                        "App cache model ko bheja: ${appCache.size} apps " +
                            "(UI mein show nahi hota)",
                    )
                }
                sendElementList(
                    GeminiLiveProtocol.ElementUpdateTrigger.SETUP, force = true,
                )
            }
            root.has("toolCall") -> {
                val calls = GeminiLiveProtocol.parseToolCalls(root)
                nudgesUsed = 0
                lastActivityMs = System.currentTimeMillis()
                toolExecutor.execute {
                    val activeCorrection = pendingCorrection.takeIf {
                        it.isNotBlank() && System.currentTimeMillis() < correctionInterruptUntilMs
                    }
                    if (activeCorrection != null) pendingCorrection = ""
                    calls.forEach { call ->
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
                        if (userSpeechBuffer.isNotBlank()) {
                            lastUserInstruction = userSpeechBuffer
                            userSpeechBuffer = ""
                        }
                        val sig = GeminiLiveProtocol.toolSignature(
                            call.name, call.args.toString(),
                        )
                        // Per-site: nayi site par paste/submit global
                        // ho-chuka se nahi rukega (1.2.4).
                        val siteHostBefore = siteHostNow()
                        val perSiteAllows = perSiteAllowsStep(
                            call.name, call.args.toString(),
                            siteHostBefore,
                        )
                        val workflowBlock = if (perSiteAllows) null else
                            GeminiLiveProtocol.workflowRepeatBlock(
                                call.name, call.args.toString(),
                                checkpoints,
                                signatureSuccessCounts[sig] ?: 0,
                                taskInstruction,
                            )
                        // Repeat guard loop break (1.2.9): wahi blocked
                        // tool baar baar aye to teesri dafa open_app/
                        // open_url chala do (app samne nahi hai to
                        // kholna hi agla step hai), loop nahi banega.
                        val repeatWouldBlock = workflowBlock != null ||
                            (!perSiteAllows &&
                                GeminiLiveProtocol.shouldBlockRepeat(
                                    call.name,
                                    toolSuccessCounts[call.name] ?: 0,
                                    signatureSuccessCounts[sig] ?: 0,
                                    taskInstruction,
                                ))
                        val blocksSoFar = repeatBlockCounts[sig] ?: 0
                        val breakRepeatLoop = repeatWouldBlock &&
                            blocksSoFar >= 2 &&
                            call.name in setOf("open_app", "open_url")
                        if (repeatWouldBlock && !breakRepeatLoop) {
                            repeatBlockCounts.merge(sig, 1, Int::plus)
                        }
                        if (breakRepeatLoop) {
                            repeatBlockCounts.remove(sig)
                            toolSuccessCounts.remove(call.name)
                            signatureSuccessCounts.remove(sig)
                            GeminiLiveLog.log(
                                "Repeat guard loop toda: ${call.name} " +
                                    "teesri dafa chala diya, agla step",
                            )
                        }
                        var result = if (breakRepeatLoop) {
                            executeTool(call.name, call.args)
                        } else if (workflowBlock != null) {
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
                        val toolSucceeded = call.name != "done" &&
                            !rawResult.contains("fail", ignoreCase = true) &&
                            !rawResult.contains("NAHI MILA") &&
                            !rawResult.contains("NAHI KIYA") &&
                            !rawResult.contains("VERIFY NAHI HUA") &&
                            !rawResult.contains("APNI APP MAT KHOLO") &&
                            !rawResult.contains("APNI APP SAMNE HAI") &&
                            !rawResult.startsWith("error")
                        val repeatBlocked =
                            rawResult.startsWith("YE HO CHUKA HAI")
                        // HAR TOOL KE BAAD fresh screen toolResponse ke
                        // sath: diff note (naya option/dialog wazeh) +
                        // compact nayi list, model ko wait na karna pade.
                        if (call.name != "done" &&
                            call.name != "get_screen_elements"
                        ) {
                            result = appendFreshScreen(rawResult)
                        }
                        if (toolSucceeded && !repeatBlocked) {
                            successfulActionsThisTask++
                            toolSuccessCounts.merge(call.name, 1, Int::plus)
                            signatureSuccessCounts.merge(sig, 1, Int::plus)
                        }
                        // Ad redirect: nayi site/browser khul gaya ho to
                        // wapas ja kar asal kaam continue (deterministic).
                        maybeRecoverUnexpectedNav(call.name)?.let { note ->
                            result = "$result\n$note"
                        }
                        // CHECKPOINT: ho chuka step yaad rakho taake ad
                        // ke baad start se repeat na ho.
                        if (toolSucceeded && !repeatBlocked) {
                            val cp = GeminiLiveProtocol.checkpointForTool(
                                call.name, call.args.toString(),
                                result.substringBefore(
                                    "\n--- SCREEN CHANGE ---",
                                ).substringBefore("\n--- NAYI SCREEN ---"),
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
                            }
                        }
                        if (toolSucceeded && !repeatBlocked) {
                            updateSiteWorkflow(
                                call.name, call.args, siteHostBefore,
                            )
                        }
                        recentToolSignatures.add(
                            GeminiLiveProtocol.toolSignature(
                                call.name, call.args.toString(),
                            ),
                        )
                        while (recentToolSignatures.size > 10) {
                            recentToolSignatures.removeAt(0)
                        }
                        if (GeminiLiveProtocol.detectStepLoop(
                                recentToolSignatures.toList(),
                                adRecoveriesThisTask,
                            )
                        ) {
                            GeminiLiveLog.log(
                                "Ad trap loop pehchana: wahi step repeat, " +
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
                        lastActivityMs = System.currentTimeMillis()
                        lastToolWasOpenApp = call.name == "open_app"
                        // Done ke baad frame bhi nahi: wahi frame model
                        // ko dobara 'music chala diya hai' bulwata tha.
                        frameAfterTool = call.name != "done"
                        if (call.name == "done" &&
                            !result.startsWith("DONE NAHI")
                        ) {
                            setTaskActive(false)
                            actionTaskActive = false
                            taskCompletedAtMs =
                                System.currentTimeMillis()
                            nudgesUsed =
                                GeminiLiveProtocol.MAX_NUDGES_PER_TASK
                            frameAfterTool = false
                            frameExplicitCheck = false
                            lastScreenChangeMs = 0L
                            // 1.2.9: done par purani state saaf,
                            // agla task fresh checklist se.
                            resetTaskState()
                            GeminiLiveLog.log(
                                "Task mukammal (done tool). Ab khamoshi: " +
                                    "watchdog/screen-push/frame band jab " +
                                    "tak user naya task na bolay.",
                            )
                        }
                        if (toolSucceeded) {
                            consecutiveToolFailures = 0
                        } else if (call.name != "done") {
                            consecutiveToolFailures++
                        }
                        lastToolResult = "${call.name}: $result"
                        stepsDone.add(lastToolResult)
                        trajectory.add(
                            GeminiLiveProtocol.trajectoryStep(
                                call.name, toolSucceeded,
                                result.substringBefore("\n").take(70),
                            ),
                        )
                        while (trajectory.size > 12) {
                            trajectory.removeAt(0)
                        }
                        if (call.name != "done" &&
                            GeminiLiveProtocol.shouldReflect(
                                consecutiveToolFailures,
                            )
                        ) {
                            GeminiLiveLog.log(
                                "Reflection: " +
                                    "$consecutiveToolFailures fail, " +
                                    "dusra rasta hidayat bheji",
                            )
                            result = result + "\n" +
                                GeminiLiveProtocol.reflectionAdvice(
                                    taskInstruction,
                                    trajectory.toList(),
                                    checkpoints,
                                )
                        } else if (call.name != "done" &&
                            trajectory.size % 5 == 0
                        ) {
                            GeminiLiveProtocol.trajectorySummary(
                                trajectory.toList(),
                            )?.let { result = result + "\n" + it }
                        }
                        while (stepsDone.size > 12) stepsDone.removeAt(0)
                        val toolMs = System.currentTimeMillis() - started
                        turnToolLatencies.add(toolMs)
                        GeminiLiveLog.log(
                            "Tool ${call.name} -> $result [${toolMs}ms]",
                        )
                        webSocket?.send(
                            GeminiLiveProtocol.toolResponse(call.id, call.name, result),
                        )
                        // MODEL AUTO-SWITCH: atak jaye/fail repeat ho
                        // to khud dusra model, kaam wahin se continue.
                        if (taskActive &&
                            GeminiLiveProtocol.shouldSwitchModel(
                                consecutiveToolFailures,
                                doneRejectsThisTask,
                                modelSwitchesThisTask,
                            )
                        ) {
                            modelSwitchesThisTask++
                            consecutiveToolFailures = 0
                            doneRejectsThisTask = 0
                            val oldModel = model
                            model = GeminiLiveProtocol
                                .alternateModel(model)
                            resumptionHandle = null
                            getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                                .remove(KEY_RESUMPTION_HANDLE)
                                .remove(KEY_RESUMPTION_AT)
                                .apply()
                            setupTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                            setupStage = 0
                            setupDone.set(false)
                            GeminiLiveLog.log(
                                "Model auto-switch: $oldModel atak gaya, " +
                                    "ab $model par session switch karke " +
                                    "kaam continue (user ko end par " +
                                    "bataya jayega)",
                            )
                            socketGeneration.incrementAndGet()
                            runCatching { webSocket?.close(1000, "model switch") }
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
                        // checklist mein judti jayen, process ruke nahi.
                        val firstClause = GeminiLiveProtocol
                            .firstTaskClause(userSpeechBuffer)
                        if (firstClause != null &&
                            firstClause != streamedFirstClause
                        ) {
                            streamedFirstClause = firstClause
                            GeminiLiveLog.log(
                                "Compound streaming: pehli line par " +
                                    "kaam shuru: $firstClause",
                            )
                            webSocket?.send(
                                GeminiLiveProtocol.clientContentTurn(
                                    "PEHLA STEP FORAN SHURU KARO: " +
                                        firstClause + ". User abhi " +
                                        "baaki lines bol raha hai, " +
                                        "wo checklist mein judti " +
                                        "jayengi. Pehla step khatam " +
                                        "karke rukna mat, agli line ka " +
                                        "kaam continue rakho.",
                                ),
                            )
                        }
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
                        // nayi baat aye to queued purane tools cancel,
                        // correction foran apply, busy nahi rehna.
                        if (taskActive && taskInstruction.isNotBlank() &&
                            userSpeechBuffer != taskInstruction &&
                            !taskInstruction.contains(userSpeechBuffer) &&
                            !userSpeechBuffer.startsWith(taskInstruction) &&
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
                            // ROKO + NAYA KAAM: purana foran band, queued
                            // tools skip, checkpoint clear, naya shuru.
                            pendingCorrection = newTaskAfterStop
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
                            resetTaskState()
                            taskInstruction = newTaskAfterStop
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
                            pendingCorrection = userSpeechBuffer
                            correctionInterruptUntilMs =
                                System.currentTimeMillis() + 4000
                            resetTaskState()
                            setTaskActive(false)
                            actionTaskActive = false
                        } else if (userSpeechBuffer.isNotBlank()) {
                            if (!taskActive ||
                                taskInstruction != userSpeechBuffer
                            ) {
                                GeminiLiveLog.log(
                                    "Task active: ${userSpeechBuffer.take(120)}",
                                )
                            }
                            // Naya task (purane ka fragment/continuation
                            // nahi) ya pehla task: purani state saaf.
                            // Fragment par reset karne se counts mit
                            // jate thay aur repeat guard loop banta tha.
                            val isContinuation =
                                taskInstruction.isNotBlank() &&
                                    (userSpeechBuffer.startsWith(
                                        taskInstruction.take(24),
                                    ) || taskInstruction.startsWith(
                                        userSpeechBuffer.take(24),
                                    ))
                            if (taskInstruction != userSpeechBuffer &&
                                !isContinuation
                            ) {
                                resetTaskState(clearInstruction = false)
                                GeminiLiveLog.log(
                                    "Naya task: purani checklist/state " +
                                        "saaf kar di",
                                )
                            }
                            // Sirf sawal-jawab ho to action task nahi:
                            // watchdog/screen-push band, jawab ek dafa,
                            // phir khamoshi (repeat ki jad yahi thi).
                            actionTaskActive =
                                GeminiLiveProtocol.isActionTask(
                                    userSpeechBuffer,
                                )
                            if (taskInstruction != userSpeechBuffer) {
                                taskStartedMs = System.currentTimeMillis()
                            }
                            taskInstruction = userSpeechBuffer
                            // Relevant knowledge chunk task ke hisaab se
                            if (userSpeechBuffer != lastKnowledgeTask) {
                                lastKnowledgeTask = userSpeechBuffer
                                val kb = GeminiLiveProtocol
                                    .selectKnowledge(userSpeechBuffer)
                                if (kb.isNotBlank()) {
                                    GeminiLiveLog.log(
                                        "Knowledge chunk bheja task ke liye",
                                    )
                                    webSocket?.send(
                                        GeminiLiveProtocol
                                            .clientContentContext(kb),
                                    )
                                }
                            }
                            setTaskActive(actionTaskActive)
                            updateProcessingText()
                            nudgesUsed = 0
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
                        if (silentMode) {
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
                                        "mat bolo. Download hai to " +
                                        "playbook: " +
                                        "Chrome download site khud " +
                                        "dhundo, link paste, quality, " +
                                        "download, wait_for_download " +
                                        "verify. Abhi agla tool call " +
                                        "karo, bolo mat.",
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
                    if (!actionTaskActive) {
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
                    if (userSpeechBuffer.isNotBlank()) {
                        lastUserInstruction = userSpeechBuffer
                        userSpeechBuffer = ""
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
                                // 24kHz PCM16 mono = 48 bytes/ms of speech.
                                modelSpeakingUntilMs = maxOf(
                                    modelSpeakingUntilMs,
                                    System.currentTimeMillis(),
                                ) + pcm.size / 48
                            }
                            lastActivityMs = System.currentTimeMillis()
                            // Silent default: model ki awaz local
                            // MUTE, speaker par kuch nahi jayega.
                            if (!silentMode) {
                                audioExecutor.execute {
                                    runCatching {
                                        audioTrack?.write(pcm, 0, pcm.size)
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
                if (!setupDone.get() && running.get() && !userStopped) {
                    val code = when {
                        errStatus.contains("RESOURCE_EXHAUSTED", ignoreCase = true) -> 429
                        errStatus.contains("UNAUTHENTICATED", ignoreCase = true) -> 401
                        errStatus.contains("PERMISSION_DENIED", ignoreCase = true) -> 403
                        else -> 400
                    }
                    setupTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                    socketGeneration.incrementAndGet()
                    runCatching { webSocket?.cancel() }
                    handleConnectionLost(httpCode = code, closeCode = null, reason = errMsg)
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
                MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, 6400),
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
            // NS/AGC double processing soft speech kha jata tha
            // (voice recognition bohat kharab report). VOICE_
            // RECOGNITION source + mild cleaner hi best hai;
            // echo ke liye AEC + mic gate barkarar.
            val ns: NoiseSuppressor? = null
            // AGC: door/qareeb ki awaz ek level par. VOICE_COMMUNICATION
            // source + AEC (speaker echo reference) + NS + AGC, upar
            // software AudioCleaner background dabata hai.
            val agc: AutomaticGainControl? = null
            val cleaner = GeminiLiveProtocol.AudioCleaner()
            GeminiLiveLog.log(
                "Mic saaf awaz: AEC=${if (aec != null) "on" else "n/a"} " +
                    "NS=${if (ns != null) "on" else "n/a"} " +
                    "AGC=${if (agc != null) "on" else "n/a"} " +
                    "cleaner=on gate=${if (micGate.enabled) "on" else "off"} " +
                    "(speaker awaz user nahi samjhi jayegi)",
            )
            record.startRecording()
            val buffer = ByteArray(640) // 20ms, kam latency, pehle alfaaz saaf
            var wasGated = false
            // Song/media chalte hue sunna: gate sirf model ki awaz par
            // hai, song par mic kabhi band nahi. Lekin tez song mein
            // user ki awaz dab jati thi (AEC/NS + server VAD), is liye
            // user bolay to song duck (volume kam) karke suno.
            val audioManager = getSystemService(AudioManager::class.java)
            var duckRequest: AudioFocusRequest? = null
            var duckUntilMs = 0L
            var musicWasActive = false
            var lastMusicCheckMs = 0L
            var musicActive = false
            var loudOverMusic = 0
            val musicMicGate = GeminiLiveProtocol.MusicMicGate()
            // Gate khulne se pehle ke alfaaz: pre-roll ring.
            val musicPreRoll = ArrayDeque<ByteArray>()
            var musicGateWasOpen = false
            while (running.get()) {
                val read = record.read(buffer, 0, buffer.size)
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
                val cleaned = if (read > 0) {
                    cleaner.process(buffer, read, musicActive = musicActive)
                } else buffer
                if (read > 0 && !setupDone.get()) {
                    // Connect ke doran boli baat buffer mein, setupComplete
                    // par flush hogi — start ke alfaaz zaya nahi honge.
                    micBuffer.add(cleaned)
                }
                if (read > 0 && setupDone.get()) {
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
                        audioExecutor.execute {
                            runCatching {
                                audioTrack?.pause(); audioTrack?.flush()
                                audioTrack?.play()
                            }
                        }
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
                            musicPreRoll.addLast(cleaned.copyOf(read))
                            while (musicPreRoll.size > 6) {
                                musicPreRoll.removeFirst()
                            }
                            // Silence bhejo, stream zinda, VAD saaf.
                            webSocket?.send(
                                GeminiLiveProtocol.realtimeAudio(
                                    Base64.encodeToString(
                                        ByteArray(read), Base64.NO_WRAP,
                                    ),
                                ),
                            )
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
                            Build.VERSION.SDK_INT >= 26
                        ) {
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
                        val chunk = cleaned
                        webSocket?.send(
                            GeminiLiveProtocol.realtimeAudio(
                                Base64.encodeToString(chunk, Base64.NO_WRAP),
                            ),
                        )
                    }
                }
            }
            runCatching { aec?.release() }
            runCatching { ns?.release() }
            runCatching { agc?.release() }
            runCatching { record.stop(); record.release() }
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
            while (running.get()) {
                // Event-driven: accessibility window/content event aye to
                // foran snapshot, warna 300ms par check. Har 50ms poora
                // element tree scan karna slow tha.
                Thread.sleep(GeminiLiveProtocol.FRAME_POLL_MS)
                if (!setupDone.get()) continue
                // AD SITE INSTANT CUT: har poll par foreground
                // package check (tool na chal raha ho); ad/browser/Play Store
                // redirect aate hi foran back.
                if (taskActive && !confirmDialogOpen && !toolRunning && !adRecoveryRunning) {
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
                if (taskActive && !toolRunning && !adRecoveryRunning &&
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
                if (!screenEventDirty && !frameAfterTool &&
                    !frameExplicitCheck &&
                    checkNow - lastSnapshotCheckMs < 80
                ) {
                    continue
                }
                screenEventDirty = false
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
                if (!GeminiLiveProtocol.shouldSendFrame(
                        frameMode, changed, now - lastSentMs, afterTool,
                        explicit, taskActive,
                    )
                ) {
                    if (changed) { skippedThisMinute++; framesSkipped++ }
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
                val capture = captureAnnotatedJpeg(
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
                // Purani queue drop: socket queue bhari ho to ye
                // frame mat bhejo, agla LATEST frame jayega.
                // Queue mein para purana frame hi screen late
                // karta tha.
                val queueBytes = runCatching {
                    webSocket?.queueSize() ?: 0L
                }.getOrDefault(0L)
                if (queueBytes > 262_144L) {
                    GeminiLiveLog.log(
                        "Frame drop: socket queue ${queueBytes}B " +
                            "bhari hai, purana frame chhoda, " +
                            "latest aglay second jayega",
                    )
                    lastSentMs = now
                    skippedThisMinute++; framesSkipped++
                    continue
                }
                frameAfterTool = false
                frameExplicitCheck = false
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
                if (toolRunning || awaitingUserAnswer) continue
                // Done ho chuka aur user ne us ke baad kuch nahi bola:
                // watchdog kabhi na jagaye (music chal raha ho tab bhi).
                if (taskCompletedAtMs > lastUserSpeechMs) continue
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
                    ) && !toolRunning &&
                    currentPackage()?.lowercase()
                        ?.contains("youtube") == true &&
                    playSearchDoneForTask !=
                        taskInstruction.lowercase()
                ) {
                    // Serena Safari wala rukna: open_app ke baad
                    // model search hi na kare to code khud search
                    // icon + query submit + play karega.
                    toolRunning = true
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
                        toolRunning = false
                    }
                }
                if (GeminiLiveProtocol.isPlayCommand(
                        taskInstruction,
                    ) && !toolRunning &&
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
                    if (cand0 != null) {
                        toolRunning = true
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
                            toolRunning = false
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
                webSocket?.send(
                    GeminiLiveProtocol.clientContentTurn(
                        GeminiLiveProtocol.continuationMessage(
                            taskInstruction, stepsDone.toList(), elements,
                            checkpoints,
                        ) + playNote,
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

    private fun captureAnnotatedJpeg(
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
            // Pehle scale, phir marks: pehle annotate karke downscale
            // karne se number/box patlay aur dhundlay ho jate thay.
            // Marks sirf list wale top-40, saaray nahi (overlap/clutter).
            val outBitmap = if (bitmap.width > targetWidth) {
                val h = (targetWidth.toFloat() * bitmap.height / bitmap.width)
                    .toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bitmap, targetWidth, h, true)
                    .also { scaled = it }
            } else bitmap
            val marks = GeminiLiveProtocol.marksIndices(
                summaries(snapshot),
                max = GeminiLiveProtocol.elementListCap(
                    GeminiLiveProtocol.isBrowserPackage(currentPackage()),
                    compact = false,
                ),
            )
            annotateFrame(
                outBitmap,
                snapshot.filter { it.index in marks },
            )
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

    /** Draw numbered boxes on the frame copy only; the real screen is untouched. */
    private fun annotateFrame(bitmap: Bitmap, snapshot: List<SnapshotElement>) {
        val canvas = Canvas(bitmap)
        val boxPaint = Paint().apply {
            color = Color.rgb(0, 230, 170)
            style = Paint.Style.STROKE
            strokeWidth = 3f
            isAntiAlias = true
        }
        val labelBg = Paint().apply { color = Color.rgb(0, 230, 170) }
        val textPaint = Paint().apply {
            color = Color.WHITE
            textSize = 19f
            isFakeBoldText = true
            isAntiAlias = true
        }
        for (el in snapshot) {
            val r = GeminiLiveProtocol.scaleRect(
                el.intRect(), screenW, screenH, bitmap.width, bitmap.height,
            )
            if (r.right - r.left < 4 || r.bottom - r.top < 4) continue
            canvas.drawRect(
                r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat(),
                boxPaint,
            )
            val label = el.index.toString()
            val textW = textPaint.measureText(label)
            val labelH = 24
            val labelTop = (r.top - labelH).coerceAtLeast(0)
            canvas.drawRect(
                r.left.toFloat(), labelTop.toFloat(),
                r.left + textW + 8f, labelTop + labelH.toFloat(), labelBg,
            )
            canvas.drawText(label, r.left + 4f, labelTop + 18f, textPaint)
        }
    }

    private fun captureFrameBitmap(): Bitmap? = synchronized(frameLock) {
        val image = runCatching { imageReader?.acquireLatestImage() }.getOrNull()
            ?: return null
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width
            val bitmap = Bitmap.createBitmap(
                image.width + rowPadding / pixelStride, image.height,
                Bitmap.Config.ARGB_8888,
            )
            bitmap.copyPixelsFromBuffer(buffer)
            if (rowPadding == 0) return bitmap
            val cropped = Bitmap.createBitmap(bitmap, 0, 0, image.width, image.height)
            // Mutable copy so Canvas annotation works on it.
            val mutable = cropped.copy(Bitmap.Config.ARGB_8888, true)
            cropped.recycle()
            bitmap.recycle()
            return mutable
        } catch (e: Exception) {
            return null
        } finally {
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

    /**
     * Flatten the element tree (getVisibleElements returns ROOTS only; indices are
     * assigned to every node) and keep interactive elements. This was the tap bug:
     * the model saw overlay numbers that the old root-only lookup never found.
     */
    private fun captureSnapshot(): List<SnapshotElement> {
        // Speed: 120ms ke andar dobara poora tree scan nahi, jab tak
        // screen event na aya ho. Tool chain mein ye bar bar hota tha.
        val now = System.currentTimeMillis()
        if (!screenEventDirty && snapshotCache.isNotEmpty() &&
            now - snapshotCacheAtMs < 40
        ) return snapshotCache
        val fresh = captureSnapshotFresh()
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
            try {
                node.children.forEach { collect(it) }
            } finally {
                visited.remove(node)
            }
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
                    isCameraFlipLabelled(it) || isWebSignalLabelled(it))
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

    private fun isInteractive(el: ElementNode): Boolean {
        val n = el.nodeInfo
        return n.isClickable || n.isLongClickable || n.isCheckable ||
            n.isEditable || n.isScrollable
    }

    /**
     * Website div button (1.2.5): clickable mark nahi hota lekin
     * label action wala aur size button jaisa hai. Sirf browser mein,
     * warna har app ki heading list mein bhar jayegi. Tap is par
     * coordinate gesture se hoga (performTap).
     */
    private fun isWebActionLabelled(el: ElementNode): Boolean {
        if (!GeminiLiveProtocol.isBrowserPackage(
                el.nodeInfo.packageName?.toString(),
            )
        ) return false
        val n = el.nodeInfo
        if (n.isEditable || n.isScrollable) return false
        val r = el.rect
        if (r.width() !in 50..(screenW * 0.98).toInt() ||
            r.height() !in 26..300
        ) return false
        return GeminiLiveProtocol.isWebActionLabel(
            elementLabel(el), el.className,
        )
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
        return n.rangeInfo != null || cls.contains("seekbar") ||
            cls.contains("slider") || hay.contains("slider") ||
            n.actionList.any {
                it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id
            }
    }

    private fun rangePercentOf(el: ElementNode): Int? {
        val ri = el.nodeInfo.rangeInfo ?: return null
        return GeminiLiveProtocol.rangePercent(ri.min, ri.max, ri.current)
    }

    /** Own text, else first descendant text (icon buttons label their child). */
    private fun elementLabel(el: ElementNode): String {
        val own = el.text.trim()
        val classShort = el.className.substringAfterLast('.')
        if (own.isNotEmpty() && own != classShort) return own
        val queue = ArrayDeque(el.children)
        while (queue.isNotEmpty()) {
            val child = queue.removeFirst()
            val t = child.text.trim()
            if (t.isNotEmpty() && t != child.className.substringAfterLast('.')) return t
            queue.addAll(child.children)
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
            clickable = it.node.nodeInfo.isClickable,
            hint = it.node.nodeInfo.hintText?.toString(),
            inputType = it.node.nodeInfo.inputType,
            checkable = it.node.nodeInfo.isCheckable,
            checked = it.node.nodeInfo.isChecked,
            rangePercent = rangePercentOf(it.node),
            webAction = isWebActionLabelled(it.node),
            enabled = it.node.nodeInfo.isEnabled,
        )
    }

    private fun elementListText(snapshot: List<SnapshotElement>): String =
        GeminiLiveProtocol.formatElements(
            summaries(snapshot),
            maxItems = GeminiLiveProtocol.elementListCap(
                GeminiLiveProtocol.isBrowserPackage(currentPackage()),
                compact = false,
            ),
            screenW = screenW, screenH = screenH,
        )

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
        val snapshot = runCatching { captureSnapshot() }
            .getOrDefault(emptyList())
        if (snapshot.isEmpty()) return result
        val sums = summaries(snapshot)
        val diff = GeminiLiveProtocol.diffElements(
            lastKnownSummaries, sums, screenW, screenH,
        )
        val note = GeminiLiveProtocol.screenChangeNote(diff, screenW, screenH)
        if (note != null) {
            GeminiLiveLog.log(
                "Screen change (tool ke baad): " +
                    note.replace("\n", " | ").take(220),
            )
            if (diff.centerDialog != null) {
            }
            lastScreenChangeMs = System.currentTimeMillis()
        }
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
        val visionNote =
            GeminiLiveProtocol.sparseTreeVisionNote(snapshot.size)
        if (visionNote != null) {
            frameExplicitCheck = true
            GeminiLiveLog.log(
                "Vision fallback: sparse tree " +
                    "elements=${snapshot.size}, detail frame",
            )
        }
        val withNotes = listOfNotNull(result, hint, siteNote, visionNote)
            .joinToString("\n")
        return GeminiLiveProtocol.toolResultWithScreen(
            withNotes,
            note, compactListText(sums),
        )
    }

    /** Task-active screen change: silent diff push, debounce caller par. */
    private fun pushScreenChange(snapshot: List<SnapshotElement>) {
        if (!running.get() || userStopped || !setupDone.get()) return
        val sums = summaries(snapshot)
        val diff = GeminiLiveProtocol.diffElements(
            lastKnownSummaries, sums, screenW, screenH,
        )
        val note = GeminiLiveProtocol.screenChangeNote(diff, screenW, screenH)
        lastKnownSummaries = sums
        lastScreenPushMs = System.currentTimeMillis()
        if (note == null) {
            // Latest list foran: diff note na ho tab bhi model ke
            // paas purane naam na rahen. Sirf latest snapshot jata
            // hai, beech wali purani queue drop (debounce caller).
            webSocket?.send(
                GeminiLiveProtocol.clientContentContext(
                    "[latest screen - purani list/naam bhool jao, " +
                        "yehi ab ki screen hai, jawab narrate mat " +
                        "karo]\n" + compactListText(sums),
                ),
            )
            return
        }
        GeminiLiveLog.log(
            "Screen change push: " + note.replace("\n", " | ").take(220),
        )
        if (diff.centerDialog != null) {
        }
        webSocket?.send(
            GeminiLiveProtocol.clientContentContext(
                "[screen change - task jari hai, jawab narrate mat karo, " +
                    "naya option agla step hai to foran wahi tap karo]\n" +
                    note + "\n" + compactListText(sums),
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

    /** Hash of what is on screen now, to verify a tap actually did something. */
    private fun screenHash(): Int {
        val pkg = runCatching {
            MobilerunAccessibilityService.getInstance()?.getPhoneState()?.packageName
        }.getOrNull().orEmpty()
        val list = runCatching { elementListText(captureSnapshot()) }.getOrDefault("")
        return (pkg + "|" + list).hashCode()
    }

    // ---- Tools ----

    /**
     * Type/paste/search se pehle foreground verify: matluba app
     * samne na ho to pehle wahan jao. Random search bar (battery/
     * settings) mein paste kabhi nahi. Null = aage barho.
     */
    private fun foregroundGuard(toolName: String): String? {
        if (toolName !in setOf(
                "type_text", "paste", "press_enter", "ime_action",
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
            while (System.currentTimeMillis() < deadline) {
                if (GeminiLiveProtocol.samePackage(currentPackage(), expected)) break
                Thread.sleep(50)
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


    /** Media asal chal raha hai: playback configs + isMusicActive + Pause icon. */
    private fun mediaPlayingState(): Pair<Boolean, String> {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val music = am?.isMusicActive == true
        var configActive = false
        if (Build.VERSION.SDK_INT >= 26) {
            configActive = runCatching {
                am?.activePlaybackConfigurations?.any { cfg ->
                        cfg.audioAttributes.usage in setOf(
                            AudioAttributes.USAGE_MEDIA,
                            AudioAttributes.USAGE_GAME,
                            AudioAttributes.USAGE_UNKNOWN,
                        )
                } == true
            }.getOrDefault(false)
        }
        val labels = runCatching {
            captureSnapshot().map { it.label }
        }.getOrDefault(emptyList())
        val playing = GeminiLiveProtocol.inferMediaPlaying(
            music || configActive, labels,
        )
        return playing to "isMusicActive=$music playbackCfg=$configActive " +
            "pauseIcon=${labels.any { it.trim().equals("pause", true) }}"
    }



    /**
     * Play task YouTube khulne ke baad atka ho (search hi nahi
     * hua) to code khud: search icon tap, query type+submit,
     * phir deterministic play. Model ke wait par rukna nahi.
     */
    private fun deterministicPlaySearchStart(): String {
        val task = taskInstruction.ifBlank { lastUserInstruction }
        val query = GeminiLiveProtocol.playQuery(task)
        if (query.isBlank()) return "query khali"
        val snap = captureSnapshotFresh()
        val searchBtn = snap.firstOrNull { e ->
            val l = e.label.lowercase()
            val v = e.node.nodeInfo.viewIdResourceName
                ?.lowercase() ?: ""
            !e.node.nodeInfo.isEditable &&
                (l == "search" || l.startsWith("search ") ||
                    v.contains("search") && !v.contains("box"))
        }
        if (searchBtn != null) {
            GeminiLiveLog.log(
                "Deterministic play search: search icon " +
                    "index=${searchBtn.index} tap, query='$query'",
            )
            performTap(searchBtn, false, "Play search icon")
            Thread.sleep(700)
        }
        // typeText submit ke baad khud deterministic play chalata hai.
        val r = typeText(query, true, true)
        return r
    }

    /**
     * PLAY hukum deterministic: search submit ke baad model ke
     * wait par nahi rukna. Results aate hi best non-ad result
     * khud tap, playing verify; na chale to play button ek dafa,
     * phir back karke dusra result. "play Safari" par sirf
     * search karke atakna yahin khatam hota hai.
     */
    private fun deterministicPlayAfterSearch(
        typedText: String, searchSubmitted: Boolean = false,
    ): String {
        val task = taskInstruction.ifBlank { lastUserInstruction }
        if (!GeminiLiveProtocol.isPlayCommand(task)) return ""
        val pkg = currentPackage()?.lowercase() ?: ""
        // Sirf YouTube/YouTube Music ke andar; Chrome search
        // results par galti se tap kabhi nahi.
        if (!pkg.contains("youtube")) return ""
        val query = GeminiLiveProtocol.playQuery(task, typedText)
        if (query.isBlank()) return ""
        // Search submit hue baghair home feed se candidate tap
        // kabhi nahi (Tap K par Mix wala galat candidate yahi tha).
        if (!searchSubmitted &&
            playSearchDoneForTask != task.lowercase()
        ) return ""
        playSearchDoneForTask = task.lowercase()
        playSearchSubmittedAtMs = System.currentTimeMillis()
        playSearchQuery = query
        GeminiLiveLog.log(
            "Deterministic play: query='$query' pkg=$pkg, " +
                "results ka wait karke best result khud tap karunga",
        )
        // Results load honay ka wait (max ~6s), candidate milte hi
        // foran tap, 5s watchdog ka wait kabhi nahi.
        var candidates: List<GeminiLiveProtocol.ElementSummary> =
            emptyList()
        var enterRetried = false
        val startedAt = System.currentTimeMillis()
        val deadline = startedAt + 6000
        while (System.currentTimeMillis() < deadline && running.get()) {
            lastActivityMs = System.currentTimeMillis()
            val snap = captureSnapshotFresh()
            val sums = summaries(snap)
            val rawCandidates = GeminiLiveProtocol.pickPlayResults(
                sums, query, limit = 3,
            )
            candidates = rawCandidates.filter { cand ->
                val key = task.lowercase() + "|" +
                    cand.label.lowercase().trim()
                val at = playAttemptedAt[key] ?: 0L
                System.currentTimeMillis() - at > 60000
            }
            if (candidates.isNotEmpty()) break
            // Results hain lekin sab try ho chuke: 6s wait bekaar.
            if (rawCandidates.isNotEmpty()) break
            // Enter asal mein laga hi nahi tha (suggestions/search
            // field abhi samne hai): code khud ek dafa enter dabaye,
            // model ka URL tap + 5s wait wala chakkar khatam.
            if (!enterRetried &&
                System.currentTimeMillis() - startedAt > 1200
            ) {
                val stillSearching = sums.any {
                    it.editable && it.label.contains(
                        query, ignoreCase = true,
                    )
                }
                if (stillSearching) {
                    enterRetried = true
                    GeminiLiveLog.log(
                        "Deterministic play: search submit nahi " +
                            "hua tha, code khud enter daba raha hai",
                    )
                    pressEnter("search")
                    continue
                }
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
            if (!running.get()) break
            val snap = captureSnapshotFresh()
            val element = snap.firstOrNull { it.index == cand.index }
                ?: snap.firstOrNull {
                    it.label.equals(cand.label, ignoreCase = true)
                } ?: continue
            val key = task.lowercase() + "|" +
                cand.label.lowercase().trim()
            playAttemptedAt[key] = System.currentTimeMillis()
            GeminiLiveLog.log(
                "Deterministic play attempt ${attempt + 1}: " +
                    "index=${element.index} '${element.label}' tap",
            )
            val tapResult = performTap(
                element, false, "Deterministic play result",
            )
            // Video khulne + autoplay ka wait, media state verify.
            var playing = false
            var evidence = ""
            val playDeadline = System.currentTimeMillis() + 4000
            while (System.currentTimeMillis() < playDeadline) {
                lastActivityMs = System.currentTimeMillis()
                val state = mediaPlayingState()
                playing = state.first
                evidence = state.second
                if (playing) break
                Thread.sleep(400)
            }
            if (!playing) {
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
                    performTap(playBtn, false, "Deterministic play button")
                    val retryDeadline =
                        System.currentTimeMillis() + 3000
                    while (System.currentTimeMillis() < retryDeadline) {
                        val state = mediaPlayingState()
                        playing = state.first
                        evidence = state.second
                        if (playing) break
                        Thread.sleep(400)
                    }
                }
            }
            if (playing) {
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
            if (attempt < candidates.lastIndex) {
                GestureController.performGlobalAction(
                    AccessibilityService.GLOBAL_ACTION_BACK,
                )
                Thread.sleep(900)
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
        val name = query.lowercase().replace(Regex("[^a-z0-9]+"), "-")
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
            val sources = mutableListOf<Pair<String, List<String>>>()
            // 1) GifSnap: free no-key animated GIF search.
            runCatching {
                val q = java.net.URLEncoder.encode(variant, "UTF-8")
                val json = httpGetText(
                    "https://gifsnap.com/api/v1/gifs/search" +
                        "?q=$q&page=1&limit=25")
                sources.add("gifsnap" to
                    GeminiLiveProtocol.parseGifSnapUrls(json))
            }.onFailure {
                GeminiLiveLog.log("Show GIF gifsnap fail " +
                    "'$variant': ${it.message}")
            }
            // 2) Openverse extension=gif (pehle filter hi nahi tha).
            runCatching {
                val q = java.net.URLEncoder.encode(variant, "UTF-8")
                val json = httpGetText(
                    "https://api.openverse.org/v1/images/?q=$q" +
                        "&extension=gif&filter_dead=false" +
                        "&page_size=20")
                sources.add("openverse" to
                    GeminiLiveProtocol.parseOpenverseGifUrls(json))
            }.onFailure {
                GeminiLiveLog.log("Show GIF openverse fail " +
                    "'$variant': ${it.message}")
            }
            // 3) Wikimedia Commons gif files.
            runCatching {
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
                    if (u.lowercase().endsWith(".gif")) urls.add(u)
                }
                sources.add("wikimedia" to urls)
            }.onFailure {
                GeminiLiveLog.log("Show GIF wikimedia fail " +
                    "'$variant': ${it.message}")
            }
            for ((source, urls) in sources) {
                GeminiLiveLog.log("Show GIF source=$source " +
                    "variant='$variant' candidates=${urls.size}")
                for (url in urls.take(8)) {
                    if (url in tried) continue
                    tried.add(url)
                    val got = runCatching {
                        httpGetBytesTyped(url, 6_000_000)
                    }.getOrNull() ?: continue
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
            conn.setRequestProperty("User-Agent", "FreePilotLive/1.2.2")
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
                    out.write(buf, 0, n)
                    if (out.size() > maxBytes) break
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
            conn.setRequestProperty("User-Agent", "FreePilotLive/1.2.2")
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
                    out.write(buf, 0, n)
                    if (out.size() > maxBytes) break
                }
                return out.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Quiz mode (1.2.8): fresh snapshot latest options, Decisions
     * API gemini-decision-2 probability, confidence zyada ho to
     * sahi option tap + select verify, kam ho to ask_user ruk kar
     * pooche, guess kabhi nahi. Log probability/confidence.
     */
    private fun solveQuizTool(questionHint: String): String {
        val snapshot = captureSnapshotFresh()
        snapshotCache = snapshot
        snapshotCacheAtMs = System.currentTimeMillis()
        val sums = summaries(snapshot)
        val options = GeminiLiveProtocol.quizOptionCandidates(sums)
        if (options.size < 2) {
            GeminiLiveLog.log(
                "Quiz mode: options ${options.size} mile, " +
                    "sawal screen par saaf nahi",
            )
            return "QUIZ OPTIONS NAHI MILE: screen par kam az " +
                "kam 2 options nahi dikhe. Scroll karke sawal+" +
                "options poori screen par lao, phir solve_quiz " +
                "dobara call karo. Guess tap mat karo."
        }
        GeminiLiveLog.log(
            "Quiz mode: ${options.size} options latest list se: " +
                options.joinToString(", ") {
                    "${it.index}:'${it.label.take(40)}'"
                },
        )
        if (apiKey.isBlank()) {
            return askUserTool(
                "Quiz ka sahi jawab konsa hai? API key nahi hai, " +
                    "guess nahi karunga.",
                options.joinToString(", ") { it.label },
            )
        }
        val frame = captureAnnotatedJpeg(snapshot, 900, 70)
        val b64 = (frame as? FrameCaptureResult.Encoded)?.let {
            Base64.encodeToString(it.jpeg, Base64.NO_WRAP)
        }
        val body = GeminiLiveProtocol.quizDecisionRequest(
            taskInstruction.ifBlank { lastUserInstruction },
            questionHint, options, b64,
        )
        val pick = runCatching {
            val client = OkHttpClient.Builder()
                .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                .build()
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
                        "Quiz Decision API fail HTTP ${resp.code}",
                    )
                    return@use null
                }
                val parsed = GeminiLiveProtocol
                    .parseDecisionPick(text, "quiz")
                val probText = options.joinToString(", ") { o ->
                    "${o.index}:'${o.label.take(30)}'=" +
                        "%.2f".format(
                            parsed?.probabilities?.get(o.index)
                                ?: 0.0,
                        )
                }
                GeminiLiveLog.log(
                    "Quiz Decision API: pick=${parsed?.index} " +
                        "prob=${parsed?.probability} " +
                        "conf=${parsed?.confidence} " +
                        "probabilities=[$probText] " +
                        "(${System.currentTimeMillis() - started}ms)",
                )
                parsed
            }
        }.getOrElse {
            GeminiLiveLog.log(
                "Quiz Decision API error: ${it.message}",
            )
            null
        }
        val chosen = pick?.let { pk ->
            options.firstOrNull { it.index == pk.index }
        }
        if (pick == null || chosen == null ||
            !GeminiLiveProtocol.quizDecisionShouldTap(pick)
        ) {
            val probText = options.joinToString(", ") { o ->
                "${o.label} (" + "%.0f%%".format(
                    (pick?.probabilities?.get(o.index) ?: 0.0) * 100,
                ) + ")"
            }
            GeminiLiveLog.log(
                "Quiz confidence kam: pick=${pick?.index} " +
                    "prob=${pick?.probability} " +
                    "conf=${pick?.confidence}, ask_user se pooch " +
                    "raha hun, guess tap nahi",
            )
            return askUserTool(
                "Quiz jawab pakka nahi hai (confidence kam). " +
                    "Sahi option konsa hai?",
                probText,
            ) + " Quiz probabilities: $probText"
        }
        // Tap se pehle fresh latest index verify: option ab bhi
        // wahi number/label par hai?
        val fresh = captureSnapshotFresh()
        val latest = fresh.firstOrNull {
            it.index == chosen.index &&
                it.label.equals(chosen.label, ignoreCase = true) &&
                it.node.nodeInfo.isEnabled
        } ?: fresh.firstOrNull {
            it.label.equals(chosen.label, ignoreCase = true) &&
                it.node.nodeInfo.isEnabled
        } ?: return "QUIZ PAGE BADAL GAYA: option " +
            "'${chosen.label}' latest screen par nahi mila, " +
            "purane number par tap nahi kiya. solve_quiz dobara " +
            "call karo fresh screen par."
        if (latest.index != chosen.index) {
            GeminiLiveLog.log(
                "Quiz latest index: option '${chosen.label}' " +
                    "purana ${chosen.index} ab ${latest.index} hai",
            )
        }
        val r = performTap(
            latest, false, "Quiz option ${latest.index}",
        )
        Thread.sleep(350)
        val after = summaries(captureSnapshotFresh())
        val selected = after.any {
            it.label.equals(chosen.label, ignoreCase = true) &&
                it.checked
        }
        val checkAnswer = after.firstOrNull {
            it.label.contains("check answer", ignoreCase = true)
        }
        GeminiLiveLog.log(
            "Quiz jawab tap: index=${latest.index} " +
                "'${chosen.label}' prob=${pick.probability} " +
                "conf=${pick.confidence} selectedVerify=$selected " +
                "checkAnswerEnabled=${checkAnswer?.enabled}",
        )
        return "QUIZ JAWAB: Decisions API probability " +
            "${"%.2f".format(pick.probability)} confidence " +
            "${"%.2f".format(pick.confidence)} se sahi option " +
            "${latest.index} '${chosen.label}' tap kiya: $r " +
            (if (selected) {
                "option select verify ho gaya. "
            } else {
                "select screen par verify nahi hua, fresh list " +
                    "dekh kar confirm karo. "
            }) +
            (when {
                checkAnswer == null ->
                    "Ab Next/submit enabled ho to wahi tap karo, " +
                        "phir agla sawal solve_quiz se."
                checkAnswer.enabled ->
                    "Check Answer enabled hai index " +
                        "${checkAnswer.index}, ab wahi tap karke " +
                        "result verify karo, done mat bolo pehle."
                else ->
                    "Check Answer abhi disabled hai, us par tap " +
                        "mat karo, option select dobara verify karo."
            })
    }

    /** Confusion par sawal screen box mein, guess nahi. */
    private fun askUserTool(question: String, options: String): String {
        if (question.isBlank()) return "sawal khali hai"
        awaitingUserAnswer = true
        val body = if (options.isNotBlank()) {
            question.trim() + "\n\nOptions: " + options.trim() +
                "\nBol kar jawab do."
        } else {
            question.trim() + "\n\nBol kar jawab do."
        }
        lastAnswerTitle = "Sawal"
        lastAnswerText = body
        val shown = answerBox?.show("Sawal", body, 60) == true
        GeminiLiveLog.log(
            "Ask user box: shown=$shown ${question.take(120)}")
        if (!shown) return "SAWAL BOX DISPLAY NAHI HUA: overlay " +
            "permission check karo (canDrawOverlays=" +
            Settings.canDrawOverlays(this) + "), sawal bol kar poochho: " +
            question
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
        fun rowItems(snap: List<SnapshotElement>): List<String> =
            GeminiLiveProtocol.detectChipRows(
                summaries(snap), screenW, screenH,
            ).firstOrNull()?.items?.map { it.label } ?: emptyList()
        fun swipeRowOnce(): Boolean {
            val snap = captureSnapshot()
            val rows = GeminiLiveProtocol.detectChipRows(
                summaries(snap), screenW, screenH,
            )
            val row = rows.firstOrNull { r ->
                r.index == index || r.items.any { it.index == index }
            } ?: rows.firstOrNull()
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
                Thread.sleep(350)
                val after = rowItems(captureSnapshot())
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
            cursor?.followSwipe(from.x, from.y, to.x, to.y, 340)
            val ok = dispatchGestureAwait(from.x, from.y, to.x, to.y, 340)
            Thread.sleep(350)
            val after = rowItems(captureSnapshot())
            GeminiLiveLog.log(
                "Top-nav row swipe dir=$dir rowIndex=${row?.index} " +
                    "y=${from.y} ok=$ok itemsBefore=$beforeItems " +
                    "itemsAfter=$after",
            )
            return ok && (after != beforeItems || beforeItems.isEmpty())
        }
        if (target.isNotBlank()) {
            repeat(7) { step ->
                val snap = captureSnapshot()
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
                    return "TOP-NAV CHIP '${chip.label}' mil gaya " +
                        "(${step} scroll baad) aur tap kiya: $r " +
                        "Fresh list se verify karo sahi category " +
                        "khuli, phir agla kaam karo."
                }
                if (!swipeRowOnce()) {
                    GeminiLiveLog.log(
                        "Top-nav target '$target' step=$step row " +
                            "nahi hili, retry",
                    )
                }
            }
            val items = rowItems(captureSnapshot())
            return "CHIP '$target' 7 scroll baad bhi nahi mila. " +
                "Ab dikhne wale chips: $items. Dusri direction ya " +
                "search use karo, vertical scroll mat karo."
        }
        var moved = swipeRowOnce()
        if (!moved) moved = swipeRowOnce()
        val items = rowItems(captureSnapshot())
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
        // Task link yaad rakho (paste/type/instruction se).
        val linkRegex = Regex("""https?://[^\s"'\\]+""")
        linkRegex.find(argsText)?.value?.let { taskLink = it }
        if (taskLink.isBlank()) {
            linkRegex.find(taskInstruction)?.value?.let { taskLink = it }
        }
        val host = when (toolName) {
            "open_url" -> GeminiLiveProtocol.extractHost(
                args.optString("url"),
            ) ?: hostBefore
            else -> hostBefore ?: siteHostNow()
        } ?: return
        val label = args.optString("expect", "").lowercase()
        val step = when {
            toolName in setOf("paste", "type_text") &&
                argsText.lowercase().contains("http") ->
                GeminiLiveProtocol.SiteStep.PASTE
            toolName in setOf("press_enter", "ime_action") ->
                GeminiLiveProtocol.SiteStep.SUBMIT
            toolName == "type_text" &&
                args.optBoolean("submit", false) ->
                GeminiLiveProtocol.SiteStep.SUBMIT
            toolName == "browser_menu" &&
                argsText.lowercase().let {
                    it.contains("refresh") || it.contains("reload")
                } -> GeminiLiveProtocol.SiteStep.REFRESH
            toolName in setOf("tap_element", "tap") &&
                label.contains("download") ->
                GeminiLiveProtocol.SiteStep.DOWNLOAD_CLICK
            toolName in setOf("tap_element", "tap") &&
                GeminiLiveProtocol.isSubmitLike(toolName, label) ->
                GeminiLiveProtocol.SiteStep.SUBMIT
            else -> null
        } ?: return
        siteWorkflows = GeminiLiveProtocol.recordSiteStep(
            siteWorkflows, host, step,
        )
        // type submit=true par paste+submit dono.
        if (toolName == "type_text" && args.optBoolean("submit", false) &&
            argsText.lowercase().contains("http")
        ) {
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

    /**
     * Kata hua URL (https://youtu.be/1OA...) kabhi paste/type
     * nahi hoga: taskLink/clipboard/instruction ke poore URL se
     * badlo, poora na mile to block (null).
     */
    private fun resolveExactUrlText(text: String, tool: String): String? {
        if (!GeminiLiveProtocol.isTruncatedUrl(text)) return text
        val clip = runCatching {
            getSystemService(ClipboardManager::class.java).primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        }.getOrDefault("")
        val resolved = GeminiLiveProtocol.resolveTruncatedUrlText(
            text,
            listOf(taskLink, clip, taskInstruction, lastUserInstruction),
        )
        if (resolved == null) {
            GeminiLiveLog.log(
                "Truncated URL roka ($tool): '$text' poora link " +
                    "nahi mila, copy_video_link lazmi",
            )
            return null
        }
        val url = Regex("""https?://[^\s"'<>]+""").find(resolved)?.value
        if (url != null) taskLink = url
        GeminiLiveLog.log(
            "Truncated URL theek kiya ($tool): '$text' -> " +
                "'$resolved' (${resolved.length} chars, ellipsis nahi)",
        )
        return resolved
    }

    private fun executeTool(name: String, args: JSONObject): String {
        // User khud screen touch kar raha ho to agent ke taps ruk jayen.
        val pauseLeft = userTouchPauseUntilMs - System.currentTimeMillis()
        if (pauseLeft > 0) {
            GeminiLiveLog.log("User touch: agent ${pauseLeft}ms ruk gaya")
            Thread.sleep(minOf(pauseLeft, 2000L))
        }
        toolRunning = true
        val service = MobilerunAccessibilityService.getInstance()
        return try {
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
                    captureSnapshot().firstOrNull {
                        it.index == args.optInt("index", -1)
                    }?.label ?: args.optString("expect", "")
                } else ""
                GeminiLiveProtocol.mediaRepeatBlock(
                    taskInstruction, name, mediaPlayingState().first,
                    successfulActionsThisTask, targetLabel,
                )?.let { block ->
                    GeminiLiveLog.log("Media repeat guard: $name roka")
                    return block
                }
            }
            foregroundGuard(name)?.let { return it }
            // Platform guard har raste par (1.2.6): YT download
            // task mein Insta/TikTok/Facebook saver site search
            // result tap, address-bar type/paste, kisi raste se
            // nahi khulegi. Pehle sirf open_url par guard tha.
            if (name in setOf(
                    "tap_element", "tap", "type_text", "paste",
                )
            ) {
                val targetText = when (name) {
                    "type_text", "paste" -> args.optString("text")
                    "tap_element" -> captureSnapshot().firstOrNull {
                        it.index == args.optInt("index", -1)
                    }?.label ?: args.optString("expect", "")
                    else -> {
                        val tx = GeminiLiveProtocol.relativeToPixel(
                            args.optInt("x"), screenW,
                        )
                        val ty = GeminiLiveProtocol.relativeToPixel(
                            args.optInt("y"), screenH,
                        )
                        captureSnapshot().firstOrNull {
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
            if (name in setOf("tap_element", "tap") &&
                GeminiLiveProtocol.isPlayCommand(
                    taskInstruction.ifBlank { lastUserInstruction },
                ) &&
                (currentPackage()?.lowercase()?.contains("youtube")
                    == true) &&
                System.currentTimeMillis() - playSearchSubmittedAtMs
                    in 0..90_000 &&
                !mediaPlayingState().first
            ) {
                val snap = captureSnapshot()
                val tapped = if (name == "tap_element") {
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
                        val key = taskInstruction.lowercase() + "|" +
                            cand.label.lowercase().trim()
                        System.currentTimeMillis() -
                            (playAttemptedAt[key] ?: 0L) <= 60000
                    } ?: false
                    if (!candidateAttempted) {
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
                    "take_screenshot", "paste", "tap_element", "tap",
                )
            ) {
                val tappedLabel = if (name == "tap_element") {
                    captureSnapshot().firstOrNull {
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
                if (name == "take_screenshot" || clipboardImage ||
                    (name in setOf("tap_element", "tap") &&
                        pickerContext)
                ) {
                    GeminiLiveProtocol.screenshotInsteadOfPhotoBlock(
                        taskInstruction.ifBlank {
                            lastUserInstruction
                        },
                        name, tappedLabel,
                        hasCapturedPhoto = capturedImage != null,
                        capturedAgeMs = System.currentTimeMillis() -
                            capturedImageAtMs,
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
            // Send bypass band: send button direct tap / keyboard
            // send bhi tap_send pre-verify gate se guzrega.
            if (name == "tap_element") {
                val tapped = captureSnapshot().firstOrNull {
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
            // Per-site workflow guard (1.2.4): download button
            // samne ho to code khud wahi tap; nayi site/refresh
            // ke baad submit se pehle code khud paste.
            if (name in setOf(
                    "tap_element", "tap", "press_enter",
                    "ime_action", "scroll", "browser_menu",
                    "type_text",
                ) && GeminiLiveProtocol.isBrowserPackage(
                    currentPackage(),
                )
            ) {
                val snap = captureSnapshot()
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
                        GeminiLiveLog.log(
                            "Per-site guard: purani jagah click roka, " +
                                "samne download index=" +
                                decision.downloadIndex,
                        )
                        val r = tapElement(
                            decision.downloadIndex, longPress = false,
                            expect = "download",
                        )
                        siteWorkflows =
                            GeminiLiveProtocol.recordSiteStep(
                                siteWorkflows, host,
                                GeminiLiveProtocol.SiteStep
                                    .DOWNLOAD_CLICK,
                            )
                        return decision.message + " Tap result: " + r +
                            " Ab wait_for_download se file verify karo, " +
                            "purani jagah dobara click MANA hai."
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
                        val ok = !r.contains("fail", ignoreCase = true)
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
                    GeminiLiveProtocol.SiteAction.NONE -> Unit
                }
                if (name == "tap_element") {
                    GeminiLiveProtocol.wrongDownloadTapBlock(
                        taskInstruction,
                        args.optInt("index", -1),
                        tappedEl?.label ?: args.optString("expect", ""),
                        sums, snap.map { it.label },
                    )?.let { block ->
                        GeminiLiveLog.log("Galat button roka: $block")
                        return block
                    }
                }
            }
            when (name) {
                "tap_by_label" -> run {
                    val label = args.optString("label", "")
                    val snap = captureSnapshotFresh()
                    val cand = GeminiLiveProtocol.bestCandidates(
                        label, summaries(snap),
                    ).firstOrNull { it.second >= 30 }
                    if (cand == null) {
                        GeminiLiveLog.log(
                            "Tap by label: '$label' fresh tree mein " +
                                "nahi mila, number fallback ya scroll",
                        )
                        "LABEL NAHI MILA: '$label' screen par nahi " +
                            "hai. Scroll karo ya fresh list se " +
                            "tap_element fallback use karo, andaza " +
                            "tap mana hai."
                    } else {
                        GeminiLiveLog.log(
                            "Tap by label semantic: '$label' -> " +
                                "index=${cand.first.index} " +
                                "'${cand.first.label}' score=" +
                                cand.second,
                        )
                        tapElement(
                            cand.first.index, longPress = false,
                            expect = label,
                        )
                    }
                }
                "tap_element" -> run {
                    val expect = args.optString("expect", "")
                    val isDownloadTap = expect.contains(
                        "download", ignoreCase = true,
                    )
                    if (isDownloadTap && taskLink.isNotBlank() &&
                        downloadedForLink == taskLink
                    ) {
                        GeminiLiveLog.log(
                            "Download repeat roka: ye link pehle hi " +
                                "download+verify ho chuka hai",
                        )
                        "DOWNLOAD HO CHUKA HAI (verified): wahi " +
                            "video dobara download mat karo. Agla " +
                            "step karo ya done bolo."
                    } else if (isDownloadTap && taskLink.isNotBlank() &&
                        downloadStartedForLink == taskLink
                    ) {
                        GeminiLiveLog.log(
                            "Download repeat roka: download chal " +
                                "raha hai, wait verify karo",
                        )
                        "DOWNLOAD CHAL RAHA HAI: dobara download " +
                            "button mat dabao. wait_for_download se " +
                            "ek dafa verify karo."
                    } else {
                        val r = tapElement(
                            args.optInt("index", -1),
                            longPress = false, expect = expect,
                        )
                        if (isDownloadTap && taskLink.isNotBlank() &&
                            r.contains("TAP KAAM KIYA")
                        ) {
                            downloadStartedForLink = taskLink
                        }
                        r
                    }
                }
                "zoom_crop" -> zoomCrop(args.optInt("index", -1))
                "long_press_element" -> tapElement(args.optInt("index", -1), longPress = true)
                "tap" -> run {
                    val freshSnap = captureSnapshotFresh()
                    val freshMap = freshSnap.associate {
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
                    // Disabled jagah coord tap bhi mana.
                    val atCoord = freshSnap.firstOrNull {
                        val r = it.intRect()
                        x in r.left..r.right && y in r.top..r.bottom &&
                            !it.node.nodeInfo.isEnabled
                    }
                    if (atCoord != null) {
                        GeminiLiveLog.log(
                            "Coord tap roka disabled: " +
                                "'${atCoord.label}' disabled hai",
                        )
                        return@run "DISABLED BUTTON: " +
                            "'${atCoord.label}' disabled hai, tap " +
                            "nahi kiya. Pehle option select karo, " +
                            "enabled ho tab tap karo."
                    }
                    val before = screenHash()
                    cursor?.moveToAndPulse(x, y)
                    val ok = dispatchGestureAwait(
                x, y, x, y, GeminiLiveProtocol.TAP_DURATION_MS,
            )
                    val changed = waitForScreenChange(before, 300)
                    GeminiLiveLog.log(
                        "Tap coord (${args.optInt("x")},${args.optInt("y")}) -> " +
                            "px($x,$y) gesture=${if (ok) "completed" else "cancelled"} " +
                            "screenChanged=$changed",
                    )
                    if (ok) "tapped" else "tap failed (gesture cancelled)"
                }
                "type_text" -> resolveExactUrlText(
                    args.optString("text"), "type_text",
                )?.let { exact -> typeText(
                    exact,
                    if (args.has("submit")) args.optBoolean("submit") else null,
                    if (args.has("clear")) args.optBoolean("clear") else true,
                ) } ?: "TRUNCATED LINK ROKA: kata hua link type nahi " +
                    "kiya. Pehle copy_video_link se poora link copy " +
                    "karo, phir paste karo, ellipsis wala kabhi nahi."
                "tap_send" -> tapSend()
                "press_enter" -> pressEnter("search") +
                    deterministicPlayAfterSearch("", true)
                "ime_action" -> pressEnter(
                    args.optString("action", "search"),
                ) + deterministicPlayAfterSearch("", true)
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
                "solve_quiz" -> solveQuizTool(
                    args.optString("question"),
                )
                "ask_user" -> askUserTool(
                    args.optString("question"),
                    args.optString("options"),
                )
                "swipe" -> {
                    val x1 = GeminiLiveProtocol.relativeToPixel(args.optInt("x1"), screenW)
                    val y1 = GeminiLiveProtocol.relativeToPixel(args.optInt("y1"), screenH)
                    val x2 = GeminiLiveProtocol.relativeToPixel(args.optInt("x2"), screenW)
                    val y2 = GeminiLiveProtocol.relativeToPixel(args.optInt("y2"), screenH)
                    cursor?.followSwipe(x1, y1, x2, y2, 180)
                    val ok = dispatchGestureAwait(x1, y1, x2, y2, 200)
                    if (ok) "swiped" else "swipe failed"
                }
                "press_back" ->
                    if (GestureController.performGlobalAction(
                            AccessibilityService.GLOBAL_ACTION_BACK,
                        )
                    ) "back pressed" else "back failed"
                "press_home" ->
                    if (GestureController.performGlobalAction(
                            AccessibilityService.GLOBAL_ACTION_HOME,
                        )
                    ) "home pressed" else "home failed"
                "open_app" -> openApp(args.optString("name"))
                "get_screen_elements" -> {
                    if (ownScreenSuppressed()) {
                        maybeReturnToTaskApp()
                        "APNI APP SAMNE HAI: ye task ki screen nahi, " +
                            "is ke elements ignore karo. Task wali app " +
                            "khol kar wahin kaam continue karo, done " +
                            "mat bolo."
                    } else {
                        frameExplicitCheck = true
                        elementListText(captureSnapshot())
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
                        Thread.sleep(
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
                "copy_video_link" -> copyVideoLink()
                "download_video" -> downloadVideo(
                    args.optString("format"), args.optString("site"),
                )
                "clipboard_set" -> resolveExactUrlText(
                    args.optString("text"), "clipboard_set",
                )?.let { clipboardSet(it) }
                    ?: "TRUNCATED LINK ROKA: kata link clipboard mein nahi dala"
                "clipboard_get" -> clipboardGet()
                "paste" -> resolveExactUrlText(
                    args.optString("text"), "paste",
                )?.let { pasteIntoField(it) }
                    ?: "TRUNCATED LINK ROKA: kata hua link paste nahi " +
                    "kiya. copy_video_link se poora link lo."
                "select_all" -> selectAllInField()
                "copy_selection" -> fieldAction(
                    AccessibilityNodeInfo.ACTION_COPY, "copy selection",
                )
                "pinch_zoom" -> pinchZoom(args)
                "drag" -> dragCoords(args)
                "drag_element" -> dragElement(
                    args.optInt("index", -1), args.optString("direction", "down"),
                )
                "open_url" -> resolveExactUrlText(
                    args.optString("url"), "open_url",
                )?.let { openUrl(it) }
                    ?: "TRUNCATED LINK ROKA: kata URL nahi khola"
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
                    args.optInt("timeout_sec", 180),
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
        } catch (e: Exception) {
            "error: ${GeminiLiveProtocol.errorText(e)}"
        } finally {
            if (service == null && name != "done" && name != "wait") {
                // result already reflects failure paths; nothing extra
            }
            // Short settle only for UI-mutating tools so the next frame/list
            // reflects the new screen; skip for instant/read-only tools.
            if (name !in setOf(
                    "done", "calculate", "get_screen_elements",
                    "set_processing_text", "clipboard_get",
                    "read_screen", "verify_fields",
                )
            ) {
                Thread.sleep(GeminiLiveProtocol.TOOL_SETTLE_MS)
            }
            toolRunning = false
            // Fresh screen caller toolResponse ke sath bhejta hai
            // (appendFreshScreen); yahan silent duplicate nahi bhejna.
        }
    }

    /** Poll for a screen change instead of a fixed long sleep. */
    private fun waitForScreenChange(beforeHash: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(GeminiLiveProtocol.SCREEN_CHANGE_POLL_MS)
            if (screenHash() != beforeHash) return true
        }
        return screenHash() != beforeHash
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
            Thread.sleep(400)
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
    ): String {
        val dir = direction.trim().lowercase()
        // Target option (MP3 waghera) samne ho to scroll band,
        // exact tap. Scroll karte rehne se select nahi hota tha.
        run {
            val snap = captureSnapshot()
            val targetLabel = GeminiLiveProtocol.visibleTargetLabel(
                taskInstruction, snap.map { it.label })
            val target = targetLabel?.let { tl ->
                snap.firstOrNull {
                    it.label == tl && it.node.nodeInfo.isClickable
                }
            }
            if (target != null) {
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
        val rect = if (index > 0) {
            captureSnapshot().firstOrNull { it.index == index }
                ?.let { it.intRect() }
        } else {
            null
        }
        if (dir == "left" || dir == "right") {
            val (from, to) = GeminiLiveProtocol.horizontalScrollPoints(
                rect, dir, screenW, screenH, amount,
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
        val spec = GeminiLiveProtocol.verticalScrollSpec(
            dir, amount, screenW, screenH, rect,
        )
        // OVERLAP SCROLL button map: dhundo step se pehle ke buttons
        // bhi map mein, taake koi part miss na ho.
        val searchScroll = GeminiLiveProtocol.isSearchScroll(amount)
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
        return if (ok) {
            "scrolled $dir amount=$amount (screenChanged=$changed)" +
                if (searchScroll) {
                    ". " + GeminiLiveProtocol.buttonMapSummary(
                        scrollButtonMap,
                    )
                } else {
                    ""
                }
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
        fun verified(): Boolean {
            val actual = readBackFieldText(service, target)
            return if (intended.isNotEmpty()) {
                // Sirf naya text, purana mila hua pass nahi hoga.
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
        }
        if (intended.isNotEmpty()) setClipboardVerified(intended)
        val beforeText = effectiveFieldText(target)
        if (!appendMode && beforeText.isNotEmpty()) {
            clearFieldVerified(service, target)
        }

        // 1) Visible Paste button/chip (search bar/chat box ke paas).
        val pasteBtn = captureSnapshot().firstOrNull {
            val l = it.label.trim().lowercase()
            (l == "paste" || l.startsWith("paste ") || l.contains("chipka")) &&
                it.node.nodeInfo.isClickable
        }
        if (pasteBtn != null) {
            GeminiLiveLog.log(
                "Paste escalation 1: paste button index ${pasteBtn.index} " +
                    "'${pasteBtn.label}' tap",
            )
            performTap(pasteBtn, longPress = false, logPrefix = "Paste button")
            Thread.sleep(300)
            if (handlePastePermission()) {
                Thread.sleep(300)
                if (!verified()) {
                    // Allow ke baad paste button dobara.
                    captureSnapshot().firstOrNull {
                        it.label.trim().lowercase() == "paste" &&
                            it.node.nodeInfo.isClickable
                    }?.let {
                        performTap(it, longPress = false,
                            logPrefix = "Paste button dobara")
                        Thread.sleep(300)
                    }
                }
            }
            if (verified()) {
                return "paste button se paste ho gaya, field mein ab hai: " +
                    "'${readBackFieldText(service, target)}'"
            }
            GeminiLiveLog.log("Paste button kaam nahi kiya, agla tareeqa")
        }

        // 2) Field long press -> Paste menu option.
        val bounds = Rect()
        target.getBoundsInScreen(bounds)
        if (!bounds.isEmpty) {
            cursor?.moveToAndPulse(bounds.centerX(), bounds.centerY(), holdMs = 500)
            dispatchGestureAwait(
                bounds.centerX(), bounds.centerY(),
                bounds.centerX(), bounds.centerY(),
                GeminiLiveProtocol.LONG_PRESS_MS,
            )
            Thread.sleep(350)
            val menuPaste = captureSnapshot().firstOrNull {
                val l = it.label.trim().lowercase()
                (l == "paste" || l.startsWith("paste")) &&
                    it.node.nodeInfo.isClickable
            }
            if (menuPaste != null) {
                GeminiLiveLog.log(
                    "Paste escalation 2: long-press menu Paste index " +
                        "${menuPaste.index} tap",
                )
                performTap(menuPaste, longPress = false, logPrefix = "Paste menu")
                Thread.sleep(200)
                if (verified()) {
                    return "long press Paste se paste ho gaya, field mein " +
                        "ab hai: '${readBackFieldText(service, target)}'"
                }
            } else {
                GeminiLiveLog.log("Long press menu mein Paste option nahi mila")
                runCatching {
                    GestureController.performGlobalAction(
                        AccessibilityService.GLOBAL_ACTION_BACK,
                    )
                }
                Thread.sleep(200)
            }
        }

        // 3) Direct field mein clipboard ACTION_PASTE.
        if (intended.isNotEmpty()) {
            GeminiLiveLog.log("Paste escalation 3: clipboard ACTION_PASTE")
            if (pasteExactText(service, target, intended)) {
                return "direct paste ho gaya, field mein ab hai: " +
                    "'${readBackFieldText(service, target)}'"
            }
            // 4) ACTION_SET_TEXT exact.
            GeminiLiveLog.log("Paste escalation 4: ACTION_SET_TEXT")
            val finalText = if (appendMode && beforeText.isNotEmpty()) {
                beforeText + intended
            } else {
                intended
            }
            if (setTextOnNode(target, finalText)) {
                Thread.sleep(150)
                if (verified()) {
                    return "paste set-text se ho gaya, field mein ab hai: " +
                        "'${readBackFieldText(service, target)}'"
                }
            }
        } else {
            val ok = runCatching {
                target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }.getOrDefault(false)
            Thread.sleep(150)
            if (ok && verified()) {
                return "paste ho gaya, field mein ab hai: " +
                    "'${readBackFieldText(service, target)}'"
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
        // Human touch: tap par halki natural drift (pin-dot nahi), taake
        // camera jaise apps bohat tez synthetic tap ignore na karen.
        val drift = if (x1 == x2 && y1 == y2) {
            GeminiLiveProtocol.TAP_DRIFT_PX
        } else {
            0
        }
        val path = Path().apply {
            moveTo((x1 - drift).toFloat(), (y1 - drift).toFloat())
            lineTo((x2 + drift).toFloat(), (y2 + drift).toFloat())
        }
        if (drift > 0) {
            GeminiLiveLog.log(
                "Gesture tap: duration=${durationMs}ms drift=${drift}px " +
                    "at=($x1,$y1)",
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
        latch.await(durationMs + 2000, TimeUnit.MILLISECONDS)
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
            scaledCrop = Bitmap.createScaledBitmap(
                crop, 768,
                (768f * cropH / cropW).toInt().coerceAtLeast(1),
                true,
            )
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
            scaledCrop?.recycle()
            if (crop !== bitmap) crop?.recycle()
            bitmap.recycle()
        }
    }

    @Volatile private var lastDecisionAtMs = 0L
    @Volatile private var decisionFailUntilMs = 0L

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
            val frame = captureAnnotatedJpeg(snapshot, 900, 60)
            val b64 = (frame as? FrameCaptureResult.Encoded)?.let {
                Base64.encodeToString(it.jpeg, Base64.NO_WRAP)
            }
            val body = GeminiLiveProtocol.decisionRequest(
                taskInstruction.ifBlank { lastUserInstruction },
                expect.ifBlank { taskInstruction }, sums, b64,
            )
            val client = OkHttpClient.Builder()
                .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
                .build()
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
                    .parseDecisionPick(text)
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
                // Home/back ya disabled pick kabhi tap nahi.
                if (!el.node.nodeInfo.isEnabled ||
                    (GeminiLiveProtocol.isNavEscapeCandidate(
                        el.label, el.node.nodeInfo.viewIdResourceName,
                    ) && !GeminiLiveProtocol.expectWantsNavEscape(
                        expect.ifBlank { taskInstruction },
                    ))
                ) {
                    GeminiLiveLog.log(
                        "Decision API pick roka: index ${el.index} " +
                            "'${el.label}' home/back ya disabled hai",
                    )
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
        val (playing, _) = mediaPlayingState()
        GeminiLiveProtocol.mediaToggleBlock(
            taskInstruction,
            el.label + " " +
                (el.node.nodeInfo.viewIdResourceName ?: ""),
            playing,
        )?.let { return it }
        GeminiLiveProtocol.commandPlaceViolation(
            taskInstruction, currentPackage(), el.label,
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
        // HAR TAP SE PEHLE fresh snapshot: purana number kabhi
        // nahi, latest index verify lazmi (page badal gaya tha).
        // Cache wala snapshot tap par kabhi nahi.
        val snapshot = captureSnapshotFresh()
        snapshotCache = snapshot
        snapshotCacheAtMs = System.currentTimeMillis()
        var element = snapshot.firstOrNull { it.index == index }
            ?: run {
                // Stale index: fresh list khud bhejo, expect se sahi
                // candidate mile to wahi tap kar do, model ko dobara
                // andaza lagane mat do.
                val freshSums = summaries(snapshot)
                val cand = if (expect.isNotBlank()) {
                    GeminiLiveProtocol.bestCandidates(expect, freshSums)
                        .firstOrNull { (c, _) ->
                            GeminiLiveProtocol.staleCandidateAllowed(
                                expect, c,
                            )
                        }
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
                    val (playing, _) = mediaPlayingState()
                    GeminiLiveProtocol.mediaToggleBlock(
                        taskInstruction,
                        candElement.label + " " +
                            (candElement.node.nodeInfo.viewIdResourceName ?: ""),
                        playing,
                    )?.let { return it }
                    GeminiLiveProtocol.commandPlaceViolation(
                        taskInstruction, currentPackage(), candElement.label,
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
        // Latest index verify: model ne jo label dekha tha, fresh
        // snapshot mein usi number par wahi label hai? Page badal
        // gaya ho to purane number par tap KABHI nahi; wahi label
        // fresh list mein naye number par mile to latest number
        // khud use karo, warna tap roko fresh list do.
        if (sent != null && sent.first.isNotBlank() &&
            !sent.first.equals(element.label, ignoreCase = true)
        ) {
            val latest = snapshot.firstOrNull { el ->
                el.label.equals(sent.first, ignoreCase = true) &&
                    el.node.nodeInfo.isEnabled
            } ?: if (expect.isNotBlank()) {
                GeminiLiveProtocol.bestCandidates(
                    expect, summaries(snapshot),
                ).firstOrNull { (c, _) ->
                    GeminiLiveProtocol.staleCandidateAllowed(expect, c)
                }?.let { (c, _) ->
                    snapshot.firstOrNull { it.index == c.index }
                }
            } else null
            if (latest == null) {
                GeminiLiveLog.log(
                    "Tap index $index roka: page badal gaya, model " +
                        "ne '${sent.first}' dekha tha ab is number " +
                        "par '${element.label}' hai, latest list " +
                        "mein asal button nahi mila, tap nahi kiya",
                )
                val freshSums = summaries(snapshot)
                lastSentSnapshot = snapshot.associate {
                    it.index to (it.label to it.intRect())
                }
                return "STALE INDEX: page badal gaya hai, purana " +
                    "number $index ab '${element.label}' hai, " +
                    "'${sent.first}' nahi. Tap nahi kiya. FRESH " +
                    "LIST se latest number expect ke sath tap " +
                    "karo:\n" + compactListText(freshSums)
            }
            GeminiLiveLog.log(
                "Tap latest index: purana $index '${sent.first}' " +
                    "ab fresh number ${latest.index} par hai, " +
                    "latest number tap kar raha hun",
            )
            element = latest
        }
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
                    "Tap index ${element.index}: latest verify ke " +
                        "baad label '${element.label}' confirm hai",
                )
            GeminiLiveProtocol.IndexCheck.OK -> Unit
        }
        if (!element.node.nodeInfo.isEnabled) {
            // Disabled button tap kabhi nahi (Check Answer option
            // select se pehle disabled tha, phir bhi tap attempts
            // hue). Pehle option select karo, enabled verify karo.
            GeminiLiveLog.log(
                "Tap roka disabled: index ${element.index} " +
                    "'${element.label}' disabled hai, tap nahi kiya",
            )
            return "DISABLED BUTTON: '${element.label}' abhi " +
                "disabled hai, tap nahi kiya. Pehle sahi option " +
                "select karo (quiz ho to solve_quiz), phir fresh " +
                "list mein [disabled] hat jaye tab hi ye tap karo."
        }
        if (!element.node.nodeInfo.isVisibleToUser) {
            GeminiLiveLog.log(
                "Tap roka invisible: index ${element.index} " +
                    "'${element.label}' visible nahi, tap nahi kiya",
            )
            val freshSums = summaries(snapshot)
            lastSentSnapshot = snapshot.associate {
                it.index to (it.label to it.intRect())
            }
            return "STALE INDEX: '${element.label}' screen par " +
                "visible nahi, tap nahi kiya. FRESH LIST se " +
                "latest number tap karo:\n" +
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
            val (playing, evidence) = mediaPlayingState()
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
        // YouTube offline tap roko, Chrome route par bhejo.
        GeminiLiveProtocol.commandPlaceViolation(
            taskInstruction, currentPackage(), element.label,
        )?.let { violation ->
            GeminiLiveLog.log("Command place guard: $violation")
            return violation
        }
        lastTappedButtonSignature = tapSignature
        lastTappedButtonLabel = element.label
        // Working button dabane se pehle original page checkpoint:
        // ad aye to back karke USI page USI button par wapas ana hai,
        // website fresh dobara nahi kholni.
        if (GeminiLiveProtocol.isBrowserPackage(currentPackage())) {
            val cp = currentPageCheckpoint()
            if (cp.host != null && !GeminiLiveProtocol.isAdHost(cp.host)) {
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
        val result = performTap(element, longPress, "Tap index $index")
        // Expected change na ho to dusra best candidate khud try karo
        // (ek dafa), model ke dobara galat chunne ka wait nahi.
        if (!longPress && expect.isNotBlank() &&
            result.startsWith("TAP KAAM NAHI")
        ) {
            val fresh = captureSnapshot()
            val next = GeminiLiveProtocol
                .bestCandidates(expect, summaries(fresh))
                .firstOrNull { (c, _) ->
                    c.index != index &&
                        GeminiLiveProtocol.staleCandidateAllowed(
                            expect, c,
                        )
                }
            val nextElement = next?.let { n ->
                fresh.firstOrNull { it.index == n.first.index }
            }
            if (next != null && nextElement != null) {
                GeminiLiveLog.log(
                    "Tap expected change nahi hua: dusra candidate " +
                        "${next.first.index}:'${next.first.label}' " +
                        "score=${next.second} khud try kar raha hun",
                )
                val second = performTap(
                    nextElement, false,
                    "Tap dusra candidate ${next.first.index}",
                )
                return "$result Dusra candidate try kiya: $second"
            }
        }
        return result
    }

    /**
     * Cursor glide + node click/gesture + screen-change verification + one
     * gesture retry. Shared by tap_element and tap_send.
     */
    private fun performTap(
        element: SnapshotElement,
        longPress: Boolean,
        logPrefix: String,
    ): String {
        val index = element.index
        val rect = effectiveRect(element)
        val intRect = GeminiLiveProtocol.IntRect(
            rect.left, rect.top, rect.right, rect.bottom,
        )
        // Smallest clickable child inside a huge container / wide search bar:
        // tapping the container center lands beside the real icon button.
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
            // Long press: pehle asal 700ms gesture (options menu khulta
            // hai), na khule to node ACTION_LONG_CLICK fallback.
            cursor?.moveToAndPulse(best.x, best.y, holdMs = 500)
            val done = dispatchGestureAwait(
                best.x, best.y, best.x, best.y,
                GeminiLiveProtocol.LONG_PRESS_MS,
            )
            anyGestureCompleted = done
            changed = waitForScreenChange(before, 400)
            attempts.add("long-gesture(done=$done,changed=$changed)")
            if (!changed) {
                nodeOk = runCatching {
                    element.node.nodeInfo.performAction(action)
                }.getOrDefault(false)
                changed = waitForScreenChange(before, 400)
                attempts.add("node-long-click(ok=$nodeOk,changed=$changed)")
            }
        } else if (!element.node.nodeInfo.isClickable) {
            // Website div button: node click chalega hi nahi, seedha
            // coordinate gesture (neeche escalation), 300ms wait nahi.
            cursor?.moveToAndPulse(best.x, best.y, holdMs = 0)
            attempts.add("web-button-coordinate")
            GeminiLiveLog.log(
                "$logPrefix '${element.label}' web-button hai, " +
                    "coordinate tap (${best.x},${best.y})",
            )
        } else {
            // Attempt 1: node click (exact element, no coordinates).
            cursor?.moveToAndPulse(best.x, best.y, holdMs = 0)
            nodeOk = runCatching {
                element.node.nodeInfo.performAction(action)
            }.getOrDefault(false)
            changed = waitForScreenChange(before, 300)
            attempts.add("node(ok=$nodeOk,changed=$changed)")
        }
        GeminiLiveLog.log(
            "$logPrefix '${element.label}' attempt=node center=" +
                "(${rect.centerX()},${rect.centerY()}) best=(${best.x},${best.y}/" +
                "${best.source}) bounds=${rect.left},${rect.top}," +
                "${rect.right},${rect.bottom} nodeOk=$nodeOk screenChanged=$changed",
        )

        // Toggle (play/pause/checkable): EK attempt hi. Screen hash
        // na badle to escalation gestures play->pause->play loop
        // banate thay (MX/YouTube asal wajah). State verify karo.
        val isToggle = !longPress && (
            GeminiLiveProtocol.isPlayPauseToggle(
                element.label, element.node.nodeInfo.viewIdResourceName,
            ) || element.node.nodeInfo.isCheckable
            )
        if (isToggle) {
            if (!nodeOk) {
                cursor?.moveToAndPulse(best.x, best.y)
                val done = dispatchGestureAwait(
                    best.x, best.y, best.x, best.y,
                    GeminiLiveProtocol.TAP_DURATION_MS,
                )
                attempts.add("toggle-gesture(done=$done)")
            }
            Thread.sleep(700)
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

        // Escalation: real gestures at best point, center, quarter points.
        // Stop as soon as the screen changes; max 3 gesture attempts.
        if (!changed && !longPress) {
            for ((i, pt) in points.take(3).withIndex()) {
                if (captureSnapshot().none { it.index == index }) break
                cursor?.moveToAndPulse(pt.x, pt.y)
                val done = dispatchGestureAwait(
                pt.x, pt.y, pt.x, pt.y,
                GeminiLiveProtocol.TAP_DURATION_MS,
            )
                anyGestureCompleted = anyGestureCompleted || done
                changed = waitForScreenChange(before, 300)
                attempts.add("gesture${i + 1}:${pt.source}(done=$done,changed=$changed)")
                GeminiLiveLog.log(
                    "$logPrefix '${element.label}' attempt=gesture${i + 1} " +
                        "point=(${pt.x},${pt.y}/${pt.source}) completed=$done " +
                        "screenChanged=$changed",
                )
                if (changed) break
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

    private fun typeText(text: String, submitArg: Boolean?, clear: Boolean): String {
        if (text.isEmpty()) return "empty text"
        val service = MobilerunAccessibilityService.getInstance()
            ?: return "accessibility service off hai"

        var target = focusedEditable(service)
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
                val clicked = runCatching {
                    element.node.nodeInfo.performAction(
                        AccessibilityNodeInfo.ACTION_CLICK,
                    )
                }.getOrDefault(false)
                if (!clicked) {
                    dispatchGestureAwait(
                        element.node.rect.centerX(), element.node.rect.centerY(),
                        element.node.rect.centerX(), element.node.rect.centerY(), 100,
                    )
                }
                Thread.sleep(300)
                target = focusedEditable(service) ?: element.node.nodeInfo
            }
        }
        var node = target ?: return "type failed: koi input field nahi mila, " +
            "pehle search/message field tap karo"

        // FORM FIELD GUARD: email address body mein / lamba content To
        // mein likhna roko; sahi field screen par ho to khud wahan jao.
        run {
            val purpose = GeminiLiveProtocol.classifyField(
                node.text?.toString(), node.hintText?.toString(),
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
                                el.label,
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
        var actual: String? = null
        var attempt = 0
        while (true) {
            attempt++
            val current = effectiveFieldText(node)
            val finalText = if (effectiveClear) text else current + text
            // Fallback chain (keyboard koi bhi ho, app keyboard lazmi
            // nahi): ACTION_SET_TEXT -> clipboard+ACTION_PASTE ->
            // Portal IME sirf agar user ne khud select kiya ho.
            // FreePilot Keyboard selected ho to pehle usi se exact
            // commitText (input location nahi hilti), warna purana chain.
            var method = "set-text"
            var setOk = false
            val ime = FreePilotKeyboardIME.getInstance()
            if (ime != null && FreePilotKeyboardIME.isSelected(this) &&
                ime.hasInputConnection()
            ) {
                method = "freepilot-ime"
                setOk = ime.inputTextExact(finalText, clear = true)
            }
            if (!setOk) {
                method = "set-text"
                setOk = setTextOnNode(node, finalText)
            }
            if (!setOk) {
                method = "clipboard-paste"
                setOk = pasteExactText(service, node, finalText)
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
            setTextOnNode(node, "")
            Thread.sleep(120)
        }
        val verified = GeminiLiveProtocol.fieldTextMatches(text, actual, effectiveClear)
        if (!verified) {
            return "type verify fail: field mein ab '${actual ?: ""}' hai, " +
                "chahiye tha '$text'. Clear karke dobara type karo."
        }
        val autoSubmit = GeminiLiveProtocol.shouldAutoSubmit(
            submitArg, fieldLabel, node.viewIdResourceName,
        )
        if (!autoSubmit) return "typed, field mein ab hai: '${actual ?: text}'"
        Thread.sleep(150)
        val submitResult = pressEnter("search")
        GeminiLiveLog.log("Search auto-submit ek dafa: $submitResult")
        // Result verify: query ke alfaaz screen par aye ya nahi.
        var searchVerified = false
        repeat(10) {
            Thread.sleep(250)
            val texts = allElementTexts() +
                captureSnapshot().map { it.label }
            if (GeminiLiveProtocol.searchResultsMatch(text, texts)) {
                searchVerified = true
                return@repeat
            }
        }
        GeminiLiveLog.log(
            "Search VERIFY: query='$text' resultsMatch=" +
                "$searchVerified (submit ek dafa, dobara nahi)",
        )
        // Play hukum ho to deterministic: results aate hi best
        // result khud tap + playing verify, model wait nahi.
        val playStep = deterministicPlayAfterSearch(text, true)
            .ifBlank {
                if (GeminiLiveProtocol.isPlayTask(
                        taskInstruction.ifBlank {
                            lastUserInstruction
                        })
                ) {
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

    /** Read the field back after typing: fresh focus first, then the same node. */
    private fun readBackFieldText(
        service: MobilerunAccessibilityService,
        node: AccessibilityNodeInfo,
    ): String {
        focusedEditable(service)?.let { return effectiveFieldText(it) }
        return effectiveFieldText(node)
    }

    /** Screen ke editable fields purpose ke sath parho. */
    private fun emailFieldNodes(): List<Pair<
        GeminiLiveProtocol.EmailFieldSnapshot, AccessibilityNodeInfo,
        >> = captureSnapshot()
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

    /**
     * Send/submit se pehle To/Subject/Body verify; ulta likha ho to
     * khud theek karo (address To mein, content Body mein), phir batao.
     */
    private fun verifyFields(): String {
        val pairs = emailFieldNodes()
        val fields = pairs.map { it.first }
        if (!GeminiLiveProtocol.isEmailCompose(fields)) {
            val summary = fields.joinToString("; ") {
                "${it.purpose}='${it.text.take(50)}'"
            }
            return "FIELDS CHECK: email compose nahi hai. Fields: " +
                summary.ifBlank { "koi input field nahi" } +
                ". Submit se pehle screen parh kar khud verify karo."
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
                    !GeminiLiveProtocol.looksLikeEmail(toText) -> {
                    setTextOnNode(toPair.second, bodyText.trim())
                    setTextOnNode(bodyPair.second, toText)
                    fixed = true
                }
                bodyText.isBlank() && toText.length > 80 &&
                    !GeminiLiveProtocol.isOnlyEmail(toText) -> {
                    val email = Regex(
                        """[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""",
                    ).find(toText)?.value.orEmpty()
                    setTextOnNode(
                        bodyPair.second,
                        toText.replace(email, "").trim(),
                    )
                    setTextOnNode(toPair.second, email)
                    fixed = email.isNotEmpty()
                }
            }
        }
        if (subjectPair != null &&
            GeminiLiveProtocol.isOnlyEmail(subjectPair.first.text) &&
            toPair != null && !GeminiLiveProtocol.looksLikeEmail(
                toPair.first.text,
            )
        ) {
            setTextOnNode(toPair.second, subjectPair.first.text.trim())
            setTextOnNode(subjectPair.second, "")
            fixed = true
        }
        Thread.sleep(200)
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
            Thread.sleep(200)
            val after = runCatching {
                Settings.System.getInt(
                    resolver, Settings.System.SCREEN_BRIGHTNESS,
                )
            }.getOrDefault(-1)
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
        // Screen par pehle se brightness slider ho (Display page
        // ka bara pill) to wahi set karo, QS kholna fazool hai.
        val visible = setSliderTool(target, "brightness", -1)
        if (visible.startsWith("SLIDER HO GAYA")) return visible
        // Write permission nahi: quick settings slider drag karo.
        GeminiLiveLog.log(
            "Brightness: system write allowed nahi, quick settings " +
                "slider drag kar raha hun target $target%",
        )
        globalAction(
            AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS,
            "quick settings",
        )
        Thread.sleep(600)
        val snapshot = captureSnapshot()
        val slider = snapshot.firstOrNull { el ->
            val hay = (el.label + " " +
                (el.node.nodeInfo.viewIdResourceName ?: "")).lowercase()
            hay.contains("brightness") &&
                el.node.rect.width() > el.node.rect.height()
        } ?: snapshot.firstOrNull { el ->
            el.node.className.contains("SeekBar") &&
                el.node.rect.width() > screenW / 3
        }
        if (slider == null) {
            return "BRIGHTNESS NAHI HUI: slider nahi mila aur system " +
                "write permission bhi nahi. Settings > Display > " +
                "Brightness mein ja kar slider drag karo, sirf khol " +
                "kar mat rukna."
        }
        val rect = slider.intRect()
        val point = GeminiLiveProtocol.brightnessSliderPoint(rect, target)
        cursor?.followSwipe(rect.centerX, rect.centerY, point.x, point.y, 250)
        val dragged = dispatchGestureAwait(
            rect.centerX, rect.centerY, point.x, point.y, 300,
        )
        Thread.sleep(300)
        val after = runCatching {
            Settings.System.getInt(
                resolver, Settings.System.SCREEN_BRIGHTNESS,
            )
        }.getOrDefault(-1)
        val afterPercent =
            GeminiLiveProtocol.brightnessSystemToPercent(after)
        GeminiLiveLog.log(
            "Brightness slider drag target=$target% dragged=$dragged " +
                "verify=$afterPercent%",
        )
        GestureController.performGlobalAction(
            AccessibilityService.GLOBAL_ACTION_BACK,
        )
        return if (kotlin.math.abs(afterPercent - target) <= 12) {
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
        fun freshSlider(): SnapshotElement? {
            screenEventDirty = true
            val snap = captureSnapshot()
            val pick = GeminiLiveProtocol.pickSlider(
                summaries(snap), name, index,
            ) ?: return null
            return snap.firstOrNull { it.index == pick.index }
        }
        fun currentPercent(el: SnapshotElement): Int? {
            rangePercentOf(el.node)?.let { return it }
            // Range na ho to paas wala "46%" text / stateDescription.
            val texts = mutableListOf<String>()
            el.node.nodeInfo.stateDescription?.toString()?.let { texts += it }
            texts += el.label
            // Sirf slider ke paas wala percent (battery 88% nahi).
            val sr = el.intRect()
            captureSnapshot().filter { other ->
                val r = other.intRect()
                kotlin.math.abs(r.centerY - sr.centerY) < 420 &&
                    r.left < sr.right && r.right > sr.left
            }.forEach { texts += it.label }
            return texts.firstNotNullOfOrNull { t ->
                Regex("""(\d{1,3})\s*%""").find(t)
                    ?.groupValues?.get(1)?.toIntOrNull()
                    ?.takeIf { it in 0..100 }
            }
        }
        var slider = freshSlider()
            ?: return "SLIDER NAHI MILA: screen par slider nahi dikha, " +
                "pehle wo page kholo jahan slider hai phir set_slider karo"
        val before = currentPercent(slider)
        // Adaptive brightness value rokta hai: pehle off karo.
        if (name.contains("bright", ignoreCase = true) ||
            slider.label.contains("bright", ignoreCase = true)) {
            val adaptive = captureSnapshot().firstOrNull { el ->
                el.label.contains("adaptive", ignoreCase = true) &&
                    el.node.nodeInfo.isCheckable &&
                    el.node.nodeInfo.isChecked
            }
            if (adaptive != null) {
                GeminiLiveLog.log("Slider: adaptive brightness ON tha, pehle off")
                runCatching {
                    adaptive.node.nodeInfo.performAction(
                        AccessibilityNodeInfo.ACTION_CLICK)
                }
                Thread.sleep(350)
                slider = freshSlider() ?: slider
            }
        }
        fun attempt(el: SnapshotElement): String {
            val ri = el.node.nodeInfo.rangeInfo
            if (ri != null) {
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
        Thread.sleep(350)
        var afterEl = freshSlider()
        var after = afterEl?.let { currentPercent(it) }
        // Ek retry: pehli dafa adhoora raha ho to dobara wahi.
        if (after == null || kotlin.math.abs(after - target) > 5) {
            afterEl?.let { method = attempt(it) }
            Thread.sleep(350)
            afterEl = freshSlider()
            after = afterEl?.let { currentPercent(it) }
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
        // Galat chat par send roko: user ka bola number screen par
        // dikhna lazmi, warna random kisi aur ko chala jayega.
        GeminiLiveProtocol.recipientBlockReason(
            taskInstruction.ifBlank { lastUserInstruction },
            allElementTexts(),
        )?.let { reason ->
            GeminiLiveLog.log("Tap send ROKA recipient guard: $reason")
            return "SEND ROK DIYA: $reason"
        }
        // Email compose ho to send se pehle fields verify + auto-fix;
        // galat fields par send bilkul nahi.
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
        val snapshot = captureSnapshot()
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
        // HAR send pre-verify gate: content/attachment/recipient/
        // send button sahi verify, warna send roka.
        run {
            val fieldTexts = runCatching {
                emailFieldNodes().map { it.first.text }
            }.getOrDefault(emptyList()) + snapshot
                .filter { it.node.nodeInfo.isEditable }
                .map { it.label }
            GeminiLiveProtocol.sendPreVerifyBlock(
                taskInstruction.ifBlank { lastUserInstruction },
                fieldTexts, snapshot.map { it.label },
                pick.label, hasCapturedPhoto = capturedImage != null,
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
        val result = performTap(element, longPress = false, logPrefix = "Tap send")
        return if (result.contains("tapped")) {
            "message send ho gaya (index ${pick.index} '${pick.label}')"
        } else {
            "send tap fail: $result"
        }
    }

    /**
     * Press Enter / keyboard action on the focused field. The keyboard's
     * search button lives in the IME window and is NOT in the accessibility
     * element list, so the model can never tap it; this is the way.
     * Order: Portal IME editor action (if selected) -> ACTION_IME_ENTER
     * (API 30+, performs the field's default IME action on any keyboard).
     */
    private fun pressEnter(actionName: String): String {
        val actionId = when (actionName.lowercase()) {
            "go" -> EditorInfo.IME_ACTION_GO
            "done" -> EditorInfo.IME_ACTION_DONE
            "send" -> EditorInfo.IME_ACTION_SEND
            "next" -> EditorInfo.IME_ACTION_NEXT
            else -> EditorInfo.IME_ACTION_SEARCH
        }
        val before = screenHash()
        var method: String? = null
        // Pehle ACTION_IME_ENTER: user ke apne keyboard (Gboard waghera)
        // par bhi chalta hai, app keyboard lazmi nahi.
        if (Build.VERSION.SDK_INT >= 30) {
            val focused = runCatching {
                MobilerunAccessibilityService.getInstance()
                    ?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            }.getOrNull()
            if (focused != null && runCatching {
                    focused.performAction(
                        AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id,
                    )
                }.getOrDefault(false)
            ) {
                method = "ime-enter"
            }
        }
        if (method == null) {
            // Focus gaya to enter fail, phir model search/URL bar
            // tap karta aur 5s baad enter hota tha. Code khud
            // search button / keyboard enter key tap kare.
            val btn = captureSnapshotFresh().firstOrNull { el ->
                val v = (el.node.nodeInfo.viewIdResourceName ?: "")
                    .lowercase()
                val l = el.label.trim().lowercase()
                !el.node.nodeInfo.isEditable &&
                    el.node.nodeInfo.isClickable &&
                    (l == "search" || l == "enter" ||
                        v.contains("search_button") ||
                        v.contains("search_icon") ||
                        v.endsWith(":id/search"))
            }
            if (btn != null) {
                performTap(btn, false, "Press enter fallback")
                method = "search-button-tap"
            }
        }
        val changed = waitForScreenChange(before, 300)
        GeminiLiveLog.log(
            "Press enter ($actionName) method=${method ?: "fail"} screenChanged=$changed",
        )
        return if (method != null) {
            "enter pressed via $method (screenChanged=$changed)"
        } else {
            "enter fail: focused field nahi mila ya keyboard action support nahi"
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
            contentResolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            } ?: throw IllegalStateException("output stream nahi mila")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            return "Pictures/FreePilot/$name"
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
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("FreePilot", text))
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

    /**
     * Exact current video link copy + verify (1.3.0): Brave download
     * mein link sahi copy hi nahi ho raha tha, har step user ko help
     * karni pari. Ab deterministic: address bar URL mile to wahi,
     * warna Share > Copy link khud, clipboard URL verify lazmi.
     * Guess/type kiya link kabhi nahi.
     */
    private fun copyVideoLink(): String {
        fun clipboardText(): String {
            val cm = getSystemService(ClipboardManager::class.java)
            return cm.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        }
        // 1) Browser address bar / screen par exact URL dikh raha ho.
        val screenUrl = GeminiLiveProtocol.extractVideoUrl(
            allElementTexts() +
                captureSnapshotFresh().map { it.label },
        )
        val explicitRedo = listOf(
            "dobara copy", "copy again", "link dobara",
        ).any {
            (taskInstruction + " " + lastUserInstruction)
                .lowercase().contains(it)
        }
        // Copy ho chuka hai aur screen par naya alag video nahi:
        // dobara copy/Share bilkul nahi, seedha agla step.
        if (copiedLinkVerified && taskLink.isNotBlank() &&
            !explicitRedo &&
            (screenUrl == null || screenUrl == taskLink)
        ) {
            GeminiLiveLog.log(
                "Copy video link repeat roka: ek dafa verify " +
                    "ho chuka, agla step",
            )
            return "YE HO CHUKA HAI: video link ek dafa copy+" +
                "verify ho chuka hai: $taskLink. Dobara copy " +
                "MANA hai. AGLA STEP SIRF: download_video call " +
                "karo ya download site par yahi link paste karo."
        }
        // Fail try had mein: wahi screen par 2 fail ke baad Share
        // baar baar nahi khulega. App/screen badal jaye to nayi
        // koshish jaiz hai.
        if (screenUrl == null && copyLinkFailures >= 2 &&
            currentPackage() == copyLinkFailPackage
        ) {
            GeminiLiveLog.log(
                "Copy video link repeat roka: 2 fail try ho " +
                    "chuki, wahi screen",
            )
            return "YE HO CHUKA HAI: link copy 2 dafa try ho " +
                "chuka aur verify nahi hua. Wahi screen par " +
                "dobara copy/Share MANA hai. Video page kholo " +
                "ya user se bolo video khol kar dobara bole, " +
                "link guess mat karo."
        }
        if (screenUrl != null) {
            setClipboardVerified(screenUrl)
            taskLink = screenUrl
            copiedLinkVerified = true
            copyLinkFailures = 0
            GeminiLiveLog.log(
                "Copy video link VERIFY: screen se exact URL $screenUrl",
            )
            return "EXACT VIDEO LINK COPY HO GAYA (verify): $screenUrl. " +
                "Ab download website par yahi link paste karo, " +
                "dusra link type mat karo."
        }
        // 2) Share > Copy link deterministic.
        fun findAndTap(vararg labels: String): Boolean {
            val el = captureSnapshotFresh().firstOrNull { e ->
                labels.any { e.label.contains(it, ignoreCase = true) }
            } ?: return false
            GeminiLiveLog.log(
                "Copy video link: '${el.label}' index=${el.index} tap",
            )
            tapElement(el.index, false, el.label)
            return true
        }
        if (!findAndTap("Share", "share")) {
            copyLinkFailures++
            copyLinkFailPackage = currentPackage()
            return "LINK COPY NAHI HUA: Share button screen par nahi " +
                "mila. Video kholo, phir copy_video_link dobara call " +
                "karo. Link guess/type mat karo."
        }
        Thread.sleep(900)
        val copied = findAndTap(
            "Copy link", "Copy URL", "Copy", "Link copy",
        )
        if (!copied) {
            copyLinkFailures++
            copyLinkFailPackage = currentPackage()
            return "LINK COPY NAHI HUA: share sheet mein Copy link " +
                "option nahi mila, screen parh kar wahi option tap " +
                "karo. Link guess/type mat karo."
        }
        repeat(10) {
            Thread.sleep(300)
            val clip = clipboardText().trim()
            val url = GeminiLiveProtocol.extractVideoUrl(listOf(clip))
            if (url != null) {
                taskLink = url
                copiedLinkVerified = true
                copyLinkFailures = 0
                GeminiLiveLog.log(
                    "Copy video link VERIFY: clipboard exact URL $url",
                )
                return "EXACT VIDEO LINK COPY HO GAYA (clipboard " +
                    "verify): $url. Ab download website par yahi " +
                    "link paste karo, dusra link type mat karo."
            }
        }
        copyLinkFailures++
        copyLinkFailPackage = currentPackage()
        return "LINK COPY VERIFY NAHI HUA: clipboard mein video URL " +
            "nahi aya. Dobara copy_video_link call karo, guess link " +
            "paste mat karo."
    }

    /**
     * Download workflow deterministic (1.3.1): Zohaib ne kaha
     * training mein downloading properly sikhao, atak jata hai, ek
     * video bhi sahi download nahi hui. Model ke alag alag tap ki
     * jagah ek hi tool poora sequence chalata hai: exact link ->
     * sahi site -> page box paste -> format -> submit ek dafa ->
     * Preparing bounded -> Download Now -> ad ek back+usi button ->
     * progress/file verify. Atke to scroll/popup/site switch khud.
     */
    private fun downloadVideo(formatArg: String, siteArg: String): String {
        val instruction = taskInstruction.ifBlank { lastUserInstruction }
        val format = GeminiLiveProtocol.desiredDownloadFormat(
            instruction, formatArg,
        )
        cursor?.setProcessingText(
            if (format == "mp3") "Song downloading..."
            else "Video downloading...",
        )
        GeminiLiveLog.log(
            "Download workflow shuru: format=$format siteArg='$siteArg'",
        )
        // 1) Exact link: instruction/taskLink pehle, warna copy tool.
        if (taskLink.isBlank()) {
            GeminiLiveProtocol.extractVideoUrl(listOf(instruction))
                ?.let { taskLink = it }
        }
        if (taskLink.isBlank()) {
            val copied = copyVideoLink()
            GeminiLiveLog.log("Download workflow step=COPY_LINK: $copied")
            if (taskLink.isBlank()) {
                return "DOWNLOAD RUKA step=LINK: exact video link " +
                    "copy nahi hua. Video khol kar download_video " +
                    "dobara call karo, link guess mat karo. $copied"
            }
        }
        if (downloadedForLink == taskLink &&
            downloadedFileName.isNotBlank()
        ) {
            return waitForDownload(10, "")
        }
        val platform = GeminiLiveProtocol.downloadPlatformOf(taskLink)
            ?: GeminiLiveProtocol.downloadPlatformOf(instruction)
        val deadline = System.currentTimeMillis() + 300_000
        var siteAttempts = 0
        var adRecoveries = 0
        var downloadTaps = 0
        val triedResults = mutableSetOf<String>()
        val submittedHosts = mutableSetOf<String>()
        val formatHosts = mutableSetOf<String>()
        var lastSignature = ""
        var stuckPolls = 0
        var preparingSinceMs = 0L

        fun fieldHasLink(
            snap: List<SnapshotElement>, texts: List<String>,
        ): Boolean {
            val id = Regex("""(?:v=|youtu\.be/|shorts/|reel/|/p/)"""
                + """([A-Za-z0-9_-]{6,})""")
                .find(taskLink)?.groupValues?.getOrNull(1)
            val hay = (texts + snap.map {
                it.label + " " + (it.node.nodeInfo.hintText ?: "")
            }).joinToString(" ")
            return hay.contains(taskLink) ||
                (id != null && snap.any {
                    it.node.nodeInfo.isEditable &&
                        it.label.contains(id)
                })
        }

        fun openSearchSite(): String {
            siteAttempts++
            val query = GeminiLiveProtocol.downloadSearchQuery(
                platform, format,
            )
            val url = "https://www.google.com/search?q=" +
                java.net.URLEncoder.encode(query, "UTF-8")
            GeminiLiveLog.log(
                "Download workflow step=OPEN_SITE attempt=" +
                    "$siteAttempts query='$query'",
            )
            // Switch jaiz hai jab pehli site asal fail ho chuki ho.
            if (siteAttempts > 1) {
                adState = adState.copy(failuresOnSite = 2)
            }
            val opened = openUrl(url)
            waitForLoad(15)
            // Search result: pehli saaf downloader site, ad nahi,
            // pehle try ki hui dobara nahi.
            repeat(8) {
                val snap = captureSnapshotFresh()
                val sums = summaries(snap)
                val pick = GeminiLiveProtocol
                    .pickDownloaderSearchResult(
                        sums.filter {
                            it.label.lowercase() !in triedResults
                        },
                        platform,
                    )
                if (pick != null) {
                    triedResults.add(pick.label.lowercase())
                    val el = snap.firstOrNull { it.index == pick.index }
                    if (el != null) {
                        GeminiLiveLog.log(
                            "Download workflow site result tap: " +
                                "'${el.label.take(80)}' index=${el.index}",
                        )
                        performTap(el, false, "Download site result")
                        waitForLoad(15)
                        return opened
                    }
                }
                scrollTool("down", -1, "dhundo")
                Thread.sleep(350)
            }
            return opened
        }

        // User ne site boli ho to wahi, warna maujooda downloader
        // page use karo, warna search se sahi site kholo.
        if (siteArg.isNotBlank()) {
            GeminiLiveLog.log(
                "Download workflow step=OPEN_SITE user site=$siteArg",
            )
            openUrl(siteArg)
            waitForLoad(15)
            siteAttempts = 1
        } else {
            val snap0 = captureSnapshotFresh()
            val host0 = currentPageCheckpoint().host
            val onSite = GeminiLiveProtocol.isBrowserPackage(
                currentPackage(),
            ) && GeminiLiveProtocol.isDownloaderPage(
                host0, summaries(snap0), allElementTexts(), platform,
            )
            if (!onSite) openSearchSite()
        }

        while (running.get() && !userStopped &&
            System.currentTimeMillis() < deadline
        ) {
            lastActivityMs = System.currentTimeMillis()
            val snap = captureSnapshotFresh()
            val sums = summaries(snap)
            val texts = allElementTexts()
            val page = currentPageCheckpoint()
            val host = page.host ?: ""
            val signature = host + "|" + sums.joinToString("|") {
                it.label
            }.hashCode()
            if (signature == lastSignature) {
                stuckPolls++
            } else {
                lastSignature = signature
                stuckPolls = 0
            }
            val onSite = GeminiLiveProtocol.isBrowserPackage(
                currentPackage(),
            ) && GeminiLiveProtocol.isDownloaderPage(
                host, sums, texts, platform,
            )
            val hasLinkInField = fieldHasLink(snap, texts)
            val submitted = host in submittedHosts ||
                siteWorkflows[host]?.submitted == true
            val preparing = GeminiLiveProtocol.isPreparingText(
                texts + sums.map { it.label },
            )
            if (preparing) {
                if (preparingSinceMs == 0L) {
                    preparingSinceMs = System.currentTimeMillis()
                }
            } else {
                preparingSinceMs = 0L
            }
            val preparingStuck = if (preparingSinceMs > 0) {
                ((System.currentTimeMillis() - preparingSinceMs) / 700)
                    .toInt()
            } else {
                0
            }
            val readyPick = if (hasLinkInField || submitted) {
                GeminiLiveProtocol.pickReadyDownloadButton(
                    sums, texts, afterPreparing = submitted,
                )
            } else {
                null
            }
            val formatPick = GeminiLiveProtocol.pickFormatOption(
                sums, format,
            )
            val formatSelected = host in formatHosts ||
                GeminiLiveProtocol.formatAlreadySelected(
                    sums, texts, format,
                )
            val pageState = GeminiLiveProtocol.downloadPageState(
                sums, texts, host, adState.original?.host,
                afterPreparing = submitted,
            )
            val step = GeminiLiveProtocol.nextDownloadStep(
                GeminiLiveProtocol.DownloadWorkflowState(
                    hasLink = taskLink.isNotBlank(),
                    onDownloaderSite = onSite,
                    fieldHasLink = hasLinkInField,
                    formatVisible = formatPick != null,
                    formatSelected = formatSelected,
                    submitted = submitted,
                    preparing = preparing,
                    readyButton = readyPick != null,
                    adPage = pageState ==
                        GeminiLiveProtocol.DownloadPageState.AD_PAGE,
                    downloadStarted = downloadStartedForLink == taskLink &&
                        downloadTaps > 0,
                    fileVerified = downloadedForLink == taskLink &&
                        downloadedFileName.isNotBlank(),
                    stuckPolls = maxOf(stuckPolls, preparingStuck),
                    siteFailures = siteAttempts,
                ),
            )
            GeminiLiveLog.log(
                "Download workflow step=$step host=$host " +
                    "fieldLink=$hasLinkInField submitted=$submitted " +
                    "preparing=$preparing ready=${readyPick?.label} " +
                    "format=${formatPick?.label} stuck=$stuckPolls",
            )
            when (step) {
                GeminiLiveProtocol.DownloadStep.DONE ->
                    return waitForDownload(10, "")
                GeminiLiveProtocol.DownloadStep.COPY_LINK -> {
                    copyVideoLink()
                    if (taskLink.isBlank()) {
                        return "DOWNLOAD RUKA step=LINK: exact link " +
                            "nahi mila, video khol kar dobara " +
                            "download_video call karo."
                    }
                }
                GeminiLiveProtocol.DownloadStep.RECOVER_AD -> {
                    adRecoveries++
                    if (adRecoveries > 3) {
                        if (siteAttempts >= 2) {
                            return "DOWNLOAD RUKA step=AD: do site " +
                                "par ad trap, file verify nahi hui. " +
                                "download_video dobara call karo, " +
                                "done mat bolo."
                        }
                        openSearchSite()
                    } else {
                        // Ek back/ad tab close, original page, phir
                        // loop wahi working button dobara tap karega.
                        val note = closeAdTabTool()
                        GeminiLiveLog.log(
                            "Download workflow ad recovery " +
                                "$adRecoveries: $note",
                        )
                        Thread.sleep(700)
                    }
                }
                GeminiLiveProtocol.DownloadStep.OPEN_SITE -> {
                    if (siteAttempts >= 2) {
                        return "DOWNLOAD RUKA step=SITE: sahi " +
                            "downloader site nahi khuli (host=$host). " +
                            "download_video dobara call karo ya site " +
                            "ka naam batao, done mat bolo."
                    }
                    openSearchSite()
                }
                GeminiLiveProtocol.DownloadStep.PASTE_LINK -> {
                    val pasted = pasteIntoField(taskLink)
                    GeminiLiveLog.log(
                        "Download workflow paste: $pasted",
                    )
                    siteWorkflows = GeminiLiveProtocol.recordSiteStep(
                        siteWorkflows, host,
                        GeminiLiveProtocol.SiteStep.PASTE,
                    )
                    Thread.sleep(500)
                    val snap2 = captureSnapshotFresh()
                    if (!fieldHasLink(snap2, allElementTexts()) &&
                        stuckPolls >= 3
                    ) {
                        dismissPopup()
                    }
                }
                GeminiLiveProtocol.DownloadStep.SELECT_FORMAT -> {
                    val el = formatPick?.let { pk ->
                        snap.firstOrNull { it.index == pk.index }
                    }
                    if (el == null) {
                        scrollTool("down", -1, "dhundo")
                    } else {
                        GeminiLiveLog.log(
                            "Download workflow format select: " +
                                "'${el.label}' index=${el.index}",
                        )
                        performTap(el, false, "Download format $format")
                        formatHosts.add(host)
                        Thread.sleep(600)
                    }
                }
                GeminiLiveProtocol.DownloadStep.SUBMIT -> {
                    val submitPick = GeminiLiveProtocol
                        .pickSubmitButton(sums)
                    val el = submitPick?.let { pk ->
                        snap.firstOrNull { it.index == pk.index }
                    }
                    if (el == null) {
                        // Submit button na mile to enter ek dafa.
                        val entered = pressEnter("search")
                        GeminiLiveLog.log(
                            "Download workflow submit enter: $entered",
                        )
                    } else {
                        GeminiLiveLog.log(
                            "Download workflow submit ek dafa: " +
                                "'${el.label}' index=${el.index}",
                        )
                        performTap(el, false, "Download submit")
                    }
                    submittedHosts.add(host)
                    siteWorkflows = GeminiLiveProtocol.recordSiteStep(
                        siteWorkflows, host,
                        GeminiLiveProtocol.SiteStep.SUBMIT,
                    )
                    Thread.sleep(900)
                }
                GeminiLiveProtocol.DownloadStep.WAIT_PREPARING -> {
                    // Preparing bounded: ready ate hi loop tap karega.
                    Thread.sleep(700)
                }
                GeminiLiveProtocol.DownloadStep.TAP_DOWNLOAD -> {
                    val el = readyPick?.let { pk ->
                        snap.firstOrNull { it.index == pk.index }
                    }
                    if (el == null) {
                        Thread.sleep(500)
                        continue
                    }
                    downloadTaps++
                    GeminiLiveLog.log(
                        "Download workflow Download Now tap " +
                            "$downloadTaps: '${el.label}' " +
                            "index=${el.index}",
                    )
                    performTap(el, false, "Download Now workflow")
                    downloadStartedForLink = taskLink
                    siteWorkflows = GeminiLiveProtocol.recordSiteStep(
                        siteWorkflows, host,
                        GeminiLiveProtocol.SiteStep.DOWNLOAD_CLICK,
                    )
                    Thread.sleep(900)
                    val waited = waitForDownload(180, "")
                    GeminiLiveLog.log(
                        "Download workflow wait result: " +
                            waited.take(160),
                    )
                    if (waited.contains("DOWNLOAD MUKAMMAL")) {
                        return waited
                    }
                    // Ad/preparing/no-download: loop khud agla step
                    // (ek back+usi button ya ready tap) karega.
                    downloadStartedForLink = ""
                    if (downloadTaps >= 4 && siteAttempts >= 2) {
                        return "DOWNLOAD RUKA step=FILE: download " +
                            "button tap hua lekin file verify nahi " +
                            "hui. $waited download_video dobara " +
                            "call karo, done mat bolo."
                    }
                    if (downloadTaps >= 3 && siteAttempts < 2) {
                        downloadTaps = 0
                        openSearchSite()
                    }
                }
                GeminiLiveProtocol.DownloadStep.WAIT_FILE -> {
                    val waited = waitForDownload(180, "")
                    if (waited.contains("DOWNLOAD MUKAMMAL")) {
                        return waited
                    }
                    downloadStartedForLink = ""
                }
                GeminiLiveProtocol.DownloadStep.SCROLL_FIND -> {
                    val popup = dismissPopup()
                    GeminiLiveLog.log(
                        "Download workflow atak gaya, popup: " +
                            popup.take(100),
                    )
                    scrollTool("down", -1, "dhundo")
                    Thread.sleep(400)
                    stuckPolls = 0
                    lastSignature = ""
                }
                GeminiLiveProtocol.DownloadStep.SWITCH_SITE -> {
                    if (siteAttempts >= 2) {
                        return "DOWNLOAD RUKA step=SITE: do site " +
                            "try ho gayi, file verify nahi hui " +
                            "(host=$host). download_video dobara " +
                            "call karo, done mat bolo."
                    }
                    GeminiLiveLog.log(
                        "Download workflow site switch: $host fail",
                    )
                    downloadTaps = 0
                    preparingSinceMs = 0L
                    openSearchSite()
                }
            }
        }
        return "DOWNLOAD RUKA: waqt khatam/Live band, file verify " +
            "nahi hui. download_video dobara call karo, done mat bolo."
    }

    private fun clipboardSet(text: String): String {
        if (text.isEmpty()) return "empty text"
        val verified = setClipboardVerified(text)
        return if (verified) {
            "clipboard mein copy ho gaya (verify ho gaya)"
        } else {
            "clipboard mein copy kar diya, read-back verify nahi hua " +
                "(background restriction ho sakti hai), paste karke field check karo"
        }
    }

    private fun clipboardGet(): String {
        val cm = getSystemService(ClipboardManager::class.java)
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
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
    ): Boolean {
        setClipboardVerified(text)
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        runCatching {
            node.performAction(
                AccessibilityNodeInfo.ACTION_SET_SELECTION,
                android.os.Bundle().apply {
                    val len = effectiveFieldText(node).length
                    putInt(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0,
                    )
                    putInt(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len,
                    )
                },
            )
        }
        val ok = runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }.getOrDefault(false)
        Thread.sleep(150)
        val actual = readBackFieldText(service, node)
        val verified =
            GeminiLiveProtocol.fieldHasOnlyNewText(text, actual)
        GeminiLiveLog.log(
            "Paste chain clipboard+ACTION_PASTE ok=$ok verified=$verified " +
                "intended='${text.take(60)}' actual='${actual.take(60)}'",
        )
        return verified
    }

    private fun pasteIntoField(text: String): String {
        val source = GeminiLiveProtocol.decidePasteSource(
            text, taskInstruction,
        )
        GeminiLiveLog.log(
            "Paste source: $source (textArg=${text.length} chars, " +
                "instruction='${taskInstruction.take(80)}')",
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
                runCatching {
                    element.node.nodeInfo.performAction(
                        AccessibilityNodeInfo.ACTION_CLICK,
                    )
                }
                Thread.sleep(250)
                node = focusedEditable(service) ?: element.node.nodeInfo
            }
        }
        val target = node ?: return "paste fail: koi input field nahi mila"
        // HAR paste pre-verify gate (har app): sahi field/content/
        // attach option analyze, ainvi paste mana.
        run {
            val cm = getSystemService(ClipboardManager::class.java)
            val desc = runCatching { cm.primaryClipDescription }
                .getOrNull()
            val clipImage = desc != null &&
                (0 until desc.mimeTypeCount).any {
                    desc.getMimeType(it).startsWith("image/")
                }
            val clipText = desc != null &&
                (0 until desc.mimeTypeCount).any {
                    desc.getMimeType(it).startsWith("text/")
                }
            GeminiLiveProtocol.pastePreVerifyBlock(
                taskInstruction.ifBlank { lastUserInstruction },
                text,
                listOfNotNull(
                    target.hintText?.toString(),
                    target.contentDescription?.toString(),
                    target.text?.toString(),
                ).joinToString(" "),
                target.viewIdResourceName, target.isEditable,
                captureSnapshot().map { it.label },
                clipboardIsImage = clipImage,
                clipboardHasText = clipText,
                hasCapturedPhoto = capturedImage != null,
            )?.let { block ->
                GeminiLiveLog.log("Paste pre-verify gate: $block")
                return block
            }
            GeminiLiveLog.log(
                "Paste pre-verify gate: OK field=" +
                    "'${target.hintText ?: target.viewIdResourceName}'",
            )
        }
        if (text.isNotEmpty()) {
            pasteEscalation(service, target, text)?.let { return it }
            // App ka apna keyboard hai hi nahi; akhri fallback exact
            // ACTION_SET_TEXT hai (har keyboard par chalta hai).
            if (setTextOnNode(target, text)) {
                Thread.sleep(150)
                return "paste set-text se ho gaya, field mein ab hai: " +
                    "'${readBackFieldText(service, target)}'"
            }
            return "paste fail: field mein ab " +
                "'${readBackFieldText(service, target)}' hai, type_text try karo"
        }
        // Bina text lekin taskLink poora hai aur clipboard kata
        // ho to poora taskLink hi paste hoga.
        if (text.isEmpty() && taskLink.isNotBlank()) {
            val clipNow = runCatching {
                getSystemService(ClipboardManager::class.java)
                    .primaryClip?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)?.coerceToText(this)
                    ?.toString().orEmpty()
            }.getOrDefault("")
            if (GeminiLiveProtocol.isTruncatedUrl(clipNow) ||
                (clipNow.contains("http") && clipNow != taskLink)
            ) {
                GeminiLiveLog.log(
                    "Paste exact link: clipboard kata/alag tha, " +
                        "poora taskLink (${taskLink.length} chars) paste",
                )
                return pasteIntoField(taskLink)
            }
        }
        // Bina text: maujooda clipboard, escalation se paste karo.
        // Purana pehle clear (append sirf user kahe to).
        if (!GeminiLiveProtocol.wantsAppend(taskInstruction)) {
            clearFieldVerified(service, target)
        }
        pasteEscalation(service, target, "")?.let { return it }
        val clip = runCatching {
            getSystemService(ClipboardManager::class.java).primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        }.getOrDefault("")
        val ok = runCatching {
            target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }.getOrDefault(false)
        Thread.sleep(150)
        val actual = readBackFieldText(service, target)
        val verified = clip.isEmpty() ||
            GeminiLiveProtocol.pasteVerified(clip, actual)
        GeminiLiveLog.log(
            "Tool paste clipboard ok=$ok verified=$verified field='$actual'",
        )
        return if (ok && verified) {
            "paste ho gaya, field mein ab hai: '$actual'"
        } else if (clip.isNotEmpty()) {
            // Clipboard parh sakay to set-text fallback se wahi likh do.
            val before = effectiveFieldText(target)
            val appendMode =
                GeminiLiveProtocol.wantsAppend(taskInstruction)
            if (!appendMode) clearFieldVerified(service, target)
            if (setTextOnNode(
                    target,
                    if (appendMode && before.isNotEmpty()) {
                        before + clip
                    } else {
                        clip
                    },
                )
            ) {
                Thread.sleep(150)
                "paste set-text se ho gaya, field mein ab hai: " +
                    "'${readBackFieldText(service, target)}'"
            } else {
                "paste fail, field mein ab '$actual' hai"
            }
        } else {
            "paste fail: clipboard khali hai ya background mein parhna " +
                "allowed nahi, text de kar paste karo ya type_text use karo"
        }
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
            // Chrome installed ho to site Chrome mein hi kholo:
            // default browser (Aloha waghera) khulne se task app
            // confusion hota tha.
            // Ad-block browser pehle (Brave waghera), user Chrome
            // bole to Chrome hi exact command jeetegi.
            val browsers = GeminiLiveProtocol.ADBLOCK_BROWSERS +
                "com.android.chrome"
            val installedBrowsers = browsers.filter {
                packageManager.getLaunchIntentForPackage(it) != null
            }
            // 1.2.9: sirf IS task mein bola gaya browser naam jeetega,
            // purani baat nahi. Ek dafa browser pin ho gaya (ya site
            // pehle se kisi browser mein khuli hai) to wahi rahega:
            // Brave download site ke baad Chrome switch band.
            GeminiLiveProtocol.preferredBrowserPackage(
                installedBrowsers,
                taskInstruction,
                pinned = taskBrowserPackage,
                foreground = currentPackage(),
            )?.let { browserPkg ->
                viewIntent.setPackage(browserPkg)
                expectedPackage = browserPkg
                if (taskBrowserPackage != browserPkg) {
                    GeminiLiveLog.log(
                        "Browser pin: $browserPkg (is task mein " +
                            "switch nahi hoga)",
                    )
                }
                taskBrowserPackage = browserPkg
                GeminiLiveLog.log("Browser priority: $browserPkg")
            }
            startActivity(viewIntent)
            // Khud kholi hui site hai, ad redirect samajh kar mat kaato.
            // expectedPackage purani app par rakha to instant-cut usay
            // ad samajh kar kaat deta tha; ab deliberate flag + adopt.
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
        // 1.2.9: play/app task mein purana browser (Brave) task app
        // nahi hai; wahan wapas bhejna galat tha. Browser sirf tab
        // task app hai jab is task mein browser pin/site khuli ho.
        if (GeminiLiveProtocol.isBrowserPackage(expected) &&
            taskBrowserPackage == null
        ) {
            GeminiLiveLog.log(
                "Own-app recovery: purana browser $expected task app " +
                    "nahi, expected saaf kar diya",
            )
            expectedPackage = null
            return false
        }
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
        // Browser ke andar redirect ad (new tab / same tab): package
        // wahi Chrome hai, purana package-cut isay pakarta hi nahi tha.
        if (toolName !in setOf("close_ad_tab", "dismiss_popup") &&
            GeminiLiveProtocol.isBrowserPackage(currentPackage()) &&
            adState.original?.host != null
        ) {
            val current = currentPageCheckpoint()
            val nav = GeminiLiveProtocol.classifyBrowserNav(
                adState.original, current, allElementTexts(),
                deliberate = System.currentTimeMillis() <
                    deliberateBrowserUntilMs,
            )
            if (nav == GeminiLiveProtocol.BrowserNav.NEW_TAB_AD ||
                nav == GeminiLiveProtocol.BrowserNav.SAME_TAB_REDIRECT_AD
            ) {
                return recoverBrowserAd(nav, current)
            }
            if (current.host != null &&
                !GeminiLiveProtocol.isAdHost(current.host) &&
                nav != GeminiLiveProtocol.BrowserNav.UNKNOWN_NEW_SITE
            ) {
                adState = adState.copy(original = current)
            } else if (nav ==
                GeminiLiveProtocol.BrowserNav.UNKNOWN_NEW_SITE &&
                current.host != null &&
                !GeminiLiveProtocol.hasAdSignals(allElementTexts())
            ) {
                // Search result jaisi asal navigation: checkpoint naya.
                adState = adState.copy(
                    original = current, failuresOnSite = 0,
                )
            }
        }
        if (toolName in setOf(
                "open_app", "open_url", "open_settings", "share_text",
                "share_latest_image", "dial_number", "press_home",
                "press_recents", "dismiss_popup",
            )
        ) {
            return null
        }
        val current = currentPackage()
        val decision = GeminiLiveProtocol.adCutDecision(
            expectedPackage, current, taskInstruction,
            screenTexts = allElementTexts(),
            deliberateBrowser =
                System.currentTimeMillis() < deliberateBrowserUntilMs,
        )
        if (!decision.cut) {
            if (current != null &&
                GeminiLiveProtocol.isBrowserPackage(current) &&
                !GeminiLiveProtocol.isBrowserPackage(expectedPackage)
            ) {
                GeminiLiveLog.log(
                    "Browser site rakhi, cut nahi: $current " +
                        "(${decision.reason})",
                )
                expectedPackage = current
            }
            return null
        }
        adRecoveriesThisTask++
        GeminiLiveLog.log(
            "Ad redirect #$adRecoveriesThisTask: $current khul gaya " +
                "(task app $expectedPackage tha), wajah: " +
                "${decision.reason}, sirf ek back, checkpoint se resume",
        )
        val backed = GestureController.performGlobalAction(
            AccessibilityService.GLOBAL_ACTION_BACK,
        )
        Thread.sleep(700)
        var after = currentPackage()
        if (GeminiLiveProtocol.samePackage(after, current)) {
            // Ek dafa aur back (redirect chain ho sakti hai).
            GestureController.performGlobalAction(
                AccessibilityService.GLOBAL_ACTION_BACK,
            )
            Thread.sleep(700)
            after = currentPackage()
        }
        GeminiLiveLog.log(
            "Ad redirect recovery: back=$backed ab package=$after " +
                "(expected $expectedPackage)",
        )
        return GeminiLiveProtocol.adRecoveryMessage(
            current, checkpoints, adRecoveriesThisTask,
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

    private var captchaAttempts = 0
    private var lastCaptchaKind = GeminiLiveProtocol.CaptchaKind.NONE

    /**
     * Smart load wait: spinner/progress khatam + screen 2 poll stable.
     * Fixed sleep nahi; page jaldi load ho to foran wapis.
     */
    private fun waitForLoad(timeoutSec: Int): String {
        val timeoutMs = timeoutSec.coerceIn(2, 30) * 1000L
        val started = System.currentTimeMillis()
        var lastHash = Int.MIN_VALUE
        var stablePolls = 0
        while (System.currentTimeMillis() - started < timeoutMs) {
            val sums = summaries(captureSnapshot())
            val loading = GeminiLiveProtocol.pageLoading(sums)
            val hash = sums.joinToString("|") {
                it.index.toString() + it.label
            }.hashCode()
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
            Thread.sleep(150)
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
        var target = findByLabel(wanted)
        if (target == null && index > 0) {
            GeminiLiveLog.log(
                "SelectOption: dropdown index $index khol raha hun",
            )
            tapElement(index, longPress = false)
            Thread.sleep(450)
            target = findByLabel(wanted)
        }
        var scrolls = 0
        while (target == null && scrolls < 4) {
            scrollTool("down", -1, "dhundo")
            Thread.sleep(250)
            target = findByLabel(wanted)
            scrolls++
        }
        val el = target ?: return "OPTION NAHI MILA: '$wanted' list " +
            "mein nahi dikha. Screen parh kar exact option naam " +
            "dekho, phir select_option dobara call karo."
        val result = tapElement(el.index, longPress = false)
        Thread.sleep(350)
        val after = summaries(captureSnapshot())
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

    /** Page par text dhundo chhote dhundo scroll steps mein. */
    private fun findOnPage(text: String): String {
        val wanted = text.trim()
        if (wanted.isEmpty()) return "text khali hai"
        var target = findByLabel(wanted)
        var scrolls = 0
        while (target == null && scrolls < 6) {
            scrollTool("down", -1, "dhundo")
            Thread.sleep(250)
            target = findByLabel(wanted)
            scrolls++
        }
        val el = target ?: return "PAGE PAR NAHI MILA: '$wanted' " +
            "$scrolls scroll ke baad bhi nahi dikha. browser_menu" +
            "(find_in_page) try karo ya desktop_site on karke dekho."
        GeminiLiveLog.log(
            "FindOnPage: '$wanted' index ${el.index} " +
                "scrolls=$scrolls",
        )
        return "PAGE PAR MIL GAYA: '${el.label.take(60)}' index " +
            "${el.index} par hai ($scrolls scroll lage). Ab wahi " +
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
            Thread.sleep(450)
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
        Thread.sleep(400)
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
        Thread.sleep(300)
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
        if (wanted.isEmpty()) return "file naam khali hai"
        // Exact naam lazmi: partial match par galat file uth sakti hai.
        var target = findByLabel(wanted, minScore = 80)
        var scrolls = 0
        while (target == null && scrolls < 4) {
            scrollTool("down", -1, "dhundo")
            Thread.sleep(250)
            target = findByLabel(wanted, minScore = 80)
            scrolls++
        }
        val el = target ?: return "FILE NAHI MILI: '$wanted' picker " +
            "mein nahi dikhi. Galat file select mat karo; picker " +
            "mein folder/Downloads/Recent dekh kar sahi jagah jao, " +
            "phir upload_file dobara call karo."
        val result = tapElement(el.index, longPress = false)
        Thread.sleep(500)
        val after = summaries(captureSnapshot())
        val stillPicker = after.any {
            GeminiLiveProtocol.optionMatchScore(it.label, wanted) >= 80
        }
        GeminiLiveLog.log(
            "UploadFile: '$wanted' index ${el.index} tap=$result " +
                "stillPicker=$stillPicker",
        )
        return "FILE SELECT HO GAYI: '${el.label.take(60)}' tap ho " +
            "gayi." + if (stillPicker) {
            " Picker abhi khula lagta hai, Open/Select/Done button " +
                "screen parh kar tap karo."
        } else {
            " Upload progress wait_for_load se verify karo, phir " +
                "submit se pehle file naam check karo."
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
            if (returned.host != original.host) {
                val closed = if (
                    nav == GeminiLiveProtocol.BrowserNav.NEW_TAB_AD
                ) {
                    tryCloseAdTab(original, current)
                } else {
                    false
                }
                returned = currentPageCheckpoint()
                if (!closed && returned.host != original.host) {
                    // Ek back: asal tareeqa. New tab mein bhi back
                    // original tab/page par le jata hai.
                    GestureController.performGlobalAction(
                        AccessibilityService.GLOBAL_ACTION_BACK,
                    )
                    Thread.sleep(800)
                    returned = currentPageCheckpoint()
                    GeminiLiveLog.log(
                        "Ad recovery ek back: ab host=${returned.host} " +
                            "(original ${original.host})",
                    )
                }
                if (returned.host != original.host &&
                    returned.host != null &&
                    (GeminiLiveProtocol.isAdHost(returned.host) ||
                        returned.host == current.host)
                ) {
                    // Redirect chain: sirf ek aur back, fresh open nahi.
                    GestureController.performGlobalAction(
                        AccessibilityService.GLOBAL_ACTION_BACK,
                    )
                    Thread.sleep(800)
                    returned = currentPageCheckpoint()
                    GeminiLiveLog.log(
                        "Ad recovery dusra back (chain): " +
                            "ab host=${returned.host}",
                    )
                }
            }
            val backOnOriginal = returned.host == original.host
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
        return if (navAfter == GeminiLiveProtocol.BrowserNav.NEW_TAB_AD ||
            navAfter ==
            GeminiLiveProtocol.BrowserNav.SAME_TAB_REDIRECT_AD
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
     * New tab ad ko tab grid se band karo: tabs button, original tab
     * card chuno, phir ad tab ka close X. Na mile to false, caller
     * ek back karega. Original tab kabhi close nahi karna.
     */
    private fun tryCloseAdTab(
        original: GeminiLiveProtocol.PageCheckpoint,
        adPage: GeminiLiveProtocol.PageCheckpoint,
    ): Boolean {
        val snapshot = captureSnapshot()
        val tabsButton = snapshot.firstOrNull { el ->
            val vid = (el.node.nodeInfo.viewIdResourceName ?: "")
                .lowercase()
            vid.contains("tab_switcher") || vid.contains("tabs_button") ||
                el.label.lowercase().contains("switch or close tabs")
        } ?: return false
        GeminiLiveLog.log(
            "Ad tab close: tabs button index ${tabsButton.index} " +
                "'${tabsButton.label}'",
        )
        performTap(tabsButton, false, "Tabs button")
        Thread.sleep(700)
        var grid = captureSnapshot()
        fun cardFor(host: String?, title: String): SnapshotElement? {
            if (host == null && title.isBlank()) return null
            return grid.firstOrNull { el ->
                val l = el.label.lowercase()
                (host != null && l.contains(host)) ||
                    (title.isNotBlank() &&
                        l.contains(title.lowercase().take(24)))
            }
        }
        val originalCard = cardFor(original.host, original.title)
        if (originalCard != null) {
            performTap(originalCard, false, "Original tab card")
            Thread.sleep(700)
            val now = currentPageCheckpoint()
            if (now.host == original.host) {
                GeminiLiveLog.log(
                    "Ad tab close: original tab par wapas " +
                        "(${original.host}), ad tab peeche reh gaya",
                )
                // Ad tab bhi saaf karo taake dobara wahi na khule.
                val snap2 = captureSnapshot()
                val tabs2 = snap2.firstOrNull { el ->
                    val vid = (el.node.nodeInfo.viewIdResourceName ?: "")
                        .lowercase()
                    vid.contains("tab_switcher") ||
                        el.label.lowercase()
                            .contains("switch or close tabs")
                }
                if (tabs2 != null) {
                    performTap(tabs2, false, "Tabs button dobara")
                    Thread.sleep(700)
                    grid = captureSnapshot()
                    val adCard = cardFor(adPage.host, adPage.title)
                    val closeButtons = grid.filter { el ->
                        val vid = (el.node.nodeInfo.viewIdResourceName
                            ?: "").lowercase()
                        vid.contains("close") ||
                            el.label.lowercase().contains("close tab")
                    }
                    val closeForAd = if (adCard != null) {
                        closeButtons.minByOrNull { el ->
                            val dx = el.intRect().left -
                                adCard.intRect().right
                            val dy = el.intRect().top -
                                adCard.intRect().top
                            dx * dx + dy * dy
                        }
                    } else {
                        null
                    }
                    if (closeForAd != null) {
                        performTap(closeForAd, false, "Ad tab close X")
                        Thread.sleep(500)
                        grid = captureSnapshot()
                        cardFor(original.host, original.title)?.let {
                            performTap(it, false, "Original tab phir")
                            Thread.sleep(600)
                        }
                    } else {
                        // Close X na mile to original card tap karke
                        // grid se bahar, ad tab peeche hi rahega.
                        cardFor(original.host, original.title)?.let {
                            performTap(it, false, "Original tab phir")
                            Thread.sleep(600)
                        }
                    }
                }
                return currentPageCheckpoint().host == original.host
            }
        }
        // Grid mein original na mile: back karke grid band, caller back.
        GestureController.performGlobalAction(
            AccessibilityService.GLOBAL_ACTION_BACK,
        )
        Thread.sleep(500)
        GeminiLiveLog.log(
            "Ad tab close: original card nahi mila, back fallback",
        )
        return false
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
                    MediaStore.MediaColumns.DATE_ADDED + " DESC",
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
        return out
    }

    /**
     * Download sabar: tap karke khush nahi hona. DownloadManager + storage
     * (Downloads/Images/Video/Audio, pending flag) poll karo, progress
     * log mein, success sirf file verify honay par.
     */
    private fun waitForDownload(timeoutSec: Int, nameHint: String): String {
        if (taskLink.isNotBlank() && downloadedForLink == taskLink &&
            downloadedFileName.isNotBlank()
        ) {
            GeminiLiveLog.log(
                "Download ek dafa verify: wahi link dobara nahi, " +
                    "file=$downloadedFileName",
            )
            return "DOWNLOAD MUKAMMAL HO GAYA (pehle hi verified " +
                "file: $downloadedFileName). Wahi video dobara " +
                "download mat karo, agla step/done."
        }
        val timeoutMs = timeoutSec.coerceIn(10, 600) * 1000L
        val startMs = System.currentTimeMillis()
        val startSec = startMs / 1000
        val hint = nameHint.trim().lowercase()
        fun hintMatches(name: String): Boolean =
            hint.isEmpty() || name.lowercase().contains(hint)
        val baseline = recentStoredFiles()
        val baselineKeys = baseline.map {
            "${it.name}|${it.addedSec}|${it.size}|${it.pending}"
        }.toSet()
        // Download pehle hi mukammal ho chuka ho (tap ke foran baad wait
        // call hua): pichhle 3 minute ki nayi file, hint match ho to.
        val recentComplete = baseline.firstOrNull {
            !it.pending && it.size > 0 && it.addedSec >= startSec - 180 &&
                hintMatches(it.name) && hint.isNotEmpty()
        }
        val dm = getSystemService(DownloadManager::class.java)
        var sawActiveOrPending = false
        val pendingNamesSeen = mutableSetOf<String>()
        var lastPercent: Int? = null
        var lastStatusMs = 0L
        var stableFile: StoredFile? = null
        var stablePolls = 0
        var preparingSinceMs = 0L
        var sawPreparing = false
        var readyTapSignature = ""
        var readyTapAtMs = 0L
        var adPageHandled = false
        GeminiLiveLog.log(
            "Tool wait_for_download: timeout=${timeoutMs / 1000}s " +
                "hint='${nameHint}' baselineFiles=${baseline.size}",
        )
        while (running.get()) {
            val elapsed = System.currentTimeMillis() - startMs
            lastActivityMs = System.currentTimeMillis()
            // Download page state pehle: Preparing bounded wait,
            // Download Now appear hote hi khud tap, ad page download
            // kabhi nahi. Sirf file wait karke ruke rehna asal bug tha.
            if (GeminiLiveProtocol.isBrowserPackage(currentPackage())) {
                val snap = runCatching { captureSnapshot() }
                    .getOrDefault(emptyList())
                val sums = summaries(snap)
                val texts = allElementTexts()
                val page = currentPageCheckpoint()
                val state = GeminiLiveProtocol.downloadPageState(
                    sums, texts, page.host, adState.original?.host,
                    afterPreparing = sawPreparing,
                )
                when (state) {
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
                        if (preparingSinceMs == 0L) {
                            preparingSinceMs = System.currentTimeMillis()
                            GeminiLiveLog.log(
                                "Download page Preparing: bounded " +
                                    "wait, Download Now ate hi tap",
                            )
                        } else if (System.currentTimeMillis() -
                            preparingSinceMs >= 20_000
                        ) {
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
                        val pick = GeminiLiveProtocol
                            .pickReadyDownloadButton(
                                sums, texts, sawPreparing,
                            )
                        val target = pick?.let { pk ->
                            snap.firstOrNull { it.index == pk.index }
                        }
                        if (target != null) {
                            val sig = GeminiLiveProtocol
                                .buttonSignature(
                                    target.label, page.host,
                                    target.intRect(),
                                )
                            val nowMs = System.currentTimeMillis()
                            // Ek download ek dafa: READY button
                            // ek hi tap; dobara sirf 60s baad jab
                            // koi download nazar hi na aya ho.
                            if (sig != readyTapSignature ||
                                (!sawActiveOrPending &&
                                    nowMs - readyTapAtMs >= 60_000)
                            ) {
                                readyTapSignature = sig
                                readyTapAtMs = nowMs
                                preparingSinceMs = 0L
                                GeminiLiveLog.log(
                                    "Download page READY: " +
                                        "'${target.label}' index " +
                                        "${target.index} khud tap " +
                                        "(preparing=$sawPreparing)",
                                )
                                performTap(
                                    target, false,
                                    "Ready download ${target.index}",
                                )
                                if (taskLink.isNotBlank()) {
                                    downloadStartedForLink = taskLink
                                }
                                Thread.sleep(700)
                            }
                        }
                    }
                    GeminiLiveProtocol.DownloadPageState.UNKNOWN -> {
                        preparingSinceMs = 0L
                    }
                }
            }
            // DownloadManager rows (own + visible downloads).
            var active = 0
            var failed = 0
            var percent: Int? = null
            var activeTitle: String? = null
            runCatching {
                dm?.query(DownloadManager.Query())?.use { cursor ->
                    val statusIdx = cursor.getColumnIndex(
                        DownloadManager.COLUMN_STATUS,
                    )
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
                        if (modified > 0 && modified < startMs - 10 * 60_000L) {
                            continue
                        }
                        when (cursor.getInt(statusIdx)) {
                            DownloadManager.STATUS_RUNNING,
                            DownloadManager.STATUS_PENDING,
                            DownloadManager.STATUS_PAUSED,
                            -> {
                                active++
                                if (titleIdx >= 0) {
                                    activeTitle = cursor.getString(titleIdx)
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
                                if (done >= 0 && total > 0) {
                                    percent = (done * 100 / total).toInt()
                                }
                            }
                            DownloadManager.STATUS_FAILED -> failed++
                        }
                    }
                }
            }
            val files = recentStoredFiles()
            val pendingFiles = files.filter {
                it.pending && it.addedSec >= startSec - 600 &&
                    hintMatches(it.name)
            }
            pendingFiles.forEach { pendingNamesSeen.add(it.name) }
            // Verified file: pending tha ab complete, ya baseline se nayi
            // complete file, size stable do polls.
            var verified: StoredFile? = null
            val candidates = files.filter {
                !it.pending && it.size > 0 && hintMatches(it.name) &&
                    (it.name in pendingNamesSeen ||
                        ("${it.name}|${it.addedSec}|${it.size}|${it.pending}" !in
                            baselineKeys && it.addedSec >= startSec - 5))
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
            if (verified == null && recentComplete != null && active == 0 &&
                pendingFiles.isEmpty() && elapsed >= 3000
            ) {
                verified = recentComplete
            }
            if (active > 0 || pendingFiles.isNotEmpty()) {
                sawActiveOrPending = true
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
                        GeminiLiveLog.log(
                            "Exact downloaded file yaad: ${f.name} " +
                                "mime=${f.mime}",
                        )
                    }
                    if (taskLink.isNotBlank()) {
                        downloadedForLink = taskLink
                    }
                    GeminiLiveLog.log(
                        "Tool wait_for_download: COMPLETE file=${f?.name} " +
                            "size=${f?.size} elapsed=${elapsed / 1000}s",
                    )
                    return "DOWNLOAD MUKAMMAL HO GAYA (verified file: " +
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
            Thread.sleep(700)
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
        val downloaded = (newTs ?: 0) > (beforeTs ?: 0)
        if (downloaded) {
            GeminiLiveProtocol.pickCapturedImage(
                beforeId, latestImageRecords(),
            )?.let { rememberCapturedImage(it, "download_current_image") }
        }
        GeminiLiveLog.log(
            "Tool download_current_image: attempts=$attempts " +
                "mediaStoreNew=$downloaded screenChanged=${screenHash() != beforeHash}",
        )
        return when {
            downloaded ->
                "IMAGE DOWNLOAD HO GAYI (verified, gallery mein nayi image hai). " +
                    "Share kaha ho to ab share_latest_image call karo."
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
    private fun shareLatestImage(
        app: String = "", to: String = "", text: String = "",
        exactPhotoOnly: Boolean = false,
    ): String {
        // attach_exact_image: asal captured photo hi jayegi,
        // baad ki downloaded file/screenshot uski jagah nahi.
        val useDownloaded = !exactPhotoOnly &&
            downloadedFileUri != null &&
            downloadedFileAtMs >= capturedImageAtMs
        val uri: Uri
        val name: String
        val mime: String
        if (useDownloaded) {
            uri = downloadedFileUri!!
            name = downloadedFileName
            mime = downloadedFileMime
        } else {
            val pair = latestImageUri()
                ?: return "SHARE FAIL: gallery mein koi image nahi mili. " +
                    "Pehle photo lo ya download_current_image se " +
                    "download karo."
            uri = pair.first
            name = pair.second
            mime = "image/*"
        }
        val pkg = GeminiLiveProtocol.shareTargetPackage(app)
        return try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                if (text.isNotBlank()) putExtra(Intent.EXTRA_TEXT, text)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (pkg != null &&
                packageManager.getLaunchIntentForPackage(pkg) != null
            ) {
                send.setPackage(pkg)
                expectedPackage = pkg
                // WhatsApp exact number: jid se seedha usi chat mein,
                // random contact select honay ka sawal hi nahi.
                if (pkg == "com.whatsapp") {
                    val number = to.ifBlank {
                        GeminiLiveProtocol.extractPhoneDigits(
                            taskInstruction,
                        ).firstOrNull() ?: ""
                    }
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
                if (pkg == "com.google.android.gm" &&
                    to.contains("@")
                ) {
                    send.putExtra(Intent.EXTRA_EMAIL, arrayOf(to.trim()))
                }
                startActivity(
                    send.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                GeminiLiveLog.log(
                    "Tool share/attach direct: app=$app pkg=$pkg " +
                        "file=$name to=${to.take(24)}",
                )
                "EXACT FILE $app MEIN ATTACH HO GAYI (file: $name" +
                    (if (to.isNotBlank()) ", to: $to" else "") +
                    (if (text.isNotBlank()) {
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
        val size = args.optInt("size", 40).coerceIn(18, 64)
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
        val bitmap = captureFrameBitmap()
            ?: return "save fail: screen frame nahi mila"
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

    private fun takePhoto(): String {
        val snapshot = captureSnapshot()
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
            tapped = gestureTapAt(
                rect.centerX(), rect.centerY(), "Take photo",
                GeminiLiveProtocol.CAMERA_TAP_DURATION_MS,
            )
        } else {
            GeminiLiveLog.log("Tool take_photo: shutter candidate nahi mila")
        }
        var verified = pollPhotoVerified(beforeHash, beforeTs, 900)
        if (!verified) {
            // Fallback: bottom-center shutter zone.
            val fx = screenW / 2
            val fy = (screenH * 0.885).toInt()
            GeminiLiveLog.log(
                "Tool take_photo: verify nahi hua, fallback tap ($fx,$fy)",
            )
            method += "+fallback-coordinate"
            tapped = gestureTapAt(
                fx, fy, "Take photo fallback",
                GeminiLiveProtocol.CAMERA_TAP_DURATION_MS,
            ) || tapped
            verified = pollPhotoVerified(beforeHash, beforeTs, 900)
        }
        // Exact nayi photo ki pehchan yaad karo taake send/share par
        // wahi file jaye, gallery se koi aur select na ho.
        var captured: GeminiLiveProtocol.ImageRecord? = null
        if (verified) {
            val deadline = System.currentTimeMillis() + 2500
            while (System.currentTimeMillis() < deadline) {
                captured = GeminiLiveProtocol.pickCapturedImage(
                    beforeId, latestImageRecords(),
                )
                if (captured != null) break
                Thread.sleep(150)
            }
            captured?.let { rememberCapturedImage(it, "take_photo") }
        }
        GeminiLiveLog.log(
            "Tool take_photo: method=$method tapped=$tapped " +
                "verified=$verified file=${captured?.name ?: "-"} " +
                "id=${captured?.id ?: -1}",
        )
        return if (verified) {
            "photo le li gayi (verified, method=$method" +
                (captured?.let {
                    ", exact file ${it.name} id=${it.id} yaad kar li hai; " +
                        "send/share karna ho to share_latest_image use " +
                        "karo, gallery se koi aur photo select mat karo"
                } ?: "") + ")"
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
        val snapshot = captureSnapshot()
        val beforeState = GeminiLiveProtocol.cameraState(summaries(snapshot))
        GeminiLiveLog.log(
            "Tool flip_camera: pehle camera state=" +
                "${beforeState.facing} (${beforeState.evidence})",
        )
        val ranked = GeminiLiveProtocol.flipCandidatesRanked(
            cameraCandidates(snapshot), screenW, screenH,
        )
        val attempts = mutableListOf<String>()
        // Top candidates bari bari: node click, phir real gesture.
        for (pick in ranked.take(3)) {
            val element = snapshot.firstOrNull { it.index == pick.index }
                ?: continue
            val rect = effectiveRect(element)
            val beforeHash = screenHash()
            cursor?.moveToAndPulse(rect.centerX(), rect.centerY())
            val nodeOk = runCatching {
                element.node.nodeInfo.performAction(
                    AccessibilityNodeInfo.ACTION_CLICK,
                )
            }.getOrDefault(false)
            var changed = waitForScreenChange(beforeHash, 500) ||
                flipLabelChanged(snapshot)
            attempts.add(
                "index${pick.index}'${pick.label}' node(ok=$nodeOk," +
                    "changed=$changed)",
            )
            GeminiLiveLog.log(
                "Tool flip_camera attempt: index ${pick.index} " +
                    "'${pick.label}' viewId=${pick.viewId ?: "-"} " +
                    "bounds=${pick.rect} method=node changed=$changed",
            )
            if (!changed) {
                val tapped = gestureTapAt(
                    rect.centerX(), rect.centerY(), "Flip camera",
                    GeminiLiveProtocol.CAMERA_TAP_DURATION_MS,
                )
                changed = waitForScreenChange(beforeHash, 500)
                attempts.add(
                    "index${pick.index} gesture(done=$tapped," +
                        "changed=$changed)",
                )
                GeminiLiveLog.log(
                    "Tool flip_camera attempt: index ${pick.index} " +
                        "method=gesture center=(${rect.centerX()}," +
                        "${rect.centerY()}) changed=$changed",
                )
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
                val afterState = GeminiLiveProtocol.facingAfterFlip(
                    beforeState.facing,
                    summaries(captureSnapshot()),
                )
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
            15,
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

    /** Installed launchable apps cache + phonetic index (UI mein nahi). */
    private fun refreshAppCache(): List<GeminiLiveProtocol.CachedApp> {
        val started = System.currentTimeMillis()
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = runCatching {
            packageManager.queryIntentActivities(intent, 0)
                .mapNotNull { info ->
                    val label = info.loadLabel(packageManager)
                        ?.toString()?.trim().orEmpty()
                    val pkg = info.activityInfo?.packageName.orEmpty()
                    if (label.isBlank() || pkg.isBlank()) null
                    else GeminiLiveProtocol.CachedApp(label, pkg)
                }
                .distinctBy { it.packageName }
                .sortedBy { it.label.lowercase() }
                .take(300)
        }.getOrDefault(emptyList())
        appCache = apps
        val index = mutableMapOf<String, GeminiLiveProtocol.CachedApp>()
        apps.forEach { app ->
            val label = app.label.lowercase()
            index.putIfAbsent(label, app)
            index.putIfAbsent(label.replace(" ", ""), app)
            index.putIfAbsent(
                GeminiLiveProtocol.phoneticKey(app.label), app,
            )
        }
        appIndex = index
        GeminiLiveLog.log(
            "App cache tayyar: ${apps.size} apps, phonetic index " +
                "${index.size} keys (${System.currentTimeMillis() - started}ms, " +
                "background, UI mein list nahi)",
        )
        return apps
    }

    private fun refreshAppCacheAsync() {
        Thread { runCatching { refreshAppCache() } }.start()
    }

    private fun registerPackageReceiver() {
        if (packageReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                refreshAppCacheAsync()
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        runCatching { registerReceiver(receiver, filter) }
            .onSuccess { packageReceiver = receiver }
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
        var match = GeminiLiveProtocol.resolveAppFast(name, appCache, appIndex)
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
        expectedPackage = pkg
        val intent = packageManager.getLaunchIntentForPackage(pkg)
            ?: return "app \"$name\" launch nahi ho sakta"
        intent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or
                Intent.FLAG_ACTIVITY_NO_ANIMATION,
        )
        startActivity(intent)
        GeminiLiveLog.log(
            "Tool open_app '$name' -> ${app.label} ($pkg) " +
                "cache=${if (cacheHit) "hit" else "miss-refresh"} " +
                "resolveMs=${System.currentTimeMillis() - started}",
        )
        // Poll until the app is actually foreground (max ~1.2s).
        var deadline = System.currentTimeMillis() + 1200
        while (System.currentTimeMillis() < deadline) {
            if (GeminiLiveProtocol.samePackage(currentPackage(), pkg)) break
            Thread.sleep(GeminiLiveProtocol.OPEN_APP_POLL_MS)
        }
        var foreground = currentPackage()
        if (!GeminiLiveProtocol.samePackage(foreground, pkg)) {
            // Galat app khul gayi (Instagram ki jagah Threads) YA apni
            // app hi samne reh gayi (VPN launch foreground na hua):
            // dono surat mein sahi app dobara kholo. Apni app par
            // ruk kar usi ko task screen samajhna hi asal bug tha.
            if (foreground != null && !GeminiLiveProtocol.samePackage(foreground, packageName)) {
            GeminiLiveLog.log(
                "Open app verify fail: '$name' ke liye $pkg chahiye " +
                    "tha, khula $foreground. Back karke sahi khol " +
                    "raha hun",
            )
            GestureController.performGlobalAction(
                AccessibilityService.GLOBAL_ACTION_BACK,
            )
            }
            Thread.sleep(400)
            startActivity(intent)
            deadline = System.currentTimeMillis() + 2500
            while (System.currentTimeMillis() < deadline) {
                if (GeminiLiveProtocol.samePackage(currentPackage(), pkg)) break
                Thread.sleep(GeminiLiveProtocol.OPEN_APP_POLL_MS)
            }
            foreground = currentPackage()
        }
        return if (GeminiLiveProtocol.samePackage(foreground, pkg)) {
            "opened ${app.label} (verify: $pkg foreground hai)"
        } else {
            "OPEN VERIFY NAHI HUA: ${app.label} ($pkg) manga tha, " +
                "foreground ab $foreground hai. Ye app khuli NAHI hai, " +
                "checkpoint/done mat samjho. Sahi app dobara kholo, " +
                "apni ya milti julti app par kaam mat karo."
        }
    }

    /** Blocking confirm dialog on overlay window; false on timeout/denial. */
    private fun confirmWithUser(message: String): Boolean {
        confirmDialogOpen = true
        val latch = CountDownLatch(1)
        var approved = false
        var dialogRef: AlertDialog? = null
        mainHandler.post {
            try {
                val dialog = AlertDialog.Builder(this)
                    .setTitle("FreePilot Live - confirm karo")
                    .setMessage(message)
                    .setPositiveButton("Haan, karo") { _, _ ->
                        approved = true; latch.countDown()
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
                dialogRef = dialog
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
        mainHandler.post { runCatching { dialogRef?.dismiss() } }
        confirmDialogOpen = false
        lastActivityMs = System.currentTimeMillis()
        return approved
    }

    override fun onDestroy() {
        MobilerunAccessibilityService.userTouchListener = null
        MobilerunAccessibilityService.screenChangeListener = null
        packageReceiver?.let { runCatching { unregisterReceiver(it) } }
        packageReceiver = null
        userStopped = true
        socketGeneration.incrementAndGet()
        setupTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        setupTimeoutRunnable = null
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
