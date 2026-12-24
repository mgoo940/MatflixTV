package com.matflixtv.app.recording

import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.R
import androidx.compose.ui.res.stringResource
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.launch
import com.matflixtv.app.data.settings.END_LATE
import com.matflixtv.app.data.settings.START_EARLY
import com.matflixtv.app.ui.MenuFrame
import com.matflixtv.app.ui.MenuItem
import com.matflixtv.app.ui.settings.ChoiceRow
import com.matflixtv.app.ui.settings.EditRow
import com.matflixtv.app.ui.settings.SettingRow
import com.matflixtv.app.ui.settings.SettingsHeading
import com.matflixtv.app.ui.settings.SettingsViewModel
import com.matflixtv.app.ui.settings.SwitchRow

/** Settings › Recording & live pause: both on one page, sharing one USB drive and one network share login (#131). */
@Composable
fun RecordingGroupRows(vm: SettingsViewModel, first: Modifier) {
    val s by vm.settings.collectAsState()
    val context = LocalContext.current
    var info by remember { mutableStateOf(false) }
    var confirmOff by remember { mutableStateOf(false) }
    var rules by remember { mutableStateOf(false) }
    var free by remember { mutableStateOf<Long?>(null) }
    val drives = remember(s.recordTo, s.shiftTo) { usbDirs(context) }
    val str = { id: Int -> context.getString(id) }
    LaunchedEffect(s.recordingOn, s.recordTo, s.recordUsbPath, s.smbServer, s.smbShare, s.smbFolder, s.smbUser, s.smbPassword) {
        free = null
        if (s.recordingOn && (s.recordTo != RecStorage.SMB || s.smbServer.isNotBlank() && s.smbShare.isNotBlank())) free = vm.recordingFreeBytes(s)
    }
    val usbLabel = stringResource(if (drives.isEmpty()) R.string.vod_rec_usb_none else R.string.vod_rec_usb)
    val storeLabel: @Composable (RecStorage) -> String = { when (it) { RecStorage.INTERNAL -> stringResource(R.string.vod_rec_store_internal_title); RecStorage.USB -> usbLabel; RecStorage.SMB -> stringResource(R.string.vod_rec_store_smb_title) } }
    SettingsHeading(R.string.set_h_recording, top = false)
    SwitchRow(stringResource(R.string.vod_rec_title), stringResource(R.string.vod_rec_switch_expl), s.recordingOn, first) { on ->
        if (on) info = true else confirmOff = true
    }
    if (s.recordingOn) ChoiceRow(stringResource(R.string.vod_rec_save_recordings_to), stringResource(R.string.vod_rec_save_to_expl), RecStorage.entries, s.recordTo, storeLabel, default = AppSettings().recordTo) { to ->
        if (to == RecStorage.USB && drives.isEmpty()) vm.notice(str(R.string.vod_rec_plug_usb)) else vm.update { it.copy(recordTo = to) }
    }
    if (s.recordingOn) SwitchRow(stringResource(R.string.rec_player_buttons), stringResource(R.string.rec_player_buttons_expl), s.recordButtons) { on -> vm.update { it.copy(recordButtons = on) } }
    if (s.recordingOn) SettingRow(stringResource(R.string.vod_rule_title), stringResource(R.string.vod_rule_expl), null) { rules = true }
    // Where each Dispatcharr playlist's recordings are made.
    if (s.recordingOn) vm.providers.collectAsState().value.filter { it.type == com.matflixtv.app.data.db.ProviderType.DISPATCHARR }.forEach { p ->
        SettingRow(p.name, stringResource(if (p.password.isNullOrBlank()) R.string.dis_box_records else R.string.dis_ready), null) {}
    }
    SettingsHeading(R.string.set_h_live_pause)
    ChoiceRow(stringResource(R.string.set_b_timeshift), stringResource(R.string.set_b_timeshift_expl), listOf(0, 15, 30, 60), s.timeshiftMinutes,
        { if (it == 0) stringResource(R.string.set_b_off) else stringResource(R.string.set_b_timeshift_min, it) },
        default = AppSettings().timeshiftMinutes) { v -> vm.update { it.copy(timeshiftMinutes = v) } }
    val shiftOn = s.timeshiftMinutes != 0
    if (shiftOn) ChoiceRow(
        stringResource(R.string.set_b_live_rewind_source),
        stringResource(R.string.set_b_live_rewind_source_expl),
        com.matflixtv.app.data.settings.LiveRewindSource.entries,
        s.liveRewindSource,
        { stringResource(it.labelRes) },
        default = AppSettings().liveRewindSource,
    ) { src -> vm.update { it.copy(liveRewindSource = src) } }
    if (shiftOn) ChoiceRow(stringResource(R.string.set_b_save_shift_to), stringResource(R.string.set_b_shift_to_expl), RecStorage.entries, s.shiftTo, storeLabel, default = AppSettings().shiftTo) { to ->
        if (to == RecStorage.USB && drives.isEmpty()) vm.notice(str(R.string.vod_rec_plug_usb)) else vm.update { it.copy(shiftTo = to) }
    }
    // One drive and one share for both, shown once when either uses it.
    val uses = { r: RecStorage -> s.recordingOn && s.recordTo == r || shiftOn && s.shiftTo == r }
    if (s.recordingOn || uses(RecStorage.USB) || uses(RecStorage.SMB)) SettingsHeading(R.string.set_h_storage)
    if (uses(RecStorage.USB)) UsbDriveRow(vm, drives, s.recordUsbPath)
    if (uses(RecStorage.SMB)) SmbRows(vm)
    if (s.recordingOn) {
        SettingRow(stringResource(R.string.vod_rec_free_space_title), stringResource(R.string.vod_rec_free_space_expl), free?.let { freeSpaceText(context, it) } ?: "…") {}
        SettingsHeading(R.string.set_h_timing)
        ChoiceRow(stringResource(R.string.vod_rec_start_early), stringResource(R.string.vod_rec_start_early_expl), START_EARLY, s.startEarlyMin, { stringResource(R.string.vod_minutes_short, it) }, default = AppSettings().startEarlyMin) { m ->
            vm.update { it.copy(startEarlyMin = m) }
        }
        ChoiceRow(stringResource(R.string.vod_rec_end_late), stringResource(R.string.vod_rec_end_late_expl), END_LATE, s.endLateMin, { stringResource(R.string.vod_minutes_short, it) }, default = AppSettings().endLateMin) { m -> vm.update { it.copy(endLateMin = m) } }
        SwitchRow(stringResource(R.string.vod_rec_keep_awake), stringResource(R.string.vod_rec_keep_awake_expl), s.keepAwake) { on ->
            vm.update { it.copy(keepAwake = on) }
        }
    }

    if (rules) RecordRulesMenu { rules = false }
    if (info) MenuFrame(stringResource(R.string.vod_rec_before_title), onDismiss = { info = false }) { f ->
        Text(stringResource(R.string.vod_rec_info), fontSize = 14.sp, color = Color.White, modifier = Modifier.padding(bottom = 10.dp))
        MenuItem(stringResource(R.string.vod_ok), Modifier.focusRequester(f)) { info = false; vm.update { it.copy(recordingOn = true) } }
        MenuItem(stringResource(R.string.vod_cancel), Modifier) { info = false }
    }
    if (confirmOff) MenuFrame(stringResource(R.string.vod_rec_off_title), onDismiss = { confirmOff = false }) { f ->
        Text(stringResource(R.string.vod_rec_off_body), fontSize = 14.sp,
            color = Color.White, modifier = Modifier.padding(bottom = 10.dp))
        MenuItem(stringResource(R.string.vod_rec_turn_off), Modifier.focusRequester(f)) { confirmOff = false; vm.recordingOff() }
        MenuItem(stringResource(R.string.vod_cancel), Modifier) { confirmOff = false }
    }
}

/** The drive Recording and Live pause use, when there is more than one. */
@Composable
private fun UsbDriveRow(vm: SettingsViewModel, drives: List<java.io.File>, path: String?) {
    if (drives.size < 2) return
    val context = LocalContext.current
    val current = drives.firstOrNull { it.path == path } ?: drives.first()
    ChoiceRow(stringResource(R.string.vod_rec_usb), stringResource(R.string.vod_rec_usb_expl), drives, current, { driveName(context, it) }) { d -> vm.update { it.copy(recordUsbPath = d.path) } }
}

/** The network share's rows, one login for Recording and Live pause (#131). */
@Composable
private fun SmbRows(vm: SettingsViewModel) {
    val s by vm.settings.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var test by remember { mutableStateOf<String?>(null) }
    val str = { id: Int -> context.getString(id) }
    EditRow(stringResource(R.string.vod_rec_server), stringResource(R.string.vod_rec_server_expl), s.smbServer.ifEmpty { stringResource(R.string.vod_rec_not_set) }, s.smbServer, keyboard = KeyboardType.Uri) { v -> vm.update { it.copy(smbServer = v) } }
    EditRow(stringResource(R.string.vod_rec_share), stringResource(R.string.vod_rec_share_expl), s.smbShare.ifEmpty { stringResource(R.string.vod_rec_not_set) }, s.smbShare) { v -> vm.update { it.copy(smbShare = v) } }
    EditRow(stringResource(R.string.vod_rec_folder), stringResource(R.string.vod_rec_folder_expl), s.smbFolder.ifEmpty { stringResource(R.string.vod_rec_folder_top) }, s.smbFolder) { v -> vm.update { it.copy(smbFolder = v) } }
    EditRow(stringResource(R.string.vod_rec_username), stringResource(R.string.vod_rec_username_expl), s.smbUser.ifEmpty { stringResource(R.string.vod_rec_guest) }, s.smbUser, keyboard = KeyboardType.Password) { v -> vm.update { it.copy(smbUser = v) } }
    EditRow(stringResource(R.string.vod_rec_password), stringResource(R.string.vod_rec_password_expl), if (s.smbPassword.isEmpty()) stringResource(R.string.vod_rec_not_set) else "••••••", s.smbPassword,
        keyboard = KeyboardType.Password, secret = true) { v -> vm.update { it.copy(smbPassword = v) } }
    var browse by remember { mutableStateOf(false) }
    SettingRow(stringResource(R.string.vod_rec_browse), stringResource(R.string.vod_rec_browse_expl), null) { browse = true }
    if (browse) SmbBrowser(vm) { browse = false }
    SettingRow(stringResource(R.string.vod_rec_test), stringResource(R.string.vod_rec_test_expl), test) {
        test = str(R.string.vod_rec_testing)
        scope.launch { test = vm.testShare(s)?.let { context.getString(R.string.vod_rec_test_failed, it) } ?: str(R.string.vod_ok) }
    }
}

/** A drive's name as Android shows it ("SanDisk", "USB drive"), from the volume holding [dir]. */
private fun driveName(context: android.content.Context, dir: java.io.File): String =
    context.getSystemService(android.os.storage.StorageManager::class.java).getStorageVolume(dir)?.getDescription(context) ?: dir.path

/** Browse: the server's shares, then folders inside one; "Use this folder" sets the share and folder rows. */
@Composable
private fun SmbBrowser(vm: SettingsViewModel, onDone: () -> Unit) {
    val s by vm.settings.collectAsState()
    val context = LocalContext.current
    var share by remember { mutableStateOf<String?>(null) } // null = the list of shares
    var folder by remember { mutableStateOf("") }
    var items by remember { mutableStateOf<List<String>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(share, folder) {
        items = null; error = null
        try { items = share?.let { vm.smbFolders(s, it, folder) } ?: vm.smbShares(s) }
        catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; error = context.getString(R.string.vod_rec_test_failed, e.message ?: e::class.simpleName.orEmpty()) }
    }
    fun up() { if (folder.isEmpty()) share = null else folder = folder.substringBeforeLast('/', "") }
    MenuFrame(listOfNotNull(s.smbServer, share, folder.ifEmpty { null }).joinToString(" / "), onDismiss = onDone) { f ->
        var first = true
        fun mod() = if (first) { first = false; Modifier.focusRequester(f) } else Modifier
        // A new list replaces the focused item: focus goes to the new first one.
        LaunchedEffect(share, folder, items != null, error != null) { androidx.compose.runtime.withFrameNanos { }; runCatching { f.requestFocus() } }
        if (share != null) {
            MenuItem(stringResource(R.string.vod_rec_use_folder), mod()) { vm.update { it.copy(smbShare = share!!, smbFolder = folder) }; onDone() }
            MenuItem(stringResource(R.string.vod_rec_up), mod()) { up() }
        }
        when {
            error != null -> Text(error!!, fontSize = 14.sp, color = Color(0xFFFF8A80), modifier = Modifier.padding(10.dp))
            items == null -> Text(stringResource(R.string.vod_rec_looking), fontSize = 14.sp, color = Color.White, modifier = Modifier.padding(10.dp))
            items!!.isEmpty() -> Text(stringResource(R.string.vod_rec_none_here), fontSize = 14.sp, color = Color.White, modifier = Modifier.padding(10.dp))
            else -> items!!.forEach { name ->
                MenuItem(name, mod(), more = true) { if (share == null) share = name else folder = if (folder.isEmpty()) name else "$folder/$name" }
            }
        }
        if (share == null && (error != null || items?.isEmpty() == true)) MenuItem(stringResource(R.string.vod_cancel), mod()) { onDone() }
    }
}
