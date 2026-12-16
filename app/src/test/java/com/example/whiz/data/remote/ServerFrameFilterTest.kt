package com.example.whiz.data.remote

import com.example.whiz.data.remote.ServerFrameFilter.typeToDrop
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Which server frames must never become a chat message. A frame that becomes one is shown as a
 * bubble and read aloud, so a control frame slipping through means raw JSON spoken to the user.
 */
class ServerFrameFilterTest {

    @Test
    fun queuedToolResultIsDropped() {
        val frame = JSONObject(
            """{"type": "queued_tool_result", "queue_id": "sq_1", "tool_name": "agent_click",
                "result": {"success": true}, "conversation_id": 7}"""
        )
        assertEquals("queued_tool_result", typeToDrop(frame))
    }

    @Test
    fun sessionEvictedIsDropped() {
        val frame = JSONObject(
            """{"type": "session_evicted", "code": "MAX_SESSIONS_REACHED", "reason": "New connection"}"""
        )
        assertEquals("session_evicted", typeToDrop(frame))
    }

    @Test
    fun frameTypeAddedByAFutureServerIsDropped() {
        assertEquals("something_new", typeToDrop(JSONObject("""{"type": "something_new", "data": 1}""")))
    }

    @Test
    fun structuredErrorIsKeptForTheChatScreenToHandle() {
        val frame = JSONObject("""{"type": "error", "code": "MISSING_TIMESTAMP", "message": "oops"}""")
        assertNull(typeToDrop(frame))
    }

    @Test
    fun jsonWithoutATypeIsKept() {
        assertNull(typeToDrop(JSONObject("""{"note": "legacy"}""")))
    }
}
