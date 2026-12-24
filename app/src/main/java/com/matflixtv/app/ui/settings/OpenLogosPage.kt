package com.matflixtv.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.matflixtv.app.R
import com.matflixtv.app.data.logos.LOGO_FOLDERS
import com.matflixtv.app.data.logos.LOGO_REGIONS
import com.matflixtv.app.data.settings.LogoKind
import java.text.Collator
import java.util.Locale

/** Channel logos › Open-source logos: on or off, and the countries they come from. */
@Composable
internal fun OpenLogosPage(vm: SettingsViewModel, first: FocusRequester) {
    val s by vm.settings.collectAsState()
    val matching by vm.logoMatching.collectAsState()
    val state by vm.openLogos.collectAsState()
    val on = LogoKind.OPEN_SOURCE in s.logoOrder
    val locale = LocalConfiguration.current.locales[0]
    val regions = LOGO_REGIONS.associateWith { stringResource(regionLabel(it)) }
    // Countries by name in the app's language, then the regions.
    val rows = remember(locale) {
        val byName = Collator.getInstance(locale)
        val countries = LOGO_FOLDERS.filterKeys { it !in LOGO_REGIONS }
            .map { (f, codes) -> f to codes.map { Locale("", it).getDisplayCountry(locale) }.sortedWith(byName).joinToString(", ") }
        countries.sortedWith { a, b -> byName.compare(a.second, b.second) } + regions.toList()
    }
    val list = rememberLazyListState()
    // `first` goes on a row that is on screen: focusing one scrolled out of a lazy list fails (as Manage channels).
    fun at(i: Int) = if (i == list.firstVisibleItemIndex) Modifier.focusRequester(first) else Modifier
    LazyColumn(state = list, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item { SettingRow(stringResource(R.string.pl_logos_use), stringResource(R.string.pl_logos_use_expl), null, at(0), busy = matching, toggle = on) { vm.setOpenLogos(!on) } }
        val now = state
        if (on && now != null) {
            item { SwitchRow(stringResource(R.string.set_b_automatic), stringResource(R.string.pl_logos_auto_expl), s.logoCountries == null, at(1)) { auto -> vm.setLogoCountries { if (auto) null else it } } }
            itemsIndexed(rows, key = { _, r -> r.first }) { i, (folder, name) ->
                val n = now.counts[folder]
                SwitchRow(name, if (n == null) stringResource(R.string.pl_logos_none_yet) else stringResource(R.string.pl_logos_count, n), folder in now.folders, at(i + 2)) { use ->
                    vm.setLogoCountries { if (use) it + folder else it - folder }
                }
            }
        }
    }
}

private fun regionLabel(folder: String) = when (folder) {
    "international" -> R.string.pl_region_international
    "caribbean" -> R.string.pl_region_caribbean
    "world-africa" -> R.string.pl_region_africa
    "world-asia" -> R.string.pl_region_asia
    "world-europe" -> R.string.pl_region_europe
    "world-latin-america" -> R.string.pl_region_latin_america
    else -> R.string.pl_region_middle_east
}
