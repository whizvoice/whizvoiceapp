package com.example.whiz.tools

/**
 * Decides, from the text alone, whether a user message means "close Whiz".
 *
 * A match closes the app on the phone without asking the server, so the list is deliberately
 * narrow: only phrases that can't reasonably mean anything else, and only when they are the
 * whole message apart from a thank-you. Everything else still reaches the LLM, which can call
 * agent_close_app with the conversation in view. Left out on purpose:
 *  - "bye" / "goodbye": may be said to a person nearby.
 *  - "I'm good": a common answer to a question.
 *  - "close" / "close the app" / "exit": may mean another app or Maps navigation.
 *  - "stop": may mean the alarm, the music, the mic or the action in progress.
 */
object ClosePhraseMatcher {

    private val CLOSE_PHRASES: Set<List<String>> = setOf(
        "thats it", "that is it",
        "thats all", "that is all",
        "im good now", "i am good now",
        "go away",
        "close yourself",
        "you can close now",
        "quit",
        "shut down",
    ).map { it.split(" ") }.toSet()

    /** Polite words allowed before or after the phrase. */
    private val FILLERS: List<List<String>> = listOf(
        "thank you", "thanks", "okay", "ok", "alright", "please",
    ).map { it.split(" ") }

    fun isClosePhrase(text: String): Boolean {
        var tokens = text.lowercase()
            .replace("'", "").replace("’", "")
            .split(Regex("[^a-z0-9]+"))
            .filter { it.isNotEmpty() }

        while (true) {
            val leading = FILLERS.firstOrNull { tokens.size >= it.size && tokens.subList(0, it.size) == it }
            if (leading != null) {
                tokens = tokens.drop(leading.size)
                continue
            }
            val trailing = FILLERS.firstOrNull {
                tokens.size >= it.size && tokens.subList(tokens.size - it.size, tokens.size) == it
            }
            if (trailing != null) {
                tokens = tokens.dropLast(trailing.size)
                continue
            }
            break
        }

        return tokens in CLOSE_PHRASES
    }
}
