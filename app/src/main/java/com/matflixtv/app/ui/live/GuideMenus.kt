package com.matflixtv.app.ui.live

import androidx.compose.foundation.layout.fillMaxSize
import com.matflixtv.app.ui.hasCatchUp
import androidx.compose.ui.res.stringResource
import com.matflixtv.app.R

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import com.matflixtv.app.data.db.SortBy
import com.matflixtv.app.data.catalogue.displayName
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.epg.formatOffset
import com.matflixtv.app.data.repo.RailEntry
import com.matflixtv.app.ui.ContextMenu
import com.matflixtv.app.ui.TextPrompt

internal sealed interface GuideMenu {
    data class Channel(val ch: ChannelEntity) : GuideMenu
    data class AddTo(val ch: ChannelEntity) : GuideMenu
    data class NewGroup(val ch: ChannelEntity) : GuideMenu
    /** Category menu › Copy channels to (#104): one of your categories, or a new one. */
    data class CopyTo(val cat: CategoryEntity) : GuideMenu
    data class CopyToNew(val cat: CategoryEntity) : GuideMenu
    data class RenameCategory(val cat: CategoryEntity) : GuideMenu
    data class Rename(val ch: ChannelEntity) : GuideMenu
    data class ChangeNumber(val ch: ChannelEntity) : GuideMenu
    /** [n] is shown by [holder]: Confirm gives it to [ch] and moves [holder] to [to]. */
    data class NumberTaken(val ch: ChannelEntity, val n: Int, val holder: ChannelEntity, val to: Int) : GuideMenu
    data class ChangeLogo(val ch: ChannelEntity) : GuideMenu
    data class UseGuideFrom(val ch: ChannelEntity) : GuideMenu
    data class RecordLater(val ch: ChannelEntity) : GuideMenu
    /** Channel menu › Recording: record now (or stop), record a later programme. */
    data class Recording(val ch: ChannelEntity) : GuideMenu
    /** Channel menu › View merged channels: the channels playing through this one. */
    data class Merged(val ch: ChannelEntity) : GuideMenu
    /** Channel menu › Merge options: merge channel, view merged channels, unmerge all. */
    data class MergeOptions(val ch: ChannelEntity) : GuideMenu
    /** Channel menu › Guide options: use guide from, guide time offset. */
    data class GuideOptions(val ch: ChannelEntity) : GuideMenu
    /** The channel's past programmes still in its catch-up window; picking one plays it. */
    data class CatchUp(val ch: ChannelEntity) : GuideMenu
    data class EpgOffset(val ch: ChannelEntity) : GuideMenu
    /** Long OK on a past programme: jump to a day of the archive (or the channel's usual menu). */
    data class PickDay(val ch: ChannelEntity, val windowMin: Int) : GuideMenu
    /** The full-screen overlay's Settings card: subtitles, record, favourite, add to category. */
    data class Player(val ch: ChannelEntity) : GuideMenu
    /** Player menu › Audio sync: this channel's own, or Settings' (user, 26 Nov). */
    data class AudioSync(val ch: ChannelEntity) : GuideMenu
    /** #198 Player menu › Audio / Subtitle track: [type] is a Media3 track type. */
    data class Tracks(val ch: ChannelEntity, val type: Int) : GuideMenu
    /** #212 Player menu › Source: which of a merged channel's sources plays. */
    data class Source(val ch: ChannelEntity) : GuideMenu
    /** #221 Player menu › Sleep timer. */
    data object Sleep : GuideMenu
    /** OK on a later programme highlighted in the guide. */
    data class Programme(val ch: ChannelEntity, val p: com.matflixtv.app.data.repo.GuideProgramme) : GuideMenu
    /** Record every new episode of [title] (#219): on this channel or on any. */
    data class Series(val ch: ChannelEntity, val title: String) : GuideMenu
    /** Record at a set time, without the guide (#219): the start first, then how long. */
    data class Timed(val ch: ChannelEntity, val start: Long?) : GuideMenu
    /** A programme in the Catch-up list, with recording on: watch it or save it (#103). */
    data class Aired(val ch: ChannelEntity, val p: com.matflixtv.app.data.repo.GuideProgramme) : GuideMenu
    data class CancelRecording(val ch: ChannelEntity, val p: com.matflixtv.app.data.repo.GuideProgramme) : GuideMenu
    /** [horizontal]: Celestial Plus tabs, so the steps read left/right. */
    data class Category(val cat: CategoryEntity, val horizontal: Boolean = false) : GuideMenu
    /** One of your categories (rename, delete and priority stay in Settings). */
    data class Group(val g: com.matflixtv.app.data.db.CustomGroupEntity, val horizontal: Boolean = false) : GuideMenu
    data object Favourites : GuideMenu
    /** Sort by: Playlist and A–Z switches, and Sort A–Z once. */
    data class Sort(val entry: RailEntry) : GuideMenu
    /** Move chosen in a list that isn't sorted Manually: confirm the switch first. */
    data class ToManual(val ch: ChannelEntity, val entry: RailEntry) : GuideMenu
}

/** The long-press menus of a channel row and a rail category, shared by every theme. */
@Composable
fun GuideMenus(vm: LiveViewModel, state: GuideState) {
    val notice = state.notice
    if (notice != null) {
        androidx.compose.runtime.LaunchedEffect(notice) {
            kotlinx.coroutines.delay(2_200)
            if (state.notice == notice) state.notice = null
        }
        androidx.compose.ui.window.Popup(alignment = androidx.compose.ui.Alignment.BottomCenter) {
            com.matflixtv.app.ui.InfoBar(notice, Modifier.padding(bottom = 40.dp))
        }
    }
    val m = state.menu ?: return
    val logoSource by vm.logoSource.collectAsState()
    val ch = (m as? GuideMenu.Channel)?.ch ?: (m as? GuideMenu.Player)?.ch
    androidx.compose.runtime.CompositionLocalProvider(com.matflixtv.app.ui.LocalMenuIcon provides ch?.let { c -> { com.matflixtv.app.ui.ChannelLogo(c, logoSource, androidx.compose.ui.Modifier.fillMaxSize(), fontSize = 11.sp) } }) {
        GuideMenusFor(vm, state, m)
    }
}

@Composable
private fun GuideMenusFor(vm: LiveViewModel, state: GuideState, m: GuideMenu) {
    val strip by vm.strip.collectAsState()
    val entry by vm.entry.collectAsState()
    val favourites by vm.favouriteIds.collectAsState()
    val groups by vm.groups.collectAsState()
    val rail by vm.rail.collectAsState()
    val recordingOn by vm.recordingOn.collectAsState()
    val recordingOnChannel by vm.recordingOnChannel.collectAsState()
    val marks by vm.marks.collectAsState()
    val reminders by vm.reminders.collectAsState()
    when (m) {
        is GuideMenu.Channel -> {
            // Items opening another menu (a ›): Add to category, Recording, Catch-up, Guide options, Merge options, Change logo.
            val more = setOf(R.string.live_menu_add_to_category, R.string.live_menu_recording, R.string.live_menu_catchup, R.string.live_menu_guide_options,
                R.string.live_menu_merge_options, R.string.live_menu_change_logo).map { stringResource(it) }.toSet()
            ContextMenu(m.ch.displayName(strip), buildList {
            val fav = m.ch.id in favourites
            add((if (fav) stringResource(R.string.live_menu_fav_remove) else stringResource(R.string.live_menu_fav_add)) to {
                if (fav && entry == RailEntry.Favourites) state.refocusOnChange = true
                vm.toggleFavourite(m.ch); state.menu = null
            })
            add(stringResource(R.string.live_menu_add_to_category) to { state.menu = GuideMenu.AddTo(m.ch) })
            (entry as? RailEntry.Custom)?.let { e ->
                add(stringResource(R.string.live_menu_remove_from_group, e.group.name) to { state.refocusOnChange = true; vm.removeFromGroup(m.ch, e.group.id); state.menu = null })
            }
            if (entry == RailEntry.Recent) {
                val removedNotice = stringResource(R.string.live_removed_channel_history)
                add(stringResource(R.string.live_menu_remove_channel_history) to {
                    state.refocusOnChange = true
                    vm.removeRecent(m.ch)
                    state.notice = removedNotice
                    state.menu = null
                })
            }
            if (recordingOn) add(stringResource(R.string.live_menu_recording) to { state.menu = GuideMenu.Recording(m.ch) })
            if (m.ch.hasCatchUp) add(stringResource(R.string.live_menu_from_start) to { state.menu = null; vm.jumpBack(m.ch, fromStart = true) }) // #140
            if (m.ch.hasCatchUp) add(stringResource(R.string.live_menu_catchup) to { state.menu = GuideMenu.CatchUp(m.ch) })
            if (vm.settings.value.externalPlayer && m.ch.drmType == null) add(stringResource(R.string.set_b_external_player) to { vm.openExternally(m.ch); state.menu = null })
            add(stringResource(R.string.live_menu_guide_options) to { state.menu = GuideMenu.GuideOptions(m.ch) })
            if (state.hasGrid || m.ch.mergeHead) add(stringResource(R.string.live_menu_merge_options) to { state.menu = GuideMenu.MergeOptions(m.ch) })
            add(stringResource(R.string.live_menu_change_logo) to { state.menu = GuideMenu.ChangeLogo(m.ch) })
            add(stringResource(R.string.live_menu_change_number) to { state.menu = GuideMenu.ChangeNumber(m.ch) })
            if (vm.settings.value.parentalOn) add(stringResource(if (m.ch.parentalLock) R.string.live_menu_parental_off else R.string.live_menu_parental_on) to {
                vm.setChannelLock(m.ch, !m.ch.parentalLock); state.menu = null })
            // Picks the channel up in place, as categories move: arrows carry it, OK drops, Back cancels.
            if (state.hasGrid && entry != null && entry != RailEntry.Recent && entry != RailEntry.CatchUp && entry !is RailEntry.Genres) add(stringResource(R.string.live_menu_move) to {
                if (vm.selectedSort.value == SortBy.MANUAL) { state.rowMove = RowMove(m.ch, vm.channels.value); state.menu = null } else entry?.let { state.menu = GuideMenu.ToManual(m.ch, it) }
            })
            add(stringResource(R.string.live_menu_rename) to { state.menu = GuideMenu.Rename(m.ch) })
            add(stringResource(R.string.live_menu_hide) to { state.refocusOnChange = true; vm.hide(m.ch); state.menu = null })
            }, 0, more) { state.menu = null }
        }
        is GuideMenu.MergeOptions -> {
            val merged by androidx.compose.runtime.produceState(0, m.ch.id, m.ch.mergeHead) { value = if (m.ch.mergeHead) vm.mergedMembers(m.ch).size else 0 }
            com.matflixtv.app.ui.MenuFrame(stringResource(R.string.live_menu_merge_options_title, m.ch.displayName(strip)), { state.menu = GuideMenu.Channel(m.ch) }) { first ->
                // Lights the channel gold: arrows pick the channel to merge it into, OK merges, Back cancels.
                // Greyed on a channel that others are merged into: merging it would nest merges.
                if (state.hasGrid) com.matflixtv.app.ui.MenuItem(stringResource(R.string.live_menu_merge), Modifier.focusRequester(first), enabled = !m.ch.mergeHead) { state.rowMerge = RowMerge(m.ch); state.menu = null }
                if (merged > 0) com.matflixtv.app.ui.MenuItem(stringResource(R.string.live_menu_view_merged, merged), Modifier) { state.menu = GuideMenu.Merged(m.ch) }
                if (m.ch.mergeHead) com.matflixtv.app.ui.MenuItem(stringResource(R.string.live_menu_unmerge), if (state.hasGrid) Modifier else Modifier.focusRequester(first)) { vm.unmerge(m.ch); state.menu = null }
            }
        }
        is GuideMenu.Merged -> MergedChannelsMenu(m.ch, strip, { vm.mergedMembers(m.ch) }, { c, on -> vm.setMerged(c, m.ch, on) }) { state.menu = GuideMenu.MergeOptions(m.ch) }
        is GuideMenu.Player -> {
            val subtitles = vm.settings.collectAsState().value.liveSubtitlesOn
            ContextMenu(m.ch.displayName(strip), buildList {
                // Stays open: the label shows the new state.
                val stats = vm.player.showStats.collectAsState().value
                add(stringResource(if (stats) R.string.live_menu_stats_on else R.string.live_menu_stats_off) to { vm.player.showStats.value = !stats }) // #139
                add((if (subtitles) stringResource(R.string.live_menu_subtitles_on) else stringResource(R.string.live_menu_subtitles_off)) to { vm.setLiveSubtitles(!subtitles) })
                // #198: only when the stream has a choice.
                vm.player.trackChoices(androidx.media3.common.C.TRACK_TYPE_AUDIO).takeIf { it.size > 1 }?.let { l ->
                    add(stringResource(R.string.live_menu_audio_track, l.firstOrNull { it.selected }?.label.orEmpty()) to { state.menu = GuideMenu.Tracks(m.ch, androidx.media3.common.C.TRACK_TYPE_AUDIO) }) }
                if (subtitles) vm.player.trackChoices(androidx.media3.common.C.TRACK_TYPE_TEXT).takeIf { it.size > 1 }?.let { l ->
                    add(stringResource(R.string.live_menu_subtitle_track, l.firstOrNull { it.selected }?.label.orEmpty()) to { state.menu = GuideMenu.Tracks(m.ch, androidx.media3.common.C.TRACK_TYPE_TEXT) }) }
                // Steps Auto → 16:9 → 4:3 → Fill; global and remembered.
                val aspect = vm.settings.collectAsState().value.videoAspect
                add(stringResource(R.string.live_menu_aspect, stringResource(aspect.labelRes)) to { vm.setVideoAspect(com.matflixtv.app.data.settings.VideoAspect.entries.let { it[(aspect.ordinal + 1) % it.size] }) })
                if (recordingOn) {
                    val rec = recordingOnChannel[m.ch.id]
                    if (rec != null) add(stringResource(R.string.live_menu_stop_recording) to { vm.stopRecording(rec); state.menu = null })
                    else add(stringResource(R.string.live_menu_record_now) to { vm.recordNow(m.ch); state.menu = null })
                }
                if (m.ch.hasCatchUp) add(stringResource(R.string.live_menu_from_start) to { state.menu = null; vm.jumpBack(m.ch, fromStart = true) }) // #140
                if (m.ch.hasCatchUp) add(stringResource(R.string.live_menu_catchup) to { state.menu = GuideMenu.CatchUp(m.ch) })
                add(stringResource(R.string.multi_add) to { vm.multiWatch.tryEmit(m.ch); state.menu = null })
                if (m.ch.mergeHead) add(stringResource(R.string.live_menu_source) to { state.menu = GuideMenu.Source(m.ch) })
                val sleepAt = vm.sleepAt.collectAsState().value
                add(stringResource(R.string.live_menu_sleep, sleepAt?.let { stringResource(R.string.live_sleep_left, ((it - System.currentTimeMillis() + 59_999) / 60_000).toInt()) } ?: stringResource(R.string.live_sleep_off)) to { state.menu = GuideMenu.Sleep })
                add(stringResource(R.string.live_menu_audio_sync, syncLabel(vm.channelAudioDelay(m.ch) ?: vm.settings.collectAsState().value.audioDelayMs)) to { state.menu = GuideMenu.AudioSync(m.ch) })
                val fav = m.ch.id in favourites
                add((if (fav) stringResource(R.string.live_menu_fav_remove) else stringResource(R.string.live_menu_fav_add)) to { vm.toggleFavourite(m.ch); state.menu = null })
                add(stringResource(R.string.live_menu_add_to_category) to { state.menu = GuideMenu.AddTo(m.ch) })
            }) { state.menu = null }
        }
        // Back from a sub-menu returns to the channel's menu.
        is GuideMenu.Series -> ContextMenu(stringResource(R.string.live_menu_series_title, m.title), listOf(
            stringResource(R.string.vod_rule_this_channel) to { vm.recordSeries(m.ch, m.title, any = false); state.menu = null },
            stringResource(R.string.vod_rule_any_channel) to { vm.recordSeries(m.ch, m.title, any = true); state.menu = null },
        )) { state.menu = null }
        is GuideMenu.Timed -> {
            val half = 30 * 60_000L
            val today = com.matflixtv.app.ui.dayDate(System.currentTimeMillis())
            if (m.start == null) ContextMenu(stringResource(R.string.live_menu_timed_start), (1..48).map { i ->
                val t = System.currentTimeMillis() / half * half + i * half
                com.matflixtv.app.ui.dayDate(t).takeIf { it != today }?.let { "$it " }.orEmpty() + com.matflixtv.app.ui.clockTime(t) to { state.menu = GuideMenu.Timed(m.ch, t) }
            }) { state.menu = GuideMenu.Recording(m.ch) }
            else ContextMenu(stringResource(R.string.live_menu_timed_length, com.matflixtv.app.ui.clockTime(m.start)), listOf(30, 60, 90, 120, 180, 240, 360).map { min ->
                com.matflixtv.app.ui.duration(min * 60_000L) to { vm.recordTimed(m.ch, m.start, min); state.menu = null } }) { state.menu = GuideMenu.Timed(m.ch, null) }
        }
        is GuideMenu.Recording -> {
            val now by androidx.compose.runtime.produceState<com.matflixtv.app.data.repo.GuideProgramme?>(null, m.ch) {
                val t = System.currentTimeMillis(); value = vm.upcoming(m.ch).firstOrNull { it.start <= t && t < it.stop && !it.fromName } }
            ContextMenu(stringResource(R.string.live_menu_recording_title, m.ch.displayName(strip)), buildList {
            val rec = recordingOnChannel[m.ch.id]
            if (rec != null) add(stringResource(R.string.live_menu_stop_recording) to { vm.stopRecording(rec); state.menu = null })
            else add(stringResource(R.string.live_menu_record_now) to { vm.recordNow(m.ch); state.menu = null })
            add(stringResource(R.string.live_menu_record_later) to { state.menu = GuideMenu.RecordLater(m.ch) })
            add(stringResource(R.string.live_menu_timed) to { state.menu = GuideMenu.Timed(m.ch, null) })
            now?.let { p -> add(stringResource(R.string.live_menu_series_title, p.title) to { state.menu = GuideMenu.Series(m.ch, p.title) }) }
        }) { state.menu = GuideMenu.Channel(m.ch) }
        }
        is GuideMenu.GuideOptions -> ContextMenu(stringResource(R.string.live_menu_guide_options_title, m.ch.displayName(strip)), listOf(
            stringResource(R.string.live_menu_use_guide_from) to { state.menu = GuideMenu.UseGuideFrom(m.ch) },
            stringResource(R.string.live_menu_epg_offset, m.ch.epgOffsetMinutes?.let(::formatOffset) ?: stringResource(R.string.live_from_the_guide)) to { state.menu = GuideMenu.EpgOffset(m.ch) },
            (if (nameGuideKey(m.ch) in vm.settings.collectAsState().value.nameGuideChannels) "✓  " else "") + // no padding: it lined up off the other rows
                stringResource(R.string.live_menu_name_guide) to { vm.toggleNameGuide(m.ch); state.menu = null },
        )) { state.menu = GuideMenu.Channel(m.ch) }
        is GuideMenu.AddTo -> ContextMenu(stringResource(R.string.live_menu_add_to_title, m.ch.displayName(strip)),
            groups.map { g -> g.name to { vm.addToGroup(m.ch, g.id); state.menu = null } } +
                (stringResource(R.string.live_menu_new_category_item) to { state.menu = GuideMenu.NewGroup(m.ch) })) { state.menu = null }
        is GuideMenu.NewGroup -> TextPrompt(stringResource(R.string.live_menu_new_category), "", stringResource(R.string.live_menu_category_name),
            onSave = { if (it.isNotEmpty()) vm.addToNewGroup(m.ch, it); state.menu = null }) { state.menu = null }
        is GuideMenu.Rename -> TextPrompt(stringResource(R.string.live_menu_rename_channel), m.ch.customName ?: m.ch.displayName(strip), stringResource(R.string.live_menu_rename_hint),
            onSave = { vm.rename(m.ch, it); state.menu = null }) { state.menu = null }
        is GuideMenu.ChangeNumber -> TextPrompt(stringResource(R.string.live_menu_change_number), (m.ch.customNumber ?: m.ch.number)?.toString().orEmpty(), stringResource(R.string.live_menu_number_hint),
            onSave = { t -> t.toIntOrNull()?.takeIf { it > 0 }?.let { n -> vm.changeNumber(m.ch, n) { h, to -> state.menu = GuideMenu.NumberTaken(m.ch, n, h, to) } }; state.menu = null },
            keyboard = androidx.compose.ui.text.input.KeyboardType.Number) { state.menu = null }
        is GuideMenu.NumberTaken -> ContextMenu(stringResource(R.string.live_number_taken, m.n, m.holder.displayName(strip), m.to), listOf(
            stringResource(R.string.set_b_confirm) to { vm.changeNumber(m.ch, m.n, confirmed = true); state.menu = null },
            stringResource(R.string.live_cancel) to { state.menu = null })) { state.menu = null }
        is GuideMenu.ChangeLogo -> LogoPicker(vm, m.ch, m.ch.displayName(strip)) { state.menu = null }
        is GuideMenu.UseGuideFrom -> GuidePicker(vm, m.ch, strip) { state.menu = null }
        is GuideMenu.PickDay -> {
            // Only days the guide still has aired programmes for (providers often keep just a day or so).
            val list by androidx.compose.runtime.produceState<List<com.matflixtv.app.data.repo.GuideProgramme>?>(null, m.ch) { value = vm.catchUpProgrammes(m.ch) }
            val progs = list ?: return
            val days = progs.map { startOfDay(it.start) }.distinct()
            val today = startOfDay(System.currentTimeMillis())
            ContextMenu(stringResource(R.string.live_menu_pick_day, m.ch.displayName(strip)), listOf(stringResource(R.string.live_menu_channel_options) to { state.menu = GuideMenu.Channel(m.ch) }) +
                days.map { t -> (if (t == today) stringResource(R.string.live_today) else com.matflixtv.app.ui.dayDate(t)) to {
                    vm.jumpToDay(m.ch, t, m.windowMin); state.menu = null } }) { state.menu = null }
        }
        is GuideMenu.EpgOffset -> {
            // −12 h … +12 h in 30-minute steps; overrides the EPG source's offset for this channel only.
            // "Use guide offset" sits between −0:30 and 0:00 (#131: the positive offsets were behind 24 negative ones).
            val steps = (-720..720 step 30).toList()
            val mid = steps.indexOf(0)
            val offsets = steps.map { s -> formatOffset(s) to { vm.setEpgOffset(m.ch, s); state.menu = null } }
            val items = offsets.take(mid) + (stringResource(R.string.live_menu_use_guide_offset) to { vm.setEpgOffset(m.ch, null); state.menu = null }) + offsets.drop(mid)
            ContextMenu(stringResource(R.string.live_menu_epg_offset_title, m.ch.displayName(strip)), items,
                m.ch.epgOffsetMinutes?.let { steps.indexOf(it).let { i -> if (i < mid) i else i + 1 } } ?: mid) { state.menu = null } // on the current value, else Use guide offset: OK on 0:00 pinned the channel to 0, so the guide's offset no longer reached it
        }
        is GuideMenu.Tracks -> {
            val l = androidx.compose.runtime.remember(m) { vm.player.trackChoices(m.type) }
            ContextMenu(stringResource(if (m.type == androidx.media3.common.C.TRACK_TYPE_AUDIO) R.string.live_menu_audio_title else R.string.live_menu_subtitle_title),
                l.map { t -> (if (t.selected) "✓  " else "     ") + t.label to { t.pick(); state.menu = null } }, l.indexOfFirst { it.selected }.coerceAtLeast(0)) { state.menu = GuideMenu.Player(m.ch) }
        }
        is GuideMenu.Source -> {
            val sources by androidx.compose.runtime.produceState<List<ChannelEntity>?>(null, m.ch.id) { value = vm.mergedSources(m.ch) }
            val all = sources ?: return
            ContextMenu(stringResource(R.string.live_menu_source), all.map { s ->
                (if (s.id == vm.playingSourceId) "✓  " else "     ") + com.matflixtv.app.data.catalogue.displayName(s.name, null, strip) to { vm.preview(m.ch, ask = false, source = s); state.menu = null }
            }, all.indexOfFirst { it.id == vm.playingSourceId }.coerceAtLeast(0)) { state.menu = GuideMenu.Player(m.ch) }
        }
        is GuideMenu.Sleep -> ContextMenu(stringResource(R.string.live_sleep_title), listOf(stringResource(R.string.live_sleep_off) to { vm.setSleep(null); state.menu = null }) +
            SLEEP_MINUTES.map { n -> stringResource(R.string.live_sleep_minutes, n) to { vm.setSleep(n); state.menu = null } }) { state.menu = null }
        is GuideMenu.AudioSync -> {
            val own = vm.channelAudioDelay(m.ch)
            val values = (-1000..1000 step 50).toList()
            val global = vm.settings.collectAsState().value.audioDelayMs
            fun mark(on: Boolean) = if (on) "✓  " else "     "
            ContextMenu(stringResource(R.string.set_b_audio_sync), listOf(mark(own == null) + stringResource(R.string.live_menu_audio_sync_settings, syncLabel(global)) to { vm.setChannelAudioDelay(m.ch, null); state.menu = null }) +
                values.map { v -> mark(own == v) + syncLabel(v) to { vm.setChannelAudioDelay(m.ch, v); state.menu = null } },
                own?.let { values.indexOf(it) + 1 } ?: 0) { state.menu = null }
        }
                is GuideMenu.CatchUp -> {
            val list by androidx.compose.runtime.produceState<List<com.matflixtv.app.data.repo.GuideProgramme>?>(null, m.ch) { value = vm.catchUpProgrammes(m.ch) }
            val progs = list ?: return
            val today = com.matflixtv.app.ui.dayDate(System.currentTimeMillis())
            ContextMenu(stringResource(R.string.live_menu_catchup_on, m.ch.displayName(strip)), if (progs.isEmpty()) listOf(stringResource(R.string.live_menu_no_past) to { state.menu = null })
                else progs.map { p ->
                    val day = com.matflixtv.app.ui.dayDate(p.start).takeIf { it != today }?.let { "$it " }.orEmpty()
                    "$day${com.matflixtv.app.ui.clockTime(p.start)}  ${p.title}" to {
                        if (recordingOn && p.stop <= System.currentTimeMillis()) state.menu = GuideMenu.Aired(m.ch, p) else { vm.playCatchUp(m.ch, p); state.menu = null }
                    }
                }) { state.menu = null }
        }
        is GuideMenu.Aired -> ContextMenu("${com.matflixtv.app.ui.dayDate(m.p.start).takeIf { it != com.matflixtv.app.ui.dayDate(System.currentTimeMillis()) }?.let { "$it " }.orEmpty()}${com.matflixtv.app.ui.clockTime(m.p.start)}  ${m.p.title}", listOf(
            stringResource(R.string.vod_rec_play) to { vm.playCatchUp(m.ch, m.p); state.menu = null },
            stringResource(R.string.live_menu_record) to { vm.recordCatchUp(m.ch, m.p); state.menu = null },
        )) { state.menu = null }
        is GuideMenu.RecordLater -> {
            val list by androidx.compose.runtime.produceState<List<com.matflixtv.app.data.repo.GuideProgramme>?>(null, m.ch) { value = vm.upcoming(m.ch) }
            val progs = list ?: return
            val today = com.matflixtv.app.ui.dayDate(System.currentTimeMillis())
            ContextMenu(stringResource(R.string.live_menu_record_on, m.ch.displayName(strip)), if (progs.isEmpty()) listOf(stringResource(R.string.live_menu_no_guide_channel) to { state.menu = null })
                else progs.map { p ->
                    val marked = (m.ch.id to p.start) in marks
                    val day = com.matflixtv.app.ui.dayDate(p.start).takeIf { it != today }?.let { "$it " }.orEmpty()
                    "${if (marked) "● " else ""}$day${com.matflixtv.app.ui.clockTime(p.start)}  ${p.title}" to {
                        if (marked) state.menu = GuideMenu.CancelRecording(m.ch, p) else { vm.schedule(m.ch, p); state.menu = null }
                    }
                }) { state.menu = null }
        }
        is GuideMenu.Programme -> {
            val marked = (m.ch.id to m.p.start) in marks
            val day = com.matflixtv.app.ui.dayDate(m.p.start).takeIf { it != com.matflixtv.app.ui.dayDate(System.currentTimeMillis()) }?.let { "$it " }.orEmpty()
            val reminded = (m.ch.id to m.p.start) in reminders
            ContextMenu("$day${com.matflixtv.app.ui.clockTime(m.p.start)}  ${m.p.title}", listOfNotNull(
                if (!recordingOn) null
                else if (marked) stringResource(R.string.live_menu_cancel_recording) to { vm.cancelRecording(m.ch, m.p); state.menu = null }
                else stringResource(R.string.live_menu_record) to { vm.schedule(m.ch, m.p); state.menu = null },
                if (recordingOn && !m.p.fromName) stringResource(R.string.live_menu_series) to { state.menu = GuideMenu.Series(m.ch, m.p.title) } else null,
                // A popup shortly before the start, while the app is in front (#18).
                if (reminded) stringResource(R.string.live_menu_cancel_reminder) to { vm.cancelReminder(m.ch, m.p); state.menu = null }
                else stringResource(R.string.live_menu_remind) to { vm.remind(m.ch, m.p); state.menu = null },
            )) { state.menu = null }
        }
        is GuideMenu.CancelRecording -> ContextMenu(m.p.title, listOf(
            (if (m.p.start <= System.currentTimeMillis()) stringResource(R.string.live_menu_stop_recording) else stringResource(R.string.live_menu_cancel_recording)) to { vm.cancelRecording(m.ch, m.p); state.menu = null },
            stringResource(R.string.live_menu_keep_it) to { state.menu = null },
        )) { state.menu = null }
        is GuideMenu.Category -> {
            // Move picks the category up in place (arrows carry it, OK drops, Back cancels), as in Settings; no stepping in a box.
            val e = RailEntry.Provider(m.cat)
            val provider = rail.orEmpty().sameKindKeys(e)
            val key = e.key
            val at = provider.indexOf(key)
            ContextMenu(stringResource(R.string.live_menu_category_title, m.cat.name.ifEmpty { stringResource(R.string.live_uncategorised) }, at + 1, provider.size), listOf(
                stringResource(R.string.live_menu_move) to { state.railMove = RailMove(e, at); state.menu = null },
                stringResource(R.string.live_menu_rename) to { state.menu = GuideMenu.RenameCategory(m.cat) },
                stringResource(R.string.live_menu_hide) to { vm.hideCategory(m.cat); state.menu = null; state.railOpen = false; state.refocus() },
                stringResource(R.string.live_menu_sort_by) to { state.menu = GuideMenu.Sort(e) },
                stringResource(R.string.live_menu_copy_to) to { state.menu = GuideMenu.CopyTo(m.cat) },
            ) + listOfNotNull(if (!vm.settings.value.parentalOn) null else
                stringResource(if (m.cat.parentalLock) R.string.live_menu_parental_off else R.string.live_menu_parental_on) to {
                    vm.setParentalLock(m.cat, !m.cat.parentalLock); state.menu = null; state.railFocusKey = key }), 0,
                setOf(stringResource(R.string.live_menu_copy_to))) { state.menu = null; state.railFocusKey = key }
        }
        is GuideMenu.RenameCategory -> TextPrompt(stringResource(R.string.set_a_rename_title, m.cat.name), m.cat.name, stringResource(R.string.live_menu_rename_hint),
            onSave = { vm.renameCategory(m.cat, it); state.menu = null; state.railFocusKey = RailEntry.Provider(m.cat).key }) { state.menu = null; state.railFocusKey = RailEntry.Provider(m.cat).key }
        is GuideMenu.CopyTo -> ContextMenu(stringResource(R.string.live_menu_copy_to_title, m.cat.name.ifEmpty { stringResource(R.string.live_uncategorised) }),
            groups.map { g -> g.name to { vm.copyCategory(m.cat, g.id); state.menu = null; state.railFocusKey = RailEntry.Provider(m.cat).key } } +
                (stringResource(R.string.live_menu_new_category_item) to { state.menu = GuideMenu.CopyToNew(m.cat) })) { state.menu = null; state.railFocusKey = RailEntry.Provider(m.cat).key }
        is GuideMenu.CopyToNew -> TextPrompt(stringResource(R.string.live_menu_new_category), m.cat.name, stringResource(R.string.live_menu_category_name),
            onSave = { if (it.isNotEmpty()) vm.copyCategory(m.cat, null, it); state.menu = null; state.railFocusKey = RailEntry.Provider(m.cat).key }) { state.menu = null; state.railFocusKey = RailEntry.Provider(m.cat).key }
        is GuideMenu.Group -> {
            val e = RailEntry.Custom(m.g)
            ContextMenu(m.g.name, listOf(
                stringResource(R.string.live_menu_move) to { state.railMove = RailMove(e, rail.orEmpty().sameKindKeys(e).indexOf(e.key)); state.menu = null },
                stringResource(R.string.live_menu_sort_by) to { state.menu = GuideMenu.Sort(e) },
            )) { state.menu = null; state.railFocusKey = e.key }
        }
        is GuideMenu.Sort -> {
            val by by androidx.compose.runtime.remember(m.entry.key) { vm.sortOf(m.entry) }.collectAsState(null)
            SortMenu(by, { vm.setSort(m.entry, it) }, { vm.sortAZ(m.entry) }) { state.menu = null; state.railFocusKey = m.entry.key }
        }
        is GuideMenu.ToManual -> ToManualConfirm({
            vm.setSort(m.entry, SortBy.MANUAL) // keeps the order shown, so the move starts from what's on screen
            state.rowMove = RowMove(m.ch, vm.channels.value); state.menu = null
        }) { state.menu = null }
        GuideMenu.Favourites -> {
            val e = RailEntry.Favourites
            ContextMenu(stringResource(e.titleRes), listOf(
                stringResource(R.string.live_menu_sort_by) to { state.menu = GuideMenu.Sort(e) },
            )) { state.menu = null; state.railFocusKey = e.key }
        }
    }
}

private fun startOfDay(t: Long): Long = java.util.Calendar.getInstance().apply {
    timeInMillis = t; set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0); set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
}.timeInMillis

/**
 * Sort by (issue #9): Playlist, A–Z and Manual switches (exactly one on) and Sort A–Z once. Leaving Manual (another
 * switch, or sorting once) replaces the order made by hand, so that asks first. Shared by the guide and Settings.
 */
@Composable
fun SortMenu(current: SortBy?, onPick: (SortBy) -> Unit, onSortOnce: () -> Unit, onDismiss: () -> Unit) {
    current ?: return
    var confirm by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<(() -> Unit)?>(null) }
    fun replacing(action: () -> Unit) { if (current == SortBy.MANUAL) confirm = action else action() }
    confirm?.let { action ->
        ConfirmBox(stringResource(R.string.live_sort_confirm_title), stringResource(R.string.live_sort_confirm_body), { confirm = null; action() }) { confirm = null }
        return
    }
    com.matflixtv.app.ui.MenuFrame(stringResource(R.string.live_menu_sort_by), onDismiss) { first ->
        SortBy.entries.forEachIndexed { i, mode ->
            val on = current == mode
            com.matflixtv.app.ui.FocusBox(onClick = { if (!on) { if (mode == SortBy.MANUAL) onPick(mode) else replacing { onPick(mode) } } },
                modifier = if (i == 0) androidx.compose.ui.Modifier.focusRequester(first) else androidx.compose.ui.Modifier) { f ->
                androidx.compose.foundation.layout.Row(androidx.compose.ui.Modifier.fillMaxWidth()
                    .clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp)).background(if (f) Color.White else Color.Transparent)
                    .padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    androidx.tv.material3.Text(sortLabel(mode), fontSize = 16.sp, color = if (f) Color.Black else Color.White, modifier = androidx.compose.ui.Modifier.weight(1f))
                    com.matflixtv.app.ui.settings.Toggle(on, f)
                }
            }
        }
        com.matflixtv.app.ui.MenuItem(stringResource(R.string.live_menu_sort_once), androidx.compose.ui.Modifier) { replacing { onSortOnce(); onDismiss() } }
    }
}

@Composable
fun sortLabel(by: SortBy) = stringResource(when (by) {
    SortBy.PLAYLIST -> R.string.live_menu_sort_playlist
    SortBy.AZ -> R.string.live_menu_sort_az_switch
    SortBy.MANUAL -> R.string.live_menu_sort_manual
})

/** Before the first move in a list that isn't Manual: moving sets it to Manual (keeping the order shown). */
@Composable
fun ToManualConfirm(onConfirm: () -> Unit, onDismiss: () -> Unit) =
    ConfirmBox(stringResource(R.string.live_manual_confirm_title), stringResource(R.string.live_manual_confirm_body), onConfirm, onDismiss)

@Composable
private fun ConfirmBox(title: String, body: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    com.matflixtv.app.ui.MenuFrame(title, onDismiss) { first ->
        androidx.tv.material3.Text(body, fontSize = 14.sp, color = Color.White, modifier = androidx.compose.ui.Modifier.padding(bottom = 10.dp))
        com.matflixtv.app.ui.MenuItem(stringResource(R.string.set_b_confirm), androidx.compose.ui.Modifier.focusRequester(first), onClick = onConfirm)
        com.matflixtv.app.ui.MenuItem(stringResource(R.string.vod_cancel), androidx.compose.ui.Modifier, onClick = onDismiss)
    }
}

/**
 * The channels merged into [head], each with a switch: off unmerges it, on merges it back (it stays listed until the
 * menu closes). Shared by the guide's long OK and Settings › Manage channels (double-tap OK).
 */
@Composable
fun MergedChannelsMenu(head: ChannelEntity, strip: List<String>, load: suspend () -> List<ChannelEntity>,
                       setMerged: suspend (ChannelEntity, Boolean) -> Unit, onDismiss: () -> Unit) {
    val members by androidx.compose.runtime.produceState<List<ChannelEntity>?>(null, head.id) { value = load() }
    val unmerged = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateListOf<Long>() }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val list = members ?: return
    com.matflixtv.app.ui.MenuFrame(stringResource(R.string.live_menu_merged_title, head.displayName(strip)), onDismiss) { first ->
        list.forEachIndexed { i, c ->
            val on = c.id !in unmerged
            com.matflixtv.app.ui.FocusBox(onClick = {
                if (on) unmerged.add(c.id) else unmerged.remove(c.id)
                scope.launch { setMerged(c, !on) }
            }, modifier = if (i == 0) androidx.compose.ui.Modifier.focusRequester(first) else androidx.compose.ui.Modifier) { f ->
                androidx.compose.foundation.layout.Row(androidx.compose.ui.Modifier.fillMaxWidth()
                    .clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp)).background(if (f) Color.White else Color.Transparent)
                    .padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    androidx.tv.material3.Text(c.displayName(strip), fontSize = 16.sp, color = if (f) Color.Black else Color.White, maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = androidx.compose.ui.Modifier.weight(1f))
                    com.matflixtv.app.ui.settings.Toggle(on, f)
                }
            }
        }
    }
}

/** "Off", "+250 ms", "-100 ms": as Settings › Playback › Audio sync shows it. */
@Composable
private fun syncLabel(ms: Int) = if (ms == 0) stringResource(R.string.set_b_audio_sync_off) else stringResource(R.string.set_b_audio_sync_ms, (if (ms > 0) "+" else "") + ms)

private val SLEEP_MINUTES = listOf(15, 30, 45, 60, 90, 120)
