package com.example.whiz.tools

import com.example.whiz.tools.ScreenAgentTools.Companion.mayContinueAsSoleAccount
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Google Messages shows a "Welcome! Continue as <name>" Google-account sheet on first run
 * (BugleExpressSignInActivity). Whiz may tap Continue only when the device offers exactly one
 * account; with several, which one to use is the user's choice and the tool fails instead.
 */
class MessagesExpressSignInTest {

    @Test
    fun `continues when the sheet offers exactly one account`() {
        assertTrue(mayContinueAsSoleAccount(listOf("one@gmail.com")))
    }

    @Test
    fun `the same account read twice is still one account`() {
        // The collapsed row and the expanded list both show the selected account.
        assertTrue(mayContinueAsSoleAccount(listOf("one@gmail.com", "one@gmail.com")))
    }

    @Test
    fun `refuses when two accounts are offered`() {
        assertFalse(mayContinueAsSoleAccount(listOf("one@gmail.com", "two@gmail.com")))
    }

    @Test
    fun `refuses when no account could be read`() {
        assertFalse(mayContinueAsSoleAccount(emptyList()))
    }
}
