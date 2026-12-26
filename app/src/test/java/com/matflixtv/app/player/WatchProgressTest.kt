package com.matflixtv.app.player

import com.matflixtv.app.data.db.ProgressEntity
import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.model.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchProgressTest {
    private fun ep(id: String, season: Int, number: Int) = Episode(id, season, number, "t$id", null, null, null, "http://s/$id")
    private fun row(episode: String, pos: Long = 60_000, at: Long = 1, done: Boolean = false) =
        ProgressEntity(1, Kind.SERIES, 7, pos, 3_600_000, at, done, episode)

    private val eps = listOf(ep("s2e1", 2, 1), ep("s1e2", 1, 2), ep("s1e1", 1, 1))

    @Test fun nextEpisodeRunsIntoTheNextSeasonAndStopsAtTheLast() {
        assertEquals("s1e2", episodeAfter(eps, "s1e1")?.remoteId)
        assertEquals("s2e1", episodeAfter(eps, "s1e2")?.remoteId)
        assertNull(episodeAfter(eps, "s2e1"))
        assertNull(episodeAfter(eps, "gone"))
    }

    @Test fun watchedAtNinetyFivePercent() {
        assertTrue(isWatched(95_000_000, 100_000_000))
        assertFalse(isWatched(94_000_000, 100_000_000))
    }

    @Test fun watchedWithUnderTwoMinutesLeft() {
        assertTrue(isWatched(1_000_000 - 119_000, 1_000_000)) // 88 % in, but a short one
        assertFalse(isWatched(1_000_000 - 121_000, 1_000_000))
    }

    @Test fun notWatchedWithoutDurationOrMidWay() {
        assertFalse(isWatched(0, 0))
        assertFalse(isWatched(5_000_000, 0))
        assertFalse(isWatched(1_800_000, 3_600_000))
    }

    @Test fun resumeAtNullCompletedAndInProgress() {
        assertEquals(0L, resumeAt(null))
        assertEquals(0L, resumeAt(row("", pos = 0, done = true)))
        assertEquals(90_000L, resumeAt(row("", pos = 90_000)))
    }

    @Test fun noEpisodesGivesNull() = assertNull(nextEpisode(emptyList(), listOf(row("x"))))

    @Test fun noRowsGivesFirstEpisodeSorted() {
        assertEquals(NextEpisode(eps[2], 0, false), nextEpisode(eps, emptyList()))
    }

    @Test fun inProgressResumesThatEpisode() {
        assertEquals(NextEpisode(eps[1], 75_000, true), nextEpisode(eps, listOf(row("s1e2", pos = 75_000))))
    }

    @Test fun completedGivesFollowingEpisodeAcrossSeasons() {
        assertEquals(NextEpisode(eps[1], 0, false), nextEpisode(eps, listOf(row("s1e1", done = true))))
        assertEquals(NextEpisode(eps[0], 0, false), nextEpisode(eps, listOf(row("s1e2", done = true))))
    }

    @Test fun completedFinaleWrapsToFirst() {
        assertEquals(NextEpisode(eps[2], 0, false), nextEpisode(eps, listOf(row("s2e1", done = true))))
    }

    @Test fun rowForUnlistedEpisodeIgnored() {
        assertEquals(NextEpisode(eps[2], 0, false), nextEpisode(eps, listOf(row("gone", at = 9))))
        assertEquals(NextEpisode(eps[1], 60_000, true), nextEpisode(eps, listOf(row("gone", at = 9), row("s1e2", at = 1))))
    }

    @Test fun mostRecentRowWins() {
        val rows = listOf(row("s1e1", done = true, at = 1), row("s1e2", pos = 42_000, at = 5), row("s2e1", pos = 1_000, at = 3))
        assertEquals(NextEpisode(eps[1], 42_000, true), nextEpisode(eps, rows))
    }

    @Test fun posterBarUsesTheNewestRowAndHidesWhenWatched() {
        val item = com.matflixtv.app.ui.vod.VodItem(7, Kind.SERIES, "r", "n", null, null, null, null, null, 1)
        assertEquals(.25f, com.matflixtv.app.ui.vod.progressFraction(item, listOf(row("s1e2", pos = 900_000, at = 5), row("s1e1", done = true, at = 1)))!!, 1e-6f)
        assertNull(com.matflixtv.app.ui.vod.progressFraction(item, listOf(row("s1e2", done = true, at = 5))))
        assertNull(com.matflixtv.app.ui.vod.progressFraction(item, emptyList()))
    }

    @Test fun nextEpisodePromptUsesGenuineCreditsMarkerWhenValid() {
        val duration = 2_700_000L // 45 min
        val creditsStart = 2_580_000L // 43:00 (2 min credits)

        // Before credits start -> hidden
        val before = evaluateNextEpisodePrompt(positionMs = 2_570_000L, durationMs = duration, creditsStartMs = creditsStart)
        assertFalse(before.visible)
        assertTrue(before.usingCreditsMarker)

        // Mid-credits (60 s into 120 s credits) -> visible with 0.5f shade when autoplay is on
        val mid = evaluateNextEpisodePrompt(positionMs = 2_640_000L, durationMs = duration, creditsStartMs = creditsStart, autoplay = true)
        assertTrue(mid.visible)
        assertTrue(mid.usingCreditsMarker)
        assertEquals(0.5f, mid.shade, 1e-4f)

        // When autoplay is off, prompt is visible for manual selection with 0f shade (no countdown)
        val manual = evaluateNextEpisodePrompt(positionMs = 2_640_000L, durationMs = duration, creditsStartMs = creditsStart, autoplay = false)
        assertTrue(manual.visible)
        assertTrue(manual.usingCreditsMarker)
        assertEquals(0f, manual.shade, 1e-6f)
    }

    @Test fun nextEpisodePromptFallsBackToConfigurableThresholdAndGuardsShortClips() {
        val duration = 1_800_000L // 30 min

        // Invalid credits marker (too early or past end) falls back to configurable threshold (90 s)
        val hiddenAt100s = evaluateNextEpisodePrompt(
            positionMs = duration - 100_000L,
            durationMs = duration,
            creditsStartMs = 5_000L,
            fallbackThresholdMs = 90_000L,
            autoplay = true,
        )
        assertFalse(hiddenAt100s.visible)
        assertFalse(hiddenAt100s.usingCreditsMarker)

        val visibleAt45s = evaluateNextEpisodePrompt(
            positionMs = duration - 45_000L,
            durationMs = duration,
            creditsStartMs = duration + 10_000L,
            fallbackThresholdMs = 90_000L,
            autoplay = true,
        )
        assertTrue(visibleAt45s.visible)
        assertFalse(visibleAt45s.usingCreditsMarker)
        assertEquals(0.5f, visibleAt45s.shade, 1e-4f)

        // Default 60 s threshold hides when seeking back before 60 s remaining
        val seekedBack = evaluateNextEpisodePrompt(positionMs = duration - 65_000L, durationMs = duration)
        assertFalse(seekedBack.visible)

        // Very short clip (< 2 min) never pops up fallback prompt
        val shortClip = evaluateNextEpisodePrompt(positionMs = 80_000L, durationMs = 90_000L, fallbackThresholdMs = 60_000L)
        assertFalse(shortClip.visible)
    }
}

