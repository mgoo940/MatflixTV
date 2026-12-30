package com.matflixtv.app.ui

import android.app.Application
import android.content.ComponentName
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.settings.ThemeId
import com.matflixtv.app.data.source.STREMIO_PLAY
import com.matflixtv.app.data.source.StremioSessionPrompt
import com.matflixtv.app.data.subscription.CachedSubscription
import com.matflixtv.app.player.StreamProblem
import com.matflixtv.app.recording.RecStatus
import com.matflixtv.app.recording.RecordingEntity
import com.matflixtv.app.ui.settings.shouldShowStremioSessionPrompt
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.themeOf
import com.matflixtv.app.ui.vod.VodItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land")
class MultiWatchConnectionLimiterTest {
    val rule = createComposeRule()

    @get:Rule
    val chain: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Application>()
            Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }).around(rule)

    private fun xtreamProvider(
        id: Long,
        name: String = "Matflix TV",
        url: String = "https://matflixtv.xyz",
        username: String = "alice",
        maxConnections: Int? = null,
    ) = ProviderEntity(
        id = id,
        name = name,
        type = ProviderType.XTREAM,
        url = url,
        username = username,
        password = "secret",
        userAgent = null,
        streamFormat = StreamFormat.TS,
        epgOverrideUrls = emptyList(),
        lastSync = 1_000L,
        maxConnections = maxConnections,
    )

    private fun mediaProvider(id: Long, type: ProviderType, name: String = type.name) = ProviderEntity(
        id = id,
        name = name,
        type = type,
        url = "https://${type.name.lowercase()}.local",
        username = null,
        password = null,
        userAgent = null,
        streamFormat = StreamFormat.TS,
        epgOverrideUrls = emptyList(),
        lastSync = 1_000L,
        maxConnections = null,
    )

    private fun liveTile(id: Long, providerId: Long, name: String = "Channel $id") = MultiTile.Live(
        ChannelEntity(
            id = id,
            providerId = providerId,
            categoryId = 1L,
            remoteId = "ch-$id",
            name = name,
            logo = null,
            number = id.toInt(),
            tvgId = null,
            streamUrl = "https://matflixtv.xyz/live/$id.ts",
        )
    )

    private fun movieItem(id: Long, providerId: Long, streamUrl: String) = VodItem(
        id = id,
        providerId = providerId,
        categoryId = 1L,
        kind = Kind.MOVIE,
        remoteId = "m-$id",
        name = "Movie $id",
        poster = null,
        year = 2024,
        rating = 8.0,
        streamUrl = streamUrl,
    )

    private fun seriesItem(id: Long, providerId: Long) = VodItem(
        id = id,
        providerId = providerId,
        categoryId = 1L,
        kind = Kind.SERIES,
        remoteId = "s-$id",
        name = "Series $id",
        poster = null,
        year = 2024,
        rating = 8.5,
        streamUrl = null,
    )

    private fun movieTile(
        id: Long,
        providerId: Long,
        sourceProviderId: Long? = providerId,
        streamUrl: String = "https://matflixtv.xyz/movie/$id.mp4",
    ) = MultiTile.Vod(
        item = movieItem(id, providerId, streamUrl),
        streamUrl = streamUrl,
        displayTitle = "Movie $id",
        sourceProviderId = sourceProviderId,
    )

    private fun episodeTile(
        seriesId: Long,
        epId: String,
        providerId: Long,
        sourceProviderId: Long? = providerId,
        streamUrl: String = "https://matflixtv.xyz/series/$epId.mp4",
    ) = MultiTile.Vod(
        item = seriesItem(seriesId, providerId),
        episode = Episode(
            remoteId = epId,
            season = 1,
            number = 1,
            title = "Episode 1",
            plot = null,
            thumb = null,
            durationSecs = 3000,
            streamUrl = streamUrl,
        ),
        streamUrl = streamUrl,
        displayTitle = "Series $seriesId",
        subtitle = "S1 · E1",
        sourceProviderId = sourceProviderId,
    )

    private fun catchUpTile(id: Long, providerId: Long) = MultiTile.Vod(
        item = movieItem(id, providerId, "https://matflixtv.xyz/timeshift/alice/secret/60/2026-01-01:12-00/$id.ts"),
        streamUrl = "https://matflixtv.xyz/timeshift/alice/secret/60/2026-01-01:12-00/$id.ts",
        displayTitle = "Catch-Up News",
        sourceProviderId = providerId,
    )

    private fun cachedSub(
        providerId: Long,
        maxConnections: Int?,
        activeConnections: Int? = null,
        playlistName: String = "Matflix TV",
    ) = CachedSubscription(
        providerId = providerId,
        playlistName = playlistName,
        username = "alice",
        serverKey = "matflixtv.xyz",
        rawStatus = "Active",
        auth = 1,
        maxConnections = maxConnections,
        activeConnections = activeConnections,
        lastCheckedAtMs = 1_770_000_000_000L,
    )

    private fun localRecording(providerId: Long) = RecordingEntity(
        id = 99L,
        providerId = providerId,
        channelId = 10L,
        channelName = "BBC One",
        channelLogo = null,
        title = "Recording",
        description = null,
        scheduledStart = 1000L,
        scheduledEnd = 5000L,
        programmeStart = 1000L,
        actualStart = 1000L,
        status = RecStatus.RECORDING,
        serverId = null,
    )

    @Test
    fun oneConnectionAccountBlocksSecondStreamAcrossAllIptvTypes() {
        val p1 = xtreamProvider(1L, maxConnections = 1)
        val providers = listOf(p1)
        val subs = mapOf(1L to cachedSub(1L, maxConnections = 1))

        // Live + Live -> blocked
        val r1 = evaluateMultiWatchAddition(
            currentTiles = listOf(liveTile(1L, 1L)),
            candidate = liveTile(2L, 1L),
            providers = providers,
            cachedSubscriptions = subs,
        )
        assertTrue(r1 is MultiWatchLimitDecision.Blocked)
        assertEquals(1, (r1 as MultiWatchLimitDecision.Blocked).maxConnections)
        assertEquals(2, r1.requiredConnections)

        // Live + Movie -> blocked
        val r2 = evaluateMultiWatchAddition(
            currentTiles = listOf(liveTile(1L, 1L)),
            candidate = movieTile(10L, 1L),
            providers = providers,
            cachedSubscriptions = subs,
        )
        assertTrue(r2 is MultiWatchLimitDecision.Blocked)

        // Movie + Series Episode -> blocked
        val r3 = evaluateMultiWatchAddition(
            currentTiles = listOf(movieTile(10L, 1L)),
            candidate = episodeTile(20L, "ep1", 1L),
            providers = providers,
            cachedSubscriptions = subs,
        )
        assertTrue(r3 is MultiWatchLimitDecision.Blocked)

        // Live + Catch-Up -> blocked
        val r4 = evaluateMultiWatchAddition(
            currentTiles = listOf(liveTile(1L, 1L)),
            candidate = catchUpTile(3L, 1L),
            providers = providers,
            cachedSubscriptions = subs,
        )
        assertTrue(r4 is MultiWatchLimitDecision.Blocked)

        // Active local recording + 1st Multi-Watch stream -> blocked (recording uses 1 connection)
        val r5 = evaluateMultiWatchAddition(
            currentTiles = emptyList(),
            candidate = liveTile(1L, 1L),
            providers = providers,
            cachedSubscriptions = subs,
            runningRecordings = listOf(localRecording(1L)),
        )
        assertTrue(r5 is MultiWatchLimitDecision.Blocked)
        assertEquals(2, (r5 as MultiWatchLimitDecision.Blocked).requiredConnections)
    }

    @Test
    fun twoConnectionAccountAllowsTwoAndBlocksThird() {
        val p1 = xtreamProvider(1L, maxConnections = 2)
        val providers = listOf(p1)
        val subs = mapOf(1L to cachedSub(1L, maxConnections = 2))

        val allowSecond = evaluateMultiWatchAddition(
            currentTiles = listOf(liveTile(1L, 1L)),
            candidate = movieTile(10L, 1L),
            providers = providers,
            cachedSubscriptions = subs,
        )
        assertEquals(MultiWatchLimitDecision.Allowed, allowSecond)

        val blockThird = evaluateMultiWatchAddition(
            currentTiles = listOf(liveTile(1L, 1L), movieTile(10L, 1L)),
            candidate = episodeTile(20L, "ep1", 1L),
            providers = providers,
            cachedSubscriptions = subs,
        )
        assertTrue(blockThird is MultiWatchLimitDecision.Blocked)
        assertEquals(2, (blockThird as MultiWatchLimitDecision.Blocked).maxConnections)
        assertEquals(3, blockThird.requiredConnections)
    }

    @Test
    fun stremioMediaServersAndLocalFilesDoNotConsumeIptvConnections() {
        val iptv = xtreamProvider(1L, maxConnections = 1)
        val stremio = mediaProvider(2L, ProviderType.STREMIO, "Stremio")
        val plex = mediaProvider(3L, ProviderType.PLEX, "Plex")
        val jellyfin = mediaProvider(4L, ProviderType.JELLYFIN, "Jellyfin")
        val emby = mediaProvider(5L, ProviderType.EMBY, "Emby")
        val smb = mediaProvider(6L, ProviderType.SMB, "NAS")
        val providers = listOf(iptv, stremio, plex, jellyfin, emby, smb)
        val subs = mapOf(1L to cachedSub(1L, maxConnections = 1))
        val activeIptv = listOf(liveTile(1L, 1L))

        // IPTV limit=1 is full, yet adding Stremio, Plex, Jellyfin, Emby, SMB, or local file tiles is allowed
        assertEquals(
            MultiWatchLimitDecision.Allowed,
            evaluateMultiWatchAddition(activeIptv, movieTile(10L, 1L, sourceProviderId = 2L, streamUrl = "${STREMIO_PLAY}movie/tt123"), providers, subs),
        )
        assertEquals(
            MultiWatchLimitDecision.Allowed,
            evaluateMultiWatchAddition(activeIptv, movieTile(11L, 3L), providers, subs),
        )
        assertEquals(
            MultiWatchLimitDecision.Allowed,
            evaluateMultiWatchAddition(activeIptv, movieTile(12L, 4L), providers, subs),
        )
        assertEquals(
            MultiWatchLimitDecision.Allowed,
            evaluateMultiWatchAddition(activeIptv, movieTile(13L, 5L), providers, subs),
        )
        assertEquals(
            MultiWatchLimitDecision.Allowed,
            evaluateMultiWatchAddition(activeIptv, movieTile(14L, 6L), providers, subs),
        )
        assertEquals(
            MultiWatchLimitDecision.Allowed,
            evaluateMultiWatchAddition(activeIptv, movieTile(15L, 1L, streamUrl = "file:///storage/emulated/0/movie.mp4"), providers, subs),
        )
    }

    @Test
    fun independentMultiAccountPoolsAndDuplicatePlaylistCircumventionBlocked() {
        val accA = xtreamProvider(1L, name = "Account A", url = "https://panel-a.xyz/", username = "alice", maxConnections = 1)
        val accADup = xtreamProvider(2L, name = "Account A Duplicate", url = "https://PANEL-A.XYZ:443", username = "alice", maxConnections = null)
        val accB = xtreamProvider(3L, name = "Account B", url = "https://panel-b.xyz", username = "bob", maxConnections = 1)
        val providers = listOf(accA, accADup, accB)
        val subs = mapOf(
            1L to cachedSub(1L, maxConnections = 1, playlistName = "Account A"),
            3L to cachedSub(3L, maxConnections = 1, playlistName = "Account B"),
        )

        // Duplicate playlist for Account A shares Account A's pool -> blocked!
        val dupDecision = evaluateMultiWatchAddition(
            currentTiles = listOf(liveTile(10L, providerId = 1L)),
            candidate = liveTile(20L, providerId = 2L),
            providers = providers,
            cachedSubscriptions = subs,
        )
        assertTrue(dupDecision is MultiWatchLimitDecision.Blocked)
        assertEquals(1, (dupDecision as MultiWatchLimitDecision.Blocked).maxConnections)
        assertEquals(2, dupDecision.requiredConnections)

        // Account B has its own independent 1-connection pool -> allowed alongside Account A!
        val independentDecision = evaluateMultiWatchAddition(
            currentTiles = listOf(liveTile(10L, providerId = 1L)),
            candidate = liveTile(30L, providerId = 3L),
            providers = providers,
            cachedSubscriptions = subs,
        )
        assertEquals(MultiWatchLimitDecision.Allowed, independentDecision)
    }

    @Test
    fun mergedVodEvaluatesActualSelectedSourceProvider() {
        val accA = xtreamProvider(1L, name = "Account A", url = "https://panel-a.xyz", username = "alice", maxConnections = 1)
        val accB = xtreamProvider(2L, name = "Account B", url = "https://panel-b.xyz", username = "bob", maxConnections = 1)
        val providers = listOf(accA, accB)
        val subs = mapOf(1L to cachedSub(1L, 1), 2L to cachedSub(2L, 1))

        // Movie row belongs to provider 1, but user picked Account B (sourceProviderId = 2) -> allowed while Account A is playing!
        val mergedFromB = movieTile(id = 100L, providerId = 1L, sourceProviderId = 2L)
        assertEquals(
            MultiWatchLimitDecision.Allowed,
            evaluateMultiWatchAddition(listOf(liveTile(1L, 1L)), mergedFromB, providers, subs),
        )

        // Movie row belongs to provider 2, but user picked Account A (sourceProviderId = 1) -> blocked!
        val mergedFromA = movieTile(id = 101L, providerId = 2L, sourceProviderId = 1L)
        assertTrue(
            evaluateMultiWatchAddition(listOf(liveTile(1L, 1L)), mergedFromA, providers, subs) is MultiWatchLimitDecision.Blocked
        )
    }

    @Test
    fun evictionAndMainPlayerHandoffDoNotDoubleCount() {
        val p4 = xtreamProvider(1L, maxConnections = 4)
        val fourTiles = listOf(liveTile(1L, 1L), liveTile(2L, 1L), liveTile(3L, 1L), liveTile(4L, 1L))

        // Replacing the 4th tile when full (maxTiles = 4) excludes evicted tile -> requires 4 connections, allowed!
        val replaceDecision = evaluateMultiWatchAddition(
            currentTiles = fourTiles,
            candidate = liveTile(5L, 1L),
            providers = listOf(p4),
            cachedSubscriptions = mapOf(1L to cachedSub(1L, maxConnections = 4)),
            maxTiles = 4,
        )
        assertEquals(MultiWatchLimitDecision.Allowed, replaceDecision)

        // Main player handoff into Multi-Watch (willReleaseMainPlayback = true) does NOT double count on a 1-connection plan!
        val pSingle = xtreamProvider(1L, maxConnections = 1)
        val key = subscriptionAccountKey(pSingle)
        val handoffDecision = evaluateMultiWatchAddition(
            currentTiles = emptyList(),
            candidate = liveTile(1L, 1L),
            providers = listOf(pSingle),
            cachedSubscriptions = mapOf(1L to cachedSub(1L, maxConnections = 1)),
            activeMainPlaybackAccountKey = key,
            willReleaseMainPlayback = true,
        )
        assertEquals(MultiWatchLimitDecision.Allowed, handoffDecision)

        // If main playback were NOT released, same account would require 2 connections and block on 1-connection plan
        val noReleaseDecision = evaluateMultiWatchAddition(
            currentTiles = emptyList(),
            candidate = liveTile(1L, 1L),
            providers = listOf(pSingle),
            cachedSubscriptions = mapOf(1L to cachedSub(1L, maxConnections = 1)),
            activeMainPlaybackAccountKey = key,
            willReleaseMainPlayback = false,
        )
        assertTrue(noReleaseDecision is MultiWatchLimitDecision.Blocked)
    }

    @Test
    fun cachedActiveConnectionsNeverTreatedAsLiveCountAndUnknownLimitAllowed() {
        val p1 = xtreamProvider(1L, maxConnections = 1)
        // Stale server-side activeConnections = 1 must NOT block starting the 1st local stream!
        val staleSubs = mapOf(1L to cachedSub(1L, maxConnections = 1, activeConnections = 1))
        assertEquals(
            MultiWatchLimitDecision.Allowed,
            evaluateMultiWatchAddition(emptyList(), liveTile(1L, 1L), listOf(p1), staleSubs),
        )

        // Unknown maxConnections (null) allows gracefully without guessing
        val pUnknown = xtreamProvider(2L, maxConnections = null)
        assertEquals(
            MultiWatchLimitDecision.Allowed,
            evaluateMultiWatchAddition(
                currentTiles = listOf(liveTile(1L, 2L)),
                candidate = liveTile(2L, 2L),
                providers = listOf(pUnknown),
                cachedSubscriptions = mapOf(2L to cachedSub(2L, maxConnections = null)),
            ),
        )
    }

    @OptIn(UnstableApi::class)
    private fun httpPlaybackException(
        code: Int,
        responseMessage: String? = null,
        headers: Map<String, List<String>> = emptyMap(),
        body: String = "",
    ): PlaybackException {
        val cause = HttpDataSource.InvalidResponseCodeException(
            code,
            responseMessage,
            null,
            headers,
            DataSpec(Uri.parse("https://matflixtv.xyz/live/1.ts")),
            body.toByteArray(Charsets.UTF_8),
        )
        return PlaybackException("HTTP $code", cause, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
    }

    @OptIn(UnstableApi::class)
    @Test
    fun explicitProviderConnectionLimitErrorClassificationRejectsGenericErrors() {
        // Explicit connection-limit errors -> true
        assertTrue(isExplicitProviderConnectionLimitError(httpPlaybackException(429, "Too Many Requests")))
        assertTrue(isExplicitProviderConnectionLimitError(httpPlaybackException(403, body = """{"error":"max_connections reached"}""")))
        assertTrue(isExplicitProviderConnectionLimitError(httpPlaybackException(403, body = "Maximum connections exceeded for this account")))
        assertTrue(isExplicitProviderConnectionLimitError(httpPlaybackException(503, headers = mapOf("X-Error" to listOf("Too many connections")))))
        assertTrue(
            isExplicitProviderConnectionLimitError(
                PlaybackException("err", StreamProblem("Simultaneous connections limit reached"), PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
            )
        )

        // Generic HTTP, auth, expiry, timeout, DNS, codec errors -> MUST return false
        assertFalse(isExplicitProviderConnectionLimitError(httpPlaybackException(401, "Unauthorized", body = "Invalid credentials")))
        assertFalse(isExplicitProviderConnectionLimitError(httpPlaybackException(403, "Forbidden", body = "Account expired")))
        assertFalse(isExplicitProviderConnectionLimitError(httpPlaybackException(404, "Not Found", body = "Stream not found")))
        assertFalse(isExplicitProviderConnectionLimitError(httpPlaybackException(500, "Internal Server Error", body = "Server error")))
        assertFalse(isExplicitProviderConnectionLimitError(httpPlaybackException(502, "Bad Gateway")))
        assertFalse(isExplicitProviderConnectionLimitError(httpPlaybackException(503, "Service Unavailable")))
        assertFalse(
            isExplicitProviderConnectionLimitError(
                PlaybackException("timeout", StreamProblem("Connection timed out"), PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
            )
        )
    }

    @Test
    fun stremioSessionDialogIsSuppressedDuringMultiWatchEvenWhenUrgent() {
        val urgentPrompt = StremioSessionPrompt(
            providerId = 2L,
            providerName = "Stremio",
            urgent = true,
        )
        assertFalse(shouldShowStremioSessionPrompt(urgentPrompt, Screen.MultiWatch))
        assertTrue(shouldShowStremioSessionPrompt(urgentPrompt, Screen.Home))
    }

    @Test
    fun connectionLimitDialogShowsSingularCopyAndDismissesOnOk() {
        var dismissed = false
        val alert = ConnectionLimitAlert(
            maxConnections = 1,
            requiredConnections = 2,
            accountKey = "xtream:matflix:alice",
        )
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                ConnectionLimitDialog(alert = alert, onDismiss = { dismissed = true })
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("connection_limit_dialog").assertIsDisplayed()
        rule.onNodeWithText("Connection limit reached").assertIsDisplayed()
        rule.onNodeWithText("Your current Matflix TV subscription supports 1 simultaneous connection.").assertIsDisplayed()
        rule.onNodeWithText("Subscription connection limit: 1").assertIsDisplayed()
        rule.onNodeWithText("Connections required: 2").assertIsDisplayed()
        rule.onNodeWithText("To enjoy multiple Matflix TV streams at the same time, please contact Matflix TV Support to upgrade your subscription.").assertIsDisplayed()
        rule.onNodeWithTag("connection_limit_ok").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertTrue(dismissed)
    }

    @Test
    fun connectionLimitDialogShowsPluralCopyAndProviderConfirmedFallback() {
        var dismissed = false
        val alert = ConnectionLimitAlert(
            maxConnections = 2,
            requiredConnections = 3,
            accountKey = "xtream:matflix:alice",
        )
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                ConnectionLimitDialog(alert = alert, onDismiss = { dismissed = true })
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Connection limit reached").assertIsDisplayed()
        rule.onNodeWithText("Your current Matflix TV subscription supports 2 simultaneous connections.").assertIsDisplayed()
        rule.onNodeWithText("Subscription connection limit: 2").assertIsDisplayed()
        rule.onNodeWithText("Connections required: 3").assertIsDisplayed()
        rule.onNodeWithTag("connection_limit_ok").performClick()
        rule.waitForIdle()
        assertTrue(dismissed)
    }
}
