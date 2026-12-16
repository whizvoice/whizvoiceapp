package com.example.whiz.data.remote

import org.json.JSONObject

/**
 * The turns (request ids of user messages) the user cancelled by dismissing the bubble. A cancel
 * made while offline never reaches the server, which then re-sends the turn's command on reconnect.
 */
class CancelledTurns(private val max: Int = 50) {
    private val ids = LinkedHashSet<String>() // oldest first

    @Synchronized
    fun add(turnRequestId: String) {
        ids.add(turnRequestId)
        while (ids.size > max) ids.remove(ids.first())
    }

    /** The cancelled turn this tool command belongs to, or null if it may run. */
    @Synchronized
    fun turnOf(command: JSONObject): String? =
        command.optString("turn_request_id").takeIf { it in ids }
}
