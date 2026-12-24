package com.matflixtv.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.tv.material3.Text
import kotlinx.coroutines.launch
import com.matflixtv.app.R
import com.matflixtv.app.data.backup.Backup
import com.matflixtv.app.data.catalogue.countryLabel
import com.matflixtv.app.data.catalogue.languageOf
import com.matflixtv.app.data.catalogue.matchesLanguage
import com.matflixtv.app.data.catalogue.tvLanguage
import com.matflixtv.app.data.db.CountryCount
import com.matflixtv.app.data.sync.FoundBox
import com.matflixtv.app.data.sync.SyncManager
import com.matflixtv.app.data.sync.SyncRole
import com.matflixtv.app.ui.settings.BrowseMode
import com.matflixtv.app.ui.settings.EditRow
import com.matflixtv.app.ui.settings.FolderBrowser
import com.matflixtv.app.ui.settings.PillButton
import com.matflixtv.app.ui.settings.RestoreForm
import com.matflixtv.app.ui.settings.SettingRow
import com.matflixtv.app.ui.settings.SettingsViewModel
import com.matflixtv.app.ui.theme.LocalTheme
import java.util.Locale

/** A language and its countries, for the chips. */
internal class LanguageOption(val language: String, val countries: List<CountryCount>) { val channels = countries.sumOf { it.channels } }

/** The TV's language first, then by channels, what has no language last. */
internal fun languageOptions(countries: List<CountryCount>, tv: String): List<LanguageOption> = countries.groupBy { languageOf(it.country) }
    .map { LanguageOption(it.key, it.value) }
    .sortedWith(compareBy<LanguageOption>({ it.language == "Other" }, { it.language != tv }).thenByDescending { it.channels })

/** Select or clear a language: all its countries, unless they all are already. */
internal fun toggled(selected: Set<String?>, countries: List<CountryCount>): Set<String?> =
    countries.mapTo(HashSet()) { it.country }.let { if (selected.containsAll(it)) selected - it else selected + it }

/** languageOf's English name, in the app's language. */
private fun languageName(english: String, locale: Locale): String =
    Locale.getISOLanguages().firstOrNull { Locale(it).getDisplayLanguage(Locale.ENGLISH) == english }?.let { Locale(it).getDisplayLanguage(locale).replaceFirstChar { c -> c.titlecase(locale) } } ?: english

/**
 * Default selection when the Languages & Countries setup step opens:
 * automatically applies Match TV Language when at least one category country in the playlist
 * matches [tvLang]; otherwise falls back cleanly to all currently visible countries (or all
 * countries if every category started hidden) so Continue remains accessible.
 */
internal fun initialCountrySelection(
    countries: List<CountryCount>,
    tvLang: String = tvLanguage(),
): Pair<Set<String?>, Boolean> {
    val hasExplicitMatch = countries.any { languageOf(it.country) == tvLang }
    if (hasExplicitMatch) {
        val tvMatched = countries.map { it.country }.filterTo(HashSet()) { matchesLanguage(it, tvLang) } as Set<String?>
        if (tvMatched.isNotEmpty()) return tvMatched to true
    }
    val fallback = countries.filter { !it.hidden }.mapTo(HashSet()) { it.country }
        .ifEmpty { countries.mapTo(HashSet()) { it.country } } as Set<String?>
    return fallback to false
}

/** A new playlist's languages and countries: defaults to Match TV language when available, and switched-off countries are hidden. [onDone] also gets whether the TV's language was matched (the setting of that name). Back goes to Continue, then on. */
@OptIn(ExperimentalComposeUiApi::class, ExperimentalLayoutApi::class)
@Composable
fun CountriesScreen(state: FormState, onDone: (shown: Set<String?>?, matchTv: Boolean) -> Unit) {
    val countries = state.countries ?: return
    val colors = LocalTheme.current.colors
    val locale = LocalConfiguration.current.locales[0]
    val other = stringResource(R.string.pl_other)
    val tvLang = remember { tvLanguage() }
    val languages = remember(countries, tvLang) { languageOptions(countries, tvLang) }
    val sorted = remember(countries) { countries.sortedByDescending { it.channels } }
    val names = remember(locale, languages) { languages.associate { it.language to if (it.language == "Other") other else languageName(it.language, locale) } }
    val tv = remember(countries, tvLang) {
        if (countries.any { languageOf(it.country) == tvLang }) {
            countries.map { it.country }.filterTo(HashSet()) { matchesLanguage(it, tvLang) } as Set<String?>
        } else {
            emptySet()
        }
    }
    val (initialSelected, initialMatched) = remember(countries, tvLang) { initialCountrySelection(countries, tvLang) }
    var selected by remember(countries, tvLang) { mutableStateOf(initialSelected) }
    var matched by remember(countries, tvLang) { mutableStateOf(initialMatched) }
    val first = remember { FocusRequester() }
    val next = remember { FocusRequester() }
    var onNext by remember { mutableStateOf(false) }
    // Chips changed since: no longer the TV's language.
    fun done() = onDone(selected.ifEmpty { null }, matched && selected == tv)
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { first.requestFocus() } }
    BackHandler { if (onNext) done() else runCatching { next.requestFocus() } }

    @Composable fun Chip(text: String, n: Int, on: Boolean, part: Boolean = false, modifier: Modifier = Modifier, onClick: () -> Unit) = FocusBox(onClick, modifier) { f ->
        val fg = if (f) Color.Black else if (on) Color.White else colors.muted
        // The tick has its own place: a chip changing width would move the ones after it.
        Row(Modifier.clip(RoundedCornerShape(16.dp)).background(if (f) Color.White else if (on) colors.vodCard else Color(0x14FFFFFF))
            .border(1.5.dp, if (on || part) colors.accent else Color.Transparent, RoundedCornerShape(16.dp)).padding(start = 10.dp, end = 14.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (on) "✓" else if (part) "–" else "", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = fg, modifier = Modifier.width(17.dp))
            Text(text + if (n > 0) "  " + String.format(locale, "%,d", n) else "", fontSize = 14.sp, maxLines = 1, fontWeight = FontWeight.Medium, color = fg)
        }
    }
    @Composable fun Title(res: Int) = Text(stringResource(res), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Color.White, modifier = Modifier.padding(top = 6.dp))

    Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 24.dp)) {
        Heading(stringResource(R.string.pl_countries_title), stringResource(R.string.pl_countries_expl))
        FlowRow(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (tv.isNotEmpty()) PillButton(stringResource(R.string.set_a_match_tv_language) + " (" + languageName(tvLang, locale) + ")", Modifier.focusRequester(first)) { selected = tv; matched = true; runCatching { next.requestFocus() } }
            PillButton(stringResource(R.string.pl_select_all), if (tv.isEmpty()) Modifier.focusRequester(first) else Modifier) { selected = countries.mapTo(HashSet()) { it.country } }
            PillButton(stringResource(R.string.pl_select_none)) { selected = emptySet() }
            Text(if (selected.isEmpty()) stringResource(R.string.pl_choose_one) else stringResource(R.string.pl_selected, selected.size), fontSize = 14.sp, color = colors.muted, modifier = Modifier.align(Alignment.CenterVertically))
        }
        Column(Modifier.weight(1f).padding(top = 10.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Title(R.string.pl_languages)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                languages.forEach { l ->
                    val on = l.countries.count { it.country in selected }
                    Chip(names.getValue(l.language), l.channels, on == l.countries.size, on > 0) { selected = toggled(selected, l.countries) }
                }
            }
            Title(R.string.pl_countries)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                sorted.forEach { o ->
                    val code = o.country
                    // "lang:" has no country of its own: named by its language, as more than one can be listed.
                    val name = when { code == null -> other; code.startsWith("lang:") -> names.getValue(languageOf(code)); ':' in code -> countryLabel(code); else -> Locale("", code).getDisplayCountry(locale) }
                    Chip(name, o.channels, code in selected) { selected = toggled(selected, listOf(o)) }
                }
            }
        }
        Row(
            Modifier.padding(top = 12.dp).align(Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            PrimaryContinueButton(
                enabled = selected.isNotEmpty(),
                modifier = Modifier.focusRequester(next).onFocusChanged { onNext = it.isFocused },
            ) { done() }
        }
    }
}

/** First run's pages with rows that come and go: focus parks on Cancel, which stays. */
@Composable
private fun SetupPage(title: String, text: String, message: String?, cancel: FocusRequester, onBack: () -> Unit, rows: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 28.dp)) {
        Heading(title, text)
        message?.let { Text(it, fontSize = 14.sp, color = Color(0xFFFF8A80), modifier = Modifier.padding(top = 8.dp)) }
        Column(Modifier.weight(1f).width(720.dp).padding(top = 14.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp), content = rows)
        PillButton(stringResource(R.string.set_b_cancel), Modifier.padding(top = 10.dp).focusRequester(cancel), onBack)
    }
}

/** First run: a backup to start from. Its logins are asked for, as in Settings. */
@Composable
fun RestorePage(vm: SettingsViewModel, error: String?, onRestore: (Backup, Map<Int, Pair<String, String>>) -> Unit, onBack: () -> Unit) {
    val files by vm.backupFiles.collectAsState()
    val pending by vm.pendingRestore.collectAsState()
    val status by vm.backupStatus.collectAsState()
    var browsing by remember { mutableStateOf(false) }
    val cancel = remember { FocusRequester() }
    val first = remember { FocusRequester() }
    fun park() { runCatching { cancel.requestFocus() } }
    BackHandler(onBack = onBack)
    // Back from the all files access screen: backups of an earlier install can be listed now.
    LifecycleResumeEffect(Unit) { vm.refreshBackups(); onPauseOrDispose { } }
    LaunchedEffect(files, pending == null, browsing) { if (pending == null && !browsing) { withFrameNanos { }; runCatching { first.requestFocus() } } }
    SetupPage(stringResource(R.string.pl_restore_backup), stringResource(R.string.pl_restore_expl), error ?: status, cancel, onBack) {
        val b = pending
        when {
            b != null -> RestoreForm(b, vm, park = ::park, onRestore = { onRestore(b, it) }) { park(); vm.cancelRestore() }
            browsing -> FolderBrowser(BrowseMode.RESTORE, park = ::park, onClose = { park(); browsing = false }, onFolder = {}, onFile = { vm.openBackup(it) })
            else -> {
                files.forEachIndexed { i, f -> SettingRow(f.name, f.volume, null, if (i == 0) Modifier.focusRequester(first) else Modifier) { park(); vm.openBackup(f) } }
                if (files.isEmpty()) Text(stringResource(R.string.set_b_no_backups), fontSize = 14.sp, color = LocalTheme.current.colors.muted)
                SettingRow(stringResource(R.string.set_b_browse_backup), stringResource(R.string.set_b_browse_backup_expl), "›", if (files.isEmpty()) Modifier.focusRequester(first) else Modifier) { park(); browsing = true }
            }
        }
    }
}

/** First run: this box copies another one (Settings › Backup & sync › Sync on both). */
@Composable
fun FollowerPage(sync: SyncManager, error: String?, onPaired: () -> Unit, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val found by remember { sync.browse() }.collectAsState(initial = emptyList())
    var chosen by remember { mutableStateOf<FoundBox?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val cancel = remember { FocusRequester() }
    val code = remember { FocusRequester() }
    val leave = { if (!busy) onBack() } // not in the middle of pairing
    BackHandler(onBack = leave)
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { cancel.requestFocus() } }
    LaunchedEffect(chosen) { if (chosen != null) { withFrameNanos { }; runCatching { code.requestFocus() } } }
    val wrong = stringResource(R.string.set_b_wrong_code)
    val ctx = androidx.compose.ui.platform.LocalContext.current
    SetupPage(stringResource(R.string.pl_sync_follower), stringResource(R.string.pl_follow_expl), message ?: error, cancel, leave) {
        found.forEach { b -> key(b.name) {
            SettingRow(b.name, stringResource(R.string.set_b_master_on_network), null) {
                if (!busy) scope.launch { busy = true; message = null; if (sync.hello(b)) chosen = b else { chosen = null; message = ctx.getString(R.string.set_b_cant_reach, b.name) }; busy = false }
            }
        } }
        if (found.isEmpty()) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Spinner(size = 16.dp)
            Text(stringResource(R.string.set_b_looking), fontSize = 14.sp, color = LocalTheme.current.colors.muted)
        }
        chosen?.let { b -> key(b) {
            EditRow(stringResource(R.string.set_b_code_shown, b.name), stringResource(R.string.set_b_code_expl), stringResource(R.string.set_b_not_set), "", Modifier.focusRequester(code), keyboard = KeyboardType.Number,
                saveLabel = stringResource(R.string.set_b_pair)) { typed ->
                if (!busy) scope.launch {
                    busy = true
                    sync.setRole(SyncRole.FOLLOWER)
                    if (sync.pair(b, typed.trim(), pullNow = false)) onPaired()
                    else { sync.setRole(SyncRole.OFF); runCatching { cancel.requestFocus() }; chosen = null; message = wrong }
                    busy = false
                }
            }
        } }
    }
}
