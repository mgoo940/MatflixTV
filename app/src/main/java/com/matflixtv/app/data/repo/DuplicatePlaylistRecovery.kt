package com.matflixtv.app.data.repo

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.withTransaction
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.CatchUpLinkEntity
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.EpgLinkEntity
import com.matflixtv.app.data.db.EpgSourceEntity
import com.matflixtv.app.data.db.FavouriteEntity
import com.matflixtv.app.data.db.HideRuleEntity
import com.matflixtv.app.data.db.NameRuleEntity
import com.matflixtv.app.data.db.NameRuleType
import com.matflixtv.app.data.db.ORIGIN_PLAYLIST
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.db.ReminderEntity
import com.matflixtv.app.data.db.SortBy
import com.matflixtv.app.data.logos.LogoPackRepository
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.security.Secrets
import com.matflixtv.app.data.settings.SettingsRepository
import com.matflixtv.app.data.settings.channelDelayKey
import com.matflixtv.app.data.settings.encodeChannelDelays
import com.matflixtv.app.data.settings.parseChannelDelays
import com.matflixtv.app.data.subscription.SubscriptionRepository
import com.matflixtv.app.recording.RecStatus
import com.matflixtv.app.recording.RecordRuleEntity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Summary of a one-time duplicate Xtream playlist recovery pass (never contains credentials). */
data class DuplicateRecoveryReport(
    val alreadyCompleted: Boolean = false,
    val groupsFound: Int = 0,
    val groupsConsolidated: Int = 0,
    val duplicatesRemoved: Int = 0,
    val deferredGroups: Int = 0,
    val skippedConflicts: Int = 0,
    val resumedJournalEntries: Int = 0,
    val pendingJournalEntries: Int = 0,
    val canonicalByDuplicate: Map<Long, Long> = emptyMap(),
    val corruptJournal: Boolean = false,
)

/** Outcome of reading the durable recovery journal from DataStore. */
internal sealed interface JournalReadResult {
    data object Empty : JournalReadResult
    data class Loaded(val journal: RecoveryJournal) : JournalReadResult
    data class Corrupt(val rawLength: Int, val cause: String) : JournalReadResult
}

/**
 * Durable post-transaction recovery journal stored in Preferences DataStore.
 * Strictly stores numeric provider/catalogue ID mappings and stage completion flags — NEVER credentials,
 * URLs, usernames, passwords, or tokens.
 */
@Serializable
internal data class RecoveryJournal(
    val pending: List<PendingRecoveryJournalEntry> = emptyList(),
)

@Serializable
internal data class PendingRecoveryJournalEntry(
    val canonicalId: Long,
    val canonicalName: String,
    val duplicateIds: List<Long>,
    val categoryIdMap: Map<Long, Long> = emptyMap(),
    val channelIdMap: Map<Long, Long> = emptyMap(),
    val groupIdMap: Map<Long, Long> = emptyMap(),
    val activeProviderDone: Boolean = false,
    val settingsDone: Boolean = false,
    val subscriptionsDone: Boolean = false,
    val logoPackDone: Boolean = false,
)

/** Internal deterministic checkpoints for testing crash/process-death interruption at every stage. */
internal enum class RecoveryStage {
    AFTER_JOURNAL_WRITE_BEFORE_DB_COMMIT,
    AFTER_DB_COMMIT_BEFORE_POST_TX,
    AFTER_ACTIVE_PROVIDER_REMAP,
    AFTER_SETTINGS_REMAP,
    AFTER_SUBSCRIPTIONS_CONSOLIDATE,
    AFTER_LOGO_PACK_CONSOLIDATE,
    BEFORE_JOURNAL_CLEAR,
    BEFORE_COMPLETION_MARKER,
}

/**
 * One-time transactional + journal-backed recovery for installations affected by duplicate Xtream Codes playlists.
 *
 * - Consolidates only when `(ProviderType.XTREAM, normalisedServerUrl, trimmedUsername)` matches with high confidence.
 * - Never merges distinct usernames, differing schemes/ports/paths, or undecryptable/blank credentials.
 * - Persists a durable, credential-free recovery journal (provider & catalogue ID maps + stage flags) BEFORE
 *   deleting duplicate provider rows in Room, so process termination after the Room transaction commits cannot lose
 *   the mappings needed to reconcile DataStore settings, active provider, subscriptions, and logo packs on next launch.
 * - Every post-transaction step is idempotent and retried on subsequent launches until all external state is reconciled.
 * - Persists the completion marker ONLY after all Room and external-state reconciliation succeeds and the journal is empty.
 */
class DuplicatePlaylistRecovery internal constructor(
    private val db: AppDatabase,
    private val prefs: DataStore<Preferences>,
    private val settings: SettingsRepository,
    private val providers: ProviderRepository,
    private val subscriptions: SubscriptionRepository? = null,
    private val logoPack: LogoPackRepository? = null,
    private val onStageCheckpoint: suspend (RecoveryStage) -> Unit = {},
    private val onRemapPlaylistId: suspend (Long, Long) -> Unit = { _, _ -> },
) {
    constructor(
        db: AppDatabase,
        prefs: DataStore<Preferences>,
        settings: SettingsRepository,
        providers: ProviderRepository,
        subscriptions: SubscriptionRepository? = null,
        logoPack: LogoPackRepository? = null,
        onRemapPlaylistId: suspend (Long, Long) -> Unit = { _, _ -> },
    ) : this(
        db = db,
        prefs = prefs,
        settings = settings,
        providers = providers,
        subscriptions = subscriptions,
        logoPack = logoPack,
        onStageCheckpoint = {},
        onRemapPlaylistId = onRemapPlaylistId,
    )

    private val completedKey = booleanPreferencesKey(RECOVERY_COMPLETED_KEY)
    private val journalKey = stringPreferencesKey(RECOVERY_JOURNAL_KEY)
    private val activeKey = longPreferencesKey("active_provider_id")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private data class CandidateScore(
        val provider: ProviderEntity,
        val hasValidCredentials: Boolean,
        val userDataScore: Int,
        val catalogueScore: Int,
        val isActive: Boolean,
        val isEnabled: Boolean,
    )

    private val _corruptJournalDetected = MutableStateFlow(false)
    /** True when an unreadable/corrupt durable recovery journal has been detected and preserved untouched. */
    val corruptJournalDetected: StateFlow<Boolean> = _corruptJournalDetected.asStateFlow()

    private val _warningDismissedThisSession = MutableStateFlow(false)
    /** Session-only dismissal state so the maintenance warning modal appears at most once per app session. */
    val warningDismissedThisSession: StateFlow<Boolean> = _warningDismissedThisSession.asStateFlow()

    /** Dismisses the maintenance warning modal for the remainder of this app session without modifying stored data. */
    fun dismissCorruptJournalWarning() {
        _warningDismissedThisSession.value = true
    }

    /**
     * Redacted playlist recovery maintenance status for Settings and Send Logs diagnostics.
     * Strictly read-only: never modifies, deletes, or overwrites stored journal data and never includes credentials.
     */
    suspend fun diagnosticsStatus(): String = when (val res = readJournalResult()) {
        is JournalReadResult.Corrupt -> {
            _corruptJournalDetected.value = true
            "CORRUPT_JOURNAL_ATTENTION_REQUIRED"
        }
        is JournalReadResult.Loaded -> {
            _corruptJournalDetected.value = false
            if (res.journal.pending.isNotEmpty()) "PENDING_RECOVERY(${res.journal.pending.size})" else "OK"
        }
        is JournalReadResult.Empty -> {
            _corruptJournalDetected.value = false
            "OK"
        }
    }

    /**
     * Returns true when post-transaction recovery operations are still pending OR when an unreadable/corrupt
     * journal is present (fail-closed so normal background work stays blocked rather than risking silent state drift).
     */
    suspend fun hasPendingJournal(): Boolean = when (val res = readJournalResult()) {
        is JournalReadResult.Empty -> {
            _corruptJournalDetected.value = false
            false
        }
        is JournalReadResult.Loaded -> {
            _corruptJournalDetected.value = false
            res.journal.pending.isNotEmpty()
        }
        is JournalReadResult.Corrupt -> {
            _corruptJournalDetected.value = true
            Log.e(TAG, "Corrupt recovery journal detected (len=${res.rawLength}, cause=${res.cause}); treating recovery as pending")
            true
        }
    }

    /** Runs one-time recovery (or resumes any pending journal entries). Safe to call on every app start before background work. */
    suspend fun runOnce(): DuplicateRecoveryReport = providers.withProviderMutationLock {
        val initialJournal = readJournalResult()
        if (initialJournal is JournalReadResult.Corrupt) {
            _corruptJournalDetected.value = true
            Log.e(
                TAG,
                "Recovery halted: corrupt durable recovery journal detected (len=${initialJournal.rawLength}, cause=${initialJournal.cause}). " +
                    "Preserving raw journal untouched and skipping completion marker.",
            )
            return@withProviderMutationLock DuplicateRecoveryReport(
                alreadyCompleted = false,
                pendingJournalEntries = 1,
                corruptJournal = true,
            )
        }
        _corruptJournalDetected.value = false
        val initialPending = (initialJournal as? JournalReadResult.Loaded)?.journal?.pending.orEmpty()
        val alreadyDone = prefs.data.first()[completedKey] == true
        if (alreadyDone && initialPending.isEmpty()) {
            return@withProviderMutationLock DuplicateRecoveryReport(alreadyCompleted = true)
        }

        var groupsConsolidated = 0
        var duplicatesRemoved = 0
        var deferredGroups = 0
        var skippedConflicts = 0
        var resumedJournalEntries = 0
        val canonicalByDuplicate = LinkedHashMap<Long, Long>()

        // Phase 1: Resume or discard any durable journal entries left by an interrupted run.
        for (entry in initialPending) {
            val canonicalExists = db.providerDao().get(entry.canonicalId) != null
            val anyDupStillExists = entry.duplicateIds.any { db.providerDao().get(it) != null }
            when {
                anyDupStillExists -> {
                    // The Room transaction rolled back before deleting duplicates: discard the uncommitted journal entry
                    // and allow Phase 2 to cleanly re-consolidate the intact duplicate group from scratch.
                    removeJournalEntry(entry.canonicalId, entry.duplicateIds)
                    Log.w(TAG, "Discarded uncommitted recovery journal for canonical=${entry.canonicalId}; retrying DB consolidation")
                }
                !canonicalExists -> {
                    // Canonical provider was subsequently removed; discard orphaned journal entry cleanly.
                    removeJournalEntry(entry.canonicalId, entry.duplicateIds)
                }
                else -> {
                    // Room transaction committed and deleted duplicates; finish remaining idempotent external-state steps.
                    reconcilePostTransactionState(entry)
                    resumedJournalEntries++
                    entry.duplicateIds.forEach { canonicalByDuplicate[it] = entry.canonicalId }
                    Log.i(TAG, "Resumed and completed pending post-transaction recovery for canonical=${entry.canonicalId}")
                }
            }
        }

        // Phase 2: Discover and consolidate any remaining duplicate Xtream groups in Room.
        val allProviders = db.providerDao().all()
        val storedActiveId = prefs.data.first()[activeKey]
        val duplicateGroups = allProviders
            .filter { it.type == ProviderType.XTREAM }
            .mapNotNull { p -> p.xtreamAccountKey()?.let { key -> key to p } }
            .groupBy({ it.first }, { it.second })
            .filterValues { it.size > 1 }

        for ((key, group) in duplicateGroups) {
            val scores = group.map { scoreCandidate(it, storedActiveId) }
            val canonical = scores.maxWith(
                compareBy<CandidateScore>(
                    { it.hasValidCredentials },
                    { it.userDataScore },
                    { it.catalogueScore },
                    { it.isActive },
                    { it.isEnabled },
                    { it.provider.lastSync ?: Long.MIN_VALUE },
                    { -it.provider.id },
                ),
            ).provider
            val duplicates = group.filter { it.id != canonical.id }.sortedBy { it.id }

            // Safety gate 1: never consolidate a duplicate group while any copy has an active recording in progress.
            val hasRunningRecording = group.any { member ->
                db.recordingDao().byProvider(member.id).any { it.status == RecStatus.RECORDING }
            }
            if (hasRunningRecording) {
                deferredGroups++
                Log.w(TAG, "Deferring duplicate consolidation for ${key.safeLogLabel()}: active recording in progress")
                continue
            }

            // Safety gate 2: abort this group if any referenced item on a duplicate has a blank remoteId.
            if (!verifySafeRemoteIds(duplicates)) {
                skippedConflicts++
                Log.w(TAG, "Skipping duplicate consolidation for ${key.safeLogLabel()}: ambiguous blank remoteId in user data")
                continue
            }

            val journalEntry = try {
                consolidateGroupInTransaction(canonical, duplicates)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                // If an exception aborted the Room transaction after writing the journal, discard the uncommitted entry.
                val dupIds = duplicates.map { it.id }
                if (dupIds.any { db.providerDao().get(it) != null }) {
                    runCatching { removeJournalEntry(canonical.id, dupIds) }
                }
                skippedConflicts++
                Log.e(TAG, "Duplicate consolidation aborted for ${key.safeLogLabel()} (${e::class.simpleName})", e)
                continue
            }

            onStageCheckpoint(RecoveryStage.AFTER_DB_COMMIT_BEFORE_POST_TX)
            reconcilePostTransactionState(journalEntry)
            groupsConsolidated++
            duplicatesRemoved += duplicates.size
            duplicates.forEach { canonicalByDuplicate[it.id] = canonical.id }
            Log.i(TAG, "Consolidated ${duplicates.size} duplicate Xtream playlist(s) into provider=${canonical.id} (${key.safeLogLabel()})")
        }

        val finalJournal = readJournalResult()
        if (finalJournal is JournalReadResult.Corrupt) {
            Log.e(
                TAG,
                "Recovery journal unreadable before completion (len=${finalJournal.rawLength}, cause=${finalJournal.cause}); preserving journal and skipping completion marker",
            )
            return@withProviderMutationLock DuplicateRecoveryReport(
                alreadyCompleted = false,
                groupsFound = duplicateGroups.size,
                groupsConsolidated = groupsConsolidated,
                duplicatesRemoved = duplicatesRemoved,
                deferredGroups = deferredGroups,
                skippedConflicts = skippedConflicts,
                resumedJournalEntries = resumedJournalEntries,
                pendingJournalEntries = 1,
                canonicalByDuplicate = canonicalByDuplicate,
                corruptJournal = true,
            )
        }
        val remainingPending = (finalJournal as? JournalReadResult.Loaded)?.journal?.pending?.size ?: 0
        if (deferredGroups == 0 && skippedConflicts == 0 && remainingPending == 0) {
            onStageCheckpoint(RecoveryStage.BEFORE_COMPLETION_MARKER)
            prefs.edit { it[completedKey] = true }
        }
        DuplicateRecoveryReport(
            alreadyCompleted = false,
            groupsFound = duplicateGroups.size,
            groupsConsolidated = groupsConsolidated,
            duplicatesRemoved = duplicatesRemoved,
            deferredGroups = deferredGroups,
            skippedConflicts = skippedConflicts,
            resumedJournalEntries = resumedJournalEntries,
            pendingJournalEntries = remainingPending,
            canonicalByDuplicate = canonicalByDuplicate,
        )
    }

    private suspend fun scoreCandidate(p: ProviderEntity, storedActiveId: Long?): CandidateScore {
        val validCreds = p.url.isNotBlank() &&
            !p.username.isNullOrBlank() &&
            !p.password.isNullOrBlank() &&
            !Secrets.isEncrypted(p.url) &&
            !Secrets.isEncrypted(p.username) &&
            !Secrets.isEncrypted(p.password)
        val channels = db.channelDao().byProvider(p.id)
        val categories = db.categoryDao().allKinds(p.id)
        val movies = db.movieDao().countForProvider(p.id)
        val series = db.seriesDao().countForProvider(p.id)
        val favs = db.favouriteDao().allForProvider(p.id).size
        val prog = db.progressDao().all(p.id).size
        val catchUpProg = db.catchUpProgressDao().all(p.id).size
        val recents = db.recentDao().all(p.id).size
        val groups = db.customGroupDao().all(p.id).size
        val recordings = db.recordingDao().countForProvider(p.id)
        val rules = db.recordRuleDao().countForProvider(p.id)
        val reminders = db.reminderDao().byProvider(p.id).size
        val manualLinks = db.epgDao().links(p.id).count { it.manual }
        val editedChannels = channels.count {
            it.customName != null || it.customLogo != null || it.customNumber != null ||
                it.hidden || it.epgOffsetMinutes != null || it.sortOrder != null ||
                it.parentalLock || (!it.mergedAuto && it.mergedInto != null)
        }
        val editedCategories = categories.count {
            it.customName != null || it.pinned || it.parentalLock || it.locked ||
                it.hidden || it.sortBy != SortBy.PLAYLIST
        }
        val userScore = favs + prog + catchUpProg + recents + groups * 2 + recordings * 3 + rules * 3 +
            reminders * 2 + manualLinks * 2 + editedChannels + editedCategories
        return CandidateScore(
            provider = p,
            hasValidCredentials = validCreds,
            userDataScore = userScore,
            catalogueScore = channels.size + movies + series,
            isActive = p.id == storedActiveId,
            isEnabled = p.enabled,
        )
    }

    private suspend fun verifySafeRemoteIds(duplicates: List<ProviderEntity>): Boolean {
        for (dup in duplicates) {
            val channelsById = db.channelDao().byProvider(dup.id).associateBy { it.id }
            val moviesById = db.movieDao().byProvider(dup.id).associateBy { it.id }
            val seriesById = db.seriesDao().byProvider(dup.id).associateBy { it.id }
            for (fav in db.favouriteDao().allForProvider(dup.id)) {
                val remote = when (fav.kind) {
                    Kind.LIVE -> channelsById[fav.itemId]?.remoteId
                    Kind.MOVIE -> moviesById[fav.itemId]?.remoteId
                    Kind.SERIES -> seriesById[fav.itemId]?.remoteId
                }
                if (remote != null && remote.isBlank()) return false
            }
            for (prog in db.progressDao().all(dup.id)) {
                val remote = when (prog.kind) {
                    Kind.MOVIE -> moviesById[prog.itemId]?.remoteId
                    Kind.SERIES -> seriesById[prog.itemId]?.remoteId
                    Kind.LIVE -> null
                }
                if (remote != null && remote.isBlank()) return false
            }
            for (ch in channelsById.values) {
                val hasEdits = ch.customName != null || ch.customLogo != null || ch.customNumber != null ||
                    ch.hidden || ch.epgOffsetMinutes != null || ch.sortOrder != null || ch.parentalLock
                if (hasEdits && ch.remoteId.isBlank()) return false
            }
        }
        return true
    }

    private suspend fun consolidateGroupInTransaction(
        canonicalStart: ProviderEntity,
        duplicates: List<ProviderEntity>,
    ): PendingRecoveryJournalEntry {
        val catIdMap = HashMap<Long, Long>()
        val chIdMap = HashMap<Long, Long>()
        val groupIdMap = HashMap<Long, Long>()
        var canonical = canonicalStart
        lateinit var persistedEntry: PendingRecoveryJournalEntry

        db.withTransaction {
            for (dup in duplicates) {
                // 1. Merge provider-level attributes non-destructively.
                val mergedProvider = canonical.copy(
                    name = canonical.name.ifBlank { dup.name },
                    password = canonical.password?.takeIf { it.isNotBlank() } ?: dup.password,
                    userAgent = canonical.userAgent?.takeIf { it.isNotBlank() } ?: dup.userAgent,
                    epgOverrideUrls = (canonical.epgOverrideUrls + dup.epgOverrideUrls).distinctBy { normalizeEpgUrl(it) ?: it },
                    lastSync = listOfNotNull(canonical.lastSync, dup.lastSync).maxOrNull(),
                    nameStrip = canonical.nameStrip.ifBlank { dup.nameStrip },
                    categoryStrip = canonical.categoryStrip.ifBlank { dup.categoryStrip },
                    maxConnections = canonical.maxConnections ?: dup.maxConnections,
                    enabled = canonical.enabled || dup.enabled,
                    mergeOn = canonical.mergeOn && dup.mergeOn,
                    catchUpOffsetMinutes = if (canonical.catchUpOffsetMinutes != 0) canonical.catchUpOffsetMinutes else dup.catchUpOffsetMinutes,
                )
                if (mergedProvider != canonical) {
                    db.providerDao().update(mergedProvider)
                    canonical = mergedProvider
                }

                // 2. Reconcile categories by (kind, remoteId).
                val canonCats = db.categoryDao().allKinds(canonical.id).associateBy { it.kind to it.remoteId }.toMutableMap()
                val dupCats = db.categoryDao().allKinds(dup.id)
                val catsToUpdate = mutableListOf<CategoryEntity>()
                for (dc in dupCats) {
                    val existing = canonCats[dc.kind to dc.remoteId]
                    if (existing != null) {
                        catIdMap[dc.id] = existing.id
                        val updated = existing.copy(
                            hidden = existing.hidden || dc.hidden,
                            locked = existing.locked || dc.locked,
                            pinned = existing.pinned || dc.pinned,
                            parentalLock = existing.parentalLock || dc.parentalLock,
                            customName = existing.customName ?: dc.customName,
                            sortBy = if (existing.sortBy != SortBy.PLAYLIST) existing.sortBy else dc.sortBy,
                        )
                        if (updated != existing) {
                            catsToUpdate += updated
                            canonCats[dc.kind to dc.remoteId] = updated
                        }
                    } else {
                        val insertedId = db.categoryDao().insertOne(dc.copy(id = 0, providerId = canonical.id))
                        catIdMap[dc.id] = insertedId
                        canonCats[dc.kind to dc.remoteId] = dc.copy(id = insertedId, providerId = canonical.id)
                    }
                }
                if (catsToUpdate.isNotEmpty()) db.categoryDao().update(catsToUpdate)

                // 3. Reconcile channels by remoteId (preserving user edits, custom numbers, locks, logos, and merges).
                val canonChannels = db.channelDao().byProvider(canonical.id).associateBy { it.remoteId }.toMutableMap()
                val usedCustomNumbers = canonChannels.values.mapNotNullTo(HashSet()) { it.customNumber }
                val dupChannels = db.channelDao().byProvider(dup.id)
                for (dch in dupChannels) {
                    val mappedCatId = dch.categoryId?.let { catIdMap[it] }
                    val existing = canonChannels[dch.remoteId]
                    if (existing != null) {
                        chIdMap[dch.id] = existing.id
                        val adoptedNumber = existing.customNumber
                            ?: dch.customNumber?.takeIf { it !in usedCustomNumbers }?.also { usedCustomNumbers += it }
                        val updated = existing.copy(
                            customName = existing.customName ?: dch.customName,
                            customLogo = existing.customLogo ?: dch.customLogo,
                            customNumber = adoptedNumber,
                            hidden = existing.hidden || dch.hidden,
                            epgOffsetMinutes = existing.epgOffsetMinutes ?: dch.epgOffsetMinutes,
                            packLogo = existing.packLogo ?: dch.packLogo,
                            builtinLogo = existing.builtinLogo ?: dch.builtinLogo,
                            epgLogo = existing.epgLogo ?: dch.epgLogo,
                            sortOrder = existing.sortOrder ?: dch.sortOrder,
                            parentalLock = existing.parentalLock || dch.parentalLock,
                            archiveDays = existing.archiveDays ?: dch.archiveDays,
                            catchupSource = existing.catchupSource ?: dch.catchupSource,
                        )
                        if (updated != existing) {
                            db.channelDao().update(updated)
                            canonChannels[dch.remoteId] = updated
                        }
                    } else {
                        val adoptedNumber = dch.customNumber?.takeIf { it !in usedCustomNumbers }?.also { usedCustomNumbers += it }
                        val copy = dch.copy(
                            id = 0,
                            providerId = canonical.id,
                            categoryId = mappedCatId,
                            customNumber = adoptedNumber,
                            mergedInto = null,
                            mergeHead = false,
                        )
                        val insertedId = db.channelDao().insertOne(copy)
                        chIdMap[dch.id] = insertedId
                        canonChannels[dch.remoteId] = copy.copy(id = insertedId)
                    }
                }
                // Pass 2: remap manual and automatic channel merges onto canonical IDs.
                val canonById = canonChannels.values.associateBy { it.id }
                for (dch in dupChannels) {
                    val dupHeadId = dch.mergedInto ?: continue
                    val canonMemberId = chIdMap[dch.id] ?: continue
                    val canonHeadId = chIdMap[dupHeadId] ?: continue
                    if (canonMemberId == canonHeadId) continue
                    val currentMember = canonById[canonMemberId] ?: continue
                    if (currentMember.mergedInto == null) {
                        db.channelDao().setMergedInto(listOf(canonMemberId), canonHeadId, dch.mergedAuto)
                    }
                }

                // 4. Reconcile movies by remoteId.
                val canonMovies = db.movieDao().byProvider(canonical.id).associateBy { it.remoteId }.toMutableMap()
                val movieIdMap = HashMap<Long, Long>()
                for (dm in db.movieDao().byProvider(dup.id)) {
                    val mappedCatId = dm.categoryId?.let { catIdMap[it] }
                    val existing = canonMovies[dm.remoteId]
                    if (existing != null) {
                        movieIdMap[dm.id] = existing.id
                        val updated = existing.copy(
                            poster = existing.poster ?: dm.poster,
                            backdrop = existing.backdrop ?: dm.backdrop,
                            plot = existing.plot ?: dm.plot,
                            genre = existing.genre ?: dm.genre,
                            director = existing.director ?: dm.director,
                            cast = existing.cast ?: dm.cast,
                            durationSecs = existing.durationSecs ?: dm.durationSecs,
                        )
                        if (updated != existing) {
                            db.movieDao().update(updated)
                            canonMovies[dm.remoteId] = updated
                        }
                    } else {
                        val copy = dm.copy(id = 0, providerId = canonical.id, categoryId = mappedCatId)
                        val insertedId = db.movieDao().insertOne(copy)
                        movieIdMap[dm.id] = insertedId
                        canonMovies[dm.remoteId] = copy.copy(id = insertedId)
                    }
                }

                // 5. Reconcile series & episodes by remoteId.
                val canonSeries = db.seriesDao().byProvider(canonical.id).associateBy { it.remoteId }.toMutableMap()
                val seriesIdMap = HashMap<Long, Long>()
                for (ds in db.seriesDao().byProvider(dup.id)) {
                    val mappedCatId = ds.categoryId?.let { catIdMap[it] }
                    val existing = canonSeries[ds.remoteId]
                    val targetSeriesId = if (existing != null) {
                        val updated = existing.copy(
                            poster = existing.poster ?: ds.poster,
                            backdrop = existing.backdrop ?: ds.backdrop,
                            plot = existing.plot ?: ds.plot,
                            genre = existing.genre ?: ds.genre,
                        )
                        if (updated != existing) {
                            db.seriesDao().update(updated)
                            canonSeries[ds.remoteId] = updated
                        }
                        existing.id
                    } else {
                        val copy = ds.copy(id = 0, providerId = canonical.id, categoryId = mappedCatId)
                        val insertedId = db.seriesDao().insertOne(copy)
                        canonSeries[ds.remoteId] = copy.copy(id = insertedId)
                        insertedId
                    }
                    seriesIdMap[ds.id] = targetSeriesId
                    val dupEpisodes = db.seriesDao().episodes(ds.id)
                    if (dupEpisodes.isNotEmpty()) {
                        val canonEpRemotes = db.seriesDao().episodes(targetSeriesId).mapTo(HashSet()) { it.remoteId }
                        val missingEpisodes = dupEpisodes
                            .filter { it.remoteId !in canonEpRemotes }
                            .map { it.copy(id = 0, seriesId = targetSeriesId) }
                        if (missingEpisodes.isNotEmpty()) db.seriesDao().upsertEpisodes(missingEpisodes)
                    }
                }

                // 6. Reconcile favourites (LIVE, MOVIE, SERIES) preserving order & earliest/best sortOrder.
                val canonFavs = db.favouriteDao().allForProvider(canonical.id)
                    .associateBy { it.kind to it.itemId }
                    .toMutableMap()
                for (df in db.favouriteDao().allForProvider(dup.id)) {
                    val mappedItemId = when (df.kind) {
                        Kind.LIVE -> chIdMap[df.itemId]
                        Kind.MOVIE -> movieIdMap[df.itemId]
                        Kind.SERIES -> seriesIdMap[df.itemId]
                    } ?: continue
                    val existing = canonFavs[df.kind to mappedItemId]
                    val merged = if (existing == null) {
                        FavouriteEntity(
                            providerId = canonical.id,
                            kind = df.kind,
                            itemId = mappedItemId,
                            addedAt = df.addedAt,
                            sortOrder = df.sortOrder,
                        )
                    } else {
                        existing.copy(
                            addedAt = maxOf(existing.addedAt, df.addedAt),
                            sortOrder = minOf(existing.sortOrder, df.sortOrder),
                        )
                    }
                    if (merged != existing) {
                        db.favouriteDao().add(merged)
                        canonFavs[df.kind to mappedItemId] = merged
                    }
                }
                db.favouriteDao().deleteForProvider(dup.id)

                // 7. Reconcile watch history / progress (newest updatedAt wins deterministically).
                val canonProgress = db.progressDao().all(canonical.id)
                    .associateBy { Triple(it.kind, it.itemId, it.episode) }
                    .toMutableMap()
                for (dp in db.progressDao().all(dup.id)) {
                    val mappedItemId = when (dp.kind) {
                        Kind.MOVIE -> movieIdMap[dp.itemId]
                        Kind.SERIES -> seriesIdMap[dp.itemId]
                        Kind.LIVE -> chIdMap[dp.itemId]
                    } ?: continue
                    val key = Triple(dp.kind, mappedItemId, dp.episode)
                    val existing = canonProgress[key]
                    if (existing == null || dp.updatedAt > existing.updatedAt) {
                        val merged = dp.copy(providerId = canonical.id, itemId = mappedItemId)
                        db.progressDao().upsert(merged)
                        canonProgress[key] = merged
                    }
                }
                db.progressDao().deleteForProvider(dup.id)

                // 8. Reconcile recently watched channels (newest watchedAt wins).
                val canonRecents = db.recentDao().all(canonical.id).associateBy { it.channelId }.toMutableMap()
                for (dr in db.recentDao().all(dup.id)) {
                    val mappedChId = chIdMap[dr.channelId] ?: continue
                    val existing = canonRecents[mappedChId]
                    if (existing == null || dr.watchedAt > existing.watchedAt) {
                        db.recentDao().record(canonical.id, mappedChId, dr.watchedAt)
                        canonRecents[mappedChId] = dr.copy(providerId = canonical.id, channelId = mappedChId)
                    }
                }
                db.recentDao().deleteForProvider(dup.id)

                // 9. Reconcile custom groups & member ordering.
                val canonGroups = db.customGroupDao().all(canonical.id)
                    .associateBy { it.name.trim().lowercase() }
                    .toMutableMap()
                for (dg in db.customGroupDao().all(dup.id)) {
                    val nameKey = dg.name.trim().lowercase()
                    val existing = canonGroups[nameKey]
                    val targetGroupId = if (existing != null) {
                        existing.id
                    } else {
                        val newId = db.customGroupDao().create(canonical.id, dg.name)
                        db.customGroupDao().setPlacement(newId, dg.placement)
                        db.customGroupDao().setSortBy(newId, dg.sortBy)
                        canonGroups[nameKey] = dg.copy(id = newId, providerId = canonical.id)
                        newId
                    }
                    groupIdMap[dg.id] = targetGroupId
                    for (member in db.customGroupDao().members(dg.id)) {
                        val mappedChId = chIdMap[member.channelId] ?: continue
                        db.customGroupDao().addChannel(targetGroupId, mappedChId)
                    }
                }
                db.customGroupDao().deleteForProvider(dup.id)

                // 10. Reconcile programme reminders.
                val canonReminderKeys = db.reminderDao().byProvider(canonical.id)
                    .mapTo(HashSet()) { it.channelId to it.programmeStart }
                val dupReminders = db.reminderDao().byProvider(dup.id)
                for (rem in dupReminders) {
                    val mappedChId = chIdMap[rem.channelId] ?: continue
                    if (canonReminderKeys.add(mappedChId to rem.programmeStart)) {
                        db.reminderDao().insert(
                            ReminderEntity(
                                channelId = mappedChId,
                                programmeStart = rem.programmeStart,
                                title = rem.title,
                            ),
                        )
                    }
                }
                if (dupReminders.isNotEmpty()) db.reminderDao().delete(dupReminders)

                // 11. Reconcile recording rules, seen episodes, and recordings.
                val canonRules = db.recordRuleDao().byProvider(canonical.id).toMutableList()
                val ruleIdMap = HashMap<Long, Long>()
                for (dRule in db.recordRuleDao().byProvider(dup.id)) {
                    val mappedChannelId = dRule.channelId?.let { chIdMap[it] }
                    val mappedCatIds = dRule.categories.mapNotNull { catIdMap[it] }.distinct().sorted().joinToString(",")
                    val existing = canonRules.firstOrNull { r ->
                        r.text.trim().equals(dRule.text.trim(), ignoreCase = true) &&
                            r.keyword == dRule.keyword &&
                            r.channelId == mappedChannelId &&
                            r.anyChannel == dRule.anyChannel &&
                            r.categoryIds == mappedCatIds &&
                            r.server == dRule.server
                    }
                    val targetRuleId = if (existing != null) {
                        existing.id
                    } else {
                        val inserted = db.recordRuleDao().upsert(
                            RecordRuleEntity(
                                providerId = canonical.id,
                                text = dRule.text,
                                keyword = dRule.keyword,
                                channelId = mappedChannelId,
                                anyChannel = dRule.anyChannel,
                                categoryIds = mappedCatIds,
                                server = dRule.server,
                            ),
                        )
                        canonRules += dRule.copy(
                            id = inserted,
                            providerId = canonical.id,
                            channelId = mappedChannelId,
                            categoryIds = mappedCatIds,
                        )
                        inserted
                    }
                    ruleIdMap[dRule.id] = targetRuleId
                    for (ep in db.recordRuleDao().seen(dRule.id)) {
                        db.recordRuleDao().markSeen(targetRuleId, ep)
                    }
                    db.recordRuleDao().delete(dRule.id)
                }
                for (rec in db.recordingDao().byProvider(dup.id)) {
                    db.recordingDao().update(
                        rec.copy(
                            providerId = canonical.id,
                            channelId = rec.channelId?.let { chIdMap[it] ?: it },
                            ruleId = rec.ruleId?.let { ruleIdMap[it] ?: it },
                        ),
                    )
                }

                // 12. Reconcile EPG sources & manual/auto EPG links before removing redundant sources.
                val canonOwnUrls = providers.ownEpgUrls(canonical).mapTo(HashSet()) { normalizeEpgUrl(it) ?: it }
                val dupOwnUrls = providers.ownEpgUrls(dup).mapTo(HashSet()) { normalizeEpgUrl(it) ?: it }
                val canonSources = db.epgDao().sources(canonical.id).toMutableList()
                val dupSources = db.epgDao().sources(dup.id)
                var nextPriority = (canonSources.maxOfOrNull { it.priority } ?: -1) + 1
                val epgSourceMap = HashMap<Long, Long>()
                val redundantSources = mutableListOf<EpgSourceEntity>()

                for (ds in dupSources) {
                    val dupNorm = normalizeEpgUrl(ds.url) ?: ds.url
                    val dupIsOwn = ds.origin == ORIGIN_PLAYLIST && (dupNorm in dupOwnUrls || isXtreamOwnXmltv(ds.url, canonical))
                    val matchingCanon = canonSources.firstOrNull { cs ->
                        val canonNorm = normalizeEpgUrl(cs.url) ?: cs.url
                        val canonIsOwn = cs.origin == ORIGIN_PLAYLIST && (canonNorm in canonOwnUrls || isXtreamOwnXmltv(cs.url, canonical))
                        (dupIsOwn && canonIsOwn) || (cs.origin == ds.origin && canonNorm == dupNorm)
                    }
                    if (matchingCanon != null) {
                        epgSourceMap[ds.id] = matchingCanon.id
                        val updatedSource = matchingCanon.copy(
                            offsetMinutes = if (matchingCanon.offsetMinutes != 0) matchingCanon.offsetMinutes else ds.offsetMinutes,
                            name = matchingCanon.name?.takeIf { it.isNotBlank() } ?: ds.name,
                        )
                        if (updatedSource != matchingCanon) {
                            db.epgDao().updateSource(updatedSource)
                            val idx = canonSources.indexOfFirst { it.id == matchingCanon.id }
                            if (idx >= 0) canonSources[idx] = updatedSource
                        }
                        redundantSources += ds
                    } else {
                        // Legitimate extra EPG source configured on the duplicate: preserve by moving to canonical.
                        db.epgDao().moveSource(ds.id, canonical.id, nextPriority++)
                        epgSourceMap[ds.id] = ds.id
                        canonSources += ds.copy(providerId = canonical.id, priority = nextPriority - 1)
                    }
                }

                val retainedSourceIds = canonSources.mapTo(HashSet()) { it.id }
                val canonLinks = db.epgDao().links(canonical.id).associateBy { it.channelId }.toMutableMap()
                val remappedLinks = mutableListOf<EpgLinkEntity>()
                for (dl in db.epgDao().links(dup.id)) {
                    val mappedChId = chIdMap[dl.channelId] ?: continue
                    val existing = canonLinks[mappedChId]
                    val shouldAdopt = when {
                        dl.manual -> existing == null || !existing.manual
                        else -> existing == null
                    }
                    if (!shouldAdopt) continue
                    val remapped = if (dl.isNoGuide) {
                        EpgLinkEntity.noGuide(mappedChId)
                    } else {
                        val mappedSrcId = epgSourceMap[dl.sourceId] ?: dl.sourceId
                        if (mappedSrcId !in retainedSourceIds) continue
                        val mappedFillSrcId = dl.fillSourceId?.let { f -> (epgSourceMap[f] ?: f).takeIf { it in retainedSourceIds } }
                        EpgLinkEntity(
                            channelId = mappedChId,
                            sourceId = mappedSrcId,
                            xmltvId = dl.xmltvId,
                            manual = dl.manual,
                            fillSourceId = mappedFillSrcId,
                            fillXmltvId = if (mappedFillSrcId != null) dl.fillXmltvId else null,
                        )
                    }
                    remappedLinks += remapped
                    canonLinks[mappedChId] = remapped
                }
                if (remappedLinks.isNotEmpty()) db.epgDao().upsertLinks(remappedLinks)
                db.epgDao().deleteLinksForProvider(dup.id)
                for (rs in redundantSources) {
                    db.programmeDao().deleteForSource(rs.id)
                    db.epgDao().deleteLinksForSource(rs.id)
                    db.epgDao().deleteSource(rs.id)
                }

                // 13. Reconcile catch-up links.
                val canonCatchUpIds = db.catchUpLinkDao().byProvider(canonical.id).mapTo(HashSet()) { it.channelId }
                val remappedCatchUp = db.catchUpLinkDao().byProvider(dup.id).mapNotNull { link ->
                    val mappedChId = chIdMap[link.channelId] ?: return@mapNotNull null
                    val mappedDonorId = chIdMap[link.donorChannelId] ?: return@mapNotNull null
                    if (mappedChId in canonCatchUpIds) return@mapNotNull null
                    canonCatchUpIds += mappedChId
                    CatchUpLinkEntity(
                        channelId = mappedChId,
                        providerId = canonical.id,
                        donorChannelId = mappedDonorId,
                        donorArchiveDays = link.donorArchiveDays,
                        confidence = link.confidence,
                        updatedAt = link.updatedAt,
                    )
                }
                if (remappedCatchUp.isNotEmpty()) db.catchUpLinkDao().upsertAll(remappedCatchUp)
                db.catchUpLinkDao().deleteForProvider(dup.id)

                // 13b. Reconcile catch-up Continue Watching progress before duplicate provider/channels are removed.
                val canonCatchUpProg = db.catchUpProgressDao().all(canonical.id)
                    .associateBy { it.channelId to it.programmeStart }
                    .toMutableMap()
                for (dp in db.catchUpProgressDao().all(dup.id)) {
                    val mappedChId = chIdMap[dp.channelId] ?: continue
                    val mappedDonorId = chIdMap[dp.donorChannelId] ?: mappedChId
                    val key = mappedChId to dp.programmeStart
                    val existing = canonCatchUpProg[key]
                    val merged = when {
                        existing == null -> dp.copy(
                            providerId = canonical.id,
                            channelId = mappedChId,
                            donorChannelId = mappedDonorId,
                        )
                        dp.updatedAt > existing.updatedAt -> dp.copy(
                            providerId = canonical.id,
                            channelId = mappedChId,
                            donorChannelId = mappedDonorId,
                        )
                        dp.updatedAt == existing.updatedAt -> existing.copy(
                            positionMs = maxOf(existing.positionMs, dp.positionMs),
                            completed = existing.completed || dp.completed,
                            dismissedAt = existing.dismissedAt ?: dp.dismissedAt,
                        )
                        else -> existing
                    }
                    if (merged != existing) {
                        db.catchUpProgressDao().upsert(merged)
                        canonCatchUpProg[key] = merged
                    }
                }
                db.catchUpProgressDao().deleteForProvider(dup.id)

                // 13c. Preserve deleted-recording tombstones and remap server/channel references from the duplicate.
                val dupServerPrefix = "server:${dup.id}:"
                for (tombstone in db.deletedRecordingDao().all()) {
                    val mappedChannelId = tombstone.channelId?.let { chIdMap[it] ?: it }
                    if (tombstone.fileKey.startsWith(dupServerPrefix)) {
                        val remappedKey = "server:${canonical.id}:${tombstone.fileKey.removePrefix(dupServerPrefix)}"
                        db.deletedRecordingDao().upsert(
                            tombstone.copy(
                                fileKey = remappedKey,
                                channelId = mappedChannelId,
                            ),
                        )
                        if (remappedKey != tombstone.fileKey) {
                            db.deletedRecordingDao().delete(tombstone.fileKey)
                        }
                    } else if (mappedChannelId != tombstone.channelId) {
                        db.deletedRecordingDao().upsert(tombstone.copy(channelId = mappedChannelId))
                    }
                }

                // 14. Reconcile custom name rules & hide rules.
                val canonNameRules = db.ruleDao().nameRules(canonical.id)
                val existingCustomRules = canonNameRules
                    .filter { it.type != NameRuleType.BUILTIN }
                    .mapTo(HashSet()) { Triple(it.type, it.pattern, it.replacement) }
                var nextRuleOrder = (canonNameRules.maxOfOrNull { it.order } ?: -1) + 1
                val extraNameRules = db.ruleDao().nameRules(dup.id)
                    .filter { it.type != NameRuleType.BUILTIN }
                    .filter { existingCustomRules.add(Triple(it.type, it.pattern, it.replacement)) }
                    .map { NameRuleEntity(providerId = canonical.id, order = nextRuleOrder++, enabled = it.enabled, type = it.type, pattern = it.pattern, replacement = it.replacement) }
                if (extraNameRules.isNotEmpty()) db.ruleDao().insertNameRules(extraNameRules)

                val existingHideRules = db.ruleDao().allHideRules(canonical.id).mapTo(HashSet()) { it.kind to it.regex }
                for (hr in db.ruleDao().allHideRules(dup.id)) {
                    if (existingHideRules.add(hr.kind to hr.regex)) {
                        db.ruleDao().insertHideRule(HideRuleEntity(providerId = canonical.id, kind = hr.kind, regex = hr.regex))
                    }
                }

                // 15. Final safety validation before deleting duplicate provider row.
                check(db.recordingDao().countForProvider(dup.id) == 0) { "Unreconciled recordings remain for provider ${dup.id}" }
                check(db.recordRuleDao().countForProvider(dup.id) == 0) { "Unreconciled record rules remain for provider ${dup.id}" }
            }

            // 16. Persist durable, credential-free recovery journal BEFORE deleting duplicate provider rows and committing Room.
            // If process death occurs after Room commits, next launch resumes post-transaction reconciliation using these exact maps.
            persistedEntry = PendingRecoveryJournalEntry(
                canonicalId = canonical.id,
                canonicalName = canonical.name,
                duplicateIds = duplicates.map { it.id },
                categoryIdMap = catIdMap.toMap(),
                channelIdMap = chIdMap.toMap(),
                groupIdMap = groupIdMap.toMap(),
            )
            persistJournalEntry(persistedEntry)
            onStageCheckpoint(RecoveryStage.AFTER_JOURNAL_WRITE_BEFORE_DB_COMMIT)

            for (dup in duplicates) {
                // Delete items before categories to avoid redundant SET NULL cascades, then delete duplicate provider.
                db.channelDao().deleteForProvider(dup.id)
                db.movieDao().deleteForProvider(dup.id)
                db.seriesDao().deleteForProvider(dup.id)
                db.providerDao().delete(dup)
            }

            db.channelDao().refreshMergeHeads(canonical.id)
            db.epgDao().refreshEpgLogos(canonical.id)
        }

        return persistedEntry
    }

    private suspend fun reconcilePostTransactionState(initialEntry: PendingRecoveryJournalEntry) {
        var entry = initialEntry
        val dupSet = entry.duplicateIds.toSet()

        // 1. Remap active_provider_id in DataStore if it pointed to a consolidated duplicate (idempotent).
        if (!entry.activeProviderDone) {
            prefs.edit { p ->
                val currentActive = p[activeKey]
                if (currentActive in dupSet) {
                    p[activeKey] = entry.canonicalId
                }
            }
            entry = entry.copy(activeProviderDone = true)
            persistJournalEntry(entry)
            onStageCheckpoint(RecoveryStage.AFTER_ACTIVE_PROVIDER_REMAP)
        }

        // 2. Remap AppSettings references (playlistOrder, lastLiveChannelId, lastLiveEntryKey, lastGuideCategories, delays, nameGuideChannels) (idempotent).
        if (!entry.settingsDone) {
            settings.update { s ->
                val remappedOrder = s.playlistOrder
                    .split(',')
                    .mapNotNull { it.trim().toLongOrNull() }
                    .map { if (it in dupSet) entry.canonicalId else it }
                    .distinct()
                    .joinToString(",")

                val remappedLastChannel = s.lastLiveChannelId?.let { entry.channelIdMap[it] ?: it }
                val remappedLastEntry = s.lastLiveEntryKey?.let { remapEntryKey(it, entry) }

                val remappedGuideCats = LinkedHashMap<Long, String>()
                s.lastGuideCategories[entry.canonicalId]?.let { remappedGuideCats[entry.canonicalId] = it }
                s.lastGuideCategories.forEach { (pid, entryKey) ->
                    when {
                        pid == entry.canonicalId -> Unit
                        pid in dupSet -> {
                            if (entry.canonicalId !in remappedGuideCats) {
                                remappedGuideCats[entry.canonicalId] = remapEntryKey(entryKey, entry)
                            }
                        }
                        else -> remappedGuideCats[pid] = entryKey
                    }
                }

                val parsedDelays = parseChannelDelays(s.channelAudioDelays)
                val remappedDelays = LinkedHashMap<String, Int>()
                parsedDelays.forEach { (k, ms) ->
                    val pid = k.substringBefore(':', "").toLongOrNull()
                    if (pid != null && pid !in dupSet) remappedDelays[k] = ms
                }
                parsedDelays.forEach { (k, ms) ->
                    val pid = k.substringBefore(':', "").toLongOrNull()
                    if (pid != null && pid in dupSet) {
                        val remoteId = k.substringAfter(':', "")
                        if (remoteId.isNotEmpty()) {
                            remappedDelays.putIfAbsent(channelDelayKey(entry.canonicalId, remoteId), ms)
                        }
                    }
                }

                val remappedNameGuide = s.nameGuideChannels.mapTo(LinkedHashSet()) { k ->
                    val pid = k.substringBefore(':', "").toLongOrNull()
                    if (pid != null && pid in dupSet) {
                        val remoteId = k.substringAfter(':', "")
                        if (remoteId.isNotEmpty()) "${entry.canonicalId}:$remoteId" else k
                    } else k
                }

                s.copy(
                    playlistOrder = remappedOrder,
                    lastLiveChannelId = remappedLastChannel,
                    lastLiveEntryKey = remappedLastEntry,
                    lastGuideCategories = remappedGuideCats,
                    channelAudioDelays = remappedDelays.encodeChannelDelays(),
                    nameGuideChannels = remappedNameGuide,
                )
            }
            entry = entry.copy(settingsDone = true)
            persistJournalEntry(entry)
            onStageCheckpoint(RecoveryStage.AFTER_SETTINGS_REMAP)
        }

        // 3. Consolidate cached subscription state cleanly without triggering false renewal/expiry alerts (idempotent).
        if (!entry.subscriptionsDone) {
            subscriptions?.consolidateProviders(
                canonicalId = entry.canonicalId,
                duplicateIds = entry.duplicateIds,
                canonicalName = entry.canonicalName,
            )
            entry = entry.copy(subscriptionsDone = true)
            persistJournalEntry(entry)
            onStageCheckpoint(RecoveryStage.AFTER_SUBSCRIPTIONS_CONSOLIDATE)
        }

        // 4. Preserve unpacked logo packs if canonical lacked one and clean up duplicate folders (idempotent).
        if (!entry.logoPackDone) {
            entry.duplicateIds.forEach { dupId ->
                logoPack?.consolidateProvider(entry.canonicalId, dupId)
            }
            entry = entry.copy(logoPackDone = true)
            persistJournalEntry(entry)
            onStageCheckpoint(RecoveryStage.AFTER_LOGO_PACK_CONSOLIDATE)
        }

        // 5. Remap any associated Stremio auto-link playlist references onto the canonical playlist ID (idempotent).
        entry.duplicateIds.forEach { dupId ->
            runCatching { onRemapPlaylistId(dupId, entry.canonicalId) }
        }

        onStageCheckpoint(RecoveryStage.BEFORE_JOURNAL_CLEAR)
        removeJournalEntry(entry.canonicalId, entry.duplicateIds)
    }

    private suspend fun readJournalResult(): JournalReadResult {
        val raw = prefs.data.first()[journalKey] ?: return JournalReadResult.Empty
        if (raw.isBlank()) {
            return JournalReadResult.Corrupt(rawLength = raw.length, cause = "BlankJournal")
        }
        return try {
            val decoded = json.decodeFromString(RecoveryJournal.serializer(), raw)
            if (decoded.pending.isEmpty()) JournalReadResult.Empty else JournalReadResult.Loaded(decoded)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            JournalReadResult.Corrupt(rawLength = raw.length, cause = e::class.simpleName ?: "DecodeError")
        }
    }

    private fun decodeExistingJournalOrThrow(raw: String?): RecoveryJournal {
        if (raw == null) return RecoveryJournal()
        if (raw.isBlank()) throw IllegalStateException("Refusing to overwrite blank/corrupt recovery journal")
        return try {
            json.decodeFromString(RecoveryJournal.serializer(), raw)
        } catch (e: Exception) {
            throw IllegalStateException("Refusing to overwrite corrupt recovery journal (${e::class.simpleName})", e)
        }
    }

    private suspend fun persistJournalEntry(entry: PendingRecoveryJournalEntry) {
        prefs.edit { p ->
            val current = decodeExistingJournalOrThrow(p[journalKey])
            val filtered = current.pending.filterNot {
                it.canonicalId == entry.canonicalId && it.duplicateIds == entry.duplicateIds
            }
            val updated = RecoveryJournal(pending = filtered + entry)
            p[journalKey] = json.encodeToString(RecoveryJournal.serializer(), updated)
        }
    }

    private suspend fun removeJournalEntry(canonicalId: Long, duplicateIds: List<Long>) {
        prefs.edit { p ->
            val current = decodeExistingJournalOrThrow(p[journalKey])
            val remaining = current.pending.filterNot {
                it.canonicalId == canonicalId && it.duplicateIds == duplicateIds
            }
            if (remaining.isEmpty()) {
                p.remove(journalKey)
            } else {
                p[journalKey] = json.encodeToString(RecoveryJournal.serializer(), RecoveryJournal(pending = remaining))
            }
        }
    }

    private fun remapEntryKey(key: String, entry: PendingRecoveryJournalEntry): String = when {
        key.startsWith("c") -> key.drop(1).toLongOrNull()?.let { entry.categoryIdMap[it] }?.let { "c$it" } ?: key
        key.startsWith("g") -> key.drop(1).toLongOrNull()?.let { entry.groupIdMap[it] }?.let { "g$it" } ?: key
        else -> key
    }

    private fun isXtreamOwnXmltv(url: String, canonical: ProviderEntity): Boolean {
        val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return false
        val path = uri.rawPath.orEmpty().lowercase()
        if (!path.endsWith("/xmltv.php")) return false
        val canonHost = runCatching { java.net.URI(canonical.url.trim()).host?.lowercase() }.getOrNull() ?: return false
        return uri.host?.lowercase() == canonHost
    }

    companion object {
        private const val TAG = "DuplicateRecovery"
        internal const val RECOVERY_COMPLETED_KEY = "duplicate_xtream_recovery_v132_done"
        internal const val RECOVERY_JOURNAL_KEY = "duplicate_xtream_recovery_journal_v1"
    }
}
