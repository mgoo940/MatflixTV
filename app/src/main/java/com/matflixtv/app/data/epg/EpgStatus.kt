package com.matflixtv.app.data.epg

import android.content.Context
import com.matflixtv.app.R

import androidx.room.withTransaction
import com.matflixtv.app.data.db.AppDatabase
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Source status after a good import (spec §2.2), e.g. `OK · 12:04 · 229k programmes`. */
fun epgOkStatus(at: Long, programmes: Int, zone: ZoneId): String {
    val time = Instant.ofEpochMilli(at).atZone(zone).format(DateTimeFormatter.ofPattern("HH:mm"))
    val n = if (programmes < 1000) "$programmes" else "${programmes / 1000}k"
    return "OK · $time · $n programmes"
}

/** As [epgOkStatus], in the app's language. Keep the leading "OK" in every translation: [com.matflixtv.app.ui.settings.guideStatus] tells errors apart by it. */
fun epgOkStatus(context: Context, at: Long, programmes: Int, zone: ZoneId): String {
    val time = Instant.ofEpochMilli(at).atZone(zone).format(DateTimeFormatter.ofPattern("HH:mm"))
    val n = if (programmes < 1000) "$programmes" else "${programmes / 1000}k"
    return context.getString(R.string.set_a_epg_ok_status, time, n)
}

fun epgErrorStatus(e: Throwable): String = (e.message ?: e::class.simpleName ?: "Error").take(120)

/** `+1:30`, `-0:15`, `0:00`. */
fun formatOffset(minutes: Int): String {
    val sign = if (minutes > 0) "+" else if (minutes < 0) "-" else ""
    val m = kotlin.math.abs(minutes)
    return "$sign${m / 60}:${"%02d".format(m % 60)}"
}

/** −12:00 to +12:00 in 15-minute steps (spec §5). */
val OFFSET_STEPS = (-720..720 step 15).toList()

/** An offset from the sign and the typed hours and minutes (blank = 0); null if the minutes pass 59 or it passes ±12 hours. */
fun offsetOf(minus: Boolean, hours: String, minutes: String): Int? {
    val h = hours.ifBlank { "0" }.toIntOrNull() ?: return null
    val m = minutes.ifBlank { "0" }.toIntOrNull()?.takeIf { it < 60 } ?: return null
    return ((h * 60 + m) * if (minus) -1 else 1).takeIf { kotlin.math.abs(it) <= 720 }
}

/** Clear guide data: programmes, XMLTV channels and automatic links go; manual links stay. */
suspend fun clearGuide(db: AppDatabase) = db.withTransaction {
    db.programmeDao().deleteAll()
    db.epgDao().deleteAllChannels()
    db.epgDao().deleteAllAutoLinks()
    db.epgDao().clearAllStatus()
}
