package com.example.whiz.tools

import com.example.whiz.tools.ScrollGesture.Area
import com.example.whiz.tools.ScrollGesture.Swipe
import com.example.whiz.tools.ScrollGesture.containsText
import com.example.whiz.tools.ScrollGesture.shouldContinue
import com.example.whiz.tools.ScrollGesture.swipeFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * agent_scroll's pure decisions: where the finger travels for a direction, what counts as an
 * until_text match, and when the scroll loop stops.
 */
class ScrollGestureTest {

    private val W = 1000
    private val H = 2000

    @Test
    fun `down swipes the finger up through the screen centre`() {
        assertEquals(Swipe(500f, 1500f, 500f, 500f), swipeFor("down", W, H))
    }

    @Test
    fun `up is the reverse of down`() {
        assertEquals(Swipe(500f, 500f, 500f, 1500f), swipeFor("up", W, H))
    }

    @Test
    fun `right swipes the finger left along the vertical centre`() {
        assertEquals(Swipe(750f, 1000f, 250f, 1000f), swipeFor("right", W, H))
    }

    @Test
    fun `left is the reverse of right`() {
        assertEquals(Swipe(250f, 1000f, 750f, 1000f), swipeFor("left", W, H))
    }

    @Test
    fun `unknown direction gives null`() {
        assertNull(swipeFor("sideways", W, H))
    }

    @Test
    fun `target area confines the swipe to its bounds`() {
        assertEquals(Swipe(500f, 1300f, 500f, 900f), swipeFor("down", W, H, Area(0, 700, 1000, 1500)))
    }

    @Test
    fun `target partly off screen is clamped to the screen`() {
        // bottom 2600 clamps to 2000 -> area 1200..2000
        assertEquals(Swipe(500f, 1800f, 500f, 1400f), swipeFor("down", W, H, Area(0, 1200, 1000, 2600)))
    }

    @Test
    fun `target fully off screen falls back to the screen swipe`() {
        assertEquals(swipeFor("down", W, H), swipeFor("down", W, H, Area(0, 2100, 1000, 2600)))
    }

    @Test
    fun `target shorter than MIN_SPAN_PX on the swipe axis falls back to the screen swipe`() {
        assertEquals(swipeFor("down", W, H), swipeFor("down", W, H, Area(0, 900, 1000, 950)))
    }

    @Test
    fun `containsText ignores case and trims the needle`() {
        assertTrue(containsText("Terms of Service", " terms OF "))
        assertFalse(containsText("Privacy", "terms"))
        assertFalse(containsText(null, "terms"))
        assertFalse(containsText("anything", "  "))
    }

    @Test
    fun `a node is on screen only when part of it is inside the display`() {
        assertTrue(ScrollGesture.isOnScreen(Area(0, 1900, 1000, 2100), W, H))   // straddles the bottom edge
        assertFalse(ScrollGesture.isOnScreen(Area(0, 2000, 1000, 2100), W, H))  // just below the screen
        assertFalse(ScrollGesture.isOnScreen(Area(0, -300, 1000, 0), W, H))     // just above the screen
        assertFalse(ScrollGesture.isOnScreen(Area(100, 500, 100, 500), W, H))   // empty rect
        assertFalse(ScrollGesture.isOnScreen(Area(100, 600, 900, 500), W, H))   // inverted (how web views clip off-screen nodes)
    }

    @Test
    fun `scrolling up is blocked at the top of a scrollable, where the swipe would pull to refresh`() {
        assertTrue(ScrollGesture.blockedAtStart("up", scrollableUnderFinger = true, canScrollBackward = false))
        assertFalse(ScrollGesture.blockedAtStart("up", scrollableUnderFinger = true, canScrollBackward = true))
        // No scrollable node reported (web canvas, Compose without scroll semantics): swipe anyway.
        assertFalse(ScrollGesture.blockedAtStart("up", scrollableUnderFinger = false, canScrollBackward = false))
        assertFalse(ScrollGesture.blockedAtStart("down", scrollableUnderFinger = true, canScrollBackward = false))
    }

    @Test
    fun `the screen is settled once it reads the same and has been quiet for 300ms`() {
        assertTrue(ScrollGesture.isSettled(sameAsLastRead = true, msSinceLastChange = 300))
        assertFalse(ScrollGesture.isSettled(sameAsLastRead = true, msSinceLastChange = 299))
        assertFalse(ScrollGesture.isSettled(sameAsLastRead = false, msSinceLastChange = 5_000))
    }

    @Test
    fun `it stops when the time left cannot cover another swipe plus the final dump`() {
        assertTrue(shouldContinue("x", found = false, moved = true, scrolls = 3, remainingMs = 6_000, neededMs = 5_000))
        assertFalse(shouldContinue("x", found = false, moved = true, scrolls = 3, remainingMs = 4_999, neededMs = 5_000))
        // The floor still applies when the measured need is tiny.
        assertFalse(shouldContinue("x", found = false, moved = true, scrolls = 3, remainingMs = 1_999, neededMs = 100))
    }

    @Test
    fun `moved is not reported when no swipe was made`() {
        // until_text was already on screen: "moved=false" would read as "end of page reached".
        assertNull(ScrollGesture.reportedMoved(scrolls = 0, lastSwipeMoved = true, blockedAtStart = false))
        // Already at the top: no swipe either, but this one really is the end in that direction.
        assertEquals(false, ScrollGesture.reportedMoved(scrolls = 0, lastSwipeMoved = false, blockedAtStart = true))
        assertEquals(true, ScrollGesture.reportedMoved(scrolls = 2, lastSwipeMoved = true, blockedAtStart = false))
        assertEquals(false, ScrollGesture.reportedMoved(scrolls = 2, lastSwipeMoved = false, blockedAtStart = false))
        // Scrolled a few times, then hit the top.
        assertEquals(false, ScrollGesture.reportedMoved(scrolls = 3, lastSwipeMoved = true, blockedAtStart = true))
    }

    @Test
    fun `without until_text it stops after one scroll`() {
        assertTrue(shouldContinue(null, found = false, moved = true, scrolls = 0, remainingMs = 20_000))
        assertFalse(shouldContinue(null, found = false, moved = true, scrolls = 1, remainingMs = 20_000))
    }

    @Test
    fun `with until_text it continues until found, stuck, capped or out of time`() {
        assertTrue(shouldContinue("x", found = false, moved = true, scrolls = 3, remainingMs = 20_000))
        assertFalse(shouldContinue("x", found = true, moved = true, scrolls = 0, remainingMs = 20_000))
        assertFalse(shouldContinue("x", found = false, moved = false, scrolls = 3, remainingMs = 20_000))
        assertFalse(shouldContinue("x", found = false, moved = true, scrolls = 10, remainingMs = 20_000))
        assertFalse(shouldContinue("x", found = false, moved = true, scrolls = 3, remainingMs = 1_999))
    }
}
