package com.example.whiz.data.remote

import org.json.JSONObject

/**
 * Decides which WebSocket frames, among those no handler in WhizServerRepository claimed, must
 * not fall through to the "treat it as a chat message" default.
 */
object ServerFrameFilter {

    /**
     * The frame's type if it should be dropped, else null.
     *
     * A typed frame nobody handled is a control frame: one the app has no use for
     * ("queued_tool_result", "session_evicted") or one a newer server added. The exception is
     * "error", which ChatViewModel parses out of the message text itself.
     */
    fun typeToDrop(frame: JSONObject): String? =
        frame.optString("type").takeIf { it.isNotEmpty() && it != "error" }
}
