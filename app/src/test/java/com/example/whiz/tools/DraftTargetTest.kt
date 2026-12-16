package com.example.whiz.tools

import com.example.whiz.tools.DraftTarget.ChatCheck.MATCH
import com.example.whiz.tools.DraftTarget.ChatCheck.MISMATCH
import com.example.whiz.tools.DraftTarget.ChatCheck.UNVERIFIED
import com.example.whiz.tools.DraftTarget.ERROR_WHIZ_IN_FRONT
import com.example.whiz.tools.DraftTarget.TopBarText
import com.example.whiz.tools.DraftTarget.chatMismatchError
import com.example.whiz.tools.DraftTarget.checkSameChat
import com.example.whiz.tools.DraftTarget.chooseDraftTarget
import com.example.whiz.tools.DraftTarget.chooseSendPackage
import com.example.whiz.tools.DraftTarget.pickTopBarTitle
import com.example.whiz.tools.DraftTargetDecision.DraftedApp
import com.example.whiz.tools.DraftTargetDecision.Fail
import com.example.whiz.tools.DraftTargetDecision.ForegroundApp
import com.example.whiz.tools.DraftTargetDecision.NamedApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which app a generic draft or send goes to, and whether the chat on screen is still the one the
 * draft was made in. The user often taps into Whiz between a draft and its send, so "the app in
 * front" is not a safe answer on its own.
 */
class DraftTargetTest {

    private val SELF = "com.example.whiz.debug"
    private val SIGNAL = DraftRecord("org.thoughtcrime.securesms", "Signal", "Alice")

    // ---- chooseDraftTarget ----

    @Test
    fun `an app the model names wins over the app in front`() {
        assertEquals(NamedApp("telegram"), chooseDraftTarget("telegram", null, SIGNAL, "com.whatsapp", SELF))
    }

    @Test
    fun `a redraft that names a different app moves to that app`() {
        assertEquals(NamedApp("telegram"), chooseDraftTarget("telegram", "old", SIGNAL, "com.whatsapp", SELF))
    }

    @Test
    fun `a redraft that names the drafted app still gets the same-chat check`() {
        // The tool description tells the model to pass app, so a redraft usually carries it.
        // Naming the app the draft is already in must not skip the check.
        assertEquals(DraftedApp(SIGNAL), chooseDraftTarget("signal", "old", SIGNAL, "com.whatsapp", SELF))
        assertEquals(DraftedApp(SIGNAL), chooseDraftTarget(" Signal ", "old", SIGNAL, SELF, SELF))
        assertEquals(DraftedApp(SIGNAL), chooseDraftTarget(SIGNAL.packageName, "old", SIGNAL, SELF, SELF))
    }

    @Test
    fun `naming the drafted app without previous text is a new message there`() {
        assertEquals(NamedApp("signal"), chooseDraftTarget("signal", null, SIGNAL, SELF, SELF))
    }

    @Test
    fun `no foreground app says so rather than blaming Whiz`() {
        assertEquals(Fail(DraftTarget.ERROR_NO_FOREGROUND_APP), chooseDraftTarget(null, null, null, null, SELF))
    }

    @Test
    fun `a named app is used when Whiz is in front and is trimmed`() {
        assertEquals(NamedApp("signal"), chooseDraftTarget(" signal ", null, null, SELF, SELF))
    }

    @Test
    fun `a redraft goes back to the drafted app when Whiz is in front`() {
        assertEquals(DraftedApp(SIGNAL), chooseDraftTarget(null, "old text", SIGNAL, SELF, SELF))
    }

    @Test
    fun `a redraft goes back to the drafted app even when another app is in front`() {
        assertEquals(DraftedApp(SIGNAL), chooseDraftTarget(null, "old text", SIGNAL, "com.other", SELF))
    }

    @Test
    fun `a new message ignores an old draft record and uses the app in front`() {
        assertEquals(ForegroundApp("com.other"), chooseDraftTarget(null, null, SIGNAL, "com.other", SELF))
    }

    @Test
    fun `previous text without a record uses the app in front`() {
        assertEquals(ForegroundApp("com.other"), chooseDraftTarget(null, "old text", null, "com.other", SELF))
    }

    @Test
    fun `a new message with Whiz in front fails even if an old record exists`() {
        assertEquals(Fail(ERROR_WHIZ_IN_FRONT), chooseDraftTarget(null, null, SIGNAL, SELF, SELF))
    }

    @Test
    fun `previous text without a record and Whiz in front fails`() {
        assertEquals(Fail(ERROR_WHIZ_IN_FRONT), chooseDraftTarget(null, "old text", null, SELF, SELF))
    }

    @Test
    fun `a blank app name counts as no app`() {
        assertEquals(Fail(ERROR_WHIZ_IN_FRONT), chooseDraftTarget("  ", null, null, SELF, SELF))
    }

    @Test
    fun `no foreground app at all fails`() {
        assertTrue(chooseDraftTarget(null, null, null, null, SELF) is Fail)
    }

    // ---- chooseSendPackage ----

    @Test
    fun `send goes to the drafted app when Whiz is in front`() {
        assertEquals(SIGNAL.packageName, chooseSendPackage(SIGNAL, SELF, SELF))
    }

    @Test
    fun `send goes to the drafted app when another app is in front`() {
        assertEquals(SIGNAL.packageName, chooseSendPackage(SIGNAL, "com.other", SELF))
    }

    @Test
    fun `send without a record uses the app in front`() {
        assertEquals("com.other", chooseSendPackage(null, "com.other", SELF))
    }

    @Test
    fun `send without a record never targets Whiz`() {
        assertNull(chooseSendPackage(null, SELF, SELF))
        assertNull(chooseSendPackage(null, null, SELF))
    }

    // ---- checkSameChat ----

    @Test
    fun `titles that differ only in case or spacing are the same chat`() {
        assertEquals(MATCH, checkSameChat("Alice Smith", "alice  smith "))
    }

    @Test
    fun `a different title is a mismatch`() {
        assertEquals(MISMATCH, checkSameChat("Alice", "Bob"))
    }

    @Test
    fun `a drafted title with nothing readable on screen is a mismatch`() {
        assertEquals(MISMATCH, checkSameChat("Alice", null))
    }

    @Test
    fun `no drafted title cannot be verified`() {
        assertEquals(UNVERIFIED, checkSameChat(null, "Bob"))
        assertEquals(UNVERIFIED, checkSameChat("  ", "Bob"))
    }

    // ---- pickTopBarTitle (window top 0, height 2400: the band is bottom <= 400) ----

    @Test
    fun `the topmost text in the top band is the title`() {
        val bar = listOf(
            TopBarText("online", 180, 200, 220),
            TopBarText("Alice", 120, 200, 170),
            TopBarText("Hello there", 900, 40, 960),
        )
        assertEquals("Alice", pickTopBarTitle(bar, 0, 2400))
    }

    @Test
    fun `text below the top band is not a title`() {
        assertNull(pickTopBarTitle(listOf(TopBarText("Hello there", 900, 40, 960)), 0, 2400))
    }

    @Test
    fun `blank and overlong text is not a title`() {
        assertNull(pickTopBarTitle(listOf(TopBarText("   ", 120, 200, 170)), 0, 2400))
        assertNull(pickTopBarTitle(listOf(TopBarText("x".repeat(81), 120, 200, 170)), 0, 2400))
    }

    @Test
    fun `on the same row the leftmost text is the title`() {
        val bar = listOf(TopBarText("12", 120, 900, 170), TopBarText("Alice", 120, 200, 170))
        assertEquals("Alice", pickTopBarTitle(bar, 0, 2400))
    }

    @Test
    fun `the band is measured from the window top`() {
        // Window starts at 1200 (split screen): band is bottom <= 1200 + 1200 / 6 = 1400.
        assertEquals("Alice", pickTopBarTitle(listOf(TopBarText("Alice", 1300, 200, 1350)), 1200, 1200))
        assertNull(pickTopBarTitle(listOf(TopBarText("Alice", 1300, 200, 1350)), 0, 1200))
    }

    // ---- chatMismatchError ----

    @Test
    fun `the mismatch error names both chats`() {
        assertEquals(
            "The draft was made in the chat \"Alice\" in Signal, but Signal is now showing \"Bob\". " +
                "Nothing was typed or sent. Go back to \"Alice\" and try again.",
            chatMismatchError("Signal", "Alice", "Bob"),
        )
    }

    @Test
    fun `the mismatch error says so when no chat title is showing`() {
        assertTrue(chatMismatchError("Signal", "Alice", null).contains("is not showing that chat"))
    }
}
