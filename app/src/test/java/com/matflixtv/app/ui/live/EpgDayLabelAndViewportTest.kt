package com.matflixtv.app.ui.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

/**
 * Regression tests for:
 * 1. Dynamic date-aware EPG day labels across relative day offsets, midnight, month/year boundaries,
 *    Daylight Saving Time transitions, and locales.
 * 2. Automatic horizontal viewport scrolling so highlighted programmes are brought fully into view
 *    using actual measured visible width, programme duration, edge margins, oversized-programme alignment,
 *    and both forward and backward navigation.
 */
class EpgDayLabelAndViewportTest {
    private val min = 60_000L
    private val halfHour = 30 * min
    private val hour = 60 * min

    private val london = ZoneId.of("Europe/London")
    private val uk = Locale.UK

    private fun epoch(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int = 0,
        zone: ZoneId = london,
    ): Long = ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone).toInstant().toEpochMilli()

    private fun label(
        windowStartMs: Long,
        nowMs: Long,
        zone: ZoneId = london,
        locale: Locale = uk,
    ): String = Timeline.dayLabel(
        windowStartMs = windowStartMs,
        nowMs = nowMs,
        todayLabel = "Today",
        tomorrowLabel = "Tomorrow",
        yesterdayLabel = "Yesterday",
        zone = zone,
        locale = locale,
    )

    // --- 1. Dynamic EPG Day Labels ---

    @Test
    fun dayLabelFormatsTodayTomorrowYesterdayWeekdaysAndBeyondSevenDays() {
        // Tuesday 5 Jan 2027, 14:15 GMT
        val now = epoch(2027, 1, 5, 14, 15)

        assertEquals("Today", label(epoch(2027, 1, 5, 14, 0), now))
        assertEquals("Today", label(epoch(2027, 1, 5, 23, 30), now))
        assertEquals("Tomorrow", label(epoch(2027, 1, 6, 0, 0), now))
        assertEquals("Yesterday", label(epoch(2027, 1, 4, 23, 30), now))

        // Within 7 days ahead (+2..+6): full weekday names
        assertEquals("Thursday", label(epoch(2027, 1, 7, 12, 0), now))
        assertEquals("Friday", label(epoch(2027, 1, 8, 12, 0), now))
        assertEquals("Saturday", label(epoch(2027, 1, 9, 12, 0), now))
        assertEquals("Sunday", label(epoch(2027, 1, 10, 12, 0), now))
        assertEquals("Monday", label(epoch(2027, 1, 11, 12, 0), now))

        // Within 7 days behind (-2..-6): full weekday names
        assertEquals("Sunday", label(epoch(2027, 1, 3, 20, 0), now))
        assertEquals("Saturday", label(epoch(2027, 1, 2, 20, 0), now))
        assertEquals("Wednesday", label(epoch(2026, 12, 30, 20, 0), now))

        // 7+ days ahead: weekday + abbreviated date (disambiguates same weekday next week)
        assertEquals("Tuesday 12 Jan", label(epoch(2027, 1, 12, 0, 0), now))
        assertEquals("Friday 15 Jan", label(epoch(2027, 1, 15, 18, 0), now))

        // 7+ days behind: weekday + abbreviated date
        assertEquals("Tuesday 29 Dec", label(epoch(2026, 12, 29, 20, 0), now))
    }

    @Test
    fun dayLabelHandlesMidnightMonthLeapYearAndYearBoundaries() {
        // Midnight crossing forward & backward
        val justAfterMidnight = epoch(2027, 1, 6, 0, 5)
        assertEquals("Yesterday", label(epoch(2027, 1, 5, 23, 30), justAfterMidnight))
        assertEquals("Today", label(epoch(2027, 1, 6, 0, 0), justAfterMidnight))

        val justBeforeMidnight = epoch(2027, 1, 5, 23, 55)
        assertEquals("Today", label(epoch(2027, 1, 5, 23, 30), justBeforeMidnight))
        assertEquals("Tomorrow", label(epoch(2027, 1, 6, 0, 0), justBeforeMidnight))

        // Month boundary (31 Jan -> 1 Feb)
        val jan31 = epoch(2027, 1, 31, 22, 0)
        assertEquals("Tomorrow", label(epoch(2027, 2, 1, 0, 0), jan31))
        assertEquals("Sunday 7 Feb", label(epoch(2027, 2, 7, 12, 0), jan31))

        // Leap year boundary (28 Feb 2028 -> 29 Feb 2028 -> 1 Mar 2028)
        val feb28Leap = epoch(2028, 2, 28, 20, 0)
        assertEquals("Tomorrow", label(epoch(2028, 2, 29, 0, 0), feb28Leap))
        assertEquals("Wednesday", label(epoch(2028, 3, 1, 0, 0), feb28Leap))

        // Year boundary (31 Dec 2026 -> 1 Jan 2027)
        val dec31 = epoch(2026, 12, 31, 23, 15)
        assertEquals("Today", label(epoch(2026, 12, 31, 23, 0), dec31))
        assertEquals("Tomorrow", label(epoch(2027, 1, 1, 0, 0), dec31))
        assertEquals("Thursday 7 Jan", label(epoch(2027, 1, 7, 12, 0), dec31))
    }

    @Test
    fun dayLabelHandlesDaylightSavingTimeSpringForwardAndFallBack() {
        // UK spring-forward: Sunday 29 Mar 2026 (23-hour day; clocks jump 01:00 -> 02:00 BST)
        val beforeSpringDst = epoch(2026, 3, 28, 23, 30)
        assertEquals("Today", label(epoch(2026, 3, 28, 23, 30), beforeSpringDst))
        assertEquals("Tomorrow", label(epoch(2026, 3, 29, 0, 0), beforeSpringDst))
        assertEquals("Tomorrow", label(epoch(2026, 3, 29, 23, 0), beforeSpringDst))
        assertEquals("Monday", label(epoch(2026, 3, 30, 0, 0), beforeSpringDst))

        // UK fall-back: Sunday 25 Oct 2026 (25-hour day; clocks repeat 01:00..02:00)
        val onFallBackDay = epoch(2026, 10, 25, 0, 30)
        assertEquals("Yesterday", label(epoch(2026, 10, 24, 23, 30), onFallBackDay))
        assertEquals("Today", label(epoch(2026, 10, 25, 23, 30), onFallBackDay))
        assertEquals("Tomorrow", label(epoch(2026, 10, 26, 0, 0), onFallBackDay))
    }

    @Test
    fun dayLabelRespectsTimezoneAndLocaleCapitalisation() {
        // 23:30 UTC on 5 Jan is already 00:30 on 6 Jan in Europe/Berlin (+1)
        val utcNow = epoch(2027, 1, 5, 23, 30, ZoneId.of("UTC"))
        val utcWindow = epoch(2027, 1, 6, 0, 0, ZoneId.of("UTC"))
        assertEquals("Tomorrow", label(utcWindow, utcNow, zone = ZoneId.of("UTC")))
        assertEquals("Today", label(utcWindow, utcNow, zone = ZoneId.of("Europe/Berlin")))

        // French weekday names are lowercase in CLDR ("jeudi") and should be capitalised as header labels.
        val tuesday = epoch(2027, 1, 5, 14, 0)
        val thursday = epoch(2027, 1, 7, 14, 0)
        val frLabel = Timeline.dayLabel(thursday, tuesday, "Aujourd'hui", "Demain", "Hier", london, Locale.FRENCH)
        assertEquals("Jeudi", frLabel)
    }

    // --- 2. Visible Viewport Width & Full-Programme Scrolling ---

    @Test
    fun visibleWindowMinutesAccountsForChannelColumnAndScreenWidthAcrossThemes() {
        // 1080p TV = 960dp wide (density 2f -> 1920px). Use density 1f for clear dp == px math.
        // Celestial Glass: gridStart 24dp -> available 936dp, channelCol 195dp, dpPerMin 5.9dp, style.windowMin 150
        assertEquals(125, Timeline.visibleWindowMinutes(150, availableWidthPx = 936f, channelColPx = 195f, dpPerMinPx = 5.9f))

        // TV Friend (undocked): available 924dp, channelCol 180dp, dpPerMin 7.0dp, style.windowMin 150
        assertEquals(106, Timeline.visibleWindowMinutes(150, availableWidthPx = 924f, channelColPx = 180f, dpPerMinPx = 7.0f))

        // TV Friend (docked rail): available 604dp, channelCol 180dp, dpPerMin 7.0dp, style.windowMin 150
        assertEquals(60, Timeline.visibleWindowMinutes(150, availableWidthPx = 604f, channelColPx = 180f, dpPerMinPx = 7.0f))

        // Celestial Plus: available 920dp, channelCol 215dp, dpPerMin 7.75dp, style.windowMin 90 (fits completely -> capped at 90)
        assertEquals(90, Timeline.visibleWindowMinutes(90, availableWidthPx = 920f, channelColPx = 215f, dpPerMinPx = 7.75f))

        // Celestial Q: QCOL 210dp -> available 750dp, channelCol 176dp, dpPerMin 5.5dp, style.windowMin 120
        assertEquals(104, Timeline.visibleWindowMinutes(120, availableWidthPx = 750f, channelColPx = 176f, dpPerMinPx = 5.5f))

        // Wide channel column reduces available programme minutes accordingly
        assertEquals(92, Timeline.visibleWindowMinutes(150, availableWidthPx = 936f, channelColPx = 390f, dpPerMinPx = 5.9f))
    }

    @Test
    fun forwardNavigationBringsLongAndPartiallyClippedProgrammesFullyIntoView() {
        val base = 10_000 * hour // 19:00
        val visibleWindowMin = 125 // Celestial Glass measured visible width (19:00..21:05)

        // 1) Short programme completely inside [19:00..21:05] with margin: must NOT scroll
        assertEquals(
            0,
            Timeline.shiftForCursor(
                to = base + 30 * min,
                currentShift = 0,
                base = base,
                windowMin = visibleWindowMin,
                progStop = base + 60 * min,
            ),
        )

        // 2) 60m programme 20:00..21:00 inside [19:00..21:05]: fits completely with 5m right margin -> NO scroll
        assertEquals(
            0,
            Timeline.shiftForCursor(
                to = base + 60 * min,
                currentShift = 0,
                base = base,
                windowMin = visibleWindowMin,
                progStop = base + 120 * min,
            ),
        )

        // 3) 90m programme 20:30..22:00: previously left 55m off the right edge!
        // Must scroll to shift = 2 (ws = 20:00, we = 22:05) so 20:30..22:00 is 100% visible with right margin.
        val shift90 = Timeline.shiftForCursor(
            to = base + 90 * min,
            currentShift = 0,
            base = base,
            windowMin = visibleWindowMin,
            progStop = base + 180 * min,
        )
        assertEquals(2, shift90)
        val ws90 = base + shift90 * halfHour
        val we90 = ws90 + visibleWindowMin * min
        assertTrue(base + 90 * min >= ws90)
        assertTrue(base + 180 * min <= we90 - Timeline.DEFAULT_EDGE_MARGIN_MIN * min)
    }

    @Test
    fun programmeLongerThanViewportAlignsStartToLeftEdgeOfGrid() {
        val base = 10_000 * hour // 19:00
        val visibleWindowMin = 106 // TV Friend measured visible width

        // 3-hour movie (20:00..23:00) exceeds the 106-minute viewport -> align start (20:00, shift = 2) to left edge
        assertEquals(
            2,
            Timeline.shiftForCursor(
                to = base + 60 * min,
                currentShift = 0,
                base = base,
                windowMin = visibleWindowMin,
                progStop = base + 240 * min,
            ),
        )

        // 2-hour movie starting off the half-hour (20:15..22:15) in a 106m viewport -> floorDiv aligns to 20:00 (shift = 2)
        // so the movie's start and title are completely readable at the left side.
        assertEquals(
            2,
            Timeline.shiftForCursor(
                to = base + 75 * min,
                currentShift = 0,
                base = base,
                windowMin = visibleWindowMin,
                progStop = base + 195 * min,
            ),
        )
    }

    @Test
    fun midHalfHourProgrammeStartIsNeverClippedOffLeftEdge() {
        val base = 10_000 * hour
        val windowMin = 90 // 1.5h viewport (Plus / Retro / Xcube)

        // 80-minute programme 19:20..20:40 inside [19:00..20:30]: scrolling to 19:30 would clip its 19:20 start!
        // Must stay at shift = 0 (19:00) so the start and title remain visible.
        assertEquals(
            0,
            Timeline.shiftForCursor(
                to = base + 20 * min,
                currentShift = 0,
                base = base,
                windowMin = windowMin,
                progStop = base + 100 * min,
            ),
        )
    }

    @Test
    fun backwardNavigationScrollsOffLeftProgrammesCleanlyIntoViewWithoutUnnecessaryScrolls() {
        val base = 10_000 * hour
        val windowMin = 120 // [21:00..23:00] at shift = 4

        // Moving left within [21:00..23:00] to 21:00..22:00: already fully visible -> no scroll
        assertEquals(
            4,
            Timeline.shiftForCursor(
                to = base + 2 * hour,
                currentShift = 4,
                base = base,
                windowMin = windowMin,
                progStop = base + 3 * hour,
            ),
        )

        // Moving left to a programme starting before ws (20:30..21:00): scrolls back to shift = 3 (20:30)
        assertEquals(
            3,
            Timeline.shiftForCursor(
                to = base + 90 * min,
                currentShift = 4,
                base = base,
                windowMin = windowMin,
                progStop = base + 2 * hour,
            ),
        )

        // Moving left to a partially left-clipped programme (20:00..21:30 when ws = 20:30): scrolls back to shift = 2 (20:00)
        assertEquals(
            2,
            Timeline.shiftForCursor(
                to = base + 60 * min,
                currentShift = 3,
                base = base,
                windowMin = windowMin,
                progStop = base + 150 * min,
            ),
        )
    }

    @Test
    fun historicalForwardNavigationWithLongProgrammesNeverJumpsToNow() {
        val base = 10_000 * hour
        val visibleWindowMin = 106 // TV Friend

        // Start at -6h (shift = -12, viewport [-6h .. -4h14m]).
        // Step onto a 90m historical show at -5h..-3h30m: must bring the entire show into view and remain < 0.
        val shift = Timeline.shiftForCursor(
            to = base - 5 * hour,
            currentShift = -12,
            base = base,
            windowMin = visibleWindowMin,
            progStop = base - 3 * hour - 30 * min,
        )
        assertTrue("Historical shift must stay negative (< 0), got $shift", shift < 0)
        val ws = base + shift * halfHour
        val we = ws + visibleWindowMin * min
        assertTrue("Start must be visible", base - 5 * hour >= ws)
        assertTrue("End must be fully visible with margin", base - 3 * hour - 30 * min <= we - Timeline.DEFAULT_EDGE_MARGIN_MIN * min)
    }
}
