package com.matflixtv.app.data.repo

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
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
import kotlinx.coroutines.flow.first

/** Summary of a one-time duplicate Xtream playlist recovery pass (never contains credentials). */
data class DuplicateRecoveryReport(
    val alreadyCompleted: Boolean = false,
    val groupsFound: Int = 0,
    val groupsConsolidated: Int = 0,
    val duplicatesRemoved: Int = 0,
    val deferredGroups: Int = 0,
    val skippedConflicts: Int = 0,
    val canonicalByDuplicate: Map<Long, Long> = emptyMap(),
)

/**
 * One-time transactional recovery for installations affected by duplicate Xtream Codes playlists.
 *
 * - Consolidates only when `(ProviderType.XTREAM, normalisedServerUrl, trimmedUsername)` matches with high confidence.
 * - Never merges distinct usernames, differing schemes/ports/paths, or undecryptable/blank credentials.
 * - Reconciles all dependent user data, catalogue items (by `remoteId`), EPG sources/links, recordings,
 *   rules, reminders, subscriptions, logo packs, and DataStore preferences before deleting duplicate rows.
 * - Persists a completion marker only once all eligible duplicate groups finish cleanly, making interrupted
 *   or deferred runs safe to retry on the next launch.
 */
class DuplicatePlaylistRecovery(
    private val db: AppDatabase,
    private val prefs: DataStore<Preferences>,
    private val settings: SettingsRepository,
    private val providers: ProviderRepository,
    private val subscriptions: SubscriptionRepository? = null,
    private val logoPack: LogoPackRepository? = null,
) {
    private val completedKey = booleanPreferencesKey(RECOVERY_COMPLETED_KEY)
    private val activeKey = longPreferencesKey("active_provider_id")

    private data class CandidateScore(
        val provider: ProviderEntity,
        val hasValidCredentials: Boolean,
        val userDataScore: Int,
        val catalogueScore: Int,
        val isActive: Boolean,
        val isEnabled: Boolean,
    )

    private data class GroupMergeMaps(
        val canonicalId: Long,
        val canonicalName: String,
        val duplicateIds: List<Long>,
        val categoryIdMap: Map<Long, Long>,
        val channelIdMap: Map<Long, Long>,
        val groupIdMap: Map<Long, Long>,
    )

    /** Runs one-time recovery if not yet completed. Safe to call on every app start before background sync/EPG work. */
    suspend fun runOnce(): DuplicateRecoveryReport = providers.withProviderMutationLock {
        if (prefs.data.first()[completedKey] == true) {
            return@withProviderMutationLock DuplicateRecoveryReport(alreadyCompleted = true)
        }
        val allProviders = db.providerDao().all()
        val storedActiveId = prefs.data.first()[activeKey]
        val duplicateGroups = allProviders
            .filter { it.type == ProviderType.XTREAM }
            .mapNotNull { p -> p.xtreamAccountKey()?.let { key -> key to p } }
            .groupBy({ it.first }, { it.second })
            .filterValues { it.size > 1 }

        if (duplicateGroups.isEmpty()) {
            prefs.edit { it[completedKey] = true }
            return@withProviderMutationLock DuplicateRecoveryReport(groupsFound = 0)
        }

        var groupsConsolidated = 0
        var duplicatesRemoved = 0
        var deferredGroups = 0
        var skippedConflicts = 0
        val canonicalByDuplicate = LinkedHashMap<Long, Long>()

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

            // Safety gate 1: never delete a provider that has an active recording in progress.
            val hasRunningRecording = duplicates.any { dup ->
                db.recordingDao().byProvider(dup.id).any { it.status == RecStatus.RECORDING }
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

            val mergeMaps = try {
                consolidateGroupInTransaction(canonical, duplicates)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                skippedConflicts++
                Log.e(TAG, "Duplicate consolidation aborted for ${key.safeLogLabel()} (${e::class.simpleName})", e)
                continue
            }

            reconcilePostTransactionState(mergeMaps)
            groupsConsolidated++
            duplicatesRemoved += duplicates.size
            duplicates.forEach { canonicalByDuplicate[it.id] = canonical.id }
            Log.i(TAG, "Consolidated ${duplicates.size} duplicate Xtream playlist(s) into provider=${canonical.id} (${key.safeLogLabel()})")
        }

        if (deferredGroups == 0 && skippedConflicts == 0) {
            prefs.edit { it[completedKey] = true }
        }
        DuplicateRecoveryReport(
            alreadyCompleted = false,
            groupsFound = duplicateGroups.size,
            groupsConsolidated = groupsConsolidated,
            duplicatesRemoved = duplicatesRemoved,
            deferredGroups = deferredGroups,
            skippedConflicts = skippedConflicts,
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
        val userScore = favs + prog + recents + groups * 2 + recordings * 3 + rules * 3 +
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
    ): GroupMergeMaps {
        val catIdMap = HashMap<Long, Long>()
        val chIdMap = HashMap<Long, Long>()
        val groupIdMap = HashMap<Long, Long>()
        var canonical = canonicalStart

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

                // Delete items before categories to avoid redundant SET NULL cascades, then delete duplicate provider.
                db.channelDao().deleteForProvider(dup.id)
                db.movieDao().deleteForProvider(dup.id)
                db.seriesDao().deleteForProvider(dup.id)
                db.providerDao().delete(dup)
            }

            db.channelDao().refreshMergeHeads(canonical.id)
            db.epgDao().refreshEpgLogos(canonical.id)
        }

        return GroupMergeMaps(
            canonicalId = canonical.id,
            canonicalName = canonical.name,
            duplicateIds = duplicates.map { it.id },
            categoryIdMap = catIdMap,
            channelIdMap = chIdMap,
            groupIdMap = groupIdMap,
        )
    }

    private suspend fun reconcilePostTransactionState(maps: GroupMergeMaps) {
        val dupSet = maps.duplicateIds.toSet()

        // 1. Remap active_provider_id in DataStore if it pointed to a consolidated duplicate.
        prefs.edit { p ->
            val currentActive = p[activeKey]
            if (currentActive in dupSet) {
                p[activeKey] = maps.canonicalId
            }
        }

        // 2. Remap AppSettings references (playlistOrder, lastLiveChannelId, lastLiveEntryKey, lastGuideCategories, delays, nameGuideChannels).
        settings.update { s ->
            val remappedOrder = s.playlistOrder
                .split(',')
                .mapNotNull { it.trim().toLongOrNull() }
                .map { if (it in dupSet) maps.canonicalId else it }
                .distinct()
                .joinToString(",")

            val remappedLastChannel = s.lastLiveChannelId?.let { maps.channelIdMap[it] ?: it }
            val remappedLastEntry = s.lastLiveEntryKey?.let { remapEntryKey(it, maps) }

            val remappedGuideCats = LinkedHashMap<Long, String>()
            s.lastGuideCategories[maps.canonicalId]?.let { remappedGuideCats[maps.canonicalId] = it }
            s.lastGuideCategories.forEach { (pid, entryKey) ->
                when {
                    pid == maps.canonicalId -> Unit
                    pid in dupSet -> {
                        if (maps.canonicalId !in remappedGuideCats) {
                            remappedGuideCats[maps.canonicalId] = remapEntryKey(entryKey, maps)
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
                        remappedDelays.putIfAbsent(channelDelayKey(maps.canonicalId, remoteId), ms)
                    }
                }
            }

            val remappedNameGuide = s.nameGuideChannels.mapTo(LinkedHashSet()) { k ->
                val pid = k.substringBefore(':', "").toLongOrNull()
                if (pid != null && pid in dupSet) {
                    val remoteId = k.substringAfter(':', "")
                    if (remoteId.isNotEmpty()) "${maps.canonicalId}:$remoteId" else k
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

        // 3. Consolidate cached subscription state cleanly without triggering false renewal/expiry alerts.
        subscriptions?.consolidateProviders(
            canonicalId = maps.canonicalId,
            duplicateIds = maps.duplicateIds,
            canonicalName = maps.canonicalName,
        )

        // 4. Preserve unpacked logo packs if canonical lacked one and clean up duplicate folders.
        maps.duplicateIds.forEach { dupId ->
            logoPack?.consolidateProvider(maps.canonicalId, dupId)
        }
    }

    private fun remapEntryKey(key: String, maps: GroupMergeMaps): String = when {
        key.startsWith("c") -> key.drop(1).toLongOrNull()?.let { maps.categoryIdMap[it] }?.let { "c$it" } ?: key
        key.startsWith("g") -> key.drop(1).toLongOrNull()?.let { maps.groupIdMap[it] }?.let { "g$it" } ?: key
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
    }
}
