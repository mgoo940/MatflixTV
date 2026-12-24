package com.matflixtv.app.ui.settings

import com.matflixtv.app.ui.onTouchTap
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import com.matflixtv.app.R

import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.data.settings.DEFAULT_GUIDE_ORDER
import com.matflixtv.app.ui.theme.LocalTheme

import android.net.Uri
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.Box
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.matflixtv.app.data.epg.EpgImporter
import com.matflixtv.app.data.db.ORIGIN_EPGSHARE
import com.matflixtv.app.data.settings.GuideKind
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import com.matflixtv.app.data.db.EpgSourceEntity
import com.matflixtv.app.data.epg.OFFSET_STEPS
import com.matflixtv.app.data.epg.formatOffset
import com.matflixtv.app.data.epg.offsetOf
import androidx.compose.foundation.layout.width
import com.matflixtv.app.data.settings.EPG_INTERVALS

/**
 * A choice from [values] in a ▾ menu. It was a ‹ › stepper on Left/Right, but then Left never left the row: at the bottom of
 * TV guide (EPG), Left changed Past days to keep instead of going back to the groups (#157).
 */
@Composable
fun <T> StepperRow(title: String, explanation: String, values: List<T>, current: T, label: (T) -> String, modifier: Modifier = Modifier,
    onChange: (T) -> Unit) = ChoiceRow(title, explanation, values, current, { label(it) }, modifier, onPick = onChange)

/** A source's time offset, typed (up to ±12 hours); its last status is the explanation. */
@Composable
fun OffsetRow(vm: SettingsViewModel, s: EpgSourceEntity, modifier: Modifier = Modifier) =
    OffsetEntryRow(vm, stringResource(R.string.set_a_time_offset, sourceLabel(s)), s.lastStatus ?: stringResource(R.string.set_a_not_updated_yet), s.offsetMinutes, modifier) {
        vm.setOffset(s.id, it)
    }

/**
 * A time offset: + or − picked from a list, then the hours and minutes typed with numbers only (user, 15 Dec: no full
 * keyboard). A plain row until OK, then the sign, two number boxes, Save and Cancel; a bad one says how to write it.
 */
@Composable
fun OffsetEntryRow(vm: SettingsViewModel, title: String, explanation: String, minutes: Int, modifier: Modifier = Modifier, onChange: (Int) -> Unit) {
    val bad = stringResource(R.string.set_a_offset_bad)
    var editing by remember { mutableStateOf(false) }
    var minus by remember { mutableStateOf(false) }
    var hours by remember { mutableStateOf("") }
    var mins by remember { mutableStateOf("") }
    var picking by remember { mutableStateOf(false) }
    val rowFocus = remember { FocusRequester() }
    val signFocus = remember { FocusRequester() }
    fun close() { runCatching { rowFocus.requestFocus() }; editing = false }
    BackHandler(enabled = editing && !picking) { close() }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SettingRow(title, explanation + "\n" + stringResource(R.string.set_a_offset_hint), formatOffset(minutes), modifier.focusRequester(rowFocus)) {
            minus = minutes < 0; hours = (kotlin.math.abs(minutes) / 60).toString(); mins = "%02d".format(kotlin.math.abs(minutes) % 60); editing = true
        }
        if (editing) {
            LaunchedEffect(Unit) { withFrameNanos { }; runCatching { signFocus.requestFocus() } }
            androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                PillButton(if (minus) "−" else "+", Modifier.focusRequester(signFocus)) { picking = true }
                com.matflixtv.app.ui.Field(stringResource(R.string.set_a_offset_hours), hours, KeyboardType.Number, modifier = Modifier.width(150.dp)) { hours = it.filter(Char::isDigit).take(2) }
                Text(":", fontSize = 20.sp, color = Color.White)
                com.matflixtv.app.ui.Field(stringResource(R.string.set_a_offset_minutes), mins, KeyboardType.Number, modifier = Modifier.width(150.dp)) { mins = it.filter(Char::isDigit).take(2) }
            }
            androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 6.dp)) {
                PillButton(stringResource(R.string.set_a_save)) { offsetOf(minus, hours, mins)?.let(onChange) ?: vm.notice(bad); close() }
                PillButton(stringResource(R.string.set_a_cancel)) { close() }
            }
            if (picking) com.matflixtv.app.ui.ContextMenu(title, listOf("+" to { minus = false; picking = false }, "−" to { minus = true; picking = false }), if (minus) 1 else 0) { picking = false }
        }
    }
}

fun sourceLabel(s: EpgSourceEntity) = s.name ?: android.net.Uri.parse(s.url).host ?: s.url

/** Errors first, so a failing source isn't hidden behind a good one. */
fun guideStatus(sources: List<EpgSourceEntity>, off: Set<String> = emptySet()): String? =
    // A guide switched off is never fetched again, so its last error would stay here for good.
    sources.filter { it.url !in off }.mapNotNull { it.lastStatus }.let { all -> all.firstOrNull { !it.startsWith("OK") } ?: all.firstOrNull() }

/** The TV guide (EPG) group (spec §5.3). */
@Composable
fun EpgGroupRows(vm: SettingsViewModel, first: Modifier, sourcesOpener: Modifier, onOpenSources: () -> Unit) {
    val s by vm.settings.collectAsState()
    val sources by vm.activeSources.collectAsState()
    var confirmClear by remember { mutableStateOf(false) }
    var osPrompt by remember { mutableStateOf(false) }
    val updating by vm.guideUpdating.collectAsState()
    val waiting by vm.guideWaiting.collectAsState()
    SettingsHeading(R.string.set_h_sources, top = false)
    SettingRow(stringResource(R.string.set_a_epg_sources), stringResource(R.string.set_a_epg_sources_expl), "${sources.size} ›", first.then(sourcesOpener)) { onOpenSources() }
    PriorityRows(R.string.set_a_priority_where_guides, s.guideOrder, GuideKind.entries, 3, { stringResource(it.labelRes) }, defaults = DEFAULT_GUIDE_ORDER) { order ->
        // #135: open-source first downloads every shown country's guide, which is slow; offer the page that turns them off.
        if (order.firstOrNull() == GuideKind.OPEN_SOURCE && s.guideOrder.firstOrNull() != GuideKind.OPEN_SOURCE) osPrompt = true
        vm.setGuideOrder(order)
    }
    // The menu title stops at 2 lines: the explanation goes in the body.
    if (osPrompt) com.matflixtv.app.ui.MenuFrame(stringResource(R.string.set_a_guide_open_source), { osPrompt = false }) { f ->
        Text(stringResource(R.string.set_a_os_prompt), fontSize = 14.sp, color = Color.White, modifier = Modifier.padding(bottom = 10.dp))
        com.matflixtv.app.ui.MenuItem(stringResource(R.string.set_a_os_prompt_choose), Modifier.focusRequester(f)) { osPrompt = false; onOpenSources() }
        com.matflixtv.app.ui.MenuItem(stringResource(R.string.set_a_os_prompt_later), Modifier) { osPrompt = false }
    }
    SettingsHeading(R.string.set_h_missing)
    SwitchRow(stringResource(R.string.set_a_borrow_guide), stringResource(R.string.set_a_borrow_guide_expl),
        s.borrowSiblingGuide) { on -> vm.setBorrowSiblingGuide(on) }
    SwitchRow(stringResource(R.string.set_a_name_guide), stringResource(R.string.set_a_name_guide_expl), s.nameGuideAuto) { on -> vm.update { it.copy(nameGuideAuto = on) } }
    SettingsHeading(R.string.set_h_vod_categories)
    SwitchRow(stringResource(R.string.set_a_auto_guide), stringResource(R.string.set_a_auto_guide_expl), s.autoGuide) { on -> vm.update { it.copy(autoGuide = on) } }
    if (s.autoGuide) {
        val langs by vm.languages.collectAsState()
        val countries = langs.flatMap { it.countries }.filter { it.shown && it.country != null }.distinctBy { it.country }.sortedBy { it.label }
        val all = stringResource(R.string.set_a_auto_guide_all)
        ChoiceRow(stringResource(R.string.set_a_auto_guide_country), stringResource(R.string.set_a_auto_guide_country_expl),
            (listOf("") + countries.mapNotNull { it.country } + s.autoGuideCountry).distinct(), s.autoGuideCountry,
            { v -> if (v.isEmpty()) all else com.matflixtv.app.data.catalogue.countryLabel(v) }, default = "") { v -> vm.update { it.copy(autoGuideCountry = v) } }
    }
    SettingsHeading(R.string.set_h_updates)
    SettingRow(stringResource(R.string.set_a_update_now), if (waiting != null) com.matflixtv.app.ui.live.guideWaitText(waiting!!).trim() else if (updating) vm.guideProgress.collectAsState().value?.let { guideProgressText(it) } ?: stringResource(R.string.set_a_updating_guide) else guideStatus(sources, s.guidesOff) ?: stringResource(R.string.set_a_download_guide),
        null, busy = updating) { vm.refreshGuide() }
    ChoiceRow(stringResource(R.string.set_a_update_every), stringResource(R.string.set_a_update_every_expl), EPG_INTERVALS, s.epgUpdateIntervalHours, { pluralStringResource(R.plurals.set_a_hours, it, it) }, default = AppSettings().epgUpdateIntervalHours) { h ->
        vm.update { it.copy(epgUpdateIntervalHours = h) }
    }
    ChoiceRow(stringResource(R.string.set_a_update_speed), stringResource(R.string.set_a_update_speed_expl), com.matflixtv.app.data.settings.UpdateSpeed.entries, s.updateSpeed,
        { stringResource(it.labelRes) }, default = AppSettings().updateSpeed) { v -> vm.update { it.copy(updateSpeed = v) } }
    SwitchRow(stringResource(R.string.set_a_update_on_start), stringResource(R.string.set_a_update_on_start_expl), s.epgUpdateOnStart) { on ->
        vm.update { it.copy(epgUpdateOnStart = on) }
    }
    SwitchRow(stringResource(R.string.set_a_update_on_playlist), stringResource(R.string.set_a_update_on_playlist_expl), s.epgUpdateOnPlaylistChange) { on ->
        vm.update { it.copy(epgUpdateOnPlaylistChange = on) }
    }
    SettingsHeading(R.string.set_h_storage)
    StepperRow(stringResource(R.string.set_a_days_keep), stringResource(R.string.set_a_days_keep_expl), (1..14).toList(), s.epgDaysToKeep, { "$it" }) { n ->
        vm.update { it.copy(epgDaysToKeep = n) }
    }
    StepperRow(stringResource(R.string.set_a_past_days_keep), stringResource(R.string.set_a_past_days_keep_expl), (0..7).toList(), s.epgPastDays, { "$it" }) { n ->
        vm.update { it.copy(epgPastDays = n) }
    }
    SettingRow(
        stringResource(R.string.set_a_clear_guide),
        if (confirmClear) stringResource(R.string.set_a_clear_guide_confirm) else stringResource(R.string.set_a_clear_guide_expl),
        null,
    ) { if (confirmClear) { vm.clearGuideData(); confirmClear = false } else confirmClear = true }
}

/** EPG sources: one row per playlist, each opening its sources (add, rename, time offset, remove, open-source on/off). */
@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
fun EpgSourcesPage(vm: SettingsViewModel, modifier: Modifier, first: FocusRequester, park: () -> Unit,
                   /** Sets the pane's enter target: focus comes back from the parked group, and the pane's enter rule would pick the first row. */ setEnter: (FocusRequester?) -> Unit, onClose: () -> Unit) {
    val all by vm.providers.collectAsState()
    val providers = all.filterNot { it.type.mediaServer } // Plex, Jellyfin, SMB…: no live TV, so no guide
    val settings by vm.settings.collectAsState()
    var open by remember { mutableStateOf<Long?>(null) }
    val rows = remember { mutableMapOf<Long, FocusRequester>() }
    var refocus by remember { mutableStateOf<Long?>(null) }
    val single = providers.singleOrNull()?.id // one playlist: straight to its sources
    val shown = providers.find { it.id == (open ?: single) }
    // Swapping the rows removes the focused one, which would drop focus to the Settings root: park it first.
    BackHandler { if (open != null && single == null) { park(); refocus = open; open = null } else onClose() }
    LaunchedEffect(open) { val t = refocus?.let(rows::get) ?: first; setEnter(t); withFrameNanos { }; runCatching { t.requestFocus() }; setEnter(null); refocus = null }
    Column(modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(if (shown != null && single == null) stringResource(R.string.set_a_epg_sources_of, shown.name) else stringResource(R.string.set_a_epg_sources), fontSize = 20.sp, color = Color.White,
            modifier = Modifier.padding(top = 6.dp, bottom = 18.dp))
        if (shown == null) providers.forEachIndexed { i, p ->
            key(p.id) {
                val sources by remember(p.id) { vm.sources(p.id) }.collectAsState(emptyList())
                val r = rows.getOrPut(p.id) { FocusRequester() }
                SettingRow(p.name, stringResource(R.string.set_a_epg_sources_playlist_expl), "${sources.size} ›",
                    (if (i == 0) Modifier.focusRequester(first) else Modifier).focusRequester(r)) { park(); open = p.id }
            }
        } else key(shown.id) {
            val p = shown
            val sources by remember(p.id) { vm.sources(p.id) }.collectAsState(emptyList())
// Sub-headings for each part (user, 15 Dec).
            Text(stringResource(R.string.set_a_new_source), fontSize = 15.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, color = Color.White, modifier = Modifier.padding(top = 0.dp))
            EditRow(stringResource(R.string.set_a_add_source), stringResource(R.string.set_a_add_source_expl), null, "", Modifier.focusRequester(first), KeyboardType.Uri) { url ->
                if (Uri.parse(url).host != null) vm.addSource(p.id, url)
            }
            // #40: the same phone form as Add playlist; each address sent (several: spaces or commas between) is added as if typed.
            var phone by remember { mutableStateOf(false) }
            val qrSpot = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
            LaunchedEffect(phone) { if (phone) { kotlinx.coroutines.delay(150); qrSpot.bringIntoView() } } // the address under the QR starts off screen
            SettingRow(stringResource(R.string.set_b_use_phone), stringResource(R.string.set_a_add_source_expl), null) { phone = !phone }
            if (phone) PhoneFormQr("addepg", stringResource(R.string.set_a_add_source), emptyList(), "",
                listOf(com.matflixtv.app.data.support.PhoneField("url", stringResource(R.string.set_b_epg_urls))),
                onSubmit = { form ->
                    form["url"].orEmpty().split(Regex("""[\s,]+""")).filter { Uri.parse(it).host != null }.forEach { vm.addSource(p.id, it) }
                }, Modifier.fillMaxWidth().padding(top = 6.dp).bringIntoViewRequester(qrSpot),
                done = stringResource(R.string.set_a_phone_epg_done))
            // #149: the provider's archive can run off from its guide; this moves only the times asked for in catch-up.
Text(stringResource(R.string.set_a_time_offsets), fontSize = 15.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, color = Color.White, modifier = Modifier.padding(top = 22.dp))
            OffsetEntryRow(vm, stringResource(R.string.set_a_catchup_offset), stringResource(R.string.set_a_catchup_offset_expl), p.catchUpOffsetMinutes, Modifier.padding(top = 12.dp)) { vm.setCatchUpOffset(p.id, it) }
            // One offset for every source: each has its own, so setting one left the channels matched to the others unchanged.
            if (sources.size > 1) OffsetEntryRow(vm, stringResource(R.string.set_a_time_offset_all), stringResource(R.string.set_a_time_offset_all_expl),
                sources.map { it.offsetMinutes }.distinct().singleOrNull() ?: 0, Modifier.padding(top = 12.dp)) { vm.setOffsetAll(p.id, it) }
            // Headed by where each came from (user, 15 Dec): the provider's own, ones typed in, then the open-source ones.
            val own = remember(p) { vm.ownGuideUrls(p) }
            listOf(R.string.set_a_sources_provider to sources.filter { it.origin != ORIGIN_EPGSHARE && it.url in own },
                R.string.set_a_sources_yours to sources.filter { it.origin != ORIGIN_EPGSHARE && it.url !in own },
                R.string.set_a_sources_open to sources.filter { it.origin == ORIGIN_EPGSHARE }).filter { it.second.isNotEmpty() }.forEach { (heading, list) ->
            Text(stringResource(heading), fontSize = 15.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, color = Color.White, modifier = Modifier.padding(top = 22.dp))
            list.forEach { s ->
                key(s.id) {
                    var confirmRemove by remember { mutableStateOf(false) }
                    OffsetRow(vm, s, Modifier.padding(top = 12.dp))
                    // Open-source (epgshare01) sources follow the shown countries; the app adds and removes them, the user can turn one off.
                    if (s.origin == ORIGIN_EPGSHARE) {
                        SwitchRow(stringResource(R.string.set_a_use_source, sourceLabel(s)), stringResource(R.string.set_a_use_source_expl), s.url !in settings.guidesOff) { on -> vm.setGuideOn(s.url, on) }
                    } else {
                        EditRow(stringResource(R.string.set_a_rename), stringResource(R.string.set_a_rename_expl, sourceLabel(s)), null, s.name.orEmpty()) { vm.renameSource(s.id, it) }
                        SettingRow(stringResource(R.string.set_a_remove_source), if (confirmRemove) stringResource(R.string.set_a_remove_source_confirm) else EpgImporter.logUrl(s.url), null) {
                            if (confirmRemove) { runCatching { first.requestFocus() }; vm.removeSource(p.id, s.id) } else confirmRemove = true
                        }
                    }
                }
            }
            }
        }
    }
}

/** #162: "Downloading UK1 (2 of 6) · 0:42": the stage, then a stopwatch from the run's start that ticks each second. */
@Composable
fun guideProgressText(p: com.matflixtv.app.work.GuideProgress, /** The guide's status line: no guide name, which cut the time off. */ short: Boolean = false): String {
    val now by androidx.compose.runtime.produceState(System.currentTimeMillis(), p.started) {
        while (true) { value = System.currentTimeMillis(); kotlinx.coroutines.delay(1_000) }
    }
    val stage = if (short && p.stage != com.matflixtv.app.work.GuideStage.MATCHING) stringResource(R.string.live_updating_guide).trim() + " (${p.i}/${p.n})" else when (p.stage) {
        com.matflixtv.app.work.GuideStage.DOWNLOADING -> stringResource(R.string.set_a_guide_downloading, p.source, p.i, p.n)
        com.matflixtv.app.work.GuideStage.SAVING -> stringResource(R.string.set_a_guide_saving, p.source, p.i, p.n)
        com.matflixtv.app.work.GuideStage.MATCHING -> stringResource(R.string.set_a_guide_matching)
    }
    return "$stage · ${stopwatch(now - p.started)}"
}

/** 42 s → "0:42", 1 h 2 min → "1:02:00". */
internal fun stopwatch(ms: Long): String = (ms.coerceAtLeast(0) / 1000).let { s -> if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }
