package com.mobilerun.portal.input

import android.content.ComponentName
import android.content.Context
import android.graphics.Color
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * FreePilot Keyboard: agent ke task ke liye chhota sa IME.
 *
 * Zohaib: user ka apna keyboard khulte hi input ki location upar-niche
 * kar deta hai, kaam kharab ho jata hai. Ye keyboard sirf ek patli si
 * patti (44dp) hai, input location taqreeban nahi hilti, aur agent
 * commitText se exact text likhta hai (clear-first + verify).
 * User bole "mera keyboard lao" to switchToUserKeyboard() foran uska
 * pichla keyboard wapas la deta hai.
 */
class FreePilotKeyboardIME : InputMethodService() {

    @Volatile
    private var inputGeneration = 0L

    private val textEditor by lazy {
        InputConnectionTextEditor(
            connectionProvider = { currentInputConnection },
            generationProvider = { inputGeneration },
            sleep = android.os.SystemClock::sleep,
        )
    }

    companion object {
        private const val TAG = "FreePilotKeyboardIME"
        const val BAR_HEIGHT_DP = 44

        @Volatile
        private var instance: FreePilotKeyboardIME? = null

        fun getInstance(): FreePilotKeyboardIME? = instance

        fun imeId(context: Context): String =
            ComponentName(context, FreePilotKeyboardIME::class.java)
                .flattenToShortString()

        /** Ye keyboard abhi system default selected hai? */
        fun isSelected(context: Context): Boolean {
            val current = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.DEFAULT_INPUT_METHOD,
            ) ?: return false
            // Settings mein id kabhi full, kabhi short form mein hoti hai.
            val mine = imeId(context)
            val mineFull = ComponentName(
                context, FreePilotKeyboardIME::class.java,
            ).flattenToString()
            return current == mine || current == mineFull
        }

        /** Keyboard enabled list mein hai (settings se ON kiya gaya)? */
        fun isEnabled(context: Context): Boolean {
            val imm = context.getSystemService(
                Context.INPUT_METHOD_SERVICE,
            ) as? InputMethodManager ?: return false
            return imm.enabledInputMethodList.any {
                it.packageName == context.packageName &&
                    it.serviceName == FreePilotKeyboardIME::class.java.name
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        Log.d(TAG, "FreePilot Keyboard onCreate")
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    @Volatile var fieldImeActionId: Int = 0
        private set

    override fun onStartInput(
        attribute: android.view.inputmethod.EditorInfo?,
        restarting: Boolean,
    ) {
        fieldImeActionId = attribute?.let {
            it.imeOptions and android.view.inputmethod.EditorInfo.IME_MASK_ACTION
        } ?: 0
        if (fieldImeActionId == 0) fieldImeActionId = attribute?.actionId ?: 0
        inputGeneration++
        super.onStartInput(attribute, restarting)
    }

    override fun onFinishInput() {
        inputGeneration++
        super.onFinishInput()
    }

    /** Fullscreen extract mode kabhi nahi: input location na hile. */
    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onCreateInputView(): View {
        val density = resources.displayMetrics.density
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#141A33"))
            setPadding(
                (14 * density).toInt(), 0, (10 * density).toInt(), 0,
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (BAR_HEIGHT_DP * density).toInt(),
            )
        }
        val label = TextView(this).apply {
            text = "FreePilot Keyboard • agent likh raha hai"
            setTextColor(Color.parseColor("#C9D2FF"))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
            )
        }
        val switchBtn = Button(this).apply {
            text = "Mera keyboard"
            textSize = 12f
            isAllCaps = false
            setOnClickListener { switchToUserKeyboard() }
        }
        bar.addView(label)
        bar.addView(switchBtn)
        return bar
    }

    /**
     * Agent typing with outcome detail ("verified", "unverified", "failed")
     * so callers can check accessibility read-back before falling back and
     * avoid double-typing when commitText succeeded in a WebView.
     */
    fun inputTextAttempt(text: String, clear: Boolean = true): String {
        val result = runCatching { textEditor.inputText(text, clear) }
            .getOrElse {
                Log.w(TAG, "IME input fail", it)
                TextInputResult.Rejected
            }
        Log.d(TAG, "IME input clear=$clear result=$result")
        return when (result) {
            TextInputResult.Verified -> "verified"
            TextInputResult.AcceptedUnverified,
            TextInputResult.CommitOutcomeUnknown -> "unverified"
            TextInputResult.Rejected,
            TextInputResult.InputSessionChanged -> "failed"
        }
    }

    /**
     * Agent typing: exact commitText, clear=true par purana saaf karke.
     * Return true sirf jab likha hua verify ho jaye.
     */
    fun inputTextExact(text: String, clear: Boolean = true): Boolean =
        inputTextAttempt(text, clear) == "verified"

    fun hasInputConnection(): Boolean = currentInputConnection != null

    /** Agent ka kaam ho gaya, patti chhupa do taake results dikhen. */
    fun hideSelf(): Boolean = runCatching {
        requestHideSelf(0)
        true
    }.getOrDefault(false)

    /** Execute an IME editor action (search/go/done/send/next) directly on the active field. */
    fun performEditorAction(actionId: Int): Boolean {
        val ic = currentInputConnection ?: return false
        // Field ka apna action (TikTok Search) pehle, manga gaya baad mein.
        val effective = if (fieldImeActionId != 0 &&
            actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        ) fieldImeActionId else actionId
        return runCatching { ic.performEditorAction(effective) }
            .onFailure { Log.w(TAG, "IME editor action $actionId fail", it) }
            .getOrDefault(false)
    }

    /** Hardware ENTER key event, kuch apps sirf yehi sunti hain. */
    fun sendEnterKey(): Boolean {
        val ic = currentInputConnection ?: return false
        return runCatching {
            val down = android.view.KeyEvent(
                android.view.KeyEvent.ACTION_DOWN,
                android.view.KeyEvent.KEYCODE_ENTER,
            )
            val up = android.view.KeyEvent(
                android.view.KeyEvent.ACTION_UP,
                android.view.KeyEvent.KEYCODE_ENTER,
            )
            ic.sendKeyEvent(down) && ic.sendKeyEvent(up)
        }.getOrDefault(false)
    }

    /**
     * User ka apna (pichla) keyboard foran wapas lao.
     * API 28+ par switchToPreviousInputMethod seedha switch karta hai,
     * purane par picker khulta hai jahan user ek tap karta hai.
     */
    fun switchToUserKeyboard(): Boolean {
        if (Build.VERSION.SDK_INT >= 28) {
            val ok = runCatching { switchToPreviousInputMethod() }
                .getOrDefault(false)
            Log.d(TAG, "switchToPreviousInputMethod=$ok")
            if (ok) return true
        }
        return showPicker()
    }

    fun showPicker(): Boolean {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE)
            as? InputMethodManager ?: return false
        return runCatching {
            imm.showInputMethodPicker()
            true
        }.getOrDefault(false)
    }
}
