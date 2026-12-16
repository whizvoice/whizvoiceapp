package com.example.whiz.data.remote

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** The frame the server waits for after sending a tool command (device_send.py, bug 2024). */
class ToolExecutionAckTest {

    @Test
    fun frameCarriesTypeRequestIdChatAndTimestamp() {
        val json = JSONObject(ToolExecutionAck.frame("tool_1", "chat-A", "2026-12-14T16:35:00.000Z"))
        assertEquals("tool_execution_ack", json.getString("type"))
        assertEquals("tool_1", json.getString("request_id"))
        assertEquals("chat-A", json.getString("client_chat_id"))
        assertEquals("2026-12-14T16:35:00.000Z", json.getString("timestamp"))
    }

    @Test
    fun chatIdLeftOutWhenUnknown() {
        assertFalse(JSONObject(ToolExecutionAck.frame("tool_1", null, "t")).has("client_chat_id"))
    }
}
