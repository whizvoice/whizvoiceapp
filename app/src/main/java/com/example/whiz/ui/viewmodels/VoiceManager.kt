package com.example.whiz.ui.viewmodels

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import com.example.whiz.data.preferences.UserPreferences
import com.example.whiz.permissions.PermissionManager
import com.example.whiz.services.AppLifecycleService
import com.example.whiz.services.AudioFocusManager
import com.example.whiz.services.BubbleOverlayService
import com.example.whiz.services.ListeningMode
import com.example.whiz.services.SpeechRecognitionService
import com.example.whiz.services.TTSManager
import com.example.whiz.tools.DeviceControlTools
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class VoiceManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val permissionManager: PermissionManager,
    private val speechRecognitionService: SpeechRecognitionService,
    val ttsManager: TTSManager,  // Make public for bubble access
    private val userPreferences: UserPreferences,
    private val appLifecycleService: AppLifecycleService,
    private val audioFocusManager: AudioFocusManager
) {

    private val TAG = "VoiceManager"

    companion object {
        @Volatile
        var instance: VoiceManager? = null
            private set
    }

    init {
        instance = this
    }

    // Create a coroutine scope for this singleton service
    private val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // Screen lock detection
    private val keyguardManager = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
    private val _isScreenLocked = MutableStateFlow(keyguardManager.isKeyguardLocked)
    private val isScreenLocked: StateFlow<Boolean> = _isScreenLocked.asStateFlow()

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    Log.d(TAG, "Screen turned off - stopping microphone and destroying recognizer")
                    _isScreenLocked.value = true
                    isWakeWordActiveSession = false
                    audioFocusManager.abandonDuckingFocus()
                    // Cut off a reply that is being spoken from the bubble. Unconditional rather
                    // than gated on isSpeaking, which is false for ~700ms after speak() (bug #1516).
                    if (!lockScreenAllowsVoice()) {
                        Log.d(TAG, "Screen turned off - stopping TTS")
                        ttsManager.stop()
                    }
                    // Stop and completely destroy the recognizer when screen turns off
                    if (isListening.value) {
                        stopListening()
                        // Force destroy the recognizer to ensure it's completely stopped
                        speechRecognitionService.release()
                        speechRecognitionService.initialize()
                    }

                    // Don't restart listening when screen is off - mic should stay off until screen comes back on
                }
                Intent.ACTION_SCREEN_ON -> {
                    Log.d(TAG, "Screen turned on - updating lock state")
                    // When screen turns on, it might still be locked (showing lock screen)
                    // Update the lock state and STOP listening if still locked
                    val isLocked = keyguardManager.isKeyguardLocked
                    _isScreenLocked.value = isLocked

                    if (isLocked && !isWakeWordActiveSession && !(continuousListeningEnabled && appLifecycleService.isInForeground())) {
                        Log.d(TAG, "Screen is on but still locked - destroying recognizer to prevent audio pickup")
                        if (isListening.value) {
                            stopListening()
                        }
                        // Force destroy any lingering recognizer instances
                        speechRecognitionService.release()
                        speechRecognitionService.initialize()
                    } else if (isLocked && isWakeWordActiveSession) {
                        Log.d(TAG, "Screen is on and locked but wake word session active - restarting listening")
                        coroutineScope.launch {
                            delay(300L)
                            if (shouldBeListening()) {
                                startContinuousListening()
                            }
                        }
                    } else if (isLocked && continuousListeningEnabled && appLifecycleService.isInForeground()) {
                        Log.d(TAG, "Screen is on and locked but continuous listening active in foreground - restarting listening")
                        audioFocusManager.requestDuckingFocus()
                        coroutineScope.launch {
                            delay(300L)
                            if (shouldBeListening()) {
                                startContinuousListening()
                            }
                        }
                    }
                }
                Intent.ACTION_USER_PRESENT -> {
                    Log.d(TAG, "Screen unlocked (user present)")
                    _isScreenLocked.value = false
                    isWakeWordActiveSession = false
                    // Restart listening if continuous mode was enabled
                    // Check both foreground AND bubble active - in bubble mode the app isn't in foreground
                    if (continuousListeningEnabled && (appLifecycleService.isInForeground() || BubbleOverlayService.isActive)) {
                        Log.d(TAG, "Screen unlocked - restarting continuous listening (foreground=${appLifecycleService.isInForeground()}, bubble=${BubbleOverlayService.isActive})")
                        audioFocusManager.requestDuckingFocus()
                        coroutineScope.launch {
                            delay(100L) // Small delay to ensure state is settled
                            if (shouldBeListening()) {
                                startContinuousListening()
                            }
                        }
                    }
                }
            }
        }
    }

    // Speech Recognition State
    val transcriptionState = speechRecognitionService.transcriptionState
    val isListening = speechRecognitionService.isListening
    val speechError = speechRecognitionService.errorState
    val lastSpeechActivityTimestamp: Long
        get() = speechRecognitionService.lastSpeechActivityTimestamp

    // TTS State
    private val _isTTSInitialized = MutableStateFlow(false)
    val isTTSInitialized: StateFlow<Boolean> = _isTTSInitialized.asStateFlow()
    
    // Derive speaking state directly from TTSManager (single source of truth)
    val isSpeaking: StateFlow<Boolean> = ttsManager.isSpeaking

    // Voice Response Setting
    private val _isVoiceResponseEnabled = MutableStateFlow(false)
    val isVoiceResponseEnabled: StateFlow<Boolean> = _isVoiceResponseEnabled.asStateFlow()

    // Continuous Listening State
    private val _isContinuousListeningEnabled = MutableStateFlow(false)
    val isContinuousListeningEnabled: StateFlow<Boolean> = _isContinuousListeningEnabled.asStateFlow()

    // Track continuous listening state before TTS started (to restore after TTS finishes)
    private var continuousListeningBeforeTTS: Boolean? = null

    // TTS barge-in: when user starts speaking during TTS, stop TTS
    @Volatile
    var ttsBargingIn = false
        private set
    var onBargeIn: (() -> Unit)? = null

    // Track current voice settings to know when we need to reset
    private var currentVoiceSettings: com.example.whiz.data.preferences.VoiceSettings? = null

    // Track TTS state before backgrounding so bubble service can restore it if needed
    // Package-private so BubbleOverlayService can clear it when bubble session ends
    @Volatile
    var ttsStateBeforeBackground: Boolean? = null

    // Flag indicating the current session was started by wake word detection on lock screen
    // When true, allows voice listening even when screen is locked
    @Volatile
    var isWakeWordActiveSession = false
        set(value) {
            field = value
            if (value && continuousListeningEnabled) {
                Log.d(TAG, "isWakeWordActiveSession set to true — re-evaluating continuous listening")
                coroutineScope.launch {
                    if (shouldBeListening() && !speechRecognitionService.isListening.value) {
                        startContinuousListening()
                    }
                }
            }
        }

    // True only while ToolExecutor has parked a screen-agent tool waiting for the user to unlock the
    // phone — i.e. Whiz itself surfaced the keyguard (setShowWhenLocked(false) +
    // requestDismissKeyguard) because a tool needs an unlocked screen. That call backgrounds the
    // activity, which would normally tear the mic down (MainActivity.onPause + onAppBackgrounded).
    // While this is set, those teardown paths are skipped so the user can keep talking through the
    // unlock prompt without dropping speech. Android permits mic capture behind the secure keyguard
    // in this case (verified on-device via AudioPipeRecorder AEC_LEVEL while backgrounded + locked).
    @Volatile
    var isAwaitingUnlockForTool = false
        set(value) {
            field = value
            Log.i(TAG, "isAwaitingUnlockForTool set to $value")
            if (value && continuousListeningEnabled) {
                coroutineScope.launch {
                    if (shouldBeListening() && !speechRecognitionService.isListening.value) {
                        startContinuousListening()
                    }
                }
            }
        }

    private var continuousListeningEnabled: Boolean
        get() = _isContinuousListeningEnabled.value
        set(value) {
            _isContinuousListeningEnabled.value = value
        }

    // Desync detection: heals state where UI shows continuous listening but recognizer is stopped
    private var desyncCheckJob: Job? = null
    private var consecutiveDesyncCount = 0
    private val MAX_DESYNC_RETRIES = 3
    private val DESYNC_BACKOFF_MS = 10_000L

    // Audio focus management - kept for potential future use (e.g., phone call detection)
    // Note: We no longer request/use audio focus for mic recording

    init {
        initializeTTS()
        observeVoiceSettings()
        observePermissionChanges()
        observeAppLifecycle()
        observeBubbleModeChanges()
        observeScreenLockState()

        // Register screen state receiver
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        context.registerReceiver(screenStateReceiver, filter)

        // Set up callback for SpeechRecognitionService to check if it should actually be listening
        speechRecognitionService.continuousListeningCallback = { continuousListeningEnabled }
        speechRecognitionService.shouldRestartCallback = { shouldBeListening() }

        // TTS barge-in: when confirmed speech is detected during TTS, stop TTS immediately
        // Uses onFirstPartialResultCallback (actual transcribed speech) instead of
        // onBeginningOfSpeechCallback (energy-based) to avoid false triggers from noise
        speechRecognitionService.onFirstPartialResultCallback = {
            if (isSpeaking.value) {
                Log.d(TAG, "Barge-in: confirmed speech detected during TTS — stopping TTS")
                handleBargeIn()
            }
        }

        // Set up audio focus callbacks
        setupAudioFocusCallbacks()

        // Ducking is held for the entire continuous-listening session (matches the comment at the
        // updateContinuousListeningEnabled call site). Event-driven requestDuckingFocus() calls
        // elsewhere in this class miss the cold-start / wake-word / restart-after-error paths, so
        // observe the actual recognizer state and request ducking whenever the mic is on in
        // continuous mode. Skip if already holding so we don't flap on transient listen restarts.
        coroutineScope.launch {
            speechRecognitionService.isListening.collect { listening ->
                if (listening && continuousListeningEnabled
                    && !audioFocusManager.isHoldingDuckingFocus()) {
                    Log.d(TAG, "Listening started in continuous mode — requesting ducking via state observer")
                    audioFocusManager.requestDuckingFocus()
                }
            }
        }

        // Start desync detection to heal listening state mismatches
        startDesyncHealing()
    }

    private fun setupAudioFocusCallbacks() {
        // Policy callback for ducking re-request: only re-request if we're still
        // actively in a voice session (continuous listening on, app visible, screen unlocked or wake word session)
        audioFocusManager.shouldReRequestDucking = {
            continuousListeningEnabled &&
                (appLifecycleService.isInForeground() || BubbleOverlayService.isActive) &&
                (!isScreenLocked.value || isWakeWordActiveSession)
        }
    }
    
    /** The lock-screen rule shared by the mic ([shouldBeListening]) and TTS ([shouldEnableTTS]). */
    fun lockScreenAllowsVoice(): Boolean = LockScreenVoicePolicy.voiceAllowed(
        screenLocked = isScreenLocked.value,
        wakeWordSession = isWakeWordActiveSession,
        inForeground = appLifecycleService.isInForeground(),
        awaitingUnlockForTool = isAwaitingUnlockForTool,
    )

    private fun isInTTSWithListeningMode(): Boolean {
        return BubbleOverlayService.isActive &&
               BubbleOverlayService.bubbleListeningMode == ListeningMode.TTS_WITH_LISTENING
    }

    /**
     * Returns true when full-duplex audio (mic + TTS simultaneously) is safe.
     * Full-duplex is available when:
     * 1. Headphones are connected (TTS won't feed into mic), OR
     * 2. AEC is active (API 33+ with AudioPipeRecorder)
     */
    fun isFullDuplexAvailable(): Boolean {
        return ttsManager.areHeadphonesConnected() ||
               speechRecognitionService.isAECActive()
    }

    /**
     * Determines if the speech service should actually be listening right now.
     * This is the authoritative check that considers all conditions.
     */
    private fun shouldBeListening(): Boolean {
        val isInForeground = appLifecycleService.isInForeground()
        val isBubbleActive = BubbleOverlayService.isActive
        val hasPermission = permissionManager.microphonePermissionGranted.value
        val notSpeaking = !isSpeaking.value || isFullDuplexAvailable() || isInTTSWithListeningMode()
        val screenNotLocked = !isScreenLocked.value

        // Check bubble mode - if bubble is active and mic is off, don't listen
        val bubbleMode = BubbleOverlayService.bubbleListeningMode
        val bubbleAllowsListening = !isBubbleActive ||
            (bubbleMode == ListeningMode.CONTINUOUS_LISTENING || bubbleMode == ListeningMode.TTS_WITH_LISTENING)

        // Keep listening if either in foreground OR bubble is active (with mic enabled)
        // BUT only if screen is NOT locked - mic should always stop when screen is off
        // EXCEPTION: wake word active session allows listening on lock screen
        // Note: Audio focus is NOT required here - it's cooperative, not enforced.
        // We request focus to notify other apps, but don't block listening if not granted.
        // The onFocusLostTransient callback will pause listening when another app takes focus.
        // isAwaitingUnlockForTool lets listening continue while the app is backgrounded behind the
        // keyguard during a Whiz-initiated unlock prompt (both the foreground/bubble term and the
        // lock-screen exception below would otherwise fail).
        val should = continuousListeningEnabled && (isInForeground || isBubbleActive || isAwaitingUnlockForTool) &&
                    hasPermission && notSpeaking && bubbleAllowsListening &&
                    lockScreenAllowsVoice()

        Log.d(TAG, "shouldBeListening check: continuousEnabled=$continuousListeningEnabled, " +
                "foreground=$isInForeground, bubble=$isBubbleActive, bubbleMode=$bubbleMode, " +
                "permission=$hasPermission, notSpeaking=$notSpeaking, screenNotLocked=$screenNotLocked, " +
                "isWakeWordActiveSession=$isWakeWordActiveSession, isAwaitingUnlockForTool=$isAwaitingUnlockForTool, result=$should")

        return should
    }

    private fun initializeTTS() {
        ttsManager.initialize { isInitialized ->
            _isTTSInitialized.value = isInitialized
            if (isInitialized) {
                Log.d(TAG, "TTS initialized successfully")
                setupTTSCallbacks()
                // Apply current voice settings if any
                coroutineScope.launch {
                    userPreferences.voiceSettings.collect { voiceSettings ->
                        applyVoiceSettings(voiceSettings)
                    }
                }
            } else {
                Log.e(TAG, "TTS initialization failed")
            }
        }
    }

    private fun setupTTSCallbacks() {
        ttsManager.setAudioEventCallbacks(
            onStarted = {
                Log.d(TAG, "TTS started - continuous listening state before TTS: $continuousListeningBeforeTTS")
                ttsBargingIn = false
                // No need to set _isSpeaking - TTSManager handles it
            },
            onCompleted = {
                Log.d(TAG, "TTS completed - restoring continuous listening state to: $continuousListeningBeforeTTS")
                // No need to set _isSpeaking - TTSManager handles it

                // Restore continuous listening to whatever it was before TTS started
                // This preserves the user's preference (on or off)
                val shouldRestoreContinuousListening = continuousListeningBeforeTTS ?: false
                continuousListeningBeforeTTS = null // Clear the saved state

                if (isListening.value) {
                    Log.d(TAG, "TTS completed - mic already active (full-duplex mode), no restart needed")
                } else if (isInTTSWithListeningMode()) {
                    Log.d(TAG, "TTS completed in TTS_WITH_LISTENING mode - mic was kept active")
                } else if (shouldRestoreContinuousListening) {
                    Log.d(TAG, "TTS completed - restarting continuous listening as it was enabled before TTS")
                    startContinuousListening()
                } else {
                    Log.d(TAG, "TTS completed - not restarting continuous listening as it was disabled before TTS")
                }
            },
            onError = {
                Log.e(TAG, "TTS error occurred")
                // No need to set _isSpeaking - TTSManager handles it

                // Also handle continuous listening restart on error if needed
                if (!isInTTSWithListeningMode() && continuousListeningEnabled) {
                    startContinuousListening()
                }
            },
            onStopped = { interrupted ->
                Log.d(TAG, "TTS stopped (interrupted=$interrupted, bargingIn=$ttsBargingIn)")
                if (ttsBargingIn) {
                    // Barge-in: mic is already active (full-duplex or TTS_WITH_LISTENING),
                    // don't restart continuous listening — just let user keep talking
                    Log.d(TAG, "TTS stopped by barge-in — mic already active, skipping continuous listening restart")
                    continuousListeningBeforeTTS = null
                } else {
                    // Normal stop (e.g., user tapped stop button) — restore like onCompleted
                    val shouldRestoreContinuousListening = continuousListeningBeforeTTS ?: false
                    continuousListeningBeforeTTS = null

                    if (isListening.value) {
                        Log.d(TAG, "TTS stopped - mic already active (full-duplex mode), no restart needed")
                    } else if (isInTTSWithListeningMode()) {
                        Log.d(TAG, "TTS stopped in TTS_WITH_LISTENING mode - mic was kept active")
                    } else if (shouldRestoreContinuousListening) {
                        Log.d(TAG, "TTS stopped - restarting continuous listening as it was enabled before TTS")
                        startContinuousListening()
                    } else {
                        Log.d(TAG, "TTS stopped - not restarting continuous listening as it was disabled before TTS")
                    }
                }
            }
        )
    }

    private fun observeVoiceSettings() {
        coroutineScope.launch {
            userPreferences.voiceSettings.collect { voiceSettings ->
                if (_isTTSInitialized.value) {
                    applyVoiceSettings(voiceSettings)
                }
            }
        }
    }

    private fun observePermissionChanges() {
        coroutineScope.launch {
            permissionManager.microphonePermissionGranted.collect { hasPermission ->
                if (hasPermission) {
                    onPermissionGranted()
                } else {
                    onPermissionDenied()
                }
            }
        }
    }

    private fun onPermissionGranted() {
        Log.d(TAG, "Microphone permission granted - enabling voice features")
        try {
            speechRecognitionService.initialize()
            
            // If continuous listening was enabled before permission was granted, start it now
            if (continuousListeningEnabled) {
                coroutineScope.launch {
                    delay(100L) // Small delay to ensure service is initialized
                    startContinuousListening()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing speech service after permission granted", e)
        }
    }

    private fun onPermissionDenied() {
        Log.w(TAG, "Microphone permission denied - disabling voice features")
        
        // Stop any ongoing listening
        if (isListening.value) {
            try {
                speechRecognitionService.stopListening()
            } catch (e: Exception) {
                Log.e(TAG, "Error stopping speech recognition after permission denied", e)
            }
        }
    }

    private fun applyVoiceSettings(voiceSettings: com.example.whiz.data.preferences.VoiceSettings) {
        if (!_isTTSInitialized.value) return

        try {
            // Only apply settings if they have changed
            if (currentVoiceSettings != voiceSettings) {
                Log.d(TAG, "Applying voice settings - useSystemDefaults: ${voiceSettings.useSystemDefaults}")
                
                if (!voiceSettings.useSystemDefaults) {
                    ttsManager.setSpeechRate(voiceSettings.speechRate)
                    ttsManager.setPitch(voiceSettings.pitch)
                }
                
                currentVoiceSettings = voiceSettings
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error applying voice settings", e)
        }
    }

    private fun observeAppLifecycle() {
        // Handle app background events
        coroutineScope.launch {
            appLifecycleService.appBackgroundEvent.collect {
                onAppBackgrounded()
            }
        }

        // Handle app foreground events
        coroutineScope.launch {
            appLifecycleService.appForegroundEvent.collect {
                onAppForegrounded()
            }
        }
    }
    
    private fun observeBubbleModeChanges() {
        // Listen for bubble mode changes
        coroutineScope.launch {
            BubbleOverlayService.modeChangeFlow.collect { mode ->
                Log.d(TAG, "Bubble mode changed to: $mode")

                when (mode) {
                    ListeningMode.MIC_OFF -> {
                        // Stop both listening and TTS when mic is turned off
                        Log.d(TAG, "MIC_OFF mode - stopping speech recognition and TTS")
                        audioFocusManager.abandonDuckingFocus()
                        stopListening()
                        ttsManager.stop()
                    }
                    ListeningMode.CONTINUOUS_LISTENING -> {
                        // Stop TTS when switching to listening-only mode
                        Log.d(TAG, "CONTINUOUS_LISTENING mode - stopping TTS if active")
                        if (ttsManager.isSpeaking.value) {
                            Log.d(TAG, "Stopping TTS as bubble switched to listening-only mode")
                            ttsManager.stop()
                        }

                        // Resume ducking when switching back to a listening mode
                        if (continuousListeningEnabled) {
                            audioFocusManager.requestDuckingFocus()
                        }

                        // Re-evaluate if we should be listening
                        Log.d(TAG, "Mode allows listening, checking if should restart")
                        if (continuousListeningEnabled && !isSpeaking.value && shouldBeListening()) {
                            Log.d(TAG, "Restarting speech recognition for mode: CONTINUOUS_LISTENING")
                            // Force restart the continuous listening
                            coroutineScope.launch {
                                delay(100) // Small delay to ensure state is settled
                                if (shouldBeListening() && !speechRecognitionService.isListening.value) {
                                    Log.d(TAG, "Force restarting continuous listening after mode change")
                                    startContinuousListening()
                                }
                            }
                        }
                    }
                    ListeningMode.TTS_WITH_LISTENING -> {
                        // Re-evaluate if we should be listening
                        Log.d(TAG, "TTS_WITH_LISTENING mode - keeping TTS enabled")
                        // Resume ducking when switching back to a listening mode
                        if (continuousListeningEnabled) {
                            audioFocusManager.requestDuckingFocus()
                        }
                        if (continuousListeningEnabled && !isSpeaking.value && shouldBeListening()) {
                            Log.d(TAG, "Restarting speech recognition for mode: TTS_WITH_LISTENING")
                            // Force restart the continuous listening
                            coroutineScope.launch {
                                delay(100) // Small delay to ensure state is settled
                                if (shouldBeListening() && !speechRecognitionService.isListening.value) {
                                    Log.d(TAG, "Force restarting continuous listening after mode change")
                                    startContinuousListening()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun observeScreenLockState() {
        // Listen for screen lock state changes
        coroutineScope.launch {
            isScreenLocked.collect { locked ->
                Log.d(TAG, "Screen lock state changed: locked=$locked")
                if (locked && isListening.value) {
                    Log.d(TAG, "Screen locked - stopping microphone")
                    stopListening()
                }
            }
        }
    }
    
    private fun startDesyncHealing() {
        // Monitor app foreground events - check after returning to foreground
        coroutineScope.launch {
            appLifecycleService.appForegroundEvent.collect {
                delay(500L)
                performDesyncCheck("APP_FOREGROUNDED")
            }
        }

        // Monitor isListening flipping to false while continuous listening is enabled
        coroutineScope.launch {
            speechRecognitionService.isListening.collect { listening ->
                if (!listening && continuousListeningEnabled) {
                    // Give normal restart logic time to complete before checking
                    delay(2000L)
                    performDesyncCheck("LISTENING_STOPPED")
                }
            }
        }

        // Monitor TTS stopping while continuous listening is enabled
        coroutineScope.launch {
            ttsManager.isSpeaking.collect { speaking ->
                if (!speaking && continuousListeningEnabled) {
                    delay(1000L)
                    performDesyncCheck("TTS_STOPPED")
                }
            }
        }
    }

    private fun performDesyncCheck(reason: String) {
        // Media-duck safety reconcile: if we're no longer in a listening posture (session off,
        // backgrounded without a bubble, or screen-locked), make sure ducking — and with it the
        // STREAM_MUSIC partial-duck — is released, even on paths the explicit abandon sites miss.
        // Reuses the ducking re-request policy, so it does NOT flap on TTS and keeps the duck while a
        // bubble owns the session. abandonDuckingFocus() is idempotent, so this is cheap/safe.
        if (audioFocusManager.shouldReRequestDucking?.invoke() != true) {
            audioFocusManager.abandonDuckingFocus()
        }

        val shouldListen = shouldBeListening()
        val actuallyListening = speechRecognitionService.isListening.value

        if (shouldListen && !actuallyListening) {
            consecutiveDesyncCount++
            Log.w(TAG, "DESYNC_CHECK ($reason): shouldBeListening=true but isListening=false " +
                    "(attempt $consecutiveDesyncCount/$MAX_DESYNC_RETRIES)")

            if (consecutiveDesyncCount <= MAX_DESYNC_RETRIES) {
                Log.d(TAG, "DESYNC_HEALED ($reason): Restarting continuous listening")
                startContinuousListening()
            } else {
                Log.w(TAG, "DESYNC_CHECK ($reason): Max retries reached, backing off for ${DESYNC_BACKOFF_MS}ms")
                // Recognizer is terminally stuck (mic dead but session still enabled): release ducking
                // and restore STREAM_MUSIC — there is no live mic to protect, so don't leave the user's
                // media volume lowered. If the recognizer recovers on a later retry it re-ducks.
                audioFocusManager.abandonDuckingFocus()
                desyncCheckJob?.cancel()
                desyncCheckJob = coroutineScope.launch {
                    delay(DESYNC_BACKOFF_MS)
                    consecutiveDesyncCount = 0
                    Log.d(TAG, "DESYNC_CHECK: Backoff complete, retries reset")
                    performDesyncCheck("BACKOFF_RETRY")
                }
            }
        } else if (shouldListen && actuallyListening) {
            // State is correct - reset counter
            if (consecutiveDesyncCount > 0) {
                Log.d(TAG, "DESYNC_CHECK ($reason): State is now correct, resetting counter")
                consecutiveDesyncCount = 0
            }
        }
    }

    private fun onAppBackgrounded() {
        Log.d(TAG, "onAppBackgrounded called. continuousListeningEnabled=$continuousListeningEnabled")

        // Note: TTS state is saved by ChatViewModel before disabling
        // Check if bubble overlay is running OR about to start - if so, don't stop listening
        // isPendingStart handles the race condition where onAppBackgrounded fires before
        // bubble's onCreate sets isActive (since startService is asynchronous)
        if (BubbleOverlayService.isActive || BubbleOverlayService.isPendingStart) {
            Log.d(TAG, "Bubble overlay is active or pending - keeping voice recognition running (isActive=${BubbleOverlayService.isActive}, isPendingStart=${BubbleOverlayService.isPendingStart})")
            // Important: Don't stop listening and don't change continuousListeningEnabled
            return
        }

        // A screen-agent tool is parked waiting for the user to unlock, and Whiz surfaced the
        // keyguard itself (which backgrounds us). Keep the mic running so the user can keep talking
        // through the unlock prompt without dropping speech. See isAwaitingUnlockForTool.
        if (isAwaitingUnlockForTool) {
            Log.i(TAG, "Awaiting unlock for parked tool - keeping voice recognition running")
            return
        }

        // No bubble — stop ducking along with stopping the mic
        audioFocusManager.abandonDuckingFocus()

        // Stop listening but preserve the setting
        if (isListening.value) {
            Log.d(TAG, "Stopping speech recognition due to app backgrounded (preserving continuous listening setting)")
            try {
                // Stop listening but DON'T change continuousListeningEnabled
                // This way when the app returns to foreground, continuous listening will resume
                speechRecognitionService.stopListening()
            } catch (e: Exception) {
                Log.e(TAG, "Error stopping speech recognition on background", e)
            }
        }
    }
    
    private fun onAppForegrounded() {
        // Refresh screen lock state - if the app is in foreground, the screen should be unlocked
        // This fixes a race condition where long-pressing the power button triggers both
        // the assistant launch and a screen-off event, leaving _isScreenLocked stuck as true
        val actuallyLocked = keyguardManager.isKeyguardLocked
        if (_isScreenLocked.value != actuallyLocked) {
            Log.d(TAG, "onAppForegrounded: Correcting stale lock state from ${_isScreenLocked.value} to $actuallyLocked")
            _isScreenLocked.value = actuallyLocked
        }

        // Restore any partial transcription buffered before a focus-stealing intent
        // (e.g., setAlarm fires a Clock intent that briefly kills the recognizer)
        val bufferedText = DeviceControlTools.bufferedPartial
        val bufferedAge = System.currentTimeMillis() - DeviceControlTools.bufferedPartialTimestamp
        if (bufferedText.isNotBlank() && bufferedAge < 10_000L) {
            Log.i(TAG, "onAppForegrounded: Restoring buffered partial '$bufferedText' (age=${bufferedAge}ms)")
            speechRecognitionService.injectSavedPartial(bufferedText)
            DeviceControlTools.bufferedPartial = ""
            DeviceControlTools.bufferedPartialTimestamp = 0L
        } else if (bufferedText.isNotBlank()) {
            Log.d(TAG, "onAppForegrounded: Discarding stale buffered partial '$bufferedText' (age=${bufferedAge}ms)")
            DeviceControlTools.bufferedPartial = ""
            DeviceControlTools.bufferedPartialTimestamp = 0L
        }

        // Note: We don't automatically restart continuous listening here
        // It should be restarted by ChatScreen when appropriate
        // This prevents unwanted mic activation when returning to non-chat screens
    }

    fun speak(text: String) {
        if (_isTTSInitialized.value && text.isNotBlank()) {
            // Remember continuous listening state before TTS starts so we can restore it later
            continuousListeningBeforeTTS = continuousListeningEnabled
            Log.d(TAG, "speak: Saved continuous listening state before TTS: $continuousListeningBeforeTTS")

            // Stop any ongoing speech recognition before speaking
            // Keep mic active when full-duplex is available (AEC handles echo) or in TTS_WITH_LISTENING mode
            if (isListening.value && !isFullDuplexAvailable() && !isInTTSWithListeningMode()) {
                speechRecognitionService.stopListening()
            }

            ttsManager.speak(text)
        }
    }

    fun stopSpeaking() {
        ttsManager.stop()
        // No need to set _isSpeaking - TTSManager handles it
    }

    private fun handleBargeIn() {
        ttsBargingIn = true
        ttsManager.stop()
        onBargeIn?.invoke()
    }

    fun testVoiceSettings(settings: com.example.whiz.data.preferences.VoiceSettings) {
        if (_isTTSInitialized.value) {
            ttsManager.testVoiceSettings(settings)
        }
    }

    fun setVoiceResponseEnabled(enabled: Boolean) {
        _isVoiceResponseEnabled.value = enabled
        Log.d(TAG, "Voice response enabled: $enabled")
    }
    
    /**
     * Check if TTS should be enabled based on bubble mode
     */
    fun shouldEnableTTS(): Boolean {
        val bubbleActive = BubbleOverlayService.isActive
        val bubbleMode = BubbleOverlayService.bubbleListeningMode
        val voiceEnabled = _isVoiceResponseEnabled.value

        Log.d(TAG, "shouldEnableTTS: bubbleActive=$bubbleActive, bubbleMode=$bubbleMode, voiceEnabled=$voiceEnabled")

        // The mic stops when the screen locks; so does the voice. Without this a reply that
        // arrives after the user locked the phone is spoken from the bubble into a dark screen.
        if (!lockScreenAllowsVoice()) {
            Log.d(TAG, "shouldEnableTTS: Returning false - screen is locked")
            return false
        }

        // If bubble is active, use bubble mode to determine TTS state
        if (bubbleActive) {
            if (bubbleMode == ListeningMode.TTS_WITH_LISTENING) {
                Log.d(TAG, "shouldEnableTTS: Returning true due to bubble TTS_WITH_LISTENING mode")
                return true
            } else {
                // CONTINUOUS_LISTENING or MIC_OFF modes should have TTS off
                Log.d(TAG, "shouldEnableTTS: Returning false due to bubble mode $bubbleMode (not TTS mode)")
                return false
            }
        }

        // Bubble not active, use the normal voice response setting
        Log.d(TAG, "shouldEnableTTS: Returning $voiceEnabled from voice response setting (bubble not active)")
        return voiceEnabled
    }

    fun startListening(callback: (String) -> Unit) {
        speechRecognitionService.startListening(callback)
    }

    fun stopListening() {
        speechRecognitionService.stopListening()
    }

    /**
     * One emission of a finalised voice transcription. Carries a monotonic [seq] so consumers
     * can dedupe across ViewModel recreation: a newly-subscribed collector that gets a replayed
     * emission can compare [seq] to [lastProcessedTranscriptionSeq] and skip if it's already
     * been handled.
     */
    data class TranscriptionEmission(val text: String, val seq: Long)

    private val transcriptionSeqCounter = AtomicLong(0L)

    /**
     * The sequence number of the last transcription a consumer actually processed (sent as a
     * message). Lives on this singleton so it survives Activity / ChatViewModel recreation —
     * a freshly-created ChatViewModel that immediately receives the replayed last emission can
     * compare against this and skip if it's already been handled.
     */
    @Volatile
    var lastProcessedTranscriptionSeq: Long = -1L

    // Transcription flow for continuous listening - consumers can collect from this.
    // replay = 1 + DROP_OLDEST: newly-subscribed collectors immediately receive the most recent
    // emission, fixing the supersession race where a ChatViewModel created mid-utterance would
    // otherwise miss the final transcription. Dedup on the consumer side via the seq counter.
    private val _transcriptionFlow = MutableSharedFlow<TranscriptionEmission>(
        replay = 1,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val transcriptionFlow: SharedFlow<TranscriptionEmission> = _transcriptionFlow.asSharedFlow()

    // Transcription callback for continuous listening (set by consumers like ChatViewModel)
    // TODO: This can be deprecated once all consumers move to using transcriptionFlow
    private var transcriptionCallback: ((String) -> Unit)? = null
    
    fun startContinuousListening() {
        Log.d(TAG, "[DEBUG] startContinuousListening() called, continuousListeningEnabled=$continuousListeningEnabled")
        if (!continuousListeningEnabled) {
            Log.d(TAG, "startContinuousListening called but continuous listening is disabled")
            return
        }

        // Check if we should actually be listening (includes screen lock check)
        if (!shouldBeListening()) {
            Log.d(TAG, "startContinuousListening called but shouldBeListening() returned false - not starting")
            return
        }

        Log.d(TAG, "[DEBUG] About to call startListening()")
        startListening { finalText ->
            Log.d(TAG, "startContinuousListening: got transcription. continuousListeningEnabled=$continuousListeningEnabled, text='$finalText'")

            // Call the transcription callback if set (for chat integration)
            if (finalText.isNotBlank()) {
                // Emit to flow for all consumers (ChatScreen, BubbleOverlayService, etc.)
                val emission = TranscriptionEmission(
                    text = finalText,
                    seq = transcriptionSeqCounter.incrementAndGet()
                )
                coroutineScope.launch {
                    _transcriptionFlow.emit(emission)
                }

                // Also call legacy callback if set (for backward compatibility)
                transcriptionCallback?.invoke(finalText)

                // Note: Auto-restart is handled by SpeechRecognitionService.onEndOfSpeech
                // Removing redundant restart logic here to avoid duplicate startListening calls
            }
        }
    }

    /**
     * Promote an arbitrary string into the real final-transcription pipeline, exactly as if the
     * speech recognizer had returned it via onResults: emits on [transcriptionFlow] (which
     * ChatViewModel collects to actually SEND) with a fresh seq, and invokes the legacy callback.
     *
     * Used by BubbleOverlayService's stuck-partial watchdog. When a partial is displayed but the
     * recognizer never produces a final (common for short confirmations like "yes"/"no"), the
     * watchdog needs that text to be SENT, not just shown. Routing it here makes it indistinguishable
     * from a normal final, so the SpeechRecognitionService dedup (BubbleOverlayService.lastAutoSentText)
     * correctly suppresses any late real final instead of double-sending.
     */
    fun emitFinalTranscription(text: String) {
        if (text.isBlank()) return
        val emission = TranscriptionEmission(
            text = text,
            seq = transcriptionSeqCounter.incrementAndGet()
        )
        coroutineScope.launch {
            _transcriptionFlow.emit(emission)
        }
        transcriptionCallback?.invoke(text)
    }

    fun toggleContinuousListening() {
        val newState = !continuousListeningEnabled
        Log.d(TAG, "Continuous listening toggled to: $newState")
        updateContinuousListeningEnabled(newState)
    }

    fun updateContinuousListeningEnabled(enabled: Boolean) {
        Log.d(TAG, "[DEBUG] updateContinuousListeningEnabled called with: $enabled (was: $continuousListeningEnabled)")
        continuousListeningEnabled = enabled
        consecutiveDesyncCount = 0
        Log.d(TAG, "updateContinuousListeningEnabled: $enabled")

        if (enabled) {
            // Duck other apps' audio for the entire continuous listening session
            // (persists during TTS too, so assistant voice is easier to hear)
            audioFocusManager.requestDuckingFocus()
            Log.d(TAG, "[DEBUG] Calling startContinuousListening()")
            startContinuousListening()
            Log.d(TAG, "[DEBUG] startContinuousListening() returned")
        } else {
            // Stop listening and release ducking focus
            stopListening()
            audioFocusManager.abandonDuckingFocus()
        }
    }
    
    fun setTranscriptionCallback(callback: (String) -> Unit) {
        transcriptionCallback = callback
    }

    // Helper method to determine if mic button should be shown during TTS
    fun shouldShowMicButtonDuringTTS(): Boolean {
        return ttsManager.shouldShowMicButtonDuringTTS()
    }

    // Handle mic button click during TTS - start listening alongside TTS (full-duplex) or interrupt TTS
    fun handleMicClickDuringTTS() {
        if (ttsManager.isSpeaking.value) {
            if (isFullDuplexAvailable()) {
                // Full-duplex: start listening alongside TTS without stopping it
                Log.d(TAG, "handleMicClickDuringTTS: Full-duplex available - starting listening alongside TTS")
                updateContinuousListeningEnabled(true)
            } else {
                // No full-duplex: stop TTS first, then listen (original behavior)
                Log.d(TAG, "handleMicClickDuringTTS: No full-duplex - stopping TTS then enabling listening")
                stopSpeaking()
                coroutineScope.launch {
                    ttsManager.isSpeaking.first { !it }
                    Log.d(TAG, "handleMicClickDuringTTS: TTS stopped, enabling continuous listening for conversation")
                    updateContinuousListeningEnabled(true)
                }
            }
        }
    }

    // Cleanup method - typically called when the app is destroyed
    // As a Singleton, this will rarely be called in practice
    fun cleanup() {
        Log.d(TAG, "Cleaning up VoiceManager resources")
        desyncCheckJob?.cancel()
        try {
            context.unregisterReceiver(screenStateReceiver)
        } catch (e: Exception) {
            Log.w(TAG, "Error unregistering screen state receiver", e)
        }
        audioFocusManager.abandonDuckingFocus()
        coroutineScope.cancel()
        ttsManager.shutdown()
        speechRecognitionService.release()
    }
} 