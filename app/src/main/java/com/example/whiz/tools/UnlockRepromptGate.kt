package com.example.whiz.tools

import android.os.SystemClock

/**
 * Decides whether a user action (speaking) may re-show the keyguard prompt for a tool parked
 * waiting for unlock.
 *
 * Re-prompting while the prompt is already up cancels the face attempt in progress, so it is
 * only allowed when the prompt is gone. That is read from the activity's own state instead of
 * a flag fed by the dismiss callbacks (which do not always fire): showing the prompt clears
 * showWhenLocked, which pauses the activity behind the keyguard, so "resumed while locked"
 * means the prompt is no longer showing. [minIntervalMs] covers the moment between asking for
 * the prompt and the activity actually pausing.
 */
class UnlockRepromptGate(
    private val minIntervalMs: Long = 2_000L,
    private val now: () -> Long = { SystemClock.elapsedRealtime() }
) {
    @Volatile
    private var lastPromptAtMs: Long? = null

    /** Call whenever the keyguard prompt is shown, by any route. */
    fun notePromptShown() {
        lastPromptAtMs = now()
    }

    fun shouldReprompt(awaitingUnlock: Boolean, keyguardLocked: Boolean, activityResumed: Boolean): Boolean {
        if (!awaitingUnlock || !keyguardLocked || !activityResumed) return false
        val last = lastPromptAtMs ?: return true
        return now() - last >= minIntervalMs
    }
}
