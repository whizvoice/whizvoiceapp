package com.example.whiz.tools

/**
 * The pure decisions behind agent_scroll: where the finger travels for a direction, what counts
 * as an until_text match, and when the scroll loop stops. No Android types, so it runs in JVM
 * unit tests; [ScreenAgentTools.scroll] does the gesture dispatch and tree reading.
 */
object ScrollGesture {

    /** A rectangle in screen pixels (android.graphics.Rect without the Android dependency). */
    data class Area(val left: Int, val top: Int, val right: Int, val bottom: Int)

    data class Swipe(val startX: Float, val startY: Float, val endX: Float, val endY: Float)

    /** The way the view moves through the content: "down" reveals content further down the page. */
    val DIRECTIONS: Set<String> = setOf("down", "up", "left", "right")

    /** Upper bound on swipes for one until_text call. */
    const val MAX_SCROLLS = 10
    const val SWIPE_DURATION_MS = 300L

    /** A target narrower than this along the swipe axis is too small to swipe inside. */
    const val MIN_SPAN_PX = 100

    /** After the swipe the finger rests at the end point this long, so the content stops instead of flinging on. */
    const val END_HOLD_MS = 120L

    /** No content change for this long (and an unchanged read) means the swipe has settled. */
    const val SETTLE_QUIET_MS = 300L

    /** Stop looping when less than this is left of the tool's time budget. */
    const val MIN_REMAINING_MS = 2_000L

    // The finger travels between these fractions of the area, i.e. half its length, the same
    // distance scrollGoogleMapsResultsList uses. Starting at 75% keeps clear of the nav bar.
    private const val FAR = 0.75f
    private const val NEAR = 0.25f

    /**
     * The swipe for [direction], or null for an unknown direction. With [target] the swipe stays
     * inside it (clamped to the screen); a target that is off screen or too small along the swipe
     * axis falls back to the whole screen, because node bounds are not always trustworthy.
     */
    fun swipeFor(direction: String, screenWidth: Int, screenHeight: Int, target: Area? = null): Swipe? {
        if (direction !in DIRECTIONS) return null
        val vertical = direction == "down" || direction == "up"
        val screen = Area(0, 0, screenWidth, screenHeight)
        val area = target?.let { clampToScreen(it, screen) }
            ?.takeIf { (if (vertical) it.bottom - it.top else it.right - it.left) >= MIN_SPAN_PX }
            ?: screen

        val centerX = (area.left + area.right) / 2f
        val centerY = (area.top + area.bottom) / 2f
        val width = area.right - area.left
        val height = area.bottom - area.top
        return when (direction) {
            "down" -> Swipe(centerX, area.top + height * FAR, centerX, area.top + height * NEAR)
            "up" -> Swipe(centerX, area.top + height * NEAR, centerX, area.top + height * FAR)
            "right" -> Swipe(area.left + width * FAR, centerY, area.left + width * NEAR, centerY)
            else -> Swipe(area.left + width * NEAR, centerY, area.left + width * FAR, centerY)
        }
    }

    /** The part of [area] on [screen], or null when none of it is. */
    private fun clampToScreen(area: Area, screen: Area): Area? {
        val clamped = Area(
            left = maxOf(area.left, screen.left),
            top = maxOf(area.top, screen.top),
            right = minOf(area.right, screen.right),
            bottom = minOf(area.bottom, screen.bottom),
        )
        return clamped.takeIf { it.right > it.left && it.bottom > it.top }
    }

    /** Case-insensitive "contains"; a blank [needle] matches nothing. */
    fun containsText(haystack: String?, needle: String): Boolean {
        val wanted = needle.trim()
        if (haystack == null || wanted.isEmpty()) return false
        return haystack.contains(wanted, ignoreCase = true)
    }

    /**
     * Whether any part of [bounds] is inside the display. Web views keep nodes that are scrolled
     * out of view in the tree and still call them visible; their bounds are what gives them away
     * (outside the screen, or clipped to an empty or inverted rect).
     */
    fun isOnScreen(bounds: Area, screenWidth: Int, screenHeight: Int): Boolean =
        clampToScreen(bounds, Area(0, 0, screenWidth, screenHeight)) != null

    /**
     * True when an "up" swipe must not be made: the scrollable under the finger is already at its
     * start, so dragging down on it would pull-to-refresh (reloading a web page and losing a
     * half-filled form) instead of scrolling. With no scrollable node reported there is nothing
     * to go by, and the swipe goes ahead.
     */
    fun blockedAtStart(direction: String, scrollableUnderFinger: Boolean, canScrollBackward: Boolean): Boolean =
        direction == "up" && scrollableUnderFinger && !canScrollBackward

    /**
     * What the result says about movement. false means "the end was reached in that direction",
     * so it must not be reported when simply no swipe was needed (until_text already on screen,
     * or no time left): that case is null and the field is left out. Being [blockedAtStart] is a
     * real end, whether or not swipes came before it.
     */
    fun reportedMoved(scrolls: Int, lastSwipeMoved: Boolean, blockedAtStart: Boolean): Boolean? = when {
        blockedAtStart -> false
        scrolls == 0 -> null
        else -> lastSwipeMoved
    }

    /** The swipe has settled: the screen read the same twice and nothing has changed for [SETTLE_QUIET_MS]. */
    fun isSettled(sameAsLastRead: Boolean, msSinceLastChange: Long): Boolean =
        sameAsLastRead && msSinceLastChange >= SETTLE_QUIET_MS

    /**
     * Whether to swipe (again). Without [untilText] exactly one swipe is made. With it, swiping
     * goes on until the text is [found], the last swipe did not move the screen, [MAX_SCROLLS] is
     * reached, or less than [neededMs] (what another swipe plus the final dump is measured to
     * cost, never under [MIN_REMAINING_MS]) is left of the time budget. [moved] is only read once
     * [scrolls] > 0.
     */
    fun shouldContinue(
        untilText: String?,
        found: Boolean,
        moved: Boolean,
        scrolls: Int,
        remainingMs: Long,
        neededMs: Long = MIN_REMAINING_MS,
    ): Boolean {
        if (untilText == null) return scrolls == 0
        if (found) return false
        if (scrolls > 0 && !moved) return false
        if (scrolls >= MAX_SCROLLS) return false
        return remainingMs >= maxOf(neededMs, MIN_REMAINING_MS)
    }
}
