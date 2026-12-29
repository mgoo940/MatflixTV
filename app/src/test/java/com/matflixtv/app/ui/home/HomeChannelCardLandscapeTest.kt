package com.matflixtv.app.ui.home

import android.app.Application
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import coil.Coil
import coil.ImageLoader
import coil.decode.DataSource
import coil.intercept.Interceptor
import coil.request.ErrorResult
import coil.request.SuccessResult
import com.matflixtv.app.data.addons.TmdbClient
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.epg.HomeEpgArtworkRepository
import com.matflixtv.app.data.repo.GuideProgramme
import com.matflixtv.app.data.settings.DEFAULT_LOGO_ORDER
import com.matflixtv.app.data.settings.ThemeId
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.themeOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.Collections

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land")
class HomeChannelCardLandscapeTest {
    val rule = createComposeRule()

    @get:Rule val chain: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Application>()
            Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }).around(rule)

    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope
    private val http = OkHttpClient()
    private val json = Json { ignoreUnknownKeys = true }
    private val requestedUrls = Collections.synchronizedList(mutableListOf<String>())

    @Before
    fun setUp() {
        server = MockWebServer()
        scope = CoroutineScope(SupervisorJob())
        requestedUrls.clear()
    }

    @After
    fun tearDown() {
        Coil.reset()
        scope.cancel()
        runCatching { server.shutdown() }
    }

    private fun installFakeCoilWithDimensions(images: Map<String, Pair<Int, Int>?>) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val interceptor = Interceptor { chain ->
            val url = chain.request.data?.toString().orEmpty()
            requestedUrls += url
            val dims = images[url]
            if (dims != null) {
                val bmp = Bitmap.createBitmap(dims.first, dims.second, Bitmap.Config.ARGB_8888).apply {
                    eraseColor(Color.rgb(30, 90, 160))
                }
                SuccessResult(
                    drawable = BitmapDrawable(app.resources, bmp),
                    request = chain.request,
                    dataSource = DataSource.MEMORY,
                )
            } else {
                ErrorResult(null, chain.request, IOException("Missing image for $url"))
            }
        }
        Coil.setImageLoader(ImageLoader.Builder(app).components { add(interceptor) }.build())
    }

    private fun waitUntilWithLooper(timeoutMillis: Long = 5_000, condition: () -> Boolean) {
        rule.waitUntil(timeoutMillis) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            condition()
        }
    }

    private fun sampleChannel() = ChannelEntity(
        id = 1L,
        providerId = 1L,
        categoryId = 10L,
        remoteId = "1",
        name = "Sky Atlantic",
        logo = null,
        number = 1,
        tvgId = "skyatlantic.uk",
        streamUrl = "http://127.0.0.1:9/1.ts",
    )

    @Test
    fun portraitEpgArtworkUsesAdaptiveBlurredBackdropWhenNoLandscapeReplacementExists() {
        val portraitUrl = "https://epg.example/portrait-400x600.jpg"
        installFakeCoilWithDimensions(mapOf(portraitUrl to (400 to 600)))

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setResponseCode(404)
        }
        server.start()

        val repo = HomeEpgArtworkRepository(
            http = http,
            json = json,
            scope = scope,
            betterPostersBackground = { _, _ -> null },
            tmdbClient = TmdbClient(http, server.url("/tmdb/")),
            tmdbConfig = { false to "" },
            cinemetaManifestUrl = server.url("/cinemeta/manifest.json").toString(),
        )
        val now = 1_700_000_000_000L
        val ch = sampleChannel()
        val prog = GuideProgramme("Premier League Live", "Live match", null, now - 600_000L, now + 1_800_000L, icon = portraitUrl)

        rule.setContent {
            CompositionLocalProvider(
                LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS),
                LocalHomeEpgArtwork provides repo,
            ) {
                ChannelCard(
                    ch = ch,
                    p = prog,
                    now = now,
                    name = ch.name,
                    logoSource = DEFAULT_LOGO_ORDER,
                    modifier = Modifier,
                    onFocused = {},
                    onClick = {},
                )
            }
        }

        rule.waitUntil(5_000) {
            runCatching {
                rule.onNodeWithTag("homeChannelCardBlurredBackdrop", useUnmergedTree = true).assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
        rule.onNodeWithTag("homeChannelCardProgrammeArt", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("homeChannelCardCornerLogo", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Premier League Live").assertIsDisplayed()
        rule.onNodeWithText("Sky Atlantic").assertIsDisplayed()
    }

    @Test
    fun portraitEpgArtworkUpgradesToLandscapeCinemetaEpisodeStillAndPreservesOverlays() {
        val portraitUrl = "https://epg.example/bb-portrait.jpg"
        val landscapeStillUrl = "https://cinemeta.example/bb-s2e4-still.jpg"
        installFakeCoilWithDimensions(
            mapOf(
                portraitUrl to (400 to 600),
                landscapeStillUrl to (1280 to 720),
            ),
        )

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/cinemeta/catalog/series/top/search=") -> MockResponse().setBody(
                        """{"metas":[{"id":"tt0903747","type":"series","name":"Breaking Bad","releaseInfo":"2008-2013"}]}""",
                    )
                    path == "/cinemeta/meta/series/tt0903747.json" -> MockResponse().setBody(
                        """{"meta":{"id":"tt0903747","background":"https://cinemeta.example/bb-bg.jpg","videos":[{"season":2,"episode":4,"thumbnail":"$landscapeStillUrl"}]}}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        val repo = HomeEpgArtworkRepository(
            http = http,
            json = json,
            scope = scope,
            betterPostersBackground = { _, _ -> null },
            tmdbClient = TmdbClient(http, server.url("/tmdb/")),
            tmdbConfig = { false to "" },
            cinemetaManifestUrl = server.url("/cinemeta/manifest.json").toString(),
        )
        val now = 1_700_000_000_000L
        val ch = sampleChannel()
        val prog = GuideProgramme("Breaking Bad", "Drama", "1.3.0/1", now - 600_000L, now + 1_800_000L, icon = portraitUrl)

        rule.setContent {
            CompositionLocalProvider(
                LocalTheme provides themeOf(ThemeId.LIQUID_GLASS),
                LocalHomeEpgArtwork provides repo,
            ) {
                ChannelCard(
                    ch = ch,
                    p = prog,
                    now = now,
                    name = ch.name,
                    logoSource = DEFAULT_LOGO_ORDER,
                    modifier = Modifier,
                    onFocused = {},
                    onClick = {},
                )
            }
        }

        waitUntilWithLooper {
            requestedUrls.contains(landscapeStillUrl) &&
                runCatching {
                    rule.onNodeWithTag("homeChannelCardBlurredBackdrop", useUnmergedTree = true).assertDoesNotExist()
                    true
                }.getOrDefault(false)
        }
        rule.waitForIdle()
        assertTrue(requestedUrls.contains(landscapeStillUrl))
        rule.onNodeWithTag("homeChannelCardProgrammeArt", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("homeChannelCardCornerLogo", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("homeChannelCardBlurredBackdrop", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithText("Breaking Bad").assertIsDisplayed()
    }

    @Test
    fun portraitExternalBetterPostersIsRejectedAndFallsThroughToLandscapeCinemetaBackdrop() {
        val portraitEpgUrl = "https://epg.example/bb-portrait.jpg"
        val bpPortraitUrl = "https://bp.example/bb-portrait-400x600.jpg"
        val brokenEpisodeUrl = "https://cinemeta.example/bb-broken-ep.jpg"
        val landscapeBackdropUrl = "https://cinemeta.example/bb-landscape-1280x720.jpg"
        installFakeCoilWithDimensions(
            mapOf(
                portraitEpgUrl to (400 to 600),
                bpPortraitUrl to (400 to 600),
                brokenEpisodeUrl to null,
                landscapeBackdropUrl to (1280 to 720),
            ),
        )

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/cinemeta/catalog/series/top/search=") -> MockResponse().setBody(
                        """{"metas":[{"id":"tt0903747","type":"series","name":"Breaking Bad","releaseInfo":"2008-2013"}]}""",
                    )
                    path == "/cinemeta/meta/series/tt0903747.json" -> MockResponse().setBody(
                        """{"meta":{"id":"tt0903747","background":"$landscapeBackdropUrl","videos":[{"season":2,"episode":4,"thumbnail":"$brokenEpisodeUrl"}]}}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        val repo = HomeEpgArtworkRepository(
            http = http,
            json = json,
            scope = scope,
            betterPostersBackground = { _, _ -> bpPortraitUrl },
            tmdbClient = TmdbClient(http, server.url("/tmdb/")),
            tmdbConfig = { false to "" },
            cinemetaManifestUrl = server.url("/cinemeta/manifest.json").toString(),
        )
        val now = 1_700_000_000_000L
        val ch = sampleChannel()
        val prog = GuideProgramme("Breaking Bad", "Drama", "1.3.0/1", now - 600_000L, now + 1_800_000L, icon = portraitEpgUrl)

        rule.setContent {
            CompositionLocalProvider(
                LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS),
                LocalHomeEpgArtwork provides repo,
            ) {
                ChannelCard(
                    ch = ch,
                    p = prog,
                    now = now,
                    name = ch.name,
                    logoSource = DEFAULT_LOGO_ORDER,
                    modifier = Modifier,
                    onFocused = {},
                    onClick = {},
                )
            }
        }

        waitUntilWithLooper {
            repo.isKnownLandscape(landscapeBackdropUrl) == true &&
                runCatching {
                    rule.onNodeWithTag("homeChannelCardBlurredBackdrop", useUnmergedTree = true).assertDoesNotExist()
                    true
                }.getOrDefault(false)
        }
        rule.waitForIdle()
        assertTrue(repo.isLandscapeRejected(bpPortraitUrl))
        assertTrue(repo.isImageFailed(brokenEpisodeUrl))
        assertTrue(requestedUrls.contains(landscapeBackdropUrl))
        rule.onNodeWithTag("homeChannelCardProgrammeArt", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("homeChannelCardCornerLogo", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("homeChannelCardBlurredBackdrop", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun portraitExternalArtworkWithoutLandscapeAlternativeKeepsAdaptiveBlurredFallback() {
        val portraitEpgUrl = "https://epg.example/show-portrait.jpg"
        val bpSquareUrl = "https://bp.example/show-square-500x500.jpg"
        val cinemetaPortraitUrl = "https://cinemeta.example/show-portrait-300x450.jpg"
        installFakeCoilWithDimensions(
            mapOf(
                portraitEpgUrl to (400 to 600),
                bpSquareUrl to (500 to 500),
                cinemetaPortraitUrl to (300 to 450),
            ),
        )

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/cinemeta/catalog/series/top/search=") -> MockResponse().setBody(
                        """{"metas":[{"id":"tt0903747","type":"series","name":"Breaking Bad","releaseInfo":"2008-2013"}]}""",
                    )
                    path == "/cinemeta/meta/series/tt0903747.json" -> MockResponse().setBody(
                        """{"meta":{"id":"tt0903747","background":"$cinemetaPortraitUrl"}}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        val repo = HomeEpgArtworkRepository(
            http = http,
            json = json,
            scope = scope,
            betterPostersBackground = { _, _ -> bpSquareUrl },
            tmdbClient = TmdbClient(http, server.url("/tmdb/")),
            tmdbConfig = { false to "" },
            cinemetaManifestUrl = server.url("/cinemeta/manifest.json").toString(),
        )
        val now = 1_700_000_000_000L
        val ch = sampleChannel()
        val prog = GuideProgramme("Breaking Bad", "Drama", "1.3.0/1", now - 600_000L, now + 1_800_000L, icon = portraitEpgUrl)

        rule.setContent {
            CompositionLocalProvider(
                LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS),
                LocalHomeEpgArtwork provides repo,
            ) {
                ChannelCard(
                    ch = ch,
                    p = prog,
                    now = now,
                    name = ch.name,
                    logoSource = DEFAULT_LOGO_ORDER,
                    modifier = Modifier,
                    onFocused = {},
                    onClick = {},
                )
            }
        }

        waitUntilWithLooper {
            repo.isLandscapeRejected(bpSquareUrl) && repo.isLandscapeRejected(cinemetaPortraitUrl)
        }
        rule.waitForIdle()
        rule.onNodeWithTag("homeChannelCardBlurredBackdrop", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("homeChannelCardProgrammeArt", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("homeChannelCardCornerLogo", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun nativelyLandscapeEpgArtworkSkipsBlurredBackdropAndExternalLookup() {
        val landscapeUrl = "https://epg.example/landscape-1280x720.jpg"
        installFakeCoilWithDimensions(mapOf(landscapeUrl to (1280 to 720)))

        val serverHits = Collections.synchronizedList(mutableListOf<String>())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                serverHits += request.path.orEmpty()
                return MockResponse().setResponseCode(500)
            }
        }
        server.start()

        val repo = HomeEpgArtworkRepository(
            http = http,
            json = json,
            scope = scope,
            betterPostersBackground = { _, _ -> null },
            tmdbClient = TmdbClient(http, server.url("/tmdb/")),
            tmdbConfig = { false to "" },
            cinemetaManifestUrl = server.url("/cinemeta/manifest.json").toString(),
        )
        val now = 1_700_000_000_000L
        val ch = sampleChannel()
        val prog = GuideProgramme("Breaking Bad", "Drama", "1.3.0/1", now - 600_000L, now + 1_800_000L, icon = landscapeUrl)

        rule.setContent {
            CompositionLocalProvider(
                LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS),
                LocalHomeEpgArtwork provides repo,
            ) {
                ChannelCard(
                    ch = ch,
                    p = prog,
                    now = now,
                    name = ch.name,
                    logoSource = DEFAULT_LOGO_ORDER,
                    modifier = Modifier,
                    onFocused = {},
                    onClick = {},
                )
            }
        }

        rule.waitForIdle()
        rule.onNodeWithTag("homeChannelCardProgrammeArt", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("homeChannelCardCornerLogo", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("homeChannelCardBlurredBackdrop", useUnmergedTree = true).assertDoesNotExist()
        assertTrue(serverHits.isEmpty())
    }
}
