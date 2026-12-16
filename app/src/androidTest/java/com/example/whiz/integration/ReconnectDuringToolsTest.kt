package com.example.whiz.integration

import android.app.KeyguardManager
import android.content.Context
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.whiz.ToolFlowIntegrationTest
import com.example.whiz.data.local.MessageEntity
import com.example.whiz.data.local.MessageType
import com.example.whiz.di.AppModule
import com.example.whiz.test_helpers.SkipOnCIOrEmulatorRule
import com.example.whiz.tools.ToolExecutionResult
import com.example.whiz.ui.viewmodels.ChatViewModel
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.UninstallModules
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Drops the connection before, during and after requests that use tools, against the real server,
 * and checks that nothing is lost, repeated or run twice (bug 2024: a command sent while the phone
 * was changing networks vanished).
 *
 * Weather and the random color run on the server; agent_get_ui runs on the phone and changes nothing.
 */
@UninstallModules(AppModule::class)
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class ReconnectDuringToolsTest : ToolFlowIntegrationTest() {

    private companion object {
        const val TAG = "ReconnectDuringTools"
        const val OFFLINE_MS = 2_000L
        const val REPLY_TIMEOUT_MS = 90_000L
    }

    private enum class Drop { BEFORE_SENDING, WHILE_WORKING, AFTER_THE_REPLY }

    @get:Rule(order = 3)
    val skipOnCI = SkipOnCIOrEmulatorRule()

    @Before
    override fun setUpAuthentication() {
        super.setUpAuthentication()
        startToolResultCollector()
    }

    @After
    fun cleanup() {
        stopToolResultCollector()
        runBlocking {
            whizServerRepository.connect(turnOffPersistentDisconnect = true) // only clears the test flag
            cleanupTrackedChats()
        }
        stopBubbleOverlayIfActive()
    }

    @Test
    fun weatherSurvivesReconnects(): Unit = runBlocking {
        askWithDrops { "What is the weather in ${listOf("Paris", "Tokyo", "Denver")[it.ordinal]} today?" }
    }

    @Test
    fun colorSurvivesReconnects(): Unit = runBlocking {
        askWithDrops { "Pick a random color for my ${listOf("hat", "bike", "door")[it.ordinal]}" }
    }

    @Test
    fun phoneToolSurvivesReconnects(): Unit = runBlocking {
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        assertFalse("the phone is locked; unlock it to run screen agent tools", keyguard.isKeyguardLocked)
        assertTrue("accessibility service not connected", awaitAccessibilityServiceConnected())

        askWithDrops(phoneTool = "agent_get_ui") {
            "Use agent_get_ui to read my screen, then tell me the ${listOf("first", "second", "third")[it.ordinal]} word you see"
        }
    }

    private suspend fun askWithDrops(phoneTool: String? = null, textFor: (Drop) -> String) {
        val viewModel = launchVoiceModeAndCaptureViewModel()
        assertTrue("never connected", waitUntil(15_000) { whizServerRepository.isConnected() })
        for (drop in Drop.values()) {
            val text = textFor(drop)
            val firstResult = toolResults.size
            Log.i(TAG, "=== $drop: $text")
            when (drop) {
                Drop.BEFORE_SENDING -> {
                    dropAndReconnect(viewModel) { sendVoice(viewModel, text) }
                    awaitReply(viewModel, text, drop)
                }
                Drop.WHILE_WORKING -> {
                    sendVoice(viewModel, text)
                    delay(1_000) // long enough to reach the server, shorter than any of these turns
                    dropAndReconnect(viewModel)
                    awaitReply(viewModel, text, drop)
                }
                Drop.AFTER_THE_REPLY -> {
                    sendVoice(viewModel, text)
                    awaitReply(viewModel, text, drop)
                    dropAndReconnect(viewModel)
                }
            }
            awaitTurnComplete(viewModel)
            delay(3_000) // a duplicate would arrive with the sync that follows a reconnect
            assertNothingLostOrRepeated(viewModel, text, drop)
            if (phoneTool != null) assertEachCommandRanOnce(phoneTool, firstResult, drop)
        }
    }

    private suspend fun dropAndReconnect(viewModel: ChatViewModel, whileOffline: () -> Unit = {}) {
        whizServerRepository.disconnect(setPersistentDisconnect = true)
        whileOffline()
        delay(OFFLINE_MS)
        whizServerRepository.connect(viewModel.chatId.value, turnOffPersistentDisconnect = true)
        if (!waitUntil(15_000) { whizServerRepository.isConnected() }) {
            failWithScreenshot("did not reconnect within 15s", "reconnect_tools_no_connection")
        }
    }

    // Read from the database: ChatViewModel.messages merges duplicates before showing them.
    private suspend fun storedMessages(viewModel: ChatViewModel): List<MessageEntity> =
        repository.observeMessages(viewModel.chatId.value).first()

    private fun repliesTo(text: String, messages: List<MessageEntity>): List<MessageEntity> {
        val requestIds = messages.filter { it.type == MessageType.USER && it.content == text }.mapNotNull { it.requestId }
        return messages.filter { it.type == MessageType.ASSISTANT && it.requestId in requestIds }
    }

    private suspend fun awaitReply(viewModel: ChatViewModel, text: String, drop: Drop) {
        val deadline = System.currentTimeMillis() + REPLY_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (repliesTo(text, storedMessages(viewModel)).isNotEmpty()) return
            delay(500)
        }
        failWithScreenshot("$drop: no reply to '$text' within ${REPLY_TIMEOUT_MS}ms", "reconnect_tools_no_reply")
    }

    private suspend fun assertNothingLostOrRepeated(viewModel: ChatViewModel, text: String, drop: Drop) {
        val messages = storedMessages(viewModel)
        assertEquals("$drop: '$text' should be stored once", 1, messages.count { it.type == MessageType.USER && it.content == text })
        val replies = repliesTo(text, messages).map { it.content }
        assertTrue("$drop: the reply to '$text' disappeared", replies.isNotEmpty())
        // A turn may store text from before and after its tool call; the same text twice is a repeat.
        assertEquals("$drop: repeated reply to '$text': $replies", replies.distinct(), replies)
    }

    /**
     * A second copy of a command re-emits the very same result object (ToolRequestGuard), while a
     * second run makes a new one. So count objects per request id, not entries.
     */
    private fun assertEachCommandRanOnce(toolName: String, fromIndex: Int, drop: Drop) {
        val runs = mutableMapOf<String, MutableSet<ToolExecutionResult>>()
        for (result in toolResults.toList().drop(fromIndex)) {
            val requestId = when (result) {
                is ToolExecutionResult.Success -> result.requestId.takeIf { result.toolName == toolName }
                is ToolExecutionResult.Error -> result.requestId.takeIf { result.toolName == toolName }
                is ToolExecutionResult.Status -> null
            } ?: continue
            runs.getOrPut(requestId) { Collections.newSetFromMap(IdentityHashMap()) }.add(result)
        }
        assertTrue("$drop: $toolName never ran", runs.isNotEmpty())
        runs.forEach { (requestId, results) ->
            assertEquals("$drop: $toolName $requestId should run once", 1, results.size)
        }
    }
}
