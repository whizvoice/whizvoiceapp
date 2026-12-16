package com.example.whiz.integration

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.whiz.ToolFlowIntegrationTest
import com.example.whiz.di.AppModule
import com.example.whiz.test_helpers.SkipOnCIOrEmulatorRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.UninstallModules
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * agent_scroll on a real web page: a Wikipedia search results page in the phone's browser. It has
 * fixed text at both ends ("Search results" heading on top, "Cookie statement" in the footer) and
 * needs no login. Covers a single scroll, until_text in both directions, stopping at the end of
 * the page, and the returned element ids being clickable without another agent_get_ui.
 */
@UninstallModules(AppModule::class)
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class AgentScrollTest : ToolFlowIntegrationTest() {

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
        device.pressHome() // don't leave the browser in front
        runBlocking { cleanupTrackedChats() }
    }

    /** Run one generic tool through the real ToolExecutor and return its result payload. */
    private suspend fun runTool(tool: String, params: String, tag: String): JSONObject {
        val mark = toolResults.size
        toolExecutor.executeToolFromJson(
            JSONObject(
                """{"type":"tool_execution","tool":"$tool",
                    "request_id":"scroll_test_${System.nanoTime()}",
                    "params":$params}"""
            )
        )
        return awaitResult(tool, mark, 40_000, tag).result
    }

    @Test
    fun scrollsSearchResultsPage_untilText_endOfPage_andBack(): Unit = runBlocking {
        // Screen agent tools park on the unlock gate while the keyguard is up, so a locked phone would
        // only show as a timeout below. Say what is actually wrong.
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        assertFalse("the phone is locked; unlock it to run screen agent tools", keyguard.isKeyguardLocked)
        assertTrue("app did not launch", launchAppAndWaitForLoad())

        // Not `am start` through UiDevice.executeShellCommand: it runs without a shell, so quotes
        // around the URL would be passed through literally and nothing would resolve it.
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(SEARCH_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        val loadDeadline = System.currentTimeMillis() + 20_000
        var pageDump = ""
        while (System.currentTimeMillis() < loadDeadline) {
            pageDump = runTool("agent_get_ui", """{"scope":"full"}""", "scroll_page_load").optString("dump")
            if (pageDump.contains("Search results")) break
            // Chrome sometimes opens with a promo dialog over the page ("Chrome notifications make
            // things easier", seen 2026-12-08); while it is up, the dialog is the only window read.
            if (pageDump.contains("No thanks")) {
                val buttons = runTool("agent_get_ui", """{"scope":"interactable"}""", "scroll_promo_dump").optString("dump")
                Regex("""\[(\d+)] \S+ text="No thanks"""").find(buttons)?.groupValues?.get(1)?.let { id ->
                    runTool("agent_click", """{"element_id":$id}""", "scroll_promo_dismiss")
                }
            }
            delay(500)
        }
        if (!pageDump.contains("Search results")) {
            failWithScreenshot("search results page did not load within 20s: ${pageDump.take(400)}", "scroll_page_not_loaded")
        }

        // One scroll, no until_text.
        val one = runTool("agent_scroll", """{"direction":"down"}""", "scroll_once")
        assertTrue("single scroll should succeed: $one", one.getBoolean("success"))
        assertTrue("single scroll should move the page: ${one.summary()}", one.getBoolean("moved"))
        assertEquals("exactly one swipe without until_text", 1, one.getInt("scrolls"))
        assertFalse("found is only reported with until_text: ${one.summary()}", one.has("found"))
        assertTrue("result should carry numbered elements", Regex("""\[\d+]""").containsMatchIn(one.getString("dump")))

        // Scroll until the footer shows up.
        val toFooter = runTool("agent_scroll", """{"direction":"down","until_text":"$FOOTER_TEXT"}""", "scroll_to_footer")
        assertTrue("should find the footer link: ${toFooter.summary()}", toFooter.getBoolean("found"))
        assertTrue("scrolls should be 1..10: ${toFooter.summary()}", toFooter.getInt("scrolls") in 1..10)
        assertTrue(
            "matched_text should be the footer link: ${toFooter.summary()}",
            toFooter.optString("matched_text").contains(FOOTER_TEXT, ignoreCase = true)
        )

        // Text that is not on the page: stops because the page ended, not because of the cap.
        val missing = runTool("agent_scroll", """{"direction":"down","until_text":"zzz-no-such-text"}""", "scroll_missing_text")
        assertTrue("a miss is still a successful scroll: ${missing.summary()}", missing.getBoolean("success"))
        assertFalse("text is not on the page: ${missing.summary()}", missing.getBoolean("found"))
        assertFalse("the page has ended, the last swipe should not move it: ${missing.summary()}", missing.getBoolean("moved"))
        assertTrue("should stop at the end of the page, before the cap: ${missing.summary()}", missing.getInt("scrolls") < 10)

        // And back up to the heading.
        val toTop = runTool("agent_scroll", """{"direction":"up","until_text":"Search results"}""", "scroll_to_top")
        assertTrue("should find the heading again: ${toTop.summary()}", toTop.getBoolean("found"))

        // The heading is on screen now, so asking for it again needs no swipe. "moved" must then be
        // absent: moved=false would tell the model it had hit the end of the page.
        val alreadyThere = runTool("agent_scroll", """{"direction":"up","until_text":"Search results"}""", "scroll_already_visible")
        assertTrue("text already on screen should be found: ${alreadyThere.summary()}", alreadyThere.getBoolean("found"))
        assertEquals("no swipe needed: ${alreadyThere.summary()}", 0, alreadyThere.getInt("scrolls"))
        assertFalse("moved should be left out when nothing was scrolled: ${alreadyThere.summary()}", alreadyThere.has("moved"))

        // The ids in the scroll result are the registered snapshot: clickable with no agent_get_ui.
        val latestDump = alreadyThere.getString("dump")
        val firstId = Regex("""\[(\d+)]""").find(latestDump)?.groupValues?.get(1)
            ?: failWithScreenshot("scroll result has no element ids: ${latestDump.take(300)}", "scroll_no_ids")
        val click = runTool("agent_click", """{"element_id":$firstId}""", "scroll_then_click")
        assertTrue("an id from the scroll result should be clickable: $click", click.getBoolean("success"))
    }

    /** The result without its (long) dump, for assertion messages. */
    private fun JSONObject.summary(): String =
        JSONObject(toString()).apply { remove("dump") }.toString()

    private companion object {
        const val SEARCH_URL = "https://en.wikipedia.org/w/index.php?search=accessibility&fulltext=1&ns0=1&limit=10"
        /** A footer link; chosen over "Privacy policy", which a fundraising banner at the top can also contain. */
        const val FOOTER_TEXT = "Cookie statement"
    }
}
