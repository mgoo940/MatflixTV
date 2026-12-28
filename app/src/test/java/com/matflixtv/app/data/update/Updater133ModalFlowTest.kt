package com.matflixtv.app.data.update

import android.content.Context
import android.os.Build
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.ui.Screen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Updater133ModalFlowTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true }

    private val sampleUpdate = Update(
        version = "1.3.3",
        apkUrl = "https://github.com/mgoo940/MatflixTV/releases/download/v1.3.3/Matflix-TV.apk",
        tag = "v1.3.3",
        apkSizeBytes = 42L * 1024L * 1024L,
        releaseSummary = "What's new\nFaster Stremio\nRedesigned updater",
    )

    private fun newPrefs(name: String, scope: CoroutineScope) =
        PreferenceDataStoreFactory.create(scope = scope) { File(tmp.newFolder(name), "prefs.preferences_pb") }

    @Test
    fun installPermissionStatusDoesNotMisreportApi25AsGranted() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        assertEquals(
            InstallPermissionStatus.UNSUPPORTED_OR_UNKNOWN,
            checkInstallPermissionStatus(ctx, sdkInt = Build.VERSION_CODES.N_MR1),
        )
        val api26Status = checkInstallPermissionStatus(ctx, sdkInt = Build.VERSION_CODES.O)
        assertTrue(api26Status == InstallPermissionStatus.GRANTED || api26Status == InstallPermissionStatus.DENIED)
    }

    @Test
    fun automaticUpdatePromptGatingSuppressesDuringOnboardingPlaybackAndOtherModalsWhileManualBypasses() {
        val available = UpdateFlowState.Available(sampleUpdate)

        // Suppressed on onboarding, loading, playback, and settings
        assertFalse(canShowAutomaticUpdatePrompt(Screen.Setup(), manual = false, flowState = available))
        assertFalse(canShowAutomaticUpdatePrompt(Screen.Loading, manual = false, flowState = available))
        assertFalse(canShowAutomaticUpdatePrompt(Screen.Player("BBC One", live = true), manual = false, flowState = available))
        assertFalse(canShowAutomaticUpdatePrompt(Screen.Settings(), manual = false, flowState = available))

        // Suppressed on Home when another modal dialog is active
        assertFalse(canShowAutomaticUpdatePrompt(Screen.Home, manual = false, flowState = available, hasSubscriptionPrompt = true))
        assertFalse(canShowAutomaticUpdatePrompt(Screen.Home, manual = false, flowState = available, hasStremioPrompt = true))
        assertFalse(canShowAutomaticUpdatePrompt(Screen.Home, manual = false, flowState = available, hasParentalPrompt = true))

        // Allowed on normal idle screens with no competing prompt
        assertTrue(canShowAutomaticUpdatePrompt(Screen.Home, manual = false, flowState = available))
        assertTrue(canShowAutomaticUpdatePrompt(Screen.Live, manual = false, flowState = available))
        assertTrue(canShowAutomaticUpdatePrompt(Screen.Vod, manual = false, flowState = available))

        // Manual checks from Settings › About › Version always bypass automatic gating
        assertTrue(canShowAutomaticUpdatePrompt(Screen.Settings(), manual = true, flowState = available))
    }

    @Test
    fun beginUpdatePausesForDeniedPermissionAndAutoResumesOnHostResumeIntoHandover() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val permissionGranted = AtomicBoolean(false)
            val apkBytes = "FAKE_VERIFIED_APK_PAYLOAD".toByteArray()
            val fakeClient = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(apkBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                    .build()
            }.build()
            val passVerifier = object : ApkVerifier {
                override fun verify(apkFile: File): ApkVerificationResult =
                    ApkVerificationResult.Verified(packageName = "com.matflixtv.app", versionCode = 30L)
            }
            val updater = Updater(
                context = ctx,
                http = fakeClient,
                json = json,
                prefs = newPrefs("perm_resume", scope),
                currentVersion = "1.3.2",
                currentVersionCode = 29,
                apkVerifier = passVerifier,
                permissionStatusProvider = {
                    if (permissionGranted.get()) InstallPermissionStatus.GRANTED else InstallPermissionStatus.DENIED
                },
                usableSpaceBytes = { 512L * 1024L * 1024L },
            )

            // 1. Denied permission enters PermissionRequired without starting download
            updater.beginUpdate(sampleUpdate, scope)
            assertTrue(updater.flowState.value is UpdateFlowState.PermissionRequired)

            // 2. User enables permission in system settings and returns -> onHostResumed auto-continues to Handover
            permissionGranted.set(true)
            updater.onHostResumed(scope)

            val deadline = System.currentTimeMillis() + 5_000L
            while (updater.flowState.value !is UpdateFlowState.Handover && System.currentTimeMillis() < deadline) {
                delay(25)
            }
            val state = updater.flowState.value
            assertTrue("Expected Handover state gating PackageInstaller, got $state", state is UpdateFlowState.Handover)
            assertTrue("Verified APK should remain staged until handover", File(ctx.cacheDir, MATFLIX_APK_NAME).exists())

            // Clean up staged APK
            updater.cancelUpdate()
            assertFalse("Cancelling from Handover must delete staged APK", File(ctx.cacheDir, MATFLIX_APK_NAME).exists())
            assertEquals(UpdateFlowState.Idle, updater.flowState.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun insufficientStoragePrecheckFailsCleanlyBeforeDownloading() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            var networkCalled = false
            val fakeClient = OkHttpClient.Builder().addInterceptor { chain ->
                networkCalled = true
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("x".toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            }.build()
            val updater = Updater(
                context = ctx,
                http = fakeClient,
                json = json,
                prefs = newPrefs("low_storage", scope),
                currentVersion = "1.3.2",
                currentVersionCode = 29,
                permissionStatusProvider = { InstallPermissionStatus.GRANTED },
                usableSpaceBytes = { 10L * 1024L * 1024L },
            )

            updater.install(sampleUpdate)

            assertFalse("Download must not start when storage precheck fails", networkCalled)
            val err = updater.flowState.value as? UpdateFlowState.Error
            assertTrue("Expected UpdateFlowState.Error, got ${updater.flowState.value}", err != null)
            assertEquals(UpdateErrorKind.INSUFFICIENT_STORAGE, err!!.kind)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancellingActiveDownloadDeletesPartialApkAndResetsToIdle() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val startedChunk = CountDownLatch(1)
            val fakeClient = OkHttpClient.Builder().addInterceptor { chain ->
                val slowSource = object : ForwardingSource(Buffer().write(ByteArray(128 * 1024))) {
                    private var firstRead = true
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        if (firstRead) {
                            firstRead = false
                            startedChunk.countDown()
                            return super.read(sink, minOf(byteCount, 8192L))
                        }
                        Thread.sleep(5_000)
                        return -1L
                    }
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        okhttp3.ResponseBody.create(
                            "application/vnd.android.package-archive".toMediaType(),
                            128 * 1024L,
                            slowSource.buffer(),
                        ),
                    )
                    .build()
            }.build()
            val updater = Updater(
                context = ctx,
                http = fakeClient,
                json = json,
                prefs = newPrefs("cancel_dl", scope),
                currentVersion = "1.3.2",
                currentVersionCode = 29,
                permissionStatusProvider = { InstallPermissionStatus.GRANTED },
                usableSpaceBytes = { 512L * 1024L * 1024L },
            )

            updater.beginUpdate(sampleUpdate, scope)
            assertTrue("Download should begin streaming", startedChunk.await(3, TimeUnit.SECONDS))
            updater.cancelUpdate()

            val deadline = System.currentTimeMillis() + 3_000L
            val apk = File(ctx.cacheDir, MATFLIX_APK_NAME)
            while (apk.exists() && System.currentTimeMillis() < deadline) {
                delay(25)
            }
            assertEquals(UpdateFlowState.Idle, updater.flowState.value)
            assertFalse("Partial APK must be cleaned up on cancel", apk.exists())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun sizeFormattingAndReleaseSummaryHelpersAreCompactAndNullSafe() {
        assertNull(formatUpdateSizeMb(null))
        assertNull(formatUpdateSizeMb(0L))
        assertEquals("5.50 MB", formatUpdateSizeMb((5.5 * 1024 * 1024).toLong()))
        assertEquals("42.0 MB", formatUpdateSizeMb(42L * 1024 * 1024))

        val summary = summarizeReleaseBody("## Release 1.3.3\n- Item 1\n- Item 2\n- Item 3\n- Item 4\n- Item 5\n- Item 6")
        assertTrue(summary != null && summary.lines().size <= 5)
    }
}
