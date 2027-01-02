package com.matflixtv.app.home

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.tv.TvContract
import android.media.tv.TvContract.WatchNextPrograms as W
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.launch
import com.matflixtv.app.MainActivity
import com.matflixtv.app.data.catalogue.channelStrip
import com.matflixtv.app.data.catalogue.displayName
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.db.ProgressEntity
import com.matflixtv.app.data.logos.shownLogo
import com.matflixtv.app.data.settings.AppSettings

/**
 * #67: the Android TV home screen's Play Next row: the last live channel, and the movies and series of the app's own Continue
 * watching. The same cards also go in the app's own channel, for launchers that show app channels but not Play Next
 * (Projectivy). Only this app's rows are read or changed. Boxes without the TV provider (Fire TV, Android 7) get nothing.
 */
class WatchNext(
    private val context: Context,
    private val db: AppDatabase,
    private val settings: Flow<AppSettings>,
    private val active: Flow<Long?>,
    private val dismissed: Flow<Map<String, Long>> = kotlinx.coroutines.flow.flowOf(emptyMap()),
) {
    private data class Card(val key: String, val type: Int, val next: Int, val title: String, val poster: String?, val ratio: Int,
                            val engaged: Long, val positionMs: Long = 0, val durationMs: Long = 0, val live: Boolean = false)

    private var liveId: Long? = null
    private var liveAt = 0L

    @OptIn(ExperimentalCoroutinesApi::class)
    fun start(scope: CoroutineScope) {
        if (Build.VERSION.SDK_INT < 26) return
        scope.launch {
            combine(settings, active.filterNotNull().flatMapLatest { db.progressDao().observeShown(it) }, dismissed) { s, rows, d -> Triple(s, rows, d) }
                .mapLatest { (s, rows, d) -> cards(s, rows, d) }.distinctUntilChanged().collect { publish(it) }
        }
    }

    private suspend fun cards(s: AppSettings, rows: List<ProgressEntity>, dismissedMap: Map<String, Long>): List<Card> {
        if (s.parentalOn) return emptyList() // locked channels and films would show on the home screen
        val out = ArrayList<Card>()
        if (s.homeLive) s.lastLiveChannelId?.let { db.channelDao().get(it) }?.let { ch ->
            if (ch.id != liveId) { liveId = ch.id; liveAt = System.currentTimeMillis() }
            val name = ch.displayName(channelStrip(db.providerDao().get(ch.providerId)?.nameStrip, s.removeNameSymbols, s.capitaliseNames))
            val logo = shownLogo(ch, s.logoOrder)
            out += Card(LIVE, W.TYPE_CHANNEL, W.WATCH_NEXT_TYPE_NEXT, name, squareLogo(ch.id, logo) ?: logo.web(), W.ASPECT_RATIO_1_1, liveAt, live = true)
        }
        if (s.homeVod) {
            // As Continue watching: movies left part-way, series with an episode in progress or watched in the last 30 days.
            val recent = System.currentTimeMillis() - 30L * 24 * 3600_000
            val candidates = rows.distinctBy { it.kind to it.itemId }
                .filter { (it.kind == Kind.MOVIE && !it.completed) || (it.kind == Kind.SERIES && (!it.completed || it.updatedAt > recent)) }
            val movies = db.movieDao().byIds(candidates.filter { it.kind == Kind.MOVIE }.map { it.itemId }).associateBy { it.id }
            val series = db.seriesDao().byIds(candidates.filter { it.kind == Kind.SERIES }.map { it.itemId }).associateBy { it.id }
            val matflixProviderCache = HashMap<Long, Boolean>()
            suspend fun isMatflix(providerId: Long): Boolean = matflixProviderCache.getOrPut(providerId) {
                db.providerDao().get(providerId)?.let { com.matflixtv.app.data.search.isMatflixIptvProvider(it) } == true
            }
            var added = 0
            for (r in candidates) {
                if (added >= MAX_VOD) break
                if (r.kind == Kind.MOVIE) movies[r.itemId]?.let { m ->
                    if (!com.matflixtv.app.data.repo.ContinueWatchingDismissals.isDismissed(
                            dismissedMap, m.providerId, Kind.MOVIE, m.id, m.remoteId, m.name, m.year, r.updatedAt,
                        )
                    ) {
                        val shownTitle = com.matflixtv.app.data.catalogue.cleanVodDisplayTitle(
                            raw = m.name,
                            removePrefixes = s.removeVodTitlePrefixes,
                            removeQualityPrefixes = isMatflix(m.providerId),
                        )
                        out += Card("MOVIE:${m.id}", W.TYPE_MOVIE, W.WATCH_NEXT_TYPE_CONTINUE, shownTitle, m.poster.web(), W.ASPECT_RATIO_2_3,
                            r.updatedAt, r.positionMs, r.durationMs)
                        added++
                    }
                } else series[r.itemId]?.let { se ->
                    if (!com.matflixtv.app.data.repo.ContinueWatchingDismissals.isDismissed(
                            dismissedMap, se.providerId, Kind.SERIES, se.id, se.remoteId, se.name, se.year, r.updatedAt,
                        )
                    ) {
                        val shownTitle = com.matflixtv.app.data.catalogue.cleanVodDisplayTitle(
                            raw = se.name,
                            removePrefixes = s.removeVodTitlePrefixes,
                            removeQualityPrefixes = isMatflix(se.providerId),
                        )
                        out += Card("SERIES:${se.id}", W.TYPE_TV_SERIES, if (r.completed) W.WATCH_NEXT_TYPE_NEXT else W.WATCH_NEXT_TYPE_CONTINUE, shownTitle,
                            se.poster.web(), W.ASPECT_RATIO_2_3, r.updatedAt)
                        added++
                    }
                }
            }
        }
        return out
    }

    /** Launchers centre-crop the square card, cutting wide logos: the logo fitted on a square, served by [HomeArtProvider]. */
    private suspend fun squareLogo(id: Long, url: String?): String? = runCatching {
        val img = coil.Coil.imageLoader(context).execute(coil.request.ImageRequest.Builder(context).data(url ?: return null).allowHardware(false).build())
        val d = (img as? coil.request.SuccessResult)?.drawable ?: return null
        val size = 400; val box = size * 0.8f
        val scale = minOf(box / d.intrinsicWidth.coerceAtLeast(1), box / d.intrinsicHeight.coerceAtLeast(1))
        val w = (d.intrinsicWidth * scale).toInt(); val h = (d.intrinsicHeight * scale).toInt()
        val b = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        d.setBounds((size - w) / 2, (size - h) / 2, (size + w) / 2, (size + h) / 2); d.draw(android.graphics.Canvas(b))
        val dir = HomeArtProvider.dir(context).apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val name = "live-$id-${url.hashCode().toUInt()}.png" // a new name per logo: launchers cache by address
        java.io.File(dir, name).outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        "content://${context.packageName}.homeart/$name"
    }.onFailure { Log.i(TAG, "square logo failed: $it") }.getOrNull()

    /** The launcher loads the picture itself: a file of this app (logo packs) can't be read by it. */
    private fun String?.web() = this?.takeIf { it.startsWith("http://") || it.startsWith("https://") }

    @RequiresApi(26)
    private fun publish(cards: List<Card>) {
        try {
            sync(W.CONTENT_URI, cards, TvContract::buildWatchNextProgramUri) { c, _ -> values(c) }
            Log.i(TAG, "home screen row: ${cards.joinToString { it.key }}")
        } catch (e: Exception) { // no TV provider, or it refused (some launchers)
            Log.i(TAG, "home screen row not updated: $e")
        }
        try {
            publishChannel(cards)
        } catch (e: Exception) {
            Log.i(TAG, "home screen channel not updated: $e")
        }
    }

    /** Makes the rows [uri] lists match [cards], by key; a card the user removed from the home screen stays removed. */
    @RequiresApi(26)
    private fun sync(uri: android.net.Uri, cards: List<Card>, rowUri: (Long) -> android.net.Uri, insertUri: android.net.Uri = uri, values: (Card, Int) -> ContentValues) {
        val cr = context.contentResolver
        val have = HashMap<String, Pair<Long, Boolean>>() // key → row id, still shown
        cr.query(uri, arrayOf(W._ID, W.COLUMN_INTERNAL_PROVIDER_ID, W.COLUMN_BROWSABLE), null, null, null)?.use { c ->
            while (c.moveToNext()) have[c.getString(1).orEmpty()] = c.getLong(0) to (c.getInt(2) != 0)
        }
        have.forEach { (k, row) -> if (cards.none { it.key == k }) cr.delete(rowUri(row.first), null, null) }
        cards.forEachIndexed { i, c ->
            val row = have[c.key]
            when {
                row == null -> cr.insert(insertUri, values(c, i))
                row.second -> cr.update(rowUri(row.first), values(c, i), null, null)
                else -> Unit
            }
        }
    }

    /** The app's own channel holds the same cards; it's removed while there are none, so launchers don't show an empty row. */
    @RequiresApi(26)
    private fun publishChannel(cards: List<Card>) {
        val cr = context.contentResolver
        // The provider refuses a selection on channels from apps: it returns only this app's, so pick the preview one here.
        var id = cr.query(TvContract.Channels.CONTENT_URI, arrayOf(TvContract.Channels._ID, TvContract.Channels.COLUMN_TYPE), null, null, null)?.use { c ->
            generateSequence { if (c.moveToNext()) c.getLong(0) to c.getString(1) else null }.firstOrNull { it.second == TvContract.Channels.TYPE_PREVIEW }?.first
        }
        if (cards.isEmpty()) { id?.let { cr.delete(TvContract.buildChannelUri(it), null, null); Log.i(TAG, "home screen channel $it removed") }; return }
        if (id == null) {
            val name = context.applicationInfo.loadLabel(context.packageManager).toString()
            id = cr.insert(TvContract.Channels.CONTENT_URI, ContentValues().apply {
                put(TvContract.Channels.COLUMN_TYPE, TvContract.Channels.TYPE_PREVIEW)
                put(TvContract.Channels.COLUMN_DISPLAY_NAME, name)
                put(TvContract.Channels.COLUMN_APP_LINK_INTENT_URI, context.packageManager.getLeanbackLaunchIntentForPackage(context.packageName)?.toUri(Intent.URI_INTENT_SCHEME))
            })?.let { android.content.ContentUris.parseId(it) } ?: return
            runCatching { cr.openOutputStream(TvContract.buildChannelLogoUri(id))?.use { logo().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
            // The app's first channel is shown straight away; launchers that ask first ask the user.
            runCatching { TvContract.requestChannelBrowsable(context, id) }
        }
        val channel = id
        sync(TvContract.buildPreviewProgramsUriForChannel(channel), cards, TvContract::buildPreviewProgramUri, insertUri = TvContract.PreviewPrograms.CONTENT_URI) { c, i ->
            ContentValues().apply {
                put(TvContract.PreviewPrograms.COLUMN_CHANNEL_ID, channel)
                put(TvContract.PreviewPrograms.COLUMN_WEIGHT, cards.size - i) // the order of the cards
                common(c)
            }
        }
        Log.i(TAG, "home screen channel $channel: ${cards.size} cards")
    }

    private fun logo(): android.graphics.Bitmap {
        val d = context.packageManager.getApplicationIcon(context.packageName)
        val b = android.graphics.Bitmap.createBitmap(256, 256, android.graphics.Bitmap.Config.ARGB_8888)
        d.setBounds(0, 0, 256, 256); d.draw(android.graphics.Canvas(b))
        return b
    }

    @RequiresApi(26)
    private fun values(c: Card) = ContentValues().apply {
        put(W.COLUMN_WATCH_NEXT_TYPE, c.next)
        put(W.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS, c.engaged)
        common(c)
    }

    /** The columns Play Next and channel cards share (the same names in both tables). */
    @RequiresApi(26)
    private fun ContentValues.common(c: Card) {
        put(W.COLUMN_INTERNAL_PROVIDER_ID, c.key)
        put(W.COLUMN_TYPE, c.type)
        put(W.COLUMN_TITLE, c.title)
        c.poster?.let { put(W.COLUMN_POSTER_ART_URI, it); put(W.COLUMN_POSTER_ART_ASPECT_RATIO, c.ratio) }
        if (c.durationMs > 0) { put(W.COLUMN_LAST_PLAYBACK_POSITION_MILLIS, c.positionMs.toInt()); put(W.COLUMN_DURATION_MILLIS, c.durationMs.toInt()) }
        if (c.live) put(W.COLUMN_LIVE, 1)
        put(W.COLUMN_INTENT_URI, Intent(context, MainActivity::class.java).setAction(ACTION).putExtra(EXTRA, c.key)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK).toUri(Intent.URI_INTENT_SCHEME))
    }

    companion object {
        private const val TAG = "WatchNext"
        private const val MAX_VOD = 10
        val ACTION: String = "${com.matflixtv.app.BuildConfig.APPLICATION_ID}.HOME_CARD"
        const val EXTRA = "card"
        const val LIVE = "live"

        /** A card's movie or series: (kind, id), or null. */
        fun vodTarget(key: String?): Pair<Kind, Long>? {
            val (k, id) = key?.split(':')?.takeIf { it.size == 2 } ?: return null
            return (runCatching { Kind.valueOf(k) }.getOrNull() ?: return null) to (id.toLongOrNull() ?: return null)
        }
    }
}
