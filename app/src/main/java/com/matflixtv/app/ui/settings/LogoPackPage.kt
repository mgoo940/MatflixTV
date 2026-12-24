package com.matflixtv.app.ui.settings

import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import com.matflixtv.app.R

import com.matflixtv.app.ui.theme.LocalTheme

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.tv.material3.Text
import com.matflixtv.app.data.files.allFilesAccessIntent
import com.matflixtv.app.data.files.canPickFile
import com.matflixtv.app.data.files.displayName
import com.matflixtv.app.data.files.hasAllFilesAccess
import com.matflixtv.app.data.files.pickFileIntent

private const val ZIP = "application/zip"

/** Import logo pack (spec §4.2), inside the Channel logos page: Browse files…, all files access, the .zip files found, Remove. */
@Composable
fun LogoPackSection(vm: SettingsViewModel) {
    val context = LocalContext.current
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    val status by vm.packStatus.collectAsState()
    val files by vm.zipFiles.collectAsState()
    val count by vm.packCount.collectAsState()
    var access by remember { mutableStateOf(canRead(context)) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        // Back from the system access screen or a file manager: look again.
        val o = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) { access = canRead(context); vm.refreshZips() } }
        lifecycle.addObserver(o)
        onDispose { lifecycle.removeObserver(o) }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        r.data?.data?.let { vm.importPack(it, displayName(context, it)) }
    }
    val askRead = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { access = it; vm.refreshZips() }
    var confirmRemove by remember { mutableStateOf(false) }
    fun firstOr(): Modifier = Modifier

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        status?.let { Text(it, fontSize = 15.sp, color = Color.White, modifier = Modifier.padding(bottom = 8.dp)) }
        if (remember { canPickFile(context, ZIP) }) {
            SettingRow(stringResource(R.string.set_a_browse_files), stringResource(R.string.set_a_browse_files_expl), null, firstOr()) { pick.launch(pickFileIntent(ZIP)) }
        }
        if (!access) {
            if (Build.VERSION.SDK_INT >= 30) {
                val intent = remember { allFilesAccessIntent(context) }
                SettingRow(stringResource(R.string.set_a_allow_all_files),
                    if (intent != null) stringResource(R.string.set_a_allow_all_files_expl)
                    else stringResource(R.string.set_a_allow_all_files_unavailable), null, firstOr()) {
                    intent?.let { runCatching { context.startActivity(it) } }
                }
            } else {
                SettingRow(stringResource(R.string.set_a_allow_files), stringResource(R.string.set_a_allow_files_expl), null, firstOr()) {
                    askRead.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
                }
            }
        }
        files.forEach { f ->
            SettingRow(f.name, stringResource(R.string.set_a_zip_file_expl, f.volume, f.size / 1_048_576.0), null, firstOr()) { vm.importPack(f.uri, f.name) }
        }
        if (files.isEmpty() && access) Text(stringResource(R.string.set_a_no_zip_files), fontSize = 14.sp, color = LocalTheme.current.colors.muted)
        if (count > 0) {
            SettingRow(stringResource(R.string.set_a_remove_logo_pack),
                if (confirmRemove) stringResource(R.string.set_a_remove_logo_pack_confirm) else pluralStringResource(R.plurals.set_a_logos_in_use, count, count),
                null, firstOr()) {
                // This row disappears: move focus up first, or it falls to the group list and switches group.
                if (confirmRemove) { focus.moveFocus(FocusDirection.Up); vm.removePack(); confirmRemove = false } else confirmRemove = true
            }
        }
    }
}

private fun canRead(context: android.content.Context): Boolean =
    if (Build.VERSION.SDK_INT >= 30) hasAllFilesAccess()
    else context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
