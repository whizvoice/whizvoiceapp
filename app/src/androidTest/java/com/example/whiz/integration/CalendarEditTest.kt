package com.example.whiz.integration

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.CalendarContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.whiz.di.AppModule
import com.example.whiz.tools.DeviceControlTools
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.UninstallModules
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject

/**
 * Calendar edit against the real Calendar Provider, with no UI and no network. Everything happens
 * on two throwaway local calendars (one writable, one read-only) that are created before each test
 * and deleted after it, so the phone's real calendars are never touched. Events sit a week ahead
 * and are read back through getCalendarEvents, the same view the assistant gets.
 */
@UninstallModules(AppModule::class)
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class CalendarEditTest {

    companion object {
        private const val ACCOUNT = "whiz-edit-test"
        private const val OWNER = "me@example.com"
        private const val PREFIX = "WhizEditTest"
        private const val HALF_HOUR = 30 * 60 * 1000L
    }

    @get:Rule
    val hiltRule = HiltAndroidRule(this)

    @Inject
    lateinit var deviceControlTools: DeviceControlTools

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver get() = context.contentResolver
    private var writableCalendar = -1L
    private var readOnlyCalendar = -1L

    private fun asSyncAdapter(uri: Uri): Uri = uri.buildUpon()
        .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
        .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, ACCOUNT)
        .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
        .build()

    @Before
    fun setUp() {
        hiltRule.inject()
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.grantRuntimePermission(context.packageName, Manifest.permission.READ_CALENDAR)
        automation.grantRuntimePermission(context.packageName, Manifest.permission.WRITE_CALENDAR)
        deleteTestCalendars() // left over from a run that died before @After
        writableCalendar = insertCalendar("$PREFIX writable", CalendarContract.Calendars.CAL_ACCESS_OWNER)
        readOnlyCalendar = insertCalendar("$PREFIX readonly", CalendarContract.Calendars.CAL_ACCESS_READ)
    }

    @After
    fun tearDown() = deleteTestCalendars()

    /** Deleting a calendar removes its events, instances and attendees with it. */
    private fun deleteTestCalendars() {
        resolver.delete(
            asSyncAdapter(CalendarContract.Calendars.CONTENT_URI),
            "${CalendarContract.Calendars.ACCOUNT_NAME} = ? AND ${CalendarContract.Calendars.ACCOUNT_TYPE} = ?",
            arrayOf(ACCOUNT, CalendarContract.ACCOUNT_TYPE_LOCAL)
        )
    }

    private fun insertCalendar(name: String, accessLevel: Int): Long {
        val values = ContentValues().apply {
            put(CalendarContract.Calendars.ACCOUNT_NAME, ACCOUNT)
            put(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(CalendarContract.Calendars.NAME, name)
            put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, name)
            put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, accessLevel)
            put(CalendarContract.Calendars.OWNER_ACCOUNT, OWNER)
            put(CalendarContract.Calendars.VISIBLE, 1)
            put(CalendarContract.Calendars.SYNC_EVENTS, 1)
            put(CalendarContract.Calendars.CALENDAR_TIME_ZONE, TimeZone.getDefault().id)
        }
        return ContentUris.parseId(resolver.insert(asSyncAdapter(CalendarContract.Calendars.CONTENT_URI), values)!!)
    }

    // --- time helpers: day(n) is n days after a base day one week from now ---

    private fun dayCalendar(n: Int): Calendar = Calendar.getInstance().apply {
        add(Calendar.DAY_OF_YEAR, 7 + n)
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }

    private fun date(n: Int): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(dayCalendar(n).time)

    /** Local time as the read tool prints it, e.g. local(1, "09:00") = "2026-12-21T09:00". */
    private fun local(n: Int, time: String): String = "${date(n)}T$time"

    private fun millis(n: Int, time: String): Long =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US).parse(local(n, time))!!.time

    private fun utcMidnight(n: Int): Long =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(date(n))!!.time

    // --- event helpers ---

    private fun insertEvent(
        title: String,
        begin: Long,
        calendarId: Long = writableCalendar,
        rrule: String? = null,
        organizer: String = OWNER,
        allDay: Boolean = false,
        synced: Boolean = true,
        exdate: String? = null,
    ): Long {
        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calendarId)
            // Events that came from a server carry a sync id; give ours one so they behave like
            // the user's real Google events rather than like something that never synced.
            if (synced) put(CalendarContract.Events._SYNC_ID, "whiz-edit-test-${System.nanoTime()}")
            put(CalendarContract.Events.TITLE, "$PREFIX $title")
            put(CalendarContract.Events.ORGANIZER, organizer)
            put(CalendarContract.Events.DTSTART, begin)
            put(CalendarContract.Events.ALL_DAY, if (allDay) 1 else 0)
            put(CalendarContract.Events.EVENT_TIMEZONE, if (allDay) "UTC" else TimeZone.getDefault().id)
            when {
                rrule != null -> {
                    put(CalendarContract.Events.RRULE, rrule)
                    put(CalendarContract.Events.DURATION, "P1800S")
                    exdate?.let { put(CalendarContract.Events.EXDATE, it) }
                }
                allDay -> put(CalendarContract.Events.DTEND, begin + 24 * 60 * 60 * 1000L)
                else -> put(CalendarContract.Events.DTEND, begin + HALF_HOUR)
            }
        }
        return ContentUris.parseId(resolver.insert(asSyncAdapter(CalendarContract.Events.CONTENT_URI), values)!!)
    }

    /** A daily 09:00-09:30 series on day(1), day(2) and day(3). */
    private fun insertDailySeries(title: String, synced: Boolean = true): Long =
        insertEvent(title, millis(1, "09:00"), rrule = "FREQ=DAILY;COUNT=3", synced = synced)

    private fun eventStatus(eventId: Long): Int? = resolver.query(
        ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId),
        arrayOf(CalendarContract.Events.STATUS), null, null, null
    )?.use { if (it.moveToFirst() && !it.isNull(0)) it.getInt(0) else null }

    /** This test's events between day(0) and day(5), as the assistant would read them. */
    private fun read(title: String): List<JSONObject> {
        val result = deviceControlTools.getCalendarEvents(JSONObject().apply {
            put("start_time", date(0))
            put("end_time", date(5))
            put("query", "$PREFIX $title")
        })
        assertTrue("read failed: $result", result.getBoolean("success"))
        val events = result.getJSONArray("events")
        return (0 until events.length()).map { events.getJSONObject(it) }
    }

    private fun starts(title: String): List<String> = read(title).map { it.getString("start") }

    private fun edit(event: JSONObject, vararg changes: Pair<String, Any>): JSONObject =
        editById(event.getLong("event_id"), event.getString("start"), *changes)

    private fun editById(eventId: Long, occurrenceStart: String, vararg changes: Pair<String, Any>): JSONObject =
        deviceControlTools.editCalendarEvent(JSONObject().apply {
            put("event_id", eventId)
            put("occurrence_start", occurrenceStart)
            changes.forEach { (key, value) -> put(key, value) }
        }).result

    private fun assertRefused(result: JSONObject, reason: String) {
        assertFalse("expected a refusal: $result", result.getBoolean("success"))
        assertTrue("error should mention '$reason': $result", result.getString("error").contains(reason))
    }

    private fun attendeeEmails(eventId: Long): List<String> {
        val emails = mutableListOf<String>()
        resolver.query(
            CalendarContract.Attendees.CONTENT_URI,
            arrayOf(CalendarContract.Attendees.ATTENDEE_EMAIL),
            "${CalendarContract.Attendees.EVENT_ID} = ?", arrayOf(eventId.toString()), null
        )?.use { cursor -> while (cursor.moveToNext()) emails.add(cursor.getString(0)) }
        return emails
    }

    // --- reading ---

    @Test
    fun readReturnsEventIdAndFlagsRecurringAndUneditable() {
        val oneOffId = insertEvent("flags one-off", millis(1, "13:00"))
        insertDailySeries("flags series")
        insertEvent("flags readonly", millis(1, "14:00"), calendarId = readOnlyCalendar)
        insertEvent("flags invited", millis(1, "15:00"), organizer = "boss@example.com")

        val oneOff = read("flags one-off").single()
        assertEquals(oneOffId, oneOff.getLong("event_id"))
        assertFalse("a one-off is not flagged recurring", oneOff.has("recurring"))
        assertFalse("an editable event carries no editable flag", oneOff.has("editable"))

        val series = read("flags series")
        assertEquals(3, series.size)
        assertTrue(series.all { it.optBoolean("recurring", false) })

        assertFalse(read("flags readonly").single().getBoolean("editable"))
        assertFalse(read("flags invited").single().getBoolean("editable"))
    }

    // --- one-off events ---

    @Test
    fun oneOffTimeChangeMovesTheEventAndKeepsItsLength() {
        insertEvent("one-off move", millis(1, "09:00"))

        val result = edit(read("one-off move").single(), "begin_time" to "${local(1, "16:00")}:00")

        assertTrue("edit failed: $result", result.getBoolean("success"))
        assertEquals("event", result.getString("scope"))
        assertEquals(local(1, "16:00"), result.getString("start"))
        val after = read("one-off move").single()
        assertEquals(local(1, "16:00"), after.getString("start"))
        assertEquals(local(1, "16:30"), after.getString("end"))
    }

    @Test
    fun oneOffTextFieldsChangeAndTimeStays() {
        insertEvent("one-off text", millis(1, "09:00"))

        val result = edit(
            read("one-off text").single(),
            "title" to "$PREFIX retitled one-off", "location" to "Room 4", "description" to "Bring notes"
        )

        assertTrue("edit failed: $result", result.getBoolean("success"))
        assertTrue(read("one-off text").isEmpty())
        val after = read("retitled one-off").single()
        assertEquals(local(1, "09:00"), after.getString("start"))
        assertEquals("Room 4", after.getString("location"))
        assertEquals("Bring notes", after.getString("description"))
    }

    @Test
    fun allDayEventMovesToAnotherDate() {
        insertEvent("all-day", utcMidnight(1), allDay = true)
        val before = read("all-day").single()
        assertEquals(date(1), before.getString("start"))

        val result = edit(before, "begin_time" to date(3))

        assertTrue("edit failed: $result", result.getBoolean("success"))
        val after = read("all-day").single()
        assertTrue(after.getBoolean("all_day"))
        assertEquals(date(3), after.getString("start"))
        assertEquals(date(3), after.getString("end"))
    }

    @Test
    fun allDayEndDateIsTheLastDayCovered() {
        insertEvent("all-day end", utcMidnight(1), allDay = true)
        val before = read("all-day end").single()

        // Its own date as the end is what the read printed: valid, and changes nothing.
        val same = edit(before, "end_time" to date(1))
        assertTrue("same-day end failed: $same", same.getBoolean("success"))
        assertEquals(date(1), read("all-day end").single().getString("end"))

        // "Extend it through day 3" covers day 3.
        val extended = edit(before, "end_time" to date(3))
        assertTrue("extend failed: $extended", extended.getBoolean("success"))
        assertEquals(date(3), extended.getString("end"))
        val after = read("all-day end").single()
        assertEquals(date(1), after.getString("start"))
        assertEquals(date(3), after.getString("end"))
    }

    @Test
    fun blankTitleIsRefusedAndTheEventKeepsItsName() {
        insertEvent("blank title", millis(1, "09:00"))

        assertRefused(edit(read("blank title").single(), "title" to "", "location" to "Room 4"), "title cannot be empty")

        val after = read("blank title").single()
        assertEquals("$PREFIX blank title", after.getString("title"))
        assertFalse("nothing else was written either", after.has("location"))
    }

    // --- repeating events ---

    @Test
    fun occurrenceEditMovesOnlyThatDay_andCanBeEditedAgain() {
        val seriesId = insertDailySeries("occurrence")
        val dayTwo = read("occurrence").single { it.getString("start") == local(2, "09:00") }

        val result = edit(dayTwo, "scope" to "occurrence", "begin_time" to "${local(2, "10:00")}:00")

        assertTrue("edit failed: $result", result.getBoolean("success"))
        assertEquals("occurrence", result.getString("scope"))
        assertNotEquals("the moved occurrence is its own event", seriesId, result.getLong("event_id"))
        assertEquals(
            "a moved occurrence is a confirmed event, not a tentative one",
            CalendarContract.Events.STATUS_CONFIRMED, eventStatus(result.getLong("event_id"))
        )
        assertEquals(listOf(local(1, "09:00"), local(2, "10:00"), local(3, "09:00")), starts("occurrence"))
        assertEquals(local(2, "10:30"), read("occurrence")[1].getString("end"))

        // Editing the moved occurrence again changes it in place: no second copy on that day.
        val moved = read("occurrence")[1]
        assertTrue(moved.getBoolean("recurring"))
        val again = edit(moved, "scope" to "occurrence", "begin_time" to "${local(2, "11:00")}:00")
        assertTrue("second edit failed: $again", again.getBoolean("success"))
        assertEquals(listOf(local(1, "09:00"), local(2, "11:00"), local(3, "09:00")), starts("occurrence"))
    }

    @Test
    fun occurrenceEditOnAnUnsyncedSeriesIsRefusedAndWritesNothing() {
        // Without a sync id the provider would drop every other occurrence from view.
        insertDailySeries("unsynced", synced = false)
        val dayTwo = read("unsynced").single { it.getString("start") == local(2, "09:00") }

        assertRefused(
            edit(dayTwo, "scope" to "occurrence", "begin_time" to "${local(2, "10:00")}:00"),
            "not finished syncing"
        )

        assertEquals(listOf(local(1, "09:00"), local(2, "09:00"), local(3, "09:00")), starts("unsynced"))
    }

    @Test
    fun seriesEditShiftsEveryOccurrence() {
        insertDailySeries("series shift")
        val dayTwo = read("series shift").single { it.getString("start") == local(2, "09:00") }

        val result = edit(dayTwo, "scope" to "series", "begin_time" to "${local(2, "10:00")}:00")

        assertTrue("edit failed: $result", result.getBoolean("success"))
        assertEquals("series", result.getString("scope"))
        val after = read("series shift")
        assertEquals(listOf(local(1, "10:00"), local(2, "10:00"), local(3, "10:00")), after.map { it.getString("start") })
        assertEquals(listOf(local(1, "10:30"), local(2, "10:30"), local(3, "10:30")), after.map { it.getString("end") })
    }

    @Test
    fun seriesLengthChangeAppliesToEveryOccurrence() {
        insertDailySeries("series length")
        val dayOne = read("series length").first()

        val result = edit(dayOne, "scope" to "series", "end_time" to "${local(1, "10:00")}:00")

        assertTrue("edit failed: $result", result.getBoolean("success"))
        val after = read("series length")
        assertEquals(listOf(local(1, "09:00"), local(2, "09:00"), local(3, "09:00")), after.map { it.getString("start") })
        assertEquals(listOf(local(1, "10:00"), local(2, "10:00"), local(3, "10:00")), after.map { it.getString("end") })
    }

    @Test
    fun seriesTitleChangeRenamesEveryOccurrence() {
        insertDailySeries("series rename")

        val result = edit(read("series rename").first(), "scope" to "series", "title" to "$PREFIX retitled series")

        assertTrue("edit failed: $result", result.getBoolean("success"))
        assertEquals(listOf(local(1, "09:00"), local(2, "09:00"), local(3, "09:00")), starts("retitled series"))
        assertTrue(read("series rename").isEmpty())
    }

    @Test
    fun seriesTextChangeReachesEditedOccurrencesUnlessTheyCustomisedThatField() {
        insertDailySeries("follow")
        // Day 2 was only moved: its title is still the series' title.
        val dayTwo = read("follow").single { it.getString("start") == local(2, "09:00") }
        assertTrue(edit(dayTwo, "scope" to "occurrence", "begin_time" to "${local(2, "12:00")}:00").getBoolean("success"))
        // Day 3 was given its own title.
        val dayThree = read("follow").single { it.getString("start") == local(3, "09:00") }
        assertTrue(edit(dayThree, "scope" to "occurrence", "title" to "$PREFIX custom day three").getBoolean("success"))

        val result = edit(
            read("follow").first(),
            "scope" to "series", "title" to "$PREFIX retitled all", "location" to "Room 9"
        )

        assertTrue("edit failed: $result", result.getBoolean("success"))
        // Day 1 (plain) and day 2 (moved, never renamed) take the new title; day 2 keeps its time.
        assertEquals(listOf(local(1, "09:00"), local(2, "12:00")), starts("retitled all"))
        assertTrue(read("retitled all").all { it.getString("location") == "Room 9" })
        // Day 3 was renamed, so it is its own thing now: it keeps its title and does not take
        // the series' new location either.
        val custom = read("custom day three").single()
        assertEquals(local(3, "09:00"), custom.getString("start"))
        assertFalse("a renamed occurrence does not take the series' location: $custom", custom.has("location"))
        assertTrue("no occurrence still has the old title", read("follow").isEmpty())
        assertEquals("one occurrence stayed as it was", 1, result.getInt("occurrences_kept_custom"))
    }

    @Test
    fun seriesLocationChangeSkipsARenamedOccurrenceButReachesAMovedOne() {
        // The series title is not part of this edit at all; a renamed occurrence is still skipped.
        insertDailySeries("detach")
        val dayTwo = read("detach").single { it.getString("start") == local(2, "09:00") }
        assertTrue(edit(dayTwo, "scope" to "occurrence", "begin_time" to "${local(2, "12:00")}:00").getBoolean("success"))
        val dayThree = read("detach").single { it.getString("start") == local(3, "09:00") }
        assertTrue(edit(dayThree, "scope" to "occurrence", "title" to "$PREFIX offsite day three").getBoolean("success"))

        val result = edit(read("detach").first(), "scope" to "series", "location" to "Room 9")

        assertTrue("edit failed: $result", result.getBoolean("success"))
        val following = read("detach")
        assertEquals(listOf(local(1, "09:00"), local(2, "12:00")), following.map { it.getString("start") })
        assertTrue(following.all { it.getString("location") == "Room 9" })
        assertFalse(read("offsite day three").single().has("location"))
        assertEquals(1, result.getInt("occurrences_kept_custom"))
    }

    @Test
    fun seriesTitleChangeStillReachesAnOccurrenceWithItsOwnLocation() {
        // A different room for one day is not a different event: it still takes the new name,
        // and keeps its room.
        insertDailySeries("own room")
        val dayTwo = read("own room").single { it.getString("start") == local(2, "09:00") }
        assertTrue(edit(dayTwo, "scope" to "occurrence", "location" to "Annex").getBoolean("success"))

        val result = edit(
            read("own room").first(),
            "scope" to "series", "title" to "$PREFIX retitled room", "location" to "Room 9"
        )

        assertTrue("edit failed: $result", result.getBoolean("success"))
        val after = read("retitled room")
        assertEquals(3, after.size)
        assertEquals(listOf("Room 9", "Annex", "Room 9"), after.map { it.getString("location") })
        assertEquals("the day with its own room kept that room", 1, result.getInt("occurrences_kept_custom"))
    }

    @Test
    fun seriesGuestChangeReachesEditedOccurrences() {
        insertDailySeries("follow guests")
        val dayTwo = read("follow guests").single { it.getString("start") == local(2, "09:00") }
        val moved = edit(dayTwo, "scope" to "occurrence", "begin_time" to "${local(2, "12:00")}:00")
        assertTrue(moved.getBoolean("success"))
        val movedId = moved.getLong("event_id")
        // Day 3 was renamed: it is its own thing and does not take the series' guests.
        val dayThree = read("follow guests").single { it.getString("start") == local(3, "09:00") }
        val renamed = edit(dayThree, "scope" to "occurrence", "title" to "$PREFIX guests offsite")
        assertTrue(renamed.getBoolean("success"))
        val renamedId = renamed.getLong("event_id")

        val added = edit(read("follow guests").first(), "scope" to "series", "add_attendees" to "a@example.com")
        assertTrue("add failed: $added", added.getBoolean("success"))
        assertEquals(listOf("a@example.com"), attendeeEmails(movedId))
        assertTrue("a renamed occurrence does not take the series' guests", attendeeEmails(renamedId).isEmpty())
        assertEquals(1, added.getInt("occurrences_kept_custom"))

        // Adding the same guest again does not double them up on the edited occurrence.
        edit(read("follow guests").first(), "scope" to "series", "add_attendees" to "a@example.com")
        assertEquals(listOf("a@example.com"), attendeeEmails(movedId))

        val removed = edit(read("follow guests").first(), "scope" to "series", "remove_attendees" to "a@example.com")
        assertTrue("remove failed: $removed", removed.getBoolean("success"))
        assertTrue(attendeeEmails(movedId).isEmpty())
    }

    @Test
    fun seriesTimeChangeIsRefusedOnceAnOccurrenceWasEdited() {
        insertDailySeries("series blocked")
        val dayTwo = read("series blocked").single { it.getString("start") == local(2, "09:00") }
        assertTrue(edit(dayTwo, "scope" to "occurrence", "begin_time" to "${local(2, "12:00")}:00").getBoolean("success"))

        val dayOne = read("series blocked").first()
        assertRefused(
            edit(dayOne, "scope" to "series", "begin_time" to "${local(1, "10:00")}:00"),
            "changed individually"
        )
        assertEquals(listOf(local(1, "09:00"), local(2, "12:00"), local(3, "09:00")), starts("series blocked"))
    }

    @Test
    fun seriesTimeChangeIsRefusedWhenAnOccurrenceWasRemovedByDate() {
        // Day 2 was deleted the way some calendars record it: as an excluded start instant on
        // the series row. Shifting the series would bring that occurrence back at the new time.
        val dayTwoUtc = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(millis(2, "09:00")))
        insertEvent("series exdate", millis(1, "09:00"), rrule = "FREQ=DAILY;COUNT=3", exdate = dayTwoUtc)
        assertEquals(listOf(local(1, "09:00"), local(3, "09:00")), starts("series exdate"))

        assertRefused(
            edit(read("series exdate").first(), "scope" to "series", "begin_time" to "${local(1, "10:00")}:00"),
            "changed individually"
        )
        assertEquals(listOf(local(1, "09:00"), local(3, "09:00")), starts("series exdate"))

        // Renaming it is still fine, and the removed day stays removed.
        val renamed = edit(read("series exdate").first(), "scope" to "series", "title" to "$PREFIX retitled exdate")
        assertTrue("rename failed: $renamed", renamed.getBoolean("success"))
        assertEquals(listOf(local(1, "09:00"), local(3, "09:00")), starts("retitled exdate"))
    }

    @Test
    fun seriesMoveToAnotherDayIsRefused() {
        insertDailySeries("series day")
        assertRefused(
            edit(read("series day").first(), "scope" to "series", "begin_time" to "${local(2, "09:00")}:00"),
            "same day"
        )
        assertEquals(listOf(local(1, "09:00"), local(2, "09:00"), local(3, "09:00")), starts("series day"))
    }

    @Test
    fun recurringWithoutScopeIsRefusedAndWritesNothing() {
        insertDailySeries("no scope")

        assertRefused(edit(read("no scope").first(), "begin_time" to "${local(1, "10:00")}:00"), "scope")

        assertEquals(listOf(local(1, "09:00"), local(2, "09:00"), local(3, "09:00")), starts("no scope"))
    }

    // --- refusals ---

    @Test
    fun staleOccurrenceStartIsRefused() {
        val eventId = insertEvent("stale", millis(1, "09:00"))

        assertRefused(editById(eventId, local(1, "10:00"), "title" to "$PREFIX retitled"), "agent_get_calendar_events")

        assertEquals(1, read("stale").size)
        assertTrue(read("retitled").isEmpty())
    }

    @Test
    fun readOnlyCalendarAndInvitedEventAreRefused() {
        insertEvent("refuse readonly", millis(1, "09:00"), calendarId = readOnlyCalendar)
        insertEvent("refuse invited", millis(1, "11:00"), organizer = "boss@example.com")

        assertRefused(edit(read("refuse readonly").single(), "begin_time" to "${local(1, "10:00")}:00"), "read-only")
        assertRefused(edit(read("refuse invited").single(), "begin_time" to "${local(1, "12:00")}:00"), "organiser")

        assertEquals(local(1, "09:00"), read("refuse readonly").single().getString("start"))
        assertEquals(local(1, "11:00"), read("refuse invited").single().getString("start"))
    }

    @Test
    fun invalidTimeIsRefused() {
        insertEvent("bad time", millis(1, "09:00"))
        assertRefused(edit(read("bad time").single(), "begin_time" to "4pm"), "Invalid begin_time")
        // A bare date cannot move a timed event.
        assertRefused(edit(read("bad time").single(), "begin_time" to date(2)), "Invalid begin_time")
    }

    // --- guests ---

    @Test
    fun guestsCanBeAddedAndRemoved() {
        val eventId = insertEvent("guests", millis(1, "09:00"))
        val event = read("guests").single()

        val added = edit(event, "add_attendees" to "a@example.com, b@example.com")
        assertTrue("add failed: $added", added.getBoolean("success"))
        assertEquals(setOf("a@example.com", "b@example.com"), attendeeEmails(eventId).toSet())

        val removed = edit(event, "remove_attendees" to "A@example.com")
        assertTrue("remove failed: $removed", removed.getBoolean("success"))
        assertEquals(listOf("b@example.com"), attendeeEmails(eventId))
    }
}
