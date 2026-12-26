package com.matflixtv.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TimeshiftOrphanCleanupTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun protectsActivePlayerAndMultiWatchDirsAndRecentSegmentWrites() {
        val base = tmp.newFolder("timeshift")
        val now = 2_000_000_000L
        val oldTime = now - 30 * 60_000L
        val recentTime = now - 2 * 60_000L

        // 1. Active main player directory (old mtime, but registered as active) -> must NOT be pruned
        val activeMain = File(base, "1001").apply {
            mkdirs()
            File(this, "seg0.ts").apply { writeText("a"); setLastModified(oldTime) }
            setLastModified(oldTime)
        }
        // 2. Active Multi-Watch tile directory (old mtime, registered as active) -> must NOT be pruned
        val activeTile = File(base, "1002").apply {
            mkdirs()
            File(this, "seg0.ts").apply { writeText("b"); setLastModified(oldTime) }
            setLastModified(oldTime)
        }
        // 3. Unregistered directory with an old parent mtime but a recently modified segment -> must NOT be pruned
        val recentlyWritten = File(base, "1003").apply {
            mkdirs()
            File(this, "seg1.ts").apply { writeText("c"); setLastModified(recentTime) }
            setLastModified(oldTime)
        }
        // 4. Non-numeric directory and plain file -> ignored
        File(base, "recordings").apply { mkdirs(); setLastModified(oldTime) }
        File(base, "1004.tmp").apply { writeText("d"); setLastModified(oldTime) }
        // 5. Confirmed orphaned numeric directory (>10 minutes old across dir + children) -> SHOULD be pruned
        val orphan = File(base, "1005").apply {
            mkdirs()
            File(this, "seg0.ts").apply { writeText("e"); setLastModified(oldTime) }
            setLastModified(oldTime)
        }

        val activePaths = setOf(activeMain.canonicalPath, activeTile.canonicalPath)
        val candidates = findOrphanedTimeshiftDirs(
            base = base,
            activeCanonicalPaths = activePaths,
            nowMs = now,
        )

        assertEquals(listOf(orphan.name), candidates.map { it.name })
        assertTrue(activeMain.exists())
        assertTrue(activeTile.exists())
        assertTrue(recentlyWritten.exists())
    }

    @Test
    fun returnsEmptyWhenBaseMissingOrEmpty() {
        val missing = File(tmp.root, "does-not-exist")
        assertTrue(findOrphanedTimeshiftDirs(missing, emptySet(), nowMs = 1_000_000L).isEmpty())
    }
}
