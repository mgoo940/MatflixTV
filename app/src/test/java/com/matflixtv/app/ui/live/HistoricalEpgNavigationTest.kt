package com.matflixtv.app.ui.live

import com.matflixtv.app.data.repo.GuideProgramme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for historical EPG forward scrolling, multi-page viewport retention,
 * uninterrupted historical -> current -> future traversal, and channel history removal.
 */
class HistoricalEpgNavigationTest {
    private val min = 60_000L
    private val halfHour = 30 * min
    private val hour = 60 * min

    private fun prog(start: Long, stop: Long, title: String = "Show") =
        GuideProgramme(title, null, null, start, stop)

    @Test
    fun forwardNavigationAcrossMultipleHistoricalPagesDoesNotJumpToNow() {
        val base = 10_000 * hour // e.g., 14:00 (half-hour aligned)
        val now = base + 10 * min
        val windowMin = 120 // 2-hour EPG page (4 half-hours)

        // 12 hourly programmes: 8 hours in the past up to 4 hours in the future.
        val progs = (-8 until 4).map { offset ->
            prog(base + offset * hour, base + (offset + 1) * hour, "Show $offset")
        }

        // Start 8 hours in the past (aligned to the start of the historical page: [-8h .. -6h]).
        var cursor: Long? = base - 8 * hour
        var shift = Timeline.shiftForCursor(cursor, currentShift = 0, base = base, windowMin = windowMin, alignStart = true)
        assertEquals(-16, shift) // 8 hours back = -16 half-hours

        // Step right onto -7h..-6h: ends flush against -6h right edge, so scrolls by 1 half-hour (-16 -> -15)
        // to give visual breathing room while keeping the timeline firmly in the past.
        val step1 = Timeline.stepPast(progs, cursor!!, now, dir = 1, limit = base - 24 * hour)
        assertEquals(base - 7 * hour, step1)
        shift = Timeline.shiftForCursor(step1, shift, base, windowMin, progStop = base - 6 * hour)
        assertEquals(-15, shift) // [-7.5h .. -5.5h] shows -7h..-6h completely with margin
        cursor = step1

        // Step right onto the next programme (-6h..-5h): scrolls forwards enough to bring the entire 1h show
        // into view, and must NEVER jump to 0 (now).
        val step2 = Timeline.stepPast(progs, cursor!!, now, dir = 1, limit = base - 24 * hour)
        assertEquals(base - 6 * hour, step2)
        shift = Timeline.shiftForCursor(step2, shift, base, windowMin, progStop = base - 5 * hour)
        assertTrue("Shift must remain historical (< 0), got $shift", shift < 0)
        assertEquals(-13, shift) // [-6.5h .. -4.5h] brings the full -6h..-5h programme into view with margin
        cursor = step2

        // Continue stepping forward across multiple consecutive historical pages all the way to -1h.
        val visited = mutableListOf<Long>()
        val shifts = mutableListOf<Int>()
        for (expectedOffset in -5..-1) {
            val next = Timeline.stepPast(progs, cursor!!, now, dir = 1, limit = base - 24 * hour)
            assertEquals(base + expectedOffset * hour, next)
            val prevShift = shift
            val nextStop = base + (expectedOffset + 1) * hour
            shift = Timeline.shiftForCursor(next, shift, base, windowMin, progStop = nextStop)
            assertTrue("Shift must advance monotonically ($prevShift -> $shift)", shift >= prevShift)
            assertTrue("Historical step $expectedOffset must never jump to now (shift=0), got $shift", shift < 0)
            // Verify the entire newly focused programme fits inside the visible viewport [ws, we].
            val ws = base + shift * halfHour
            val we = ws + windowMin * min
            assertTrue("Programme start must be visible in viewport [$ws, $we)", next!! >= ws && next < we)
            assertTrue("Programme end must be visible in viewport [$ws, $we]", nextStop <= we)
            visited += next
            shifts += shift
            cursor = next
        }

        assertEquals(listOf(-5, -4, -3, -2, -1).map { base + it * hour }, visited)
        // One more step right reaches the programme on now (0..+1h), transitioning cleanly out of historical mode.
        assertNull(Timeline.stepPast(progs, cursor!!, now, dir = 1, limit = base - 24 * hour))
    }

    @Test
    fun forwardNavigationAcrossHistoricalGapAdvancesChronologicallyInsteadOfResettingToNow() {
        val base = 10_000 * hour
        val now = base + 15 * min

        // Suppose only programmes from -6h to -4h are currently loaded (e.g., EPG gap or shifted window loading).
        val sparseProgs = listOf(
            prog(base - 6 * hour, base - 5 * hour, "Early 1"),
            prog(base - 5 * hour, base - 4 * hour, "Early 2"),
        )

        // Pressing Right from -5h..-4h must step to -4h, NOT null (now).
        val afterLast = Timeline.stepPast(sparseProgs, base - 5 * hour, now, dir = 1, limit = base - 24 * hour)
        assertEquals(base - 4 * hour, afterLast)

        // Continuing Right through the gap advances in 30-minute increments while still in the past.
        val gapStep1 = Timeline.stepPast(sparseProgs, afterLast!!, now, dir = 1, limit = base - 24 * hour)
        assertEquals(base - 4 * hour + halfHour, gapStep1)

        // Reaching windowStart(now) transitions cleanly to current time (null).
        val atHalfHourBeforeNow = base - halfHour
        assertNull(Timeline.stepPast(emptyList(), atHalfHourBeforeNow, now, dir = 1, limit = base - 24 * hour))
    }

    @Test
    fun uninterruptedNavigationThroughHistoricalCurrentAndFutureProgrammes() {
        val base = 10_000 * hour
        val now = base + 10 * min
        val windowMin = 90 // 1.5-hour viewport (Xcube/Plus/Retro)
        val progs = (-4 until 4).map { offset ->
            prog(base + offset * hour, base + (offset + 1) * hour, "Prog $offset")
        }

        // Start 4 hours back, step forward through historical -> current -> future.
        var inPast = true
        var cursor: Long? = base - 4 * hour
        var shift = Timeline.shiftForCursor(cursor, 0, base, windowMin, alignStart = true)
        assertEquals(-8, shift)

        val timeline = mutableListOf<Long?>()
        repeat(7) {
            if (inPast) {
                val next = Timeline.stepPast(progs, cursor!!, now, dir = 1, limit = base - 24 * hour)
                if (next == null) {
                    inPast = false
                    cursor = null
                    shift = Timeline.shiftForCursor(null, shift, base, windowMin)
                } else {
                    val stop = progs.firstOrNull { it.start == next }?.stop
                    shift = Timeline.shiftForCursor(next, shift, base, windowMin, progStop = stop)
                    cursor = next
                }
            } else {
                val next = Timeline.stepCursor(progs, cursor, now, dir = 1)
                val stop = next?.let { t -> progs.firstOrNull { it.start == t }?.stop }
                shift = Timeline.shiftForCursor(next, shift, base, windowMin, progStop = stop)
                cursor = next
            }
            timeline += cursor
        }

        // Expected chronological progression: -3h, -2h, -1h, null (now: 0..1h), +1h, +2h, +3h.
        assertEquals(
            listOf(
                base - 3 * hour,
                base - 2 * hour,
                base - 1 * hour,
                null,
                base + 1 * hour,
                base + 2 * hour,
                base + 3 * hour,
            ),
            timeline,
        )
        assertFalse(inPast)
        assertTrue("Future shift must be positive, got $shift", shift > 0)
    }

    @Test
    fun inPageForwardAndBackwardNavigationKeepsViewportStationary() {
        val base = 10_000 * hour
        val windowMin = 150 // 2.5 hours (Glass / Liquid Glass)
        val initialShift = -10 // Window [-5h .. -2.5h]

        // Programme starting at -4.5h ending at -4h is completely inside [-5h .. -2.5h].
        assertEquals(
            initialShift,
            Timeline.shiftForCursor(
                to = base - 4 * hour - halfHour,
                currentShift = initialShift,
                base = base,
                windowMin = windowMin,
                progStop = base - 4 * hour,
            ),
        )
        // Programme starting at -3.5h ending at -3h fits completely inside [-5h .. -2.5h] with right margin.
        assertEquals(
            initialShift,
            Timeline.shiftForCursor(
                to = base - 3 * hour - halfHour,
                currentShift = initialShift,
                base = base,
                windowMin = windowMin,
                progStop = base - 3 * hour,
            ),
        )
    }

    @Test
    fun shortProgrammeAtRightEdgeScrollsMinimallyToRevealIt() {
        val base = 10_000 * hour
        val windowMin = 120 // 2-hour window
        val currentShift = -12 // [-6h .. -4h]

        // A 15-minute programme at -4h10m..-3h55m has only 10 minutes inside the window (< 30m) and runs past we.
        val shortStart = base - 4 * hour - 10 * min
        val shortStop = base - 4 * hour + 5 * min
        val shifted = Timeline.shiftForCursor(
            to = shortStart,
            currentShift = currentShift,
            base = base,
            windowMin = windowMin,
            progStop = shortStop,
        )
        // Scrolls by just 1 half-hour (-12 -> -11) so [-5.5h .. -3.5h] reveals the programme completely.
        assertEquals(-11, shifted)
    }

    @Test
    fun explicitReturnToNowResetsShiftToZero() {
        val base = 10_000 * hour
        assertEquals(0, Timeline.shiftForCursor(to = null, currentShift = -24, base = base, windowMin = 120))
        assertEquals(0, Timeline.shiftForCursor(to = null, currentShift = 8, base = base, windowMin = 120))
    }

    @Test
    fun catchUpModeAllowsSteppingOntoCurrentProgrammeStartAndStopsThere() {
        val base = 10_000 * hour
        val now = base + 20 * min
        val progs = listOf(
            prog(base - 2 * hour, base - hour, "Prev 2"),
            prog(base - hour, base, "Prev 1"),
            prog(base, base + hour, "On Now"),
            prog(base + hour, base + 2 * hour, "Next"),
        )
        assertEquals(base, Timeline.stepPast(progs, base - hour, now, dir = 1, limit = base - 24 * hour, current = true))
        assertNull(Timeline.stepPast(progs, base, now, dir = 1, limit = base - 24 * hour, current = true))
    }

    @Test
    fun channelHistoryRemoveDeletesOnlyTargetWithoutDisturbingOrder() {
        val history = ChannelHistory<Long> { it }
        listOf(10L, 20L, 30L, 40L).forEach(history::played)

        history.remove(20L)
        assertEquals(30L, history.step(1))
        assertEquals(10L, history.step(1))
        assertNull(history.step(1))

        // Removing the newest entry preserves the remaining entries and cursor cleanly.
        history.played(40L)
        history.remove(40L)
        val remaining = history.toggleLast(null)
        assertNotNull(remaining)
    }
}
