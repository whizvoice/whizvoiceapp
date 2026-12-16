package com.example.whiz.tools

import android.os.SystemClock

/**
 * Makes sure each tool command runs once. The server re-sends a command when the phone reconnects
 * before acknowledging it, so two copies with the same request id can arrive.
 *
 * A copy of a running command is skipped. A copy of a finished one, successful or failed, gets the
 * saved result back. A new attempt at the same thing has a new request id and always runs.
 *
 * Running and finished ids are checked in one step, so call [remember] before [release]: then there
 * is no moment at which neither knows the id.
 */
class ToolRequestGuard(
    private val maxRemembered: Int = 50,
    private val rememberMs: Long = 300_000L,
    private val now: () -> Long = SystemClock::elapsedRealtime
) {
    sealed class Claim {
        /** First copy: run it, then [remember] its result and [release] it. */
        object Run : Claim()
        object AlreadyRunning : Claim()
        data class AlreadyFinished(val result: ToolExecutionResult) : Claim()
    }

    private class Finished(val result: ToolExecutionResult, val at: Long)

    private val running = mutableMapOf<String, String>() // request id -> tool name
    private val finished = LinkedHashMap<String, Finished>() // oldest first

    val runningCount: Int
        @Synchronized get() = running.size

    @Synchronized
    fun claim(requestId: String, toolName: String): Claim {
        finished[requestId]?.let {
            if (now() - it.at <= rememberMs) return Claim.AlreadyFinished(it.result)
            finished.remove(requestId)
        }
        return if (running.putIfAbsent(requestId, toolName) == null) Claim.Run else Claim.AlreadyRunning
    }

    /** Ignored for an id that is not running, e.g. the "unknown" id of a malformed command. */
    @Synchronized
    fun remember(requestId: String, result: ToolExecutionResult) {
        if (requestId !in running) return
        finished.remove(requestId)
        finished[requestId] = Finished(result, now())
        while (finished.size > maxRemembered) finished.remove(finished.keys.first())
    }

    @Synchronized
    fun release(requestId: String) {
        running.remove(requestId)
    }

    /** The running commands were cancelled on the phone: a copy of one must not start it over. */
    @Synchronized
    fun cancelAll() {
        for ((requestId, toolName) in running.toMap()) {
            remember(requestId, ToolExecutionResult.Error(toolName, requestId, CANCELLED_TEXT))
        }
        running.clear()
    }

    companion object {
        const val CANCELLED_TEXT = "The user cancelled this on the phone."
    }
}
