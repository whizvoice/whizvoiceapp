package com.example.whiz.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Bug report 1988: a tool parked waiting for unlock, the first keyguard prompt went away, and
 * Whiz sat over the lock screen with the screen on. Nothing re-prompted (only a screen-on did),
 * so the user's "again" / "start over" went nowhere. Speaking now re-prompts, but only when the
 * prompt is not already up: re-prompting over a live prompt cancels the face attempt in progress.
 */
class UnlockRepromptGateTest {
    private var clock = 100_000L
    private val gate = UnlockRepromptGate(minIntervalMs = 2_000L, now = { clock })

    @Test
    fun `re-prompts when a tool is parked, the phone is locked and Whiz is in front`() {
        assertTrue(gate.shouldReprompt(awaitingUnlock = true, keyguardLocked = true, activityResumed = true))
    }

    @Test
    fun `does not re-prompt while the prompt is up (activity paused behind the keyguard)`() {
        assertFalse(gate.shouldReprompt(awaitingUnlock = true, keyguardLocked = true, activityResumed = false))
    }

    @Test
    fun `does not re-prompt when no tool is parked`() {
        assertFalse(gate.shouldReprompt(awaitingUnlock = false, keyguardLocked = true, activityResumed = true))
    }

    @Test
    fun `does not re-prompt once the phone is unlocked`() {
        assertFalse(gate.shouldReprompt(awaitingUnlock = true, keyguardLocked = false, activityResumed = true))
    }

    @Test
    fun `does not re-prompt right after a prompt was shown (activity has not paused yet)`() {
        gate.notePromptShown()
        clock += 1_999L
        assertFalse(gate.shouldReprompt(awaitingUnlock = true, keyguardLocked = true, activityResumed = true))
    }

    @Test
    fun `re-prompts again once the interval since the last prompt has passed`() {
        gate.notePromptShown()
        clock += 2_000L
        assertTrue(gate.shouldReprompt(awaitingUnlock = true, keyguardLocked = true, activityResumed = true))
    }
}
