package com.example.whiz.tools

import android.provider.CalendarContract
import com.example.whiz.tools.CalendarEditPlanner.Changes
import com.example.whiz.tools.CalendarEditPlanner.EventFacts
import com.example.whiz.tools.CalendarEditPlanner.Plan
import com.example.whiz.tools.CalendarEditPlanner.durationString
import com.example.whiz.tools.CalendarEditPlanner.isEditable
import com.example.whiz.tools.CalendarEditPlanner.isRecurring
import com.example.whiz.tools.CalendarEditPlanner.parseEditTime
import com.example.whiz.tools.CalendarEditPlanner.plan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

/**
 * The calendar edit's pure decisions: given what the provider says about an event and what the
 * model asked for, which write happens (update the row, insert an exception, update the series)
 * or why it is refused.
 */
class CalendarEditPlannerTest {

    private val LA: TimeZone = TimeZone.getTimeZone("America/Los_Angeles")

    private fun at(local: String): Long = parseEditTime(local, false, LA)!!

    private fun facts(
        eventId: Long = 7,
        hasRrule: Boolean = false,
        originalId: Long? = null,
        originalInstanceTime: Long? = null,
        seriesHasExceptions: Boolean = false,
        seriesSynced: Boolean = true,
        allDay: Boolean = false,
        instanceBegin: Long = at("2026-12-14T09:00"),
        instanceEnd: Long = at("2026-12-14T09:30"),
        calendarAccessLevel: Int = CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR,
        organizer: String? = "me@example.com",
        ownerAccount: String? = "me@example.com",
    ) = EventFacts(
        eventId, hasRrule, originalId, originalInstanceTime, seriesHasExceptions, seriesSynced, allDay,
        instanceBegin, instanceEnd, calendarAccessLevel, organizer, ownerAccount
    )

    private fun refusal(plan: Plan): String {
        assertTrue("expected a refusal but got $plan", plan is Plan.Refuse)
        return (plan as Plan.Refuse).error
    }

    // --- one-off events ---

    @Test
    fun `one-off title change updates the row and leaves time alone`() {
        assertEquals(Plan.UpdateEvent(7, null, null), plan(facts(), null, Changes(title = "X"), LA))
    }

    @Test
    fun `new start alone keeps the length`() {
        assertEquals(
            Plan.UpdateEvent(7, at("2026-12-14T16:00"), at("2026-12-14T16:30")),
            plan(facts(), null, Changes(newBegin = at("2026-12-14T16:00")), LA)
        )
    }

    @Test
    fun `new end alone keeps the start`() {
        assertEquals(
            Plan.UpdateEvent(7, at("2026-12-14T09:00"), at("2026-12-14T11:00")),
            plan(facts(), null, Changes(newEnd = at("2026-12-14T11:00")), LA)
        )
    }

    @Test
    fun `end before start is refused`() {
        val error = refusal(plan(facts(), null, Changes(newEnd = at("2026-12-14T08:00")), LA))
        assertTrue(error, error.contains("end_time must be after"))
    }

    @Test
    fun `scope is ignored for a one-off event`() {
        assertEquals(Plan.UpdateEvent(7, null, null), plan(facts(), "series", Changes(title = "X"), LA))
    }

    // --- refusals that apply to every event ---

    @Test
    fun `read-only calendar is refused`() {
        val error = refusal(
            plan(facts(calendarAccessLevel = CalendarContract.Calendars.CAL_ACCESS_READ), null, Changes(title = "X"), LA)
        )
        assertTrue(error, error.contains("read-only"))
    }

    @Test
    fun `invited event is refused`() {
        val error = refusal(plan(facts(organizer = "boss@example.com"), null, Changes(title = "X"), LA))
        assertTrue(error, error.contains("organiser"))
    }

    @Test
    fun `organiser match ignores case and blank organiser counts as organiser`() {
        val level = CalendarContract.Calendars.CAL_ACCESS_OWNER
        assertTrue(isEditable(level, "Me@Example.com", "me@example.com"))
        assertTrue(isEditable(level, null, "me@example.com"))
        assertTrue(isEditable(level, "", "me@example.com"))
        assertFalse(isEditable(level, "boss@example.com", "me@example.com"))
        assertFalse(isEditable(CalendarContract.Calendars.CAL_ACCESS_READ, "me@example.com", "me@example.com"))
    }

    // --- repeating events ---

    @Test
    fun `recurring without scope is refused`() {
        val error = refusal(plan(facts(hasRrule = true), null, Changes(title = "X"), LA))
        assertTrue(error, error.contains("scope 'occurrence' or 'series'"))
    }

    @Test
    fun `an already edited occurrence without scope is refused too`() {
        val error = refusal(
            plan(facts(originalId = 3, originalInstanceTime = at("2026-12-14T09:00")), null, Changes(title = "X"), LA)
        )
        assertTrue(error, error.contains("scope"))
    }

    @Test
    fun `occurrence scope on a series inserts an exception at the original slot`() {
        assertEquals(
            Plan.InsertException(7, at("2026-12-14T09:00"), at("2026-12-14T10:00"), at("2026-12-14T10:30")),
            plan(facts(hasRrule = true), "occurrence", Changes(newBegin = at("2026-12-14T10:00")), LA)
        )
    }

    @Test
    fun `occurrence scope on a series that has not synced yet is refused`() {
        // The provider only rebuilds a series and its exceptions together when the series has a
        // sync id; without one, inserting an exception drops the other occurrences from view.
        val unsynced = facts(hasRrule = true, seriesSynced = false)
        val error = refusal(plan(unsynced, "occurrence", Changes(newBegin = at("2026-12-14T10:00")), LA))
        assertTrue(error, error.contains("not finished syncing"))
        // The whole series can still be changed.
        assertEquals(
            Plan.UpdateSeries(7, 3_600_000L, null),
            plan(unsynced, "series", Changes(newBegin = at("2026-12-14T10:00")), LA)
        )
    }

    @Test
    fun `occurrence scope on an already edited occurrence updates that row`() {
        assertEquals(
            Plan.UpdateEvent(7, at("2026-12-14T12:00"), at("2026-12-14T12:30")),
            plan(
                facts(originalId = 3, originalInstanceTime = at("2026-12-14T09:00")),
                "occurrence", Changes(newBegin = at("2026-12-14T12:00")), LA
            )
        )
    }

    @Test
    fun `series scope shifts by the time-of-day change`() {
        assertEquals(
            Plan.UpdateSeries(7, 3_600_000L, null),
            plan(facts(hasRrule = true), "series", Changes(newBegin = at("2026-12-14T10:00")), LA)
        )
    }

    @Test
    fun `series shift is the clock-time change even on a daylight-saving day`() {
        // Clocks jump from 02:00 to 03:00 in Los Angeles on 2027-03-14, so 01:00 and 04:00 that
        // day are only two real hours apart. "Move them from 1 to 4" still means three hours on
        // the clock for every other day of the series.
        val dstDay = facts(
            hasRrule = true,
            instanceBegin = at("2027-03-14T01:00"), instanceEnd = at("2027-03-14T01:30")
        )
        assertEquals(2 * 3_600_000L, at("2027-03-14T04:00") - at("2027-03-14T01:00"))
        assertEquals(
            Plan.UpdateSeries(7, 3 * 3_600_000L, null),
            plan(dstDay, "series", Changes(newBegin = at("2027-03-14T04:00")), LA)
        )
    }

    @Test
    fun `a clock-time shift keeps the same hour on the clock across daylight saving`() {
        val threeHours = 3 * 3_600_000L
        // A series whose first occurrence is in winter lands on 04:00 that day...
        assertEquals(at("2026-12-14T04:00"), CalendarEditPlanner.shiftWallClock(at("2026-12-14T01:00"), threeHours, LA))
        // ...and the occurrence on the clock-change day lands on 04:00 too.
        assertEquals(at("2027-03-14T04:00"), CalendarEditPlanner.shiftWallClock(at("2027-03-14T01:00"), threeHours, LA))
        assertEquals(at("2026-12-14T08:00"), CalendarEditPlanner.shiftWallClock(at("2026-12-14T09:00"), -3_600_000L, LA))
    }

    @Test
    fun `series scope with a new length returns the new duration`() {
        assertEquals(
            Plan.UpdateSeries(7, 0L, 3_600_000L),
            plan(facts(hasRrule = true), "series", Changes(newEnd = at("2026-12-14T10:00")), LA)
        )
    }

    @Test
    fun `series text-only change has zero shift`() {
        assertEquals(
            Plan.UpdateSeries(7, 0L, null),
            plan(facts(hasRrule = true), "series", Changes(title = "X"), LA)
        )
    }

    @Test
    fun `series move to another day is refused`() {
        val error = refusal(
            plan(facts(hasRrule = true), "series", Changes(newBegin = at("2026-12-15T09:00")), LA)
        )
        assertTrue(error, error.contains("same day"))
    }

    @Test
    fun `series time change is refused when the series has exceptions`() {
        val withExceptions = facts(hasRrule = true, seriesHasExceptions = true)
        val error = refusal(plan(withExceptions, "series", Changes(newBegin = at("2026-12-14T10:00")), LA))
        assertTrue(error, error.contains("changed individually"))
        assertEquals(Plan.UpdateSeries(7, 0L, null), plan(withExceptions, "series", Changes(title = "X"), LA))
    }

    @Test
    fun `series shift is measured from the original slot of an edited occurrence`() {
        // Exception row 7 of series 3: originally 09:00, already moved to 11:00. "Move them all
        // to 10" is one hour later than the slot, not one hour earlier than the moved time.
        // (The time change itself is allowed here only because seriesHasExceptions is false.)
        assertEquals(
            Plan.UpdateSeries(3, 3_600_000L, null),
            plan(
                facts(
                    originalId = 3, originalInstanceTime = at("2026-12-14T09:00"),
                    instanceBegin = at("2026-12-14T11:00"), instanceEnd = at("2026-12-14T11:30")
                ),
                "series", Changes(newBegin = at("2026-12-14T10:00")), LA
            )
        )
    }

    // --- helpers ---

    @Test
    fun `parseEditTime accepts a local time with or without seconds`() {
        assertEquals(at("2026-12-14T09:00"), parseEditTime("2026-12-14T09:00:00", false, LA))
        // 09:00 in Los Angeles in December is 17:00 UTC.
        assertEquals(1_797_267_600_000L, at("2026-12-14T09:00"))
    }

    @Test
    fun `parseEditTime rejects a bare date for a timed event and a time for an all-day event`() {
        assertNull(parseEditTime("2026-12-14", false, LA))
        assertNull(parseEditTime("2026-12-14T09:00:00", true, LA))
        assertNull(parseEditTime("tomorrow", false, LA))
    }

    @Test
    fun `all-day date parses to UTC midnight`() {
        assertEquals(1_797_206_400_000L, parseEditTime("2026-12-14", true, LA))
    }

    @Test
    fun `an all-day end date is inclusive, the way the read tool prints it`() {
        // "through the 16th" ends at the start of the 17th.
        assertEquals(1_797_206_400_000L + 3 * 86_400_000L, parseEditTime("2026-12-16", true, LA, isEnd = true))
        // A single-day all-day event's end is its own date: one day after its start.
        assertEquals(1_797_206_400_000L + 86_400_000L, parseEditTime("2026-12-14", true, LA, isEnd = true))
        // A timed end is just a time.
        assertEquals(at("2026-12-14T10:00"), parseEditTime("2026-12-14T10:00", false, LA, isEnd = true))
    }

    @Test
    fun `an event that repeats only through extra dates is recurring`() {
        assertTrue(isRecurring(null, "20261215T170000Z", null))
        assertTrue(isRecurring("", "20261215T170000Z", null))
    }

    @Test
    fun `an edited occurrence follows the series only for a field it never customised`() {
        // Still the series' old value: it follows the series.
        assertTrue(CalendarEditPlanner.followsSeries("Standup", "Standup"))
        // Its own value: it keeps it.
        assertFalse(CalendarEditPlanner.followsSeries("Standup", "Standup (offsite)"))
        // "No location" is stored as null on one row and empty on another; both mean unset.
        assertTrue(CalendarEditPlanner.followsSeries(null, ""))
        assertTrue(CalendarEditPlanner.followsSeries("", null))
        assertFalse(CalendarEditPlanner.followsSeries(null, "Room 4"))
    }

    @Test
    fun `durationString formats seconds and days`() {
        assertEquals("P1800S", durationString(1_800_000L, false))
        assertEquals("P2D", durationString(172_800_000L, true))
    }

    @Test
    fun `isRecurring is true for a series row and for an exception row`() {
        assertTrue(isRecurring("FREQ=DAILY", null, null))
        assertTrue(isRecurring(null, null, 3L))
        assertFalse(isRecurring(null, null, null))
        assertFalse(isRecurring("", "", null))
    }
}
