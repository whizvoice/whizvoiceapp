package com.example.whiz.tools

import com.example.whiz.tools.ToolRequestGuard.Claim
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * The server re-sends a command when the phone reconnects before acknowledging it (bug 2024), so
 * the phone can get two copies with one request id. Only one of them may run.
 */
class ToolRequestGuardTest {

    private fun ok(id: String) =
        ToolExecutionResult.Success(toolName = "agent_x", requestId = id, result = JSONObject())

    private fun failed(id: String) =
        ToolExecutionResult.Error(toolName = "agent_x", requestId = id, error = "no send button")

    private fun ToolRequestGuard.claim(id: String) = claim(id, "agent_x")

    private fun ToolRequestGuard.run(id: String, result: ToolExecutionResult) {
        assertEquals(Claim.Run, claim(id))
        remember(id, result)
        release(id)
    }

    @Test
    fun copyOfARunningCommandIsSkipped() {
        val guard = ToolRequestGuard(now = { 0L })
        assertEquals(Claim.Run, guard.claim("tool_1"))
        assertEquals(Claim.AlreadyRunning, guard.claim("tool_1"))
        assertEquals(1, guard.runningCount)
    }

    @Test
    fun copyOfAFinishedCommandGetsTheSameResult() {
        val guard = ToolRequestGuard(now = { 0L })
        val result = ok("tool_1")
        guard.run("tool_1", result)
        assertSame(result, (guard.claim("tool_1") as Claim.AlreadyFinished).result)
        assertEquals(0, guard.runningCount)
    }

    @Test
    fun copyArrivingBetweenTheResultAndTheReleaseDoesNotRun() {
        val guard = ToolRequestGuard(now = { 0L })
        guard.claim("tool_1")
        val result = ok("tool_1")
        guard.remember("tool_1", result)
        assertSame(result, (guard.claim("tool_1") as Claim.AlreadyFinished).result)
    }

    @Test
    fun failedCommandIsNotRerunByACopyButANewAttemptRunsAtOnce() {
        val guard = ToolRequestGuard(now = { 0L })
        val failure = failed("tool_1")
        guard.run("tool_1", failure)
        assertSame(failure, (guard.claim("tool_1") as Claim.AlreadyFinished).result)
        assertEquals(Claim.Run, guard.claim("tool_2"))
    }

    @Test
    fun commandReleasedWithoutAResultCanRunAgain() {
        val guard = ToolRequestGuard(now = { 0L })
        guard.claim("tool_1")
        guard.release("tool_1")
        assertEquals(Claim.Run, guard.claim("tool_1"))
    }

    @Test
    fun copyOfACancelledCommandDoesNotRun() {
        // Dismissing the bubble cancels the running tools. If the acknowledgement was lost, the
        // server re-sends the command on reconnect, and it must not start over.
        val guard = ToolRequestGuard(now = { 0L })
        guard.claim("tool_1")
        guard.cancelAll()
        assertEquals(0, guard.runningCount)
        val result = (guard.claim("tool_1") as Claim.AlreadyFinished).result as ToolExecutionResult.Error
        assertEquals("agent_x", result.toolName)
        assertEquals("tool_1", result.requestId)
        assertEquals(ToolRequestGuard.CANCELLED_TEXT, result.error)
        assertEquals(Claim.Run, guard.claim("tool_2"))
    }

    @Test
    fun cancelledCommandKeepsItsCancelledResult() {
        // The cancelled coroutine still reports an error on its way out.
        val guard = ToolRequestGuard(now = { 0L })
        guard.claim("tool_1")
        guard.cancelAll()
        guard.remember("tool_1", failed("tool_1"))
        guard.release("tool_1")
        val result = (guard.claim("tool_1") as Claim.AlreadyFinished).result as ToolExecutionResult.Error
        assertEquals(ToolRequestGuard.CANCELLED_TEXT, result.error)
    }

    @Test
    fun resultForACommandThatWasNeverClaimedIsNotRemembered() {
        // A malformed command is reported under the id "unknown"; the next one must not replay it.
        val guard = ToolRequestGuard(now = { 0L })
        guard.remember("unknown", failed("unknown"))
        assertEquals(Claim.Run, guard.claim("unknown"))
    }

    @Test
    fun finishedCommandIsForgottenAfterFiveMinutes() {
        var now = 0L
        val guard = ToolRequestGuard(now = { now })
        guard.run("tool_1", ok("tool_1"))
        now = 299_999L
        assertTrue(guard.claim("tool_1") is Claim.AlreadyFinished)
        now = 300_001L
        assertEquals(Claim.Run, guard.claim("tool_1"))
    }

    @Test
    fun onlyTheFiftyNewestAreRemembered() {
        val guard = ToolRequestGuard(now = { 0L })
        (1..51).forEach { guard.run("tool_$it", ok("tool_$it")) }
        assertTrue(guard.claim("tool_51") is Claim.AlreadyFinished)
        assertEquals(Claim.Run, guard.claim("tool_1"))
    }

    @Test
    fun copiesArrivingTogetherRunOnce() {
        val guard = ToolRequestGuard(now = { 0L })
        repeat(200) { round ->
            val id = "tool_$round"
            val runs = AtomicInteger()
            val start = CountDownLatch(1)
            val threads = (1..4).map {
                thread {
                    start.await()
                    if (guard.claim(id) == Claim.Run) {
                        runs.incrementAndGet()
                        guard.remember(id, ok(id))
                        guard.release(id)
                    }
                }
            }
            start.countDown()
            threads.forEach { it.join() }
            assertEquals(1, runs.get())
        }
    }
}
