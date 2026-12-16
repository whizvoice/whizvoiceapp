package com.example.whiz.ui.viewmodels

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LockScreenVoicePolicyTest {

    private fun allowed(
        screenLocked: Boolean,
        wakeWordSession: Boolean = false,
        inForeground: Boolean = false,
        awaitingUnlockForTool: Boolean = false,
    ) = LockScreenVoicePolicy.voiceAllowed(screenLocked, wakeWordSession, inForeground, awaitingUnlockForTool)

    @Test
    fun `unlocked screen always allows voice`() {
        assertTrue(allowed(screenLocked = false))
    }

    @Test
    fun `locked screen with only a bubble blocks voice`() {
        // Bug 2021 follow-up: bubble over the dialer, user locks the phone, a reply arrives 3s later.
        assertFalse(allowed(screenLocked = true))
    }

    @Test
    fun `wake word session on the lock screen allows voice`() {
        assertTrue(allowed(screenLocked = true, wakeWordSession = true))
    }

    @Test
    fun `Whiz shown over the lock screen allows voice`() {
        assertTrue(allowed(screenLocked = true, inForeground = true))
    }

    @Test
    fun `tool parked until unlock allows voice`() {
        assertTrue(allowed(screenLocked = true, awaitingUnlockForTool = true))
    }
}
