package com.mobilerun.portal.geminilive

import android.content.Context
import android.content.Intent
import com.mobilerun.portal.BuildConfig
import com.mobilerun.portal.service.MobilerunAccessibilityService
import org.json.JSONObject

/**
 * Debug-build-only tool harness enabling automated Android instrumentation tests
 * to invoke FreePilot Live's real tool pipeline (including guards, accessibility
 * actions, gestures, clipboard provenance, and done/milestone checks) without
 * Gemini Live voice/WebSocket/API keys.
 *
 * Lives strictly under src/debug so release APKs never include it.
 */
object DebugToolHarness {

    fun ensureStarted(context: Context, timeoutMs: Long = 10_000L): GeminiLiveService {
        check(BuildConfig.DEBUG) { "DebugToolHarness is debug-only" }
        GeminiLiveService.debugHarnessInstance?.let { return it }
        val appCtx = context.applicationContext
        val intent = Intent(appCtx, GeminiLiveService::class.java)
            .setAction(GeminiLiveService.ACTION_TEST_HARNESS_START)
        appCtx.startService(intent)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            GeminiLiveService.debugHarnessInstance?.let { return it }
            Thread.sleep(50)
        }
        error("Timed out starting GeminiLiveService in debug test harness mode")
    }

    fun waitForAccessibility(
        instrumentation: android.app.Instrumentation,
        timeoutMs: Long = 20_000L,
    ): MobilerunAccessibilityService {
        MobilerunAccessibilityService.getInstance()?.let { return it }
        val uiAuto = instrumentation.getUiAutomation(
            android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES,
        )
        fun execShell(cmd: String) {
            runCatching {
                uiAuto.executeShellCommand(cmd).use { pfd ->
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
                }
            }
        }
        // am instrument kills the app process before launching, which moves
        // enabled AccessibilityServices into Android's "Crashed services" list
        // until enabled_accessibility_services is toggled off and back on.
        val component = "com.zohaib.freepilotlive/com.mobilerun.portal.service.MobilerunAccessibilityService"
        execShell("settings delete secure enabled_accessibility_services")
        Thread.sleep(400)
        execShell("settings put secure enabled_accessibility_services $component")
        execShell("settings put secure accessibility_enabled 1")

        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            MobilerunAccessibilityService.getInstance()?.let { return it }
            Thread.sleep(100)
        }
        error("MobilerunAccessibilityService did not bind within ${timeoutMs}ms")
    }

    fun setTask(service: GeminiLiveService, instruction: String, reset: Boolean = true) {
        service.setTaskInstructionForHarness(instruction, reset)
    }

    fun reset(service: GeminiLiveService) {
        service.resetForHarness()
    }

    fun callTool(
        service: GeminiLiveService,
        name: String,
        args: JSONObject = JSONObject(),
    ): String = service.invokeToolFromHarness(name, args)

    fun state(service: GeminiLiveService): JSONObject =
        service.snapshotStateForHarness()

    fun dumpScreen(service: GeminiLiveService): String =
        service.dumpScreenForHarness()

    fun runDeterministicPlay(
        service: GeminiLiveService,
        typedText: String = "",
        submitted: Boolean = false,
    ): String = service.deterministicPlayForHarness(typedText, submitted)

    fun stop(context: Context) {
        GeminiLiveService.debugConfirmAutoResponse = null
        GeminiLiveService.lastDebugConfirmMessage = ""
        val appCtx = context.applicationContext
        appCtx.stopService(Intent(appCtx, GeminiLiveService::class.java))
    }
}
