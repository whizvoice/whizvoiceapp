package com.example.whiz.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A message that is nothing but a close phrase (plus maybe a thank-you) closes the app on the
 * phone without a trip to the server. Anything else must fall through to the LLM.
 */
class ClosePhraseMatcherTest {

    @Test
    fun `every close phrase matches on its own`() {
        listOf(
            "that's it", "that's all", "I'm good now",
            "go away", "close yourself", "you can close now", "quit", "shut down"
        ).forEach { assertTrue(it, ClosePhraseMatcher.isClosePhrase(it)) }
    }

    @Test
    fun `case, punctuation and apostrophe style are ignored`() {
        assertTrue(ClosePhraseMatcher.isClosePhrase("That's it."))
        assertTrue(ClosePhraseMatcher.isClosePhrase("That’s all!"))
        assertTrue(ClosePhraseMatcher.isClosePhrase("thats it"))
        assertTrue(ClosePhraseMatcher.isClosePhrase("  I am good now  "))
        assertTrue(ClosePhraseMatcher.isClosePhrase("That is all"))
    }

    @Test
    fun `a thank-you or okay around the phrase still matches`() {
        assertTrue(ClosePhraseMatcher.isClosePhrase("Thanks that's it"))
        assertTrue(ClosePhraseMatcher.isClosePhrase("Okay, thank you, that's all."))
        assertTrue(ClosePhraseMatcher.isClosePhrase("That's it, thanks!"))
        assertTrue(ClosePhraseMatcher.isClosePhrase("Alright that's it thank you"))
        assertTrue(ClosePhraseMatcher.isClosePhrase("You can close now please"))
    }

    @Test
    fun `a phrase inside a longer message does not match`() {
        assertFalse(ClosePhraseMatcher.isClosePhrase("That's it for the grocery list, now add milk"))
        assertFalse(ClosePhraseMatcher.isClosePhrase("I think that's all I ate today"))
        assertFalse(ClosePhraseMatcher.isClosePhrase("Tell him that's it"))
        assertFalse(ClosePhraseMatcher.isClosePhrase("quit the navigation"))
    }

    @Test
    fun `phrases left to the LLM do not match`() {
        listOf(
            // Could be said to a person nearby.
            "bye", "goodbye",
            // Could be an answer to a question.
            "I'm good",
            // Could mean another app, the alarm, the music, the mic or navigation.
            "close", "close the app", "stop", "exit",
            "I'm done", "we're done", "all done", "never mind"
        ).forEach { assertFalse(it, ClosePhraseMatcher.isClosePhrase(it)) }
    }

    @Test
    fun `filler alone does not match`() {
        assertFalse(ClosePhraseMatcher.isClosePhrase("thanks"))
        assertFalse(ClosePhraseMatcher.isClosePhrase("okay thank you"))
        assertFalse(ClosePhraseMatcher.isClosePhrase(""))
        assertFalse(ClosePhraseMatcher.isClosePhrase("   "))
    }
}
