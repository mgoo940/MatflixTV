package com.matflixtv.app.ui.settings

import com.matflixtv.app.data.source.categories
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.room.withTransaction
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.focusGroup
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.verticalScroll
import com.matflixtv.app.ui.OnboardingSecondaryActionButton
import com.matflixtv.app.ui.PrimaryContinueButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import com.matflixtv.app.AppContainer
import com.matflixtv.app.R
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.source.JellyfinException
import com.matflixtv.app.data.source.JfAuth
import com.matflixtv.app.data.source.PlexException
import com.matflixtv.app.data.source.PlexServer
import com.matflixtv.app.data.source.jellyfinBase
import com.matflixtv.app.data.source.plexSkipByDefault
import com.matflixtv.app.data.source.uiText

/** Where Settings › Media servers › Add Plex / Jellyfin server is up to. */
sealed interface ServerStep {
    data class Code(val code: String, @StringRes val expl: Int, val qr: String? = null) : ServerStep
    data class Working(@StringRes val text: Int) : ServerStep
    data class Servers(val list: List<PlexServer>) : ServerStep // Plex
    data object Address : ServerStep // Jellyfin
    /** Stremio add-ons entered so far. */
    data class Addons(val names: List<String>, val error: String? = null) : ServerStep
    data class SignIn(val name: String, val user: String = "", val password: String = "", val error: String? = null) : ServerStep // Jellyfin
    /** [provider] is the playlist to add, its skipLibraries filled in from [skip] by add(). */
    data class Libraries(val name: String, val libs: List<Triple<String, String, Kind>>, val skip: Set<String>, val provider: ProviderEntity) : ServerStep
    data class ConfirmReconnect(val identity: String) : ServerStep
    data class ConfirmAccountReplace(val previousIdentity: String, val newIdentity: String) : ServerStep
    /** Automatic Matflix TV Stremio onboarding authentication in progress. */
    data object AutoConnecting : ServerStep
    /** Retrieving and importing all available Stremio movie and TV series catalogues. */
    data object SettingUpStremio : ServerStep
    /** Streamlined confirmation shown after Stremio linking and catalogue import finish. */
    data class AutoConnected(val partialNotice: String? = null, val isMatflixPremium: Boolean = false) : ServerStep
    data class Adding(val progress: String) : ServerStep
    data class Done(val text: String, @StringRes val titleRes: Int = R.string.set_b_plex_added) : ServerStep
    data class Failed(val text: String) : ServerStep
}

/** Sign in → libraries → a media-server playlist (Movies + Series only), synced but not made the one in use. */
abstract class ServerAddFlow(protected val c: AppContainer, private val scope: CoroutineScope, private val tag: String) {
    val step = MutableStateFlow<ServerStep?>(null)
    private var job: Job? = null

    abstract fun start()

    protected fun launchStep(block: suspend () -> Unit) {
        job?.cancel()
        job = scope.launch {
            try { block() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                android.util.Log.w(tag, "Add $tag server failed", e)
                step.value = ServerStep.Failed(e.uiText(c.appContext) ?: e.toString())
            }
        }
    }

    protected fun libraries(name: String, libs: List<Triple<String, String, Kind>>, type: ProviderType, url: String, user: String, token: String) {
        step.value = ServerStep.Libraries(name, libs, libs.filter { plexSkipByDefault(it.second) }.map { it.first }.toSet(),
            ProviderEntity(name = name, type = type, url = url, username = user, password = token, userAgent = null, streamFormat = StreamFormat.TS,
                epgOverrideUrls = emptyList(), lastSync = null, contentOff = Kind.LIVE.name))
    }

    fun toggle(key: String) {
        val l = step.value as? ServerStep.Libraries ?: return
        step.value = l.copy(skip = if (key in l.skip) l.skip - key else l.skip + key)
    }

    protected open suspend fun onProviderAdded(id: Long, provider: ProviderEntity) {}

    fun add() {
        val l = step.value as? ServerStep.Libraries ?: return
        if (!step.compareAndSet(l, ServerStep.Adding(""))) return
        launchStep {
            val alreadySaved = l.provider.id != 0L
            val savedProvider = l.provider.copy(skipLibraries = l.skip.joinToString(","))
            val id = if (alreadySaved) {
                c.providerRepository.update(savedProvider)
                l.provider.id
            } else {
                c.providerRepository.add(savedProvider)
            }
            try {
                onProviderAdded(id, savedProvider)
                val r = c.providerRepository.syncNow(id) { step.value = ServerStep.Adding(it) }
                step.value = ServerStep.Done(r.summary())
            } catch (e: Exception) {
                if (!alreadySaved) c.providerRepository.remove(id) // no half-added server
                throw e
            }
        }
    }

    open fun cancel() { job?.cancel(); step.value = null }
}

/** Link code (plex.tv/link) → server → libraries. */
class PlexAddFlow(c: AppContainer, scope: CoroutineScope) : ServerAddFlow(c, scope, "Plex") {
    override fun start() = launchStep {
        val auth = c.plexAuth
        var token: String? = null
        while (token == null) { // a new code when one expires (15 min)
            val pin = auth.createPin()
            step.value = ServerStep.Code(pin.code, R.string.set_b_plex_code_expl, "https://plex.tv/link")
            token = try {
                var t: String? = null
                while (t == null) { delay(2_000); t = auth.pollPin(pin.id) }
                t
            } catch (e: PlexException) { if (e.code == 404) null else throw e }
        }
        step.value = ServerStep.Working(R.string.set_b_plex_working)
        val all = auth.servers(token)
        // Servers already added aren't offered again (the playlist's username is the server's client id).
        val added = c.db.providerDao().all().filter { it.type == ProviderType.PLEX }.mapTo(HashSet()) { it.username }
        val servers = all.filter { it.clientId !in added }
        step.value = when {
            all.isEmpty() -> ServerStep.Failed(c.appContext.getString(R.string.set_b_plex_no_servers))
            servers.isEmpty() -> ServerStep.Failed(c.appContext.getString(R.string.set_b_plex_all_added))
            else -> ServerStep.Servers(servers)
        }
    }

    fun pick(s: PlexServer) = launchStep {
        step.value = ServerStep.Working(R.string.set_b_plex_working)
        val uri = c.plexAuth.reachable(s) ?: return@launchStep run { step.value = ServerStep.Failed(c.appContext.getString(R.string.set_b_plex_unreachable, s.name)) }
        libraries(s.name, c.plexAuth.libraries(uri, s.token), ProviderType.PLEX, uri, s.clientId, s.token)
    }
}

/** A flow with a code step and a typed sign-in as the other way in (Jellyfin, Stremio). */
interface PasswordSignIn {
    @get:StringRes val usePasswordRes: Int
    @get:StringRes val userRes: Int
    @get:StringRes val signInExplRes: Int
    fun usePassword()
    fun setUser(u: String)
    fun setPassword(p: String)
    fun signIn()
}

/** A flow that starts with a typed address (Jellyfin, Emby, a network share). */
interface AddressFirst {
    @get:StringRes val addressRes: Int
    @get:StringRes val addressExplRes: Int
    /** What the address box starts with. */
    val addressStart: String
    fun connect(typed: String)
}

/** Address → Quick Connect code (or username + password when it's off) → libraries. [emby]: Emby's variant, password only (#25). */
class JellyfinAddFlow(c: AppContainer, scope: CoroutineScope, private val emby: Boolean = false) : ServerAddFlow(c, scope, if (emby) "Emby" else "Jellyfin"), PasswordSignIn, AddressFirst {
    override val usePasswordRes = R.string.set_b_jf_use_password
    override val userRes = R.string.set_b_username
    override val signInExplRes = if (emby) R.string.set_b_emby_sign_in_expl else R.string.set_b_jf_sign_in_expl
    override val addressRes = if (emby) R.string.set_b_emby_address else R.string.set_b_jf_address
    override val addressExplRes = if (emby) R.string.set_b_emby_address_expl else R.string.set_b_jf_address_expl
    override val addressStart = "http://"
    private var base = ""
    private var name = ""
    private val auth get() = if (emby) c.embyAuth else c.jellyfinAuth

    override fun start() { step.value = ServerStep.Address }

    override fun connect(typed: String) = launchStep {
        step.value = ServerStep.Working(R.string.set_b_jf_connecting)
        val typedBase = if (emby) com.matflixtv.app.data.source.embyBase(typed) else jellyfinBase(typed)
        val (b, n) = try { auth.resolve(typedBase) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            android.util.Log.w("Jellyfin", "No ${if (emby) "Emby" else "Jellyfin"} at $typedBase", e)
            step.value = ServerStep.Failed(c.appContext.getString(R.string.set_b_plex_unreachable, typedBase)); return@launchStep
        }
        base = b; name = n
        if (!auth.quickConnectEnabled(base)) { step.value = ServerStep.SignIn(name); return@launchStep }
        var a: JfAuth? = null
        while (a == null) { // a new code when one expires
            val qc = auth.initiate(base)
            step.value = ServerStep.Code(qc.code, R.string.set_b_jf_code_expl)
            a = try {
                while (!auth.approved(base, qc.secret)) delay(2_000)
                auth.withQuickConnect(base, qc.secret)
            } catch (e: JellyfinException) { if (e.code == 404) null else throw e }
        }
        signedIn(a)
    }

    override fun usePassword() = launchStep { step.value = ServerStep.SignIn(name) } // also stops the Quick Connect polling
    override fun setUser(u: String) { (step.value as? ServerStep.SignIn)?.let { step.value = it.copy(user = u, error = null) } }
    override fun setPassword(p: String) { (step.value as? ServerStep.SignIn)?.let { step.value = it.copy(password = p, error = null) } }

    override fun signIn() {
        val s = step.value as? ServerStep.SignIn ?: return
        launchStep {
            step.value = ServerStep.Working(R.string.set_b_jf_connecting)
            val a = try { auth.withPassword(base, s.user, s.password) } catch (e: JellyfinException) {
                if (e.code != 401) throw e
                step.value = s.copy(error = c.appContext.getString(R.string.set_b_jf_wrong_login)); return@launchStep // try again, address kept
            }
            signedIn(a)
        }
    }

    private suspend fun signedIn(a: JfAuth) {
        step.value = ServerStep.Working(R.string.set_b_jf_connecting)
        libraries(name, auth.libraries(base, a), if (emby) ProviderType.EMBY else ProviderType.JELLYFIN, base, a.user.id, a.token)
    }
}

/** Network share (#27): address → username + password (empty = guest) → its top folders as libraries. */
class SmbAddFlow(c: AppContainer, scope: CoroutineScope) : ServerAddFlow(c, scope, "SMB"), PasswordSignIn, AddressFirst {
    override val usePasswordRes = R.string.set_b_jf_use_password
    override val userRes = R.string.set_b_username
    override val signInExplRes = R.string.set_b_smb_sign_in_expl
    override val addressRes = R.string.set_b_smb_address
    override val addressExplRes = R.string.set_b_smb_address_expl
    override val addressStart = ""
    private var at: Triple<String, String, String>? = null

    override fun start() { step.value = ServerStep.Address }

    override fun connect(typed: String) {
        val a = com.matflixtv.app.data.source.parseShareAddress(typed)
            ?: run { step.value = ServerStep.Failed(c.appContext.getString(R.string.set_b_smb_bad_address)); return }
        at = a
        step.value = ServerStep.SignIn("\\\\${a.first}\\${a.second}")
    }

    override fun usePassword() = Unit // there is no code step
    override fun setUser(u: String) { (step.value as? ServerStep.SignIn)?.let { step.value = it.copy(user = u, error = null) } }
    override fun setPassword(p: String) { (step.value as? ServerStep.SignIn)?.let { step.value = it.copy(password = p, error = null) } }

    override fun signIn() {
        val s = step.value as? ServerStep.SignIn ?: return
        val (server, share, folder) = at ?: return
        launchStep {
            step.value = ServerStep.Working(R.string.set_b_jf_connecting)
            val login = com.matflixtv.app.recording.SmbSettings(server, share, folder, s.user.trim(), s.password)
            val files = try { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.matflixtv.app.data.source.walkShare(login) } }
                catch (e: com.hierynomus.mssmb2.SMBApiException) {
                    if (e.status != com.hierynomus.mserref.NtStatus.STATUS_LOGON_FAILURE && e.status != com.hierynomus.mserref.NtStatus.STATUS_ACCESS_DENIED) throw e
                    step.value = s.copy(error = c.appContext.getString(R.string.set_b_jf_wrong_login)); return@launchStep // try again, address kept
                }
            val libs = com.matflixtv.app.data.source.classifyShare(files).categories(share)
            if (libs.isEmpty()) { step.value = ServerStep.Failed(c.appContext.getString(R.string.set_b_smb_empty)); return@launchStep }
            libraries(share, libs, ProviderType.SMB, "smb://$server/$share/$folder".trimEnd('/'), s.user.trim(), s.password)
        }
    }
}

/** Link code (link.stremio.com, or its QR) or email + password → the account's add-on catalogs. */
class StremioAddFlow(
    c: AppContainer,
    scope: CoroutineScope,
    private val authOverride: com.matflixtv.app.data.source.StremioAuth? = null,
    private val syncOverride: (suspend (Long) -> com.matflixtv.app.data.repo.SyncResult)? = null,
) : ServerAddFlow(c, scope, "Stremio"), PasswordSignIn, AddressFirst {
    override val usePasswordRes = R.string.set_b_stremio_use_password
    override val userRes = R.string.set_b_email
    override val signInExplRes = R.string.set_b_stremio_sign_in_expl
    private val auth get() = authOverride ?: c.stremioAuth
    override val addressRes = R.string.set_b_stremio_addon
    override val addressExplRes = R.string.set_b_stremio_addon_expl
    override val addressStart = "https://"
    private val addons = LinkedHashMap<String, com.matflixtv.app.data.source.StremioAddon>()

    private data class PendingLegacyReconnect(
        val providerId: Long,
        val key: String,
        val identity: String,
        val addons: List<com.matflixtv.app.data.source.StremioAddon>,
        val authMethod: com.matflixtv.app.data.source.StremioAuthMethod,
    )

    private data class PendingAccountReplace(
        val providerId: Long,
        val key: String,
        val previousIdentity: String,
        val newIdentity: String,
        val addons: List<com.matflixtv.app.data.source.StremioAddon>,
        val authMethod: com.matflixtv.app.data.source.StremioAuthMethod,
    )

    private var reconnectProviderId: Long? = null
    private var pendingLegacyReconnect: PendingLegacyReconnect? = null
    private var pendingAccountReplace: PendingAccountReplace? = null
    private var pendingAutoAssociation: com.matflixtv.app.data.source.StremioAutoAssociation? = null
    private var lastAuthMethod: com.matflixtv.app.data.source.StremioAuthMethod = com.matflixtv.app.data.source.StremioAuthMethod.QR_CODE
    private var pendingVerifiedAddons: List<com.matflixtv.app.data.source.StremioAddon> = emptyList()

    /** True only after an automatic onboarding Stremio sign-in attempt failed or timed out. */
    val autoLinkFailed = MutableStateFlow(false)

    /** #42 Add-ons by address, no account. */
    fun startAddons() {
        reconnectProviderId = null
        pendingLegacyReconnect = null
        pendingAccountReplace = null
        pendingAutoAssociation = null
        autoLinkFailed.value = false
        lastAuthMethod = com.matflixtv.app.data.source.StremioAuthMethod.DIRECT_ADDONS
        addons.clear()
        step.value = ServerStep.Address
    }

    /** Reconnects an existing Stremio account in place, preserving its catalogues, favourites, history, and progress. */
    fun startReconnect(providerId: Long) {
        reconnectProviderId = providerId
        pendingLegacyReconnect = null
        pendingAccountReplace = null
        pendingAutoAssociation = null
        autoLinkFailed.value = false
        start()
    }

    /**
     * Automatically authenticates and links the Matflix TV user's associated Stremio account during
     * onboarding using the Xtream playlist username + [com.matflixtv.app.data.source.MatflixConfig.STREMIO_EMAIL_DOMAIN]
     * and the securely stored Xtream password.
     *
     * Never throws or blocks onboarding: on any error, timeout, missing account, or identity mismatch,
     * sets [autoLinkFailed] to `true` and returns cleanly to the optional manual linking screen (`step == null`).
     */
    fun startAutoLink(
        playlistProviderId: Long,
        timeoutMs: Long = AUTO_LINK_TIMEOUT_MS,
    ) {
        reconnectProviderId = null
        pendingLegacyReconnect = null
        pendingAccountReplace = null
        pendingAutoAssociation = null
        pendingVerifiedAddons = emptyList()
        autoLinkFailed.value = false
        launchStep {
            step.value = ServerStep.AutoConnecting
            try {
                val playlist = c.db.providerDao().get(playlistProviderId)
                    ?.takeIf { it.type == ProviderType.XTREAM }
                val stremioEmail = com.matflixtv.app.data.source.MatflixConfig.buildStremioEmail(playlist?.username)
                val password = playlist?.password?.takeIf { it.isNotEmpty() }
                val credDigest = com.matflixtv.app.data.source.StremioSessionManager.playlistCredentialDigest(
                    serverUrl = playlist?.url,
                    username = playlist?.username,
                    password = password,
                )
                if (playlist == null || stremioEmail == null || password == null || credDigest == null) {
                    autoLinkFailed.value = true
                    step.value = null
                    return@launchStep
                }

                val (key, verifiedIdentity, verifiedAddons, addonsFetchFailed) = kotlinx.coroutines.withTimeout(timeoutMs) {
                    // Exchange credentials in memory without logging or copying the password.
                    val authKey = auth.withPassword(stremioEmail, password)
                    val resolvedIdentity = auth.userIdentity(authKey)?.trim()?.takeIf { it.isNotEmpty() }
                    if (evaluateStremioReconnectIdentity(stremioEmail, resolvedIdentity) != StremioReconnectIdentityCheck.MATCHED) {
                        throw IllegalStateException("Stremio account identity verification failed")
                    }
                    var fetchFailed = false
                    val addonsList = try {
                        auth.addons(authKey)
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (addonErr: Throwable) {
                        if (com.matflixtv.app.data.source.isStremioSessionExpiredError(addonErr)) throw addonErr
                        fetchFailed = true
                        android.util.Log.w("Stremio", "Add-on collection unavailable during auto-link (${addonErr.javaClass.simpleName}); preserving linked account")
                        emptyList()
                    }
                    AutoAuthPayload(authKey, resolvedIdentity!!, addonsList, fetchFailed)
                }

                val autoAssoc = com.matflixtv.app.data.source.StremioAutoAssociation(
                    playlistProviderId = playlist.id,
                    playlistCredentialDigest = credDigest,
                    verifiedIdentity = verifiedIdentity,
                    autoReconnectEnabled = true,
                )

                val existingAccount = c.db.providerDao().all().firstOrNull {
                    it.type == ProviderType.STREMIO &&
                        it.url != STREMIO_ADDONS_URL &&
                        com.matflixtv.app.data.source.addonUrls(it.password.orEmpty()) == null
                }
                if (existingAccount != null &&
                    evaluateStremioReconnectIdentity(existingAccount.username, verifiedIdentity) != StremioReconnectIdentityCheck.MATCHED
                ) {
                    // Never silently overwrite or duplicate a different existing Stremio account.
                    autoLinkFailed.value = true
                    step.value = null
                    return@launchStep
                }

                commitAndSyncStremioAccount(
                    existingAccount = existingAccount,
                    key = key,
                    verifiedIdentity = verifiedIdentity,
                    verifiedAddons = verifiedAddons,
                    method = com.matflixtv.app.data.source.StremioAuthMethod.MATFLIX_AUTO,
                    autoAssociation = autoAssoc,
                    addonsFetchFailed = addonsFetchFailed,
                )
            } catch (ce: kotlinx.coroutines.CancellationException) {
                if (ce is kotlinx.coroutines.TimeoutCancellationException) {
                    android.util.Log.w("Stremio", "Automatic Stremio onboarding link timed out")
                    autoLinkFailed.value = true
                    step.value = null
                } else {
                    throw ce
                }
            } catch (e: Throwable) {
                // Never log credentials, generated emails, or tokens.
                android.util.Log.w("Stremio", "Automatic Stremio onboarding link failed (${e.javaClass.simpleName})")
                autoLinkFailed.value = true
                step.value = null
            }
        }
    }

    private data class AutoAuthPayload(
        val authKey: String,
        val verifiedIdentity: String,
        val addons: List<com.matflixtv.app.data.source.StremioAddon>,
        val addonsFetchFailed: Boolean,
    )

    /**
     * Persists a newly linked (or matching existing) Stremio account with all supported catalogues enabled
     * (`skipLibraries = ""` for new accounts; existing preferences preserved for already linked accounts),
     * runs a single bounded catalogue sync while showing [ServerStep.SettingUpStremio], and finishes on
     * [ServerStep.AutoConnected] without requiring manual catalogue selection.
     */
    private suspend fun commitAndSyncStremioAccount(
        existingAccount: ProviderEntity?,
        key: String,
        verifiedIdentity: String,
        verifiedAddons: List<com.matflixtv.app.data.source.StremioAddon>,
        method: com.matflixtv.app.data.source.StremioAuthMethod,
        autoAssociation: com.matflixtv.app.data.source.StremioAutoAssociation?,
        addonsFetchFailed: Boolean = false,
    ) {
        val providerId: Long = if (existingAccount != null) {
            // Preserve existing catalogue preferences (skipLibraries) when updating an already linked account.
            val updated = existingAccount.copy(username = verifiedIdentity, password = key)
            c.providerRepository.update(updated)
            c.stremioSession.recordAccountLinked(
                providerId = existingAccount.id,
                email = verifiedIdentity,
                authMethod = method,
                authKey = key,
                addons = if (addonsFetchFailed) null else verifiedAddons,
                autoAssociation = autoAssociation,
                preserveExistingAutoAssociation = autoAssociation == null,
            )
            c.clearStremioCaches()
            existingAccount.id
        } else {
            // Automatically enable all supported movie and TV series catalogues with no default exclusions.
            val toCreate = ProviderEntity(
                name = "Stremio",
                type = ProviderType.STREMIO,
                url = "https://api.strem.io",
                username = verifiedIdentity,
                password = key,
                userAgent = null,
                streamFormat = StreamFormat.TS,
                epgOverrideUrls = emptyList(),
                lastSync = null,
                contentOff = Kind.LIVE.name,
                skipLibraries = "",
            )
            val id = c.providerRepository.add(toCreate)
            c.stremioSession.recordAccountLinked(
                providerId = id,
                email = verifiedIdentity,
                authMethod = method,
                authKey = key,
                addons = if (addonsFetchFailed) null else verifiedAddons,
                autoAssociation = autoAssociation,
            )
            c.clearStremioCaches()
            id
        }

        pendingVerifiedAddons = emptyList()
        pendingAutoAssociation = null
        lastAuthMethod = method
        step.value = ServerStep.SettingUpStremio

        val syncOutcome = runCatching { syncStremioProvider(providerId) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

        val partialFailure = addonsFetchFailed ||
            syncOutcome.isFailure ||
            (syncOutcome.getOrNull()?.skipped ?: 0) > 0
        if (syncOutcome.isFailure) {
            android.util.Log.w(
                "Stremio",
                "Stremio linked for provider=$providerId, but initial catalogue import partially failed (${syncOutcome.exceptionOrNull()?.javaClass?.simpleName})",
            )
        }
        val notice = if (partialFailure) {
            c.appContext.getString(R.string.pl_stremio_partial_catalogs_notice)
        } else {
            null
        }
        val existingMeta = existingAccount?.let { c.stremioSession.metaByProvider.value[it.id] }
        val isPremium = isMatflixPremiumStremioAccount(
            method = method,
            autoAssociation = autoAssociation,
            verifiedIdentity = verifiedIdentity,
            addons = verifiedAddons,
            existingMeta = existingMeta,
        )
        step.value = ServerStep.AutoConnected(partialNotice = notice, isMatflixPremium = isPremium)
    }

    private suspend fun syncStremioProvider(providerId: Long): com.matflixtv.app.data.repo.SyncResult {
        syncOverride?.let { return it(providerId) }
        val customAuth = authOverride ?: return c.providerRepository.syncNow(providerId)
        val provider = c.db.providerDao().get(providerId)
            ?: throw NoSuchElementException("No provider $providerId")
        val source = com.matflixtv.app.data.source.StremioSource(
            authKey = provider.password.orEmpty(),
            skip = provider.skipLibraries.split(',').filter { it.isNotEmpty() }.toSet(),
            auth = customAuth,
            http = c.http,
            json = c.json,
            providerId = provider.id,
            providerName = provider.name,
            sessionManager = c.stremioSession,
            allowAddonFallback = { c.settings.settings.first().allowStremioAddonFallback },
            resolveAuthKey = { c.db.providerDao().get(provider.id)?.password },
        )
        return c.catalogueSync.sync(
            providerId = providerId,
            source = source,
            loads = { k -> c.db.providerDao().get(providerId)?.loads(k) ?: false },
        ).also {
            c.db.providerDao().setLastSync(providerId, System.currentTimeMillis())
            c.stremioSession.recordCatalogRefresh(providerId)
        }
    }

    /** Advances directly from the Stremio connected confirmation screen to completion (never opening catalogue checkboxes). */
    fun proceedFromAutoConnected() {
        val current = step.value as? ServerStep.AutoConnected ?: return
        step.value = ServerStep.Done(
            text = current.partialNotice ?: c.appContext.getString(R.string.pl_stremio_auto_connected_body_1),
            titleRes = R.string.pl_stremio_auto_connected_title,
        )
    }

    override fun cancel() {
        reconnectProviderId = null
        pendingLegacyReconnect = null
        pendingAccountReplace = null
        pendingAutoAssociation = null
        pendingVerifiedAddons = emptyList()
        super.cancel()
    }

    override fun connect(typed: String) = launchStep {
        val names = addons.values.map { it.name }
        step.value = ServerStep.Working(R.string.set_b_jf_connecting)
        val url = com.matflixtv.app.data.source.addonManifest(typed)
        // Never the typed address in a message or the log: it can hold keys.
        val got = url?.let { try { auth.addon(it) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { null } }
        if (got != null) addons[url] = got
        step.value = ServerStep.Addons(addons.values.map { it.name }.ifEmpty { names }, if (got == null) c.appContext.getString(R.string.set_b_stremio_addon_bad) else null)
    }

    fun addonsDone() = launchStep {
        step.value = ServerStep.Working(R.string.set_b_jf_connecting)
        if (addons.values.all { it.catalogs.isEmpty() }) { val u = com.matflixtv.app.data.source.CINEMETA; addons[u] = auth.addon(u) }
        pendingVerifiedAddons = addons.values.toList()
        lastAuthMethod = com.matflixtv.app.data.source.StremioAuthMethod.DIRECT_ADDONS
        libraries("Stremio add-ons", auth.catalogs(pendingVerifiedAddons), ProviderType.STREMIO, STREMIO_ADDONS_URL, "", com.matflixtv.app.data.source.STREMIO_ADDONS + addons.keys.joinToString("\n"))
    }

    override fun start() = launchStep {
        pendingAutoAssociation = null
        autoLinkFailed.value = false
        lastAuthMethod = com.matflixtv.app.data.source.StremioAuthMethod.QR_CODE
        var key: String? = null
        while (key == null) { // a new code every 10 minutes
            step.value = ServerStep.Working(R.string.set_b_jf_connecting)
            val l = auth.createLink()
            step.value = ServerStep.Code(l.code, R.string.set_b_stremio_code_expl, l.url.takeIf { it.isNotBlank() })
            repeat(300) { if (key == null) { delay(2_000); key = auth.readLink(l.code) } }
        }
        signedIn(key!!, emailHint = null, method = com.matflixtv.app.data.source.StremioAuthMethod.QR_CODE)
    }

    override fun usePassword() = launchStep {
        pendingAutoAssociation = null
        autoLinkFailed.value = false
        lastAuthMethod = com.matflixtv.app.data.source.StremioAuthMethod.EMAIL_PASSWORD
        step.value = ServerStep.SignIn("Stremio")
    }
    override fun setUser(u: String) { (step.value as? ServerStep.SignIn)?.let { step.value = it.copy(user = u, error = null) } }
    override fun setPassword(p: String) { (step.value as? ServerStep.SignIn)?.let { step.value = it.copy(password = p, error = null) } }

    override fun signIn() {
        val s = step.value as? ServerStep.SignIn ?: return
        val email = s.user.trim()
        if (email.isEmpty() || s.password.isEmpty()) {
            step.value = s.copy(error = c.appContext.getString(R.string.set_b_stremio_sign_in_empty))
            return
        }
        launchStep {
            pendingAutoAssociation = null
            lastAuthMethod = com.matflixtv.app.data.source.StremioAuthMethod.EMAIL_PASSWORD
            step.value = ServerStep.Working(R.string.set_b_jf_connecting)
            // Never persist or log the Stremio password — only exchange it for an authKey in memory.
            val key = try { auth.withPassword(email, s.password) } catch (e: com.matflixtv.app.data.source.StremioException) {
                step.value = s.copy(error = e.uiText(c.appContext) ?: e.text); return@launchStep // try again, email kept
            }
            signedIn(
                key = key,
                emailHint = email.lowercase(java.util.Locale.ROOT),
                method = com.matflixtv.app.data.source.StremioAuthMethod.EMAIL_PASSWORD,
            )
        }
    }

    override suspend fun onProviderAdded(id: Long, provider: ProviderEntity) {
        if (provider.type != ProviderType.STREMIO) return
        val key = provider.password.orEmpty()
        if (com.matflixtv.app.data.source.addonUrls(key) != null) {
            c.stremioSession.recordDirectAddons(id, pendingVerifiedAddons, isExplicitLink = true)
        } else {
            c.stremioSession.recordAccountLinked(
                providerId = id,
                email = provider.username,
                authMethod = lastAuthMethod,
                authKey = key,
                addons = pendingVerifiedAddons,
                autoAssociation = pendingAutoAssociation,
            )
        }
        pendingVerifiedAddons = emptyList()
        pendingAutoAssociation = null
    }

    private suspend fun signedIn(
        key: String,
        emailHint: String?,
        method: com.matflixtv.app.data.source.StremioAuthMethod,
    ) {
        step.value = ServerStep.Working(R.string.set_b_jf_connecting)
        // Verify the newly issued authKey works before touching any stored credentials.
        val verifiedAddons = auth.addons(key)
        val resolvedIdentity = runCatching { auth.userIdentity(key) }.getOrNull() ?: emailHint
        val existingAccount = reconnectProviderId?.let { id ->
            c.db.providerDao().get(id)?.takeIf { it.type == ProviderType.STREMIO }
        } ?: c.db.providerDao().all().firstOrNull {
            it.type == ProviderType.STREMIO &&
                it.url != STREMIO_ADDONS_URL &&
                com.matflixtv.app.data.source.addonUrls(it.password.orEmpty()) == null
        }

        if (existingAccount != null) {
            val previousIdentity = existingAccount.username?.trim()?.takeIf { it.isNotEmpty() }
            when (evaluateStremioReconnectIdentity(previousIdentity, resolvedIdentity)) {
                StremioReconnectIdentityCheck.MATCHED -> {
                    commitReconnect(
                        existing = existingAccount,
                        key = key,
                        confirmedIdentity = previousIdentity ?: resolvedIdentity.orEmpty(),
                        addons = verifiedAddons,
                        method = method,
                    )
                    return
                }
                StremioReconnectIdentityCheck.MISMATCH -> {
                    val prev = previousIdentity!!
                    val next = resolvedIdentity!!.trim()
                    pendingAccountReplace = PendingAccountReplace(
                        providerId = existingAccount.id,
                        key = key,
                        previousIdentity = prev,
                        newIdentity = next,
                        addons = verifiedAddons,
                        authMethod = method,
                    )
                    step.value = ServerStep.ConfirmAccountReplace(previousIdentity = prev, newIdentity = next)
                    return
                }
                StremioReconnectIdentityCheck.UNVERIFIED -> {
                    step.value = ServerStep.Failed(c.appContext.getString(R.string.stremio_reconnect_unverified))
                    return
                }
                StremioReconnectIdentityCheck.CONFIRM_LEGACY -> {
                    val verified = resolvedIdentity!!.trim()
                    pendingLegacyReconnect = PendingLegacyReconnect(
                        providerId = existingAccount.id,
                        key = key,
                        identity = verified,
                        addons = verifiedAddons,
                        authMethod = method,
                    )
                    step.value = ServerStep.ConfirmReconnect(verified)
                    return
                }
            }
        }
        reconnectProviderId = null
        pendingLegacyReconnect = null
        pendingAccountReplace = null
        // Automatically enable all supported movie & series catalogues (even when 0 catalogues exist)
        // and import content immediately without showing a manual catalogue checkbox screen.
        commitAndSyncStremioAccount(
            existingAccount = null,
            key = key,
            verifiedIdentity = resolvedIdentity.orEmpty(),
            verifiedAddons = verifiedAddons,
            method = method,
            autoAssociation = null,
        )
    }

    /** Completes a legacy reconnect only after the user explicitly confirms the Stremio account identity. */
    fun confirmLegacyReconnect() {
        val pending = pendingLegacyReconnect ?: return
        launchStep {
            val existing = c.db.providerDao().get(pending.providerId)
            if (existing == null || existing.type != ProviderType.STREMIO) {
                pendingLegacyReconnect = null
                reconnectProviderId = null
                step.value = ServerStep.Failed(c.appContext.getString(R.string.stremio_reconnect_unverified))
                return@launchStep
            }
            commitReconnect(existing, pending.key, pending.identity, pending.addons, pending.authMethod)
        }
    }

    /**
     * Replaces an existing linked Stremio account in place after explicit user confirmation when a
     * different Stremio account signs in. Removes old account favourites, watch history/progress,
     * catalogue rows, cached add-ons, and connection metadata without creating duplicate providers.
     */
    fun confirmAccountReplace() {
        val pending = pendingAccountReplace ?: return
        launchStep {
            val existing = c.db.providerDao().get(pending.providerId)
            if (existing == null || existing.type != ProviderType.STREMIO) {
                pendingAccountReplace = null
                reconnectProviderId = null
                step.value = ServerStep.Failed(c.appContext.getString(R.string.stremio_reconnect_unverified))
                return@launchStep
            }
            step.value = ServerStep.Adding(c.appContext.getString(R.string.set_b_updating))
            c.db.withTransaction {
                c.db.favouriteDao().deleteForProvider(existing.id)
                c.db.progressDao().deleteForProvider(existing.id)
                c.db.movieDao().deleteForProvider(existing.id)
                c.db.seriesDao().deleteForProvider(existing.id)
                c.db.categoryDao().deleteForProvider(existing.id)
                c.db.providerDao().update(
                    existing.copy(
                        username = pending.newIdentity,
                        password = pending.key,
                        lastSync = null,
                        skipLibraries = "",
                    ),
                )
            }
            reconnectProviderId = null
            pendingLegacyReconnect = null
            pendingAccountReplace = null
            c.stremioSession.clearAccountData(existing.id)
            c.stremioSession.recordAccountLinked(
                providerId = existing.id,
                email = pending.newIdentity,
                authMethod = pending.authMethod,
                authKey = pending.key,
                addons = pending.addons,
            )
            c.clearStremioCaches()
            step.value = ServerStep.SettingUpStremio
            val syncOutcome = runCatching { syncStremioProvider(existing.id) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            val partial = syncOutcome.isFailure || (syncOutcome.getOrNull()?.skipped ?: 0) > 0
            step.value = if (!partial) {
                ServerStep.Done(
                    text = c.appContext.getString(R.string.stremio_replaced),
                    titleRes = R.string.stremio_replaced_title,
                )
            } else {
                android.util.Log.w(
                    "Stremio",
                    "Stremio account replaced for provider=${existing.id}, but catalogue refresh partially failed (${syncOutcome.exceptionOrNull()?.javaClass?.simpleName})",
                )
                ServerStep.Done(
                    text = c.appContext.getString(R.string.stremio_reconnected_sync_failed),
                    titleRes = R.string.stremio_reconnected_partial_title,
                )
            }
        }
    }

    private suspend fun commitReconnect(
        existing: ProviderEntity,
        key: String,
        confirmedIdentity: String,
        addons: List<com.matflixtv.app.data.source.StremioAddon>,
        method: com.matflixtv.app.data.source.StremioAuthMethod,
    ) {
        val updated = existing.copy(
            password = key,
            username = confirmedIdentity,
        )
        c.db.providerDao().update(updated)
        reconnectProviderId = null
        pendingLegacyReconnect = null
        pendingAccountReplace = null
        c.stremioSession.onReconnected(existing.id, newAuthKey = key)
        c.stremioSession.recordAccountLinked(
            providerId = existing.id,
            email = confirmedIdentity,
            authMethod = method,
            authKey = key,
            addons = addons,
            preserveExistingAutoAssociation = true,
        )
        c.clearStremioCaches()
        step.value = ServerStep.SettingUpStremio
        val syncOutcome = runCatching { syncStremioProvider(existing.id) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        val partial = syncOutcome.isFailure || (syncOutcome.getOrNull()?.skipped ?: 0) > 0
        step.value = if (!partial) {
            ServerStep.Done(
                text = c.appContext.getString(R.string.stremio_reconnected),
                titleRes = R.string.stremio_reconnected_title,
            )
        } else {
            android.util.Log.w(
                "Stremio",
                "Stremio reconnected for provider=${existing.id}, but catalogue refresh partially failed (${syncOutcome.exceptionOrNull()?.javaClass?.simpleName})",
            )
            ServerStep.Done(
                text = c.appContext.getString(R.string.stremio_reconnected_sync_failed),
                titleRes = R.string.stremio_reconnected_partial_title,
            )
        }
    }

    companion object {
        const val AUTO_LINK_TIMEOUT_MS = 15_000L
    }
}

internal enum class StremioReconnectIdentityCheck {
    /** Stored identity and newly authenticated identity both exist and match. */
    MATCHED,
    /** Legacy Stremio provider had no stored identity, but the new sign-in returned a verified identity requiring explicit confirmation. */
    CONFIRM_LEGACY,
    /** Stored identity and newly authenticated identity belong to different accounts. */
    MISMATCH,
    /** Newly authenticated identity could not be verified — never silently assume a match. */
    UNVERIFIED,
}

/**
 * Classifies whether reconnecting with [newIdentity] may update [existingIdentity]'s provider record
 * in place without risking associating another Stremio account with existing favourites/history/progress.
 */
internal fun evaluateStremioReconnectIdentity(existingIdentity: String?, newIdentity: String?): StremioReconnectIdentityCheck {
    val next = newIdentity?.trim()?.takeIf { it.isNotEmpty() } ?: return StremioReconnectIdentityCheck.UNVERIFIED
    val prev = existingIdentity?.trim()?.takeIf { it.isNotEmpty() } ?: return StremioReconnectIdentityCheck.CONFIRM_LEGACY
    return if (prev.equals(next, ignoreCase = true)) {
        StremioReconnectIdentityCheck.MATCHED
    } else {
        StremioReconnectIdentityCheck.MISMATCH
    }
}

/** The add-on playlist's address (its add-ons are kept with the sign-ins). shortcut: one such playlist; more add-ons join it. */
const val STREMIO_ADDONS_URL = "stremio:addons"

/** The media server kinds, each a page of Settings › Media servers. */
val SERVER_TYPES = listOf(ProviderType.PLEX, ProviderType.JELLYFIN, ProviderType.EMBY, ProviderType.STREMIO, ProviderType.SMB)
private fun ProviderType.serverName() = when (this) { ProviderType.PLEX -> "Plex"; ProviderType.JELLYFIN -> "Jellyfin"; ProviderType.EMBY -> "Emby"; ProviderType.SMB -> "SMB / NAS"; else -> "Stremio" }
@StringRes private fun ProviderType.addRes() = when (this) { ProviderType.PLEX -> R.string.set_b_plex_add; ProviderType.JELLYFIN -> R.string.set_b_jf_add; ProviderType.EMBY -> R.string.set_b_emby_add; ProviderType.SMB -> R.string.set_b_smb_add; else -> R.string.set_b_stremio_add }
@StringRes private fun ProviderType.addExplRes() = when (this) { ProviderType.PLEX -> R.string.set_b_plex_add_expl; ProviderType.JELLYFIN -> R.string.set_b_jf_add_expl; ProviderType.EMBY -> R.string.set_b_emby_add_expl; ProviderType.SMB -> R.string.set_b_smb_add_expl; else -> R.string.set_b_stremio_add_expl }

/** Settings › Media servers: Plex ›, Jellyfin › (the servers added, or what adding one gives), then the update interval. */
@Composable
fun MediaServerRows(vm: SettingsViewModel, first: Modifier, openers: Map<ProviderType, FocusRequester>, onOpen: (ProviderType) -> Unit) {
    SettingsHeading(R.string.set_h_servers, top = false)
    val providers by vm.providers.collectAsState()
    SERVER_TYPES.forEachIndexed { i, t ->
        val names = providers.filter { it.type == t }.joinToString { it.name }
        SettingRow(t.serverName(), names.ifEmpty { stringResource(t.addExplRes()) }, "›",
            (if (i == 0) first else Modifier).focusRequester(openers.getValue(t))) { onOpen(t) }
    }
    val s by vm.settings.collectAsState()
    SettingsHeading(R.string.set_h_updates)
    ChoiceRow(stringResource(R.string.set_a_update_servers_every), stringResource(R.string.set_a_update_servers_every_expl), com.matflixtv.app.data.settings.EPG_INTERVALS,
        s.serverUpdateHours, { androidx.compose.ui.res.pluralStringResource(R.plurals.set_a_hours, it, it) }, default = com.matflixtv.app.data.settings.AppSettings().serverUpdateHours) { h ->
        vm.update { it.copy(serverUpdateHours = h) }
    }
    SwitchRow(
        stringResource(R.string.set_b_media_server_update_start),
        stringResource(R.string.set_b_media_server_update_start_expl),
        s.mediaServerUpdateOnStart,
        Modifier.testTag("mediaServerUpdateOnStartSwitch"),
    ) { on -> vm.update { it.copy(mediaServerUpdateOnStart = on) } }
}

/** Settings › Media servers › Plex or Jellyfin: Add … server, then the servers added (hidden while adding one). Back closes it. */
@Composable
fun MediaServerPage(vm: SettingsViewModel, type: ProviderType, modifier: Modifier, first: FocusRequester, focusFirst: Boolean,
                    openers: MutableMap<Long, FocusRequester>, onOpen: (Long) -> Unit, onClose: () -> Unit) {
    val providers by vm.providers.collectAsState()
    val matching = remember(providers, type) { providers.filter { it.type == type } }
    var manageAddonsProviderId by remember(type) { mutableStateOf<Long?>(null) }
    var restoreManageAddonsFocus by remember(type) { mutableStateOf(false) }
    val manageAddonsFocus = remember { FocusRequester() }
    val flowFocus = remember { FocusRequester() }

    val managedProvider = manageAddonsProviderId?.let { id -> matching.firstOrNull { it.id == id } }
    if (type == ProviderType.STREMIO && managedProvider != null) {
        StremioAddonsManagementPage(
            vm = vm,
            provider = managedProvider,
            modifier = modifier,
            onClose = {
                manageAddonsProviderId = null
                restoreManageAddonsFocus = true
            },
        )
        return
    }

    androidx.activity.compose.BackHandler(onBack = onClose)
    val flow = when (type) { ProviderType.PLEX -> vm.plex; ProviderType.JELLYFIN -> vm.jellyfin; ProviderType.EMBY -> vm.emby; ProviderType.SMB -> vm.smb; else -> vm.stremio }
    val step by flow.step.collectAsState()
    androidx.compose.runtime.LaunchedEffect(restoreManageAddonsFocus) {
        if (restoreManageAddonsFocus) {
            restoreManageAddonsFocus = false
            repeat(4) {
                withFrameNanos { }
                if (runCatching { manageAddonsFocus.requestFocus() }.isSuccess) return@LaunchedEffect
            }
        }
    }
    androidx.compose.runtime.LaunchedEffect(type) { if (focusFirst && !restoreManageAddonsFocus) { withFrameNanos { }; runCatching { first.requestFocus() } } }
    val isLibraries = step is ServerStep.Libraries
    val activeStremioStep = type == ProviderType.STREMIO && step != null && step !is ServerStep.Done && step !is ServerStep.Failed
    val prioritiseStremioInfo = type == ProviderType.STREMIO && matching.isNotEmpty() && !activeStremioStep
    val containerMod = if (isLibraries) modifier.fillMaxHeight() else modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())
    Column(containerMod, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        androidx.tv.material3.Text(type.serverName(), fontSize = 20.sp, color = Color.White, modifier = Modifier.padding(top = 6.dp, bottom = 12.dp))
        if (prioritiseStremioInfo) {
            StremioSettingsPanel(
                vm = vm,
                stremioProviders = matching,
                onReconnect = { providerId ->
                    runCatching { flowFocus.requestFocus() }
                    vm.stremio.startReconnect(providerId)
                },
                onManageAddons = { providerId -> manageAddonsProviderId = providerId },
                primaryActionFocus = first,
                manageAddonsFocus = manageAddonsFocus,
            )
            SettingsHeading(R.string.stremio_account_actions_heading)
            ServerFlowRows(
                flow = flow,
                top = flowFocus,
                addTitle = stringResource(type.addRes()),
                addExpl = stringResource(type.addExplRes()),
                modifier = Modifier.fillMaxWidth(),
            )
            if (step == null && providers.none { it.url == STREMIO_ADDONS_URL }) {
                SettingRow(stringResource(R.string.set_b_stremio_addon_add), stringResource(R.string.set_b_stremio_addon_add_expl), null) {
                    runCatching { flowFocus.requestFocus() }
                    vm.stremio.startAddons()
                }
            }
            matching.forEach { p ->
                SettingRow(p.name, updatedLabel(p.lastSync), "›", Modifier.focusRequester(openers.getOrPut(p.id) { FocusRequester() })) { onOpen(p.id) }
            }
            if (step == null) androidx.tv.material3.Text(
                stringResource(R.string.set_b_stremio_limit),
                fontSize = 12.sp,
                color = com.matflixtv.app.ui.theme.LocalTheme.current.colors.muted,
                modifier = Modifier.padding(start = 16.dp, top = 4.dp, bottom = 12.dp),
            )
        } else {
            ServerFlowRows(
                flow = flow,
                top = first,
                addTitle = stringResource(type.addRes()),
                addExpl = stringResource(type.addExplRes()),
                modifier = if (isLibraries) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth(),
            )
            if (type == ProviderType.STREMIO && step == null && providers.none { it.url == STREMIO_ADDONS_URL })
                SettingRow(stringResource(R.string.set_b_stremio_addon_add), stringResource(R.string.set_b_stremio_addon_add_expl), null) { runCatching { first.requestFocus() }; vm.stremio.startAddons() }
            if (type == ProviderType.STREMIO && step == null) androidx.tv.material3.Text(stringResource(R.string.set_b_stremio_limit), fontSize = 12.sp,
                color = com.matflixtv.app.ui.theme.LocalTheme.current.colors.muted, modifier = Modifier.padding(start = 16.dp, top = 4.dp))
            if (step == null || step is ServerStep.Done || step is ServerStep.Failed) {
                if (type == ProviderType.STREMIO) {
                    StremioSettingsPanel(
                        vm = vm,
                        stremioProviders = matching,
                        onReconnect = { providerId ->
                            runCatching { first.requestFocus() }
                            vm.stremio.startReconnect(providerId)
                        },
                        onManageAddons = { providerId -> manageAddonsProviderId = providerId },
                        manageAddonsFocus = manageAddonsFocus,
                    )
                }
                matching.forEach { p ->
                    SettingRow(p.name, updatedLabel(p.lastSync), "›", Modifier.focusRequester(openers.getOrPut(p.id) { FocusRequester() })) { onOpen(p.id) }
                }
            }
        }
    }
}

@Composable
internal fun serverStepHeader(flow: ServerAddFlow, s: ServerStep): Pair<String, String> = when (s) {
    is ServerStep.Code -> stringResource(R.string.set_b_plex_code, s.code) to stringResource(s.expl)
    is ServerStep.Working -> stringResource(s.text) to ""
    is ServerStep.Servers -> stringResource(R.string.set_b_plex_pick_server) to ""
    ServerStep.Address -> (flow as AddressFirst).let { stringResource(it.addressRes) to stringResource(it.addressExplRes) }
    is ServerStep.Addons -> stringResource(R.string.set_b_stremio_addons) to (s.error ?: s.names.joinToString())
    is ServerStep.SignIn -> stringResource(R.string.set_b_jf_sign_in_title, s.name) to (s.error ?: stringResource((flow as PasswordSignIn).signInExplRes))
    is ServerStep.Libraries -> stringResource(R.string.set_b_plex_pick_libraries, s.name) to ""
    is ServerStep.ConfirmReconnect -> stringResource(R.string.stremio_reconnect_confirm_title) to stringResource(R.string.stremio_reconnect_confirm_body, s.identity)
    is ServerStep.ConfirmAccountReplace -> stringResource(R.string.stremio_replace_title) to stringResource(R.string.stremio_replace_body, s.newIdentity, s.previousIdentity)
    ServerStep.AutoConnecting -> stringResource(R.string.pl_stremio_auto_connecting_title) to stringResource(R.string.pl_stremio_auto_connecting_body)
    ServerStep.SettingUpStremio -> stringResource(R.string.pl_stremio_setting_up_title) to stringResource(R.string.pl_stremio_setting_up_body)
    is ServerStep.AutoConnected -> stringResource(R.string.pl_stremio_auto_connected_title) to (s.partialNotice ?: stringResource(R.string.pl_stremio_auto_connected_body_1))
    is ServerStep.Adding -> stringResource(R.string.set_b_plex_adding) to s.progress
    is ServerStep.Done -> stringResource(s.titleRes) to s.text
    is ServerStep.Failed -> stringResource(R.string.set_b_plex_failed_title) to s.text
}

@Composable
internal fun ServerFlowStepBody(
    flow: ServerAddFlow,
    step: ServerStep,
    scope: CoroutineScope,
    stay: (() -> Unit) -> Unit,
    firstFocus: FocusRequester? = null,
) {
    val firstMod = if (firstFocus != null) Modifier.focusRequester(firstFocus) else Modifier
    val qrText = (step as? ServerStep.Code)?.qr
    val qrBitmap = remember(qrText) { qrText?.let(::qrImageOrNull) }
    if (qrBitmap != null && qrText != null) androidx.compose.foundation.Image(
        qrBitmap,
        contentDescription = qrText,
        filterQuality = androidx.compose.ui.graphics.FilterQuality.None,
        modifier = Modifier
            .padding(start = 16.dp, top = 4.dp)
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
            .background(Color.White)
            .padding(10.dp)
            .size(150.dp)
            .testTag("stremio_qr_image"),
    )
    when (step) {
        is ServerStep.Servers -> step.list.forEachIndexed { i, srv ->
            SettingRow(srv.name, "", null, if (i == 0) firstMod else Modifier) { stay { (flow as PlexAddFlow).pick(srv) } }
        }
        // Save closes the box (focus back on its row) first; a frame later focus goes to the top row before the box's row goes.
        ServerStep.Address -> EditRow(stringResource(if (flow is StremioAddFlow) flow.addressRes else R.string.set_b_jf_address_row), "", null, (flow as AddressFirst).addressStart, firstMod, saveLabel = stringResource(R.string.set_b_jf_connect)) { typed ->
            scope.launch { withFrameNanos { }; stay { (flow as AddressFirst).connect(typed) } }
        }
        is ServerStep.Addons -> {
            EditRow(stringResource(R.string.set_b_stremio_addon_another), "", null, (flow as AddressFirst).addressStart, firstMod, saveLabel = stringResource(R.string.set_b_jf_connect)) { typed ->
                scope.launch { withFrameNanos { }; stay { flow.connect(typed) } }
            }
            if (step.names.isNotEmpty()) SettingRow(stringResource(R.string.set_b_stremio_addons_done), "", null) { stay { (flow as StremioAddFlow).addonsDone() } }
        }
        is ServerStep.Code -> if (flow is PasswordSignIn) SettingRow(stringResource(flow.usePasswordRes), "", null, firstMod.testTag("stremio_use_password_row")) { stay { flow.usePassword() } }
        is ServerStep.SignIn -> {
            val jf = flow as PasswordSignIn
            if (flow is StremioAddFlow) {
                var showPassword by remember { mutableStateOf(false) }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .testTag("stremio_inline_signin_form"),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    com.matflixtv.app.ui.Field(
                        label = stringResource(jf.userRes),
                        value = step.user,
                        keyboard = KeyboardType.Email,
                        modifier = firstMod.testTag("stremio_email_input"),
                        onChange = { jf.setUser(it) },
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        com.matflixtv.app.ui.Field(
                            label = stringResource(R.string.set_b_password),
                            value = step.password,
                            keyboard = KeyboardType.Password,
                            secret = !showPassword,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("stremio_password_input"),
                            onChange = { jf.setPassword(it) },
                        )
                        com.matflixtv.app.ui.FocusBox(
                            onClick = { showPassword = !showPassword },
                            modifier = Modifier.testTag("stremio_password_toggle"),
                        ) { focused ->
                            androidx.tv.material3.Text(
                                text = stringResource(if (showPassword) R.string.set_b_hide else R.string.set_b_show),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = if (focused) Color.Black else Color.White,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (focused) Color.White else Color(0x1EFFFFFF))
                                    .border(1.dp, if (focused) Color.White else Color(0x38FFFFFF), RoundedCornerShape(8.dp))
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                            )
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        com.matflixtv.app.ui.FormButton(
                            label = stringResource(R.string.set_b_jf_sign_in),
                            modifier = Modifier.testTag("stremio_sign_in_row"),
                            onClick = { stay { jf.signIn() } },
                        )
                        com.matflixtv.app.ui.FormButton(
                            label = stringResource(R.string.set_b_stremio_back_to_qr),
                            modifier = Modifier.testTag("stremio_back_to_qr_row"),
                            onClick = { stay { flow.start() } },
                        )
                    }
                }
            } else {
                EditRow(stringResource(jf.userRes), "", step.user.ifEmpty { null }, step.user, firstMod.testTag("stremio_email_row")) { jf.setUser(it) }
                EditRow(stringResource(R.string.set_b_password), "", if (step.password.isEmpty()) null else "••••", "", Modifier.testTag("stremio_password_row"), secret = true) { jf.setPassword(it) }
                SettingRow(stringResource(R.string.set_b_jf_sign_in), "", null, Modifier.testTag("stremio_sign_in_row")) { stay { jf.signIn() } }
            }
        }
        is ServerStep.ConfirmReconnect -> SettingRow(
            stringResource(R.string.stremio_reconnect_confirm_action, step.identity),
            "",
            null,
            firstMod.testTag("stremio_confirm_reconnect_row"),
        ) { stay { (flow as StremioAddFlow).confirmLegacyReconnect() } }
        is ServerStep.ConfirmAccountReplace -> SettingRow(
            stringResource(R.string.stremio_replace_confirm, step.newIdentity),
            "",
            null,
            firstMod.testTag("stremio_confirm_replace_row"),
        ) { stay { (flow as StremioAddFlow).confirmAccountReplace() } }
        is ServerStep.Libraries -> Unit // Rendered via shared ServerLibrariesSelector with a pinned bottom-right Continue button.
        else -> Unit
    }
}

/**
 * Shared media-server / Stremio catalogue selection UI used by both onboarding and Settings.
 * Renders a scrollable catalogue toggle list above a permanently visible action footer with a
 * prominent bottom-right Continue button that receives initial focus.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun ServerLibrariesSelector(
    flow: ServerAddFlow,
    step: ServerStep.Libraries,
    continueFocus: FocusRequester,
    onContinue: () -> Unit,
    modifier: Modifier = Modifier,
    continueEnabled: Boolean = true,
    leadingActions: @Composable RowScope.() -> Unit = {},
) {
    val listState = rememberLazyListState()
    var lastFocusedKey by remember { mutableStateOf<String?>(null) }
    var lastFocusedReq by remember { mutableStateOf<FocusRequester?>(null) }
    Column(modifier.fillMaxWidth()) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .testTag("stremio_libraries_list"),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            contentPadding = PaddingValues(bottom = 8.dp),
        ) {
            items(step.libs, key = { it.first }) { (key, title, kind) ->
                val itemReq = remember(key) { FocusRequester() }
                SwitchRow(
                    title = title,
                    explanation = stringResource(if (kind == Kind.MOVIE) R.string.set_a_kind_movies else R.string.set_a_kind_series),
                    checked = key !in step.skip,
                    modifier = Modifier
                        .focusRequester(itemReq)
                        .onFocusChanged {
                            if (it.isFocused) {
                                lastFocusedKey = key
                                lastFocusedReq = itemReq
                            }
                        }
                        .testTag("stremio_library_row_$key"),
                ) { flow.toggle(key) }
            }
        }
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = 12.dp)
                .focusProperties { enter = { continueFocus } }
                .focusGroup()
                .testTag("stremio_libraries_footer"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                content = leadingActions,
            )
            Spacer(Modifier.weight(1f))
            PrimaryContinueButton(
                enabled = continueEnabled,
                testTag = "stremio_continue_button",
                modifier = Modifier
                    .focusRequester(continueFocus)
                    .focusProperties {
                        up = lastFocusedKey
                            ?.takeIf { k -> listState.layoutInfo.visibleItemsInfo.any { it.key == k } }
                            ?.let { lastFocusedReq }
                            ?: FocusRequester.Default
                    },
                onClick = onContinue,
            )
        }
    }
}

@Composable
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
internal fun ServerFlowRows(
    flow: ServerAddFlow,
    top: FocusRequester,
    addTitle: String,
    addExpl: String,
    modifier: Modifier = Modifier,
) {
    val step by flow.step.collectAsState()
    val scope = rememberCoroutineScope()
    DisposableEffect(flow) {
        onDispose {
            val cur = flow.step.value
            if (cur !is ServerStep.Adding && cur !is ServerStep.SettingUpStremio) flow.cancel()
        }
    } // stop polling on leaving
    // A focused row that is removed throws focus to the groups (and leaves), so focus always moves first to a row that stays:
    // the top row (Add …) with no step; in Libraries the Continue button; in AutoConnected the Next button; in every other step the bottom row (Cancel, or OK once done).
    val addRow = remember { FocusRequester() }
    val bottom = remember { FocusRequester() }
    val continueFocus = remember { FocusRequester() }
    val connectedNextFocus = remember { FocusRequester() }
    var addFocused by remember { mutableStateOf(false) }
    fun stay(then: () -> Unit) { runCatching { bottom.requestFocus() }; then() }
    fun close() { flow.cancel(); runCatching { addRow.requestFocus() } } // step is null now, so the Add row takes focus again
    val s = step
    // Add pressed: the focused row became the step's text; hand focus to the bottom row once it's there.
    LaunchedEffect(s != null) {
        if (s != null && s !is ServerStep.Libraries && s !is ServerStep.AutoConnected && s !is ServerStep.SettingUpStremio && s !is ServerStep.AutoConnecting && addFocused) {
            withFrameNanos { }
            runCatching { bottom.requestFocus() }
        }
    }
    // Entering catalogue selection: focus the bottom-right Continue button immediately so OK accepts defaults.
    LaunchedEffect(s is ServerStep.Libraries) {
        if (s is ServerStep.Libraries) {
            for (i in 0 until 8) {
                withFrameNanos { }
                if (runCatching { continueFocus.requestFocus() }.isSuccess) break
            }
        }
    }
    // Entering streamlined Stremio connected confirmation: focus the Next button immediately.
    LaunchedEffect(s is ServerStep.AutoConnected) {
        if (s is ServerStep.AutoConnected) {
            for (i in 0 until 8) {
                withFrameNanos { }
                if (runCatching { connectedNextFocus.requestFocus() }.isSuccess) break
            }
        }
    }
    val (title, expl) = if (s == null) addTitle to addExpl else serverStepHeader(flow, s)
    // Entering these rows (opening the page, Up from a server below) lands on the Add row, Continue in Libraries, Next in AutoConnected, or the bottom row.
    Column(
        modifier
            .focusRequester(top)
            .focusProperties {
                enter = {
                    when (flow.step.value) {
                        null -> addRow
                        is ServerStep.Libraries -> continueFocus
                        is ServerStep.AutoConnected -> connectedNextFocus
                        else -> bottom
                    }
                }
            }
            .focusGroup(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (s is ServerStep.AutoConnecting || s is ServerStep.SettingUpStremio) {
            val isSettingUp = s is ServerStep.SettingUpStremio
            com.matflixtv.app.ui.StremioStatusLoadingCard(
                title = stringResource(if (isSettingUp) R.string.pl_stremio_setting_up_title else R.string.pl_stremio_auto_connecting_title),
                body = stringResource(if (isSettingUp) R.string.pl_stremio_setting_up_body else R.string.pl_stremio_auto_connecting_body),
                containerTag = if (isSettingUp) "settings_stremio_setting_up" else "settings_stremio_auto_connecting",
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            )
            return@Column
        }
        if (s is ServerStep.AutoConnected) {
            com.matflixtv.app.ui.StremioConnectedConfirmationCard(
                partialNotice = s.partialNotice,
                isMatflixPremium = s.isMatflixPremium,
                nextFocus = connectedNextFocus,
                onNext = { close() },
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            )
            return@Column
        }
        // Read live, not from composition: close() focuses it in the same call that clears the step. Stays focusable only while it still holds focus (the hand-off above).
        SettingRow(
            title,
            expl,
            null,
            Modifier
                .focusRequester(addRow)
                .onFocusChanged { addFocused = it.isFocused }
                .focusProperties { canFocus = flow.step.value == null || addFocused },
            busy = s is ServerStep.Working || s is ServerStep.Adding,
            info = s != null,
        ) { if (s == null) flow.start() }
        if (s is ServerStep.Libraries) {
            ServerLibrariesSelector(
                flow = flow,
                step = s,
                continueFocus = continueFocus,
                continueEnabled = true,
                onContinue = { stay { flow.add() } },
                modifier = Modifier.weight(1f).fillMaxWidth(),
                leadingActions = {
                    OnboardingSecondaryActionButton(
                        label = stringResource(R.string.live_cancel),
                        modifier = Modifier
                            .focusRequester(bottom)
                            .testTag("stremio_settings_cancel_button"),
                        onClick = { close() },
                    )
                },
            )
        } else if (s != null) {
            ServerFlowStepBody(flow, s, scope, ::stay)
            // Greyed while adding: a half-added server can't be cancelled, but the row holds focus until Done.
            SettingRow(
                stringResource(if (s is ServerStep.Done || s is ServerStep.Failed) R.string.set_b_ok else R.string.live_cancel),
                "",
                null,
                Modifier.padding(top = 4.dp).focusRequester(bottom),
                enabled = s !is ServerStep.Adding,
            ) { close() }
        }
    }
}

/**
 * Determines purely from already-available local onboarding, session, and add-on signals
 * whether the linked Stremio account represents a Matflix Premium linked account rather
 * than an independent personal Stremio account. Never performs any extra network call.
 */
internal fun isMatflixPremiumStremioAccount(
    method: com.matflixtv.app.data.source.StremioAuthMethod,
    autoAssociation: com.matflixtv.app.data.source.StremioAutoAssociation?,
    verifiedIdentity: String?,
    addons: List<com.matflixtv.app.data.source.StremioAddon>,
    existingMeta: com.matflixtv.app.data.source.StremioAccountMeta? = null,
): Boolean {
    if (method == com.matflixtv.app.data.source.StremioAuthMethod.MATFLIX_AUTO) return true
    if (autoAssociation != null) return true
    if (com.matflixtv.app.data.source.MatflixConfig.isMatflixStremioEmail(verifiedIdentity)) return true
    if (existingMeta?.autoLinked == true) return true
    if (com.matflixtv.app.data.source.MatflixConfig.isMatflixStremioEmail(existingMeta?.verifiedIdentity ?: existingMeta?.email)) {
        return true
    }
    if (addons.any { addon ->
            addon.id.contains("matflix", ignoreCase = true) ||
                addon.name.contains("matflix", ignoreCase = true) ||
                addon.base.contains("matflix", ignoreCase = true)
        }
    ) {
        return true
    }
    return existingMeta?.addons?.any { summary ->
        summary.id.contains("matflix", ignoreCase = true) ||
            summary.name.contains("matflix", ignoreCase = true)
    } == true
}

