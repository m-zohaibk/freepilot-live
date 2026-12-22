package com.mobilerun.portal.geminilive

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.CompoundButton
import android.widget.Switch
import android.widget.EditText
import android.widget.RadioGroup
import android.text.Editable
import android.text.TextWatcher
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.mobilerun.portal.R
import com.mobilerun.portal.service.MobilerunAccessibilityService
import com.mobilerun.portal.input.FreePilotKeyboardIME

class GeminiLiveActivity : AppCompatActivity() {

    private lateinit var keyField: EditText
    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var echoGateBox: CompoundButton
    private lateinit var showCursorBox: CompoundButton
    private lateinit var silentModeBox: CompoundButton
    private var pulseAnimator: android.animation.ObjectAnimator? = null
    private val ringAnimators = mutableListOf<android.animation.ObjectAnimator>()
    private var orbPulseRunning = false
    private val permHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val permPoll = object : Runnable {
        override fun run() {
            refreshPermStatus()
            permHandler.postDelayed(this, 1000)
        }
    }

    private val logListener: (String) -> Unit = { line ->
        runOnUiThread {
            appendColoredLog(line)
            refreshRunningIndicator()
        }
    }

    private fun appendColoredLog(line: String) {
        val color = when {
            line.contains("✅") || line.contains("ho gaya") ||
                line.contains("connected") ->
                0xFF2EE6A8.toInt()
            line.contains("fail", ignoreCase = true) ||
                line.contains("error", ignoreCase = true) ||
                line.contains("NAHI") -> 0xFFFF6B8A.toInt()
            line.contains("Watchdog") || line.contains("Download wait") ||
                line.contains("Ad redirect") -> 0xFF8FEFFF.toInt()
            else -> 0xFF8FA3B8.toInt()
        }
        val span = android.text.SpannableString(line + "\n")
        span.setSpan(
            android.text.style.ForegroundColorSpan(color),
            0, span.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        logView.append(span)
        // Log cap: lambi session mein memory/UI slow na ho.
        val text = logView.text
        if (text.length > 60_000) {
            logView.text = text.subSequence(text.length - 40_000,
                text.length)
        }
        // Auto-scroll aakhri line par.
        val scroll = logView.parent as? android.widget.ScrollView
        scroll?.post { scroll.fullScroll(android.view.View.FOCUS_DOWN) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_gemini_live)
        CharacterStudio.verifyAndRestoreBranding(this)
        keyField = findViewById(R.id.gemini_api_key)
        statusView = findViewById(R.id.gemini_live_status)
        logView = findViewById(R.id.gemini_live_log)
        echoGateBox = findViewById(R.id.gemini_live_echo_gate)
        showCursorBox = findViewById(R.id.gemini_live_show_cursor)
        silentModeBox = findViewById(R.id.gemini_live_silent_mode)
        CharacterStudio.attach(this) { keyField.text.toString().trim() }

        val prefs = getSharedPreferences(GeminiLiveService.PREFS, Context.MODE_PRIVATE)
        keyField.setText(prefs.getString(GeminiLiveService.KEY_API_KEY, ""))
        // Default Live 1 (Zohaib order): ek dafa default set karo,
        // limit/fail par service khud next model (4-live) par jayegi.
        if (!prefs.getBoolean("gemini_live_default_live1_v2", false)) {
            prefs.edit()
                .putString(
                    GeminiLiveService.KEY_MODEL,
                    GeminiLiveProtocol.MODEL_GEMINI_LIVE_1,
                )
                .putBoolean("gemini_live_default_live1_v2", true)
                .apply()
            GeminiLiveLog.log(
                "Default model: gemini-live-1, limit par auto next 4-live",
            )
        }
        val frameGroup = findViewById<RadioGroup>(R.id.gemini_live_frame_modes)
        frameGroup.check(
            when (
                GeminiLiveProtocol.parseFrameMode(
                    prefs.getString(GeminiLiveService.KEY_FRAME_MODE, "auto"),
                )
            ) {
                GeminiLiveProtocol.FrameMode.AUTO -> R.id.gemini_live_frame_auto
                GeminiLiveProtocol.FrameMode.SMART -> R.id.gemini_live_frame_smart
                GeminiLiveProtocol.FrameMode.FPS1 -> R.id.gemini_live_frame_fps1
                GeminiLiveProtocol.FrameMode.ELEMENTS_ONLY ->
                    R.id.gemini_live_frame_elements
            },
        )
        frameGroup.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                R.id.gemini_live_frame_auto -> GeminiLiveProtocol.FrameMode.AUTO
                R.id.gemini_live_frame_smart -> GeminiLiveProtocol.FrameMode.SMART
                R.id.gemini_live_frame_fps1 -> GeminiLiveProtocol.FrameMode.FPS1
                R.id.gemini_live_frame_elements ->
                    GeminiLiveProtocol.FrameMode.ELEMENTS_ONLY
                else -> GeminiLiveProtocol.FrameMode.AUTO
            }
            getSharedPreferences(GeminiLiveService.PREFS, Context.MODE_PRIVATE).edit()
                .putString(
                    GeminiLiveService.KEY_FRAME_MODE,
                    GeminiLiveProtocol.frameModeKey(mode),
                ).apply()
        }
        fun notifyRunningConfig() {
            if (GeminiLiveLog.running) {
                runCatching {
                    startService(
                        Intent(this, GeminiLiveService::class.java)
                            .setAction(GeminiLiveService.ACTION_UPDATE_CONFIG),
                    )
                }
            }
        }
        echoGateBox.isChecked =
            prefs.getBoolean(GeminiLiveService.KEY_ECHO_GATE, true)
        echoGateBox.setOnCheckedChangeListener { _, checked ->
            getSharedPreferences(GeminiLiveService.PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(GeminiLiveService.KEY_ECHO_GATE, checked).apply()
            notifyRunningConfig()
        }
        showCursorBox.isChecked =
            prefs.getBoolean(GeminiLiveService.KEY_SHOW_CURSOR, true)
        showCursorBox.setOnCheckedChangeListener { _, checked ->
            getSharedPreferences(GeminiLiveService.PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(GeminiLiveService.KEY_SHOW_CURSOR, checked).apply()
            notifyRunningConfig()
        }
        // Silent mode DEFAULT ON: bolna band, sirf text.
        silentModeBox.isChecked =
            prefs.getBoolean(GeminiLiveService.KEY_SILENT_MODE, true)
        silentModeBox.setOnCheckedChangeListener { _, checked ->
            getSharedPreferences(GeminiLiveService.PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(GeminiLiveService.KEY_SILENT_MODE, checked).apply()
            notifyRunningConfig()
        }
        // Language setting: bot input/display usi language mein.
        val languageGroup =
            findViewById<RadioGroup>(R.id.gemini_live_language_group)
        languageGroup.check(
            when (
                GeminiLiveProtocol.normalizeLanguage(
                    prefs.getString(GeminiLiveService.KEY_LANGUAGE, "auto"),
                )
            ) {
                "roman_urdu" -> R.id.gemini_live_lang_roman_urdu
                "urdu" -> R.id.gemini_live_lang_urdu
                "hindi" -> R.id.gemini_live_lang_hindi
                "english" -> R.id.gemini_live_lang_english
                else -> R.id.gemini_live_lang_auto
            },
        )
        languageGroup.setOnCheckedChangeListener { _, checkedId ->
            val lang = when (checkedId) {
                R.id.gemini_live_lang_roman_urdu -> "roman_urdu"
                R.id.gemini_live_lang_urdu -> "urdu"
                R.id.gemini_live_lang_hindi -> "hindi"
                R.id.gemini_live_lang_english -> "english"
                else -> "auto"
            }
            getSharedPreferences(GeminiLiveService.PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(GeminiLiveService.KEY_LANGUAGE, lang)
                .apply()
            GeminiLiveLog.log("Language setting: $lang")
            notifyRunningConfig()
        }
        // API key show/hide + saved state.
        val keyState = findViewById<TextView>(R.id.gemini_live_key_state)
        fun refreshKeyState() {
            keyState.text = if (keyField.text.isNotBlank()) {
                "✓ Key save hai"
            } else {
                ""
            }
        }
        refreshKeyState()
        keyField.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(e: Editable?) = refreshKeyState()
            override fun beforeTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
        })
        findViewById<Button>(R.id.btn_key_show_hide).setOnClickListener { btn ->
            val hidden = keyField.inputType ==
                (android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD)
            keyField.inputType = if (hidden) {
                android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            (btn as Button).text = if (hidden) "Hide" else "Show"
            keyField.setSelection(keyField.text.length)
        }
        findViewById<Button>(R.id.btn_log_clear).setOnClickListener {
            logView.text = ""
        }
        findViewById<Button>(R.id.btn_log_copy).setOnClickListener {
            val cm = getSystemService(android.content.ClipboardManager::class.java)
            cm?.setPrimaryClip(
                android.content.ClipData.newPlainText(
                    "FreePilot Live log", logView.text.toString(),
                ),
            )
            Toast.makeText(this, "Log copy ho gaya", Toast.LENGTH_SHORT).show()
        }
        GeminiLiveLog.snapshot().forEach { appendColoredLog(it) }
        refreshStatus()

        findViewById<Button>(R.id.btn_accessibility_settings).setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
        findViewById<Button>(R.id.btn_overlay_settings).setOnClickListener {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName"),
                    ),
                )
            }
        }
        findViewById<Button>(R.id.gemini_live_keyboard_btn)
            ?.setOnClickListener {
                // Android baghair user tap ke keyboard switch nahi
                // karne deta: enabled na ho to Settings, warna picker.
                if (!FreePilotKeyboardIME.isEnabled(this)) {
                    runCatching {
                        startActivity(
                            android.content.Intent(
                                Settings.ACTION_INPUT_METHOD_SETTINGS,
                            ),
                        )
                    }
                    Toast.makeText(
                        this,
                        "FreePilot Keyboard ON karo, phir wapas aa kar " +
                            "select karo",
                        Toast.LENGTH_LONG,
                    ).show()
                } else {
                    val imm = getSystemService(
                        android.view.inputmethod.InputMethodManager::class.java,
                    )
                    imm?.showInputMethodPicker()
                }
            }
        // Big mic orb = Start/Stop toggle, design reference jaisa.
        findViewById<android.widget.ImageButton>(R.id.btn_mic_orb)
            .setOnClickListener {
                if (GeminiLiveLog.running) stopLive() else onStartClicked()
            }
        // Bottom nav: koi dead button nahi, sab asal sections par le jate hain.
        // Bar ScrollView ke upar hai; bringToFront taake koi layer block
        // na kare.
        findViewById<android.view.View>(R.id.bottom_nav)?.let { nav ->
            nav.bringToFront()
            val basePadBottom = nav.paddingBottom
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(nav) { v, insets ->
                val bars = insets.getInsets(
                    androidx.core.view.WindowInsetsCompat.Type.systemBars(),
                )
                v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, basePadBottom + bars.bottom)
                insets
            }
        }
        val navTabs = listOf(
            Triple(
                R.id.nav_home, R.id.nav_label_home,
                GeminiLiveProtocol.NavTab.HOME,
            ),
            Triple(
                R.id.nav_tasks, R.id.nav_label_tasks,
                GeminiLiveProtocol.NavTab.TASKS,
            ),
            Triple(
                R.id.nav_history, R.id.nav_label_history,
                GeminiLiveProtocol.NavTab.HISTORY,
            ),
            Triple(
                R.id.nav_more, R.id.nav_label_more,
                GeminiLiveProtocol.NavTab.MORE,
            ),
        )
        fun selectNav(selected: GeminiLiveProtocol.NavTab) {
            navTabs.forEach { (_, labelId, tab) ->
                findViewById<TextView>(labelId)?.apply {
                    val active = tab == selected
                    setTextColor(
                        if (active) 0xFF2EE6A8.toInt() else 0xFF8FA3B8.toInt(),
                    )
                    setTypeface(
                        null,
                        if (active) {
                            android.graphics.Typeface.BOLD
                        } else {
                            android.graphics.Typeface.NORMAL
                        },
                    )
                }
            }
        }
        navTabs.forEach { (viewId, _, tab) ->
            findViewById<android.view.View>(viewId)?.apply {
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    selectNav(tab)
                    showScreen(tab)
                }
            }
        }
        selectNav(GeminiLiveProtocol.NavTab.HOME)
        showScreen(GeminiLiveProtocol.NavTab.HOME)
        startEntranceAnimations()
    }

    /** Premium entrance: sections fade+slide staggered, orb rings pulse. */
    private fun startEntranceAnimations() {
        val sections = listOf(
            R.id.section_header, R.id.section_hero,
            R.id.section_permissions, R.id.section_api,
            R.id.section_settings, R.id.section_log,
        )
        sections.forEachIndexed { i, id ->
            findViewById<android.view.View>(id)?.apply {
                alpha = 0f
                translationY = 36f
                animate().alpha(1f).translationY(0f)
                    .setDuration(420)
                    .setStartDelay(i * 70L)
                    .setInterpolator(
                        android.view.animation.DecelerateInterpolator(),
                    )
                    .start()
            }
        }
        ringAnimators.forEach { it.cancel() }
        ringAnimators.clear()
        // Orb rings ahista saans lete hue (sirf foreground mein).
        listOf(R.id.orb_ring_outer, R.id.orb_ring_inner)
            .forEachIndexed { i, id ->
                findViewById<android.view.View>(id)?.let { ring ->
                    val anim = android.animation.ObjectAnimator
                        .ofPropertyValuesHolder(
                            ring,
                            android.animation.PropertyValuesHolder
                                .ofFloat("scaleX", 1f, 1.05f),
                            android.animation.PropertyValuesHolder
                                .ofFloat("scaleY", 1f, 1.05f),
                            android.animation.PropertyValuesHolder
                                .ofFloat("alpha", 0.9f, 0.35f),
                        ).apply {
                            duration = 1600L + i * 350L
                            repeatMode =
                                android.animation.ValueAnimator.REVERSE
                            repeatCount =
                                android.animation.ValueAnimator.INFINITE
                            start()
                        }
                    ringAnimators.add(anim)
                }
            }
        startOrbPulse(running = false)
    }

    private fun startOrbPulse(running: Boolean) {
        val orb = findViewById<android.view.View>(R.id.btn_mic_orb)
            ?: return
        pulseAnimator?.cancel()
        orbPulseRunning = running
        pulseAnimator = android.animation.ObjectAnimator
            .ofPropertyValuesHolder(
                orb,
                android.animation.PropertyValuesHolder.ofFloat(
                    "scaleX", 1f, if (running) 1.08f else 1.03f,
                ),
                android.animation.PropertyValuesHolder.ofFloat(
                    "scaleY", 1f, if (running) 1.08f else 1.03f,
                ),
            ).apply {
                duration = if (running) 650 else 1400
                repeatMode = android.animation.ValueAnimator.REVERSE
                repeatCount = android.animation.ValueAnimator.INFINITE
                start()
            }
    }

    override fun onStart() {
        super.onStart()
        GeminiLiveLog.addListener(logListener)
        refreshStatus()
    }

    override fun onStop() {
        GeminiLiveLog.removeListener(logListener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        ringAnimators.forEach { if (it.isPaused) it.resume() else if (!it.isRunning) it.start() }
        pulseAnimator?.let { if (it.isPaused) it.resume() else if (!it.isRunning) it.start() }
        refreshPermStatus()
        // Settings se wapas ate hi sahi status; service bind honay tak
        // 1s poll taake stale OFF na dikhe.
        permHandler.removeCallbacks(permPoll)
        permHandler.post(permPoll)
    }

    override fun onPause() {
        permHandler.removeCallbacks(permPoll)
        ringAnimators.forEach { it.pause() }
        pulseAnimator?.pause()
        super.onPause()
    }

    override fun onDestroy() {
        permHandler.removeCallbacks(permPoll)
        ringAnimators.forEach { it.cancel() }
        ringAnimators.clear()
        pulseAnimator?.cancel()
        pulseAnimator = null
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) refreshPermStatus()
    }

    private fun stopLive() {
        startService(
            Intent(this, GeminiLiveService::class.java)
                .setAction(GeminiLiveService.ACTION_STOP),
        )
    }

    private fun scrollToSection(sectionId: Int) {
        val scroll = findViewById<android.widget.ScrollView>(
            R.id.gemini_live_scroll,
        ) ?: return
        if (sectionId == 0) {
            scroll.post { scroll.smoothScrollTo(0, 0) }
            return
        }
        val section = findViewById<android.view.View>(sectionId) ?: return
        scroll.post {
            val loc = IntArray(2)
            val scrollLoc = IntArray(2)
            section.getLocationOnScreen(loc)
            scroll.getLocationOnScreen(scrollLoc)
            val target = (scroll.scrollY + loc[1] - scrollLoc[1] - 12)
                .coerceAtLeast(0)
            scroll.smoothScrollTo(0, target)
        }
    }


    /**
     * Har screen par sirf usi ki cheezein:
     * Home = mic orb + Start + status. Tasks = live log.
     * History = memory + log. More = key/model/frame/keyboard/
     * permissions/memory (settings).
     */
    private fun showScreen(tab: GeminiLiveProtocol.NavTab) {
        val visible = when (tab) {
            GeminiLiveProtocol.NavTab.HOME ->
                setOf(R.id.section_header, R.id.section_hero)
            GeminiLiveProtocol.NavTab.TASKS ->
                setOf(R.id.section_header, R.id.section_log)
            GeminiLiveProtocol.NavTab.HISTORY -> setOf(
                R.id.section_header, R.id.section_log,
            )
            GeminiLiveProtocol.NavTab.MORE -> setOf(
                R.id.section_header, R.id.section_permissions,
                R.id.section_api, R.id.section_settings,
            )
        }
        listOf(
            R.id.section_header, R.id.section_hero,
            R.id.section_permissions, R.id.section_api,
            R.id.section_settings, R.id.section_log,
        ).forEach { id ->
            findViewById<android.view.View>(id)?.visibility =
                if (id in visible) {
                    android.view.View.VISIBLE
                } else {
                    android.view.View.GONE
                }
        }
        // Character picker sirf More screen par.
        findViewById<android.view.ViewGroup>(android.R.id.content)
            ?.findViewWithTag<android.view.View>("fp_character_card")
            ?.visibility = if (tab == GeminiLiveProtocol.NavTab.MORE) {
                android.view.View.VISIBLE
            } else {
                android.view.View.GONE
            }
        findViewById<android.widget.ScrollView>(
            R.id.gemini_live_scroll,
        )?.scrollTo(0, 0)
    }

    /** Accessibility asal mein ON hai? Settings setting + running instance. */
    private fun isAccessibilityEnabled(): Boolean {
        if (MobilerunAccessibilityService.getInstance() != null) return true
        val setting = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        )
        return GeminiLiveProtocol.isAccessibilityServiceEnabled(
            setting, packageName,
            MobilerunAccessibilityService::class.java.name,
        )
    }

    private fun refreshPermStatus() {
        val view = findViewById<TextView>(R.id.gemini_live_perm_status) ?: return
        val a11y = isAccessibilityEnabled()
        val overlay = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this)
        view.text = "Accessibility: " + (if (a11y) "ON ✅" else "OFF ❌") +
            "   |   Overlay: " + (if (overlay) "ON ✅" else "OFF ❌") +
            "   |   Photos: " +
            (if (hasMediaPermission()) "ON ✅" else "OFF ❌")
        // Task ke doran FreePilot Keyboard (chhoti patti, input
        // location nahi hilti); user bole to uska apna wapas.
        val kbState = when {
            FreePilotKeyboardIME.isSelected(this) ->
                "FreePilot Keyboard selected ✅"
            FreePilotKeyboardIME.isEnabled(this) ->
                "FreePilot Keyboard ON hai, select karna baki hai"
            else -> "FreePilot Keyboard Settings mein ON karo"
        }
        findViewById<TextView>(R.id.gemini_live_keyboard_info)?.text =
            "Keyboard: $kbState (abhi: ${currentImeLabel()})"
    }

    private fun currentImeLabel(): String {
        val id = Settings.Secure.getString(
            contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD,
        ) ?: return "maloom nahi"
        val imm = getSystemService(
            android.view.inputmethod.InputMethodManager::class.java,
        )
        val info = imm?.enabledInputMethodList?.firstOrNull { it.id == id }
        return info?.loadLabel(packageManager)?.toString()
            ?: id.substringAfterLast('/').substringAfterLast('.')
    }

    private fun refreshRunningIndicator() {
        val running = GeminiLiveLog.running
        val silent = silentModeBox.isChecked
        statusView.text = when {
            running && silent -> "Running • Silent mode (text only)"
            running -> "Running • Listening — bol kar task do"
            else -> "Ready"
        }
        findViewById<android.view.View>(R.id.gemini_live_status_dot)
            ?.alpha = if (running) 1f else 0.35f
        if (running != orbPulseRunning) startOrbPulse(running)
    }

    private fun refreshStatus() {
        refreshPermStatus()
        refreshRunningIndicator()
    }

    private fun saveFields(): Boolean {
        val key = keyField.text.toString().trim()
        if (key.isEmpty()) {
            Toast.makeText(this, "Pehle Gemini API key paste karo", Toast.LENGTH_LONG).show()
            return false
        }
        getSharedPreferences(GeminiLiveService.PREFS, Context.MODE_PRIVATE).edit()
            .putString(GeminiLiveService.KEY_API_KEY, key)
            .putBoolean(GeminiLiveService.KEY_SHOW_BOXES, false)
            .putBoolean(GeminiLiveService.KEY_ECHO_GATE, echoGateBox.isChecked)
            .putBoolean(GeminiLiveService.KEY_SHOW_CURSOR, showCursorBox.isChecked)
            .putBoolean(GeminiLiveService.KEY_SILENT_MODE, silentModeBox.isChecked)
            .putString(
                GeminiLiveService.KEY_MODEL,
                GeminiLiveProtocol.DEFAULT_MODEL,
            )
            .apply()
        return true
    }

    private fun onStartClicked() {
        if (!saveFields()) return
        if (MobilerunAccessibilityService.getInstance() == null) {
            Toast.makeText(
                this,
                if (isAccessibilityEnabled()) {
                    "Accessibility ON hai, service start ho raha hai, " +
                        "ek second baad Start dabao"
                } else {
                    "Pehle Accessibility ON karo: Settings > " +
                        "Accessibility > FreePilot Live"
                },
                Toast.LENGTH_LONG,
            ).show()
            refreshPermStatus()
            return
        }
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Overlay permission do, phir wapas aa kar Start dabao",
                Toast.LENGTH_LONG,
            ).show()
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName"),
                    ),
                )
            }
            return
        }
        val prefs = getSharedPreferences(GeminiLiveService.PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(GeminiLiveService.KEY_WARNED, false)) {
            AlertDialog.Builder(this)
                .setMessage(
                    "Screen + awaz Gemini ko jayegi. Banking/OTP par use na karo.",
                )
                .setPositiveButton("Start karo") { _, _ ->
                    prefs.edit().putBoolean(GeminiLiveService.KEY_WARNED, true).apply()
                    requestMicThenProjection()
                }
                .setNegativeButton("Cancel", null)
                .show()
        } else {
            requestMicThenProjection()
        }
    }

    /** Photos permission: exact captured photo pehchan/attach ke
     *  liye. Bina is ke MediaStore khali, attach nahi hoti thi. */
    private fun mediaPermission(): String =
        if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    private fun hasMediaPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, mediaPermission()) ==
            PackageManager.PERMISSION_GRANTED ||
            (Build.VERSION.SDK_INT >= 34 &&
                ContextCompat.checkSelfPermission(
                    this, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
                ) == PackageManager.PERMISSION_GRANTED)

    private fun requestMicThenProjection() {
        val missing = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) missing += Manifest.permission.RECORD_AUDIO
        if (!hasMediaPermission()) missing += mediaPermission()
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(
                this, missing.toTypedArray(), REQ_MIC,
            )
        } else {
            requestProjection()
        }
    }

    private fun requestProjection() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        runCatching {
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION)
        }.onFailure {
            Toast.makeText(this, "Screen capture start nahi ho saka", Toast.LENGTH_LONG).show()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            val micGranted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED
            if (micGranted) {
                if (!hasMediaPermission()) {
                    Toast.makeText(
                        this,
                        "Photos permission nahi mili: photo attach " +
                            "picker se hoga, exact photo mushkil hogi",
                        Toast.LENGTH_LONG,
                    ).show()
                }
                refreshPermStatus()
                requestProjection()
            } else {
                Toast.makeText(this, "Mic permission ke baghair Live nahi chalega",
                    Toast.LENGTH_LONG).show()
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (CharacterStudio.handlePickResult(this, requestCode, resultCode, data)) return
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PROJECTION) return
        if (resultCode != Activity.RESULT_OK || data == null) {
            Toast.makeText(this, "Screen recording permission nahi mili",
                Toast.LENGTH_LONG).show()
            return
        }
        val intent = Intent(this, GeminiLiveService::class.java).apply {
            putExtra(GeminiLiveService.EXTRA_RESULT_CODE, resultCode)
            putExtra(GeminiLiveService.EXTRA_DATA, data)
        }
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        Toast.makeText(this, "Live shuru ho raha hai...", Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val REQ_MIC = 7101
        private const val REQ_PROJECTION = 7102
    }
}
