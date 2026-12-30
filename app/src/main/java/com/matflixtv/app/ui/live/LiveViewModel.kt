package com.matflixtv.app.ui.live

import com.matflixtv.app.ui.hasCatchUp
import com.matflixtv.app.data.settings.encodeChannelDelays
import com.matflixtv.app.R

import com.matflixtv.app.data.db.EpgChannelEntity
import com.matflixtv.app.data.epg.SourceChannel
import com.matflixtv.app.data.db.ProgrammeEntity
import com.matflixtv.app.data.epg.sourceChannelChoices
import com.matflixtv.app.data.catalogue.displayName
import com.matflixtv.app.data.db.login

import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import android.app.Application
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import com.matflixtv.app.data.parental.parentalLocked
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import androidx.room.withTransaction
import com.matflixtv.app.IptvApp
import com.matflixtv.app.data.catalogue.parseStripList
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.EpgLinkEntity
import com.matflixtv.app.data.catalogue.isHeaderChannel
import com.matflixtv.app.data.epg.guideDonors
import com.matflixtv.app.data.epg.guideSiblings
import com.matflixtv.app.data.db.CustomGroupEntity
import com.matflixtv.app.data.db.FavouriteEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.repo.GuideProgramme
import com.matflixtv.app.data.repo.CategoryRepository
import com.matflixtv.app.data.repo.GuideRepository
import com.matflixtv.app.data.repo.eventTitle
import com.matflixtv.app.data.repo.nameGuideTitle
import com.matflixtv.app.data.repo.RailEntry
import com.matflixtv.app.data.repo.RailItem
import com.matflixtv.app.data.repo.RailRepository
import com.matflixtv.app.data.repo.ChannelSort
import com.matflixtv.app.data.db.SortBy
import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.data.settings.LogoKind

data class RailCategory(val category: CategoryEntity, val count: Int)

/** Where the guide list was scrolled when it was left, so coming back from full screen doesn't move it. */
data class GuidePos(val channelId: Long?, val index: Int, val offset: Int)

/** Resolved Continue Watching · Catch-up item backed by a persisted [com.matflixtv.app.data.db.CatchUpProgressEntity]. */
data class CatchUpContinueItem(
    val progress: com.matflixtv.app.data.db.CatchUpProgressEntity,
    val channel: ChannelEntity,
    val donor: ChannelEntity,
    val programme: GuideProgramme,
)

/** True when a catch-up programme still falls inside the donor channel's rolling archive window. */
internal fun isCatchUpWithinArchive(
    programmeStart: Long,
    programmeStop: Long,
    archiveDays: Int,
    nowMs: Long,
): Boolean {
    if (archiveDays <= 0 || programmeStop <= programmeStart) return false
    val archiveCutoff = nowMs - archiveDays * 86_400_000L
    return programmeStart >= archiveCutoff && programmeStart <= nowMs
}


@OptIn(ExperimentalCoroutinesApi::class)
class LiveViewModel(app: Application) : AndroidViewModel(app) {
    private val c = (app as IptvApp).container
    private val guide = GuideRepository(c.db) { ch ->
        val s = c.settings.settings.first() // not the properties below: this can run while the view model is still being built
        val name = ch.displayName(com.matflixtv.app.data.catalogue.channelStrip(c.db.providerDao().get(ch.providerId)?.nameStrip, s.removeNameSymbols, s.capitaliseNames))
        if (nameGuideKey(ch) in s.nameGuideChannels) nameGuideTitle(name) else if (s.nameGuideAuto) eventTitle(name) else null
    }
    private val railRepo = RailRepository(
        c.db,
        c.settings.settings.map { it.favouritesPerPlaylist }.distinctUntilChanged(),
        c.settings.settings.map { it.autoLinkCatchUp }.distinctUntilChanged(),
    )
    val player get() = c.playerManager

    private val provider: StateFlow<ProviderEntity?> = c.providerRepository.activeProviderId
        .flatMapLatest { id -> id?.let { c.db.providerDao().observe(it) } ?: flowOf(null) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Name clean-up list of the active playlist; edits in Settings show up in the guide at once. */
    val strip: StateFlow<List<String>> = combine(provider, c.settings.settings.map { it.removeNameSymbols to it.capitaliseNames }.distinctUntilChanged()) { p, (sym, caps) ->
        com.matflixtv.app.data.catalogue.channelStrip(p?.nameStrip, sym, caps) }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Playlist names by id: the player (#105) names the playing channel's, which needn't be the active one. */
    val playlistNames: StateFlow<Map<Long, String>> = c.db.providerDao().observeAll().map { l -> l.associate { it.id to it.name } }
        .distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())
    /** The guide's playlist (#106). */
    val playlistName: StateFlow<String?> = provider.map { it?.name }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // Keyed on the id only: the provider row also changes on every sync (lastSync) and name-strip edit.
    private val providerId = provider.map { it?.id }.distinctUntilChanged().filterNotNull()

    /** Cached automatic catch-up donor archive days by channel id for the active playlist (empty when setting is Off). */
    val linkedCatchUpDays: StateFlow<Map<Long, Int>> = combine(
        providerId,
        c.settings.settings.map { it.autoLinkCatchUp }.distinctUntilChanged(),
    ) { p, enabled -> p to enabled }
        .flatMapLatest { (p, enabled) ->
            if (!enabled) flowOf(emptyMap())
            else c.db.catchUpLinkDao().observeByProvider(p).map { rows -> rows.associate { it.channelId to it.donorArchiveDays } }
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    init {
        viewModelScope.launch {
            combine(providerId, c.settings.settings.map { it.autoLinkCatchUp }.distinctUntilChanged()) { p, on -> p to on }
                .distinctUntilChanged()
                .collect { (p, on) ->
                    if (on) {
                        runCatching { c.catchUpLinker.ensureLinked(p) }
                    }
                }
        }
    }

    /** The active playlist with the #132 "Your categories in every playlist" switch. */
    private fun globalGroupsOf(p: kotlinx.coroutines.flow.Flow<Long>) = combine(p, c.settings.settings.map { it.globalGroups }.distinctUntilChanged()) { id, g -> id to g }

    // Counts are observed too: a background re-sync can add categories while the guide is open.
    /** Null until first loaded, so the guide can tell "everything hidden" from "not loaded yet". */
    // #178: the Catch-up category can be switched off; Celestial Q keeps it, as its Catch-Up TV page is that entry.
    /** The automatic guide's categories; null = switched off. */
    private val autoGenres: kotlinx.coroutines.flow.Flow<List<RailItem>?> = combine(providerId, c.settings.settings.map { it.autoGuideCountry.takeIf { _ -> it.autoGuide } }.distinctUntilChanged(), ::Pair)
        .flatMapLatest { (p, country) -> if (country == null) flowOf(null) else railRepo.autoGuide(p, country) }

    val rail: StateFlow<List<RailItem>?> = combine(globalGroupsOf(providerId).flatMapLatest { (p, g) -> railRepo.rail(p, g) }, autoGenres, c.settings.settings.map { listOf(it.showRecent, it.catchUpOn, it.categoriesAz, it.genreGroups, it.showCatchUpCategory || it.theme == com.matflixtv.app.data.settings.ThemeId.CELESTIAL_Q) }.distinctUntilChanged()) { r, auto, (recent, catchUp, az, genres, catchUpEntry) ->
        r.filter { (recent || it.entry != RailEntry.Recent) && (catchUp && catchUpEntry || it.entry != RailEntry.CatchUp) }
            .let { if (az) com.matflixtv.app.data.repo.providerCategoriesAz(it) else it }
            .let { if (auto != null) com.matflixtv.app.data.repo.withAutoGenres(it, auto) else if (genres) com.matflixtv.app.data.repo.withGenres(it) else it }
    }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val entry = MutableStateFlow<RailEntry?>(null)

    /** False when the playlist has no live channels at all: then "all categories hidden" would be wrong. */
    val hasChannels: StateFlow<Boolean> = providerId.flatMapLatest { c.db.channelDao().anyIn(it) }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)
    /** The rail's sections for the other playlists (Live on), and which are opened (this session only). */
    val otherPlaylists: StateFlow<List<com.matflixtv.app.data.repo.OtherPlaylist>> =
        combine(com.matflixtv.app.data.repo.otherPlaylists(c.db, c.providerRepository.activeProviderId, flowOf(Kind.LIVE), c.settings.settings.map { it.playlistOrder }.distinctUntilChanged()), c.settings.settings.map { it.categoriesAz }.distinctUntilChanged()) { o, az ->
            if (az) o.map { p -> p.copy(categories = p.categories.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.first.name })) } else o
        }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList()) // only while a rail shows: counts re-run on every sync write
    val expandedPlaylists = MutableStateFlow<Set<Long>>(emptySet())
    /** #108: the active playlist's section closed in the live category list (this session only). */
    val activeCollapsed = MutableStateFlow(false)
    /** The rail entry to open once the playlist switched to by [usePlaylistAt] has loaded its rail. */
    private var pendingEntryKey: String? = null
    /** Tracks whether [entry] came from a temporary loading fallback, preferred default, or explicit selection. */
    private var selectionOrigin = GuideSelectionOrigin.NONE
    private var selectionProviderId: Long? = null

    /** Makes [providerId] the active playlist (as Settings › Use this playlist does) and opens its live category [categoryId]. */
    fun usePlaylistAt(providerId: Long, categoryId: Long?) {
        // #119: what's playing keeps playing (and stays the previewed channel) while the other playlist is browsed.
        val key = categoryId?.let { "c$it" }
        if (provider.value?.id == providerId) {
            if (key != null) {
                val match = rail.value?.firstOrNull { it.entry.key == key }?.entry
                if (match != null) {
                    pendingEntryKey = null
                    select(match)
                } else {
                    pendingEntryKey = key
                }
            }
            return
        }
        resetForPlaylistSwitch(providerId)
        pendingEntryKey = key
        viewModelScope.launch { c.providerRepository.setActive(providerId) }
    }

    /** The selected entry's channels tagged with its key, so the guide can tell a stale list from the new one. */
    // Keyed on the provider too: "fav" is the same key in every playlist.
    private val hideHeaders = c.settings.settings.map { it.hideHeaderChannels }.distinctUntilChanged()

    /** How the selected entry is sorted (Sort by); a channel moves only in a Manual one. */
    val selectedSort: StateFlow<SortBy> = combine(providerId, entry) { p, e -> p to e }
        .flatMapLatest { (p, e) -> if (e == null) flowOf(SortBy.PLAYLIST) else ChannelSort.observe(c.db, c.settings, p, e) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, SortBy.PLAYLIST)

    val listing: StateFlow<Pair<String?, List<ChannelEntity>>> = combine(providerId, entry, selectedSort) { p, e, by -> Triple(p, e, by) }
        .distinctUntilChangedBy { (p, e, by) -> Triple(p, e?.key, by) }
        .flatMapLatest { (p, e, by) ->
            if (e == null) flowOf(null to emptyList())
            else combine(railRepo.channels(p, e), hideHeaders, strip) { list, hide, s ->
                e.key to ChannelSort.sorted(if (hide) list.filterNot { isHeaderChannel(it.name) } else list, by, s)
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null to emptyList())

    /** For the Sort by menu: how [e] is sorted, following changes. */
    fun sortOf(e: RailEntry): kotlinx.coroutines.flow.Flow<SortBy> = providerId.flatMapLatest { ChannelSort.observe(c.db, c.settings, it, e) }

    fun setSort(e: RailEntry, by: SortBy) {
        viewModelScope.launch { moveLock.withLock { ChannelSort.set(c.db, c.settings, providerId.first(), e, by, strip.value) } }
    }

    val channels: StateFlow<List<ChannelEntity>> = listing.map { it.second }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Ticks every 30s for the "now" line and progress bars. */
    val now: StateFlow<Long> = flow { while (true) { emit(System.currentTimeMillis()); delay(30_000) } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, System.currentTimeMillis())

    /** Half-hours the guide is scrolled forward from the current half-hour. */
    val timeShift = MutableStateFlow(0)

    val windowStart: StateFlow<Long> = combine(now.map { Timeline.windowStart(it) }.distinctUntilChanged(), timeShift) { w, s ->
        w + s * HALF_HOUR
    }.stateIn(viewModelScope, SharingStarted.Eagerly, Timeline.windowStart(System.currentTimeMillis()))

    /** Covers the visible window and "now" (for the hero) even when scrolled forward. */
    // observeGuideVersion counts links; replacing one channel's link doesn't change it, so Use guide from… bumps this.
    private val guideBump = MutableStateFlow(0)
    /** True while the cursor is on a past programme of a catch-up channel (Left held on now). */
    val inPast = MutableStateFlow(false)


    val programmes: StateFlow<Map<Long, List<GuideProgramme>>> =
        combine(channels, windowStart, c.db.epgDao().observeGuideVersion(), guideBump, inPast) { ch, w, _, _, past -> Triple(ch, w, past) } // reload after an EPG import
        .mapLatest { (ch, w, past) ->
            if (provider.value == null) return@mapLatest emptyMap()
            // In the past, both Left and Right need buffered programmes outside the visible window so consecutive
            // page transitions never run out of guide entries and prematurely reset to now.
            val nowMs = System.currentTimeMillis()
            val from = minOf(w, nowMs) - if (past) 6 * 3_600_000L else 0L
            val to = w + WINDOW + if (past) 6 * 3_600_000L else 2 * 3_600_000L
            guide.programmes(ch, from, to)
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    init {
        // Keep a scrolled or historical timeline pinned to the same timestamp if the clock crosses a half-hour mark.
        var prevBase = Timeline.windowStart(System.currentTimeMillis())
        viewModelScope.launch {
            now.map { Timeline.windowStart(it) }.distinctUntilChanged().drop(1).collect { newBase ->
                val delta = ((newBase - prevBase) / HALF_HOUR).toInt()
                prevBase = newBase
                if (delta != 0 && (inPast.value || cursor.value != null)) {
                    timeShift.value -= delta
                }
            }
        }
    }

    val focused = MutableStateFlow<ChannelEntity?>(null)

    val settings: StateFlow<AppSettings> = c.settings.settings.stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())
    val guideUpdating: StateFlow<Boolean> = com.matflixtv.app.work.EpgRefreshWorker.updating(app).stateIn(viewModelScope, SharingStarted.Eagerly, false)
    /** #162: the running guide update's stage, for "Update now" and the guide's status line. */
    val guideProgress: StateFlow<com.matflixtv.app.work.GuideProgress?> = com.matflixtv.app.work.EpgRefreshWorker.progress(app).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val guideWaiting: StateFlow<Long?> = com.matflixtv.app.work.EpgRefreshWorker.waiting(app).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val logoSource: StateFlow<List<LogoKind>> = c.settings.settings.map { it.logoOrder }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings().logoOrder)

    private val previewed = MutableStateFlow<ChannelEntity?>(null)
    /** The link [previewed] plays: its own, or one of the channels merged into it. */
    private val previewedUrl = MutableStateFlow<String?>(null)
    private var playingSource = 0L
    val playingSourceId get() = playingSource
    suspend fun mergedSources(head: ChannelEntity) = com.matflixtv.app.data.repo.ChannelMerge.sources(c.db.channelDao(), head)

    /** #221: when the sleep timer runs out live TV stops, so the box's own screensaver and standby take over. */
    val sleepAt = MutableStateFlow<Long?>(null)
    private var sleepJob: kotlinx.coroutines.Job? = null
    fun setSleep(minutes: Int?) {
        sleepJob?.cancel()
        sleepAt.value = minutes?.let { System.currentTimeMillis() + it * 60_000L }
        if (minutes != null) sleepJob = viewModelScope.launch {
            delay(minutes * 60_000L - 60_000L)
            android.widget.Toast.makeText(getApplication(), R.string.live_sleep_warning, android.widget.Toast.LENGTH_LONG).show()
            delay(60_000L)
            sleepAt.value = null
            player.stop()
        }
    }
    init {
        // #189: a merged channel whose source can't be played moves on to its next source.
        player.giveUp = {
            val ch = previewed.value
            ch != null && ch.mergeHead && player.currentUrl == previewedUrl.value &&
                com.matflixtv.app.data.repo.ChannelMerge.markFailed(ch.id, playingSource).also { if (it) preview(ch, ask = false) }
        }
    }

    init {
        viewModelScope.launch {
            player.formats.collect { f ->
                val url = previewedUrl.value ?: return@collect
                if (previewed.value?.mergeHead == true && player.currentUrl == url) f.height?.let { com.matflixtv.app.data.repo.ChannelMerge.learn(url, it, Math.round(f.frameRate ?: f.measuredFrameRate ?: 0f)) }
            }
        }
    }

    /** The channel the player is actively showing; cleared immediately when the player stops or plays something else (e.g. VOD). */
    val previewingChannel: StateFlow<ChannelEntity?> = combine(previewed, previewedUrl, player.playingUrl) { ch, u, url ->
        ch?.takeIf { u != null && u == url }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The channel ID the player is showing; cleared when the player stops or plays something else (a movie). */
    val previewingId: StateFlow<Long?> = previewingChannel.map { it?.id }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The channel the guide's preview is playing, or null. */
    val previewing: ChannelEntity? get() = previewingChannel.value

    /** True when [ch] is already loaded in the shared live player and can transfer to full screen without reloading or reconnecting. */
    fun isActivelyPlaying(ch: ChannelEntity): Boolean =
        previewingChannel.value?.id == ch.id && player.canTransferLiveSessionWithoutReload(previewedUrl.value)
    /** Pending startup channel while guide preview initialises, so transient row-0 focus cannot override it. */
    val startupChannelId = MutableStateFlow<Long?>(null)
    /**
     * One-time pending channel ID while a genuine cold-start / return-from-away Home Page Preview
     * is starting up. Cleared as soon as playback starts, user navigates, or VOD/trailer playback stops live TV.
     */
    val homeStartupPreviewChannelId = MutableStateFlow<Long?>(null)

    fun clearHomeStartupPreview() {
        homeStartupPreviewChannelId.value = null
    }

    var guidePos: GuidePos? = null
    /** Celestial Retro: the guide is open (else its category menu shows). Kept here so full screen and back returns to it. */
    var retroGuideOpen by androidx.compose.runtime.mutableStateOf(false)
    /** Celestial Q: Home shows instead of the guide (kept here so full screen and back returns to it). */
    var qHome by androidx.compose.runtime.mutableStateOf(false)
    /** Celestial Q: the category list showing in the guide's column (see QGuide). */
    var qCatsShown by androidx.compose.runtime.mutableStateOf(false)
    /** Celestial Q Home: the card opened last ("c<channel id>" / "v<title id>"), focused again on coming back. */
    var qHomeKey: String? = null
    /** Celestial Q: Movies/Series picked in the menu; the page opens its category list (user, 15 Dec). */
    var qOpenVodRail by androidx.compose.runtime.mutableStateOf(false)
    /** The category before Catch-up was picked: Celestial Q's TV Guide goes back to it (it went to the first, Favourites). */
    var beforeCatchUp: RailEntry? = null
    /** Celestial Q's Catch-Up TV: Right never leaves the past. */
    var pastOnly = false
    /** An arrow set to Categories (#21) left full screen: the rail themes' guide opens its category rail once. */
    var openRail by androidx.compose.runtime.mutableStateOf(false)
    /** Gamestation: where the XMB is (column, item, open folder). Kept here so full screen, detail and Settings return to it. */
    var xmb by androidx.compose.runtime.mutableStateOf(com.matflixtv.app.ui.xmb.XmbState())
    /** Gamestation has opened at the playing channel once (or the user moved first). */
    var xmbRestored = false

    // The channel search index (2 s on a Chromecast for 47k names) builds in the background once the guide is up, so the
    // first SportsHub lookup or search doesn't wait for it.
    init {
        viewModelScope.launch {
            val p = provider.filterNotNull().first()
            kotlinx.coroutines.delay(4_000)
            c.search.warm(p.id, strip.value, listOf(com.matflixtv.app.data.model.Kind.LIVE))
        }
    }

    init {
        viewModelScope.launch {
            // A recreated activity (e.g. reopened after Back-exit) gets a fresh view model while the process-wide
            // player resumes the old stream: open the guide on that channel, or the preview would jump to the top row.
            val p = provider.filterNotNull().first()
            // A merged source plays through the channel it's merged into, which is the one the guide shows.
            val playing = player.currentUrl?.let { c.db.channelDao().byStreamUrl(p.id, it) }?.let { s -> s.mergedInto?.let { c.db.channelDao().get(it) } ?: s }
            if (playing != null) { focused.value = playing; previewedUrl.value = player.currentUrl; previewed.value = playing }
            // Also moves off an entry that vanished or belongs to a previously active provider.
            combine(providerId, rail.filterNotNull()) { activeProviderId, list -> activeProviderId to list }
                .collect { (activeProviderId, list) ->
                    val entries = list.map { it.entry }
                    val railProviderId = entries.filterIsInstance<RailEntry.Provider>().firstOrNull()?.category?.providerId
                    // Ignore a stale rail emission from the previous provider while flatMapLatest is switching.
                    if (railProviderId != null && railProviderId != activeProviderId) return@collect
                    val switchedProvider = selectionProviderId != null && selectionProviderId != activeProviderId
                    if (switchedProvider) {
                        clearTransientPlaylistUiState()
                    }
                    if (activeProviderId != selectionProviderId) {
                        selectionOrigin = GuideSelectionOrigin.NONE
                        selectionProviderId = activeProviderId
                    }
                    val currentSettings = c.settings.settings.first()
                    val activePlaying = (previewingChannel.value ?: playing)?.takeIf { it.providerId == activeProviderId && player.currentUrl != null }
                    val savedChannelKey = currentSettings.lastLiveEntryKey?.takeIf { activePlaying != null && currentSettings.lastLiveChannelId == activePlaying.id }
                    val savedGuideKey = currentSettings.lastGuideCategories[activeProviderId]
                    val pending = pendingEntryKey
                    val resolved = resolveGuideEntryWithOrigin(
                        entries = entries,
                        pendingEntryKey = pending,
                        currentEntryKey = if (switchedProvider) null else entry.value?.key,
                        currentOrigin = selectionOrigin,
                        playingCategoryId = activePlaying?.categoryId,
                        savedChannelEntryKey = savedChannelKey,
                        savedGuideEntryKey = savedGuideKey,
                        parentalOn = currentSettings.parentalOn,
                    )
                    if (pending != null && resolved.entry?.key == pending) {
                        pendingEntryKey = null
                        resolved.entry?.let(::persistGuideCategory)
                    }
                    entry.value = resolved.entry
                    selectionOrigin = resolved.origin
                    selectionProviderId = activeProviderId
                }
        }
    }

    private fun clearTransientPlaylistUiState() {
        focused.value = null
        history.clear()
        guidePos = null
        leavePast()
        retroGuideOpen = false
        xmb = com.matflixtv.app.ui.xmb.XmbState()
    }

    /** Re-evaluates automatic initial guide selection against the completed rail without interrupting playback. */
    fun onEnterGuide() {
        if (selectionOrigin == GuideSelectionOrigin.EXPLICIT) return
        if (previewingChannel.value != null) return
        val list = rail.value ?: return
        val entries = list.map { it.entry }
        if (entries.isEmpty()) return
        val activeId = entries.filterIsInstance<RailEntry.Provider>().firstOrNull()?.category?.providerId ?: provider.value?.id
        val currentSettings = settings.value
        val savedGuideKey = activeId?.let { currentSettings.lastGuideCategories[it] }
        val pending = pendingEntryKey
        val resolved = resolveGuideEntryWithOrigin(
            entries = entries,
            pendingEntryKey = pending,
            currentEntryKey = entry.value?.key,
            currentOrigin = if (activeId == selectionProviderId) selectionOrigin else GuideSelectionOrigin.NONE,
            playingCategoryId = null,
            savedChannelEntryKey = null,
            savedGuideEntryKey = savedGuideKey,
            parentalOn = currentSettings.parentalOn,
        )
        if (pending != null && resolved.entry?.key == pending) {
            pendingEntryKey = null
            resolved.entry?.let(::persistGuideCategory)
        }
        entry.value = resolved.entry
        selectionOrigin = resolved.origin
        selectionProviderId = activeId
    }

    /** Before switching playlists: forget the old one's position so the guide opens the new one from the top. */
    fun resetForPlaylistSwitch(targetProviderId: Long? = null) {
        val currentId = provider.value?.id
        // If the active playlist has already switched and resolved its rail for targetProviderId
        // (e.g., atomic handover when disabling the previous active playlist), don't wipe entry to null.
        if (targetProviderId != null && currentId == targetProviderId && selectionProviderId == targetProviderId && entry.value != null) {
            if (focused.value?.providerId != targetProviderId) focused.value = null
            return
        }
        // Entry null until the new rail arrives: keys such as "recent" exist in every playlist and would keep the old list.
        entry.value = null
        selectionOrigin = GuideSelectionOrigin.NONE
        selectionProviderId = null
        clearTransientPlaylistUiState()
        // If targetProviderId is already active and its rail has loaded, re-resolve immediately so the guide isn't left blank.
        if (targetProviderId != null && currentId == targetProviderId) {
            val list = rail.value ?: return
            val entries = list.map { it.entry }
            val railProviderId = entries.filterIsInstance<RailEntry.Provider>().firstOrNull()?.category?.providerId
            if (railProviderId == null || railProviderId == targetProviderId) {
                val currentSettings = settings.value
                val resolved = resolveGuideEntryWithOrigin(
                    entries = entries,
                    pendingEntryKey = pendingEntryKey,
                    currentEntryKey = null,
                    currentOrigin = GuideSelectionOrigin.NONE,
                    playingCategoryId = null,
                    savedChannelEntryKey = null,
                    savedGuideEntryKey = currentSettings.lastGuideCategories[targetProviderId],
                    parentalOn = currentSettings.parentalOn,
                )
                entry.value = resolved.entry
                selectionOrigin = resolved.origin
                selectionProviderId = targetProviderId
            }
        }
    }

    fun select(e: RailEntry) {
        if (e == RailEntry.CatchUp && entry.value != RailEntry.CatchUp) beforeCatchUp = entry.value
        selectionOrigin = GuideSelectionOrigin.EXPLICIT
        selectionProviderId = (e as? RailEntry.Provider)?.category?.providerId ?: provider.value?.id
        entry.value = e
        leavePast()
        persistGuideCategory(e)
    }

    private fun persistGuideCategory(e: RailEntry) {
        if (e == RailEntry.CatchUp) return
        val pid = (e as? RailEntry.Provider)?.category?.providerId ?: provider.value?.id ?: return
        viewModelScope.launch {
            c.settings.update { s ->
                if (s.lastGuideCategories[pid] == e.key) s
                else s.copy(lastGuideCategories = s.lastGuideCategories + (pid to e.key))
            }
        }
    }

    /** Start of the guide's highlighted programme; null = the one on now. Right/Left move it and the window follows. */
    val cursor = MutableStateFlow<Long?>(null)

    /** Back to the programme on now. */
    fun leavePast() { inPast.value = false; cursor.value = null; timeShift.value = 0 }

    /**
     * Right/Left on a guide row ([progs] = its programmes). False when it can't move (Left on now). In the past, Left stops
     * [archiveDays] back and Right onto the programme on now leaves the past.
     */
    fun moveCursor(progs: List<GuideProgramme>, dir: Int, windowMin: Int, archiveDays: Int? = null): Boolean {
        val now = System.currentTimeMillis()
        if (inPast.value) {
            val to = Timeline.stepPast(progs, cursor.value ?: now, now, dir, now - (archiveDays ?: 0) * DAY, current = pastOnly)
            if (to == null) {
                if (pastOnly) return false
                leavePast()
            } else if (to != cursor.value) {
                val stop = progs.firstOrNull { it.start == to }?.stop
                    ?: progs.firstOrNull { it.start <= to && to < it.stop }?.stop
                showCursor(to, windowMin, progStop = stop)
            } else {
                return false // at the archive limit
            }
            return true
        }
        val to = Timeline.stepCursor(progs, cursor.value, now, dir)
        if (to == cursor.value) return false
        val stop = to?.let { t ->
            progs.firstOrNull { it.start == t }?.stop
                ?: progs.firstOrNull { it.start <= t && t < it.stop }?.stop
        }
        return showCursor(to, windowMin, progStop = stop)
    }

    /** Left held on now (catch-up channel): the cursor goes to the programme before the one on now. */
    fun enterPast(ch: ChannelEntity, windowMin: Int) {
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val p = catchUpProgrammes(ch).firstOrNull { it.stop <= now } ?: return@launch
            inPast.value = true
            showCursor(p.start, windowMin, progStop = p.stop)
        }
    }

    /** "Pick a day": the cursor jumps to the first catch-up programme of the day starting at [dayStart]. */
    fun jumpToDay(ch: ChannelEntity, dayStart: Long, windowMin: Int) {
        viewModelScope.launch {
            val p = catchUpProgrammes(ch).lastOrNull { it.start >= dayStart } ?: return@launch
            inPast.value = true
            showCursor(p.start, windowMin, progStop = p.stop, alignStart = true)
        }
    }

    private fun showCursor(to: Long?, windowMin: Int, progStop: Long? = null, alignStart: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        val base = Timeline.windowStart(now)
        val shift = Timeline.shiftForCursor(
            to = to,
            currentShift = timeShift.value,
            base = base,
            windowMin = windowMin,
            progStop = progStop,
            alignStart = alignStart,
        )
        if (shift > MAX_SHIFT) return false
        cursor.value = to
        timeShift.value = shift
        return true
    }

    /** #77: [ch] in the user's own player app; ours lets go of the stream first (accounts allow few connections). */
    fun openExternally(ch: ChannelEntity) {
        viewModelScope.launch {
            val on = onNow(ch)
            if (!c.parental.allow(lockedNow(ch, on), "c${ch.id}", on?.stop ?: (System.currentTimeMillis() + 3_600_000L), ask = true)) return@launch
            val prov = c.db.providerDao().get(ch.providerId)
            val link = if (com.matflixtv.app.data.source.isStalkerLink(ch.streamUrl)) runCatching { c.stalkerLinks.resolve(ch.streamUrl) }.getOrNull() else ch.streamUrl
            player.toBackground()
            val opened = link != null && com.matflixtv.app.player.canOpenExternally(link) && com.matflixtv.app.player.openExternally(c.appContext,
                com.matflixtv.app.data.source.streamRequest(link, prov?.userAgent, prov?.login()), ch.displayName(strip.value))
            if (!opened) { player.toForeground(); android.widget.Toast.makeText(c.appContext, R.string.vod_external_none, android.widget.Toast.LENGTH_LONG).show() }
        }
    }

    /** [ch]'s programmes over the guide window, for a hero showing a channel outside the listed category (#186). */
    suspend fun windowProgrammes(ch: ChannelEntity): List<com.matflixtv.app.data.repo.GuideProgramme> {
        val past = inPast.value
        val w = windowStart.value
        val from = minOf(w, System.currentTimeMillis()) - if (past) 6 * 3_600_000L else 0L
        val to = w + WINDOW + if (past) 6 * 3_600_000L else 2 * 3_600_000L
        return guide.programmes(listOf(ch), from, to)[ch.id].orEmpty()
    }

    // --- Catch-up (Xtream) ---

    /** Resolves the effective catch-up donor channel for [ch]: native catch-up first, else validated linked donor when enabled. */
    private suspend fun resolveCatchUpDonor(ch: ChannelEntity): ChannelEntity? =
        c.catchUpLinker.resolveDonor(ch, settings.value.autoLinkCatchUp)

    /** [ch]'s programmes still in its catch-up window (native or linked when enabled), the one on now included (#98), newest first. */
    suspend fun catchUpProgrammes(ch: ChannelEntity): List<com.matflixtv.app.data.repo.GuideProgramme> {
        if (!com.matflixtv.app.ui.catchUpOn) return emptyList()
        val donor = resolveCatchUpDonor(ch) ?: return emptyList()
        val days = donor.archiveDays?.takeIf { it > 0 } ?: return emptyList()
        val now = System.currentTimeMillis()
        return guide.programmes(listOf(ch), now - days * 86_400_000L, now)[ch.id].orEmpty()
            .filter { it.start <= now }.sortedByDescending { it.start }
    }

    /** Title for the full-screen player a catch-up programme opens in (movie controls: it can be paused and seeked). */
    val openCatchUp = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 1)

    /**
     * Resolved Continue Watching · Catch-up items for the active playlist.
     * Supports native catch-up, cross-category auto-linked catch-up, regional aliases, and merged channels
     * without duplicates, while filtering out completed, dismissed, or archive-expired programmes.
     */
    val catchUpContinueWatching: StateFlow<List<CatchUpContinueItem>> = combine(
        providerId.flatMapLatest { pid -> c.db.catchUpProgressDao().observeActive(pid) },
        settings.map { it.catchUpOn to it.autoLinkCatchUp }.distinctUntilChanged(),
        now,
    ) { rows, (catchUpEnabled, _), nowMs -> Triple(rows, catchUpEnabled, nowMs) }
        .mapLatest { (rows, catchUpEnabled, nowMs) ->
            if (!catchUpEnabled || rows.isEmpty()) return@mapLatest emptyList()
            val out = ArrayList<CatchUpContinueItem>(rows.size)
            val seenChannelStart = HashSet<Pair<Long, Long>>()
            val seenTitleStart = HashSet<Pair<String, Long>>()
            for (row in rows) {
                if (row.completed || row.dismissedAt != null) continue
                val rawChannel = c.db.channelDao().get(row.channelId) ?: continue
                // Normalize merged channel variants onto their visible head channel to prevent duplicates.
                val channel = rawChannel.mergedInto?.let { headId -> c.db.channelDao().get(headId) } ?: rawChannel
                if (channel.hidden) continue
                val donor = resolveCatchUpDonor(channel)
                    ?: c.db.channelDao().get(row.donorChannelId)?.takeIf { (it.archiveDays ?: 0) > 0 }
                    ?: continue
                val archiveDays = donor.archiveDays?.takeIf { it > 0 } ?: continue
                if (!isCatchUpWithinArchive(row.programmeStart, row.programmeStop, archiveDays, nowMs)) continue
                val normTitle = row.title.trim().lowercase()
                if (!seenChannelStart.add(channel.id to row.programmeStart)) continue
                if (normTitle.isNotEmpty() && !seenTitleStart.add(normTitle to row.programmeStart)) continue
                val prog = com.matflixtv.app.data.repo.GuideProgramme(
                    start = row.programmeStart,
                    stop = row.programmeStop,
                    title = row.title,
                    desc = row.description,
                    icon = row.programmeIcon,
                    episodeNum = null,
                )
                out += CatchUpContinueItem(
                    progress = row,
                    channel = channel,
                    donor = donor,
                    programme = prog,
                )
                if (out.size >= 20) break
            }
            out
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Resumes a Continue Watching · Catch-up item at its saved playback position. */
    fun resumeCatchUpContinue(item: CatchUpContinueItem) {
        playCatchUp(item.channel, item.programme, item.progress.positionMs)
    }

    /** Hides a catch-up entry from Continue Watching while retaining its saved resume position. */
    fun dismissCatchUpContinue(item: CatchUpContinueItem) {
        viewModelScope.launch {
            c.db.catchUpProgressDao().dismiss(
                providerId = item.progress.providerId,
                channelId = item.progress.channelId,
                programmeStart = item.progress.programmeStart,
                dismissedAt = System.currentTimeMillis(),
            )
        }
    }

    /** [startMs] = position in the programme. A programme still on air keeps its full length: the stream ends at now. */
    fun playCatchUp(ch: ChannelEntity, p: com.matflixtv.app.data.repo.GuideProgramme, startMs: Long = 0) {
        viewModelScope.launch {
            // Always validate parental controls against the original channel & programme.
            if (!allowCatchUpAccess(ch, p, p.start)) return@launch
            val donor = resolveCatchUpDonor(ch) ?: return@launch
            val prov = c.db.providerDao().get(donor.providerId) ?: return@launch
            val urls = c.catchUpLinks(prov, donor, p.start, p.stop)
            if (urls.isEmpty()) return@launch
            val canonicalChannel = ch.mergedInto?.let { c.db.channelDao().get(it) } ?: ch
            previewed.value = null
            // vod: seekable, and not the live .ts reconnect path or the live stall watchdog.
            player.play(urls[0], prov.userAgent, prov.login(), vod = true, startMs = startMs, fallbackUrl = urls.getOrNull(1), lengthMs = p.stop - p.start,
                channelAudioDelayMs = channelAudioDelay(ch))
            c.watchProgress.startCatchUp(
                providerId = canonicalChannel.providerId,
                channelId = canonicalChannel.id,
                donorChannelId = donor.id,
                programmeStart = p.start,
                programmeStop = p.stop,
                title = p.title,
                description = p.desc,
                channelName = canonicalChannel.displayName(strip.value),
                channelLogo = canonicalChannel.logo,
                programmeIcon = p.icon,
                url = urls[0],
                fallbackUrl = urls.getOrNull(1),
            )
            openCatchUp.tryEmit("${ch.displayName(strip.value)} · ${p.title}")
        }
    }

    /** Full screen, Left held on a catch-up channel: catch-up of the programme on now, 30 s behind live; [fromStart]: from its start (#140). */
    fun jumpBack(ch: ChannelEntity, fromStart: Boolean = false) {
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val p = guide.programmes(listOf(ch), now, now + 1)[ch.id].orEmpty().firstOrNull { it.start <= now && now < it.stop } ?: return@launch
            playCatchUp(ch, p, if (fromStart) 0 else (now - 30_000 - p.start).coerceAtLeast(0))
        }
    }

    /** Channels where provider catch-up live rewind failed during this session (avoids retry loops). */
    private val failedCatchUpChannels = mutableSetOf<Long>()

    // #140: rewinding live past what live pause kept goes on in catch-up, 30 s further back,
    // only when master Live Pause & Rewind is enabled and Live Rewind Source is Automatic.
    init {
        player.onRewindPastStart = { behind ->
            val s = settings.value
            if (com.matflixtv.app.player.shouldAutoSwitchToCatchUpOnRewindPastStart(s.timeshiftMinutes, s.catchUpOn, s.liveRewindSource)) {
                previewed.value?.takeIf { it.id !in failedCatchUpChannels }?.let { ch ->
                    viewModelScope.launch {
                        // Never allow linked catch-up or rewind to bypass 4K live restrictions.
                        if (c.live4kRegistry.is4kLiveChannel(ch, ch.displayName(strip.value))) return@launch
                        val donor = resolveCatchUpDonor(ch) ?: return@launch
                        if (donor.id in failedCatchUpChannels) return@launch
                        val at = System.currentTimeMillis() - behind - 30_000
                        catchUpTarget(guide.programmes(listOf(ch), at, at + 1)[ch.id].orEmpty(), at)?.let { (p, off) -> playCatchUp(ch, p, off) }
                    }
                }
            }
        }
    }

    /** Channels watched full screen, for the "View Previous Channel With" keys. */
    private val history = ChannelHistory<ChannelEntity> { it.id }

    /** [dir] 1 = one further back (Right/Down), -1 = towards the newest again (Left/Up). */
    fun toPreviousChannel(dir: Int) { history.step(dir)?.let(::switchTo) }

    /**
     * Last channel shortcut: toggles cleanly between the two most recently watched live channels,
     * falling back to persisted recent channels after a cold start, without reconnecting if already active.
     */
    fun toggleLastChannel(): ChannelEntity? {
        val current = previewing ?: focused.value
        val target = history.toggleLast(current)
            ?: recents.value.firstOrNull { it.id != current?.id }?.also { fallback ->
                if (current != null) history.played(current)
                history.played(fallback)
            }
            ?: return null
        if (isActivelyPlaying(target)) {
            showInGuide(target)
        } else {
            switchTo(target)
        }
        return target
    }

    private var previewJob: kotlinx.coroutines.Job? = null

    /** Parental controls: whether [ch] showing [on] needs the PIN (its category is locked, or [on] is rated at the limit or above). */
    private suspend fun lockedNow(ch: ChannelEntity, on: GuideProgramme?): Boolean {
        val s = c.settings.settings.first() // not settings.value: at app start it still holds the defaults (parental off)
        if (!s.parentalOn) return false
        return s.parentalLocked(ch.parentalLock || ch.categoryId?.let { c.db.categoryDao().get(it) }?.parentalLock == true, on?.ageRating)
    }
    private suspend fun programmeAt(ch: ChannelEntity, atMs: Long): GuideProgramme? =
        guide.programmes(listOf(ch), atMs, atMs + 1)[ch.id].orEmpty().firstOrNull { it.start <= atMs && atMs < it.stop }

    private suspend fun onNow(ch: ChannelEntity): GuideProgramme? = programmeAt(ch, System.currentTimeMillis())

    /**
     * Shared channel-level and programme-level parental control check used by both explicit
     * [playCatchUp] and provider catch-up live rewind (including seeks across programme boundaries).
     */
    internal suspend fun allowCatchUpAccess(ch: ChannelEntity, p: GuideProgramme?, atMs: Long): Boolean {
        val key = p?.let { "c${ch.id}@${it.start}" } ?: "c${ch.id}"
        val until = p?.stop ?: (atMs + 3_600_000L)
        return c.parental.allow(lockedNow(ch, p), key, until, ask = true)
    }

    /**
     * Verifies parental controls when provider catch-up live rewind seeks or continues to [targetMs].
     * Reuses [allowCatchUpAccess] so programme boundaries and channel/category locks are always enforced.
     */
    private suspend fun allowCatchUpAt(ch: ChannelEntity, targetMs: Long): Boolean {
        val s = c.settings.settings.first()
        if (!s.parentalOn) return true
        val prog = programmeAt(ch, targetMs)
        val locked = lockedNow(ch, prog)
        if (!locked) {
            allowedOn = ch.id to prog?.start
            return true
        }
        // If the user already unlocked this exact currently-airing programme in live preview(), honour that unlock
        // (respecting UnlockFor.EVERY_TIME, where allow(..., ask = false) returns false and still prompts).
        if (prog != null && allowedOn == ch.id to prog.start &&
            c.parental.allow(locked = true, key = "c${ch.id}", until = prog.stop, ask = false)
        ) {
            return true
        }
        val allowed = allowCatchUpAccess(ch, prog, targetMs)
        if (allowed) {
            allowedOn = ch.id to prog?.start
            lockedChannel.value = null
        }
        return allowed
    }
    /** The channel and programme start last let through: a new programme on the same channel is checked again. */
    private var allowedOn: Pair<Long, Long?>? = null
    /** A channel parental controls kept from playing (PIN cancelled, or autoplay): full screen says so, OK asks again. */
    val lockedChannel = MutableStateFlow<ChannelEntity?>(null)

    /** [ask] false (autoplay while scrolling): a locked channel just doesn't play, the PIN is asked only on OK. */
    /** [source] (#212): one of a merged channel's sources picked in the player menu, instead of the best one. */
    /** The rail entry (Favourites or a custom list) [previewed] was started from; null = its own category. */
    private var previewedKey: String? = null

    /** #227: full screen again from the guide after browsing elsewhere: back on the list the playing channel came from,
     *  so zapping and the next Back use it. */
    fun toPlayingList(ch: ChannelEntity) {
        val entries = rail.value?.map { it.entry } ?: return
        if (ch.id in channels.value.map { it.id }) return
        (entries.find { it.key == previewedKey } ?: entries.find { it is RailEntry.Provider && it.category.id == ch.categoryId })?.let { select(it) }
    }

    /** [toPlayingList]'s key for [watched]. */
    fun playingListKey(ch: ChannelEntity): String? = if (ch.id in channels.value.map { it.id }) ownListKey(ch) else previewedKey

    fun preview(ch: ChannelEntity, ask: Boolean = true, key: String? = ownListKey(ch), source: ChannelEntity? = null) {
        previewed.value = ch
        previewedKey = key
        previewJob?.cancel() // a latency check for the channel scrolled past stops here
        previewJob = viewModelScope.launch {
            val s = c.settings.settings.first()
            val on = if (s.parentalOn) onNow(ch) else null
            val locked = lockedNow(ch, on)
            val until = on?.stop ?: (System.currentTimeMillis() + 3_600_000L)
            if (!c.parental.allow(locked, "c${ch.id}", until, ask = false)) {
                // Not unlocked yet: stop first, so the locked channel (still playing after the app reopens on it) isn't seen behind the PIN dialog.
                player.stop()
                if (!ask || !c.parental.allow(locked, "c${ch.id}", until, ask = true)) {
                    if (previewed.value?.id == ch.id) { previewed.value = null; lockedChannel.value = ch }
                    return@launch
                }
            }
            lockedChannel.value = null
            allowedOn = ch.id to on?.start
            // The playlist's login fills the link. At app start (last channel) it may not have loaded yet, and a link
            // without it is refused (401) on every retry. Loaded (every other time), this doesn't suspend.
            // Another playlist's channel (Favourites span playlists): its own login, from the database.
            val p = if (ch.providerId == c.providerRepository.activeProviderId.first()) provider.first { it?.id == ch.providerId }!!
                else c.db.providerDao().get(ch.providerId) ?: return@launch
            // Merged channels play their best source (Settings › Channels › Merge by); others play themselves at once.
            val src = source ?: if (ch.mergeHead) com.matflixtv.app.data.repo.ChannelMerge.pick(c.db, c.http, ch,
                s.mergeBy, p.userAgent, p.login()) else ch
            if (previewed.value?.id == ch.id) {
                // Ensure persisted live pause setting is applied before the very first cold-start stream opens.
                player.timeshiftMinutes = s.timeshiftMinutes
                val is4kLive = c.live4kRegistry.is4kLiveChannel(ch, ch.displayName(strip.value)) ||
                    c.live4kRegistry.is4kLiveChannel(src, src.displayName(strip.value))
                // 4K live channels strictly prohibit pause/rewind/catch-up rewind; never bypass via linked catch-up.
                val catchUpDonor = if (is4kLive) null else (resolveCatchUpDonor(src) ?: if (src.id != ch.id) resolveCatchUpDonor(ch) else null)
                val rewindMode = com.matflixtv.app.player.resolveLiveRewindMode(
                    timeshiftMinutes = s.timeshiftMinutes,
                    source = s.liveRewindSource,
                    channelSupportsCatchUp = catchUpDonor != null,
                    catchUpEnabledGlobally = s.catchUpOn,
                    catchUpFailedForChannel = src.id in failedCatchUpChannels || (catchUpDonor != null && catchUpDonor.id in failedCatchUpChannels),
                    is4kLiveChannel = is4kLive,
                )
                val isXtreamCatchUp = p.type != com.matflixtv.app.data.db.ProviderType.M3U ||
                    catchUpDonor?.catchupSource?.substringBefore('|')?.equals("xc", ignoreCase = true) == true
                val catchUpConfig = if (rewindMode == com.matflixtv.app.player.LiveRewindMode.PROVIDER_CATCHUP && catchUpDonor != null) {
                    com.matflixtv.app.player.CatchUpRewindConfig(
                        channelId = src.id,
                        windowMs = com.matflixtv.app.player.computeCatchUpWindowMs(catchUpDonor.archiveDays),
                        granularityMs = com.matflixtv.app.player.catchUpGranularityMs(isXtreamCatchUp),
                        parentalEnabled = { settings.value.parentalOn },
                        allowPlayback = { targetMs -> allowCatchUpAt(ch, targetMs) },
                        onParentalDenied = {
                            if (previewed.value?.id == ch.id) {
                                previewed.value = null
                                lockedChannel.value = ch
                            }
                        },
                        resolveUrls = { startMs, stopMs -> c.catchUpLinks(p, catchUpDonor, startMs, stopMs) },
                        onFailed = {
                            failedCatchUpChannels += src.id
                            failedCatchUpChannels += catchUpDonor.id
                        },
                    )
                } else null
                previewedUrl.value = src.streamUrl
                playingSource = src.id
                player.play(
                    src.streamUrl, p.userAgent, p.login(),
                    drm = src.drm(),
                    channelAudioDelayMs = channelAudioDelay(ch),
                    catchUpRewind = catchUpConfig,
                    disableLocalTimeshift = is4kLive,
                )
            }
            saveLast(ch, key)
        }
    }

    /** #65 Multi-Watch: a channel asked for from the player menu; the activity adds it and opens Multi-Watch. */
    val multiWatch = kotlinx.coroutines.flow.MutableSharedFlow<ChannelEntity>(extraBufferCapacity = 1)

    /** A Multi-Watch tile's own player, released with the tile. */
    fun tilePlayer(): com.matflixtv.app.player.PlayerManager = com.matflixtv.app.player.PlayerManager(getApplication()).also {
        it.resolveLink = c.stalkerLinks::resolve
        it.setAudioDecoder(settings.value.audioDecoder)
    }

    /** Plays [ch] in a tile as [preview] would (parental PIN, merged channels' best source); false = locked. */
    suspend fun playInTile(pm: com.matflixtv.app.player.PlayerManager, ch: ChannelEntity): Boolean {
        val on = if (c.settings.settings.first().parentalOn) onNow(ch) else null
        if (!c.parental.allow(lockedNow(ch, on), "c${ch.id}", on?.stop ?: (System.currentTimeMillis() + 3_600_000L), ask = true)) return false
        val p = c.db.providerDao().get(ch.providerId) ?: return false
        val src = if (ch.mergeHead) com.matflixtv.app.data.repo.ChannelMerge.pick(c.db, c.http, ch, settings.value.mergeBy, p.userAgent, p.login()) else ch
        val is4kLive = c.live4kRegistry.is4kLiveChannel(ch, ch.displayName(strip.value)) ||
            c.live4kRegistry.is4kLiveChannel(src, src.displayName(strip.value))
        pm.play(src.streamUrl, p.userAgent, p.login(), drm = src.drm(), channelAudioDelayMs = channelAudioDelay(ch), disableLocalTimeshift = is4kLive)
        return true
    }

    /** The user's own list (a custom category or Favourites) [ch] plays from, so the guide reopens there (#63). */
    private fun ownListKey(ch: ChannelEntity): String? = entry.value
        ?.takeIf { (it is RailEntry.Custom || it == RailEntry.Favourites) && channels.value.any { c -> c.id == ch.id } }?.key

    private suspend fun saveLast(ch: ChannelEntity, key: String?) = c.settings.update { it.copy(lastLiveChannelId = ch.id, lastLiveEntryKey = key) }

    init {
        player.onLive4kDetected = {
            val headId = previewed.value?.id
            val srcId = playingSource.takeIf { it > 0L }
            if (headId != null) {
                c.live4kRegistry.markDetected4k(headId)
                c.recordings.onChannelDetected4k(headId)
            }
            if (srcId != null && srcId != headId) {
                c.live4kRegistry.markDetected4k(srcId)
                c.recordings.onChannelDetected4k(srcId)
            }
        }
        // Parental controls: a rated programme starting on the channel being watched (live or catch-up rewind) is checked like a new channel.
        viewModelScope.launch {
            now.collect {
                val ch = previewed.value ?: return@collect
                if (!settings.value.parentalOn || previewJob?.isActive == true) return@collect
                val catchUpAt = player.currentCatchUpPlayheadMs()
                if (catchUpAt != null) {
                    val on = programmeAt(ch, catchUpAt)
                    if (allowedOn == ch.id to on?.start) return@collect
                    if (lockedNow(ch, on)) {
                        player.shiftPause(true)
                        if (allowCatchUpAccess(ch, on, catchUpAt)) {
                            allowedOn = ch.id to on?.start
                            lockedChannel.value = null
                            player.shiftPause(false)
                        } else {
                            player.stop()
                            if (previewed.value?.id == ch.id) { previewed.value = null; lockedChannel.value = ch }
                        }
                    } else {
                        allowedOn = ch.id to on?.start
                    }
                    return@collect
                }
                val on = onNow(ch)
                if (allowedOn == ch.id to on?.start) return@collect
                if (lockedNow(ch, on)) preview(ch) else allowedOn = ch.id to on?.start
            }
        }
        // Re-apply Live Pause & Rewind or Live Rewind Source setting changes immediately to an actively playing live channel.
        viewModelScope.launch {
            c.settings.settings
                .map { Triple(it.timeshiftMinutes, it.liveRewindSource, it.catchUpOn) }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    val ch = previewed.value ?: return@collect
                    val activeUrl = previewedUrl.value ?: return@collect
                    if (player.playingUrl.value == activeUrl && previewJob?.isActive != true) {
                        preview(ch, ask = false, key = previewedKey)
                    }
                }
        }
    }

    /** Recently watched channels of the active playlist, newest first (spec §4.2). */
    val recents: StateFlow<List<ChannelEntity>> = providerId.flatMapLatest { c.db.recentDao().observe(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** A channel started full screen (or zapped to): Recents and the last channel. Previews only set the last channel. */
    fun watched(ch: ChannelEntity, key: String? = ownListKey(ch)) {
        history.played(ch)
        viewModelScope.launch {
            c.db.recentDao().record(ch.providerId, ch.id, System.currentTimeMillis())
            saveLast(ch, key)
        }
    }

    fun removeRecent(ch: ChannelEntity) {
        history.remove(ch)
        viewModelScope.launch { c.db.recentDao().delete(ch.id) }
    }

    /** Now and next for the overlay's Recents cards, which may be outside the selected category. */
    val recentProgrammes: StateFlow<Map<Long, List<GuideProgramme>>> =
        combine(recents, now, c.db.epgDao().observeGuideVersion()) { r, n, _ -> r to n }
            .mapLatest { (r, n) -> guide.programmes(r, n, n + 12 * 3_600_000L) } // now and next
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** Home: the favourite live channels of the active playlist. */
    val favouriteChannels: StateFlow<List<ChannelEntity>> = providerId.flatMapLatest { railRepo.channels(it, com.matflixtv.app.data.repo.RailEntry.Favourites) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Home › Sport On Now: the channels of the active playlist's visible live categories named like "Sport" (as the naijaping fork). */
    // Eagerly, from app start: worked out only when Home opened, a cold start showed Home before its sport row (user, 18 Dec).
    val homeSportChannels: StateFlow<List<ChannelEntity>> = providerId.mapLatest { p -> p?.let { c.db.channelDao().sportChannels(it, 300) }.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    /** What's on now on [homeSportChannels] (a minute's window: 300 channels' 12 hours took ~2.5 s); null until first worked out. */
    val homeSportNow: StateFlow<Map<Long, List<GuideProgramme>>?> =
        combine(homeSportChannels, now, c.db.epgDao().observeGuideVersion()) { l, n, _ -> l to n }
            .mapLatest { (list, n) -> guide.programmes(list, n, n + 60_000L) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Home: now and next for its favourite, recent, and currently previewed channels, refreshed with the guide. */
    val homeProgrammes: StateFlow<Map<Long, List<GuideProgramme>>> =
        combine(recents, favouriteChannels, previewed, now, c.db.epgDao().observeGuideVersion()) { r, f, prev, n, _ ->
            (listOfNotNull(prev) + f + r).distinctBy { it.id } to n
        }
            .mapLatest { (list, n) -> guide.programmes(list, n, n + 12 * 3_600_000L)
                // For Send logs: whether the guide gives Home's cards pictures (user, 18 Dec: none showed).
                .also { m -> m.values.mapNotNull { l -> l.firstOrNull { it.start <= n && n < it.stop } }.let { on -> android.util.Log.i("Home", "${list.size} channels, ${on.size} on now, ${on.count { it.icon != null }} with a picture") } } }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** Multi-Watch's channel panel: any rail entry's channels, without touching the guide's own selection. */
    fun railChannels(e: com.matflixtv.app.data.repo.RailEntry): kotlinx.coroutines.flow.Flow<List<ChannelEntity>> = providerId.flatMapLatest { railRepo.channels(it, e) }

    /** Now and next for [list] (Multi-Watch's tiles and panel). */
    suspend fun programmesNow(list: List<ChannelEntity>): Map<Long, List<GuideProgramme>> {
        val n = System.currentTimeMillis()
        return guide.programmes(list, n, n + 12 * 3_600_000L)
    }

    /** Home: the card opened last, so Back lands on it (as Celestial Q's [qHomeKey]). */
    var homeKey: String? = null

    /** Full screen Up/Down (spec §4.2): the next/previous channel of the selected category, wrapping. */
    fun zapBy(delta: Int) {
        val (listedKey, list) = listing.value
        val currentId = (previewing ?: focused.value)?.id
        val id = resolveZapTarget(
            listedKey = listedKey,
            activeEntryKey = entry.value?.key,
            listedChannelIds = list.map { it.id },
            currentChannelId = currentId,
            delta = delta,
        ) ?: return
        val ch = list.firstOrNull { it.id == id } ?: return
        zapTo(ch)
    }

    private fun zapTo(ch: ChannelEntity) {
        history.played(ch) // also when zapping Recents, which skips watched()
        focused.value = ch
        preview(ch) // also writes lastLiveChannelId
        if (zapRecordsRecent(entry.value)) watched(ch)
    }

    // --- Channel number entry (remote's number keys) ---

    private val digits = DigitBuffer()
    /** The number box's text: digits so far ("75_"), or "No channel 754" for a moment; empty when hidden. */
    val typed = MutableStateFlow("")
    private var typedJob: kotlinx.coroutines.Job? = null
    private var typedFullScreen = false
    private var swallowOkUp = false // the OK that committed must not also open the overlay / click a row on key-up
    /** Guide: a typed number found this channel; the guide moves its focus there. */
    val jumps = kotlinx.coroutines.flow.MutableSharedFlow<ChannelEntity>(extraBufferCapacity = 1)

    /** Displayed number [n] (custom first) among the active playlist's visible channels; the selected list wins, else any category. */
    suspend fun channelByNumber(n: Int): ChannelEntity? {
        val found = c.db.channelDao().byNumber(provider.value?.id ?: return null, n)
        val here = channels.value.mapTo(HashSet()) { it.id }
        return found.firstOrNull { it.id in here } ?: found.firstOrNull()
    }

    /** Number keys for full screen ([fullScreen]) or the guide: true when the key was used. */
    fun numberKey(e: KeyEvent, fullScreen: Boolean): Boolean {
        if (!settings.value.numberKeysForChannels) return false
        val down = e.type == KeyEventType.KeyDown
        val ok = e.key == Key.DirectionCenter || e.key == Key.Enter || e.key == Key.NumPadEnter
        val d = digitOf(e.key)
        if (d == null) {
            if (!ok) return false
            if (!down && swallowOkUp) { swallowOkUp = false; return true }
            if (!down || !digits.active) return false
            swallowOkUp = true
            commitNumber()
            return true
        }
        if (down && e.nativeKeyEvent.repeatCount == 0) {
            typedFullScreen = fullScreen
            typedJob?.cancel()
            digits.append(d)?.let { commitNumber(it); return true }
            typed.value = digits.text + "_"
            typedJob = viewModelScope.launch { delay(2_000); commitNumber() }
        }
        return true
    }

    fun cancelNumber() { typedJob?.cancel(); digits.cancel(); typed.value = "" }

    private fun commitNumber(number: Int? = digits.commit()) {
        typedJob?.cancel()
        val n = number ?: return
        typed.value = "$n"
        typedJob = viewModelScope.launch {
            val ch = channelByNumber(n)
            if (ch == null) { typed.value = getApplication<Application>().getString(R.string.live_no_channel, n); delay(1_500); typed.value = ""; return@launch }
            typed.value = ""
            if (typedFullScreen) {
                if (ch.id != focused.value?.id) if (ch.id in channels.value.map { it.id }) zapTo(ch) else switchTo(ch)
            } else {
                selectCategoryOf(ch)
                focused.value = ch
                jumps.tryEmit(ch)
            }
        }
    }

    private var categorySyncJob: kotlinx.coroutines.Job? = null

    private fun entryKeyForPersistence(e: RailEntry?): String? = when (e) {
        is RailEntry.Custom, RailEntry.Favourites -> e.key
        else -> null
    }

    private fun selectCategoryOf(ch: ChannelEntity) {
        val (listedKey, listed) = listing.value
        val curEntry = entry.value
        val curIds = if (listedKey == curEntry?.key) listed.mapTo(HashSet()) { it.id } else emptySet()
        if (ch.id in curIds) return
        val entries = rail.value?.map { it.entry }.orEmpty()
        resolveChannelGuideEntry(
            channel = ch,
            entries = entries,
            currentEntry = curEntry,
            currentEntryChannelIds = curIds,
            preserveExistingCategory = false,
            isFavourite = ch.id in favouriteIds.value,
            isRecent = recents.value.any { it.id == ch.id },
        )?.let {
            guidePos = null
            select(it)
        }
    }

    /**
     * Opens a live channel selected from Home (Favourites On Now, Recently watched, Sport On Now,
     * Now Playing, or Celestial Q Home), keeping playback, TV Guide category, fullscreen Up/Down
     * navigation, and persisted last-played state synchronised.
     *
     * - If [ch] is already actively playing in the Home preview window, updates navigation context
     *   without restarting or reconnecting the live stream.
     * - When [preserveExistingCategory] is true (Now Playing), retains the current guide category
     *   only if it is still visible and actually contains [ch].
     * - Otherwise synchronises to [ch]'s actual playlist and provider category, falling back gracefully
     *   to an eligible visible category containing [ch] if the original category is unavailable/hidden.
     */
    fun openChannelFromHome(ch: ChannelEntity, preserveExistingCategory: Boolean = false) {
        categorySyncJob?.cancel()
        val alreadyPlaying = isActivelyPlaying(ch)
        val activeProviderId = provider.value?.id
        val switchingPlaylist = activeProviderId != null && ch.providerId != activeProviderId

        val currentEntries = if (switchingPlaylist) emptyList() else rail.value?.map { it.entry }.orEmpty()
        val (listedKey, listedChannels) = listing.value
        val currentEntry = entry.value
        val currentEntryIds = if (!switchingPlaylist && listedKey == currentEntry?.key) {
            listedChannels.mapTo(HashSet()) { it.id }
        } else {
            emptySet()
        }
        val isFavNow = ch.id in favouriteIds.value
        val isRecentNow = recents.value.any { it.id == ch.id }

        val immediateEntry = if (!switchingPlaylist && currentEntries.isNotEmpty()) {
            resolveChannelGuideEntry(
                channel = ch,
                entries = currentEntries,
                currentEntry = currentEntry,
                currentEntryChannelIds = currentEntryIds,
                preserveExistingCategory = preserveExistingCategory,
                isFavourite = isFavNow,
                isRecent = isRecentNow,
            )
        } else {
            null
        }

        if (focused.value?.id != ch.id || (immediateEntry != null && immediateEntry.key != currentEntry?.key)) {
            guidePos = null
        }
        focused.value = ch

        val immediatePersistKey = when {
            immediateEntry != null -> entryKeyForPersistence(immediateEntry)
            alreadyPlaying && preserveExistingCategory -> playingListKey(ch)
            else -> null
        }

        if (immediateEntry != null) {
            if (entry.value?.key != immediateEntry.key) {
                select(immediateEntry)
            } else {
                selectionOrigin = GuideSelectionOrigin.EXPLICIT
                selectionProviderId = ch.providerId
                persistGuideCategory(immediateEntry)
            }
            previewedKey = immediatePersistKey
        } else if (switchingPlaylist) {
            entry.value = null
            selectionOrigin = GuideSelectionOrigin.NONE
            selectionProviderId = null
            guidePos = null
            leavePast()
            pendingEntryKey = ch.categoryId?.let { "c$it" }
            previewedKey = null
        } else {
            previewedKey = null
        }

        if (!alreadyPlaying) {
            preview(ch, key = immediatePersistKey)
        }
        watched(ch, immediatePersistKey)

        if (switchingPlaylist || immediateEntry == null) {
            categorySyncJob = viewModelScope.launch {
                if (switchingPlaylist) {
                    c.providerRepository.setActive(ch.providerId)
                }
                val loadedEntries = rail.filterNotNull()
                    .first { list ->
                        list.isNotEmpty() && (!switchingPlaylist || provider.value?.id == ch.providerId)
                    }
                    .map { it.entry }
                val groupIds = runCatching { c.db.customGroupDao().groupsOf(ch.id).toSet() }.getOrDefault(emptySet())
                val favNow = ch.id in favouriteIds.value
                val recentNow = recents.value.any { it.id == ch.id } ||
                    runCatching { c.db.recentDao().all(ch.providerId).any { it.channelId == ch.id } }.getOrDefault(false)
                val (curListedKey, curListedChannels) = listing.value
                val curEntry = entry.value
                val curIds = if (curListedKey == curEntry?.key) curListedChannels.mapTo(HashSet()) { it.id } else emptySet()
                val resolved = resolveChannelGuideEntry(
                    channel = ch,
                    entries = loadedEntries,
                    currentEntry = curEntry,
                    currentEntryChannelIds = curIds,
                    preserveExistingCategory = preserveExistingCategory,
                    customGroupIdsContainingChannel = groupIds,
                    isFavourite = favNow,
                    isRecent = recentNow,
                )
                if (focused.value?.id != ch.id && previewingChannel.value?.id != ch.id) return@launch
                if (resolved != null) {
                    val key = entryKeyForPersistence(resolved)
                    previewedKey = key
                    if (entry.value?.key != resolved.key) {
                        guidePos = null
                        select(resolved)
                    } else {
                        selectionOrigin = GuideSelectionOrigin.EXPLICIT
                        selectionProviderId = ch.providerId
                        persistGuideCategory(resolved)
                    }
                    saveLast(ch, key)
                }
            }
        }
    }

    /** A Recents card: play it and select its category, so Up/Down then zaps there and Back lands on it in the guide. */
    fun switchTo(ch: ChannelEntity) {
        // Picked from the custom category or Favourites already open: stay in it (#63).
        if (ownListKey(ch) == null) rail.value?.map { it.entry }?.find { it is RailEntry.Provider && it.category.id == ch.categoryId }?.let { select(it) }
        focused.value = ch
        preview(ch)
        watched(ch)
    }

    /** Selects [ch]'s category in the guide so opening TV Guide highlights it without restarting playback. */
    fun showInGuide(ch: ChannelEntity) {
        selectCategoryOf(ch)
        focused.value = ch
    }

    /** Launch on the last channel (full screen, TV guide preview, or Home preview): select its category and focus it. */
    fun startOn(ch: ChannelEntity, fullScreen: Boolean = true, guideStartup: Boolean = false) {
        if (guideStartup) startupChannelId.value = ch.id else startupChannelId.value = null
        homeStartupPreviewChannelId.value = if (!fullScreen && !guideStartup) ch.id else null
        focused.value = ch
        viewModelScope.launch {
            // Read before preview/watched save this channel's list over it.
            val saved = c.settings.settings.first().let { s -> s.lastLiveEntryKey?.takeIf { s.lastLiveChannelId == ch.id } }
            preview(ch, ask = fullScreen, key = saved)
            if (fullScreen) watched(ch, saved)
            val entries = rail.filterNotNull().first { it.isNotEmpty() }.map { it.entry }
            (entries.find { it.key == saved } ?: entries.find { it is RailEntry.Provider && it.category.id == ch.categoryId })?.let { select(it) }
            if (guideStartup) jumps.tryEmit(ch)
        }
    }

    // --- Long-press menu actions (spec §4.3) ---

    val favouriteIds: StateFlow<Set<Long>> = c.db.favouriteDao().observeLiveIds().map { it.toHashSet() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    val groups: StateFlow<List<CustomGroupEntity>> = globalGroupsOf(providerId).flatMapLatest { (p, g) -> if (g) c.db.customGroupDao().observeGlobal(p) else c.db.customGroupDao().observe(p) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun toggleFavourite(ch: ChannelEntity) {
        viewModelScope.launch {
            val dao = c.db.favouriteDao()
            if (ch.id in favouriteIds.value) dao.remove(ch.providerId, Kind.LIVE, ch.id)
            else dao.add(FavouriteEntity(ch.providerId, Kind.LIVE, ch.id, System.currentTimeMillis()))
        }
    }

    fun addToGroup(ch: ChannelEntity, groupId: Long) { viewModelScope.launch { c.db.customGroupDao().addChannel(groupId, ch.id) } }

    /** #104: copies every channel of [cat], in its order, into your category [groupId], or a new one called [newName]. */
    fun copyCategory(cat: CategoryEntity, groupId: Long?, newName: String? = null) {
        viewModelScope.launch {
            val dao = c.db.customGroupDao()
            val g = groupId ?: dao.create(cat.providerId, newName ?: return@launch)
            c.db.channelDao().observeByCategory(cat.id).first().forEach { dao.addChannel(g, it.id) }
        }
    }

    fun removeFromGroup(ch: ChannelEntity, groupId: Long) { viewModelScope.launch { c.db.customGroupDao().removeChannel(groupId, ch.id) } }

    fun addToNewGroup(ch: ChannelEntity, name: String) {
        viewModelScope.launch { c.db.customGroupDao().run { addChannel(create(ch.providerId, name), ch.id) } }
    }

    /** Blank resets to the provider's name. */
    fun rename(ch: ChannelEntity, name: String?) {
        viewModelScope.launch { c.db.channelDao().setCustomName(ch.id, name?.trim()?.takeIf { it.isNotEmpty() }) }
    }

    /** Hold OK on a category › Enable / Disable Parental Lock; unlocking takes the PIN. */
    /** Hold OK on a channel › Enable / Disable Parental Lock; unlocking takes the PIN. */
    fun setChannelLock(ch: ChannelEntity, on: Boolean) {
        viewModelScope.launch { if (on || c.parental.askPin()) c.db.channelDao().setParentalLock(ch.id, on) }
    }

    fun setParentalLock(cat: com.matflixtv.app.data.db.CategoryEntity, on: Boolean) {
        viewModelScope.launch { if (on || c.parental.askPin()) c.db.categoryDao().setParentalLock(cat.id, on) }
    }

    /** Gives [ch] number [n]; a number another channel shows first asks [onTaken] (unless [confirmed]), then swaps. */
    fun changeNumber(ch: ChannelEntity, n: Int, confirmed: Boolean = false, onTaken: (ChannelEntity, Int) -> Unit = { _, _ -> }) {
        viewModelScope.launch {
            val dao = c.db.channelDao()
            val holder = dao.numberHolders(ch.providerId, ch.id, n).firstOrNull()
            if (holder != null && !confirmed) onTaken(holder, dao.swapTarget(ch, n)) else dao.changeNumber(ch, n)
        }
    }

    // Change logo… (spec §4.3)
    suspend fun logoCandidates(ch: ChannelEntity): List<String> = c.logos.candidatesFor(ch)
    fun setCustomLogoUrl(ch: ChannelEntity, url: String) { viewModelScope.launch { c.logos.setCustomUrl(ch.id, url) } }
    fun setCustomLogoFile(ch: ChannelEntity, uri: android.net.Uri, ext: String) {
        viewModelScope.launch {
            runCatching { c.logos.setCustomFromFile(ch.id, { getApplication<android.app.Application>().contentResolver.openInputStream(uri)!! }, ext) }
                .onFailure { android.util.Log.w("LiveViewModel", "custom logo: $it") }
        }
    }
    fun useAutomaticLogo(ch: ChannelEntity) { viewModelScope.launch { c.logos.clearCustom(ch.id) } }

    // Use guide from… (spec §5.4)
    /** Donors with their category name, for "<name> · <category>". */
    /** Playlist channels with a guide, then channels of the playlist's EPG sources, labelled by source. */
    suspend fun donors(ch: ChannelEntity, query: String): List<GuideChoice> {
        // The channel list and its same-name siblings (~3 s on a TV box) are worked out once per channel, not per search.
        val pool = donorPool?.takeIf { it.channelId == ch.id } ?: kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            // Only guides with programmes still to come, and not the one this channel already has: offering a linked channel
            // whose guide was empty (often the very same link) meant picking it changed nothing (#19).
            val live = c.db.programmeDao().liveKeys(System.currentTimeMillis()).toHashSet()
            val keys = c.db.epgDao().links(ch.providerId).associate { it.channelId to ProgrammeEntity.key(it.sourceId, it.xmltvId) }
            val useful = { k: String? -> k != null && k != keys[ch.id] && k in live }
            val list = c.db.channelDao().withGuide(ch.providerId).filter { useful(keys[it.id]) }
            // Every guide of this playlist (its own, open-source, yours), so a name the matcher missed can be searched (#19).
            val sources = c.db.epgDao().sources(ch.providerId)
            DonorPool(ch.id, list, guideSiblings(ch, list), c.db.categoryDao().allKinds(ch.providerId).associate { it.id to (it.customName ?: it.name) },
                sources.flatMap { c.db.epgDao().channels(it.id) }.filter { useful(ProgrammeEntity.key(it.sourceId, it.xmltvId)) },
                sources.associate { it.id to com.matflixtv.app.ui.settings.sourceLabel(it) }, sources.associate { it.id to it.offsetMinutes }, keys)
        }.also { donorPool = it }
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            val channels = guideDonors(ch, pool.list, query, siblings = pool.siblings)
            val rows = sourceChannelChoices(ch.name, pool.sourceRows, pool.sourceLabels, query)
            // #48: what each guide says is on now, at the time this channel would show it (its own offset, else the source's).
            val keys = channels.mapNotNull { pool.keys[it.id] } + rows.map { ProgrammeEntity.key(it.sourceId, it.xmltvId) }
            val now = System.currentTimeMillis()
            val onNow = keys.distinct().groupBy { ch.epgOffsetMinutes ?: pool.offsets[it.substringBefore('|').toLong()] ?: 0 }.flatMap { (offset, ks) ->
                c.db.programmeDao().onNow(ks, now - offset * 60_000L)
            }.associate { it.epgChannelKey to it.title }
            channels.map { GuideChoice.Channel(it, it.categoryId?.let(pool.cats::get), pool.keys[it.id]?.let(onNow::get)) } +
                rows.map { GuideChoice.Source(it, onNow[ProgrammeEntity.key(it.sourceId, it.xmltvId)]) }
        }
    }
    private class DonorPool(val channelId: Long, val list: List<ChannelEntity>, val siblings: List<ChannelEntity>, val cats: Map<Long, String>,
                            val sourceRows: List<EpgChannelEntity>, val sourceLabels: Map<Long, String>,
                            val offsets: Map<Long, Int>, /** Channel id → guide key. */ val keys: Map<Long, String>)
    private var donorPool: DonorPool? = null
    /** The picker closed: links may change before it opens again. */
    fun clearDonors() { donorPool = null }
    suspend fun guideLink(ch: ChannelEntity): EpgLinkEntity? = c.db.epgDao().link(ch.id)
    fun removeGuide(ch: ChannelEntity) {
        viewModelScope.launch { c.db.epgDao().upsertLinks(listOf(EpgLinkEntity.noGuide(ch.id))); c.db.epgDao().refreshEpgLogos(ch.providerId); guideBump.value++ }
    }
    fun useGuideFrom(ch: ChannelEntity, donor: ChannelEntity) {
        viewModelScope.launch {
            val l = c.db.epgDao().link(donor.id) ?: return@launch
            c.db.epgDao().upsertLinks(listOf(EpgLinkEntity(ch.id, l.sourceId, l.xmltvId, manual = true)))
            c.db.epgDao().refreshEpgLogos(ch.providerId)
            guideBump.value++
        }
    }
    /** A manual link to a channel of one of Your EPG sources: the matcher never touches it. */
    fun useGuideFrom(ch: ChannelEntity, s: SourceChannel) {
        viewModelScope.launch {
            c.db.epgDao().upsertLinks(listOf(EpgLinkEntity(ch.id, s.sourceId, s.xmltvId, manual = true)))
            c.db.epgDao().refreshEpgLogos(ch.providerId)
            guideBump.value++
        }
    }
    /** null = follow the EPG source's offset. */
    init { // the Event channels setting: redraw the guide when it changes
        viewModelScope.launch { c.settings.settings.map { it.nameGuideAuto }.distinctUntilChanged().drop(1).collect { guideBump.value++ } }
    }

    /** Channel name as guide, for this channel (long-press › Guide options). */
    fun toggleNameGuide(ch: ChannelEntity) {
        viewModelScope.launch {
            val k = nameGuideKey(ch)
            c.settings.update { it.copy(nameGuideChannels = if (k in it.nameGuideChannels) it.nameGuideChannels - k else it.nameGuideChannels + k) }
            guideBump.value++
        }
    }

    fun setEpgOffset(ch: ChannelEntity, minutes: Int?) {
        viewModelScope.launch { c.db.channelDao().setEpgOffset(ch.id, minutes); guideBump.value++ }
    }
    fun useAutomaticGuide(ch: ChannelEntity) {
        viewModelScope.launch {
            c.db.epgDao().deleteLink(ch.id)
            c.epgMatcher.rematch(ch.providerId)  // follows Guide source and Borrow settings
            guideBump.value++
        }
    }

    // --- Recording (channel menu) ---

    val recordingOn: StateFlow<Boolean> = c.settings.settings.map { it.recordingOn }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val recordButtons: StateFlow<Boolean> = c.settings.settings.map { it.recordButtons }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)
    /** (channelId, programme start) of scheduled/recording programmes: the guide's dot and the menu's mark. */
    val marks: StateFlow<Set<Pair<Long, Long>>> = c.recordings.marks().stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())
    /** Channel id → the recording running on it. */
    val recordingOnChannel: StateFlow<Map<Long, Long>> = c.recordings.running
        .map { m -> m.values.mapNotNull { r -> r.channelId?.let { it to r.id } }.toMap() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())
    /** Channels recording live now; a catch-up download of an old programme isn't one (it once lit the programme on now). */
    val liveRecordingChannels: StateFlow<Set<Long>> = c.recordings.running
        .map { m -> m.values.filter { it.scheduledEnd > System.currentTimeMillis() }.mapNotNull { it.channelId }.toSet() } // the service's row has no actualStart yet, so not fromCatchUp
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** Now and the next programmes (up to 8, next 24 h) for "Record a later programme…". */
    suspend fun upcoming(ch: ChannelEntity): List<GuideProgramme> {
        val t = System.currentTimeMillis()
        return guide.programmes(listOf(ch), t, t + 24 * 3_600_000L)[ch.id].orEmpty().take(8)
    }

    fun recordNow(ch: ChannelEntity) {
        viewModelScope.launch {
            val t = System.currentTimeMillis()
            c.recordings.recordNow(ch, ch.displayName(strip.value), upcoming(ch).firstOrNull { it.start <= t && t < it.stop })
        }
    }

    // --- Reminders (#18): a popup with Watch / Dismiss shortly before the start, while the app is in front ---

    private val reminderRows = c.db.reminderDao().observeAll().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    /** (channel id, programme start) of every reminder, as [marks]. */
    val reminders: StateFlow<Set<Pair<Long, Long>>> = reminderRows.map { rs -> rs.mapTo(HashSet()) { it.channelId to it.programmeStart } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())
    /** The reminder whose popup shows; answering it deletes the row, which brings up the next one. */
    val dueReminder = MutableStateFlow<com.matflixtv.app.data.db.ReminderEntity?>(null)

    init {
        viewModelScope.launch {
            reminderRows.collectLatest { rows ->
                while (true) {
                    val now = System.currentTimeMillis()
                    rows.filter { it.gone(now) && it != dueReminder.value }.takeIf { it.isNotEmpty() }?.let { c.db.reminderDao().delete(it); return@collectLatest }
                    firstDue(rows, now)?.let { dueReminder.value = it; return@collectLatest }
                    delay((nextDue(rows, now) ?: return@collectLatest) - now)
                }
            }
        }
    }

    fun remind(ch: ChannelEntity, p: GuideProgramme) { viewModelScope.launch { c.db.reminderDao().insert(com.matflixtv.app.data.db.ReminderEntity(channelId = ch.id, programmeStart = p.start, title = p.title)) } }
    fun cancelReminder(ch: ChannelEntity, p: GuideProgramme) { viewModelScope.launch { c.db.reminderDao().delete(ch.id, p.start) } }

    /** Closes the popup and drops its row. */
    fun answerReminder(r: com.matflixtv.app.data.db.ReminderEntity) {
        if (dueReminder.value == r) dueReminder.value = null
        viewModelScope.launch { c.db.reminderDao().delete(r.channelId, r.programmeStart) }
    }

    /** The reminder's channel, renamed as the guide shows it; null if it has gone from the playlist. */
    suspend fun reminderChannel(r: com.matflixtv.app.data.db.ReminderEntity) = channels.value.find { it.id == r.channelId } ?: c.db.channelDao().get(r.channelId)

    fun recordCatchUp(ch: ChannelEntity, p: GuideProgramme) { viewModelScope.launch { c.recordings.recordCatchUp(ch, ch.displayName(strip.value), p) } }
    fun schedule(ch: ChannelEntity, p: GuideProgramme) { viewModelScope.launch { c.recordings.schedule(ch, ch.displayName(strip.value), p) } }

    fun recordSeries(ch: ChannelEntity, title: String, any: Boolean) {
        c.background.launch { c.recordRules.save(com.matflixtv.app.recording.RecordRuleEntity(providerId = ch.providerId, text = title, keyword = false, channelId = ch.id, anyChannel = any)) }
    }
    fun recordTimed(ch: ChannelEntity, start: Long, minutes: Int) =
        schedule(ch, GuideProgramme(ch.displayName(strip.value), null, null, start, start + minutes * 60_000L, fromName = true))

    /** The scheduled (or running) recording of [p] on [ch]: cancelled, or stopped if it has started. */
    fun cancelRecording(ch: ChannelEntity, p: GuideProgramme) {
        viewModelScope.launch {
            val r = c.db.recordingDao().onChannel(ch.id, listOf(com.matflixtv.app.recording.RecStatus.SCHEDULED, com.matflixtv.app.recording.RecStatus.RECORDING))
                .firstOrNull { it.programmeStart == p.start } ?: return@launch
            if (r.status != com.matflixtv.app.recording.RecStatus.RECORDING) c.recordings.cancel(r.id)
            else if (r.serverId != null) c.recordings.stopOnServer(r) else c.recordings.stop(r.id)
        }
    }

    fun stopRecording(id: Long) = c.recordings.stop(id)

    fun hide(ch: ChannelEntity) { viewModelScope.launch { c.db.channelDao().setHidden(ch.id, true) } }

    /** Long OK › Merge channel, then OK on [into]: [src] becomes one of [into]'s sources. */
    fun merge(src: ChannelEntity, into: ChannelEntity) { viewModelScope.launch { com.matflixtv.app.data.repo.ChannelMerge.merge(c.db, src, into) } }
    suspend fun mergedMembers(head: ChannelEntity) = com.matflixtv.app.data.repo.ChannelMerge.members(c.db.channelDao(), head)
    /** View merged channels' switch: [member] out of [head], or back in. */
    suspend fun setMerged(member: ChannelEntity, head: ChannelEntity, on: Boolean) =
        if (on) com.matflixtv.app.data.repo.ChannelMerge.merge(c.db, member, head) else com.matflixtv.app.data.repo.ChannelMerge.unmergeOne(c.db, member)
    fun unmerge(head: ChannelEntity) { viewModelScope.launch { com.matflixtv.app.data.repo.ChannelMerge.unmerge(c.db, head) } }

    /** Empty = the provider's name again. */
    fun renameCategory(cat: CategoryEntity, name: String) { viewModelScope.launch { c.db.categoryDao().setCustomName(cat.id, name.trim().ifEmpty { null }) } }
    fun hideCategory(cat: CategoryEntity) { viewModelScope.launch { c.db.categoryDao().setHidden(cat.id, true) } }

    /** Moves [delta] places among the categories the rail shows, so a step never vanishes behind a hidden one. */
    private val moveLock = kotlinx.coroutines.sync.Mutex()
    /** The channel's own audio sync (Player menu), or null = Settings › Playback › Audio sync. */
    fun channelAudioDelay(ch: ChannelEntity): Int? = com.matflixtv.app.data.settings.parseChannelDelays(settings.value.channelAudioDelays)[
        com.matflixtv.app.data.settings.channelDelayKey(ch.providerId, ch.remoteId)]
    fun setChannelAudioDelay(ch: ChannelEntity, ms: Int?) {
        val key = com.matflixtv.app.data.settings.channelDelayKey(ch.providerId, ch.remoteId)
        viewModelScope.launch { c.settings.update { s -> s.copy(channelAudioDelays = com.matflixtv.app.data.settings.parseChannelDelays(s.channelAudioDelays)
            .let { if (ms == null) it - key else it + (key to ms) }.encodeChannelDelays()) } }
        player.setChannelAudioDelay(ms)
    }
    fun setLiveSubtitles(on: Boolean) { viewModelScope.launch { c.settings.update { it.copy(liveSubtitlesOn = on) } } }
    fun setVideoAspect(a: com.matflixtv.app.data.settings.VideoAspect) { viewModelScope.launch { c.settings.update { it.copy(videoAspect = a) } } }

    /** Sort A–Z once (issue #9): saved as the entry's own order, so Move still works after. */
    fun sortAZ(e: RailEntry) {
        viewModelScope.launch { moveLock.withLock { ChannelSort.sortOnce(c.db, c.settings, providerId.first(), e, strip.value) } }
    }

    /** A channel moved in the guide: [order] is the list as shown after the move, [before] as it was. */
    fun saveGuideOrder(ch: ChannelEntity, before: List<ChannelEntity>, order: List<ChannelEntity>) {
        val at = entry.value ?: return
        viewModelScope.launch { moveLock.withLock {
            when (at) {
                RailEntry.Favourites -> c.db.withTransaction { order.forEachIndexed { n, x -> c.db.favouriteDao().setSortOrder(x.providerId, Kind.LIVE, x.id, n) } }
                is RailEntry.Custom -> c.db.withTransaction { order.forEachIndexed { n, x -> c.db.customGroupDao().setMemberOrder(at.group.id, x.id, n) } }
                // The category also holds hidden channels: land on the place of the channel it was moved to.
                is RailEntry.Provider -> {
                    val target = before.getOrNull(order.indexOfFirst { it.id == ch.id }) ?: return@withLock
                    val all = c.db.channelDao().allByCategory(at.category.id)
                    CategoryRepository(c.db).moveChannel(at.category.id, ch.id, all.indexOfFirst { it.id == target.id } - all.indexOfFirst { it.id == ch.id })
                }
                RailEntry.Recent, RailEntry.CatchUp, is RailEntry.Genres -> Unit
            }
        } }
    }

    fun moveRail(e: RailEntry, delta: Int) = when (e) {
        is RailEntry.Provider -> moveCategory(e.category, delta)
        is RailEntry.Custom -> moveGroup(e.group, delta)
        else -> Unit
    }

    /** Moves one of your categories [delta] steps among those shown in the rail with the same placement. */
    private fun moveGroup(g: CustomGroupEntity, delta: Int) {
        viewModelScope.launch { moveLock.withLock {
            val dao = c.db.customGroupDao()
            val all = dao.observe(g.providerId).first().sortedBy { it.placement.ordinal } // the rail's order
            val placement = all.associate { it.id to it.placement }
            val shown = rail.value.orEmpty().mapNotNullTo(HashSet()) { (it.entry as? RailEntry.Custom)?.group?.id }
            val order = stepAmong(all.map { it.id }, g.id, delta) { it in shown && placement[it] == placement[g.id] } ?: return@withLock
            c.db.withTransaction { order.forEachIndexed { n, id -> dao.setSortOrder(id, n) } }
        } }
    }

    fun moveCategory(cat: CategoryEntity, delta: Int) {
        viewModelScope.launch { moveLock.withLock {
            val all = c.db.categoryDao().all(cat.providerId, Kind.LIVE)
            val visible = all.filter { !it.hidden || it.id == cat.id }
            val i = visible.indexOfFirst { it.id == cat.id }.takeIf { it >= 0 } ?: return@withLock
            val target = visible[(i + delta).coerceIn(0, visible.lastIndex)]
            CategoryRepository(c.db).move(cat.providerId, Kind.LIVE, cat.id,
                all.indexOfFirst { it.id == target.id } - all.indexOfFirst { it.id == cat.id })
        } }
    }

    companion object {
        const val HALF_HOUR = 30 * 60_000L
        const val WINDOW = 5 * HALF_HOUR // the widest guide (Glass, Liquid: 2½ hours)
        const val MAX_SHIFT = 7 * 48 // 7 days of half-hours
        const val DAY = 86_400_000L
    }
}

/** A "Use guide from…" row: a playlist channel's guide, or a channel of one of Your EPG sources. */
sealed interface GuideChoice {
    data class Channel(val channel: ChannelEntity, val category: String?, val onNow: String?) : GuideChoice
    data class Source(val channel: SourceChannel, val onNow: String?) : GuideChoice
}

/** [all] with [item] moved [delta] steps among its [peer]s (others are stepped over); null when it can't move. */
internal fun <T> stepAmong(all: List<T>, item: T, delta: Int, peer: (T) -> Boolean): List<T>? {
    val peers = all.filter { it == item || peer(it) }
    val i = peers.indexOf(item)
    val j = (i + delta).coerceIn(peers.indices)
    if (i < 0 || i == j) return null
    val rest = all.filter { it != item }
    return rest.toMutableList().apply { add(rest.indexOf(peers[j]) + if (delta > 0) 1 else 0, item) }
}

/** Settings key of a channel that uses its name as guide: playlist and the provider's id survive refreshes. */
internal fun nameGuideKey(ch: ChannelEntity) = "${ch.providerId}:${ch.remoteId}"

/** #140: the programme of [progs] on at [at], and how far into it [at] is; null when none covers it. */
fun catchUpTarget(progs: List<com.matflixtv.app.data.repo.GuideProgramme>, at: Long): Pair<com.matflixtv.app.data.repo.GuideProgramme, Long>? =
    progs.firstOrNull { it.start <= at && at < it.stop }?.let { it to at - it.start }
