package com.matflixtv.app.player

import android.net.Uri
import androidx.media3.datasource.DataSpec
import com.matflixtv.app.BuildConfig
import com.matflixtv.app.data.source.streamRequest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PlaybackHttpUserAgentTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun performMedia3Get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        explicitUserAgent: String? = null,
    ) {
        val factory = createPlaybackHttpDataSourceFactory(
            headers = headers,
            explicitUserAgent = explicitUserAgent,
            allowCrossProtocolRedirects = true,
        )
        val dataSource = factory.createDataSource()
        try {
            dataSource.open(DataSpec(Uri.parse(url)))
            val buffer = ByteArray(16)
            dataSource.read(buffer, 0, buffer.size)
        } finally {
            dataSource.close()
        }
    }

    @Test
    fun defaultMedia3RequestSendsDynamicMatflixTvUserAgent() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("stream-bytes"))
        val url = server.url("/live/channel.ts").toString()

        performMedia3Get(url)

        val recorded = server.takeRequest()
        val expected = "MatflixTV/${BuildConfig.VERSION_NAME}"
        assertEquals(expected, recorded.getHeader("User-Agent"))
        assertFalse(recorded.getHeader("User-Agent").orEmpty().contains("Dalvik", ignoreCase = true))
        assertEquals("MatflixTV/1.4.1", matflixMedia3UserAgent("1.4.1"))
    }

    @Test
    fun explicitStreamUserAgentOverridesDefaultAndPreservesAuxiliaryHeaders() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("stream-bytes"))
        val rawUrl = server.url("/vod/movie.mkv").toString() +
            "|User-Agent=CustomStremioAgent/9.0&Referer=https://origin.example/watch&Authorization=Bearer%20tok123"
        val req = streamRequest(rawUrl, userAgent = "ProviderAgent/2.0", login = null)

        performMedia3Get(
            url = req.url,
            headers = req.headers,
            explicitUserAgent = "ProviderAgent/2.0",
        )

        val recorded = server.takeRequest()
        assertEquals("CustomStremioAgent/9.0", recorded.getHeader("User-Agent"))
        assertEquals("https://origin.example/watch", recorded.getHeader("Referer"))
        assertEquals("Bearer tok123", recorded.getHeader("Authorization"))
    }

    @Test
    fun explicitProviderUserAgentOverridesDefaultWhenStreamHasNoUserAgent() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("stream-bytes"))
        val url = server.url("/live/provider.m3u8").toString()

        performMedia3Get(
            url = url,
            headers = mapOf("Referer" to "https://iptv.example/", "X-Custom" to "abc"),
            explicitUserAgent = "ProviderBox/3.5",
        )

        val recorded = server.takeRequest()
        assertEquals("ProviderBox/3.5", recorded.getHeader("User-Agent"))
        assertEquals("https://iptv.example/", recorded.getHeader("Referer"))
        assertEquals("abc", recorded.getHeader("X-Custom"))
    }

    @Test
    fun caseInsensitiveLowercaseUserAgentHeaderOverridesDefaultWithoutDuplicateHeader() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("stream-bytes"))
        val url = server.url("/stremio/stream.mp4").toString()

        performMedia3Get(
            url = url,
            headers = mapOf(
                "user-agent" to "AddonHeaderAgent/1.2",
                "Referer" to "https://addon.example/",
            ),
        )

        val recorded = server.takeRequest()
        assertEquals("AddonHeaderAgent/1.2", recorded.getHeader("User-Agent"))
        assertEquals("https://addon.example/", recorded.getHeader("Referer"))
        assertTrue(recorded.headers.values("User-Agent").size == 1)
    }
}
