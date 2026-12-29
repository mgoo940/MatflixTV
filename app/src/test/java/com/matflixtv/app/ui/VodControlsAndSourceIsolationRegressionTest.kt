package com.matflixtv.app.ui

import android.app.Activity
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.IptvApp
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.search.UnifiedEpisodeChoice
import com.matflixtv.app.data.search.UnifiedEpisodeSources
import com.matflixtv.app.data.source.STREMIO_PLAY
import com.matflixtv.app.data.source.StremioAuth
import com.matflixtv.app.data.source.StremioAuthConfirmOutcome
import com.matflixtv.app.data.source.StremioException
import com.matflixtv.app.data.source.StremioSessionExpiredException
import com.matflixtv.app.data.source.StremioSessionManager
import com.matflixtv.app.data.source.StremioSessionPrompt
import com.matflixtv.app.data.source.StremioSource
import com.matflixtv.app.data.source.StremioStreamFailureReason
import com.matflixtv.app.ui.settings.resolveStremioPromptContext
import com.matflixtv.app.ui.settings.shouldShowStremioSessionPrompt
import com.matflixtv.app.ui.vod.StremioPlaybackError
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.VodViewModel
import com.matflixtv.app.ui.vod.selectNextEpisodePlayback
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
class VodControlsAndSourceIsolationRegressionTest {

    private var server: MockWebServer? = null

    @After
    fun tearDown() {
        runCatching { server?.shutdown() }
        server = null
    }

    private fun idleMain(seconds: Long = 2L) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds))
    }

    @Test
    fun restoredVodPlayerControlsKeepOriginalLayoutButtonsAndMedia3Defaults() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        var shownCallback = false
        val view = VodPlayerView(activity) { null }.apply {
            useController = true
            setKeepContentOnPlayerReset(false)
            insetControls(this)
            styleControls(this, android.graphics.Color.CYAN)
            setShowSubtitleButton(true)
            keepFocusWhenControlsHide(this) { v ->
                shownCallback = v
                if (v) syncNextButton()
            }
            bindNextEpisodeButton()
        }
        activity.setContentView(
            view,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        view.measure(
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, 1920, 1080)
        view.showController()
        idleMain()

        // Media3 defaults must remain intact (never forced to 0 timeout / disabled auto-show).
        assertTrue(view.controllerShowTimeoutMs > 0)
        assertTrue(view.controllerAutoShow)
        assertTrue(shownCallback)

        // All original playback controls must exist and remain properly positioned.
        val expectedIds = listOf(
            androidx.media3.ui.R.id.exo_bottom_bar,
            androidx.media3.ui.R.id.exo_progress,
            androidx.media3.ui.R.id.exo_center_controls,
            androidx.media3.ui.R.id.exo_play_pause,
            androidx.media3.ui.R.id.exo_rew_with_amount,
            androidx.media3.ui.R.id.exo_ffwd_with_amount,
            androidx.media3.ui.R.id.exo_prev,
            androidx.media3.ui.R.id.exo_next,
            androidx.media3.ui.R.id.exo_subtitle,
            androidx.media3.ui.R.id.exo_settings,
        )
        expectedIds.forEach { id ->
            assertNotNull("Expected Media3 control view id=$id to be present", view.findViewById<View>(id))
        }

        // Original bottom-of-screen positioning and TV-safe insets are preserved.
        val centerControls = view.findViewById<View>(androidx.media3.ui.R.id.exo_center_controls)
        val centerLp = centerControls.layoutParams as FrameLayout.LayoutParams
        assertEquals(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, centerLp.gravity)
        assertTrue(centerLp.bottomMargin > 0)

        val bottomBar = view.findViewById<View>(androidx.media3.ui.R.id.exo_bottom_bar)
        val bottomLp = bottomBar.layoutParams as ViewGroup.MarginLayoutParams
        assertTrue(bottomLp.leftMargin > 0 && bottomLp.rightMargin > 0 && bottomLp.bottomMargin > 0)

        // Hiding controls with focus inside the bottom bar returns focus cleanly to the player view.
        val settingsBtn = view.findViewById<View>(androidx.media3.ui.R.id.exo_settings)
        settingsBtn.isFocusable = true
        settingsBtn.requestFocus()
        view.hideController()
        idleMain()
        assertFalse(shownCallback)
        assertTrue(view.hasFocus())
    }

    @Test
    fun nextEpisodeButtonAndMediaNextKeyWorkWhenAvailableAndDisableWhenUnavailable() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        var skips = 0
        val view = VodPlayerView(activity) { null }.apply {
            useController = true
            insetControls(this)
            styleControls(this, android.graphics.Color.WHITE)
            keepFocusWhenControlsHide(this) { if (it) syncNextButton() }
            bindNextEpisodeButton()
        }
        activity.setContentView(view)
        view.showController()
        idleMain()

        val nextBtn = view.findViewById<View>(androidx.media3.ui.R.id.exo_next)
        assertNotNull(nextBtn)

        // Movie / finale / unavailable state: disabled and does not fire.
        view.nextEpisodeAction = null
        view.nextEpisodeEnabled = false
        assertFalse(nextBtn.isEnabled)
        assertFalse(nextBtn.isClickable)
        assertFalse(nextBtn.isFocusable)
        assertTrue(nextBtn.alpha < 0.5f)
        nextBtn.performClick()
        view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT))
        assertEquals(0, skips)

        // Series with a next episode: enabled, focusable, clickable, and hardware KEYCODE_MEDIA_NEXT works.
        view.nextEpisodeAction = { skips++ }
        view.nextEpisodeEnabled = true
        assertTrue(nextBtn.isEnabled)
        assertTrue(nextBtn.isClickable)
        assertTrue(nextBtn.isFocusable)
        assertEquals(1f, nextBtn.alpha, 0.01f)
        nextBtn.performClick()
        assertEquals(1, skips)

        val handled = view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT))
        assertTrue(handled)
        assertEquals(2, skips)

        // Transitioning state disables the button to prevent double-skip.
        view.nextEpisodeEnabled = false
        assertFalse(nextBtn.isEnabled)
        nextBtn.performClick()
        assertEquals(2, skips)
        view.unbindNextEpisodeButton()
    }

    @Test
    fun stremioPromptPolicyStrictlyIsolatesIptvLiveAndPlexWhilePreservingLegitimateStremioPrompts() {
        val urgent = StremioSessionPrompt(providerId = 9L, providerName = "Stremio", urgent = true)
        val background = StremioSessionPrompt(providerId = 9L, providerName = "Stremio", urgent = false)

        val iptvMovie = VodItem(1L, Kind.MOVIE, "m1", "IPTV Movie", null, 2024, null, null, "http://iptv.local/movie/1.mp4", 1L)
        val plexMovie = VodItem(2L, Kind.MOVIE, "p1", "Plex Movie", null, 2024, null, null, "http://plex.local/movie/2.mkv", 2L)
        val stremioMovie = VodItem(3L, Kind.MOVIE, "tt1234567", "Stremio Movie", null, 2024, null, null, "${STREMIO_PLAY}movie/tt1234567", 9L)

        // IPTV movie/series playback: NEVER interrupted by background OR stale urgent Stremio prompts.
        val iptvPlayerCtx = resolveStremioPromptContext(Screen.Player("IPTV Movie", live = false), activePlaybackIsStremio = false, detailProviderType = null)
        assertEquals(false, iptvPlayerCtx)
        assertFalse(shouldShowStremioSessionPrompt(background, Screen.Player("IPTV Movie", live = false), iptvPlayerCtx))
        assertFalse(shouldShowStremioSessionPrompt(urgent, Screen.Player("IPTV Movie", live = false), iptvPlayerCtx))

        // Live TV playback: NEVER interrupted by Stremio prompts.
        val livePlayerCtx = resolveStremioPromptContext(Screen.Player("BBC One", live = true), activePlaybackIsStremio = false, detailProviderType = null)
        assertEquals(false, livePlayerCtx)
        assertFalse(shouldShowStremioSessionPrompt(background, Screen.Player("BBC One", live = true), livePlayerCtx))
        assertFalse(shouldShowStremioSessionPrompt(urgent, Screen.Player("BBC One", live = true), livePlayerCtx))

        // IPTV & Plex detail screens: NEVER interrupted by Stremio prompts.
        val iptvDetailCtx = resolveStremioPromptContext(Screen.Detail(iptvMovie), activePlaybackIsStremio = false, detailProviderType = ProviderType.XTREAM)
        assertEquals(false, iptvDetailCtx)
        assertFalse(shouldShowStremioSessionPrompt(background, Screen.Detail(iptvMovie), iptvDetailCtx))
        assertFalse(shouldShowStremioSessionPrompt(urgent, Screen.Detail(iptvMovie), iptvDetailCtx))

        val plexDetailCtx = resolveStremioPromptContext(Screen.Detail(plexMovie), activePlaybackIsStremio = false, detailProviderType = ProviderType.PLEX)
        assertEquals(false, plexDetailCtx)
        assertFalse(shouldShowStremioSessionPrompt(background, Screen.Detail(plexMovie), plexDetailCtx))
        assertFalse(shouldShowStremioSessionPrompt(urgent, Screen.Detail(plexMovie), plexDetailCtx))

        // Legitimate Stremio detail, Stremio player, and browsing screens STILL display Stremio prompts.
        val stremioDetailCtx = resolveStremioPromptContext(Screen.Detail(stremioMovie), activePlaybackIsStremio = false, detailProviderType = ProviderType.STREMIO)
        assertEquals(true, stremioDetailCtx)
        assertTrue(shouldShowStremioSessionPrompt(urgent, Screen.Detail(stremioMovie), stremioDetailCtx))
        assertTrue(shouldShowStremioSessionPrompt(background, Screen.Detail(stremioMovie), stremioDetailCtx))

        val stremioPlayerCtx = resolveStremioPromptContext(Screen.Player("Stremio Movie", live = false), activePlaybackIsStremio = true, detailProviderType = null)
        assertEquals(true, stremioPlayerCtx)
        assertTrue(shouldShowStremioSessionPrompt(urgent, Screen.Player("Stremio Movie", live = false), stremioPlayerCtx))

        val homeCtx = resolveStremioPromptContext(Screen.Home, activePlaybackIsStremio = false, detailProviderType = null)
        assertNull(homeCtx)
        assertTrue(shouldShowStremioSessionPrompt(background, Screen.Home, homeCtx))
    }

    @Test
    fun silentMetadataEnrichmentConfirmsExpiryWithoutPoppingInterruptingPrompt() = runBlocking {
        val srv = MockWebServer().also { server = it }
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"error":{"code":1,"message":"Invalid authKey"}}""")
            }
        }
        srv.start()

        val sm = StremioSessionManager()
        val auth = StremioAuth(OkHttpClient(), Json { ignoreUnknownKeys = true }, api = srv.url("/api").toString().removeSuffix("/"))
        val src = StremioSource(
            authKey = "expired-token-123",
            skip = emptySet(),
            auth = auth,
            http = OkHttpClient(),
            json = Json { ignoreUnknownKeys = true },
            providerId = 77L,
            providerName = "Stremio",
            sessionManager = sm,
            allowAddonFallback = { false },
        )

        // Background enrichment (e.g. unified IPTV series enrichment, BetterPosters, trailers) must NOT pop a modal.
        var threwExpired = false
        try {
            src.seriesDetailForEnrichment("tt0903747")
        } catch (_: StremioSessionExpiredException) {
            threwExpired = true
        }
        assertTrue(threwExpired)
        assertTrue(sm.isInvalidated(77L, "expired-token-123"))
        assertNull("Background metadata/enrichment must not emit interrupting prompt", sm.prompt.value)

        // Explicit user-initiated Stremio stream playback STILL legitimately emits an urgent prompt.
        val streamResult = src.streamsResult("${STREMIO_PLAY}movie/tt0903747", userInitiated = true)
        assertTrue(streamResult is com.matflixtv.app.data.source.StremioStreamResult.Failure)
        assertEquals(
            StremioStreamFailureReason.SESSION_EXPIRED,
            (streamResult as com.matflixtv.app.data.source.StremioStreamResult.Failure).reason,
        )
        assertNotNull(sm.prompt.value)
        assertTrue(sm.prompt.value!!.urgent)

        // Switching to IPTV clears the urgent prompt without permanently silencing future Stremio playback attempts.
        sm.clearUrgentPrompt()
        assertNull(sm.prompt.value)

        val secondAttempt = sm.confirmAndReportError(
            providerId = 77L,
            providerName = "Stremio",
            authKey = "expired-token-123",
            operation = "addonCollectionGet",
            error = StremioException(1, "Invalid authKey"),
            userInitiated = true,
            confirmAuth = { throw StremioException(1, "Invalid authKey") },
        )
        assertEquals(StremioAuthConfirmOutcome.CONFIRMED_EXPIRED, secondAttempt)
        assertTrue(sm.prompt.value?.urgent == true)
    }

    @Test
    fun iptvPlaybackSucceedsWithExpiredStremioAndDisconnectedPlexAndRejectsDelayedStremioErrors() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        val db = app.container.db
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            db.clearAllTables()
        }

        val iptvProviderId = db.providerDao().insert(
            ProviderEntity(
                name = "Matflix TV",
                type = ProviderType.XTREAM,
                url = "http://iptv.example.test",
                username = "user",
                password = "pass",
                userAgent = null,
                streamFormat = com.matflixtv.app.data.model.StreamFormat.TS,
                epgOverrideUrls = emptyList(),
                lastSync = null,
                enabled = true,
            ),
        )
        val stremioProviderId = db.providerDao().insert(
            ProviderEntity(
                name = "Stremio",
                type = ProviderType.STREMIO,
                url = "https://api.strem.io",
                username = "stremio@example.com",
                password = "expired-stremio-key",
                userAgent = null,
                streamFormat = com.matflixtv.app.data.model.StreamFormat.TS,
                epgOverrideUrls = emptyList(),
                lastSync = null,
                enabled = true,
            ),
        )
        val plexProviderId = db.providerDao().insert(
            ProviderEntity(
                name = "Plex Home",
                type = ProviderType.PLEX,
                url = "http://127.0.0.1:1",
                username = "plex-client",
                password = "invalid-plex-token",
                userAgent = null,
                streamFormat = com.matflixtv.app.data.model.StreamFormat.TS,
                epgOverrideUrls = emptyList(),
                lastSync = null,
                enabled = true,
            ),
        )

        // Simulate expired Stremio session + stale urgent prompt + prior Stremio playback error.
        app.container.stremioSession.reportError(
            providerId = stremioProviderId,
            providerName = "Stremio",
            authKey = "expired-stremio-key",
            error = StremioException(1, "Invalid authKey"),
            userInitiated = true,
        )
        assertTrue(app.container.stremioSession.prompt.value?.urgent == true)

        val vm = VodViewModel(app)
        val staleGen = vm.currentPlayGen()
        val stremioError = StremioPlaybackError(
            reason = StremioStreamFailureReason.SESSION_EXPIRED,
            providerId = stremioProviderId,
            url = "${STREMIO_PLAY}movie/tt0133093",
            item = null,
            episode = "",
            startMs = 0L,
            external = null,
            sourceProviderId = stremioProviderId,
            sourceItem = null,
            hasOtherSources = true,
        )
        vm.reportStremioPlaybackError(stremioError, expectedPlayGen = staleGen)
        assertNotNull(vm.stremioPlaybackError.value)

        // Now play a Matflix TV IPTV movie while Stremio is expired and Plex is disconnected.
        val iptvUrl = "http://iptv.example.test/movie/user/pass/101.mp4"
        val iptvMovie = VodItem(
            id = 101L,
            kind = Kind.MOVIE,
            remoteId = "101",
            name = "The Matrix",
            poster = null,
            year = 1999,
            rating = 8.7,
            streamUrl = iptvUrl,
            categoryId = null,
            providerId = iptvProviderId,
        )
        vm.play(url = iptvUrl, item = iptvMovie, sourceProviderId = iptvProviderId, sourceItem = iptvMovie)

        // Synchronous guarantees immediately upon switching to IPTV:
        assertNull("Switching to IPTV must synchronously clear stale Stremio error", vm.stremioPlaybackError.value)
        assertFalse("IPTV playback must never be tagged as Stremio", vm.activePlaybackIsStremio.value)
        assertNull("Switching to IPTV must clear stale urgent Stremio prompt", app.container.stremioSession.prompt.value)

        idleMain(1L)
        assertEquals(iptvUrl, app.container.playerManager.playingUrl.value)
        assertFalse(vm.activePlaybackIsStremio.value)
        assertNull(vm.stremioPlaybackError.value)

        // A delayed Stremio stream lookup from before the IPTV switch must NOT interrupt active IPTV playback.
        vm.reportStremioPlaybackError(stremioError, expectedPlayGen = staleGen)
        assertNull("Delayed stale Stremio error must be ignored", vm.stremioPlaybackError.value)
        vm.reportStremioPlaybackError(stremioError, expectedPlayGen = null)
        assertNull("Unscoped Stremio error must not interrupt active IPTV stream", vm.stremioPlaybackError.value)

        // Sanity-check Plex provider exists & stayed completely isolated from IPTV playback.
        assertNotNull(db.providerDao().get(plexProviderId))
        app.container.playerManager.stop()
    }

    @Test
    fun mergedTitleNextEpisodePreservesMatflixIptvPriorityAndStremioPreferenceSeparately() {
        val iptvItem = VodItem(10L, Kind.SERIES, "s10", "Show", null, 2024, null, null, null, 1L)
        val stremioItem = VodItem(20L, Kind.SERIES, "tt9999999", "Show", null, 2024, null, null, null, 9L)
        val iptvEp2 = Episode("ep2", 1, 2, "Episode 2", null, null, null, "http://iptv.local/series/ep2.mp4")
        val stremioEp2 = Episode("tt9999999:1:2", 1, 2, "Episode 2", null, null, null, "${STREMIO_PLAY}series/tt9999999:1:2")
        val sources = UnifiedEpisodeSources(
            iptvChoices = listOf(
                UnifiedEpisodeChoice(
                    origin = com.matflixtv.app.data.search.PlaybackOrigin.MATFLIX_TV,
                    sourceItem = iptvItem,
                    episode = iptvEp2,
                    providerName = "Matflix TV",
                ),
            ),
            stremioChoice = UnifiedEpisodeChoice(
                origin = com.matflixtv.app.data.search.PlaybackOrigin.STREMIO,
                sourceItem = stremioItem,
                episode = stremioEp2,
                providerName = "Stremio",
            ),
        )

        // Matflix TV selected -> plays directly from IPTV without touching Stremio.
        val iptvNext = selectNextEpisodePlayback(
            nextEpisode = iptvEp2,
            availableSources = sources,
            preferredProviderId = 1L,
            preferredSourceItemId = 10L,
            preferredIsStremio = false,
        )
        assertEquals("http://iptv.local/series/ep2.mp4", iptvNext.streamUrl)
        assertEquals(1L, iptvNext.sourceProviderId)

        // Stremio selected -> preserves Stremio source.
        val stremioNext = selectNextEpisodePlayback(
            nextEpisode = iptvEp2,
            availableSources = sources,
            preferredProviderId = 9L,
            preferredSourceItemId = 20L,
            preferredIsStremio = true,
        )
        assertEquals("${STREMIO_PLAY}series/tt9999999:1:2", stremioNext.streamUrl)
        assertEquals(9L, stremioNext.sourceProviderId)
    }
}
