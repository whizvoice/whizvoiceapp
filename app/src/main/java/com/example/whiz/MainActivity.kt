package com.example.whiz

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.app.KeyguardManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.WindowManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.common.api.ApiException
import androidx.health.connect.client.PermissionController
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import com.example.whiz.accessibility.FaceUnlockSwiper
import com.example.whiz.accessibility.WhizAccessibilityService
import com.example.whiz.data.PreloadManager
import com.example.whiz.permissions.PermissionManager
import com.example.whiz.services.BugReportSnapshot
import com.example.whiz.services.BugReportSubmitter
import com.example.whiz.services.RageShakeDetector
import com.example.whiz.util.INACTIVITY_TIMEOUT_MS
import com.example.whiz.util.InactivityTimer
import com.example.whiz.ui.navigation.Screen
import com.example.whiz.ui.navigation.WhizNavHost
import com.example.whiz.ui.theme.WhizTheme
import com.example.whiz.ui.viewmodels.ChatsListViewModel
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import java.lang.reflect.Field
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withStarted
import androidx.lifecycle.Lifecycle
import com.example.whiz.BuildConfig
import com.example.whiz.services.BubbleOverlayService
import com.example.whiz.services.ListeningMode
import org.json.JSONObject
import java.io.File

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    companion object {
        private const val TAG = "MainActivity"

        // Test callback for capturing navigation-scoped ViewModels
        @Volatile
        var testViewModelCallback: ((com.example.whiz.ui.viewmodels.ChatViewModel) -> Unit)? = null

        // Callback for self-close tool to finish the activity and remove from recents
        @Volatile
        var finishAndRemoveTaskCallback: (() -> Unit)? = null

        // How long to let Android's wake-triggered face attempt run before re-prompting a parked
        // unlock-wait (a Pixel face attempt lasts ~3s and does not retry on its own).
        private const val REPROMPT_HOLD_MS = 3_000L

        // Callback for on-demand unlock when screen agent tools need the device unlocked
        @Volatile
        var requestUnlockCallback: ((onSuccess: () -> Unit, onCancelled: () -> Unit) -> Unit)? = null

        // Callback to tear down an in-progress unlock prompt (release the unlock wake lock and
        // restore showWhenLocked) when a parked unlock-wait is cancelled by idle-timer teardown.
        @Volatile
        var cancelUnlockPromptCallback: (() -> Unit)? = null

        // Callback for a user action (an utterance) that should bring the keyguard prompt back
        // for a parked tool, with no extra tap. Without it the prompt
        // only returned on a screen-on, which never comes while Whiz sits over the lock screen
        // with the screen lit (bug report 1988). No-op when the prompt is already up.
        @Volatile
        var userRepromptUnlockCallback: ((reason: String) -> Unit)? = null

        // Callback for a screen-agent tool parked waiting for the accessibility service: surfaces
        // the enable / reconnect dialog and brings MainActivity to the front so it is visible.
        @Volatile
        var requestAccessibilityCallback: (() -> Unit)? = null

        // Callback for on-demand contacts permission when lookup tool needs READ_CONTACTS
        @Volatile
        var requestContactsPermissionCallback: ((onGranted: () -> Unit, onDenied: () -> Unit) -> Unit)? = null

        // Callback for on-demand calendar permission when save calendar event needs WRITE_CALENDAR
        @Volatile
        var requestCalendarPermissionCallback: ((onGranted: () -> Unit, onDenied: () -> Unit) -> Unit)? = null

        // Callback for on-demand Google Contacts consent when a contact lookup needs the
        // People API. onResult receives the one-time server auth code (to be sent to the
        // server for a refresh token), or null if the user cancelled / it failed.
        @Volatile
        var requestGoogleContactsConsentCallback: ((onResult: (authCode: String?) -> Unit) -> Unit)? = null

        // Callback for on-demand Health Connect permission when agent_log_health_data needs a write perm.
        // `permissions` is the set of HC permission strings to request; callback receives the granted subset.
        @Volatile
        var requestHealthConnectPermissionCallback: ((permissions: Set<String>, onResult: (Set<String>) -> Unit) -> Unit)? = null

        // Callback for opening a health app so the user can wire it up as a Health Connect data source.
        // Shows an in-app confirmation dialog first; on confirm, launches the target app. `onResult`
        // receives true if the user accepted (and the launch was attempted), false if they dismissed.
        @Volatile
        var openHealthAppSettingsCallback: ((onResult: (Boolean) -> Unit) -> Unit)? = null
    }
    
    // No longer needed - using idempotent navigation instead of duplicate prevention

    @Inject
    lateinit var preloadManager: PreloadManager

    @Inject
    lateinit var permissionManager: PermissionManager

    @Inject
    lateinit var ttsManager: com.example.whiz.services.TTSManager

    @Inject
    lateinit var authRepository: com.example.whiz.data.auth.AuthRepository
    
    @Inject
    lateinit var voiceManager: com.example.whiz.ui.viewmodels.VoiceManager
    
    @Inject
    lateinit var appLifecycleService: com.example.whiz.services.AppLifecycleService

    @Inject
    lateinit var audioFocusManager: com.example.whiz.services.AudioFocusManager

    @Inject
    lateinit var rageShakeDetector: RageShakeDetector

    @Inject
    lateinit var bugReportSubmitter: BugReportSubmitter

    @Inject
    lateinit var toolExecutor: com.example.whiz.tools.ToolExecutor

    @Inject
    lateinit var devPreferences: com.example.whiz.data.preferences.DevPreferences

    private lateinit var inactivityTimer: InactivityTimer

    // Bug report state
    private val showRageShakeDialog = mutableStateOf(false)
    private val isSubmittingRageShake = mutableStateOf(false)
    private var bugReportSource = "rage_shake" // "rage_shake" or "bug_button"

    private var pendingSnapshot: BugReportSnapshot? = null

    // ViewModel for creating new chats on assistant relaunch
    private val chatsListViewModel: ChatsListViewModel by viewModels()

    private lateinit var navController: NavHostController
    private var testTranscriptionReceiver: BroadcastReceiver? = null
    private var closeAppReceiver: BroadcastReceiver? = null

    // Held while a keyguard dismiss prompt is up (SCREEN_BRIGHT). Promoted to a field so a parked
    // unlock-wait teardown can release it, and so a re-prompt releases any prior lock before acquiring.
    @Volatile
    private var unlockWakeLock: PowerManager.WakeLock? = null

    // In-flight attempt to finish a face unlock by swiping (see FaceUnlockSwiper). Cancelled when a
    // new prompt starts or the parked wait is torn down, so two attempts never overlap.
    private var faceSwipeJob: Job? = null

    // Clears showWhenLocked after user unlocks so the app doesn't persist over subsequent lock screens.
    // Also resumes a parked unlock-wait when the user unlocks by their own route (no Whiz prompt) —
    // after USER_PRESENT the keyguard is gone so the screen-on re-prompt won't fire.
    private val userPresentReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_USER_PRESENT) {
                rePromptJob?.cancel()
                setShowWhenLocked(false)
                Log.d(TAG, "User unlocked - cleared showWhenLocked")
                if (::toolExecutor.isInitialized && toolExecutor.isAwaitingUnlock.value) {
                    Log.d(TAG, "User unlocked externally while a tool was parked - resuming it")
                    toolExecutor.onExternalUnlock()
                }
            }
        }
    }

    // Re-shows the keyguard dismiss prompt when the user wakes the phone while a tool is parked
    // waiting for unlock. Fires while still locked (ACTION_SCREEN_ON precedes USER_PRESENT).
    private val screenOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                // Screen went dark during the hold: don't re-prompt into a dark screen (the
                // prompt's wake lock would light it back up). The next screen-on starts over.
                rePromptJob?.cancel()
                return
            }
            if (intent?.action != Intent.ACTION_SCREEN_ON) return
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            if (km.isKeyguardLocked && ::toolExecutor.isInitialized && toolExecutor.isAwaitingUnlock.value) {
                // Android starts a face attempt on every screen wake. Re-prompting immediately
                // hides us behind the keyguard and snaps the bouncer in, which cancels that attempt
                // (seen in the field: attempt started and cancelled 8ms apart). Hold the re-prompt
                // for one attempt's duration: if face passes while we sit over the lock screen the
                // keyguard drops on its own and USER_PRESENT resumes the tool with no prompt at all.
                Log.d(TAG, "Screen on while locked with a parked unlock-wait - holding ${REPROMPT_HOLD_MS}ms for the wake face attempt, then re-prompting")
                rePromptJob?.cancel()
                rePromptJob = lifecycleScope.launch {
                    delay(REPROMPT_HOLD_MS)
                    if (km.isKeyguardLocked && toolExecutor.isAwaitingUnlock.value) {
                        Log.d(TAG, "Still locked after hold - re-prompting unlock")
                        toolExecutor.retryUnlockPrompt()
                    } else {
                        Log.d(TAG, "Unlocked (or wait ended) during hold - no re-prompt needed")
                    }
                }
            }
        }
    }

    // Pending held re-prompt (see screenOnReceiver). Cancelled on unlock, screen-off, and teardown.
    private var rePromptJob: Job? = null

    // Keeps a user-triggered re-prompt from landing on top of a prompt that is already up.
    private val unlockRepromptGate = com.example.whiz.tools.UnlockRepromptGate()

    // Expose NavController for testing
    fun getNavController(): NavHostController? = if (::navController.isInitialized) navController else null
    
    // Permission launcher
    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        try {
            // Update permission state safely
            permissionManager.updateMicrophonePermission(isGranted)

            // Log for debugging
            Log.d("MainActivity", "Microphone permission result: $isGranted")
        } catch (e: Exception) {
            Log.e("MainActivity", "Error handling permission result", e)
        }
    }

    // Contacts permission launcher (on-demand, triggered by tool execution)
    private var contactsPermissionOnGranted: (() -> Unit)? = null
    private var contactsPermissionOnDenied: (() -> Unit)? = null
    private val showContactsPermissionDialog = mutableStateOf(false)

    private val requestContactsPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        Log.d(TAG, "Contacts permission result: $isGranted")
        showContactsPermissionDialog.value = false
        if (isGranted) {
            contactsPermissionOnGranted?.invoke()
        } else {
            contactsPermissionOnDenied?.invoke()
        }
        contactsPermissionOnGranted = null
        contactsPermissionOnDenied = null
    }

    // Calendar permission launcher (on-demand, triggered by save calendar event)
    private var calendarPermissionOnGranted: (() -> Unit)? = null
    private var calendarPermissionOnDenied: (() -> Unit)? = null
    private val showCalendarPermissionDialog = mutableStateOf(false)

    private val requestCalendarPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.values.all { it }
        Log.d(TAG, "Calendar permission result: $allGranted (details: $permissions)")
        showCalendarPermissionDialog.value = false
        if (allGranted) {
            calendarPermissionOnGranted?.invoke()
        } else {
            calendarPermissionOnDenied?.invoke()
        }
        calendarPermissionOnGranted = null
        calendarPermissionOnDenied = null
    }

    // Google Contacts consent launcher (on-demand, triggered by a contact lookup that
    // needs the People API). Extracts the server auth code from the sign-in result.
    private var googleContactsConsentOnResult: ((String?) -> Unit)? = null

    private val requestGoogleContactsConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val onResult = googleContactsConsentOnResult
        googleContactsConsentOnResult = null
        val authCode = try {
            val account = GoogleSignIn.getSignedInAccountFromIntent(result.data)
                .getResult(ApiException::class.java)
            Log.d(TAG, "Google Contacts consent result: serverAuthCode present=${account?.serverAuthCode != null}")
            account?.serverAuthCode
        } catch (e: ApiException) {
            Log.w(TAG, "Google Contacts consent cancelled/failed: status=${e.statusCode}")
            null
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing Google Contacts consent result", e)
            null
        }
        onResult?.invoke(authCode)
    }

    // Health Connect permission launcher (on-demand, triggered by agent_log_health_data)
    private var healthConnectPermissionOnResult: ((Set<String>) -> Unit)? = null
    private var healthConnectPermissionsToRequest: Set<String> = emptySet()
    private val showHealthConnectPermissionDialog = mutableStateOf(false)

    private val requestHealthConnectPermissionLauncher = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { granted: Set<String> ->
        Log.d(TAG, "Health Connect permission result: $granted (requested: $healthConnectPermissionsToRequest)")
        showHealthConnectPermissionDialog.value = false
        healthConnectPermissionOnResult?.invoke(granted)
        healthConnectPermissionOnResult = null
        healthConnectPermissionsToRequest = emptySet()
    }

    // "Open a health app to set up its Health Connect connection" dialog state.
    private var connectHealthAppOnResult: ((Boolean) -> Unit)? = null
    private val showConnectHealthAppDialog = mutableStateOf(false)

    /**
     * Open Health Connect's home page, where the user can navigate to "Your health
     * apps" and connect any "Not connected" entry. Requires a matching <queries>
     * intent-action entry in AndroidManifest.xml so resolveActivity can see the HC
     * controller.
     */
    private fun openHealthConnectSettings(): Boolean {
        val intent = Intent("android.health.connect.action.HEALTH_HOME_SETTINGS")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(packageManager) == null) {
            Log.w(TAG, "No activity handles HEALTH_HOME_SETTINGS — Health Connect not available on this device")
            return false
        }
        return try {
            startActivity(intent)
            Log.i(TAG, "Opened Health Connect home settings")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open Health Connect home settings", e)
            false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Handle wake word lock screen flags before super.onCreate()
        val fromWakeWord = intent?.getBooleanExtra("FROM_WAKE_WORD", false) ?: false
        if (fromWakeWord) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            Log.d(TAG, "Wake word launch - set showWhenLocked, turnScreenOn")
        }

        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        inactivityTimer = InactivityTimer(
            scope = lifecycleScope,
            durationMs = INACTIVITY_TIMEOUT_MS,
            onTimeout = {
                Log.d(TAG, "Inactivity timeout fired - calling finishAndRemoveTask()")
                // If a tool is parked waiting for unlock, abandon it first so it emits a timeout
                // result for the original request_id (while the socket is still up) instead of
                // dying silently. This is the deadline for the unlock-wait — bug fix for "stuck
                // behind the lock screen".
                if (::toolExecutor.isInitialized && toolExecutor.isAwaitingUnlock.value) {
                    toolExecutor.abandonUnlockWait()
                }
                if (::toolExecutor.isInitialized && toolExecutor.isAwaitingAccessibility.value) {
                    toolExecutor.abandonAccessibilityWait()
                }
                // Defensive: under the single-owner handoff our timer is paused whenever a
                // bubble is active, so this rarely runs with a bubble up. Stop it anyway so we
                // never leave a zombie "listening" bubble behind. stop() is idempotent.
                if (BubbleOverlayService.isActive) {
                    BubbleOverlayService.stop(this@MainActivity)
                }
                finishAndRemoveTask()
            }
        )
        inactivityTimer.reset()
        // No foreground pause: screen-off and app-switch time both count toward the
        // 3-min idle window so the app auto-closes even when the phone is off (bug #1347).
        // onResume calls checkExpired() to close immediately if the deadline already passed.

        // Pause idle only while a tool is actively doing work. A tool merely PARKED waiting for
        // unlock (isAwaitingUnlock) must NOT pause idle, so the 3-min timer can run and act as the
        // deadline for the unlock-wait. On the rising edge of awaiting-unlock, refresh the window
        // (full 3 min from when the prompt appears) and ensure the activity can occlude the keyguard
        // so the screen-on re-prompt works.
        lifecycleScope.launch {
            var wasAwaiting = false
            combine(
                toolExecutor.activeToolCount,
                toolExecutor.isAwaitingUnlock,
                toolExecutor.isAwaitingAccessibility
            ) { count, awaitingUnlock, awaitingAccessibility ->
                count to (awaitingUnlock || awaitingAccessibility)
            }.collect { (count, awaiting) ->
                if (count > 0 && !awaiting) {
                    inactivityTimer.pause("tool")
                } else {
                    inactivityTimer.resume("tool")
                }
                if (awaiting && !wasAwaiting) {
                    inactivityTimer.noteActivity()
                    setShowWhenLocked(true)
                }
                wasAwaiting = awaiting
            }
        }

        // Hand idle ownership to the bubble: while we're backgrounded AND a bubble owns the
        // session, pause our timer so the bubble's timer is the sole authority (it has the
        // proper voice/tool/mic guards). Always resume while foreground (never both-paused).
        // With no bubble, we keep ticking while backgrounded so pure idle still closes (#1347).
        lifecycleScope.launch {
            appLifecycleService.isInForegroundFlow.collect { inForeground ->
                val bubbleOwns = BubbleOverlayService.isActive || BubbleOverlayService.isPendingStart
                if (!inForeground && bubbleOwns) {
                    inactivityTimer.pause("bubble")
                } else {
                    inactivityTimer.resume("bubble")
                }
            }
        }

        // Voice activity counts as activity: talking to the app (even with no screen touches)
        // refreshes the countdown so it never fires mid-conversation. noteActivity() preserves
        // pause sources, so a partial during a tool won't wrongly un-pause the timer.
        lifecycleScope.launch {
            voiceManager.transcriptionState.collect { partialText ->
                if (partialText.isNotBlank()) {
                    inactivityTimer.noteActivity()
                }
            }
        }

        // No "mic-off" gating: auto-close is a pure idle timer measured from the last user
        // interaction (reset in onUserInteraction), so it also fires while the phone is off
        // and the mic has stopped (bug #1347). Only "tool" pauses it (don't close mid-tool).

        // Enhanced intent logging to detect launch source
        logDetailedIntentInfo(intent, "onCreate")
        
        // Check for all permissions at startup
        checkAllPermissions()

        // Start rage shake detection tied to activity lifecycle
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                rageShakeDetector.startListening()
                try {
                    rageShakeDetector.shakeDetected.collect {
                        Log.i(TAG, "Rage shake detected - showing bug report dialog")
                        // Haptic feedback
                        try {
                            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                                vm.defaultVibrator
                            } else {
                                @Suppress("DEPRECATION")
                                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                            }
                            vibrator.vibrate(VibrationEffect.createOneShot(200, VibrationEffect.DEFAULT_AMPLITUDE))
                        } catch (e: Exception) {
                            Log.w(TAG, "Haptic feedback failed", e)
                        }
                        bugReportSource = "rage_shake"
                        captureBugReportSnapshot()
                    }
                } finally {
                    rageShakeDetector.stopListening()
                }
            }
        }

        // Dismiss rage shake dialog when snoozed via voice command
        lifecycleScope.launch {
            rageShakeDetector.snoozed.collect {
                if (showRageShakeDialog.value) {
                    Log.i(TAG, "Rage shake snoozed - dismissing dialog")
                    showRageShakeDialog.value = false
                    isSubmittingRageShake.value = false
                    pendingSnapshot = null
                }
            }
        }

        // Setup close app receiver BEFORE setContent (needs to work even when activity is stopped)
        setupCloseAppReceiver()

        // Register receiver to clear showWhenLocked when user unlocks the device
        registerReceiver(userPresentReceiver, IntentFilter(Intent.ACTION_USER_PRESENT))

        // Register receiver to re-show the unlock prompt when the user wakes the phone while a
        // screen-agent tool is parked waiting for unlock (fires while still locked).
        registerReceiver(screenOnReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        })

        // Set up static callback for self-close tool (more reliable than broadcast)
        finishAndRemoveTaskCallback = {
            Log.d(TAG, "finishAndRemoveTaskCallback invoked - calling finishAndRemoveTask()")
            finishAndRemoveTask()
        }

        // Set up static callback for on-demand unlock (used by screen agent tools on lock screen)
        requestUnlockCallback = { onSuccess, onCancelled ->
            // One prompt, one outcome. The system's dismiss callback and the swipe watcher can
            // both observe the same unlock (and a late screen-off can report "cancelled" after a
            // success); only the first outcome reaches the caller. Each (re-)prompt gets a fresh
            // guard, so a cancelled prompt is still retried on the next screen-on.
            val settled = java.util.concurrent.atomic.AtomicBoolean(false)
            val succeedOnce: () -> Unit = { if (settled.compareAndSet(false, true)) onSuccess() }
            val cancelOnce: () -> Unit = { if (settled.compareAndSet(false, true)) onCancelled() }
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            if (km.isKeyguardLocked) {
                // Hold the screen on while the keyguard prompt is up. We must use a
                // PowerManager wake lock here, NOT FLAG_KEEP_SCREEN_ON: setShowWhenLocked(false)
                // pauses our activity, and window flags are only honored on the foreground
                // window. Once paused, the keyguard window's activityTimeoutWM (typically
                // 10s) takes effect and the screen turns off before the user can reach the
                // fingerprint sensor / PIN entry.
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                // Release any prior unlock wake lock first — a re-prompt (screen-on while a tool is
                // parked) can call this again before the previous prompt's dismiss callback fired.
                releaseUnlockWakeLock()
                @Suppress("DEPRECATION")
                val wakeLock = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
                    "whiz:unlock_prompt"
                )
                // Built-in 65s timeout so the wake lock auto-releases even if neither dismiss
                // callback is invoked (e.g. the screen times out while parked waiting for unlock).
                wakeLock.acquire(65_000L)
                unlockWakeLock = wakeLock
                Log.d(TAG, "Unlock wake lock acquired (SCREEN_BRIGHT, 65s timeout)")

                // Must clear showWhenLocked so the keyguard PIN entry can appear
                // (otherwise our activity occludes the keyguard, causing a deadlock)
                setShowWhenLocked(false)
                unlockRepromptGate.notePromptShown()

                // Ask the system to dismiss the keyguard right away. This is what triggers a face
                // attempt (face does not re-run on its own while the lock screen sits there); when
                // face passes, the system usually finishes the unlock itself and onDismissSucceeded
                // fires. Alongside it, FaceUnlockSwiper watches for the rarer outcome where face
                // passes but the keyguard stays at "swipe up to open", and injects that swipe via
                // the accessibility service. Whichever side finishes first cancels the other.
                faceSwipeJob?.cancel()
                val promptStartedAt = android.os.SystemClock.elapsedRealtime()
                val dismissCallback = object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() {
                        Log.i(TAG, "Keyguard dismiss succeeded after ${android.os.SystemClock.elapsedRealtime() - promptStartedAt}ms (system finished the unlock)")
                        faceSwipeJob?.cancel()
                        releaseUnlockWakeLock()
                        succeedOnce()
                    }
                    override fun onDismissError() {
                        // Not a terminal outcome for the parked tool (a later unlock still resumes
                        // it), but it means the dismiss request never showed a prompt at all.
                        Log.w(TAG, "Keyguard dismiss request returned error after ${android.os.SystemClock.elapsedRealtime() - promptStartedAt}ms (keyguardLocked=${km.isKeyguardLocked}, deviceLocked=${km.isDeviceLocked})")
                    }
                    override fun onDismissCancelled() {
                        Log.i(TAG, "Keyguard dismiss cancelled after ${android.os.SystemClock.elapsedRealtime() - promptStartedAt}ms (keyguardLocked=${km.isKeyguardLocked}, deviceLocked=${km.isDeviceLocked})")
                        faceSwipeJob?.cancel()
                        releaseUnlockWakeLock()
                        // Single prompt cancelled — restore showWhenLocked so the activity stays
                        // visible over the keyguard and the next screen-on can re-prompt.
                        setShowWhenLocked(true)
                        cancelOnce()
                    }
                }
                km.requestDismissKeyguard(this, dismissCallback)
                faceSwipeJob = lifecycleScope.launch {
                    val result = tryFaceUnlockSwipe(km)
                    Log.i(TAG, "Face-unlock swipe watcher result: $result (keyguardLocked=${km.isKeyguardLocked}, deviceLocked=${km.isDeviceLocked}, accessibilityConnected=${WhizAccessibilityService.isServiceConnected()})")
                    if (result == FaceUnlockSwiper.Result.DISMISSED) {
                        // Our swipe finished the unlock. The pending dismiss callback may also fire;
                        // onSuccess is idempotent on the parked tool (continuation isActive guard).
                        releaseUnlockWakeLock()
                        succeedOnce()
                    }
                    // ALREADY_UNLOCKED: the system/user finished it and onDismissSucceeded (or
                    // USER_PRESENT) resumes the tool. FACE_NOT_PASSED / SWIPE_FAILED: the system
                    // prompt is still up; nothing more for the watcher to do.
                }
            } else {
                succeedOnce() // Already unlocked
            }
        }

        // Tear down an in-progress unlock prompt when a parked unlock-wait is cancelled by
        // idle-timer teardown: release the wake lock and restore showWhenLocked.
        cancelUnlockPromptCallback = {
            rePromptJob?.cancel()
            faceSwipeJob?.cancel()
            faceSwipeJob = null
            releaseUnlockWakeLock()
            setShowWhenLocked(true)
            Log.d(TAG, "Unlock prompt torn down (parked wait cancelled)")
        }

        // Re-show the unlock prompt for a parked tool when the user speaks.
        userRepromptUnlockCallback = { reason ->
            runOnUiThread {
                val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                val awaiting = ::toolExecutor.isInitialized && toolExecutor.isAwaitingUnlock.value
                val resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                if (unlockRepromptGate.shouldReprompt(awaiting, km.isKeyguardLocked, resumed)) {
                    Log.i(TAG, "Re-prompting unlock for parked tool (trigger=$reason)")
                    // A held screen-on re-prompt would fire a second prompt on top of this one.
                    rePromptJob?.cancel()
                    toolExecutor.retryUnlockPrompt()
                } else if (awaiting) {
                    Log.d(TAG, "Not re-prompting unlock (trigger=$reason, keyguardLocked=${km.isKeyguardLocked}, resumed=$resumed) - prompt already up or just shown")
                }
            }
        }

        // Set up static callback for a tool parked waiting for the accessibility service. The
        // permission dialog is a Compose dialog inside this activity, so it is only visible while
        // we are in front: bring the activity forward (over the bubble / a launched app) and
        // recompute the required step so the dialog renders.
        requestAccessibilityCallback = {
            runOnUiThread {
                permissionManager.checkAccessibilityPermission()
                if (!appLifecycleService.isInForegroundFlow.value) {
                    Log.i(TAG, "Accessibility wait - bringing MainActivity to the front to show the dialog")
                    startActivity(Intent(this, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    })
                }
            }
        }

        // Set up static callback for on-demand contacts permission (used by lookup tool)
        requestContactsPermissionCallback = { onGranted, onDenied ->
            Log.d(TAG, "requestContactsPermissionCallback invoked - showing contacts permission dialog")
            contactsPermissionOnGranted = onGranted
            contactsPermissionOnDenied = onDenied
            showContactsPermissionDialog.value = true
        }

        // Set up static callback for on-demand calendar permission (used by save calendar event)
        requestCalendarPermissionCallback = { onGranted, onDenied ->
            Log.d(TAG, "requestCalendarPermissionCallback invoked - showing calendar permission dialog")
            calendarPermissionOnGranted = onGranted
            calendarPermissionOnDenied = onDenied
            showCalendarPermissionDialog.value = true
        }

        // Set up static callback for on-demand Google Contacts consent (used by contact lookup)
        requestGoogleContactsConsentCallback = { onResult ->
            Log.d(TAG, "requestGoogleContactsConsentCallback invoked - launching Google Contacts consent")
            try {
                googleContactsConsentOnResult = onResult
                requestGoogleContactsConsentLauncher.launch(authRepository.createContactsConsentIntent())
            } catch (e: Exception) {
                Log.e(TAG, "Failed to launch Google Contacts consent", e)
                googleContactsConsentOnResult = null
                onResult(null)
            }
        }

        // Set up static callback for on-demand Health Connect permission (used by agent_log_health_data)
        requestHealthConnectPermissionCallback = { permissions, onResult ->
            Log.d(TAG, "requestHealthConnectPermissionCallback invoked for: $permissions")
            healthConnectPermissionsToRequest = permissions
            healthConnectPermissionOnResult = onResult
            showHealthConnectPermissionDialog.value = true
        }

        // Set up static callback for "open a health app so the user can connect it to HC".
        openHealthAppSettingsCallback = { onResult ->
            Log.d(TAG, "openHealthAppSettingsCallback invoked")
            connectHealthAppOnResult = onResult
            showConnectHealthAppDialog.value = true
        }

        setContent {
            WhizTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    navController = rememberNavController()

                    // Save voice state when leaving a chat, restore it on return. Bubble overlay
                    // owns its own listening lifecycle, so skip while it's active or pending.
                    DisposableEffect(navController) {
                        var lastWasChat = false
                        var savedListeningState: Boolean? = null
                        var savedTTSState: Boolean? = null
                        val listener = androidx.navigation.NavController.OnDestinationChangedListener { _, destination, _ ->
                            val onChatRoute = destination.route?.startsWith("chat/") == true
                            val bubbleOwnsListening = com.example.whiz.services.BubbleOverlayService.isActive ||
                                                       com.example.whiz.services.BubbleOverlayService.isPendingStart
                            if (bubbleOwnsListening) {
                                lastWasChat = onChatRoute
                                return@OnDestinationChangedListener
                            }
                            when {
                                lastWasChat && !onChatRoute -> {
                                    savedListeningState = voiceManager.isContinuousListeningEnabled.value
                                    savedTTSState = voiceManager.isVoiceResponseEnabled.value
                                    voiceManager.updateContinuousListeningEnabled(false)
                                    voiceManager.stopSpeaking()
                                }
                                !lastWasChat && onChatRoute -> {
                                    if (savedListeningState == true) {
                                        voiceManager.updateContinuousListeningEnabled(true)
                                    }
                                    savedTTSState?.let { voiceManager.setVoiceResponseEnabled(it) }
                                    savedListeningState = null
                                    savedTTSState = null
                                }
                                !lastWasChat && !onChatRoute -> {
                                    voiceManager.updateContinuousListeningEnabled(false)
                                    voiceManager.stopSpeaking()
                                }
                                // chat → chat: leave alone
                            }
                            lastWasChat = onChatRoute
                        }
                        navController.addOnDestinationChangedListener(listener)
                        onDispose {
                            navController.removeOnDestinationChangedListener(listener)
                        }
                    }

                    // Check if this is a voice launch
                    val isVoiceLaunch = intent?.getBooleanExtra("FROM_ASSISTANT", false) ?: false

                    // Get AuthViewModel to observe authentication state
                    val authViewModel: com.example.whiz.ui.viewmodels.AuthViewModel = hiltViewModel()
                    val isAuthenticated by authViewModel.isAuthenticated.collectAsState()

                    // Setup test broadcast receiver for debug builds
                    if (BuildConfig.DEBUG) {
                        setupTestTranscriptionReceiver()
                    }

                    // Ensure stable reference to permissionManager within Composable context
                    val stablePermissionManager = remember { permissionManager }

                    // Observe which step is needed next
                    // Collect from the stable reference to ensure proper recomposition
                    val nextRequiredStep by stablePermissionManager.nextRequiredStep.collectAsState()

                    // Add diagnostic logging for recomposition
                    Log.d("MainActivity", "🔄 RECOMPOSITION: nextRequiredStep=$nextRequiredStep, " +
                        "isResumed=${lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)}, " +
                        "thread=${Thread.currentThread().name}, " +
                        "threadId=${Thread.currentThread().id}, " +
                        "timestamp=${System.currentTimeMillis()}")

                    // Debug: Force recomposition when state changes
                    LaunchedEffect(nextRequiredStep) {
                        Log.d("MainActivity", "LaunchedEffect triggered: nextRequiredStep changed to $nextRequiredStep, " +
                            "lifecycle=${lifecycle.currentState}, " +
                            "isMainThread=${android.os.Looper.myLooper() == android.os.Looper.getMainLooper()}")
                    }
                    
                    // Handle lifecycle events within Compose context to ensure proper recomposition
                    DisposableEffect(Unit) {
                        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                                val observerThread = Thread.currentThread().name
                                val observerId = Thread.currentThread().id
                                Log.d("MainActivity", "Lifecycle ON_RESUME detected in Compose on thread: $observerThread (id=$observerId)")
                                // Recheck permissions when returning from Settings
                                // This will update nextRequiredStep to show the correct dialog or none
                                // Ensure this runs on main thread for proper Compose recomposition
                                lifecycleScope.launch {
                                    // Small delay to ensure Compose UI is ready after activity restart
                                    kotlinx.coroutines.delay(100)
                                    Log.d("MainActivity", "checkAllPermissions called on thread: ${Thread.currentThread().name} (id=${Thread.currentThread().id})")
                                    stablePermissionManager.checkAllPermissions()
                                }
                            }
                        }
                        lifecycle.addObserver(observer)
                        onDispose {
                            lifecycle.removeObserver(observer)
                        }
                    }
                    
                    val isDeveloperMode by devPreferences.isDeveloperMode.collectAsState()

                    WhizNavHost(
                        navController = navController,
                        preloadManager = preloadManager,
                        permissionManager = stablePermissionManager,
                        voiceManager = voiceManager,
                        hasPermission = stablePermissionManager.microphonePermissionGranted.collectAsState().value,
                        onRequestPermission = { requestMicrophonePermission() },
                        isVoiceLaunch = isVoiceLaunch,
                        isDeveloperMode = isDeveloperMode,
                        onBugReportClick = { bugReportSource = "bug_button"; captureBugReportSnapshot() },
                        onChatViewModelReady = { vm ->
                            // Allow tests to capture the ViewModel
                            testViewModelCallback?.invoke(vm)
                        }
                    )
                    
                    // Only show permission dialogs if user is authenticated
                    // Login takes priority over all permissions
                    if (isAuthenticated) {
                        // Log thread info when collecting StateFlow
                        val threadName = Thread.currentThread().name
                        val threadId = Thread.currentThread().id
                        val currentTime = System.currentTimeMillis()
                        val lifecycleState = lifecycle.currentState
                        Log.d("MainActivity", "📊 DIALOG RENDER: thread=$threadName (id=$threadId), " +
                            "nextRequiredStep=$nextRequiredStep, " +
                            "lifecycle=$lifecycleState, " +
                            "time=$currentTime")

                        // Show appropriate dialog based on what's needed
                        // Removed key() wrapper - the when expression will recompose naturally when nextRequiredStep changes
                        Log.d("MainActivity", "🎨 RENDERING DIALOG: nextRequiredStep=$nextRequiredStep, " +
                            "isActivityResumed=${lifecycleState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)}")
                        when (nextRequiredStep) {
                            PermissionManager.RequiredStep.MICROPHONE -> {
                                com.example.whiz.ui.components.MicrophonePermissionDialog(
                                    onDismiss = { /* User dismissed the dialog */ },
                                    onRequestPermission = { executeWithUnlock { requestMicrophonePermission() } }
                                )
                            }
                            PermissionManager.RequiredStep.ACCESSIBILITY -> {
                                com.example.whiz.ui.components.AccessibilityPermissionDialog(
                                    onDismiss = { /* User dismissed the dialog */ },
                                    onOpenSettings = { executeWithUnlock { openAccessibilitySettings() } }
                                )
                            }
                            PermissionManager.RequiredStep.ACCESSIBILITY_RECONNECT -> {
                                com.example.whiz.ui.components.AccessibilityReconnectDialog(
                                    onDismiss = { /* User dismissed the dialog */ },
                                    onOpenSettings = { executeWithUnlock { openAccessibilitySettings() } }
                                )
                            }
                            PermissionManager.RequiredStep.OVERLAY -> {
                                com.example.whiz.ui.components.OverlayPermissionDialog(
                                    onDismiss = { /* User dismissed the dialog */ },
                                    onRequestPermission = {
                                        executeWithUnlock {
                                            // Open system settings for overlay permission
                                            // Note: Android 16+ strips package name from URI due to security restrictions
                                            // Users will need to manually find the app in the list
                                            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)

                                            try {
                                                startActivity(intent)
                                            } catch (e: Exception) {
                                                Log.e("MainActivity", "Failed to open overlay settings", e)
                                            }
                                        }
                                    }
                                )
                            }
                            null -> {
                                // All permissions granted, no dialog needed
                            }
                        }
                    }
                    
                    // On-demand contacts permission dialog (triggered by tool execution)
                    if (showContactsPermissionDialog.value) {
                        com.example.whiz.ui.components.ContactsPermissionDialog(
                            onDismiss = {
                                showContactsPermissionDialog.value = false
                                contactsPermissionOnDenied?.invoke()
                                contactsPermissionOnGranted = null
                                contactsPermissionOnDenied = null
                            },
                            onGrantPermission = {
                                executeWithUnlock { requestContactsPermissionLauncher.launch(Manifest.permission.READ_CONTACTS) }
                            }
                        )
                    }

                    // On-demand calendar permission dialog (triggered by save calendar event)
                    if (showCalendarPermissionDialog.value) {
                        com.example.whiz.ui.components.CalendarPermissionDialog(
                            onDismiss = {
                                showCalendarPermissionDialog.value = false
                                calendarPermissionOnDenied?.invoke()
                                calendarPermissionOnGranted = null
                                calendarPermissionOnDenied = null
                            },
                            onGrantPermission = {
                                executeWithUnlock {
                                    requestCalendarPermissionLauncher.launch(arrayOf(
                                        Manifest.permission.READ_CALENDAR,
                                        Manifest.permission.WRITE_CALENDAR
                                    ))
                                }
                            }
                        )
                    }

                    // On-demand "open health app to connect it to HC" dialog
                    if (showConnectHealthAppDialog.value) {
                        com.example.whiz.ui.components.ConnectHealthAppDialog(
                            onDismiss = {
                                showConnectHealthAppDialog.value = false
                                connectHealthAppOnResult?.invoke(false)
                                connectHealthAppOnResult = null
                            },
                            onOpen = {
                                showConnectHealthAppDialog.value = false
                                val opened = openHealthConnectSettings()
                                connectHealthAppOnResult?.invoke(opened)
                                connectHealthAppOnResult = null
                            }
                        )
                    }

                    // On-demand Health Connect permission dialog (triggered by agent_log_health_data)
                    if (showHealthConnectPermissionDialog.value) {
                        com.example.whiz.ui.components.HealthConnectPermissionDialog(
                            onDismiss = {
                                showHealthConnectPermissionDialog.value = false
                                healthConnectPermissionOnResult?.invoke(emptySet())
                                healthConnectPermissionOnResult = null
                                healthConnectPermissionsToRequest = emptySet()
                            },
                            onGrantPermission = {
                                val perms = healthConnectPermissionsToRequest
                                if (perms.isEmpty()) {
                                    Log.w(TAG, "HealthConnect grant tapped but no permissions to request; ignoring")
                                } else {
                                    executeWithUnlock {
                                        requestHealthConnectPermissionLauncher.launch(perms)
                                    }
                                }
                            }
                        )
                    }

                    // Rage shake bug report dialog
                    if (showRageShakeDialog.value) {
                        com.example.whiz.ui.components.RageShakeReportDialog(
                            isSubmitting = isSubmittingRageShake.value,
                            onDismiss = {
                                showRageShakeDialog.value = false
                                isSubmittingRageShake.value = false
                                pendingSnapshot = null
                            },
                            onSnooze = {
                                rageShakeDetector.snooze()
                                showRageShakeDialog.value = false
                                isSubmittingRageShake.value = false
                                pendingSnapshot = null
                            },
                            onDisableForever = {
                                rageShakeDetector.setEnabled(false)
                                showRageShakeDialog.value = false
                                isSubmittingRageShake.value = false
                                pendingSnapshot = null
                            },
                            onSubmit = { description ->
                                submitRageShakeReport(description)
                            }
                        )
                    }

                    // Handle navigation after navController is initialized
                    LaunchedEffect(navController) {
                        handleIntentNavigation(intent)
                    }
                }
            }
        }

        // Manage FLAG_KEEP_SCREEN_ON at the Activity level so it persists across
        // composable transitions (ChatScreen dispose/recompose won't clear it)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                voiceManager.isContinuousListeningEnabled.collect { enabled ->
                    if (enabled) {
                        Log.d(TAG, "Enabling FLAG_KEEP_SCREEN_ON - continuous listening active")
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        Log.d(TAG, "Clearing FLAG_KEEP_SCREEN_ON - continuous listening disabled")
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent) // Set intent first so logDetailedIntentInfo can use it
        logDetailedIntentInfo(intent, "onNewIntent")

        // Handle wake word lock screen flags (same as onCreate, needed when activity is reused via SINGLE_TOP)
        val fromWakeWord = intent.getBooleanExtra("FROM_WAKE_WORD", false)
        if (fromWakeWord) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            Log.d(TAG, "Wake word launch (onNewIntent) - set showWhenLocked, turnScreenOn")
        }

        // If navController is already initialized, LaunchedEffect(navController) won't trigger
        // So we need to manually call handleIntentNavigation
        if (::navController.isInitialized) {
            Log.d(TAG, "🎯 NavController already initialized - manually calling handleIntentNavigation")
            handleIntentNavigation(intent)
        } else {
            Log.d(TAG, "🎯 NavController not initialized - LaunchedEffect will handle navigation")
        }
    }

    private fun logDetailedIntentInfo(intent: Intent?, source: String) {
        Log.d(TAG, "=== INTENT ANALYSIS ($source) ===")
        Log.d(TAG, "Basic Intent: $intent")
        
        intent?.let { i ->
            // Basic intent info
            Log.d(TAG, "Action: ${i.action}")
            Log.d(TAG, "Categories: ${i.categories}")
            Log.d(TAG, "Package: ${i.`package`}")
            Log.d(TAG, "Component: ${i.component}")
            Log.d(TAG, "Flags: ${Integer.toHexString(i.flags)}")
            
            // Check all extras
            val extras = i.extras
            if (extras != null && !extras.isEmpty) {
                Log.d(TAG, "Intent Extras:")
                for (key in extras.keySet()) {
                    val value = extras.get(key)
                    Log.d(TAG, "  $key: $value (${value?.javaClass?.simpleName})")
                }
            } else {
                Log.d(TAG, "No intent extras")
            }
            
            // Check referrer information
            try {
                val referrer = getReferrer()
                Log.d(TAG, "Referrer: $referrer")
            } catch (e: Exception) {
                Log.d(TAG, "Could not get referrer: ${e.message}")
            }
            
            // Check calling package/activity info
            try {
                val callingPackage = callingActivity?.packageName
                val callingActivity = callingActivity?.className
                Log.d(TAG, "Calling Package: $callingPackage")
                Log.d(TAG, "Calling Activity: $callingActivity")
            } catch (e: Exception) {
                Log.d(TAG, "Could not get calling info: ${e.message}")
            }
            
            // Check if this might be a voice launch
            val isLikelyVoiceLaunch = detectVoiceLaunch()
            Log.d(TAG, "Likely voice launch: $isLikelyVoiceLaunch")
            
            if (isLikelyVoiceLaunch) {
                Log.d(TAG, "🎤 VOICE LAUNCH DETECTED ($source) - adding assistant flags")
                // Add the assistant flags that would normally come from AssistantActivity
                i.putExtra("FROM_ASSISTANT", true)
                i.putExtra("ENABLE_VOICE_MODE", true)
                // Only set CREATE_NEW_CHAT_ON_START for non-onCreate sources.
                // During onCreate, FROM_ASSISTANT handles navigation via NavHost startDestination.
                // Setting both causes a redundant loadChatWithVoiceMode call.
                if (source != "onCreate") {
                    i.putExtra("CREATE_NEW_CHAT_ON_START", true)
                }
                // Update the activity's intent so the flags are accessible
                setIntent(i)
                // Set transitioning flag to prevent old ChatViewModel from disabling continuous listening
                com.example.whiz.ui.viewmodels.ChatViewModel.isTransitioning = true
                // Enable TTS synchronously so it's available immediately (not waiting for Compose LaunchedEffect)
                voiceManager.setVoiceResponseEnabled(true)
                Log.d(TAG, "🎤 Updated activity intent with voice launch flags, isTransitioning=true, TTS enabled")
            }
        }
        Log.d(TAG, "=== END INTENT ANALYSIS ===")
    }
    
    private fun detectVoiceLaunch(): Boolean {
        return try {
            // PRIMARY DETECTION: Intent extras analysis (MOST RELIABLE!)
            // Voice launches ALWAYS have tracing_intent_id, manual launches NEVER do
            val traceId = intent?.extras?.getLong("tracing_intent_id", 0L) ?: 0L
            val hasTraceId = traceId > 0
            
                    // SECONDARY DETECTION: Intent flags analysis  
        // Voice: 0x10000000 (FLAG_ACTIVITY_NEW_TASK only)
        // Manual: 0x10200000 (FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        // Test issue: 0x10008000 (FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_SINGLE_TOP)
        val intentFlags = intent?.flags ?: 0
        val hasExactVoiceFlags = intentFlags == 0x10000000  // Exact match for voice launch flags
            
            // TERTIARY DETECTION: Bounds analysis
            // Manual launches have bounds (app icon position), voice launches don't
            val sourceBounds = intent?.sourceBounds
            val noBounds = sourceBounds == null
            
            Log.d(TAG, "Voice launch detection:")
            Log.d(TAG, "  Has trace ID: $hasTraceId (traceId: $traceId) ← PRIMARY")
            Log.d(TAG, "  Exact voice flags: $hasExactVoiceFlags (flags: ${String.format("0x%08X", intentFlags)}) ← SECONDARY")  
            Log.d(TAG, "  No bounds: $noBounds (bounds: $sourceBounds) ← TERTIARY")
            
            // Voice launch if PRIMARY indicator is present, OR if we have exact voice flags + no bounds
            // This handles both standard voice launches (with tracing_intent_id) and edge cases
            val isVoiceLaunch = hasTraceId || (hasExactVoiceFlags && noBounds)
            
            Log.d(TAG, "  FINAL DECISION: Voice launch = $isVoiceLaunch")
            isVoiceLaunch
            
        } catch (e: Exception) {
            Log.e(TAG, "Error detecting voice launch", e)
            false
        }
    }

    private fun handleIntentNavigation(intent: Intent?) {
        // Always use getIntent() to ensure we're working with the current activity intent
        val currentIntent = getIntent()
        Log.d(TAG, "🔍 handleIntentNavigation called - using getIntent(): $currentIntent")
        
        // 🕵️ DEBUG: Check if intent extras are actually cleared
        val createNewChat = currentIntent?.getBooleanExtra("CREATE_NEW_CHAT_ON_START", false) ?: false
        Log.d(TAG, "🔍 DEBUG: CREATE_NEW_CHAT_ON_START flag at start of handleIntentNavigation: $createNewChat")
        
        // No longer need complex trace ID logic - using idempotent navigation instead
        
        // 🕵️ DEBUG: Track why we're processing this intent
        val stackTrace = Thread.currentThread().stackTrace
        val caller = stackTrace.getOrNull(3)?.methodName ?: "unknown"
        Log.d(TAG, "🔍 handleIntentNavigation called from: $caller")
        
        // Handle sign-out action first
        val actionSignOut = currentIntent?.getStringExtra("action")
        if (actionSignOut == "sign_out") {
            Log.d(TAG, "Sign-out action detected - triggering Firebase sign-out")
            lifecycleScope.launch {
                try {
                    // Use injected AuthRepository to call signOut
                    authRepository.signOut()
                    Log.d(TAG, "Sign-out completed successfully")
                } catch (e: Exception) {
                    Log.e(TAG, "Error during programmatic sign-out", e)
                }
            }
            return // Don't process other intent extras after sign-out
        }
        
        val createNewChatOnStart = currentIntent?.getBooleanExtra("CREATE_NEW_CHAT_ON_START", false) ?: false
        val fromAssistant = currentIntent?.getBooleanExtra("FROM_ASSISTANT", false) ?: false
        val enableVoiceMode = currentIntent?.getBooleanExtra("ENABLE_VOICE_MODE", false) ?: false
        val initialTranscription = currentIntent?.getStringExtra("INITIAL_TRANSCRIPTION")

        if (createNewChatOnStart && ::navController.isInitialized) {
            Log.d(TAG, "🚨 CREATE_NEW_CHAT_ON_START flag detected, navigating to new chat screen")

            // IMMEDIATELY clear extras to prevent onResume from reprocessing
            // This must happen BEFORE any async operations or navigation
            // IMPORTANT: Also clear tracing_intent_id to prevent detectVoiceLaunch from re-adding extras
            Log.d(TAG, "🧹 CLEARING intent extras IMMEDIATELY (before navigation)")
            getIntent().removeExtra("CREATE_NEW_CHAT_ON_START")
            getIntent().removeExtra("FROM_ASSISTANT")
            getIntent().removeExtra("ENABLE_VOICE_MODE")
            getIntent().removeExtra("INITIAL_TRANSCRIPTION")
            getIntent().removeExtra("tracing_intent_id")

            // Check if we're already at the target destination
            val currentRoute = navController.currentDestination?.route
            if (currentRoute?.startsWith("chat/") == true) {
                Log.d(TAG, "🔄 Already at chat screen ($currentRoute) - forcing new chat")

                // Signal ChatScreen to create a new chat by setting a unique timestamp
                navController.currentBackStackEntry?.savedStateHandle?.set(
                    "FORCE_NEW_CHAT",
                    System.currentTimeMillis()
                )

                if (enableVoiceMode) {
                    Log.d(TAG, "Setting ENABLE_VOICE_MODE to true in savedStateHandle")
                    navController.currentBackStackEntry?.savedStateHandle?.set("ENABLE_VOICE_MODE", true)
                }
                initialTranscription?.let {
                    Log.d(TAG, "Setting INITIAL_TRANSCRIPTION in savedStateHandle: $it")
                    navController.currentBackStackEntry?.savedStateHandle?.set("INITIAL_TRANSCRIPTION", it)
                }
                return
            }

            val newChatRoute = Screen.Chat.newChatRoute()
            Log.d(TAG, "🚨 Voice launch navigation needed - navigating from $currentRoute to $newChatRoute")
            Log.d(TAG, "🚨 Note: No chat row is created here - ChatViewModel creates it when the first message is sent")

            // Navigate to a freshly minted chat id without creating a row
            // This makes voice launch consistent with manual launch (clicking "New Chat" button)
            Log.d(TAG, "🚨 About to call navigateWhenReady for $newChatRoute")
            navigateWhenReady(newChatRoute) {
                Log.d(TAG, "🚨 Inside navigateWhenReady callback - navigation should be complete")
                // Pass the voice mode flag and initial transcription to the ChatScreen
                if (enableVoiceMode) {
                    Log.d(TAG, "Setting ENABLE_VOICE_MODE to true in savedStateHandle")
                    navController.currentBackStackEntry?.savedStateHandle?.set("ENABLE_VOICE_MODE", true)
                }
                initialTranscription?.let {
                    Log.d(TAG, "Setting INITIAL_TRANSCRIPTION in savedStateHandle: $it")
                    navController.currentBackStackEntry?.savedStateHandle?.set("INITIAL_TRANSCRIPTION", it)
                }
            }
        } else if (enableVoiceMode && ::navController.isInitialized) {
            // Voice launch via FROM_ASSISTANT (onCreate path) — NavHost already navigated
            // to a new chat route via startDestination. Just pass voice mode flag to ChatScreen.
            Log.d(TAG, "🎤 Voice mode without CREATE_NEW_CHAT_ON_START - setting ENABLE_VOICE_MODE in savedStateHandle")

            // Clear extras to prevent reprocessing from onResume / LaunchedEffect
            getIntent().removeExtra("ENABLE_VOICE_MODE")
            getIntent().removeExtra("FROM_ASSISTANT")
            getIntent().removeExtra("tracing_intent_id")

            val currentRoute = navController.currentDestination?.route
            if (currentRoute?.startsWith("chat/") == true) {
                navController.currentBackStackEntry?.savedStateHandle?.set("ENABLE_VOICE_MODE", true)
                initialTranscription?.let {
                    navController.currentBackStackEntry?.savedStateHandle?.set("INITIAL_TRANSCRIPTION", it)
                }
            }
        } else {
            currentIntent?.getStringExtra("NAVIGATE_TO_CHAT_ID")?.takeIf { it.isNotBlank() }?.let { chatId ->
                Log.d(TAG, "Intent to navigate to chat ID: $chatId")
                if (::navController.isInitialized) {
                val fromAssistant = currentIntent.getBooleanExtra("FROM_ASSISTANT", false)
                val forceNavigation = currentIntent.getBooleanExtra("FORCE_NAVIGATION", false)
                val delayNavigation = currentIntent.getBooleanExtra("DELAY_NAVIGATION", false)
                val initialTranscription = currentIntent.getStringExtra("INITIAL_TRANSCRIPTION")
                
                Log.d(TAG, "Navigation params - fromAssistant: $fromAssistant, forceNavigation: $forceNavigation, enableVoiceMode: $enableVoiceMode, delayNavigation: $delayNavigation, initialTranscription: $initialTranscription")
                
                if (fromAssistant && forceNavigation) {
                    // If coming from assistant with force navigation, clear everything and go to chat
                    navigateWhenReady(Screen.Chat.route(chatId), clearBackStack = true) {
                        // Pass the voice mode flag and initial transcription to the ChatScreen
                        if (enableVoiceMode) {
                            Log.d(TAG, "Setting ENABLE_VOICE_MODE to true in savedStateHandle")
                            navController.currentBackStackEntry?.savedStateHandle?.set("ENABLE_VOICE_MODE", true)
                        }
                        initialTranscription?.let {
                            Log.d(TAG, "Setting INITIAL_TRANSCRIPTION in savedStateHandle: $it")
                            navController.currentBackStackEntry?.savedStateHandle?.set("INITIAL_TRANSCRIPTION", it)
                        }
                        // Clear the extras after navigation
                        getIntent().removeExtra("NAVIGATE_TO_CHAT_ID")
                        getIntent().removeExtra("FROM_ASSISTANT")
                        getIntent().removeExtra("FORCE_NAVIGATION")
                        getIntent().removeExtra("ENABLE_VOICE_MODE")
                        getIntent().removeExtra("DELAY_NAVIGATION")
                        getIntent().removeExtra("INITIAL_TRANSCRIPTION")
                    }
                } else {
                    // Normal navigation
                    Log.d(TAG, "Executing normal navigation to chat/$chatId")
                    navController.navigate(Screen.Chat.route(chatId)) {
                        popUpTo(Screen.Home.route) { inclusive = false }
                        launchSingleTop = true
                    }
                    // Clear the extras
                    getIntent().removeExtra("NAVIGATE_TO_CHAT_ID")
                    getIntent().removeExtra("FROM_ASSISTANT")
                    getIntent().removeExtra("ENABLE_VOICE_MODE")
                    getIntent().removeExtra("DELAY_NAVIGATION")
                    getIntent().removeExtra("INITIAL_TRANSCRIPTION")
                }
            } else {
                Log.e(TAG, "navController not initialized when trying to navigate to chat ID: $chatId")
            }
            }
        }
    }
    
    /**
     * Navigate when NavController is actually ready, replacing arbitrary delays
     */
    private fun navigateWhenReady(
        route: String,
        clearBackStack: Boolean = false,
        onNavigated: () -> Unit = {}
    ) {
        lifecycleScope.launch {
            // Wait until lifecycle is at least STARTED, then execute once
            // Using withStarted instead of repeatOnLifecycle to avoid re-navigating
            // on every lifecycle transition (which creates duplicate ChatScreen instances)
            lifecycle.withStarted {
                try {
                    // Wait for NavController to be in a stable state
                    if (::navController.isInitialized && navController.currentDestination != null) {
                        Log.d(TAG, "🚨 NAVIGATE: About to navigate to $route (clearBackStack: $clearBackStack)")
                        Log.d(TAG, "🚨 NAVIGATE: Current destination before nav: ${navController.currentDestination?.route}")

                        if (clearBackStack) {
                            navController.navigate(route) {
                                popUpTo(0) { inclusive = true } // Clear entire back stack
                                launchSingleTop = true
                            }
                        } else {
                            navController.navigate(route) {
                                launchSingleTop = true
                            }
                        }

                        Log.d(TAG, "🚨 NAVIGATE: Navigation completed, current destination: ${navController.currentDestination?.route}")
                        // Execute callback after successful navigation
                        onNavigated()
                    } else {
                        Log.w(TAG, "NavController not ready for navigation to $route")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error navigating to $route", e)
                }
            }
        }
    }
    
    private fun checkMicrophonePermission() {
        permissionManager.checkMicrophonePermission()
    }
    
    private fun checkAllPermissions() {
        permissionManager.checkAllPermissions()
    }
    
    private fun openAccessibilitySettings() {
        // Try to open the specific accessibility service settings for our app
        val intent = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
        
        // On some devices, we can jump directly to our service settings
        // by adding the component name as an extra
        val componentName = android.content.ComponentName(
            packageName,
            "com.example.whiz.accessibility.WhizAccessibilityService"
        )
        
        // Try to highlight our specific service (this may not work on all devices)
        intent.putExtra(":settings:fragment_args_key", componentName.flattenToString())
        intent.putExtra(":settings:show_fragment_args", Bundle().apply {
            putString(":settings:fragment_args_key", componentName.flattenToString())
        })
        
        startActivity(intent)
        
        // Log instructions for the user
        Log.d(TAG, "Opening Accessibility Settings. User should look for 'WhizVoice' under 'Downloaded apps' or 'Installed services'")
    }
    
    private fun requestMicrophonePermission() {
        requestPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    /** Release the unlock-prompt wake lock if held. Safe to call repeatedly. */
    /**
     * Runs [FaceUnlockSwiper] against the live keyguard. Returns FACE_NOT_PASSED immediately when
     * the accessibility service isn't bound, since there is no way to send the swipe.
     */
    private suspend fun tryFaceUnlockSwipe(km: KeyguardManager): FaceUnlockSwiper.Result {
        val service = WhizAccessibilityService.getInstance()
        if (service == null) {
            Log.i(TAG, "Accessibility service not bound - skipping face-unlock swipe")
            return FaceUnlockSwiper.Result.FACE_NOT_PASSED
        }
        val result = FaceUnlockSwiper(
            isKeyguardLocked = { km.isKeyguardLocked },
            isDeviceLocked = { km.isDeviceLocked },
            swipeUp = { service.performUnlockSwipe() }
        ).attempt()
        if (result == FaceUnlockSwiper.Result.SWIPE_FAILED) {
            // Pair with the "Keyguard before unlock swipe" line to see what the swipe changed.
            Log.w(TAG, "Keyguard after failed unlock swipe: ${service.describeKeyguardWindows()}")
        }
        return result
    }

    private fun releaseUnlockWakeLock() {
        val wl = unlockWakeLock ?: return
        if (wl.isHeld) {
            try {
                wl.release()
                Log.d(TAG, "Unlock wake lock released")
            } catch (e: Exception) {
                Log.w(TAG, "Unlock wake lock release failed", e)
            }
        }
        unlockWakeLock = null
    }

    /**
     * Wraps an action with a keyguard dismiss check. If the device is locked,
     * prompts the user to unlock first, then executes the action.
     * Reuses the existing requestUnlockCallback used by ToolExecutor.
     */
    private fun executeWithUnlock(action: () -> Unit) {
        val callback = requestUnlockCallback
        if (callback != null) {
            callback(
                { action() },
                { /* user cancelled unlock, do nothing */ }
            )
        } else {
            action()
        }
    }
    
    override fun onUserInteraction() {
        super.onUserInteraction()
        if (::inactivityTimer.isInitialized) {
            inactivityTimer.reset()
        }
    }

    override fun onResume() {
        super.onResume()
        Log.d("MainActivity", "Main Activity Resumed")
        if (::toolExecutor.isInitialized && toolExecutor.isAwaitingUnlock.value) {
            // Back in front with a tool still parked: the unlock prompt went away without an
            // unlock. Logged because the dismiss callbacks alone did not show this in report 1988.
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            Log.i(TAG, "Resumed with a tool parked for unlock (keyguardLocked=${km.isKeyguardLocked}) - unlock prompt is no longer showing")
        }
        if (::inactivityTimer.isInitialized) {
            // Screen-off / app-switch time counts as idle; close now if the 3-min
            // deadline already elapsed while we were away (bug #1347).
            inactivityTimer.checkExpired()
        }

        // Stop bubble overlay when MainActivity comes to foreground
        // This is more reliable than listening to app lifecycle events, which can fire
        // incorrectly when transitioning between apps (e.g., opening WhatsApp)
        if (BubbleOverlayService.isActive) {
            Log.d("MainActivity", "Stopping bubble overlay service - MainActivity resumed")
            BubbleOverlayService.stop(this)
        }

        // Removed appLifecycleService.notifyAppForegrounded() to fix bubble service issue
        // ProcessLifecycleOwner in WhizApplication handles foreground detection more reliably
        // This prevents false foreground events during app-to-app transitions
        
        // 🕵️ DEBUG: Log intent state when resuming to understand chat ID issue
        Log.d(TAG, "🔍 RESUME DEBUG: Checking intent state after returning from background")
        val currentIntent = intent
        Log.d(TAG, "🔍 RESUME DEBUG: Intent = $currentIntent")
        if (currentIntent != null) {
            val createNewChat = currentIntent.getBooleanExtra("CREATE_NEW_CHAT_ON_START", false)
            val fromAssistant = currentIntent.getBooleanExtra("FROM_ASSISTANT", false) 
            val enableVoice = currentIntent.getBooleanExtra("ENABLE_VOICE_MODE", false)
            val navToChatId = currentIntent.getStringExtra("NAVIGATE_TO_CHAT_ID")
            Log.d(TAG, "🔍 RESUME DEBUG: CREATE_NEW_CHAT_ON_START = $createNewChat")
            Log.d(TAG, "🔍 RESUME DEBUG: FROM_ASSISTANT = $fromAssistant")
            Log.d(TAG, "🔍 RESUME DEBUG: ENABLE_VOICE_MODE = $enableVoice")
            Log.d(TAG, "🔍 RESUME DEBUG: NAVIGATE_TO_CHAT_ID = $navToChatId")
            
            // Also log current navigation state
            if (::navController.isInitialized) {
                val currentDestination = navController.currentDestination?.route
                Log.d(TAG, "🔍 RESUME DEBUG: Current nav destination = $currentDestination")
            }
        }
        
        // Permission checking is now handled by DisposableEffect in the Compose UI
        // This ensures proper recomposition when returning from Settings
        Log.d("MainActivity", "onResume called - permission check will be handled by Compose")
        // If NavController is initialized, handle current intent again in case it was delivered while paused
        // and MainActivity wasn't recreated but onNewIntent wasn't called (e.g. returning to app)
        // This is a bit of an edge case, but ensures the navigation occurs if pending.
        if (::navController.isInitialized) {
             Log.d(TAG, "🔍 RESUME DEBUG: About to call handleIntentNavigation() - this might create new chat!")
             handleIntentNavigation(intent) // Process current intent again
             
             // Check if we're currently in a chat screen and potentially restart continuous listening
             val currentDestination = navController.currentDestination?.route
             if (currentDestination?.startsWith("chat/") == true) {
                 Log.d("MainActivity", "Resumed in chat screen - continuous listening may need to be restarted by ChatViewModel")
                 // The ChatViewModel will handle this through its own lifecycle and state management
                 // We don't need to do anything specific here since the ChatViewModel observes app state
             }
        }
    }

    override fun onPause() {
        super.onPause()
        Log.d("MainActivity", "Main Activity Paused")
        // Intentionally do NOT pause the inactivity timer here: backgrounding (incl.
        // screen-off) must keep counting toward the 3-min auto-close (bug #1347).
        // Note: App lifecycle is now automatically tracked by ProcessLifecycleOwner in AppLifecycleService

        // Check if bubble overlay is active and in TTS mode before stopping TTS
        val bubbleActive = BubbleOverlayService.isActive
        val bubbleMode = BubbleOverlayService.bubbleListeningMode
        val bubblePending = BubbleOverlayService.isPendingStart
        val shouldKeepTTS = (bubbleActive || bubblePending) && bubbleMode == ListeningMode.TTS_WITH_LISTENING

        // If a screen-agent tool is parked waiting for the user to unlock, Whiz itself surfaced the
        // keyguard (which pauses us). Keep the mic running so the user can keep talking through the
        // prompt. This mirrors the onAppBackgrounded guard, but onPause fires FIRST so it must be
        // guarded here too — otherwise the mic dies here and only the desync healer restarts it
        // ~2s later, dropping anything said in between.
        val awaitingUnlock = voiceManager.isAwaitingUnlockForTool

        // Stop microphone immediately if bubble isn't active
        // This prevents the mic from continuing to listen while the app is backgrounding
        if (!bubbleActive && !bubblePending && !awaitingUnlock && voiceManager.isListening.value) {
            Log.d("MainActivity", "Stopping microphone immediately - app pausing without bubble")
            voiceManager.stopListening()
        } else if (awaitingUnlock) {
            Log.i("MainActivity", "App pausing but awaiting unlock for parked tool - keeping mic running")
        }

        // Abandon ducking focus so other apps resume normal volume
        if (!bubbleActive && !bubblePending && !awaitingUnlock) {
            audioFocusManager.abandonDuckingFocus()
        }

        // Stop TTS when app is backgrounded, UNLESS bubble is in Speaking Mode
        if (!shouldKeepTTS) {
            try {
                ttsManager.stop()
                Log.d("MainActivity", "TTS stopped due to app backgrounding (bubble not in TTS mode)")
            } catch (e: Exception) {
                Log.e("MainActivity", "Error stopping TTS on pause", e)
            }
        } else {
            Log.d("MainActivity", "Keeping TTS active - bubble overlay is in Speaking Mode")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.d("MainActivity", "Main Activity Destroyed")

        if (::inactivityTimer.isInitialized) {
            inactivityTimer.cancel()
        }

        // Don't leave a parked unlock-wait (and its server keep-alive) pointing at a dead
        // activity that can no longer show the keyguard prompt. The ToolExecutor scope is a
        // singleton that outlives this activity.
        if (::toolExecutor.isInitialized &&
            (toolExecutor.isAwaitingUnlock.value || toolExecutor.isAwaitingAccessibility.value)) {
            toolExecutor.cancelAllInFlight()
        }
        releaseUnlockWakeLock()

        // Release any held audio focus as a safety net
        audioFocusManager.abandonDuckingFocus()

        // Clear the static callbacks
        finishAndRemoveTaskCallback = null
        requestUnlockCallback = null
        cancelUnlockPromptCallback = null
        userRepromptUnlockCallback = null
        requestAccessibilityCallback = null
        requestContactsPermissionCallback = null
        requestCalendarPermissionCallback = null
        requestGoogleContactsConsentCallback = null
        requestHealthConnectPermissionCallback = null
        openHealthAppSettingsCallback = null

        // Unregister test broadcast receiver if it was registered
        if (BuildConfig.DEBUG && testTranscriptionReceiver != null) {
            try {
                unregisterReceiver(testTranscriptionReceiver)
                Log.d(TAG, "Test transcription receiver unregistered")
            } catch (e: Exception) {
                Log.w(TAG, "Error unregistering test receiver", e)
            }
        }

        // Unregister close app receiver
        if (closeAppReceiver != null) {
            try {
                unregisterReceiver(closeAppReceiver)
                Log.d(TAG, "Close app receiver unregistered")
            } catch (e: Exception) {
                Log.w(TAG, "Error unregistering close app receiver", e)
            }
        }

        // Unregister user present receiver
        try {
            unregisterReceiver(userPresentReceiver)
        } catch (e: Exception) {
            Log.w(TAG, "Error unregistering user present receiver", e)
        }

        // Unregister screen-on receiver
        try {
            unregisterReceiver(screenOnReceiver)
        } catch (e: Exception) {
            Log.w(TAG, "Error unregistering screen on receiver", e)
        }
    }

    private fun setupTestTranscriptionReceiver() {
        if (!BuildConfig.DEBUG) {
            Log.d(TAG, "Not setting up test transcription receiver - not a debug build")
            return
        }

        Log.d(TAG, "Setting up test transcription receiver for debug build - BuildConfig.DEBUG = ${BuildConfig.DEBUG}")

        // Create the broadcast receiver
        testTranscriptionReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                Log.d(TAG, "BroadcastReceiver.onReceive called with action: ${intent?.action}")

                if (intent?.action != "com.example.whiz.TEST_TRANSCRIPTION") {
                    Log.d(TAG, "Ignoring non-TEST_TRANSCRIPTION action: ${intent?.action}")
                    return
                }

                val text = intent.getStringExtra("text") ?: ""
                val fromVoice = intent.getBooleanExtra("fromVoice", true)
                val autoSend = intent.getBooleanExtra("autoSend", true)

                Log.d(TAG, "Test transcription received: text='$text', fromVoice=$fromVoice, autoSend=$autoSend")

                // First try to use VoiceManager (works in bubble mode)
                val voiceManager = com.example.whiz.ui.viewmodels.VoiceManager.instance

                if (voiceManager != null && fromVoice) {
                    Log.d(TAG, "Using VoiceManager to simulate voice transcription")

                    try {
                        // Use reflection to get the transcriptionCallback field
                        val transcriptionCallbackField: Field = voiceManager.javaClass.getDeclaredField("transcriptionCallback")
                        transcriptionCallbackField.isAccessible = true
                        val callback = transcriptionCallbackField.get(voiceManager) as? ((String) -> Unit)

                        if (callback != null) {
                            // Simulate transcription through VoiceManager's callback
                            CoroutineScope(Dispatchers.Main).launch {
                                Log.d(TAG, "Invoking transcription callback with: '$text'")
                                callback.invoke(text)
                                Log.d(TAG, "Test transcription processed through VoiceManager")
                            }
                            return  // Early return when successfully using VoiceManager
                        } else {
                            Log.w(TAG, "VoiceManager transcription callback is not set")
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error accessing VoiceManager transcription callback", e)
                    }
                }

                // Fallback to ChatViewModel approach (debug only, no-op in release)
                com.example.whiz.test.processTestTranscriptionFallback(
                    text, fromVoice, autoSend, ::processTestTranscription
                )
            }
        }

        // Register the receiver - use EXPORTED for testing from ADB
        val filter = IntentFilter("com.example.whiz.TEST_TRANSCRIPTION")
        Log.d(TAG, "Creating IntentFilter for action: com.example.whiz.TEST_TRANSCRIPTION")

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Log.d(TAG, "Registering receiver with RECEIVER_EXPORTED flag (API 33+)")
                // Use EXPORTED flag to allow ADB broadcasts to reach the receiver
                registerReceiver(testTranscriptionReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                Log.d(TAG, "Registering receiver without RECEIVER_EXPORTED flag (API < 33)")
                registerReceiver(testTranscriptionReceiver, filter)
            }
            Log.d(TAG, "Test transcription receiver registered successfully")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register test transcription receiver", e)
        }
    }

    private fun setupCloseAppReceiver() {
        Log.d(TAG, "Setting up close app receiver")

        closeAppReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == "com.example.whiz.CLOSE_APP") {
                    Log.d(TAG, "Close app broadcast received - calling finishAndRemoveTask()")
                    finishAndRemoveTask()
                }
            }
        }

        val filter = IntentFilter("com.example.whiz.CLOSE_APP")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(closeAppReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(closeAppReceiver, filter)
            }
            Log.d(TAG, "Close app receiver registered successfully")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register close app receiver", e)
        }
    }

    private fun processTestTranscription(
        viewModel: com.example.whiz.ui.viewmodels.ChatViewModel,
        text: String,
        fromVoice: Boolean,
        autoSend: Boolean
    ) {
        try {
            // Update the input text with the transcription
            viewModel.updateInputText(text, fromVoice = fromVoice)

            // If autoSend is true, automatically send the message
            if (autoSend && text.isNotBlank()) {
                viewModel.sendUserInput(text)
                Log.d(TAG, "Test transcription sent: '$text'")
            } else {
                Log.d(TAG, "Test transcription set to input field: '$text'")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error processing test transcription", e)
        }
    }

    private fun captureBugReportSnapshot() {
        lifecycleScope.launch {
            pendingSnapshot = bugReportSubmitter.captureSnapshot()
            showRageShakeDialog.value = true
        }
    }

    private fun submitRageShakeReport(description: String) {
        isSubmittingRageShake.value = true
        Log.i(TAG, "Submitting rage shake report")

        val snapshot = pendingSnapshot
        if (snapshot == null) {
            Log.e(TAG, "No pending snapshot available, cannot submit report")
            isSubmittingRageShake.value = false
            Toast.makeText(this, "Bug report data was lost. Please try again.", Toast.LENGTH_SHORT).show()
            return
        }

        lifecycleScope.launch {
            val result = bugReportSubmitter.submit(snapshot, description.ifBlank { null }, bugReportSource)
            isSubmittingRageShake.value = false
            if (result.isSuccess) {
                showRageShakeDialog.value = false
                pendingSnapshot = null
                Toast.makeText(this@MainActivity, "Bug report submitted. Thank you!", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@MainActivity, "Failed to submit report. Please try again.", Toast.LENGTH_SHORT).show()
            }
        }
    }

}