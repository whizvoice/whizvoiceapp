package com.example.whiz.data.remote

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Dismissing the bubble while offline loses the cancel message, so the server still re-sends the
 * turn's command when the phone reconnects. The phone must refuse it.
 */
class CancelledTurnsTest {

    private fun command(turnId: String?) = JSONObject().apply {
        put("type", "tool_execution")
        put("request_id", "tool_1")
        if (turnId != null) put("turn_request_id", turnId)
    }

    @Test
    fun commandOfACancelledTurnIsRecognised() {
        val cancelled = CancelledTurns()
        cancelled.add("turn-1")
        assertEquals("turn-1", cancelled.turnOf(command("turn-1")))
    }

    @Test
    fun otherCommandsAreLetThrough() {
        val cancelled = CancelledTurns()
        cancelled.add("turn-1")
        assertNull(cancelled.turnOf(command("turn-2")))
        assertNull(cancelled.turnOf(command(null)))
    }

    @Test
    fun onlyTheNewestAreKept() {
        val cancelled = CancelledTurns(max = 2)
        listOf("turn-1", "turn-2", "turn-3").forEach { cancelled.add(it) }
        assertNull(cancelled.turnOf(command("turn-1")))
        assertEquals("turn-3", cancelled.turnOf(command("turn-3")))
    }
}
