package com.matflixtv.app.data

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.data.update.ApkMetadata
import com.matflixtv.app.data.update.ApkVerificationResult
import com.matflixtv.app.data.update.ApkVerifier
import com.matflixtv.app.data.update.GhAsset
import com.matflixtv.app.data.update.GhRelease
import com.matflixtv.app.data.update.MATFLIX_APK_NAME
import com.matflixtv.app.data.update.MATFLIX_RELEASES_URL
import com.matflixtv.app.data.update.Update
import com.matflixtv.app.data.update.UpdateCheckResult
import com.matflixtv.app.data.update.Updater
import com.matflixtv.app.data.update.isNewer
import com.matflixtv.app.data.update.isProductionRelease
import com.matflixtv.app.data.update.isTrustedReleaseApkUrl
import com.matflixtv.app.data.update.plainNotes
import com.matflixtv.app.data.update.selectLatestProductionUpdate
import com.matflixtv.app.data.update.signaturesCompatible
import com.matflixtv.app.data.update.verifyApkMetadata
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class UpdaterTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun versions() {
        assertTrue(isNewer("v0.2.0", "0.1.0"))
        assertTrue(isNewer("v0.10.0", "0.9.5"))
        assertTrue(isNewer("1.1", "1.0.9"))
        assertTrue(isNewer("v1.3.2", "1.3.1"))
        assertFalse(isNewer("v1.3.1", "1.3.1"))
        assertFalse(isNewer("v0.1.0", "0.1.0"))
        assertFalse(isNewer("v0.1", "0.1.0"))
        assertFalse(isNewer("v0.0.9", "0.1.0"))
        assertFalse(isNewer("v0.2.0-beta", "0.2.0"))
        assertTrue(isNewer("v1.3.0", "1.3.0-beta1"))
        assertFalse(isNewer("v1.2.1", "1.3.0-beta1"))
        assertFalse(isNewer("v1.3.0-beta1", "1.3.0-beta1"))
    }

    @Test fun notes() {
        assertEquals("What's new\nBulk hide channels\nSee the site", plainNotes("## What's new\n**Bulk hide** channels\nSee [the site](https://x)"))
    }

    @Test fun fullNotesAreNotCut() {
        val long = (1..100).joinToString("\n") { "- change $it" }
        assertEquals(long, plainNotes(long, max = Int.MAX_VALUE))
        assertTrue(plainNotes(long).endsWith("…"))
    }

    @Test fun updaterTargetsOnlyMatflixTvRepositoryAndProductionAsset() {
        assertTrue(Updater.AUTO_UPDATES_ENABLED)
        assertEquals("https://api.github.com/repos/mgoo940/MatflixTV/releases", MATFLIX_RELEASES_URL)
        assertEquals("Matflix-TV.apk", MATFLIX_APK_NAME)
        assertFalse(MATFLIX_RELEASES_URL.contains("majorleeevil"))
        assertFalse(MATFLIX_RELEASES_URL.contains("imd-tv"))

        assertTrue(isTrustedReleaseApkUrl("https://github.com/mgoo940/MatflixTV/releases/download/v1.3.2/Matflix-TV.apk"))
        assertFalse(isTrustedReleaseApkUrl("http://github.com/mgoo940/MatflixTV/releases/download/v1.3.2/Matflix-TV.apk"))
        assertFalse(isTrustedReleaseApkUrl("https://github.com/majorleeevil/imd-tv/releases/download/v1.3.2/imd-tv.apk"))
        assertFalse(isTrustedReleaseApkUrl("https://github.com/mgoo940/MatflixTV/releases/download/v1.3.2/Matflix-TV-debug.apk"))
        assertFalse(isTrustedReleaseApkUrl("https://github.com/mgoo940/MatflixTV/releases/download/v1.3.2/imd-tv.apk"))
        assertFalse(isTrustedReleaseApkUrl("https://evil.example/mgoo940/MatflixTV/releases/download/v1.3.2/Matflix-TV.apk"))
        assertFalse(isTrustedReleaseApkUrl("https://github.com/mgoo940/MatflixTV/releases/download/../Matflix-TV.apk"))
        assertFalse(isTrustedReleaseApkUrl("https://github.com/mgoo940/MatflixTV/releases/download/v1.3.2/Matflix-TV.apk?foo=bar"))
    }

    @Test fun releaseSelectionIgnoresDraftPrereleaseDebugTvTestAndUnsignedBuilds() {
        fun asset(tag: String, name: String = MATFLIX_APK_NAME) =
            GhAsset(name, "https://github.com/mgoo940/MatflixTV/releases/download/$tag/$name")

        val releases = listOf(
            GhRelease("v1.4.0", name = "Matflix TV 1.4.0", draft = true, assets = listOf(asset("v1.4.0"))),
            GhRelease("v1.3.9", name = "Matflix TV 1.3.9", prerelease = true, assets = listOf(asset("v1.3.9"))),
            GhRelease("v1.3.8-debug", name = "Debug Build", assets = listOf(asset("v1.3.8-debug"))),
            GhRelease("v1.3.7", name = "Matflix TV tvTest Build", assets = listOf(asset("v1.3.7"))),
            GhRelease("v1.3.6", name = "Unsigned Release", assets = listOf(asset("v1.3.6"))),
            GhRelease("v1.3.5", name = "Wrong Asset Only", assets = listOf(asset("v1.3.5", "Matflix-TV-debug.apk"))),
            GhRelease("v1.3.2", name = "Matflix TV 1.3.2", assets = listOf(asset("v1.3.2"))),
            GhRelease("v1.3.3", name = "Matflix TV 1.3.3", assets = listOf(asset("v1.3.3"))),
            GhRelease("v1.3.1", name = "Matflix TV 1.3.1", assets = listOf(asset("v1.3.1"))),
        )

        assertFalse(isProductionRelease(releases[0]))
        assertFalse(isProductionRelease(releases[1]))
        assertFalse(isProductionRelease(releases[2]))
        assertFalse(isProductionRelease(releases[3]))
        assertFalse(isProductionRelease(releases[4]))
        assertTrue(isProductionRelease(releases[7]))

        val chosen = selectLatestProductionUpdate(releases, currentVersion = "1.3.1")
        assertNotNull(chosen)
        assertEquals("1.3.3", chosen!!.version)
        assertEquals("https://github.com/mgoo940/MatflixTV/releases/download/v1.3.3/Matflix-TV.apk", chosen.apkUrl)

        assertNull(selectLatestProductionUpdate(releases, currentVersion = "1.3.3"))
    }

    @Test fun apkMetadataVerificationFailsClosedOnMismatchCorruptDowngradeOrBadSignature() {
        val certA = setOf("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        val certB = setOf("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")

        // Valid upgrade
        assertEquals(
            ApkVerificationResult.Verified("com.matflixtv.app", 29L),
            verifyApkMetadata(ApkMetadata("com.matflixtv.app", 29L, certA), "com.matflixtv.app", 28L, certA),
        )
        // Valid v3 key rotation lineage
        assertTrue(signaturesCompatible(certA, certB, archiveHistoryDigests = certA + certB))
        assertFalse(signaturesCompatible(certA, certB, archiveHistoryDigests = emptySet()))
        assertFalse(signaturesCompatible(emptySet(), certA))
        assertFalse(signaturesCompatible(certA, emptySet()))

        // Corrupt / unreadable archive
        assertEquals(
            ApkVerificationResult.CorruptArchive,
            verifyApkMetadata(null, "com.matflixtv.app", 28L, certA),
        )
        // Wrong package ID (e.g. upstream org.imdtv.iptvtv)
        assertEquals(
            ApkVerificationResult.PackageMismatch("org.imdtv.iptvtv", "com.matflixtv.app"),
            verifyApkMetadata(ApkMetadata("org.imdtv.iptvtv", 29L, certA), "com.matflixtv.app", 28L, certA),
        )
        // Same or older versionCode
        assertEquals(
            ApkVerificationResult.VersionNotNewer(28L, 28L),
            verifyApkMetadata(ApkMetadata("com.matflixtv.app", 28L, certA), "com.matflixtv.app", 28L, certA),
        )
        assertEquals(
            ApkVerificationResult.VersionNotNewer(27L, 28L),
            verifyApkMetadata(ApkMetadata("com.matflixtv.app", 27L, certA), "com.matflixtv.app", 28L, certA),
        )
        // Signing certificate mismatch
        assertEquals(
            ApkVerificationResult.SignatureMismatch,
            verifyApkMetadata(ApkMetadata("com.matflixtv.app", 29L, certB), "com.matflixtv.app", 28L, certA),
        )
    }

    @Test fun updaterHandles404RateLimitAndVerificationRejectionGracefully(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val prefs = PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("upd.preferences_pb") }
            var statusCode = 404
            var body = "[]"
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(statusCode)
                    .message("status")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }.build()
            val json = Json { ignoreUnknownKeys = true }
            val rejectSignature = object : ApkVerifier {
                override fun verify(apkFile: File): ApkVerificationResult = ApkVerificationResult.SignatureMismatch
            }
            val updater = Updater(
                context = context,
                http = http,
                json = json,
                prefs = prefs,
                currentVersion = "1.3.1",
                apkVerifier = rejectSignature,
            )

            // 404 -> no releases yet -> UpToDate cleanly (no crash, no error)
            assertEquals(UpdateCheckResult.UP_TO_DATE, updater.checkResult(manual = true))
            assertNull(updater.available.value)

            // 403 / 429 -> RateLimited cleanly
            statusCode = 403
            assertEquals(UpdateCheckResult.RATE_LIMITED, updater.checkResult(manual = true))
            statusCode = 429
            assertEquals(UpdateCheckResult.RATE_LIMITED, updater.checkResult(manual = true))

            // 200 with valid production release -> detects update
            statusCode = 200
            body = """[
                {"tag_name":"v1.3.2","name":"Matflix TV 1.3.2","draft":false,"prerelease":false,
                 "assets":[{"name":"Matflix-TV.apk","browser_download_url":"https://github.com/mgoo940/MatflixTV/releases/download/v1.3.2/Matflix-TV.apk"}]}
            ]"""
            assertEquals(UpdateCheckResult.UPDATE_AVAILABLE, updater.checkResult(manual = true))
            val update = updater.available.value
            assertNotNull(update)
            assertEquals("1.3.2", update!!.version)

            // Untrusted download URL rejected before network download
            updater.install(Update("1.3.2", "https://github.com/majorleeevil/imd-tv/releases/download/v1.3.2/imd-tv.apk"))
            assertNotNull(updater.error.value)
            assertTrue(updater.error.value!!.contains("verified", ignoreCase = true))

            // Signature mismatch rejects install, sets error, and deletes downloaded APK
            updater.install(update)
            assertNotNull(updater.error.value)
            assertTrue(updater.error.value!!.contains("signature", ignoreCase = true))
            assertFalse(File(context.cacheDir, MATFLIX_APK_NAME).exists())
        } finally {
            scope.cancel()
        }
    }
}
