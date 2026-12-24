package com.matflixtv.app.ui

import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.repo.SyncStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoadStateTest {
    private operator fun LoadState.get(r: LoadRow) = steps.single { it.row == r }

    @Test fun rowsFollowTheImporter() {
        var s = LoadState.of().after(SyncStage.Connecting, 1_000)
        assertEquals(1_000L, s[LoadRow.CONNECT].startedAt); assertNull(s[LoadRow.CHANNELS].startedAt)
        s = s.after(SyncStage.Loading(Kind.LIVE), 3_000)
        assertTrue(s[LoadRow.CONNECT].finished); assertFalse(s[LoadRow.CHANNELS].finished)
        s = s.after(SyncStage.Loading(Kind.LIVE, 2_000, 5_000), 4_000)
        assertEquals(3_000L, s[LoadRow.CHANNELS].startedAt) // its timer isn't restarted
        assertEquals(2_000, s[LoadRow.CHANNELS].done); assertEquals(5_000, s[LoadRow.CHANNELS].total)
        s = s.after(SyncStage.Loaded(Kind.LIVE, 5_000), 5_000).after(SyncStage.Loading(Kind.MOVIE), 5_000)
        assertTrue(s[LoadRow.CHANNELS].finished); assertEquals(5_000, s[LoadRow.CHANNELS].count)
        s = s.after(SyncStage.Loaded(Kind.MOVIE, 0), 6_000).after(SyncStage.Loaded(Kind.SERIES, null), 6_000)
        assertEquals(0, s[LoadRow.MOVIES].count)
        assertTrue(s.steps.none { it.row == LoadRow.SERIES }) // switched off for this playlist
    }

    @Test fun wellKnownChannelsAreAStepOfTheirOwn() = assertEquals(listOf(LoadRow.POPULAR), LoadState.popular(1).steps.map { it.row })

    @Test fun theImportHasNoFavouritesStep() = assertTrue(LoadState.of().steps.none { it.row == LoadRow.POPULAR })

    /** Live off: what the provider answers first is still the connection. */
    @Test fun withLiveOff() {
        val s = LoadState.of().after(SyncStage.Connecting, 1).after(SyncStage.Loaded(Kind.LIVE, null), 2)
        assertFalse(s[LoadRow.CONNECT].finished)
        assertTrue(s.after(SyncStage.Loading(Kind.MOVIE), 3)[LoadRow.CONNECT].finished)
    }
}
