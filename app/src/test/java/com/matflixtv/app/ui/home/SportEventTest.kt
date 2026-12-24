package com.matflixtv.app.ui.home

import com.matflixtv.app.data.repo.GuideProgramme
import org.junit.Assert.assertEquals
import org.junit.Test

class SportEventTest {
    private fun ev(title: String) = isSportEvent(GuideProgramme(title, null, null, 0, 1), emptyList())

    private fun ev(title: String, desc: String) = isSportEvent(GuideProgramme(title, desc, null, 0, 1), emptyList())

    @Test fun shortTitlesUseTheDescription() {
        assertEquals(true, ev("MNF", "Brentford v Leeds United. Coverage of the Premier League clash from the Gtech Community Stadium."))
        assertEquals(true, ev("FNF", "Live coverage of the Premier League match between Fulham and Everton."))
        assertEquals(false, ev("MNF", "Highlights of Brentford v Leeds United."))
        assertEquals(false, ev("Sky Sports News", "The latest sports news, with live updates throughout the day."))
    }

    @Test fun eventsOnly() {
        assertEquals(listOf(true, true, true, true), listOf("Live EFL: West Brom v Sheffield United", "LIVE: Test Cricket", "Arsenal vs Spurs", "Live PDC World Darts").map(::ev))
        assertEquals(listOf(false, false, false, false, false), listOf("Paper Talk", "NFL Fantasy", "1st Test Day 2: SA v ENG Hlts", "Best of ENG v SA Highlights", "Law & Order: SVU").map(::ev))
    }
}
