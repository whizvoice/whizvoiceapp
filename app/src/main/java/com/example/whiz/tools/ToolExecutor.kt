package com.example.whiz.tools

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Telephony
import androidx.core.content.ContextCompat
import com.example.whiz.MainActivity
import com.example.whiz.services.BubbleOverlayService
import com.example.whiz.services.MessageDraftOverlayService
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import com.example.whiz.accessibility.WhizAccessibilityService
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import com.example.whiz.services.BugReportSubmitter
import com.example.whiz.services.RageShakeDetector
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

sealed class ToolExecutionResult {
    data class Success(
        val toolName: String,
        val requestId: String,
        val result: JSONObject
    ) : ToolExecutionResult()
    
    data class Error(
        val toolName: String,
        val requestId: String,
        val error: String
    ) : ToolExecutionResult()

    data class Status(
        val toolName: String,
        val requestId: String,
        val status: String,
        val message: String
    ) : ToolExecutionResult()
}

@Singleton
class ToolExecutor @Inject constructor(
    @ApplicationContext private val context: Context,
    private val screenAgentTools: ScreenAgentTools,
    private val deviceControlTools: DeviceControlTools,
    private val userPreferences: com.example.whiz.data.preferences.UserPreferences,
    private val authRepository: com.example.whiz.data.auth.AuthRepository,
    private val rageShakeDetector: RageShakeDetector,
    private val bugReportSubmitter: BugReportSubmitter,
    private val healthConnectManager: com.example.whiz.health.HealthConnectManager,
    private val accessibilityChecker: com.example.whiz.accessibility.AccessibilityChecker,
) {

    companion object {
        /**
         * Tools to advertise in an agent_launch_app result: the app-specific shortcuts
         * for the launched package followed by the generic screen tools that work in
         * any app. (name, description) pairs; JSON is built at the call site.
         */
        internal fun toolsForLaunchResult(
            appSpecific: List<Pair<String, String>>
        ): List<Pair<String, String>> {
            val seen = appSpecific.map { it.first }.toSet()
            return appSpecific + GENERIC_SCREEN_TOOLS.filter { it.first !in seen }
        }

        /** Screen tools that work in any app, advertised on every launch result. */
        internal val GENERIC_SCREEN_TOOLS: List<Pair<String, String>> = listOf(
            "agent_get_ui" to "Works in any app: dump the current on-screen UI to get element_ids. Use this (then agent_click / agent_insert_text) to operate apps that have no dedicated tools, e.g. adding an item to a list in Keep Notes.",
            "agent_click" to "Works in any app: click an element by element_id from agent_get_ui.",
            "agent_insert_text" to "Works in any app: type into a text field by element_id from agent_get_ui.",
            "agent_scroll" to "Works in any app: scroll the screen (down/up/left/right) to reveal more content; returns a fresh UI dump with element_ids.",
            "agent_press_back" to "Works in any app: press the system back button."
        )
    }

    private val TAG = "ToolExecutor"
    private val supervisorJob = SupervisorJob()
    private val scope = CoroutineScope(supervisorJob + Dispatchers.Main)

    /** What a tool needs from the device before it can run. Checked in declaration order. */
    enum class Requirement {
        /** Drives another app's UI through WhizAccessibilityService; useless without it bound. */
        ACCESSIBILITY,
        /** Needs the keyguard gone (launches/controls other apps, starts calls, writes to apps). */
        UNLOCK,
    }

    private val A = Requirement.ACCESSIBILITY
    private val U = Requirement.UNLOCK

    // Single source of truth for pre-execution gates. ACCESSIBILITY is always checked before
    // UNLOCK: enabling the service means going into Settings (which unlocks the phone anyway),
    // and prompting for unlock first buries the accessibility dialog behind the keyguard and
    // then behind the launched app. Tools absent from this map run with no gate.
    private val toolRequirements: Map<String, Set<Requirement>> = mapOf(
        // Screen-agent tools: drive another app, so need both.
        "agent_launch_app" to setOf(A, U),
        "agent_whatsapp_select_chat" to setOf(A, U),
        "agent_whatsapp_send_message" to setOf(A, U),
        "agent_whatsapp_draft_message" to setOf(A, U),
        "agent_sms_select_chat" to setOf(A, U),
        "agent_sms_draft_message" to setOf(A, U),
        "agent_sms_send_message" to setOf(A, U),
        "agent_draft_message" to setOf(A, U),
        "agent_send_message" to setOf(A, U),
        "agent_play_youtube_music" to setOf(A, U),
        "agent_queue_youtube_music" to setOf(A, U),
        "agent_pause_youtube_music" to setOf(A, U),
        "agent_search_google_maps_location" to setOf(A, U),
        "agent_search_google_maps_phrase" to setOf(A, U),
        "agent_get_google_maps_directions" to setOf(A, U),
        "agent_recenter_google_maps" to setOf(A, U),
        "agent_fullscreen_google_maps" to setOf(A, U),
        "agent_select_location_from_list" to setOf(A, U),
        "agent_press_call_button" to setOf(A, U),
        "agent_close_other_app" to setOf(A, U),
        "agent_click" to setOf(A, U),
        "agent_insert_text" to setOf(A, U),
        "agent_scroll" to setOf(A, U),
        "agent_peek_app" to setOf(A, U),
        // Unlock only: intent/API based, work without the accessibility service.
        "agent_dial_phone_number" to setOf(U),
        "agent_save_calendar_event" to setOf(U),
        "agent_draft_calendar_event" to setOf(U),
        "agent_edit_calendar_event" to setOf(U),
        "agent_log_health_data" to setOf(U),
        "agent_open_health_app_settings" to setOf(U),
        "agent_delete_alarm" to setOf(U),
    )

    private fun requires(toolName: String, requirement: Requirement): Boolean =
        toolRequirements[toolName]?.contains(requirement) == true
    
    private val _toolResults = MutableSharedFlow<ToolExecutionResult>()
    val toolResults: SharedFlow<ToolExecutionResult> = _toolResults.asSharedFlow()

    /**
     * Single exit for every tool result. A screen agent tool that reports `success: false` gets a
     * `stuck` block (see [StuckReport]) with the live interactable element list, read with
     * [ScreenAgentTools.getUi] so the `[n]` ids are valid for agent_click without another
     * agent_get_ui round trip. Building the block must never cost the result itself: any failure
     * is logged and the original result is emitted unchanged.
     */
    private suspend fun emitResult(result: ToolExecutionResult) {
        var toEmit = result
        if (result is ToolExecutionResult.Success &&
            StuckReport.shouldAttach(result.toolName, result.result, requires(result.toolName, Requirement.ACCESSIBILITY))
        ) {
            try {
                val ui = runCatching { screenAgentTools.getUi("interactable") }.getOrNull()
                val screen = ui?.takeIf { it.success }?.dump?.takeIf { it.isNotBlank() }
                val foreground = runCatching { WhizAccessibilityService.getCurrentPackageName() }.getOrNull()
                StuckReport.attach(result.toolName, result.result, screen, foreground, selfPackage = context.packageName)
                Log.i(TAG, "[STUCK] attached screen (${screen?.length ?: 0} chars, foreground=$foreground) to ${result.toolName}")
            } catch (e: Exception) {
                Log.w(TAG, "[STUCK] could not build stuck block for ${result.toolName}: ${e.message}")
                toEmit = result
            }
        }
        when (toEmit) {
            is ToolExecutionResult.Success -> requestGuard.remember(toEmit.requestId, toEmit)
            is ToolExecutionResult.Error -> requestGuard.remember(toEmit.requestId, toEmit)
            is ToolExecutionResult.Status -> Unit // not an outcome
        }
        _toolResults.emit(toEmit)
    }

    // Dedup guard: each requestId runs once, however many copies of the command arrive
    private val requestGuard = ToolRequestGuard()

    private val _activeToolCount = MutableStateFlow(0)
    val activeToolCount: StateFlow<Int> = _activeToolCount.asStateFlow()

    // ===== Lock-screen "waiting for unlock" state =====
    // When a keyguard-gated tool is dispatched while the phone is locked, we park its coroutine
    // (instead of failing at 60s) until the user unlocks. While parked, isAwaitingUnlock is true so
    // MainActivity (a) lets the inactivity timer run as the deadline and (b) re-shows the keyguard
    // prompt on screen-on. Single-slot: only one parked unlock-wait is tracked at a time.
    @Volatile private var pendingUnlockCont: CancellableContinuation<Boolean>? = null
    @Volatile private var awaitingToolName: String? = null
    private val _isAwaitingUnlock = MutableStateFlow(false)
    val isAwaitingUnlock: StateFlow<Boolean> = _isAwaitingUnlock.asStateFlow()

    // Re-send waiting_for_unlock at this interval so the server keeps extending its deadline
    // (server extends by 65s per status — see app.py; stay comfortably under that).
    private val UNLOCK_KEEPALIVE_INTERVAL_MS = 50_000L
    // Backstop ceiling on the parked wait, for the case where the inactivity timer is paused
    // (e.g. a bubble owns idle). Comfortably longer than the 3-min idle window so the idle timer
    // is normally what ends the wait; this only fires if it can't.
    private val UNLOCK_WAIT_CEILING_MS = 210_000L

    // ===== "waiting for accessibility service" state =====
    // Same shape as the unlock wait: a screen-agent tool dispatched while the accessibility
    // service is unbound parks until the OS binds it (user enables it in Settings) or the wait is
    // abandoned by the idle timer / hard ceiling. Single-slot, like the unlock wait.
    @Volatile private var pendingAccessibilityCont: CancellableContinuation<Boolean>? = null
    @Volatile private var awaitingAccessibilityToolName: String? = null
    private val _isAwaitingAccessibility = MutableStateFlow(false)
    val isAwaitingAccessibility: StateFlow<Boolean> = _isAwaitingAccessibility.asStateFlow()

    /**
     * Give up the current accessibility wait (idle-timer teardown or the hard ceiling). The parked
     * tool resumes with `false` and emits an error result for the ORIGINAL request_id.
     */
    fun abandonAccessibilityWait() {
        val cont = pendingAccessibilityCont ?: return
        if (!cont.isActive) return
        Log.i(TAG, "♿ Abandoning accessibility wait for $awaitingAccessibilityToolName")
        cont.resume(false)
    }

    /**
     * Park the current tool coroutine until the accessibility service binds (returns true → run
     * the tool) or the wait is abandoned (returns false → caller emits an error result). While
     * parked, re-emits waiting_for_accessibility every ~50s so the server extends its deadline,
     * and exposes isAwaitingAccessibility for MainActivity (idle timer runs as the deadline).
     */
    private suspend fun awaitAccessibility(toolName: String, requestId: String): Boolean = coroutineScope {
        val keepAlive = launch {
            var elapsed = 0L
            while (isActive) {
                delay(UNLOCK_KEEPALIVE_INTERVAL_MS)
                elapsed += UNLOCK_KEEPALIVE_INTERVAL_MS
                if (elapsed >= UNLOCK_WAIT_CEILING_MS) {
                    Log.w(TAG, "♿ Accessibility wait hit hard ceiling for $toolName — abandoning")
                    abandonAccessibilityWait()
                    break
                }
                emitResult(ToolExecutionResult.Status(
                    toolName = toolName,
                    requestId = requestId,
                    status = "waiting_for_accessibility",
                    message = accessibilityWaitingMessage()
                ))
            }
        }
        // Resume as soon as the OS binds the service.
        val connected = launch {
            WhizAccessibilityService.serviceState
                .first { it == WhizAccessibilityService.ServiceState.CONNECTED }
            val cont = pendingAccessibilityCont
            if (cont != null && cont.isActive) {
                Log.i(TAG, "♿ Accessibility service connected — resuming parked tool $toolName")
                cont.resume(true)
            }
        }
        try {
            suspendCancellableCoroutine<Boolean> { cont ->
                pendingAccessibilityCont = cont
                awaitingAccessibilityToolName = toolName
                _isAwaitingAccessibility.value = true
                cont.invokeOnCancellation {
                    pendingAccessibilityCont = null
                    awaitingAccessibilityToolName = null
                    _isAwaitingAccessibility.value = false
                }
                // Surface the enable / reconnect dialog in MainActivity and bring it to the front.
                MainActivity.requestAccessibilityCallback?.invoke()
            }
        } finally {
            keepAlive.cancel()
            connected.cancel()
            pendingAccessibilityCont = null
            awaitingAccessibilityToolName = null
            _isAwaitingAccessibility.value = false
        }
    }

    /** Human/LLM-facing explanation of why the tool is waiting; distinguishes the zombie state. */
    private fun accessibilityWaitingMessage(): String {
        return if (accessibilityChecker.isServiceEnabled()) {
            "Whiz accessibility service is enabled in Settings but not running. Waiting for the user to toggle it off and on in Accessibility settings."
        } else {
            "Whiz accessibility service is not enabled. Waiting for the user to enable it in Accessibility settings."
        }
    }

    /**
     * Cancel all in-flight tool executions. Called when user dismisses the bubble.
     * Uses cancelChildren() instead of cancel() to keep the scope alive for future use.
     */
    fun cancelAllInFlight() {
        val count = requestGuard.runningCount
        Log.d(TAG, "Cancelling all in-flight tool executions (count: $count)")
        // Clear any parked unlock-wait first so screen-on/retry no-op and the flag resets
        // deterministically. The cancelled coroutine's invokeOnCancellation also restores the
        // keyguard/wake-lock state; the server's deadline backstops the tool_result here.
        pendingUnlockCont = null
        awaitingToolName = null
        _isAwaitingUnlock.value = false
        com.example.whiz.ui.viewmodels.VoiceManager.instance?.isAwaitingUnlockForTool = false
        pendingAccessibilityCont = null
        awaitingAccessibilityToolName = null
        _isAwaitingAccessibility.value = false
        // Before the coroutines are cancelled, so none of them can release its id first.
        requestGuard.cancelAll()
        supervisorJob.cancelChildren()
        _activeToolCount.value = 0
        Log.d(TAG, "Cancelled $count in-flight tool execution(s)")
    }

    /**
     * Re-show the keyguard dismiss prompt for a parked tool. Called by MainActivity on
     * ACTION_SCREEN_ON while the device is still locked. No-op unless a tool is parked.
     * Must be called from a context where the activity is visible (MainActivity) so
     * requestDismissKeyguard can actually show.
     */
    fun retryUnlockPrompt() {
        val cont = pendingUnlockCont ?: return
        if (!cont.isActive) return
        val unlockCallback = MainActivity.requestUnlockCallback ?: return
        Log.i(TAG, "🔒 Re-prompting unlock for parked tool $awaitingToolName")
        unlockCallback(
            { if (cont.isActive) cont.resume(true) },
            { Log.i(TAG, "🔒 Re-prompt cancelled — staying parked for next wake") }
        )
    }

    /**
     * The user unlocked the device by their own route (ACTION_USER_PRESENT) without going through
     * our prompt. Resume the parked tool so the original action completes. After USER_PRESENT the
     * keyguard is gone, so the screen-on-while-locked re-prompt won't fire — this is required to
     * complete the task on a self-unlock.
     */
    fun onExternalUnlock() {
        val cont = pendingUnlockCont ?: return
        if (!cont.isActive) return
        Log.i(TAG, "🔓 External unlock detected — resuming parked tool $awaitingToolName")
        cont.resume(true)
    }

    /**
     * Give up the current unlock wait (idle-timer teardown or the hard ceiling). The parked tool
     * coroutine resumes with `false` and emits a timeout result for the ORIGINAL request_id, so the
     * server's pending tool_result is completed cleanly (the server's deadline is the backstop).
     */
    fun abandonUnlockWait() {
        val cont = pendingUnlockCont ?: return
        if (!cont.isActive) return
        Log.i(TAG, "🔒 Abandoning unlock wait for $awaitingToolName")
        cont.resume(false)
    }

    /**
     * Park the current tool coroutine until the user unlocks (returns true → run the tool) or the
     * wait is abandoned (returns false → caller emits a timeout result). While parked, re-emits
     * waiting_for_unlock every ~50s and exposes isAwaitingUnlock for MainActivity.
     */
    private suspend fun awaitUnlock(
        toolName: String,
        requestId: String,
        unlockCallback: (onSuccess: () -> Unit, onCancelled: () -> Unit) -> Unit
    ): Boolean = coroutineScope {
        val keepAlive = launch {
            var elapsed = 0L
            while (isActive) {
                delay(UNLOCK_KEEPALIVE_INTERVAL_MS)
                elapsed += UNLOCK_KEEPALIVE_INTERVAL_MS
                if (elapsed >= UNLOCK_WAIT_CEILING_MS) {
                    Log.w(TAG, "🔒 Unlock wait hit hard ceiling for $toolName — abandoning")
                    abandonUnlockWait()
                    break
                }
                emitResult(ToolExecutionResult.Status(
                    toolName = toolName,
                    requestId = requestId,
                    status = "waiting_for_unlock",
                    message = "Phone is locked. Waiting for user to unlock."
                ))
            }
        }
        try {
            suspendCancellableCoroutine<Boolean> { cont ->
                pendingUnlockCont = cont
                awaitingToolName = toolName
                _isAwaitingUnlock.value = true
                // Tell VoiceManager we're parked so it keeps the mic running through the
                // setShowWhenLocked(false) background transition (user can keep talking while unlocking).
                com.example.whiz.ui.viewmodels.VoiceManager.instance?.isAwaitingUnlockForTool = true
                cont.invokeOnCancellation {
                    pendingUnlockCont = null
                    awaitingToolName = null
                    _isAwaitingUnlock.value = false
                    com.example.whiz.ui.viewmodels.VoiceManager.instance?.isAwaitingUnlockForTool = false
                    // Release any held unlock wake lock and restore showWhenLocked on teardown.
                    MainActivity.cancelUnlockPromptCallback?.invoke()
                }
                // First prompt. A single cancelled prompt does NOT resume — we stay parked and
                // re-prompt on the next screen-on (see retryUnlockPrompt).
                unlockCallback(
                    { if (cont.isActive) cont.resume(true) },
                    { Log.i(TAG, "🔒 Unlock prompt cancelled — staying parked for $toolName") }
                )
            }
        } finally {
            keepAlive.cancel()
            pendingUnlockCont = null
            awaitingToolName = null
            _isAwaitingUnlock.value = false
            // Clear the keepalive flag once the wait resolves (unlocked -> tool runs, or abandoned).
            // After this, normal foreground/lock rules apply again.
            com.example.whiz.ui.viewmodels.VoiceManager.instance?.isAwaitingUnlockForTool = false
        }
    }

    fun executeToolFromJson(
        toolRequest: JSONObject,
        voiceManager: com.example.whiz.ui.viewmodels.VoiceManager? = null,
        chatViewModel: com.example.whiz.ui.viewmodels.ChatViewModel? = null
    ) {
        // The server's budget_ms for this request rides in the coroutine context as a
        // ToolDeadline, so every wait inside the tool can bound itself by what is left.
        val deadline = ToolDeadline.fromRequest(toolRequest)
        scope.launch(deadline) {
            // Set once this coroutine owns the request; a skipped copy must not release it.
            var claimedRequestId: String? = null
            try {
                Log.i(TAG, "🎯 TOOL EXECUTOR: Starting execution")
                Log.i(TAG, "🎯 Full request: ${toolRequest.toString(2)}")

                val toolName = toolRequest.getString("tool")
                val requestId = toolRequest.getString("request_id")
                Log.i(TAG, "⏱ $toolName budget ${deadline.budgetMs}ms from ${deadline.budgetSource} " +
                    "(deadline reserve ${ToolDeadline.RESERVE_MS}ms, ${deadline.remainingMs()}ms remaining)")
                val params = if (toolRequest.has("params")) {
                    toolRequest.getJSONObject("params")
                } else {
                    JSONObject()
                }

                // Dedup guard: a second copy of a command (re-sent after a reconnect) never runs
                when (val claim = requestGuard.claim(requestId, toolName)) {
                    ToolRequestGuard.Claim.AlreadyRunning -> {
                        Log.w(TAG, "🚫 DEDUP: requestId $requestId already in flight, skipping duplicate execution of $toolName")
                        return@launch
                    }
                    is ToolRequestGuard.Claim.AlreadyFinished -> {
                        Log.w(TAG, "♻️ REPLAY: requestId $requestId already finished, re-emitting saved result of $toolName")
                        _toolResults.emit(claim.result)
                        return@launch
                    }
                    ToolRequestGuard.Claim.Run -> claimedRequestId = requestId
                }
                _activeToolCount.value = requestGuard.runningCount

                Log.i(TAG, "🎯 Executing tool: $toolName with requestId: $requestId")
                Log.i(TAG, "🎯 Tool params: ${params.toString(2)}")

                // Accessibility gate (runs BEFORE the keyguard gate — see toolRequirements).
                if (requires(toolName, Requirement.ACCESSIBILITY) && WhizAccessibilityService.getInstance() == null) {
                    val waitingMessage = accessibilityWaitingMessage()
                    Log.i(TAG, "♿ Tool $toolName needs the accessibility service but it is not bound - showing dialog and parking until it connects")
                    if (accessibilityChecker.isServiceEnabled()) {
                        WhizAccessibilityService.reportReconnectNeeded()
                    }
                    emitResult(ToolExecutionResult.Status(
                        toolName = toolName,
                        requestId = requestId,
                        status = "waiting_for_accessibility",
                        message = waitingMessage
                    ))
                    val connected = awaitAccessibility(toolName, requestId)
                    if (!connected) {
                        Log.i(TAG, "♿ Accessibility wait abandoned for tool $toolName — emitting error result")
                        emitResult(ToolExecutionResult.Error(
                            toolName = toolName,
                            requestId = requestId,
                            error = "Accessibility service was not enabled in time. " + waitingMessage.replace("Waiting for the user to", "The user needs to")
                        ))
                        return@launch
                    }
                    // State changed: parked → running (see the unlock gate for why).
                    emitResult(ToolExecutionResult.Status(
                        toolName = toolName,
                        requestId = requestId,
                        status = "running",
                        message = "Accessibility service connected. Running the tool now."
                    ))
                    // The server grants a fresh 30s on "running"; keep the device deadline in step.
                    deadline.restart(ToolDeadline.RUNNING_EXTENSION_MS)
                    // Let the freshly bound service settle before the tool uses it.
                    delay(300)
                }

                // Check if device is locked and tool requires unlock
                val km = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                if (km.isKeyguardLocked && requires(toolName, Requirement.UNLOCK)) {
                    Log.i(TAG, "🔒 Device is locked and tool $toolName requires unlock - showing unlock prompt and parking until unlock")
                    val unlockCallback = MainActivity.requestUnlockCallback
                    if (unlockCallback == null) {
                        Log.e(TAG, "🔒 No unlock callback available - MainActivity may not be active")
                        emitResult(ToolExecutionResult.Error(
                            toolName = toolName,
                            requestId = requestId,
                            error = "Phone is locked and cannot show unlock prompt. Please unlock your phone and try again."
                        ))
                        return@launch
                    }

                    // Notify the server immediately so it extends its (short) tool deadline before
                    // it lapses. awaitUnlock re-sends this every ~50s while parked.
                    emitResult(ToolExecutionResult.Status(
                        toolName = toolName,
                        requestId = requestId,
                        status = "waiting_for_unlock",
                        message = "Phone is locked. Waiting for user to unlock."
                    ))

                    // Park this coroutine until the user unlocks (re-prompted on each screen-on)
                    // or the wait is abandoned (idle-timer teardown / hard ceiling). On abandon we
                    // emit a timeout result for the ORIGINAL request_id so history stays valid.
                    val unlocked = awaitUnlock(toolName, requestId, unlockCallback)
                    if (!unlocked) {
                        Log.i(TAG, "🔒 Unlock wait abandoned for tool $toolName — emitting timeout result")
                        emitResult(ToolExecutionResult.Error(
                            toolName = toolName,
                            requestId = requestId,
                            error = "Phone stayed locked — timed out. Please unlock your phone and try again."
                        ))
                        return@launch
                    }

                    // State changed: parked → running. Tell the server so the placeholder the model
                    // sees stops saying "waiting for unlock" (it answers mid-tool interjections from
                    // that text), and so the tool gets a fresh deadline for its own work.
                    emitResult(ToolExecutionResult.Status(
                        toolName = toolName,
                        requestId = requestId,
                        status = "running",
                        message = "Phone unlocked. Running the tool now."
                    ))
                    // The server grants a fresh 30s on "running"; keep the device deadline in step.
                    deadline.restart(ToolDeadline.RUNNING_EXTENSION_MS)

                    // Small delay after unlock to let the system settle
                    delay(500)
                }

                when (toolName) {
                    "agent_launch_app" -> {
                        Log.i(TAG, "🎯 Matched agent_launch_app tool, calling executeAppLauncher")
                        executeAppLauncher(requestId, params)
                    }
                    "agent_whatsapp_select_chat" -> {
                        executeWhatsAppSelectChat(requestId, params)
                    }
                    "agent_whatsapp_send_message" -> {
                        executeWhatsAppSendMessage(requestId, params)
                    }
                    "agent_whatsapp_draft_message" -> {
                        executeWhatsAppDraftMessage(requestId, params)
                    }
                    "agent_sms_select_chat" -> {
                        executeSMSSelectChat(requestId, params)
                    }
                    "agent_sms_draft_message" -> {
                        executeSMSDraftMessage(requestId, params)
                    }
                    "agent_sms_send_message" -> {
                        executeSMSSendMessage(requestId, params)
                    }
                    "agent_draft_message" -> {
                        executeDraftMessage(requestId, params)
                    }
                    "agent_send_message" -> {
                        executeSendMessage(requestId)
                    }
                    "agent_disable_continuous_listening" -> {
                        executeDisableContinuousListening(requestId, voiceManager)
                    }
                    "agent_set_tts_enabled" -> {
                        executeSetTTSEnabled(requestId, params, chatViewModel)
                    }
                    "agent_close_app" -> {
                        executeCloseApp(requestId)
                    }
                    "agent_open_app" -> {
                        executeOpenApp(requestId)
                    }
                    "agent_close_other_app" -> {
                        executeCloseOtherApp(requestId, params)
                    }
                    "agent_dismiss_draft" -> {
                        executeDismissDraft(requestId)
                    }
                    "agent_play_youtube_music" -> {
                        executePlayYouTubeMusic(requestId, params)
                    }
                    "agent_queue_youtube_music" -> {
                        executeQueueYouTubeMusic(requestId, params)
                    }
                    "agent_pause_youtube_music" -> {
                        Log.i(TAG, "Matched agent_pause_youtube_music tool")
                        executePauseYouTubeMusic(requestId)
                    }
                    "agent_search_google_maps_location" -> {
                        executeSearchGoogleMapsLocation(requestId, params)
                    }
                    "agent_search_google_maps_phrase" -> {
                        executeSearchGoogleMapsPhrase(requestId, params)
                    }
                    "agent_get_google_maps_directions" -> {
                        executeGetGoogleMapsDirections(requestId, params)
                    }
                    "agent_recenter_google_maps" -> {
                        executeRecenterGoogleMaps(requestId, params)
                    }
                    "agent_fullscreen_google_maps" -> {
                        executeFullscreenGoogleMaps(requestId, params)
                    }
                    "agent_select_location_from_list" -> {
                        executeSelectLocationFromList(requestId, params)
                    }
                    // ========== Device Control Tools (direct intents/APIs) ==========
                    "agent_set_alarm" -> {
                        executeDeviceControlTool(toolName, requestId, params) { deviceControlTools.setAlarm(it) }
                    }
                    "agent_set_timer" -> {
                        executeDeviceControlTool(toolName, requestId, params) { deviceControlTools.setTimer(it) }
                    }
                    "agent_dismiss_alarm" -> {
                        executeDismissAlarm(requestId)
                    }
                    "agent_dismiss_timer" -> {
                        executeDismissTimer(requestId)
                    }
                    "agent_stop_ringing" -> {
                        executeStopRinging(requestId)
                    }
                    "agent_snooze_rage_shake" -> {
                        executeSnoozeRageShake(requestId, params)
                    }
                    "agent_submit_bug_report" -> {
                        executeSubmitBugReport(requestId, params)
                    }
                    "agent_get_next_alarm" -> {
                        executeDeviceControlTool(toolName, requestId, params) { deviceControlTools.getNextAlarm() }
                    }
                    "agent_delete_alarm" -> {
                        executeDeleteAlarm(requestId, params)
                    }
                    "agent_dismiss_amdroid_alarm" -> {
                        executeDismissAmdroidAlarm(requestId)
                    }
                    "agent_toggle_flashlight" -> {
                        executeDeviceControlTool(toolName, requestId, params) { deviceControlTools.toggleFlashlight(it) }
                    }
                    "agent_draft_calendar_event" -> {
                        executeDraftCalendarEvent(requestId, params)
                    }
                    "agent_save_calendar_event" -> {
                        executeSaveCalendarEvent(requestId, params)
                    }
                    "agent_edit_calendar_event" -> {
                        executeEditCalendarEvent(requestId, params)
                    }
                    "agent_get_calendar_events" -> {
                        executeGetCalendarEvents(requestId, params)
                    }
                    "agent_dial_phone_number" -> {
                        executeDeviceControlTool(toolName, requestId, params) { deviceControlTools.dialPhoneNumber(it) }
                    }
                    "agent_press_call_button" -> {
                        executePhoneCallButton(requestId, params)
                    }
                    "agent_set_volume" -> {
                        executeDeviceControlTool(toolName, requestId, params) { deviceControlTools.setVolume(it) }
                    }
                    "agent_lookup_phone_contacts" -> {
                        // Check contacts permission and prompt user if needed
                        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
                            != PackageManager.PERMISSION_GRANTED) {
                            val permCallback = MainActivity.requestContactsPermissionCallback
                            if (permCallback != null) {
                                Log.i(TAG, "📇 READ_CONTACTS not granted - showing permission dialog")
                                emitResult(ToolExecutionResult.Status(
                                    toolName = toolName,
                                    requestId = requestId,
                                    status = "waiting_for_contacts_permission",
                                    message = "Contacts permission required. Waiting for user to grant."
                                ))
                                val granted = withTimeoutOrNull(60_000L) {
                                    suspendCancellableCoroutine<Boolean> { cont ->
                                        permCallback(
                                            { // onGranted
                                                Log.i(TAG, "📇 User granted contacts permission")
                                                if (cont.isActive) cont.resume(true)
                                            },
                                            { // onDenied
                                                Log.i(TAG, "📇 User denied contacts permission")
                                                if (cont.isActive) cont.resume(false)
                                            }
                                        )
                                    }
                                }
                                if (granted != true) {
                                    val reason = if (granted == null) "Permission request timed out" else "User denied permission"
                                    Log.i(TAG, "📇 $reason for contacts lookup")
                                }
                                // Proceed regardless - lookupPhoneContacts handles missing permission gracefully
                            }
                        }
                        executeDeviceControlTool(toolName, requestId, params) { deviceControlTools.lookupPhoneContacts(it) }
                    }
                    "agent_request_google_contacts_consent" -> {
                        executeGoogleContactsConsent(toolName, requestId)
                    }
                    "agent_log_health_data" -> {
                        executeLogHealthData(requestId, params)
                    }
                    "agent_open_health_app_settings" -> {
                        executeOpenHealthAppSettings(requestId, params)
                    }
                    "agent_press_back" -> {
                        executePressBack(requestId)
                    }
                    "agent_get_ui" -> {
                        executeGetUi(requestId, params)
                    }
                    "agent_peek_app" -> {
                        executePeekApp(requestId, params)
                    }
                    "agent_click" -> {
                        executeClick(requestId, params)
                    }
                    "agent_insert_text" -> {
                        executeInsertText(requestId, params)
                    }
                    "agent_scroll" -> {
                        executeScroll(requestId, params)
                    }
                    else -> {
                        Log.w(TAG, "Unknown tool: $toolName")
                        emitResult(
                            ToolExecutionResult.Error(
                                toolName = toolName,
                                requestId = requestId,
                                error = "Unknown tool: $toolName"
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error parsing tool request", e)
                try {
                    val requestId = if (toolRequest.has("request_id")) {
                        toolRequest.getString("request_id")
                    } else {
                        "unknown"
                    }
                    val toolName = if (toolRequest.has("tool")) {
                        toolRequest.getString("tool")
                    } else {
                        "unknown"
                    }
                    emitResult(
                        ToolExecutionResult.Error(
                            toolName = toolName,
                            requestId = requestId,
                            error = "Error executing tool: ${e.message}"
                        )
                    )
                } catch (emitError: Exception) {
                    Log.e(TAG, "Error emitting tool error result", emitError)
                }
            } finally {
                // After the result is remembered (emitResult), on the error path too
                claimedRequestId?.let {
                    requestGuard.release(it)
                    _activeToolCount.value = requestGuard.runningCount
                }
            }
        }
    }
    
    private fun getToolsForPackage(packageName: String): List<Pair<String, String>> {
        return when (packageName) {
            "com.google.android.apps.maps" -> listOf(
                "agent_search_google_maps_location" to "Search for a specific address or place name in Google Maps and show results. After successfully searching, the tool returns the exact address of the selected location - ALWAYS read this address back to the user to confirm the correct place was found.",
                "agent_search_google_maps_phrase" to "Search for places by category/phrase (e.g., 'coffee shops nearby', 'gas stations') in Google Maps",
                "agent_get_google_maps_directions" to "Get directions to the currently selected location. Must call search first.",
                "agent_select_location_from_list" to "Select a specific location from search results by position or name fragment. After successfully selecting, the tool returns the exact address of the selected location - ALWAYS read this address back to the user to confirm the correct place was selected.",
                "agent_recenter_google_maps" to "Re-center the map to your current location",
                "agent_fullscreen_google_maps" to "Bring Google Maps to fullscreen/foreground when it's running in the background or shown as a small overlay"
            )
            "com.google.android.apps.youtube.music" -> listOf(
                "agent_play_youtube_music" to "Play a song or artist in YouTube Music",
                "agent_queue_youtube_music" to "Add a song or artist to the YouTube Music queue",
                "agent_pause_youtube_music" to "Pause or resume YouTube Music playback"
            )
            "com.whatsapp" -> listOf(
                "agent_whatsapp_select_chat" to "Select a specific chat in WhatsApp by contact/group name",
                "agent_whatsapp_draft_message" to "Draft a message for user review before sending",
                "agent_whatsapp_send_message" to "Send the drafted message (must draft first)"
            )
            else -> {
                // Check if this is the default SMS app
                val defaultSmsPackage = Telephony.Sms.getDefaultSmsPackage(context)
                if (packageName == defaultSmsPackage) {
                    Log.i(TAG, "Detected SMS app: $packageName (default SMS app)")
                    // Save the SMS app package for future reference
                    authRepository.saveDefaultSmsAppPackage(packageName)

                    listOf(
                        "agent_sms_select_chat" to "Select a specific SMS conversation by contact name",
                        "agent_sms_draft_message" to "Draft an SMS message for user review before sending",
                        "agent_sms_send_message" to "Send the drafted SMS message (must draft first)"
                    )
                } else {
                    // Generic draft/send for any other foreground app. The tool
                    // description tells the agent what it's for; the tool
                    // itself returns a clean error when there's no text input.
                    // We don't allowlist by package because that would exclude
                    // legitimate but unenumerable surfaces (Signal, Messenger,
                    // Telegram, Instagram, Discord, Slack, Twitter/X compose,
                    // GitHub comments, email compose, Reddit DMs, etc.).
                    listOf(
                        "agent_draft_message" to "Draft a message in the current app's text input for user review before sending. Use when the user wants to send a message in any messaging app (Signal, Facebook Messenger, Telegram, Instagram, Discord, Slack, etc.) or any other app with a text input. Navigate to the right chat first; pass app with the app's name to have it opened, or omit app to draft in the app in front.",
                        "agent_send_message" to "Send the drafted message by tapping the send button in the app and chat the draft was made in, bringing that app back to the front if needed (must draft first). Best-effort; if no send button is found, the drafted text is left in the input for the user to send manually."
                    )
                }
            }
        }
    }

    private suspend fun executeAppLauncher(requestId: String, params: JSONObject) {
        try {
            Log.i(TAG, "🚀 EXECUTE APP LAUNCHER STARTED")
            val appName = params.getString("app_name")
            Log.i(TAG, "🚀 Launching app: $appName")

            val result = screenAgentTools.launchApp(appName)
            Log.i(TAG, "🚀 Launch result: success=${result.success}, error=${result.error}")

            val resultJson = JSONObject().apply {
                put("success", result.success)
                put("app_name", result.appName)
                result.packageName?.let {
                    put("package_name", it)
                    // Add available tools for this app
                    val availableTools = toolsForLaunchResult(getToolsForPackage(it)).map { (name, desc) ->
                        JSONObject().apply {
                            put("name", name)
                            put("description", desc)
                        }
                    }
                    put("available_tools", org.json.JSONArray(availableTools))
                }
                result.error?.let { put("error", it) }
                if (result.candidates.isNotEmpty()) {
                    put("candidates", org.json.JSONArray(result.candidates))
                }
                put("overlay_started", result.overlayStarted)
                put("overlayPermissionRequired", result.overlayPermissionRequired)
            }

            Log.i(TAG, "📤 [TOOL_RESULT] About to emit tool result for requestId=$requestId")
            Log.i(TAG, "📤 [TOOL_RESULT] Result JSON: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_launch_app",
                    requestId = requestId,
                    result = resultJson
                )
            )

            Log.i(TAG, "📤 [TOOL_RESULT] Successfully emitted tool result for requestId=$requestId")

        } catch (e: Exception) {
            Log.e(TAG, "Error executing app launcher", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_launch_app",
                    requestId = requestId,
                    error = "Failed to launch app: ${e.message}"
                )
            )
        }
    }
    
    private suspend fun executeWhatsAppSelectChat(requestId: String, params: JSONObject) {
        try {
            val chatName = params.getString("chat_name")
            Log.i(TAG, "Selecting WhatsApp chat: $chatName")
            
            val result = screenAgentTools.selectWhatsAppChat(chatName)
            Log.i(TAG, "WhatsApp select chat result: success=${result.success}, error=${result.error}")
            
            val resultJson = JSONObject().apply {
                put("success", result.success)
                put("action", result.action)
                result.chatName?.let { put("chat_name", it) }
                result.chatNameOnScreen?.let { put("chat_name_on_screen", it) }
                result.error?.let { put("error", it) }
            }
            
            Log.i(TAG, "[TOOL_RESULT] WhatsApp select chat result for requestId=$requestId: ${resultJson.toString(2)}")
            
            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_whatsapp_select_chat",
                    requestId = requestId,
                    result = resultJson
                )
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error executing WhatsApp select chat", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_whatsapp_select_chat",
                    requestId = requestId,
                    error = "Failed to select WhatsApp chat: ${e.message}"
                )
            )
        }
    }
    
    private suspend fun executeWhatsAppDraftMessage(requestId: String, params: JSONObject) {
        Log.i(TAG, "executeWhatsAppDraftMessage called with requestId: $requestId")
        Log.i(TAG, "Params received: ${params.toString(2)}")
        try {
            val message = params.getString("message")
            val previousText = if (params.has("previous_text")) params.getString("previous_text") else null
            val chatName = if (params.has("chat_name")) params.getString("chat_name") else null
            Log.i(TAG, "Drafting WhatsApp message: message='$message', previousText='$previousText', chatName='$chatName'")

            val result = screenAgentTools.draftWhatsAppMessage(message, previousText, chatName)

            val resultJson = JSONObject().apply {
                putDraftedIn(result)
                put("success", result.success)
                result.message?.let { put("message", it) }
                result.error?.let { put("error", it) }
                put("overlay_shown", result.overlayShown)
                result.displayedText?.let { put("displayed_text", it) }
                result.chatRequested?.let { put("chat_requested", it) }
                result.chatNameOnScreen?.let { put("chat_name_on_screen", it) }
                put("chat_navigated", result.chatNavigated)
                // Only claim the draft is displayed when it's actually visible.
                put("important_note", if (result.overlayShown) {
                    "WAIT FOR USER CONFIRMATION before sending. Do NOT call agent_send_message in this turn. End your turn and wait for the user's next message; only send if that message explicitly confirms they want to send. The draft is now displayed to the user for review."
                } else {
                    "The draft overlay is NOT visible on screen (overlay_shown=false). Do NOT tell the user the draft is shown and do NOT call agent_whatsapp_send_message; tell the user the draft could not be displayed."
                })
            }
            
            Log.i(TAG, "[TOOL_RESULT] WhatsApp draft message result for requestId=$requestId: ${resultJson.toString(2)}")
            
            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_whatsapp_draft_message",
                    requestId = requestId,
                    result = resultJson
                )
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error executing WhatsApp draft message", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_whatsapp_draft_message",
                    requestId = requestId,
                    error = "Failed to draft WhatsApp message: ${e.message}"
                )
            )
        }
    }
    
    
    private suspend fun executeWhatsAppSendMessage(requestId: String, params: JSONObject) {
        try {
            val message = params.getString("message")
            Log.d(TAG, "Sending WhatsApp message: $message")

            val result = screenAgentTools.sendWhatsAppMessage(message)

            val resultJson = JSONObject().apply {
                put("success", result.success)
                put("action", result.action)
                result.error?.let { put("error", it) }
            }

            Log.i(TAG, "[TOOL_RESULT] WhatsApp send message result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_whatsapp_send_message",
                    requestId = requestId,
                    result = resultJson
                )
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error executing WhatsApp send message", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_whatsapp_send_message",
                    requestId = requestId,
                    error = "Failed to send WhatsApp message: ${e.message}"
                )
            )
        }
    }

    // ========== SMS Tool Execution Methods ==========

    private suspend fun executeSMSSelectChat(requestId: String, params: JSONObject) {
        try {
            val contactName = params.getString("contact_name")
            Log.i(TAG, "Selecting SMS chat: $contactName")

            val result = screenAgentTools.selectSMSChat(contactName)

            val resultJson = JSONObject().apply {
                put("success", result.success)
                put("action", result.action)
                result.contactName?.let { put("contact_name", it) }
                result.chatNameOnScreen?.let { put("chat_name_on_screen", it) }
                result.error?.let { put("error", it) }
            }

            Log.i(TAG, "[TOOL_RESULT] SMS select chat result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_sms_select_chat",
                    requestId = requestId,
                    result = resultJson
                )
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error executing SMS select chat", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_sms_select_chat",
                    requestId = requestId,
                    error = "Failed to select SMS chat: ${e.message}"
                )
            )
        }
    }

    private suspend fun executeSMSDraftMessage(requestId: String, params: JSONObject) {
        Log.i(TAG, "executeSMSDraftMessage called with requestId: $requestId")
        Log.i(TAG, "Params received: ${params.toString(2)}")
        try {
            val message = params.getString("message")
            val previousText = if (params.has("previous_text")) params.getString("previous_text") else null
            val contactName = if (params.has("contact_name")) params.getString("contact_name") else null

            Log.i(TAG, "Drafting SMS message: message='$message', previousText='$previousText', contactName='$contactName'")

            val result = screenAgentTools.draftSMSMessage(message, previousText, contactName)

            val resultJson = JSONObject().apply {
                putDraftedIn(result)
                put("success", result.success)
                result.message?.let { put("message", it) }
                result.error?.let { put("error", it) }
                put("overlay_shown", result.overlayShown)
                result.displayedText?.let { put("displayed_text", it) }
                result.chatRequested?.let { put("chat_requested", it) }
                result.chatNameOnScreen?.let { put("chat_name_on_screen", it) }
                put("chat_navigated", result.chatNavigated)
                // Only claim the draft is displayed when it's actually visible.
                put("important_note", if (result.overlayShown) {
                    "WAIT FOR USER CONFIRMATION before sending. Do NOT call agent_send_message in this turn. End your turn and wait for the user's next message; only send if that message explicitly confirms they want to send. The draft is now displayed to the user for review."
                } else {
                    "The draft overlay is NOT visible on screen (overlay_shown=false). Do NOT tell the user the draft is shown and do NOT call agent_sms_send_message; tell the user the draft could not be displayed."
                })
            }

            Log.i(TAG, "[TOOL_RESULT] SMS draft message result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_sms_draft_message",
                    requestId = requestId,
                    result = resultJson
                )
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error executing SMS draft message", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_sms_draft_message",
                    requestId = requestId,
                    error = "Failed to draft SMS message: ${e.message}"
                )
            )
        }
    }

    private suspend fun executeSMSSendMessage(requestId: String, params: JSONObject) {
        try {
            val message = params.getString("message")
            Log.d(TAG, "Sending SMS message: $message")

            val result = screenAgentTools.sendSMSMessage(message)

            val resultJson = JSONObject().apply {
                put("success", result.success)
                put("action", result.action)
                result.error?.let { put("error", it) }
            }

            Log.i(TAG, "[TOOL_RESULT] SMS send message result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_sms_send_message",
                    requestId = requestId,
                    result = resultJson
                )
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error executing SMS send message", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_sms_send_message",
                    requestId = requestId,
                    error = "Failed to send SMS message: ${e.message}"
                )
            )
        }
    }

    // ========== Generic Draft/Send Tool Execution Methods ==========

    private suspend fun executeDraftMessage(requestId: String, params: JSONObject) {
        try {
            val message = params.getString("message")
            val previousText = if (params.has("previous_text")) params.getString("previous_text") else null
            // Optional: an app to open and draft in. Without it the draft goes to the app in front
            // (or, for a redraft, to the app the current draft is in).
            val app = params.optString("app", "").takeIf { it.isNotBlank() }
            Log.d(TAG, "Drafting generic message: message='${message.take(80)}', previousText='$previousText', app=$app")

            val result = screenAgentTools.draftGenericMessage(message, previousText, app)

            val resultJson = JSONObject().apply {
                put("success", result.success)
                result.message?.let { put("message", it) }
                result.error?.let { put("error", it) }
                put("overlay_shown", result.overlayShown)
                result.displayedText?.let { put("displayed_text", it) }
                putDraftedIn(result)
                // Only claim the draft is displayed when it's actually visible.
                put("important_note", if (result.overlayShown) {
                    "WAIT FOR USER CONFIRMATION before sending. Do NOT call agent_send_message in this turn. End your turn and wait for the user's next message; only send if that message explicitly confirms they want to send. The draft is now displayed to the user for review."
                } else {
                    "The draft overlay is NOT visible on screen (overlay_shown=false). Do NOT tell the user the draft is shown and do NOT call agent_send_message; tell the user the draft could not be displayed."
                })
            }

            Log.i(TAG, "[TOOL_RESULT] Generic draft message result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_draft_message",
                    requestId = requestId,
                    result = resultJson
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing generic draft message", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_draft_message",
                    requestId = requestId,
                    error = "Failed to draft message: ${e.message}"
                )
            )
        }
    }

    /**
     * Where the draft was made: `drafted_in_app` ({package, label}) and, when a chat title could be
     * read, `chat_title`. Absent when the draft did not become visible.
     */
    private fun JSONObject.putDraftedIn(result: ScreenAgentTools.DraftResult) {
        val draftedInPackage = result.draftedInPackage ?: return
        put("drafted_in_app", JSONObject().apply {
            put("package", draftedInPackage)
            put("label", result.draftedInLabel ?: draftedInPackage)
        })
        result.chatTitle?.let { put("chat_title", it) }
    }

    private suspend fun executeSendMessage(requestId: String) {
        try {
            Log.d(TAG, "Sending generic drafted message")

            val result = screenAgentTools.sendGenericMessage()

            val resultJson = JSONObject().apply {
                put("success", result.success)
                put("sent", result.sent)
                result.error?.let { put("error", it) }
                // false = sent in the drafted app, but there was no chat title to check against.
                result.chatVerified?.let { put("chat_verified", it) }
            }

            Log.i(TAG, "[TOOL_RESULT] Generic send message result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_send_message",
                    requestId = requestId,
                    result = resultJson
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing generic send message", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_send_message",
                    requestId = requestId,
                    error = "Failed to send message: ${e.message}"
                )
            )
        }
    }

    private suspend fun executeDisableContinuousListening(
        requestId: String,
        voiceManager: com.example.whiz.ui.viewmodels.VoiceManager?
    ) {
        try {
            if (voiceManager == null) {
                Log.e(TAG, "VoiceManager not provided for disable_continuous_listening")
                emitResult(
                    ToolExecutionResult.Error(
                        toolName = "agent_disable_continuous_listening",
                        requestId = requestId,
                        error = "VoiceManager not available"
                    )
                )
                return
            }

            // Check if bubble mode is active
            val isBubbleActive = com.example.whiz.services.BubbleOverlayService.isActive
            Log.i(TAG, "Disabling continuous listening (bubble active: $isBubbleActive)")

            if (isBubbleActive) {
                // In bubble mode, switch to MIC_OFF mode
                Log.i(TAG, "Bubble mode active - switching to MIC_OFF mode")
                com.example.whiz.services.BubbleOverlayService.setMode(com.example.whiz.services.ListeningMode.MIC_OFF)
            } else {
                // Not in bubble mode, use normal voiceManager
                voiceManager.updateContinuousListeningEnabled(false)
            }

            val resultJson = JSONObject().apply {
                put("success", true)
                put("message", "Continuous listening disabled")
                put("bubble_mode_active", isBubbleActive)
            }

            Log.i(TAG, "[TOOL_RESULT] Disable continuous listening result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_disable_continuous_listening",
                    requestId = requestId,
                    result = resultJson
                )
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error disabling continuous listening", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_disable_continuous_listening",
                    requestId = requestId,
                    error = "Failed to disable continuous listening: ${e.message}"
                )
            )
        }
    }

    private suspend fun executeSetTTSEnabled(
        requestId: String,
        params: JSONObject,
        chatViewModel: com.example.whiz.ui.viewmodels.ChatViewModel?
    ) {
        try {
            if (chatViewModel == null) {
                Log.e(TAG, "ChatViewModel not provided for set_tts_enabled")
                emitResult(
                    ToolExecutionResult.Error(
                        toolName = "agent_set_tts_enabled",
                        requestId = requestId,
                        error = "ChatViewModel not available"
                    )
                )
                return
            }

            val enabled = params.getBoolean("enabled")

            // Check if bubble mode is active
            val isBubbleActive = com.example.whiz.services.BubbleOverlayService.isActive
            Log.i(TAG, "Setting TTS enabled to: $enabled (bubble active: $isBubbleActive)")

            // Always update VoiceManager state so observers are notified
            chatViewModel.setVoiceResponseEnabled(enabled)
            Log.i(TAG, "Updated VoiceManager TTS state to: $enabled")

            if (isBubbleActive) {
                // In bubble mode, also directly update bubble mode for immediate effect
                // (The bubble observer will also react, but direct update ensures it happens immediately)
                if (enabled) {
                    Log.i(TAG, "Bubble mode active - switching to TTS_WITH_LISTENING mode")
                    com.example.whiz.services.BubbleOverlayService.setMode(com.example.whiz.services.ListeningMode.TTS_WITH_LISTENING)
                } else {
                    Log.i(TAG, "Bubble mode active - switching to CONTINUOUS_LISTENING mode")
                    com.example.whiz.services.BubbleOverlayService.setMode(com.example.whiz.services.ListeningMode.CONTINUOUS_LISTENING)
                }
            }

            val resultJson = JSONObject().apply {
                put("success", true)
                put("enabled", enabled)
                put("message", if (enabled) "TTS enabled" else "TTS disabled")
                put("bubble_mode_active", isBubbleActive)
            }

            Log.i(TAG, "[TOOL_RESULT] Set TTS enabled result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_set_tts_enabled",
                    requestId = requestId,
                    result = resultJson
                )
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error setting TTS enabled", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_set_tts_enabled",
                    requestId = requestId,
                    error = "Failed to set TTS enabled: ${e.message}"
                )
            )
        }
    }

    private suspend fun executeCloseApp(requestId: String) {
        try {
            Log.i(TAG, "Executing close app command")

            val resultJson = JSONObject().apply {
                put("success", true)
                put("message", "App closing")
            }

            Log.i(TAG, "[TOOL_RESULT] Close app result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_close_app",
                    requestId = requestId,
                    result = resultJson
                )
            )

            // Short delay to allow the result to be sent before closing
            delay(100)

            closeAppNow()

        } catch (e: Exception) {
            Log.e(TAG, "Error executing close app", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_close_app",
                    requestId = requestId,
                    error = "Failed to close app: ${e.message}"
                )
            )
        }
    }

    /**
     * Close the app without a server request, for a user message that is itself a close
     * phrase (see [ClosePhraseMatcher]). Runs on this singleton's scope, not the caller's:
     * finishing the activity cancels the view model's scope partway through the teardown.
     */
    fun closeAppLocally() {
        scope.launch {
            try {
                Log.i(TAG, "Closing app locally (close phrase, no server request)")
                closeAppNow()
            } catch (e: Exception) {
                Log.e(TAG, "Error closing app locally", e)
            }
        }
    }

    /** The close teardown shared by agent_close_app and [closeAppLocally]. Ends the process. */
    private suspend fun closeAppNow() {
        run {
            // If a Google Maps navigation overlay is visible, expand Maps to fullscreen
            // before tearing down so the user lands in their active navigation.
            val mapsOverlayPresent = try {
                com.example.whiz.accessibility.WhizAccessibilityService
                    .getInstance()?.isMapsNavigationOverlayPresent() ?: false
            } catch (e: Exception) {
                Log.w(TAG, "Maps overlay detection failed; proceeding with normal close", e)
                false
            }

            if (mapsOverlayPresent) {
                Log.i(TAG, "Maps nav overlay detected — expanding Maps to fullscreen before close")
                try {
                    val mapsIntent = android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
                        addCategory(android.content.Intent.CATEGORY_LAUNCHER)
                        setPackage("com.google.android.apps.maps")
                        addFlags(
                            android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                            android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        )
                    }
                    context.startActivity(mapsIntent)
                    // Let Maps come forward before we kill ourselves
                    delay(300)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to expand Maps overlay; continuing with close anyway", e)
                }
            }

            // Use static callback to tell MainActivity to finish and remove from recents
            Log.i(TAG, "Invoking finishAndRemoveTaskCallback on MainActivity")
            val callback = com.example.whiz.MainActivity.finishAndRemoveTaskCallback
            if (callback != null) {
                // Run on main thread since finishAndRemoveTask() must be called from main thread
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    callback.invoke()
                }
                Log.i(TAG, "finishAndRemoveTaskCallback invoked")
            } else {
                Log.w(TAG, "finishAndRemoveTaskCallback is null - MainActivity may not be active")
            }

            // Short delay to allow MainActivity to finish
            delay(150)

            // Stop bubble overlay service if active
            Log.i(TAG, "Stopping BubbleOverlayService")
            BubbleOverlayService.stop(context, cancelInFlightTools = false)

            // Short delay to allow service to stop cleanly
            delay(50)

            // Kill the process to close everything
            Log.i(TAG, "Killing process to close app")
            // Flag this as an intentional self-exit so next launch's ApplicationExitInfo pass
            // doesn't misreport the resulting SIGNALED exit as a crash (process_death).
            com.example.whiz.WhizApplication.flagIntentionalExit(context)
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    private suspend fun executeOpenApp(requestId: String) {
        try {
            Log.i(TAG, "Executing open app command")

            val isBubbleActive = BubbleOverlayService.isActive

            if (!isBubbleActive) {
                Log.i(TAG, "Bubble not active - app is already in foreground")
                val resultJson = JSONObject().apply {
                    put("success", true)
                    put("message", "App is already in foreground")
                }
                emitResult(
                    ToolExecutionResult.Success(
                        toolName = "agent_open_app",
                        requestId = requestId,
                        result = resultJson
                    )
                )
                return
            }

            // Bubble is active - bring app to foreground (mirrors BubbleOverlayService.returnToApp())
            Log.i(TAG, "Bringing app to foreground from bubble mode")

            val intent = android.content.Intent(context, com.example.whiz.MainActivity::class.java).apply {
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            }
            context.startActivity(intent)

            BubbleOverlayService.stop(context, cancelInFlightTools = false)

            val resultJson = JSONObject().apply {
                put("success", true)
                put("message", "App brought to foreground from bubble mode")
            }

            Log.i(TAG, "[TOOL_RESULT] Open app result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_open_app",
                    requestId = requestId,
                    result = resultJson
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing open app", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_open_app",
                    requestId = requestId,
                    error = "Failed to open app: ${e.message}"
                )
            )
        }
    }

    private suspend fun executeDismissDraft(requestId: String) {
        try {
            val wasActive = MessageDraftOverlayService.isActive
            Log.i(TAG, "Dismissing draft overlay (wasActive=$wasActive)")

            if (wasActive) {
                MessageDraftOverlayService.stop(context)
            }
            // The draft is discarded: forget its text and its app so a later send has nothing to
            // send and a later redraft is not pulled back there.
            MessageDraftOverlayService.clearDraft()

            val resultJson = JSONObject().apply {
                put("success", true)
                put("message", if (wasActive) "Draft overlay dismissed" else "No active draft to dismiss")
            }

            Log.i(TAG, "[TOOL_RESULT] Dismiss draft result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_dismiss_draft",
                    requestId = requestId,
                    result = resultJson
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error dismissing draft overlay", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_dismiss_draft",
                    requestId = requestId,
                    error = "Failed to dismiss draft: ${e.message}"
                )
            )
        }
    }

    private suspend fun executePlayYouTubeMusic(requestId: String, params: JSONObject) {
        try {
            val query = params.getString("query")
            val contentType = params.optString("content_type", "song")
            Log.i(TAG, "Playing on YouTube Music: $query (contentType=$contentType)")

            // The server has already decided to use YouTube Music by calling this tool
            // No need to check preferences here - just execute the action
            val result = screenAgentTools.playYouTubeMusicSong(query, contentType)

            Log.i(TAG, "YouTube Music play result: success=${result.success}, error=${result.error}")

            val resultJson = JSONObject().apply {
                put("success", result.success)
                put("action", result.action)
                put("music_app_used", "youtube_music")
                result.query?.let { put("query", it) }
                result.error?.let { put("error", it) }
                // Surface what ACTUALLY played so the assistant can confirm truthfully and
                // flag a mismatch with the request, instead of free-forming from the query.
                result.nowPlaying?.let { put("played_title", it) }
                result.nowPlayingArtist?.let { put("played_artist", it) }
            }

            Log.i(TAG, "[TOOL_RESULT] Music play result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_play_youtube_music",
                    requestId = requestId,
                    result = resultJson
                )
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error executing music play", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_play_youtube_music",
                    requestId = requestId,
                    error = "Failed to play song: ${e.message}"
                )
            )
        }
    }

    private suspend fun executeQueueYouTubeMusic(requestId: String, params: JSONObject) {
        try {
            val query = params.getString("query")
            Log.i(TAG, "Queueing song on YouTube Music: $query")

            // The server has already decided to use YouTube Music by calling this tool
            // No need to check preferences here - just execute the action
            val result = screenAgentTools.queueYouTubeMusicSong(query)

            Log.i(TAG, "YouTube Music queue result: success=${result.success}, error=${result.error}")

            val resultJson = JSONObject().apply {
                put("success", result.success)
                put("action", result.action)
                put("music_app_used", "youtube_music")
                result.query?.let { put("query", it) }
                // The row whose Action menu was used, so the model reports what was actually queued.
                result.nowPlaying?.let { put("queued_title", it) }
                result.nowPlayingArtist?.let { put("queued_artist", it) }
                result.error?.let { put("error", it) }
            }

            Log.i(TAG, "[TOOL_RESULT] Music queue result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_queue_youtube_music",
                    requestId = requestId,
                    result = resultJson
                )
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error executing music queue", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_queue_youtube_music",
                    requestId = requestId,
                    error = "Failed to queue song: ${e.message}"
                )
            )
        }
    }

    private suspend fun executePauseYouTubeMusic(requestId: String) {
        try {
            Log.i(TAG, "Pausing/resuming YouTube Music")

            val result = screenAgentTools.pauseYouTubeMusic()

            Log.i(TAG, "YouTube Music pause result: success=${result.success}, state=${result.nowPlaying}, error=${result.error}")

            val resultJson = JSONObject().apply {
                put("success", result.success)
                put("action", result.action)
                result.nowPlaying?.let { put("state", it) }
                result.error?.let { put("error", it) }
            }

            Log.i(TAG, "[TOOL_RESULT] YouTube Music pause result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_pause_youtube_music",
                    requestId = requestId,
                    result = resultJson
                )
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error executing YouTube Music pause", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_pause_youtube_music",
                    requestId = requestId,
                    error = "Failed to pause/resume music: ${e.message}"
                )
            )
        }
    }

    private suspend fun executeSearchGoogleMapsLocation(requestId: String, params: JSONObject) {
        try {
            val address = params.getString("address")
            Log.i(TAG, "Searching Google Maps for location: $address")

            val result = screenAgentTools.searchGoogleMapsLocation(address)

            Log.i(TAG, "Google Maps search result: success=${result.success}, error=${result.error}")

            val resultJson = JSONObject().apply {
                put("success", result.success)
                put("action", result.action)
                result.location?.let { put("location", it) }
                result.error?.let { put("error", it) }
            }

            Log.i(TAG, "[TOOL_RESULT] Google Maps search result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_search_google_maps_location",
                    requestId = requestId,
                    result = resultJson
                )
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error executing Google Maps search", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_search_google_maps_location",
                    requestId = requestId,
                    error = "Failed to search location: ${e.message}"
                )
            )
        }
    }

    private suspend fun executeSearchGoogleMapsPhrase(requestId: String, params: JSONObject) {
        try {
            val searchPhrase = params.getString("search_phrase")
            Log.i(TAG, "Searching Google Maps with phrase: $searchPhrase")

            val result = screenAgentTools.searchGoogleMapsPhrase(searchPhrase)

            Log.i(TAG, "Google Maps phrase search result: success=${result.success}, error=${result.error}")

            val resultJson = JSONObject().apply {
                put("success", result.success)
                put("action", result.action)
                result.location?.let { put("search_phrase", it) }
                result.error?.let { put("error", it) }
            }

            Log.i(TAG, "[TOOL_RESULT] Google Maps phrase search result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_search_google_maps_phrase",
                    requestId = requestId,
                    result = resultJson
                )
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error executing Google Maps phrase search", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_search_google_maps_phrase",
                    requestId = requestId,
                    error = "Failed to search phrase: ${e.message}"
                )
            )
        }
    }

    private suspend fun executeGetGoogleMapsDirections(requestId: String, params: JSONObject) {
        try {
            // The server sends `"mode": null` when the user did not name one. getString() turns a JSON
            // null into the string "null", which then matched no mode and hit the "Unknown mode" path
            // instead of the no-mode path (the Start-button failures behind bugs 1581/1632/1672).
            val mode = if (params.has("mode") && !params.isNull("mode")) params.getString("mode").takeIf { it.isNotBlank() && it != "null" } else null
            val search = if (params.has("search")) params.getString("search") else null
            val position = if (params.has("position")) params.getInt("position") else null
            val fragment = if (params.has("fragment")) params.getString("fragment") else null
            Log.i(TAG, "Getting Google Maps directions with mode: ${mode ?: "default"}, search: $search, position: $position, fragment: $fragment")

            val result = screenAgentTools.getGoogleMapsDirections(mode, search, position, fragment)

            Log.i(TAG, "Google Maps directions result: success=${result.success}, error=${result.error}")

            val resultJson = JSONObject().apply {
                put("success", result.success)
                put("action", result.action)
                result.mode?.let { put("mode", it) }
                result.navStarted?.let { put("nav_started", it) }
                result.error?.let { put("error", it) }
            }

            Log.i(TAG, "[TOOL_RESULT] Google Maps directions result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_get_google_maps_directions",
                    requestId = requestId,
                    result = resultJson
                )
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error executing Google Maps directions", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_get_google_maps_directions",
                    requestId = requestId,
                    error = "Failed to get directions: ${e.message}"
                )
            )
        }
    }

    private suspend fun executeRecenterGoogleMaps(requestId: String, params: JSONObject) {
        try {
            Log.i(TAG, "Re-centering Google Maps")

            val result = screenAgentTools.recenterGoogleMaps()

            Log.i(TAG, "Google Maps recenter result: success=${result.success}, error=${result.error}")

            val resultJson = JSONObject().apply {
                put("success", result.success)
                put("action", result.action)
                result.error?.let { put("error", it) }
            }

            Log.i(TAG, "[TOOL_RESULT] Google Maps recenter result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_recenter_google_maps",
                    requestId = requestId,
                    result = resultJson
                )
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error executing Google Maps recenter", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_recenter_google_maps",
                    requestId = requestId,
                    error = "Failed to recenter map: ${e.message}"
                )
            )
        }
    }

    private suspend fun executeFullscreenGoogleMaps(requestId: String, params: JSONObject) {
        try {
            Log.i(TAG, "Fullscreening Google Maps")

            val result = screenAgentTools.fullscreenGoogleMaps()

            Log.i(TAG, "Google Maps fullscreen result: success=${result.success}, error=${result.error}")

            val resultJson = JSONObject().apply {
                put("success", result.success)
                put("action", result.action)
                result.error?.let { put("error", it) }
            }

            Log.i(TAG, "[TOOL_RESULT] Google Maps fullscreen result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_fullscreen_google_maps",
                    requestId = requestId,
                    result = resultJson
                )
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error executing Google Maps fullscreen", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_fullscreen_google_maps",
                    requestId = requestId,
                    error = "Failed to fullscreen map: ${e.message}"
                )
            )
        }
    }

    private suspend fun executeSelectLocationFromList(requestId: String, params: JSONObject) {
        try {
            val position = if (params.has("position")) params.getInt("position") else null
            val fragment = if (params.has("fragment")) params.getString("fragment") else null

            // Default to position 1 if neither provided
            val finalPosition = position ?: if (fragment == null) 1 else null
            val finalFragment = if (finalPosition == null) fragment else null

            val selectionDesc = if (finalPosition != null) "position $finalPosition" else "fragment '$finalFragment'"
            Log.i(TAG, "Selecting location from list: $selectionDesc")

            val result = screenAgentTools.selectLocationFromList(finalPosition, finalFragment)

            Log.i(TAG, "Select location result: success=${result.success}, location=${result.location}, error=${result.error}")

            val resultJson = JSONObject().apply {
                put("success", result.success)
                put("action", result.action)
                result.location?.let { put("location", it) }
                result.error?.let { put("error", it) }
            }

            Log.i(TAG, "[TOOL_RESULT] Select location result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_select_location_from_list",
                    requestId = requestId,
                    result = resultJson
                )
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error executing select location from list", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_select_location_from_list",
                    requestId = requestId,
                    error = "Failed to select location: ${e.message}"
                )
            )
        }
    }

    /**
     * Press the call button in the dialer via accessibility service.
     */
    private suspend fun executePhoneCallButton(requestId: String, params: JSONObject) {
        try {
            val expectedNumber = if (params.has("expected_number")) params.getString("expected_number") else null
            val speakerphone = if (params.has("speakerphone")) params.getBoolean("speakerphone") else true
            Log.i(TAG, "Pressing call button, expectedNumber=$expectedNumber, speakerphone=$speakerphone")

            val result = screenAgentTools.pressCallButton(expectedNumber, speakerphone)

            val resultJson = JSONObject().apply {
                put("success", result.success)
                result.dialedNumber?.let { put("dialed_number", it) }
                result.error?.let { put("error", it) }
                if (result.speakerphoneEnabled) put("speakerphone_enabled", true)
                // Call placed but the Speaker button did not end up on: say so rather than stay silent.
                else if (result.success && speakerphone) put("speakerphone_enabled", false)
            }

            Log.i(TAG, "[TOOL_RESULT] agent_press_call_button result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_press_call_button",
                    requestId = requestId,
                    result = resultJson
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing press call button", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_press_call_button",
                    requestId = requestId,
                    error = "Failed to press call button: ${e.message}"
                )
            )
        }
    }

    /**
     * Draft a calendar event. Always dismisses any existing calendar draft first
     * (handles both redrafts and cases where the user was drafting outside the app).
     */
    private suspend fun executeDraftCalendarEvent(requestId: String, params: JSONObject) {
        try {
            // Always dismiss any existing calendar draft before launching a new one.
            // This handles both explicit redrafts and cases where the user was already
            // drafting an event outside of Whiz (which would show a discard dialog).
            Log.i(TAG, "Dismissing any existing calendar draft before drafting new event")
            val dismissed = deviceControlTools.dismissCalendarDraft()
            Log.i(TAG, "dismissCalendarDraft result: $dismissed")

            val resultJson = deviceControlTools.draftCalendarEvent(params)
            Log.i(TAG, "[TOOL_RESULT] agent_draft_calendar_event result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_draft_calendar_event",
                    requestId = requestId,
                    result = resultJson
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing agent_draft_calendar_event", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_draft_calendar_event",
                    requestId = requestId,
                    error = "Failed to draft calendar event: ${e.message}"
                )
            )
        }
    }

    /**
     * Make sure every calendar permission in [permissions] is granted, showing the in-app
     * permission dialog if not. Returns true once they are granted. Otherwise emits the
     * tool's Error result itself and returns false, so the caller just returns.
     *
     * [action] completes "Cannot ... without calendar permission." in the error text.
     * [reopenCalendarAfterGrant] brings Google Calendar back to the foreground after a
     * grant that interrupted a bubble session (the save flow has a draft open there).
     */
    private suspend fun ensureCalendarPermissions(
        toolName: String,
        requestId: String,
        permissions: List<String>,
        action: String,
        reopenCalendarAfterGrant: Boolean
    ): Boolean {
        fun allGranted() = permissions.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
        if (allGranted()) return true

        val permCallback = MainActivity.requestCalendarPermissionCallback
        if (permCallback == null) {
            Log.w(TAG, "Calendar permissions not granted and no permission callback available")
            emitResult(
                ToolExecutionResult.Error(
                    toolName = toolName,
                    requestId = requestId,
                    error = "Calendar permission not granted and cannot request it (no active Activity)."
                )
            )
            return false
        }

        Log.i(TAG, "Calendar permissions not granted - showing permission dialog")

        // If bubble overlay is active, we need to bring MainActivity to foreground
        // so the user can see the permission dialog
        val wasBubbleActive = BubbleOverlayService.isActive
        if (wasBubbleActive) {
            Log.i(TAG, "Bubble overlay active - stopping bubble and bringing MainActivity to foreground for permission dialog")
            BubbleOverlayService.stop(context, cancelInFlightTools = false)
            val bringToFrontIntent = android.content.Intent(context, MainActivity::class.java).apply {
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            }
            context.startActivity(bringToFrontIntent)
            delay(500) // Let MainActivity come to foreground
        }

        emitResult(ToolExecutionResult.Status(
            toolName = toolName,
            requestId = requestId,
            status = "waiting_for_calendar_permission",
            message = "Calendar permission required. Waiting for user to grant."
        ))
        val granted = withTimeoutOrNull(60_000L) {
            suspendCancellableCoroutine<Boolean> { cont ->
                permCallback(
                    { // onGranted
                        Log.i(TAG, "User granted calendar permission")
                        if (cont.isActive) cont.resume(true)
                    },
                    { // onDenied
                        Log.i(TAG, "User denied calendar permission")
                        if (cont.isActive) cont.resume(false)
                    }
                )
            }
        }

        if (granted != true) {
            val reason = if (granted == null) "Permission request timed out" else "User denied permission"
            Log.i(TAG, "$reason for $toolName")
            // Restore bubble if it was active
            if (wasBubbleActive) {
                BubbleOverlayService.pendingStartTimestamp = System.currentTimeMillis()
                BubbleOverlayService.start(context)
            }
            emitResult(
                ToolExecutionResult.Error(
                    toolName = toolName,
                    requestId = requestId,
                    error = "$reason. Cannot $action without calendar permission."
                )
            )
            return false
        }

        // Wait for permission to propagate, then restore bubble overlay
        if (wasBubbleActive) {
            // Poll until permission is actually usable (up to 3 seconds)
            val permWaitStart = System.currentTimeMillis()
            while (System.currentTimeMillis() - permWaitStart < 3000) {
                if (allGranted()) {
                    Log.i(TAG, "Calendar permissions confirmed after ${System.currentTimeMillis() - permWaitStart}ms")
                    break
                }
                delay(200)
            }
            Log.i(TAG, "Restarting bubble overlay after permission grant")
            BubbleOverlayService.pendingStartTimestamp = System.currentTimeMillis()
            BubbleOverlayService.start(context)
            if (reopenCalendarAfterGrant) {
                // Bring Google Calendar back to foreground so bubble overlays on calendar, not chat
                val calendarIntent = context.packageManager.getLaunchIntentForPackage("com.google.android.calendar")
                if (calendarIntent != null) {
                    calendarIntent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    context.startActivity(calendarIntent)
                    Log.i(TAG, "Brought Google Calendar back to foreground")
                }
            }
            delay(500)
        }
        return true
    }

    /**
     * Read calendar events from the on-device Calendar Provider.
     * Checks READ_CALENDAR first and prompts the user if needed.
     */
    private suspend fun executeGetCalendarEvents(requestId: String, params: JSONObject) {
        val toolName = "agent_get_calendar_events"
        try {
            val hasPermission = ensureCalendarPermissions(
                toolName = toolName,
                requestId = requestId,
                permissions = listOf(Manifest.permission.READ_CALENDAR),
                action = "read calendar events",
                reopenCalendarAfterGrant = false
            )
            if (!hasPermission) return

            val resultJson = deviceControlTools.getCalendarEvents(params)
            Log.i(TAG, "[TOOL_RESULT] $toolName result for requestId=$requestId: count=${resultJson.optInt("count", -1)} success=${resultJson.optBoolean("success", false)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = toolName,
                    requestId = requestId,
                    result = resultJson
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing $toolName", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = toolName,
                    requestId = requestId,
                    error = "Failed to read calendar events: ${e.message}"
                )
            )
        }
    }

    /**
     * Save calendar event via ContentProvider insert, then dismiss the draft UI.
     * Checks WRITE_CALENDAR permission first and prompts user if needed.
     */
    private suspend fun executeSaveCalendarEvent(requestId: String, params: JSONObject) {
        try {
            Log.i(TAG, "Saving calendar event via ContentProvider")

            // Check READ_CALENDAR + WRITE_CALENDAR permission and prompt user if needed
            val hasPermission = ensureCalendarPermissions(
                toolName = "agent_save_calendar_event",
                requestId = requestId,
                permissions = listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR),
                action = "save calendar event",
                reopenCalendarAfterGrant = true
            )
            if (!hasPermission) return

            // Insert event via ContentProvider
            val resultJson = deviceControlTools.saveCalendarEventViaContentProvider(params)

            Log.i(TAG, "[TOOL_RESULT] agent_save_calendar_event result for requestId=$requestId: ${resultJson.toString(2)}")

            // On success, dismiss the Calendar draft UI, wait for sync, then show the event
            if (resultJson.optBoolean("success", false)) {
                Log.i(TAG, "ContentProvider insert succeeded, dismissing calendar draft UI")
                deviceControlTools.dismissCalendarDraft()

                val accountName = resultJson.optString("account_name", "")
                val accountType = resultJson.optString("account_type", "")
                val eventUri = resultJson.optString("event_uri", "")

                syncAndShowCalendarEvent(accountName, accountType, eventUri)
            }

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_save_calendar_event",
                    requestId = requestId,
                    result = resultJson
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing save calendar event", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_save_calendar_event",
                    requestId = requestId,
                    error = "Failed to save calendar event: ${e.message}"
                )
            )
        }
    }

    /**
     * Change an existing calendar event via the Calendar Provider, then sync and show it.
     * Checks READ_CALENDAR + WRITE_CALENDAR first and prompts the user if needed.
     */
    private suspend fun executeEditCalendarEvent(requestId: String, params: JSONObject) {
        val toolName = "agent_edit_calendar_event"
        try {
            val hasPermission = ensureCalendarPermissions(
                toolName = toolName,
                requestId = requestId,
                permissions = listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR),
                action = "edit calendar event",
                reopenCalendarAfterGrant = false
            )
            if (!hasPermission) return

            val outcome = deviceControlTools.editCalendarEvent(params)
            Log.i(TAG, "[TOOL_RESULT] $toolName result for requestId=$requestId: ${outcome.result.toString(2)}")

            outcome.show?.let { show ->
                syncAndShowCalendarEvent(
                    show.accountName, show.accountType, show.eventUri,
                    beginMillis = show.beginMillis, endMillis = show.endMillis
                )
            }

            emitResult(
                ToolExecutionResult.Success(
                    toolName = toolName,
                    requestId = requestId,
                    result = outcome.result
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing $toolName", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = toolName,
                    requestId = requestId,
                    error = "Failed to edit calendar event: ${e.message}"
                )
            )
        }
    }

    /**
     * After a calendar write: ask the account to sync, wait for that sync, then open the event in
     * Google Calendar. Shared by save and edit.
     *
     * [beginMillis] / [endMillis] say which occurrence to show. Left null, the event's own
     * dtstart/dtend are used, which is right for a one-off; an edit passes them because a
     * repeating event's row has no dtend and its dtstart is the first occurrence, not the edited one.
     */
    private suspend fun syncAndShowCalendarEvent(
        accountName: String,
        accountType: String,
        eventUri: String,
        beginMillis: Long? = null,
        endMillis: Long? = null
    ) {
        // Request a sync so Google Calendar's internal cache picks up our write.
        // Without this, EventInfoActivity shows "The requested event was not found".
        // The sync can take 6-15+ seconds (JobScheduler delay + network), so we wait.
        try {
            val account = android.accounts.Account(accountName, accountType)
            val extras = android.os.Bundle().apply {
                putBoolean(android.content.ContentResolver.SYNC_EXTRAS_MANUAL, true)
                putBoolean(android.content.ContentResolver.SYNC_EXTRAS_EXPEDITED, true)
            }
            android.content.ContentResolver.requestSync(account, android.provider.CalendarContract.AUTHORITY, extras)
            Log.i(TAG, "Requested calendar sync for account=$accountName ($accountType)")

            // Wait for sync to start, then wait for it to finish
            val syncStart = System.currentTimeMillis()
            val syncTimeout = 20_000L // 20s — sync can take a while via JobScheduler

            // Phase 1: wait for sync to become active
            var syncStarted = false
            while (System.currentTimeMillis() - syncStart < syncTimeout) {
                if (android.content.ContentResolver.isSyncActive(account, android.provider.CalendarContract.AUTHORITY)) {
                    syncStarted = true
                    Log.i(TAG, "Calendar sync started after ${System.currentTimeMillis() - syncStart}ms")
                    break
                }
                delay(200)
            }

            if (syncStarted) {
                // Phase 2: wait for sync to complete
                while (System.currentTimeMillis() - syncStart < syncTimeout) {
                    if (!android.content.ContentResolver.isSyncActive(account, android.provider.CalendarContract.AUTHORITY)) {
                        Log.i(TAG, "Calendar sync completed after ${System.currentTimeMillis() - syncStart}ms")
                        break
                    }
                    delay(200)
                }
            }

            val elapsed = System.currentTimeMillis() - syncStart
            if (elapsed >= syncTimeout) {
                Log.w(TAG, "Calendar sync timed out after ${syncTimeout}ms, proceeding anyway")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Calendar sync wait failed (non-fatal): ${e.message}")
        }

        // Open the event in Google Calendar
        if (eventUri.isNotEmpty()) {
            val uri = android.net.Uri.parse(eventUri)
            val eventDetails = context.contentResolver.query(
                uri, arrayOf("_id", "dtstart", "dtend"), null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    Triple(
                        cursor.getLong(cursor.getColumnIndexOrThrow("_id")),
                        cursor.getLong(cursor.getColumnIndexOrThrow("dtstart")),
                        cursor.getLong(cursor.getColumnIndexOrThrow("dtend"))
                    )
                } else null
            }

            if (eventDetails != null) {
                val eventId = eventDetails.first
                val beginTime = beginMillis ?: eventDetails.second
                val endTime = endMillis ?: eventDetails.third
                Log.i(TAG, "Opening event (id=$eventId, begin=$beginTime, end=$endTime): $eventUri")
                val viewIntent = android.content.Intent(android.content.Intent.ACTION_VIEW, uri).apply {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    setPackage("com.google.android.calendar")
                    putExtra("beginTime", beginTime)
                    putExtra("endTime", endTime)
                }
                context.startActivity(viewIntent)
            } else {
                Log.w(TAG, "Event not found in ContentProvider after write: $eventUri")
            }
        }
    }

    /**
     * Delete a scheduled alarm by finding it in the Clock app's alarm list.
     */
    private suspend fun executeDeleteAlarm(requestId: String, params: JSONObject) {
        try {
            Log.i(TAG, "Executing agent_delete_alarm")
            val resultJson = deviceControlTools.deleteAlarm(params)
            Log.i(TAG, "[TOOL_RESULT] agent_delete_alarm result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_delete_alarm",
                    requestId = requestId,
                    result = resultJson
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing agent_delete_alarm", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_delete_alarm",
                    requestId = requestId,
                    error = "Failed to delete alarm: ${e.message}"
                )
            )
        }
    }

    /**
     * Dismiss a currently ringing alarm via ACTION_DISMISS_ALARM, with audio verification.
     */
    private suspend fun executeDismissAlarm(requestId: String) {
        try {
            Log.i(TAG, "Executing agent_dismiss_alarm")
            val resultJson = deviceControlTools.dismissAlarm()
            Log.i(TAG, "[TOOL_RESULT] agent_dismiss_alarm result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_dismiss_alarm",
                    requestId = requestId,
                    result = resultJson
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing agent_dismiss_alarm", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_dismiss_alarm",
                    requestId = requestId,
                    error = "Failed to dismiss alarm: ${e.message}"
                )
            )
        }
    }

    /**
     * Dismiss a currently ringing timer via ACTION_DISMISS_TIMER, with audio verification.
     */
    private suspend fun executeDismissTimer(requestId: String) {
        try {
            Log.i(TAG, "Executing agent_dismiss_timer")
            val resultJson = deviceControlTools.dismissTimer()
            Log.i(TAG, "[TOOL_RESULT] agent_dismiss_timer result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_dismiss_timer",
                    requestId = requestId,
                    result = resultJson
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing agent_dismiss_timer", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_dismiss_timer",
                    requestId = requestId,
                    error = "Failed to dismiss timer: ${e.message}"
                )
            )
        }
    }

    /**
     * Stop any currently ringing alarm or timer by trying all dismiss methods.
     */
    private suspend fun executeStopRinging(requestId: String) {
        try {
            Log.i(TAG, "Executing agent_stop_ringing")
            val resultJson = deviceControlTools.stopRinging()
            Log.i(TAG, "[TOOL_RESULT] agent_stop_ringing result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_stop_ringing",
                    requestId = requestId,
                    result = resultJson
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing agent_stop_ringing", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_stop_ringing",
                    requestId = requestId,
                    error = "Failed to stop ringing: ${e.message}"
                )
            )
        }
    }

    private suspend fun executeSnoozeRageShake(requestId: String, params: JSONObject) {
        try {
            val mode = params.optString("mode", "snooze").ifBlank { "snooze" }
            Log.i(TAG, "Executing agent_snooze_rage_shake mode=$mode")
            val message = when (mode) {
                "off" -> {
                    rageShakeDetector.setEnabled(false)
                    "Shake-to-report is now off until you turn it back on."
                }
                "on" -> {
                    rageShakeDetector.setEnabled(true)
                    "Shake-to-report is back on."
                }
                else -> {
                    rageShakeDetector.snooze()
                    "Shake detection paused for 10 minutes."
                }
            }
            val resultJson = JSONObject().apply {
                put("success", true)
                put("mode", mode)
                put("message", message)
            }
            Log.i(TAG, "[TOOL_RESULT] agent_snooze_rage_shake result for requestId=$requestId: ${resultJson.toString(2)}")
            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_snooze_rage_shake",
                    requestId = requestId,
                    result = resultJson
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing agent_snooze_rage_shake", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_snooze_rage_shake",
                    requestId = requestId,
                    error = "Failed to snooze rage shake: ${e.message}"
                )
            )
        }
    }

    private suspend fun executeSubmitBugReport(requestId: String, params: JSONObject) {
        Log.i(TAG, "Executing agent_submit_bug_report")
        val message = params.optString("message").takeIf { it.isNotBlank() }
        if (message == null) {
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_submit_bug_report",
                    requestId = requestId,
                    error = "message is required."
                )
            )
            return
        }

        val result = bugReportSubmitter.captureAndSubmit(message, source = "bug_button")
        if (result.isSuccess) {
            val resultJson = JSONObject().apply {
                put("success", true)
                put("message", "Bug report submitted.")
            }
            Log.i(TAG, "[TOOL_RESULT] agent_submit_bug_report result for requestId=$requestId: ${resultJson.toString(2)}")
            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_submit_bug_report",
                    requestId = requestId,
                    result = resultJson
                )
            )
        } else {
            val err = result.exceptionOrNull()
            Log.e(TAG, "Error executing agent_submit_bug_report", err)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_submit_bug_report",
                    requestId = requestId,
                    error = "Failed to submit bug report: ${err?.message ?: "unknown error"}"
                )
            )
        }
    }

    /**
     * Dismiss a currently ringing AMdroid alarm via accessibility UI automation.
     */
    private suspend fun executeDismissAmdroidAlarm(requestId: String) {
        try {
            Log.i(TAG, "Executing agent_dismiss_amdroid_alarm")
            val resultJson = deviceControlTools.dismissAmdroidAlarm()
            Log.i(TAG, "[TOOL_RESULT] agent_dismiss_amdroid_alarm result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_dismiss_amdroid_alarm",
                    requestId = requestId,
                    result = resultJson
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing agent_dismiss_amdroid_alarm", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_dismiss_amdroid_alarm",
                    requestId = requestId,
                    error = "Failed to dismiss AMdroid alarm: ${e.message}"
                )
            )
        }
    }

    /**
     * Generic executor for device control tools (direct intents/APIs).
     * These are synchronous and don't require accessibility service.
     */
    private suspend fun executeDeviceControlTool(
        toolName: String,
        requestId: String,
        params: JSONObject,
        action: (JSONObject) -> JSONObject
    ) {
        try {
            Log.i(TAG, "Executing device control tool: $toolName")
            val resultJson = action(params)
            Log.i(TAG, "[TOOL_RESULT] $toolName result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = toolName,
                    requestId = requestId,
                    result = resultJson
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing $toolName", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = toolName,
                    requestId = requestId,
                    error = "Failed to execute $toolName: ${e.message}"
                )
            )
        }
    }

    /**
     * On-demand Google Contacts consent. Mirrors the contacts-permission pattern:
     * emit a waiting status (so the server extends the tool deadline), launch the
     * Google consent UI via MainActivity, and return the one-time server auth code.
     * Returns {server_auth_code} on grant, {declined:true} on cancel, {timed_out:true}
     * if no response — the server stores/clears the refresh token accordingly.
     */
    private suspend fun executeGoogleContactsConsent(toolName: String, requestId: String) {
        val callback = MainActivity.requestGoogleContactsConsentCallback
        if (callback == null) {
            Log.w(TAG, "No Google Contacts consent callback registered (no foreground Activity)")
            emitResult(ToolExecutionResult.Success(
                toolName = toolName,
                requestId = requestId,
                result = JSONObject().put("declined", true).put("reason", "No UI available for consent")
            ))
            return
        }

        Log.i(TAG, "🔗 Requesting Google Contacts consent")
        emitResult(ToolExecutionResult.Status(
            toolName = toolName,
            requestId = requestId,
            status = "waiting_for_google_contacts_consent",
            message = "Google Contacts access required. Waiting for user to grant."
        ))

        // OAuth consent can take longer than the server's 60s abandoned-execution reaper
        // window, so heartbeat the waiting status every 30s. Each one refreshes the
        // server-side deadline + execution timestamp so the pending tool isn't reaped.
        val heartbeat = scope.launch {
            while (true) {
                delay(30_000L)
                emitResult(ToolExecutionResult.Status(
                    toolName = toolName,
                    requestId = requestId,
                    status = "waiting_for_google_contacts_consent",
                    message = "Still waiting for Google Contacts access..."
                ))
            }
        }

        // Empty string = user cancelled; non-empty = auth code; null (timeout) handled below.
        val outcome = try {
            withTimeoutOrNull(90_000L) {
                suspendCancellableCoroutine<String> { cont ->
                    callback { authCode ->
                        if (cont.isActive) cont.resume(authCode ?: "")
                    }
                }
            }
        } finally {
            heartbeat.cancel()
        }

        val result = JSONObject()
        when {
            outcome == null -> {
                Log.i(TAG, "🔗 Google Contacts consent timed out")
                result.put("timed_out", true)
            }
            outcome.isEmpty() -> {
                Log.i(TAG, "🔗 User declined Google Contacts consent")
                result.put("declined", true)
            }
            else -> {
                Log.i(TAG, "🔗 Google Contacts consent granted (auth code captured)")
                result.put("server_auth_code", outcome)
            }
        }
        emitResult(ToolExecutionResult.Success(toolName = toolName, requestId = requestId, result = result))
    }

    // Method to list available tools (useful for discovery)
    fun getAvailableTools(): List<String> {
        return listOf("agent_launch_app", "agent_whatsapp_select_chat", "agent_whatsapp_draft_message", "agent_whatsapp_send_message", "agent_sms_select_chat", "agent_sms_draft_message", "agent_sms_send_message", "agent_dismiss_draft", "agent_disable_continuous_listening", "agent_set_tts_enabled", "agent_play_youtube_music", "agent_queue_youtube_music", "agent_search_google_maps_location", "agent_search_google_maps_phrase", "agent_get_google_maps_directions", "agent_recenter_google_maps", "agent_fullscreen_google_maps", "agent_select_location_from_list", "agent_set_alarm", "agent_set_timer", "agent_dismiss_alarm", "agent_dismiss_timer", "agent_stop_ringing", "agent_get_next_alarm", "agent_delete_alarm", "agent_dismiss_amdroid_alarm", "agent_toggle_flashlight", "agent_draft_calendar_event", "agent_save_calendar_event", "agent_edit_calendar_event", "agent_get_calendar_events", "agent_dial_phone_number", "agent_set_volume", "agent_lookup_phone_contacts")
    }
    
    private suspend fun executeLogHealthData(requestId: String, params: JSONObject) {
        try {
            val dataType = params.getString("data_type")
            val value = params.getDouble("value")
            // Optional backdating: an ISO date (YYYY-MM-DD). Absent → log to now (default).
            val dateStr = if (params.has("date") && !params.isNull("date")) params.optString("date", null) else null
            val logDate: java.time.LocalDate? = dateStr?.let {
                try {
                    java.time.LocalDate.parse(it)
                } catch (e: Exception) {
                    Log.w(TAG, "Invalid date '$it' for agent_log_health_data; ignoring")
                    null
                }
            }
            // Backdating is only honored by Health Connect; the Fitbit UI fallback can't
            // target a past day, so we must not silently log a backdated entry to today.
            val isBackdated = logDate != null && logDate.isBefore(java.time.LocalDate.now(java.time.ZoneId.systemDefault()))
            Log.i(TAG, "Logging health data: type=$dataType value=$value date=${logDate ?: "today"}")

            val hcType = com.example.whiz.health.HealthConnectManager.DataType.fromToolName(dataType)
            suspend fun attemptHcWrite(): com.example.whiz.health.HealthConnectManager.Result = when (hcType) {
                com.example.whiz.health.HealthConnectManager.DataType.CALORIES -> healthConnectManager.logCalories(value.toInt(), logDate)
                com.example.whiz.health.HealthConnectManager.DataType.WEIGHT -> healthConnectManager.logWeight(value, logDate)
                null -> com.example.whiz.health.HealthConnectManager.Result.Failed("Unknown data_type: $dataType")
            }

            // Upfront permission top-up: if we're missing ANY HC permission Whiz uses
            // (write OR read — reads are needed for the connection-status check), JIT
            // request the full bundle so the user grants everything in one dialog. We
            // don't gate on the result here — the write itself re-checks write perms
            // separately, so this is a soft "ensure all four are asked for" pass.
            val desiredPerms = healthConnectManager.allHealthConnectPermissions()
            val alreadyGranted = healthConnectManager.grantedPermissions()
            val missingPerms = desiredPerms - alreadyGranted
            if (missingPerms.isNotEmpty()) {
                val topUpCallback = MainActivity.requestHealthConnectPermissionCallback
                if (topUpCallback != null) {
                    Log.i(TAG, "🏥 Missing HC perms (${missingPerms.size}/${desiredPerms.size}); requesting full bundle upfront")
                    emitResult(
                        ToolExecutionResult.Status(
                            toolName = "agent_log_health_data",
                            requestId = requestId,
                            status = "waiting_for_health_connect_permission",
                            message = "Health Connect permission required. Waiting for user to grant.",
                        )
                    )
                    withTimeoutOrNull(60_000L) {
                        suspendCancellableCoroutine<Set<String>> { cont ->
                            topUpCallback(desiredPerms) { result ->
                                if (cont.isActive) cont.resume(result)
                            }
                        }
                    }
                } else {
                    Log.w(TAG, "🏥 Missing HC perms but no permission callback registered (MainActivity not in foreground?)")
                }
            }

            val initialHcResult = attemptHcWrite()

            // If write was denied due to missing permission, request the permission JIT
            // (mirrors the contacts pattern at agent_lookup_phone_contacts) and retry.
            val hcResult: com.example.whiz.health.HealthConnectManager.Result =
                if (initialHcResult is com.example.whiz.health.HealthConnectManager.Result.PermissionMissing) {
                    val permCallback = MainActivity.requestHealthConnectPermissionCallback
                    if (permCallback != null) {
                        Log.i(TAG, "🏥 HC permission missing (${initialHcResult.permission}); showing permission dialog")
                        emitResult(
                            ToolExecutionResult.Status(
                                toolName = "agent_log_health_data",
                                requestId = requestId,
                                status = "waiting_for_health_connect_permission",
                                message = "Health Connect permission required. Waiting for user to grant.",
                            )
                        )
                        val granted = withTimeoutOrNull(60_000L) {
                            suspendCancellableCoroutine<Set<String>> { cont ->
                                // Request the full set of HC permissions Whiz uses so the
                                // user grants once and covers calories + weight (write) plus
                                // the reads we need for connection detection together.
                                permCallback(healthConnectManager.allHealthConnectPermissions()) { result ->
                                    if (cont.isActive) cont.resume(result)
                                }
                            }
                        }
                        if (granted != null && initialHcResult.permission in granted) {
                            Log.i(TAG, "🏥 HC permission granted; retrying write")
                            attemptHcWrite()
                        } else {
                            val reason = if (granted == null) "Permission request timed out" else "User denied permission"
                            Log.i(TAG, "🏥 $reason for Health Connect")
                            initialHcResult
                        }
                    } else {
                        Log.w(TAG, "🏥 HC permission missing but no permission callback registered (MainActivity not in foreground?)")
                        initialHcResult
                    }
                } else {
                    initialHcResult
                }

            val result: ScreenAgentTools.HealthDataResult = when (hcResult) {
                is com.example.whiz.health.HealthConnectManager.Result.Success -> ScreenAgentTools.HealthDataResult(
                    success = true,
                    action = "logged_via_health_connect",
                    dataType = dataType,
                    value = value,
                    date = dateStr,
                    source = "health_connect",
                )

                is com.example.whiz.health.HealthConnectManager.Result.Unavailable,
                is com.example.whiz.health.HealthConnectManager.Result.PermissionMissing -> {
                    if (dataType == "calories" && isBackdated) {
                        // The Fitbit UI fallback can only log to today, so it would silently
                        // put a backdated entry on the wrong day. Fail clearly instead.
                        Log.i(TAG, "Health Connect not usable and date is backdated ($logDate); refusing Fitbit UI fallback")
                        ScreenAgentTools.HealthDataResult(
                            success = false,
                            dataType = dataType,
                            value = value,
                            date = dateStr,
                            source = "health_connect",
                            error = "Backdating calories to $logDate requires Health Connect, which is unavailable or lacks write permission. Only today's calories can be logged via the Fitbit fallback.",
                        )
                    } else if (dataType == "calories") {
                        Log.i(TAG, "Health Connect not usable (${hcResult.javaClass.simpleName}); falling back to Fitbit UI for calories")
                        screenAgentTools.addFitbitQuickCalories(value.toInt())
                    } else {
                        val reason = when (hcResult) {
                            is com.example.whiz.health.HealthConnectManager.Result.Unavailable -> hcResult.reason
                            is com.example.whiz.health.HealthConnectManager.Result.PermissionMissing -> "Missing write permission for ${hcResult.permission}"
                            else -> "Unknown"
                        }
                        ScreenAgentTools.HealthDataResult(
                            success = false,
                            dataType = dataType,
                            source = "health_connect",
                            error = "Health Connect required for weight: $reason",
                        )
                    }
                }

                is com.example.whiz.health.HealthConnectManager.Result.Failed -> ScreenAgentTools.HealthDataResult(
                    success = false,
                    dataType = dataType,
                    source = "health_connect",
                    error = hcResult.error,
                )
            }

            val resultJson = JSONObject().apply {
                put("success", result.success)
                result.action?.let { put("action", it) }
                result.dataType?.let { put("data_type", it) }
                result.value?.let { put("value", it) }
                result.date?.let { put("date", it) }
                result.source?.let { put("source", it) }
                result.error?.let { put("error", it) }
            }

            // The HC write itself succeeded, but if no other health app is reading
            // from Health Connect the user won't see this data in any app's UI.
            // Flip success to false with reason=requires_connection so the assistant
            // cannot silently move on; include the unconnected apps' names so it can
            // mention them when offering to open agent_open_health_app_settings.
            if (result.success && result.source == "health_connect" && hcType != null) {
                val unconnected = healthConnectManager.unconnectedHealthApps(hcType)
                if (unconnected.isNotEmpty()) {
                    val arr = org.json.JSONArray()
                    unconnected.forEach { app ->
                        arr.put(JSONObject().apply {
                            put("package_name", app.packageName)
                            put("name", app.name)
                        })
                    }
                    resultJson.put("unconnected_health_apps", arr)
                    resultJson.put("success", false)
                    resultJson.put("reason", "requires_connection")
                    Log.i(TAG, "🏥 Detected ${unconnected.size} unconnected health app(s): ${unconnected.joinToString { it.name }}")
                }
            }

            Log.i(TAG, "[TOOL_RESULT] agent_log_health_data result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_log_health_data",
                    requestId = requestId,
                    result = resultJson,
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing agent_log_health_data", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_log_health_data",
                    requestId = requestId,
                    error = "Failed to log health data: ${e.message}",
                )
            )
        }
    }

    private suspend fun executeOpenHealthAppSettings(requestId: String, params: JSONObject) {
        try {
            Log.i(TAG, "Opening Health Connect settings")

            val callback = MainActivity.openHealthAppSettingsCallback
            val opened = if (callback != null) {
                emitResult(
                    ToolExecutionResult.Status(
                        toolName = "agent_open_health_app_settings",
                        requestId = requestId,
                        status = "waiting_for_user_confirmation",
                        message = "Asking the user whether to open Health Connect settings.",
                    )
                )
                withTimeoutOrNull(60_000L) {
                    suspendCancellableCoroutine<Boolean> { cont ->
                        callback { result ->
                            if (cont.isActive) cont.resume(result)
                        }
                    }
                } ?: false
            } else {
                Log.w(TAG, "openHealthAppSettingsCallback not registered (MainActivity not in foreground?)")
                false
            }

            val resultJson = JSONObject().apply {
                put("success", opened)
                if (!opened) put("message", "User did not open Health Connect settings, or it could not be launched.")
            }

            Log.i(TAG, "[TOOL_RESULT] agent_open_health_app_settings result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_open_health_app_settings",
                    requestId = requestId,
                    result = resultJson,
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing agent_open_health_app_settings", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_open_health_app_settings",
                    requestId = requestId,
                    error = "Failed to open health app settings: ${e.message}",
                )
            )
        }
    }

    private suspend fun executeCloseOtherApp(requestId: String, params: JSONObject) {
        try {
            val appName = params.getString("app_name")
            Log.i(TAG, "Closing other app: $appName")

            val result = screenAgentTools.closeOtherApp(appName)

            val resultJson = JSONObject().apply {
                put("success", result.success)
                put("app_name", result.appName)
                result.error?.let { put("error", it) }
            }

            Log.i(TAG, "[TOOL_RESULT] agent_close_other_app result for requestId=$requestId: ${resultJson.toString(2)}")

            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_close_other_app",
                    requestId = requestId,
                    result = resultJson
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing close other app", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_close_other_app",
                    requestId = requestId,
                    error = "Failed to close app: ${e.message}"
                )
            )
        }
    }

    private suspend fun executePressBack(requestId: String) {
        try {
            Log.i(TAG, "agent_press_back invoked")
            val result = screenAgentTools.pressBack()
            val resultJson = JSONObject().apply {
                put("success", result.success)
                result.error?.let { put("error", it) }
            }
            Log.i(TAG, "[TOOL_RESULT] agent_press_back result for requestId=$requestId: ${resultJson.toString(2)}")
            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_press_back",
                    requestId = requestId,
                    result = resultJson
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing press back", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_press_back",
                    requestId = requestId,
                    error = "Failed to press back: ${e.message}"
                )
            )
        }
    }

    private suspend fun executeGetUi(requestId: String, params: JSONObject) {
        try {
            val scope = if (params.has("scope")) params.getString("scope") else "interactable"
            Log.i(TAG, "agent_get_ui invoked, scope=$scope")
            val result = screenAgentTools.getUi(scope)
            val resultJson = JSONObject().apply {
                put("success", result.success)
                put("dump", result.dump)
                put("node_count", result.nodeCount)
                result.error?.let { put("error", it) }
            }
            Log.i(TAG, "[TOOL_RESULT] agent_get_ui result for requestId=$requestId: success=${result.success}, nodes=${result.nodeCount}")
            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_get_ui",
                    requestId = requestId,
                    result = resultJson
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing get ui", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_get_ui",
                    requestId = requestId,
                    error = "Failed to get UI: ${e.message}"
                )
            )
        }
    }

    private suspend fun executePeekApp(requestId: String, params: JSONObject) {
        try {
            val appName = params.getString("app_name")
            val scope = if (params.has("scope")) params.getString("scope") else "full"
            Log.i(TAG, "agent_peek_app invoked, app_name=$appName, scope=$scope")
            val result = screenAgentTools.peekApp(appName, scope)
            val resultJson = JSONObject().apply {
                put("success", result.success)
                put("dump", result.dump)
                put("node_count", result.nodeCount)
                result.peekedPackage?.let { put("peeked_package", it) }
                result.restoredPackage?.let { put("restored_package", it) }
                result.error?.let { put("error", it) }
            }
            Log.i(TAG, "[TOOL_RESULT] agent_peek_app result for requestId=$requestId: success=${result.success}, peeked=${result.peekedPackage}, nodes=${result.nodeCount}")
            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_peek_app",
                    requestId = requestId,
                    result = resultJson
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing peek app", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_peek_app",
                    requestId = requestId,
                    error = "Failed to peek app: ${e.message}"
                )
            )
        }
    }

    private suspend fun executeClick(requestId: String, params: JSONObject) {
        try {
            val elementId = params.getInt("element_id")
            Log.i(TAG, "agent_click invoked, element_id=$elementId")
            val result = screenAgentTools.clickElement(elementId)
            val resultJson = JSONObject().apply {
                put("success", result.success)
                result.elementId?.let { put("element_id", it) }
                result.matchedText?.let { put("matched_text", it) }
                result.error?.let { put("error", it) }
            }
            Log.i(TAG, "[TOOL_RESULT] agent_click result for requestId=$requestId: ${resultJson.toString(2)}")
            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_click",
                    requestId = requestId,
                    result = resultJson
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing click", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_click",
                    requestId = requestId,
                    error = "Failed to click element: ${e.message}"
                )
            )
        }
    }

    private suspend fun executeScroll(requestId: String, params: JSONObject) {
        try {
            val direction = params.getString("direction")
            val elementId = if (params.has("element_id") && !params.isNull("element_id")) {
                params.getInt("element_id")
            } else {
                null
            }
            val untilText = if (params.has("until_text") && !params.isNull("until_text")) {
                params.getString("until_text").takeIf { it.isNotBlank() }
            } else {
                null
            }
            Log.i(TAG, "agent_scroll invoked, direction=$direction, element_id=$elementId, until_text=$untilText")
            val result = screenAgentTools.scroll(direction, elementId, untilText)
            val resultJson = JSONObject().apply {
                put("success", result.success)
                result.moved?.let { put("moved", it) }
                put("scrolls", result.scrolls)
                result.found?.let { put("found", it) }
                result.matchedText?.let { put("matched_text", it) }
                put("dump", result.dump)
                put("node_count", result.nodeCount)
                result.error?.let { put("error", it) }
            }
            Log.i(TAG, "[TOOL_RESULT] agent_scroll result for requestId=$requestId: success=${result.success}, " +
                "moved=${result.moved}, scrolls=${result.scrolls}, found=${result.found}, nodes=${result.nodeCount}")
            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_scroll",
                    requestId = requestId,
                    result = resultJson
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing scroll", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_scroll",
                    requestId = requestId,
                    error = "Failed to scroll: ${e.message}"
                )
            )
        }
    }

    private suspend fun executeInsertText(requestId: String, params: JSONObject) {
        try {
            val text = params.getString("text")
            val elementId = if (params.has("element_id") && !params.isNull("element_id")) {
                params.getInt("element_id")
            } else {
                null
            }
            val submit = params.optBoolean("submit", false)
            Log.i(TAG, "agent_insert_text invoked, element_id=$elementId, textLen=${text.length}, submit=$submit")
            val result = screenAgentTools.insertText(text, elementId, submit)
            val resultJson = JSONObject().apply {
                put("success", result.success)
                result.elementId?.let { put("element_id", it) }
                result.textSet?.let { put("text_set", it) }
                result.submitted?.let { put("submitted", it) }
                result.error?.let { put("error", it) }
            }
            Log.i(TAG, "[TOOL_RESULT] agent_insert_text result for requestId=$requestId: ${resultJson.toString(2)}")
            emitResult(
                ToolExecutionResult.Success(
                    toolName = "agent_insert_text",
                    requestId = requestId,
                    result = resultJson
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error executing insert text", e)
            emitResult(
                ToolExecutionResult.Error(
                    toolName = "agent_insert_text",
                    requestId = requestId,
                    error = "Failed to insert text: ${e.message}"
                )
            )
        }
    }

    // Method to get tool schema (useful for the server to know what parameters are needed)
    fun getToolSchema(toolName: String): JSONObject? {
        return when (toolName) {
            "agent_launch_app" -> {
                JSONObject().apply {
                    put("name", "agent_launch_app")
                    put("description", "Launch an application by its name. The return value includes an 'available_tools' array: app-specific shortcuts for the launched app (e.g., for Maps, YouTube Music, WhatsApp) followed by the generic screen tools (agent_get_ui, agent_click, agent_insert_text, agent_press_back) that work in any app. Use the shortcuts when they fit; otherwise drive the app with the generic tools.")
                    put("parameters", JSONObject().apply {
                        put("app_name", JSONObject().apply {
                            put("type", "string")
                            put("description", "The name of the app to launch")
                            put("required", true)
                        })
                    })
                }
            }
            "agent_whatsapp_select_chat" -> {
                JSONObject().apply {
                    put("name", "agent_whatsapp_select_chat")
                    put("description", "Select a specific chat in WhatsApp")
                    put("parameters", JSONObject().apply {
                        put("chat_name", JSONObject().apply {
                            put("type", "string")
                            put("description", "The name of the chat/contact to select")
                            put("required", true)
                        })
                    })
                }
            }
            "agent_whatsapp_send_message" -> {
                JSONObject().apply {
                    put("name", "agent_whatsapp_send_message")
                    put("description", "Send a message in WhatsApp. MUST have already drafted the message and received user confirmation.")
                    put("parameters", JSONObject().apply {
                        put("message", JSONObject().apply {
                            put("type", "string")
                            put("description", "The message text to send")
                            put("required", true)
                        })
                    })
                }
            }
            "agent_whatsapp_draft_message" -> {
                JSONObject().apply {
                    put("name", "agent_whatsapp_draft_message")
                    put("description", "Draft a message in WhatsApp. Shows overlay for user review. ALWAYS use this before sending to let user confirm the message text.")
                    put("parameters", JSONObject().apply {
                        put("message", JSONObject().apply {
                            put("type", "string")
                            put("description", "The message text to draft for user review")
                            put("required", true)
                        })
                    })
                }
            }
            "agent_sms_select_chat" -> {
                JSONObject().apply {
                    put("name", "agent_sms_select_chat")
                    put("description", "Select a specific contact/conversation in Google Messages app")
                    put("parameters", JSONObject().apply {
                        put("contact_name", JSONObject().apply {
                            put("type", "string")
                            put("description", "The name or phone number of the contact to select")
                            put("required", true)
                        })
                    })
                }
            }
            "agent_sms_draft_message" -> {
                JSONObject().apply {
                    put("name", "agent_sms_draft_message")
                    put("description", "Draft an SMS/text message in Google Messages. Shows overlay for user review. ALWAYS use this before sending to let user confirm the message text.")
                    put("parameters", JSONObject().apply {
                        put("message", JSONObject().apply {
                            put("type", "string")
                            put("description", "The SMS/text message text to draft for user review")
                            put("required", true)
                        })
                    })
                }
            }
            "agent_sms_send_message" -> {
                JSONObject().apply {
                    put("name", "agent_sms_send_message")
                    put("description", "Send an SMS/text message in Google Messages. MUST have already drafted the message and received user confirmation.")
                    put("parameters", JSONObject().apply {
                        put("message", JSONObject().apply {
                            put("type", "string")
                            put("description", "The SMS/text message text to send")
                            put("required", true)
                        })
                    })
                }
            }
            else -> null
        }
    }
}