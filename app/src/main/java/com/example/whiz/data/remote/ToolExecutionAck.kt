package com.example.whiz.data.remote

import org.json.JSONObject

/**
 * Tells the server that a tool command arrived. It says nothing about the outcome: the tool_result
 * follows when the tool is done. Until the server sees this (or a status or result) it re-sends the
 * command on the phone's next connection, and after 8 s reports the outcome as unknown.
 */
object ToolExecutionAck {
    fun frame(requestId: String, chatId: String?, timestamp: String): String =
        JSONObject().apply {
            put("type", "tool_execution_ack")
            put("request_id", requestId)
            if (chatId != null) put("client_chat_id", chatId)
            put("timestamp", timestamp)
        }.toString()
}
