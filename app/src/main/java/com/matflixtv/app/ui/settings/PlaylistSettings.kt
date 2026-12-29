package com.matflixtv.app.ui.settings

import androidx.compose.ui.res.stringResource
import com.matflixtv.app.R

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import com.matflixtv.app.ui.use24Hour

private val time get() = DateTimeFormatter.ofPattern(com.matflixtv.app.ui.clock12Pattern(), Locale.UK)
private val dayTime get() = DateTimeFormatter.ofPattern("d MMM, " + com.matflixtv.app.ui.clock12Pattern(), com.matflixtv.app.ui.namesLocale)
private val time24 = DateTimeFormatter.ofPattern("HH:mm", Locale.UK)
private val dayTime24 get() = DateTimeFormatter.ofPattern("d MMM, HH:mm", com.matflixtv.app.ui.namesLocale)

@Composable
fun updatedLabel(lastSync: Long?): String {
    val t = Instant.ofEpochMilli(lastSync ?: return stringResource(R.string.set_a_not_updated_yet)).atZone(ZoneId.systemDefault())
    return stringResource(R.string.set_a_updated_at, (if (t.toLocalDate() == LocalDate.now()) (if (use24Hour) time24 else time) else (if (use24Hour) dayTime24 else dayTime)).format(t).lowercase(Locale.UK))
}

private fun ProviderEntity.typeLabel() = when (type) { ProviderType.XTREAM -> "Xtream"; ProviderType.M3U -> "M3U"; ProviderType.DISPATCHARR -> "Dispatcharr"; ProviderType.STALKER -> "Stalker"; ProviderType.PLEX -> "Plex"; ProviderType.JELLYFIN -> "Jellyfin"; ProviderType.STREMIO -> "Stremio"; ProviderType.EMBY -> "Emby"; ProviderType.SMB -> "SMB" }

/** The Playlists group: Add playlist, then one row per playlist opening its page. */
@Composable
fun PlaylistGroupRows(vm: SettingsViewModel, first: Modifier, openers: MutableMap<Long, FocusRequester>, onAdd: () -> Unit, onOpen: (Long) -> Unit) {
    val providers by vm.providers.collectAsState()
    val activeId by vm.providerId.collectAsState()
    val corruptRecovery by vm.corruptRecoveryJournal.collectAsState()
    if (corruptRecovery) {
        com.matflixtv.app.ui.RecoveryMaintenanceSettingsBanner(
            modifier = Modifier.padding(bottom = 10.dp),
        )
    }
    SettingsHeading(R.string.set_h_add_update, top = false)
    SettingRow(stringResource(R.string.set_a_add_playlist), stringResource(R.string.set_a_add_playlist_expl), null, first, onClick = onAdd)
    PlaylistUpdateRow(vm)
    SettingsHeading(R.string.set_h_your_playlists)
    providers.filter { it.type !in SERVER_TYPES }.forEach { p -> // media servers live under Media servers
        SettingRow(p.name, stringResource(if (p.id == activeId) R.string.set_a_playlist_row_in_use else R.string.set_a_playlist_row, p.typeLabel(), updatedLabel(p.lastSync)), "›",
            Modifier.focusRequester(openers.getOrPut(p.id) { FocusRequester() })) { onOpen(p.id) }
    }
}

/** Settings › Playlists & servers: one interval for every playlist (media servers have their own; CatalogueSyncWorker). */
@Composable
fun PlaylistUpdateRow(vm: SettingsViewModel) {
    val s by vm.settings.collectAsState()
    ChoiceRow(stringResource(R.string.set_a_update_playlists_every), stringResource(R.string.set_a_update_playlists_every_expl), com.matflixtv.app.data.settings.EPG_INTERVALS,
        s.playlistUpdateHours, { androidx.compose.ui.res.pluralStringResource(R.plurals.set_a_hours, it, it) }, default = com.matflixtv.app.data.settings.AppSettings().playlistUpdateHours) { h ->
        vm.update { it.copy(playlistUpdateHours = h) }
    }
}

/** One playlist: edit, use, update, delete (its EPG sources are under TV guide › EPG sources). Back closes it. */
@Composable
fun PlaylistPage(
    vm: SettingsViewModel, id: Long, modifier: Modifier, first: FocusRequester,
    onEdit: (Long) -> Unit, onDelete: (Long) -> Unit, onUse: (Long) -> Unit, onClose: () -> Unit,
) {
    BackHandler(onBack = onClose)
    val providers by vm.providers.collectAsState()
    // Shown as last seen once deleted, until it closes: the focused row vanishing threw focus to the group list.
    val seen = providers.firstOrNull { it.id == id }
    val last = remember { arrayOfNulls<ProviderEntity>(1) }
    val p = seen?.also { last[0] = it } ?: last[0]
    LaunchedEffect(seen == null) { if (seen == null && last[0] != null) onClose() } // deleted
    val deleting = id in vm.deletingPlaylists.collectAsState().value
    val update by vm.playlistUpdate.collectAsState()
    val activeId by vm.providerId.collectAsState()
    var confirmDelete by remember { mutableStateOf(false) }
    LaunchedEffect(id) { withFrameNanos { }; runCatching { first.requestFocus() } }
    if (p == null) return
    Column(modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(p.name, fontSize = 20.sp, color = Color.White, modifier = Modifier.padding(top = 6.dp, bottom = 18.dp))
        val plex = p.type.mediaServer // Plex, Jellyfin: no form to edit (signed in under Media servers), no live
        if (!plex) SettingRow(stringResource(R.string.set_a_edit), stringResource(R.string.set_a_edit_expl), null, Modifier.focusRequester(first)) { onEdit(id) }
        // Media servers: edited here, not deleted and added again (user, 26 Nov). Plex/Jellyfin/Emby/Stremio sign-ins stay as they are.
        if (plex) {
            EditRow(stringResource(R.string.set_a_name_hint), "", p.name, p.name, Modifier.focusRequester(first)) { n -> if (n.isNotBlank()) vm.editServer(id, false) { it.copy(name = n.trim()) } }
            if (p.type != com.matflixtv.app.data.db.ProviderType.STREMIO)
                EditRow(stringResource(R.string.set_b_jf_address_row), "", p.url, p.url, keyboard = androidx.compose.ui.text.input.KeyboardType.Uri) { u ->
                    if (u.isNotBlank()) vm.editServer(id, true) { it.copy(url = u.trim()) }
                }
            if (p.url == STREMIO_ADDONS_URL) EditRow(stringResource(R.string.set_b_stremio_addon_another), "", null, "https://", keyboard = androidx.compose.ui.text.input.KeyboardType.Uri) { u ->
                com.matflixtv.app.data.source.addonManifest(u)?.let { url -> vm.editServer(id, true) { it.copy(password = it.password.orEmpty().lines().plus(url).distinct().joinToString("\n")) } }
            }
            if (p.type == com.matflixtv.app.data.db.ProviderType.SMB) {
                EditRow(stringResource(R.string.set_b_username), "", p.username.orEmpty().ifEmpty { null }, p.username.orEmpty()) { u -> vm.editServer(id, true) { it.copy(username = u.trim()) } }
                EditRow(stringResource(R.string.set_b_password), "", if (p.password.isNullOrEmpty()) null else "••••", "", secret = true) { pw -> vm.editServer(id, true) { it.copy(password = pw) } }
            }
        }
        // Off leaves it out of the categories list's other playlists. The one in use hands over to another switched-on
        // playlist first; when it's the only one, it stays on.
        // Media servers say "media server" where playlists say "playlist" (user, 15 Dec).
        SwitchRow(stringResource(if (plex) R.string.set_a_use_server else R.string.set_a_use_playlist), stringResource(when { !p.enabled -> if (plex) R.string.set_a_use_server_off else R.string.set_a_use_playlist_off; activeId == id -> if (plex) R.string.set_a_use_server_on else R.string.set_a_use_playlist_on; else -> R.string.set_a_use_playlist_listed }),
            p.enabled) { on ->
            vm.setEnabled(id, on) { nextActive -> onUse(nextActive) }
        }
        if (p.type == com.matflixtv.app.data.db.ProviderType.XTREAM) AccountRow(vm, p)
        // #176: the playlists' order in Settings, the categories list and All/Search.
        val order = providers.filter { !it.type.mediaServer }.map { it.id }
        if (!plex && order.size > 1) {
            val at = order.indexOf(id)
            SettingRow(stringResource(R.string.set_a_move_up), stringResource(R.string.set_a_move_playlist_expl, at + 1, order.size), null, enabled = at > 0) { vm.movePlaylist(id, -1) }
            SettingRow(stringResource(R.string.set_a_move_down), stringResource(R.string.set_a_move_playlist_expl, at + 1, order.size), null, enabled = at < order.size - 1) { vm.movePlaylist(id, 1) }
        }
        SettingRow(stringResource(if (plex) R.string.set_a_update_server else R.string.set_a_update_playlist), update[id] ?: updatedLabel(p.lastSync), null) { vm.updatePlaylist(id) }
        listOf(com.matflixtv.app.data.model.Kind.LIVE to R.string.set_a_kind_live, com.matflixtv.app.data.model.Kind.MOVIE to R.string.set_a_kind_movies, com.matflixtv.app.data.model.Kind.SERIES to R.string.set_a_kind_series).filter { !plex || it.first != com.matflixtv.app.data.model.Kind.LIVE }.forEach { (kind, labelRes) ->
            val on = p.loads(kind)
            val label = stringResource(labelRes)
            // Greyed out and shown off while the playlist is switched off; the saved switches come back with it.
            SwitchRow(label, if (on) stringResource(if (plex) R.string.set_a_load_from_server else R.string.set_a_load_from_playlist, label) else stringResource(if (plex) R.string.set_a_not_loaded_from_server else R.string.set_a_not_loaded_from_playlist), on && p.enabled,
                enabled = p.enabled) { vm.setLoads(p, kind, it) }
        }
        SettingRow(
            stringResource(if (plex) R.string.set_a_delete_server else R.string.set_a_delete_playlist),
            when { deleting -> stringResource(R.string.set_a_deleting); confirmDelete -> stringResource(if (plex) R.string.set_a_delete_server_confirm else R.string.set_a_delete_playlist_confirm, p.name)
                else -> stringResource(if (plex) R.string.set_a_delete_server_expl else R.string.set_a_delete_playlist_expl) },
            null, busy = deleting,
        ) { if (deleting) Unit else if (confirmDelete) onDelete(id) else confirmDelete = true }

    }
}

/** #74: the Xtream login's name, status, expiry and connections from local cache; OK triggers a lightweight manual recheck. */
@Composable
private fun AccountRow(vm: SettingsViewModel, p: ProviderEntity) {
    val accounts by vm.subscriptionAccounts.collectAsState()
    val checking by vm.subscriptionChecking.collectAsState()
    val errors by vm.subscriptionErrors.collectAsState()
    val cached = accounts[p.id]
    val busy = p.id in checking
    val error = errors[p.id]
    val text = when {
        busy -> stringResource(R.string.sub_rechecking)
        cached != null -> listOfNotNull(
            cached.username ?: p.username,
            cached.rawStatus,
            when (cached.expiryKind) {
                com.matflixtv.app.data.subscription.ExpiryKind.TIMESTAMP ->
                    cached.expiryEpochMs?.let { stringResource(R.string.set_a_account_expires, fullDate(it)) }
                com.matflixtv.app.data.subscription.ExpiryKind.NO_EXPIRY ->
                    stringResource(R.string.sub_no_expiry_date)
                com.matflixtv.app.data.subscription.ExpiryKind.UNKNOWN -> null
            },
            cached.maxConnections?.takeIf { it > 0 }?.let { stringResource(R.string.set_a_account_connections, cached.activeConnections ?: 0, it) },
            error,
        ).joinToString("  ·  ")
        error != null -> error
        else -> stringResource(R.string.sub_not_checked_yet)
    }
    SettingRow(stringResource(R.string.set_a_account), text, null, busy = busy) {
        if (!busy) vm.recheckSubscription(p.id)
    }
}

private fun fullDate(t: Long): String = java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy", com.matflixtv.app.ui.namesLocale)
    .format(java.time.Instant.ofEpochMilli(t).atZone(java.time.ZoneId.systemDefault()))
