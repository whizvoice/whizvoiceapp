package com.example.whiz.tools

import android.Manifest
import android.app.AlarmManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.util.Log
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import android.view.accessibility.AccessibilityNodeInfo
import com.example.whiz.accessibility.WhizAccessibilityService
import kotlinx.coroutines.delay
import com.example.whiz.services.BubbleOverlayService
import com.example.whiz.ui.viewmodels.VoiceManager
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Device Control Tools - Direct Android intents and system APIs for common device actions.
 *
 * These use direct intents/APIs (alarms, calendar, flashlight, phone, volume)
 * rather than UI automation via the accessibility service. Faster and more reliable.
 */
@Singleton
class DeviceControlTools @Inject constructor(
    @ApplicationContext private val context: Context,
    private val screenAgentTools: ScreenAgentTools
) {
    private val TAG = "DeviceControlTools"

    companion object {
        /** Partial transcription buffered before setAlarm fires an intent that steals focus. */
        @Volatile
        var bufferedPartial: String = ""

        @Volatile
        var bufferedPartialTimestamp: Long = 0L

        private const val DAY_MILLIS = 24L * 60 * 60 * 1000
    }

    // Track flashlight state since CameraManager doesn't expose it directly
    private var flashlightOn = false

    // ========== Alarm / Timer ==========

    fun setAlarm(params: JSONObject): JSONObject {
        val hour = params.getInt("hour")
        val minute = params.getInt("minute")
        val label = if (params.has("label")) params.getString("label") else null

        Log.i(TAG, "Setting alarm for $hour:${minute.toString().padStart(2, '0')}" +
                (if (label != null) " ($label)" else ""))

        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            if (label != null) {
                putExtra(AlarmClock.EXTRA_MESSAGE, label)
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        return try {
            // Buffer the current partial transcription before the Clock app steals focus.
            // Unlike deleteAlarm/setTimer/dialPhone, setAlarm doesn't start the bubble overlay
            // so the recognizer briefly dies. VoiceManager.onAppForegrounded() restores it.
            val currentPartial = VoiceManager.instance?.transcriptionState?.value ?: ""
            if (currentPartial.isNotBlank()) {
                Log.i(TAG, "Buffering partial transcription before setAlarm intent: '$currentPartial'")
                bufferedPartial = currentPartial
                bufferedPartialTimestamp = System.currentTimeMillis()
            }

            context.startActivity(intent)
            dismissResolverDialog()
            val timeStr = "${hour.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}"
            JSONObject().apply {
                put("success", true)
                put("message", "Alarm set for $timeStr" + (if (label != null) " ($label)" else ""))
                put("hour", hour)
                put("minute", minute)
                label?.let { put("label", it) }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to set alarm", e)
            JSONObject().apply {
                put("success", false)
                put("error", "Failed to set alarm: ${e.message}")
            }
        }
    }

    fun setTimer(params: JSONObject): JSONObject {
        val seconds = params.getInt("seconds")
        val label = if (params.has("label")) params.getString("label") else null

        Log.i(TAG, "Setting timer for $seconds seconds" +
                (if (label != null) " ($label)" else ""))

        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            if (label != null) {
                putExtra(AlarmClock.EXTRA_MESSAGE, label)
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        return try {
            context.startActivity(intent)
            BubbleOverlayService.pendingStartTimestamp = System.currentTimeMillis()
            BubbleOverlayService.start(context)
            dismissResolverDialog()
            val minutes = seconds / 60
            val remainingSeconds = seconds % 60
            val timeStr = if (minutes > 0) {
                "${minutes}m${if (remainingSeconds > 0) " ${remainingSeconds}s" else ""}"
            } else {
                "${seconds}s"
            }
            JSONObject().apply {
                put("success", true)
                put("message", "Timer set for $timeStr" + (if (label != null) " ($label)" else ""))
                put("seconds", seconds)
                label?.let { put("label", it) }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to set timer", e)
            JSONObject().apply {
                put("success", false)
                put("error", "Failed to set timer: ${e.message}")
            }
        }
    }

    private fun isAlarmAudioPlaying(): Boolean {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return audioManager.getActivePlaybackConfigurations().any { config ->
            config.audioAttributes.usage == AudioAttributes.USAGE_ALARM
        }
    }

    suspend fun dismissAlarm(): JSONObject {
        Log.i(TAG, "Dismissing alarm")

        // Check if alarm audio is currently playing
        if (!isAlarmAudioPlaying()) {
            Log.i(TAG, "No alarm audio detected before dismiss attempt")
            return JSONObject().apply {
                put("success", false)
                put("error", "No alarm is currently ringing")
            }
        }

        Log.i(TAG, "Alarm audio detected, firing ACTION_DISMISS_ALARM")
        val intent = Intent(AlarmClock.ACTION_DISMISS_ALARM).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        return try {
            context.startActivity(intent)

            // Poll up to ~1s to see if alarm audio stopped
            repeat(5) {
                delay(200)
                if (!isAlarmAudioPlaying()) {
                    Log.i(TAG, "Alarm audio stopped after dismiss")
                    return JSONObject().apply {
                        put("success", true)
                        put("message", "Alarm dismissed")
                    }
                }
            }

            Log.w(TAG, "Alarm audio still playing after dismiss attempt")
            JSONObject().apply {
                put("success", false)
                put("error", "Failed to dismiss alarm — it may not be from the standard Clock app")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to dismiss alarm", e)
            JSONObject().apply {
                put("success", false)
                put("error", "Failed to dismiss alarm: ${e.message}")
            }
        }
    }

    suspend fun dismissTimer(): JSONObject {
        Log.i(TAG, "Dismissing timer")

        // Check if alarm audio is currently playing (timers also use USAGE_ALARM)
        if (!isAlarmAudioPlaying()) {
            Log.i(TAG, "No timer audio detected before dismiss attempt")
            return JSONObject().apply {
                put("success", false)
                put("error", "No timer is currently ringing")
            }
        }

        Log.i(TAG, "Timer audio detected, firing ACTION_DISMISS_TIMER")
        val intent = Intent(AlarmClock.ACTION_DISMISS_TIMER).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        return try {
            context.startActivity(intent)

            // Poll up to ~1s to see if timer audio stopped
            repeat(5) {
                delay(200)
                if (!isAlarmAudioPlaying()) {
                    Log.i(TAG, "Timer audio stopped after dismiss")
                    return JSONObject().apply {
                        put("success", true)
                        put("message", "Timer dismissed")
                    }
                }
            }

            Log.w(TAG, "Timer audio still playing after dismiss attempt")
            JSONObject().apply {
                put("success", false)
                put("error", "Failed to dismiss timer — it may not be from the standard Clock app")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to dismiss timer", e)
            JSONObject().apply {
                put("success", false)
                put("error", "Failed to dismiss timer: ${e.message}")
            }
        }
    }

    suspend fun stopRinging(): JSONObject {
        Log.i(TAG, "Attempting to stop any ringing alarm/timer")

        // Check if anything is ringing
        if (!isAlarmAudioPlaying()) {
            Log.i(TAG, "No alarm/timer audio detected")
            return JSONObject().apply {
                put("success", false)
                put("error", "Nothing is currently ringing")
            }
        }

        // 1. Try standard alarm dismiss
        Log.i(TAG, "Trying ACTION_DISMISS_ALARM")
        try {
            val alarmIntent = Intent(AlarmClock.ACTION_DISMISS_ALARM).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(alarmIntent)
            repeat(5) {
                delay(200)
                if (!isAlarmAudioPlaying()) {
                    Log.i(TAG, "Ringing stopped after ACTION_DISMISS_ALARM")
                    return JSONObject().apply {
                        put("success", true)
                        put("message", "Alarm dismissed")
                        put("source", "standard_alarm")
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "ACTION_DISMISS_ALARM failed: ${e.message}")
        }

        // 2. Try standard timer dismiss
        Log.i(TAG, "Trying ACTION_DISMISS_TIMER")
        try {
            val timerIntent = Intent(AlarmClock.ACTION_DISMISS_TIMER).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(timerIntent)
            repeat(5) {
                delay(200)
                if (!isAlarmAudioPlaying()) {
                    Log.i(TAG, "Ringing stopped after ACTION_DISMISS_TIMER")
                    return JSONObject().apply {
                        put("success", true)
                        put("message", "Timer dismissed")
                        put("source", "standard_timer")
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "ACTION_DISMISS_TIMER failed: ${e.message}")
        }

        // 3. Try AMdroid if installed
        val amdroidPackage = "com.amdroidalarmclock.amdroid"
        val isAmdroidInstalled = context.packageManager.getLaunchIntentForPackage(amdroidPackage) != null
        if (isAmdroidInstalled) {
            Log.i(TAG, "AMdroid installed, trying AMdroid dismiss")
            try {
                val amdroidResult = dismissAmdroidAlarm()
                if (amdroidResult.optBoolean("success", false)) {
                    Log.i(TAG, "Ringing stopped after AMdroid dismiss")
                    return JSONObject().apply {
                        put("success", true)
                        put("message", "AMdroid alarm dismissed")
                        put("source", "amdroid")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "AMdroid dismiss failed: ${e.message}")
            }
        }

        // Nothing worked
        Log.w(TAG, "All dismiss methods failed, audio still playing")
        val tried = mutableListOf("standard alarm", "standard timer")
        if (isAmdroidInstalled) tried.add("AMdroid")
        return JSONObject().apply {
            put("success", false)
            put("error", "Failed to stop ringing — tried: ${tried.joinToString(", ")}")
        }
    }

    suspend fun deleteAlarm(params: JSONObject): JSONObject {
        val hour = params.getInt("hour")
        val minute = params.getInt("minute")
        val label = if (params.has("label") && !params.isNull("label")) params.getString("label") else null

        // Format the time string to match Clock app display (e.g. "4:30 PM")
        val amPm = if (hour < 12) "AM" else "PM"
        val displayHour = if (hour == 0) 12 else if (hour > 12) hour - 12 else hour
        val targetTimeStr = "$displayHour:${minute.toString().padStart(2, '0')} $amPm"

        Log.i(TAG, "Deleting alarm for $targetTimeStr" + (if (label != null) " ($label)" else ""))

        // Step 1: Open the alarm list (target Google Clock to avoid resolver dialog)
        val intent = Intent(AlarmClock.ACTION_SHOW_ALARMS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            setPackage("com.google.android.deskclock")
        }

        return try {
            context.startActivity(intent)
            BubbleOverlayService.pendingStartTimestamp = System.currentTimeMillis()
            BubbleOverlayService.start(context)

            // Wait for the Clock app's alarm list to appear
            val accessibilityService = WhizAccessibilityService.getInstance()
                ?: return JSONObject().apply {
                    put("success", false)
                    put("error", "Accessibility service not available")
                }

            val waitStart = System.currentTimeMillis()
            val waitTimeout = 5000L
            while (System.currentTimeMillis() - waitStart < waitTimeout) {
                val root = accessibilityService.getCurrentRootNode()
                if (root != null) {
                    val alarmList = root.findAccessibilityNodeInfosByViewId(
                        "com.google.android.deskclock:id/alarm_recycler_view"
                    )
                    val found = alarmList != null && alarmList.isNotEmpty()
                    alarmList?.forEach { it.recycle() }
                    root.recycle()
                    if (found) {
                        Log.d(TAG, "Alarm list appeared after ${System.currentTimeMillis() - waitStart}ms")
                        break
                    }
                }
                delay(200)
            }

            val displayMetrics = context.resources.displayMetrics
            val screenWidth = displayMetrics.widthPixels
            val screenHeight = displayMetrics.heightPixels
            val centerX = screenWidth / 2f

            // Scroll to top of alarm list first so we search from the beginning
            val maxScrollToTopAttempts = 10
            for (i in 1..maxScrollToTopAttempts) {
                val scrolledUp = accessibilityService.performScrollGesture(
                    centerX, screenHeight * 0.3f, centerX, screenHeight * 0.7f, duration = 300
                )
                Log.d(TAG, "Scroll-to-top attempt $i: $scrolledUp")
                delay(400)

                // Check if we've reached the top by seeing if scroll had no effect
                val rootBefore = accessibilityService.getCurrentRootNode()
                val clocksBefore = rootBefore?.findAccessibilityNodeInfosByViewId(
                    "com.google.android.deskclock:id/digital_clock"
                )?.mapNotNull { it.text?.toString() }?.toSet() ?: emptySet()
                clocksBefore.let { rootBefore?.recycle() }

                accessibilityService.performScrollGesture(
                    centerX, screenHeight * 0.3f, centerX, screenHeight * 0.7f, duration = 300
                )
                delay(400)

                val rootAfter = accessibilityService.getCurrentRootNode()
                val clocksAfter = rootAfter?.findAccessibilityNodeInfosByViewId(
                    "com.google.android.deskclock:id/digital_clock"
                )?.mapNotNull { it.text?.toString() }?.toSet() ?: emptySet()
                rootAfter?.recycle()

                if (clocksBefore.isNotEmpty() && clocksBefore == clocksAfter) {
                    Log.i(TAG, "Reached top of alarm list after $i scroll-to-top attempts")
                    break
                }
            }

            val maxScrollAttempts = 20
            var previousAlarmTimes = setOf<String>()

            for (attempt in 0..maxScrollAttempts) {
                val rootNode = accessibilityService.getCurrentRootNode()
                if (rootNode == null) {
                    Log.w(TAG, "Could not get root node on attempt $attempt")
                    delay(500)
                    continue
                }

                // Find all digital_clock nodes currently visible
                val clockNodes = rootNode.findAccessibilityNodeInfosByViewId(
                    "com.google.android.deskclock:id/digital_clock"
                )

                val currentAlarmTimes = clockNodes.mapNotNull { it.text?.toString() }.toSet()
                Log.d(TAG, "Attempt $attempt: visible alarms = $currentAlarmTimes")

                // Check each alarm card for a match
                val alarmCards = rootNode.findAccessibilityNodeInfosByViewId(
                    "com.google.android.deskclock:id/alarm_card"
                )

                for (card in alarmCards) {
                    val contentDesc = card.contentDescription?.toString() ?: continue

                    // Check if this card matches the target time
                    if (!contentDesc.contains(targetTimeStr)) continue

                    // Check if alarm is active (not disabled)
                    if (contentDesc.contains("disabled")) {
                        Log.d(TAG, "Found $targetTimeStr but it's disabled, skipping")
                        continue
                    }

                    // Optional: check label match
                    if (label != null && !contentDesc.contains(label, ignoreCase = true)) {
                        Log.d(TAG, "Found active $targetTimeStr but label doesn't match ('$label' not in '$contentDesc')")
                        continue
                    }

                    Log.i(TAG, "Found matching active alarm: $contentDesc")

                    // Click the alarm card to expand the bottom sheet
                    val cardClicked = accessibilityService.clickNode(card)
                    Log.i(TAG, "Clicked alarm card to expand: $cardClicked")
                    clockNodes.forEach { it.recycle() }
                    alarmCards.forEach { it.recycle() }
                    rootNode.recycle()

                    if (!cardClicked) {
                        return JSONObject().apply {
                            put("success", false)
                            put("error", "Found alarm for $targetTimeStr but failed to click the card to expand it")
                        }
                    }

                    // Wait for the delete button to appear in the bottom sheet
                    var deleteButton: android.view.accessibility.AccessibilityNodeInfo? = null
                    var deleteRoot: android.view.accessibility.AccessibilityNodeInfo? = null
                    val deleteWaitStart = System.currentTimeMillis()
                    val deleteWaitTimeout = 3000L
                    while (System.currentTimeMillis() - deleteWaitStart < deleteWaitTimeout) {
                        delay(300)
                        deleteRoot = accessibilityService.getCurrentRootNode() ?: continue
                        val deleteButtons = deleteRoot.findAccessibilityNodeInfosByViewId(
                            "com.google.android.deskclock:id/delete_button"
                        )
                        if (deleteButtons != null && deleteButtons.isNotEmpty()) {
                            deleteButton = deleteButtons.first()
                            // Recycle the extras but keep the first one
                            deleteButtons.drop(1).forEach { it.recycle() }
                            Log.d(TAG, "Delete button appeared after ${System.currentTimeMillis() - deleteWaitStart}ms")
                            break
                        }
                        deleteButtons?.forEach { it.recycle() }
                        deleteRoot.recycle()
                        deleteRoot = null
                    }

                    if (deleteButton == null) {
                        deleteRoot?.recycle()
                        return JSONObject().apply {
                            put("success", false)
                            put("error", "Expanded alarm card for $targetTimeStr but delete button did not appear")
                        }
                    }

                    // Click the delete button
                    val deleteClicked = accessibilityService.clickNode(deleteButton)
                    Log.i(TAG, "Clicked delete button: $deleteClicked")
                    deleteButton.recycle()
                    deleteRoot?.recycle()

                    if (!deleteClicked) {
                        return JSONObject().apply {
                            put("success", false)
                            put("error", "Found delete button for alarm $targetTimeStr but failed to click it")
                        }
                    }

                    // Verify the alarm was actually deleted by checking it's gone
                    delay(500)
                    val verifyRoot = accessibilityService.getCurrentRootNode()
                    if (verifyRoot != null) {
                        val verifyCards = verifyRoot.findAccessibilityNodeInfosByViewId(
                            "com.google.android.deskclock:id/alarm_card"
                        )
                        var stillExists = false
                        if (verifyCards != null) {
                            for (verifyCard in verifyCards) {
                                val verifyDesc = verifyCard.contentDescription?.toString() ?: continue
                                if (verifyDesc.contains(targetTimeStr)) {
                                    val labelMatches = label == null || verifyDesc.contains(label, ignoreCase = true)
                                    if (labelMatches && !verifyDesc.contains("disabled")) {
                                        stillExists = true
                                        break
                                    }
                                }
                            }
                            verifyCards.forEach { it.recycle() }
                        }
                        verifyRoot.recycle()

                        if (stillExists) {
                            Log.e(TAG, "Alarm $targetTimeStr still exists after clicking delete")
                            return JSONObject().apply {
                                put("success", false)
                                put("error", "Clicked delete but alarm $targetTimeStr still exists")
                            }
                        }
                        Log.i(TAG, "Verified: alarm $targetTimeStr has been deleted")
                    } else {
                        Log.w(TAG, "Could not get root node for verification, but delete click succeeded")
                    }

                    return JSONObject().apply {
                        put("success", true)
                        put("message", "Deleted alarm for $targetTimeStr")
                        put("alarm_time", targetTimeStr)
                        label?.let { put("label", it) }
                    }
                }

                clockNodes.forEach { it.recycle() }
                alarmCards.forEach { it.recycle() }
                rootNode.recycle()

                // Check if we've reached the end (same alarms visible as last time)
                if (currentAlarmTimes.isNotEmpty() && currentAlarmTimes == previousAlarmTimes) {
                    Log.i(TAG, "Alarm list stopped scrolling (same alarms visible), alarm not found")
                    break
                }
                previousAlarmTimes = currentAlarmTimes

                if (attempt < maxScrollAttempts) {
                    // Scroll about 5-6 alarm cards at a time
                    val startY = screenHeight * 0.80f
                    val endY = screenHeight * 0.20f
                    Log.d(TAG, "Scrolling alarm list (attempt ${attempt + 1})")
                    accessibilityService.performScrollGesture(
                        centerX, startY, centerX, endY, duration = 500
                    )
                    delay(600)
                }
            }

            JSONObject().apply {
                put("success", false)
                put("error", "Could not find active alarm for $targetTimeStr" +
                        (if (label != null) " with label '$label'" else ""))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete alarm", e)
            JSONObject().apply {
                put("success", false)
                put("error", "Failed to delete alarm: ${e.message}")
            }
        }
    }

    /**
     * Dismiss a currently ringing AMdroid alarm via accessibility service UI automation.
     *
     * Flow:
     * 1. If already on AMdroid full-screen alarm view (has rltvLytAlarmFullScreen) → click fab_off
     * 2. If AMdroid is in foreground with snackbar ("Ongoing alarm" + SHOW button) → click SHOW → wait → click fab_off
     * 3. If AMdroid not in foreground → launch AMdroid → wait for snackbar or full-screen → handle as 1 or 2
     * 4. No ringing alarm found → return error
     */
    suspend fun dismissAmdroidAlarm(): JSONObject {
        Log.i(TAG, "Dismissing AMdroid alarm")

        val accessibilityService = WhizAccessibilityService.getInstance()
            ?: return JSONObject().apply {
                put("success", false)
                put("error", "Accessibility service not available")
            }

        val AMDROID_PACKAGE = "com.amdroidalarmclock.amdroid"
        val ID_FULL_SCREEN = "$AMDROID_PACKAGE:id/rltvLytAlarmFullScreen"
        val ID_FAB_OFF = "$AMDROID_PACKAGE:id/fab_off"
        val ID_SNACKBAR_TEXT = "$AMDROID_PACKAGE:id/snackbar_text"
        val ID_SNACKBAR_ACTION = "$AMDROID_PACKAGE:id/snackbar_action"

        // --- Helper: click fab_off dismiss button ---
        suspend fun clickDismissButton(): JSONObject {
            val waitStart = System.currentTimeMillis()
            val waitTimeout = 3000L
            while (System.currentTimeMillis() - waitStart < waitTimeout) {
                val root = accessibilityService.getCurrentRootNode()
                if (root != null) {
                    val fabNodes = root.findAccessibilityNodeInfosByViewId(ID_FAB_OFF)
                    if (fabNodes != null && fabNodes.isNotEmpty()) {
                        val fabOff = fabNodes.first()
                        val clicked = accessibilityService.clickNode(fabOff)
                        Log.i(TAG, "Clicked fab_off dismiss button: $clicked")
                        fabNodes.forEach { it.recycle() }
                        root.recycle()
                        return if (clicked) {
                            JSONObject().apply {
                                put("success", true)
                                put("message", "AMdroid alarm dismissed")
                            }
                        } else {
                            JSONObject().apply {
                                put("success", false)
                                put("error", "Found AMdroid dismiss button but failed to click it")
                            }
                        }
                    }
                    fabNodes?.forEach { it.recycle() }
                    root.recycle()
                }
                delay(200)
            }
            return JSONObject().apply {
                put("success", false)
                put("error", "AMdroid dismiss button (fab_off) not found")
            }
        }

        // --- Helper: click SHOW on snackbar, then dismiss ---
        suspend fun clickShowThenDismiss(): JSONObject {
            val waitStart = System.currentTimeMillis()
            val waitTimeout = 3000L
            while (System.currentTimeMillis() - waitStart < waitTimeout) {
                val root = accessibilityService.getCurrentRootNode()
                if (root != null) {
                    val showButtons = root.findAccessibilityNodeInfosByViewId(ID_SNACKBAR_ACTION)
                    if (showButtons != null && showButtons.isNotEmpty()) {
                        val showBtn = showButtons.first()
                        val clicked = accessibilityService.clickNode(showBtn)
                        Log.i(TAG, "Clicked SHOW snackbar button: $clicked")
                        showButtons.forEach { it.recycle() }
                        root.recycle()
                        if (clicked) {
                            return clickDismissButton()
                        }
                        // Click failed, retry after a short wait
                        delay(300)
                        continue
                    }
                    showButtons?.forEach { it.recycle() }
                    root.recycle()
                }
                delay(300)
            }
            return JSONObject().apply {
                put("success", false)
                put("error", "AMdroid SHOW snackbar button not found or not clickable")
            }
        }

        return try {
            // Step 1: Check if already on full-screen alarm view
            var root = accessibilityService.getCurrentRootNode()
            if (root != null) {
                val fullScreenNodes = root.findAccessibilityNodeInfosByViewId(ID_FULL_SCREEN)
                if (fullScreenNodes != null && fullScreenNodes.isNotEmpty()) {
                    Log.i(TAG, "Already on AMdroid full-screen alarm view")
                    fullScreenNodes.forEach { it.recycle() }
                    root.recycle()
                    return clickDismissButton()
                }
                fullScreenNodes?.forEach { it.recycle() }

                // Step 2: Check if AMdroid is in foreground with snackbar
                val snackbarNodes = root.findAccessibilityNodeInfosByViewId(ID_SNACKBAR_TEXT)
                if (snackbarNodes != null && snackbarNodes.isNotEmpty()) {
                    val text = snackbarNodes.firstOrNull()?.text?.toString() ?: ""
                    Log.i(TAG, "Found AMdroid snackbar: '$text'")
                    snackbarNodes.forEach { it.recycle() }
                    root.recycle()
                    if (text.contains("Ongoing alarm", ignoreCase = true)) {
                        return clickShowThenDismiss()
                    }
                }
                snackbarNodes?.forEach { it.recycle() }
                root.recycle()
            }

            // Step 3: Launch AMdroid and wait for alarm UI
            Log.i(TAG, "Launching AMdroid to find ringing alarm")
            val launchIntent = context.packageManager.getLaunchIntentForPackage(AMDROID_PACKAGE)
            if (launchIntent == null) {
                return JSONObject().apply {
                    put("success", false)
                    put("error", "AMdroid app not installed")
                }
            }
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launchIntent)
            BubbleOverlayService.pendingStartTimestamp = System.currentTimeMillis()
            BubbleOverlayService.start(context)

            val waitStart = System.currentTimeMillis()
            val waitTimeout = 5000L
            while (System.currentTimeMillis() - waitStart < waitTimeout) {
                delay(300)
                root = accessibilityService.getCurrentRootNode() ?: continue

                // Check for full-screen alarm view first
                val fullScreenNodes = root.findAccessibilityNodeInfosByViewId(ID_FULL_SCREEN)
                if (fullScreenNodes != null && fullScreenNodes.isNotEmpty()) {
                    Log.i(TAG, "AMdroid full-screen alarm view appeared after launch")
                    fullScreenNodes.forEach { it.recycle() }
                    root.recycle()
                    return clickDismissButton()
                }
                fullScreenNodes?.forEach { it.recycle() }

                // Check for snackbar
                val snackbarNodes = root.findAccessibilityNodeInfosByViewId(ID_SNACKBAR_TEXT)
                if (snackbarNodes != null && snackbarNodes.isNotEmpty()) {
                    val text = snackbarNodes.firstOrNull()?.text?.toString() ?: ""
                    Log.i(TAG, "AMdroid snackbar appeared after launch: '$text'")
                    snackbarNodes.forEach { it.recycle() }
                    root.recycle()
                    if (text.contains("Ongoing alarm", ignoreCase = true)) {
                        return clickShowThenDismiss()
                    }
                }
                snackbarNodes?.forEach { it.recycle() }
                root.recycle()
            }

            // Step 4: No ringing alarm found
            JSONObject().apply {
                put("success", false)
                put("error", "No ringing AMdroid alarm detected")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to dismiss AMdroid alarm", e)
            JSONObject().apply {
                put("success", false)
                put("error", "Failed to dismiss AMdroid alarm: ${e.message}")
            }
        }
    }

    fun getNextAlarm(): JSONObject {
        Log.i(TAG, "Getting next alarm")

        return try {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val alarmInfo = alarmManager.nextAlarmClock

            if (alarmInfo != null) {
                val triggerTime = alarmInfo.triggerTime
                val date = Date(triggerTime)
                val timeFormat = SimpleDateFormat("hh:mm a", Locale.getDefault())
                val dateFormat = SimpleDateFormat("EEE, MMM d", Locale.getDefault())
                val fullFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.getDefault())

                JSONObject().apply {
                    put("success", true)
                    put("has_alarm", true)
                    put("time", timeFormat.format(date))
                    put("date", dateFormat.format(date))
                    put("iso_time", fullFormat.format(date))
                    put("trigger_millis", triggerTime)
                    put("message", "Next alarm: ${timeFormat.format(date)} on ${dateFormat.format(date)}")
                }
            } else {
                JSONObject().apply {
                    put("success", true)
                    put("has_alarm", false)
                    put("message", "No upcoming alarms scheduled")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get next alarm", e)
            JSONObject().apply {
                put("success", false)
                put("error", "Failed to get next alarm: ${e.message}")
            }
        }
    }

    // ========== Flashlight ==========

    fun toggleFlashlight(params: JSONObject): JSONObject {
        val turnOn = params.getBoolean("turn_on")
        Log.i(TAG, "Toggling flashlight: ${if (turnOn) "ON" else "OFF"}")

        return try {
            val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = cameraManager.cameraIdList.firstOrNull()
                ?: return JSONObject().apply {
                    put("success", false)
                    put("error", "No camera available for flashlight")
                }

            cameraManager.setTorchMode(cameraId, turnOn)
            flashlightOn = turnOn

            JSONObject().apply {
                put("success", true)
                put("flashlight_on", turnOn)
                put("message", "Flashlight turned ${if (turnOn) "on" else "off"}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to toggle flashlight", e)
            JSONObject().apply {
                put("success", false)
                put("error", "Failed to toggle flashlight: ${e.message}")
            }
        }
    }

    // ========== Calendar ==========

    /**
     * Dismiss the current calendar draft by pressing Cancel, then confirming Discard if prompted.
     * Used for redrafting when the user wants to change an already-drafted event.
     */
    suspend fun dismissCalendarDraft(): Boolean {
        Log.i(TAG, "dismissCalendarDraft called")

        val accessibilityService = WhizAccessibilityService.getInstance()
        if (accessibilityService == null) {
            Log.w(TAG, "dismissCalendarDraft: accessibility service not available")
            return false
        }

        val rootNode = accessibilityService.getCurrentRootNode()
        if (rootNode == null) {
            Log.w(TAG, "dismissCalendarDraft: no root node")
            return false
        }

        try {
            val currentPackage = rootNode.packageName?.toString() ?: ""
            if (currentPackage != "com.google.android.calendar") {
                Log.i(TAG, "dismissCalendarDraft: not in Google Calendar ($currentPackage), skipping")
                return true // Not in calendar, nothing to dismiss
            }

            // Find and click the Cancel/close button (id=close, desc="Cancel")
            val closeNodes = rootNode.findAccessibilityNodeInfosByViewId(
                "com.google.android.calendar:id/close"
            )
            val closeButton = closeNodes?.firstOrNull()
            if (closeButton == null) {
                Log.w(TAG, "dismissCalendarDraft: Cancel button not found by ID, trying by description")
                closeNodes?.forEach { it.recycle() }

                // Fallback: search by content description
                val cancelByText = rootNode.findAccessibilityNodeInfosByText("Cancel")
                val cancelButton = cancelByText?.firstOrNull { it.isClickable }
                if (cancelButton == null) {
                    Log.w(TAG, "dismissCalendarDraft: Cancel button not found at all")
                    cancelByText?.forEach { it.recycle() }
                    return false
                }
                cancelButton.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                cancelByText.forEach { it.recycle() }
            } else {
                closeButton.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                closeNodes.forEach { it.recycle() }
            }
            Log.i(TAG, "dismissCalendarDraft: Cancel button clicked")
        } finally {
            rootNode.recycle()
        }

        // Wait for potential "Discard changes?" confirmation dialog
        for (attempt in 1..8) {
            delay(300)
            val dialogRoot = accessibilityService.getCurrentRootNode() ?: continue
            try {
                // Look for "Discard" button in confirmation dialog
                val discardNodes = dialogRoot.findAccessibilityNodeInfosByText("Discard")
                val discardButton = discardNodes?.firstOrNull { it.isClickable }
                if (discardButton != null) {
                    discardButton.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    Log.i(TAG, "dismissCalendarDraft: Discard button clicked")
                    discardNodes.forEach { it.recycle() }
                    break
                }
                discardNodes?.forEach { it.recycle() }

                // Check if the event editor is already gone (no title field = dismissed without dialog)
                val titleNodes = dialogRoot.findAccessibilityNodeInfosByViewId(
                    "com.google.android.calendar:id/title"
                )
                if (titleNodes.isNullOrEmpty()) {
                    Log.i(TAG, "dismissCalendarDraft: event editor already dismissed")
                    break
                }
                titleNodes.forEach { it.recycle() }
            } finally {
                dialogRoot.recycle()
            }
        }

        // Wait for calendar editor to fully close
        delay(500)
        Log.i(TAG, "dismissCalendarDraft: completed")
        return true
    }

    /**
     * Save a calendar event directly via ContentProvider instead of tapping the Save button.
     * Event params are passed directly from the server.
     */
    fun saveCalendarEventViaContentProvider(params: JSONObject): JSONObject {
        Log.i(TAG, "saveCalendarEventViaContentProvider called with params: ${params.toString(2)}")

        return try {
            // Query for the user's primary writable calendar
            val calendarInfo = getWritableCalendarId()
            if (calendarInfo == null) {
                Log.e(TAG, "No writable calendar found")
                return JSONObject().apply {
                    put("success", false)
                    put("error", "No writable calendar found on device")
                }
            }
            val calendarId = calendarInfo.calendarId
            Log.i(TAG, "Using calendar ID: $calendarId (account=${calendarInfo.accountName}, type=${calendarInfo.accountType})")

            val title = params.getString("title")
            val beginTimeStr = params.getString("begin_time")
            val allDay = params.optBoolean("all_day", false)
            val tz = params.optString("timezone", "").ifEmpty { TimeZone.getDefault().id }

            val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.getDefault())
            val beginMillis = isoFormat.parse(beginTimeStr)?.time
                ?: return JSONObject().apply {
                    put("success", false)
                    put("error", "Invalid begin_time format. Use ISO 8601 (e.g., 2025-01-15T14:00:00)")
                }

            val endMillis = if (params.has("end_time") && !params.isNull("end_time")) {
                isoFormat.parse(params.getString("end_time"))?.time ?: (beginMillis + 3600000)
            } else {
                beginMillis + 3600000 // default 1 hour
            }

            val values = ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, calendarId)
                put(CalendarContract.Events.TITLE, title)
                put(CalendarContract.Events.DTSTART, beginMillis)
                put(CalendarContract.Events.DTEND, endMillis)
                put(CalendarContract.Events.EVENT_TIMEZONE, tz)
                put(CalendarContract.Events.ALL_DAY, if (allDay) 1 else 0)

                if (params.has("description") && !params.isNull("description")) {
                    put(CalendarContract.Events.DESCRIPTION, params.getString("description"))
                }
                if (params.has("location") && !params.isNull("location")) {
                    put(CalendarContract.Events.EVENT_LOCATION, params.getString("location"))
                }
                if (params.has("recurrence") && !params.isNull("recurrence")) {
                    put(CalendarContract.Events.RRULE, params.getString("recurrence"))
                }
                if (params.has("availability") && !params.isNull("availability")) {
                    val availInt = when (params.getString("availability").lowercase()) {
                        "busy" -> CalendarContract.Events.AVAILABILITY_BUSY
                        "free" -> CalendarContract.Events.AVAILABILITY_FREE
                        else -> CalendarContract.Events.AVAILABILITY_BUSY
                    }
                    put(CalendarContract.Events.AVAILABILITY, availInt)
                }
                if (params.has("access_level") && !params.isNull("access_level")) {
                    val levelInt = when (params.getString("access_level").lowercase()) {
                        "private" -> CalendarContract.Events.ACCESS_PRIVATE
                        "public" -> CalendarContract.Events.ACCESS_PUBLIC
                        else -> CalendarContract.Events.ACCESS_DEFAULT
                    }
                    put(CalendarContract.Events.ACCESS_LEVEL, levelInt)
                }
            }

            val eventUri = context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
            if (eventUri != null) {
                Log.i(TAG, "Calendar event inserted successfully: $eventUri")

                // Insert attendees (if provided) into the separate Attendees table.
                // Events and Attendees are separate ContentProvider tables joined by EVENT_ID.
                // Email-invite delivery depends on Google Calendar's sync adapter and is not
                // guaranteed by Android's Calendar Provider — see plan + schema description.
                val attendeesAdded = mutableListOf<String>()
                if (params.has("attendees") && !params.isNull("attendees")) {
                    val eventId = ContentUris.parseId(eventUri)
                    val emails = params.getString("attendees")
                        .split(",")
                        .map { it.trim() }
                        .filter { it.contains("@") }
                    for (email in emails) {
                        val attendeeValues = ContentValues().apply {
                            put(CalendarContract.Attendees.EVENT_ID, eventId)
                            put(CalendarContract.Attendees.ATTENDEE_EMAIL, email)
                            put(CalendarContract.Attendees.ATTENDEE_RELATIONSHIP, CalendarContract.Attendees.RELATIONSHIP_ATTENDEE)
                            put(CalendarContract.Attendees.ATTENDEE_TYPE, CalendarContract.Attendees.TYPE_REQUIRED)
                            put(CalendarContract.Attendees.ATTENDEE_STATUS, CalendarContract.Attendees.ATTENDEE_STATUS_INVITED)
                        }
                        try {
                            val attendeeUri = context.contentResolver.insert(CalendarContract.Attendees.CONTENT_URI, attendeeValues)
                            Log.i(TAG, "Attendee inserted: $email -> $attendeeUri")
                            attendeesAdded.add(email)
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to insert attendee $email for event $eventId", e)
                        }
                    }
                }

                JSONObject().apply {
                    put("success", true)
                    put("message", "Calendar event '$title' saved successfully")
                    put("event_uri", eventUri.toString())
                    put("account_name", calendarInfo.accountName)
                    put("account_type", calendarInfo.accountType)
                    if (attendeesAdded.isNotEmpty()) {
                        put("attendees_added", attendeesAdded.joinToString(","))
                    }
                }
            } else {
                Log.e(TAG, "ContentProvider insert returned null URI")
                JSONObject().apply {
                    put("success", false)
                    put("error", "Failed to insert calendar event - ContentProvider returned null")
                }
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "Calendar permission not granted", e)
            JSONObject().apply {
                put("success", false)
                put("error", "Calendar permission not granted: ${e.message}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save calendar event via ContentProvider", e)
            JSONObject().apply {
                put("success", false)
                put("error", "Failed to save calendar event: ${e.message}")
            }
        }
    }

    /** Where to point the calendar app after an edit: the row written and the occurrence affected. */
    data class CalendarShowTarget(
        val eventUri: String,
        val accountName: String,
        val accountType: String,
        val beginMillis: Long,
        val endMillis: Long,
    )

    /** [result] goes back to the model; [show] is null when nothing was written. */
    data class CalendarEditOutcome(val result: JSONObject, val show: CalendarShowTarget?)

    /** One occurrence of an event as the provider reports it, plus what an edit needs to know. */
    private data class CalendarOccurrence(
        val facts: CalendarEditPlanner.EventFacts,
        val accountName: String,
        val accountType: String,
    )

    /**
     * Find the occurrence of [eventId] that starts at [occurrenceStart], written the way
     * getCalendarEvents prints a start (local "yyyy-MM-dd'T'HH:mm", or "yyyy-MM-dd" for an
     * all-day event). Null when there is none, which means the model's view is stale or it
     * paired the wrong id with the wrong time; either way nothing should be written.
     */
    private fun findCalendarOccurrence(eventId: Long, occurrenceStart: String): CalendarOccurrence? {
        val around = parseCalendarQueryTime(occurrenceStart, endOfDayIfDateOnly = false) ?: return null
        val utcDateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }

        // A day either side: an all-day occurrence is stored at UTC midnight, off from the local day.
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, around - DAY_MILLIS)
            ContentUris.appendId(it, around + DAY_MILLIS)
        }.build()
        val projection = arrayOf(
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.CALENDAR_ACCESS_LEVEL,
            CalendarContract.Instances.ORGANIZER,
            CalendarContract.Instances.OWNER_ACCOUNT
        )
        var begin = -1L
        var end = -1L
        var allDay = false
        var accessLevel = 0
        var organizer: String? = null
        var ownerAccount: String? = null
        var found = false
        context.contentResolver.query(
            uri, projection,
            "${CalendarContract.Instances.EVENT_ID} = ?", arrayOf(eventId.toString()), null
        )?.use { cursor ->
            while (cursor.moveToNext() && !found) {
                val rowBegin = cursor.getLong(0)
                val rowAllDay = cursor.getInt(2) == 1
                val matches = if (rowAllDay) utcDateFormat.format(Date(rowBegin)) == occurrenceStart
                else rowBegin / 60_000 == around / 60_000 // starts are printed to the minute
                if (!matches) continue
                found = true
                begin = rowBegin
                end = cursor.getLong(1)
                allDay = rowAllDay
                accessLevel = cursor.getInt(3)
                organizer = cursor.getString(4)
                ownerAccount = cursor.getString(5)
            }
        }
        if (!found) return null

        // Series bookkeeping lives on the Events row, not on the expanded instance.
        val eventProjection = arrayOf(
            CalendarContract.Events.RRULE,
            CalendarContract.Events.ORIGINAL_ID,
            CalendarContract.Events.ORIGINAL_INSTANCE_TIME,
            CalendarContract.Events.ACCOUNT_NAME,
            CalendarContract.Events.ACCOUNT_TYPE,
            CalendarContract.Events._SYNC_ID,
            CalendarContract.Events.RDATE,
            CalendarContract.Events.EXDATE,
            CalendarContract.Events.EXRULE
        )
        return context.contentResolver.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId),
            eventProjection, null, null, null
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return null
            val originalId = if (cursor.isNull(1)) null else cursor.getLong(1)
            val seriesId = originalId ?: eventId
            val hasExceptionRows = context.contentResolver.query(
                CalendarContract.Events.CONTENT_URI, arrayOf(CalendarContract.Events._ID),
                "${CalendarContract.Events.ORIGINAL_ID} = ?", arrayOf(seriesId.toString()), null
            )?.use { it.count > 0 } ?: false
            // Occurrences can also be removed or added on the series row itself, as lists of
            // start instants (EXDATE / RDATE) or an exclusion rule. Those instants would not
            // follow a shifted start: removed occurrences would come back at the new time.
            // (When this row is an exception, hasExceptionRows is already true.)
            val hasDateLists = originalId == null &&
                (6..8).any { !cursor.getString(it).isNullOrBlank() }
            val seriesHasExceptions = hasExceptionRows || hasDateLists
            CalendarOccurrence(
                facts = CalendarEditPlanner.EventFacts(
                    eventId = eventId,
                    // A series row: it repeats by rule, or only through a list of extra dates.
                    hasRrule = !cursor.getString(0).isNullOrBlank() || !cursor.getString(6).isNullOrBlank(),
                    originalId = originalId,
                    originalInstanceTime = if (cursor.isNull(2)) null else cursor.getLong(2),
                    seriesHasExceptions = seriesHasExceptions,
                    // Only consulted for a series row (hasRrule), where this row is the series.
                    seriesSynced = !cursor.getString(5).isNullOrBlank(),
                    allDay = allDay,
                    instanceBegin = begin,
                    instanceEnd = end,
                    calendarAccessLevel = accessLevel,
                    organizer = organizer,
                    ownerAccount = ownerAccount,
                ),
                accountName = cursor.getString(3) ?: "",
                accountType = cursor.getString(4) ?: "",
            )
        }
    }

    private fun parseAttendeeEmails(params: JSONObject, key: String): List<String> =
        if (!params.has(key) || params.isNull(key)) emptyList()
        else params.getString(key).split(",").map { it.trim() }.filter { it.contains("@") }

    /**
     * Change an existing calendar event through the Calendar Provider. [CalendarEditPlanner]
     * decides what to write from the event's facts and the requested scope; this function looks
     * the occurrence up, carries the plan out, and reports what changed. Only the fields present
     * in [params] change. Requires READ_CALENDAR and WRITE_CALENDAR (the caller checks and prompts).
     */
    fun editCalendarEvent(params: JSONObject): CalendarEditOutcome {
        fun refuse(error: String) = CalendarEditOutcome(
            JSONObject().apply {
                put("success", false)
                put("error", error)
            },
            null
        )

        Log.i(TAG, "editCalendarEvent called with params: ${params.toString(2)}")
        return try {
            val eventId = params.optLong("event_id", -1L)
            val occurrenceStart = params.optString("occurrence_start", "").trim()
            if (eventId < 0 || occurrenceStart.isEmpty()) {
                return refuse("event_id and occurrence_start are required. Call agent_get_calendar_events first.")
            }
            val occurrence = findCalendarOccurrence(eventId, occurrenceStart)
                ?: return refuse(
                    "No event with that id starts at $occurrenceStart. Call agent_get_calendar_events " +
                        "again and use the event_id and start it returns."
                )
            val facts = occurrence.facts

            fun text(key: String): String? = if (params.has(key) && !params.isNull(key)) params.getString(key) else null
            if (text("title")?.isBlank() == true) return refuse("title cannot be empty.")
            val times = mutableMapOf<String, Long>()
            for (key in listOf("begin_time", "end_time")) {
                val value = text(key) ?: continue
                times[key] = CalendarEditPlanner.parseEditTime(
                    value, facts.allDay, TimeZone.getDefault(), isEnd = key == "end_time"
                )
                    ?: return refuse(
                        "Invalid $key. Use 2025-01-15T14:00:00 for a timed event or 2025-01-15 for an all-day event."
                    )
            }
            val changes = CalendarEditPlanner.Changes(
                title = text("title"),
                location = text("location"),
                description = text("description"),
                newBegin = times["begin_time"],
                newEnd = times["end_time"],
                addAttendees = parseAttendeeEmails(params, "add_attendees"),
                removeAttendees = parseAttendeeEmails(params, "remove_attendees"),
            )
            val changed = JSONArray().apply {
                if (changes.title != null) put("title")
                if (changes.location != null) put("location")
                if (changes.description != null) put("description")
                if (changes.newBegin != null) put("begin_time")
                if (changes.newEnd != null) put("end_time")
                if (changes.addAttendees.isNotEmpty()) put("attendees")
                if (changes.removeAttendees.isNotEmpty()) put("remove_attendees")
            }
            if (changed.length() == 0) return refuse("Nothing to change: pass at least one field to edit.")

            val scope = text("scope")
            val plan = CalendarEditPlanner.plan(facts, scope, changes, TimeZone.getDefault())
            Log.i(TAG, "Calendar edit plan for event $eventId (scope=$scope): $plan")

            val resolver = context.contentResolver
            val textValues = ContentValues().apply {
                changes.title?.let { put(CalendarContract.Events.TITLE, it) }
                changes.location?.let { put(CalendarContract.Events.EVENT_LOCATION, it) }
                changes.description?.let { put(CalendarContract.Events.DESCRIPTION, it) }
            }
            val length = facts.instanceEnd - facts.instanceBegin

            // The row that was written, the scope to report, and the affected occurrence's new times.
            // For a whole-series change: the individually edited occurrences that still follow
            // the series (guest changes reach these), and how many occurrences kept something of
            // their own instead of taking the series' new value.
            val editedOccurrenceIds = mutableListOf<Long>()
            var occurrencesKeptCustom = 0
            val writtenId: Long
            val reportedScope: String
            val newBegin: Long
            val newEnd: Long
            when (plan) {
                is CalendarEditPlanner.Plan.Refuse -> return refuse(plan.error)

                is CalendarEditPlanner.Plan.UpdateEvent -> {
                    val values = ContentValues(textValues).apply {
                        if (plan.begin != null && plan.end != null) {
                            put(CalendarContract.Events.DTSTART, plan.begin)
                            put(CalendarContract.Events.DTEND, plan.end)
                        }
                    }
                    if (values.size() > 0) {
                        val rows = resolver.update(
                            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, plan.eventId),
                            values, null, null
                        )
                        if (rows == 0) return refuse("The calendar did not accept the change to this event.")
                    }
                    writtenId = plan.eventId
                    reportedScope = if (facts.originalId != null) "occurrence" else "event"
                    newBegin = plan.begin ?: facts.instanceBegin
                    newEnd = plan.end ?: facts.instanceEnd
                }

                is CalendarEditPlanner.Plan.InsertException -> {
                    // The provider copies the series row (guests included) and applies these
                    // values on top; ORIGINAL_INSTANCE_TIME names the occurrence being replaced.
                    // It rejects DTEND here ("Exceptions can't overwrite dtend") and works the
                    // end out itself from DTSTART + DURATION.
                    val values = ContentValues(textValues).apply {
                        put(CalendarContract.Events.ORIGINAL_INSTANCE_TIME, plan.originalInstanceTime)
                        // Left unset, the provider marks a new exception "tentative".
                        put(CalendarContract.Events.STATUS, CalendarContract.Events.STATUS_CONFIRMED)
                        if (plan.begin != null && plan.end != null) {
                            put(CalendarContract.Events.DTSTART, plan.begin)
                            put(
                                CalendarContract.Events.DURATION,
                                CalendarEditPlanner.durationString(plan.end - plan.begin, facts.allDay)
                            )
                        }
                    }
                    val exceptionUri = resolver.insert(
                        ContentUris.withAppendedId(CalendarContract.Events.CONTENT_EXCEPTION_URI, plan.seriesId),
                        values
                    ) ?: return refuse("The calendar did not accept the change to this occurrence.")
                    writtenId = ContentUris.parseId(exceptionUri)
                    reportedScope = "occurrence"
                    newBegin = plan.begin ?: facts.instanceBegin
                    newEnd = plan.end ?: facts.instanceEnd
                }

                is CalendarEditPlanner.Plan.UpdateSeries -> {
                    val seriesUri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, plan.seriesId)
                    val values = ContentValues(textValues)
                    // All-day times are UTC midnights; everything else is on the phone's clock.
                    val clockZone = if (facts.allDay) TimeZone.getTimeZone("UTC") else TimeZone.getDefault()
                    // What the series said before this edit, to tell which individually edited
                    // occurrences still follow it (read before the update below overwrites it).
                    val textColumns = arrayOf(
                        CalendarContract.Events.TITLE,
                        CalendarContract.Events.EVENT_LOCATION,
                        CalendarContract.Events.DESCRIPTION
                    )
                    val oldSeriesText = resolver.query(seriesUri, textColumns, null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) textColumns.indices.map { cursor.getString(it) } else null
                    } ?: return refuse("The repeating event this occurrence belongs to was not found.")
                    if (plan.shiftMillis != 0L || plan.newDurationMillis != null) {
                        // The provider rebuilds a series' occurrences only when DTSTART is in the
                        // update, and only from the values it is handed: leave RRULE out and the
                        // series collapses to a single event. So a time change sends the whole
                        // recurrence definition back, with just the start and length altered.
                        val recurrenceColumns = arrayOf(
                            CalendarContract.Events.DTSTART,
                            CalendarContract.Events.DURATION,
                            CalendarContract.Events.RRULE,
                            CalendarContract.Events.RDATE,
                            CalendarContract.Events.EXRULE,
                            CalendarContract.Events.EXDATE,
                            CalendarContract.Events.EVENT_TIMEZONE,
                            CalendarContract.Events.ALL_DAY
                        )
                        val found = resolver.query(seriesUri, recurrenceColumns, null, null, null)?.use { cursor ->
                            if (!cursor.moveToFirst()) return@use false
                            values.put(
                                CalendarContract.Events.DTSTART,
                                CalendarEditPlanner.shiftWallClock(cursor.getLong(0), plan.shiftMillis, clockZone)
                            )
                            // A repeating event stores a duration, never an end time.
                            values.put(
                                CalendarContract.Events.DURATION,
                                plan.newDurationMillis?.let { CalendarEditPlanner.durationString(it, facts.allDay) }
                                    ?: cursor.getString(1)
                            )
                            for (index in 2..6) {
                                cursor.getString(index)?.let { values.put(recurrenceColumns[index], it) }
                            }
                            values.put(CalendarContract.Events.ALL_DAY, cursor.getInt(7))
                            true
                        } ?: false
                        if (!found) return refuse("The repeating event this occurrence belongs to was not found.")
                    }
                    if (values.size() > 0) {
                        val rows = resolver.update(seriesUri, values, null, null)
                        if (rows == 0) return refuse("The calendar did not accept the change to this series.")
                    }
                    // Occurrences that were edited on their own are separate rows, so the update
                    // above did not reach them. What each one takes depends on how it was edited:
                    //  - Renamed: it is its own thing now (an offsite, a one-off review), so it
                    //    takes nothing from the series, neither text nor guests.
                    //  - Otherwise (only moved, or given its own room or notes): it takes the
                    //    series' new value for each field it never customised, i.e. where it
                    //    still has the series' old value, and keeps any value of its own.
                    // Cancelled occurrences are left alone.
                    val somethingToPassOn = textValues.size() > 0 ||
                        changes.addAttendees.isNotEmpty() || changes.removeAttendees.isNotEmpty()
                    resolver.query(
                        CalendarContract.Events.CONTENT_URI,
                        arrayOf(CalendarContract.Events._ID) + textColumns,
                        "${CalendarContract.Events.ORIGINAL_ID} = ? AND (${CalendarContract.Events.STATUS} IS NULL " +
                            "OR ${CalendarContract.Events.STATUS} != ${CalendarContract.Events.STATUS_CANCELED})",
                        arrayOf(plan.seriesId.toString()), null
                    )?.use { cursor ->
                        while (cursor.moveToNext()) {
                            val occurrenceId = cursor.getLong(0)
                            val renamed = !CalendarEditPlanner.followsSeries(oldSeriesText[0], cursor.getString(1))
                            if (renamed) {
                                if (somethingToPassOn) occurrencesKeptCustom++
                                continue
                            }
                            editedOccurrenceIds.add(occurrenceId)
                            val follow = ContentValues()
                            var keptOwnValue = false
                            textColumns.forEachIndexed { index, column ->
                                if (!textValues.containsKey(column)) return@forEachIndexed
                                if (CalendarEditPlanner.followsSeries(oldSeriesText[index], cursor.getString(index + 1))) {
                                    follow.put(column, textValues.getAsString(column))
                                } else {
                                    keptOwnValue = true
                                }
                            }
                            if (keptOwnValue) occurrencesKeptCustom++
                            if (follow.size() > 0) {
                                resolver.update(
                                    ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, occurrenceId),
                                    follow, null, null
                                )
                            }
                        }
                    }
                    writtenId = plan.seriesId
                    reportedScope = "series"
                    newBegin = CalendarEditPlanner.shiftWallClock(facts.instanceBegin, plan.shiftMillis, clockZone)
                    newEnd = newBegin + (plan.newDurationMillis ?: length)
                }
            }

            // Guests live in their own table, keyed by event row: the row that was written, plus
            // (for a whole-series change) every occurrence that was edited on its own.
            val guestTargets = listOf(writtenId) + editedOccurrenceIds
            val attendeeMatch = "${CalendarContract.Attendees.EVENT_ID} = ? AND " +
                "${CalendarContract.Attendees.ATTENDEE_EMAIL} = ? COLLATE NOCASE"
            val attendeesAdded = mutableListOf<String>()
            for (email in changes.addAttendees) {
                for (targetId in guestTargets) {
                    val alreadyInvited = resolver.query(
                        CalendarContract.Attendees.CONTENT_URI, arrayOf(CalendarContract.Attendees._ID),
                        attendeeMatch, arrayOf(targetId.toString(), email), null
                    )?.use { it.count > 0 } ?: false
                    if (alreadyInvited) continue
                    val attendeeValues = ContentValues().apply {
                        put(CalendarContract.Attendees.EVENT_ID, targetId)
                        put(CalendarContract.Attendees.ATTENDEE_EMAIL, email)
                        put(CalendarContract.Attendees.ATTENDEE_RELATIONSHIP, CalendarContract.Attendees.RELATIONSHIP_ATTENDEE)
                        put(CalendarContract.Attendees.ATTENDEE_TYPE, CalendarContract.Attendees.TYPE_REQUIRED)
                        put(CalendarContract.Attendees.ATTENDEE_STATUS, CalendarContract.Attendees.ATTENDEE_STATUS_INVITED)
                    }
                    try {
                        resolver.insert(CalendarContract.Attendees.CONTENT_URI, attendeeValues)
                        if (email !in attendeesAdded) attendeesAdded.add(email)
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to add attendee $email to event $targetId", e)
                    }
                }
            }
            val attendeesRemoved = mutableListOf<String>()
            for (email in changes.removeAttendees) {
                for (targetId in guestTargets) {
                    val rows = resolver.delete(
                        CalendarContract.Attendees.CONTENT_URI, attendeeMatch, arrayOf(targetId.toString(), email)
                    )
                    if (rows > 0 && email !in attendeesRemoved) attendeesRemoved.add(email)
                }
            }

            // Times in the same form getCalendarEvents prints them, so the model can chain edits.
            val (startText, endText) = if (facts.allDay) {
                val utcDate = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
                utcDate.format(Date(newBegin)) to utcDate.format(Date(maxOf(newBegin, newEnd - 1)))
            } else {
                val localTime = SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US)
                localTime.format(Date(newBegin)) to localTime.format(Date(newEnd))
            }
            val message = when (reportedScope) {
                "series" -> if (occurrencesKeptCustom > 0) {
                    "Updated the repeating event. $occurrencesKeptCustom occurrence(s) that were changed " +
                        "individually kept their own value; tell the user."
                } else "Updated every occurrence of the repeating event"
                "occurrence" -> "Updated this occurrence only; the rest of the series is unchanged"
                else -> "Calendar event updated"
            }
            Log.i(TAG, "Calendar edit applied: wrote event $writtenId scope=$reportedScope changed=$changed")

            CalendarEditOutcome(
                result = JSONObject().apply {
                    put("success", true)
                    put("message", message)
                    put("event_id", writtenId)
                    put("scope", reportedScope)
                    put("changed", changed)
                    put("start", startText)
                    put("end", endText)
                    if (occurrencesKeptCustom > 0) put("occurrences_kept_custom", occurrencesKeptCustom)
                    if (attendeesAdded.isNotEmpty()) put("attendees_added", attendeesAdded.joinToString(","))
                    if (attendeesRemoved.isNotEmpty()) put("attendees_removed", attendeesRemoved.joinToString(","))
                },
                show = CalendarShowTarget(
                    eventUri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, writtenId).toString(),
                    accountName = occurrence.accountName,
                    accountType = occurrence.accountType,
                    beginMillis = newBegin,
                    endMillis = newEnd,
                )
            )
        } catch (e: SecurityException) {
            Log.e(TAG, "Calendar permission not granted", e)
            refuse("Calendar permission not granted: ${e.message}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to edit calendar event", e)
            refuse("Failed to edit calendar event: ${e.message}")
        }
    }

    data class CalendarInfo(val calendarId: Long, val accountName: String, val accountType: String)

    /**
     * Find the first writable calendar on the device.
     * Prefers the primary calendar; falls back to any writable calendar.
     * Returns calendar ID along with account name/type needed for requestSync().
     */
    private fun getWritableCalendarId(): CalendarInfo? {
        val projection = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.IS_PRIMARY,
            CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
            CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
            CalendarContract.Calendars.ACCOUNT_NAME,
            CalendarContract.Calendars.ACCOUNT_TYPE
        )
        val selection = "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ?"
        val selectionArgs = arrayOf(CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR.toString())

        var primaryInfo: CalendarInfo? = null
        var firstWritableInfo: CalendarInfo? = null

        context.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            projection, selection, selectionArgs, null
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndexOrThrow(CalendarContract.Calendars._ID)
            val primaryIdx = cursor.getColumnIndexOrThrow(CalendarContract.Calendars.IS_PRIMARY)
            val nameIdx = cursor.getColumnIndexOrThrow(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME)
            val accountNameIdx = cursor.getColumnIndexOrThrow(CalendarContract.Calendars.ACCOUNT_NAME)
            val accountTypeIdx = cursor.getColumnIndexOrThrow(CalendarContract.Calendars.ACCOUNT_TYPE)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idIdx)
                val isPrimary = cursor.getInt(primaryIdx) == 1
                val name = cursor.getString(nameIdx)
                val accountName = cursor.getString(accountNameIdx)
                val accountType = cursor.getString(accountTypeIdx)
                Log.d(TAG, "Found writable calendar: id=$id, name=$name, primary=$isPrimary, account=$accountName ($accountType)")

                val info = CalendarInfo(id, accountName, accountType)
                if (isPrimary && primaryInfo == null) {
                    primaryInfo = info
                }
                if (firstWritableInfo == null) {
                    firstWritableInfo = info
                }
            }
        }

        val selected = primaryInfo ?: firstWritableInfo
        Log.i(TAG, "Selected calendar id=${selected?.calendarId} (primaryId=${primaryInfo?.calendarId}, firstWritableId=${firstWritableInfo?.calendarId})")
        return selected
    }

    /**
     * Parse a calendar query time in the device's timezone. Accepts a full ISO local
     * timestamp, one without seconds, or a bare date. A bare date means the start of that
     * day, or the start of the next day when [endOfDayIfDateOnly] is set (so a date-only
     * end bound includes the whole day).
     */
    private fun parseCalendarQueryTime(value: String, endOfDayIfDateOnly: Boolean): Long? {
        for (pattern in listOf("yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd'T'HH:mm")) {
            try {
                SimpleDateFormat(pattern, Locale.US).parse(value)?.let { return it.time }
            } catch (e: java.text.ParseException) {
                // try the next pattern
            }
        }
        return try {
            val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(value) ?: return null
            if (!endOfDayIfDateOnly) return date.time
            java.util.Calendar.getInstance().apply {
                time = date
                add(java.util.Calendar.DAY_OF_YEAR, 1)
            }.timeInMillis
        } catch (e: java.text.ParseException) {
            null
        }
    }

    /**
     * Read calendar events in a time window from the on-device Calendar Provider.
     * Queries Instances rather than Events so recurring events are expanded into
     * occurrences. Only sees calendars that are synced to this device and visible in the
     * calendar app. Requires READ_CALENDAR (the caller checks and prompts).
     */
    fun getCalendarEvents(params: JSONObject): JSONObject {
        val startStr = params.optString("start_time", "").trim()
        val endStr = params.optString("end_time", "").trim()
        val query = params.optString("query", "").trim()
        val maxResults = params.optInt("max_results", 25).coerceIn(1, 100)

        Log.i(TAG, "Getting calendar events: start='$startStr' end='$endStr' query='$query' max=$maxResults")

        return try {
            val startMillis = if (startStr.isEmpty()) System.currentTimeMillis() else
                parseCalendarQueryTime(startStr, endOfDayIfDateOnly = false)
                    ?: return JSONObject().apply {
                        put("success", false)
                        put("error", "Invalid start_time format. Use ISO 8601 (e.g., 2025-01-15T14:00:00)")
                    }
            val endMillis = if (endStr.isEmpty()) startMillis + 7 * DAY_MILLIS else
                parseCalendarQueryTime(endStr, endOfDayIfDateOnly = true)
                    ?: return JSONObject().apply {
                        put("success", false)
                        put("error", "Invalid end_time format. Use ISO 8601 (e.g., 2025-01-15T14:00:00)")
                    }
            if (endMillis <= startMillis) {
                return JSONObject().apply {
                    put("success", false)
                    put("error", "end_time must be after start_time")
                }
            }

            val localTz = TimeZone.getDefault()
            val utc = TimeZone.getTimeZone("UTC")
            val timeFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US)
            val dayFormat = SimpleDateFormat("EEE", Locale.US)
            val localDateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            // All-day events are stored as UTC midnights, so their dates are read in UTC.
            val utcDateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = utc }
            val utcDayFormat = SimpleDateFormat("EEE", Locale.US).apply { timeZone = utc }

            // Local dates the window touches, for matching all-day events by date.
            val windowFirstDate = localDateFormat.format(Date(startMillis))
            val windowLastDate = localDateFormat.format(Date(endMillis - 1))

            // Query a day wider on each side: an all-day event's UTC-midnight bounds are
            // offset from the local day, so the exact window can miss or over-include it.
            // Every row is then filtered precisely below.
            val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
                ContentUris.appendId(it, startMillis - DAY_MILLIS)
                ContentUris.appendId(it, endMillis + DAY_MILLIS)
            }.build()
            val projection = arrayOf(
                CalendarContract.Instances.TITLE,
                CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.END,
                CalendarContract.Instances.ALL_DAY,
                CalendarContract.Instances.EVENT_LOCATION,
                CalendarContract.Instances.DESCRIPTION,
                CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
                CalendarContract.Instances.SELF_ATTENDEE_STATUS,
                CalendarContract.Instances.STATUS,
                // What an edit needs to target this occurrence and to know if it can.
                CalendarContract.Instances.EVENT_ID,
                CalendarContract.Events.RRULE,
                CalendarContract.Events.RDATE,
                CalendarContract.Events.ORIGINAL_ID,
                CalendarContract.Instances.CALENDAR_ACCESS_LEVEL,
                CalendarContract.Instances.ORGANIZER,
                CalendarContract.Instances.OWNER_ACCOUNT
            )

            val events = JSONArray()
            var matched = 0

            context.contentResolver.query(
                uri, projection,
                "${CalendarContract.Instances.VISIBLE} = 1", null,
                "${CalendarContract.Instances.BEGIN} ASC"
            )?.use { cursor ->
                val titleIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.TITLE)
                val beginIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.BEGIN)
                val endIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.END)
                val allDayIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.ALL_DAY)
                val locationIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.EVENT_LOCATION)
                val descriptionIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.DESCRIPTION)
                val calendarIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.CALENDAR_DISPLAY_NAME)
                val selfStatusIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.SELF_ATTENDEE_STATUS)
                val statusIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.STATUS)
                val eventIdIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.EVENT_ID)
                val rruleIdx = cursor.getColumnIndexOrThrow(CalendarContract.Events.RRULE)
                val rdateIdx = cursor.getColumnIndexOrThrow(CalendarContract.Events.RDATE)
                val originalIdIdx = cursor.getColumnIndexOrThrow(CalendarContract.Events.ORIGINAL_ID)
                val accessLevelIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.CALENDAR_ACCESS_LEVEL)
                val organizerIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.ORGANIZER)
                val ownerAccountIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.OWNER_ACCOUNT)

                while (cursor.moveToNext()) {
                    if (cursor.getInt(statusIdx) == CalendarContract.Events.STATUS_CANCELED) continue
                    if (cursor.getInt(selfStatusIdx) == CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED) continue

                    val begin = cursor.getLong(beginIdx)
                    val end = cursor.getLong(endIdx)
                    val allDay = cursor.getInt(allDayIdx) == 1
                    val title = cursor.getString(titleIdx)?.takeIf { it.isNotBlank() } ?: "(No title)"
                    val location = cursor.getString(locationIdx)?.takeIf { it.isNotBlank() }
                    val description = cursor.getString(descriptionIdx)?.takeIf { it.isNotBlank() }

                    // All-day: first and last (inclusive) dates the event covers.
                    val allDayFirstDate = utcDateFormat.format(Date(begin))
                    val allDayLastDate = utcDateFormat.format(Date(maxOf(begin, end - 1)))

                    val inWindow = if (allDay) {
                        allDayFirstDate <= windowLastDate && allDayLastDate >= windowFirstDate
                    } else {
                        // Overlaps the window; the first clause keeps zero-length events.
                        (begin >= startMillis && begin < endMillis) || (begin < endMillis && end > startMillis)
                    }
                    if (!inWindow) continue

                    if (query.isNotEmpty()) {
                        val haystack = listOfNotNull(title, location, description).joinToString("\n")
                        if (!haystack.contains(query, ignoreCase = true)) continue
                    }

                    matched++
                    if (events.length() >= maxResults) continue

                    events.put(JSONObject().apply {
                        put("title", title)
                        put("all_day", allDay)
                        if (allDay) {
                            put("start", allDayFirstDate)
                            put("end", allDayLastDate)
                            put("day", utcDayFormat.format(Date(begin)))
                        } else {
                            put("start", timeFormat.format(Date(begin)))
                            put("end", timeFormat.format(Date(end)))
                            put("day", dayFormat.format(Date(begin)))
                        }
                        location?.let { put("location", it) }
                        description?.let { put("description", it.take(300)) }
                        cursor.getString(calendarIdx)?.let { put("calendar", it) }
                        // event_id + start are what agent_edit_calendar_event takes. The two
                        // flags are only sent when they matter, to keep results small.
                        put("event_id", cursor.getLong(eventIdIdx))
                        val originalId = if (cursor.isNull(originalIdIdx)) null else cursor.getLong(originalIdIdx)
                        if (CalendarEditPlanner.isRecurring(
                                cursor.getString(rruleIdx), cursor.getString(rdateIdx), originalId
                            )
                        ) {
                            put("recurring", true)
                        }
                        if (!CalendarEditPlanner.isEditable(
                                cursor.getInt(accessLevelIdx),
                                cursor.getString(organizerIdx),
                                cursor.getString(ownerAccountIdx)
                            )
                        ) {
                            put("editable", false)
                        }
                    })
                }
            } ?: return JSONObject().apply {
                put("success", false)
                put("error", "Calendar provider returned no result")
            }

            Log.i(TAG, "Calendar query matched $matched events, returning ${events.length()}")
            JSONObject().apply {
                put("success", true)
                put("events", events)
                put("count", events.length())
                put("truncated", matched > events.length())
                put("window_start", timeFormat.format(Date(startMillis)))
                put("window_end", timeFormat.format(Date(endMillis)))
                put("timezone", localTz.id)
                put("message", if (matched == 0) "No calendar events found in that time range"
                    else "Found $matched calendar event(s)")
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "Calendar permission not granted", e)
            JSONObject().apply {
                put("success", false)
                put("error", "Calendar permission not granted: ${e.message}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read calendar events", e)
            JSONObject().apply {
                put("success", false)
                put("error", "Failed to read calendar events: ${e.message}")
            }
        }
    }

    fun draftCalendarEvent(params: JSONObject): JSONObject {
        val title = params.getString("title")
        val beginTimeStr = params.getString("begin_time")
        val endTimeStr = if (params.has("end_time")) params.getString("end_time") else null
        val description = if (params.has("description")) params.getString("description") else null
        val location = if (params.has("location")) params.getString("location") else null
        val allDay = if (params.has("all_day")) params.getBoolean("all_day") else false
        val attendees = if (params.has("attendees")) params.getString("attendees") else null
        val recurrence = if (params.has("recurrence")) params.getString("recurrence") else null
        val availability = if (params.has("availability")) params.getString("availability") else null
        val accessLevel = if (params.has("access_level")) params.getString("access_level") else null
        val timezone = if (params.has("timezone")) params.getString("timezone") else null

        Log.i(TAG, "Drafting calendar event: '$title' at $beginTimeStr")

        return try {
            val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.getDefault())
            val beginTime = isoFormat.parse(beginTimeStr)?.time
                ?: return JSONObject().apply {
                    put("success", false)
                    put("error", "Invalid begin_time format. Use ISO 8601 (e.g., 2025-01-15T14:00:00)")
                }

            val endTime = if (endTimeStr != null) {
                isoFormat.parse(endTimeStr)?.time ?: (beginTime + 3600000) // default 1 hour
            } else {
                beginTime + 3600000 // default 1 hour
            }

            val intent = Intent(Intent.ACTION_INSERT).apply {
                data = CalendarContract.Events.CONTENT_URI
                putExtra(CalendarContract.Events.TITLE, title)
                putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, beginTime)
                putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endTime)
                putExtra(CalendarContract.Events.ALL_DAY, allDay)
                description?.let { putExtra(CalendarContract.Events.DESCRIPTION, it) }
                location?.let { putExtra(CalendarContract.Events.EVENT_LOCATION, it) }
                attendees?.let { putExtra(Intent.EXTRA_EMAIL, it) }
                recurrence?.let { putExtra(CalendarContract.Events.RRULE, it) }
                availability?.let {
                    val availInt = when (it.lowercase()) {
                        "busy" -> CalendarContract.Events.AVAILABILITY_BUSY
                        "free" -> CalendarContract.Events.AVAILABILITY_FREE
                        else -> CalendarContract.Events.AVAILABILITY_BUSY
                    }
                    putExtra(CalendarContract.Events.AVAILABILITY, availInt)
                }
                accessLevel?.let {
                    val levelInt = when (it.lowercase()) {
                        "private" -> CalendarContract.Events.ACCESS_PRIVATE
                        "public" -> CalendarContract.Events.ACCESS_PUBLIC
                        else -> CalendarContract.Events.ACCESS_DEFAULT
                    }
                    putExtra(CalendarContract.Events.ACCESS_LEVEL, levelInt)
                }
                timezone?.let { putExtra(CalendarContract.Events.EVENT_TIMEZONE, it) }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            // Start bubble overlay before launching calendar so user can still talk to Whiz
            val hasOverlayPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Settings.canDrawOverlays(context)
            } else {
                true
            }
            if (hasOverlayPermission) {
                BubbleOverlayService.pendingStartTimestamp = System.currentTimeMillis()
            }

            context.startActivity(intent)

            if (hasOverlayPermission) {
                try {
                    BubbleOverlayService.start(context)
                    Log.i(TAG, "Bubble overlay started for calendar")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start bubble overlay for calendar", e)
                    BubbleOverlayService.pendingStartTimestamp = 0L
                }
            }

            // Dismiss the keyboard that appears when Google Calendar focuses the title field
            dismissCalendarKeyboard()

            JSONObject().apply {
                put("success", true)
                put("message", "Calendar app opened with event '$title' pre-filled.")
                put("title", title)
                put("begin_time", beginTimeStr)
                endTimeStr?.let { put("end_time", it) }
                description?.let { put("description", it) }
                location?.let { put("location", it) }
                attendees?.let { put("attendees", it) }
                recurrence?.let { put("recurrence", it) }
                availability?.let { put("availability", it) }
                accessLevel?.let { put("access_level", it) }
                timezone?.let { put("timezone", it) }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to draft calendar event", e)
            JSONObject().apply {
                put("success", false)
                put("error", "Failed to draft calendar event: ${e.message}")
            }
        }
    }

    // ========== Phone ==========

    fun dialPhoneNumber(params: JSONObject): JSONObject {
        val phoneNumber = params.getString("phone_number")
        Log.i(TAG, "Dialing phone number: $phoneNumber")

        return try {
            val intent = Intent(Intent.ACTION_DIAL).apply {
                data = Uri.parse("tel:${Uri.encode(phoneNumber)}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            // Start bubble overlay before launching dialer so user can still talk to Whiz
            val hasOverlayPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Settings.canDrawOverlays(context)
            } else {
                true
            }
            if (hasOverlayPermission) {
                BubbleOverlayService.pendingStartTimestamp = System.currentTimeMillis()
            }

            context.startActivity(intent)

            if (hasOverlayPermission) {
                try {
                    BubbleOverlayService.start(context)
                    Log.i(TAG, "Bubble overlay started for dialer")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start bubble overlay for dialer", e)
                    BubbleOverlayService.pendingStartTimestamp = 0L
                }
            }

            JSONObject().apply {
                put("success", true)
                put("message", "Phone dialer opened with number $phoneNumber. User needs to tap the call button to place the call.")
                put("phone_number", phoneNumber)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to dial phone number", e)
            JSONObject().apply {
                put("success", false)
                put("error", "Failed to dial phone number: ${e.message}")
            }
        }
    }

    // ========== Volume ==========

    fun setVolume(params: JSONObject): JSONObject {
        val volumeLevel = params.getInt("volume_level")
        val streamName = if (params.has("stream")) params.getString("stream") else "music"

        Log.i(TAG, "Setting volume: stream=$streamName, level=$volumeLevel")

        return try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

            val streamType = when (streamName) {
                "music" -> AudioManager.STREAM_MUSIC
                "ring" -> AudioManager.STREAM_RING
                "notification" -> AudioManager.STREAM_NOTIFICATION
                "alarm" -> AudioManager.STREAM_ALARM
                else -> AudioManager.STREAM_MUSIC
            }

            val maxVolume = audioManager.getStreamMaxVolume(streamType)
            val clampedLevel = volumeLevel.coerceIn(0, maxVolume)

            audioManager.setStreamVolume(streamType, clampedLevel, AudioManager.FLAG_SHOW_UI)

            val currentVolume = audioManager.getStreamVolume(streamType)

            JSONObject().apply {
                put("success", true)
                put("message", "Volume set to $currentVolume/$maxVolume for $streamName")
                put("volume_level", currentVolume)
                put("max_volume", maxVolume)
                put("stream", streamName)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to set volume", e)
            JSONObject().apply {
                put("success", false)
                put("error", "Failed to set volume: ${e.message}")
            }
        }
    }

    // ========== Contacts Lookup ==========

    fun lookupPhoneContacts(params: JSONObject): JSONObject {
        val name = params.getString("name")
        Log.i(TAG, "Looking up phone contacts for: $name")

        // Check READ_CONTACTS permission
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "READ_CONTACTS permission not granted")
            return JSONObject().apply {
                put("success", true)
                put("contacts", JSONArray())
                put("permission_denied", true)
                put("message", "Contacts permission not granted.")
            }
        }

        return try {
            val contactsList = JSONArray()
            val maxContacts = 5
            // contact_id -> (display_name, matched_on). Insertion-ordered so name
            // matches come first, then nickname matches; a contact that matches
            // both is only recorded once (as a name match).
            // lookup_key is ContactsContract's stable per-contact handle (survives
            // re-syncs, unlike _ID); the server uses it as the import candidate id.
            data class PhoneContactHit(val displayName: String?, val matchedOn: String, val lookupKey: String?)
            val contactIds = LinkedHashMap<String, PhoneContactHit>()

            // Query contacts by display name
            val contactsCursor: Cursor? = context.contentResolver.query(
                ContactsContract.Contacts.CONTENT_URI,
                arrayOf(
                    ContactsContract.Contacts._ID,
                    ContactsContract.Contacts.DISPLAY_NAME_PRIMARY,
                    ContactsContract.Contacts.LOOKUP_KEY
                ),
                "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} LIKE ?",
                arrayOf("%$name%"),
                "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} ASC"
            )

            contactsCursor?.use { cursor ->
                while (cursor.moveToNext() && contactIds.size < maxContacts) {
                    val contactId = cursor.getString(
                        cursor.getColumnIndexOrThrow(ContactsContract.Contacts._ID)
                    )
                    val displayName = cursor.getString(
                        cursor.getColumnIndexOrThrow(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
                    )
                    val lookupKey = cursor.getString(
                        cursor.getColumnIndexOrThrow(ContactsContract.Contacts.LOOKUP_KEY)
                    )
                    contactIds[contactId] = PhoneContactHit(displayName, "name", lookupKey)
                }
            }

            // Query contacts by nickname (ContactsContract.CommonDataKinds.Nickname is a
            // standard data row; DISPLAY_NAME_PRIMARY is built from the structured name
            // and never includes it, so "Jonny" wouldn't otherwise find "Jonathan Smith").
            if (contactIds.size < maxContacts) {
                val nicknameCursor: Cursor? = context.contentResolver.query(
                    ContactsContract.Data.CONTENT_URI,
                    arrayOf(
                        ContactsContract.Data.CONTACT_ID,
                        ContactsContract.Data.DISPLAY_NAME_PRIMARY,
                        ContactsContract.Data.LOOKUP_KEY,
                        ContactsContract.CommonDataKinds.Nickname.NAME
                    ),
                    "${ContactsContract.Data.MIMETYPE} = ? AND ${ContactsContract.CommonDataKinds.Nickname.NAME} LIKE ?",
                    arrayOf(ContactsContract.CommonDataKinds.Nickname.CONTENT_ITEM_TYPE, "%$name%"),
                    "${ContactsContract.Data.DISPLAY_NAME_PRIMARY} ASC"
                )
                nicknameCursor?.use { cursor ->
                    while (cursor.moveToNext() && contactIds.size < maxContacts) {
                        val contactId = cursor.getString(
                            cursor.getColumnIndexOrThrow(ContactsContract.Data.CONTACT_ID)
                        )
                        if (contactIds.containsKey(contactId)) continue
                        val displayName = cursor.getString(
                            cursor.getColumnIndexOrThrow(ContactsContract.Data.DISPLAY_NAME_PRIMARY)
                        )
                        val nickname = cursor.getString(
                            cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Nickname.NAME)
                        )
                        val lookupKey = cursor.getString(
                            cursor.getColumnIndexOrThrow(ContactsContract.Data.LOOKUP_KEY)
                        )
                        Log.i(TAG, "Nickname match for '$name': '$nickname' -> $displayName")
                        contactIds[contactId] = PhoneContactHit(displayName, "nickname", lookupKey)
                    }
                }
            }

            // For each contact, get phone numbers, emails, and addresses
            for ((contactId, hit) in contactIds) {
                val contactJson = JSONObject().apply {
                    put("display_name", hit.displayName)
                    put("matched_on", hit.matchedOn)
                    if (hit.lookupKey != null) put("lookup_key", hit.lookupKey)
                }

                // Phone numbers
                val phoneNumbers = JSONObject()
                val phoneCursor: Cursor? = context.contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(
                        ContactsContract.CommonDataKinds.Phone.NUMBER,
                        ContactsContract.CommonDataKinds.Phone.TYPE,
                        ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY
                    ),
                    "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} = ?",
                    arrayOf(contactId),
                    null
                )
                phoneCursor?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val number = cursor.getString(
                            cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
                        )
                        val type = cursor.getInt(
                            cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.TYPE)
                        )
                        val label = when (type) {
                            ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE -> "mobile"
                            ContactsContract.CommonDataKinds.Phone.TYPE_HOME -> "home"
                            ContactsContract.CommonDataKinds.Phone.TYPE_WORK -> "work"
                            else -> "other"
                        }
                        // If label already used, append a suffix
                        val finalLabel = if (phoneNumbers.has(label)) {
                            var i = 2
                            while (phoneNumbers.has("${label}_$i")) i++
                            "${label}_$i"
                        } else label
                        phoneNumbers.put(finalLabel, number)
                        // IS_SUPER_PRIMARY = the user's chosen default across all
                        // linked raw contacts (set via "Set default" in Contacts).
                        if (cursor.getInt(cursor.getColumnIndexOrThrow(
                                ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY)) != 0) {
                            contactJson.put("primary_phone", finalLabel)
                        }
                    }
                }
                if (phoneNumbers.length() > 0) {
                    contactJson.put("phone_numbers", phoneNumbers)
                }

                // Emails
                val emails = JSONObject()
                val emailCursor: Cursor? = context.contentResolver.query(
                    ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                    arrayOf(
                        ContactsContract.CommonDataKinds.Email.ADDRESS,
                        ContactsContract.CommonDataKinds.Email.TYPE,
                        ContactsContract.CommonDataKinds.Email.IS_SUPER_PRIMARY
                    ),
                    "${ContactsContract.CommonDataKinds.Email.CONTACT_ID} = ?",
                    arrayOf(contactId),
                    null
                )
                emailCursor?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val address = cursor.getString(
                            cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Email.ADDRESS)
                        )
                        val type = cursor.getInt(
                            cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Email.TYPE)
                        )
                        val label = when (type) {
                            ContactsContract.CommonDataKinds.Email.TYPE_HOME -> "personal"
                            ContactsContract.CommonDataKinds.Email.TYPE_WORK -> "work"
                            else -> "other"
                        }
                        val finalLabel = if (emails.has(label)) {
                            var i = 2
                            while (emails.has("${label}_$i")) i++
                            "${label}_$i"
                        } else label
                        emails.put(finalLabel, address)
                        if (cursor.getInt(cursor.getColumnIndexOrThrow(
                                ContactsContract.CommonDataKinds.Email.IS_SUPER_PRIMARY)) != 0) {
                            contactJson.put("primary_email", finalLabel)
                        }
                    }
                }
                if (emails.length() > 0) {
                    contactJson.put("emails", emails)
                }

                // Addresses
                val addresses = JSONObject()
                val addressCursor: Cursor? = context.contentResolver.query(
                    ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_URI,
                    arrayOf(
                        ContactsContract.CommonDataKinds.StructuredPostal.FORMATTED_ADDRESS,
                        ContactsContract.CommonDataKinds.StructuredPostal.TYPE
                    ),
                    "${ContactsContract.CommonDataKinds.StructuredPostal.CONTACT_ID} = ?",
                    arrayOf(contactId),
                    null
                )
                addressCursor?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val formattedAddress = cursor.getString(
                            cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.StructuredPostal.FORMATTED_ADDRESS)
                        )
                        val type = cursor.getInt(
                            cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.StructuredPostal.TYPE)
                        )
                        val label = when (type) {
                            ContactsContract.CommonDataKinds.StructuredPostal.TYPE_HOME -> "home"
                            ContactsContract.CommonDataKinds.StructuredPostal.TYPE_WORK -> "work"
                            else -> "other"
                        }
                        val finalLabel = if (addresses.has(label)) {
                            var i = 2
                            while (addresses.has("${label}_$i")) i++
                            "${label}_$i"
                        } else label
                        addresses.put(finalLabel, formattedAddress)
                    }
                }
                if (addresses.length() > 0) {
                    contactJson.put("addresses", addresses)
                }

                contactsList.put(contactJson)
            }

            JSONObject().apply {
                put("success", true)
                put("contacts", contactsList)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to lookup phone contacts", e)
            JSONObject().apply {
                put("success", false)
                put("error", "Failed to lookup contacts: ${e.message}")
            }
        }
    }

    // ========== Keyboard Dismissal ==========

    /**
     * Dismiss the soft keyboard after Google Calendar opens with the title field focused.
     * Clears focus from the title EditText so the keyboard goes away without navigating back.
     */
    private fun dismissCalendarKeyboard() {
        Thread {
            try {
                // Wait for the calendar to load and keyboard to appear
                Thread.sleep(1500)

                val service = WhizAccessibilityService.getInstance() ?: run {
                    Log.w(TAG, "Accessibility service not available to dismiss keyboard")
                    return@Thread
                }

                val rootNode = service.getCurrentRootNode() ?: run {
                    Log.w(TAG, "No root node available to dismiss keyboard")
                    return@Thread
                }

                try {
                    // Find the focused title field and clear its focus
                    val titleNodes = rootNode.findAccessibilityNodeInfosByViewId(
                        "com.google.android.calendar:id/title"
                    )
                    val titleNode = titleNodes?.firstOrNull()
                    if (titleNode != null) {
                        titleNode.performAction(AccessibilityNodeInfo.ACTION_CLEAR_FOCUS)
                        Log.i(TAG, "Cleared focus from calendar title field to dismiss keyboard")
                        titleNodes.forEach { it.recycle() }
                    } else {
                        titleNodes?.forEach { it.recycle() }
                        // Fallback: find any focused node and clear its focus
                        val focused = rootNode.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                        if (focused != null) {
                            focused.performAction(AccessibilityNodeInfo.ACTION_CLEAR_FOCUS)
                            Log.i(TAG, "Cleared focus from input-focused node to dismiss keyboard")
                            focused.recycle()
                        } else {
                            Log.d(TAG, "No focused node found after calendar launch")
                        }
                    }
                } finally {
                    rootNode.recycle()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error dismissing calendar keyboard", e)
            }
        }.start()
    }

    // ========== Resolver Dialog Handling ==========

    /**
     * Dismisses the Android resolver dialog by selecting the specified app
     * and tapping "Just once". Handles both dialog formats:
     * - "Complete action using" (older)
     * - "Open with <app>" / "Use a different app" (newer)
     * Fires on a background thread so it doesn't block the tool result.
     */
    fun dismissResolverDialog(appName: String = "Clock") {
        Thread {
            try {
                // Wait for the resolver dialog to appear
                Thread.sleep(1000)

                val service = WhizAccessibilityService.getInstance() ?: run {
                    Log.w(TAG, "Accessibility service not available to dismiss resolver")
                    return@Thread
                }

                val rootNode = service.getCurrentRootNode() ?: run {
                    Log.d(TAG, "No root node - resolver dialog may not have appeared")
                    return@Thread
                }

                // Check if this is actually the resolver dialog (handles both formats)
                val titleNodes = rootNode.findAccessibilityNodeInfosByViewId("android:id/title")
                val isResolver = titleNodes.any {
                    val text = it.text?.toString() ?: ""
                    text.startsWith("Complete action using") || text.startsWith("Open with")
                }
                if (!isResolver) {
                    Log.d(TAG, "No resolver dialog detected, skipping")
                    return@Thread
                }

                Log.i(TAG, "Resolver dialog detected, selecting $appName app")

                // Check if the desired app is already pre-selected in the title
                // e.g. "Complete action using Clock" or "Open with Calendar"
                val alreadySelected = titleNodes.any {
                    val text = it.text?.toString() ?: ""
                    text.contains(appName, ignoreCase = true)
                }

                if (alreadySelected) {
                    Log.i(TAG, "$appName already pre-selected in resolver title")
                } else {
                    // Find and click the app in the resolver list
                    val appNodes = rootNode.findAccessibilityNodeInfosByText(appName)
                    val appClicked = appNodes.any { node ->
                        // Click the clickable parent (the list item row)
                        var target = node
                        while (target.parent != null && !target.isClickable) {
                            target = target.parent
                        }
                        if (target.isClickable) {
                            service.clickNode(target)
                        } else {
                            false
                        }
                    }

                    if (!appClicked) {
                        Log.w(TAG, "Could not find/click $appName in resolver")
                        screenAgentTools.dumpUIHierarchy(rootNode, "resolver_app_not_found", "Could not find/click $appName in resolver dialog")
                    }
                }

                // Poll for "Just once" button to become enabled
                var clicked = false
                for (attempt in 1..10) {
                    Thread.sleep(100)
                    val updatedRoot = service.getCurrentRootNode() ?: continue
                    val justOnceNodes = updatedRoot.findAccessibilityNodeInfosByViewId("android:id/button_once")
                    val button = justOnceNodes.firstOrNull() ?: continue
                    if (button.isEnabled) {
                        service.clickNode(button)
                        Log.i(TAG, "Dismissed resolver dialog with $appName + Just once (attempt $attempt)")
                        clicked = true
                        break
                    }
                }
                if (!clicked) {
                    Log.w(TAG, "Just once button never became enabled")
                    val currentRoot = service.getCurrentRootNode()
                    if (currentRoot != null) {
                        screenAgentTools.dumpUIHierarchy(currentRoot, "resolver_just_once_failed", "Just once button never became enabled for $appName")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error dismissing resolver dialog", e)
            }
        }.start()
    }

}
