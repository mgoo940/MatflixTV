package com.matflixtv.app.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import java.io.File

@RunWith(org.robolectric.RobolectricTestRunner::class)
class RecordingStoreTest {
    private val ctx get() = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
    @get:Rule val tmp = TemporaryFolder()

    @Test fun createMakesUniqueFilesAndDeleteRemoves() {
        val dir = File(tmp.root, "rec") // created on demand
        val store = FileStore(RecStorage.INTERNAL, dir)
        val (a, outA) = store.create("x.ts"); outA.use { it.write(1) }
        val (b, outB) = store.create("x.ts"); outB.use { it.write(2) }
        assertEquals(File(dir, "x.ts").path, a)
        assertEquals(File(dir, "x (2).ts").path, b)
        store.delete(a)
        assertFalse(File(a).exists()); assertTrue(File(b).exists())
        assertNotNull(store.freeBytes())
    }

    @Test fun freeSpaceText() {
        assertEquals("About 4.0 GB free ≈ 2 h HD", freeSpaceText(ctx, 4_000_000_000))
        assertEquals("About 3.8 GB free ≈ 1 h 54 min HD", freeSpaceText(ctx, 3_800_000_000))
        assertEquals("About 0.5 GB free ≈ 15 min HD", freeSpaceText(ctx, 500_000_000))
        assertEquals("Free space unknown", freeSpaceText(ctx, null))
    }

    @Test fun infoFileSitsBesideTheRecordingAndGoesWithIt() {
        val store = FileStore(RecStorage.INTERNAL, File(tmp.root, "info"))
        val (a, out) = store.create("BBC - News - x.ts"); out.use { it.write(1) }
        val r = RecordingEntity(providerId = 1, channelId = 1, channelName = "BBC", channelLogo = null, title = "News", description = "Élection \"special\"",
            scheduledStart = 1, scheduledEnd = 2, programmeStart = null, episodeNum = "S1 E2")
        store.writeInfo(a, infoText(r))
        val f = File(tmp.root, "info/BBC - News - x.info")
        assertEquals(RecordingInfo("News", "BBC", "S1 E2", "Élection \"special\"", 1, 2), parseInfo(f.readText()))
        assertEquals(null, parseInfo(f.readText().take(20)))
        store.delete(a)
        assertFalse(f.exists())
    }
}
