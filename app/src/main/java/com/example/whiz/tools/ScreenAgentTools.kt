package com.example.whiz.tools

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.AudioManager
import android.net.Uri
import android.util.Base64
import android.view.KeyEvent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.provider.Telephony
import android.util.DisplayMetrics
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.example.whiz.BuildConfig
import com.example.whiz.MainActivity
import com.example.whiz.accessibility.AccessibilityChecker
import com.example.whiz.accessibility.WhizAccessibilityService
import com.example.whiz.data.api.ApiService
import com.example.whiz.services.BubbleOverlayService
import com.example.whiz.services.MessageDraftOverlayService
import com.example.whiz.util.EmulatorDetection
import com.example.whiz.util.LogcatCapture
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Screen Agent Tools - Consolidated tools for screen interaction via Accessibility Service
 * Combines app launching and app-specific interactions (like WhatsApp chat selection)
 */
@Singleton
class ScreenAgentTools @Inject constructor(
    @ApplicationContext private val context: Context,
    private val apiService: ApiService,
    private val accessibilityChecker: AccessibilityChecker,
    private val audioFocusManager: com.example.whiz.services.AudioFocusManager
) {
    private val TAG = "ScreenAgentTools"

    /**
     * Error message for a WhizAccessibilityService.getInstance() == null failure.
     * Distinguishes the "enabled in Settings but not bound by the OS" zombie state (recovery
     * is toggling the service off and on, not enabling it) from genuinely disabled, and raises
     * the in-app reconnect dialog for the zombie case so the user gets actionable instructions.
     */
    private fun accessibilityUnavailableMessage(): String {
        return if (accessibilityChecker.isServiceEnabled()) {
            WhizAccessibilityService.reportReconnectNeeded()
            "Accessibility service disconnected: it is enabled in Settings but the system has not started it. " +
                "The user has been shown instructions to fix this by toggling the Whiz accessibility service off and back on in Accessibility settings."
        } else {
            "Accessibility service not enabled. Please enable it in settings."
        }
    }

    // Recent actions tracking for UI dump context (max 5 actions)
    private val recentActions = mutableListOf<String>()
    private val maxRecentActions = 5

    companion object {
        const val GOOGLE_MAPS_PACKAGE = "com.google.android.apps.maps"
        const val YT_MUSIC_PACKAGE = "com.google.android.apps.youtube.music"

        /** agent_scroll: how often to re-read the screen while waiting for a swipe to settle. */
        private const val SCROLL_SETTLE_POLL_MS = 100L
        /** agent_scroll: longest wait for one swipe to settle. */
        private const val SCROLL_SETTLE_MAX_MS = 1_500L
        /** agent_scroll: time budget when called outside a tool request (no ToolDeadline). */
        private const val SCROLL_FALLBACK_BUDGET_MS = 22_000L
        /** agent_scroll: slack kept for building and sending the result when deciding on another swipe. */
        private const val SCROLL_RESULT_MARGIN_MS = 500L

        /** Time for the YT Music player to animate closed after Skip ad / Close ad panel / Minimize. */
        private const val PLAYER_DISMISS_SETTLE_MS = 600L

        /** Google Messages search box; present while on the search screen, gone once a conversation opens. */
        private const val SMS_SEARCH_BOX_ID = "com.google.android.apps.messaging:id/zero_state_search_box_auto_complete"

        /** YT Music search page: the filter chips (Songs, Videos, ...) and the results spinner. */
        private const val YTM_CHIP_TEXT_ID = "com.google.android.apps.youtube.music:id/chip_cloud_chip_text"
        private const val YTM_LOAD_PROGRESS_ID = "com.google.android.apps.youtube.music:id/load_progress"

        /**
         * The Maps "unknown screen state" recovery presses the system Back button. That is
         * only safe while Google Maps owns the foreground window; once Back has left Maps,
         * another press lands on whatever is in front, including Whiz itself (bug #1558).
         * A null package (no readable window) is treated as unsafe.
         */
        internal fun mapsRecoveryMayPressBack(foregroundPackage: CharSequence?): Boolean =
            foregroundPackage?.toString() == GOOGLE_MAPS_PACKAGE

        /**
         * Google Messages' first-run "Welcome! Continue as <name>" Google-account sheet: Whiz
         * may answer it only when the device offers exactly one account. With several, which
         * one Messages should use is the user's decision, and the tool fails instead.
         */
        internal fun mayContinueAsSoleAccount(accountEmails: List<String>): Boolean =
            accountEmails.map { it.trim().lowercase() }.distinct().size == 1

        private const val MESSAGES_PACKAGE = "com.google.android.apps.messaging"
        private const val MESSAGES_EXPRESS_SIGN_IN_LAYOUT_ID = "$MESSAGES_PACKAGE:id/express_sign_in_layout"
        private const val MESSAGES_SELECTED_ACCOUNT_ID = "$MESSAGES_PACKAGE:id/selected_account"
        private const val MESSAGES_ACCOUNT_EMAIL_ID = "$MESSAGES_PACKAGE:id/og_secondary_account_information"
        private const val MESSAGES_CONTINUE_AS_BUTTON_ID = "$MESSAGES_PACKAGE:id/continue_as_button"
        private const val MESSAGES_ACCOUNT_CHOICE_ERROR =
            "Messages is asking which Google account to use. Please open Messages, choose an account, and try again."

        /**
         * Single source of truth mapping a normalized (lowercased, trimmed) app name to a
         * package name. Shared by launchApp, resolvePackageName and closeOtherApp so the
         * mappings can't drift apart.
         *
         * Includes natural-language "google X" aliases the model is trained to emit
         * (e.g. "google maps") even though the device launcher label is just "Maps".
         * calculateMatchScore is the generic fallback; these are the deterministic backstop.
         */
        internal val APP_NAME_TO_PACKAGE: Map<String, String> = mapOf(
            "chrome" to "com.android.chrome",
            "google chrome" to "com.android.chrome",
            "gmail" to "com.google.android.gm",
            "youtube" to "com.google.android.youtube",
            "youtube music" to "com.google.android.apps.youtube.music",
            "maps" to "com.google.android.apps.maps",
            "google maps" to "com.google.android.apps.maps",
            "play store" to "com.android.vending",
            "google play store" to "com.android.vending",
            "camera" to "com.android.camera2",
            "photos" to "com.google.android.apps.photos",
            "google photos" to "com.google.android.apps.photos",
            "calendar" to "com.google.android.calendar",
            "google calendar" to "com.google.android.calendar",
            "calculator" to "com.google.android.calculator2",
            "clock" to "com.google.android.deskclock",
            "messages" to "com.google.android.apps.messaging",
            "google messages" to "com.google.android.apps.messaging",
            "whatsapp" to "com.whatsapp",
            "instagram" to "com.instagram.android",
            "facebook" to "com.facebook.katana",
            "twitter" to "com.twitter.android",
            "x" to "com.twitter.android",
            "spotify" to "com.spotify.music",
            "netflix" to "com.netflix.mediaclient",
            "settings" to "com.android.settings",
            "asana" to "com.asana.app",
            "a sauna" to "com.asana.app"
        )

        /**
         * Score how well a user-provided [searchTerm] (already normalized) matches an
         * installed app's [appLabel] / [packageName]. Pure function: 0.0 = no match,
         * 1.0 = exact. Callers treat >= 0.5 as a usable match.
         */
        internal fun calculateMatchScore(searchTerm: String, appLabel: String, packageName: String): Float {
            val normalizedLabel = appLabel.lowercase()
            val normalizedPackage = packageName.lowercase()

            // Exact match
            if (normalizedLabel == searchTerm) return 1.0f

            // Label starts with search term
            if (normalizedLabel.startsWith(searchTerm)) return 0.9f

            // Label contains search term as a word
            if (normalizedLabel.split(" ").contains(searchTerm)) return 0.8f

            // Label contains search term
            if (normalizedLabel.contains(searchTerm)) return 0.7f

            // Search term is more specific than the label (e.g. "google maps" -> label
            // "Maps"): match when the label equals the last (head) word of the search
            // term. Restricted to the head word so a leading qualifier like "google" in
            // "google maps" can't match a separate app whose label is just "Google".
            val searchWords = searchTerm.split(" ")
            if (searchWords.size > 1 && normalizedLabel == searchWords.last()) return 0.8f

            // Package name contains search term (less priority)
            if (normalizedPackage.contains(searchTerm)) return 0.5f

            // Check for partial word matches (e.g., "cal" for "calculator")
            if (searchTerm.length >= 3) {
                for (word in normalizedLabel.split(" ")) {
                    if (word.startsWith(searchTerm)) return 0.6f
                }
            }

            // Word overlap (e.g. "google keep" -> label "Keep Notes"). Brand words are
            // dropped from the query first so "google" can't pull in the "Google" app.
            // Only a full overlap that includes the label's head word is strong enough
            // to launch; any other overlap scores low so it can still be surfaced as a
            // candidate without launching the wrong app (e.g. "google notes" vs
            // "Keep Notes" / "Samsung Notes").
            val labelWords = normalizedLabel.split(" ").filter { it.isNotBlank() }
            val queryWords = searchWords.filter { it.isNotBlank() }
            val contentWords = queryWords.filter { it !in BRAND_WORDS }.ifEmpty { queryWords }
            val overlap = contentWords.count { it in labelWords }
            if (overlap > 0 && labelWords.isNotEmpty()) {
                val fullOverlap = overlap == contentWords.size
                val hitsHeadWord = labelWords.first() in contentWords
                if (fullOverlap && hitsHeadWord) return 0.75f
                return 0.3f * overlap / contentWords.size
            }

            return 0.0f
        }

        /** Leading qualifiers the model emits that rarely appear in launcher labels. */
        private val BRAND_WORDS = setOf("google", "microsoft", "samsung", "android")

        /**
         * Rank installed apps (label, package) by [calculateMatchScore] against a normalized
         * [searchTerm], best first, dropping zero-score entries. Used to suggest candidates
         * when no app clears the launch threshold.
         */
        internal fun rankCandidates(
            searchTerm: String,
            installed: List<Pair<String, String>>,
            limit: Int = 3
        ): List<String> = installed
            .map { (label, pkg) -> label to calculateMatchScore(searchTerm, label, pkg) }
            .filter { it.second > 0f }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
    }

    /**
     * Track an action for UI dump context.
     * Call this when performing significant screen agent actions.
     */
    fun trackAction(action: String) {
        synchronized(recentActions) {
            recentActions.add(action)
            while (recentActions.size > maxRecentActions) {
                recentActions.removeAt(0)
            }
        }
    }

    /**
     * Clear recent actions (call on successful operation completion).
     */
    fun clearRecentActions() {
        synchronized(recentActions) {
            recentActions.clear()
        }
    }

    /**
     * Get a copy of recent actions for UI dump.
     */
    private fun getRecentActionsCopy(): List<String> {
        synchronized(recentActions) {
            return recentActions.toList()
        }
    }
    
    // Result data classes
    data class LaunchResult(
        val success: Boolean,
        val appName: String,
        val packageName: String? = null,
        val error: String? = null,
        val overlayStarted: Boolean = false,
        val overlayPermissionRequired: Boolean = false,
        /** Closest installed app labels when [success] is false and nothing matched. */
        val candidates: List<String> = emptyList()
    )
    
    data class WhatsAppResult(
        val success: Boolean,
        val action: String,
        val chatName: String? = null,
        val error: String? = null,
        // The chat's label as WhatsApp shows it in the conversation header once selected
        // (e.g. the saved contact name when the request was a phone number).
        val chatNameOnScreen: String? = null
    )

    data class SMSResult(
        val success: Boolean,
        val action: String,
        val contactName: String? = null,
        val error: String? = null,
        // The conversation's label as Messages shows it in the header once selected.
        val chatNameOnScreen: String? = null
    )

    data class DraftResult(
        val success: Boolean,
        val message: String? = null,
        val error: String? = null,
        val overlayShown: Boolean = false,
        // Text actually rendered in the overlay (read back from the view), or null
        // if the overlay never became visible.
        val displayedText: String? = null,
        // The chat as the caller asked for it (name or number) and as the app labels it on screen,
        // plus whether this call had to navigate to it (false when already in the right chat).
        val chatRequested: String? = null,
        val chatNameOnScreen: String? = null,
        val chatNavigated: Boolean = false,
        // The app the draft was made in, and for generic drafts the chat title read off its top
        // bar (null when none could be read). Set only when the overlay became visible.
        val draftedInPackage: String? = null,
        val draftedInLabel: String? = null,
        val chatTitle: String? = null,
    )

    data class SendResult(
        val success: Boolean,
        val sent: Boolean = false,
        val error: String? = null,
        // Generic send with a draft record: true when the chat on screen matched the drafted one,
        // false when no title had been captured to compare. Null when there was no record.
        val chatVerified: Boolean? = null,
    )

    /**
     * Configuration for [draftMessageCore]. App-specific lookups (input finder,
     * input-bar container top) are supplied as lambdas; the core handles the
     * shared pipeline (keyboard open, bounds compute, adaptive sizing, show overlay).
     */
    data class DraftCoreInput(
        val targetPackage: String,
        val findInput: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?,
        val findContainerTop: ((AccessibilityNodeInfo) -> Int?)? = null,
        val message: String,
        val previousText: String? = null,
        val onInputNotFound: ((AccessibilityNodeInfo) -> Unit)? = null,
        // Reads the title of the chat on screen, for the draft record. Only the generic flow
        // supplies it.
        val readChatTitle: ((AccessibilityNodeInfo) -> String?)? = null,
    )

    /**
     * Configuration for [sendDraftedMessageCore]. App-specific lookups (input
     * finder, send-button finder) are supplied as lambdas; the core handles
     * the shared pipeline (clear + set text, click send, dismiss overlay).
     */
    data class SendCoreInput(
        val targetPackage: String,
        val findInput: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?,
        val findSendButton: (root: AccessibilityNodeInfo, input: AccessibilityNodeInfo) -> AccessibilityNodeInfo?,
        val message: String,
        val onInputNotFound: ((AccessibilityNodeInfo) -> Unit)? = null,
        val onSendButtonNotFound: ((AccessibilityNodeInfo) -> Unit)? = null,
    )

    data class MusicActionResult(
        val success: Boolean,
        val action: String,
        val query: String? = null,
        val error: String? = null,
        val nowPlaying: String? = null,
        val nowPlayingArtist: String? = null
    )

    data class MapsActionResult(
        val success: Boolean,
        val action: String,
        val location: String? = null,
        val mode: String? = null,
        val error: String? = null,
        // True/false only for the directions flow, where we verify turn-by-turn navigation actually
        // started after tapping Start (bug 1410). Null for all other actions that don't apply.
        val navStarted: Boolean? = null
    )

    data class CallButtonResult(
        val success: Boolean,
        val dialedNumber: String? = null,
        val error: String? = null,
        val speakerphoneEnabled: Boolean = false
    )

    data class HealthDataResult(
        val success: Boolean,
        val action: String? = null,
        val dataType: String? = null,
        val value: Double? = null,
        val date: String? = null,
        val source: String? = null,
        val error: String? = null,
    )

    data class CloseOtherAppResult(
        val success: Boolean,
        val appName: String,
        val error: String? = null
    )

    data class GetUiResult(
        val success: Boolean,
        val dump: String,
        val nodeCount: Int,
        val error: String? = null
    )

    data class PeekResult(
        val success: Boolean,
        val dump: String,
        val nodeCount: Int,
        val peekedPackage: String? = null,
        val restoredPackage: String? = null,
        val error: String? = null
    )

    data class ClickResult(
        val success: Boolean,
        val elementId: Int? = null,
        val matchedText: String? = null,
        val error: String? = null
    )

    data class ScrollResult(
        val success: Boolean,
        /** Whether the last swipe changed the screen; false means the end was reached, null that no swipe was made. */
        val moved: Boolean? = null,
        /** How many swipes were performed. */
        val scrolls: Int = 0,
        /** Whether untilText showed up; null when untilText was not given. */
        val found: Boolean? = null,
        /** Text or content description of the node that matched untilText. */
        val matchedText: String? = null,
        val dump: String = "",
        val nodeCount: Int = 0,
        val error: String? = null
    )

    data class InsertTextResult(
        val success: Boolean,
        val elementId: Int? = null,
        val textSet: String? = null,
        val submitted: Boolean? = null,
        val error: String? = null
    )

    data class PressBackResult(
        val success: Boolean,
        val error: String? = null
    )

    data class NodeSignature(
        val text: String?,
        val contentDescription: String?,
        val className: String?,
        val resourceId: String?,
        val bounds: Rect
    )

    // Cache of element_id -> signature from the most recent getUi() call.
    // Overwritten on every call; re-walked at click/insertText time to re-resolve
    // the live AccessibilityNodeInfo (refs go stale across calls — see plan doc).
    @Volatile
    private var lastUiSnapshot: Map<Int, NodeSignature> = emptyMap()

    // ========== Phone Call Functions ==========

    /**
     * Press the call button in the Google Dialer app via accessibility service.
     * Verifies the dialer is in the foreground and optionally checks the displayed number.
     */
    suspend fun pressCallButton(expectedNumber: String?, speakerphone: Boolean = true): CallButtonResult {
        Log.i(TAG, "pressCallButton called, expectedNumber=$expectedNumber, speakerphone=$speakerphone")

        val accessibilityService = WhizAccessibilityService.getInstance()
            ?: return CallButtonResult(
                success = false,
                error = accessibilityUnavailableMessage()
            )

        val rootNode = accessibilityService.getCurrentRootNode()
            ?: return CallButtonResult(
                success = false,
                error = "Could not get current screen. Is the dialer open?"
            )

        val displayedNumber: String?
        try {
            // Verify the dialer app is in the foreground
            val currentPackage = rootNode.packageName?.toString() ?: ""
            if (currentPackage != "com.google.android.dialer") {
                return CallButtonResult(
                    success = false,
                    error = "Dialer is not in the foreground. Current app: $currentPackage"
                )
            }

            // Read the displayed number from the dialer
            val digitsNodes = rootNode.findAccessibilityNodeInfosByViewId(
                "com.google.android.dialer:id/digits"
            )
            displayedNumber = digitsNodes?.firstOrNull()?.text?.toString()
            Log.i(TAG, "Displayed number in dialer: $displayedNumber")

            // If expectedNumber is provided, verify it matches
            if (expectedNumber != null && displayedNumber != null) {
                val normalizedExpected = expectedNumber.replace(Regex("[^0-9]"), "")
                val normalizedDisplayed = displayedNumber.replace(Regex("[^0-9]"), "")

                val longer = if (normalizedExpected.length >= normalizedDisplayed.length) normalizedExpected else normalizedDisplayed
                val shorter = if (normalizedExpected.length < normalizedDisplayed.length) normalizedExpected else normalizedDisplayed

                if (!longer.endsWith(shorter)) {
                    return CallButtonResult(
                        success = false,
                        dialedNumber = displayedNumber,
                        error = "Number mismatch: expected '$expectedNumber' but dialer shows '$displayedNumber'"
                    )
                }
            }

            // Find and click the call button
            val callButtonNodes = rootNode.findAccessibilityNodeInfosByViewId(
                "com.google.android.dialer:id/dialpad_voice_call_button"
            )
            val callButton = callButtonNodes?.firstOrNull()
            if (callButton == null) {
                return CallButtonResult(
                    success = false,
                    dialedNumber = displayedNumber,
                    error = "Call button not found in dialer. Is the dialpad visible?"
                )
            }

            // Whiz holds the loudspeaker as its communication device while listening. A call that
            // starts under that hold comes up on the speaker for ~0.8s before the system moves it
            // to the earpiece, and the in-call Speaker button reads "on" meanwhile (bug 2021).
            audioFocusManager.releaseVoiceRouteForCall()

            val clicked = callButton.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            Log.i(TAG, "Call button click result: $clicked")

            if (!clicked) {
                return CallButtonResult(
                    success = false,
                    dialedNumber = displayedNumber,
                    error = "Failed to click call button"
                )
            }
        } finally {
            rootNode.recycle()
        }

        // Enable speakerphone by clicking the Speaker button in the in-call UI
        var speakerphoneEnabled = false
        if (speakerphone) {
            speakerphoneEnabled = enableSpeakerphoneViaAccessibility(accessibilityService)
        }

        return CallButtonResult(
            success = true,
            dialedNumber = displayedNumber,
            speakerphoneEnabled = speakerphoneEnabled
        )
    }

    /**
     * The in-call Speaker button as it reads right now. [on] is null when the button exposes no
     * checked state, in which case a tap cannot be verified. [fingerprint] is everything that
     * moves while the in-call screen is still animating in.
     */
    private class SpeakerButton(val target: AccessibilityNodeInfo, val on: Boolean?, val fingerprint: String)

    // Measured on a Pixel 8, 2026-12-14: with Whiz holding the speaker route the button read "on"
    // from ~0.25s to ~1.05s after Call was pressed, then "off" for good; a tap took ~0.43s to show.
    private val SPEAKER_SETTLE_MS = 1000L
    private val SPEAKER_ON_HOLD_MS = 300L

    private fun readSpeakerButton(root: AccessibilityNodeInfo): SpeakerButton? {
        val currentPackage = root.packageName?.toString() ?: ""
        if (currentPackage != "com.google.android.dialer") {
            Log.d(TAG, "Speakerphone: not in dialer ($currentPackage)")
            return null
        }
        // Find the Speaker button by content description
        val speakerNode = findNodeByContentDesc(root, "Speaker") ?: return null
        // The clickable parent is the checkable view wrapping the Speaker icon
        val target = findClickableParent(speakerNode) ?: speakerNode
        val on = when {
            target.isCheckable -> target.isChecked
            speakerNode.isCheckable -> speakerNode.isChecked
            target.isSelected || speakerNode.isSelected -> true
            else -> null
        }
        val bounds = Rect().also { target.getBoundsInScreen(it) }
        return SpeakerButton(
            target, on,
            "on=$on checkable=${target.isCheckable}/${speakerNode.isCheckable} enabled=${target.isEnabled} " +
                "visible=${target.isVisibleToUser} bounds=$bounds state=${target.stateDescription}"
        )
    }

    /**
     * Turn the speaker on from the dialer's in-call screen and confirm it took.
     *
     * The Speaker button is a toggle and appears before the in-call screen has finished loading,
     * so a tap sent the moment it shows up can be lost (bug 2021: tap reported sent, speaker off).
     * So: wait for the button to read the same for [SPEAKER_SETTLE_MS], skip the tap when it
     * already reads on, and after tapping wait for it to read on, tapping once more if it still
     * reads off. The in-call screen sends content-changed events continuously, so "no events
     * for a while" never happens there; only the button's own reading is watched. Returns true only when the button reads on, or when it exposes no state to read
     * and the tap was dispatched.
     */
    private suspend fun enableSpeakerphoneViaAccessibility(
        accessibilityService: WhizAccessibilityService
    ): Boolean {
        var lastFingerprint: String? = null
        var sameSinceMs = 0L
        var seen = false
        var alreadyOn = false
        var clicked = false

        val tapOrSkip = { button: SpeakerButton ->
            if (button.on == true) {
                alreadyOn = true
                Log.i(TAG, "Speaker button already on; not tapping (${button.fingerprint})")
            } else {
                clicked = button.target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                Log.i(TAG, "Speaker button click result: $clicked (${button.fingerprint})")
            }
        }

        val settled = waitForScreen(
            accessibilityService,
            "dialer in-call Speaker button to settle",
            ceilingMs = 5000,
            success = { root ->
                val button = readSpeakerButton(root)
                if (button == null) {
                    lastFingerprint = null
                    return@waitForScreen false
                }
                seen = true
                val nowMs = android.os.SystemClock.uptimeMillis()
                if (button.fingerprint != lastFingerprint) {
                    lastFingerprint = button.fingerprint
                    sameSinceMs = nowMs
                }
                val sameForMs = nowMs - sameSinceMs
                val ready = button.target.isEnabled && button.target.isVisibleToUser && sameForMs >= SPEAKER_SETTLE_MS
                Log.d(TAG, "Speaker button: ${button.fingerprint} sameForMs=$sameForMs ready=$ready")
                if (ready) tapOrSkip(button)
                ready
            },
        )
        if (!settled) {
            if (!seen) {
                Log.w(TAG, "Failed to find Speaker button after all attempts")
                return false
            }
            // The button kept changing for the whole wait. Tap what is there.
            Log.w(TAG, "Speaker button never settled; tapping anyway")
            val root = accessibilityService.getCurrentRootNode() ?: return false
            val button = readSpeakerButton(root) ?: return false
            tapOrSkip(button)
        }
        if (alreadyOn) return true
        if (!clicked) return false

        for (attempt in 1..2) {
            var last: SpeakerButton? = null
            var onSinceMs = 0L
            val verified = waitForScreen(
                accessibilityService,
                "Speaker button to read on (tap $attempt)",
                ceilingMs = 3000,
                success = { root ->
                    val button = readSpeakerButton(root)
                    last = button
                    val nowMs = android.os.SystemClock.uptimeMillis()
                    if (button?.on != true) {
                        onSinceMs = 0L
                        return@waitForScreen false
                    }
                    // On, and still on a moment later: the toggle has stopped moving.
                    if (onSinceMs == 0L) onSinceMs = nowMs
                    nowMs - onSinceMs >= SPEAKER_ON_HOLD_MS
                },
            )
            val button = last
            when {
                verified || button?.on == true -> {
                    Log.i(TAG, "Speaker button reads on after tap $attempt (${button?.fingerprint})")
                    return true
                }
                button == null -> {
                    Log.w(TAG, "Speaker button gone after tap $attempt; cannot confirm speaker")
                    return false
                }
                button.on == null -> {
                    // No checked state to read: same as before this check existed.
                    Log.w(TAG, "Speaker button exposes no on/off state; tap unverified (${button.fingerprint})")
                    return true
                }
                attempt == 1 -> {
                    val reclicked = button.target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    Log.w(TAG, "Speaker button still off after tap 1; tapped again: $reclicked (${button.fingerprint})")
                    if (!reclicked) return false
                }
                else -> Log.w(TAG, "Speaker button still off after tap 2 (${button.fingerprint})")
            }
        }
        return false
    }

    private fun findNodeByContentDesc(root: AccessibilityNodeInfo, desc: String): AccessibilityNodeInfo? {
        if (root.contentDescription?.toString() == desc) return root
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = findNodeByContentDesc(child, desc)
            if (found != null) return found
            child.recycle()
        }
        return null
    }

    private fun findClickableParent(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current = node.parent ?: return null
        while (true) {
            if (current.isClickable) return current
            val parent = current.parent ?: return null
            current.recycle()
            current = parent
        }
    }

    // ========== App Launch Functions ==========
    
    private fun hasOverlayPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(context)
        } else {
            true
        }
    }
    
    fun launchApp(appName: String, enableOverlay: Boolean = true): LaunchResult {
        Log.d(TAG, "Attempting to launch app: $appName")
        trackAction("launchApp: $appName")

        try {
            val packageManager = context.packageManager
            val normalizedAppName = appName.lowercase().trim()
            Log.d(TAG, "Normalized app name: $normalizedAppName")
            
            // Get all installed apps
            val installedApps = packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
            
            // Try to find the app by label (display name)
            var bestMatch: Pair<String, Float>? = null
            val launchable = mutableListOf<Pair<String, String>>() // (label, package)
            
            for (appInfo in installedApps) {
                // Skip system apps that aren't launchable
                val launchIntent = packageManager.getLaunchIntentForPackage(appInfo.packageName)
                if (launchIntent == null) continue
                
                // Get the app label
                val appLabel = packageManager.getApplicationLabel(appInfo).toString()
                val normalizedLabel = appLabel.lowercase()
                launchable.add(appLabel to appInfo.packageName)
                
                // Calculate match score
                val matchScore = calculateMatchScore(normalizedAppName, normalizedLabel, appInfo.packageName)
                
                if (matchScore > 0 && (bestMatch == null || matchScore > bestMatch.second)) {
                    bestMatch = Pair(appInfo.packageName, matchScore)
                    Log.d(TAG, "Found potential match: $appLabel (${appInfo.packageName}) with score $matchScore")
                }
            }
            
            // Launch the best match if we found one
            if (bestMatch != null && bestMatch.second >= 0.5f) {
                val packageName = bestMatch.first
                val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
                
                if (launchIntent != null) {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

                    // Set pending flag BEFORE launching to prevent race with onAppBackgrounded
                    // This ensures VoiceManager doesn't stop listening during the transition
                    var overlayStarted = false
                    var overlayPermissionRequired = false
                    Log.d(TAG, "Checking overlay (fuzzy): enableOverlay=$enableOverlay, isWhizApp=${isWhizApp(packageName)}, hasPermission=${hasOverlayPermission()}")
                    if (enableOverlay && !isWhizApp(packageName) && hasOverlayPermission()) {
                        BubbleOverlayService.pendingStartTimestamp = System.currentTimeMillis()
                        Log.d(TAG, "Set pendingStartTimestamp before launching (fuzzy)")
                    }

                    context.startActivity(launchIntent)

                    val appLabel = packageManager.getApplicationLabel(
                        packageManager.getApplicationInfo(packageName, 0)
                    ).toString()

                    // Start bubble overlay if enabled and we have permission
                    if (enableOverlay && !isWhizApp(packageName)) {
                        if (hasOverlayPermission()) {
                            Log.d(TAG, "Starting bubble overlay service (fuzzy)")
                            overlayStarted = startBubbleOverlay()
                            Log.d(TAG, "Bubble overlay started (fuzzy): $overlayStarted")
                            // Clear pending flag if bubble failed to start
                            if (!overlayStarted) {
                                BubbleOverlayService.pendingStartTimestamp = 0L
                                Log.d(TAG, "Cleared pendingStartTimestamp because bubble failed to start (fuzzy)")
                            }
                        } else {
                            overlayPermissionRequired = true
                            Log.w(TAG, "Overlay permission required to show bubble")
                        }
                    } else {
                        Log.d(TAG, "Not starting overlay (fuzzy): enableOverlay=$enableOverlay, isWhizApp=${isWhizApp(packageName)}")
                    }
                    
                    Log.i(TAG, "Successfully launched app: $appLabel ($packageName)")
                    return LaunchResult(
                        success = true,
                        appName = appLabel,
                        packageName = packageName,
                        overlayStarted = overlayStarted,
                        overlayPermissionRequired = overlayPermissionRequired
                    )
                }
            }
            
            // Try common mappings (shared source of truth: APP_NAME_TO_PACKAGE)
            Log.d(TAG, "Checking common mappings for: $normalizedAppName")
            val mappedPackage = APP_NAME_TO_PACKAGE[normalizedAppName]
            Log.d(TAG, "Mapped package for '$normalizedAppName': $mappedPackage")
            if (mappedPackage != null) {
                var launchIntent = packageManager.getLaunchIntentForPackage(mappedPackage)
                Log.d(TAG, "Launch intent for $mappedPackage: ${launchIntent != null}")
                
                // If getLaunchIntentForPackage returns null, try to manually create the intent
                if (launchIntent == null && mappedPackage == "com.whatsapp") {
                    Log.d(TAG, "Trying manual intent creation for WhatsApp")
                    launchIntent = Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_LAUNCHER)
                        setPackage(mappedPackage)
                        component = android.content.ComponentName(mappedPackage, "com.whatsapp.Main")
                    }
                }
                
                if (launchIntent != null) {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

                    // Set pending flag BEFORE launching to prevent race with onAppBackgrounded
                    // This ensures VoiceManager doesn't stop listening during the transition
                    var overlayStarted = false
                    var overlayPermissionRequired = false
                    Log.i(TAG, "🔵 BUBBLE CHECK: enableOverlay=$enableOverlay, packageName=$mappedPackage, isWhizApp=${isWhizApp(mappedPackage)}, hasPermission=${hasOverlayPermission()}")
                    if (enableOverlay && !isWhizApp(mappedPackage) && hasOverlayPermission()) {
                        BubbleOverlayService.pendingStartTimestamp = System.currentTimeMillis()
                        Log.i(TAG, "🔵 Set pendingStartTimestamp before launching (common mappings)")
                    }

                    try {
                        context.startActivity(launchIntent)

                        val appLabel = try {
                            packageManager.getApplicationLabel(
                                packageManager.getApplicationInfo(mappedPackage, 0)
                            ).toString()
                        } catch (e: Exception) {
                            appName
                        }

                        // Start bubble overlay if enabled and we have permission
                        if (enableOverlay && !isWhizApp(mappedPackage)) {
                            if (hasOverlayPermission()) {
                                Log.i(TAG, "🔵 STARTING BUBBLE OVERLAY SERVICE for $mappedPackage")
                                overlayStarted = startBubbleOverlay()
                                Log.i(TAG, "🔵 BUBBLE OVERLAY RESULT: $overlayStarted")
                                // Clear pending flag if bubble failed to start
                                if (!overlayStarted) {
                                    BubbleOverlayService.pendingStartTimestamp = 0L
                                    Log.i(TAG, "🔵 Cleared pendingStartTimestamp because bubble failed to start")
                                }
                            } else {
                                overlayPermissionRequired = true
                                Log.w(TAG, "🔵 OVERLAY PERMISSION REQUIRED to show bubble")
                            }
                        } else {
                            Log.i(TAG, "🔵 NOT STARTING BUBBLE: enableOverlay=$enableOverlay, isWhizApp=${isWhizApp(mappedPackage)}")
                        }
                        
                        Log.i(TAG, "Successfully launched mapped app: $appLabel ($mappedPackage)")
                        return LaunchResult(
                            success = true,
                            appName = appLabel,
                            packageName = mappedPackage,
                            overlayStarted = overlayStarted,
                            overlayPermissionRequired = overlayPermissionRequired
                        )
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to launch $mappedPackage: ${e.message}", e)
                        // Clear pending flag on launch failure
                        BubbleOverlayService.pendingStartTimestamp = 0L
                    }
                }
            }

            val candidates = rankCandidates(normalizedAppName, launchable)
            val errorMessage = buildString {
                append("Could not find an app matching '$appName'")
                if (candidates.isNotEmpty()) {
                    append(". Closest installed apps: ")
                    append(candidates.joinToString(", "))
                    append(". If one of these is what the user meant, call again with that exact name; otherwise ask the user.")
                }
            }
            Log.w(TAG, "Could not find app matching: $appName (candidates=$candidates)")
            logScreenAgentError(
                reason = "app_not_found",
                errorMessage = errorMessage,
                packageName = null
            )
            return LaunchResult(
                success = false,
                appName = appName,
                error = errorMessage,
                candidates = candidates
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error launching app: $appName", e)
            logScreenAgentError(
                reason = "app_launch_error",
                errorMessage = "Error launching app '$appName': ${e.message}",
                packageName = null
            )
            return LaunchResult(
                success = false,
                appName = appName,
                error = "Error launching app: ${e.message}"
            )
        }
    }

    /**
     * Launch Google Maps directly to search results using a geo: intent.
     * This bypasses the fragile search bar automation (find search box, click, type, submit).
     */
    private fun launchGoogleMapsSearch(query: String, enableOverlay: Boolean = true): LaunchResult {
        Log.d(TAG, "Launching Google Maps search with geo: intent for query: $query")
        trackAction("launchGoogleMapsSearch: $query")

        val mapsPackage = "com.google.android.apps.maps"
        var overlayStarted = false
        var overlayPermissionRequired = false

        try {
            val uri = Uri.parse("geo:0,0?q=${Uri.encode(query)}")
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage(mapsPackage)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }

            // Set pending overlay flag BEFORE launching (same pattern as launchApp)
            if (enableOverlay && hasOverlayPermission()) {
                BubbleOverlayService.pendingStartTimestamp = System.currentTimeMillis()
            }

            context.startActivity(intent)

            // Start bubble overlay if enabled
            if (enableOverlay) {
                if (hasOverlayPermission()) {
                    overlayStarted = startBubbleOverlay()
                    if (!overlayStarted) {
                        BubbleOverlayService.pendingStartTimestamp = 0L
                    }
                } else {
                    overlayPermissionRequired = true
                }
            }

            return LaunchResult(
                success = true,
                appName = "Maps",
                packageName = mapsPackage,
                overlayStarted = overlayStarted,
                overlayPermissionRequired = overlayPermissionRequired
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch Google Maps search", e)
            BubbleOverlayService.pendingStartTimestamp = 0L
            return LaunchResult(
                success = false,
                appName = "Maps",
                packageName = mapsPackage,
                error = "Failed to launch Maps search: ${e.message}"
            )
        }
    }

    private fun isWhizApp(packageName: String): Boolean {
        // Only return true if the package name matches THIS app's package name exactly
        // This ensures production and debug apps don't interfere with each other
        return packageName == context.packageName
    }
    
    private fun startBubbleOverlay(): Boolean {
        Log.i(TAG, "🔵 startBubbleOverlay() called")
        return if (hasOverlayPermission()) {
            try {
                Log.i(TAG, "🔵 About to call BubbleOverlayService.start()")
                BubbleOverlayService.start(context)
                Log.i(TAG, "🔵 BubbleOverlayService.start() completed successfully")
                true
            } catch (e: Exception) {
                Log.e(TAG, "🔵 FAILED to start bubble overlay", e)
                false
            }
        } else {
            Log.w(TAG, "🔵 NO OVERLAY PERMISSION to start bubble")
            false
        }
    }

    /**
     * Restore full-screen Whiz by launching MainActivity.
     * MainActivity.onResume() auto-stops the bubble overlay.
     * Fallback: explicitly stop bubble + press Home.
     */
    private fun restoreFullScreenWhiz() {
        try {
            val intent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            }
            // MainActivity.onResume stops the bubble; that stop is this tool's doing, so it
            // must not cancel the tool that is still finishing up.
            BubbleOverlayService.markNextStopAsToolInitiated()
            context.startActivity(intent)
            Log.i(TAG, "restoreFullScreenWhiz: launched MainActivity")
        } catch (e: Exception) {
            Log.e(TAG, "restoreFullScreenWhiz: failed to launch MainActivity, falling back", e)
            try {
                BubbleOverlayService.stop(context, cancelInFlightTools = false)
            } catch (_: Exception) {}
            try {
                WhizAccessibilityService.getInstance()?.performGlobalActionSafely(
                    AccessibilityService.GLOBAL_ACTION_HOME
                )
            } catch (_: Exception) {}
        }
    }

    // ========== Close Other App Functions ==========


    /**
     * Resolve a user-provided app name to a (packageName, appLabel) pair.
     * Uses fuzzy matching against installed apps, then falls back to common mappings.
     * Returns null if the app cannot be found.
     */
    fun resolvePackageName(appName: String): Pair<String, String>? {
        val packageManager = context.packageManager
        val normalizedAppName = appName.lowercase().trim()

        // Try fuzzy matching against installed apps
        val installedApps = packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
        var bestMatch: Triple<String, String, Float>? = null // (packageName, appLabel, score)

        for (appInfo in installedApps) {
            val launchIntent = packageManager.getLaunchIntentForPackage(appInfo.packageName) ?: continue
            val appLabel = packageManager.getApplicationLabel(appInfo).toString()
            val matchScore = calculateMatchScore(normalizedAppName, appLabel, appInfo.packageName)
            if (matchScore > 0 && (bestMatch == null || matchScore > bestMatch.third)) {
                bestMatch = Triple(appInfo.packageName, appLabel, matchScore)
            }
        }

        if (bestMatch != null && bestMatch.third >= 0.5f) {
            return Pair(bestMatch.first, bestMatch.second)
        }

        // Fall back to common mappings (shared source of truth: APP_NAME_TO_PACKAGE)
        val mappedPackage = APP_NAME_TO_PACKAGE[normalizedAppName]
        if (mappedPackage != null) {
            val appLabel = try {
                packageManager.getApplicationLabel(
                    packageManager.getApplicationInfo(mappedPackage, 0)
                ).toString()
            } catch (e: Exception) {
                appName
            }
            return Pair(mappedPackage, appLabel)
        }

        return null
    }

    /**
     * Close another app by dismissing it from the Android recents screen.
     * Opens recents, finds the app card by label, swipes it up to dismiss, then goes Home.
     */
    suspend fun closeOtherApp(appName: String): CloseOtherAppResult {
        Log.i(TAG, "closeOtherApp called for: $appName")
        trackAction("closeOtherApp: $appName")

        // Track whether we started a temporary bubble for this operation
        var needToRestoreFullScreen = false

        try {
            // Resolve app name
            val resolved = resolvePackageName(appName)
            if (resolved == null) {
                Log.w(TAG, "Could not resolve app name: $appName")
                logScreenAgentError(
                    reason = "close_other_app_not_found",
                    errorMessage = "Could not find an app matching '$appName'",
                    packageName = null
                )
                return CloseOtherAppResult(
                    success = false,
                    appName = appName,
                    error = "Could not find an app matching '$appName'"
                )
            }

            val (packageName, appLabel) = resolved
            Log.i(TAG, "Resolved app: $appLabel ($packageName)")

            // Reject if target is Whiz itself
            if (isWhizApp(packageName)) {
                return CloseOtherAppResult(
                    success = false,
                    appName = appLabel,
                    error = "To close WhizVoice, use the agent_close_app tool instead."
                )
            }

            // Get accessibility service
            val accessibilityService = WhizAccessibilityService.getInstance()
            if (accessibilityService == null) {
                Log.e(TAG, "Accessibility service not available for closeOtherApp")
                logScreenAgentError(
                    reason = "close_other_app_no_accessibility",
                    errorMessage = "Accessibility service not available for closing '$appLabel'",
                    packageName = packageName
                )
                return CloseOtherAppResult(
                    success = false,
                    appName = appLabel,
                    error = accessibilityUnavailableMessage()
                )
            }

            // Before opening recents, start bubble overlay if we're in full-screen mode.
            // Opening recents will background full-screen Whiz, causing VoiceManager to stop
            // listening. The bubble keeps the mic active so the user hears TTS confirmation.
            val wasBubbleAlreadyActive = BubbleOverlayService.isActive
            if (!wasBubbleAlreadyActive && hasOverlayPermission()) {
                Log.i(TAG, "closeOtherApp: starting temporary bubble overlay for recents operation")
                BubbleOverlayService.pendingStartTimestamp = System.currentTimeMillis()
                val bubbleStarted = startBubbleOverlay()
                if (bubbleStarted) {
                    needToRestoreFullScreen = true
                    // Wait for bubble service to become active
                    val bubbleReady = waitForCondition(maxWaitMs = 1000, initialDelayMs = 100) {
                        BubbleOverlayService.isActive
                    }
                    if (!bubbleReady) {
                        Log.w(TAG, "closeOtherApp: bubble started but not active in time, proceeding anyway")
                    }
                } else {
                    Log.w(TAG, "closeOtherApp: bubble failed to start, proceeding without it")
                    BubbleOverlayService.pendingStartTimestamp = 0L
                }
            }

            // Open recents screen
            Log.i(TAG, "Opening recents screen")
            val recentsOpened = accessibilityService.performGlobalActionSafely(
                AccessibilityService.GLOBAL_ACTION_RECENTS
            )
            if (!recentsOpened) {
                logScreenAgentError(
                    reason = "close_other_app_recents_failed",
                    errorMessage = "Failed to open recents screen",
                    packageName = packageName
                )
                // Clean up temporary bubble if we started one
                if (needToRestoreFullScreen) {
                    restoreFullScreenWhiz()
                }
                return CloseOtherAppResult(
                    success = false,
                    appName = appLabel,
                    error = "Failed to open recent apps screen"
                )
            }

            // Wait for recents screen to take focus (root node package changes away from Whiz)
            val whizPackage = context.packageName
            val recentsReady = waitForCondition(maxWaitMs = 1500, initialDelayMs = 100) {
                val currentPkg = WhizAccessibilityService.getCurrentPackageName()
                currentPkg != null && currentPkg != whizPackage
            }
            if (!recentsReady) {
                Log.w(TAG, "closeOtherApp: recents screen did not take focus in time, proceeding anyway")
            }

            // Try to find and dismiss the app from recents
            val dismissed = findAndDismissFromRecents(accessibilityService, appLabel)

            // Navigate back: restore full-screen Whiz or press Home
            waitForScreen(accessibilityService, "recents to settle after dismissing '$appLabel'", ceilingMs = 600, success = treeSettled())
            if (needToRestoreFullScreen) {
                Log.i(TAG, "closeOtherApp: restoring full-screen Whiz after recents operation")
                restoreFullScreenWhiz()
            } else {
                accessibilityService.performGlobalActionSafely(AccessibilityService.GLOBAL_ACTION_HOME)
            }

            if (dismissed) {
                Log.i(TAG, "Successfully dismissed $appLabel from recents")
                clearRecentActions()
                return CloseOtherAppResult(
                    success = true,
                    appName = appLabel
                )
            } else {
                Log.w(TAG, "Could not find $appLabel in recents")
                return CloseOtherAppResult(
                    success = false,
                    appName = appLabel,
                    error = "Could not find '$appLabel' in recent apps. It may not be running."
                )
            }

        } catch (e: Exception) {
            Log.e(TAG, "Error closing other app: $appName", e)
            logScreenAgentError(
                reason = "close_other_app_error",
                errorMessage = "Error closing '$appName': ${e.message}",
                packageName = null
            )
            // Recover: restore full-screen if we started a temporary bubble, otherwise press Home
            try {
                if (needToRestoreFullScreen || BubbleOverlayService.isActive) {
                    restoreFullScreenWhiz()
                } else {
                    WhizAccessibilityService.getInstance()?.performGlobalActionSafely(
                        AccessibilityService.GLOBAL_ACTION_HOME
                    )
                }
            } catch (_: Exception) {}
            return CloseOtherAppResult(
                success = false,
                appName = appName,
                error = "Error closing app: ${e.message}"
            )
        }
    }

    /**
     * Search the recents screen for an app card matching the given label and swipe it up to dismiss.
     * Scrolls through the recents carousel up to 7 times if the app isn't immediately visible.
     */
    private suspend fun findAndDismissFromRecents(
        accessibilityService: WhizAccessibilityService,
        appLabel: String
    ): Boolean {
        val normalizedLabel = appLabel.lowercase()
        val displayMetrics = context.resources.displayMetrics
        val screenWidth = displayMetrics.widthPixels.toFloat()
        val screenHeight = displayMetrics.heightPixels.toFloat()

        for (scrollAttempt in 0..7) {
            if (scrollAttempt > 0) {
                // Scroll left in the recents carousel (swipe right) to see older apps
                Log.d(TAG, "Scrolling recents carousel, attempt $scrollAttempt")
                accessibilityService.performScrollGesture(
                    startX = screenWidth * 0.2f,
                    startY = screenHeight * 0.5f,
                    endX = screenWidth * 0.8f,
                    endY = screenHeight * 0.5f,
                    duration = 300
                )
                waitForScreen(accessibilityService, "recents carousel to settle after scroll", ceilingMs = 1000, success = treeSettled())
            }

            val rootNode = accessibilityService.getCurrentRootNode() ?: continue

            try {
                // Recents cards use content descriptions on snapshot children, not text.
                // Search content descriptions recursively for the app label.
                val descNode = findNodeByContentDescContaining(rootNode, normalizedLabel)
                if (descNode != null) {
                    // Only dismiss if the card is actually on-screen (positive X bounds)
                    val rect = android.graphics.Rect()
                    descNode.getBoundsInScreen(rect)
                    if (rect.right > 0 && rect.left < screenWidth.toInt()) {
                        Log.i(TAG, "Found app card for '$appLabel' via content description, bounds=$rect")
                        val swipeResult = swipeUpToDismiss(accessibilityService, descNode, screenWidth, screenHeight)
                        if (swipeResult) return true
                    } else {
                        Log.d(TAG, "Found '$appLabel' but off-screen (bounds=$rect), scrolling more")
                    }
                }

                // Also try text-based search as fallback
                val textNodes = rootNode.findAccessibilityNodeInfosByText(appLabel)
                for (node in textNodes) {
                    val nodeText = node.text?.toString()?.lowercase() ?: ""
                    val nodeDesc = node.contentDescription?.toString()?.lowercase() ?: ""
                    if (nodeText.contains(normalizedLabel) || nodeDesc.contains(normalizedLabel)) {
                        // Walk up to find the card container — the text label is small and may
                        // not be positioned over the actual card. The card parent will have
                        // bounds that cover a large portion of the screen.
                        val cardNode = findCardParent(node, screenWidth, screenHeight)
                        if (cardNode != null) {
                            val cardRect = android.graphics.Rect()
                            cardNode.getBoundsInScreen(cardRect)
                            if (cardRect.right > 0 && cardRect.left < screenWidth.toInt()) {
                                Log.i(TAG, "Found app card for '$appLabel' via text match, card bounds=$cardRect")
                                val swipeResult = swipeUpToDismiss(accessibilityService, cardNode, screenWidth, screenHeight)
                                if (swipeResult) return true
                            }
                        } else {
                            // No card parent found — log the text node position for debugging
                            val textRect = android.graphics.Rect()
                            node.getBoundsInScreen(textRect)
                            Log.w(TAG, "Found text '$appLabel' at $textRect but no card parent — skipping swipe to avoid dismissing wrong app")
                        }
                    }
                }
            } finally {
                rootNode.recycle()
            }
        }

        // If we exhausted all scroll attempts, dump the UI for debugging
        val rootNode = accessibilityService.getCurrentRootNode()
        if (rootNode != null) {
            dumpUIHierarchy(rootNode, "recents_app_not_found", "Could not find '$appLabel' in recents after scrolling")
            rootNode.recycle()
        }

        return false
    }

    /**
     * Walk up from a text label node to find the parent recents card container.
     * The card container will have bounds that span a significant portion of the screen
     * (at least 40% width and 30% height) but NOT the full screen (which would be the
     * root container — swiping on that dismisses whichever card is in front, not the target).
     */
    private fun findCardParent(
        node: AccessibilityNodeInfo,
        screenWidth: Float,
        screenHeight: Float
    ): AccessibilityNodeInfo? {
        var current = node.parent ?: return null
        val minCardWidth = screenWidth * 0.4f
        val minCardHeight = screenHeight * 0.3f
        // Reject nodes that cover the full screen — those are root containers, not cards
        val maxCardWidth = screenWidth * 0.95f
        val maxCardHeight = screenHeight * 0.95f
        var depth = 0

        while (depth < 10) {
            val rect = android.graphics.Rect()
            current.getBoundsInScreen(rect)
            val nodeWidth = rect.width().toFloat()
            val nodeHeight = rect.height().toFloat()

            if (nodeWidth >= minCardWidth && nodeHeight >= minCardHeight &&
                nodeWidth <= maxCardWidth && nodeHeight <= maxCardHeight) {
                Log.d(TAG, "findCardParent: found card at depth=$depth, bounds=$rect")
                return current
            }

            if (nodeWidth > maxCardWidth && nodeHeight > maxCardHeight) {
                Log.d(TAG, "findCardParent: hit full-screen container at depth=$depth, bounds=$rect — stopping")
                break
            }

            val parent = current.parent ?: break
            current = parent
            depth++
        }

        Log.d(TAG, "findCardParent: no suitable card parent found")
        return null
    }

    /**
     * Swipe up on a node's bounding rect to dismiss it from recents.
     * After swiping, waits for the card to disappear from the accessibility tree
     * rather than using a fixed delay.
     */
    private suspend fun swipeUpToDismiss(
        accessibilityService: WhizAccessibilityService,
        node: AccessibilityNodeInfo,
        screenWidth: Float,
        screenHeight: Float
    ): Boolean {
        val rect = android.graphics.Rect()
        node.getBoundsInScreen(rect)
        val centerX = rect.centerX().toFloat()
        val startY = rect.centerY().toFloat()
        // Swipe from card center to near top of screen (must stay on-screen for gesture to work)
        val endY = 10f

        // Capture identifying text before swiping so we can check for disappearance
        val nodeDesc = node.contentDescription?.toString()?.lowercase() ?: ""
        val nodeText = node.text?.toString()?.lowercase() ?: ""
        val searchLabel = nodeDesc.ifEmpty { nodeText }

        Log.d(TAG, "Swiping up to dismiss: centerX=$centerX, startY=$startY, endY=$endY")
        val result = accessibilityService.performScrollGesture(
            startX = centerX,
            startY = startY,
            endX = centerX,
            endY = endY,
            duration = 300
        )
        Log.d(TAG, "Swipe gesture result: $result")

        if (result && searchLabel.isNotEmpty()) {
            // Wait for the card to disappear from the accessibility tree
            val disappeared = waitForCondition(maxWaitMs = 1000, initialDelayMs = 100) {
                val root = accessibilityService.getCurrentRootNode() ?: return@waitForCondition true
                try {
                    // Check both content description and text-based search
                    val descGone = findNodeByContentDescContaining(root, searchLabel) == null
                    val textGone = root.findAccessibilityNodeInfosByText(searchLabel).isNullOrEmpty()
                    descGone && textGone
                } finally {
                    root.recycle()
                }
            }
            if (!disappeared) {
                Log.w(TAG, "Dismiss card did not disappear within timeout, proceeding anyway")
            }
        } else {
            // Fallback: fixed delay if we can't check for disappearance
            delay(600)
        }

        return result
    }

    /**
     * Recursively search for a node whose content description contains the target text.
     */
    private fun findNodeByContentDescContaining(
        root: AccessibilityNodeInfo,
        target: String,
        depth: Int = 0
    ): AccessibilityNodeInfo? {
        if (depth > 20) return null
        val desc = root.contentDescription?.toString()?.lowercase() ?: ""
        if (desc.contains(target)) return root
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = findNodeByContentDescContaining(child, target, depth + 1)
            if (found != null) return found
            child.recycle()
        }
        return null
    }

    // ========== Generic Screen Navigation Functions ==========

    /**
     * Press the system back button via accessibility service global action.
     */
    suspend fun pressBack(): PressBackResult {
        Log.i(TAG, "pressBack called")
        trackAction("pressBack")
        val accessibilityService = WhizAccessibilityService.getInstance()
            ?: return PressBackResult(
                success = false,
                error = accessibilityUnavailableMessage()
            )
        val ok = accessibilityService.performGlobalActionSafely(AccessibilityService.GLOBAL_ACTION_BACK)
        return if (ok) PressBackResult(success = true)
        else PressBackResult(success = false, error = "Failed to perform back action")
    }

    /**
     * Dump the current accessibility tree for the LLM. Produces a list where each
     * interactable node has a stable element_id the LLM can pass to clickElement /
     * insertText. Overwrites lastUiSnapshot.
     *
     * scope = "interactable" (default): flat list of only clickable / long-clickable /
     *     editable nodes. Cheapest tokens; best for navigation.
     * scope = "full": indented tree of all nodes; only interactable ones get an [id].
     */
    suspend fun getUi(scope: String = "interactable"): GetUiResult {
        Log.i(TAG, "getUi called, scope=$scope")
        trackAction("getUi: $scope")
        val accessibilityService = WhizAccessibilityService.getInstance()
            ?: return GetUiResult(
                success = false,
                dump = "",
                nodeCount = 0,
                error = accessibilityUnavailableMessage()
            )
        val root = accessibilityService.getCurrentRootNode()
            ?: return GetUiResult(
                success = false,
                dump = "",
                nodeCount = 0,
                error = "No active window root available"
            )
        val interactableOnly = scope != "full"
        val sb = StringBuilder()
        val signatures = mutableMapOf<Int, NodeSignature>()
        val counter = intArrayOf(0)
        walkTreeForDump(root, 0, interactableOnly, sb, signatures, counter)
        lastUiSnapshot = signatures.toMap()
        return GetUiResult(
            success = true,
            dump = sb.toString().trimEnd(),
            nodeCount = signatures.size
        )
    }

    /**
     * Peek the UI of a target app even if it's backgrounded. Brings the app to the
     * foreground, dumps its accessibility tree, then fire-and-forget restores whatever
     * was foreground before. The internal launch uses enableOverlay=false so the bubble
     * overlay isn't (re)started; an already-running bubble persists across the peek
     * since it's a system overlay independent of foreground app state.
     *
     * Default scope is "full" (not "interactable") because peek is a read, so the LLM
     * usually wants all the on-screen text, not just clickable nodes.
     */
    suspend fun peekApp(appName: String, scope: String = "full"): PeekResult {
        Log.i(TAG, "peekApp called, appName=$appName, scope=$scope")
        trackAction("peekApp: $appName")

        if (WhizAccessibilityService.getInstance() == null) {
            return PeekResult(
                success = false,
                dump = "",
                nodeCount = 0,
                error = accessibilityUnavailableMessage()
            )
        }

        val originPackage = WhizAccessibilityService.getCurrentPackageName()
        Log.d(TAG, "peekApp: originPackage=$originPackage")

        val launchResult = launchApp(appName, enableOverlay = false)
        if (!launchResult.success || launchResult.packageName == null) {
            return PeekResult(
                success = false,
                dump = "",
                nodeCount = 0,
                error = launchResult.error ?: "Failed to launch $appName for peek"
            )
        }
        val targetPackage = launchResult.packageName

        if (targetPackage != originPackage) {
            val reached = waitForForegroundPackage(targetPackage, maxAttempts = 20, intervalMs = 50)
            if (!reached) {
                Log.w(TAG, "peekApp: $targetPackage never reached foreground within 1s")
                if (originPackage != null) scheduleRestore(originPackage)
                return PeekResult(
                    success = false,
                    dump = "",
                    nodeCount = 0,
                    peekedPackage = targetPackage,
                    error = "peek_timeout: $targetPackage did not reach foreground within 1s"
                )
            }
        }

        val dumpResult = getUi(scope)
        if (originPackage != null && originPackage != targetPackage) {
            scheduleRestore(originPackage)
        }
        if (!dumpResult.success) {
            return PeekResult(
                success = false,
                dump = "",
                nodeCount = 0,
                peekedPackage = targetPackage,
                restoredPackage = if (originPackage != null && originPackage != targetPackage) originPackage else null,
                error = dumpResult.error ?: "Failed to dump $targetPackage"
            )
        }

        return PeekResult(
            success = true,
            dump = dumpResult.dump,
            nodeCount = dumpResult.nodeCount,
            peekedPackage = targetPackage,
            restoredPackage = if (originPackage != null && originPackage != targetPackage) originPackage else null
        )
    }

    private suspend fun waitForForegroundPackage(
        targetPackage: String,
        maxAttempts: Int,
        intervalMs: Long
    ): Boolean {
        for (i in 0 until maxAttempts) {
            val current = WhizAccessibilityService.getCurrentPackageName()
            if (current == targetPackage) return true
            delay(intervalMs)
        }
        return false
    }

    private fun scheduleRestore(originPackage: String) {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                restoreToPackage(originPackage)
            } catch (e: Exception) {
                Log.e(TAG, "scheduleRestore: failed to restore to $originPackage", e)
            }
        }
    }

    private fun restoreToPackage(originPackage: String) {
        if (isWhizApp(originPackage)) {
            restoreFullScreenWhiz()
            return
        }
        val homePackage = try {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            context.packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName
        } catch (_: Exception) {
            null
        }
        if (originPackage == homePackage) {
            WhizAccessibilityService.getInstance()?.performGlobalActionSafely(
                AccessibilityService.GLOBAL_ACTION_HOME
            )
            return
        }
        val intent = try {
            context.packageManager.getLaunchIntentForPackage(originPackage)
        } catch (_: Exception) {
            null
        }
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
                Log.i(TAG, "restoreToPackage: launched $originPackage")
            } catch (e: Exception) {
                Log.e(TAG, "restoreToPackage: failed to launch $originPackage", e)
            }
        } else {
            Log.w(TAG, "restoreToPackage: no launch intent for $originPackage, falling back to HOME")
            WhizAccessibilityService.getInstance()?.performGlobalActionSafely(
                AccessibilityService.GLOBAL_ACTION_HOME
            )
        }
    }

    /**
     * Click the element identified by element_id from the most recent getUi() call.
     * Resolves the element_id -> signature -> live node by re-walking the tree. If
     * the matched node is not itself clickable, walks up to the first clickable
     * ancestor.
     */
    suspend fun clickElement(elementId: Int): ClickResult {
        Log.i(TAG, "clickElement called, elementId=$elementId")
        trackAction("clickElement: $elementId")
        val sig = lastUiSnapshot[elementId] ?: return ClickResult(
            success = false,
            elementId = elementId,
            error = "No element with id=$elementId in the last UI snapshot. Call agent_get_ui first."
        )
        val accessibilityService = WhizAccessibilityService.getInstance()
            ?: return ClickResult(
                success = false,
                elementId = elementId,
                error = accessibilityUnavailableMessage()
            )
        val root = accessibilityService.getCurrentRootNode()
            ?: return ClickResult(
                success = false,
                elementId = elementId,
                error = "No active window root available"
            )
        val node = resolveSignature(root, sig) ?: return ClickResult(
            success = false,
            elementId = elementId,
            matchedText = sig.text,
            error = "Element no longer present in the current UI. Call agent_get_ui again."
        )
        val clickTarget = if (node.isClickable) node else walkUpToClickable(node)
        if (clickTarget == null) {
            return ClickResult(
                success = false,
                elementId = elementId,
                matchedText = sig.text,
                error = "Element found but no clickable ancestor."
            )
        }
        val ok = try {
            clickTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (e: Exception) {
            Log.e(TAG, "Error clicking element $elementId", e)
            false
        }
        return if (ok) ClickResult(
            success = true,
            elementId = elementId,
            matchedText = sig.text
        ) else ClickResult(
            success = false,
            elementId = elementId,
            matchedText = sig.text,
            error = "ACTION_CLICK returned false"
        )
    }

    /**
     * Scroll the current screen with a swipe gesture, in any app.
     *
     * [direction] is the way the view moves through the content ("down" reveals content further
     * down, so the finger swipes up). With [elementId] the swipe stays inside that element's
     * bounds (a nested list or carousel); otherwise it runs through the centre of the screen.
     * Without [untilText] exactly one swipe is made. With it, swiping repeats until a visible
     * node's text or content description contains it, the screen stops changing, or
     * [ScrollGesture.MAX_SCROLLS] / the tool's time budget runs out.
     *
     * Element ids are matched by on-screen bounds, so every id from before the scroll is stale
     * afterwards. The result therefore carries a fresh interactable dump, registered as the
     * current snapshot, so its ids work with clickElement / insertText right away.
     */
    suspend fun scroll(direction: String, elementId: Int? = null, untilText: String? = null): ScrollResult {
        Log.i(TAG, "scroll called, direction=$direction, elementId=$elementId, untilText=$untilText")
        trackAction("scroll: $direction")
        if (direction !in ScrollGesture.DIRECTIONS) {
            return ScrollResult(success = false, error = "direction must be one of down, up, left, right")
        }
        val needle = untilText?.trim()?.takeIf { it.isNotEmpty() }
        val accessibilityService = WhizAccessibilityService.getInstance()
            ?: return ScrollResult(success = false, error = accessibilityUnavailableMessage())
        val root = accessibilityService.getCurrentRootNode()
            ?: return ScrollResult(success = false, error = "No active window root available")

        // Resolved once, before the first swipe: the ids are stale after it.
        val target: ScrollGesture.Area? = if (elementId != null) {
            val sig = lastUiSnapshot[elementId] ?: return ScrollResult(
                success = false,
                error = "No element with id=$elementId in the last UI snapshot. Call agent_get_ui first."
            )
            val node = resolveSignature(root, sig) ?: return ScrollResult(
                success = false,
                error = "Element no longer present in the current UI. Call agent_get_ui again."
            )
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            ScrollGesture.Area(bounds.left, bounds.top, bounds.right, bounds.bottom)
        } else {
            null
        }

        val displayMetrics = context.resources.displayMetrics
        val screenWidth = displayMetrics.widthPixels
        val screenHeight = displayMetrics.heightPixels
        // With the keyboard up, a swipe through the lower screen would start on the keys: nothing
        // would scroll and stray characters could be typed. Keep the swipe above it.
        val usableHeight = accessibilityService.getImeWindowBounds()
            ?.top?.takeIf { it in 1 until screenHeight }
            ?: screenHeight
        val swipe = ScrollGesture.swipeFor(direction, screenWidth, usableHeight, target)
            ?: return ScrollResult(success = false, error = "direction must be one of down, up, left, right")

        val deadline = currentToolDeadline()
        val startedAt = System.currentTimeMillis()
        fun remainingMs(): Long = deadline?.remainingMs()
            ?: (SCROLL_FALLBACK_BUDGET_MS - (System.currentTimeMillis() - startedAt)).coerceAtLeast(0L)

        // Reading the tree is one cross-process call per node, and a web page has thousands; the
        // tool coroutine is on the main thread, so the reads go to a background dispatcher.
        return withContext(Dispatchers.Default) {
            scrollLoop(accessibilityService, direction, swipe, needle, screenWidth, screenHeight, ::remainingMs)
        }
    }

    private suspend fun scrollLoop(
        accessibilityService: WhizAccessibilityService,
        direction: String,
        swipe: ScrollGesture.Swipe,
        needle: String?,
        screenWidth: Int,
        screenHeight: Int,
        remainingMs: () -> Long
    ): ScrollResult {
        var scrolls = 0
        var moved = true
        var matched: String? = null
        var gestureFailed = false
        var blockedAtStart = false
        var settled: String? = null  // the screen after the previous swipe, i.e. before the next one
        var lastIterationMs = 0L
        var lastReadMs = 0L
        while (true) {
            if (needle != null) {
                matched = accessibilityService.getCurrentRootNode()
                    ?.let { findVisibleText(it, needle, screenWidth, screenHeight) }
            }
            // Another round costs about what the last one did, plus the reads on the way out.
            val neededMs = lastIterationMs + 3 * lastReadMs + SCROLL_RESULT_MARGIN_MS
            if (!ScrollGesture.shouldContinue(needle, matched != null, moved, scrolls, remainingMs(), neededMs)) break

            val iterationStart = System.currentTimeMillis()
            if (direction == "up" && atStartOfScrollable(accessibilityService, swipe)) {
                Log.i(TAG, "scroll: already at the top, not swiping (would pull to refresh)")
                blockedAtStart = true
                break
            }
            val before = settled ?: run {
                val readStart = System.currentTimeMillis()
                screenFingerprint(accessibilityService).also { lastReadMs = System.currentTimeMillis() - readStart }
            }
            val dispatched = accessibilityService.performScrollGestureWithHold(
                swipe.startX, swipe.startY, swipe.endX, swipe.endY,
                duration = ScrollGesture.SWIPE_DURATION_MS, holdAtEndMs = ScrollGesture.END_HOLD_MS
            )
            if (!dispatched) {
                gestureFailed = true
                break
            }
            scrolls++
            settled = waitForScreenToSettle(accessibilityService, minOf(SCROLL_SETTLE_MAX_MS, remainingMs()))
            moved = before != settled
            lastIterationMs = System.currentTimeMillis() - iterationStart
            Log.d(TAG, "scroll: swipe $scrolls $direction moved=$moved (${lastIterationMs}ms)")
        }

        val ui = getUi("interactable")
        if (gestureFailed) {
            return ScrollResult(
                success = false,
                moved = false,
                scrolls = scrolls,
                found = needle?.let { false },
                dump = ui.dump,
                nodeCount = ui.nodeCount,
                error = "Scroll gesture was not dispatched"
            )
        }
        return ScrollResult(
            success = true,
            moved = ScrollGesture.reportedMoved(scrolls, moved, blockedAtStart),
            scrolls = scrolls,
            found = needle?.let { matched != null },
            matchedText = matched,
            dump = ui.dump,
            nodeCount = ui.nodeCount,
            error = if (ui.success) null else ui.error
        )
    }

    /**
     * First text or content description containing [needle] on a node the user can actually see.
     * Web views report nodes that are scrolled off screen, hence the visibility requirement. No
     * depth cap: Maps nests ~22 deep.
     */
    private fun findVisibleText(node: AccessibilityNodeInfo, needle: String, screenWidth: Int, screenHeight: Int): String? {
        // isVisibleToUser alone is not enough in a web view: nodes scrolled out of view can still
        // report it, so their bounds must also be on screen. The web view's own node is skipped
        // because its text is the page title, which is "visible" wherever the page is scrolled.
        val isWebViewRoot = node.className?.toString() == "android.webkit.WebView"
        if (node.isVisibleToUser && !isWebViewRoot) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val area = ScrollGesture.Area(bounds.left, bounds.top, bounds.right, bounds.bottom)
            if (ScrollGesture.isOnScreen(area, screenWidth, screenHeight)) {
                val text = node.text?.toString()
                if (ScrollGesture.containsText(text, needle)) return text
                val desc = node.contentDescription?.toString()
                if (ScrollGesture.containsText(desc, needle)) return desc
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findVisibleText(child, needle, screenWidth, screenHeight)?.let { return it }
        }
        return null
    }

    /**
     * Whether the scrollables under the swipe's start point are all at their start, so that an
     * "up" swipe (finger dragging down) would pull to refresh instead of scrolling. Every
     * scrollable under the finger is considered, not just the innermost: a horizontal carousel
     * sitting at its first item must not stop a list around it from scrolling up. False when no
     * scrollable is reported there.
     */
    private fun atStartOfScrollable(accessibilityService: WhizAccessibilityService, swipe: ScrollGesture.Swipe): Boolean {
        val root = accessibilityService.getCurrentRootNode() ?: return false
        val scrollables = mutableListOf<AccessibilityNodeInfo>()
        collectScrollablesAt(root, swipe.startX.toInt(), swipe.startY.toInt(), scrollables)
        val canScrollBackward = scrollables.any { node ->
            node.actionList.any {
                it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD ||
                    it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
            }
        }
        return ScrollGesture.blockedAtStart("up", scrollables.isNotEmpty(), canScrollBackward)
    }

    private fun collectScrollablesAt(node: AccessibilityNodeInfo, x: Int, y: Int, out: MutableList<AccessibilityNodeInfo>) {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (node.isScrollable && node.isVisibleToUser && bounds.contains(x, y)) out.add(node)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectScrollablesAt(child, x, y, out)
        }
    }

    /**
     * Every node's class, text, description and bounds on the current screen, for telling whether
     * a swipe moved anything. Unlike [getUi] this leaves lastUiSnapshot alone.
     */
    private fun screenFingerprint(accessibilityService: WhizAccessibilityService): String? {
        val root = accessibilityService.getCurrentRootNode() ?: return null
        val sb = StringBuilder()
        walkTreeForDump(root, 0, interactableOnly = false, sb, mutableMapOf(), intArrayOf(0))
        return sb.toString()
    }

    /**
     * Poll the screen until it reads the same twice in a row AND no content-changed event has
     * arrived for [ScrollGesture.SETTLE_QUIET_MS], or [maxWaitMs] passes. Equal reads alone are
     * not proof: node reads come from a cache that is only refreshed by events, so two reads taken
     * while the content is still moving can both be stale. dispatchGesture only reports that the
     * swipe was sent, so comparing the settled tree is the only movement signal there is.
     */
    private suspend fun waitForScreenToSettle(accessibilityService: WhizAccessibilityService, maxWaitMs: Long): String? {
        val start = System.currentTimeMillis()
        var last = screenFingerprint(accessibilityService)
        while (System.currentTimeMillis() - start < maxWaitMs) {
            delay(SCROLL_SETTLE_POLL_MS)
            val current = screenFingerprint(accessibilityService)
            val quietForMs = android.os.SystemClock.uptimeMillis() - WhizAccessibilityService.lastContentChangeUptimeMs
            if (ScrollGesture.isSettled(sameAsLastRead = current == last, msSinceLastChange = quietForMs)) return current
            last = current
        }
        return last
    }

    /**
     * Insert text into an input field. If elementId is given, resolve it via the
     * last getUi snapshot. Otherwise target the input-focused editable, falling
     * back to the sole editable on screen.
     */
    suspend fun insertText(text: String, elementId: Int? = null, submit: Boolean = false): InsertTextResult {
        Log.i(TAG, "insertText called, elementId=$elementId, textLength=${text.length}, submit=$submit")
        trackAction("insertText: id=$elementId")
        val accessibilityService = WhizAccessibilityService.getInstance()
            ?: return InsertTextResult(
                success = false,
                elementId = elementId,
                error = accessibilityUnavailableMessage()
            )
        val root = accessibilityService.getCurrentRootNode()
            ?: return InsertTextResult(
                success = false,
                elementId = elementId,
                error = "No active window root available"
            )

        val target: AccessibilityNodeInfo = if (elementId != null) {
            val sig = lastUiSnapshot[elementId] ?: return InsertTextResult(
                success = false,
                elementId = elementId,
                error = "No element with id=$elementId in the last UI snapshot. Call agent_get_ui first."
            )
            resolveSignature(root, sig) ?: return InsertTextResult(
                success = false,
                elementId = elementId,
                error = "Element no longer present in the current UI. Call agent_get_ui again."
            )
        } else {
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.isEditable) {
                focused
            } else {
                val editables = mutableListOf<AccessibilityNodeInfo>()
                collectEditableNodes(root, editables)
                when (editables.size) {
                    1 -> editables[0]
                    0 -> return InsertTextResult(
                        success = false,
                        error = "No editable input field found on screen. Pass element_id to disambiguate."
                    )
                    else -> return InsertTextResult(
                        success = false,
                        error = "Multiple editable fields found (${editables.size}). Pass element_id to disambiguate."
                    )
                }
            }
        }

        return try {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val clearBundle = Bundle()
            clearBundle.putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                ""
            )
            target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearBundle)
            delay(200)
            val bundle = Bundle()
            bundle.putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text
            )
            val ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)
            if (ok) {
                val submitted = if (submit) {
                    delay(300) // Brief delay for text to settle before pressing Enter
                    performImeEnter(target)
                } else null
                InsertTextResult(
                    success = true,
                    elementId = elementId,
                    textSet = text,
                    submitted = submitted
                )
            } else InsertTextResult(
                success = false,
                elementId = elementId,
                error = "ACTION_SET_TEXT returned false"
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error inserting text", e)
            InsertTextResult(
                success = false,
                elementId = elementId,
                error = "Exception: ${e.message}"
            )
        }
    }

    /**
     * Press Enter / trigger the keyboard's IME action (Search, Go, Done, etc.) on the given node.
     * Uses ACTION_IME_ENTER on Android 11+ (API 30), falling back to KEYCODE_ENTER on older versions.
     */
    private fun performImeEnter(node: AccessibilityNodeInfo): Boolean {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        } else {
            try {
                Runtime.getRuntime().exec("input keyevent 66").waitFor() == 0
            } catch (e: Exception) {
                Log.w(TAG, "Failed to send KEYCODE_ENTER: ${e.message}")
                false
            }
        }
    }

    private fun walkTreeForDump(
        node: AccessibilityNodeInfo,
        depth: Int,
        interactableOnly: Boolean,
        sb: StringBuilder,
        signatures: MutableMap<Int, NodeSignature>,
        counter: IntArray
    ) {
        val isInteractable = node.isClickable || node.isLongClickable || node.isEditable
        val include = isInteractable || !interactableOnly
        if (include) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val className = node.className?.toString()?.substringAfterLast('.') ?: ""
            val text = node.text?.toString() ?: ""
            val desc = node.contentDescription?.toString() ?: ""
            val flags = buildList {
                if (node.isClickable) add("clickable")
                if (node.isLongClickable) add("long-clickable")
                if (node.isEditable) add("editable")
            }.joinToString(",")

            if (interactableOnly) {
                val id = counter[0]++
                signatures[id] = NodeSignature(
                    text = node.text?.toString(),
                    contentDescription = node.contentDescription?.toString(),
                    className = node.className?.toString(),
                    resourceId = node.viewIdResourceName,
                    bounds = Rect(bounds)
                )
                sb.appendLine("[$id] $className text=\"$text\" desc=\"$desc\" $flags bounds=$bounds")
            } else {
                val indent = "  ".repeat(depth)
                if (isInteractable) {
                    val id = counter[0]++
                    signatures[id] = NodeSignature(
                        text = node.text?.toString(),
                        contentDescription = node.contentDescription?.toString(),
                        className = node.className?.toString(),
                        resourceId = node.viewIdResourceName,
                        bounds = Rect(bounds)
                    )
                    sb.appendLine("$indent[$id] $className text=\"$text\" desc=\"$desc\" $flags bounds=$bounds")
                } else {
                    sb.appendLine("$indent$className text=\"$text\" desc=\"$desc\" bounds=$bounds")
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            walkTreeForDump(child, depth + 1, interactableOnly, sb, signatures, counter)
        }
    }

    private fun resolveSignature(root: AccessibilityNodeInfo, sig: NodeSignature): AccessibilityNodeInfo? {
        if (matchesSignature(root, sig)) return root
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = resolveSignature(child, sig)
            if (found != null) return found
        }
        return null
    }

    private fun matchesSignature(node: AccessibilityNodeInfo, sig: NodeSignature): Boolean {
        if (node.text?.toString() != sig.text) return false
        if (node.contentDescription?.toString() != sig.contentDescription) return false
        if (node.className?.toString() != sig.className) return false
        if (node.viewIdResourceName != sig.resourceId) return false
        val nodeBounds = Rect()
        node.getBoundsInScreen(nodeBounds)
        return nodeBounds == sig.bounds
    }

    private fun walkUpToClickable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node.parent
        while (current != null) {
            if (current.isClickable) return current
            current = current.parent
        }
        return null
    }

    private fun collectEditableNodes(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        if (node.isEditable) out.add(node)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectEditableNodes(child, out)
        }
    }

    // ========== WhatsApp Specific Functions ==========

    /**
     * Selects a WhatsApp chat and, on success, records how WhatsApp labels it (see [chatAliases])
     * and reports that label as [WhatsAppResult.chatNameOnScreen].
     */
    suspend fun selectWhatsAppChat(chatName: String): WhatsAppResult {
        val result = selectWhatsAppChatInternal(chatName)
        if (!result.success) return result
        val onScreen = WhizAccessibilityService.getInstance()?.let { awaitWhatsAppChatName(it) }
        rememberChatAlias("com.whatsapp", chatName, onScreen)
        return result.copy(chatNameOnScreen = onScreen)
    }

    private suspend fun selectWhatsAppChatInternal(chatName: String): WhatsAppResult {
        Log.i(TAG, "Attempting to select WhatsApp chat: $chatName")
        trackAction("selectWhatsAppChat: $chatName")

        try {
            // Auto-launch WhatsApp if not already open
            val launchResult = launchApp("WhatsApp", enableOverlay = true)
            if (!launchResult.success) {
                Log.e(TAG, "Failed to launch WhatsApp: ${launchResult.error}")
                return WhatsAppResult(
                    success = false,
                    action = "select_chat",
                    chatName = chatName,
                    error = "Failed to open WhatsApp: ${launchResult.error}"
                )
            }
            Log.i(TAG, "WhatsApp launched successfully")
            WhizAccessibilityService.getInstance()?.let {
                waitForAppReady(it, "com.whatsapp", maxWaitMs = currentToolDeadline()?.remainingMs() ?: 3000)
            }

            // Get accessibility service instance
            val accessibilityService = WhizAccessibilityService.getInstance()
            if (accessibilityService == null) {
                Log.e(TAG, "Accessibility service not available")
                logScreenAgentError(
                    reason = "accessibility_unavailable",
                    errorMessage = "Accessibility service not available for selectWhatsAppChat",
                    packageName = "com.whatsapp"
                )
                return WhatsAppResult(
                    success = false,
                    action = "select_chat",
                    chatName = chatName,
                    error = accessibilityUnavailableMessage()
                )
            }
            
            // Navigate to chat list by pressing back repeatedly
            // Try up to 6 times to reach the chat list
            var onChatList = false
            val maxBackAttempts = 6

            for (backAttempt in 1..maxBackAttempts) {
                val rootNode = accessibilityService.getCurrentRootNode()
                if (rootNode != null) {
                    val currentScreen = detectWhatsAppScreen(rootNode)
                    Log.i(TAG, "Back attempt $backAttempt: Current screen = $currentScreen")


                    if (currentScreen == WhatsAppScreen.CHAT_LIST) {
                        Log.i(TAG, "Reached chat list after $backAttempt back button(s)")
                        onChatList = true

                        // Check if search bar is visible, if not scroll to top
                        if (!isSearchBarVisible(rootNode)) {
                            Log.i(TAG, "Search bar not visible, scrolling to top")
                            rootNode.recycle()
                            scrollToTopOfChatList(accessibilityService)
                        } else {
                            Log.i(TAG, "Search bar is visible")
                            rootNode.recycle()
                        }
                        break
                    }

                    // Try to dismiss known dialogs before pressing back
                    if (currentScreen == WhatsAppScreen.UNKNOWN) {
                        if (isRunningUnderInstrumentation) {
                            // Tests only: record what the unrecognised screen was before backing out of it
                            dumpUIHierarchy(
                                rootNode,
                                "whatsapp_back_unknown_attempt$backAttempt",
                                "Unrecognised WhatsApp screen on back attempt $backAttempt",
                                expectedFailure = true
                            )
                        }
                        if (dismissWhatsAppNotificationDialog(rootNode)) {
                            rootNode.recycle()
                            // Poll until we're on a known screen (chat list) instead of hard wait
                            waitForWhatsAppReady(accessibilityService, WhatsAppScreen.CHAT_LIST, maxWaitMs = 5000)
                            continue  // Re-check screen after dismissal
                        }
                    }

                    rootNode.recycle()

                    // Not on chat list yet, press back
                    Log.i(TAG, "Not on chat list, pressing back button")
                    accessibilityService.performGlobalActionSafely(AccessibilityService.GLOBAL_ACTION_BACK)
                    waitForWhatsAppReady(accessibilityService, WhatsAppScreen.CHAT_LIST, maxWaitMs = 1500)
                } else {
                    Log.w(TAG, "Could not get root node on back attempt $backAttempt")
                    delay(500)
                }
            }

            if (!onChatList) {
                Log.e(TAG, "Failed to navigate to chat list after $maxBackAttempts back button presses")
                // Try to get UI dump for debugging
                val rootNode = accessibilityService.getCurrentRootNode()
                if (rootNode != null) {
                    dumpUIHierarchy(rootNode, "whatsapp_nav_to_chatlist_failed", "Failed to navigate to chat list after $maxBackAttempts attempts")
                    rootNode.recycle()
                } else {
                    logScreenAgentError(
                        reason = "whatsapp_nav_to_chatlist_failed",
                        errorMessage = "Failed to navigate to chat list after $maxBackAttempts attempts (no root node)",
                        packageName = "com.whatsapp"
                    )
                }
                return WhatsAppResult(
                    success = false,
                    action = "select_chat",
                    chatName = chatName,
                    error = "Could not navigate to WhatsApp chat list. Please ensure WhatsApp is open."
                )
            }
            
            // Try to find and click on the chat
            var success = false
            var attempts = 0
            val maxAttempts = 3
            var searchAttempted = false
            
            while (!success && attempts < maxAttempts) {
                attempts++
                Log.i(TAG, "Attempt $attempts to find chat: $chatName")
                
                // Get the root node
                val rootNode = accessibilityService.getCurrentRootNode()
                if (rootNode == null) {
                    Log.w(TAG, "Could not get root node")
                    // Wait a bit before retrying to get root node
                    delay(200)
                    continue
                }
                
                // Log the current activity to understand what screen we're on
                logCurrentScreen(rootNode)
                
                // First, try to find and click the chat in the main chat list
                val chatNodes = findChatNodes(rootNode, chatName)
                if (chatNodes.isNotEmpty()) {
                    Log.i(TAG, "Found ${chatNodes.size} nodes matching chat name")

                    // Try to click on each matching node until one succeeds
                    for (chatNode in chatNodes) {
                        // Use skipProfilePictures=true to avoid clicking on profile pictures
                        // which opens QuickContact popup instead of the chat
                        val clickableNode = findClickableParent(chatNode, skipProfilePictures = true)
                        if (clickableNode != null) {
                            Log.d(TAG, "Found clickable parent, attempting click...")
                            success = accessibilityService.clickNode(clickableNode)
                            Log.d(TAG, "Click result: $success")
                            
                            if (success) {
                                // Wait to verify we're in the chat
                                val inChat = waitForCondition(maxWaitMs = currentToolDeadline()?.remainingMs() ?: 5000) {
                                    val rootNode = accessibilityService.getRootNodeForPackage("com.whatsapp")
                                    if (rootNode != null) {
                                        val screen = detectWhatsAppScreen(rootNode)
                                        val isInChat = screen == WhatsAppScreen.INSIDE_CHAT
                                        rootNode.recycle()
                                        isInChat
                                    } else {
                                        false
                                    }
                                }

                                if (inChat) {
                                    // Clean up
                                    chatNodes.forEach { it.recycle() }
                                    rootNode.recycle()

                                    return WhatsAppResult(
                                        success = true,
                                        action = "select_chat",
                                        chatName = chatName
                                    )
                                } else {
                                    // Click succeeded but we're not in the chat (e.g., contact profile page opened)
                                    // Check for message_btn on contact profile page
                                    Log.w(TAG, "Click succeeded but not in chat - checking for contact profile message button")
                                    val profileRoot = accessibilityService.getCurrentRootNode()
                                    if (profileRoot != null) {
                                        // First check if we're already in the chat — newer WhatsApp versions may
                                        // take slightly longer to render the entry field, causing waitForCondition
                                        // to time out even though navigation succeeded.
                                        if (detectWhatsAppScreen(profileRoot) == WhatsAppScreen.INSIDE_CHAT) {
                                            Log.i(TAG, "Already in chat after waitForCondition timeout - newer WhatsApp rendered entry field late")
                                            profileRoot.recycle()
                                            chatNodes.forEach { it.recycle() }
                                            rootNode.recycle()
                                            return WhatsAppResult(
                                                success = true,
                                                action = "select_chat",
                                                chatName = chatName
                                            )
                                        }
                                        val messageBtnNodes = profileRoot.findAccessibilityNodeInfosByViewId("com.whatsapp:id/message_btn")
                                        if (messageBtnNodes != null && messageBtnNodes.isNotEmpty()) {
                                            Log.i(TAG, "Found message_btn on contact profile, clicking to open chat")
                                            val msgClicked = messageBtnNodes[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                            messageBtnNodes.forEach { it.recycle() }
                                            profileRoot.recycle()
                                            if (msgClicked) {
                                                val msgInChat = waitForCondition(maxWaitMs = currentToolDeadline()?.remainingMs() ?: 5000) {
                                                    val r = accessibilityService.getRootNodeForPackage("com.whatsapp")
                                                    if (r != null) {
                                                        val ic = detectWhatsAppScreen(r) == WhatsAppScreen.INSIDE_CHAT
                                                        r.recycle()
                                                        ic
                                                    } else false
                                                }
                                                if (msgInChat) {
                                                    chatNodes.forEach { it.recycle() }
                                                    rootNode.recycle()
                                                    return WhatsAppResult(
                                                        success = true,
                                                        action = "select_chat",
                                                        chatName = chatName
                                                    )
                                                }
                                            }
                                        } else {
                                            dumpUIHierarchy(profileRoot, "whatsapp_click_opened_wrong_screen", "Click succeeded but not in chat and no message_btn found after clicking '$chatName'")
                                            profileRoot.recycle()
                                        }
                                    }
                                    // Fall back to pressing back and retrying
                                    Log.w(TAG, "No message_btn found, pressing back to retry")
                                    accessibilityService.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                                    waitForWhatsAppReady(accessibilityService, maxWaitMs = 1000)
                                }
                            }
                            clickableNode.recycle()
                        }
                    }
                    
                    // Recycle nodes
                    chatNodes.forEach { it.recycle() }
                } else if (searchAttempted && chatNodes.isEmpty()) {
                    // Search was performed but text matching couldn't find a match.
                    // This happens for group chats where the search query differs from the display name.
                    // Fall back to clicking the first search result.
                    Log.i(TAG, "Text matching failed after search, trying to click first search result directly")
                    val firstResult = findFirstSearchResult(rootNode)
                    if (firstResult != null) {
                        val clicked = accessibilityService.clickNode(firstResult)
                        if (clicked) {
                            // Wait to verify we entered a chat
                            val inChat = waitForCondition(maxWaitMs = currentToolDeadline()?.remainingMs() ?: 2000) {
                                val checkRoot = accessibilityService.getRootNodeForPackage("com.whatsapp")
                                if (checkRoot != null) {
                                    val screen = detectWhatsAppScreen(checkRoot)
                                    val isInChat = screen == WhatsAppScreen.INSIDE_CHAT
                                    checkRoot.recycle()
                                    isInChat
                                } else {
                                    false
                                }
                            }

                            if (inChat) {
                                firstResult.recycle()
                                rootNode.recycle()

                                return WhatsAppResult(
                                    success = true,
                                    action = "select_chat",
                                    chatName = chatName
                                )
                            } else {
                                Log.w(TAG, "Clicked first search result but not in chat - pressing back to retry")
                                accessibilityService.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                                waitForWhatsAppReady(accessibilityService, maxWaitMs = 1000)
                            }
                        }
                        firstResult.recycle()
                    }
                } else if (!searchAttempted && attempts == 1) {
                    // If we couldn't find the chat on the first attempt, try searching
                    Log.i(TAG, "Chat not visible, attempting to search for: $chatName")

                    // Check if search is already active
                    val currentScreen = detectWhatsAppScreen(rootNode)
                    val searchSuccess = if (currentScreen == WhatsAppScreen.SEARCH_ACTIVE) {
                        Log.d(TAG, "Search already active, updating search text")
                        // Clear and enter new search text
                        updateSearchText(rootNode, chatName)
                    } else {
                        // Open search and enter text
                        performWhatsAppSearch(rootNode, chatName, accessibilityService)
                    }

                    searchAttempted = true

                    if (searchSuccess) {
                        Log.d(TAG, "Search performed, waiting for results...")
                        // Wait for search results to appear
                        waitForSearchResults(accessibilityService, chatName, maxWaitMs = 5000)

                    }
                }

                // Recycle root node
                rootNode.recycle()
                
                // Wait before retrying with exponential backoff
                val retryDelay = minOf(200L * (1L shl attempts), 1000L)
                delay(retryDelay)
            }
            
            Log.e(TAG, "Could not find or click on chat: $chatName after $attempts attempts")

            // UI dump for debugging — sample 5% (reduce to 1% at higher user volumes)
            if (Math.random() < 0.05) {
                val finalRootNode = accessibilityService.getCurrentRootNode()
                if (finalRootNode != null) {
                    dumpUIHierarchy(finalRootNode, "whatsapp_chat_not_found", "Could not find chat '$chatName' after $attempts attempts", expectedFailure = true)
                    finalRootNode.recycle()
                } else {
                    logScreenAgentError(
                        reason = "whatsapp_chat_not_found",
                        errorMessage = "Could not find chat '$chatName' after $attempts attempts (no root node)",
                        packageName = "com.whatsapp",
                        expectedFailure = true
                    )
                }
            }

            return WhatsAppResult(
                success = false,
                action = "select_chat",
                chatName = chatName,
                error = "Could not find contact or chat named '$chatName' in WhatsApp. Please verify the contact name and ask the user to confirm the exact spelling if needed."
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error selecting WhatsApp chat", e)
            logScreenAgentError(
                reason = "whatsapp_select_chat_error",
                errorMessage = "Exception selecting WhatsApp chat '$chatName': ${e.message}",
                packageName = "com.whatsapp"
            )
            return WhatsAppResult(
                success = false,
                action = "select_chat",
                chatName = chatName,
                error = "Error selecting chat: ${e.message}"
            )
        }
    }
    
    private fun findWhatsAppMessageInput(node: AccessibilityNodeInfo, results: MutableList<AccessibilityNodeInfo>, depth: Int = 0) {
        // Log node info for debugging
        if (depth == 0) {
            Log.d(TAG, "Starting search for WhatsApp input field...")
        }
        
        // Look for EditText nodes
        if (node.className == "android.widget.EditText") {
            val hintText = node.hintText?.toString() ?: ""
            val text = node.text?.toString() ?: ""
            val contentDesc = node.contentDescription?.toString() ?: ""
            
            // Get bounds to check position
            val rect = android.graphics.Rect()
            node.getBoundsInScreen(rect)
            val screenHeight = context.resources.displayMetrics.heightPixels
            
            Log.d(TAG, "Found EditText: hint='$hintText', text='$text', desc='$contentDesc', " +
                    "bounds=$rect (${rect.left},${rect.top},${rect.right},${rect.bottom})")
            
            // Just add any EditText we find for now to debug
            // We're only using this to get the position for the overlay
            if (rect.bottom > 0 && rect.right > 0) {  // Make sure it has valid bounds
                Log.d(TAG, "Adding EditText as potential input field for overlay positioning")
                results.add(node)
            }
        }
        
        // Recursively search children
        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                findWhatsAppMessageInput(child, results, depth + 1)
            }
        }
        
        if (depth == 0) {
            Log.d(TAG, "Finished search. Found ${results.size} EditText nodes")
        }
    }
    
    suspend fun draftWhatsAppMessage(message: String, previousText: String? = null, chatName: String? = null): DraftResult {
        Log.d(TAG, "Attempting to draft message in WhatsApp: $message, previousText: $previousText, chatName: $chatName")
        trackAction("draftWhatsAppMessage: ${message.take(30)}...")

        try {
            val accessibilityService = WhizAccessibilityService.getInstance()
            if (accessibilityService == null) {
                logScreenAgentError(
                    reason = "accessibility_unavailable",
                    errorMessage = "Accessibility service not available for draftWhatsAppMessage",
                    packageName = "com.whatsapp"
                )
                return DraftResult(
                    success = false,
                    message = message,
                    error = accessibilityUnavailableMessage()
                )
            }

            // Updating an existing draft (previousText given) while the right chat is already open:
            // skip the relaunch and the chat selection, as draftSMSMessage does. The server passes
            // the original request (often a phone number) again; isSameChat also accepts the alias
            // remembered when this chat was first selected, so the header name matches it.
            var navigated = false
            val chatBeforeLaunch = currentWhatsAppChatName(accessibilityService)
            val updatingInPlace = previousText != null && chatBeforeLaunch != null &&
                (chatName == null || isSameChat("com.whatsapp", chatName, chatBeforeLaunch))
            if (updatingInPlace) {
                Log.d(TAG, "Updating existing draft in place - already in chat: $chatBeforeLaunch")
                // Dismiss the existing overlay first so the new draft's visibility is a fresh signal
                // (otherwise displayed_text is read before the overlay re-renders).
                MessageDraftOverlayService.stop(context)
                awaitDraftOverlayGone()
            } else {
                // Auto-launch WhatsApp if not already open
                val launchResult = launchApp("WhatsApp", enableOverlay = true)
                if (!launchResult.success) {
                    Log.e(TAG, "Failed to launch WhatsApp: ${launchResult.error}")
                    return DraftResult(
                        success = false,
                        message = message,
                        error = "Failed to open WhatsApp: ${launchResult.error}"
                    )
                }
                Log.i(TAG, "WhatsApp launched successfully")
                waitForAppReady(accessibilityService, "com.whatsapp", maxWaitMs = currentToolDeadline()?.remainingMs() ?: 3000)

                // If chatName is provided, check if we need to navigate to that chat
                if (chatName != null) {
                    val currentChatName = currentWhatsAppChatName(accessibilityService)
                    if (!isSameChat("com.whatsapp", chatName, currentChatName)) {
                        Log.d(TAG, "Not in correct chat (current: $currentChatName, requested: $chatName). Auto-selecting chat...")
                        val selectResult = selectWhatsAppChat(chatName)
                        if (!selectResult.success) {
                            return DraftResult(
                                success = false,
                                message = message,
                                error = "Could not open chat '$chatName': ${selectResult.error}"
                            )
                        }
                        navigated = true
                        Log.d(TAG, "Successfully navigated to chat: $chatName")
                    } else {
                        Log.d(TAG, "Already in correct chat: $currentChatName")
                    }
                }
            }

            // Wait to ensure we're in a chat
            waitForCondition(maxWaitMs = currentToolDeadline()?.remainingMs() ?: 1000) {
                val rootNode = accessibilityService.getRootNodeForPackage("com.whatsapp")
                if (rootNode != null) {
                    val isInChat = detectWhatsAppScreen(rootNode) == WhatsAppScreen.INSIDE_CHAT
                    rootNode.recycle()
                    isInChat
                } else {
                    false
                }
            }

            // If we're on a contact profile page (has message_btn), click it to
            // open the chat before drafting. This is a WhatsApp-specific
            // precondition; the actual draft pipeline runs after.
            val preDraftRoot = accessibilityService.getCurrentRootNode()
            if (preDraftRoot != null) {
                val messageBtnNodes = preDraftRoot.findAccessibilityNodeInfosByViewId("com.whatsapp:id/message_btn")
                if (messageBtnNodes != null && messageBtnNodes.isNotEmpty()) {
                    Log.d(TAG, "On contact profile page, clicking message button to open chat")
                    messageBtnNodes[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    messageBtnNodes.forEach { it.recycle() }
                    waitForWhatsAppReady(accessibilityService, WhatsAppScreen.INSIDE_CHAT,
                        maxWaitMs = currentToolDeadline()?.remainingMs() ?: 5000)
                } else {
                    messageBtnNodes?.forEach { it.recycle() }
                }
                preDraftRoot.recycle()
            }

            // Report the chat as WhatsApp labels it, and remember that label for the request so a
            // later draft by number recognises this chat without re-selecting it.
            val onScreen = awaitWhatsAppChatName(accessibilityService)
            if (chatName != null) rememberChatAlias("com.whatsapp", chatName, onScreen)

            // Hand off to the shared draft pipeline with WhatsApp-specific lookups.
            return draftMessageCore(DraftCoreInput(
                targetPackage = "com.whatsapp",
                findInput = { root ->
                    val candidates = mutableListOf<AccessibilityNodeInfo>()
                    findWhatsAppMessageInput(root, candidates, 0)
                    val screenHeight = context.resources.displayMetrics.heightPixels
                    val best = if (candidates.size > 1) {
                        // Pick the candidate closest to 70% of screen height —
                        // biases toward the message input near the bottom, away
                        // from any search bar near the top.
                        candidates.minByOrNull { node ->
                            val rect = Rect()
                            node.getBoundsInScreen(rect)
                            Math.abs(rect.top - (screenHeight * 0.7)).toInt()
                        }
                    } else {
                        candidates.firstOrNull()
                    }
                    candidates.filter { it !== best }.forEach { it.recycle() }
                    best
                },
                findContainerTop = { root ->
                    // The accessibility-tree parent of the EditText may skip
                    // intermediate layout nodes, so look up known input-bar
                    // container resource IDs to get the full input area top
                    // (including attach/camera/mic buttons).
                    listOf(
                        "com.whatsapp:id/footer",
                        "com.whatsapp:id/edit_layout",
                        "com.whatsapp:id/text_entry_layout",
                    ).firstNotNullOfOrNull { id ->
                        val containers = root.findAccessibilityNodeInfosByViewId(id)
                        if (containers != null && containers.isNotEmpty()) {
                            val rect = Rect()
                            containers[0].getBoundsInScreen(rect)
                            containers.forEach { it.recycle() }
                            Log.d(TAG, "Found WhatsApp input container '$id': bounds=$rect")
                            rect.top
                        } else {
                            null
                        }
                    }
                },
                message = message,
                previousText = previousText,
                onInputNotFound = { root ->
                    dumpUIHierarchy(root, "whatsapp_input_not_found", "Could not find message input field in WhatsApp")
                },
            )).copy(chatRequested = chatName, chatNameOnScreen = onScreen, chatNavigated = navigated)

        } catch (e: Exception) {
            Log.e(TAG, "Error drafting WhatsApp message", e)
            logScreenAgentError(
                reason = "whatsapp_draft_error",
                errorMessage = "Exception drafting WhatsApp message: ${e.message}",
                packageName = "com.whatsapp"
            )
            return DraftResult(
                success = false,
                message = message,
                error = "Error drafting message: ${e.message}"
            )
        }
    }
    
    
    suspend fun sendWhatsAppMessage(message: String): WhatsAppResult {
        Log.d(TAG, "Attempting to send message in WhatsApp: $message")

        try {
            // Auto-launch WhatsApp if not already open
            val launchResult = launchApp("WhatsApp", enableOverlay = true)
            if (!launchResult.success) {
                Log.e(TAG, "Failed to launch WhatsApp: ${launchResult.error}")
                return WhatsAppResult(
                    success = false,
                    action = "send_message",
                    error = "Failed to open WhatsApp: ${launchResult.error}"
                )
            }
            Log.i(TAG, "WhatsApp launched successfully")
            WhizAccessibilityService.getInstance()?.let {
                waitForAppReady(it, "com.whatsapp", maxWaitMs = currentToolDeadline()?.remainingMs() ?: 3000)
            }

            val accessibilityService = WhizAccessibilityService.getInstance()
            if (accessibilityService == null) {
                logScreenAgentError("accessibility_unavailable", accessibilityUnavailableMessage(), "com.whatsapp")
                return WhatsAppResult(
                    success = false,
                    action = "send_message",
                    error = accessibilityUnavailableMessage()
                )
            }

            // Wait to ensure we're in a chat and UI is ready
            if (!waitForWhatsAppReady(accessibilityService, WhatsAppScreen.INSIDE_CHAT, maxWaitMs = currentToolDeadline()?.remainingMs() ?: 1500)) {
                Log.w(TAG, "Not in a WhatsApp chat after waiting")
            }

            val coreResult = sendDraftedMessageCore(SendCoreInput(
                targetPackage = "com.whatsapp",
                findInput = { root ->
                    val candidates = mutableListOf<AccessibilityNodeInfo>()
                    findEditTextNodes(root, candidates)
                    val first = candidates.firstOrNull()
                    candidates.filter { it !== first }.forEach { it.recycle() }
                    first
                },
                findSendButton = { root, input ->
                    // Preferred: WhatsApp's known resource ID.
                    val sendNodes = root.findAccessibilityNodeInfosByViewId("com.whatsapp:id/send")
                    if (sendNodes != null && sendNodes.isNotEmpty()) {
                        val first = sendNodes[0]
                        sendNodes.drop(1).forEach { it.recycle() }
                        first
                    } else {
                        // Fallback: peek the window. Catches version drift where
                        // WhatsApp changes the send button's resource ID.
                        findSendButtonByPeekingWindow(root, input)
                    }
                },
                message = message,
                onInputNotFound = { root ->
                    dumpUIHierarchy(root, "whatsapp_send_input_not_found", "Could not find message input field in sendWhatsAppMessage")
                },
                onSendButtonNotFound = { root ->
                    dumpUIHierarchy(root, "whatsapp_send_button_not_found", "Could not find or click send button in WhatsApp")
                },
            ))

            // External API: "send_message" only succeeds when we actually
            // sent. Core's partial-success (text drafted, no send button) is
            // a WhatsApp send failure.
            return if (coreResult.success && coreResult.sent) {
                WhatsAppResult(success = true, action = "send_message")
            } else {
                WhatsAppResult(
                    success = false,
                    action = "send_message",
                    error = coreResult.error ?: "Could not send WhatsApp message",
                )
            }

        } catch (e: Exception) {
            Log.e(TAG, "Error sending WhatsApp message", e)
            logScreenAgentError(
                reason = "whatsapp_send_error",
                errorMessage = "Exception sending WhatsApp message: ${e.message}",
                packageName = "com.whatsapp"
            )
            return WhatsAppResult(
                success = false,
                action = "send_message",
                error = "Error sending message: ${e.message}"
            )
        }
    }

    // ========== SMS Specific Functions ==========

    /**
     * Selects a Messages conversation and, on success, records how Messages labels it (see
     * [chatAliases]) and reports that label as [SMSResult.chatNameOnScreen].
     */
    suspend fun selectSMSChat(contactName: String): SMSResult {
        val result = selectSMSChatInternal(contactName)
        if (!result.success) return result
        val onScreen = WhizAccessibilityService.getInstance()?.let { awaitSMSContactName(it) }
        rememberChatAlias("com.google.android.apps.messaging", contactName, onScreen)
        return result.copy(chatNameOnScreen = onScreen)
    }

    private suspend fun selectSMSChatInternal(contactName: String): SMSResult {
        Log.i(TAG, "Attempting to select SMS chat: $contactName")
        trackAction("selectSMSChat: $contactName")

        try {
            // Auto-launch Messages app if not already open
            val launchResult = launchApp("Messages", enableOverlay = true)
            if (!launchResult.success) {
                Log.e(TAG, "Failed to launch Messages: ${launchResult.error}")
                return SMSResult(
                    success = false,
                    action = "select_chat",
                    contactName = contactName,
                    error = "Failed to open Messages: ${launchResult.error}"
                )
            }
            Log.i(TAG, "Messages app launched successfully")

            // Wait for accessibility service to become available (with retry logic)
            // This handles cases where the service is temporarily disconnected
            var accessibilityService = WhizAccessibilityService.getInstance()
            if (accessibilityService == null) {
                Log.w(TAG, "Accessibility service not immediately available, waiting up to 2 seconds...")
                pollUntil(
                    waitingFor = "accessibility service instance",
                    deadline = currentToolDeadline(),
                    ceilingMs = 2000,
                    initialDelayMs = 250,
                    maxIntervalMs = 250,
                    log = { Log.d(TAG, it) },
                    read = { WhizAccessibilityService.getInstance() },
                    success = { true },
                )
                accessibilityService = WhizAccessibilityService.getInstance()

                if (accessibilityService == null) {
                    Log.e(TAG, "Accessibility service not available after waiting 2 seconds")
                    logScreenAgentError(
                        reason = "accessibility_unavailable",
                        errorMessage = "Accessibility service not available for selectSMSChat after 2s retry",
                        packageName = "com.google.android.apps.messaging"
                    )
                    return SMSResult(
                        success = false,
                        action = "select_chat",
                        contactName = contactName,
                        error = accessibilityUnavailableMessage()
                    )
                }
            }

            // Navigate to conversation list by pressing back repeatedly
            // Try up to 6 times to reach the list
            var onConversationList = false
            val maxBackAttempts = 6

            for (backAttempt in 1..maxBackAttempts) {
                // Messages' first-run Google-account sheet sits over everything until answered.
                when (continueMessagesExpressSignIn(accessibilityService)) {
                    MessagesSignInSheet.CONTINUED -> continue
                    MessagesSignInSheet.REFUSED -> return SMSResult(
                        success = false,
                        action = "select_chat",
                        contactName = contactName,
                        error = MESSAGES_ACCOUNT_CHOICE_ERROR
                    )
                    MessagesSignInSheet.NOT_SHOWN -> {}
                }

                val rootNode = accessibilityService.getCurrentRootNode()
                if (rootNode != null) {
                    // Check if we're on the conversation list by looking for common indicators
                    // Most SMS apps have a search button or "New message" button on the main list
                    val searchButton = rootNode.findAccessibilityNodeInfosByText("Search")
                    val newMessageButton = rootNode.findAccessibilityNodeInfosByText("Start chat")
                    val hasListIndicators = (searchButton != null && searchButton.isNotEmpty()) ||
                                           (newMessageButton != null && newMessageButton.isNotEmpty())

                    searchButton?.forEach { it.recycle() }
                    newMessageButton?.forEach { it.recycle() }

                    if (hasListIndicators) {
                        Log.i(TAG, "Reached conversation list after $backAttempt back button(s)")
                        onConversationList = true
                        rootNode.recycle()
                        break
                    }

                    rootNode.recycle()

                    // Not on conversation list yet, press back
                    Log.i(TAG, "Not on conversation list, pressing back button")
                    accessibilityService.performGlobalActionSafely(AccessibilityService.GLOBAL_ACTION_BACK)
                    waitForScreen(accessibilityService, "Messages to settle after back", ceilingMs = 1000, success = treeSettled())
                } else {
                    Log.w(TAG, "Could not get root node on back attempt $backAttempt")
                    delay(500)
                }
            }

            if (!onConversationList) {
                Log.e(TAG, "Failed to navigate to conversation list after $maxBackAttempts back button presses")
                // Try to get UI dump for debugging
                val rootNode = accessibilityService.getCurrentRootNode()
                if (rootNode != null) {
                    dumpUIHierarchy(rootNode, "sms_nav_to_list_failed", "Failed to navigate to SMS conversation list after $maxBackAttempts attempts")
                    rootNode.recycle()
                } else {
                    logScreenAgentError(
                        reason = "sms_nav_to_list_failed",
                        errorMessage = "Failed to navigate to SMS conversation list after $maxBackAttempts attempts (no root node)",
                        packageName = "com.google.android.apps.messaging"
                    )
                }
                return SMSResult(
                    success = false,
                    action = "select_chat",
                    contactName = contactName,
                    error = "Could not navigate to SMS conversation list. Please ensure the SMS app is open."
                )
            }

            // Try to find and click on the conversation
            var success = false
            var attempts = 0
            val maxAttempts = 3
            var searchAttempted = false

            while (!success && attempts < maxAttempts) {
                attempts++
                Log.i(TAG, "Attempt $attempts to find conversation: $contactName")

                // Get the root node
                val rootNode = accessibilityService.getCurrentRootNode()
                if (rootNode == null) {
                    Log.w(TAG, "Could not get root node")
                    delay(200)
                    continue
                }

                // Try to find the conversation by contact name
                val contactNodes = rootNode.findAccessibilityNodeInfosByText(contactName)
                // Filter out EditText nodes (search fields) before checking if we found anything useful
                val nonEditTextNodes = contactNodes?.filter { it.className != "android.widget.EditText" } ?: emptyList()
                val skippedEditTextCount = (contactNodes?.size ?: 0) - nonEditTextNodes.size
                if (skippedEditTextCount > 0) {
                    Log.d(TAG, "Skipped $skippedEditTextCount EditText node(s) (likely search field)")
                }

                if (nonEditTextNodes.isNotEmpty()) {
                    Log.i(TAG, "Found ${nonEditTextNodes.size} non-EditText nodes matching contact name")

                    // Try to click on each matching node until one succeeds
                    for (contactNode in nonEditTextNodes) {
                        val clickableNode = findClickableParent(contactNode)
                        if (clickableNode != null) {
                            Log.d(TAG, "Found clickable parent, attempting click...")
                            success = accessibilityService.clickNode(clickableNode)
                            Log.d(TAG, "Click result: $success")

                            if (success) {
                                // Tapping a contact either opens the conversation or shows the
                                // contact's conversations list; wait for whichever appears.
                                waitForScreen(
                                    accessibilityService,
                                    "Messages conversation or conversations list after tapping '$contactName'",
                                    success = { root ->
                                        elementPresent("com.google.android.apps.messaging:id/zero_state_search_chat_header")(root) ||
                                            elementGone(SMS_SEARCH_BOX_ID)(root)
                                    },
                                )

                                // Check if we're on secondary search results screen
                                // (Google Messages shows this when clicking a contact shows their conversations)
                                val updatedRootNode = accessibilityService.getCurrentRootNode()
                                if (updatedRootNode != null) {
                                    // Look for "Conversations" header indicating secondary results
                                    val conversationsHeader = updatedRootNode.findAccessibilityNodeInfosByViewId(
                                        "com.google.android.apps.messaging:id/zero_state_search_chat_header"
                                    )

                                    if (conversationsHeader != null && conversationsHeader.isNotEmpty()) {
                                        Log.i(TAG, "✅ Found conversation header - on conversations list for contact")
                                        conversationsHeader.forEach { it.recycle() }

                                        // Find the conversations RecyclerView
                                        val conversationsResults = updatedRootNode.findAccessibilityNodeInfosByViewId(
                                            "com.google.android.apps.messaging:id/zero_state_search_chat_results"
                                        )

                                        if (conversationsResults != null && conversationsResults.isNotEmpty()) {
                                            Log.d(TAG, "Found conversations results container")

                                            // Find clickable conversation items
                                            val swipeableContainers = conversationsResults[0].findAccessibilityNodeInfosByViewId(
                                                "com.google.android.apps.messaging:id/swipeableContainer"
                                            )

                                            if (swipeableContainers != null && swipeableContainers.isNotEmpty()) {
                                                Log.d(TAG, "Found ${swipeableContainers.size} swipeable containers, clicking first...")
                                                val firstConversation = swipeableContainers[0]
                                                val clicked = accessibilityService.clickNode(firstConversation)

                                                swipeableContainers.forEach { it.recycle() }
                                                conversationsResults.forEach { it.recycle() }

                                                if (clicked) {
                                                    Log.i(TAG, "✅ Clicked first conversation in list")
                                                    waitForScreen(
                                                        accessibilityService,
                                                        "Messages conversation to open after tapping first conversation",
                                                        success = elementGone(SMS_SEARCH_BOX_ID),
                                                    )
                                                } else {
                                                    Log.w(TAG, "Failed to click first conversation")
                                                }
                                            } else {
                                                Log.w(TAG, "No swipeableContainer found in conversations results")
                                                conversationsResults.forEach { it.recycle() }
                                            }
                                        } else {
                                            Log.w(TAG, "Conversation header found but no results container")
                                        }
                                    } else {
                                        Log.d(TAG, "No conversation header found - may have opened directly or still in search")
                                    }

                                    updatedRootNode.recycle()
                                }

                                // Validate we actually opened a conversation (not still in search);
                                // the waits above already polled for the conversation screen.
                                val validationRootNode = accessibilityService.getCurrentRootNode()
                                if (validationRootNode != null) {
                                    // Check if we're still in search screen
                                    val searchBoxId = "com.google.android.apps.messaging:id/zero_state_search_box_auto_complete"
                                    val stillInSearch = validationRootNode.findAccessibilityNodeInfosByViewId(searchBoxId)

                                    if (stillInSearch != null && stillInSearch.isNotEmpty()) {
                                        Log.w(TAG, "Click succeeded but still in search screen - conversation not opened")
                                        stillInSearch.forEach { it.recycle() }
                                        validationRootNode.recycle()
                                        // Mark as not successful so outer loop retries
                                        success = false
                                    } else {
                                        // Successfully opened conversation
                                        Log.i(TAG, "Successfully opened conversation with $contactName")
                                        validationRootNode.recycle()

                                        // Clean up
                                        contactNodes.forEach { it.recycle() }
                                        rootNode.recycle()

                                        return SMSResult(
                                            success = true,
                                            action = "select_chat",
                                            contactName = contactName
                                        )
                                    }
                                } else {
                                    Log.w(TAG, "Could not validate conversation opened")
                                    success = false
                                }
                            }
                            clickableNode.recycle()
                        }
                    }

                    // Recycle nodes
                    contactNodes.forEach { it.recycle() }
                } else if (!searchAttempted && attempts == 1) {
                    // Recycle any EditText nodes we filtered out
                    contactNodes?.forEach { it.recycle() }

                    // If we couldn't find the contact on the first attempt, try searching
                    Log.i(TAG, "Contact not visible, attempting to search for: $contactName")

                    val searchSuccess = performSMSSearch(rootNode, contactName, accessibilityService)
                    searchAttempted = true

                    if (searchSuccess) {
                        Log.d(TAG, "Search performed, waiting for results...")
                        waitForScreen(
                            accessibilityService,
                            "Messages search results for '$contactName'",
                            success = smsSearchResultsPresent(),
                        )

                        // After search, click on the first search result
                        val searchResultRootNode = accessibilityService.getCurrentRootNode()
                        if (searchResultRootNode != null) {
                            Log.d(TAG, "Looking for search results to click...")

                            // Find the search results RecyclerView
                            // Try both IDs - zero_state_search_chat_results is used in modern Google Messages
                            val searchResultsIds = listOf(
                                "com.google.android.apps.messaging:id/zero_state_search_chat_results",
                                "com.google.android.apps.messaging:id/zero_state_search_results"
                            )
                            var searchResultsNodes: List<AccessibilityNodeInfo>? = null
                            for (searchResultsId in searchResultsIds) {
                                val nodes = searchResultRootNode.findAccessibilityNodeInfosByViewId(searchResultsId)
                                if (nodes != null && nodes.isNotEmpty()) {
                                    searchResultsNodes = nodes
                                    Log.d(TAG, "Found search results container with ID: $searchResultsId")
                                    break
                                }
                            }

                            if (searchResultsNodes != null && searchResultsNodes.isNotEmpty()) {
                                Log.d(TAG, "Found search results container")

                                // Find the first clickable item in search results
                                // Look for LinearLayout children that are clickable
                                val searchResultsContainer = searchResultsNodes[0]
                                val clickableItems = mutableListOf<AccessibilityNodeInfo>()
                                findClickableChildren(searchResultsContainer, clickableItems)

                                if (clickableItems.isNotEmpty()) {
                                    Log.d(TAG, "Found ${clickableItems.size} clickable search results, clicking first...")
                                    val firstResult = clickableItems[0]
                                    val clicked = accessibilityService.clickNode(firstResult)

                                    Log.d(TAG, "Click on first search result: $clicked")

                                    clickableItems.forEach { it.recycle() }

                                    if (clicked) {
                                        // Poll for the conversation to open instead of sleeping a fixed
                                        // 1.5s: on a slow device the single check fired before Messages
                                        // had rendered the conversation and we re-clicked the result.
                                        waitForScreen(
                                            accessibilityService,
                                            "Messages conversation to open after tapping result",
                                            success = elementGone(SMS_SEARCH_BOX_ID),
                                        )

                                        // Validate we opened a conversation
                                        val validationRootNode = accessibilityService.getCurrentRootNode()
                                        if (validationRootNode != null) {
                                            val searchBoxId = SMS_SEARCH_BOX_ID
                                            val stillInSearch = validationRootNode.findAccessibilityNodeInfosByViewId(searchBoxId)

                                            if (stillInSearch == null || stillInSearch.isEmpty()) {
                                                // Successfully opened conversation
                                                Log.i(TAG, "Successfully opened conversation from search results")
                                                validationRootNode.recycle()
                                                searchResultsNodes.forEach { it.recycle() }
                                                searchResultRootNode.recycle()
                                                rootNode.recycle()

                                                return SMSResult(
                                                    success = true,
                                                    action = "select_chat",
                                                    contactName = contactName
                                                )
                                            } else {
                                                // Still in search - might be showing conversations with this contact
                                                // Try clicking the first result again
                                                Log.w(TAG, "Still in search screen after clicking first result")
                                                Log.d(TAG, "Checking if we're in conversations view...")

                                                stillInSearch.forEach { it.recycle() }

                                                // Find search results again and click
                                                // After first click, results may be in zero_state_search_chat_results instead
                                                var searchResultsAgain = validationRootNode.findAccessibilityNodeInfosByViewId(
                                                    "com.google.android.apps.messaging:id/zero_state_search_chat_results"
                                                )

                                                if (searchResultsAgain == null || searchResultsAgain.isEmpty()) {
                                                    // Try the original results container
                                                    searchResultsAgain = validationRootNode.findAccessibilityNodeInfosByViewId(
                                                        "com.google.android.apps.messaging:id/zero_state_search_results"
                                                    )
                                                }

                                                if (searchResultsAgain != null && searchResultsAgain.isNotEmpty()) {
                                                    val clickableItemsAgain = mutableListOf<AccessibilityNodeInfo>()
                                                    findClickableChildren(searchResultsAgain[0], clickableItemsAgain)

                                                    if (clickableItemsAgain.isNotEmpty()) {
                                                        Log.d(TAG, "Found ${clickableItemsAgain.size} results, clicking first again...")
                                                        val clickedAgain = accessibilityService.clickNode(clickableItemsAgain[0])
                                                        clickableItemsAgain.forEach { it.recycle() }

                                                        if (clickedAgain) {
                                                            Log.d(TAG, "Clicked result again, waiting for conversation...")
                                                            waitForScreen(
                                                                accessibilityService,
                                                                "Messages conversation to open after second tap",
                                                                success = elementGone(SMS_SEARCH_BOX_ID),
                                                            )

                                                            // Final validation
                                                            val finalRootNode = accessibilityService.getCurrentRootNode()
                                                            if (finalRootNode != null) {
                                                                val finalSearchBox = finalRootNode.findAccessibilityNodeInfosByViewId(searchBoxId)

                                                                if (finalSearchBox == null || finalSearchBox.isEmpty()) {
                                                                    Log.i(TAG, "Successfully opened conversation after second click")
                                                                    finalRootNode.recycle()
                                                                    searchResultsAgain.forEach { it.recycle() }
                                                                    validationRootNode.recycle()
                                                                    searchResultsNodes.forEach { it.recycle() }
                                                                    searchResultRootNode.recycle()
                                                                    rootNode.recycle()

                                                                    return SMSResult(
                                                                        success = true,
                                                                        action = "select_chat",
                                                                        contactName = contactName
                                                                    )
                                                                } else {
                                                                    finalSearchBox.forEach { it.recycle() }
                                                                }
                                                                finalRootNode.recycle()
                                                            }
                                                        }
                                                    } else {
                                                        Log.w(TAG, "No clickable items found on second attempt")
                                                    }

                                                    searchResultsAgain.forEach { it.recycle() }
                                                }
                                            }
                                            validationRootNode.recycle()
                                        }
                                    }
                                } else {
                                    Log.w(TAG, "No clickable items found in search results")
                                }

                                searchResultsNodes.forEach { it.recycle() }
                            } else {
                                Log.w(TAG, "Search results container not found")
                            }

                            searchResultRootNode.recycle()
                        }
                    }
                }

                // Recycle root node
                rootNode.recycle()

                // Wait before retrying
                delay(500)
            }

            Log.e(TAG, "Could not find or click on conversation: $contactName after $attempts attempts")

            // UI dump for debugging — sample 5% (reduce to 1% at higher user volumes)
            if (Math.random() < 0.05) {
                val finalRootNode = accessibilityService.getCurrentRootNode()
                if (finalRootNode != null) {
                    dumpUIHierarchy(finalRootNode, "sms_chat_not_found", "Could not find SMS conversation '$contactName' after $attempts attempts", expectedFailure = true)
                    finalRootNode.recycle()
                } else {
                    logScreenAgentError(
                        reason = "sms_chat_not_found",
                        errorMessage = "Could not find SMS conversation '$contactName' after $attempts attempts (no root node)",
                        packageName = "com.google.android.apps.messaging",
                        expectedFailure = true
                    )
                }
            }

            return SMSResult(
                success = false,
                action = "select_chat",
                contactName = contactName,
                error = "Could not find contact or conversation named '$contactName' in SMS app. Please verify the contact name."
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error selecting SMS chat", e)
            logScreenAgentError(
                reason = "sms_select_chat_error",
                errorMessage = "Exception selecting SMS chat '$contactName': ${e.message}",
                packageName = "com.google.android.apps.messaging"
            )
            return SMSResult(
                success = false,
                action = "select_chat",
                contactName = contactName,
                error = "Error selecting chat: ${e.message}"
            )
        }
    }

    suspend fun draftSMSMessage(message: String, previousText: String? = null, contactName: String? = null): DraftResult {
        Log.d(TAG, "Attempting to draft SMS message: $message, previousText: $previousText, contactName: $contactName")
        trackAction("draftSMSMessage: ${message.take(30)}...")

        try {
            // Skip launching app when updating an existing draft - we're already in the correct conversation
            if (previousText != null) {
                Log.d(TAG, "Skipping app launch - updating existing draft, already in conversation")
            } else {
                // Auto-launch Messages app if not already open
                val launchResult = launchApp("Messages", enableOverlay = true)
                if (!launchResult.success) {
                    Log.e(TAG, "Failed to launch Messages: ${launchResult.error}")
                    return DraftResult(
                        success = false,
                        message = message,
                        error = "Failed to open Messages: ${launchResult.error}"
                    )
                }
                Log.i(TAG, "Messages app launched successfully")
                WhizAccessibilityService.getInstance()?.let {
                    waitForAppReady(it, "com.google.android.apps.messaging", maxWaitMs = currentToolDeadline()?.remainingMs() ?: 3000)
                }
            }

            val accessibilityService = WhizAccessibilityService.getInstance()
            if (accessibilityService == null) {
                logScreenAgentError(
                    reason = "accessibility_unavailable",
                    errorMessage = "Accessibility service not available for draftSMSMessage",
                    packageName = "com.google.android.apps.messaging"
                )
                return DraftResult(
                    success = false,
                    message = message,
                    error = accessibilityUnavailableMessage()
                )
            }

            // If contactName is provided, check if we need to navigate to that conversation
            // SKIP this check if previousText is provided - that means we're updating an existing draft
            // and we're already in the correct conversation
            var navigated = false
            if (contactName != null && previousText == null) {
                val currentContactName = currentSMSContactName(accessibilityService)
                // Normalized comparison plus remembered aliases (a request by number vs the saved
                // contact name in the header); see isSameChat.
                if (!isSameChat("com.google.android.apps.messaging", contactName, currentContactName)) {
                    Log.d(TAG, "Not in correct SMS conversation (current: $currentContactName, requested: $contactName). Auto-selecting contact...")
                    val selectResult = selectSMSChat(contactName)
                    if (!selectResult.success) {
                        return DraftResult(
                            success = false,
                            message = message,
                            error = "Could not open conversation with '$contactName': ${selectResult.error}"
                        )
                    }
                    navigated = true
                    Log.d(TAG, "Successfully navigated to SMS conversation: $contactName")
                } else {
                    Log.d(TAG, "Already in correct SMS conversation: $currentContactName")
                }
            } else if (previousText != null) {
                Log.d(TAG, "Skipping contact navigation check - updating existing draft (previousText provided)")

                // Dismiss the existing overlay first so we can find the actual input field
                Log.d(TAG, "Dismissing existing draft overlay before updating")
                MessageDraftOverlayService.stop(context)
                awaitDraftOverlayGone()
                Log.d(TAG, "Overlay dismissed, proceeding to find input field")
            }

            // Wait a bit to ensure we're in a conversation (shorter when updating since we're already there)
            delay(if (previousText != null) 300 else 800)

            // Bail out early if user is still in the SMS search screen (no
            // open conversation). Doing this here keeps the search-screen
            // check separate from the shared draft pipeline.
            val checkRoot = accessibilityService.getCurrentRootNode()
            if (checkRoot != null) {
                val searchBoxId = "com.google.android.apps.messaging:id/zero_state_search_box_auto_complete"
                val searchBoxNodes = checkRoot.findAccessibilityNodeInfosByViewId(searchBoxId)
                if (searchBoxNodes != null && searchBoxNodes.isNotEmpty()) {
                    Log.e(TAG, "Still in search screen - not in a conversation!")
                    searchBoxNodes.forEach { it.recycle() }
                    dumpUIHierarchy(checkRoot, "sms_stuck_in_search_screen", "Cannot draft message: still in search screen. Please select a contact first to open a conversation.")
                    checkRoot.recycle()
                    return DraftResult(
                        success = false,
                        message = message,
                        error = "Cannot draft message: still in search screen. Please select a contact first to open a conversation."
                    )
                }
                searchBoxNodes?.forEach { it.recycle() }
                checkRoot.recycle()
            }

            // Report the conversation as Messages labels it, and remember that label for the
            // request so a later draft by number recognises this conversation.
            val onScreen = awaitSMSContactName(accessibilityService)
            if (contactName != null) rememberChatAlias("com.google.android.apps.messaging", contactName, onScreen)

            // Hand off to the shared draft pipeline with SMS-specific lookups.
            return draftMessageCore(DraftCoreInput(
                targetPackage = "com.google.android.apps.messaging",
                findInput = { root -> smsFindBestInput(root, allowComposeFallback = previousText == null) },
                findContainerTop = { root -> smsFindContainerTopByParentWalk(root, allowComposeFallback = previousText == null) },
                message = message,
                previousText = previousText,
                onInputNotFound = { root ->
                    dumpUIHierarchy(root, "sms_input_not_found", "Could not find message input field in SMS app")
                },
            )).copy(chatRequested = contactName, chatNameOnScreen = onScreen, chatNavigated = navigated)

        } catch (e: Exception) {
            Log.e(TAG, "Error drafting SMS message", e)
            logScreenAgentError(
                reason = "sms_draft_error",
                errorMessage = "Exception drafting SMS message: ${e.message}",
                packageName = "com.google.android.apps.messaging"
            )
            return DraftResult(
                success = false,
                message = message,
                error = "Error drafting message: ${e.message}"
            )
        }
    }

    /**
     * SMS-specific input finder used by both the draft pipeline (initial find
     * before keyboard) and its post-keyboard re-find. Tries the traditional
     * Google Messages EditText by resource ID first; falls back to generic
     * EditText search with search-box filtering; finally falls back to a
     * Compose-UI heuristic (wide clickable view in the bottom third), only
     * when allowed.
     *
     * `allowComposeFallback=false` for the update-draft path: we just
     * dismissed the overlay, and the Compose-UI heuristic could pick up
     * stale views.
     */
    private fun smsFindBestInput(root: AccessibilityNodeInfo, allowComposeFallback: Boolean): AccessibilityNodeInfo? {
        val searchBoxId = "com.google.android.apps.messaging:id/zero_state_search_box_auto_complete"
        val composeMessageId = "com.google.android.apps.messaging:id/compose_message_text"

        // Path 1: by resource ID (traditional EditText).
        val byResourceId = root.findAccessibilityNodeInfosByViewId(composeMessageId)
        if (byResourceId != null && byResourceId.isNotEmpty()) {
            val first = byResourceId[0]
            byResourceId.drop(1).forEach { it.recycle() }
            Log.d(TAG, "smsFindBestInput: found via resource ID $composeMessageId")
            return first
        }

        // Path 2: generic EditText search, filtered to drop search boxes.
        val inputs = mutableListOf<AccessibilityNodeInfo>()
        findEditTextNodes(root, inputs)
        val filtered = inputs.filter { node ->
            val viewId = node.viewIdResourceName
            viewId != searchBoxId && !viewId.contains("search")
        }
        inputs.filter { it !in filtered }.forEach { it.recycle() }
        if (filtered.isNotEmpty()) {
            val best = filtered.maxByOrNull { node ->
                val rect = Rect()
                node.getBoundsInScreen(rect)
                rect.top // bottommost wins
            } ?: filtered.first()
            filtered.filter { it !== best }.forEach { it.recycle() }
            Log.d(TAG, "smsFindBestInput: found via EditText fallback (${filtered.size} candidate(s))")
            return best
        }

        if (!allowComposeFallback) {
            Log.w(TAG, "smsFindBestInput: no EditText and Compose fallback disabled")
            return null
        }

        // Path 3: Compose-UI heuristic — wide clickable view in bottom third.
        val clickables = mutableListOf<AccessibilityNodeInfo>()
        findClickableChildren(root, clickables)
        val screenHeight = context.resources.displayMetrics.heightPixels
        val screenWidth = context.resources.displayMetrics.widthPixels
        val bottomThirdStart = (screenHeight * 0.67).toInt()
        val composeCandidates = clickables.filter { node ->
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val width = rect.right - rect.left
            rect.top > bottomThirdStart &&
                width > (screenWidth * 0.4) &&
                (rect.bottom - rect.top) < 400
        }
        if (composeCandidates.isNotEmpty()) {
            val first = composeCandidates[0]
            clickables.filter { it !== first }.forEach { it.recycle() }
            Log.d(TAG, "smsFindBestInput: found via Compose-UI heuristic")
            return first
        }
        clickables.forEach { it.recycle() }
        return null
    }

    /**
     * SMS-specific container-top finder for the draft overlay. Walks up the
     * accessibility parents of the chosen input until a "reasonable" ancestor
     * is found — height within 3x of the input height. Returns null if no
     * suitable ancestor exists (core then falls back to inputRect.top).
     */
    private fun smsFindContainerTopByParentWalk(root: AccessibilityNodeInfo, allowComposeFallback: Boolean): Int? {
        val inputNode = smsFindBestInput(root, allowComposeFallback) ?: return null
        try {
            val inputRect = Rect().also { inputNode.getBoundsInScreen(it) }
            val inputHeight = inputRect.height()
            var current: AccessibilityNodeInfo? = inputNode.parent
            var depth = 0
            while (current != null && depth < 5) {
                val parentRect = Rect().also { current.getBoundsInScreen(it) }
                Log.d(TAG, "SMS parent walk depth $depth: bounds=$parentRect, height=${parentRect.height()}, inputHeight=$inputHeight")
                if (parentRect.height() <= inputHeight * 3 && parentRect.top < inputRect.top) {
                    val top = parentRect.top
                    Log.d(TAG, "Found SMS input container at depth $depth: bounds=$parentRect")
                    current.recycle()
                    return top
                }
                val next = current.parent
                current.recycle()
                current = next
                depth++
            }
            return null
        } finally {
            inputNode.recycle()
        }
    }

    suspend fun sendSMSMessage(message: String): SMSResult {
        Log.d(TAG, "Attempting to send SMS message: $message")

        try {
            // Skip launching app - sendSMSMessage is always called after a draft
            // was shown, so the Messages app should already be open in the correct
            // conversation.
            Log.d(TAG, "Skipping app launch - send is called after draft, app should already be in correct state")

            val accessibilityService = WhizAccessibilityService.getInstance()
            if (accessibilityService == null) {
                logScreenAgentError("accessibility_unavailable", accessibilityUnavailableMessage(), "com.google.android.apps.messaging")
                return SMSResult(
                    success = false,
                    action = "send_message",
                    error = accessibilityUnavailableMessage()
                )
            }

            // Let the Messages screen settle before reading the input/send button.
            waitForScreen(accessibilityService, "Messages screen to settle before send", ceilingMs = 1000, success = treeSettled())

            val coreResult = sendDraftedMessageCore(SendCoreInput(
                targetPackage = "com.google.android.apps.messaging",
                findInput = { root -> smsFindBestInput(root, allowComposeFallback = false) },
                findSendButton = { root, input ->
                    // Preferred: Google Messages' known content descriptions.
                    // Fallback: peek window (catches version drift / unlabeled buttons).
                    smsFindSendButton(root) ?: findSendButtonByPeekingWindow(root, input)
                },
                message = message,
                onInputNotFound = { root ->
                    dumpUIHierarchy(root, "sms_send_input_not_found", "Could not find message input field in sendSMSMessage")
                },
                onSendButtonNotFound = { root ->
                    dumpUIHierarchy(root, "sms_send_button_not_found", "Could not find or click send button in SMS app")
                },
            ))

            return if (coreResult.success && coreResult.sent) {
                SMSResult(success = true, action = "send_message")
            } else {
                SMSResult(
                    success = false,
                    action = "send_message",
                    error = coreResult.error ?: "Could not send SMS message",
                )
            }

        } catch (e: Exception) {
            Log.e(TAG, "Error sending SMS message", e)
            logScreenAgentError(
                reason = "sms_send_error",
                errorMessage = "Exception sending SMS message: ${e.message}",
                packageName = "com.google.android.apps.messaging"
            )
            return SMSResult(
                success = false,
                action = "send_message",
                error = "Error sending message: ${e.message}"
            )
        }
    }

    /**
     * Generic send-button finder used as a fallback when a per-app resource-ID
     * or content-description lookup misses, and as the primary lookup for the
     * generic draft+send flow in unknown messaging apps.
     *
     * The heuristic peeks at the window for a clickable node that looks like
     * a send button, in priority order:
     *   1. Clickable node in the same row as [input], right of [input],
     *      with contentDescription containing "send" or "submit".
     *   2. Any clickable node anywhere with contentDescription containing
     *      "send" or "submit".
     *   3. Rightmost clickable node in the same row as [input] (catches
     *      unlabeled icon-only send buttons).
     *
     * Returns a node the caller must recycle (a copy via `obtain`), or null
     * if no plausible candidate exists.
     */
    private fun findSendButtonByPeekingWindow(
        root: AccessibilityNodeInfo,
        input: AccessibilityNodeInfo,
    ): AccessibilityNodeInfo? {
        val inputRect = Rect().also { input.getBoundsInScreen(it) }
        val clickables = mutableListOf<AccessibilityNodeInfo>()
        findClickableChildren(root, clickables)

        // High-confidence send-button phrases, tried before the loose "send"
        // match. Phrase matching (e.g. "send message") cleanly excludes voice
        // buttons like "Record and send audio attachment", which merely contain
        // the word "send" and otherwise win the loose match (see bug 1333).
        // Mirrors the description set smsFindSendButton already trusts.
        val exactSendPhrases = listOf("send message", "send sms", "send mms", "send encrypted message")

        fun describesExact(node: AccessibilityNodeInfo): Boolean {
            val desc = node.contentDescription?.toString()?.lowercase() ?: return false
            return exactSendPhrases.any { desc.contains(it) }
        }

        // Voice/record buttons (e.g. Signal's "Record and send audio attachment")
        // contain "send" but are never the target of a text send. Excluding them
        // is always safe here — this flow only ever taps a text-send button — and
        // it lets the send-button poll keep waiting for the real send arrow to
        // render instead of settling for the voice button in the brief window
        // before Signal re-renders the input row (bug 1333 timing race).
        fun isVoiceOrRecord(node: AccessibilityNodeInfo): Boolean {
            val desc = node.contentDescription?.toString()?.lowercase() ?: return false
            return desc.contains("record") || desc.contains("audio") || desc.contains("voice")
        }

        fun describes(node: AccessibilityNodeInfo): Boolean {
            val desc = node.contentDescription?.toString()?.lowercase() ?: return false
            return (desc.contains("send") || desc.contains("submit")) && !isVoiceOrRecord(node)
        }

        fun verticallyInRow(node: AccessibilityNodeInfo): Boolean {
            val r = Rect().also { node.getBoundsInScreen(it) }
            return r.centerY() in (inputRect.top - 20)..(inputRect.bottom + 20)
        }

        // Priority 0: exact send-button phrase, same row first, then anywhere.
        var best = clickables.firstOrNull { describesExact(it) && verticallyInRow(it) }
            ?: clickables.firstOrNull { describesExact(it) }

        // Priority 1: described send button in the same row as the input.
        if (best == null) {
            best = clickables.firstOrNull { describes(it) && verticallyInRow(it) }
        }

        // Priority 2: any described send button anywhere.
        if (best == null) {
            best = clickables.firstOrNull { describes(it) }
        }

        // NOTE: deliberately no "rightmost clickable in the row" icon fallback.
        // Position can't distinguish the send arrow from the camera/attachment
        // icons that occupy the same far-right slot when the field is empty, and
        // such a fallback always returns *something*, short-circuiting the
        // send-button poll before the real send arrow renders (bug 1333). We only
        // click a node that *describes itself* as send/submit; if none appears,
        // the caller leaves the draft in the input for manual/agent send.

        clickables.filter { it !== best }.forEach { it.recycle() }
        if (best != null) {
            val r = Rect().also { best.getBoundsInScreen(it) }
            Log.d(TAG, "findSendButtonByPeekingWindow: candidate desc='${best.contentDescription}', bounds=$r")
        }
        return best
    }

    /**
     * SMS-specific send-button finder. Tries each known content description in
     * priority order. If the matching node is itself clickable, returns it;
     * otherwise walks up to the nearest clickable ancestor (up to 3 levels).
     */
    private fun smsFindSendButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val descriptions = listOf("Send message", "Send SMS", "Send MMS", "Send encrypted message")
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        for (desc in descriptions) {
            findNodesByContentDescription(root, desc, candidates)
            if (candidates.isNotEmpty()) break
        }
        if (candidates.isEmpty()) return null

        val first = candidates[0]
        candidates.drop(1).forEach { it.recycle() }

        if (first.isClickable) return first

        // Walk up to find clickable ancestor.
        var current: AccessibilityNodeInfo? = first.parent
        var attempts = 0
        while (current != null && !current.isClickable && attempts < 3) {
            val next = current.parent
            current.recycle()
            current = next
            attempts++
        }
        first.recycle()
        return if (current != null && current.isClickable) {
            current
        } else {
            current?.recycle()
            null
        }
    }

    // ========== Generic Draft/Send Functions ==========

    /**
     * Draft a message in an app we don't have specific tooling for (Signal,
     * Messenger, Telegram, Instagram, Discord, Slack, email compose, etc.).
     * No contact navigation: the app is assumed to be showing the chat already.
     *
     * Which app is decided by [DraftTarget.chooseDraftTarget]: the app named in
     * [app] (opened first), else for a redraft the app the current draft is in
     * (brought back to the front, and refused if it now shows another chat),
     * else the app in front. Never Whiz itself.
     *
     * Same draft pipeline as WhatsApp/SMS via [draftMessageCore]; lookups are
     * generic ([genericFindInput] for the input field, no per-app container
     * lookup so the overlay top sits at the input's top edge).
     */
    suspend fun draftGenericMessage(message: String, previousText: String? = null, app: String? = null): DraftResult {
        Log.d(TAG, "draftGenericMessage: message='${message.take(60)}...', previousText=$previousText, app=$app")
        trackAction("draftGenericMessage: ${message.take(30)}...")

        try {
            val accessibilityService = WhizAccessibilityService.getInstance()
                ?: return DraftResult(success = false, message = message, error = accessibilityUnavailableMessage())

            val decision = DraftTarget.chooseDraftTarget(
                namedApp = app,
                previousText = previousText,
                record = MessageDraftOverlayService.currentDraftRecord,
                foregroundPackage = WhizAccessibilityService.getCurrentPackageName(),
                selfPackage = context.packageName,
            )
            Log.d(TAG, "draftGenericMessage: target decision = $decision")

            val targetPackage: String
            when (decision) {
                is DraftTargetDecision.Fail ->
                    return DraftResult(success = false, message = message, error = decision.error)

                is DraftTargetDecision.ForegroundApp -> targetPackage = decision.packageName

                is DraftTargetDecision.NamedApp -> {
                    val launch = launchApp(decision.appName, enableOverlay = true)
                    val launchedPackage = launch.packageName
                    if (!launch.success || launchedPackage == null) {
                        // launchApp's error already lists the closest installed apps.
                        return DraftResult(
                            success = false,
                            message = message,
                            error = launch.error ?: "Could not open ${decision.appName}",
                        )
                    }
                    if (isWhizApp(launchedPackage)) {
                        return DraftResult(success = false, message = message, error = DraftTarget.ERROR_WHIZ_IN_FRONT)
                    }
                    if (!waitUntilInFront(launchedPackage)) {
                        return DraftResult(
                            success = false,
                            message = message,
                            error = "Opened ${appLabelFor(launchedPackage)} but it did not come to the front",
                        )
                    }
                    // A redraft that named the drafted app by some other name than its label
                    // ("signal messenger") lands here: it is still the same draft, so it still
                    // must be the same chat.
                    val record = MessageDraftOverlayService.currentDraftRecord
                    if (!previousText.isNullOrEmpty() && record != null && record.packageName == launchedPackage) {
                        val (check, onScreenTitle) = awaitSameChat(accessibilityService, record)
                        if (check == DraftTarget.ChatCheck.MISMATCH) {
                            return DraftResult(
                                success = false,
                                message = message,
                                error = DraftTarget.chatMismatchError(record.appLabel, record.chatTitle.orEmpty(), onScreenTitle),
                            )
                        }
                    }
                    awaitGenericInput(accessibilityService, launchedPackage)
                    targetPackage = launchedPackage
                }

                is DraftTargetDecision.DraftedApp -> {
                    val record = decision.record
                    if (!bringPackageToFront(record.packageName)) {
                        return DraftResult(
                            success = false,
                            message = message,
                            error = "Could not bring ${record.appLabel} back to the front",
                        )
                    }
                    val (check, onScreenTitle) = awaitSameChat(accessibilityService, record)
                    if (check == DraftTarget.ChatCheck.MISMATCH) {
                        return DraftResult(
                            success = false,
                            message = message,
                            error = DraftTarget.chatMismatchError(record.appLabel, record.chatTitle.orEmpty(), onScreenTitle),
                        )
                    }
                    awaitGenericInput(accessibilityService, record.packageName)
                    targetPackage = record.packageName
                }
            }

            Log.d(TAG, "draftGenericMessage: targeting package $targetPackage")

            return draftMessageCore(DraftCoreInput(
                targetPackage = targetPackage,
                findInput = { root -> genericFindInput(root) },
                readChatTitle = { root -> readTopBarTitle(root) },
                // No per-app container lookup. Core falls back to inputRect.top,
                // and adaptive sizing covers the keyboard-only case when the
                // input floats above the keyboard with a visible gap.
                findContainerTop = null,
                message = message,
                previousText = previousText,
                onInputNotFound = { root ->
                    Log.w(TAG, "draftGenericMessage: no text input found in $targetPackage")
                    dumpUIHierarchy(root, "generic_input_not_found", "Could not find text input in $targetPackage")
                },
            ))
        } catch (e: Exception) {
            Log.e(TAG, "Error drafting generic message", e)
            return DraftResult(success = false, message = message, error = "Error drafting message: ${e.message}")
        }
    }

    /**
     * Send the previously-drafted message (stored in [MessageDraftOverlayService.currentDraftMessage])
     * in the currently-foreground app. Best-effort: looks for the send button
     * via [findSendButtonByPeekingWindow] (clickable near the input row,
     * preferring "send"/"submit" content descriptions). If no plausible button
     * is found, returns a partial-success result — the text stays in the input
     * for the user to send manually rather than risk a wrong tap.
     */
    suspend fun sendGenericMessage(): SendResult {
        Log.d(TAG, "sendGenericMessage")
        trackAction("sendGenericMessage")

        try {
            val accessibilityService = WhizAccessibilityService.getInstance()
                ?: return SendResult(success = false, error = accessibilityUnavailableMessage())

            val draftMessage = MessageDraftOverlayService.currentDraftMessage
                ?: return SendResult(success = false, error = "No active draft to send")

            // Send where the draft was made, not wherever the user is now: they often tap into
            // Whiz between the draft and the send.
            val record = MessageDraftOverlayService.currentDraftRecord
            val targetPackage = DraftTarget.chooseSendPackage(
                record = record,
                foregroundPackage = WhizAccessibilityService.getCurrentPackageName(),
                selfPackage = context.packageName,
            ) ?: return SendResult(success = false, error = DraftTarget.ERROR_NOTHING_TO_SEND_IN)

            var chatVerified: Boolean? = null
            if (record != null) {
                if (!bringPackageToFront(record.packageName)) {
                    return SendResult(success = false, error = "Could not bring ${record.appLabel} back to the front")
                }
                val (check, onScreenTitle) = awaitSameChat(accessibilityService, record)
                if (check == DraftTarget.ChatCheck.MISMATCH) {
                    // Returned before the core runs: nothing is typed and the overlay stays up.
                    Log.w(TAG, "sendGenericMessage: drafted in '${record.chatTitle}' but ${record.packageName} shows '$onScreenTitle'; not sending")
                    return SendResult(
                        success = false,
                        sent = false,
                        error = DraftTarget.chatMismatchError(record.appLabel, record.chatTitle.orEmpty(), onScreenTitle),
                    )
                }
                chatVerified = check == DraftTarget.ChatCheck.MATCH
            }

            Log.d(TAG, "sendGenericMessage: targeting $targetPackage, draft length=${draftMessage.length}, chatVerified=$chatVerified")

            return sendDraftedMessageCore(SendCoreInput(
                targetPackage = targetPackage,
                findInput = { root -> genericFindInput(root) },
                findSendButton = { root, input -> findSendButtonByPeekingWindow(root, input) },
                message = draftMessage,
                onInputNotFound = { root ->
                    dumpUIHierarchy(root, "generic_send_input_not_found", "Could not find text input in $targetPackage during send")
                },
                onSendButtonNotFound = { root ->
                    Log.w(TAG, "sendGenericMessage: peek heuristic found no send button in $targetPackage; text drafted in input")
                    // Capture Whiz's view at poll-timeout so we can see whether the
                    // real send arrow ever rendered during the wait (bug 1333).
                    dumpUIHierarchy(root, "send_button_not_found", "Poll timed out without finding a non-voice send button; text left in input")
                },
            )).copy(chatVerified = chatVerified)
        } catch (e: Exception) {
            Log.e(TAG, "Error sending generic message", e)
            return SendResult(success = false, error = "Error sending message: ${e.message}")
        }
    }

    /** The app's launcher label ("Signal"), or the package name if it cannot be read. */
    private fun appLabelFor(packageName: String): String = try {
        val packageManager = context.packageManager
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(packageName, 0)).toString()
    } catch (e: Exception) {
        packageName
    }

    /**
     * Poll until [packageName] owns the active window. Capped at 5 s even when the tool has more
     * time left, so the rest of the draft or send still fits inside the server's wait.
     */
    private suspend fun waitUntilInFront(packageName: String): Boolean =
        waitForCondition(maxWaitMs = minOf(currentToolDeadline()?.remainingMs() ?: 3000L, 5000L)) {
            WhizAccessibilityService.getCurrentPackageName() == packageName
        }

    /**
     * Bring an already-known app back to the front and wait for it. Its launch intent resumes the
     * app's existing task, normally on the screen it was left on; callers that care which chat is
     * showing must check afterwards ([awaitSameChat]). Starts the bubble the same way
     * [launchApp] does, so listening carries on once Whiz leaves the front.
     */
    private suspend fun bringPackageToFront(packageName: String): Boolean {
        if (WhizAccessibilityService.getCurrentPackageName() == packageName) return true
        val intent = try {
            context.packageManager.getLaunchIntentForPackage(packageName)
        } catch (_: Exception) {
            null
        }
        if (intent == null) {
            Log.w(TAG, "bringPackageToFront: no launch intent for $packageName")
            return false
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        // Set the pending flag before launching so VoiceManager doesn't stop listening during the
        // transition (same order as launchApp).
        val wantBubble = !isWhizApp(packageName) && hasOverlayPermission()
        if (wantBubble) BubbleOverlayService.pendingStartTimestamp = System.currentTimeMillis()
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "bringPackageToFront: failed to launch $packageName", e)
            if (wantBubble) BubbleOverlayService.pendingStartTimestamp = 0L
            return false
        }
        if (wantBubble && !startBubbleOverlay()) BubbleOverlayService.pendingStartTimestamp = 0L

        val reached = waitUntilInFront(packageName)
        Log.d(TAG, "bringPackageToFront: $packageName in front = $reached")
        return reached
    }

    /**
     * Give a just-opened app a moment to show a message input. Returns either way; the draft core
     * reports a missing input itself.
     */
    private suspend fun awaitGenericInput(accessibilityService: WhizAccessibilityService, packageName: String) {
        waitForCondition(maxWaitMs = 2000, maxIntervalMs = 200) {
            val root = accessibilityService.getRootNodeForPackage(packageName) ?: return@waitForCondition false
            val input = if (root.packageName?.toString() == packageName) genericFindInput(root) else null
            val found = input != null
            input?.recycle()
            root.recycle()
            found
        }
    }

    /**
     * Is [record]'s app showing the chat the draft was made in? The title can lag the app coming
     * forward, so poll for a match before calling it a mismatch. Returns the verdict and the title
     * last read off the screen.
     */
    private suspend fun awaitSameChat(
        accessibilityService: WhizAccessibilityService,
        record: DraftRecord,
    ): Pair<DraftTarget.ChatCheck, String?> {
        if (record.chatTitle.isNullOrBlank()) return DraftTarget.ChatCheck.UNVERIFIED to null
        var onScreenTitle: String? = null
        var check = DraftTarget.ChatCheck.MISMATCH
        waitForCondition(maxWaitMs = 1500, maxIntervalMs = 200) {
            val root = accessibilityService.getRootNodeForPackage(record.packageName)
            // getRootNodeForPackage falls back to the active window when the package has none.
            onScreenTitle = root?.takeIf { it.packageName?.toString() == record.packageName }?.let { readTopBarTitle(it) }
            root?.recycle()
            check = DraftTarget.checkSameChat(record.chatTitle, onScreenTitle)
            check == DraftTarget.ChatCheck.MATCH
        }
        return check to onScreenTitle
    }

    /**
     * The chat title as best we can tell: the first text in the top band of the app's window
     * (see [DraftTarget.pickTopBarTitle]). Only `text` is read, not content descriptions, so icon
     * buttons in the top bar are skipped.
     */
    private fun readTopBarTitle(root: AccessibilityNodeInfo): String? {
        val window = Rect().also { root.getBoundsInScreen(it) }
        val bandBottom = window.top + window.height() / 6
        val texts = mutableListOf<DraftTarget.TopBarText>()

        fun collect(node: AccessibilityNodeInfo) {
            val rect = Rect().also { node.getBoundsInScreen(it) }
            // Children sit inside their parent, so nothing under a node that starts below the
            // band can be in it.
            if (rect.top > bandBottom) return
            val text = node.text?.toString()
            if (!text.isNullOrBlank() && !node.isEditable && node.isVisibleToUser) {
                texts.add(DraftTarget.TopBarText(text, rect.top, rect.left, rect.bottom))
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                collect(child)
                child.recycle()
            }
        }

        return try {
            collect(root)
            DraftTarget.pickTopBarTitle(texts, window.top, window.height())
        } catch (e: Exception) {
            Log.w(TAG, "readTopBarTitle: could not read top bar: ${e.message}")
            null
        }
    }

    /**
     * Generic input finder for unknown messaging apps. Prefers a focused
     * EditText; falls back to the bottommost EditText (typical for chat
     * inputs); falls back to a Compose-style heuristic (wide clickable view
     * in the bottom half) so apps using non-EditText inputs still work.
     */
    private fun genericFindInput(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val editTexts = mutableListOf<AccessibilityNodeInfo>()
        findEditTextNodes(root, editTexts)
        if (editTexts.isNotEmpty()) {
            val focused = editTexts.firstOrNull { it.isFocused }
            val best = focused ?: editTexts.maxByOrNull { node ->
                val rect = Rect().also { node.getBoundsInScreen(it) }
                rect.top
            }
            editTexts.filter { it !== best }.forEach { it.recycle() }
            return best
        }

        // No EditText found. Try the Compose-style heuristic: a wide clickable
        // view in the bottom half of the screen. openKeyboardAndWaitForIme
        // will detect this isn't an EditText and use the focus+click+delay+click
        // pattern automatically.
        val clickables = mutableListOf<AccessibilityNodeInfo>()
        findClickableChildren(root, clickables)
        val screenHeight = context.resources.displayMetrics.heightPixels
        val screenWidth = context.resources.displayMetrics.widthPixels
        val bottomHalfStart = (screenHeight * 0.5).toInt()
        val composeCandidates = clickables.filter { node ->
            val rect = Rect().also { node.getBoundsInScreen(it) }
            val width = rect.right - rect.left
            rect.top > bottomHalfStart &&
                width > (screenWidth * 0.4) &&
                (rect.bottom - rect.top) < 400
        }
        if (composeCandidates.isNotEmpty()) {
            val best = composeCandidates.first()
            clickables.filter { it !== best }.forEach { it.recycle() }
            return best
        }
        clickables.forEach { it.recycle() }
        return null
    }

    // ========== SMS Helper Functions ==========

    /**
     * Get the name of the current SMS contact if inside a conversation.
     * Returns null if not inside a conversation.
     */
    private fun getCurrentSMSContactName(rootNode: AccessibilityNodeInfo): String? {
        try {
            // Try multiple approaches to find the contact name

            // Approach 1: Look for top_app_bar_title_row in Google Messages
            // Try both the fully-qualified View resource ID and the bare Compose testTag,
            // since newer Messages versions use Jetpack Compose where testTags are exposed
            // without the package:id/ prefix.
            val topAppBarTitleIds = listOf(
                "com.google.android.apps.messaging:id/top_app_bar_title_row",
                "top_app_bar_title_row"
            )
            for (topAppBarTitleId in topAppBarTitleIds) {
                // findAccessibilityNodeInfosByViewId is a framework View search and never matches a
                // Compose testTag (the bare "top_app_bar_title_row" Messages exposes since its Compose
                // rewrite), so fall back to walking the tree and comparing viewIdResourceName.
                val topAppBarTitleNodes: MutableList<AccessibilityNodeInfo> =
                    rootNode.findAccessibilityNodeInfosByViewId(topAppBarTitleId)?.toMutableList() ?: mutableListOf()
                if (topAppBarTitleNodes.isEmpty()) {
                    findNodesByResourceId(rootNode, topAppBarTitleId, topAppBarTitleNodes)
                }
                if (topAppBarTitleNodes.isNotEmpty()) {
                    val titleRow = topAppBarTitleNodes[0]
                    // Find the TextView child that contains the contact name
                    val name = findTextInChildren(titleRow)
                    topAppBarTitleNodes.forEach { it.recycle() }
                    if (name != null && name.isNotEmpty()) {
                        Log.d(TAG, "Current SMS contact name (from $topAppBarTitleId): $name")
                        return name
                    }
                }
            }

            // Approach 2: Look for the toolbar title in Google Messages (legacy)
            val toolbarTitleId = "com.google.android.apps.messaging:id/toolbar_title"
            val toolbarTitleNodes = rootNode.findAccessibilityNodeInfosByViewId(toolbarTitleId)
            if (toolbarTitleNodes != null && toolbarTitleNodes.isNotEmpty()) {
                val name = toolbarTitleNodes[0].text?.toString()
                toolbarTitleNodes.forEach { it.recycle() }
                if (name != null && name.isNotEmpty()) {
                    Log.d(TAG, "Current SMS contact name (from toolbar_title): $name")
                    return name
                }
            }

            // Approach 3: Look for the conversation header
            val headerTitleId = "com.google.android.apps.messaging:id/conversation_title"
            val headerTitleNodes = rootNode.findAccessibilityNodeInfosByViewId(headerTitleId)
            if (headerTitleNodes != null && headerTitleNodes.isNotEmpty()) {
                val name = headerTitleNodes[0].text?.toString()
                headerTitleNodes.forEach { it.recycle() }
                if (name != null && name.isNotEmpty()) {
                    Log.d(TAG, "Current SMS contact name (from conversation_title): $name")
                    return name
                }
            }

            // Approach 4: Look for action bar title
            val actionBarId = "com.google.android.apps.messaging:id/action_bar_title"
            val actionBarNodes = rootNode.findAccessibilityNodeInfosByViewId(actionBarId)
            if (actionBarNodes != null && actionBarNodes.isNotEmpty()) {
                val name = actionBarNodes[0].text?.toString()
                actionBarNodes.forEach { it.recycle() }
                if (name != null && name.isNotEmpty()) {
                    Log.d(TAG, "Current SMS contact name (from action_bar_title): $name")
                    return name
                }
            }

            Log.d(TAG, "Could not determine current SMS contact name")
            return null
        } catch (e: Exception) {
            Log.e(TAG, "Error getting current SMS contact name", e)
            return null
        }
    }

    /**
     * Find text content in children of an accessibility node.
     * Used to extract contact name from Compose UI elements.
     */
    private fun findTextInChildren(node: AccessibilityNodeInfo): String? {
        // Check if this node has text
        val text = node.text?.toString()
        if (text != null && text.isNotEmpty()) {
            return text
        }

        // Recursively check children
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val childText = findTextInChildren(child)
            child.recycle()
            if (childText != null && childText.isNotEmpty()) {
                return childText
            }
        }

        return null
    }

    /**
     * Messages search results container, under either id Google Messages has used:
     * `zero_state_search_chat_results` (modern) or `zero_state_search_results`. Every results
     * wait must accept both; waiting on one alone burned 8 s of budget on a build using the
     * other (CI 2026-11-28).
     */
    private fun smsSearchResultsPresent(): (AccessibilityNodeInfo) -> Boolean = { root ->
        elementPresent("com.google.android.apps.messaging:id/zero_state_search_chat_results")(root) ||
            elementPresent("com.google.android.apps.messaging:id/zero_state_search_results")(root)
    }

    /** What became of Google Messages' first-run Google-account sheet, if it was up. */
    private enum class MessagesSignInSheet { NOT_SHOWN, CONTINUED, REFUSED }

    private fun isMessagesExpressSignInShowing(rootNode: AccessibilityNodeInfo): Boolean {
        val nodes = rootNode.findAccessibilityNodeInfosByViewId(MESSAGES_EXPRESS_SIGN_IN_LAYOUT_ID)
        val showing = nodes.isNotEmpty()
        nodes.forEach { it.recycle() }
        return showing
    }

    /** Account e-mails visible on the sheet (one row collapsed, every account once expanded). */
    private fun messagesSignInAccountEmails(rootNode: AccessibilityNodeInfo): List<String> {
        val nodes = rootNode.findAccessibilityNodeInfosByViewId(MESSAGES_ACCOUNT_EMAIL_ID)
        val emails = nodes.mapNotNull { it.text?.toString()?.trim() }.filter { it.contains("@") }
        nodes.forEach { it.recycle() }
        return emails
    }

    /**
     * Google Messages shows a "Welcome! Continue as <name>" Google-account sheet
     * (BugleExpressSignInActivity) the first time it runs, and again from the search screen until
     * it has been answered; it covers whatever Whiz was navigating to (seen 2026-11-28 on a fresh
     * device). The sheet shows only the selected account until its list is expanded, so this
     * expands it and counts: exactly one account on the device means Continue is the only sensible
     * answer and Whiz taps it; more than one is the user's choice and the tool fails instead.
     * Messages builds without the sheet never reach past the first check.
     */
    private suspend fun continueMessagesExpressSignIn(accessibilityService: WhizAccessibilityService): MessagesSignInSheet {
        var sawSheet = false
        try {
            val root = accessibilityService.getRootNodeForPackage(MESSAGES_PACKAGE) ?: return MessagesSignInSheet.NOT_SHOWN
            if (!isMessagesExpressSignInShowing(root)) {
                root.recycle()
                return MessagesSignInSheet.NOT_SHOWN
            }
            sawSheet = true
            val collapsedEmails = messagesSignInAccountEmails(root)
            Log.i(TAG, "Messages is showing its Google-account sheet (selected: ${collapsedEmails.firstOrNull()})")

            // Expand the account list so every account on the device is on screen.
            val selected = root.findAccessibilityNodeInfosByViewId(MESSAGES_SELECTED_ACCOUNT_ID)
            val expanded = selected.firstOrNull()?.let { accessibilityService.clickNode(it) } ?: false
            selected.forEach { it.recycle() }
            root.recycle()
            if (expanded) {
                waitForScreen(accessibilityService, "Messages account list to expand", ceilingMs = 1500, packageName = MESSAGES_PACKAGE, success = treeSettled())
            } else {
                Log.w(TAG, "Could not expand the Messages account list; counting the visible account only")
            }

            val expandedRoot = accessibilityService.getRootNodeForPackage(MESSAGES_PACKAGE)
            val emails = collapsedEmails + (expandedRoot?.let { messagesSignInAccountEmails(it) } ?: emptyList())
            if (!mayContinueAsSoleAccount(emails)) {
                val distinct = emails.map { it.lowercase() }.distinct().size
                Log.w(TAG, "Messages account sheet offers $distinct account(s); leaving the choice to the user")
                if (expandedRoot != null) {
                    dumpUIHierarchy(expandedRoot, "messages_sign_in_account_choice", "Messages account sheet offers $distinct account(s)", expectedFailure = true)
                    expandedRoot.recycle()
                }
                return MessagesSignInSheet.REFUSED
            }

            var buttons = expandedRoot?.findAccessibilityNodeInfosByViewId(MESSAGES_CONTINUE_AS_BUTTON_ID) ?: emptyList()
            if (buttons.isEmpty() && expandedRoot != null) {
                buttons = expandedRoot.findAccessibilityNodeInfosByText("Continue as")
            }
            val clicked = buttons.firstOrNull()?.let { accessibilityService.clickNode(it) } ?: false
            buttons.forEach { it.recycle() }
            expandedRoot?.recycle()
            if (!clicked) {
                Log.w(TAG, "Could not tap Continue on the Messages account sheet")
                return MessagesSignInSheet.REFUSED
            }
            Log.i(TAG, "Tapped Continue on the Messages account sheet (sole account ${emails.first()})")
            waitForScreen(accessibilityService, "Messages account sheet to close after Continue", packageName = MESSAGES_PACKAGE, success = elementGone(MESSAGES_EXPRESS_SIGN_IN_LAYOUT_ID))
            return MessagesSignInSheet.CONTINUED
        } catch (e: Exception) {
            Log.w(TAG, "Error handling the Messages account sheet: ${e.message}")
            return if (sawSheet) MessagesSignInSheet.REFUSED else MessagesSignInSheet.NOT_SHOWN
        }
    }

    private suspend fun performSMSSearch(rootNode: AccessibilityNodeInfo, searchQuery: String, accessibilityService: WhizAccessibilityService): Boolean {
        try {
            Log.i(TAG, "Attempting to open SMS search and search for: $searchQuery")

            // Look for the search button in Google Messages
            val searchButtonId = "com.google.android.apps.messaging:id/action_zero_state_search"

            // Try to find search button by ID
            val searchNodes = rootNode.findAccessibilityNodeInfosByViewId(searchButtonId)
            if (searchNodes != null && searchNodes.isNotEmpty()) {
                Log.d(TAG, "Found search button with ID: $searchButtonId")
                val clicked = accessibilityService.clickNode(searchNodes[0])
                searchNodes.forEach { it.recycle() }

                if (clicked) {
                    Log.d(TAG, "Clicked search button, waiting for search field...")
                    // Either the search screen, or Messages' first-run Google-account sheet in its place.
                    waitForScreen(
                        accessibilityService,
                        "Messages search field after tapping Search",
                        success = { root -> elementPresent(SMS_SEARCH_BOX_ID)(root) || isMessagesExpressSignInShowing(root) },
                    )
                    when (continueMessagesExpressSignIn(accessibilityService)) {
                        MessagesSignInSheet.REFUSED -> return false
                        MessagesSignInSheet.CONTINUED ->
                            waitForScreen(accessibilityService, "Messages search field after answering the account sheet", success = elementPresent(SMS_SEARCH_BOX_ID))
                        MessagesSignInSheet.NOT_SHOWN -> {}
                    }

                    // Now find the search input field and enter text
                    val searchRootNode = accessibilityService.getCurrentRootNode()
                    if (searchRootNode != null) {
                        val searchFieldEntered = enterSMSSearchText(searchRootNode, searchQuery)
                        searchRootNode.recycle()
                        return searchFieldEntered
                    }
                }
            } else {
                Log.w(TAG, "Could not find search button by ID: $searchButtonId")
            }

            // Alternative: Look for search by content description or text
            // IMPORTANT: Only click if the node belongs to the Messages app to avoid triggering Google Search
            val searchByDesc = rootNode.findAccessibilityNodeInfosByText("Search")
            if (searchByDesc != null && searchByDesc.isNotEmpty()) {
                for (node in searchByDesc) {
                    // Skip nodes that don't belong to the Messages app
                    val nodePackage = node.packageName?.toString() ?: ""
                    if (!nodePackage.contains("messaging") && !nodePackage.contains("com.google.android.apps.messaging")) {
                        Log.d(TAG, "Skipping search node from non-Messages package: $nodePackage")
                        continue
                    }

                    val clickableNode = if (node.isClickable) node else findClickableParent(node)
                    if (clickableNode != null) {
                        Log.d(TAG, "Found search button by text/description in Messages app")
                        val clicked = accessibilityService.clickNode(clickableNode)

                        if (clickableNode != node) {
                            clickableNode.recycle()
                        }

                        if (clicked) {
                            waitForScreen(accessibilityService, "Messages search field after tapping Search (by text)", success = elementPresent(SMS_SEARCH_BOX_ID))
                            val searchRootNode = accessibilityService.getCurrentRootNode()
                            if (searchRootNode != null) {
                                val searchFieldEntered = enterSMSSearchText(searchRootNode, searchQuery)
                                searchRootNode.recycle()
                                searchByDesc.forEach { it.recycle() }
                                return searchFieldEntered
                            }
                        }
                    }
                }
                searchByDesc.forEach { it.recycle() }
            }

            Log.w(TAG, "Could not find or click search button")
            return false

        } catch (e: Exception) {
            Log.e(TAG, "Error performing SMS search", e)
            return false
        }
    }

    private suspend fun enterSMSSearchText(rootNode: AccessibilityNodeInfo, searchQuery: String): Boolean {
        try {
            Log.d(TAG, "Looking for SMS search input field...")

            // Try to find the search field by specific resource ID first
            val searchFieldId = "com.google.android.apps.messaging:id/zero_state_search_box_auto_complete"
            val searchFieldNodes = rootNode.findAccessibilityNodeInfosByViewId(searchFieldId)

            if (searchFieldNodes != null && searchFieldNodes.isNotEmpty()) {
                Log.d(TAG, "Found search field by resource ID: $searchFieldId")
                val searchField = searchFieldNodes[0]

                // Set the search text
                val bundle = Bundle()
                bundle.putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    searchQuery
                )
                val textSet = searchField.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)

                if (textSet) {
                    Log.d(TAG, "Successfully entered search text: $searchQuery")

                    // Trigger search using ACTION_IME_ENTER (requires Android 11+)
                    Log.d(TAG, "Triggering IME action...")
                    delay(300) // Brief delay for text to be set

                    val imeActionPerformed = performImeEnter(searchField)
                    if (imeActionPerformed) {
                        Log.i(TAG, "✅ Successfully triggered IME action")
                    } else {
                        Log.w(TAG, "❌ IME action returned false")
                    }

                    searchFieldNodes.forEach { it.recycle() }

                    // Wait for search results to appear
                    val accessibilityService = WhizAccessibilityService.getInstance()
                    if (accessibilityService != null) {
                        val resultsAppeared = waitForScreen(
                            accessibilityService,
                            "Messages search results for '$searchQuery'",
                            packageName = "com.google.android.apps.messaging",
                            success = smsSearchResultsPresent(),
                        )
                        if (resultsAppeared) {
                            Log.i(TAG, "✅ Search results appeared")
                        } else {
                            Log.w(TAG, "Search results did not appear after IME_ENTER, trying KEYCODE_ENTER fallback...")

                            // Try sending KEYCODE_ENTER (keyevent 66) as a fallback
                            // Note: KEYCODE_SEARCH (84) triggers system-wide Google Search, so we use Enter instead
                            try {
                                val process = Runtime.getRuntime().exec("input keyevent 66")
                                process.waitFor()
                                Log.d(TAG, "Sent KEYCODE_ENTER (66) as fallback")

                                // Wait for results again
                                val resultsAppearedAfterKeycode = waitForScreen(
                                    accessibilityService,
                                    "Messages search results for '$searchQuery' after KEYCODE_ENTER",
                                    packageName = "com.google.android.apps.messaging",
                                    success = smsSearchResultsPresent(),
                                )

                                if (resultsAppearedAfterKeycode) {
                                    Log.i(TAG, "✅ Search results appeared after KEYCODE_ENTER fallback")
                                } else {
                                    Log.w(TAG, "Search results still not appearing after KEYCODE_ENTER")
                                }
                            } catch (e: Exception) {
                                Log.e(TAG, "Failed to send KEYCODE_ENTER: ${e.message}")
                            }
                        }
                    }

                    return true
                } else {
                    Log.w(TAG, "Failed to set search text via resource ID")
                    searchFieldNodes.forEach { it.recycle() }
                }
            }

            // Fallback: Find any EditText nodes (search field)
            Log.d(TAG, "Trying fallback: searching for any EditText nodes")
            val editTextNodes = mutableListOf<AccessibilityNodeInfo>()
            findEditTextNodes(rootNode, editTextNodes)

            if (editTextNodes.isNotEmpty()) {
                Log.d(TAG, "Found ${editTextNodes.size} EditText nodes, using first one for search")
                val searchField = editTextNodes[0]

                // Set the search text
                val bundle = Bundle()
                bundle.putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    searchQuery
                )
                val textSet = searchField.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)

                if (textSet) {
                    Log.d(TAG, "Successfully entered search text: $searchQuery (fallback path)")
                    editTextNodes.forEach { it.recycle() }

                    // Trigger search by sending KEYCODE_ENTER
                    // Note: KEYCODE_SEARCH (84) triggers system-wide Google Search, so we use Enter instead
                    Log.d(TAG, "Triggering search submission with KEYCODE_ENTER (fallback path)...")
                    delay(300)

                    try {
                        val process = Runtime.getRuntime().exec("input keyevent 66") // KEYCODE_ENTER
                        process.waitFor()
                        Log.d(TAG, "Sent KEYCODE_ENTER (66) - fallback")
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to send KEYCODE_ENTER: ${e.message}")
                        return false
                    }

                    // Wait for search results
                    Log.d(TAG, "Waiting for search results (fallback path)...")
                    val accessibilityService = WhizAccessibilityService.getInstance()
                    if (accessibilityService != null) {
                        val resultsAppeared = waitForScreen(
                            accessibilityService,
                            "Messages search results for '$searchQuery'",
                            packageName = "com.google.android.apps.messaging",
                            success = smsSearchResultsPresent(),
                        )

                        if (resultsAppeared) {
                            Log.d(TAG, "Search results appeared after KEYCODE_ENTER (fallback path)")
                        } else {
                            Log.w(TAG, "Search results did not appear after KEYCODE_ENTER (fallback path)")
                        }
                    } else {
                        Log.w(TAG, "Accessibility service not available (fallback path)")
                        delay(1000)
                    }

                    return true
                } else {
                    Log.w(TAG, "Failed to set search text")
                    editTextNodes.forEach { it.recycle() }
                }
            } else {
                Log.w(TAG, "Could not find search input field")
            }

            return false

        } catch (e: Exception) {
            Log.e(TAG, "Error entering SMS search text", e)
            return false
        }
    }

    // ========== YouTube Music Specific Functions ==========

    suspend fun playYouTubeMusicSong(
        query: String,
        contentType: String = "song"
    ): MusicActionResult {
        Log.d(TAG, "Playing on YouTube Music via deep link + accessibility: $query (contentType=$contentType)")
        trackAction("playYouTubeMusicSong: $query")

        try {
            val ytMusicPackage = "com.google.android.apps.youtube.music"

            // 1. Build deep link to YouTube Music search results
            val deepLinkUrl = "https://music.youtube.com/search?q=${Uri.encode(query)}"
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(deepLinkUrl)).apply {
                setPackage(ytMusicPackage)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            // 2. Start bubble overlay before launching (same pattern as launchApp)
            if (hasOverlayPermission()) {
                BubbleOverlayService.pendingStartTimestamp = System.currentTimeMillis()
            }

            context.startActivity(intent)

            // Start overlay if permission granted
            if (hasOverlayPermission()) {
                startBubbleOverlay()
            }

            // 3. Wait for YouTube Music to be in foreground
            val accessibilityService = WhizAccessibilityService.getInstance()
            if (accessibilityService == null) {
                logScreenAgentError(
                    reason = "accessibility_unavailable",
                    errorMessage = "Accessibility service not available for playYouTubeMusicSong",
                    packageName = ytMusicPackage
                )
                return MusicActionResult(
                    success = false,
                    action = "play_song",
                    query = query,
                    error = accessibilityUnavailableMessage()
                )
            }

            val appReady = waitForAppReady(
                accessibilityService = accessibilityService,
                packageName = ytMusicPackage,
                maxWaitMs = currentToolDeadline()?.remainingMs() ?: 5000
            )

            if (!appReady) {
                val dumpRoot = accessibilityService.getCurrentRootNode()
                if (dumpRoot != null) {
                    dumpUIHierarchy(dumpRoot, "ytmusic_app_not_ready", "YouTube Music did not become ready in time")
                    dumpRoot.recycle()
                } else {
                    logScreenAgentError("ytmusic_app_not_ready", "YouTube Music did not become ready in time", "com.google.android.apps.youtube.music")
                }
                return MusicActionResult(
                    success = false,
                    action = "play_song",
                    query = query,
                    error = "YouTube Music did not become ready in time"
                )
            }

            // 4. Wait for search results to load and click the first result. Bounded by the
            //    tool's budget: the deep link's search page can take well over 8s on a slow
            //    device, and the poll can tell "still loading" from "no matching row".
            val clickResult = waitForAndClickPlayButton(
                accessibilityService = accessibilityService,
                contentType = contentType,
            )

            if (!clickResult.clicked) {
                // If the ANR overlay is still up at dump time, dismiss it once and
                // re-grab the root so the dump captures YT Music's real state — giving
                // the autofix-feedback loop a useful tree instead of just the dialog.
                var dumpRoot = accessibilityService.getCurrentRootNode()
                if (dumpRoot != null && dismissSystemAnrDialogIfPresent(dumpRoot)) {
                    dumpRoot.recycle()
                    delay(500)
                    dumpRoot = accessibilityService.getCurrentRootNode()
                }
                if (dumpRoot != null) {
                    dumpUIHierarchy(dumpRoot, "ytmusic_play_deeplink_no_result", "Deep link search loaded but could not find/click result for: $query")
                    dumpRoot.recycle()
                }
                return MusicActionResult(
                    success = false,
                    action = "play_song",
                    query = query,
                    error = "Could not find search result to click after deep link"
                )
            }

            // 5. Verify playback started
            val isSongType = contentType.lowercase() in listOf("song", "video")
            if (isSongType) {
                // For songs/videos, wait for the mini player to show the playing title. Ceiling
                // 5s: a track that never starts should still be reported, not waited out.
                waitForScreen(
                    accessibilityService,
                    "YT Music mini player to show a title after clicking '$query'",
                    ceilingMs = 5000,
                    success = { getMiniPlayerTitle(it) != null },
                )
                val verifyRoot = accessibilityService.getCurrentRootNode()
                var nowPlaying: String? = null
                var nowPlayingArtist: String? = null
                if (verifyRoot != null) {
                    nowPlaying = getMiniPlayerTitle(verifyRoot)
                    nowPlayingArtist = getMiniPlayerArtist(verifyRoot)
                    verifyRoot.recycle()
                }

                return MusicActionResult(
                    success = true,
                    action = "play_song",
                    query = query,
                    nowPlaying = nowPlaying ?: clickResult.clickedTitle ?: query,
                    // Prefer the artist actually showing in the player; fall back to the clicked row's byline.
                    nowPlayingArtist = nowPlayingArtist ?: clickResult.clickedArtist
                )
            } else {
                // For albums/playlists/artists, clicking opens the page — playback may not start immediately
                return MusicActionResult(
                    success = true,
                    action = "play_song",
                    query = query,
                    nowPlaying = clickResult.clickedTitle ?: query,
                    nowPlayingArtist = clickResult.clickedArtist
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error playing YouTube Music via deep link", e)
            logScreenAgentError(
                reason = "ytmusic_play_error",
                errorMessage = "Exception playing YouTube Music '$query': ${e.message}",
                packageName = "com.google.android.apps.youtube.music"
            )
            return MusicActionResult(
                success = false,
                action = "play_song",
                query = query,
                error = "Failed to play via deep link: ${e.message}"
            )
        }
    }

    suspend fun queueYouTubeMusicSong(query: String): MusicActionResult {
        Log.d(TAG, "Queueing on YouTube Music via deep link + accessibility: $query")
        trackAction("queueYouTubeMusicSong: $query")

        try {
            val ytMusicPackage = "com.google.android.apps.youtube.music"

            // Load search results via deep link — same path as playYouTubeMusicSong. This
            // replaces the old launch → press-back-past-Now-Playing → type-into-field → IME
            // Enter flow, which could land on a stale results page from a previous search and
            // silently queue the wrong song (Enter reported true but never re-ran the search).
            val deepLinkUrl = "https://music.youtube.com/search?q=${Uri.encode(query)}"
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(deepLinkUrl)).apply {
                setPackage(ytMusicPackage)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            if (hasOverlayPermission()) {
                BubbleOverlayService.pendingStartTimestamp = System.currentTimeMillis()
            }

            context.startActivity(intent)

            if (hasOverlayPermission()) {
                startBubbleOverlay()
            }

            val accessibilityService = WhizAccessibilityService.getInstance()
            if (accessibilityService == null) {
                logScreenAgentError(
                    reason = "accessibility_unavailable",
                    errorMessage = "Accessibility service not available for queueYouTubeMusicSong",
                    packageName = ytMusicPackage
                )
                return MusicActionResult(
                    success = false,
                    action = "queue_song",
                    query = query,
                    error = accessibilityUnavailableMessage()
                )
            }

            // Bounded by the tool's budget: this can cold-launch YT Music, and slow cold-start /
            // network handoff blew past the old 8s. Intelligent wait returns as soon as it foregrounds.
            val appReady = waitForAppReady(
                accessibilityService = accessibilityService,
                packageName = ytMusicPackage,
                maxWaitMs = currentToolDeadline()?.remainingMs() ?: 8000
            )

            if (!appReady) {
                val dumpRoot = accessibilityService.getCurrentRootNode()
                if (dumpRoot != null) {
                    dumpUIHierarchy(dumpRoot, "ytmusic_app_not_ready", "YouTube Music did not become ready in time")
                    dumpRoot.recycle()
                } else {
                    logScreenAgentError("ytmusic_app_not_ready", "YouTube Music did not become ready in time", ytMusicPackage)
                }
                return MusicActionResult(
                    success = false,
                    action = "queue_song",
                    query = query,
                    error = "YouTube Music did not become ready in time"
                )
            }

            // Deep link needs time to load the search page; wait for the results list
            // (filter chips) rather than a fixed delay.
            val searchResultsReady = waitForSearchResultsToLoad(accessibilityService)
            if (!searchResultsReady) {
                Log.w(TAG, "Search results did not load in time after deep link")
            }

            // Make sure we're on the "YT Music" tab (not Library or Downloads)
            val tabRootNode = accessibilityService.getCurrentRootNode()
            if (tabRootNode != null) {
                val ytMusicTabClicked = ensureYTMusicTabSelected(tabRootNode, accessibilityService)
                if (ytMusicTabClicked) {
                    Log.d(TAG, "Switched to YT Music tab for queueing")
                    waitForScreen(accessibilityService, "YT Music tab content to settle", ceilingMs = 1000, success = treeSettled())
                }
                tabRootNode.recycle()
            }

            // Open the Action menu on a row that matches the query. The filter chips above can
            // belong to the PREVIOUS search (the deep link lands on the old page first), so this
            // polls (within the tool's budget) for a matching row instead of taking the first
            // song row on screen.
            val menu = waitForAndOpenContextMenu(accessibilityService, query = query)

            if (!menu.opened) {
                // Dump UI for debugging (the openYouTubeMusicContextMenu already dumps, but this captures the full state)
                val debugRoot = accessibilityService.getCurrentRootNode()
                if (debugRoot != null) {
                    dumpUIHierarchy(debugRoot, "ytmusic_queue_no_context_menu", "No song result matching '$query' to open the context menu on")
                    debugRoot.recycle()
                }
                return MusicActionResult(
                    success = false,
                    action = "queue_song",
                    query = query,
                    error = "No search result matching '$query' appeared to add to the queue"
                )
            }

            // Poll for "Add to queue" option to appear and click it
            val queueSuccess = waitForAndClickAddToQueue(accessibilityService)

            return if (queueSuccess) {
                MusicActionResult(
                    success = true,
                    action = "queue_song",
                    query = query,
                    nowPlaying = menu.title,
                    nowPlayingArtist = menu.artist
                )
            } else {
                // Note: waitForAndClickAddToQueue already dumps UI when it fails
                MusicActionResult(
                    success = false,
                    action = "queue_song",
                    query = query,
                    error = "Could not find 'Add to queue' option in menu"
                )
            }

        } catch (e: Exception) {
            Log.e(TAG, "Error queueing YouTube Music song", e)
            logScreenAgentError(
                reason = "ytmusic_queue_error",
                errorMessage = "Exception queueing YouTube Music song '$query': ${e.message}",
                packageName = "com.google.android.apps.youtube.music"
            )
            return MusicActionResult(
                success = false,
                action = "queue_song",
                query = query,
                error = "Error queueing song: ${e.message}"
            )
        }
    }

    /**
     * Pause or resume YouTube Music playback via media key event.
     * This function toggles between playing and paused states.
     */
    suspend fun pauseYouTubeMusic(): MusicActionResult {
        Log.d(TAG, "Toggling YouTube Music playback via media key event")
        trackAction("pauseYouTubeMusic")

        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val wasPlaying = audioManager.isMusicActive

            // Dispatch MEDIA_PLAY_PAUSE key event (down + up)
            audioManager.dispatchMediaKeyEvent(
                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            )
            audioManager.dispatchMediaKeyEvent(
                KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            )

            // Wait for the playback state to flip (ceiling 1s), rather than reading it after a guess
            pollUntil(
                waitingFor = "media playback state to flip after KEYCODE_MEDIA_PLAY_PAUSE",
                deadline = currentToolDeadline(),
                ceilingMs = 1000,
                log = { Log.d(TAG, it) },
                read = { Unit },
                success = { audioManager.isMusicActive != wasPlaying },
            )

            val isNowPlaying = audioManager.isMusicActive
            val newState = if (isNowPlaying) "playing" else "paused"

            Log.d(TAG, "Media key dispatched, wasPlaying=$wasPlaying, newState=$newState")

            return MusicActionResult(
                success = true,
                action = "pause_music",
                nowPlaying = newState
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error toggling playback via media key", e)
            return MusicActionResult(
                success = false,
                action = "pause_music",
                error = "Failed to toggle playback: ${e.message}"
            )
        }
    }

    /**
     * Recursively search for a play/pause button by content description.
     */
    private fun findPlayPauseButtonRecursive(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val contentDesc = node.contentDescription?.toString() ?: ""
        if ((contentDesc.contains("Pause video", ignoreCase = true) ||
             contentDesc.contains("Play video", ignoreCase = true)) && node.isClickable) {
            return AccessibilityNodeInfo.obtain(node)
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findPlayPauseButtonRecursive(child)
            child.recycle()
            if (found != null) {
                return found
            }
        }
        return null
    }

    // ========== Google Maps Functions ==========

    suspend fun searchGoogleMapsLocation(address: String): MapsActionResult {
        Log.d(TAG, "Attempting to search for location in Google Maps: $address")
        trackAction("searchGoogleMapsLocation: $address")

        try {
            // Launch Google Maps with geo: intent directly to search results
            val launchResult = launchGoogleMapsSearch(address)
            if (!launchResult.success) {
                return MapsActionResult(
                    success = false,
                    action = "search_location",
                    location = address,
                    error = "Failed to open Google Maps: ${launchResult.error}"
                )
            }
            Log.i(TAG, "Google Maps geo: search launched for: $address")

            val accessibilityService = WhizAccessibilityService.getInstance()
            if (accessibilityService == null) {
                logScreenAgentError(
                    reason = "accessibility_unavailable",
                    errorMessage = "Accessibility service not available for searchGoogleMapsLocation",
                    packageName = "com.google.android.apps.maps"
                )
                return MapsActionResult(
                    success = false,
                    action = "search_location",
                    location = address,
                    error = accessibilityUnavailableMessage()
                )
            }

            // Wait for Maps to be in foreground
            val appReady = waitForAppReady(
                accessibilityService = accessibilityService,
                packageName = "com.google.android.apps.maps",
                maxWaitMs = currentToolDeadline()?.remainingMs() ?: 5000
            )
            if (!appReady) {
                val dumpRoot = accessibilityService.getCurrentRootNode()
                if (dumpRoot != null) {
                    dumpUIHierarchy(dumpRoot, "gmaps_app_not_ready", "Google Maps did not become ready in time")
                    dumpRoot.recycle()
                } else {
                    logScreenAgentError("gmaps_app_not_ready", "Google Maps did not become ready in time", "com.google.android.apps.maps")
                }
                return MapsActionResult(
                    success = false,
                    action = "search_location",
                    location = address,
                    error = "Google Maps did not become ready in time"
                )
            }

            // Poll for search results to load (wait for search_list_layout or location details to appear)
            val resultsLoaded = waitForCondition(maxWaitMs = 15000) {
                val node = accessibilityService.getRootNodeForPackage("com.google.android.apps.maps")
                if (node != null) {
                    // Dismiss "Exit navigation?" dialog if present
                    dismissExitNavigationDialog(node)
                    val state = detectGoogleMapsScreenState(node)
                    node.recycle()
                    state == GoogleMapsScreenState.SEARCH_RESULTS_LIST || state == GoogleMapsScreenState.LOCATION_DETAILS
                } else false
            }
            if (!resultsLoaded) {
                // Sample 5% (reduce to 1% at higher user volumes)
                if (Math.random() < 0.05) {
                    val dumpRoot = accessibilityService.getRootNodeForPackage("com.google.android.apps.maps")
                    if (dumpRoot != null) {
                        dumpUIHierarchy(dumpRoot, "gmaps_search_results_timeout", "Search results did not load in time", expectedFailure = true)
                        dumpRoot.recycle()
                    }
                }
                return MapsActionResult(
                    success = false,
                    action = "search_location",
                    location = address,
                    error = "Search results did not load in time"
                )
            }

            // Select the first non-sponsored result from the list
            // If all visible results are sponsored, scroll down and retry
            Log.d(TAG, "Search results loaded, selecting first non-sponsored location from results")

            val maxScrollAttempts = 3
            var locationSelected = false

            for (scrollAttempt in 0 until maxScrollAttempts) {
                if (scrollAttempt > 0) {
                    Log.d(TAG, "All visible results may be sponsored, scrolling down (attempt $scrollAttempt)")
                    val scrollSuccess = scrollGoogleMapsResultsList()
                    if (!scrollSuccess) {
                        Log.w(TAG, "Failed to scroll results list")
                        break
                    }
                    waitForScreen(accessibilityService, "Maps results list to settle after scroll", ceilingMs = 2000, success = treeSettled())
                }

                val listRootNode = accessibilityService.getCurrentRootNode()
                if (listRootNode == null) {
                    Log.w(TAG, "Could not get root node for location selection")
                    continue
                }

                val locationClicked = clickLocationFromList(listRootNode, 1, null, accessibilityService, skipSponsored = true)
                listRootNode.recycle()

                // Wait for screen to change from SEARCH_RESULTS_LIST
                waitForCondition(maxWaitMs = currentToolDeadline()?.remainingMs() ?: 2000) {
                    val node = accessibilityService.getRootNodeForPackage("com.google.android.apps.maps")
                    if (node != null) {
                        val state = detectGoogleMapsScreenState(node)
                        node.recycle()
                        state != GoogleMapsScreenState.SEARCH_RESULTS_LIST
                    } else false
                }

                // Check what screen we're on after the click
                val checkRootNode = accessibilityService.getCurrentRootNode()
                if (checkRootNode != null) {
                    val screenState = detectGoogleMapsScreenState(checkRootNode)
                    checkRootNode.recycle()

                    when (screenState) {
                        GoogleMapsScreenState.LOCATION_DETAILS -> {
                            // Successfully selected a location
                            Log.d(TAG, "Successfully navigated to location details")
                            locationSelected = true
                            break
                        }
                        GoogleMapsScreenState.FILTERS_SCREEN -> {
                            // Accidentally opened Filters - press Back to close it and retry
                            Log.w(TAG, "Accidentally opened Filters screen - pressing Back to close")
                            accessibilityService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                            waitForCondition(maxWaitMs = 1500) {
                                val node = accessibilityService.getRootNodeForPackage("com.google.android.apps.maps")
                                if (node != null) {
                                    val state = detectGoogleMapsScreenState(node)
                                    node.recycle()
                                    state != GoogleMapsScreenState.FILTERS_SCREEN
                                } else false
                            }
                            // Continue to next scroll attempt
                        }
                        GoogleMapsScreenState.SEARCH_RESULTS_LIST -> {
                            // Still on search results - try scrolling to find non-sponsored results
                            Log.d(TAG, "Still on search results list, will try scrolling (attempt ${scrollAttempt + 1}/$maxScrollAttempts)")
                        }
                        else -> {
                            // Some other state (could be direct navigation to a single result, etc.)
                            Log.d(TAG, "Click resulted in screen state $screenState - treating as success")
                            locationSelected = true
                            break
                        }
                    }
                } else if (locationClicked) {
                    // Couldn't get root node but click succeeded - assume success
                    locationSelected = true
                    break
                }
            }

            if (!locationSelected) {
                // Check final screen state before returning error
                val finalCheckRoot = accessibilityService.getCurrentRootNode()
                if (finalCheckRoot != null) {
                    val finalState = detectGoogleMapsScreenState(finalCheckRoot)
                    finalCheckRoot.recycle()
                    // Only treat LOCATION_DETAILS as success, not FILTERS_SCREEN or other states
                    if (finalState == GoogleMapsScreenState.LOCATION_DETAILS) {
                        Log.d(TAG, "Final state is LOCATION_DETAILS - treating as success")
                        locationSelected = true
                    } else if (finalState == GoogleMapsScreenState.FILTERS_SCREEN) {
                        // Still on filters screen - press Back and try one more time
                        Log.w(TAG, "Still on Filters screen after retries - pressing Back")
                        accessibilityService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        waitForCondition(maxWaitMs = 1500) {
                            val node = accessibilityService.getRootNodeForPackage("com.google.android.apps.maps")
                            if (node != null) {
                                val state = detectGoogleMapsScreenState(node)
                                node.recycle()
                                state != GoogleMapsScreenState.FILTERS_SCREEN
                            } else false
                        }
                    }
                }
            }

            if (!locationSelected) {
                Log.w(TAG, "Could not select location from search results after $maxScrollAttempts scroll attempts")
                // Sample 5% (reduce to 1% at higher user volumes) — expected if the user
                // searched for something with no clean non-sponsored hit.
                if (Math.random() < 0.05) {
                    val dumpRoot = accessibilityService.getCurrentRootNode()
                    if (dumpRoot != null) {
                        dumpUIHierarchy(dumpRoot, "gmaps_no_nonsponsored_result", "Could not select non-sponsored location for '$address' after $maxScrollAttempts scroll attempts", expectedFailure = true)
                        dumpRoot.recycle()
                    }
                }
                return MapsActionResult(
                    success = false,
                    action = "search_location",
                    location = address,
                    error = "Could not select a non-sponsored location from search results after scrolling"
                )
            }

            // Extract the actual address from the place details
            val finalRootNode = accessibilityService.getCurrentRootNode()
            val actualAddress = if (finalRootNode != null) {
                val extracted = extractAddressFromMaps(finalRootNode)
                finalRootNode.recycle()
                extracted ?: address // Fallback to search query if extraction fails
            } else {
                address
            }

            return MapsActionResult(
                success = true,
                action = "search_location",
                location = actualAddress
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error searching Google Maps location", e)
            logScreenAgentError(
                reason = "gmaps_search_error",
                errorMessage = "Exception searching Google Maps location '$address': ${e.message}",
                packageName = "com.google.android.apps.maps"
            )
            return MapsActionResult(
                success = false,
                action = "search_location",
                location = address,
                error = "Error searching location: ${e.message}"
            )
        }
    }

    suspend fun getGoogleMapsDirections(mode: String? = null, search: String? = null, position: Int? = null, fragment: String? = null): MapsActionResult {
        Log.d(TAG, "Attempting to get directions in Google Maps with mode: ${mode ?: "default"}, search: $search, position: $position, fragment: $fragment")
        trackAction("getGoogleMapsDirections: mode=${mode ?: "default"}, search=$search")

        try {
            // If search is provided, search for the location first
            if (search != null) {
                Log.d(TAG, "Searching for location before getting directions: $search")
                val searchResult = searchGoogleMapsLocation(search)
                if (!searchResult.success) {
                    Log.e(TAG, "Failed to search for location: ${searchResult.error}")
                    return MapsActionResult(
                        success = false,
                        action = "get_directions",
                        mode = mode,
                        error = "Failed to search for '$search': ${searchResult.error}"
                    )
                }
                Log.i(TAG, "Successfully searched and selected location: ${searchResult.location}")
                // searchGoogleMapsLocation already selects the first non-sponsored result
                // so we can proceed directly to getting directions
            }

            // If position or fragment is provided, first select the location from the list
            // For directions, skip sponsored results and scroll if needed
            if (position != null || fragment != null) {
                Log.d(TAG, "Selecting location from list before getting directions (skipping sponsored)")

                val maxScrollAttempts = 3
                var selectResult: MapsActionResult? = null

                for (scrollAttempt in 0 until maxScrollAttempts) {
                    if (scrollAttempt > 0) {
                        Log.d(TAG, "All visible results may be sponsored, scrolling down (attempt $scrollAttempt)")
                        // Scroll down to reveal more results
                        val scrollSuccess = scrollGoogleMapsResultsList()
                        if (!scrollSuccess) {
                            Log.w(TAG, "Failed to scroll results list")
                            break
                        }
                        WhizAccessibilityService.getInstance()?.let {
                            waitForScreen(it, "Maps results list to settle after scroll", ceilingMs = 2000, success = treeSettled())
                        }
                    }

                    selectResult = selectLocationFromList(position, fragment, skipSponsored = true)
                    if (selectResult.success) {
                        Log.i(TAG, "Successfully selected non-sponsored location from list")
                        break
                    }

                    // Check if the error indicates no non-sponsored results found
                    if (selectResult.error?.contains("non-sponsored") == true) {
                        Log.d(TAG, "No non-sponsored results found, will try scrolling")
                        continue
                    } else {
                        // Different error, don't retry
                        break
                    }
                }

                if (selectResult == null || !selectResult.success) {
                    Log.e(TAG, "Failed to select location from list: ${selectResult?.error}")
                    return MapsActionResult(
                        success = false,
                        action = "get_directions",
                        mode = mode,
                        error = "Failed to select location: ${selectResult?.error ?: "unknown error"}"
                    )
                }

                WhizAccessibilityService.getInstance()?.let { svc ->
                    waitForScreen(
                        svc,
                        "Maps location details after selecting '$search'",
                        packageName = GOOGLE_MAPS_PACKAGE,
                        success = { detectGoogleMapsScreenState(it) == GoogleMapsScreenState.LOCATION_DETAILS },
                    )
                }
            }

            // Auto-launch Google Maps if not already open
            val launchResult = launchApp("Maps", enableOverlay = true)
            if (!launchResult.success) {
                Log.e(TAG, "Failed to launch Google Maps: ${launchResult.error}")
                return MapsActionResult(
                    success = false,
                    action = "get_directions",
                    mode = mode,
                    error = "Failed to open Google Maps: ${launchResult.error}"
                )
            }
            Log.i(TAG, "Google Maps launched successfully")
            // (no sleep here: waitForAppReady below polls for Maps to foreground)

            val accessibilityService = WhizAccessibilityService.getInstance()
            if (accessibilityService == null) {
                logScreenAgentError(
                    reason = "accessibility_unavailable",
                    errorMessage = "Accessibility service not available for getGoogleMapsDirections",
                    packageName = "com.google.android.apps.maps"
                )
                return MapsActionResult(
                    success = false,
                    action = "get_directions",
                    mode = mode,
                    error = accessibilityUnavailableMessage()
                )
            }

            // Wait for Google Maps to be ready. Ceiling 8s (was 3s) to tolerate slow
            // cold-start / network-handoff foregrounding (Wi-Fi→cellular), which blew past
            // the old 3s window and reported a false "did not become ready" failure while
            // Maps was still coming to the foreground (dump 1349). This is an intelligent
            // wait — it returns the instant Maps foregrounds, so the higher ceiling costs
            // nothing on the common path; only the genuine never-ready case waits longer.
            // 15s + the 10s directions wait (below) = 25s, under the 40s server timeout
            // (whizvoice/maps_tools.py:563).
            val appReady = waitForAppReady(
                accessibilityService = accessibilityService,
                packageName = "com.google.android.apps.maps",
                maxWaitMs = 15000
            )

            if (!appReady) {
                val dumpRoot = accessibilityService.getCurrentRootNode()
                if (dumpRoot != null) {
                    dumpUIHierarchy(dumpRoot, "gmaps_directions_app_not_ready", "Google Maps did not become ready in time")
                    dumpRoot.recycle()
                }
                return MapsActionResult(
                    success = false,
                    action = "get_directions",
                    mode = mode,
                    error = "Google Maps did not become ready in time"
                )
            }

            var rootNode = accessibilityService.getCurrentRootNode()
            if (rootNode == null) {
                return MapsActionResult(
                    success = false,
                    action = "get_directions",
                    mode = mode,
                    error = "Could not get root node"
                )
            }

            // Detect current screen state and handle accordingly
            val screenState = detectGoogleMapsScreenState(rootNode)
            Log.d(TAG, "Google Maps screen state: $screenState")

            when (screenState) {
                GoogleMapsScreenState.LOCATION_DETAILS -> {
                    // Perfect - we're on location details page, just proceed to click Directions
                    Log.d(TAG, "On location details page, will click Directions button")
                    rootNode.recycle()
                }
                GoogleMapsScreenState.DIRECTIONS_INPUT -> {
                    // On directions input screen - press back to get to location details first
                    Log.d(TAG, "On directions input screen, pressing back to return to location details")
                    rootNode.recycle()
                    val backPressed = accessibilityService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    if (backPressed) {
                        Log.d(TAG, "Successfully pressed back button")
                        waitForScreen(
                            accessibilityService,
                            "Maps location details after back from directions input",
                            packageName = GOOGLE_MAPS_PACKAGE,
                            ceilingMs = 2000,
                            success = { detectGoogleMapsScreenState(it) == GoogleMapsScreenState.LOCATION_DETAILS },
                        )
                    } else {
                        Log.w(TAG, "Failed to press back button, continuing anyway")
                    }
                    // Get fresh root node after back press
                    rootNode = accessibilityService.getCurrentRootNode()
                    if (rootNode == null) {
                        return MapsActionResult(
                            success = false,
                            action = "get_directions",
                            mode = mode,
                            error = "Could not get root node after pressing back"
                        )
                    }
                }
                GoogleMapsScreenState.ACTIVE_NAVIGATION -> {
                    // We're in active turn-by-turn navigation - need to exit first
                    Log.d(TAG, "In active navigation, pressing back to exit navigation mode")
                    rootNode.recycle()

                    // Press back and wait for navigation to exit
                    var exitedNavigation = false
                    for (backAttempt in 1..3) {
                        val backPressed = accessibilityService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        if (backPressed) {
                            Log.d(TAG, "Back press $backAttempt successful, waiting for screen state change")
                        } else {
                            Log.w(TAG, "Back press $backAttempt failed")
                            continue
                        }

                        // Wait for screen state to change from ACTIVE_NAVIGATION
                        exitedNavigation = waitForCondition(maxWaitMs = currentToolDeadline()?.remainingMs() ?: 2000) {
                            val checkNode = accessibilityService.getRootNodeForPackage("com.google.android.apps.maps")
                            if (checkNode != null) {
                                val newState = detectGoogleMapsScreenState(checkNode)
                                checkNode.recycle()
                                newState != GoogleMapsScreenState.ACTIVE_NAVIGATION
                            } else {
                                false
                            }
                        }

                        if (exitedNavigation) {
                            Log.d(TAG, "Exited navigation after $backAttempt back presses")
                            break
                        }
                    }

                    // Get fresh root node after exiting navigation
                    rootNode = accessibilityService.getCurrentRootNode()
                    if (rootNode == null) {
                        return MapsActionResult(
                            success = false,
                            action = "get_directions",
                            mode = mode,
                            error = "Could not get root node after exiting navigation"
                        )
                    }

                    // Re-check state - we might now be on location details or need to search again
                    var newState = detectGoogleMapsScreenState(rootNode)
                    Log.d(TAG, "After exiting navigation, screen state is: $newState")
                    if (newState == GoogleMapsScreenState.ACTIVE_NAVIGATION) {
                        dumpUIHierarchy(rootNode, "gmaps_navigation_exit_failed", "Could not exit active navigation mode")
                        rootNode.recycle()
                        return MapsActionResult(
                            success = false,
                            action = "get_directions",
                            mode = mode,
                            error = "Could not exit active navigation mode"
                        )
                    }

                }
                GoogleMapsScreenState.TRANSIT_ROUTE_DETAIL -> {
                    Log.d(TAG, "On transit route detail, pressing back once to return to mode selection")
                    rootNode.recycle()
                    accessibilityService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    val reachedDirections = waitForCondition(maxWaitMs = currentToolDeadline()?.remainingMs() ?: 3000) {
                        val checkNode = accessibilityService.getRootNodeForPackage("com.google.android.apps.maps")
                        if (checkNode != null) {
                            val state = detectGoogleMapsScreenState(checkNode)
                            checkNode.recycle()
                            state == GoogleMapsScreenState.DIRECTIONS_INPUT || state == GoogleMapsScreenState.LOCATION_DETAILS
                        } else false
                    }
                    if (!reachedDirections) {
                        Log.w(TAG, "Did not reach directions screen after back from transit route detail, pressing back once more")
                        accessibilityService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        waitForScreen(
                            accessibilityService,
                            "Maps directions or location details after second back from transit detail",
                            packageName = GOOGLE_MAPS_PACKAGE,
                            success = {
                                val state = detectGoogleMapsScreenState(it)
                                state == GoogleMapsScreenState.DIRECTIONS_INPUT || state == GoogleMapsScreenState.LOCATION_DETAILS
                            },
                        )
                    }
                }
                GoogleMapsScreenState.SEARCH_RESULTS_LIST -> {
                    // We're on the search results list - need to select a result first
                    Log.d(TAG, "On search results list, selecting first non-sponsored result")
                    rootNode.recycle()

                    // Select the first non-sponsored result
                    val selectResult = selectLocationFromList(position = 1, fragment = null, skipSponsored = true)
                    if (!selectResult.success) {
                        // If no non-sponsored results found, try scrolling
                        Log.d(TAG, "No non-sponsored results found, trying to scroll")
                        val scrollSuccess = scrollGoogleMapsResultsList()
                        if (scrollSuccess) {
                            waitForScreen(accessibilityService, "Maps results list to settle after scroll", ceilingMs = 2000, success = treeSettled())
                            val retryResult = selectLocationFromList(position = 1, fragment = null, skipSponsored = true)
                            if (!retryResult.success) {
                                val dumpRoot = accessibilityService.getCurrentRootNode()
                                if (dumpRoot != null) {
                                    dumpUIHierarchy(dumpRoot, "gmaps_no_nonsponsor_result", "Could not find non-sponsored result in search list: ${retryResult.error}")
                                    dumpRoot.recycle()
                                }
                                return MapsActionResult(
                                    success = false,
                                    action = "get_directions",
                                    mode = mode,
                                    error = "Could not find non-sponsored result in search list: ${retryResult.error}"
                                )
                            }
                        } else {
                            val dumpRoot = accessibilityService.getCurrentRootNode()
                            if (dumpRoot != null) {
                                dumpUIHierarchy(dumpRoot, "gmaps_no_nonsponsor_result", "Could not find non-sponsored result in search list: ${selectResult.error}")
                                dumpRoot.recycle()
                            }
                            return MapsActionResult(
                                success = false,
                                action = "get_directions",
                                mode = mode,
                                error = "Could not find non-sponsored result in search list: ${selectResult.error}"
                            )
                        }
                    }
                    Log.i(TAG, "Successfully selected location from search results list")
                    waitForScreen(
                        accessibilityService,
                        "Maps location details after selecting a search result",
                        packageName = GOOGLE_MAPS_PACKAGE,
                        success = { detectGoogleMapsScreenState(it) == GoogleMapsScreenState.LOCATION_DETAILS },
                    )
                }
                GoogleMapsScreenState.FILTERS_SCREEN -> {
                    // Accidentally on the Filters screen - press Back to close it
                    Log.w(TAG, "On Filters screen, pressing back to close")
                    rootNode.recycle()
                    accessibilityService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    waitForCondition(maxWaitMs = 1500) {
                        val node = accessibilityService.getRootNodeForPackage("com.google.android.apps.maps")
                        if (node != null) {
                            val state = detectGoogleMapsScreenState(node)
                            node.recycle()
                            state != GoogleMapsScreenState.FILTERS_SCREEN
                        } else false
                    }
                    // Continue to the Directions button click logic below
                }
                GoogleMapsScreenState.SEARCH_LOADING -> {
                    Log.d(TAG, "Maps is loading, waiting for LOCATION_DETAILS or SEARCH_RESULTS_LIST")
                    rootNode.recycle()
                    val loaded = waitForCondition(maxWaitMs = 15000) {
                        val node = accessibilityService.getRootNodeForPackage("com.google.android.apps.maps")
                        if (node != null) {
                            val state = detectGoogleMapsScreenState(node)
                            node.recycle()
                            state == GoogleMapsScreenState.LOCATION_DETAILS || state == GoogleMapsScreenState.SEARCH_RESULTS_LIST
                        } else false
                    }
                    if (!loaded) {
                        Log.w(TAG, "Maps did not finish loading in time")
                    }
                    rootNode = accessibilityService.getCurrentRootNode() ?: return MapsActionResult(
                        success = false,
                        action = "get_directions",
                        mode = mode,
                        error = "Could not get root node after waiting for Maps to load"
                    )
                }
                else -> {
                    Log.w(TAG, "Unknown screen state, pressing back to try to reach a known state")
                    var foregroundPackage: CharSequence? = rootNode.packageName
                    rootNode.recycle()

                    // Press back multiple times if needed to get to a known screen.
                    // Only while Maps is still in front: once Back has left Maps, another press
                    // would land on the launcher or on Whiz itself (bug #1558).
                    for (backAttempt in 1..3) {
                        if (!mapsRecoveryMayPressBack(foregroundPackage)) {
                            Log.w(TAG, "Google Maps left the foreground (now: $foregroundPackage); aborting back-press recovery")
                            return MapsActionResult(
                                success = false,
                                action = "get_directions",
                                mode = mode,
                                error = "Google Maps left the foreground while recovering from an unknown screen (now showing: ${foregroundPackage ?: "no window"})"
                            )
                        }
                        accessibilityService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        waitForScreen(accessibilityService, "Maps to settle after back (unknown-screen recovery)", ceilingMs = 2000, success = treeSettled())

                        // Re-detect screen state after pressing back
                        val newRootNode = accessibilityService.getCurrentRootNode()
                        foregroundPackage = newRootNode?.packageName
                        if (newRootNode != null) {
                            val newScreenState = detectGoogleMapsScreenState(newRootNode)
                            Log.d(TAG, "After back press $backAttempt, new screen state: $newScreenState")
                            newRootNode.recycle()

                            when (newScreenState) {
                                GoogleMapsScreenState.LOCATION_DETAILS -> {
                                    Log.d(TAG, "Now on location details page, can proceed")
                                    break // Exit the loop, we're in a good state
                                }
                                GoogleMapsScreenState.DIRECTIONS_INPUT -> {
                                    Log.d(TAG, "Now on directions screen after pressing back")
                                    break // Exit the loop, we're in a good state
                                }
                                GoogleMapsScreenState.ACTIVE_NAVIGATION -> {
                                    Log.d(TAG, "In active navigation, pressing back again to exit")
                                    // Continue the loop to press back again
                                }
                                GoogleMapsScreenState.SEARCH_RESULTS_LIST -> {
                                    Log.d(TAG, "Now on search results list, can proceed to select result")
                                    break // Exit the loop, we're in a good state
                                }
                                GoogleMapsScreenState.FILTERS_SCREEN -> {
                                    Log.d(TAG, "On Filters screen, pressing back again to close")
                                    // Continue the loop to press back again
                                }
                                GoogleMapsScreenState.TRANSIT_ROUTE_DETAIL -> {
                                    Log.d(TAG, "Now on transit route detail after pressing back")
                                    break
                                }
                                GoogleMapsScreenState.SEARCH_LOADING -> {
                                    Log.d(TAG, "Maps is loading after back press, waiting for it to resolve")
                                    break
                                }
                                else -> {
                                    Log.w(TAG, "Still in unknown state after back press $backAttempt")
                                    // Continue the loop to try again
                                }
                            }
                        }
                    }
                }
            }

            // Get fresh root node after handling screen states (especially important after UNKNOWN pressed back)
            var currentRootNode = accessibilityService.getCurrentRootNode()
            if (currentRootNode == null) {
                return MapsActionResult(
                    success = false,
                    action = "get_directions",
                    mode = mode,
                    error = "Could not get root node after screen state handling"
                )
            }

            // After pressing back from UNKNOWN, we might now be on SEARCH_RESULTS_LIST or FILTERS_SCREEN
            // Need to check and handle appropriately
            var stateAfterHandling = detectGoogleMapsScreenState(currentRootNode)

            // If still on Filters screen, press Back to close it
            if (stateAfterHandling == GoogleMapsScreenState.FILTERS_SCREEN) {
                Log.w(TAG, "Still on Filters screen after handling - pressing back to close")
                currentRootNode?.recycle()
                accessibilityService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                waitForCondition(maxWaitMs = 1500) {
                    val node = accessibilityService.getRootNodeForPackage("com.google.android.apps.maps")
                    if (node != null) {
                        val state = detectGoogleMapsScreenState(node)
                        node.recycle()
                        state != GoogleMapsScreenState.FILTERS_SCREEN
                    } else false
                }
                currentRootNode = accessibilityService.getCurrentRootNode()
                if (currentRootNode != null) {
                    stateAfterHandling = detectGoogleMapsScreenState(currentRootNode)
                }
            }

            if (stateAfterHandling == GoogleMapsScreenState.SEARCH_LOADING) {
                Log.d(TAG, "Maps still loading after handling - waiting for result")
                currentRootNode?.recycle()
                waitForCondition(maxWaitMs = 15000) {
                    val node = accessibilityService.getRootNodeForPackage("com.google.android.apps.maps")
                    if (node != null) {
                        val state = detectGoogleMapsScreenState(node)
                        node.recycle()
                        state == GoogleMapsScreenState.LOCATION_DETAILS || state == GoogleMapsScreenState.SEARCH_RESULTS_LIST
                    } else false
                }
                currentRootNode = accessibilityService.getCurrentRootNode()
                if (currentRootNode != null) {
                    stateAfterHandling = detectGoogleMapsScreenState(currentRootNode)
                }
            }

            if (stateAfterHandling == GoogleMapsScreenState.SEARCH_RESULTS_LIST) {
                Log.d(TAG, "After handling, now on search results list - selecting first non-sponsored result")
                currentRootNode?.recycle()

                val selectResult = selectLocationFromList(position = 1, fragment = null, skipSponsored = true)
                if (!selectResult.success) {
                    Log.d(TAG, "No non-sponsored results found after handling, trying to scroll")
                    val scrollSuccess = scrollGoogleMapsResultsList()
                    if (scrollSuccess) {
                        waitForScreen(accessibilityService, "Maps results list to settle after scroll (post-handling)", ceilingMs = 2000, success = treeSettled())
                        val retryResult = selectLocationFromList(position = 1, fragment = null, skipSponsored = true)
                        if (!retryResult.success) {
                            val dumpRoot = accessibilityService.getCurrentRootNode()
                            if (dumpRoot != null) {
                                dumpUIHierarchy(dumpRoot, "gmaps_no_nonsponsor_after_handling", "Could not find non-sponsored result after handling: ${retryResult.error}")
                                dumpRoot.recycle()
                            }
                            return MapsActionResult(
                                success = false,
                                action = "get_directions",
                                mode = mode,
                                error = "Could not find non-sponsored result after handling: ${retryResult.error}"
                            )
                        }
                    } else {
                        val dumpRoot = accessibilityService.getCurrentRootNode()
                        if (dumpRoot != null) {
                            dumpUIHierarchy(dumpRoot, "gmaps_no_nonsponsor_after_handling", "Could not find non-sponsored result after handling: ${selectResult.error}")
                            dumpRoot.recycle()
                        }
                        return MapsActionResult(
                            success = false,
                            action = "get_directions",
                            mode = mode,
                            error = "Could not find non-sponsored result after handling: ${selectResult.error}"
                        )
                    }
                }
                Log.i(TAG, "Successfully selected location from search results list after handling")
                waitForScreen(
                    accessibilityService,
                    "Maps location details after selecting a search result (post-handling)",
                    packageName = GOOGLE_MAPS_PACKAGE,
                    success = { detectGoogleMapsScreenState(it) == GoogleMapsScreenState.LOCATION_DETAILS },
                )

                // Get fresh root node after selecting
                currentRootNode = accessibilityService.getCurrentRootNode()
                if (currentRootNode == null) {
                    return MapsActionResult(
                        success = false,
                        action = "get_directions",
                        mode = mode,
                        error = "Could not get root node after selecting from search list"
                    )
                }
            }

            // Ensure we have a valid root node for direction checks
            if (currentRootNode == null) {
                currentRootNode = accessibilityService.getCurrentRootNode()
                if (currentRootNode == null) {
                    return MapsActionResult(
                        success = false,
                        action = "get_directions",
                        mode = mode,
                        error = "Could not get root node for directions check"
                    )
                }
            }

            // Re-check if we're now on the directions screen (in case we were already there)
            // Check for trip_details_footer_layout which contains the Start button on directions screen
            // This is more reliable than just looking for any "Start" button (which can appear on location pages)
            val footerLayoutNodes = currentRootNode.findAccessibilityNodeInfosByViewId("com.google.android.apps.maps:id/trip_details_footer_layout")
            val hasFooterLayout = footerLayoutNodes != null && footerLayoutNodes.isNotEmpty()
            footerLayoutNodes?.forEach { it.recycle() }

            val alreadyOnDirectionsScreen = if (hasFooterLayout) {
                Log.d(TAG, "trip_details_footer_layout found - already on directions screen")
                true
            } else {
                // Fallback: check for directions_mode_tabs
                val directionsTabsNodes = currentRootNode.findAccessibilityNodeInfosByViewId("com.google.android.apps.maps:id/directions_mode_tabs")
                val hasTabs = directionsTabsNodes != null && directionsTabsNodes.isNotEmpty()
                directionsTabsNodes?.forEach { it.recycle() }
                if (hasTabs) {
                    Log.d(TAG, "directions_mode_tabs found - already on directions screen")
                }
                hasTabs
            }

            if (!alreadyOnDirectionsScreen) {
                Log.d(TAG, "Not on directions screen, will click Directions button")
                // Find and click the "Directions" button
                val directionsClicked = clickGoogleMapsDirections(currentRootNode, accessibilityService)
                currentRootNode.recycle()

                if (!directionsClicked) {
                    // UI dump for directions button not found
                    val dumpRoot = accessibilityService.getCurrentRootNode()
                    if (dumpRoot != null) {
                        dumpUIHierarchy(dumpRoot, "gmaps_directions_button_not_found", "Could not find Directions button in Google Maps")
                        dumpRoot.recycle()
                    }
                    return MapsActionResult(
                        success = false,
                        action = "get_directions",
                        mode = mode,
                        error = "Could not find Directions button in Google Maps"
                    )
                }

                // (no sleep here: the directions-screen wait below polls for the Start button)
            } else {
                currentRootNode.recycle()
            }

            // Wait for the directions screen to be ready. Ceiling 10s — well under the 40s
            // server timeout for this tool (whizvoice/maps_tools.py:563) — so a slow bicycle
            // route calc (the Palace-of-Fine-Arts bug, dumps 1314/1315) has room to finish.
            var modeRootNode: AccessibilityNodeInfo? = null
            var terminalFailureReason: String? = null
            var clickedHomeForOrigin = false
            // Set when the wait ends on the Transit tab. Maps rebuilds the tab strip while routes
            // load and isSelected is not always set on the fresh nodes, so a later re-read can miss
            // it (2026-11-17: tab proven Transit here, re-read 4ms later saw nothing, tool failed).
            var transitSelectedDuringWait = false

            val waitSucceeded = waitForCondition(maxWaitMs = 10_000, maxIntervalMs = 500) {
                val root = accessibilityService.getCurrentRootNode() ?: return@waitForCondition false

                val pkg = root.packageName?.toString()
                if (pkg != null && pkg != "com.google.android.apps.maps") {
                    terminalFailureReason = "User navigated away from Google Maps (now in $pkg)"
                    Log.d(TAG, "Directions wait aborted: $terminalFailureReason")
                    root.recycle()
                    return@waitForCondition true
                }

                // A Start button is in the tree before it works: while the directions sheet is
                // still sliding in over the place page, the sheet reads "Finding best route...",
                // the place page's own Start is still present and the sheet's Start sits below the
                // screen; a tap then does nothing (2026-11-27 dumps gmaps_at_start_tap). Only
                // accept Start once the route has been computed.
                if (hasClickableStartButton(root) && !isRouteStillComputing(root)) {
                    Log.d(TAG, "Found Start button")
                    modeRootNode = root
                    return@waitForCondition true
                }

                val modeTabNodes = root.findAccessibilityNodeInfosByViewId(
                    "com.google.android.apps.maps:id/directions_mode_tabs"
                )
                val hasModeTabs = modeTabNodes != null && modeTabNodes.isNotEmpty()
                modeTabNodes?.forEach { it.recycle() }

                if (hasModeTabs) {
                    val currentMode = currentlySelectedTransportMode(root)

                    if (currentMode?.contains("Transit", ignoreCase = true) == true) {
                        Log.d(TAG, "Found mode tabs in transit mode (no Start button expected)")
                        transitSelectedDuringWait = true
                        modeRootNode = root
                        return@waitForCondition true
                    }

                    if (!clickedHomeForOrigin) {
                        // No origin auto-filled (e.g. no GPS on emulator) — pick "Home" once to unblock.
                        val chooseOriginNodes = root.findAccessibilityNodeInfosByText("Choose start location")
                        val originMissing = chooseOriginNodes != null && chooseOriginNodes.isNotEmpty()
                        chooseOriginNodes?.forEach { it.recycle() }
                        if (originMissing) {
                            val homeNodes = root.findAccessibilityNodeInfosByText("Home")
                            if (homeNodes != null && homeNodes.isNotEmpty()) {
                                val homeNode = homeNodes[0]
                                val target = if (homeNode.isClickable) homeNode else findClickableParent(homeNode)
                                if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                                    Log.d(TAG, "Clicked 'Home' to set origin")
                                    clickedHomeForOrigin = true
                                }
                                if (target != null && target !== homeNode) target.recycle()
                            }
                            homeNodes?.forEach { it.recycle() }
                        }
                    }
                }

                for (errText in listOf("Can't find route", "Directions are not available", "No route found")) {
                    val errNodes = root.findAccessibilityNodeInfosByText(errText)
                    if (errNodes != null && errNodes.isNotEmpty()) {
                        errNodes.forEach { it.recycle() }
                        terminalFailureReason = "Maps could not find a route: $errText"
                        Log.d(TAG, "Directions wait aborted: $terminalFailureReason")
                        root.recycle()
                        return@waitForCondition true
                    }
                    errNodes?.forEach { it.recycle() }
                }

                root.recycle()
                false
            }

            if (terminalFailureReason != null) {
                val reason = terminalFailureReason!!
                Log.w(TAG, "Directions wait failed terminally: $reason")
                val dumpRoot = accessibilityService.getCurrentRootNode()
                if (dumpRoot != null) {
                    dumpUIHierarchy(dumpRoot, "gmaps_directions_screen_not_found", reason)
                    dumpRoot.recycle()
                }
                modeRootNode?.recycle()
                return MapsActionResult(
                    success = false,
                    action = "get_directions",
                    mode = mode,
                    error = reason
                )
            }

            if (!waitSucceeded || modeRootNode == null) {
                Log.w(TAG, "Directions screen did not fully load within 10s - neither Start button nor mode tabs found")
                val dumpRoot = accessibilityService.getCurrentRootNode()
                if (dumpRoot != null) {
                    dumpUIHierarchy(dumpRoot, "gmaps_directions_screen_not_found", "Neither Start button nor mode tabs found within 10s on directions screen")
                    dumpRoot.recycle()
                }
                modeRootNode?.recycle()
                return MapsActionResult(
                    success = false,
                    action = "get_directions",
                    mode = mode,
                    error = "Directions screen did not fully load - Start button not found"
                )
            }

            // Select transportation mode if needed and click Start
            val started = selectTransportModeAndStart(modeRootNode, mode, accessibilityService, transitSelectedDuringWait)
            modeRootNode.recycle()

            if (!started) {
                // Capture a UI dump for this failure too. Unlike the "directions screen didn't load"
                // branch above, this path — screen loaded and the mode was selected, but the Start
                // button couldn't be found/clicked — previously returned with no dump, leaving the
                // (flaky) Start-button failure invisible in screen_agent_ui_dumps.
                accessibilityService.getCurrentRootNode()?.let { dumpRoot ->
                    dumpUIHierarchy(dumpRoot, "gmaps_start_button_not_found", "Selected $mode mode but Start button not found/clickable")
                    dumpRoot.recycle()
                }
                return MapsActionResult(
                    success = false,
                    action = "get_directions",
                    mode = mode,
                    error = "Could not select transport mode or click Start button"
                )
            }

            // Verify navigation ACTUALLY started. performAction(ACTION_CLICK) returning true only means
            // the tap was dispatched to the Start node — not that Maps acted on it. If Start is tapped
            // before the directions screen is fully interactive (route still calculating / sheet still
            // animating), the tap no-ops yet we'd report success (bug 1410: "route didn't start the
            // first time"). Confirm we reached ACTIVE_NAVIGATION (drive/walk/bike) or TRANSIT_ROUTE_DETAIL
            // (transit), re-tapping Start once if not.
            val navStarted = verifyNavigationStarted(accessibilityService, mode)
            if (!navStarted) {
                Log.w(TAG, "Start was tapped but navigation did not begin")
                val dumpRoot = accessibilityService.getCurrentRootNode()
                if (dumpRoot != null) {
                    dumpUIHierarchy(dumpRoot, "gmaps_navigation_not_started", "Start was tapped but navigation did not begin (likely tapped before the route was ready)")
                    dumpRoot.recycle()
                }
                return MapsActionResult(
                    success = false,
                    action = "get_directions",
                    mode = mode,
                    navStarted = false,
                    error = "Tapped Start but navigation did not start"
                )
            }

            Log.d(TAG, "Navigation confirmed started for directions (mode=${mode ?: "default"})")
            return MapsActionResult(
                success = true,
                action = "get_directions",
                mode = mode,
                navStarted = true
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error getting Google Maps directions", e)
            logScreenAgentError(
                reason = "gmaps_directions_error",
                errorMessage = "Exception getting Google Maps directions: ${e.message}",
                packageName = "com.google.android.apps.maps"
            )
            return MapsActionResult(
                success = false,
                action = "get_directions",
                mode = mode,
                error = "Error getting directions: ${e.message}"
            )
        }
    }

    /**
     * Verify that navigation actually started after Start was tapped, re-tapping once if needed.
     *
     * selectTransportModeAndStart returns true as soon as ACTION_CLICK on Start is dispatched, but a
     * dispatched click is not necessarily an effective one — if Maps' directions screen isn't fully
     * interactive yet, the tap no-ops and navigation never begins (bug 1410). We confirm by polling
     * for ACTIVE_NAVIGATION (drive/walk/bike) or TRANSIT_ROUTE_DETAIL (transit).
     *
     * Budget: the first verify window is at most 2500ms; the window after the re-tap runs to the
     * tool's deadline (2500ms when there is none). The happy path returns the instant nav is
     * detected.
     */
    private suspend fun verifyNavigationStarted(
        accessibilityService: WhizAccessibilityService,
        mode: String?
    ): Boolean {
        val maxTaps = 2  // the original Start tap already happened; allow one re-tap
        for (tap in 1..maxTaps) {
            // Only the last tap may wait out the tool's budget. Earlier taps keep the short
            // window: a Start tap that did nothing never starts navigation by waiting longer,
            // and a budget-long wait here left the re-tap 0ms (2026-11-27, transit failed and
            // the default-mode call took 37s).
            val remainingMs = currentToolDeadline()?.remainingMs()
            val verifyWindowMs = if (tap < maxTaps) minOf(2500L, remainingMs ?: 2500L) else (remainingMs ?: 2500L)
            val confirmed = waitForCondition(maxWaitMs = verifyWindowMs, maxIntervalMs = 300) {
                val node = accessibilityService.getRootNodeForPackage("com.google.android.apps.maps")
                    ?: return@waitForCondition false
                val state = detectGoogleMapsScreenState(node)
                node.recycle()
                if (state == GoogleMapsScreenState.ACTIVE_NAVIGATION ||
                    state == GoogleMapsScreenState.TRANSIT_ROUTE_DETAIL) {
                    return@waitForCondition true
                }
                // When a trip is already active, Maps answers the Start tap with a
                // "Start this trip?" dialog instead of navigating. Confirm it from inside the
                // poll so a late dialog is caught whenever it appears, with no fixed delay.
                if (dismissStartThisTripDialog(accessibilityService)) {
                    Log.d(TAG, "Confirmed 'Start this trip?' dialog; waiting for navigation")
                }
                // A device's first navigation ever puts a "Welcome to Google Maps Navigation"
                // terms dialog over the running navigation; the state reads UNKNOWN until it goes.
                if (dismissNavigationWelcomeDialog(accessibilityService)) {
                    Log.d(TAG, "Dismissed the navigation welcome dialog; waiting for navigation")
                }
                false
            }
            if (confirmed) {
                Log.d(TAG, "Navigation start confirmed after $tap Start tap(s)")
                return true
            }
            if (tap < maxTaps) {
                Log.w(TAG, "Navigation not started after tap $tap; re-tapping Start")
                val retryRoot = accessibilityService.getCurrentRootNode()
                if (retryRoot != null) {
                    selectTransportModeAndStart(retryRoot, mode, accessibilityService)
                    retryRoot.recycle()
                }
            }
        }
        Log.w(TAG, "Navigation did not start after $maxTaps Start tap(s)")
        return false
    }

    suspend fun recenterGoogleMaps(): MapsActionResult {
        Log.d(TAG, "Attempting to recenter Google Maps")

        try {
            // Auto-launch Google Maps if not already open
            val launchResult = launchApp("Maps", enableOverlay = true)
            if (!launchResult.success) {
                Log.e(TAG, "Failed to launch Google Maps: ${launchResult.error}")
                return MapsActionResult(
                    success = false,
                    action = "recenter",
                    error = "Failed to open Google Maps: ${launchResult.error}"
                )
            }
            Log.i(TAG, "Google Maps launched successfully")
            // (no sleep here: waitForAppReady below polls for Maps to foreground)

            val accessibilityService = WhizAccessibilityService.getInstance()
            if (accessibilityService == null) {
                logScreenAgentError("accessibility_unavailable", accessibilityUnavailableMessage(), "com.google.android.apps.maps")
                return MapsActionResult(
                    success = false,
                    action = "recenter",
                    error = accessibilityUnavailableMessage()
                )
            }

            // Wait for Google Maps to be ready (max 3 seconds)
            val appReady = waitForAppReady(
                accessibilityService = accessibilityService,
                packageName = "com.google.android.apps.maps",
                maxWaitMs = currentToolDeadline()?.remainingMs() ?: 3000
            )

            if (!appReady) {
                val dumpRoot = accessibilityService.getCurrentRootNode()
                if (dumpRoot != null) {
                    dumpUIHierarchy(dumpRoot, "gmaps_app_not_ready", "Google Maps did not become ready in time")
                    dumpRoot.recycle()
                } else {
                    logScreenAgentError("gmaps_app_not_ready", "Google Maps did not become ready in time", "com.google.android.apps.maps")
                }
                return MapsActionResult(
                    success = false,
                    action = "recenter",
                    error = "Google Maps did not become ready in time"
                )
            }

            val rootNode = accessibilityService.getCurrentRootNode()
            if (rootNode == null) {
                logScreenAgentError("root_node_null", "Could not get root node", "com.google.android.apps.maps")
                return MapsActionResult(
                    success = false,
                    action = "recenter",
                    error = "Could not get root node"
                )
            }

            // Find and click the Re-center button
            val recenterClicked = clickGoogleMapsRecenter(rootNode, accessibilityService)

            if (!recenterClicked) {
                dumpUIHierarchy(rootNode, "gmaps_recenter_button_not_found", "Could not find Re-center button in Google Maps")
                rootNode.recycle()
                return MapsActionResult(
                    success = false,
                    action = "recenter",
                    error = "Could not find Re-center button in Google Maps"
                )
            }
            rootNode.recycle()

            return MapsActionResult(
                success = true,
                action = "recenter"
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error recentering Google Maps", e)
            return MapsActionResult(
                success = false,
                action = "recenter",
                error = "Error recentering map: ${e.message}"
            )
        }
    }

    suspend fun fullscreenGoogleMaps(): MapsActionResult {
        Log.d(TAG, "Attempting to fullscreen Google Maps")

        try {
            // Auto-launch Google Maps to bring it to foreground
            val launchResult = launchApp("Maps", enableOverlay = true)
            if (!launchResult.success) {
                Log.e(TAG, "Failed to launch Google Maps: ${launchResult.error}")
                return MapsActionResult(
                    success = false,
                    action = "fullscreen",
                    error = "Failed to open Google Maps: ${launchResult.error}"
                )
            }
            Log.i(TAG, "Google Maps launched/foregrounded successfully")
            return MapsActionResult(
                success = true,
                action = "fullscreen"
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error fullscreening Google Maps", e)
            return MapsActionResult(
                success = false,
                action = "fullscreen",
                error = "Error fullscreening map: ${e.message}"
            )
        }
    }

    suspend fun selectLocationFromList(position: Int? = null, fragment: String? = null, skipSponsored: Boolean = false): MapsActionResult {
        val selectionDesc = if (position != null) "position $position" else "fragment '$fragment'"
        Log.d(TAG, "Attempting to select location from list: $selectionDesc, skipSponsored=$skipSponsored")

        try {
            // Auto-launch Google Maps to bring it to foreground
            val launchResult = launchApp("Maps", enableOverlay = true)
            if (!launchResult.success) {
                Log.e(TAG, "Failed to launch Google Maps: ${launchResult.error}")
                return MapsActionResult(
                    success = false,
                    action = "select_location",
                    error = "Failed to open Google Maps: ${launchResult.error}"
                )
            }
            Log.i(TAG, "Google Maps launched/foregrounded successfully")

            val accessibilityService = WhizAccessibilityService.getInstance()
            if (accessibilityService == null) {
                logScreenAgentError("accessibility_unavailable", accessibilityUnavailableMessage(), "com.google.android.apps.maps")
                return MapsActionResult(
                    success = false,
                    action = "select_location",
                    error = accessibilityUnavailableMessage()
                )
            }

            // Wait for Google Maps to be ready (max 3 seconds)
            val appReady = waitForAppReady(
                accessibilityService = accessibilityService,
                packageName = "com.google.android.apps.maps",
                maxWaitMs = currentToolDeadline()?.remainingMs() ?: 3000
            )

            if (!appReady) {
                val dumpRoot = accessibilityService.getCurrentRootNode()
                if (dumpRoot != null) {
                    dumpUIHierarchy(dumpRoot, "gmaps_app_not_ready", "Google Maps did not become ready in time")
                    dumpRoot.recycle()
                } else {
                    logScreenAgentError("gmaps_app_not_ready", "Google Maps did not become ready in time", "com.google.android.apps.maps")
                }
                return MapsActionResult(
                    success = false,
                    action = "select_location",
                    error = "Google Maps did not become ready in time"
                )
            }

            val rootNode = accessibilityService.getCurrentRootNode()
            if (rootNode == null) {
                logScreenAgentError("root_node_null", "Could not get root node", "com.google.android.apps.maps")
                return MapsActionResult(
                    success = false,
                    action = "select_location",
                    error = "Could not get root node"
                )
            }

            // Find and click the location from the list
            val locationClicked = clickLocationFromList(rootNode, position, fragment, accessibilityService, skipSponsored)
            rootNode.recycle()

            if (!locationClicked) {
                // Sample 5% (reduce to 1% at higher user volumes)
                if (Math.random() < 0.05) {
                    val dumpRoot = accessibilityService.getCurrentRootNode()
                    if (dumpRoot != null) {
                        dumpUIHierarchy(dumpRoot, "gmaps_location_select_failed", "Could not find or click location: $selectionDesc", expectedFailure = true)
                        dumpRoot.recycle()
                    }
                }
                return MapsActionResult(
                    success = false,
                    action = "select_location",
                    error = "Could not find or click location: $selectionDesc" + if (skipSponsored) " (non-sponsored)" else ""
                )
            }

            // Wait for the location details page to load
            waitForScreen(
                accessibilityService,
                "Maps location details after selecting from list",
                packageName = GOOGLE_MAPS_PACKAGE,
                success = { detectGoogleMapsScreenState(it) == GoogleMapsScreenState.LOCATION_DETAILS },
            )

            // Extract the actual address from the place details
            val finalRootNode = accessibilityService.getCurrentRootNode()
            val actualAddress = if (finalRootNode != null) {
                val extracted = extractAddressFromMaps(finalRootNode)
                finalRootNode.recycle()
                extracted ?: selectionDesc // Fallback to selection description if extraction fails
            } else {
                selectionDesc
            }

            return MapsActionResult(
                success = true,
                action = "select_location",
                location = actualAddress
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error selecting location from list", e)
            return MapsActionResult(
                success = false,
                action = "select_location",
                error = "Error selecting location: ${e.message}"
            )
        }
    }

    suspend fun searchGoogleMapsPhrase(searchPhrase: String): MapsActionResult {
        Log.d(TAG, "Attempting to search Google Maps with phrase: $searchPhrase")
        trackAction("searchGoogleMapsPhrase: $searchPhrase")

        try {
            // Launch Google Maps with geo: intent directly to search results
            val launchResult = launchGoogleMapsSearch(searchPhrase)
            if (!launchResult.success) {
                return MapsActionResult(
                    success = false,
                    action = "search_phrase",
                    location = searchPhrase,
                    error = "Failed to open Google Maps: ${launchResult.error}"
                )
            }
            Log.i(TAG, "Google Maps geo: search launched for phrase: $searchPhrase")

            val accessibilityService = WhizAccessibilityService.getInstance()
            if (accessibilityService == null) {
                logScreenAgentError("accessibility_unavailable", accessibilityUnavailableMessage(), "com.google.android.apps.maps")
                return MapsActionResult(
                    success = false,
                    action = "search_phrase",
                    location = searchPhrase,
                    error = accessibilityUnavailableMessage()
                )
            }

            val appReady = waitForAppReady(
                accessibilityService = accessibilityService,
                packageName = "com.google.android.apps.maps",
                maxWaitMs = currentToolDeadline()?.remainingMs() ?: 5000
            )
            if (!appReady) {
                val dumpRoot = accessibilityService.getCurrentRootNode()
                if (dumpRoot != null) {
                    dumpUIHierarchy(dumpRoot, "gmaps_app_not_ready", "Google Maps did not become ready in time")
                    dumpRoot.recycle()
                } else {
                    logScreenAgentError("gmaps_app_not_ready", "Google Maps did not become ready in time", "com.google.android.apps.maps")
                }
                return MapsActionResult(
                    success = false,
                    action = "search_phrase",
                    location = searchPhrase,
                    error = "Google Maps did not become ready in time"
                )
            }

            // Poll for search results to load
            val resultsLoaded = waitForCondition(maxWaitMs = 15000) {
                val node = accessibilityService.getRootNodeForPackage("com.google.android.apps.maps")
                if (node != null) {
                    // Dismiss "Exit navigation?" dialog if present
                    dismissExitNavigationDialog(node)
                    val state = detectGoogleMapsScreenState(node)
                    node.recycle()
                    state == GoogleMapsScreenState.SEARCH_RESULTS_LIST || state == GoogleMapsScreenState.LOCATION_DETAILS
                } else false
            }
            if (!resultsLoaded) {
                // Sample 5% (reduce to 1% at higher user volumes)
                if (Math.random() < 0.05) {
                    val dumpRoot = accessibilityService.getRootNodeForPackage("com.google.android.apps.maps")
                    if (dumpRoot != null) {
                        dumpUIHierarchy(dumpRoot, "gmaps_search_results_timeout", "Search results did not load in time", expectedFailure = true)
                        dumpRoot.recycle()
                    } else {
                        logScreenAgentError("gmaps_search_results_timeout", "Search results did not load in time", "com.google.android.apps.maps", expectedFailure = true)
                    }
                }
                return MapsActionResult(
                    success = false,
                    action = "search_phrase",
                    location = searchPhrase,
                    error = "Search results did not load in time"
                )
            }

            return MapsActionResult(
                success = true,
                action = "search_phrase",
                location = searchPhrase
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error searching Google Maps with phrase", e)
            return MapsActionResult(
                success = false,
                action = "search_phrase",
                location = searchPhrase,
                error = "Error searching with phrase: ${e.message}"
            )
        }
    }

    // ========== Google Maps Helper Functions ==========

    /**
     * Enum representing the different screen states in Google Maps.
     * Used for automatic detection of current UI state.
     */
    private enum class GoogleMapsScreenState {
        LOCATION_DETAILS,      // place_page_view exists - showing a location with Directions button
        DIRECTIONS_INPUT,      // directions_mode_tabs exists - directions/choose destination screen
        ACTIVE_NAVIGATION,     // Turn-by-turn navigation is active
        SEARCH_RESULTS_LIST,   // search_list_layout exists - showing search results list
        FILTERS_SCREEN,        // Filters/sort screen is open (has "Sort by", "Clear", "Apply")
        TRANSIT_ROUTE_DETAIL,  // Transit route detail screen (trip steps + "Start glanceable directions" button)
        SEARCH_LOADING,        // ProgressBar visible while Maps loads location/search results
        UNKNOWN
    }

    /**
     * Detects the current Google Maps screen state by checking for unique UI elements.
     */
    private fun detectGoogleMapsScreenState(rootNode: AccessibilityNodeInfo): GoogleMapsScreenState {
        // Check for place_page_view (location details page with Directions button)
        val placePageNodes = rootNode.findAccessibilityNodeInfosByViewId("com.google.android.apps.maps:id/place_page_view")
        if (placePageNodes != null && placePageNodes.isNotEmpty()) {
            placePageNodes.forEach { it.recycle() }
            Log.d(TAG, "Detected Google Maps screen state: LOCATION_DETAILS (place_page_view found)")
            return GoogleMapsScreenState.LOCATION_DETAILS
        }

        // Check for directions_mode_tabs (directions input screen)
        val directionsTabsNodes = rootNode.findAccessibilityNodeInfosByViewId("com.google.android.apps.maps:id/directions_mode_tabs")
        if (directionsTabsNodes != null && directionsTabsNodes.isNotEmpty()) {
            directionsTabsNodes.forEach { it.recycle() }
            Log.d(TAG, "Detected Google Maps screen state: DIRECTIONS_INPUT (directions_mode_tabs found)")
            return GoogleMapsScreenState.DIRECTIONS_INPUT
        }

        // Check for active navigation by looking for nav_container
        // This is the main navigation container that only exists during turn-by-turn navigation
        val navContainerNodes = rootNode.findAccessibilityNodeInfosByViewId("com.google.android.apps.maps:id/nav_container")
        if (navContainerNodes != null && navContainerNodes.isNotEmpty()) {
            navContainerNodes.forEach { it.recycle() }
            Log.d(TAG, "Detected Google Maps screen state: ACTIVE_NAVIGATION (nav_container found)")
            return GoogleMapsScreenState.ACTIVE_NAVIGATION
        }

        // Check for transit route detail screen
        // NOTE: trip_details_footer_layout also exists on the normal directions screen,
        // but that case is already caught above by the directions_mode_tabs check (DIRECTIONS_INPUT).
        // If we reach here, it means we have the footer but no mode tabs = transit route detail.
        val tripDetailsFooterNodes = rootNode.findAccessibilityNodeInfosByViewId("com.google.android.apps.maps:id/trip_details_footer_layout")
        if (tripDetailsFooterNodes != null && tripDetailsFooterNodes.isNotEmpty()) {
            tripDetailsFooterNodes.forEach { it.recycle() }
            Log.d(TAG, "Detected Google Maps screen state: TRANSIT_ROUTE_DETAIL (trip_details_footer_layout found, no directions_mode_tabs)")
            return GoogleMapsScreenState.TRANSIT_ROUTE_DETAIL
        }

        // Check for search results list by looking for search_list_layout
        val searchListNodes = rootNode.findAccessibilityNodeInfosByViewId("com.google.android.apps.maps:id/search_list_layout")
        if (searchListNodes != null && searchListNodes.isNotEmpty()) {
            searchListNodes.forEach { it.recycle() }
            Log.d(TAG, "Detected Google Maps screen state: SEARCH_RESULTS_LIST (search_list_layout found)")
            return GoogleMapsScreenState.SEARCH_RESULTS_LIST
        }

        // Check for Filters screen by looking for "Sort by" description and Clear/Apply buttons
        // The Filters screen has a unique combination of these elements
        val filtersIndicators = mutableListOf<AccessibilityNodeInfo>()
        findNodesByText(rootNode, "Sort by", filtersIndicators)
        if (filtersIndicators.isNotEmpty()) {
            // Also verify there's a "Clear" or "Apply" button
            val clearNodes = mutableListOf<AccessibilityNodeInfo>()
            findNodesByContentDescription(rootNode, "Clear", clearNodes)
            val applyNodes = mutableListOf<AccessibilityNodeInfo>()
            findNodesByContentDescription(rootNode, "Apply", applyNodes)

            if (clearNodes.isNotEmpty() || applyNodes.isNotEmpty()) {
                Log.d(TAG, "Detected Google Maps screen state: FILTERS_SCREEN (Sort by + Clear/Apply found)")
                return GoogleMapsScreenState.FILTERS_SCREEN
            }
        }

        // Check for search loading state: search omnibox is visible but results haven't
        // loaded yet (ProgressBar is showing). Earlier checks already ruled out LOCATION_DETAILS
        // and SEARCH_RESULTS_LIST, so if omnibox + ProgressBar are present, Maps is still loading.
        val omniboxNodes = rootNode.findAccessibilityNodeInfosByViewId("com.google.android.apps.maps:id/search_omnibox_container")
        if (omniboxNodes != null && omniboxNodes.isNotEmpty()) {
            omniboxNodes.forEach { it.recycle() }
            val progressNodes = mutableListOf<AccessibilityNodeInfo>()
            findNodesByClassName(rootNode, "android.widget.ProgressBar", progressNodes)
            if (progressNodes.isNotEmpty()) {
                progressNodes.forEach { it.recycle() }
                Log.d(TAG, "Detected Google Maps screen state: SEARCH_LOADING (omnibox + ProgressBar found)")
                return GoogleMapsScreenState.SEARCH_LOADING
            }
            progressNodes.forEach { it.recycle() }
        }

        // Note: "Arriving at" screen (post-navigation arrival) is intentionally treated as UNKNOWN
        // because pressing back from it goes to the main search page, not a useful state.
        // When UNKNOWN, the code will search for the address using the search bar.

        Log.d(TAG, "Detected Google Maps screen state: UNKNOWN")
        return GoogleMapsScreenState.UNKNOWN
    }

    private fun extractAddressFromMaps(rootNode: AccessibilityNodeInfo): String? {
        // Try to extract the place name and address from the place details screen
        // Look for the title (place name) and subtitle (address)

        // First try to find the title TextView (place name)
        val titleNodes = rootNode.findAccessibilityNodeInfosByViewId("com.google.android.apps.maps:id/title")
        val placeName = if (titleNodes != null && titleNodes.isNotEmpty()) {
            val name = titleNodes[0].text?.toString()
            titleNodes.forEach { it.recycle() }
            name
        } else {
            null
        }

        // Then try to find the subtitle TextView (address)
        val subtitleNodes = rootNode.findAccessibilityNodeInfosByViewId("com.google.android.apps.maps:id/subtitle")
        val address = if (subtitleNodes != null && subtitleNodes.isNotEmpty()) {
            val addr = subtitleNodes[0].text?.toString()
            subtitleNodes.forEach { it.recycle() }
            addr
        } else {
            null
        }

        // Combine place name and address
        return when {
            placeName != null && address != null -> "$placeName, $address"
            address != null -> address
            placeName != null -> placeName
            else -> {
                Log.w(TAG, "Could not extract address from Maps place details")
                null
            }
        }
    }

    /**
     * Combined function to click and type into Google Maps search box in one operation.
     * This avoids the race condition of clicking, recycling, then trying to find the node again.
     */
    private fun clickAndTypeGoogleMapsSearch(
        rootNode: AccessibilityNodeInfo,
        query: String
    ): Boolean {
        // Try to find search box by resource ID - check both possible IDs
        val resourceIds = listOf(
            "com.google.android.apps.maps:id/search_omnibox_text_box",   // Initial state
            "com.google.android.apps.maps:id/search_omnibox_edit_text"   // When focused
        )

        for (resourceId in resourceIds) {
            val searchBoxNodes = rootNode.findAccessibilityNodeInfosByViewId(resourceId)
            if (searchBoxNodes != null && searchBoxNodes.isNotEmpty()) {
                for (node in searchBoxNodes) {
                    // Click to focus (if clickable)
                    if (node.isClickable) {
                        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }

                    // Set the text
                    val arguments = Bundle()
                    arguments.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query)
                    val success = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)

                    if (success) {
                        Log.d(TAG, "Clicked and entered search query in Google Maps via $resourceId")
                        searchBoxNodes.forEach { it.recycle() }
                        return true
                    }
                }
                searchBoxNodes.forEach { it.recycle() }
            }
        }

        // Fallback: try finding by "Search here" text
        val textNodes = mutableListOf<AccessibilityNodeInfo>()
        findNodesByText(rootNode, "Search here", textNodes)
        for (node in textNodes) {
            if (node.isClickable) {
                node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            val arguments = Bundle()
            arguments.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query)
            val success = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
            if (success) {
                Log.d(TAG, "Clicked and entered search query via text match")
                textNodes.forEach { it.recycle() }
                return true
            }
        }
        textNodes.forEach { it.recycle() }

        Log.w(TAG, "Could not find Google Maps search box to click and type")
        return false
    }

    /**
     * Press Enter to submit a Google Maps search query.
     * This submits the search exactly as typed, getting location-aware results near the user.
     * Use this instead of clicking autocomplete suggestions for address searches.
     */
    private fun pressEnterToSubmitSearch(rootNode: AccessibilityNodeInfo): Boolean {
        Log.d(TAG, "Pressing Enter to submit Google Maps search")
        val searchFields = rootNode.findAccessibilityNodeInfosByViewId("com.google.android.apps.maps:id/search_omnibox_edit_text")
            ?: rootNode.findAccessibilityNodeInfosByViewId("com.google.android.apps.maps:id/search_omnibox_text_box")
        val imeActionPerformed = searchFields?.firstOrNull()?.let { performImeEnter(it) } ?: false
        searchFields?.forEach { it.recycle() }

        if (imeActionPerformed) {
            Log.d(TAG, "Successfully submitted search via Enter key")
        } else {
            Log.w(TAG, "Failed to submit search via Enter key")
        }
        return imeActionPerformed
    }

    private fun clickMatchingSuggestion(rootNode: AccessibilityNodeInfo, query: String, accessibilityService: WhizAccessibilityService): Pair<Boolean, Boolean> {
        // Look for the typed_suggest_container RecyclerView
        val suggestContainerNodes = rootNode.findAccessibilityNodeInfosByViewId("com.google.android.apps.maps:id/typed_suggest_container")

        if (suggestContainerNodes != null && suggestContainerNodes.isNotEmpty()) {
            for (containerNode in suggestContainerNodes) {
                if (containerNode.childCount > 0) {
                    // First pass: try to find exact match (case-insensitive)
                    for (i in 0 until containerNode.childCount) {
                        val child = containerNode.getChild(i)
                        if (child != null && child.isClickable) {
                            val suggestionText = getSuggestionText(child)
                            if (suggestionText != null && suggestionText.equals(query, ignoreCase = true)) {
                                Log.d(TAG, "Found exact matching suggestion: '$suggestionText'")
                                val hasSeeLocations = checkForSeeLocations(child)
                                val clicked = child.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                child.recycle()
                                containerNode.recycle()
                                suggestContainerNodes.forEach { it.recycle() }
                                if (clicked) {
                                    Log.d(TAG, "Clicked matching suggestion${if (hasSeeLocations) " (See locations)" else ""}")
                                    return Pair(true, hasSeeLocations)
                                }
                            }
                            child.recycle()
                        }
                    }

                    // No exact match found - don't click first suggestion as it may be different
                    // (e.g., "Trader Joe's near me open now" instead of "Trader Joe's near me")
                    Log.d(TAG, "No exact match found in suggestions, will press Enter to submit search")
                }
                containerNode.recycle()
            }
        }

        // No exact match found - press Enter to submit the search exactly as typed
        Log.d(TAG, "No clickable suggestions found, trying to press Enter to submit search")
        // Find the search field and perform IME action
        val searchFields = rootNode.findAccessibilityNodeInfosByViewId("com.google.android.apps.maps:id/search_omnibox_edit_text")
            ?: rootNode.findAccessibilityNodeInfosByViewId("com.google.android.apps.maps:id/search_omnibox_text_box")
        val imeActionPerformed = searchFields?.firstOrNull()?.let { performImeEnter(it) } ?: false
        searchFields?.forEach { it.recycle() }

        if (imeActionPerformed) {
            Log.d(TAG, "Successfully submitted search via Enter key")
            return Pair(true, false)
        }

        Log.w(TAG, "Could not find or click any suggestions, and Enter key failed")
        return Pair(false, false)
    }

    private fun getSuggestionText(node: AccessibilityNodeInfo): String? {
        // Try to get text from TextViews in the suggestion node
        if (node.className == "android.widget.TextView" && node.text != null) {
            return node.text.toString()
        }

        // Search children for TextView
        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                val text = getSuggestionText(child)
                child.recycle()
                if (text != null) {
                    return text
                }
            }
        }

        return null
    }

    private fun checkForSeeLocations(node: AccessibilityNodeInfo): Boolean {
        // Check if this node or its children contain "See locations" text
        if (node.text?.toString()?.contains("See locations", ignoreCase = true) == true) {
            return true
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                val found = checkForSeeLocations(child)
                child.recycle()
                if (found) {
                    return true
                }
            }
        }

        return false
    }

    /**
     * Scroll the Google Maps search results list down to reveal more results.
     * Used when all visible results are sponsored ads.
     * @return true if scroll was performed successfully
     */
    private suspend fun scrollGoogleMapsResultsList(): Boolean {
        val accessibilityService = WhizAccessibilityService.getInstance()
        if (accessibilityService == null) {
            Log.w(TAG, "Accessibility service not available for scrolling")
            return false
        }

        // Get screen dimensions for gesture coordinates
        val displayMetrics = context.resources.displayMetrics
        val screenWidth = displayMetrics.widthPixels
        val screenHeight = displayMetrics.heightPixels

        // Calculate swipe coordinates (swipe UP from bottom to top to scroll DOWN and reveal more results)
        // Use 50% of screen height to scroll enough to reveal results further down the list
        val centerX = screenWidth / 2f
        val startY = screenHeight * 0.75f  // Start at 75% down the screen
        val endY = screenHeight * 0.25f    // End at 25% down the screen (swipe upward to scroll down)

        Log.d(TAG, "Performing scroll gesture on Maps results list (swipe from $startY to $endY)")
        val scrolled = accessibilityService.performScrollGesture(
            centerX, startY, centerX, endY, duration = 300
        )

        if (scrolled) {
            Log.d(TAG, "Successfully scrolled Maps results list")
        } else {
            Log.w(TAG, "Failed to scroll Maps results list")
        }

        return scrolled
    }

    private fun clickGoogleMapsDirections(rootNode: AccessibilityNodeInfo, accessibilityService: WhizAccessibilityService): Boolean {
        // Use Android's built-in search (no depth limit) - the Directions button can be ~22 levels deep
        val freshRoot = accessibilityService.getCurrentRootNode()
        if (freshRoot == null) {
            Log.w(TAG, "Could not get fresh root node for Directions button search")
            return false
        }

        // Returns true if one of the candidates is (or has a clickable ancestor that is) the
        // Directions button and the click succeeded.
        fun tryClickDirections(candidates: List<AccessibilityNodeInfo>, source: String): Boolean {
            for (node in candidates) {
                val desc = node.contentDescription?.toString() ?: ""
                // Match the Directions button (content-desc starts with "Directions to") or text is "Directions"
                if (desc.startsWith("Directions to", ignoreCase = true) || node.text?.toString() == "Directions") {
                    // If the node itself is clickable, click it directly
                    if (node.isClickable) {
                        val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        if (clicked) {
                            Log.d(TAG, "Clicked Directions button directly ($source)")
                            return true
                        }
                    }
                    // Otherwise find clickable parent
                    val clickableNode = findClickableParent(node)
                    if (clickableNode != null) {
                        val clicked = clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        clickableNode.recycle()
                        if (clicked) {
                            Log.d(TAG, "Clicked Directions button via parent ($source)")
                            return true
                        }
                    }
                }
            }
            return false
        }

        val directionNodes = freshRoot.findAccessibilityNodeInfosByText("Directions")
        Log.d(TAG, "Found ${directionNodes.size} nodes matching 'Directions' via built-in search")

        if (tryClickDirections(directionNodes, "built-in search")) {
            directionNodes.forEach { it.recycle() }
            freshRoot.recycle()
            return true
        }
        directionNodes.forEach { it.recycle() }

        // Fallback: manually walk the tree. Newer Google Maps place sheets render the
        // Directions/Details/Save action row inside a Compose view (GmmComposeView), whose
        // virtual nodes are not returned by findAccessibilityNodeInfosByText - that search
        // comes back empty even though a TextView with text "Directions" is on screen.
        val traversedNodes = mutableListOf<AccessibilityNodeInfo>()
        findNodesByText(freshRoot, "Directions", traversedNodes)
        Log.d(TAG, "Found ${traversedNodes.size} nodes matching 'Directions' via tree traversal")

        if (tryClickDirections(traversedNodes, "tree traversal")) {
            freshRoot.recycle()
            return true
        }
        freshRoot.recycle()

        Log.w(TAG, "Could not find Directions button")
        return false
    }

    /**
     * True when the directions sheet shows a tappable Start button: either a clickable
     * Button with text "Start", or a "Start" label whose parent is a clickable Button
     * described as "Start". Shared by the directions-screen wait and the post-mode-switch
     * wait so both agree on what "ready to start" looks like.
     */
    private fun hasClickableStartButton(root: AccessibilityNodeInfo): Boolean {
        val startNodes = root.findAccessibilityNodeInfosByText("Start")
        val hasStart = startNodes.any { node ->
            if (node.isClickable && node.className == "android.widget.Button") {
                true
            } else {
                val parent = node.parent
                val parentMatch = parent != null && parent.isClickable &&
                    parent.className == "android.widget.Button" &&
                    parent.contentDescription?.toString()?.equals("Start") == true
                parent?.recycle()
                parentMatch
            }
        }
        startNodes.forEach { it.recycle() }
        return hasStart
    }

    /**
     * The transport tab Maps currently has selected on the directions screen, as the leading
     * part of its content description ("Driving mode", "Transit mode", "Bicycling mode", ...),
     * or null if no selected tab is found. Maps remembers the user's last mode, so when the
     * caller did not request one this is the only way to know which screen we are on.
     */
    private fun currentlySelectedTransportMode(root: AccessibilityNodeInfo): String? {
        var selected: String? = null
        val modeNodes = root.findAccessibilityNodeInfosByText("mode")
        for (modeNode in modeNodes) {
            val desc = modeNode.contentDescription?.toString()
            if (modeNode.isSelected && desc != null && desc.contains("mode", ignoreCase = true)) {
                selected = desc.substringBefore(":").trim()
                break
            }
        }
        modeNodes.forEach { it.recycle() }
        return selected
    }

    /** True while Maps is still computing a route (bottom sheet reads "Finding best route..."). */
    private fun isRouteStillComputing(root: AccessibilityNodeInfo): Boolean {
        val nodes = root.findAccessibilityNodeInfosByText("Finding best route")
        val computing = nodes.isNotEmpty()
        nodes.forEach { it.recycle() }
        return computing
    }

    /**
     * [transitTabSelected]: the caller already saw the Transit tab selected on the directions
     * screen (see the wait in getGoogleMapsDirections). Used only when [mode] is null, where it
     * takes precedence over re-reading the tab, which is unreliable while Maps is loading routes.
     */
    private suspend fun selectTransportModeAndStart(
        rootNode: AccessibilityNodeInfo,
        mode: String?,
        accessibilityService: WhizAccessibilityService,
        transitTabSelected: Boolean = false,
    ): Boolean {
        // If no mode specified, just click Start without changing the mode
        if (mode == null) {
            Log.d(TAG, "No mode specified, using currently selected mode")
            // Skip to clicking Start button at the end
        } else {
            // Map mode to content description pattern
            val modeText = when (mode.lowercase()) {
                "drive" -> "Driving mode"
                "walk" -> "Walking mode"
                "bike" -> "Bicycling mode"
                "transit" -> "Transit mode"
                else -> {
                    Log.w(TAG, "Unknown mode: $mode, using currently selected mode")
                    null
                }
            }

            // Only change mode if we have a valid modeText
            if (modeText != null) {
                // Get a fresh root node from the accessibility service (the polling loop root may be stale)
                val freshRoot = accessibilityService.getCurrentRootNode()
                if (freshRoot == null) {
                    Log.w(TAG, "Could not get fresh root node for transport mode selection")
                } else {
                    val currentlySelected = currentlySelectedTransportMode(freshRoot)
                    Log.d(TAG, "Currently selected transport mode: $currentlySelected, desired: $modeText")

                    // If the mode is not already selected, click it
                    if (currentlySelected != modeText) {
                        // Use Android's built-in findAccessibilityNodeInfosByText (searches both text and content-description, no depth limit)
                        val modeNodes = freshRoot.findAccessibilityNodeInfosByText(modeText)
                        Log.d(TAG, "Found ${modeNodes.size} nodes matching '$modeText' via built-in search")

                        var modeChanged = false
                        for (node in modeNodes) {
                            val desc = node.contentDescription?.toString()
                            if (desc != null && desc.contains(modeText, ignoreCase = true)) {
                                val clickableNode = findClickableParent(node)
                                if (clickableNode != null) {
                                    val clicked = clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                    clickableNode.recycle()
                                    if (clicked) {
                                        Log.d(TAG, "Selected transport mode: $modeText")
                                        modeChanged = true
                                        break
                                    }
                                }
                            }
                        }
                        modeNodes.forEach { it.recycle() }

                        if (!modeChanged && currentlySelected != modeText) {
                            Log.w(TAG, "Could not change transport mode to: $modeText")
                            // Continue anyway - might already be on correct mode
                        }

                        // Switching tabs makes Maps recompute the route for the new mode. Until
                        // that finishes the sheet shows "Finding best route..." and there is no
                        // Start button at all; a fixed 500ms sleep here lost that race in every
                        // captured bike-mode failure (dumps 1580, 1631, 1671 → bugs 1581/1632/1672).
                        // Wait for the route to be ready instead. Ceiling 6s: with the 15s appReady
                        // + 10s directions waits above and the 5s verify budget below, worst case
                        // stays under the 40s server timeout (whizvoice/maps_tools.py).
                        if (modeChanged) {
                            val routeReady = waitForCondition(maxWaitMs = currentToolDeadline()?.remainingMs() ?: 6000, maxIntervalMs = 300) {
                                val root = accessibilityService.getCurrentRootNode()
                                    ?: return@waitForCondition false
                                val ready = when {
                                    isRouteStillComputing(root) -> false
                                    // Transit has no Start button; the route list is the ready state.
                                    modeText == "Transit mode" -> true
                                    else -> hasClickableStartButton(root)
                                }
                                root.recycle()
                                ready
                            }
                            if (!routeReady) {
                                Log.w(TAG, "Route not ready 6s after switching to $modeText; trying Start anyway")
                            }
                        }
                    }
                    freshRoot.recycle()
                }
            }
        }

        // The transit route list has no Start button of its own, but the Driving sheet's Start
        // stays in the tree after the tab switch and tapping it does nothing (2026-11-27: cost
        // a 2.5s verify window every transit call). When we know the mode is transit (we were
        // asked for it, or the caller saw the Transit tab selected) and the mode tabs are on
        // screen, go straight to the route cards. Without the tabs we may be on a transit trip
        // page whose Start is real, so that case still taps Start as before.
        val knownTransit = mode?.lowercase() == "transit" || (mode == null && transitTabSelected)
        val onTransitRouteList = knownTransit && run {
            val root = accessibilityService.getCurrentRootNode() ?: return@run false
            val tabs = root.findAccessibilityNodeInfosByViewId("com.google.android.apps.maps:id/directions_mode_tabs")
            val hasTabs = tabs.isNotEmpty()
            tabs.forEach { it.recycle() }
            root.recycle()
            hasTabs
        }
        if (onTransitRouteList) {
            Log.d(TAG, "Transit route list: skipping the Start button, going to route cards")
        }

        // Now click the Start button using built-in search (no depth limit)
        val freshStartRoot = if (onTransitRouteList) null else accessibilityService.getCurrentRootNode()
        if (freshStartRoot != null) {
            val startNodes = freshStartRoot.findAccessibilityNodeInfosByText("Start")

            for (node in startNodes) {
                if (node.isClickable && node.className == "android.widget.Button") {
                    // Direct match - clickable Button with "Start" text
                    val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    node.recycle()
                    if (clicked) {
                        Log.d(TAG, "Clicked Start button")
                        startNodes.forEach { it.recycle() }
                        freshStartRoot.recycle()

                        // The "Start this trip?" dialog (shown when a trip is already active) is
                        // handled inside verifyNavigationStarted's poll, so no fixed delay here.
                        // Check for and dismiss welcome popup (no wait needed - detect by text)
                        dismissGoogleMapsWelcomePopup(accessibilityService)

                        return true
                    }
                } else if (node.text?.toString() == "Start" || node.contentDescription?.toString() == "Start") {
                    // Child View with text="Start" but not clickable - find clickable parent Button
                    val clickableParent = findClickableParent(node)
                    if (clickableParent != null && clickableParent.contentDescription?.toString() == "Start") {
                        val clicked = clickableParent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        clickableParent.recycle()
                        if (clicked) {
                            Log.d(TAG, "Clicked Start button via clickable parent")
                            node.recycle()
                            startNodes.forEach { it.recycle() }
                            freshStartRoot.recycle()

                            dismissGoogleMapsWelcomePopup(accessibilityService)

                            return true
                        }
                    } else {
                        clickableParent?.recycle()
                    }
                }
                node.recycle()
            }
            freshStartRoot.recycle()
        }

        if (!onTransitRouteList) {
            Log.w(TAG, "Could not find or click Start button")
        }

        // For transit mode, we need to click a route first, then find the Start button.
        // That also applies when no mode was requested and Maps opened on its remembered
        // Transit tab: the screen is a transit route list with no Start button, so the
        // only way forward is the transit path (dumps 1578/1579/1630/1668-1670, bugs
        // 1581/1632/1672 — "Selected null mode but Start button not found").
        val transitSelectedByDefault = mode == null && (transitTabSelected || run {
            val root = accessibilityService.getCurrentRootNode() ?: return@run false
            val selected = currentlySelectedTransportMode(root)
            root.recycle()
            selected?.contains("Transit", ignoreCase = true) == true
        })
        if (transitSelectedByDefault) {
            Log.d(TAG, "No mode requested and Maps is on the Transit tab (seen during wait: $transitTabSelected); taking the transit path")
        }
        if (mode?.lowercase() == "transit" || transitSelectedByDefault) {
            Log.d(TAG, "Transit mode: looking for route options to click first")

            // Poll for transit route cards. Two generations of Maps are handled:
            //  1. Older builds expose each card's header as trip_card_main_header (id lookup,
            //     Android's built-in search, no depth limit).
            //  2. Oct 2026 builds ship the trip list with NO resource ids at all. Every card is a
            //     clickable container whose descendants include a node with content description
            //     "Duration N min" (seen as a TextView in Dec 2025 dumps and a LinearLayout in
            //     Oct 2026 dumps), so that label is the stable, id-free signal for "this is a trip".
            // The id path is tried first each attempt so older layouts keep their exact behaviour.
            // Intelligent wait (same shape as the directions-screen wait above): succeed the
            // moment trip cards are on screen, and stop early on outcomes that polling cannot
            // change — Maps reporting no route, or the user leaving Maps — instead of burning
            // the whole ceiling. Ceiling 5s matches the previous 25 x 200ms loop.
            var tripCardNodeList = emptyList<AccessibilityNodeInfo>()
            var transitRoot: AccessibilityNodeInfo? = null
            var transitFailure: String? = null
            waitForCondition(maxWaitMs = currentToolDeadline()?.remainingMs() ?: 5000, maxIntervalMs = 300) {
                val root = accessibilityService.getCurrentRootNode()
                    ?: return@waitForCondition false

                val pkg = root.packageName?.toString()
                if (pkg != null && pkg != "com.google.android.apps.maps") {
                    transitFailure = "User navigated away from Google Maps (now in $pkg)"
                    root.recycle()
                    return@waitForCondition true
                }
                for (errText in listOf("Can't find route", "Directions are not available", "No route found")) {
                    val errNodes = root.findAccessibilityNodeInfosByText(errText)
                    val found = errNodes.isNotEmpty()
                    errNodes.forEach { it.recycle() }
                    if (found) {
                        transitFailure = "Maps could not find a route: $errText"
                        root.recycle()
                        return@waitForCondition true
                    }
                }

                var cards = root.findAccessibilityNodeInfosByViewId("com.google.android.apps.maps:id/trip_card_main_header")
                if (cards.isEmpty()) {
                    val durationNode = findTopmostTransitDurationNode(root)
                    if (durationNode != null) {
                        Log.d(TAG, "Transit mode: no trip_card_main_header ids; matched trip card by '${durationNode.contentDescription}' label")
                        cards = listOf(durationNode)
                    }
                }
                if (cards.isEmpty()) {
                    root.recycle()
                    return@waitForCondition false
                }
                tripCardNodeList = cards
                transitRoot = root
                true
            }

            if (transitFailure != null) {
                Log.w(TAG, "Transit mode: giving up early: $transitFailure")
                return false
            }
            val cardsRoot = transitRoot ?: run {
                Log.w(TAG, "Transit mode: no trip cards appeared within 5s")
                return false
            }

            if (tripCardNodeList.isNotEmpty()) {
                val tripCardNode = tripCardNodeList[0]
                val clickableRoute = findClickableParent(tripCardNode)
                if (clickableRoute != null) {
                    clickableRoute.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    clickableRoute.recycle()
                    Log.d(TAG, "Clicked first transit route option")

                    // Google Maps now goes directly to trip details after clicking a card
                    // (previously required clicking "Start glanceable directions" button)
                    tripCardNodeList.forEach { it.recycle() }
                    cardsRoot.recycle()
                    return true
                } else {
                    Log.w(TAG, "Transit mode: could not find clickable parent for trip card")
                }
            } else {
                Log.w(TAG, "Transit mode: no trip cards found in UI")
            }
            tripCardNodeList.forEach { it.recycle() }
            cardsRoot.recycle()
        }

        return false
    }

    /**
     * Id-free transit trip-card detection for Google Maps. Returns the node carrying the
     * topmost "Duration N min" content description that sits inside a clickable card, or
     * null if none. The caller clicks the node's clickable ancestor, exactly as it does for
     * the id-based trip_card_main_header match, so the two paths converge.
     */
    private fun findTopmostTransitDurationNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val allNodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, allNodes)
        var best: AccessibilityNodeInfo? = null
        var bestTop = Int.MAX_VALUE
        for (node in allNodes) {
            val desc = node.contentDescription?.toString() ?: ""
            if (!desc.startsWith("Duration ", ignoreCase = true)) continue
            val clickableCard = findClickableParent(node) ?: continue
            clickableCard.recycle()
            val bounds = android.graphics.Rect().also { node.getBoundsInScreen(it) }
            if (bounds.top < bestTop) {
                best?.recycle()
                best = AccessibilityNodeInfo.obtain(node)
                bestTop = bounds.top
            }
        }
        allNodes.forEach { it.recycle() }
        return best
    }

    private fun dismissGoogleMapsWelcomePopup(accessibilityService: WhizAccessibilityService) {
        try {
            val rootNode = accessibilityService.getCurrentRootNode() ?: return

            // First check if welcome popup exists by looking for the title text
            val welcomeNodes = mutableListOf<AccessibilityNodeInfo>()
            findNodesByText(rootNode, "Welcome to Google Maps navigation", welcomeNodes)

            if (welcomeNodes.isEmpty()) {
                Log.d(TAG, "No welcome popup detected")
                rootNode.recycle()
                return
            }
            welcomeNodes.forEach { it.recycle() }

            // Found welcome popup, click OK to dismiss
            val okNodes = mutableListOf<AccessibilityNodeInfo>()
            findNodesByText(rootNode, "OK", okNodes)

            try {
                for (node in okNodes) {
                    val clickableNode = findClickableParent(node)
                    if (clickableNode != null) {
                        val clicked = clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        clickableNode.recycle()
                        if (clicked) {
                            Log.d(TAG, "Dismissed Google Maps welcome popup")
                            return
                        }
                    }
                }
            } finally {
                okNodes.forEach { it.recycle() }
                rootNode.recycle()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error dismissing welcome popup: ${e.message}")
        }
    }

    /**
     * If Maps is showing its "Start this trip?" dialog, confirm it. Returns true when the
     * dialog was found and its positive button clicked, false when there is no dialog (the
     * common case) or it could not be clicked. Has no delay of its own: it is polled from
     * verifyNavigationStarted, so a late dialog is caught whenever it appears.
     */
    private fun dismissStartThisTripDialog(accessibilityService: WhizAccessibilityService): Boolean {
        try {
            val rootNode = accessibilityService.getCurrentRootNode() ?: return false

            // Match the dialog by its title text first; Maps has been dropping resource ids
            // (the Oct 2026 transit list has none), so the dialog_title id is only a fallback.
            val titleByText = rootNode.findAccessibilityNodeInfosByText("Start this trip?")
            var hasStartTripDialog = titleByText.isNotEmpty()
            titleByText.forEach { it.recycle() }
            if (!hasStartTripDialog) {
                val titleNodes = rootNode.findAccessibilityNodeInfosByViewId("com.google.android.apps.maps:id/dialog_title")
                hasStartTripDialog = titleNodes.any { it.text?.toString() == "Start this trip?" }
                titleNodes.forEach { it.recycle() }
            }

            if (!hasStartTripDialog) {
                rootNode.recycle()
                return false
            }

            Log.d(TAG, "Found 'Start this trip?' dialog, clicking 'Start trip' button")

            // Click the positive button ("Start trip"): by id, else by its label.
            var positiveButtons = rootNode.findAccessibilityNodeInfosByViewId("com.google.android.apps.maps:id/dialog_positive_button")
            if (positiveButtons.isEmpty()) {
                positiveButtons = rootNode.findAccessibilityNodeInfosByText("Start trip")
            }
            try {
                for (button in positiveButtons) {
                    val target = if (button.isClickable) button else findClickableParent(button)
                    if (target != null) {
                        val clicked = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        if (target !== button) target.recycle()
                        if (clicked) {
                            Log.d(TAG, "Dismissed 'Start this trip?' dialog by clicking 'Start trip'")
                            return true
                        }
                    }
                }
                Log.w(TAG, "Could not click 'Start trip' button in dialog")
            } finally {
                positiveButtons.forEach { it.recycle() }
                rootNode.recycle()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error dismissing 'Start this trip?' dialog: ${e.message}")
        }
        return false
    }

    /**
     * A first-run dialog Maps puts over an already-running navigation. The screen reads UNKNOWN
     * until it is dismissed. Each is matched by its title (id, else text) and dismissed by its
     * positive button (id, else label); nothing is clicked unless the title matched first.
     */
    private data class MapsNavigationDialog(
        val name: String,
        val titleId: String,
        val titleText: String,
        val buttonId: String,
        val buttonText: String,
    )

    /** Seen in order on a fresh device's first navigation (CI emulator, 2026-11-28/29). */
    private val mapsNavigationFirstRunDialogs = listOf(
        MapsNavigationDialog(
            name = "Welcome to Google Maps Navigation",
            titleId = "com.google.android.apps.maps:id/navigation_welcome_title_text",
            titleText = "Welcome to Google Maps Navigation",
            buttonId = "android:id/button1",
            buttonText = "Got it",
        ),
        MapsNavigationDialog(
            name = "How navigation data makes Maps better",
            titleId = "com.google.android.apps.maps:id/dialog_title",
            titleText = "How navigation data makes Maps better",
            buttonId = "com.google.android.apps.maps:id/dialog_positive_button",
            buttonText = "Dismiss",
        ),
    )

    /** Dismisses whichever of [mapsNavigationFirstRunDialogs] is showing; false if none is. */
    private fun dismissNavigationWelcomeDialog(accessibilityService: WhizAccessibilityService): Boolean {
        try {
            val rootNode = accessibilityService.getCurrentRootNode() ?: return false
            try {
                val dialog = mapsNavigationFirstRunDialogs.firstOrNull { isMapsDialogShowing(rootNode, it) }
                    ?: return false
                Log.d(TAG, "Found '${dialog.name}' dialog, clicking '${dialog.buttonText}'")

                var buttons = rootNode.findAccessibilityNodeInfosByViewId(dialog.buttonId)
                if (buttons.isEmpty()) {
                    buttons = rootNode.findAccessibilityNodeInfosByText(dialog.buttonText)
                }
                try {
                    for (button in buttons) {
                        val target = if (button.isClickable) button else findClickableParent(button)
                        if (target != null) {
                            val clicked = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            if (target !== button) target.recycle()
                            if (clicked) {
                                Log.d(TAG, "Dismissed the '${dialog.name}' dialog by clicking '${dialog.buttonText}'")
                                return true
                            }
                        }
                    }
                    Log.w(TAG, "Could not click '${dialog.buttonText}' in the '${dialog.name}' dialog")
                } finally {
                    buttons.forEach { it.recycle() }
                }
            } finally {
                rootNode.recycle()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error dismissing a Maps navigation first-run dialog: ${e.message}")
        }
        return false
    }

    /** The dialog's title is on screen, found by id with the expected text, else by text alone. */
    private fun isMapsDialogShowing(rootNode: AccessibilityNodeInfo, dialog: MapsNavigationDialog): Boolean {
        val byId = rootNode.findAccessibilityNodeInfosByViewId(dialog.titleId)
        // dialog_title is a shared id ("Start this trip?" uses it too), so the text must match.
        var showing = byId.any { it.text?.toString()?.trim() == dialog.titleText }
        byId.forEach { it.recycle() }
        if (!showing) {
            val byText = rootNode.findAccessibilityNodeInfosByText(dialog.titleText)
            showing = byText.isNotEmpty()
            byText.forEach { it.recycle() }
        }
        return showing
    }

    private fun dismissExitNavigationDialog(rootNode: AccessibilityNodeInfo): Boolean {
        try {
            val exitNavNodes = mutableListOf<AccessibilityNodeInfo>()
            findNodesByText(rootNode, "Exit navigation?", exitNavNodes)

            if (exitNavNodes.isEmpty()) {
                return false
            }

            Log.d(TAG, "Found 'Exit navigation?' dialog, clicking 'Yes' to dismiss")

            val yesNodes = mutableListOf<AccessibilityNodeInfo>()
            findNodesByText(rootNode, "Yes", yesNodes)

            for (node in yesNodes) {
                if (node.isClickable) {
                    val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    if (clicked) {
                        Log.d(TAG, "Dismissed 'Exit navigation?' dialog")
                        return true
                    }
                }
                // If the node itself isn't clickable, try finding a clickable parent
                val clickableParent = findClickableParent(node)
                if (clickableParent != null) {
                    val clicked = clickableParent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    clickableParent.recycle()
                    if (clicked) {
                        Log.d(TAG, "Dismissed 'Exit navigation?' dialog via clickable parent")
                        return true
                    }
                }
            }

            Log.w(TAG, "Found 'Exit navigation?' dialog but could not click 'Yes'")
            return false
        } catch (e: Exception) {
            Log.w(TAG, "Error dismissing 'Exit navigation?' dialog: ${e.message}")
            return false
        }
    }

    private fun findSelectedTransportMode(rootNode: AccessibilityNodeInfo): String? {
        // Look for a node with selected="true" in the transport modes area
        return findSelectedTransportModeRecursive(rootNode)
    }

    private fun findSelectedTransportModeRecursive(node: AccessibilityNodeInfo): String? {
        if (node.isSelected && node.contentDescription != null) {
            val desc = node.contentDescription.toString()
            if (desc.contains("mode:", ignoreCase = true)) {
                // Extract the mode name (e.g., "Bicycling mode: 1 minute" -> "Bicycling mode")
                return desc.substringBefore(":").trim()
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                val result = findSelectedTransportModeRecursive(child)
                child.recycle()
                if (result != null) {
                    return result
                }
            }
        }

        return null
    }

    private fun findNodesByContentDesc(node: AccessibilityNodeInfo, contentDesc: String, results: MutableList<AccessibilityNodeInfo>) {
        if (node.contentDescription?.toString()?.contains(contentDesc, ignoreCase = true) == true) {
            results.add(node)
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                findNodesByContentDesc(child, contentDesc, results)
                // Don't recycle here - let caller handle recycling
            }
        }
    }

    private fun clickGoogleMapsRecenter(rootNode: AccessibilityNodeInfo, accessibilityService: WhizAccessibilityService): Boolean {
        // Look for "Re-center" button by text
        val recenterNodes = mutableListOf<AccessibilityNodeInfo>()
        findNodesByText(rootNode, "Re-center", recenterNodes)

        for (node in recenterNodes) {
            // Find the clickable parent (FrameLayout)
            var clickableNode = node
            if (!node.isClickable && node.parent != null) {
                clickableNode = node.parent
            }

            if (clickableNode.isClickable) {
                val clicked = clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                node.recycle()
                if (clicked) {
                    Log.d(TAG, "Clicked Re-center button")
                    recenterNodes.forEach { it.recycle() }
                    return true
                }
            }
            node.recycle()
        }

        Log.w(TAG, "Could not find Re-center button")
        return false
    }

    private fun clickLocationFromList(rootNode: AccessibilityNodeInfo, position: Int?, fragment: String?, accessibilityService: WhizAccessibilityService, skipSponsored: Boolean = false): Boolean {
        // Find the RecyclerView containing the location list
        // Try typed_suggest_container first (search results), then search_list_layout (other views)
        var listNodes = rootNode.findAccessibilityNodeInfosByViewId("com.google.android.apps.maps:id/typed_suggest_container")
        Log.d(TAG, "Looking for typed_suggest_container: found ${listNodes?.size ?: 0}")

        if (listNodes == null || listNodes.isEmpty()) {
            listNodes = rootNode.findAccessibilityNodeInfosByViewId("com.google.android.apps.maps:id/search_list_layout")
            Log.d(TAG, "Looking for search_list_layout: found ${listNodes?.size ?: 0}")
        }

        if (listNodes == null || listNodes.isEmpty()) {
            Log.w(TAG, "Could not find location list RecyclerView (tried typed_suggest_container and search_list_layout)")
            return false
        }

        val listNode = listNodes[0]
        Log.d(TAG, "Found list with ${listNode.childCount} children, skipSponsored=$skipSponsored")

        // Debug: Log details of first few children to understand list structure
        if (skipSponsored) {
            Log.d(TAG, "=== DEBUG: Analyzing first 5 children of list ===")
            for (debugIdx in 0 until minOf(listNode.childCount, 5)) {
                val debugChild = listNode.getChild(debugIdx)
                if (debugChild != null) {
                    val isSponsored = isResultSponsored(debugChild)
                    val isFilter = isFilterChipRow(debugChild)
                    Log.d(TAG, "DEBUG Child $debugIdx: class=${debugChild.className}, clickable=${debugChild.isClickable}, sponsored=$isSponsored, filterRow=$isFilter, desc=${debugChild.contentDescription?.toString()?.take(50)}")
                    debugChild.recycle()
                } else {
                    Log.d(TAG, "DEBUG Child $debugIdx: NULL")
                }
            }
            Log.d(TAG, "=== END DEBUG ===")
        }

        // Position takes precedence over fragment
        if (position != null) {
            if (skipSponsored) {
                // Find the Nth non-sponsored result (1-indexed position)
                var nonSponsoredCount = 0
                for (i in 0 until listNode.childCount) {
                    val child = listNode.getChild(i) ?: continue

                    if (isResultSponsored(child)) {
                        Log.d(TAG, "Child $i is sponsored, skipping")
                        child.recycle()
                        continue
                    }

                    // Skip filter chip rows (e.g., "Open now", "Top rated" filter buttons)
                    if (isFilterChipRow(child)) {
                        Log.d(TAG, "Child $i is a filter chip row, skipping")
                        child.recycle()
                        continue
                    }

                    nonSponsoredCount++
                    if (nonSponsoredCount == position) {
                        Log.d(TAG, "Found non-sponsored result at index $i (position $position)")
                        Log.d(TAG, "Child $i: isClickable=${child.isClickable}, className=${child.className}")

                        // Find a clickable node - prefer descendants (e.g., Button inside FrameLayout)
                        var clickableNode: AccessibilityNodeInfo? = if (child.isClickable) child else null

                        // First try to find a clickable descendant
                        if (clickableNode == null) {
                            Log.d(TAG, "Child not clickable, searching for clickable descendant")
                            clickableNode = findClickableDescendant(child)
                            if (clickableNode != null) {
                                Log.d(TAG, "Found clickable descendant: ${clickableNode.className}")
                            }
                        }

                        // If no descendant, try walking up the parent tree
                        if (clickableNode == null) {
                            var parent = child.parent
                            var depth = 0
                            while (parent != null && clickableNode == null && depth < 5) {
                                Log.d(TAG, "  Parent depth $depth: isClickable=${parent.isClickable}, className=${parent.className}")
                                if (parent.isClickable) {
                                    clickableNode = parent
                                } else {
                                    parent = parent.parent
                                }
                                depth++
                            }
                        }

                        // If still nothing, try clicking the child directly anyway
                        if (clickableNode == null) {
                            Log.w(TAG, "No clickable node found, trying click on child directly")
                            clickableNode = child
                        }

                        val clicked = clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        child.recycle()
                        listNodes.forEach { it.recycle() }

                        if (clicked) {
                            Log.d(TAG, "Clicked non-sponsored location at position $position (actual index $i)")
                            return true
                        }
                        return false
                    }
                    child.recycle()
                }

                // If we get here, we didn't find enough non-sponsored results
                Log.w(TAG, "Could not find non-sponsored result at position $position (found $nonSponsoredCount non-sponsored)")
                listNodes.forEach { it.recycle() }
                return false
            } else {
                // Original behavior: Select by position (1-indexed, convert to 0-indexed)
                val targetIndex = position - 1

                if (targetIndex >= 0 && targetIndex < listNode.childCount) {
                    val child = listNode.getChild(targetIndex)
                    if (child != null) {
                        Log.d(TAG, "Child at index $targetIndex: isClickable=${child.isClickable}, className=${child.className}")

                        // Find a clickable node - prefer descendants (e.g., Button inside FrameLayout)
                        var clickableNode: AccessibilityNodeInfo? = if (child.isClickable) child else null

                        // First try to find a clickable descendant
                        if (clickableNode == null) {
                            Log.d(TAG, "Child not clickable, searching for clickable descendant")
                            clickableNode = findClickableDescendant(child)
                            if (clickableNode != null) {
                                Log.d(TAG, "Found clickable descendant: ${clickableNode.className}")
                            }
                        }

                        // If no descendant, try walking up the parent tree
                        if (clickableNode == null) {
                            var parent = child.parent
                            var depth = 0
                            while (parent != null && clickableNode == null && depth < 5) {
                                Log.d(TAG, "  Parent depth $depth: isClickable=${parent.isClickable}, className=${parent.className}")
                                if (parent.isClickable) {
                                    clickableNode = parent
                                } else {
                                    parent = parent.parent
                                }
                                depth++
                            }
                        }

                        // If still nothing, try clicking the child directly anyway
                        if (clickableNode == null) {
                            Log.w(TAG, "No clickable node found, trying click on child directly")
                            clickableNode = child
                        }

                        val clicked = clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        child.recycle()
                        listNodes.forEach { it.recycle() }

                        if (clicked) {
                            Log.d(TAG, "Clicked location at position $position (index $targetIndex)")
                            return true
                        }
                    }
                } else {
                    Log.w(TAG, "Invalid position $position (list has ${listNode.childCount} items)")
                    listNodes.forEach { it.recycle() }
                    return false
                }
            }
        } else if (fragment != null) {
            // Select by fragment match
            Log.d(TAG, "Searching for fragment '$fragment' in ${listNode.childCount} children")
            for (i in 0 until listNode.childCount) {
                val child = listNode.getChild(i)
                if (child != null) {
                    // Check if this item contains the fragment text
                    val found = containsText(child, fragment)
                    if (found) {
                        Log.d(TAG, "Child $i contains fragment '$fragment', attempting click")
                        Log.d(TAG, "Child $i: isClickable=${child.isClickable}, className=${child.className}, bounds=${getBoundsString(child)}")

                        // Try to find a clickable node - start with the child and walk up the tree
                        var clickableNode: AccessibilityNodeInfo? = if (child.isClickable) child else null

                        // Walk up the parent tree to find a clickable ancestor
                        if (clickableNode == null) {
                            var parent = child.parent
                            var depth = 0
                            while (parent != null && clickableNode == null && depth < 5) {
                                Log.d(TAG, "  Parent depth $depth: isClickable=${parent.isClickable}, className=${parent.className}")
                                if (parent.isClickable) {
                                    clickableNode = parent
                                } else {
                                    parent = parent.parent
                                }
                                depth++
                            }
                        }

                        // If still no clickable found, search for clickable descendant
                        if (clickableNode == null) {
                            Log.d(TAG, "No clickable ancestor found, searching for clickable descendant")
                            clickableNode = findClickableDescendant(child)
                            if (clickableNode != null) {
                                Log.d(TAG, "Found clickable descendant: ${clickableNode.className}")
                            }
                        }

                        // If still nothing, try clicking the child directly anyway
                        if (clickableNode == null) {
                            Log.w(TAG, "No clickable node found, trying click on child directly")
                            clickableNode = child
                        }

                        val clicked = clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        child.recycle()
                        listNodes.forEach { it.recycle() }

                        if (clicked) {
                            Log.d(TAG, "Clicked location matching fragment '$fragment'")
                            return true
                        } else {
                            Log.w(TAG, "Click action returned false for fragment '$fragment'")
                        }
                        return false
                    }
                    child.recycle()
                }
            }

            Log.w(TAG, "Could not find location matching fragment '$fragment'")
            listNodes.forEach { it.recycle() }
            return false
        }

        listNodes.forEach { it.recycle() }
        return false
    }

    private fun getBoundsString(node: AccessibilityNodeInfo): String {
        val bounds = android.graphics.Rect()
        node.getBoundsInScreen(bounds)
        return "[${bounds.left},${bounds.top}][${bounds.right},${bounds.bottom}]"
    }

    /**
     * Find a clickable descendant node within the given node tree.
     * Returns the first clickable node found, or null if none found.
     */
    private fun findClickableDescendant(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (child.isClickable) {
                return child
            }
            val descendant = findClickableDescendant(child)
            if (descendant != null) {
                return descendant
            }
        }
        return null
    }

    /**
     * Check if a search result node is a sponsored/ad result.
     * Sponsored results in Google Maps have an "About this ad" button.
     * IMPORTANT: This function does NOT recycle any nodes - caller is responsible for recycling.
     */
    private fun isResultSponsored(node: AccessibilityNodeInfo): Boolean {
        // Check if this node has "About this ad" content description
        if (node.contentDescription?.toString()?.equals("About this ad", ignoreCase = true) == true) {
            return true
        }

        // Check all descendants for "About this ad"
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (isResultSponsored(child)) {
                // Do NOT recycle child here - keep node tree intact
                return true
            }
        }

        return false
    }

    /**
     * Check if a node looks like a filter chip row rather than a search result.
     * Filter chip rows have text like "Open now", "Top rated", "Filters" but no "Directions" button.
     * In older Google Maps versions, real search results have a "Directions" button inside them.
     * In newer Google Maps versions (Compose-based UI), the "Directions" button may not appear in
     * the accessibility tree, so we rely on filter indicator text to detect filter chip rows.
     * IMPORTANT: This function does NOT recycle any nodes - caller is responsible for recycling.
     */
    private fun isFilterChipRow(node: AccessibilityNodeInfo): Boolean {
        // In older Google Maps versions, a real search result has a "Directions" button inside.
        // Fast-path: if Directions button is found, definitely a real search result.
        val directionsNodes = mutableListOf<AccessibilityNodeInfo>()
        findNodesByContentDescription(node, "Directions", directionsNodes)

        if (directionsNodes.isNotEmpty()) {
            // Has Directions button - this is a real search result, not a filter chip row
            Log.d(TAG, "Node has Directions button - is a search result")
            return false
        }

        // Check for filter-related text that indicates this is a filter chip row
        val filterIndicators = listOf("Open now", "Top rated", "Filters", "Sort by", "Price", "Rating")
        for (indicator in filterIndicators) {
            val indicatorNodes = mutableListOf<AccessibilityNodeInfo>()
            findNodesByText(node, indicator, indicatorNodes)
            if (indicatorNodes.isNotEmpty()) {
                Log.d(TAG, "Node contains filter indicator '$indicator' - is a filter chip row")
                return true
            }
        }

        // Also check content descriptions for filter indicators
        for (indicator in filterIndicators) {
            val indicatorNodes = mutableListOf<AccessibilityNodeInfo>()
            findNodesByContentDescription(node, indicator, indicatorNodes)
            if (indicatorNodes.isNotEmpty()) {
                Log.d(TAG, "Node contains filter indicator desc '$indicator' - is a filter chip row")
                return true
            }
        }

        // No filter indicators found. In newer Google Maps versions (Compose UI), search results
        // no longer include a "Directions" button in the accessibility tree, so absence of
        // "Directions" does NOT mean this is not a valid result. Treat as a valid search result.
        Log.d(TAG, "Node has no Directions button but no filter indicators - treating as valid search result (new UI)")
        return false
    }

    /**
     * Check if a node or its descendants contain the given text.
     * IMPORTANT: This function does NOT recycle any nodes - caller is responsible for recycling.
     * This is intentional so the node can still be clicked after this check.
     */
    private fun containsText(node: AccessibilityNodeInfo, text: String): Boolean {
        if (node.text?.toString()?.contains(text, ignoreCase = true) == true ||
            node.contentDescription?.toString()?.contains(text, ignoreCase = true) == true) {
            return true
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                val found = containsText(child, text)
                // Do NOT recycle child here - keep node tree intact for subsequent click operations
                if (found) return true
            }
        }

        return false
    }

    private fun getNodeTextRecursive(node: AccessibilityNodeInfo): String {
        val sb = StringBuilder()
        if (node.text != null) {
            sb.append(node.text)
        }
        if (node.contentDescription != null) {
            if (sb.isNotEmpty()) sb.append(" | ")
            sb.append("[desc:${node.contentDescription}]")
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                val childText = getNodeTextRecursive(child)
                if (childText.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append(" ")
                    sb.append(childText)
                }
                child.recycle()
            }
        }
        return sb.toString()
    }

    private fun findNodesByText(node: AccessibilityNodeInfo, text: String, results: MutableList<AccessibilityNodeInfo>) {
        if (node.text?.toString()?.contains(text, ignoreCase = true) == true ||
            node.contentDescription?.toString()?.contains(text, ignoreCase = true) == true) {
            results.add(node)
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                findNodesByText(child, text, results)
                // Don't recycle here - let caller handle recycling
            }
        }
    }

    /**
     * Wait for YouTube Music search results to load by checking the UI for indicators.
     * Looks for filter chips (Songs, Videos, Artists) or search result rows with type indicators.
     * Returns true if search results appear, false if timeout.
     */
    private suspend fun waitForSearchResultsToLoad(
        accessibilityService: WhizAccessibilityService,
    ): Boolean {
        return waitForScreen(
            accessibilityService,
            "YT Music search results (filter chips or a typed result row)",
            stillLoading = ytmSearchStillLoading,
            success = { rootNode ->
                // When the search deep link fires right after a song started, newer YT Music
                // keeps the expanded Now Playing page on top for several seconds and nothing
                // underneath is reachable. Clear it here so this wait observes the results
                // arriving instead of spending its budget behind the player (phone dumps
                // 1789-1798).
                if (dismissYouTubeMusicExpandedPlayer(rootNode, accessibilityService)) {
                    false
                } else {
                    // Filter chips (Songs, Videos, Artists, Albums, ...) mean the results page is up
                    val chipNodes = rootNode.findAccessibilityNodeInfosByViewId(YTM_CHIP_TEXT_ID)
                    val hasChips = !chipNodes.isNullOrEmpty()
                    if (hasChips) Log.d(TAG, "Found ${chipNodes.size} filter chips - search results loaded")
                    chipNodes?.forEach { it.recycle() }
                    hasChips || hasYtmResultRow(rootNode)
                }
            },
        )
    }

    /** True when the tree has a result row with a type indicator ("Song •", "Video •", ...). */
    private fun hasYtmResultRow(rootNode: AccessibilityNodeInfo): Boolean {
        val allNodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(rootNode, allNodes)
        try {
            for (node in allNodes) {
                val contentDesc = node.contentDescription?.toString() ?: ""
                val text = node.text?.toString() ?: ""
                if (contentDesc.startsWith("Song •") || contentDesc.startsWith("Video •") ||
                    contentDesc.startsWith("Album •") || contentDesc.startsWith("Episode •") ||
                    text.startsWith("Song •") || text.startsWith("Video •") ||
                    text.startsWith("Album •") || text.startsWith("Episode •")) {
                    Log.d(TAG, "Found search result with type indicator: $contentDesc$text")
                    return true
                }
            }
            return false
        } finally {
            allNodes.forEach { it.recycle() }
        }
    }

    /**
     * YT Music is still fetching results: its load spinner is up and no result row has
     * rendered yet. (On the CI emulator this state lasted the whole 8s of the old poll; the
     * rows arrived a second later and the retry succeeded. Dump 1916.)
     */
    private val ytmSearchStillLoading: (AccessibilityNodeInfo) -> Boolean = { root ->
        elementPresent(YTM_LOAD_PROGRESS_ID)(root) && !hasYtmResultRow(root)
    }

    /**
     * Detect and dismiss YouTube Music promotional pop-ups (e.g., Family Plan, Premium).
     * Returns true if a pop-up was detected and dismissed, false otherwise.
     */
    /**
     * If the active window is the system "App isn't responding" dialog, tap Wait
     * (rather than Close app, which would kill any in-progress deep-link state).
     * Returns true if the dialog was found and the click succeeded.
     *
     * YT Music on CI emulators occasionally ANRs mid-search; the ANR overlay steals
     * focus so getCurrentRootNode() returns its tree (package "android") instead of
     * YT Music's. Caller should tap Wait and re-poll on the next tick.
     */
    private fun dismissSystemAnrDialogIfPresent(rootNode: AccessibilityNodeInfo): Boolean {
        val waitButtons = rootNode.findAccessibilityNodeInfosByViewId("android:id/aerr_wait")
        if (waitButtons.isNullOrEmpty()) return false
        try {
            for (button in waitButtons) {
                if (button.isClickable && button.isEnabled) {
                    Log.d(TAG, "System ANR dialog detected; tapping Wait")
                    if (button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return true
                    }
                }
            }
            return false
        } finally {
            waitButtons.forEach { it.recycle() }
        }
    }

    /**
     * If YouTube Music's expanded ("now playing") player is covering the screen, clear it so the
     * deep-linked search results underneath become reachable. Returns true when something was
     * tapped, so the caller re-reads the tree before matching rows.
     *
     * Seen live on 2026-11-26 (ui dumps ytmusic_no_action_menu / ytmusic_play_deeplink_no_result):
     * a video ad break ("Sponsored · 1 of 2 · 0:43") keeps the player expanded over the search
     * page, with a companion ad panel ("Close ad panel") in its lower half and, once skippable,
     * a `skip_ad_button`. In that order: skip the ad when allowed, close the companion panel,
     * then collapse the player with `player_collapse_button` ("Minimize"). Each control is
     * matched by resource id and by content description so older/newer builds still work.
     */
    private fun dismissYouTubeMusicExpandedPlayer(
        rootNode: AccessibilityNodeInfo,
        accessibilityService: WhizAccessibilityService
    ): Boolean {
        if (!isYouTubeMusicPlayerExpanded(rootNode)) return false
        var tapped = false
        val skipAd = findFirstYouTubeMusicControl(rootNode, "$YT_MUSIC_PACKAGE:id/skip_ad_button", "Skip ad")
        if (skipAd != null) {
            Log.d(TAG, "Expanded player shows a skippable ad; tapping Skip ad")
            tapped = accessibilityService.clickNode(skipAd) || tapped
            skipAd.recycle()
        }
        val closePanel = findFirstYouTubeMusicControl(rootNode, null, "Close ad panel")
        if (closePanel != null) {
            Log.d(TAG, "Expanded player shows a companion ad panel; tapping Close ad panel")
            tapped = accessibilityService.clickNode(closePanel) || tapped
            closePanel.recycle()
        }
        val collapse = findFirstYouTubeMusicControl(rootNode, "$YT_MUSIC_PACKAGE:id/player_collapse_button", "Minimize")
        if (collapse != null) {
            Log.d(TAG, "Collapsing the expanded player to reach the search results")
            tapped = accessibilityService.clickNode(collapse) || tapped
            collapse.recycle()
        }
        if (!tapped) Log.w(TAG, "Expanded player detected but none of Skip ad / Close ad panel / Minimize could be tapped")
        return tapped
    }

    /** The full-screen player is up when its collapse button or an ad progress label is in the tree. */
    private fun isYouTubeMusicPlayerExpanded(rootNode: AccessibilityNodeInfo): Boolean {
        for (id in listOf("player_collapse_button", "ad_progress_text", "skip_ad_button")) {
            val nodes = rootNode.findAccessibilityNodeInfosByViewId("$YT_MUSIC_PACKAGE:id/$id")
            val found = !nodes.isNullOrEmpty()
            nodes?.forEach { it.recycle() }
            if (found) return true
        }
        return false
    }

    /** A clickable node by resource id, else by exact content description; null when absent. */
    private fun findFirstYouTubeMusicControl(
        rootNode: AccessibilityNodeInfo,
        resourceId: String?,
        contentDesc: String
    ): AccessibilityNodeInfo? {
        if (resourceId != null) {
            val byId = rootNode.findAccessibilityNodeInfosByViewId(resourceId)
            if (!byId.isNullOrEmpty()) {
                val pick = byId.firstOrNull { it.isClickable } ?: byId[0]
                byId.forEach { if (it != pick) it.recycle() }
                return pick
            }
        }
        val byDesc = mutableListOf<AccessibilityNodeInfo>()
        findNodesByContentDesc(rootNode, contentDesc, byDesc)
        val pick = byDesc.firstOrNull { it.isClickable } ?: byDesc.firstOrNull()
        byDesc.forEach { if (it != pick) it.recycle() }
        return pick
    }

    /**
     * Every node in the tree except those inside the player (`player_page`, which holds the
     * now-playing view and its up-next list). Row matchers for search results must use this:
     * the player's up-next rows look like "Song •" result rows, so matching against them queues
     * or plays whatever is already in the queue while reporting success for the user's query.
     */
    private fun collectSearchResultCandidates(rootNode: AccessibilityNodeInfo): MutableList<AccessibilityNodeInfo> {
        val allNodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(rootNode, allNodes)
        val playerRoots = rootNode.findAccessibilityNodeInfosByViewId("$YT_MUSIC_PACKAGE:id/player_page")
        if (playerRoots.isNullOrEmpty()) return allNodes
        val inPlayer = mutableListOf<AccessibilityNodeInfo>()
        playerRoots.forEach { collectAllNodes(it, inPlayer) }
        playerRoots.forEach { it.recycle() }
        // AccessibilityNodeInfo.equals compares source/window ids, so containment works across copies.
        val inPlayerSet = inPlayer.toSet()
        val (excluded, kept) = allNodes.partition { it in inPlayerSet }
        if (excluded.isNotEmpty()) Log.d(TAG, "Ignoring ${excluded.size} nodes inside the YT Music player when matching results")
        excluded.forEach { it.recycle() }
        inPlayer.forEach { it.recycle() }
        return kept.toMutableList()
    }

    private fun ensureYTMusicTabSelected(rootNode: AccessibilityNodeInfo, accessibilityService: WhizAccessibilityService): Boolean {
        try {
            // After search, YouTube Music shows tabs: YT MUSIC, LIBRARY, DOWNLOADS
            // We need to ensure we're on the YT MUSIC tab to see actual song results

            // Look for text "YT MUSIC" - find the clickable tab and click it
            // Note: We always click it because the selected state isn't reliable
            val ytMusicTextNodes = rootNode.findAccessibilityNodeInfosByText("YT MUSIC")

            if (ytMusicTextNodes != null && ytMusicTextNodes.isNotEmpty()) {
                Log.d(TAG, "Found ${ytMusicTextNodes.size} nodes with 'YT MUSIC' text")

                // Try to find a clickable node directly by looking for the tab container
                // The tab is a LinearLayout with content-desc "YT Music"
                val allNodes = mutableListOf<AccessibilityNodeInfo>()
                collectAllNodes(rootNode, allNodes)

                for (node in allNodes) {
                    if (node.contentDescription?.toString()?.equals("YT Music", ignoreCase = true) == true && node.isClickable) {
                        Log.d(TAG, "Found clickable YT Music tab by content-desc, clicking it")
                        val clicked = accessibilityService.clickNode(node)
                        allNodes.forEach { it.recycle() }
                        ytMusicTextNodes.forEach { it.recycle() }
                        return clicked
                    }
                }

                allNodes.forEach { it.recycle() }
                ytMusicTextNodes.forEach { it.recycle() }
                Log.w(TAG, "Found 'YT MUSIC' text but could not find clickable tab")
            } else {
                Log.w(TAG, "Could not find any nodes with 'YT MUSIC' text")
            }

            return false
        } catch (e: Exception) {
            Log.e(TAG, "Error ensuring YT Music tab selected", e)
            return false
        }
    }

    private fun collectAllNodes(node: AccessibilityNodeInfo, results: MutableList<AccessibilityNodeInfo>) {
        results.add(AccessibilityNodeInfo.obtain(node))
        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                collectAllNodes(child, results)
            }
        }
    }

    /**
     * Poll for the play button to appear in search results, checking every 200ms up to maxWaitMs.
     * Returns true if play button is found and clicked (or song is already playing), false otherwise.
     */
    /**
     * Wait for search results to appear and click the first result.
     * Returns ClickResultInfo with the clicked status and the title of the song that was clicked.
     */
    private suspend fun waitForAndClickPlayButton(
        accessibilityService: WhizAccessibilityService,
        contentType: String = "song",
    ): ClickResultInfo {
        var clicked = ClickResultInfo(false, null)
        val outcome = pollUntil(
            waitingFor = "YT Music '$contentType' result row to click",
            deadline = currentToolDeadline(),
            initialDelayMs = 200,
            log = { Log.d(TAG, it) },
            read = { readYtmSearchRoot(accessibilityService) },
            success = { rootNode ->
                val result = clickFirstYouTubeMusicResult(rootNode, accessibilityService, contentType)
                if (result.clicked) {
                    clicked = result
                    rootNode.recycle()
                }
                result.clicked
            },
            stillLoading = { rootNode ->
                val loading = ytmSearchStillLoading(rootNode)
                rootNode.recycle()
                loading
            },
        )
        if (outcome is WaitOutcome.TimedOut) {
            Log.w(TAG, "Play button not found after ${outcome.elapsedMs}ms" +
                if (outcome.wasLoading) " (results were still loading)" else "")
        }
        return clicked
    }

    /**
     * Root of the YT Music search page for one poll, or null (= not ready yet) after clearing
     * whatever was in the way: the system ANR overlay (tap Wait, never Close app) or an
     * ad-break expanded player. Clearing takes a moment, so the poll backs off before re-reading.
     */
    private suspend fun readYtmSearchRoot(accessibilityService: WhizAccessibilityService): AccessibilityNodeInfo? {
        val rootNode = accessibilityService.getCurrentRootNode() ?: return null
        if (dismissSystemAnrDialogIfPresent(rootNode)) {
            rootNode.recycle()
            return null
        }
        if (dismissYouTubeMusicExpandedPlayer(rootNode, accessibilityService)) {
            rootNode.recycle()
            delay(PLAYER_DISMISS_SETTLE_MS)
            return null
        }
        return rootNode
    }

    /**
     * Poll for the context menu button to appear in search results, checking every 200ms up to maxWaitMs.
     * Returns true if context menu is found and opened, false otherwise.
     */
    private suspend fun waitForAndOpenContextMenu(
        accessibilityService: WhizAccessibilityService,
        query: String? = null,
    ): ContextMenuOpen {
        var opened = ContextMenuOpen(false)
        val outcome = pollUntil(
            waitingFor = "YT Music result row matching '${query ?: "any song"}' to open its Action menu",
            deadline = currentToolDeadline(),
            initialDelayMs = 200,
            log = { Log.d(TAG, it) },
            read = { readYtmSearchRoot(accessibilityService) },
            success = { rootNode ->
                val result = openYouTubeMusicContextMenu(rootNode, accessibilityService, query)
                if (result.opened) {
                    opened = result
                    rootNode.recycle()
                }
                result.opened
            },
            stillLoading = { rootNode ->
                val loading = ytmSearchStillLoading(rootNode)
                rootNode.recycle()
                loading
            },
        )
        if (outcome is WaitOutcome.Met) {
            delay(500) // Small delay so user can see the menu appear
        } else {
            Log.w(TAG, "Context menu not found (query=$query)" +
                if ((outcome as WaitOutcome.TimedOut).wasLoading) " (results were still loading)" else "")
        }
        return opened
    }

    /**
     * Poll for the "Add to queue" button to appear in the context menu, checking every 200ms up to maxWaitMs.
     * Returns true if "Add to queue" is found and clicked, false otherwise.
     */
    private suspend fun waitForAndClickAddToQueue(
        accessibilityService: WhizAccessibilityService,
    ): Boolean {
        // Ceiling 3s (was 1.5s): the menu is already open, so a missing "Add to queue" entry is
        // a wrong menu, not a slow one, and should fail before the budget runs out.
        val clicked = waitForScreen(
            accessibilityService,
            "YT Music 'Add to queue' entry in the open Action menu",
            ceilingMs = 3000,
            success = { rootNode -> clickAddToQueue(rootNode, accessibilityService) },
        )
        if (clicked) delay(500) // Small delay so user can see the action complete
        return clicked
    }

    /**
     * Result of clicking a YouTube Music search result.
     * Contains success status and the title of the clicked song (if found).
     */
    private data class ClickResultInfo(
        val clicked: Boolean,
        val clickedTitle: String? = null,
        val clickedArtist: String? = null
    )

    /**
     * Extract the artist/byline from a search result row node.
     * YT Music result rows carry a "•"-delimited byline (e.g. "Song • Judy Garland • Album • 3:45")
     * in a child's text or contentDescription. The first segment is the type indicator
     * ("Song"/"Video"/...) and the second is the artist. Returns null if no byline is found.
     * Used so we can report the artist of the row we actually clicked (truthful playback).
     */
    private fun extractArtistFromResultRow(rowNode: AccessibilityNodeInfo): String? {
        val allChildren = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(rowNode, allChildren)
        try {
            for (child in allChildren) {
                val byline = (child.text?.toString() ?: child.contentDescription?.toString()) ?: continue
                if (!byline.contains("•")) continue
                val segments = byline.split("•").map { it.trim() }.filter { it.isNotEmpty() }
                // Expect [type, artist, ...]; the artist is the segment after the type indicator.
                if (segments.size >= 2) {
                    val artist = segments[1]
                    // Guard against the artist slot actually being metadata (duration/view count).
                    if (!artist.matches(Regex("\\d+:\\d+")) &&
                        !artist.matches(Regex("\\d+(\\.\\d+)?[KMB]?\\s*(plays|views)?", RegexOption.IGNORE_CASE))) {
                        return artist
                    }
                }
            }
            return null
        } finally {
            allChildren.forEach { it.recycle() }
        }
    }

    /**
     * Extract the song title from a search result row node.
     * Looks for text nodes within the row that contain the song title.
     */
    private fun extractTitleFromResultRow(rowNode: AccessibilityNodeInfo): String? {
        // The title is usually in a TextView with id "title" inside the row
        val titleNodes = rowNode.findAccessibilityNodeInfosByViewId(
            "com.google.android.apps.youtube.music:id/title"
        )
        if (titleNodes != null && titleNodes.isNotEmpty()) {
            val title = titleNodes[0].text?.toString()
            titleNodes.forEach { it.recycle() }
            if (title != null) return title
        }

        // Fallback: look for the first text node that looks like a title
        // (not duration, not play count, etc.)
        val allChildren = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(rowNode, allChildren)

        for (child in allChildren) {
            val text = child.text?.toString() ?: continue
            // Skip if it looks like metadata (duration, play count, etc.)
            if (text.contains("•") || text.matches(Regex("\\d+:\\d+")) ||
                text.matches(Regex("\\d+(\\.\\d+)?[KMB]?\\s*(plays|views)?", RegexOption.IGNORE_CASE))) {
                continue
            }
            // Found a text that could be a title
            if (text.length > 1) {
                allChildren.forEach { it.recycle() }
                return text
            }
        }

        allChildren.forEach { it.recycle() }
        return null
    }

    private suspend fun clickFirstYouTubeMusicResult(
        rootNode: AccessibilityNodeInfo,
        accessibilityService: WhizAccessibilityService,
        contentType: String = "song"
    ): ClickResultInfo {
        try {
            // First, try to find the big "Play" button in the top result card (preferred)
            val topResultPlay = findTopResultPlayButton(rootNode, contentType)
            if (topResultPlay != null) {
                val (playButton, title) = topResultPlay
                Log.d(TAG, "Found top result Play button for '$contentType': '$title'")
                val clicked = accessibilityService.clickNode(playButton)
                playButton.recycle()
                if (clicked) {
                    Log.d(TAG, "Successfully clicked top result Play button")
                    return ClickResultInfo(clicked, title)
                }
                Log.w(TAG, "Failed to click top result Play button, falling back to row click")
            }

            // If the top result is an artist card (Shuffle/Mix instead of "Play X"),
            // tap Shuffle play — that's the right action for an artist query.
            val artistShuffle = findArtistShufflePlayButton(rootNode)
            if (artistShuffle != null) {
                val (shuffleButton, artistName) = artistShuffle
                Log.d(TAG, "Found artist top result; clicking Shuffle play for '$artistName'")
                val clicked = accessibilityService.clickNode(shuffleButton)
                shuffleButton.recycle()
                if (clicked) {
                    Log.d(TAG, "Successfully clicked Shuffle play on artist top result")
                    return ClickResultInfo(true, artistName)
                }
                Log.w(TAG, "Failed to click Shuffle play, falling back to row click")
            }

            // Fall back to clicking a result row that matches the content type. Rows inside the
            // player (its up-next list) are excluded: they are not search results.
            val allNodes = collectSearchResultCandidates(rootNode)

            // Get acceptable type indicators for this content type
            val acceptableTypes = getAcceptableTypeIndicators(contentType)
            Log.d(TAG, "Searching for result row with types: $acceptableTypes among ${allNodes.size} nodes")

            // Find clickable result rows (Button class, long-clickable)
            var matchingRow: AccessibilityNodeInfo? = null
            var matchingTitle: String? = null
            var matchingArtist: String? = null

            for (node in allNodes) {
                val className = node.className?.toString() ?: ""
                // Result rows are typically Button or ViewGroup that are clickable and long-clickable
                if ((className == "android.widget.Button" || className == "android.view.ViewGroup")
                    && node.isClickable && node.isLongClickable) {

                    // Check if this row contains a matching type indicator in its children
                    if (rowContainsTypeIndicator(node, acceptableTypes)) {
                        // Extract the title and artist from this row
                        val title = extractTitleFromResultRow(node)
                        val artist = extractArtistFromResultRow(node)
                        Log.d(TAG, "Found matching result row with title: '$title', artist: '$artist'")
                        matchingRow = node
                        matchingTitle = title
                        matchingArtist = artist
                        break
                    }
                }
            }

            if (matchingRow != null) {
                // Click the matching result row
                val clicked = accessibilityService.clickNode(matchingRow)
                Log.d(TAG, "Clicked matching result row: $clicked, title: '$matchingTitle', artist: '$matchingArtist'")
                allNodes.forEach { it.recycle() }

                // For List-type and Podcast-type content, clicking the row opens the detail page
                // We need to then click the Play button on that page to actually start playback
                val needsDetailPagePlay = contentType.lowercase() in listOf("album", "community_playlist", "artist", "episode")
                if (clicked && needsDetailPagePlay) {
                    Log.d(TAG, "Content type '$contentType' needs detail page Play button click")
                    // Wait for the detail page to load, then click the Play button
                    val playClicked = clickPlayButtonOnDetailPage(accessibilityService, contentType)
                    if (playClicked) {
                        Log.d(TAG, "Successfully clicked Play button on detail page")
                        return ClickResultInfo(true, matchingTitle, matchingArtist)
                    } else {
                        Log.w(TAG, "Could not find Play button on detail page")
                        return ClickResultInfo(false, matchingTitle, matchingArtist)
                    }
                }

                return ClickResultInfo(clicked, matchingTitle, matchingArtist)
            }

            allNodes.forEach { it.recycle() }
            Log.w(TAG, "Could not find any result rows matching types: $acceptableTypes")
            return ClickResultInfo(false, null)
        } catch (e: Exception) {
            Log.e(TAG, "Error clicking YouTube Music result", e)
            return ClickResultInfo(false, null)
        }
    }

    /**
     * Click the Play button on a playlist/album/podcast detail page.
     * Called after clicking a playlist/album/podcast row from search results.
     * Waits for the detail page to load and finds the Play button.
     *
     * For podcasts, we look for the Play button on the first (most recent) episode row.
     * For playlists/albums, we look for the big central Play button.
     */
    /**
     * Screen bounds of YouTube Music's bottom mini player, read from the tree itself
     * (the `player_page` container, falling back to any `mini_player*` node), or null
     * if no mini player is showing. Used to tell the mini player's play/pause button
     * apart from a detail page's Play button without hard-coding screen positions.
     */
    private fun findMiniPlayerBounds(allNodes: List<AccessibilityNodeInfo>): android.graphics.Rect? {
        val container = allNodes.firstOrNull { it.viewIdResourceName?.endsWith("/player_page") == true }
            ?: allNodes.firstOrNull { it.viewIdResourceName?.contains("mini_player") == true }
            ?: return null
        return android.graphics.Rect().also { container.getBoundsInScreen(it) }
    }

    private suspend fun clickPlayButtonOnDetailPage(accessibilityService: WhizAccessibilityService, contentType: String = "album"): Boolean {
        // Wait for the detail page to show a Play button (the loop below picks the right one)
        waitForScreen(accessibilityService, "YT Music detail page Play button for '$contentType'", success = { root ->
            val nodes = mutableListOf<AccessibilityNodeInfo>()
            collectAllNodes(root, nodes)
            try {
                nodes.any { n ->
                    n.isClickable &&
                        (n.contentDescription?.toString()?.startsWith("Play", ignoreCase = true) == true) &&
                        !(n.viewIdResourceName ?: "").contains("mini_player")
                }
            } finally {
                nodes.forEach { it.recycle() }
            }
        })

        val isPodcast = contentType.lowercase() == "episode"
        Log.d(TAG, "Looking for Play button on detail page, contentType=$contentType, isPodcast=$isPodcast")

        val maxAttempts = 5
        for (attempt in 1..maxAttempts) {
            val rootNode = accessibilityService.getCurrentRootNode() ?: continue

            try {
                val allNodes = mutableListOf<AccessibilityNodeInfo>()
                collectAllNodes(rootNode, allNodes)

                if (isPodcast) {
                    // For podcasts, find the Play button in the first episode row
                    // Episode rows are in section_list_content RecyclerView
                    // The Play button has content-desc like "Play <episode name>"
                    val playButtons = mutableListOf<Pair<AccessibilityNodeInfo, Int>>() // node to Y position

                    for (node in allNodes) {
                        val contentDesc = node.contentDescription?.toString() ?: ""
                        val resourceId = node.viewIdResourceName ?: ""

                        // Look for Play buttons with episode names (not just "Play")
                        if (node.isClickable && contentDesc.startsWith("Play ", ignoreCase = true)) {
                            val bounds = android.graphics.Rect()
                            node.getBoundsInScreen(bounds)

                            // Skip the mini player's own play/pause button. Identify it by its
                            // resource id (mini_player_play_pause_replay_button, desc "Play video")
                            // rather than by screen position: the Oct 2026 podcast page has a long
                            // description, so the first episode's Play button can sit below y=2000
                            // (observed at y=2064 on Pixel 8) and a y cutoff skipped every episode.
                            if (!resourceId.contains("mini_player")) {
                                Log.d(TAG, "Found podcast episode Play button: '$contentDesc' at Y=${bounds.top}")
                                playButtons.add(Pair(node, bounds.top))
                            } else {
                                Log.d(TAG, "Skipping mini player Play button: '$contentDesc' (id='$resourceId')")
                            }
                        }
                    }

                    // Sort by Y position and click the topmost one (first/latest episode)
                    if (playButtons.isNotEmpty()) {
                        val topmost = playButtons.minByOrNull { it.second }!!
                        val (playButton, yPos) = topmost
                        Log.d(TAG, "Clicking topmost episode Play button at Y=$yPos: '${playButton.contentDescription}'")
                        val clicked = accessibilityService.clickNode(playButton)
                        allNodes.forEach { it.recycle() }
                        rootNode.recycle()
                        if (clicked) {
                            delay(500) // Wait for playback to start
                            return true
                        }
                    }
                } else {
                    // For playlists/albums/episodes, look for the big central Play button
                    val miniPlayerBounds = findMiniPlayerBounds(allNodes)
                    for (node in allNodes) {
                        val contentDesc = node.contentDescription?.toString() ?: ""
                        val resourceId = node.viewIdResourceName ?: ""

                        // Look for Play button - it should be clickable and have "Play" in content-desc
                        // Content-desc can be "Play" or "Play <episode/song name>" (e.g., "Play Mini-Stories: Volume 9")
                        if (node.isClickable && (contentDesc.equals("Play", ignoreCase = true) || contentDesc.startsWith("Play ", ignoreCase = true))) {
                            // Make sure this isn't the mini player's play/pause button. Decide by
                            // whether it lies inside the mini player's own container, not by size:
                            // the Oct 2026 detail-page Play button is 147px wide, the same as the
                            // mini player's, so the old ">150px" size heuristic skipped the real one.
                            val bounds = android.graphics.Rect()
                            node.getBoundsInScreen(bounds)
                            val isMiniPlayer = resourceId.contains("mini_player") ||
                                (miniPlayerBounds != null && android.graphics.Rect.intersects(bounds, miniPlayerBounds))

                            if (!isMiniPlayer) {
                                Log.d(TAG, "Found Play button on detail page (size=${bounds.width()}, top=${bounds.top}): contentDesc='$contentDesc'")
                                val clicked = accessibilityService.clickNode(node)
                                allNodes.forEach { it.recycle() }
                                rootNode.recycle()
                                if (clicked) {
                                    delay(500) // Wait for playback to start
                                    return true
                                }
                            } else {
                                Log.d(TAG, "Skipping mini player Play button (top=${bounds.top}, id='$resourceId')")
                            }
                        }

                        // Also look for shuffle_play button which is common on playlist pages
                        if (node.isClickable && resourceId.contains("play") && !resourceId.contains("mini_player")) {
                            Log.d(TAG, "Found play-related button: resourceId='$resourceId', contentDesc='$contentDesc'")
                            if (contentDesc.equals("Play", ignoreCase = true) || contentDesc.equals("Shuffle play", ignoreCase = true)) {
                                val clicked = accessibilityService.clickNode(node)
                                allNodes.forEach { it.recycle() }
                                rootNode.recycle()
                                if (clicked) {
                                    delay(500)
                                    return true
                                }
                            }
                        }
                    }
                }

                allNodes.forEach { it.recycle() }
                rootNode.recycle()
            } catch (e: Exception) {
                Log.e(TAG, "Error finding Play button on detail page", e)
                rootNode.recycle()
            }

            delay(500) // Wait before next attempt
        }

        Log.w(TAG, "Could not find Play button on detail page after $maxAttempts attempts")
        return false
    }

    /**
     * Get the title of the currently playing song.
     * Checks both the mini player (minimized) and expanded Now Playing view.
     */
    private fun getMiniPlayerTitle(rootNode: AccessibilityNodeInfo): String? {
        // Try mini player title (when player is minimized at bottom)
        val miniPlayerTitleNodes = rootNode.findAccessibilityNodeInfosByViewId(
            "com.google.android.apps.youtube.music:id/mini_player_title"
        )
        if (miniPlayerTitleNodes != null && miniPlayerTitleNodes.isNotEmpty()) {
            val title = miniPlayerTitleNodes[0].text?.toString()
            miniPlayerTitleNodes.forEach { it.recycle() }
            if (title != null) {
                Log.d(TAG, "Found song title in mini player: $title")
                return title
            }
        }

        // Try expanded player title (when player is full screen)
        val expandedTitleNodes = rootNode.findAccessibilityNodeInfosByViewId(
            "com.google.android.apps.youtube.music:id/title"
        )
        if (expandedTitleNodes != null && expandedTitleNodes.isNotEmpty()) {
            val title = expandedTitleNodes[0].text?.toString()
            expandedTitleNodes.forEach { it.recycle() }
            if (title != null) {
                Log.d(TAG, "Found song title in expanded player: $title")
                return title
            }
        }

        // Try watch_header_title (another ID used in expanded view)
        val watchHeaderNodes = rootNode.findAccessibilityNodeInfosByViewId(
            "com.google.android.apps.youtube.music:id/watch_header_title"
        )
        if (watchHeaderNodes != null && watchHeaderNodes.isNotEmpty()) {
            val title = watchHeaderNodes[0].text?.toString()
            watchHeaderNodes.forEach { it.recycle() }
            if (title != null) {
                Log.d(TAG, "Found song title in watch header: $title")
                return title
            }
        }

        return null
    }

    /**
     * Get the artist/byline of the currently playing song, paralleling getMiniPlayerTitle.
     * The subtitle view-id is not guaranteed stable across YT Music versions, so we try a few
     * known/likely candidates and degrade gracefully to null. Callers fall back to the clicked
     * row's byline artist when this returns null. Reports the artist that is ACTUALLY playing so
     * the assistant can confirm truthfully (and flag a mismatch with what was requested).
     */
    private fun getMiniPlayerArtist(rootNode: AccessibilityNodeInfo): String? {
        val candidateIds = listOf(
            "com.google.android.apps.youtube.music:id/mini_player_subtitle",
            "com.google.android.apps.youtube.music:id/subtitle",
            "com.google.android.apps.youtube.music:id/watch_header_subtitle"
        )
        for (id in candidateIds) {
            val nodes = rootNode.findAccessibilityNodeInfosByViewId(id)
            if (nodes != null && nodes.isNotEmpty()) {
                val raw = nodes[0].text?.toString()
                nodes.forEach { it.recycle() }
                if (!raw.isNullOrBlank()) {
                    // Some subtitle nodes are "Artist • Album • Year"; keep just the artist segment.
                    val artist = if (raw.contains("•")) {
                        raw.split("•").map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: raw
                    } else raw
                    Log.d(TAG, "Found now-playing artist in player ($id): $artist")
                    return artist
                }
            }
        }
        return null
    }

    // Helper to check if a node or its descendants contain "Song •" in content description
    private fun nodeContainsSongIndicator(node: AccessibilityNodeInfo): Boolean {
        val contentDesc = node.contentDescription?.toString() ?: ""
        if (contentDesc.startsWith("Song •")) {
            return true
        }
        // Check children recursively
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (nodeContainsSongIndicator(child)) {
                child.recycle()
                return true
            }
            child.recycle()
        }
        return false
    }


    /** Outcome of opening a result row's Action menu: whether it opened and which row it belongs to. */
    private data class ContextMenuOpen(
        val opened: Boolean,
        val title: String? = null,
        val artist: String? = null,
    )

    /**
     * Opens the Action menu of a song result row. With [query] set, only a row whose title/artist
     * match it (see [YouTubeMusicRowMatcher]) is used and nothing is opened otherwise, so the
     * caller keeps polling while a stale results page is replaced by the new search. Without a
     * query the first song row is used, with the historical fallbacks.
     */
    private fun openYouTubeMusicContextMenu(
        rootNode: AccessibilityNodeInfo,
        accessibilityService: WhizAccessibilityService,
        query: String? = null,
    ): ContextMenuOpen {
        try {
            // We need to find the "Action menu" button (3-dot menu) specifically for a song result
            // Song results are Button rows containing a child with content-desc like "Song •..." or "Video •..."
            // Rows inside the player (its up-next list) are excluded: queueing one of those re-queues
            // whatever is already playing while reporting success for the user's query.
            val allNodes = collectSearchResultCandidates(rootNode)

            val acceptableSongTypes = listOf("Song •", "Video •")

            // Find result rows (Button or ViewGroup) that are song search results
            var foundResultRows = 0
            var foundSongRows = 0
            for (node in allNodes) {
                val className = node.className?.toString() ?: ""
                val isResultRow = (className == "android.widget.Button" || className == "android.view.ViewGroup") && node.isClickable
                if (isResultRow) {
                    foundResultRows++
                    // Check if this row contains a song type indicator
                    val isSongResult = hasSongTypeIndicator(node, acceptableSongTypes)
                    if (isSongResult) {
                        foundSongRows++
                        val title = extractTitleFromResultRow(node)
                        val artist = extractArtistFromResultRow(node)
                        if (query != null && !YouTubeMusicRowMatcher.matches(query, title, artist)) {
                            Log.d(TAG, "Skipping song row '$title' by '$artist': does not match query '$query'")
                            continue
                        }
                        // Look for "Action menu" button within this row
                        val actionMenuButton = findActionMenuInRow(node)
                        if (actionMenuButton != null) {
                            val clicked = accessibilityService.clickNode(actionMenuButton)
                            Log.d(TAG, "Clicked Action menu button for song result '$title' by '$artist': $clicked")
                            actionMenuButton.recycle()
                            allNodes.forEach { it.recycle() }
                            return ContextMenuOpen(clicked, title, artist)
                        } else {
                            Log.d(TAG, "Found song row but no Action menu button inside")
                        }
                    }
                }
            }

            if (query != null) {
                // No row for this query yet (results still loading, or a stale page): let the caller
                // poll again rather than fall back to an arbitrary row.
                Log.d(TAG, "openContextMenu: no song row matching '$query' among $foundSongRows song rows ($foundResultRows result rows)")
                allNodes.forEach { it.recycle() }
                return ContextMenuOpen(false)
            }

            // Fallback: If no song type indicator found, collect all Action menus in result rows and try them
            // Skip artist/album cards (which have "Shuffle play" instead of "Add to queue")
            Log.d(TAG, "openContextMenu: no typed song results found (foundResultRows=$foundResultRows, foundSongRows=$foundSongRows). Trying fallback...")
            val actionMenuButtons = mutableListOf<AccessibilityNodeInfo>()
            for (node in allNodes) {
                val className = node.className?.toString() ?: ""
                val isResultRow = (className == "android.widget.Button" || className == "android.view.ViewGroup") && node.isClickable
                if (isResultRow) {
                    val actionMenuButton = findActionMenuInRow(node)
                    if (actionMenuButton != null) {
                        actionMenuButtons.add(actionMenuButton)
                    }
                }
            }
            // Skip the first result (often a "Top result" artist/album card) and click the second one
            if (actionMenuButtons.size > 1) {
                val clicked = accessibilityService.clickNode(actionMenuButtons[1])
                Log.d(TAG, "Fallback: Clicked second Action menu button (skipping first/top result): $clicked")
                actionMenuButtons.forEach { it.recycle() }
                allNodes.forEach { it.recycle() }
                return ContextMenuOpen(clicked)
            } else if (actionMenuButtons.isNotEmpty()) {
                val clicked = accessibilityService.clickNode(actionMenuButtons[0])
                Log.d(TAG, "Fallback: Only one Action menu found, clicking it: $clicked")
                actionMenuButtons.forEach { it.recycle() }
                allNodes.forEach { it.recycle() }
                return ContextMenuOpen(clicked)
            }

            // Final fallback: Find ANY "Action menu" buttons directly by content description
            // This handles cases where the Action menu is not a child of a clickable row
            val directActionMenus = mutableListOf<AccessibilityNodeInfo>()
            for (node in allNodes) {
                val contentDesc = node.contentDescription?.toString() ?: ""
                if (contentDesc.equals("Action menu", ignoreCase = true) && node.isClickable) {
                    directActionMenus.add(node)
                }
            }
            if (directActionMenus.isNotEmpty()) {
                // Click the first Action menu (since we've already filtered with Songs chip)
                val clicked = accessibilityService.clickNode(directActionMenus[0])
                Log.d(TAG, "Final fallback: Found ${directActionMenus.size} direct Action menu buttons, clicked first: $clicked")
                allNodes.forEach { if (!directActionMenus.contains(it)) it.recycle() }
                directActionMenus.forEach { it.recycle() }
                return ContextMenuOpen(clicked)
            }

            // Log what content-descs we found for debugging
            val contentDescs = mutableListOf<String>()
            for (node in allNodes) {
                val cd = node.contentDescription?.toString()
                if (!cd.isNullOrEmpty()) contentDescs.add(cd)
            }
            Log.d(TAG, "Content descs: ${contentDescs.take(20).joinToString(", ")}")

            Log.w(TAG, "No song search results with action menu found (even with fallback)")
            // Dump UI for debugging before recycling nodes
            dumpUIHierarchy(rootNode, "ytmusic_no_action_menu", "No song search results with action menu found in YouTube Music")
            allNodes.forEach { it.recycle() }
            return ContextMenuOpen(false)
        } catch (e: Exception) {
            Log.e(TAG, "Error opening YouTube Music context menu", e)
            return ContextMenuOpen(false)
        }
    }

    /**
     * Get acceptable type indicators based on content type.
     * Categories:
     * - Song: accepts "Song •" and "Video •"
     * - List: accepts "Album •", "Playlist •", "Mix created by AI", "Artist •"
     * - Podcast: accepts "Episode •" and "Podcast •"
     */
    private fun getAcceptableTypeIndicators(contentType: String): List<String> {
        return when (contentType.lowercase()) {
            "song", "video" -> listOf("Song •", "Video •")
            "album", "community_playlist", "artist" -> listOf("Album •", "Playlist •", "Mix created by AI", "Artist •")
            "episode" -> listOf("Episode •", "Podcast •")
            else -> listOf("Song •", "Video •") // Default to Song category
        }
    }

    /**
     * Check if a node or any of its descendants contains any of the acceptable type indicators.
     */
    private fun treeContainsTypeIndicator(node: AccessibilityNodeInfo, acceptableTypes: List<String>): Boolean {
        val text = node.text?.toString() ?: ""
        val contentDesc = node.contentDescription?.toString() ?: ""

        // Check this node for any acceptable type
        for (typeIndicator in acceptableTypes) {
            if (text.startsWith(typeIndicator) || text.contains(typeIndicator) ||
                contentDesc.startsWith(typeIndicator) || contentDesc.contains(typeIndicator)) {
                Log.d(TAG, "Found type indicator '$typeIndicator' in text='$text' or contentDesc='$contentDesc'")
                return true
            }
        }

        // Check children recursively
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (treeContainsTypeIndicator(child, acceptableTypes)) {
                child.recycle()
                return true
            }
            child.recycle()
        }
        return false
    }

    /**
     * Find the "Play" button in the top result card, matching the content type category.
     * Returns the button node and title, or null if not found or wrong type.
     */
    private fun findTopResultPlayButton(rootNode: AccessibilityNodeInfo, contentType: String): Pair<AccessibilityNodeInfo, String>? {
        val allNodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(rootNode, allNodes)
        val acceptableTypes = getAcceptableTypeIndicators(contentType)
        Log.d(TAG, "Looking for Play button with acceptable types: $acceptableTypes")

        for (node in allNodes) {
            val contentDesc = node.contentDescription?.toString() ?: ""
            // Look for button with content-desc like "Play <title>"
            if (node.isClickable &&
                contentDesc.startsWith("Play ") &&
                contentDesc.length > 5) {  // More than just "Play "

                // Verify the result matches our content type category
                val parent = node.parent
                if (parent != null) {
                    if (treeContainsTypeIndicator(parent, acceptableTypes)) {
                        val title = contentDesc.removePrefix("Play ")
                        Log.d(TAG, "Found Play button matching category '$contentType': '$title'")
                        allNodes.filter { it != node }.forEach { it.recycle() }
                        return Pair(node, title)
                    } else {
                        Log.d(TAG, "Found Play button but wrong category (expected $acceptableTypes): $contentDesc")
                    }
                    parent.recycle()
                }
            }
        }

        allNodes.forEach { it.recycle() }
        return null
    }

    /**
     * Find the "Shuffle play" button on an artist top-result card. For queries like
     * "play Clean Bandit" the user named an artist, not a song, so YT Music shows the
     * artist page with Shuffle/Mix instead of a "Play" button — and the regular row
     * matcher then fails to find a "Song •" row that matches the query. The artist
     * card is identified by a "monthly audience" descendant somewhere on screen,
     * which distinguishes it from Shuffle buttons in album/playlist contexts.
     */
    private fun findArtistShufflePlayButton(rootNode: AccessibilityNodeInfo): Pair<AccessibilityNodeInfo, String>? {
        val allNodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(rootNode, allNodes)

        var shuffleButton: AccessibilityNodeInfo? = null
        var hasArtistSignature = false
        for (node in allNodes) {
            val text = node.text?.toString() ?: ""
            val desc = node.contentDescription?.toString() ?: ""
            if (shuffleButton == null && node.isClickable && desc == "Shuffle play") {
                shuffleButton = node
            }
            if (text.contains("monthly audience", ignoreCase = true) ||
                desc.contains("monthly audience", ignoreCase = true)) {
                hasArtistSignature = true
            }
        }

        if (shuffleButton == null || !hasArtistSignature) {
            allNodes.forEach { it.recycle() }
            return null
        }

        val skipLabels = setOf(
            "Shuffle", "Mix", "Shuffle play", "Start mix",
            "Songs", "Albums", "Artists", "Videos", "Episodes", "Featured playlists",
            "YT Music", "Library", "Downloads", "Home", "Samples", "Explore"
        )
        val artistName = allNodes
            .mapNotNull { it.text?.toString() }
            .firstOrNull {
                it.isNotBlank() &&
                !it.contains("monthly audience", ignoreCase = true) &&
                it !in skipLabels
            } ?: "artist"

        allNodes.filter { it !== shuffleButton }.forEach { it.recycle() }
        return Pair(shuffleButton, artistName)
    }

    /**
     * True if any descendant of [node] (down to [maxDepth] levels) has text or a content
     * description starting with one of [acceptableTypes], e.g. "Song •" / "Album •".
     *
     * Older YouTube Music layouts put the type label one or two levels under the row;
     * the Oct 2026 layout wraps the row content in an extra ViewGroup so the label sits
     * three levels down (Button > ViewGroup > ViewGroup > ViewGroup(text)). A bounded
     * recursive walk covers both without scanning unrelated subtrees.
     */
    private fun hasSongTypeIndicator(
        node: AccessibilityNodeInfo,
        acceptableTypes: List<String>,
        maxDepth: Int = 4,
    ): Boolean {
        if (maxDepth <= 0) return false
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val childContentDesc = child.contentDescription?.toString() ?: ""
            val childText = child.text?.toString() ?: ""
            val matches = acceptableTypes.any { type ->
                childContentDesc.startsWith(type) || childText.startsWith(type)
            }
            if (matches || hasSongTypeIndicator(child, acceptableTypes, maxDepth - 1)) {
                child.recycle()
                return true
            }
            child.recycle()
        }
        return false
    }

    /**
     * Alias for hasSongTypeIndicator - checks if a result row contains any of the acceptable type indicators.
     */
    private fun rowContainsTypeIndicator(node: AccessibilityNodeInfo, acceptableTypes: List<String>): Boolean {
        return hasSongTypeIndicator(node, acceptableTypes)
    }

    /**
     * The row's "Action menu" (3-dot) button, searched up to [maxDepth] levels below the row.
     * Older YouTube Music builds put it one or two levels down; the Nov 2026 search rows nest it
     * three deep (Button > ViewGroup > ViewGroup > Button "Action menu", ui dump
     * ytmusic_queue_no_context_menu 2026-11-26), the same depth [hasSongTypeIndicator] allows.
     * The returned node is the caller's to recycle.
     */
    private fun findActionMenuInRow(rowNode: AccessibilityNodeInfo, maxDepth: Int = 4): AccessibilityNodeInfo? {
        if (maxDepth <= 0) return null
        for (i in 0 until rowNode.childCount) {
            val child = rowNode.getChild(i) ?: continue
            val childContentDesc = child.contentDescription?.toString() ?: ""
            if (childContentDesc.equals("Action menu", ignoreCase = true)) {
                return child
            }
            val deeper = findActionMenuInRow(child, maxDepth - 1)
            child.recycle()
            if (deeper != null) return deeper
        }
        return null
    }

    private fun hasChildWithResourceId(node: AccessibilityNodeInfo, resourceId: String): Boolean {
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val childResourceId = child.viewIdResourceName ?: ""

            if (childResourceId == resourceId) {
                child.recycle()
                return true
            }

            // Check grandchildren
            for (j in 0 until child.childCount) {
                val grandchild = child.getChild(j) ?: continue
                val grandchildResourceId = grandchild.viewIdResourceName ?: ""

                if (grandchildResourceId == resourceId) {
                    grandchild.recycle()
                    child.recycle()
                    return true
                }
                grandchild.recycle()
            }
            child.recycle()
        }
        return false
    }

    private fun clickAddToQueue(rootNode: AccessibilityNodeInfo, accessibilityService: WhizAccessibilityService): Boolean {
        try {
            // Look for "Add to queue" or "Play next" text
            val queueTexts = listOf("Add to queue", "Play next", "add to queue", "play next")

            for (text in queueTexts) {
                val nodes = rootNode.findAccessibilityNodeInfosByText(text)
                if (nodes != null && nodes.isNotEmpty()) {
                    Log.d(TAG, "Found ${nodes.size} nodes for text '$text'")
                    for (node in nodes) {
                        val clickableNode = if (node.isClickable) node else findClickableParent(node)
                        if (clickableNode != null) {
                            val clicked = accessibilityService.clickNode(clickableNode)
                            if (clickableNode != node) {
                                clickableNode.recycle()
                            }
                            if (clicked) {
                                Log.d(TAG, "Successfully clicked 'Add to queue' option")
                                nodes.forEach { it.recycle() }
                                return true
                            }
                        }
                    }
                    nodes.forEach { it.recycle() }
                }
            }

            // Log what's visible in the menu for debugging
            val allNodes = mutableListOf<AccessibilityNodeInfo>()
            collectAllNodes(rootNode, allNodes)
            val visibleTexts = mutableListOf<String>()
            for (node in allNodes) {
                val text = node.text?.toString()
                val contentDesc = node.contentDescription?.toString()
                if (!text.isNullOrEmpty()) visibleTexts.add("text='$text'")
                if (!contentDesc.isNullOrEmpty()) visibleTexts.add("desc='$contentDesc'")
            }
            Log.d(TAG, "Could not find queue option. Visible elements: ${visibleTexts.take(30).joinToString(", ")}")
            // Dump UI for debugging before recycling nodes
            dumpUIHierarchy(rootNode, "ytmusic_no_queue_option", "Add to queue option not found in YouTube Music context menu")
            allNodes.forEach { it.recycle() }

            return false
        } catch (e: Exception) {
            Log.e(TAG, "Error clicking add to queue", e)
            return false
        }
    }

    private fun findYouTubeMusicResults(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val results = mutableListOf<AccessibilityNodeInfo>()

        // Look for ViewGroup items that are likely search results
        // They typically contain song title and artist information
        searchForMusicResults(node, results, depth = 0)

        return results
    }

    private fun searchForMusicResults(node: AccessibilityNodeInfo, results: MutableList<AccessibilityNodeInfo>, depth: Int) {
        if (depth > 10) return // Limit recursion depth

        try {
            // Check if this node looks like a music result item
            // It should have text content and be part of a list
            val hasText = node.text != null || node.contentDescription != null
            val isListItem = node.className?.contains("ViewGroup") == true ||
                           node.className?.contains("LinearLayout") == true ||
                           node.className?.contains("FrameLayout") == true

            if (hasText && isListItem && node.isClickable && depth >= 3) {
                // This might be a result item - add it
                results.add(AccessibilityNodeInfo.obtain(node))

                // Don't search children of results we've already found
                return
            }

            // Continue searching children
            for (i in 0 until node.childCount) {
                val child = node.getChild(i)
                if (child != null) {
                    searchForMusicResults(child, results, depth + 1)
                    child.recycle()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error searching for music results", e)
        }
    }

    private fun findNodesByContentDescription(node: AccessibilityNodeInfo, contentDesc: String, results: MutableList<AccessibilityNodeInfo>, depth: Int = 0) {
        if (depth > 15) return // Limit recursion depth

        try {
            // Check if this node matches the content description (using contains for partial matching)
            val nodeContentDesc = node.contentDescription?.toString()
            if (nodeContentDesc != null && nodeContentDesc.contains(contentDesc, ignoreCase = true)) {
                results.add(AccessibilityNodeInfo.obtain(node))
            }

            // Continue searching children
            for (i in 0 until node.childCount) {
                val child = node.getChild(i)
                if (child != null) {
                    findNodesByContentDescription(child, contentDesc, results, depth + 1)
                    child.recycle()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error finding nodes by content description", e)
        }
    }

    private fun findNodesByResourceId(node: AccessibilityNodeInfo, resourceId: String, results: MutableList<AccessibilityNodeInfo>, depth: Int = 0) {
        if (depth > 40) return // Limit recursion depth (Google Maps nests UI elements ~28 levels deep)

        try {
            // Check if this node matches the resource ID
            val nodeResourceId = node.viewIdResourceName
            if (nodeResourceId != null && nodeResourceId == resourceId) {
                results.add(AccessibilityNodeInfo.obtain(node))
            }

            // Continue searching children
            for (i in 0 until node.childCount) {
                val child = node.getChild(i)
                if (child != null) {
                    findNodesByResourceId(child, resourceId, results, depth + 1)
                    child.recycle()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error finding nodes by resource ID", e)
        }
    }

    private fun findNodesByClassName(node: AccessibilityNodeInfo, className: String, results: MutableList<AccessibilityNodeInfo>, depth: Int = 0) {
        if (depth > 15) return

        try {
            if (node.className?.toString() == className) {
                results.add(AccessibilityNodeInfo.obtain(node))
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i)
                if (child != null) {
                    findNodesByClassName(child, className, results, depth + 1)
                    child.recycle()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error finding nodes by class name", e)
        }
    }

    private fun findMoreOptionsButton(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        try {
            // Look for ImageButton or ImageView with "More options" or similar description
            return searchForMoreButton(node)
        } catch (e: Exception) {
            Log.e(TAG, "Error finding more options button", e)
            return null
        }
    }

    private fun searchForMoreButton(node: AccessibilityNodeInfo, depth: Int = 0): AccessibilityNodeInfo? {
        if (depth > 10) return null

        try {
            // Check if this is a more options button
            val contentDesc = node.contentDescription?.toString()?.lowercase()
            val isButton = node.className == "android.widget.ImageButton" ||
                          node.className == "android.widget.ImageView"

            if (isButton && contentDesc != null &&
                (contentDesc.contains("more") || contentDesc.contains("options") || contentDesc.contains("menu"))) {
                return AccessibilityNodeInfo.obtain(node)
            }

            // Search children
            for (i in 0 until node.childCount) {
                val child = node.getChild(i)
                if (child != null) {
                    val result = searchForMoreButton(child, depth + 1)
                    child.recycle()
                    if (result != null) {
                        return result
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in searchForMoreButton", e)
        }

        return null
    }

    // ========== Helper Functions ==========

    /**
     * Normalize a chat name for comparison by removing spaces, special characters, and suffixes.
     * This helps match chat names that have different formatting (e.g., "+1(628)209-9005" vs "+1 (628) 209-9005 (You)")
     */
    private fun normalizeChatName(name: String): String {
        return name
            .lowercase()
            .trim()
            .replace(Regex("[\\s\\u200B-\\u200D\\uFEFF]"), "") // Remove all whitespace and invisible chars
            .replace(Regex("\\(you\\)$"), "") // Remove "(You)" suffix
            .replace(Regex("[()\\-]"), "") // Remove parentheses and hyphens from phone numbers
    }

    /**
     * What a messaging app labelled a chat we were asked to open, keyed by package + normalized
     * request: e.g. "com.whatsapp|+16282099005" -> "ruthgracewong". A request by phone number can
     * never string-match the saved contact name WhatsApp/Messages put in the header, so without this
     * every follow-up draft re-selected a chat we were already in. In-memory on purpose: it lives as
     * long as this singleton (the app process); a stale entry just costs one re-selection, after
     * which the fresh header overwrites it.
     */
    private val chatAliases = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun rememberChatAlias(packageName: String, requested: String, onScreen: String?) {
        val shown = onScreen?.let { normalizeChatName(it) }?.takeIf { it.isNotBlank() } ?: return
        val key = "$packageName|${normalizeChatName(requested)}"
        if (chatAliases.put(key, shown) != shown) {
            Log.d(TAG, "Remembering chat alias $key -> $shown")
        }
    }

    /**
     * True when [onScreen] (the header of the open chat) is the chat the user asked for: either by
     * normalized text (handles "+1(628)209-9005" vs "+1 (628) 209-9005 (You)") or by a remembered
     * alias from an earlier selection in this process.
     */
    private fun isSameChat(packageName: String, requested: String, onScreen: String?): Boolean {
        if (onScreen == null) return false
        val current = normalizeChatName(onScreen)
        val wanted = normalizeChatName(requested)
        if (current.isBlank() || wanted.isBlank()) return false
        if (current == wanted || current.contains(wanted) || wanted.contains(current)) return true
        return chatAliases["$packageName|$wanted"] == current
    }

    /** Header name of the open WhatsApp chat, or null when WhatsApp is not inside a chat. */
    private fun currentWhatsAppChatName(accessibilityService: WhizAccessibilityService): String? {
        val root = accessibilityService.getRootNodeForPackage("com.whatsapp") ?: return null
        return try {
            if (detectWhatsAppScreen(root) == WhatsAppScreen.INSIDE_CHAT) getCurrentWhatsAppChatName(root) else null
        } finally {
            root.recycle()
        }
    }

    /**
     * Header name of the open Messages conversation, or null when none is open. Reads the Messages
     * window itself rather than rootInActiveWindow, which can be the keyboard or a Whiz overlay.
     */
    private fun currentSMSContactName(accessibilityService: WhizAccessibilityService): String? {
        val root = accessibilityService.getRootNodeForPackage("com.google.android.apps.messaging")
            ?: accessibilityService.getCurrentRootNode()
            ?: return null
        return try {
            getCurrentSMSContactName(root)
        } finally {
            root.recycle()
        }
    }

    /** [currentSMSContactName], waiting briefly for the header to render after a navigation. */
    private suspend fun awaitSMSContactName(accessibilityService: WhizAccessibilityService, maxWaitMs: Long = 2000): String? {
        var name: String? = currentSMSContactName(accessibilityService)
        if (name == null) {
            waitForCondition(maxWaitMs = maxWaitMs) {
                name = currentSMSContactName(accessibilityService)
                name != null
            }
        }
        return name
    }

    /** [currentWhatsAppChatName], waiting briefly for the header to render after a navigation. */
    private suspend fun awaitWhatsAppChatName(accessibilityService: WhizAccessibilityService, maxWaitMs: Long = 2000): String? {
        var name: String? = currentWhatsAppChatName(accessibilityService)
        if (name == null) {
            waitForCondition(maxWaitMs = maxWaitMs) {
                name = currentWhatsAppChatName(accessibilityService)
                name != null
            }
        }
        return name
    }

    /**
     * Check if a string looks like a phone number
     */
    private fun isPhoneNumber(text: String): Boolean {
        // Remove common phone number formatting characters
        val digitsOnly = text.replace(Regex("[^0-9]"), "")
        // Check if we have a reasonable number of digits (7-15 is typical for phone numbers)
        // and that the original text contains mostly numbers and phone formatting chars
        return digitsOnly.length >= 7 && digitsOnly.length <= 15 &&
                text.replace(Regex("[0-9()\\-\\s+]"), "").isEmpty()
    }

    /**
     * Shared draft pipeline. Used by WhatsApp, SMS, and the generic draft flow.
     * Caller is responsible for app-specific preconditions (app launch, chat
     * navigation, "are we in a chat" wait); the core handles only the "find
     * input → open keyboard → re-find input → compute bounds → show overlay"
     * pipeline.
     *
     * Adaptive overlay sizing: when the IME window is visible and there's a
     * notable gap between the input bottom and the IME top (input floats above
     * the keyboard), the overlay covers only the keyboard region. Otherwise
     * it covers from the input container top down to the screen bottom — the
     * existing behavior for WhatsApp/Messages where the input sits flush
     * against the keyboard.
     */
    private suspend fun draftMessageCore(args: DraftCoreInput): DraftResult {
        val accessibilityService = WhizAccessibilityService.getInstance()
            ?: return DraftResult(
                success = false,
                message = args.message,
                error = accessibilityUnavailableMessage(),
            )

        val rootNode = accessibilityService.getRootNodeForPackage(args.targetPackage)
            ?: return DraftResult(
                success = false,
                message = args.message,
                error = "Could not get root node for ${args.targetPackage}",
            )

        val inputNode = args.findInput(rootNode)
        if (inputNode == null) {
            args.onInputNotFound?.invoke(rootNode)
            rootNode.recycle()
            return DraftResult(
                success = false,
                message = args.message,
                error = "Could not find message input field",
            )
        }

        // Open keyboard and wait. The refetch lambda re-resolves bounds each
        // tick so the fallback "input moved up" heuristic survives across
        // accessibility tree refreshes.
        openKeyboardAndWaitForIme(
            inputNode = inputNode,
            refetchInputBounds = {
                val r = accessibilityService.getRootNodeForPackage(args.targetPackage)
                if (r == null) {
                    null
                } else {
                    val fresh = args.findInput(r)
                    val rect = fresh?.let { Rect().also { rect -> it.getBoundsInScreen(rect) } }
                    fresh?.recycle()
                    r.recycle()
                    rect
                }
            },
        )

        // Re-fetch root + input after the keyboard animation so bounds reflect
        // the keyboard-open layout.
        val updatedRoot = accessibilityService.getRootNodeForPackage(args.targetPackage)
        if (updatedRoot == null) {
            inputNode.recycle()
            rootNode.recycle()
            return DraftResult(
                success = false,
                message = args.message,
                error = "Could not get root node after keyboard opened",
            )
        }
        val updatedInput = args.findInput(updatedRoot)
        if (updatedInput == null) {
            args.onInputNotFound?.invoke(updatedRoot)
            inputNode.recycle()
            rootNode.recycle()
            updatedRoot.recycle()
            return DraftResult(
                success = false,
                message = args.message,
                error = "Could not find input field after keyboard opened",
            )
        }

        val inputRect = Rect().also { updatedInput.getBoundsInScreen(it) }
        val appRect = Rect().also { updatedRoot.getBoundsInScreen(it) }
        val containerTop = args.findContainerTop?.invoke(updatedRoot) ?: inputRect.top

        // Adaptive sizing: if input floats well above the keyboard, cover only
        // the keyboard region; else cover input container + below.
        val imeRect = stableImeWindowBounds(accessibilityService)
        val density = context.resources.displayMetrics.density
        val gapThresholdPx = (48 * density).toInt()
        val keyboardTop = if (imeRect != null && imeRect.top - inputRect.bottom > gapThresholdPx) {
            Log.d(TAG, "draftMessageCore: input-to-keyboard gap=${imeRect.top - inputRect.bottom}px > $gapThresholdPx → keyboard-only overlay at top=${imeRect.top}")
            imeRect.top
        } else {
            if (imeRect != null) {
                Log.d(TAG, "draftMessageCore: input-to-keyboard gap=${imeRect.top - inputRect.bottom}px <= $gapThresholdPx → full overlay (existing behavior)")
            } else {
                Log.d(TAG, "draftMessageCore: no IME bounds available → full overlay (existing behavior)")
            }
            null
        }

        val screenHeight = context.resources.displayMetrics.heightPixels
        val overlayBounds = Rect(appRect.left, containerTop, appRect.right, screenHeight)

        Log.d(TAG, "draftMessageCore: pkg=${args.targetPackage}, inputRect=$inputRect, appRect=$appRect, containerTop=$containerTop, keyboardTop=$keyboardTop, overlayBounds=$overlayBounds")

        val chatTitle = args.readChatTitle?.invoke(updatedRoot)

        val overlayStarted = MessageDraftOverlayService.show(
            context, overlayBounds, args.message, args.previousText, keyboardTop,
        )

        inputNode.recycle()
        updatedInput.recycle()
        rootNode.recycle()
        updatedRoot.recycle()

        // startService is async, so `overlayStarted` only means the intent was sent.
        // Wait for the service to confirm the overlay view is actually attached and
        // visible (set in a post{} after addView), then report the real outcome and
        // the text that's actually on screen.
        val overlayVisible = overlayStarted && waitForCondition(maxWaitMs = 1500) {
            MessageDraftOverlayService.overlayVisible
        }

        // Every visible draft replaces the record, WhatsApp and SMS included, so a later send
        // never goes to an older draft's app. Once show() was called the service may already hold
        // the new text, so if the overlay then never became visible the old record no longer
        // describes the stored draft and is dropped. A draft that failed before this point
        // (no input found) changed nothing and leaves the previous record alone.
        val record = if (overlayVisible) {
            DraftRecord(args.targetPackage, appLabelFor(args.targetPackage), chatTitle).also {
                MessageDraftOverlayService.currentDraftRecord = it
                Log.d(TAG, "draftMessageCore: draft record = $it")
            }
        } else {
            if (overlayStarted) MessageDraftOverlayService.currentDraftRecord = null
            null
        }

        return DraftResult(
            success = overlayVisible,
            message = args.message,
            overlayShown = overlayVisible,
            draftedInPackage = record?.packageName,
            draftedInLabel = record?.appLabel,
            chatTitle = record?.chatTitle,
            displayedText = if (overlayVisible) MessageDraftOverlayService.displayedDraftText else null,
            error = when {
                !overlayStarted -> "Failed to show draft overlay"
                !overlayVisible -> "Overlay created but not visible on screen"
                else -> null
            },
        )
    }

    /**
     * Shared send pipeline. Used by WhatsApp, SMS, and the generic send flow.
     * Caller supplies app-specific input/send-button finders as lambdas; core
     * clears the input, sets the message text, clicks the send button (or
     * returns a partial-success SendResult when no button is found — for the
     * generic case in unknown apps, the text stays in the field so the user
     * can send manually).
     */
    private suspend fun sendDraftedMessageCore(args: SendCoreInput): SendResult {
        val accessibilityService = WhizAccessibilityService.getInstance()
            ?: return SendResult(success = false, error = accessibilityUnavailableMessage())

        // Dismiss the draft overlay if active so it doesn't sit on top of the
        // post-send UI.
        try {
            if (MessageDraftOverlayService.isActive) {
                Log.d(TAG, "sendDraftedMessageCore: dismissing draft overlay")
                MessageDraftOverlayService.stop(accessibilityService.applicationContext)
            }
        } catch (e: Exception) {
            Log.w(TAG, "sendDraftedMessageCore: could not dismiss overlay: ${e.message}")
        }

        val rootNode = accessibilityService.getRootNodeForPackage(args.targetPackage)
            ?: return SendResult(success = false, error = "Could not get root node for ${args.targetPackage}")

        val inputNode = args.findInput(rootNode)
        if (inputNode == null) {
            args.onInputNotFound?.invoke(rootNode)
            rootNode.recycle()
            return SendResult(success = false, error = "Could not find message input field")
        }

        // Clear, then set. Matches existing per-app behavior.
        val clearBundle = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
        }
        inputNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearBundle)
        delay(200)

        val setBundle = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, args.message)
        }
        val textSet = inputNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setBundle)
        if (!textSet) {
            inputNode.recycle()
            rootNode.recycle()
            return SendResult(success = false, error = "Could not set text in input field")
        }

        // Poll for the send button. Some apps only enable their send button
        // after the text-set frame is committed (WhatsApp's resource-ID node
        // appears with a short delay; Compose-based apps may be slower still),
        // so retry the lookup until it returns non-null or we hit the timeout.
        // This restores the per-app polling that the old WhatsApp send had,
        // but generalised across all flows.
        var freshRoot: AccessibilityNodeInfo = rootNode
        var freshInput: AccessibilityNodeInfo = inputNode
        var sendButton: AccessibilityNodeInfo? = null
        // 2500ms upper bound: Signal's Compose input can take ~1.6s after SET_TEXT
        // to swap the voice button for the real send arrow, so the wait must
        // outlast that render (bug 1333) now that we no longer settle for the
        // voice button. waitForCondition exits the instant a send button appears.
        waitForCondition(maxWaitMs = 2500, maxIntervalMs = 200) {
            val polledRoot = accessibilityService.getRootNodeForPackage(args.targetPackage)
                ?: return@waitForCondition false
            val polledInput = args.findInput(polledRoot) ?: inputNode
            val polledButton = args.findSendButton(polledRoot, polledInput)
            if (polledButton != null) {
                if (freshRoot !== rootNode) freshRoot.recycle()
                if (freshInput !== inputNode) freshInput.recycle()
                freshRoot = polledRoot
                freshInput = polledInput
                sendButton = polledButton
                true
            } else {
                if (polledInput !== inputNode) polledInput.recycle()
                polledRoot.recycle()
                false
            }
        }

        if (sendButton == null) {
            args.onSendButtonNotFound?.invoke(freshRoot)
            if (freshInput !== inputNode) freshInput.recycle()
            if (freshRoot !== rootNode) freshRoot.recycle()
            inputNode.recycle()
            rootNode.recycle()
            // Partial success: text is in the field; user can send manually.
            return SendResult(success = true, sent = false, error = "Could not find send button; text drafted in input")
        }

        val clicked = sendButton.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        sendButton.recycle()
        if (freshInput !== inputNode) freshInput.recycle()
        if (freshRoot !== rootNode) freshRoot.recycle()
        inputNode.recycle()
        rootNode.recycle()

        if (!clicked) {
            return SendResult(success = false, error = "Could not click send button")
        }

        // Verify the message actually sent. performAction(ACTION_CLICK) returning
        // true only means the action was dispatched, not that the message left —
        // clicking the wrong control (e.g. a voice/record button) also returns
        // true (see bug 1333). A real send clears the compose field, so poll the
        // input: if the draft is gone the send happened; if it's still there we
        // hit the wrong button. Assumes the app clears its input on send (true
        // for Signal/WhatsApp/SMS/Messenger/Telegram).
        val sentConfirmed = waitForCondition(maxWaitMs = 1200, maxIntervalMs = 200) {
            val checkRoot = accessibilityService.getRootNodeForPackage(args.targetPackage)
                ?: return@waitForCondition false
            val checkInput = args.findInput(checkRoot)
            val currentText = checkInput?.text?.toString() ?: ""
            checkInput?.recycle()
            checkRoot.recycle()
            // Sent once the field clears (or no longer holds the draft).
            currentText.isBlank() || !currentText.contains(args.message.trim())
        }

        return if (sentConfirmed) {
            // The draft is gone; nothing is left to send or redraft.
            MessageDraftOverlayService.clearDraft()
            SendResult(success = true, sent = true)
        } else {
            Log.w(TAG, "sendDraftedMessageCore: clicked send but input still holds the draft; reporting not sent")
            // Auto-capture Whiz's own view of the screen to Supabase so we can
            // see which send-button nodes were actually available at send time
            // (bug 1333 diagnostics) — no bug button / logcat timing needed.
            accessibilityService.getRootNodeForPackage(args.targetPackage)?.let { failRoot ->
                dumpUIHierarchy(failRoot, "send_verification_failed", "Send click did not clear the input; wrong button likely tapped")
                failRoot.recycle()
            }
            SendResult(
                success = true,
                sent = false,
                error = "Send button click did not send the message; text left in input"
            )
        }
    }

    /**
     * Click the given input node to open the keyboard, then poll until the IME
     * is visible (or the input has moved up far enough to imply it). Used by
     * all draft flows so they share one keyboard-open detection path.
     *
     * Click strategy is chosen from the node's className:
     *
     *   - **EditText / subclass**: ACTION_CLICK only. ACTION_FOCUS is
     *     deliberately not used — some apps (WhatsApp) auto-focus the input
     *     on chat entry, so a focus + click sequence can succeed at focus
     *     without raising the keyboard.
     *
     *   - **Anything else** (Compose-style views, custom text fields, etc.):
     *     ACTION_FOCUS → ACTION_CLICK → 50ms settle → ACTION_CLICK. Compose
     *     views do not reliably open the keyboard on a single click; this
     *     sequence was tuned in the original SMS draft flow for Google
     *     Messages' Compose UI and applies equally to other Compose-based
     *     messaging apps.
     *
     * Primary keyboard-open signal: WhizAccessibilityService.getImeWindowBounds()
     * (TYPE_INPUT_METHOD window present). Fallback: [refetchInputBounds] each
     * tick — input moved up >300px implies the keyboard pushed it. The lambda
     * owns its own root/node recycling since recycling a root invalidates its
     * children.
     *
     * On success, adds a 300ms post-open delay to let keyboard animation
     * settle before callers read new bounds.
     */
    private suspend fun openKeyboardAndWaitForIme(
        inputNode: AccessibilityNodeInfo,
        refetchInputBounds: () -> Rect?,
        maxWaitMs: Long = 2000,
    ): Boolean {
        val service = WhizAccessibilityService.getInstance() ?: return false
        val initialRect = Rect().also { inputNode.getBoundsInScreen(it) }

        val className = inputNode.className?.toString().orEmpty()
        val isEditText = className.contains("EditText", ignoreCase = true)
        Log.d(TAG, "openKeyboardAndWaitForIme: className='$className', isEditText=$isEditText, initialRect=$initialRect")

        val clicked: Boolean
        if (isEditText) {
            clicked = inputNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            Log.d(TAG, "openKeyboardAndWaitForIme: EditText path, ACTION_CLICK=$clicked")
        } else {
            val focused = inputNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val firstClick = inputNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            delay(50)
            val secondClick = inputNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            clicked = focused || firstClick || secondClick
            Log.d(TAG, "openKeyboardAndWaitForIme: Compose path, focus=$focused, click1=$firstClick, click2=$secondClick")
        }

        if (!clicked) {
            return false
        }

        val opened = waitForCondition(maxWaitMs = maxWaitMs, initialDelayMs = 100) {
            if (service.getImeWindowBounds() != null) {
                return@waitForCondition true
            }
            val rect = refetchInputBounds() ?: return@waitForCondition false
            initialRect.top - rect.top > 300
        }

        if (opened) {
            delay(300)
            Log.d(TAG, "openKeyboardAndWaitForIme: keyboard open, IME bounds=${service.getImeWindowBounds()}")
        } else {
            Log.w(TAG, "openKeyboardAndWaitForIme: timed out waiting for keyboard")
        }
        return opened
    }

    /**
     * Poll for a specific condition with exponential backoff.
     * @return true if condition was met within timeout
     */
    /**
     * Returns the IME window bounds once they have stopped moving.
     *
     * The IME window is still animating up when the keyboard-open signal fires, and a
     * single read at that moment reports a top edge well below the keyboard's final
     * resting position (observed ~170px low on Pixel 8), which places the draft overlay
     * mid-keyboard. Polls until two consecutive reads agree; on timeout returns the last
     * read so the caller can still fall back to its existing behaviour.
     */
    private suspend fun stableImeWindowBounds(service: WhizAccessibilityService, maxWaitMs: Long = 1500): Rect? {
        var previous: Rect? = null
        var latest: Rect? = null
        val stable = waitForCondition(maxWaitMs = maxWaitMs, initialDelayMs = 100, maxIntervalMs = 100) {
            latest = service.getImeWindowBounds()
            val settled = latest != null && latest == previous
            previous = latest
            settled
        }
        if (!stable) {
            Log.w(TAG, "stableImeWindowBounds: IME bounds did not settle within ${maxWaitMs}ms, using last read: $latest")
        }
        return latest
    }

    private suspend fun waitForCondition(
        maxWaitMs: Long = 2000,
        initialDelayMs: Long = 50,
        maxIntervalMs: Long = 500,
        condition: suspend () -> Boolean
    ): Boolean {
        // Shim over pollUntil: same backoff and ceiling as before, no tool deadline.
        // New code should call waitForScreen with a description instead.
        return pollUntil(
            waitingFor = "condition",
            deadline = null,
            ceilingMs = maxWaitMs,
            initialDelayMs = initialDelayMs,
            maxIntervalMs = maxIntervalMs,
            log = { Log.d(TAG, it) },
            read = { Unit },
            success = { condition() },
        ) is WaitOutcome.Met
    }

    /**
     * Wait for the screen to satisfy [success], bounded by the running tool's [ToolDeadline]
     * (and [ceilingMs], when the predicate can tell "loaded but wrong" from "still loading" and
     * should give up early). [waitingFor] names the wait in every log line, e.g.
     * "Messages conversation to open". [stillLoading] is reported, not used to extend.
     *
     * Each polled root is recycled here; predicates must not keep it.
     */
    private suspend fun waitForScreen(
        accessibilityService: WhizAccessibilityService,
        waitingFor: String,
        ceilingMs: Long? = null,
        packageName: String? = null,
        stillLoading: (AccessibilityNodeInfo) -> Boolean = { false },
        success: (AccessibilityNodeInfo) -> Boolean,
    ): Boolean {
        val outcome = pollUntil(
            waitingFor = waitingFor,
            deadline = currentToolDeadline(),
            ceilingMs = ceilingMs,
            log = { Log.d(TAG, it) },
            // packageName: read that app's window rather than whatever is in front (e.g. the IME)
            read = {
                if (packageName != null) accessibilityService.getRootNodeForPackage(packageName)
                else accessibilityService.getCurrentRootNode()
            },
            // pollUntil's contract: success(root) is the last touch when it returns true,
            // otherwise stillLoading(root) is. Recycle in exactly those places.
            success = { root ->
                val met = success(root)
                if (met) root.recycle()
                met
            },
            stillLoading = { root ->
                val loading = stillLoading(root)
                root.recycle()
                loading
            },
        )
        if (outcome is WaitOutcome.TimedOut) {
            Log.w(TAG, "$waitingFor: gave up after ${outcome.elapsedMs}ms" +
                if (outcome.wasLoading) " while the screen was still loading" else "")
        }
        return outcome is WaitOutcome.Met
    }

    /** After MessageDraftOverlayService.stop(), wait for the overlay service to actually go away. */
    private suspend fun awaitDraftOverlayGone() {
        pollUntil(
            waitingFor = "draft overlay to be dismissed",
            deadline = currentToolDeadline(),
            ceilingMs = 1000,
            log = { Log.d(TAG, it) },
            read = { Unit },
            success = { !MessageDraftOverlayService.isActive },
        )
    }

    // ---- Predicate factories for waitForScreen ------------------------------------------

    /** True when at least one node with [viewId] is in the tree. */
    private fun elementPresent(viewId: String): (AccessibilityNodeInfo) -> Boolean = { root ->
        val nodes = root.findAccessibilityNodeInfosByViewId(viewId)
        val present = !nodes.isNullOrEmpty()
        nodes?.forEach { it.recycle() }
        present
    }

    /** True when no node with [viewId] is in the tree. */
    private fun elementGone(viewId: String): (AccessibilityNodeInfo) -> Boolean {
        val present = elementPresent(viewId)
        return { root -> !present(root) }
    }

    /** True when at least one node whose text contains [text] is in the tree. */
    private fun textPresent(text: String): (AccessibilityNodeInfo) -> Boolean = { root ->
        val nodes = root.findAccessibilityNodeInfosByText(text)
        val present = !nodes.isNullOrEmpty()
        nodes?.forEach { it.recycle() }
        present
    }

    /**
     * True once the tree looks the same as on the previous poll (same shape and first few
     * texts): a wait for scrolling or animation to stop rather than for an element. Each call
     * site must make its own instance; the previous snapshot lives in the closure.
     */
    private fun treeSettled(): (AccessibilityNodeInfo) -> Boolean {
        var previous: String? = null
        return { root ->
            val snapshot = treeSignature(root)
            val settled = previous != null && snapshot == previous
            previous = snapshot
            settled
        }
    }

    /** Child count and the first few texts/descriptions of the tree, visiting at most 60 nodes. */
    private fun treeSignature(root: AccessibilityNodeInfo): String {
        val texts = ArrayList<String>(5)
        var visited = 0
        fun visit(node: AccessibilityNodeInfo) {
            if (visited++ >= 60 || texts.size >= 5) return
            val label = node.text?.toString()?.takeIf { it.isNotBlank() }
                ?: node.contentDescription?.toString()?.takeIf { it.isNotBlank() }
            if (label != null) texts.add(label)
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try { visit(child) } finally { child.recycle() }
            }
        }
        visit(root)
        return "${root.childCount}|${texts.joinToString("|")}"
    }

    /**
     * Wait for a specific app to be in the foreground by checking the package name
     */
    private suspend fun waitForAppReady(
        accessibilityService: WhizAccessibilityService,
        packageName: String,
        maxWaitMs: Long = 3000
    ): Boolean {
        Log.d(TAG, "Waiting for app $packageName to be ready...")
        return waitForCondition(maxWaitMs = maxWaitMs) {
            val rootNode = accessibilityService.getRootNodeForPackage(packageName)
            if (rootNode != null) {
                val isReady = rootNode.packageName?.toString() == packageName
                rootNode.recycle()
                if (isReady) {
                    Log.d(TAG, "App $packageName is now ready")
                    return@waitForCondition true
                }
            }
            false
        }
    }
    
    /**
     * Wait for WhatsApp UI to be ready after an action
     */
    private suspend fun waitForWhatsAppReady(
        accessibilityService: WhizAccessibilityService,
        expectedScreen: WhatsAppScreen? = null,
        maxWaitMs: Long = 2000
    ): Boolean {
        return waitForCondition(maxWaitMs = maxWaitMs) {
            val rootNode = accessibilityService.getRootNodeForPackage("com.whatsapp")
            if (rootNode != null) {
                val currentScreen = detectWhatsAppScreen(rootNode)
                rootNode.recycle()
                
                // If we expect a specific screen, wait for it
                if (expectedScreen != null) {
                    currentScreen == expectedScreen
                } else {
                    // Otherwise just ensure we're on a known WhatsApp screen
                    currentScreen != WhatsAppScreen.UNKNOWN
                }
            } else {
                false
            }
        }
    }
    
    /**
     * Wait for search results to appear
     */
    private suspend fun waitForSearchResults(
        accessibilityService: WhizAccessibilityService,
        searchQuery: String,
        maxWaitMs: Long = 2000
    ): Boolean {
        return waitForCondition(maxWaitMs = maxWaitMs) {
            val rootNode = accessibilityService.getRootNodeForPackage("com.whatsapp")
            if (rootNode != null) {
                // Try text matching first
                val chatNodes = findChatNodes(rootNode, searchQuery)
                val hasResults = chatNodes.isNotEmpty()
                chatNodes.forEach { it.recycle() }
                if (hasResults) {
                    rootNode.recycle()
                    return@waitForCondition true
                }
                // Fallback: check if any clickable result exists below search input
                // This handles group chats where the search query differs from the display name
                val firstResult = findFirstSearchResult(rootNode)
                val hasAnyResult = firstResult != null
                firstResult?.recycle()
                rootNode.recycle()
                hasAnyResult
            } else {
                false
            }
        }
    }
    
    /**
     * Wait for a specific UI element to appear
     */
    private suspend fun waitForElement(
        accessibilityService: WhizAccessibilityService,
        viewId: String? = null,
        text: String? = null,
        maxWaitMs: Long = 2000
    ): AccessibilityNodeInfo? {
        // Shim over pollUntil: same backoff and ceiling as before, no tool deadline. Returns
        // the first matching node (caller recycles it).
        var found: AccessibilityNodeInfo? = null
        pollUntil(
            waitingFor = "element ${viewId ?: "text '$text'"}",
            deadline = null,
            ceilingMs = maxWaitMs,
            log = { Log.d(TAG, it) },
            read = { accessibilityService.getCurrentRootNode() },
            success = { rootNode ->
                val nodes = when {
                    viewId != null -> rootNode.findAccessibilityNodeInfosByViewId(viewId)
                    text != null -> rootNode.findAccessibilityNodeInfosByText(text)
                    else -> null
                }
                if (!nodes.isNullOrEmpty()) {
                    found = nodes[0]
                    for (i in 1 until nodes.size) nodes[i].recycle()
                } else {
                    nodes?.forEach { it.recycle() }
                }
                rootNode.recycle()
                found != null
            },
        )
        return found
    }
    
    /**
     * Dismiss WhatsApp's "Turn on notifications" bottom sheet dialog.
     * Taps the X/close button (com.whatsapp:id/cancel, desc="Close").
     * Returns true if the dialog was found and dismissed.
     */
    private fun dismissWhatsAppNotificationDialog(rootNode: AccessibilityNodeInfo): Boolean {
        try {
            // Check if the notifications dialog is showing via its title
            val titleNodes = rootNode.findAccessibilityNodeInfosByViewId("com.whatsapp:id/permission_title")
            val hasDialog = titleNodes != null && titleNodes.isNotEmpty()
            titleNodes?.forEach { it.recycle() }

            if (!hasDialog) {
                // Fallback: check by text in case resource ID changed
                val textNodes = mutableListOf<AccessibilityNodeInfo>()
                findNodesByText(rootNode, "Turn on notifications", textNodes)
                val found = textNodes.isNotEmpty()
                textNodes.forEach { it.recycle() }
                if (!found) return false
            }

            Log.i(TAG, "Found WhatsApp 'Turn on notifications' dialog, dismissing...")

            // Primary: tap the cancel button by resource ID
            val cancelNodes = rootNode.findAccessibilityNodeInfosByViewId("com.whatsapp:id/cancel")
            if (cancelNodes != null && cancelNodes.isNotEmpty()) {
                for (node in cancelNodes) {
                    val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    if (clicked) {
                        Log.d(TAG, "Dismissed WhatsApp notification dialog via com.whatsapp:id/cancel")
                        cancelNodes.forEach { it.recycle() }
                        return true
                    }
                }
                cancelNodes.forEach { it.recycle() }
            }

            // Fallback: find the Close button by content description
            val closeNodes = rootNode.findAccessibilityNodeInfosByText("Close")
            if (closeNodes != null && closeNodes.isNotEmpty()) {
                for (node in closeNodes) {
                    if (node.contentDescription?.toString() == "Close") {
                        val clickable = findClickableParent(node) ?: node
                        val clicked = clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        if (clicked) {
                            Log.d(TAG, "Dismissed WhatsApp notification dialog via 'Close' content-desc")
                            closeNodes.forEach { it.recycle() }
                            return true
                        }
                    }
                }
                closeNodes.forEach { it.recycle() }
            }

            Log.w(TAG, "Found notification dialog but could not find close button")
            return false
        } catch (e: Exception) {
            Log.w(TAG, "Error dismissing WhatsApp notification dialog: ${e.message}")
            return false
        }
    }

    private enum class WhatsAppScreen {
        CHAT_LIST,
        INSIDE_CHAT,
        SEARCH_ACTIVE,
        SETTINGS,
        STATUS,
        CALLS,
        UNKNOWN
    }
    
    private fun detectWhatsAppScreen(rootNode: AccessibilityNodeInfo): WhatsAppScreen {
        try {
            // Check for Archived screen first - it looks like a chat list but isn't the main one
            // The Archived screen has "Archived" text in the toolbar
            // BUT: The main chat list also has "Archived" text in a row (com.whatsapp:id/archived_row)
            // So we first check indicators that we're on main chat list, not archived screen:
            // 1. archived_row exists (the row showing "Archived" with count)
            // 2. bottom_nav_container exists (main chat list has bottom nav, archived screen doesn't)
            val archivedRow = rootNode.findAccessibilityNodeInfosByViewId("com.whatsapp:id/archived_row")
            val hasArchivedRow = archivedRow != null && archivedRow.isNotEmpty()
            archivedRow?.forEach { it.recycle() }

            val bottomNav = rootNode.findAccessibilityNodeInfosByViewId("com.whatsapp:id/bottom_nav_container")
            val hasBottomNav = bottomNav != null && bottomNav.isNotEmpty()
            bottomNav?.forEach { it.recycle() }

            val isMainChatList = hasArchivedRow || hasBottomNav

            if (!isMainChatList) {
                // Only check for archived screen if we don't have the archived_row (which is on main chat list)
                val toolbar = rootNode.findAccessibilityNodeInfosByViewId("com.whatsapp:id/toolbar")
                if (toolbar != null && toolbar.isNotEmpty()) {
                    for (toolbarNode in toolbar) {
                        val archivedNodes = rootNode.findAccessibilityNodeInfosByText("Archived")
                        if (archivedNodes != null && archivedNodes.isNotEmpty()) {
                            for (archivedNode in archivedNodes) {
                                // Check if "Archived" text is a direct title (not part of a chat name)
                                if (archivedNode.className?.toString() == "android.widget.TextView" &&
                                    archivedNode.text?.toString() == "Archived") {
                                    archivedNodes.forEach { it.recycle() }
                                    toolbar.forEach { it.recycle() }
                                    Log.d(TAG, "On WhatsApp Archived screen - need to go back to main chat list")
                                    return WhatsAppScreen.UNKNOWN
                                }
                            }
                            archivedNodes.forEach { it.recycle() }
                        }
                    }
                    toolbar.forEach { it.recycle() }
                }
            }

            // Check for Community page - it has conversations_row_contact_name like the
            // main chat list, but it's a different screen. Detect it early and return
            // UNKNOWN so back-navigation will press back to the real chat list.
            val communityName = rootNode.findAccessibilityNodeInfosByViewId("com.whatsapp:id/community_navigation_communityName")
            if (communityName != null && communityName.isNotEmpty()) {
                communityName.forEach { it.recycle() }
                Log.d(TAG, "On WhatsApp Community page - not the main chat list")
                return WhatsAppScreen.UNKNOWN
            }

            // Check if we're inside a chat first (most specific screen)
            // A chat screen has the message input field and/or conversation elements
            val messageInputField = rootNode.findAccessibilityNodeInfosByViewId("com.whatsapp:id/entry")
            if (messageInputField != null && messageInputField.isNotEmpty()) {
                messageInputField.forEach { it.recycle() }
                Log.d(TAG, "Inside WhatsApp chat (found message input field)")
                return WhatsAppScreen.INSIDE_CHAT
            }

            // Alternative: Check for conversation contact name in the action bar (indicates we're in a chat)
            val conversationContactName = rootNode.findAccessibilityNodeInfosByViewId("com.whatsapp:id/conversation_contact_name")
            if (conversationContactName != null && conversationContactName.isNotEmpty()) {
                conversationContactName.forEach { it.recycle() }
                Log.d(TAG, "Inside WhatsApp chat (found conversation contact name)")
                return WhatsAppScreen.INSIDE_CHAT
            }

            // Check for chat list elements - only if we have main screen indicators,
            // since conversations_row_contact_name also appears on Community pages
            if (isMainChatList) {
                val chatList = rootNode.findAccessibilityNodeInfosByViewId("com.whatsapp:id/conversations_row_contact_name")
                if (chatList != null && chatList.isNotEmpty()) {
                    chatList.forEach { it.recycle() }
                    Log.d(TAG, "On WhatsApp chat list")
                    return WhatsAppScreen.CHAT_LIST
                }
            }

            // Check for the tab layout which indicates we're on the main screen with tabs
            val tabLayout = rootNode.findAccessibilityNodeInfosByViewId("com.whatsapp:id/tab_layout")
            if (tabLayout != null && tabLayout.isNotEmpty()) {
                tabLayout.forEach { it.recycle() }
                Log.d(TAG, "On WhatsApp main screen with tabs (chat list)")
                return WhatsAppScreen.CHAT_LIST
            }

            // Check for the "Chats" tab specifically
            val chatsTab = rootNode.findAccessibilityNodeInfosByViewId("com.whatsapp:id/tab_chats")
            if (chatsTab != null && chatsTab.isNotEmpty()) {
                chatsTab.forEach { it.recycle() }
                Log.d(TAG, "Found Chats tab (on chat list)")
                return WhatsAppScreen.CHAT_LIST
            }

            // NEW: Check for the new WhatsApp search bar (com.whatsapp:id/my_search_bar)
            val newSearchBar = rootNode.findAccessibilityNodeInfosByViewId("com.whatsapp:id/my_search_bar")
            if (newSearchBar != null && newSearchBar.isNotEmpty()) {
                newSearchBar.forEach { it.recycle() }
                Log.d(TAG, "Found new WhatsApp search bar (on chat list/main screen)")
                return WhatsAppScreen.CHAT_LIST
            }

            // NEW: Check for the pager which indicates main WhatsApp screen
            val pager = rootNode.findAccessibilityNodeInfosByViewId("com.whatsapp:id/pager")
            if (pager != null && pager.isNotEmpty()) {
                pager.forEach { it.recycle() }
                Log.d(TAG, "Found WhatsApp pager (on main screen)")
                return WhatsAppScreen.CHAT_LIST
            }

            // NEW: Check for bottom nav "Chats" tab by content description
            val chatsNavNodes = rootNode.findAccessibilityNodeInfosByText("Chats")
            if (chatsNavNodes != null && chatsNavNodes.isNotEmpty()) {
                for (node in chatsNavNodes) {
                    val desc = node.contentDescription?.toString() ?: ""
                    if (desc == "Chats") {
                        chatsNavNodes.forEach { it.recycle() }
                        Log.d(TAG, "Found Chats navigation tab (on main screen)")
                        return WhatsAppScreen.CHAT_LIST
                    }
                }
                chatsNavNodes.forEach { it.recycle() }
            }

            // Detect search results screen — search_input is present when WhatsApp is in
            // search mode. Newer versions wrap it in search_input_container (HorizontalScrollView)
            // but the EditText keeps the same ID in both old and new WhatsApp.
            val searchInputNodes = rootNode.findAccessibilityNodeInfosByViewId("com.whatsapp:id/search_input")
            if (searchInputNodes != null && searchInputNodes.isNotEmpty()) {
                searchInputNodes.forEach { it.recycle() }
                Log.d(TAG, "On WhatsApp search results screen (search_input visible)")
                return WhatsAppScreen.SEARCH_ACTIVE
            }
            val searchInputContainerNodes = rootNode.findAccessibilityNodeInfosByViewId("com.whatsapp:id/search_input_container")
            if (searchInputContainerNodes != null && searchInputContainerNodes.isNotEmpty()) {
                searchInputContainerNodes.forEach { it.recycle() }
                Log.d(TAG, "On WhatsApp search results screen (search_input_container visible)")
                return WhatsAppScreen.SEARCH_ACTIVE
            }

            Log.d(TAG, "Not on WhatsApp chat list or inside chat")
            return WhatsAppScreen.UNKNOWN

        } catch (e: Exception) {
            Log.e(TAG, "Error detecting WhatsApp screen", e)
            return WhatsAppScreen.UNKNOWN
        }
    }

    /**
     * Get the name of the current WhatsApp chat/contact if inside a chat.
     * Returns null if not inside a chat.
     */
    private fun getCurrentWhatsAppChatName(rootNode: AccessibilityNodeInfo): String? {
        try {
            val conversationContactName = rootNode.findAccessibilityNodeInfosByViewId("com.whatsapp:id/conversation_contact_name")
            if (conversationContactName != null && conversationContactName.isNotEmpty()) {
                val node = conversationContactName[0]
                // Prefer contentDescription over text as it contains the full untruncated name
                val name = node.contentDescription?.toString()?.takeIf { it.isNotBlank() }
                    ?: node.text?.toString()
                conversationContactName.forEach { it.recycle() }
                Log.d(TAG, "Current WhatsApp chat name: $name")
                return name
            }
            return null
        } catch (e: Exception) {
            Log.e(TAG, "Error getting current WhatsApp chat name", e)
            return null
        }
    }

    private fun isSearchBarVisible(rootNode: AccessibilityNodeInfo): Boolean {
        try {
            // Check for search bar elements
            val searchBarIds = listOf(
                "com.whatsapp:id/my_search_bar",
                "com.whatsapp:id/menuitem_search",
                "com.whatsapp:id/search_button",
                "com.whatsapp:id/action_search",
                "com.whatsapp:id/search_input",    // Already in search mode
                "com.whatsapp:id/search_fragment"  // Already in search mode
            )

            for (searchId in searchBarIds) {
                val searchNodes = rootNode.findAccessibilityNodeInfosByViewId(searchId)
                if (searchNodes != null && searchNodes.isNotEmpty()) {
                    searchNodes.forEach { it.recycle() }
                    Log.d(TAG, "Search bar is visible (found $searchId)")
                    return true
                }
            }

            // Also try to find by text
            val searchByText = rootNode.findAccessibilityNodeInfosByText("Search")
            if (searchByText != null && searchByText.isNotEmpty()) {
                searchByText.forEach { it.recycle() }
                Log.d(TAG, "Search bar is visible (found by text)")
                return true
            }

            Log.d(TAG, "Search bar is NOT visible")
            return false

        } catch (e: Exception) {
            Log.e(TAG, "Error checking if search bar is visible", e)
            return false
        }
    }

    private suspend fun scrollToTopOfChatList(accessibilityService: WhizAccessibilityService) {
        try {
            val maxScrollAttempts = 10
            var scrollAttempt = 0

            // Get screen dimensions for gesture coordinates
            val displayMetrics = context.resources.displayMetrics
            val screenWidth = displayMetrics.widthPixels
            val screenHeight = displayMetrics.heightPixels

            // Calculate swipe coordinates (swipe down from top to bottom to scroll UP and reveal search bar)
            val centerX = screenWidth / 2f
            val startY = screenHeight * 0.3f  // Start at 30% down the screen (near top)
            val endY = screenHeight * 0.7f    // End at 70% down the screen (swipe downward to scroll up)

            while (scrollAttempt < maxScrollAttempts) {
                scrollAttempt++

                val rootNode = accessibilityService.getCurrentRootNode()
                if (rootNode == null) {
                    Log.w(TAG, "Could not get root node for scrolling")
                    delay(200)
                    continue
                }

                // Check if search bar is now visible
                if (isSearchBarVisible(rootNode)) {
                    Log.i(TAG, "Search bar is now visible after $scrollAttempt scroll(s)")
                    rootNode.recycle()
                    break
                }

                rootNode.recycle()

                // Perform swipe gesture to scroll up
                Log.d(TAG, "Performing scroll gesture attempt $scrollAttempt (swipe from $startY to $endY)")
                val scrolled = accessibilityService.performScrollGesture(
                    centerX, startY, centerX, endY, duration = 300
                )
                Log.d(TAG, "Scroll attempt $scrollAttempt: $scrolled")

                if (!scrolled) {
                    Log.w(TAG, "Scroll gesture failed on attempt $scrollAttempt")
                    // Continue trying anyway - maybe the next one will work
                }

                WhizAccessibilityService.getInstance()?.let {
                    waitForScreen(it, "chat list to settle after scroll-to-top", ceilingMs = 800, success = treeSettled())
                }
            }

            if (scrollAttempt >= maxScrollAttempts) {
                Log.w(TAG, "Max scroll attempts reached, search bar may still not be visible")
            }

        } catch (e: Exception) {
            Log.e(TAG, "Error scrolling to top of chat list", e)
        }
    }
    
    private fun isInsideWhatsAppChat(rootNode: AccessibilityNodeInfo): Boolean {
        return detectWhatsAppScreen(rootNode) == WhatsAppScreen.INSIDE_CHAT
    }
    
    private suspend fun performWhatsAppSearch(rootNode: AccessibilityNodeInfo, searchQuery: String, accessibilityService: WhizAccessibilityService): Boolean {
        try {
            // Look for the search button/icon in WhatsApp
            val searchButtons = listOf(
                "com.whatsapp:id/my_search_bar",
                "com.whatsapp:id/menuitem_search",
                "com.whatsapp:id/search_button",
                "com.whatsapp:id/action_search"
            )
            
            // Try to find search button by ID
            for (searchId in searchButtons) {
                val searchNodes = rootNode.findAccessibilityNodeInfosByViewId(searchId)
                if (searchNodes != null && searchNodes.isNotEmpty()) {
                    Log.d(TAG, "Found search button with ID: $searchId")
                    val clicked = accessibilityService.clickNode(searchNodes[0])
                    searchNodes.forEach { it.recycle() }
                    
                    if (clicked) {
                        // Wait for search field to appear
                        val searchFieldAppeared = waitForElement(
                            accessibilityService,
                            viewId = "com.whatsapp:id/search_input",
                            maxWaitMs = currentToolDeadline()?.remainingMs() ?: 1500
                        )
                        searchFieldAppeared?.recycle()

                        // Now find the search input field and enter text
                        val searchRootNode = accessibilityService.getCurrentRootNode()
                        if (searchRootNode != null) {
                            val searchFieldEntered = enterSearchText(searchRootNode, searchQuery)
                            searchRootNode.recycle()
                            return searchFieldEntered
                        }
                    }
                }
            }
            
            // Alternative: Look for search by content description
            val searchByDesc = rootNode.findAccessibilityNodeInfosByText("Search")
            if (searchByDesc != null && searchByDesc.isNotEmpty()) {
                for (node in searchByDesc) {
                    val clickableNode = if (node.isClickable) node else findClickableParent(node)
                    if (clickableNode != null) {
                        Log.d(TAG, "Found search button by text/description")
                        val clicked = accessibilityService.clickNode(clickableNode)
                        
                        if (clickableNode != node) {
                            clickableNode.recycle()
                        }
                        
                        if (clicked) {
                            searchByDesc.forEach { it.recycle() }
                            // Wait for search field to appear
                            val searchFieldAppeared = waitForElement(
                                accessibilityService,
                                viewId = "com.whatsapp:id/search_input",
                                maxWaitMs = 1500
                            )
                            searchFieldAppeared?.recycle()

                            // Enter search text
                            val searchRootNode = accessibilityService.getCurrentRootNode()
                            if (searchRootNode != null) {
                                val searchFieldEntered = enterSearchText(searchRootNode, searchQuery)
                                searchRootNode.recycle()
                                return searchFieldEntered
                            }
                        }
                    }
                }
                searchByDesc.forEach { it.recycle() }
            }
            
            Log.w(TAG, "Could not find search button in WhatsApp")
            return false
            
        } catch (e: Exception) {
            Log.e(TAG, "Error performing WhatsApp search", e)
            return false
        }
    }
    
    private suspend fun updateSearchText(rootNode: AccessibilityNodeInfo, searchQuery: String): Boolean {
        try {
            // Find the search input field that's already active
            val searchFields = listOf(
                "com.whatsapp:id/search_input",
                "com.whatsapp:id/search_src_text",
                "com.whatsapp:id/search_edit_text"
            )
            
            for (searchFieldId in searchFields) {
                val searchFieldNodes = rootNode.findAccessibilityNodeInfosByViewId(searchFieldId)
                if (searchFieldNodes != null && searchFieldNodes.isNotEmpty()) {
                    val searchField = searchFieldNodes[0]
                    
                    // Clear existing text first
                    val clearBundle = Bundle()
                    clearBundle.putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        ""
                    )
                    searchField.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearBundle)
                    
                    // Small delay after clearing to ensure UI updates
                    delay(100)
                    
                    // Set the new search text
                    val setBundle = Bundle()
                    setBundle.putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        searchQuery
                    )
                    val textSet = searchField.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setBundle)
                    
                    searchFieldNodes.forEach { it.recycle() }
                    
                    if (textSet) {
                        Log.d(TAG, "Successfully updated search text to: $searchQuery")
                        return true
                    }
                }
            }
            
            // If we couldn't find by ID, try any EditText
            val editTextNodes = mutableListOf<AccessibilityNodeInfo>()
            findEditTextNodes(rootNode, editTextNodes)
            
            if (editTextNodes.isNotEmpty()) {
                val searchField = editTextNodes[0]
                
                // Clear and set new text
                val clearBundle = Bundle()
                clearBundle.putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    ""
                )
                searchField.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearBundle)
                
                // Small delay after clearing to ensure UI updates
                delay(100)
                
                val setBundle = Bundle()
                setBundle.putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    searchQuery
                )
                val textSet = searchField.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setBundle)
                
                editTextNodes.forEach { it.recycle() }
                
                if (textSet) {
                    Log.d(TAG, "Successfully updated search text in EditText: $searchQuery")
                    return true
                }
            }
            
            Log.w(TAG, "Could not update search text - no search field found")
            return false
            
        } catch (e: Exception) {
            Log.e(TAG, "Error updating search text", e)
            return false
        }
    }
    
    private suspend fun enterSearchText(rootNode: AccessibilityNodeInfo, searchQuery: String): Boolean {
        try {
            // Find the search input field
            val searchFields = listOf(
                "com.whatsapp:id/search_input",
                "com.whatsapp:id/search_src_text",
                "com.whatsapp:id/search_edit_text"
            )
            
            // Try to find search field by ID
            for (searchFieldId in searchFields) {
                val searchFieldNodes = rootNode.findAccessibilityNodeInfosByViewId(searchFieldId)
                if (searchFieldNodes != null && searchFieldNodes.isNotEmpty()) {
                    val searchField = searchFieldNodes[0]
                    
                    // Set the search text
                    val bundle = Bundle()
                    bundle.putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        searchQuery
                    )
                    val textSet = searchField.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)
                    
                    searchFieldNodes.forEach { it.recycle() }
                    
                    if (textSet) {
                        Log.d(TAG, "Successfully entered search text: $searchQuery")
                        return true
                    }
                }
            }
            
            // Alternative: Find any EditText that might be the search field
            val editTextNodes = mutableListOf<AccessibilityNodeInfo>()
            findEditTextNodes(rootNode, editTextNodes)
            
            if (editTextNodes.isNotEmpty()) {
                // Use the first EditText we find (likely the search field if search was just opened)
                val searchField = editTextNodes[0]
                
                val bundle = Bundle()
                bundle.putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    searchQuery
                )
                val textSet = searchField.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)
                
                editTextNodes.forEach { it.recycle() }
                
                if (textSet) {
                    Log.d(TAG, "Successfully entered search text in EditText: $searchQuery")
                    return true
                }
            }
            
            Log.w(TAG, "Could not find search input field")
            return false
            
        } catch (e: Exception) {
            Log.e(TAG, "Error entering search text", e)
            return false
        }
    }
    
    /**
     * Dump the UI hierarchy to a file for debugging and upload to server.
     * Saves locally to /sdcard/Download/whiz_ui_dump_<timestamp>.txt
     * Also uploads to server asynchronously (fire-and-forget).
     */
    /**
     * True only while an instrumented test is driving the app: the androidx.test classes are
     * androidTest-only dependencies, so they are on the classpath only then.
     */
    private val isRunningUnderInstrumentation: Boolean by lazy {
        try {
            Class.forName("androidx.test.platform.app.InstrumentationRegistry")
            true
        } catch (e: ClassNotFoundException) {
            false
        }
    }

    internal fun dumpUIHierarchy(rootNode: AccessibilityNodeInfo, reason: String, errorMessage: String? = null, expectedFailure: Boolean = false) {
        try {
            val timestamp = System.currentTimeMillis()
            val fileName = "whiz_ui_dump_${reason}_$timestamp.txt"
            val file = java.io.File("/sdcard/Download", fileName)
            val packageName = rootNode.packageName?.toString()

            val sb = StringBuilder()
            sb.appendLine("=== UI Dump: $reason ===")
            sb.appendLine("Timestamp: $timestamp")
            sb.appendLine("Package: $packageName")
            sb.appendLine("")
            sb.appendLine("=== Node Tree ===")
            dumpNodeRecursive(rootNode, sb, 0)

            val uiHierarchy = sb.toString()

            // Save locally
            file.writeText(uiHierarchy)
            Log.i(TAG, "📋 UI dump saved to: ${file.absolutePath}")

            // Capture logcat synchronously at failure time
            val logcat = LogcatCapture.capture()

            // Take screenshot, then upload with it (or without if screenshot fails)
            WhizAccessibilityService.takeScreenshotAsync { bitmap ->
                val screenshotBase64 = bitmap?.let {
                    try {
                        val softwareBitmap = it.copy(Bitmap.Config.ARGB_8888, false)
                        val stream = ByteArrayOutputStream()
                        softwareBitmap.compress(Bitmap.CompressFormat.JPEG, 80, stream)
                        softwareBitmap.recycle()
                        it.recycle()
                        Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to encode screenshot for UI dump", e)
                        null
                    }
                }

                val screenAgentContext = buildMap<String, Any> {
                    screenshotBase64?.let { put("screenshot_base64", it) }
                    logcat?.let { put("logcat", it) }
                }.takeIf { it.isNotEmpty() }

                uploadUiDumpToServer(
                    dumpReason = reason,
                    errorMessage = errorMessage,
                    uiHierarchy = uiHierarchy,
                    packageName = packageName,
                    screenAgentContext = screenAgentContext,
                    expectedFailure = expectedFailure
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to dump UI hierarchy", e)
        }
    }

    /**
     * Upload UI dump to server asynchronously. Fire-and-forget - does not block.
     */
    private fun uploadUiDumpToServer(
        dumpReason: String,
        errorMessage: String?,
        uiHierarchy: String?,
        packageName: String?,
        screenAgentContext: Map<String, Any>? = null,
        expectedFailure: Boolean = false
    ) {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // Get screen dimensions
                val displayMetrics = context.resources.displayMetrics
                val screenWidth = displayMetrics.widthPixels
                val screenHeight = displayMetrics.heightPixels

                val request = ApiService.UiDumpCreate(
                    dumpReason = dumpReason,
                    errorMessage = errorMessage,
                    uiHierarchy = uiHierarchy,
                    packageName = packageName,
                    deviceModel = Build.MODEL,
                    deviceManufacturer = Build.MANUFACTURER,
                    androidVersion = Build.VERSION.SDK_INT.toString(),
                    screenWidth = screenWidth,
                    screenHeight = screenHeight,
                    appVersion = BuildConfig.VERSION_NAME,
                    conversationId = null, // Could be passed in if available
                    recentActions = getRecentActionsCopy(),
                    screenAgentContext = screenAgentContext,
                    isEmulator = EmulatorDetection.isRunningOnEmulator(),
                    expectedFailure = expectedFailure
                )

                val response = apiService.uploadUiDump(request)
                Log.i(TAG, "📤 UI dump uploaded to server: id=${response.id}")
            } catch (e: Exception) {
                // Fire-and-forget - just log the error
                Log.w(TAG, "Failed to upload UI dump to server (non-fatal): ${e.message}")
            }
        }
    }

    /**
     * Log a screen agent error without UI dump. For failures where UI context isn't useful
     * (app launch failures, accessibility service issues, generic exceptions).
     */
    private fun logScreenAgentError(reason: String, errorMessage: String, packageName: String? = null, expectedFailure: Boolean = false) {
        val logcat = LogcatCapture.capture()
        val screenAgentContext = logcat?.let { mapOf<String, Any>("logcat" to it) }
        uploadUiDumpToServer(
            dumpReason = reason,
            errorMessage = errorMessage,
            uiHierarchy = null,
            packageName = packageName,
            screenAgentContext = screenAgentContext,
            expectedFailure = expectedFailure
        )
    }

    private fun dumpNodeRecursive(node: AccessibilityNodeInfo, sb: StringBuilder, depth: Int) {
        com.example.whiz.accessibility.AccessibilityDumpUtil.dumpNodeRecursive(node, sb, depth)
    }

    private fun logCurrentScreen(rootNode: AccessibilityNodeInfo) {
        try {
            // Log the package name to understand which app/screen we're on
            val packageName = rootNode.packageName?.toString() ?: "Unknown"
            Log.d(TAG, "Current package: $packageName")
            
            // Try to find any text that might indicate what screen we're on
            val titleNodes = rootNode.findAccessibilityNodeInfosByViewId("android:id/title")
            if (titleNodes != null && titleNodes.isNotEmpty()) {
                val title = titleNodes[0].text?.toString() ?: titleNodes[0].contentDescription?.toString()
                Log.d(TAG, "Screen title: $title")
                titleNodes.forEach { it.recycle() }
            }
            
            // Look for WhatsApp-specific identifiers
            val actionBarTitle = rootNode.findAccessibilityNodeInfosByViewId("com.whatsapp:id/conversation_contact_name")
            if (actionBarTitle != null && actionBarTitle.isNotEmpty()) {
                val name = actionBarTitle[0].text?.toString()
                Log.d(TAG, "WhatsApp conversation with: $name")
                actionBarTitle.forEach { it.recycle() }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error logging current screen", e)
        }
    }
    
    private fun clickMessageButton(rootNode: AccessibilityNodeInfo, accessibilityService: WhizAccessibilityService): Boolean {
        try {
            Log.d(TAG, "Looking for Message button in profile view...")
            
            // Look for "Message" button by text
            val messageButtons = listOf("Message", "message", "Chat", "chat", "Send message", "send message")
            
            for (buttonText in messageButtons) {
                val buttonNodes = rootNode.findAccessibilityNodeInfosByText(buttonText)
                if (buttonNodes != null && buttonNodes.isNotEmpty()) {
                    Log.d(TAG, "Found button with text: $buttonText")
                    
                    for (buttonNode in buttonNodes) {
                        // Check if it's actually a button or has a clickable parent
                        val clickableNode = if (buttonNode.isClickable) {
                            buttonNode
                        } else {
                            findClickableParent(buttonNode)
                        }
                        
                        if (clickableNode != null) {
                            val clicked = accessibilityService.clickNode(clickableNode)
                            Log.d(TAG, "Clicked Message button: $clicked")
                            
                            if (clickableNode != buttonNode) {
                                clickableNode.recycle()
                            }
                            
                            if (clicked) {
                                buttonNodes.forEach { it.recycle() }
                                return true
                            }
                        }
                    }
                    buttonNodes.forEach { it.recycle() }
                }
            }
            
            // Also try to find by view ID (WhatsApp specific)
            val messageButtonById = rootNode.findAccessibilityNodeInfosByViewId("com.whatsapp:id/conversation_contact_action_btn")
            if (messageButtonById != null && messageButtonById.isNotEmpty()) {
                Log.d(TAG, "Found Message button by ID")
                val clicked = accessibilityService.clickNode(messageButtonById[0])
                messageButtonById.forEach { it.recycle() }
                if (clicked) return true
            }
            
            // Try to find any ImageButton that might be the message button
            findMessageButtonByType(rootNode, accessibilityService)?.let { success ->
                if (success) return true
            }
            
            Log.d(TAG, "Could not find Message button")
            return false
            
        } catch (e: Exception) {
            Log.e(TAG, "Error clicking message button", e)
            return false
        }
    }
    
    private fun findMessageButtonByType(node: AccessibilityNodeInfo, accessibilityService: WhizAccessibilityService): Boolean? {
        try {
            // Check if this is an ImageButton with message-related content description
            if (node.className == "android.widget.ImageButton") {
                val contentDesc = node.contentDescription?.toString()?.lowercase()
                if (contentDesc != null && (contentDesc.contains("message") || contentDesc.contains("chat"))) {
                    Log.d(TAG, "Found ImageButton with content description: ${node.contentDescription}")
                    if (node.isClickable) {
                        return accessibilityService.clickNode(node)
                    }
                }
            }
            
            // Search children
            for (i in 0 until node.childCount) {
                val child = node.getChild(i)
                if (child != null) {
                    val result = findMessageButtonByType(child, accessibilityService)
                    child.recycle()
                    if (result == true) return true
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error finding message button by type", e)
        }
        
        return null
    }
    
    private fun findChatNodes(node: AccessibilityNodeInfo, chatName: String): List<AccessibilityNodeInfo> {
        val results = mutableListOf<AccessibilityNodeInfo>()
        val normalizedChatName = normalizeChatName(chatName)

        Log.d(TAG, "Searching for chat: '$chatName' (normalized: '$normalizedChatName')")

        // Search by text - exact match first
        val nodesByText = node.findAccessibilityNodeInfosByText(chatName)
        if (nodesByText != null && nodesByText.isNotEmpty()) {
            Log.d(TAG, "Found ${nodesByText.size} nodes with text matching '$chatName'")
            // Filter to ensure we're getting exact or very close matches
            for (node in nodesByText) {
                val nodeText = node.text?.toString()?.lowercase()?.trim()
                val nodeDesc = node.contentDescription?.toString()?.lowercase()?.trim()

                // Skip EditText nodes - these are input fields, not chat items
                if (node.className == "android.widget.EditText") {
                    Log.d(TAG, "Skipping EditText node: text='${node.text}', desc='${node.contentDescription}'")
                    node.recycle()
                    continue
                }

                // Skip nodes not from WhatsApp (e.g., bubble overlay from our app)
                val nodePackage = node.packageName?.toString() ?: ""
                if (nodePackage.isNotEmpty() && !nodePackage.contains("whatsapp")) {
                    Log.d(TAG, "Skipping non-WhatsApp node: package='$nodePackage', text='${node.text}'")
                    node.recycle()
                    continue
                }

                // Normalize the node text and description for comparison
                val cleanedNodeText = nodeText?.let { normalizeChatName(it) }
                val cleanedNodeDesc = nodeDesc?.let { normalizeChatName(it) }
                val cleanedChatName = normalizedChatName

                // Handle truncated names with ellipsis (…)
                val isEllipsisMatchText = cleanedNodeText?.let { text ->
                    if (text.contains("…")) {
                        val prefix = text.substringBefore("…")
                        cleanedChatName.startsWith(prefix) && prefix.length >= 5
                    } else false
                } ?: false

                val isEllipsisMatchDesc = cleanedNodeDesc?.let { desc ->
                    if (desc.contains("…")) {
                        val prefix = desc.substringBefore("…")
                        cleanedChatName.startsWith(prefix) && prefix.length >= 5
                    } else false
                } ?: false

                // Check if this is actually a match for the chat name
                if ((cleanedNodeText != null && (cleanedNodeText == cleanedChatName || cleanedNodeText.startsWith(cleanedChatName))) ||
                    (cleanedNodeDesc != null && (cleanedNodeDesc == cleanedChatName || cleanedNodeDesc.startsWith(cleanedChatName))) ||
                    isEllipsisMatchText || isEllipsisMatchDesc) {
                    Log.d(TAG, "Confirmed match: text='${node.text}', desc='${node.contentDescription}'")
                    results.add(node)
                } else {
                    // Not a real match, recycle it
                    Log.d(TAG, "False match filtered out: text='${node.text}', desc='${node.contentDescription}'")
                    node.recycle()
                }
            }
        }
        
        // Also search for nodes in the chat list specifically (by ViewId)
        val chatListItems = node.findAccessibilityNodeInfosByViewId("com.whatsapp:id/conversations_row_contact_name")
        if (chatListItems != null && chatListItems.isNotEmpty()) {
            Log.d(TAG, "Found ${chatListItems.size} chat list items")
            for (item in chatListItems) {
                val itemText = item.text?.toString()
                if (itemText != null) {
                    // Normalize the item text for comparison
                    val cleanedItemText = normalizeChatName(itemText)
                    val cleanedChatName = normalizedChatName

                    Log.d(TAG, "Checking chat list item: original='$itemText', cleaned='$cleanedItemText' vs '$cleanedChatName'")

                    // Handle truncated names with ellipsis (…)
                    val isEllipsisMatch = if (cleanedItemText.contains("…")) {
                        // Remove ellipsis and everything after it, then check if search term starts with this prefix
                        val prefix = cleanedItemText.substringBefore("…")
                        cleanedChatName.startsWith(prefix) && prefix.length >= 5  // At least 5 chars to avoid false matches
                    } else {
                        false
                    }

                    // Be more strict: require exact match or that the chat name starts with our search
                    if (cleanedItemText == cleanedChatName ||
                        cleanedItemText.startsWith(cleanedChatName) ||
                        cleanedItemText.contains(cleanedChatName) ||
                        isEllipsisMatch) {
                        Log.d(TAG, "Found chat list match: $itemText")
                        results.add(AccessibilityNodeInfo.obtain(item))
                    }
                }
            }
            chatListItems.forEach {
                if (!results.contains(it)) it.recycle()
            }
        }
        
        // If no results yet, do a recursive search for partial matches
        if (results.isEmpty()) {
            Log.d(TAG, "No exact matches found, searching recursively...")
            searchNodeRecursively(node, normalizedChatName, results, strictMatch = false)
        }

        // If we have multiple results, prioritize ones from "Chats" section over "Groups in common"
        if (results.size > 1) {
            val chatsResults = results.filter { resultNode ->
                isInChatsSection(resultNode)
            }

            if (chatsResults.isNotEmpty()) {
                Log.d(TAG, "Found ${chatsResults.size} results in 'Chats' section, prioritizing these over ${results.size - chatsResults.size} other results")
                // Recycle the non-chats results
                results.filterNot { chatsResults.contains(it) }.forEach { it.recycle() }
                results.clear()
                results.addAll(chatsResults)
            }
        }

        Log.d(TAG, "Total chat nodes found: ${results.size}")
        return results
    }

    /**
     * Check if a node is in the "Chats" section (not "Groups in common")
     * by checking if it appears before any "Groups in common" header
     */
    private fun isInChatsSection(node: AccessibilityNodeInfo): Boolean {
        try {
            // Get the vertical position of the node
            val nodeRect = android.graphics.Rect()
            node.getBoundsInScreen(nodeRect)

            // Get the root to search for section headers
            var current: AccessibilityNodeInfo? = node
            var root: AccessibilityNodeInfo? = null
            while (current != null) {
                val parent = current.parent
                if (parent == null) {
                    root = current
                    break
                }
                if (current != node) {
                    current.recycle()
                }
                current = parent
            }

            if (root != null) {
                // Look for "Groups in common" text
                val groupsHeaderNodes = root.findAccessibilityNodeInfosByText("Groups in common")
                if (groupsHeaderNodes != null && groupsHeaderNodes.isNotEmpty()) {
                    for (headerNode in groupsHeaderNodes) {
                        val headerRect = android.graphics.Rect()
                        headerNode.getBoundsInScreen(headerRect)

                        // If our node is below the "Groups in common" header, it's in that section
                        if (nodeRect.top > headerRect.bottom) {
                            groupsHeaderNodes.forEach { it.recycle() }
                            if (root != node) {
                                root.recycle()
                            }
                            Log.d(TAG, "Node is in 'Groups in common' section (below header)")
                            return false
                        }
                    }
                    groupsHeaderNodes.forEach { it.recycle() }
                }

                if (root != node) {
                    root.recycle()
                }
            }

            // If we didn't find a "Groups in common" header above this node, assume it's in Chats
            Log.d(TAG, "Node is in 'Chats' section (no 'Groups in common' header found above it)")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Error checking if node is in Chats section", e)
            return true // Default to true if we can't determine
        }
    }
    
    private fun searchNodeRecursively(
        node: AccessibilityNodeInfo,
        searchText: String,
        results: MutableList<AccessibilityNodeInfo>,
        depth: Int = 0,
        strictMatch: Boolean = true
    ) {
        try {
            // Skip EditText nodes - these are input fields, not chat items
            if (node.className == "android.widget.EditText") {
                return
            }

            // Skip nodes not from WhatsApp (e.g., bubble overlay from our app)
            val nodePackage = node.packageName?.toString() ?: ""
            if (nodePackage.isNotEmpty() && !nodePackage.contains("whatsapp")) {
                return
            }

            // Check current node's text
            val nodeText = node.text?.toString()
            val contentDesc = node.contentDescription?.toString()

            // Normalize the node text and description for comparison
            val cleanedNodeText = nodeText?.let { normalizeChatName(it) }
            val cleanedSearchText = searchText  // searchText is already normalized
            val cleanedContentDesc = contentDesc?.let { normalizeChatName(it) }

            // Handle truncated names with ellipsis (…)
            val isEllipsisMatchText = cleanedNodeText?.let { text ->
                if (text.contains("…")) {
                    val prefix = text.substringBefore("…")
                    cleanedSearchText.startsWith(prefix) && prefix.length >= 5
                } else false
            } ?: false

            val isEllipsisMatchDesc = cleanedContentDesc?.let { desc ->
                if (desc.contains("…")) {
                    val prefix = desc.substringBefore("…")
                    cleanedSearchText.startsWith(prefix) && prefix.length >= 5
                } else false
            } ?: false

            val matches = if (strictMatch) {
                // For strict matching, require exact match or starts with
                ((cleanedNodeText != null && (cleanedNodeText == cleanedSearchText || cleanedNodeText.startsWith(cleanedSearchText))) ||
                 (cleanedContentDesc != null && (cleanedContentDesc == cleanedSearchText || cleanedContentDesc.startsWith(cleanedSearchText))) ||
                 isEllipsisMatchText || isEllipsisMatchDesc)
            } else {
                // For non-strict, allow contains
                ((cleanedNodeText != null && cleanedNodeText.contains(cleanedSearchText)) ||
                 (cleanedContentDesc != null && cleanedContentDesc.contains(cleanedSearchText)) ||
                 isEllipsisMatchText || isEllipsisMatchDesc)
            }

            if (matches) {
                val info = "Found match at depth $depth: text='$nodeText', desc='$contentDesc', class=${node.className}, clickable=${node.isClickable}"
                Log.d(TAG, info)
                results.add(AccessibilityNodeInfo.obtain(node))
            }
            
            // Search children (limit depth to avoid excessive recursion)
            if (depth < 10) {
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i)
                    if (child != null) {
                        searchNodeRecursively(child, searchText, results, depth + 1, strictMatch)
                        child.recycle()
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error searching node recursively at depth $depth", e)
        }
    }
    
    /**
     * Find the first clickable search result in WhatsApp search results.
     * Used as a fallback when text matching fails (e.g., group chats where
     * the search query differs from the group's display name).
     */
    private fun findFirstSearchResult(rootNode: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        try {
            // Find the search input field to determine where results start
            val searchInputIds = listOf(
                "com.whatsapp:id/search_input",
                "com.whatsapp:id/search_src_text"
            )
            var searchInputBottom = 0
            for (id in searchInputIds) {
                val nodes = rootNode.findAccessibilityNodeInfosByViewId(id)
                if (nodes != null && nodes.isNotEmpty()) {
                    val rect = android.graphics.Rect()
                    nodes[0].getBoundsInScreen(rect)
                    searchInputBottom = rect.bottom
                    nodes.forEach { it.recycle() }
                    break
                }
            }

            if (searchInputBottom == 0) {
                Log.d(TAG, "findFirstSearchResult: Could not find search input field")
                return null
            }

            val screenWidth = context.resources.displayMetrics.widthPixels
            val minWidth = (screenWidth * 0.4).toInt()

            // Section headers to skip
            val sectionHeaders = setOf("chats", "messages", "groups in common", "contacts", "more")

            // Collect all clickable nodes
            val clickableNodes = mutableListOf<AccessibilityNodeInfo>()
            findClickableChildren(rootNode, clickableNodes)

            // Filter and find the topmost valid result
            var bestNode: AccessibilityNodeInfo? = null
            var bestTop = Int.MAX_VALUE

            for (node in clickableNodes) {
                // Skip nodes not from WhatsApp (e.g., bubble overlay from our app)
                val nodePackage = node.packageName?.toString() ?: ""
                if (nodePackage.isNotEmpty() && !nodePackage.contains("whatsapp")) {
                    node.recycle()
                    continue
                }

                val rect = android.graphics.Rect()
                node.getBoundsInScreen(rect)

                // Must be below the search input
                if (rect.top <= searchInputBottom) {
                    node.recycle()
                    continue
                }

                // Must span a significant portion of screen width (skip small buttons)
                if (rect.width() < minWidth) {
                    node.recycle()
                    continue
                }

                // Skip section headers
                val nodeText = getNodeTextRecursive(node).lowercase().trim()
                if (nodeText.isNotEmpty() && nodeText in sectionHeaders) {
                    node.recycle()
                    continue
                }

                // Track the topmost result
                if (rect.top < bestTop) {
                    bestNode?.recycle()
                    bestNode = node
                    bestTop = rect.top
                } else {
                    node.recycle()
                }
            }

            if (bestNode != null) {
                Log.i(TAG, "findFirstSearchResult: Found first result at y=$bestTop")
            } else {
                Log.d(TAG, "findFirstSearchResult: No valid search results found below search input")
            }

            return bestNode
        } catch (e: Exception) {
            Log.e(TAG, "Error in findFirstSearchResult", e)
            return null
        }
    }

    private fun findClickableParent(node: AccessibilityNodeInfo, skipProfilePictures: Boolean = false): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = AccessibilityNodeInfo.obtain(node)

        while (current != null) {
            if (current.isClickable) {
                // If we should skip profile pictures, check if this is a profile picture node
                if (skipProfilePictures && isProfilePictureNode(current)) {
                    Log.d(TAG, "Skipping profile picture clickable node: viewId=${current.viewIdResourceName}, desc=${current.contentDescription}")
                    val parent = current.parent
                    current.recycle()
                    current = parent
                    continue
                }
                return current
            }

            val parent = current.parent
            current.recycle()
            current = parent
        }

        return null
    }

    /**
     * Check if a node is a profile picture that we should skip clicking on.
     * Clicking on profile pictures in WhatsApp opens QuickContact popup instead of the chat.
     */
    private fun isProfilePictureNode(node: AccessibilityNodeInfo): Boolean {
        // Check resource ID for profile picture indicators
        val viewId = node.viewIdResourceName ?: ""
        if (viewId.contains("picture") || viewId.contains("photo") || viewId.contains("avatar") || viewId.contains("contact_photo") || viewId.contains("contact_selector")) {
            return true
        }

        // Check content description for profile picture indicators
        val contentDesc = node.contentDescription?.toString()?.lowercase() ?: ""
        if (contentDesc.contains("profile photo") || contentDesc.contains("profile picture") || contentDesc.contains("contact photo")) {
            return true
        }

        // Check if this is a small square node (likely a profile picture)
        // Profile pictures are typically small and square-ish
        val rect = android.graphics.Rect()
        node.getBoundsInScreen(rect)
        val width = rect.width()
        val height = rect.height()

        // Profile pictures are typically 100-200px and roughly square
        val isSmallSquare = width in 80..250 && height in 80..250 &&
                           Math.abs(width - height) < 50

        // If it's a small square ImageView, it's likely a profile picture
        if (isSmallSquare && node.className == "android.widget.ImageView") {
            Log.d(TAG, "Detected likely profile picture by size/shape: ${width}x${height}")
            return true
        }

        return false
    }
    
    private fun findEditTextNodes(node: AccessibilityNodeInfo, results: MutableList<AccessibilityNodeInfo>) {
        try {
            if (node.className == "android.widget.EditText") {
                results.add(AccessibilityNodeInfo.obtain(node))
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i)
                if (child != null) {
                    findEditTextNodes(child, results)
                    child.recycle()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error finding EditText nodes", e)
        }
    }

    private fun findClickableChildren(node: AccessibilityNodeInfo, results: MutableList<AccessibilityNodeInfo>) {
        try {
            if (node.isClickable) {
                results.add(AccessibilityNodeInfo.obtain(node))
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i)
                if (child != null) {
                    findClickableChildren(child, results)
                    child.recycle()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error finding clickable children", e)
        }
    }

    // ========== Fitbit Functions ==========

    /**
     * Enum for detecting current Fitbit screen state
     */
    private enum class FitbitScreen {
        TODAY_HOME,           // Main "Today" tab with todayLazyGrid
        FOOD_DETAIL,          // Food detail page (with or without "More options" dropdown open)
        ADD_QUICK_CALORIES,   // The Add Quick Calories entry screen
        UNKNOWN
    }

    /**
     * Detect the current Fitbit screen state from the root node
     */
    private fun detectFitbitScreen(rootNode: AccessibilityNodeInfo): FitbitScreen {
        try {
            // Check for Add Quick Calories screen (edit_calories field)
            val editCalories = rootNode.findAccessibilityNodeInfosByViewId(
                "com.fitbit.FitbitMobile:id/edit_calories"
            )
            if (editCalories != null && editCalories.isNotEmpty()) {
                editCalories.forEach { it.recycle() }
                return FitbitScreen.ADD_QUICK_CALORIES
            }
            editCalories?.forEach { it.recycle() }

            // Check for Food detail page — either the dropdown is open (has "Add Quick Calories" text)
            // or it's the base page (has "More options" button and "Food" title)
            val addQuickCalNodes = rootNode.findAccessibilityNodeInfosByText("Add Quick Calories")
            if (addQuickCalNodes != null && addQuickCalNodes.isNotEmpty()) {
                addQuickCalNodes.forEach { it.recycle() }
                return FitbitScreen.FOOD_DETAIL
            }
            addQuickCalNodes?.forEach { it.recycle() }

            val foodTitleNodes = rootNode.findAccessibilityNodeInfosByText("Food")
            if (foodTitleNodes != null && foodTitleNodes.isNotEmpty()) {
                // Make sure we're on the detail page, not just seeing "Food" on the Today screen
                // Look for "More options" content description which is on the Food detail page
                val moreOptionsNodes = findNodesByContentDescription(rootNode, "More options")
                val isDetailPage = moreOptionsNodes.isNotEmpty()
                moreOptionsNodes.forEach { it.recycle() }
                foodTitleNodes.forEach { it.recycle() }
                if (isDetailPage) {
                    return FitbitScreen.FOOD_DETAIL
                }
            }
            foodTitleNodes?.forEach { it.recycle() }

            // Check for Today home screen — look for the "Today" title text
            val currentPackage = rootNode.packageName?.toString()
            if (currentPackage == "com.fitbit.FitbitMobile") {
                val todayTitleNode = findNodeByText(rootNode, "Today")
                if (todayTitleNode != null) {
                    todayTitleNode.recycle()
                    // Make sure we're actually on the Today home screen, not a sub-detail page
                    // (e.g. the Weight detail screen also shows "Today" as a date label for a
                    // weight entry but has a "Go back" back-navigation button).
                    val goBackNodes = findNodesByContentDescription(rootNode, "Go back")
                    val isSubDetailPage = goBackNodes.isNotEmpty()
                    goBackNodes.forEach { it.recycle() }
                    if (!isSubDetailPage) {
                        return FitbitScreen.TODAY_HOME
                    }
                    // Sub-detail page — fall through to UNKNOWN so the BACK-pressing logic kicks in
                }
                // Not on Today home — fall through to UNKNOWN so the BACK-pressing logic kicks in
            }

            return FitbitScreen.UNKNOWN
        } catch (e: Exception) {
            Log.e(TAG, "Error detecting Fitbit screen", e)
            return FitbitScreen.UNKNOWN
        }
    }

    /**
     * Find nodes by content description (recursive search)
     */
    private fun findNodesByContentDescription(
        rootNode: AccessibilityNodeInfo,
        contentDesc: String,
        depth: Int = 0
    ): List<AccessibilityNodeInfo> {
        val results = mutableListOf<AccessibilityNodeInfo>()
        if (depth > 20) return results

        try {
            val nodeContentDesc = rootNode.contentDescription?.toString()
            if (nodeContentDesc != null && nodeContentDesc == contentDesc) {
                results.add(rootNode)
            }

            for (i in 0 until rootNode.childCount) {
                val child = rootNode.getChild(i) ?: continue
                results.addAll(findNodesByContentDescription(child, contentDesc, depth + 1))
                if (results.isEmpty()) {
                    child.recycle()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in findNodesByContentDescription", e)
        }
        return results
    }

    /**
     * Add quick calories to Fitbit food log.
     * Handles navigation from any Fitbit screen by pressing BACK to reach a known state.
     */
    suspend fun addFitbitQuickCalories(calories: Int): HealthDataResult {
        Log.i(TAG, "addFitbitQuickCalories called with calories=$calories")
        trackAction("addFitbitQuickCalories: $calories")

        try {
            val accessibilityService = WhizAccessibilityService.getInstance()
                ?: return HealthDataResult(
                    success = false,
                    error = accessibilityUnavailableMessage()
                )

            // Launch Fitbit app
            val launchResult = launchApp("Fitbit")
            if (!launchResult.success) {
                return HealthDataResult(
                    success = false,
                    error = "Failed to launch Fitbit: ${launchResult.error}"
                )
            }

            // Wait for Fitbit to be in foreground
            val appReady = waitForAppReady(
                accessibilityService = accessibilityService,
                packageName = "com.fitbit.FitbitMobile",
                maxWaitMs = 5000
            )
            if (!appReady) {
                return HealthDataResult(
                    success = false,
                    error = "Fitbit did not become ready in time"
                )
            }

            // Wait for a recognizable Fitbit screen to appear (handles loading/splash)
            var currentScreen = FitbitScreen.UNKNOWN
            val initialDetected = waitForCondition(maxWaitMs = currentToolDeadline()?.remainingMs() ?: 5000) {
                val rootNode = accessibilityService.getRootNodeForPackage("com.fitbit.FitbitMobile")
                if (rootNode != null) {
                    currentScreen = detectFitbitScreen(rootNode)
                    rootNode.recycle()
                    currentScreen != FitbitScreen.UNKNOWN
                } else false
            }

            // If we detected a known screen, use it; otherwise press BACK to navigate to one
            if (!initialDetected) {
                for (attempt in 0 until 5) {
                    accessibilityService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)

                    val found = waitForCondition(maxWaitMs = currentToolDeadline()?.remainingMs() ?: 2000) {
                        val rootNode = accessibilityService.getRootNodeForPackage("com.fitbit.FitbitMobile")
                        if (rootNode != null) {
                            currentScreen = detectFitbitScreen(rootNode)
                            rootNode.recycle()
                            currentScreen != FitbitScreen.UNKNOWN
                        } else false
                    }

                    Log.i(TAG, "Fitbit screen detection after BACK $attempt: $currentScreen")
                    if (found) break
                }
            } else {
                Log.i(TAG, "Fitbit screen detected on launch: $currentScreen")
            }

            // Now navigate based on current screen
            when (currentScreen) {
                FitbitScreen.ADD_QUICK_CALORIES -> {
                    // Already on the Add Quick Calories screen, go directly to entering calories
                    return enterCaloriesAndLog(accessibilityService, calories)
                }
                FitbitScreen.FOOD_DETAIL -> {
                    // On Food detail page (with or without dropdown open), tap "More options" → "Add Quick Calories"
                    return tapMoreOptionsAndLog(accessibilityService, calories)
                }
                FitbitScreen.TODAY_HOME -> {
                    // On Today home, find and tap the Food tile
                    return tapFoodTileAndLog(accessibilityService, calories)
                }
                FitbitScreen.UNKNOWN -> {
                    return HealthDataResult(
                        success = false,
                        error = "Could not navigate to a known Fitbit screen after multiple attempts"
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in addFitbitQuickCalories", e)
            return HealthDataResult(
                success = false,
                error = "Failed to add quick calories: ${e.message}"
            )
        }
    }

    /**
     * Starting from Today home screen, find and tap the Food tile then continue
     */
    /**
     * Recursively find a node by exact text match.
     * Used because findAccessibilityNodeInfosByText doesn't work with Compose nodes.
     */
    private fun findNodeByText(node: AccessibilityNodeInfo, text: String, depth: Int = 0): AccessibilityNodeInfo? {
        if (depth > 25) return null

        if (node.text?.toString() == text) {
            return node
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByText(child, text, depth + 1)
            if (found != null) return found
            child.recycle()
        }
        return null
    }

    /**
     * Collect all visible text nodes for scroll-change detection.
     */
    private fun collectVisibleTexts(node: AccessibilityNodeInfo, depth: Int = 0): Set<String> {
        val texts = mutableSetOf<String>()
        if (depth > 25) return texts

        node.text?.toString()?.let { if (it.isNotEmpty()) texts.add(it) }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            texts.addAll(collectVisibleTexts(child, depth + 1))
            child.recycle()
        }
        return texts
    }

    private suspend fun tapFoodTileAndLog(
        accessibilityService: WhizAccessibilityService,
        calories: Int
    ): HealthDataResult {
        Log.i(TAG, "tapFoodTileAndLog: Looking for Food tile on Today screen")

        val displayMetrics = context.resources.displayMetrics
        val centerX = displayMetrics.widthPixels / 2f
        val screenHeight = displayMetrics.heightPixels

        // Step 1: Scroll to top first (like delete alarm tool)
        Log.i(TAG, "Scrolling to top of Fitbit Today screen")
        for (i in 1..10) {
            accessibilityService.performScrollGesture(
                centerX, screenHeight * 0.3f, centerX, screenHeight * 0.7f, duration = 300
            )
            delay(400)

            // Check if we've reached the top by comparing content before/after another scroll
            val rootBefore = accessibilityService.getCurrentRootNode()
            val textsBefore = if (rootBefore != null) collectVisibleTexts(rootBefore) else emptySet()
            rootBefore?.recycle()

            accessibilityService.performScrollGesture(
                centerX, screenHeight * 0.3f, centerX, screenHeight * 0.7f, duration = 300
            )
            delay(400)

            val rootAfter = accessibilityService.getCurrentRootNode()
            val textsAfter = if (rootAfter != null) collectVisibleTexts(rootAfter) else emptySet()
            rootAfter?.recycle()

            if (textsBefore.isNotEmpty() && textsBefore == textsAfter) {
                Log.i(TAG, "Reached top of Today screen after $i scroll-to-top attempts")
                break
            }
        }

        // Step 2: Scroll down looking for Food tile
        var foodTileFound = false
        val maxScrollAttempts = 20

        for (scrollAttempt in 0..maxScrollAttempts) {
            val rootNode = accessibilityService.getCurrentRootNode() ?: continue

            // Use recursive search since findAccessibilityNodeInfosByText
            // doesn't work with Compose nodes
            val foodNode = findNodeByText(rootNode, "Food")
            if (foodNode != null) {
                Log.i(TAG, "Found 'Food' text node on attempt $scrollAttempt")
                val clickable = findClickableParent(foodNode)
                if (clickable != null) {
                    val clicked = clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    Log.i(TAG, "Clicked Food tile: $clicked")
                    foodNode.recycle()
                    rootNode.recycle()
                    if (clicked) {
                        foodTileFound = true
                        break
                    }
                } else {
                    Log.w(TAG, "Found 'Food' text but no clickable parent")
                    foodNode.recycle()
                }
            }

            rootNode.recycle()

            if (foodTileFound) break

            // Scroll down (same distance as delete alarm tool)
            if (scrollAttempt < maxScrollAttempts) {
                Log.d(TAG, "Food tile not found, scrolling down (attempt ${scrollAttempt + 1})")
                accessibilityService.performScrollGesture(
                    centerX, screenHeight * 0.7f, centerX, screenHeight * 0.3f, duration = 300
                )
                delay(400)
            }
        }

        if (!foodTileFound) {
            val dumpRoot = accessibilityService.getCurrentRootNode()
            if (dumpRoot != null) {
                dumpUIHierarchy(dumpRoot, "fitbit_food_tile_not_found", "Could not find Food tile on Fitbit Today screen")
                dumpRoot.recycle()
            }
            return HealthDataResult(
                success = false,
                error = "Could not find Food tile on Fitbit Today screen"
            )
        }

        // Wait for Food detail page to load
        val foodPageReady = waitForCondition(maxWaitMs = currentToolDeadline()?.remainingMs() ?: 5000) {
            val node = accessibilityService.getRootNodeForPackage("com.fitbit.FitbitMobile")
            if (node != null) {
                val screen = detectFitbitScreen(node)
                node.recycle()
                screen == FitbitScreen.FOOD_DETAIL
            } else false
        }

        if (!foodPageReady) {
            val dumpRoot = accessibilityService.getCurrentRootNode()
            if (dumpRoot != null) {
                dumpUIHierarchy(dumpRoot, "fitbit_food_detail_not_loaded", "Food detail page did not load after tapping Food tile")
                dumpRoot.recycle()
            }
            return HealthDataResult(
                success = false,
                error = "Food detail page did not load after tapping Food tile"
            )
        }

        return tapMoreOptionsAndLog(accessibilityService, calories)
    }

    /**
     * Starting from Food detail page, tap "More options" then continue
     */
    private suspend fun tapMoreOptionsAndLog(
        accessibilityService: WhizAccessibilityService,
        calories: Int
    ): HealthDataResult {
        Log.i(TAG, "tapMoreOptionsAndLog: On Food detail page")

        val rootNode = accessibilityService.getCurrentRootNode()
            ?: return HealthDataResult(success = false, error = "Could not get screen content")

        // Check if the dropdown is already open (has "Add Quick Calories" text visible)
        val existingDropdown = rootNode.findAccessibilityNodeInfosByText("Add Quick Calories")
        if (existingDropdown != null && existingDropdown.isNotEmpty()) {
            Log.i(TAG, "Dropdown already open, skipping 'More options' tap")
            existingDropdown.forEach { it.recycle() }
            rootNode.recycle()
            return tapAddQuickCaloriesAndLog(accessibilityService, calories)
        }
        existingDropdown?.forEach { it.recycle() }

        // Find and tap "More options" by content description
        val moreOptionsNodes = findNodesByContentDescription(rootNode, "More options")
        if (moreOptionsNodes.isEmpty()) {
            dumpUIHierarchy(rootNode, "fitbit_more_options_not_found", "Could not find 'More options' button on Food detail page")
            rootNode.recycle()
            return HealthDataResult(
                success = false,
                error = "Could not find 'More options' button on Food detail page"
            )
        }

        val moreOptionsNode = moreOptionsNodes.first()
        val clickable = if (moreOptionsNode.isClickable) {
            moreOptionsNode
        } else {
            findClickableParent(moreOptionsNode) ?: moreOptionsNode
        }

        val clicked = clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        Log.i(TAG, "Clicked More options: $clicked")
        moreOptionsNodes.forEach { it.recycle() }
        rootNode.recycle()

        if (!clicked) {
            val dumpRoot = accessibilityService.getCurrentRootNode()
            if (dumpRoot != null) {
                dumpUIHierarchy(dumpRoot, "fitbit_more_options_tap_failed", "Failed to tap 'More options' button")
                dumpRoot.recycle()
            }
            return HealthDataResult(
                success = false,
                error = "Failed to tap 'More options' button"
            )
        }

        // Wait for dropdown to appear (look for "Add Quick Calories" text)
        val dropdownReady = waitForCondition(maxWaitMs = currentToolDeadline()?.remainingMs() ?: 3000) {
            val node = accessibilityService.getRootNodeForPackage("com.fitbit.FitbitMobile")
            if (node != null) {
                val addQuickCalNodes = node.findAccessibilityNodeInfosByText("Add Quick Calories")
                val found = addQuickCalNodes != null && addQuickCalNodes.isNotEmpty()
                addQuickCalNodes?.forEach { it.recycle() }
                node.recycle()
                found
            } else false
        }

        if (!dropdownReady) {
            val dumpRoot = accessibilityService.getCurrentRootNode()
            if (dumpRoot != null) {
                dumpUIHierarchy(dumpRoot, "fitbit_dropdown_not_appeared", "More options dropdown did not appear")
                dumpRoot.recycle()
            }
            return HealthDataResult(
                success = false,
                error = "More options dropdown did not appear"
            )
        }

        return tapAddQuickCaloriesAndLog(accessibilityService, calories)
    }

    /**
     * From the More Options dropdown, tap "Add Quick Calories" then continue
     */
    private suspend fun tapAddQuickCaloriesAndLog(
        accessibilityService: WhizAccessibilityService,
        calories: Int
    ): HealthDataResult {
        Log.i(TAG, "tapAddQuickCaloriesAndLog: Looking for 'Add Quick Calories' option")

        val rootNode = accessibilityService.getCurrentRootNode()
            ?: return HealthDataResult(success = false, error = "Could not get screen content")

        val addQuickCalNodes = rootNode.findAccessibilityNodeInfosByText("Add Quick Calories")
        if (addQuickCalNodes == null || addQuickCalNodes.isEmpty()) {
            dumpUIHierarchy(rootNode, "fitbit_add_quick_cal_not_found", "Could not find 'Add Quick Calories' in dropdown menu")
            rootNode.recycle()
            return HealthDataResult(
                success = false,
                error = "Could not find 'Add Quick Calories' in dropdown menu"
            )
        }

        val targetNode = addQuickCalNodes.first()
        val clickable = if (targetNode.isClickable) {
            targetNode
        } else {
            findClickableParent(targetNode) ?: targetNode
        }

        val clicked = clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        Log.i(TAG, "Clicked 'Add Quick Calories': $clicked")
        addQuickCalNodes.forEach { it.recycle() }
        rootNode.recycle()

        if (!clicked) {
            val dumpRoot = accessibilityService.getCurrentRootNode()
            if (dumpRoot != null) {
                dumpUIHierarchy(dumpRoot, "fitbit_add_quick_cal_tap_failed", "Failed to tap 'Add Quick Calories'")
                dumpRoot.recycle()
            }
            return HealthDataResult(
                success = false,
                error = "Failed to tap 'Add Quick Calories'"
            )
        }

        // Wait for Add Quick Calories screen
        val screenReady = waitForCondition(maxWaitMs = currentToolDeadline()?.remainingMs() ?: 5000) {
            val node = accessibilityService.getRootNodeForPackage("com.fitbit.FitbitMobile")
            if (node != null) {
                val screen = detectFitbitScreen(node)
                node.recycle()
                screen == FitbitScreen.ADD_QUICK_CALORIES
            } else false
        }

        if (!screenReady) {
            val dumpRoot = accessibilityService.getCurrentRootNode()
            if (dumpRoot != null) {
                dumpUIHierarchy(dumpRoot, "fitbit_add_quick_cal_screen_not_loaded", "Add Quick Calories screen did not appear")
                dumpRoot.recycle()
            }
            return HealthDataResult(
                success = false,
                error = "Add Quick Calories screen did not appear"
            )
        }

        return enterCaloriesAndLog(accessibilityService, calories)
    }

    /**
     * On the Add Quick Calories screen, enter calories and tap LOG THIS
     */
    private suspend fun enterCaloriesAndLog(
        accessibilityService: WhizAccessibilityService,
        calories: Int
    ): HealthDataResult {
        Log.i(TAG, "enterCaloriesAndLog: Entering $calories calories")

        val rootNode = accessibilityService.getCurrentRootNode()
            ?: return HealthDataResult(success = false, error = "Could not get screen content")

        // Find the edit_calories field
        val editCaloriesNodes = rootNode.findAccessibilityNodeInfosByViewId(
            "com.fitbit.FitbitMobile:id/edit_calories"
        )
        if (editCaloriesNodes == null || editCaloriesNodes.isEmpty()) {
            dumpUIHierarchy(rootNode, "fitbit_calories_input_not_found", "Could not find calories input field")
            rootNode.recycle()
            return HealthDataResult(
                success = false,
                error = "Could not find calories input field"
            )
        }

        val editField = editCaloriesNodes.first()

        // Focus the field and set text
        editField.performAction(AccessibilityNodeInfo.ACTION_FOCUS)

        val arguments = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, calories.toString())
        }
        val textSet = editField.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
        Log.i(TAG, "Set calories text to $calories: $textSet")

        editCaloriesNodes.forEach { it.recycle() }
        rootNode.recycle()

        if (!textSet) {
            val dumpRoot = accessibilityService.getCurrentRootNode()
            if (dumpRoot != null) {
                dumpUIHierarchy(dumpRoot, "fitbit_calories_entry_failed", "Failed to enter calorie amount")
                dumpRoot.recycle()
            }
            return HealthDataResult(
                success = false,
                error = "Failed to enter calorie amount"
            )
        }

        // Find and tap "LOG THIS" button
        val logRootNode = accessibilityService.getCurrentRootNode()
            ?: return HealthDataResult(success = false, error = "Could not get screen content after entering calories")

        val logBtnNodes = logRootNode.findAccessibilityNodeInfosByViewId(
            "com.fitbit.FitbitMobile:id/log_this_btn"
        )

        // If resource ID doesn't work, fall back to text search
        val logButton = if (logBtnNodes != null && logBtnNodes.isNotEmpty()) {
            logBtnNodes.first()
        } else {
            logBtnNodes?.forEach { it.recycle() }
            val textNodes = logRootNode.findAccessibilityNodeInfosByText("LOG THIS")
            textNodes?.firstOrNull()
        }

        if (logButton == null) {
            dumpUIHierarchy(logRootNode, "fitbit_log_button_not_found", "Could not find 'LOG THIS' button")
            logRootNode.recycle()
            return HealthDataResult(
                success = false,
                error = "Could not find 'LOG THIS' button"
            )
        }

        val clickable = if (logButton.isClickable) {
            logButton
        } else {
            findClickableParent(logButton) ?: logButton
        }

        val logClicked = clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        Log.i(TAG, "Clicked 'LOG THIS': $logClicked")
        logButton.recycle()
        logRootNode.recycle()

        if (!logClicked) {
            val dumpRoot = accessibilityService.getCurrentRootNode()
            if (dumpRoot != null) {
                dumpUIHierarchy(dumpRoot, "fitbit_log_button_tap_failed", "Failed to tap 'LOG THIS' button")
                dumpRoot.recycle()
            }
            return HealthDataResult(
                success = false,
                error = "Failed to tap 'LOG THIS' button"
            )
        }

        // Wait for the Add Quick Calories screen to go away (log saved)
        waitForCondition(maxWaitMs = currentToolDeadline()?.remainingMs() ?: 5000) {
            val node = accessibilityService.getRootNodeForPackage("com.fitbit.FitbitMobile")
            if (node != null) {
                val screen = detectFitbitScreen(node)
                node.recycle()
                screen != FitbitScreen.ADD_QUICK_CALORIES
            } else false
        }

        // Press BACK to return to Fitbit home, waiting for screen change after each press
        for (i in 0 until 2) {
            accessibilityService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            waitForCondition(maxWaitMs = currentToolDeadline()?.remainingMs() ?: 2000) {
                val node = accessibilityService.getRootNodeForPackage("com.fitbit.FitbitMobile")
                if (node != null) {
                    val screen = detectFitbitScreen(node)
                    node.recycle()
                    screen == FitbitScreen.TODAY_HOME
                } else false
            }
        }

        clearRecentActions()
        Log.i(TAG, "Successfully logged $calories quick calories to Fitbit")

        return HealthDataResult(
            success = true,
            action = "add_quick_calories",
            dataType = "calories",
            value = calories.toDouble(),
            source = "fitbit_ui",
        )
    }

    /**
     * Scroll a node down by finding a scrollable container
     */
    private fun scrollNodeDown(node: AccessibilityNodeInfo, depth: Int = 0): Boolean {
        if (depth > 20) return false

        if (node.isScrollable) {
            return node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (scrollNodeDown(child, depth + 1)) {
                child.recycle()
                return true
            }
            child.recycle()
        }
        return false
    }

    /**
     * Perform a swipe gesture using accessibility service (API 24+)
     */
    private fun performSwipeGesture(
        accessibilityService: WhizAccessibilityService,
        direction: String
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false

        try {
            val displayMetrics = context.resources.displayMetrics
            val screenWidth = displayMetrics.widthPixels
            val screenHeight = displayMetrics.heightPixels

            val centerX = screenWidth / 2f
            val startY: Float
            val endY: Float

            when (direction) {
                "up" -> {
                    startY = screenHeight * 0.7f
                    endY = screenHeight * 0.3f
                }
                "down" -> {
                    startY = screenHeight * 0.3f
                    endY = screenHeight * 0.7f
                }
                else -> return false
            }

            val path = android.graphics.Path().apply {
                moveTo(centerX, startY)
                lineTo(centerX, endY)
            }

            val gesture = android.accessibilityservice.GestureDescription.Builder()
                .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 300))
                .build()

            accessibilityService.dispatchGesture(gesture, null, null)
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Error performing swipe gesture", e)
            return false
        }
    }

    // ========== Utility Functions ==========

    fun getInstalledApps(): List<String> {
        val packageManager = context.packageManager
        val installedApps = packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
        
        return installedApps
            .filter { packageManager.getLaunchIntentForPackage(it.packageName) != null }
            .map { packageManager.getApplicationLabel(it).toString() }
            .sorted()
    }
}
