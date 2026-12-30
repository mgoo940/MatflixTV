package com.matflixtv.app.ui

import com.matflixtv.app.R
import com.matflixtv.app.ui.theme.LocalTheme
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.source.MatflixConfig
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType

/** Add a playlist, or edit [editId]'s URL, login and user agent (its EPG sources are managed in Settings). */
@Composable
fun ProviderFormScreen(vm: AppViewModel, settingsVm: com.matflixtv.app.ui.settings.SettingsViewModel, editId: Long? = null) {
    // Wait for the playlist being edited so the fields start filled in.
    val editing by produceState<ProviderEntity?>(null, editId) { value = editId?.let { vm.provider(it) } }
    if (editId != null && editing == null) return
    key(editing?.id) { ProviderForm(vm, settingsVm, editing) }
}

@Composable
private fun ProviderForm(vm: AppViewModel, settingsVm: com.matflixtv.app.ui.settings.SettingsViewModel, editing: ProviderEntity?) {
    val state by vm.form.collectAsState()
    var type by rememberSaveable { mutableStateOf(editing?.type ?: ProviderType.XTREAM) }
    var url by rememberSaveable { mutableStateOf(editing?.url.orEmpty()) }
    var xtreamServerUrl by rememberSaveable {
        mutableStateOf(
            if (editing?.type == ProviderType.XTREAM) editing.url.ifBlank { MatflixConfig.XTREAM_SERVER_URL }
            else MatflixConfig.XTREAM_SERVER_URL,
        )
    }
    var showAltServerField by rememberSaveable { mutableStateOf(false) }
    var focusServerField by remember { mutableStateOf(false) }
    var altServerValidationError by remember { mutableStateOf<String?>(null) }
    var pendingAltServerConfirm by remember { mutableStateOf<String?>(null) }
    var confirmedAltServerUrl by rememberSaveable { mutableStateOf<String?>(null) }
    var user by rememberSaveable { mutableStateOf(editing?.username.orEmpty()) }
    var pass by rememberSaveable { mutableStateOf(editing?.password.orEmpty().substringBefore('\n')) }
    // Stalker keeps "serial\ndeviceId\ndeviceId2\nmodel" in the password column (StalkerLogin); the form shows them as separate fields.
    val stalkerEdit = editing?.takeIf { it.type == ProviderType.STALKER }?.let { com.matflixtv.app.data.source.StalkerLogin.from(it.username, it.password) }
    var deviceId by rememberSaveable { mutableStateOf(stalkerEdit?.deviceId.orEmpty()) }
    var deviceId2 by rememberSaveable { mutableStateOf(stalkerEdit?.deviceId2.orEmpty()) }
    var model by rememberSaveable { mutableStateOf(stalkerEdit?.model.orEmpty()) }
    var epg by rememberSaveable { mutableStateOf("") }
    var agent by rememberSaveable { mutableStateOf(editing?.userAgent.orEmpty()) }

    var name by rememberSaveable { mutableStateOf(editing?.name.orEmpty()) }
    /** Adding: the kinds not to load (as [ProviderEntity.contentOff]); later they're switches on the playlist's page. */
    var contentOff by rememberSaveable { mutableStateOf("") }
    var sendLogs by remember { mutableStateOf(false) }
    val firstRun = editing == null && vm.stack.collectAsState().value.size == 1
    var autoLinkStremioConsent by rememberSaveable { mutableStateOf(true) }
    var page by rememberSaveable { mutableStateOf(if (firstRun) SetupPage.WELCOME else SetupPage.FORM) }
    // Where the form's focus starts: Save once there is something to send again or to correct, else its first row.
    var toSave by remember { mutableStateOf(false) }
    val start = remember { FocusRequester() }
    val save = remember { FocusRequester() }
    // What was typed may never have been saved (a failed add is removed), so the scrubber is given it directly.
    if (sendLogs) com.matflixtv.app.ui.settings.SendLogsPage(listOf(user, pass, deviceId, deviceId2)) { sendLogs = false; runCatching { save.requestFocus() } }
    val phoneForm: @Composable (Modifier) -> Unit = { mod ->
        // Secrets are never sent to the phone (plain HTTP on the LAN): editing, they start blank and blank keeps them.
        val edit = editing != null
        val keep = stringResource(R.string.set_b_phone_blank_keeps)
        fun f(key: String, label: String, value: String, secret: Boolean, vararg t: ProviderType) =
            com.matflixtv.app.data.support.PhoneField(key, if (secret && edit) "$label ($keep)" else label, value, secret, t.map { it.name }.toSet())
        val x = ProviderType.XTREAM; val m = ProviderType.M3U; val st = ProviderType.STALKER; val d = ProviderType.DISPATCHARR
        val fields = if (!edit) {
            buildList {
                add(f("user", stringResource(R.string.set_b_username), user, false, x))
                add(f("pass", stringResource(R.string.set_b_password), "", true, x))
                if (firstRun) {
                    add(
                        com.matflixtv.app.data.support.PhoneField(
                            key = PHONE_AUTO_LINK_STREMIO_KEY,
                            label = stringResource(R.string.matflix_stremio_consent_title),
                            secret = false,
                            types = setOf(x.name),
                            checkbox = true,
                            checked = autoLinkStremioConsent,
                            hint = stringResource(R.string.matflix_stremio_consent_body),
                        ),
                    )
                }
            }
        } else {
            listOf(
                f("murl", stringResource(R.string.set_b_playlist_url), url.takeIf { type == m }.orEmpty(), edit, m), // an M3U address often holds the login
                f("surl", stringResource(R.string.set_b_portal_url), url.takeIf { type == st }.orEmpty(), false, st),
                f("durl", stringResource(R.string.set_b_server_url), url.takeIf { type == d }.orEmpty(), false, d),
                f("dkey", stringResource(R.string.dis_api_key), "", true, d),
                f("user", stringResource(R.string.set_b_username), user.takeIf { type == x }.orEmpty(), false, x),
                f("pass", stringResource(R.string.set_b_password), "", true, x),
                f("mac", stringResource(R.string.set_b_mac_form), "", true, st),
                f("serial", stringResource(R.string.set_b_serial_optional), "", true, st),
                f("deviceId", stringResource(R.string.set_b_device_id), "", true, st),
                f("deviceId2", stringResource(R.string.set_b_device_id2), "", true, st),
                f("model", stringResource(R.string.set_b_stb_model), model, false, st),
                // Simplified Matflix TV Xtream login: omit User Agent and Playlist Name on Xtream phone setup too.
                f("agent", stringResource(R.string.set_b_user_agent), agent, false, m, st, d),
                f("name", stringResource(R.string.set_b_name_optional), name, false, m, st, d),
            )
        }
        val phoneSubmitLabel = if (!edit) stringResource(R.string.set_b_matflix_sign_in) else stringResource(R.string.set_b_phone_send)
        com.matflixtv.app.ui.settings.PhoneFormQr(if (edit) "editplaylist" else "addplaylist",
            if (editing == null) stringResource(R.string.set_b_matflix_sign_in_title) else stringResource(R.string.set_b_edit_playlist, editing.name),
            emptyList(), if (edit) type.name else ProviderType.XTREAM.name, fields,
            onSubmit = { form ->
                if (state.busy) return@PhoneFormQr
                fun get(k: String) = form[k]?.trim().orEmpty()
                fun secret(k: String, old: String) = get(k).ifEmpty { if (edit) old else "" }
                val effectiveType = if (edit) type else ProviderType.XTREAM
                type = effectiveType
                when (effectiveType) {
                    ProviderType.XTREAM -> {
                        val effectiveUrl = editing?.url?.ifBlank { MatflixConfig.XTREAM_SERVER_URL } ?: MatflixConfig.XTREAM_SERVER_URL
                        xtreamServerUrl = effectiveUrl
                        user = get("user")
                        pass = secret("pass", pass)
                        agent = ""
                        name = MatflixConfig.XTREAM_PLAYLIST_NAME
                        val phoneConsent = if (firstRun) parseExplicitPhoneConsent(form[PHONE_AUTO_LINK_STREMIO_KEY]) else false
                        if (firstRun) autoLinkStremioConsent = phoneConsent
                        if (user.isNotBlank() && pass.isNotBlank()) {
                            vm.save(
                                ProviderType.XTREAM,
                                effectiveUrl,
                                user,
                                pass,
                                "",
                                "",
                                editing,
                                MatflixConfig.XTREAM_PLAYLIST_NAME,
                                contentOff,
                                autoLinkStremioConsent = resolvePhoneOnboardingConsent(firstRun, form),
                            )
                            return@PhoneFormQr
                        }
                    }
                    ProviderType.M3U -> { url = secret("murl", url); epg = get("epg"); agent = get("agent"); name = get("name") }
                    ProviderType.DISPATCHARR -> { url = get("durl"); pass = secret("dkey", pass); agent = get("agent"); name = get("name") }
                    ProviderType.PLEX, ProviderType.JELLYFIN, ProviderType.STREMIO, ProviderType.EMBY, ProviderType.SMB -> Unit // added under Media servers, never by this form
                    ProviderType.STALKER -> {
                        url = get("surl"); user = secret("mac", user); pass = secret("serial", pass)
                        deviceId = secret("deviceId", deviceId); deviceId2 = secret("deviceId2", deviceId2); model = get("model")
                        agent = get("agent"); name = get("name")
                    }
                }
                if (page == SetupPage.WELCOME) { toSave = true; page = SetupPage.FORM } else runCatching { save.requestFocus() } // one OK on Save from here
            }, mod, sendLabel = phoneSubmitLabel)
    }
    val scroll = rememberScrollState()
    val flow = state.busy || state.countries != null || state.popular != null || state.stremioOffer || state.result != null
    // Every page but Welcome, which has its own; not over a form scrolled under it.
    if (flow || when (page) { SetupPage.WELCOME -> false; SetupPage.FORM -> scroll.value == 0; else -> true }) SetupLogo()
    when (resolveOnboardingStage(firstRun, page, state)) {
        OnboardingStage.LOADING -> {
            toSave = true // cancelled or failed: what was typed is still here
            LoadingScreen(state, onLeave = vm::leaveImport)
            return
        }
        OnboardingStage.COUNTRIES -> { CountriesScreen(state, vm::chooseCountries); return }
        OnboardingStage.FAVOURITES -> { FavouritesScreen(state, vm::pickFavourites); return }
        OnboardingStage.STREMIO -> {
            OnboardingStremioScreen(
                flow = settingsVm.stremio,
                onLinked = vm::completeStremioOnboarding,
                onSkip = vm::skipStremioOnboarding,
                autoLinkPlaylistId = state.providerId,
                autoLinkConsent = state.stremioAutoLinkConsent,
            )
            return
        }
        OnboardingStage.DONE -> {
            if (state.job == FormJob.RESTORE) LaunchedEffect(Unit) { settingsVm.cancelRestore() } // its logins are done with
            PlaylistDoneScreen(state, onFinish = { if (state.job != FormJob.EDIT) vm.done() else vm.back() }, onBack = if (firstRun) vm::done else null)
            return
        }
        OnboardingStage.WELCOME -> {
            WelcomeScreen(phoneForm, onRemote = { page = SetupPage.FORM }, onRestore = { page = SetupPage.RESTORE }, onFollow = { page = SetupPage.FOLLOWER })
            return
        }
        OnboardingStage.RESTORE -> {
            RestorePage(settingsVm, state.error, onRestore = { b, logins -> vm.restoreBackup(b, logins, settingsVm::restoreMessage) }) { settingsVm.cancelRestore(); page = SetupPage.WELCOME; vm.clearError() }
            return
        }
        OnboardingStage.FOLLOWER -> {
            FollowerPage(settingsVm.sync, state.error, onPaired = vm::followMaster) { page = SetupPage.WELCOME; vm.clearError() }
            return
        }
        OnboardingStage.FORM -> Unit
    }
    val isMatflixXtream = type == ProviderType.XTREAM
    val isNewMatflixXtream = isMatflixXtream && editing == null
    val usernameFocus = remember { FocusRequester() }
    val serverUrlFocus = remember { FocusRequester() }
    val invalidAltUrlMessage = stringResource(R.string.set_b_alt_server_invalid)
    val submitMatflixXtream: (String?) -> Unit = { confirmedOverride ->
        if (!state.busy) {
            if (editing != null) {
                vm.save(
                    ProviderType.XTREAM,
                    editing.url.ifBlank { MatflixConfig.XTREAM_SERVER_URL },
                    user,
                    pass,
                    "",
                    "",
                    editing,
                    MatflixConfig.XTREAM_PLAYLIST_NAME,
                    contentOff,
                )
            } else if (!showAltServerField) {
                altServerValidationError = null
                vm.save(
                    ProviderType.XTREAM,
                    MatflixConfig.XTREAM_SERVER_URL,
                    user,
                    pass,
                    "",
                    "",
                    null,
                    MatflixConfig.XTREAM_PLAYLIST_NAME,
                    contentOff,
                    autoLinkStremioConsent = firstRun && autoLinkStremioConsent,
                )
            } else {
                val normalized = MatflixConfig.normalizeUrl(xtreamServerUrl)
                if (normalized == null || MatflixConfig.isMatflixServer(normalized)) {
                    altServerValidationError = null
                    xtreamServerUrl = MatflixConfig.XTREAM_SERVER_URL
                    vm.save(
                        ProviderType.XTREAM,
                        MatflixConfig.XTREAM_SERVER_URL,
                        user,
                        pass,
                        "",
                        "",
                        null,
                        MatflixConfig.XTREAM_PLAYLIST_NAME,
                        contentOff,
                        autoLinkStremioConsent = firstRun && autoLinkStremioConsent,
                    )
                } else {
                    val validAlt = MatflixConfig.validateAlternativeServerUrl(normalized)
                    if (validAlt == null) {
                        altServerValidationError = invalidAltUrlMessage
                    } else if (user.trim().isEmpty() || pass.isEmpty()) {
                        altServerValidationError = null
                        vm.save(
                            ProviderType.XTREAM,
                            validAlt,
                            user,
                            pass,
                            "",
                            "",
                            null,
                            MatflixConfig.XTREAM_PLAYLIST_NAME,
                            contentOff,
                            autoLinkStremioConsent = firstRun && autoLinkStremioConsent,
                        )
                    } else if (confirmedOverride == validAlt || confirmedAltServerUrl == validAlt) {
                        altServerValidationError = null
                        xtreamServerUrl = validAlt
                        confirmedAltServerUrl = validAlt
                        vm.save(
                            ProviderType.XTREAM,
                            validAlt,
                            user,
                            pass,
                            "",
                            "",
                            null,
                            MatflixConfig.XTREAM_PLAYLIST_NAME,
                            contentOff,
                            alternativeServerConfirmed = true,
                            autoLinkStremioConsent = firstRun && autoLinkStremioConsent,
                        )
                    } else {
                        altServerValidationError = null
                        pendingAltServerConfirm = validAlt
                    }
                }
            }
        }
    }
    if (isNewMatflixXtream && state.connectionFailure) {
        MatflixConnectionFailureDialog(
            onRetry = {
                vm.clearError()
                submitMatflixXtream(null)
            },
            onChangeServer = {
                vm.clearError()
                altServerValidationError = null
                if (xtreamServerUrl.isBlank()) xtreamServerUrl = MatflixConfig.XTREAM_SERVER_URL
                showAltServerField = true
                focusServerField = true
            },
            onCancel = {
                vm.clearError()
            },
        )
    }
    pendingAltServerConfirm?.let { candidateUrl ->
        ConfirmAlternativeServerDialog(
            serverUrl = candidateUrl,
            onConfirm = {
                pendingAltServerConfirm = null
                submitMatflixXtream(candidateUrl)
            },
            onCancel = {
                pendingAltServerConfirm = null
            },
        )
    }
    if (firstRun) BackHandler { toSave = false; page = SetupPage.WELCOME; vm.clearError() }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        val target = when {
            toSave -> save
            isMatflixXtream -> usernameFocus
            else -> start
        }
        runCatching { target.requestFocus() }
    }
    LaunchedEffect(focusServerField, showAltServerField) {
        if (focusServerField && showAltServerField) {
            withFrameNanos { }
            runCatching { serverUrlFocus.requestFocus() }
            focusServerField = false
        }
    }
    val formColumn: @Composable () -> Unit = {
        Column(Modifier.width(560.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (isNewMatflixXtream && showAltServerField) {
                FormField(
                    stringResource(R.string.set_b_alt_server_address),
                    xtreamServerUrl,
                    KeyboardType.Uri,
                    modifier = Modifier.focusRequester(serverUrlFocus).testTag("alt_server_url_input"),
                ) {
                    xtreamServerUrl = it
                    altServerValidationError = null
                }
                Text(
                    stringResource(R.string.set_b_alt_server_hint),
                    color = LocalTheme.current.colors.muted,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(start = 170.dp).testTag("alt_server_hint"),
                )
                altServerValidationError?.let { msg ->
                    Text(msg, color = Color(0xFFFF8A80), fontSize = 13.sp, modifier = Modifier.padding(start = 170.dp).testTag("alt_server_error"))
                }
            } else if (!isMatflixXtream) {
                FormField(
                    stringResource(when (type) {
                        ProviderType.XTREAM, ProviderType.DISPATCHARR -> R.string.set_b_server_url
                        ProviderType.M3U -> R.string.set_b_playlist_url
                        ProviderType.PLEX, ProviderType.JELLYFIN, ProviderType.STREMIO, ProviderType.EMBY, ProviderType.SMB -> R.string.set_b_server_url
                        ProviderType.STALKER -> R.string.set_b_portal_url
                    }),
                    url,
                    KeyboardType.Uri,
                    modifier = if (editing != null) Modifier.focusRequester(start) else Modifier,
                ) { url = it }
            }
            if (type == ProviderType.STALKER) {
                FormField(stringResource(R.string.set_b_mac_form), user, KeyboardType.Password) { user = it }
                FormField(stringResource(R.string.set_b_serial_optional), pass, KeyboardType.Password) { pass = it }
                FormField(stringResource(R.string.set_b_device_id), deviceId, KeyboardType.Password) { deviceId = it }
                FormField(stringResource(R.string.set_b_device_id2), deviceId2, KeyboardType.Password) { deviceId2 = it }
                FormField(stringResource(R.string.set_b_stb_model), model, KeyboardType.Password) { model = it }
            } else if (type == ProviderType.XTREAM) {
                // The password keyboard has the number row many providers' usernames need.
                FormField(
                    stringResource(R.string.set_b_username),
                    user,
                    KeyboardType.Password,
                    modifier = Modifier.focusRequester(usernameFocus).testTag("xtream_username_input"),
                ) { user = it }
                FormField(
                    stringResource(R.string.set_b_password),
                    pass,
                    KeyboardType.Password,
                    secret = true,
                    modifier = Modifier.testTag("xtream_password_input"),
                ) { pass = it }
            } else if (type == ProviderType.DISPATCHARR) {
                FormField(stringResource(R.string.dis_api_key), pass, KeyboardType.Password, secret = true) { pass = it }
                Text(stringResource(R.string.dis_key_hint), color = LocalTheme.current.colors.muted, fontSize = 13.sp, modifier = Modifier.padding(start = 170.dp))
            } else if (editing == null) {
                FormField(stringResource(R.string.set_b_epg_urls), epg, KeyboardType.Uri) { epg = it }
            }
            if (!isMatflixXtream) {
                FormField(stringResource(R.string.set_b_user_agent), agent) { agent = it }
                com.matflixtv.app.ui.settings.EditRow(stringResource(R.string.set_b_name_optional), stringResource(R.string.set_b_name_expl),
                    // Down goes to Save: the nearest-below search picked "Refresh guide now".
                    modifier = if (editing == null) Modifier else Modifier.focusProperties { down = save },
                    value = name.ifBlank { stringResource(R.string.set_b_automatic) }, initial = name, saveLabel = stringResource(R.string.set_b_confirm)) { name = it } // "Save" here read as the form's Save (user, 2026-11-15)
            }
            if (editing == null && !isMatflixXtream) ContentRow(contentOff, save) { contentOff = it }
            if (isNewMatflixXtream && firstRun) {
                com.matflixtv.app.ui.settings.SwitchRow(
                    title = stringResource(R.string.matflix_stremio_consent_title),
                    explanation = stringResource(R.string.matflix_stremio_consent_body),
                    checked = autoLinkStremioConsent,
                    modifier = Modifier.testTag("matflix_stremio_consent_toggle"),
                ) { autoLinkStremioConsent = it }
            }
            FormButton(
                stringResource(if (isNewMatflixXtream) R.string.set_b_matflix_sign_in else R.string.set_b_save),
                Modifier.fillMaxWidth().focusRequester(save).testTag("provider_save_button"),
            ) {
                if (isMatflixXtream) {
                    submitMatflixXtream(null)
                } else {
                    val secret = if (type == ProviderType.STALKER) com.matflixtv.app.data.source.StalkerLogin(user, pass, deviceId, deviceId2, model).packed().orEmpty() else pass
                    vm.save(type, url, user, secret, epg, agent, editing, name, contentOff)
                }
            }
            // Below Save, not above it: a line above pushed Save off the bottom of the Stalker form.
            if (!(isNewMatflixXtream && state.connectionFailure)) {
                state.error?.let {
                    Text(it, color = Color(0xFFFF8A80), fontSize = 13.sp, maxLines = 5, modifier = Modifier.testTag("provider_form_error"))
                    // Saved without the new key: the playlist works, its recordings stay on this box.
                    if (state.keyAnyway) FormButton(stringResource(R.string.dis_save_anyway), Modifier.fillMaxWidth().padding(top = 4.dp)) {
                        vm.save(type, url, user, editing?.password.orEmpty(), epg, agent, editing, name, contentOff, keyChecked = true)
                    }
                    FormButton(stringResource(R.string.set_b_send_logs), Modifier.fillMaxWidth().padding(top = 4.dp)) { sendLogs = true }
                }
            }
        }
    }
    if (isMatflixXtream) {
        // Simplified Matflix TV Xtream login: centre the remaining fields and QR panel for a balanced layout.
        Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 28.dp)) {
            Text(
                if (editing == null) stringResource(R.string.set_b_matflix_sign_in_title) else stringResource(R.string.set_b_edit_playlist, editing.name),
                style = MaterialTheme.typography.headlineSmall,
                color = Color.White,
                modifier = Modifier.padding(end = LOGO_ROOM).testTag("provider_form_heading"),
            )
            Row(
                Modifier.weight(1f).fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(40.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                formColumn()
                Column(Modifier.width(240.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    phoneForm(Modifier.fillMaxWidth())
                }
            }
        }
    } else {
        // One 1080p screen (960×540 dp): labels sit beside the fields, the phone code on the right.
        // Scrolls only when the Name box is open on the tallest (Stalker) form.
        Column(Modifier.verticalScroll(scroll).padding(horizontal = 48.dp, vertical = 28.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (editing == null) stringResource(R.string.set_b_add_playlist) else stringResource(R.string.set_b_edit_playlist, editing.name), style = MaterialTheme.typography.headlineSmall, color = Color.White, modifier = Modifier.padding(end = LOGO_ROOM))
            Row(horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                formColumn()
                Column(Modifier.width(240.dp).padding(top = 56.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    phoneForm(Modifier.fillMaxWidth())
                }
            }
        }
    }
}

/** Shown when adding a new Matflix TV Xtream Codes playlist cannot reach the server. */
@Composable
internal fun MatflixConnectionFailureDialog(
    onRetry: () -> Unit,
    onChangeServer: () -> Unit,
    onCancel: () -> Unit,
) {
    MenuFrame(
        title = stringResource(R.string.set_b_matflix_connect_title),
        onDismiss = onCancel,
    ) { first ->
        Text(
            stringResource(R.string.set_b_matflix_connect_body),
            fontSize = 14.sp,
            lineHeight = 20.sp,
            color = Color.White,
            modifier = Modifier.padding(bottom = 14.dp).testTag("matflix_connect_failure_body"),
        )
        MenuItem(
            stringResource(R.string.set_b_retry_connection),
            Modifier.focusRequester(first).testTag("retry_connection_button"),
            onClick = onRetry,
        )
        MenuItem(
            stringResource(R.string.set_b_change_server_address),
            Modifier.testTag("change_server_address_button"),
            onClick = onChangeServer,
        )
        MenuItem(
            stringResource(R.string.set_b_cancel),
            Modifier.testTag("cancel_connection_button"),
            onClick = onCancel,
        )
    }
}

/** Explicit confirmation gate before submitting Matflix TV credentials to an alternative HTTPS server. */
@Composable
internal fun ConfirmAlternativeServerDialog(
    serverUrl: String,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    MenuFrame(
        title = stringResource(R.string.set_b_alt_server_confirm_title),
        onDismiss = onCancel,
    ) { first ->
        Text(
            stringResource(R.string.set_b_alt_server_confirm_body, serverUrl),
            fontSize = 14.sp,
            lineHeight = 20.sp,
            color = Color.White,
            modifier = Modifier.padding(bottom = 14.dp).testTag("confirm_alt_server_body"),
        )
        MenuItem(
            stringResource(R.string.set_b_alt_server_confirm_action),
            Modifier.focusRequester(first).testTag("confirm_alt_server_button"),
            onClick = onConfirm,
        )
        MenuItem(
            stringResource(R.string.set_b_cancel),
            Modifier.testTag("cancel_alt_server_button"),
            onClick = onCancel,
        )
    }
}

/** What to load from the new playlist: Live TV, Movies, Series. The last one on stays on. */
@Composable
private fun ContentRow(off: String, save: FocusRequester, onChange: (String) -> Unit) = Row(verticalAlignment = Alignment.CenterVertically) {
    Text(stringResource(R.string.set_b_content_load), color = LocalTheme.current.colors.muted, fontSize = 14.sp, modifier = Modifier.width(170.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        listOf(Kind.LIVE to R.string.set_a_kind_live, Kind.MOVIE to R.string.set_a_kind_movies, Kind.SERIES to R.string.set_a_kind_series).forEach { (k, label) ->
            val on = k.name !in off.split(',')
            com.matflixtv.app.ui.FocusBox({ onChange(toggleKind(off, k)) }, Modifier.focusProperties { down = save }.semantics { selected = on }) { f ->
                Text((if (on) "✓ " else "") + stringResource(label), fontSize = 14.sp, color = if (f) Color.Black else if (on) Color.White else LocalTheme.current.colors.muted,
                    modifier = Modifier.background(if (f) Color.White else if (on) Color(0x33FFFFFF) else Color(0x14FFFFFF), RoundedCornerShape(16.dp)).padding(horizontal = 14.dp, vertical = 8.dp))
            }
        }
    }
}

/** [off] (as [ProviderEntity.contentOff]) with [k] switched; unchanged when that would leave nothing to load. */
internal fun toggleKind(off: String, k: Kind): String {
    val set = off.split(',').filter { it.isNotEmpty() }.toSet()
    val next = if (k.name in set) set - k.name else set + k.name
    return if (next.size == Kind.entries.size) off else next.joinToString(",")
}

/** A [Field] with its label on the left, so the form fits one screen. */
@Composable
private fun FormField(label: String, value: String, keyboard: KeyboardType = KeyboardType.Text, secret: Boolean = false, modifier: Modifier = Modifier, onChange: (String) -> Unit) {
    // A secret gets Show / Hide on its right (Right from the field), so what's typed can be checked.
    var shown by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = LocalTheme.current.colors.muted, fontSize = 14.sp, modifier = Modifier.width(170.dp))
        Column(Modifier.weight(1f)) { Field("", value, keyboard, secret && !shown, modifier, openOnOk = true, onChange = onChange) }
        if (secret) com.matflixtv.app.ui.FocusBox(
            onClick = { shown = !shown },
            modifier = Modifier.padding(start = 10.dp).testTag("password_visibility_toggle"),
        ) { f ->
            Text(stringResource(if (shown) R.string.set_b_hide else R.string.set_b_show), fontSize = 14.sp, color = if (f) Color.Black else Color.White,
                modifier = Modifier.width(90.dp)
                    .background(if (f) Color.White else Color(0x14FFFFFF), RoundedCornerShape(12.dp)).padding(vertical = 12.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
    }
}

/** A wide button as the other screens' pills. */
@Composable
internal fun FormButton(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) = com.matflixtv.app.ui.FocusBox(onClick, modifier) { f ->
    Text(label, fontSize = 16.sp, color = if (f) Color.Black else Color.White, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        modifier = Modifier.fillMaxWidth().background(if (f) Color.White else Color(0x29FFFFFF), RoundedCornerShape(16.dp)).padding(vertical = 11.dp))
}

@Composable
fun Field(
    label: String, value: String, keyboard: KeyboardType = KeyboardType.Text, secret: Boolean = false,
    modifier: Modifier = Modifier, openOnOk: Boolean = false, onChange: (String) -> Unit,
) {
    // openOnOk: read-only until OK, so D-pad can pass through a form without a keyboard on every field.
    var editing by remember { mutableStateOf(!openOnOk) }
    val keyboardCtl = LocalSoftwareKeyboardController.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val focus = LocalFocusManager.current
    OpenOnTap(interaction) { if (!editing) { editing = true; keyboardCtl?.show() } }
    Column {
        if (label.isNotEmpty()) Text(label, color = Color.LightGray)
        BasicTextField(
            value = value, onValueChange = onChange, singleLine = !label.startsWith("EPG"), readOnly = !editing,
            interactionSource = interaction,
            keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = ImeAction.Next),
            keyboardActions = KeyboardActions(onNext = { focus.moveFocus(FocusDirection.Down) }),
            visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
            textStyle = androidx.tv.material3.LocalTextStyle.current.merge(TextStyle(color = Color.White, fontSize = 20.sp)),
            cursorBrush = SolidColor(Color.White),
            // A text field keeps Up/Down as cursor moves, which traps a D-pad: use them to leave the field.
            modifier = modifier.onPreviewKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (e.key) {
                    Key.DirectionDown -> { focus.moveFocus(FocusDirection.Down); true }
                    Key.DirectionUp -> { focus.moveFocus(FocusDirection.Up); true }
                    // Not typing: Right reaches what's beside the field (a password's Show), not the cursor.
                    Key.DirectionRight -> if (editing) false else focus.moveFocus(FocusDirection.Right)
                    Key.DirectionCenter, Key.Enter -> if (editing) false else { editing = true; keyboardCtl?.show(); true }
                    else -> false
                }
            }.onFocusChanged { if (openOnOk && !it.isFocused) editing = false }.fillMaxWidth()
                .background(Color(0x14FFFFFF), RoundedCornerShape(12.dp))
                .border(2.dp, if (focused) Color.White else Color.Transparent, RoundedCornerShape(12.dp))
                .padding(12.dp),
        )
    }
}

private fun typeName(t: ProviderType) = if (t == ProviderType.M3U) t.name else t.name.lowercase().replaceFirstChar { it.uppercase() }

/** First run's pages. */
internal enum class SetupPage { WELCOME, FORM, RESTORE, FOLLOWER }

/**
 * Active onboarding stage for [ProviderFormScreen].
 * First-time onboarding defaults automatically to Celestial Glass and flows directly from
 * playlist loading / countries -> favourites -> Stremio -> summary without a theme picker step.
 */
internal enum class OnboardingStage {
    LOADING,
    COUNTRIES,
    FAVOURITES,
    STREMIO,
    DONE,
    WELCOME,
    RESTORE,
    FOLLOWER,
    FORM,
}

internal fun resolveOnboardingStage(
    firstRun: Boolean,
    page: SetupPage,
    state: FormState,
): OnboardingStage = when {
    state.busy -> OnboardingStage.LOADING
    state.countries != null -> OnboardingStage.COUNTRIES
    state.popular != null -> OnboardingStage.FAVOURITES
    state.stremioOffer -> OnboardingStage.STREMIO
    state.result != null -> OnboardingStage.DONE
    firstRun && page == SetupPage.WELCOME -> OnboardingStage.WELCOME
    firstRun && page == SetupPage.RESTORE -> OnboardingStage.RESTORE
    firstRun && page == SetupPage.FOLLOWER -> OnboardingStage.FOLLOWER
    else -> OnboardingStage.FORM
}

/** Default provider type selected automatically when signing in to Matflix TV. */
internal val DEFAULT_ADD_PROVIDER_TYPE = ProviderType.XTREAM

/** Explicit boolean form parameter key submitted by the phone-assisted QR login form for automatic Stremio linking. */
internal const val PHONE_AUTO_LINK_STREMIO_KEY = "autoLinkStremio"

/**
 * Strictly parses the explicit Stremio auto-link consent flag submitted by the phone-assisted QR login form.
 * Only an explicit `"1"` or `"true"` grants consent; `"0"`, `"false"`, missing, blank, or unsupported values
 * always evaluate to `false` so consent is never inferred from a missing parameter.
 */
internal fun parseExplicitPhoneConsent(raw: String?): Boolean =
    when (raw?.trim()?.lowercase(java.util.Locale.ROOT)) {
        "1", "true" -> true
        else -> false
    }

/** Resolves effective automatic Stremio linking consent for a phone-assisted QR submission during onboarding. */
internal fun resolvePhoneOnboardingConsent(firstRun: Boolean, submittedForm: Map<String, String>): Boolean =
    firstRun && parseExplicitPhoneConsent(submittedForm[PHONE_AUTO_LINK_STREMIO_KEY])
