package com.matflixtv.app.data.sync

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.data.backup.BackupRepository
import com.matflixtv.app.data.db.inMemoryDb
import com.matflixtv.app.data.repo.CatalogueSync
import com.matflixtv.app.data.repo.FakeSource
import com.matflixtv.app.data.repo.ProviderRepository
import com.matflixtv.app.data.settings.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.InetAddress

@RunWith(RobolectricTestRunner::class)
class SyncConcurrencyTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun concurrentStartAndOnForegroundCreatesOnlyOneMasterServerWithMatflixBranding(): Unit = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val db = inMemoryDb()
        try {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val prefs = PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("sync.preferences_pb") }
            val providers = ProviderRepository(db, CatalogueSync(db), { FakeSource() }, prefs)
            val settings = SettingsRepository(prefs)
            val backup = BackupRepository(db, settings, providers)
            val manager = SyncManager(
                context = context,
                prefs = prefs,
                backup = backup,
                afterMirror = {},
                scope = scope,
                lan = { InetAddress.getLoopbackAddress() },
            )

            manager.setRole(SyncRole.MASTER)
            manager.start()
            withTimeout(10_000) { while (manager.served == null) delay(15) }
            val initialPort = manager.served!!.port
            assertEquals(1, manager.serverStartCount.get())

            // Hammer start() and onForeground() concurrently as happens at app startup / resume
            listOf(
                async { manager.start() },
                async { manager.onForeground() },
                async { manager.onForeground() },
                async { manager.start() },
                async { manager.onForeground() },
            ).awaitAll()
            delay(250)

            assertNotNull(manager.served)
            assertEquals("Existing master server should be reused without duplicate instances", initialPort, manager.served!!.port)
            assertEquals("Master server should only have been started once", 1, manager.serverStartCount.get())
            assertEquals("Living Room", advertisedBox("Living Room (Matflix TV)"))
            assertEquals("Living Room", advertisedBox("Living Room (Matflix TV) (2)"))

            manager.setRole(SyncRole.OFF)
            withTimeout(10_000) { while (manager.served != null) delay(15) }
        } finally {
            scope.cancel()
            db.close()
        }
    }
}
