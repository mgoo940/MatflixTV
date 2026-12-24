package com.matflixtv.app.ui.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.matflixtv.app.R
import com.matflixtv.app.data.settings.RemoteAction
import com.matflixtv.app.data.settings.RemoteCaptureState
import com.matflixtv.app.data.settings.encodeRemoteButtons
import com.matflixtv.app.data.settings.isAssignableRemoteKey
import com.matflixtv.app.data.settings.isNumberKeyCode
import com.matflixtv.app.data.settings.parseRemoteButtons
import com.matflixtv.app.data.settings.remoteKeyLabel
import com.matflixtv.app.ui.MenuFrame
import com.matflixtv.app.ui.MenuItem
import com.matflixtv.app.ui.theme.LocalTheme

/** Settings › Remote Control › Remote Buttons: number-key mode toggle and custom button assignments. */
@Composable
fun RemoteButtonsRows(vm: SettingsViewModel) {
    val s by vm.settings.collectAsState()
    val assignments = remember(s.remoteButtons) { parseRemoteButtons(s.remoteButtons) }
    var adding by remember { mutableStateOf(false) }
    var editingKey by remember { mutableStateOf<Int?>(null) }

    SettingsHeading(R.string.set_h_remote_buttons)
    SwitchRow(
        title = stringResource(R.string.set_b_number_keys_channels),
        explanation = stringResource(R.string.set_b_number_keys_channels_expl),
        checked = s.numberKeysForChannels,
        modifier = Modifier.testTag("remoteNumberKeysSwitch"),
    ) { on ->
        vm.update { it.copy(numberKeysForChannels = on) }
    }

    assignments.forEach { (keyCode, action) ->
        val pausedForNumbers = isNumberKeyCode(keyCode) && s.numberKeysForChannels
        SettingRow(
            title = remoteKeyLabel(keyCode),
            explanation = stringResource(
                if (pausedForNumbers) R.string.set_b_remote_btn_number_paused_expl
                else R.string.set_b_remote_btn_edit_expl,
            ),
            value = stringResource(action.labelRes) + " ›",
            modifier = Modifier.testTag("remoteButtonRow_$keyCode"),
        ) {
            editingKey = keyCode
        }
    }

    SettingRow(
        title = stringResource(R.string.set_b_remote_add_button),
        explanation = stringResource(R.string.set_b_remote_add_button_expl),
        value = "›",
        modifier = Modifier.testTag("remoteAddButtonRow"),
    ) {
        adding = true
    }

    if (adding) {
        AddRemoteButtonDialog(
            allowNumberKeys = !s.numberKeysForChannels,
            onAssign = { keyCode, action ->
                vm.update { cur ->
                    val updated = parseRemoteButtons(cur.remoteButtons) + (keyCode to action)
                    cur.copy(remoteButtons = updated.encodeRemoteButtons())
                }
                adding = false
            },
            onDismiss = { adding = false },
        )
    }

    editingKey?.let { keyCode ->
        val currentAction = assignments[keyCode]
        if (currentAction == null) {
            editingKey = null
        } else {
            EditRemoteButtonDialog(
                keyCode = keyCode,
                currentAction = currentAction,
                onChange = { action ->
                    vm.update { cur ->
                        val updated = parseRemoteButtons(cur.remoteButtons) + (keyCode to action)
                        cur.copy(remoteButtons = updated.encodeRemoteButtons())
                    }
                    editingKey = null
                },
                onRemove = {
                    vm.update { cur ->
                        val updated = parseRemoteButtons(cur.remoteButtons) - keyCode
                        cur.copy(remoteButtons = updated.encodeRemoteButtons())
                    }
                    editingKey = null
                },
                onDismiss = { editingKey = null },
            )
        }
    }
}

@Composable
private fun AddRemoteButtonDialog(
    allowNumberKeys: Boolean,
    onAssign: (Int, RemoteAction) -> Unit,
    onDismiss: () -> Unit,
) {
    var capturedKey by remember { mutableStateOf<Int?>(null) }
    var rejectedHint by remember { mutableStateOf<String?>(null) }
    val reservedMsg = stringResource(R.string.set_b_remote_key_reserved)
    val numbersEnabledMsg = stringResource(R.string.set_b_remote_key_numbers_on)

    DisposableEffect(Unit) {
        RemoteCaptureState.capturing = true
        onDispose { RemoteCaptureState.capturing = false }
    }

    if (capturedKey == null) {
        MenuFrame(
            title = stringResource(R.string.set_b_remote_add_button),
            onDismiss = onDismiss,
        ) { first ->
            Text(
                text = stringResource(R.string.set_b_remote_press_prompt),
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = Color.White,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
                    .testTag("remoteCapturePrompt"),
            )
            rejectedHint?.let { hint ->
                Text(
                    text = hint,
                    fontSize = 12.sp,
                    color = LocalTheme.current.colors.accent,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp)
                        .testTag("remoteCaptureHint"),
                )
            }
            MenuItem(
                label = stringResource(R.string.set_b_cancel),
                modifier = Modifier
                    .focusRequester(first)
                    .testTag("remoteCaptureCancel")
                    .onPreviewKeyEvent { e ->
                        if (e.type != KeyEventType.KeyDown || e.nativeKeyEvent.repeatCount != 0) return@onPreviewKeyEvent false
                        val code = e.nativeKeyEvent.keyCode
                        if (e.key == Key.Back || e.key == Key.Escape) return@onPreviewKeyEvent false
                        if (e.key == Key.DirectionCenter || e.key == Key.Enter || e.key == Key.NumPadEnter) return@onPreviewKeyEvent false
                        if (isAssignableRemoteKey(code, allowNumberKeys)) {
                            rejectedHint = null
                            capturedKey = code
                            true
                        } else {
                            rejectedHint = if (isNumberKeyCode(code) && !allowNumberKeys) numbersEnabledMsg else reservedMsg
                            true
                        }
                    },
            ) { onDismiss() }
        }
    } else {
        val code = capturedKey!!
        MenuFrame(
            title = stringResource(R.string.set_b_remote_choose_action, remoteKeyLabel(code)),
            onDismiss = onDismiss,
        ) { first ->
            RemoteAction.entries.forEachIndexed { i, action ->
                MenuItem(
                    label = stringResource(action.labelRes),
                    modifier = (if (i == 0) Modifier.focusRequester(first) else Modifier)
                        .testTag("remoteAction_${action.name}"),
                ) {
                    onAssign(code, action)
                }
            }
            MenuItem(stringResource(R.string.set_b_cancel), Modifier) { onDismiss() }
        }
    }
}

@Composable
private fun EditRemoteButtonDialog(
    keyCode: Int,
    currentAction: RemoteAction,
    onChange: (RemoteAction) -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
) {
    MenuFrame(
        title = stringResource(R.string.set_b_remote_choose_action, remoteKeyLabel(keyCode)),
        onDismiss = onDismiss,
    ) { first ->
        RemoteAction.entries.forEachIndexed { i, action ->
            val label = stringResource(action.labelRes) + if (action == currentAction) " ✓" else ""
            MenuItem(
                label = label,
                modifier = (if (i == 0) Modifier.focusRequester(first) else Modifier)
                    .testTag("remoteEditAction_${action.name}"),
            ) {
                onChange(action)
            }
        }
        MenuItem(
            label = stringResource(R.string.set_b_remote_remove_button),
            modifier = Modifier.testTag("remoteRemoveButton"),
        ) {
            onRemove()
        }
    }
}
