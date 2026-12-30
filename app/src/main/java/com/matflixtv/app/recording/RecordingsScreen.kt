package com.matflixtv.app.recording

import androidx.compose.foundation.background
import android.content.Context
import com.matflixtv.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.launch
import com.matflixtv.app.IptvApp
import com.matflixtv.app.ui.ContextMenu
import com.matflixtv.app.ui.FocusBox
import com.matflixtv.app.ui.clockTime
import com.matflixtv.app.ui.dayDate
import com.matflixtv.app.ui.duration
import com.matflixtv.app.ui.onLongOk
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.themeBackground

/** "Sat 15/11 6.00pm · 1h 05m" (length once known). */
fun recordingWhen(r: RecordingEntity): String {
    // Saved from catch-up: when it was on, not when it was saved.
    val start = if (r.fromCatchUp) r.scheduledStart else r.actualStart ?: r.scheduledStart
    val length = if (r.fromCatchUp) r.scheduledEnd - start else r.actualEnd?.let { it - start } ?: (r.scheduledEnd - start).takeIf { r.status == RecStatus.SCHEDULED }
    return "${dayDate(start)} ${clockTime(start)}" + (length?.let { " · ${duration(it)}" } ?: "")
}

fun recordingStatus(context: Context, r: RecordingEntity): String = when (r.status) {
    RecStatus.SCHEDULED -> context.getString(R.string.vod_rec_status_scheduled)
    RecStatus.RECORDING -> if (r.fromCatchUp) context.getString(R.string.vod_rec_status_saving, android.text.format.Formatter.formatShortFileSize(context, r.bytes))
        else context.getString(R.string.vod_rec_status_recording, clockTime(r.scheduledEnd))
    RecStatus.DONE -> ""
    RecStatus.STOPPED -> r.statusReason?.let { recordingReason(context, it) } ?: context.getString(R.string.vod_rec_status_stopped)
    RecStatus.FAILED -> r.statusReason?.let { recordingReason(context, it) } ?: context.getString(R.string.vod_rec_status_failed)
    RecStatus.SKIPPED -> context.getString(R.string.vod_rec_reason_skipped)
    RecStatus.MISSED -> context.getString(R.string.vod_rec_reason_missed)
}

// The reason is stored on the row in English (the tests and the service write it); it's shown translated.
private val FIXED_REASONS = mapOf(
    "Stopped — app was closed" to R.string.vod_rec_reason_app_closed,
    "Missed — the box was off" to R.string.vod_rec_reason_missed,
    "Skipped — you were watching" to R.string.vod_rec_reason_skipped,
    "Channel no longer in the playlist" to R.string.vod_rec_reason_channel_gone,
    "No free connection" to R.string.vod_rec_reason_no_connection,
    "Failed — the recording couldn't start" to R.string.vod_rec_reason_cant_start,
    "Failed — no USB drive found" to R.string.vod_rec_reason_no_usb,
    "Stopped — stream lost" to R.string.vod_rec_reason_stream_lost,
    CANT_RESUME to R.string.vod_rec_reason_cant_resume,
    "Failed — provider refused a second stream" to R.string.vod_rec_reason_second_stream,
    "Stopped — storage full" to R.string.vod_rec_reason_storage_full,
    com.matflixtv.app.player.REC_4K_UNAVAILABLE_REASON to R.string.live_4k_recording_unavailable,
)
private val DRM_REASON = Regex("This channel uses DRM \\((.*)\\) and can't be recorded")
private val UNSUPPORTED_REASON = Regex("This channel can't be recorded \\((.*)\\)")
private val NO_START_REASON = Regex("Failed — the channel didn't start( \\(HTTP (\\d+)\\))?")
private val SAVE_REASON = Regex("Failed — couldn't save to (internal storage|the USB drive|the network share): (.*)")

/** A stored reason in the current language; one with no translation (an error message from the system) is shown as it is. */
fun recordingReason(context: Context, reason: String): String {
    FIXED_REASONS[reason]?.let { return context.getString(it) }
    DRM_REASON.matchEntire(reason)?.let { return context.getString(R.string.vod_rec_reason_drm, it.groupValues[1]) }
    UNSUPPORTED_REASON.matchEntire(reason)?.let { return context.getString(R.string.vod_rec_reason_unsupported, it.groupValues[1]) }
    NO_START_REASON.matchEntire(reason)?.let { m ->
        return if (m.groupValues[2].isEmpty()) context.getString(R.string.vod_rec_reason_no_start)
        else context.getString(R.string.vod_rec_reason_no_start_http, m.groupValues[2])
    }
    SAVE_REASON.matchEntire(reason)?.let { m ->
        val store = when (m.groupValues[1]) { "internal storage" -> R.string.vod_rec_store_internal; "the USB drive" -> R.string.vod_rec_store_usb; else -> R.string.vod_rec_store_smb }
        return context.getString(R.string.vod_rec_reason_cant_save, context.getString(store), m.groupValues[2])
    }
    return reason
}

/** The row last focused, kept across the screen being rebuilt (full-screen playback and back). */
private var lastRow: Long? = null

/** Computes which recording row should receive focus after [removedId] is deleted or cancelled (next, else previous, else null). */
internal fun resolveRecordingFocusAfterRemoval(ids: List<Long>, removedId: Long): Long? {
    val idx = ids.indexOf(removedId)
    if (idx < 0) return ids.firstOrNull()
    return when {
        idx + 1 < ids.size -> ids[idx + 1]
        idx - 1 >= 0 -> ids[idx - 1]
        else -> null
    }
}

internal fun RecordingEntity.playable() = location != null && (status == RecStatus.DONE || status == RecStatus.STOPPED)

/** What a recording's menu offers: [all] = every action (Gamestation's OK), else the hold-OK menu. */
@Composable
fun RecordingMenu(
    r: RecordingEntity,
    all: Boolean,
    onPlay: (RecordingEntity) -> Unit,
    onWillRemove: ((Long) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val c = (LocalContext.current.applicationContext as IptvApp).container
    val scope = c.background // not the menu's own scope: closing the menu would cancel the delete halfway
    var confirm by remember(r.id) { mutableStateOf(false) }
    var times by remember(r.id) { mutableStateOf<RecordingEntity?>(null) }
    times?.let { t -> TimesMenu(t, { n -> times = n; scope.launch { c.recordings.retime(n, n.scheduledStart, n.scheduledEnd) } }) { times = null }; return }
    if (confirm) {
        ContextMenu(stringResource(R.string.vod_rec_delete_q, r.title), listOf(
            stringResource(R.string.vod_rec_delete) to {
                onWillRemove?.invoke(r.id)
                scope.launch { c.recordings.delete(r.id, c::deleteRecordingFile) }
                onDismiss()
            },
            stringResource(R.string.vod_cancel) to onDismiss,
        ), onDismiss)
        return
    }
    val items = buildList {
        if (all && r.playable()) add(stringResource(R.string.vod_rec_play) to { onDismiss(); onPlay(r) })
        when (r.status) {
            RecStatus.SCHEDULED -> {
                add(stringResource(R.string.vod_rec_cancel_recording) to {
                    onWillRemove?.invoke(r.id)
                    scope.launch { c.recordings.cancel(r.id) }
                    onDismiss()
                })
                if (r.serverId == null) add(stringResource(R.string.vod_rec_change_times) to { times = r })
            }
            RecStatus.RECORDING -> add(stringResource(R.string.vod_rec_stop_recording) to {
                if (r.serverId != null) scope.launch { c.recordings.stopOnServer(r) } else c.recordings.stop(r.id); onDismiss() })
            else -> {
                if (r.fromCatchUp && r.status == RecStatus.STOPPED && r.location != null)
                    add(stringResource(R.string.vod_rec_resume) to { scope.launch { c.recordings.resumeDownload(r.id) }; onDismiss() })
                if (r.id > 0) add(stringResource(R.string.vod_rec_delete) to { confirm = true })
            }
        }
    }
    ContextMenu(r.title, items, onDismiss)
}

/** A waiting recording's start and end, 5 minutes at a time; the menu stays open and its title shows the times. */
@Composable
private fun TimesMenu(r: RecordingEntity, onChange: (RecordingEntity) -> Unit, onDismiss: () -> Unit) {
    val step = 5 * 60_000L
    fun by(start: Long, end: Long) = r.copy(scheduledStart = maxOf(r.scheduledStart + start, System.currentTimeMillis()), scheduledEnd = r.scheduledEnd + end)
        .let { if (it.scheduledEnd - it.scheduledStart >= step) onChange(it) }
    ContextMenu("${r.title} · ${clockTime(r.scheduledStart)}–${clockTime(r.scheduledEnd)}", listOf(
        stringResource(R.string.vod_rec_start_earlier) to { by(-step, 0) }, stringResource(R.string.vod_rec_start_later) to { by(step, 0) },
        stringResource(R.string.vod_rec_end_earlier) to { by(0, -step) }, stringResource(R.string.vod_rec_end_later) to { by(0, step) },
    ), onDismiss)
}

/** The box's own recordings, plus (#155) those other boxes saved to the same share: no database row here, so they play but can't be deleted from here. */
@Composable
fun rememberRecordingRows(): List<RecordingEntity>? {
    val c = (LocalContext.current.applicationContext as IptvApp).container
    val own by remember { c.recordings.observe() }.collectAsState(null)
    val deletedKeysList by remember { c.db.deletedRecordingDao().observeKeys() }.collectAsState(emptyList())
    val deletedKeys = remember(deletedKeysList) { deletedKeysList.toHashSet() }
    val settings by remember { c.settings.settings }.collectAsState(null)
    val others by androidx.compose.runtime.produceState(emptyList<RecordingEntity>(), settings?.recordTo, settings?.let(c::smbSettings)) {
        val s = settings?.takeIf { it.recordTo == RecStorage.SMB }?.let(c::smbSettings)?.takeIf { it.complete }
        val store = s?.let(::SmbStore)
        if (store == null) { value = emptyList(); return@produceState }
        val names = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { store.listTs() }
        // The names first; the details (one small file each) when they're read.
        fun rows(info: Map<String, RecordingInfo>) =
            names.mapIndexedNotNull { i, n -> parseRecordingName(n)?.let { (ch, t, at) ->
                RecordingEntity(id = -(i + 1L), providerId = 0, channelId = null, channelName = ch, channelLogo = null, title = info[n]?.title ?: t, description = info[n]?.description, episodeNum = info[n]?.episode,
                    scheduledStart = at, scheduledEnd = at, programmeStart = null, status = RecStatus.DONE, storage = RecStorage.SMB, location = store.locationOf(n))
            } }
        value = rows(emptyMap())
        value = rows(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { store.readInfos(names) })
    }
    return own?.let { list ->
        val mine = list.mapNotNull { it.location }.toSet()
        val (top, done) = list.partition { it.status == RecStatus.SCHEDULED || it.status == RecStatus.RECORDING }
        val visibleOthers = others.filter { row ->
            val loc = row.location
            loc != null && loc !in mine && recordingLocationKey(loc) !in deletedKeys
        }
        top + (done + visibleOthers).sortedByDescending { it.actualStart ?: it.scheduledStart }
    }
}

/**
 * The Recordings tab: scheduled first, then finished newest first. OK plays (or offers Cancel / Stop), hold OK → Delete.
 * [nav] (Celestial Glass, Plus, Liquid Glass) draws the theme's background and menu above the list; without it the list
 * sits inside the theme's own frame (Retro, Xcube). [firstModifier] goes on the first row (Xcube's blade card).
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun RecordingsScreen(nav: (@Composable () -> Unit)?, onPlay: (RecordingEntity) -> Unit, firstModifier: Modifier = Modifier, textColor: Color = Color.White) {
    val c = (LocalContext.current.applicationContext as IptvApp).container
    val rows = rememberRecordingRows()
    androidx.compose.runtime.LaunchedEffect(Unit) { c.background.launch { c.recordings.server?.syncAll() } } // Dispatcharr's own list, fresh
    val colors = LocalTheme.current.colors
    var menu by remember { mutableStateOf<Pair<RecordingEntity, Boolean>?>(null) }
    var rules by remember { mutableStateOf(false) }
    val over = remember(rows) { c.recordings.over(rows.orEmpty()) }
    // Back from playing a recording lands on its row again; initial open focuses the first available recording.
    val rowFocus = remember { mutableMapOf<Long, androidx.compose.ui.focus.FocusRequester>() }
    val rulesFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    var initialFocused by remember { mutableStateOf(false) }
    // Pending focus restoration target after deleting/cancelling a row: Long.MIN_VALUE = focus rules button.
    var pendingFocusAfterDelete by remember { mutableStateOf<Pair<Long, Long?>?>(null) }
    androidx.compose.runtime.LaunchedEffect(rows, menu) {
        val list = rows ?: return@LaunchedEffect
        if (menu != null) return@LaunchedEffect
        val pending = pendingFocusAfterDelete
        if (pending != null) {
            val (removedId, targetId) = pending
            if (list.none { it.id == removedId }) {
                pendingFocusAfterDelete = null
                androidx.compose.runtime.withFrameNanos { }
                val fallbackTarget = targetId?.takeIf { id -> list.any { it.id == id } } ?: list.firstOrNull()?.id
                lastRow = fallbackTarget
                val req = fallbackTarget?.let { rowFocus[it] } ?: rulesFocus
                runCatching { req.requestFocus() }
                return@LaunchedEffect
            }
        }
        if (!initialFocused) {
            initialFocused = true
            androidx.compose.runtime.withFrameNanos { }
            val targetId = lastRow?.takeIf { id -> list.any { it.id == id } } ?: list.firstOrNull()?.id
            val req = targetId?.let { rowFocus[it] } ?: rulesFocus
            runCatching { req.requestFocus() }
        }
    }
    Box(if (nav != null) Modifier.fillMaxSize().themeBackground(colors.vodBg) else Modifier.fillMaxSize()) {
        Column(Modifier.padding(if (nav != null) androidx.compose.foundation.layout.PaddingValues(start = 50.dp, end = 50.dp, top = 22.dp) else androidx.compose.foundation.layout.PaddingValues(0.dp))) {
            nav?.invoke()
            val list = rows
            // Entering the list (Down from the menu) lands on a row: the last one used, else the first available recording.
            val enterRow = (lastRow?.takeIf { id -> list.orEmpty().any { it.id == id } } ?: list?.firstOrNull()?.id)?.let { rowFocus[it] } ?: rulesFocus
            LazyColumn(Modifier.padding(top = if (nav != null) 24.dp else 8.dp)
                .focusProperties { enter = { enterRow } }.focusGroup(),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (list != null) item(key = "rules") {
                    FocusBox(
                        onClick = { rules = true },
                        modifier = firstModifier
                            .focusRequester(rulesFocus)
                            .testTag("recordings_rules_button"),
                    ) { f ->
                        Text(stringResource(R.string.vod_rule_title), fontSize = 16.sp, color = if (f) colors.onFocus else textColor,
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (f) colors.focus else colors.cell).padding(horizontal = 16.dp, vertical = 10.dp))
                    }
                }
                if (list != null && list.isEmpty()) item(key = "none") { Text(stringResource(R.string.vod_rec_none_guide), fontSize = 16.sp, color = textColor, modifier = Modifier.padding(14.dp)) }
                val waiting = list.orEmpty().count { it.status == RecStatus.SCHEDULED || it.status == RecStatus.RECORDING }
                itemsIndexed(list.orEmpty(), key = { _, r -> r.id }) { i, r ->
                    if (i == 0 || i == waiting) Text(stringResource(if (i < waiting) R.string.vod_rec_h_scheduled else R.string.vod_rec_h_recorded), fontSize = 14.sp,
                        color = textColor.copy(alpha = .75f), modifier = Modifier.padding(start = 16.dp, top = 10.dp, bottom = 4.dp))
                    FocusBox(
                        onClick = { if (r.playable()) onPlay(r) else menu = r to false },
                        modifier = Modifier
                            .focusRequester(rowFocus.getOrPut(r.id) { androidx.compose.ui.focus.FocusRequester() })
                            .testTag("recording_row_${r.id}")
                            .onLongOk { if (r.id > 0) menu = r to false },
                        onFocused = { lastRow = r.id },
                    ) { f -> RecordingRow(r, f, textColor, r.id in over) }
                }
            }
        }
    }
    if (rules) RecordRulesMenu { rules = false }
    menu?.let { (r, all) ->
        RecordingMenu(
            r = r,
            all = all,
            onPlay = onPlay,
            onWillRemove = { removedId ->
                val targetId = resolveRecordingFocusAfterRemoval(rows.orEmpty().map { it.id }, removedId)
                lastRow = targetId
                pendingFocusAfterDelete = removedId to targetId
            },
            onDismiss = { menu = null },
        )
    }
}

@Composable
private fun RecordingRow(r: RecordingEntity, f: Boolean, textColor: Color, over: Boolean) {
    val colors = LocalTheme.current.colors
    val fg = if (f) colors.onFocus else textColor
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (f) colors.focus else colors.cell).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(64.dp, 40.dp), contentAlignment = Alignment.Center) {
            if (r.channelLogo != null) coil.compose.AsyncImage(r.channelLogo, null, Modifier.fillMaxSize())
            else Text(r.channelName.take(3), fontSize = 13.sp, color = fg, maxLines = 1)
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(r.title, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${r.channelName} · ${recordingWhen(r)}", fontSize = 12.sp, color = fg.copy(alpha = .75f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            // Which episode it is (#219); the highlighted one shows more of it.
            val about = listOfNotNull(r.episodeNum?.let(::episodeLabel), r.description).filter { it.isNotBlank() }.joinToString(" · ")
            if (about.isNotEmpty()) Text(about, fontSize = 12.sp, lineHeight = 16.sp, color = fg.copy(alpha = .75f), maxLines = if (f) 4 else 1, overflow = TextOverflow.Ellipsis)
            if (over) Text(stringResource(R.string.vod_rec_over_limit), fontSize = 12.sp, color = if (f) fg else Color(0xFFE5A00D), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        val status = recordingStatus(LocalContext.current, r)
        if (status.isNotEmpty()) {
            Spacer(Modifier.width(12.dp))
            Text(status, fontSize = 13.sp, color = if (r.status == RecStatus.RECORDING) Color(0xFFE53935) else fg.copy(alpha = .85f), maxLines = 1)
        }
    }
}
