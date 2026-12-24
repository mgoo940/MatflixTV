package com.matflixtv.app.data.source

import java.util.TimeZone

/**
 * The zone catch-up start times are written in. Panels often name one zone and keep their clock in another (a UK provider
 * said Europe/London, its archive ran an hour ahead): [timeNow] (the panel's local clock) against [timestampNow] (Unix s)
 * gives the real offset. The named zone is kept when it agrees (it knows summer time for past days), else a fixed offset.
 */
fun serverZone(name: String?, timeNow: String?, timestampNow: Long?): TimeZone? {
    val named = name?.takeIf { it in TimeZone.getAvailableIDs() }?.let(TimeZone::getTimeZone)
    val local = timeNow?.let { runCatching { java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(it)?.time }.getOrNull() }
    if (local == null || timestampNow == null) return named
    val offset = Math.round((local - timestampNow * 1000).toDouble() / 900_000).toInt() * 900_000 // to the quarter hour
    if (named != null && named.getOffset(timestampNow * 1000) == offset) return named
    val m = Math.abs(offset) / 60_000
    return TimeZone.getTimeZone("GMT%s%02d:%02d".format(java.util.Locale.US, if (offset < 0) "-" else "+", m / 60, m % 60)) // fixed: no other zone's summer time
}
