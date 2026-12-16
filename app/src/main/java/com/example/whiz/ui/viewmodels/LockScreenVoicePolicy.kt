package com.example.whiz.ui.viewmodels

/**
 * Whether Whiz may use the microphone and speak given the lock screen.
 *
 * One rule for both directions, so Whiz never talks in a state where it has stopped listening:
 * a locked (or off) screen silences it unless the user is plainly still with it.
 */
object LockScreenVoicePolicy {
    /**
     * @param screenLocked the screen is off or showing the keyguard
     * @param wakeWordSession the wake word started this session on the lock screen
     * @param inForeground Whiz itself is on screen (it can show over the keyguard)
     * @param awaitingUnlockForTool a tool is parked until the user unlocks, and Whiz is prompting for it
     */
    fun voiceAllowed(
        screenLocked: Boolean,
        wakeWordSession: Boolean,
        inForeground: Boolean,
        awaitingUnlockForTool: Boolean,
    ): Boolean = !screenLocked || wakeWordSession || inForeground || awaitingUnlockForTool
}
