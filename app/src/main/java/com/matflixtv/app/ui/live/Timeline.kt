package com.matflixtv.app.ui.live

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.floor

/** Offset from the window start and visible length, both in whole minutes. */
data class Span(val offsetMin: Int, val lengthMin: Int)

object Timeline {
    /** Row to focus when the guide (re)appears: the channel last focused, if it's in this list. */
    fun rowFor(channelIds: List<Long>, focusedId: Long?): Int = channelIds.indexOf(focusedId).coerceAtLeast(0)

    private const val MIN = 60_000L
    private const val HALF_HOUR = 30 * MIN

    /** Small visual right-edge breathing room (in minutes) so highlighted programmes do not hug the screen edge. */
    const val DEFAULT_EDGE_MARGIN_MIN = 5

    private val dayFormatters = ConcurrentHashMap<Locale, Pair<DateTimeFormatter, DateTimeFormatter>>()

    fun windowStart(now: Long) = now - now % HALF_HOUR

    /**
     * Date-aware top-left EPG header label for the visible timeline's starting timestamp [windowStartMs]
     * relative to [nowMs] in [zone] and [locale]:
     * - Current day: [todayLabel] ("Today")
     * - Following day: [tomorrowLabel] ("Tomorrow")
     * - Previous day: [yesterdayLabel] ("Yesterday")
     * - Other dates within seven days (2..6 days away in either direction): full weekday name (e.g. "Thursday")
     * - Dates seven or more days away: full weekday and abbreviated date (e.g. "Tuesday 12 Jan")
     */
    fun dayLabel(
        windowStartMs: Long,
        nowMs: Long,
        todayLabel: String,
        tomorrowLabel: String,
        yesterdayLabel: String,
        zone: ZoneId = ZoneId.systemDefault(),
        locale: Locale = com.matflixtv.app.ui.namesLocale,
    ): String {
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val target = Instant.ofEpochMilli(windowStartMs).atZone(zone).toLocalDate()
        val dayDiff = ChronoUnit.DAYS.between(today, target)
        return when {
            dayDiff == 0L -> todayLabel
            dayDiff == 1L -> tomorrowLabel
            dayDiff == -1L -> yesterdayLabel
            else -> {
                val (weekdayFmt, weekdayDateFmt) = dayFormatters.computeIfAbsent(locale) {
                    DateTimeFormatter.ofPattern("EEEE", it) to DateTimeFormatter.ofPattern("EEEE d MMM", it)
                }
                val raw = if (abs(dayDiff) < 7L) weekdayFmt.format(target) else weekdayDateFmt.format(target)
                raw.replaceFirstChar { ch -> if (ch.isLowerCase()) ch.titlecase(locale) else ch.toString() }
            }
        }
    }

    /**
     * Actual visible timeline duration (in whole minutes) inside a grid of measured pixel width [availableWidthPx],
     * accounting for the [channelColPx] column, [dpPerMinPx] horizontal scale, and theme [styleWindowMin].
     */
    fun visibleWindowMinutes(
        styleWindowMin: Int,
        availableWidthPx: Float,
        channelColPx: Float,
        dpPerMinPx: Float,
    ): Int {
        val safeStyle = styleWindowMin.coerceAtLeast(30)
        if (availableWidthPx <= 0f || dpPerMinPx <= 0f) return safeStyle
        val programmeAreaPx = availableWidthPx - channelColPx.coerceAtLeast(0f)
        if (programmeAreaPx <= 0f) return 30
        val fitMin = floor((programmeAreaPx / dpPerMinPx).toDouble()).toInt()
        return minOf(safeStyle, fitMin).coerceAtLeast(30)
    }

    fun span(start: Long, stop: Long, from: Long, to: Long): Span? {
        val s = maxOf(start, from)
        val e = minOf(stop, to)
        if (e <= s) return null
        return Span(((s - from) / MIN).toInt(), ((e - s) / MIN).toInt())
    }

    /**
     * The guide's highlighted programme after Right ([dir] 1) or Left (-1) on a row: the start of the next/previous
     * programme, null = the one on now. Returns [at] itself when it can't move (Left on now). A row without guide steps
     * by half-hours.
     */
    fun stepCursor(progs: List<com.matflixtv.app.data.repo.GuideProgramme>, at: Long?, now: Long, dir: Int): Long? {
        val t = at?.takeIf { it > now } ?: now
        val cur = progs.firstOrNull { it.start <= t && t < it.stop }
        if (dir > 0) return cur?.stop ?: progs.firstOrNull { it.start > t }?.start ?: (windowStart(t) + HALF_HOUR)
        if (at == null || t == now) return at
        val from = cur?.start ?: t
        val to = progs.lastOrNull { it.stop <= from }?.start ?: (windowStart(from - 1))
        return to.takeIf { it > now }
    }

    /** The highlighted time: [cursor] when it is later than now or in the [past] (catch-up), else now. */
    fun cursorAt(cursor: Long?, now: Long, past: Boolean): Long = cursor?.takeIf { past || it > now } ?: now

    /**
     * Left/Right among past programmes (catch-up): the start of the previous/next one. Left stays on [at] when the one
     * before starts before [limit] (or isn't known); null = Right reached the programme on now.
     *
     * When stepping forward ([dir] > 0) and no later programme is currently loaded in [progs] (for example across an
     * EPG gap or while the shifted window is loading), advance chronologically in half-hour steps rather than
     * prematurely jumping back to [now] while still in historical time.
     */
    fun stepPast(progs: List<com.matflixtv.app.data.repo.GuideProgramme>, at: Long, now: Long, dir: Int, limit: Long, current: Boolean = false): Long? {
        val cur = progs.firstOrNull { it.start <= at && at < it.stop }
        if (dir > 0) {
            val next = progs.firstOrNull { it.start >= (cur?.stop ?: (at + 1)) }
            if (next != null) {
                // [current]: Catch-Up TV goes on to the programme on now, to watch it from the start (user, 15 Dec).
                return next.start.takeIf { next.stop <= now || current && next.start < now }
            }
            val after = cur?.stop ?: (windowStart(at) + HALF_HOUR)
            return after.takeIf { it > at && it < windowStart(now) }
        }
        return progs.lastOrNull { it.stop <= (cur?.start ?: at) && it.start >= limit }?.start ?: at
    }

    /**
     * Computes the guide's half-hour [timeShift] needed to keep the highlighted programme (`[to, progStop)`)
     * fully visible within a [windowMin]-minute viewport anchored at [base] (`windowStart(now)`).
     *
     * - Returns `0` when [to] is `null` (Return to Now).
     * - When [alignStart] is true (explicit day jump), aligns the viewport start to [to].
     * - For programmes equal to or longer than the visible timeline, aligns their start with the left-hand side
     *   of the programme grid so the title remains readable and as much of the programme as possible is shown.
     * - When [to] falls before the visible window, scrolls backwards to align the programme start into view.
     * - When [progStop] extends past the visible right edge (minus a small [marginMin] visual breathing margin),
     *   scrolls forwards minimally to bring the full programme into view without ever clipping [to] off the left edge
     *   or jumping ahead to current time during historical browsing.
     * - Otherwise keeps [currentShift] unchanged so in-page navigation does not shift the timeline unnecessarily.
     */
    fun shiftForCursor(
        to: Long?,
        currentShift: Int,
        base: Long,
        windowMin: Int,
        progStop: Long? = null,
        alignStart: Boolean = false,
        marginMin: Int = DEFAULT_EDGE_MARGIN_MIN,
    ): Int {
        if (to == null) return 0
        val startShift = Math.floorDiv(to - base, HALF_HOUR).toInt()
        if (alignStart) return startShift
        val windowMs = windowMin.coerceAtLeast(30) * MIN
        val stop = progStop?.takeIf { it > to } ?: (to + HALF_HOUR)
        val duration = stop - to
        if (duration >= windowMs) return startShift
        val ws = base + currentShift * HALF_HOUR
        val we = ws + windowMs
        if (to < ws) return startShift
        val rightMargin = minOf(marginMin.coerceAtLeast(0) * MIN, (windowMs - duration).coerceAtLeast(0L))
        if (stop > we - rightMargin) {
            val minWs = stop + rightMargin - windowMs
            val neededShift = Math.floorDiv(minWs - base + HALF_HOUR - 1, HALF_HOUR).toInt()
            return minOf(neededShift, startShift)
        }
        return currentShift
    }
}

enum class OkAction { PREVIEW, FULL_SCREEN }

/** Spec §4.1: without autoplay, OK previews a channel and a second OK on the previewing one goes full screen; [okFullScreen] (#97) skips the preview. */
fun okAction(autoplayOnScroll: Boolean, previewingId: Long?, channelId: Long, okFullScreen: Boolean = false): OkAction =
    if (autoplayOnScroll || okFullScreen || previewingId == channelId) OkAction.FULL_SCREEN else OkAction.PREVIEW

/** Channel [delta] places from [currentId] in [ids], wrapping at the ends; a channel not in the list zaps to the first. */
fun zap(ids: List<Long>, currentId: Long, delta: Int): Long? {
    if (ids.isEmpty()) return null
    val i = ids.indexOf(currentId)
    if (i < 0) return ids.first()
    return ids[Math.floorMod(i + delta, ids.size)]
}

/** Zapping through Recently watched must not record recents: that would reorder the list being zapped and Down would bounce. */
fun zapRecordsRecent(entry: com.matflixtv.app.data.repo.RailEntry?): Boolean = entry != com.matflixtv.app.data.repo.RailEntry.Recent

/** Channels watched, oldest first (newest 20), and the one being viewed while stepping back through them. */
class ChannelHistory<T>(private val max: Int = 20, private val key: (T) -> Any) {
    private val list = ArrayList<T>()
    private var at = -1

    /** [ch] started playing. The one stepped to (or already newest) changes nothing; anything else moves to the newest end. */
    fun played(ch: T) {
        if (at in list.indices && key(list[at]) == key(ch)) return
        list.removeAll { key(it) == key(ch) }
        list.add(ch)
        if (list.size > max) list.removeAt(0)
        at = list.lastIndex
    }

    /** Removes a single channel from history without disturbing the remaining entries or current playback. */
    fun remove(ch: T) {
        val idx = list.indexOfFirst { key(it) == key(ch) }
        if (idx < 0) return
        list.removeAt(idx)
        at = when {
            list.isEmpty() -> -1
            idx < at -> at - 1
            at > list.lastIndex -> list.lastIndex
            else -> at
        }
    }

    /** [dir] 1 = one older, -1 = one newer; null at either end. */
    fun step(dir: Int): T? {
        val to = at - dir
        if (to !in list.indices) return null
        at = to
        return list[to]
    }

    /** Toggles between the two most recently watched channels, moving the target to the newest end. */
    fun toggleLast(current: T?): T? {
        if (list.size < 2) return null
        val curKey = current?.let(key)
        val newest = list.last()
        val previous = list[list.lastIndex - 1]
        val target = when {
            curKey == null || curKey == key(newest) -> previous
            else -> newest
        }
        list.removeAll { key(it) == key(target) }
        list.add(target)
        at = list.lastIndex
        return target
    }

    fun clear() { list.clear(); at = -1 }
}
