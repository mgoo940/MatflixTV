package com.matflixtv.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.matflixtv.app.data.source.uiText
import com.matflixtv.app.R
import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import com.matflixtv.app.IptvApp
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import com.matflixtv.app.data.catalogue.displayName
import com.matflixtv.app.data.catalogue.parseStripList
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.data.settings.LastChannelOnStart
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.source.MatflixConfig
import com.matflixtv.app.data.source.XtreamAuthException
import com.matflixtv.app.data.source.isXtreamConnectionFailure
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.item
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.work.EpgRefreshWorker

sealed interface Screen {
    data object Loading : Screen
    /** Add a playlist, or edit [editId]. */
    data class Setup(val editId: Long? = null) : Screen
    data class Settings(val group: com.matflixtv.app.ui.settings.SettingsGroup = com.matflixtv.app.ui.settings.SettingsGroup.PLAYLISTS) : Screen
    data object Live : Screen
    /** 1.3: the glass themes' Home tab. */
    data object Home : Screen
    data object Vod : Screen
    data object Search : Screen
    data class Detail(val item: VodItem) : Screen
    data class Person(val person: com.matflixtv.app.data.addons.TmdbPerson) : Screen
    /** [recordingId]: a recording is playing; its position is saved on Back. [showBannerOnEntry]: show ZapBanner immediately when entering live full screen (e.g. from Home). */
    data class Player(val title: String, val live: Boolean, val recordingId: Long? = null, val showBannerOnEntry: Boolean = false) : Screen
    data object Recordings : Screen
    data object Sports : Screen
    data class SportsMatch(val game: com.matflixtv.app.data.sports.Game) : Screen
    /** #65: up to four live channels at once (AppViewModel.multi). */
    data object MultiWatch : Screen
}

enum class RootBack { FOCUS_MENU, SHOW_HINT, EXIT }

/**
 * Back at a root screen: first press jumps to the top menu, the next shows the exit prompt, the one after exits.
 * With [confirmExit] off, Back at a root exits at once.
 */
fun rootBack(top: Screen, menuFocused: Boolean, hintShowing: Boolean, confirmExit: Boolean) = when {
    !confirmExit || (top != Screen.Live && top != Screen.Home && top != Screen.Vod && top != Screen.Search && top != Screen.Recordings && top != Screen.Sports) -> RootBack.EXIT
    !menuFocused -> RootBack.FOCUS_MENU
    !hintShowing -> RootBack.SHOW_HINT
    else -> RootBack.EXIT
}

/** Startup channel handoff to LiveViewModel: fullscreen player, TV guide preview, or Home preview. */
data class StartChannel(val channel: ChannelEntity, val fullScreen: Boolean, val guideStartup: Boolean = false)

/** The screens at launch; the Player's title is filled in once the channel has loaded. */
fun startStack(hasProvider: Boolean, s: AppSettings, lastChannelExists: Boolean): List<Screen> = when {
    !hasProvider -> listOf(Screen.Setup())
    s.lastChannelOnStart == LastChannelOnStart.FULL_SCREEN && s.lastLiveChannelId != null && lastChannelExists -> listOf(Screen.Live, Screen.Player("", live = true))
    s.lastChannelOnStart == LastChannelOnStart.PREVIEW && s.lastLiveChannelId != null && lastChannelExists -> listOf(Screen.Live)
    s.lastChannelOnStart == LastChannelOnStart.HOME_PREVIEW && s.lastLiveChannelId != null && lastChannelExists -> if (s.homePage) listOf(Screen.Home) else listOf(Screen.Live)
    s.homePage -> listOf(Screen.Home)
    else -> listOf(Screen.Live)
}

/** Destination after completing setup: Home directly when supported by theme, without keeping Setup on the back stack. */
internal fun setupCompleteDestination(
    isFirstSetup: Boolean,
    settings: AppSettings,
): Pair<Tab, List<Screen>> {
    val destTab = if (settings.homePage) Tab.HOME else Tab.LIVE
    return destTab to listOf(if (destTab == Tab.HOME) Screen.Home else Screen.Live)
}

/** What the loading screen is for. */
enum class FormJob { ADD, EDIT, RESTORE, FOLLOW }

/**
 * The add / edit playlist form: [load] while it imports ([busy]), then [countries] to show and [popular] channels to pick favourites from (adding),
 * then [result]. These say what is being imported themselves: the form may have been left and opened for another playlist.
 */
data class FormState(
    val busy: Boolean = false, val error: String? = null, val connectionFailure: Boolean = false, val load: LoadState? = null, val result: com.matflixtv.app.data.repo.SyncResult? = null,
    val countries: List<com.matflixtv.app.data.db.CountryCount>? = null,
    val popular: List<com.matflixtv.app.data.catalogue.PopularCountry>? = null, val favourites: Int = 0,
    val job: FormJob = FormJob.ADD, val notice: String? = null, val name: String = "", val m3u: Boolean = false, val matflix: Boolean = false, val guide: Boolean = true, val providerId: Long? = null,
    /** The Dispatcharr key check failed ([error] says why): the form offers Save anyway. */
    val keyAnyway: Boolean = false,
    val stremioEligible: Boolean = false,
    val stremioOffer: Boolean = false,
    val stremioAutoLinkConsent: Boolean = false,
)

internal fun hasLinkedStremioAccount(providers: List<ProviderEntity>): Boolean =
    providers.any { it.type == ProviderType.STREMIO && !it.password.isNullOrBlank() }

internal fun shouldOfferOnboardingStremio(job: FormJob, isInitialSetup: Boolean, alreadyLinked: Boolean): Boolean =
    job == FormJob.ADD && isInitialSetup && !alreadyLinked

internal sealed interface XtreamServerResolution {
    data class Valid(val url: String) : XtreamServerResolution
    data object InvalidHttpsUrl : XtreamServerResolution
    data object ConfirmationRequired : XtreamServerResolution
}

/**
 * Resolves the effective Xtream Codes server URL for Matflix TV:
 * - Editing an existing playlist always preserves its saved server URL (never resets an alternative server back to default).
 * - Adding a new playlist defaults to [MatflixConfig.XTREAM_SERVER_URL], and only allows a different HTTPS address
 *   when validated by [MatflixConfig.validateAlternativeServerUrl] and explicitly confirmed by the user.
 */
internal fun resolveMatflixXtreamServerUrl(
    editing: ProviderEntity?,
    requestedUrl: String,
    alternativeServerConfirmed: Boolean,
): XtreamServerResolution {
    if (editing != null) {
        return XtreamServerResolution.Valid(MatflixConfig.normalizeUrl(editing.url) ?: MatflixConfig.XTREAM_SERVER_URL)
    }
    val normalized = MatflixConfig.normalizeUrl(requestedUrl)
    if (normalized == null || MatflixConfig.isMatflixServer(normalized)) {
        return XtreamServerResolution.Valid(MatflixConfig.XTREAM_SERVER_URL)
    }
    val validated = MatflixConfig.validateAlternativeServerUrl(normalized) ?: return XtreamServerResolution.InvalidHttpsUrl
    if (!alternativeServerConfirmed) return XtreamServerResolution.ConfirmationRequired
    return XtreamServerResolution.Valid(validated)
}

/** Navigation stack, provider setup form and the shared player. */
class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val c = (app as IptvApp).container
    private fun str(@androidx.annotation.StringRes id: Int, vararg a: Any): String = getApplication<Application>().getString(id, *a)
    val player get() = c.playerManager

    val stack = MutableStateFlow<List<Screen>>(listOf(Screen.Loading))
    val tab = MutableStateFlow(Tab.LIVE)
    val form = MutableStateFlow(FormState())
    val settings: StateFlow<AppSettings> = c.settings.settings.stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())
    val allProviders: StateFlow<List<ProviderEntity>> = c.db.providerDao().observeAll().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val connectionLimitAlert = MutableStateFlow<ConnectionLimitAlert?>(null)
    private val startupResolveError = MutableStateFlow<String?>(null)
    val startupState: StateFlow<StartupMaintenanceState> = kotlinx.coroutines.flow.combine(
        c.startupState,
        startupResolveError,
    ) { maintenance, resolveErr ->
        if (resolveErr != null && maintenance.phase != StartupMaintenancePhase.FAILED) {
            maintenance.copy(
                phase = StartupMaintenancePhase.FAILED,
                errorDetail = resolveErr,
                canRetry = true,
            )
        } else {
            maintenance
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, c.startupState.value)

    /** Set once at launch when the app resumes the last channel (full screen or preview); the activity hands it to LiveViewModel. */
    val startChannel = MutableStateFlow<StartChannel?>(null)
    private var hasProvider = false
    private var pendingFavouritesJob: Job? = null
    private var finishingSetup = false
    private var startupResolveJob: Job? = null

    init {
        // EPG schedule follows the interval setting (re-enqueued with UPDATE when it changes).
        viewModelScope.launch {
            c.settings.settings.map { it.epgUpdateIntervalHours }.distinctUntilChanged()
                .collect { EpgRefreshWorker.schedule(getApplication(), it) }
        }
        viewModelScope.launch {
            // One periodic run at the shorter interval; each playlist or server is synced only once its own interval is up.
            c.settings.settings.map { minOf(it.playlistUpdateHours, it.serverUpdateHours) }.distinctUntilChanged()
                .collect { com.matflixtv.app.work.CatalogueSyncWorker.schedule(getApplication(), it) }
        }
        viewModelScope.launch {
            c.awaitStartupMaintenance()
            // Off: still collapse a backlog of queued runs left by 0.5.1 and older.
            EpgRefreshWorker.runNow(getApplication(), automatic = true, backlogOnly = !c.settings.settings.first().epgUpdateOnStart)
        }
        launchInitialScreenResolution()
    }

    /** Retries startup maintenance or initial screen resolution after a transient storage failure. */
    fun retryStartup() {
        if (stack.value != listOf(Screen.Loading)) return
        startupResolveError.value = null
        c.retryStartupMaintenance?.invoke()
        if (startupResolveJob?.isActive != true) {
            launchInitialScreenResolution()
        }
    }

    private fun launchInitialScreenResolution() {
        startupResolveJob?.cancel()
        startupResolveJob = viewModelScope.launch {
            try {
                c.awaitStartupMaintenance()
                c.background.launch { runCatching { c.watchNext } }
                val link = homeCard.also { homeCard = null }
                val active = withContext(Dispatchers.IO) { c.providerRepository.activeProviderId.first() }
                hasProvider = active != null
                // A home screen card (#67): its channel plays, whatever Last channel on start says.
                val s = withContext(Dispatchers.IO) { c.settings.settings.first() }
                    .let { if (link == com.matflixtv.app.home.WatchNext.LIVE) it.copy(lastChannelOnStart = LastChannelOnStart.FULL_SCREEN) else it }
                // Must belong to the active playlist: the id may be left over from one since switched or deleted.
                val last = withContext(Dispatchers.IO) {
                    s.lastLiveChannelId?.let { c.db.channelDao().get(it) }?.takeIf { it.providerId == active }
                }
                val start = startStack(hasProvider, s, last != null)
                if (start.last() is Screen.Player && last != null) {
                    val nameStrip = withContext(Dispatchers.IO) { c.db.providerDao().get(last.providerId)?.nameStrip }
                    startChannel.value = StartChannel(last, fullScreen = true, guideStartup = false)
                    stack.value = listOf(Screen.Live, Screen.Player(last.displayName(com.matflixtv.app.data.catalogue.channelStrip(nameStrip, s.removeNameSymbols, s.capitaliseNames)), live = true))
                } else {
                    if (start == listOf(Screen.Home)) tab.value = Tab.HOME else if (start == listOf(Screen.Live)) tab.value = Tab.LIVE
                    if (hasProvider && last != null && (s.lastChannelOnStart == LastChannelOnStart.PREVIEW || s.lastChannelOnStart == LastChannelOnStart.HOME_PREVIEW)) {
                        startChannel.value = StartChannel(last, fullScreen = false, guideStartup = start.last() == Screen.Live)
                    }
                    stack.value = start
                }
                c.updateStartupState(c.startupState.value.copy(phase = StartupMaintenancePhase.READY))
                val (kind, id) = com.matflixtv.app.home.WatchNext.vodTarget(link) ?: return@launch
                val item = withContext(Dispatchers.IO) {
                    if (kind == Kind.MOVIE) c.db.movieDao().byIds(listOf(id)).firstOrNull()?.item()
                    else c.db.seriesDao().byIds(listOf(id)).firstOrNull()?.item()
                }
                if (item != null && hasProvider) { tab.value = if (kind == Kind.MOVIE) Tab.MOVIES else Tab.SERIES; stack.value = listOf(Screen.Vod, Screen.Detail(item)) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                runCatching { android.util.Log.e("AppViewModel", "Initial startup screen resolution failed", t) }
                startupResolveError.value = t::class.simpleName ?: "StartupError"
            }
        }
    }

    /** #228: back after a while away (the TV switched off) on the guide or Home: honours Last channel on start. */
    fun lastChannelAfterAway() {
        val top = stack.value.last()
        if (top != Screen.Live && top != Screen.Home) return
        viewModelScope.launch {
            val s = c.settings.settings.first()
            if (s.lastChannelOnStart == LastChannelOnStart.OFF) return@launch
            val last = s.lastLiveChannelId?.let { c.db.channelDao().get(it) }?.takeIf { it.providerId == c.providerRepository.activeProviderId.first() } ?: return@launch
            if (stack.value.last() != top) return@launch
            when (s.lastChannelOnStart) {
                LastChannelOnStart.OFF -> Unit
                LastChannelOnStart.FULL_SCREEN -> {
                    startChannel.value = StartChannel(last, fullScreen = true, guideStartup = false)
                    stack.value = stack.value + Screen.Player(last.displayName(com.matflixtv.app.data.catalogue.channelStrip(c.db.providerDao().get(last.providerId)?.nameStrip, s.removeNameSymbols, s.capitaliseNames)), live = true)
                }
                LastChannelOnStart.PREVIEW, LastChannelOnStart.HOME_PREVIEW -> {
                    startChannel.value = StartChannel(last, fullScreen = false, guideStartup = top == Screen.Live)
                }
            }
        }
    }

    companion object {
        /** The home screen card the app was opened from, set by MainActivity before this is created. */
        @Volatile var homeCard: String? = null
    }

    private fun push(s: Screen) {
        // #142 Lock settings: the PIN first, remembered like a locked channel's (Ask for the PIN).
        if (s is Screen.Settings && settings.value.let { it.lockSettings && it.parentalOn && it.parentalPin != null }) viewModelScope.launch {
            if (c.parental.allow(true, "settings", 0, ask = true)) stack.value = stack.value + s
        } else stack.value = stack.value + s
    }

    fun selectTab(t: Tab) {
        if (pickingMulti && t != Tab.LIVE) { pickingMulti = false; dropTiles() } // gave up adding: the hidden tiles stop
        if (t == Tab.SETTINGS) { push(Screen.Settings()); return }
        if (t != Tab.LIVE) {
            // Historical catch-up kept in the guide preview or active VOD must never linger invisibly on Home or other tabs.
            if (isNonLivePlaybackActive()) {
                player.stop()
            }
            keptCatchUp = null
        }
        // The live preview shouldn't keep playing behind Movies/Series (Home shows it too); Celestial Q shows it in its left column on every page (Sky Q).
        if (t != Tab.LIVE && t != Tab.HOME && settings.value.theme != com.matflixtv.app.data.settings.ThemeId.CELESTIAL_Q) player.stop()
        tab.value = t
        stack.value = listOf(when (t) { Tab.HOME -> Screen.Home; Tab.LIVE -> Screen.Live; Tab.SEARCH -> Screen.Search; Tab.RECORDINGS -> Screen.Recordings; Tab.SPORTS -> Screen.Sports; else -> Screen.Vod })
    }

    fun addPlaylist() { resetForm(); push(Screen.Setup()) }

    /** An import left running in the background (an edit) keeps its progress. */
    private fun resetForm() { if (!form.value.busy) form.value = FormState() }

    fun editPlaylist(id: Long) { resetForm(); push(Screen.Setup(id)) }

    suspend fun provider(id: Long): ProviderEntity? = c.db.providerDao().get(id)

    fun open(item: VodItem) = push(Screen.Detail(item))
    fun openPerson(person: com.matflixtv.app.data.addons.TmdbPerson) = push(Screen.Person(person))

    /** Gamestation: an XMB Settings item opens Settings on that group. */
    fun openSettings(group: com.matflixtv.app.ui.settings.SettingsGroup) = push(Screen.Settings(group))

    fun playFullScreen(title: String, live: Boolean, showBannerOnEntry: Boolean = false) =
        push(Screen.Player(title, live, showBannerOnEntry = showBannerOnEntry))

    /** #71: the next episode took over the full-screen player. */
    fun retitlePlayer(title: String) { (stack.value.last() as? Screen.Player)?.let { stack.value = stack.value.dropLast(1) + it.copy(title = title) } }

    fun openMatch(g: com.matflixtv.app.data.sports.Game) = push(Screen.SportsMatch(g))
    /** #144: channel search over the match page, so Back returns to it. */
    fun openSearch() = push(Screen.Search)

    /** A finished (or stopped) recording, from where it was left. */
    fun playRecording(r: com.matflixtv.app.recording.RecordingEntity) {
        val location = r.location ?: return
        if (r.serverId == null) player.playRecording(location, r.positionMs)
        else viewModelScope.launch { player.playRecording(location, r.positionMs, com.matflixtv.app.recording.recordingHeaders(r, c.db.providerDao().get(r.providerId)?.password)) }
        push(Screen.Player(r.title, live = false, recordingId = r.id))
    }

    /** #65 Multi-Watch's tiles (Live TV channels, Movies, or Series Episodes), kept until the app closes. */
    val multiTiles = MutableStateFlow<List<MultiTile>>(emptyList())

    /** #138 Multi-Watch tiles' players by tileKey: they outlive the screen while a tile is picked to add, so the others don't reconnect. */
    private val tiles = HashMap<String, com.matflixtv.app.player.PlayerManager>()
    private val tileFlushes = HashMap<String, () -> Unit>()

    fun tilePlayer(key: String, make: () -> com.matflixtv.app.player.PlayerManager) = tiles.getOrPut(key, make)
    fun registerTileFlush(key: String, flush: (() -> Unit)?) {
        if (flush == null) tileFlushes.remove(key) else tileFlushes[key] = flush
    }

    /** Flushes any registered progress savers and releases tile players whose keys are not in [keep]. */
    fun dropTiles(keep: Set<String> = emptySet()) {
        tiles.keys.filter { it !in keep }.forEach { key ->
            runCatching { tileFlushes.remove(key)?.invoke() }
            tiles.remove(key)?.release()
        }
    }
    override fun onCleared() = dropTiles()

    /** Evaluates cached subscription connection limits locally without network requests. */
    fun canAddToMulti(tile: MultiTile): MultiWatchLimitDecision = evaluateMultiWatchAddition(
        currentTiles = multiTiles.value,
        candidate = tile,
        providers = allProviders.value,
        cachedSubscriptions = subscriptionAccounts.value,
        runningRecordings = c.recordings.running.value.values,
        willReleaseMainPlayback = true,
    )

    fun dismissConnectionLimitAlert() {
        connectionLimitAlert.value = null
    }

    /**
     * Reports an explicit provider-confirmed connection-limit playback failure on [tile].
     * Never overwrites an already-open alert to prevent duplicate popups.
     */
    fun reportProviderConnectionLimit(tile: MultiTile) {
        if (connectionLimitAlert.value != null) return
        val providers = allProviders.value
        val providersById = providers.associateBy { it.id }
        val accountKey = tileSubscriptionAccountKey(tile, providersById) ?: return
        val maxConnections = resolveAccountMaxConnections(accountKey, providers, subscriptionAccounts.value)
        val activeCount = countActiveConnectionsForAccount(
            accountKey = accountKey,
            tiles = multiTiles.value,
            providers = providers,
            runningRecordings = c.recordings.running.value.values,
        ).coerceAtLeast(1)
        val required = if (maxConnections != null && maxConnections > 0) {
            maxOf(activeCount, maxConnections + 1)
        } else {
            activeCount
        }
        connectionLimitAlert.value = ConnectionLimitAlert(
            maxConnections = maxConnections,
            requiredConnections = required,
            accountKey = accountKey,
            confirmedByProvider = true,
        )
    }

    /**
     * Adds [tile] (a fifth replaces the last) and opens Multi-Watch; the main player lets go of its
     * stream before tiles open. Returns `false` and shows [ConnectionLimitDialog] when the cached
     * subscription connection limit would be exceeded.
     */
    fun addToMulti(tile: MultiTile): Boolean {
        if (connectionLimitAlert.value != null) return false
        when (val decision = canAddToMulti(tile)) {
            is MultiWatchLimitDecision.Blocked -> {
                connectionLimitAlert.value = ConnectionLimitAlert(
                    maxConnections = decision.maxConnections,
                    requiredConnections = decision.requiredConnections,
                    accountKey = decision.accountKey,
                    confirmedByProvider = false,
                )
                return false
            }
            MultiWatchLimitDecision.Allowed -> Unit
        }
        val nextTiles = withMultiTile(multiTiles.value, tile)
        // Release any evicted tile player BEFORE opening the replacement stream so its connection is freed first.
        dropTiles(nextTiles.mapTo(HashSet()) { it.tileKey })
        val enteringMulti = stack.value.last() != Screen.MultiWatch
        if (enteringMulti) {
            // Release main playback connection BEFORE Multi-Watch tiles start opening.
            player.toBackground()
        }
        multiTiles.value = nextTiles
        if (enteringMulti) {
            push(Screen.MultiWatch)
        }
        return true
    }

    /** Backwards-compatible overload for adding a Live TV channel to Multi-Watch. */
    fun addToMulti(ch: com.matflixtv.app.data.db.ChannelEntity) {
        addToMulti(MultiTile.Live(ch))
    }

    fun removeFromMulti(tile: MultiTile) {
        multiTiles.value = multiTiles.value.filter { it.tileKey != tile.tileKey }
        dropTiles(multiTiles.value.mapTo(HashSet()) { it.tileKey })
        if (multiTiles.value.isEmpty() && stack.value.last() == Screen.MultiWatch && !multiPickerOpen) back() // the panel open: still choosing
    }

    fun removeFromMulti(ch: com.matflixtv.app.data.db.ChannelEntity) = removeFromMulti(MultiTile.Live(ch))

    /** #81: [tile] takes the main picture. */
    fun makeMultiMain(tile: MultiTile) { multiTiles.value = listOf(tile) + multiTiles.value.filter { it.tileKey != tile.tileKey } }

    fun makeMultiMain(ch: com.matflixtv.app.data.db.ChannelEntity) = makeMultiMain(MultiTile.Live(ch))

    fun setMultiFrame(on: Boolean) { viewModelScope.launch { c.settings.update { it.copy(multiFrame = on) } } }
    fun setMultiPip(on: Boolean) { viewModelScope.launch { c.settings.update { it.copy(multiPip = on) } } }

    /** 1.3: Multi-Watch's channel/VOD panel is open (Home's card, the "+ Add" tile, a tile's Add menu item). */
    var multiPickerOpen by androidx.compose.runtime.mutableStateOf(false)

    /** Home's Multi-Watch card: Multi-Watch with its picker panel open, even with no tile in it yet. */
    fun openMultiWatch() {
        multiPickerOpen = true
        if (stack.value.last() != Screen.MultiWatch) { player.toBackground(); push(Screen.MultiWatch) }
    }

    /** #65 "Add channel" on a tile: the guide opens, and the next channel picked for full screen joins Multi-Watch instead. */
    var pickingMulti = false
        private set

    fun pickForMulti() {
        if (stack.value.last() != Screen.MultiWatch) return
        player.forgetResume()
        pickingMulti = true
        selectTab(Tab.LIVE)
    }

    /** The guide's full-screen pick while [pickingMulti]: true when it was taken for Multi-Watch. */
    fun takeMultiPick(ch: com.matflixtv.app.data.db.ChannelEntity): Boolean {
        if (!pickingMulti) return false
        pickingMulti = false
        addToMulti(ch)
        return true
    }

    /** Back in the guide while picking: back to Multi-Watch without adding. */
    fun cancelMultiPick(): Boolean {
        if (!pickingMulti) return false
        pickingMulti = false
        if (multiTiles.value.isEmpty()) return false
        player.toBackground(); push(Screen.MultiWatch)
        return true
    }

    /** Leaves Multi-Watch without playing the stream it paused (a tile's channel or VOD goes full screen next). */
    fun leaveMulti() {
        if (stack.value.last() != Screen.MultiWatch) return
        connectionLimitAlert.value = null
        multiPickerOpen = false
        player.forgetResume()
        dropTiles()
        stack.value = leftMulti(stack.value)
    }

    /** Returns false at a root screen, so the activity can finish. */
    fun back(): Boolean {
        val top = stack.value.last()
        if (stack.value.size == 1) return false
        // Live full screen returns to the guide with the same stream still in the preview.
        if (top is Screen.Player && top.recordingId != null) {
            val p = player.player
            val at = p.currentPosition.takeIf { p.duration <= 0 || it < p.duration - 30_000 } ?: 0 // watched to the end: start over next time
            viewModelScope.launch { c.recordings.setPosition(top.recordingId, at) }
        }
        // #140: catch-up opened from the guide carries on in the preview until something else is picked.
        val keepCatchUp = top is Screen.Player && !top.live && top.recordingId == null && stack.value.getOrNull(stack.value.size - 2) == Screen.Live
        if (top is Screen.Player && !top.live && !keepCatchUp) player.stop()
        keptCatchUp = if (keepCatchUp) (top as Screen.Player) to player.playingUrl.value else null
        stack.value = stack.value.dropLast(1)
        if (top == Screen.MultiWatch) { connectionLimitAlert.value = null; multiPickerOpen = false; dropTiles(); player.toForeground() } // the stream it paused
        // A channel played from search: there is no preview to return to.
        if (top is Screen.Player && stack.value.last() == Screen.Search) player.stop()
        // Catch-up opened from live full screen: back to the live stream.
        if (top is Screen.Player && !top.live && (stack.value.last() as? Screen.Player)?.live == true) resumeLive()
        // Back from Settings on the first-run form: a restore there has added playlists, so go on to the guide (#37).
        if (top is Screen.Settings && stack.value == listOf(Screen.Setup())) viewModelScope.launch {
            if (c.providerRepository.activeProviderId.first() != null && stack.value == listOf(Screen.Setup())) done()
        }
        return true
    }

    /** #231: the catch-up still playing in the guide's preview after Back, and its link. */
    private var keptCatchUp: Pair<Screen.Player, String?>? = null

    /** The kept catch-up, if the player is still on it. */
    fun catchUpInPreview(): Boolean = keptCatchUp?.second?.let { it == player.playingUrl.value } == true

    /** True when historical catch-up, VOD, or a recording is playing (distinct from live TV preview). */
    fun isNonLivePlaybackActive(): Boolean =
        catchUpInPreview() || player.isVodPlaying || (stack.value.lastOrNull() as? Screen.Player)?.live == false

    /** Stops historical catch-up / VOD playback and clears stale catch-up preview state when navigating to Home. */
    fun stopNonLiveForHome() {
        val nonLive = isNonLivePlaybackActive()
        keptCatchUp = null
        if (nonLive) player.stop()
    }

    /** Back to the kept catch-up full screen (hold Back in the guide). */
    fun reopenCatchUp() { keptCatchUp?.takeIf { catchUpInPreview() }?.let { stack.value = stack.value + it.first } }

    /** Set by the activity: plays the live channel again (see [back]). */
    var resumeLive: () -> Unit = {}

    /** A blank [name] keeps the automatic one: the URL's host. */
    fun save(type: ProviderType, url: String, username: String, password: String, epgUrls: String, userAgent: String, editing: ProviderEntity? = null, name: String = "", contentOff: String = "",
             keyChecked: Boolean = false, alternativeServerConfirmed: Boolean = false, autoLinkStremioConsent: Boolean = false) {
        val dispatcharr = type == ProviderType.DISPATCHARR
        val isMatflixXtream = type == ProviderType.XTREAM
        val trimmed = when {
            isMatflixXtream -> when (val resolved = resolveMatflixXtreamServerUrl(editing, url, alternativeServerConfirmed)) {
                is XtreamServerResolution.Valid -> resolved.url
                XtreamServerResolution.InvalidHttpsUrl -> {
                    form.value = FormState(error = str(R.string.set_b_alt_server_invalid))
                    return
                }
                XtreamServerResolution.ConfirmationRequired -> {
                    form.value = FormState(error = str(R.string.set_b_alt_server_confirm_required))
                    return
                }
            }
            dispatcharr -> com.matflixtv.app.data.source.dispatcharrBase(url)
            else -> url.trim().trimEnd('/')
        }
        val effectiveName = if (isMatflixXtream) MatflixConfig.XTREAM_PLAYLIST_NAME else name.trim()
        val effectiveAgent = if (isMatflixXtream) "" else userAgent
        if (Uri.parse(trimmed).host.isNullOrEmpty()) {
            form.value = FormState(error = str(R.string.set_b_enter_full_url))
            return
        }
        if (type == ProviderType.STALKER && !com.matflixtv.app.data.source.isValidMac(username)) {
            form.value = FormState(error = str(R.string.set_b_enter_mac_pairs))
            return
        }
        val key = password.trim()
        if (dispatcharr && !keyChecked && key.isNotEmpty() && key != editing?.password) {
            // A new or changed key is tried once before saving; what was typed stays in the form if it fails.
            viewModelScope.launch {
                val access = com.matflixtv.app.data.source.DispatcharrApi(trimmed, key, c.http, c.json).check()
                if (access == com.matflixtv.app.data.source.DispatcharrAccess.OK) save(type, url, username, key, epgUrls, effectiveAgent, editing, effectiveName, contentOff, keyChecked = true)
                else form.value = FormState(keyAnyway = true, error = str(when (access) {
                    com.matflixtv.app.data.source.DispatcharrAccess.KEY_REFUSED -> R.string.dis_key_refused
                    com.matflixtv.app.data.source.DispatcharrAccess.NO_RECORDINGS -> R.string.dis_no_recordings
                    else -> R.string.dis_unreachable
                }))
            }
            return
        }
        val login = if (dispatcharr) null else username.trim().ifEmpty { null }?.let { if (type == ProviderType.STALKER) it.uppercase() else it }
        val pass = password.ifEmpty { null }
        val agent = effectiveAgent.trim().ifEmpty { null }
        if (editing != null) {
            saveEdit(editing, editing.copy(name = effectiveName.ifEmpty { Uri.parse(trimmed).host ?: editing.name }, url = trimmed, username = login, password = pass, userAgent = agent))
            return
        }
        val entity = ProviderEntity(
            name = effectiveName.ifEmpty { Uri.parse(trimmed).host!! }, type = type, url = trimmed,
            username = login, password = pass,
            userAgent = agent, streamFormat = StreamFormat.TS,
            epgOverrideUrls = epgUrls.split('\n', ',', ' ').map { it.trim() }.filter { it.isNotEmpty() },
            lastSync = null, contentOff = contentOff,
        )
        startImport(
            FormState(
                busy = true,
                load = LoadState.of(),
                name = entity.name,
                m3u = type == ProviderType.M3U,
                matflix = isMatflixXtream || MatflixConfig.isMatflixServer(trimmed),
                stremioAutoLinkConsent = isMatflixXtream && autoLinkStremioConsent,
            ),
        ) { show ->
            var addResult: com.matflixtv.app.data.repo.AddProviderResult? = null
            try {
                val res = withContext(NonCancellable) { c.providerRepository.addOrUpdate(entity) } // cancelled inside, it would be added with no id to undo
                addResult = res
                val id = res.id
                var missing: String? = null
                val r = try { c.providerRepository.syncNow(id, onStage = { s -> show { it.copy(load = it.load?.after(s, System.currentTimeMillis())) } }) }
                catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    // The channels are in and only movies or series failed (a huge or rate-limited portal): keep them rather than throw it all away.
                    val channels = c.db.channelDao().count(id)
                    if (channels == 0) throw e
                    val movies = c.db.movieDao().countForProvider(id)
                    val series = c.db.seriesDao().countForProvider(id)
                    android.util.Log.w("AppViewModel", "Add ${type.name} playlist: only partly loaded (${e::class.simpleName}, channels=$channels, movies=$movies, series=$series)")
                    missing = str(R.string.set_b_partly_loaded, e.uiText(getApplication()) ?: e::class.simpleName ?: "")
                    com.matflixtv.app.data.repo.SyncResult(0, channels, movies, series, 0)
                }
                val countries = c.db.categoryDao().liveCountryCounts(id)
                currentCoroutineContext().ensureActive() // cancelled at the very end: removed, not half kept
                c.providerRepository.setActive(id)
                hasProvider = true
                EpgRefreshWorker.runNow(getApplication())
                val stremioEligible = shouldOfferOnboardingStremio(FormJob.ADD, isInitialSetup(), hasLinkedStremioAccount(c.db.providerDao().all()))
                show { it.copy(busy = false, load = null, result = r, countries = countries, providerId = id, notice = missing, stremioEligible = stremioEligible) }
                if (countries.size < 2) chooseCountries(null)
            } catch (e: Exception) {
                // Cancelled or failed: undo only newly inserted providers; restore previous details if an existing account was updated in place.
                withContext(NonCancellable) {
                    addResult?.let { res ->
                        if (res.createdNew) c.providerRepository.remove(res.id)
                        else res.previous?.let { c.providerRepository.update(it) }
                    }
                }
                currentCoroutineContext().ensureActive() // cancelled: nothing to say (a timeout inside the import is an error, though)
                val connFailed = isMatflixXtream && isXtreamConnectionFailure(e)
                // Never log credentials or query-bearing URLs.
                android.util.Log.w("AppViewModel", "Add ${type.name} playlist failed (${e::class.simpleName}, connectionFailure=$connFailed)")
                show { FormState(error = loadError(e), connectionFailure = connFailed) }
            }
        }
    }

    /** The form is left for the welcome screen or a connection error prompt is dismissed. */
    fun clearError() { if (form.value.error != null || form.value.connectionFailure) form.value = FormState() }

    private var importJob: Job? = null
    /** Which import the form shows: one cancelled may still report for a moment. */
    @Volatile private var importRun = 0

    private fun startImport(start: FormState, work: suspend (show: ((FormState) -> FormState) -> Unit) -> Unit) {
        val run = ++importRun
        form.value = start
        importJob = viewModelScope.launch { work { change -> form.update { if (run == importRun) change(it) else it } } }
    }

    /** The loading screen's Cancel / Back: an add is undone; an edit goes on in the background. */
    fun leaveImport() {
        if (form.value.job == FormJob.EDIT) { back(); return }
        importRun++
        importJob?.cancel()
        // Already added, looking for well-known channels: only that is skipped.
        form.value = if (form.value.result != null) form.value.copy(busy = false, load = null, stremioOffer = form.value.stremioEligible) else FormState(job = form.value.job)
    }

    /** The new playlist's countries to show (null = as they are), [matchTv] = also the "Match TV language" setting, for categories added later; then its well-known channels. Only changed ones are written, so a category hidden by a rule stays hidden. */
    fun chooseCountries(shown: Set<String?>?, matchTv: Boolean = false) {
        val s = form.value
        val id = s.providerId ?: return
        val changed = s.countries.orEmpty().filter { shown != null && it.hidden == it.country in shown }
        startImport(s.copy(countries = null, busy = true, load = LoadState.popular(System.currentTimeMillis()))) { show ->
            withContext(NonCancellable) {
                if (matchTv) c.settings.update { it.copy(matchTvLanguage = true) }
                for (hide in listOf(true, false)) {
                    val cs = changed.filter { it.hidden != hide }.map { it.country }
                    cs.filterNotNull().takeIf { it.isNotEmpty() }?.let { c.db.categoryDao().setHiddenForCountriesOfKind(id, com.matflixtv.app.data.model.Kind.LIVE, it, hide) }
                    if (null in cs) c.db.categoryDao().setHiddenForNoCountryOfKind(id, com.matflixtv.app.data.model.Kind.LIVE, hide)
                }
            }
            val popular = if (s.result?.channels == 0) emptyList() else popularIn(id)
            val eligible = shouldOfferOnboardingStremio(s.job, isInitialSetup(), hasLinkedStremioAccount(c.db.providerDao().all()))
            show {
                it.copy(
                    busy = false,
                    load = null,
                    popular = popular.ifEmpty { null },
                    stremioEligible = eligible,
                    stremioOffer = popular.isEmpty() && eligible,
                )
            }
        }
    }

    /** First run only (cancelling removes every playlist): restores [b] with the loading screen. */
    fun restoreBackup(b: com.matflixtv.app.data.backup.Backup, logins: Map<Int, Pair<String, String>>, message: (Exception) -> String) = firstRunImport(FormJob.RESTORE) { onPlaylist, onStage ->
        val r = c.backup.restore(b, logins, { false }, message, onPlaylist, onStage, after = { c.epgMatcher.rematch(it) })
        EpgRefreshWorker.runNow(getApplication())
        val failed = r.failed.takeIf { it.isNotEmpty() }?.let { str(R.string.set_b_not_copied, it.joinToString()) }
        listOfNotNull(failed, str(R.string.pl_media_servers)).joinToString("\n") to failed
    }

    /** First run only: this box was just paired; copies its master with the loading screen. */
    fun followMaster() = firstRunImport(FormJob.FOLLOW) { onPlaylist, onStage ->
        c.sync.pull(force = true, onPlaylist, onStage)
        c.sync.problem.value.let { it to it }
    }

    /** [work] gives the summary's notice and, for when nothing was added, the error. */
    private fun firstRunImport(job: FormJob, work: suspend (onPlaylist: (com.matflixtv.app.data.backup.BPlaylist) -> Unit, onStage: (com.matflixtv.app.data.repo.SyncStage) -> Unit) -> Pair<String?, String?>) =
        startImport(FormState(busy = true, load = LoadState.of(), job = job)) { show ->
            val counts = java.util.concurrent.ConcurrentHashMap<com.matflixtv.app.data.model.Kind, Int>()
            suspend fun undo() = withContext(NonCancellable) {
                c.db.providerDao().ids().forEach { c.providerRepository.remove(it) }
                if (job == FormJob.FOLLOW) c.sync.setRole(com.matflixtv.app.data.sync.SyncRole.OFF)
            }
            try {
                val (notice, error) = work({ p -> show { it.copy(name = p.name, m3u = p.type == ProviderType.M3U.name, matflix = p.type == ProviderType.XTREAM.name || MatflixConfig.isMatflixServer(p.url), load = LoadState.of()) } }, { s ->
                    if (s is com.matflixtv.app.data.repo.SyncStage.Loaded) counts.merge(s.kind, s.items ?: 0, Int::plus)
                    show { it.copy(load = it.load?.after(s, System.currentTimeMillis())) }
                })
                currentCoroutineContext().ensureActive()
                if (counts.isEmpty()) { // no playlist loaded (a wrong login): back to the page, with nothing half added
                    undo()
                    show { FormState(error = error ?: str(R.string.pl_nothing_added), job = job) }
                } else {
                    hasProvider = true
                    fun n(k: com.matflixtv.app.data.model.Kind) = counts[k] ?: 0
                    show { it.copy(busy = false, load = null, notice = notice, result = com.matflixtv.app.data.repo.SyncResult(0, n(com.matflixtv.app.data.model.Kind.LIVE),
                        n(com.matflixtv.app.data.model.Kind.MOVIE), n(com.matflixtv.app.data.model.Kind.SERIES), 0, 0)) }
                }
            } catch (e: Exception) {
                undo()
                currentCoroutineContext().ensureActive()
                android.util.Log.w("AppViewModel", "First run $job failed", e)
                show { FormState(error = loadError(e), job = job) }
            }
        }

    /** Well-known channels of a new playlist; a failure only means nothing to pick from. */
    private suspend fun popularIn(providerId: Long) = try {
        withContext(Dispatchers.Default) {
            val table = com.matflixtv.app.data.catalogue.parsePopular(getApplication<Application>().assets.open("popular_channels.txt").bufferedReader().use { it.readText() })
            com.matflixtv.app.data.catalogue.findPopular(c.db.channelDao().popularRows(providerId), table, com.matflixtv.app.data.catalogue.tvCountry())
        }
    } catch (e: CancellationException) { throw e } catch (e: Exception) {
        android.util.Log.w("AppViewModel", "Popular channels failed", e); emptyList()
    }

    /** The favourites picked for a new playlist, in the order shown (Favourites lists the newest first). */
    fun pickFavourites(channels: List<Long>) {
        val current = form.value
        val p = current.providerId ?: return
        form.value = current.copy(popular = null, favourites = channels.size, stremioOffer = current.stremioEligible)
        pendingFavouritesJob = viewModelScope.launch {
            val now = System.currentTimeMillis()
            c.db.favouriteDao().addAll(channels.mapIndexed { i, id -> com.matflixtv.app.data.db.FavouriteEntity(p, com.matflixtv.app.data.model.Kind.LIVE, id, now - i) })
        }
    }

    private fun isInitialSetup(): Boolean = stack.value.size == 1 && stack.value.single() == Screen.Setup(null)

    /** Skips the optional Stremio step and proceeds to the setup completion summary. */
    fun skipStremioOnboarding() {
        form.update { it.copy(stremioOffer = false, stremioEligible = false) }
    }

    /** Completes onboarding immediately after linking Stremio, preserving the primary IPTV playlist as active. */
    fun completeStremioOnboarding() {
        finishSetup(primaryProviderId = form.value.providerId)
    }

    /** Saves the edit and re-syncs with it; if the playlist no longer loads, the old details are put back. A new name alone needs no sync. */
    private fun saveEdit(old: ProviderEntity, new: ProviderEntity) {
        if (new.name != old.name && new == old.copy(name = new.name)) {
            viewModelScope.launch { c.providerRepository.update(new); if (stack.value.last() is Screen.Setup) back() }
            return
        }
        val guide = settings.value.epgUpdateOnPlaylistChange
        val accountChanged = old.type == ProviderType.XTREAM && new.type == ProviderType.XTREAM &&
            com.matflixtv.app.data.subscription.classifyAccountContinuity(
                previousUsername = old.username,
                previousServerKey = old.url,
                newUsername = new.username,
                newServerKey = new.url,
            ) == com.matflixtv.app.data.subscription.AccountContinuity.ACCOUNT_CHANGED
        val credentialsChanged = old.type == ProviderType.XTREAM && new.type == ProviderType.XTREAM && (
            old.username != new.username ||
                old.password != new.password ||
                MatflixConfig.normalizeUrl(old.url) != MatflixConfig.normalizeUrl(new.url)
            )
        startImport(FormState(busy = true, load = LoadState.of(), job = FormJob.EDIT, name = new.name, m3u = new.type == ProviderType.M3U, matflix = new.type == ProviderType.XTREAM || MatflixConfig.isMatflixServer(new.url), guide = guide)) { show ->
            val duplicate = c.providerRepository.findXtreamDuplicate(new, excludingId = old.id)
            if (duplicate != null) {
                show { FormState(error = str(R.string.set_b_duplicate_account, duplicate.name), job = FormJob.EDIT) }
                return@startImport
            }
            if (accountChanged) {
                c.subscriptions.beginAccountEdit(new.id, new.username, new.url)
            }
            c.providerRepository.update(new)
            try {
                val r = c.providerRepository.syncNow(new.id, onStage = { s -> show { it.copy(load = it.load?.after(s, System.currentTimeMillis())) } })
                if (credentialsChanged) {
                    // Never send newly edited playlist credentials to Stremio automatically; require explicit confirmation.
                    c.stremioSession.invalidateAutoAssociationForPlaylist(new.id)
                }
                if (accountChanged && subscriptionPrompt.value?.providerId == new.id) {
                    subscriptionPrompt.value = null
                    subscriptionDialogStatus.value = null
                }
                show { it.copy(busy = false, load = null, result = r) }
                // Not waited for (seconds on a big playlist, with every line ticked), and its failure isn't the edit's.
                viewModelScope.launch {
                    try { c.epgMatcher.rematch(new.id) } catch (e: CancellationException) { throw e } catch (e: Exception) { android.util.Log.w("AppViewModel", "Guide match after an edit failed", e) }
                    if (guide) EpgRefreshWorker.runNow(getApplication())
                }
            } catch (e: Exception) {
                withContext(NonCancellable) {
                    if (accountChanged) {
                        c.subscriptions.rollbackAccountEdit(old.id, old.username, old.url)
                    }
                    c.providerRepository.update(old)
                }
                android.util.Log.w("AppViewModel", "Edit ${new.type.name} playlist failed", e)
                show { FormState(error = loadError(e) + str(R.string.set_b_not_saved), job = FormJob.EDIT) }
            }
        }
    }

    private fun loadError(e: Exception) = when (e) {
        is XtreamAuthException -> str(R.string.set_b_login_failed, e.uiText(getApplication()) ?: "")
        is com.matflixtv.app.data.source.StalkerException -> str(R.string.set_b_portal_login_failed, e.uiText(getApplication()) ?: "")
        else -> str(R.string.set_b_load_failed, e.uiText(getApplication()) ?: e::class.simpleName ?: "")
    }


    /** Deleting the active playlist restarts at Live on the next one, or at first-run setup if none is left. */
    fun deletePlaylist(id: Long) {
        viewModelScope.launch {
            val wasActive = c.providerRepository.activeProviderId.first() == id
            if (wasActive) player.stop()
            c.providerRepository.remove(id)
            c.settings.update { s -> if (id in s.lastGuideCategories) s.copy(lastGuideCategories = s.lastGuideCategories - id) else s }
            c.subscriptions.removeProvider(id)
            c.stremioSession.clearAccountData(id)
            c.stremioSession.invalidateAutoAssociationForPlaylist(id)
            c.clearStremioCaches()
            if (subscriptionPrompt.value?.providerId == id) {
                subscriptionPrompt.value = null
                subscriptionDialogStatus.value = null
            }
            c.logoPack.remove(id) // its unpacked pack folder
            c.logos.pruneCustom() // hand-picked logos of its channels
            hasProvider = c.providerRepository.activeProviderId.first() != null
            if (wasActive) {
                importRun++
                form.value = FormState() // first-run setup must not show the last add/edit result
                stack.value = startStack(hasProvider, settings.value, lastChannelExists = false)
                tab.value = if (stack.value == listOf(Screen.Home)) Tab.HOME else Tab.LIVE
            }
        }
    }

    // --- Subscription expiry reminders, expired alerts, and renewal confirmations ---

    val subscriptionPrompt = MutableStateFlow<com.matflixtv.app.data.subscription.SubscriptionPrompt?>(null)
    val subscriptionCheckingIds: StateFlow<Set<Long>> get() = c.subscriptions.checkingIds
    val subscriptionDialogStatus = MutableStateFlow<String?>(null)
    val subscriptionAccounts: StateFlow<Map<Long, com.matflixtv.app.data.subscription.CachedSubscription>> =
        c.subscriptions.accounts.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())
    val subscriptionPendingRenewals: StateFlow<Map<Long, com.matflixtv.app.data.subscription.PendingRenewalNotification>> =
        c.subscriptions.pendingRenewals.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /**
     * Evaluates locally cached subscription status to determine if a reminder, expiry alert, or renewal
     * confirmation should be shown on [top]. Makes zero network calls and never interrupts fullscreen playback.
     * Also revalidates any currently displayed prompt so obsolete expiry warnings or outdated renewals
     * are dismissed or replaced immediately when newer cached information arrives.
     */
    fun evaluateSubscriptionPrompt(top: Screen) {
        if (!com.matflixtv.app.ui.subscription.isSubscriptionPromptAllowedScreen(top)) return
        viewModelScope.launch {
            val xtream = c.db.providerDao().all().filter { it.type == ProviderType.XTREAM }
            val next = c.subscriptions.nextPrompt(xtream)
            val current = subscriptionPrompt.value
            if (current != next) {
                subscriptionDialogStatus.value = null
                subscriptionPrompt.value = next
            }
        }
    }

    fun dismissSubscriptionPrompt(prompt: com.matflixtv.app.data.subscription.SubscriptionPrompt) {
        if (subscriptionPrompt.value == prompt) {
            subscriptionDialogStatus.value = null
            subscriptionPrompt.value = null
        }
        viewModelScope.launch {
            c.subscriptions.acknowledgePrompt(prompt)
            // After dismissing one prompt, check if another playlist (or a newer renewal) has a pending prompt.
            val top = stack.value.lastOrNull() ?: return@launch
            if (com.matflixtv.app.ui.subscription.isSubscriptionPromptAllowedScreen(top)) {
                val xtream = c.db.providerDao().all().filter { it.type == ProviderType.XTREAM }
                val next = c.subscriptions.nextPrompt(xtream)
                if (subscriptionPrompt.value == null && next != null) {
                    subscriptionPrompt.value = next
                }
            }
        }
    }

    /** Triggered by "Check Subscription" inside the Expired Subscription dialogue: reuses lightweight player_api.php recheck. */
    fun recheckExpiredSubscription(prompt: com.matflixtv.app.data.subscription.SubscriptionPrompt.Expired) {
        subscriptionDialogStatus.value = null
        viewModelScope.launch {
            val provider = c.db.providerDao().get(prompt.providerId) ?: run {
                subscriptionPrompt.value = null
                return@launch
            }
            when (val res = c.subscriptions.recheck(provider)) {
                is com.matflixtv.app.data.subscription.RecheckResult.Success -> {
                    if (res.renewal != null) {
                        subscriptionDialogStatus.value = null
                        subscriptionPrompt.value = com.matflixtv.app.data.subscription.SubscriptionPrompt.Renewed(res.renewal)
                    } else if (res.cached.hasConfirmedActiveAccess(System.currentTimeMillis())) {
                        subscriptionDialogStatus.value = null
                        subscriptionPrompt.value = null
                    } else {
                        subscriptionDialogStatus.value = str(R.string.sub_still_expired)
                    }
                }
                is com.matflixtv.app.data.subscription.RecheckResult.Failure -> {
                    subscriptionDialogStatus.value = res.message
                }
            }
        }
    }

    /** Switches the active playlist and restarts at its Live guide (the Live/VOD/search screens follow the active id). */
    fun usePlaylist(id: Long) {
        viewModelScope.launch {
            player.stop()
            c.providerRepository.setActive(id) // stays in Settings: the playlist page's switch shows it took
        }
    }

    fun done() = finishSetup(primaryProviderId = null)

    internal fun finishSetup(primaryProviderId: Long? = null) {
        if (finishingSetup) return
        finishingSetup = true
        val persistJob = pendingFavouritesJob
        val targetProviderId = primaryProviderId ?: form.value.providerId
        val firstSetup = stack.value.size == 1 && stack.value.single() is Screen.Setup
        importRun++
        viewModelScope.launch {
            try {
                persistJob?.join()
                if (targetProviderId != null) {
                    c.providerRepository.setActive(targetProviderId)
                }
                startChannel.value = null
                player.stop()
                form.value = FormState()
                val currentSettings = c.settings.settings.first()
                val (destTab, destStack) = setupCompleteDestination(isFirstSetup = firstSetup, settings = currentSettings)
                tab.value = destTab
                stack.value = destStack
            } finally {
                finishingSetup = false
            }
        }
    }

}

/** Four tiles: more is beyond most TV boxes' video decoders. */
const val MULTI_MAX = 4

/** [ch] added to Multi-Watch's [list] once; a fifth replaces the last. */
internal fun withMulti(list: List<com.matflixtv.app.data.db.ChannelEntity>, ch: com.matflixtv.app.data.db.ChannelEntity) =
    if (list.any { it.id == ch.id }) list else (if (list.size >= MULTI_MAX) list.dropLast(1) else list) + ch

/** Multi-Watch closed for a tile's channel full screen: opened from live full screen, that goes too (Back = the guide, not a stale player). */
internal fun leftMulti(stack: List<Screen>): List<Screen> = stack.dropLast(1).let { s -> if ((s.last() as? Screen.Player)?.live == true && s.size > 1) s.dropLast(1) else s }
