package com.matflixtv.app.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.matflixtv.app.IptvApp
import com.matflixtv.app.R
import com.matflixtv.app.data.addons.TmdbStatus

/** Settings › Movies & Series › TMDB ratings: the user's own TMDB key, typed with the remote or sent from a phone. */
@Composable
fun AddonsRows(vm: SettingsViewModel, first: FocusRequester) {
    val s by vm.settings.collectAsState()
    val update = vm::update
    SwitchRow(stringResource(R.string.addons_tmdb_on), stringResource(R.string.addons_tmdb_on_expl), s.tmdbOn, Modifier.focusRequester(first)) { on -> update { it.copy(tmdbOn = on) } }
    if (!s.tmdbOn) return
    EditRow(stringResource(R.string.addons_tmdb_key), stringResource(R.string.addons_tmdb_key_expl),
        if (s.tmdbKey.isEmpty()) stringResource(R.string.set_b_not_set) else "••••••", s.tmdbKey, secret = true) { k -> update { it.copy(tmdbKey = k.trim()) } }
    // User, 21 Dec: the key is long to type with a remote; the same phone form as the subtitle key sends it.
    var phone by remember { mutableStateOf(false) }
    SettingRow(stringResource(R.string.set_b_use_phone), stringResource(R.string.addons_tmdb_key_expl), null) { phone = !phone }
    if (phone) PhoneFormQr("tmdbkey", stringResource(R.string.addons_tmdb_key), emptyList(), "",
        listOf(com.matflixtv.app.data.support.PhoneField("key", stringResource(R.string.addons_tmdb_key), secret = true)),
        onSubmit = { form -> form["key"]?.trim()?.takeIf { it.isNotEmpty() }?.let { k -> update { it.copy(tmdbKey = k) } } },
        Modifier.fillMaxWidth().padding(top = 6.dp), done = stringResource(R.string.set_b_phone_key_done))
    val client = (LocalContext.current.applicationContext as IptvApp).container.tmdbClient
    var status by remember { mutableStateOf<TmdbStatus?>(null) }
    var checks by remember { mutableStateOf(0) }
    var checking by remember { mutableStateOf(false) }
    LaunchedEffect(s.tmdbKey, checks) {
        status = null
        if (s.tmdbKey.isBlank()) return@LaunchedEffect
        checking = true; status = client.check(s.tmdbKey); checking = false
    }
    val label = when {
        s.tmdbKey.isBlank() -> R.string.set_b_not_set
        checking -> R.string.addons_tmdb_checking
        status == TmdbStatus.OK -> R.string.addons_tmdb_works
        status == TmdbStatus.REFUSED -> R.string.addons_tmdb_refused
        status == TmdbStatus.BUSY -> R.string.addons_tmdb_busy
        else -> R.string.addons_tmdb_offline
    }
    // OK checks again; the explanation carries TMDB's required notice.
    SettingRow(stringResource(R.string.addons_tmdb_status), stringResource(R.string.addons_tmdb_notice), stringResource(label), busy = checking) { checks++ }
}
