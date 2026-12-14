package com.example.whiz.tools

import android.provider.CalendarContract
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * Pure decisions for editing a calendar event: given what the Calendar Provider says about an
 * event and what was asked for, which write should happen, or why the edit is refused.
 * No provider access here; [DeviceControlTools.editCalendarEvent] gathers the facts and carries
 * out the plan.
 *
 * A repeating event is one Events row with an RRULE. Changing one occurrence means inserting an
 * exception row; changing the whole series means updating the series row. Treating a series like
 * a one-off would silently move every occurrence, so a repeating event is never planned without
 * an explicit scope.
 */
object CalendarEditPlanner {

    const val SCOPE_OCCURRENCE = "occurrence"
    const val SCOPE_SERIES = "series"

    private const val DAY_MILLIS = 24L * 60 * 60 * 1000

    data class EventFacts(
        val eventId: Long,
        val hasRrule: Boolean,
        /** Non-null: this row is an exception (an individually changed occurrence) of that series. */
        val originalId: Long?,
        /** The slot this exception replaced, in millis. Null unless [originalId] is set. */
        val originalInstanceTime: Long?,
        /** Some occurrence of the series was already changed or cancelled on its own. */
        val seriesHasExceptions: Boolean,
        /**
         * The series row has a sync id. The provider rebuilds a series together with its
         * exceptions only by sync id; on an unsynced series, inserting an exception makes every
         * other occurrence disappear from the calendar view.
         */
        val seriesSynced: Boolean,
        val allDay: Boolean,
        val instanceBegin: Long,
        val instanceEnd: Long,
        val calendarAccessLevel: Int,
        val organizer: String?,
        val ownerAccount: String?,
    )

    data class Changes(
        val title: String? = null,
        val location: String? = null,
        val description: String? = null,
        val newBegin: Long? = null,
        val newEnd: Long? = null,
        val addAttendees: List<String> = emptyList(),
        val removeAttendees: List<String> = emptyList(),
    )

    sealed interface Plan {
        /** One-off row, or an existing exception row. begin/end null = time unchanged. */
        data class UpdateEvent(val eventId: Long, val begin: Long?, val end: Long?) : Plan

        data class InsertException(
            val seriesId: Long,
            val originalInstanceTime: Long,
            val begin: Long?,
            val end: Long?,
        ) : Plan

        /**
         * shiftMillis is how far the series moves on the clock ("9 to 10" is one hour); apply it
         * to the series DTSTART with [shiftWallClock]. newDurationMillis null = length unchanged.
         */
        data class UpdateSeries(val seriesId: Long, val shiftMillis: Long, val newDurationMillis: Long?) : Plan

        data class Refuse(val error: String) : Plan
    }

    /**
     * True for a series row and for an individually changed occurrence of one. A series usually
     * repeats by rule (RRULE), but an imported one can repeat only through a list of extra dates
     * (RDATE); both are one row standing for many occurrences.
     */
    fun isRecurring(rrule: String?, rdate: String?, originalId: Long?): Boolean =
        !rrule.isNullOrBlank() || !rdate.isNullOrBlank() || originalId != null

    /**
     * An event with no organiser recorded belongs to the calendar's owner. Otherwise the user
     * organises it when the organiser is the calendar's owner account.
     */
    private fun isOrganizer(organizer: String?, ownerAccount: String?): Boolean =
        organizer.isNullOrBlank() || organizer.equals(ownerAccount, ignoreCase = true)

    fun isEditable(calendarAccessLevel: Int, organizer: String?, ownerAccount: String?): Boolean =
        calendarAccessLevel >= CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR &&
            isOrganizer(organizer, ownerAccount)

    /**
     * Parse a new start or end. A timed event takes a local time in [zone] (with or without
     * seconds) and rejects a bare date; an all-day event takes only a date, returned as that
     * date's UTC midnight, which is how the provider stores all-day events.
     *
     * With [isEnd], an all-day date is the last day the event covers, the way getCalendarEvents
     * prints an all-day end, so it resolves to the midnight after it (the provider's end is
     * exclusive). A timed end is unaffected.
     */
    fun parseEditTime(value: String, allDay: Boolean, zone: TimeZone, isEnd: Boolean = false): Long? {
        val endOfDay = if (allDay && isEnd) DAY_MILLIS else 0L
        val text = value.trim()
        val patterns = if (allDay) listOf("yyyy-MM-dd" to TimeZone.getTimeZone("UTC"))
        else listOf("yyyy-MM-dd'T'HH:mm:ss" to zone, "yyyy-MM-dd'T'HH:mm" to zone)
        for ((pattern, tz) in patterns) {
            // A lenient parser would read "2026-12-14T09:00" with the date-only pattern.
            if (text.length != pattern.replace("'", "").length) continue
            try {
                val format = SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = tz
                    isLenient = false
                }
                format.parse(text)?.let { return it.time + endOfDay }
            } catch (e: ParseException) {
                // try the next pattern
            }
        }
        return null
    }

    /**
     * Whether an individually edited occurrence should take a whole-series change to one field:
     * yes if the occurrence still has the value the series had before the change, no if it was
     * given its own. An unset field is null on some rows and empty on others; both mean unset.
     */
    fun followsSeries(oldSeriesValue: String?, occurrenceValue: String?): Boolean =
        oldSeriesValue.orEmpty() == occurrenceValue.orEmpty()

    /** What a clock in [zone] reads at [instant], as millis: the instant plus the zone's offset then. */
    private fun wallClock(instant: Long, zone: TimeZone): Long = instant + zone.getOffset(instant)

    /**
     * Move [instant] by [wallShiftMillis] on the clock in [zone]. Adding raw millis would be an
     * hour out whenever daylight saving starts or ends between the two times; a series moved
     * "from 9 to 10" must read 10 on every day, whichever side of a clock change it falls.
     */
    fun shiftWallClock(instant: Long, wallShiftMillis: Long, zone: TimeZone): Long {
        val wall = wallClock(instant, zone) + wallShiftMillis
        val firstGuess = wall - zone.getOffset(instant)
        return wall - zone.getOffset(firstGuess)
    }

    /** RFC 2445 duration, the form Events.DURATION stores for a repeating event. */
    fun durationString(millis: Long, allDay: Boolean): String =
        if (allDay) "P${millis / DAY_MILLIS}D" else "P${millis / 1000}S"

    private fun sameLocalDay(a: Long, b: Long, zone: TimeZone): Boolean {
        val first = Calendar.getInstance(zone).apply { timeInMillis = a }
        val second = Calendar.getInstance(zone).apply { timeInMillis = b }
        return first.get(Calendar.YEAR) == second.get(Calendar.YEAR) &&
            first.get(Calendar.DAY_OF_YEAR) == second.get(Calendar.DAY_OF_YEAR)
    }

    fun plan(facts: EventFacts, scope: String?, changes: Changes, zone: TimeZone): Plan {
        if (facts.calendarAccessLevel < CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR) {
            return Plan.Refuse("This event is on a read-only calendar and cannot be changed.")
        }
        if (!isOrganizer(facts.organizer, facts.ownerAccount)) {
            return Plan.Refuse("The user is not the organiser of this event, so it cannot be changed from here.")
        }

        val recurring = facts.hasRrule || facts.originalId != null
        if (recurring && scope != SCOPE_OCCURRENCE && scope != SCOPE_SERIES) {
            return Plan.Refuse(
                "This is a repeating event. Ask the user whether to change just this occurrence or " +
                    "every occurrence, then pass scope 'occurrence' or 'series'."
            )
        }

        val timeChanges = changes.newBegin != null || changes.newEnd != null
        val length = facts.instanceEnd - facts.instanceBegin
        val begin = changes.newBegin ?: facts.instanceBegin
        val end = changes.newEnd ?: if (changes.newBegin != null) begin + length else facts.instanceEnd
        if (timeChanges && end <= begin) {
            return Plan.Refuse("end_time must be after the start time.")
        }
        val newBegin = if (timeChanges) begin else null
        val newEnd = if (timeChanges) end else null

        if (!recurring) return Plan.UpdateEvent(facts.eventId, newBegin, newEnd)

        if (scope == SCOPE_OCCURRENCE) {
            return if (facts.hasRrule) {
                if (!facts.seriesSynced) {
                    return Plan.Refuse(
                        "This repeating event has not finished syncing yet, so a single occurrence " +
                            "cannot be changed right now. Try again in a minute, or change the whole series."
                    )
                }
                Plan.InsertException(facts.eventId, facts.instanceBegin, newBegin, newEnd)
            } else {
                Plan.UpdateEvent(facts.eventId, newBegin, newEnd)
            }
        }

        val seriesId = facts.originalId ?: facts.eventId
        if (!timeChanges) return Plan.UpdateSeries(seriesId, 0L, null)

        if (facts.seriesHasExceptions) {
            return Plan.Refuse(
                "Some occurrences of this series were changed individually, so its time cannot be " +
                    "changed for the whole series from here. Only single occurrences can be moved."
            )
        }
        // An occurrence that was already moved on its own still stands for its original slot.
        val slot = facts.originalInstanceTime ?: facts.instanceBegin
        val clockZone = if (facts.allDay) TimeZone.getTimeZone("UTC") else zone
        if (!sameLocalDay(begin, slot, clockZone)) {
            return Plan.Refuse(
                "A whole series can only be moved to a different time on the same day. Changing " +
                    "the day or the repeat pattern is not supported."
            )
        }
        val newLength = end - begin
        // The shift is measured on the clock, so it means the same thing on every day of the series.
        val clockShift = wallClock(begin, clockZone) - wallClock(slot, clockZone)
        return Plan.UpdateSeries(seriesId, clockShift, if (newLength != length) newLength else null)
    }
}
