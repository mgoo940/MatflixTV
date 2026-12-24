package com.matflixtv.app.data.subscription

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.source.XtreamSource
import com.matflixtv.app.data.source.parseXtreamAccountSnapshot
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicLong

class SubscriptionManagerTest {
    @get:Rule val tempFolder = TemporaryFolder()
    private val server = MockWebServer()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val http = OkHttpClient()

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun epochMs(y: Int, m: Int, d: Int, h: Int = 12): Long =
        ZonedDateTime.of(y, m, d, h, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()

    private fun provider(id: Long = 1L, name: String = "Matflix TV", url: String = "https://matflixtv.xyz", username: String = "alice") =
        ProviderEntity(
            id = id,
            name = name,
            type = ProviderType.XTREAM,
            url = url,
            username = username,
            password = "secret",
            userAgent = null,
            streamFormat = StreamFormat.TS,
            epgOverrideUrls = emptyList(),
            lastSync = null,
        )

    private fun userInfoJson(
        username: String = "alice",
        status: String = "Active",
        auth: Int = 1,
        expDateRaw: String? = null,
        maxConn: String = "2",
        activeConn: String = "1",
    ): String {
        val exp = if (expDateRaw == null) "null" else "\"$expDateRaw\""
        return """{"user_info":{"username":"$username","status":"$status","auth":$auth,"exp_date":$exp,"max_connections":"$maxConn","active_cons":"$activeConn"}}"""
    }

    private fun newRepo(
        storeFile: File = File(tempFolder.newFolder(), "sub.preferences_pb"),
        clock: AtomicLong = AtomicLong(epochMs(2026, 3, 10)),
    ): Pair<SubscriptionRepository, CoroutineScope> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefs = PreferenceDataStoreFactory.create(scope = scope) { storeFile }
        val repo = SubscriptionRepository(
            prefs = prefs,
            json = json,
            sourceFor = { p -> XtreamSource(p.url, p.username.orEmpty(), p.password.orEmpty(), p.streamFormat, http, json, p.userAgent) },
            scope = scope,
            now = { clock.get() },
            zone = { ZoneOffset.UTC },
        )
        return repo to scope
    }

    @Test
    fun parsesActiveNoExpiryExpiredAndMalformedUserInfo() {
        val active = parseXtreamAccountSnapshot(userInfoJson(expDateRaw = (epochMs(2026, 6, 15) / 1000).toString()), json)
        assertNotNull(active)
        assertEquals(ExpiryKind.TIMESTAMP, active!!.expiryKind)
        assertEquals(epochMs(2026, 6, 15), active.expiryEpochMs)
        assertEquals(2, active.userInfo.maxConnections)
        assertEquals(1, active.userInfo.activeConnections)
        assertEquals(1, active.userInfo.auth)

        val unlimited = parseXtreamAccountSnapshot(userInfoJson(expDateRaw = null), json)
        assertNotNull(unlimited)
        assertEquals(ExpiryKind.NO_EXPIRY, unlimited!!.expiryKind)
        assertNull(unlimited.expiryEpochMs)

        val expired = parseXtreamAccountSnapshot(userInfoJson(status = "Expired", auth = 0, expDateRaw = "1700000000"), json)
        assertNotNull(expired)
        assertEquals("Expired", expired!!.userInfo.status)
        assertEquals(0, expired.userInfo.auth)

        assertTrue(runCatching { parseXtreamAccountSnapshot("not json", json) }.exceptionOrNull() is com.matflixtv.app.data.source.XtreamConnectionException)
        assertTrue(runCatching { parseXtreamAccountSnapshot("""{"server_info":{}}""", json) }.exceptionOrNull() is com.matflixtv.app.data.source.XtreamConnectionException)
    }

    @Test
    fun calculatorFormatsCalendarAwareExtensionsAcrossMonthAndYearBoundaries() {
        val activeBefore = epochMs(2026, 1, 20)
        assertEquals("+1 month", SubscriptionCalculator.formatExtensionDuration(epochMs(2026, 1, 31), epochMs(2026, 2, 28), activeBefore, false, ZoneOffset.UTC))
        assertEquals("+3 months", SubscriptionCalculator.formatExtensionDuration(epochMs(2026, 3, 15), epochMs(2026, 6, 15), activeBefore, false, ZoneOffset.UTC))
        assertEquals("+6 months", SubscriptionCalculator.formatExtensionDuration(epochMs(2026, 3, 15), epochMs(2026, 9, 15), activeBefore, false, ZoneOffset.UTC))
        assertEquals("+12 months", SubscriptionCalculator.formatExtensionDuration(epochMs(2026, 3, 15), epochMs(2027, 3, 15), activeBefore, false, ZoneOffset.UTC))
        assertEquals("+14 days", SubscriptionCalculator.formatExtensionDuration(epochMs(2026, 3, 1), epochMs(2026, 3, 15), activeBefore, false, ZoneOffset.UTC))
    }

    @Test
    fun tieredExpiryRemindersTriggerAt14d7d3dAndUnder24hWithZeroAutoNetworkCalls() = runBlocking {
        val exp = epochMs(2026, 3, 20)
        val clock = AtomicLong(epochMs(2026, 3, 1)) // 19 days left -> no prompt
        val (repo, scope) = newRepo(clock = clock)
        val p = provider(1L)
        try {
            repo.recordServerAccount(1L, p.name, p.username, parseXtreamAccountSnapshot(userInfoJson(expDateRaw = (exp / 1000).toString()), json)!!)
            assertNull(repo.nextPrompt(listOf(p)))

            // 10 days left -> DAYS_8_14 bucket
            clock.set(epochMs(2026, 3, 10))
            val p10 = repo.nextPrompt(listOf(p)) as SubscriptionPrompt.ExpiringSoon
            assertEquals("DAYS_8_14", p10.bucketKey)
            repo.acknowledgePrompt(p10)
            assertNull(repo.nextPrompt(listOf(p)))

            // 6 days left -> DAYS_4_7 bucket
            clock.set(epochMs(2026, 3, 14))
            val p6 = repo.nextPrompt(listOf(p)) as SubscriptionPrompt.ExpiringSoon
            assertEquals("DAYS_4_7", p6.bucketKey)
            repo.acknowledgePrompt(p6)

            // 3 days left -> daily bucket
            clock.set(epochMs(2026, 3, 17))
            val p3 = repo.nextPrompt(listOf(p)) as SubscriptionPrompt.ExpiringSoon
            assertTrue(p3.bucketKey.startsWith("DAILY_"))
            repo.acknowledgePrompt(p3)

            // Under 24 hours left
            clock.set(exp - 8 * 3_600_000L)
            val ph = repo.nextPrompt(listOf(p)) as SubscriptionPrompt.ExpiringSoon
            assertEquals("UNDER_24H", ph.bucketKey)
            assertEquals(8, ph.hoursRemaining)
            assertEquals(0, server.requestCount)
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun consecutiveExtensionsReplacePendingRenewalAndPersistAcrossRestarts() = runBlocking {
        val clock = AtomicLong(epochMs(2026, 3, 10))
        val storeFile = File(tempFolder.newFolder(), "consecutive.preferences_pb")
        val p = provider(1L)
        val expMar = epochMs(2026, 3, 15)
        val expJun = epochMs(2026, 6, 15)
        val expSep = epochMs(2026, 9, 15)
        val (repo1, scope1) = newRepo(storeFile = storeFile, clock = clock)
        try {
            repo1.recordServerAccount(1L, p.name, p.username, parseXtreamAccountSnapshot(userInfoJson(expDateRaw = (expMar / 1000).toString()), json)!!)
            val first = repo1.recordServerAccount(1L, p.name, p.username, parseXtreamAccountSnapshot(userInfoJson(expDateRaw = (expJun / 1000).toString()), json)!!)
            assertEquals("+3 months", first?.extensionLabel)

            // Second extension before first is shown accumulates from expMar -> expSep (+6 months)
            val second = repo1.recordServerAccount(1L, p.name, p.username, parseXtreamAccountSnapshot(userInfoJson(expDateRaw = (expSep / 1000).toString()), json)!!)
            assertEquals("+6 months", second?.extensionLabel)
            assertEquals(expMar, second?.previousExpiryEpochMs)
            assertEquals(expSep, second?.newExpiryEpochMs)

            val prompt = repo1.nextPrompt(listOf(p)) as SubscriptionPrompt.Renewed
            assertEquals(expSep, prompt.notification.newExpiryEpochMs)
            repo1.acknowledgePrompt(prompt)
            assertNull(repo1.nextPrompt(listOf(p)))
        } finally {
            scope1.coroutineContext[Job]?.cancelAndJoin()
        }

        // Restarting app does not re-trigger acknowledged renewal
        val (repo2, scope2) = newRepo(storeFile = storeFile, clock = clock)
        try {
            assertNull(repo2.recordServerAccount(1L, p.name, p.username, parseXtreamAccountSnapshot(userInfoJson(expDateRaw = (expSep / 1000).toString()), json)!!))
            assertNull(repo2.nextPrompt(listOf(p)))
            assertEquals(0, server.requestCount)
        } finally {
            scope2.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun reactivationFromExpiredTriggersReactivatedRenewalNotification() = runBlocking {
        val clock = AtomicLong(epochMs(2026, 3, 20))
        val (repo, scope) = newRepo(clock = clock)
        val p = provider(1L)
        try {
            repo.recordServerAccount(
                1L, p.name, p.username,
                parseXtreamAccountSnapshot(userInfoJson(status = "Expired", auth = 0, expDateRaw = (epochMs(2026, 3, 1) / 1000).toString()), json)!!,
            )
            assertTrue(repo.nextPrompt(listOf(p)) is SubscriptionPrompt.Expired)

            val newExp = epochMs(2026, 9, 20)
            val renewal = repo.recordServerAccount(
                1L, p.name, p.username,
                parseXtreamAccountSnapshot(userInfoJson(status = "Active", auth = 1, expDateRaw = (newExp / 1000).toString()), json)!!,
            )
            assertNotNull(renewal)
            assertEquals(RenewalKind.EXTENDED, renewal!!.kind)
            assertEquals("+6 months", renewal.extensionLabel)
            assertEquals(newExp, renewal.newExpiryEpochMs)
            val prompt = repo.nextPrompt(listOf(p)) as SubscriptionPrompt.Renewed
            assertEquals(RenewalKind.EXTENDED, prompt.notification.kind)
            repo.acknowledgePrompt(prompt)

            // Reactivation from expired to unlimited (no expiry date) triggers RenewalKind.REACTIVATED.
            val p2 = provider(2L, name = "Backup")
            repo.recordServerAccount(
                2L, p2.name, p2.username,
                parseXtreamAccountSnapshot(userInfoJson(status = "Expired", auth = 0, expDateRaw = (epochMs(2026, 3, 1) / 1000).toString()), json)!!,
            )
            val reactivated = repo.recordServerAccount(
                2L, p2.name, p2.username,
                parseXtreamAccountSnapshot(userInfoJson(status = "Active", auth = 1, expDateRaw = null), json)!!,
            )
            assertNotNull(reactivated)
            assertEquals(RenewalKind.REACTIVATED, reactivated!!.kind)
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun manualRecheckFetchesServerAndUpdatesCachedState() = runBlocking {
        server.start()
        val expNew = epochMs(2026, 12, 20)
        server.enqueue(MockResponse().setBody(userInfoJson(expDateRaw = (expNew / 1000).toString(), maxConn = "4", activeConn = "2")))
        val (repo, scope) = newRepo()
        val p = provider(1L, url = server.url("/").toString().trimEnd('/'))
        try {
            val result = repo.recheck(p)
            assertEquals(1, server.requestCount)
            assertTrue(result is RecheckResult.Success)
            val updated = result as RecheckResult.Success
            assertEquals(expNew, updated.cached.expiryEpochMs)
            assertEquals(4, updated.cached.maxConnections)
            assertEquals(2, updated.cached.activeConnections)
            assertEquals(expNew, repo.accounts.first()[1L]?.expiryEpochMs)
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }
}
