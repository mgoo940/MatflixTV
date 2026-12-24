package com.matflixtv.app.data.repo

import org.junit.Assert.assertEquals
import org.junit.Test

class FillInTest {
    private fun p(title: String, start: Long, stop: Long, icon: String? = null) = GuideProgramme(title, null, null, start, stop, icon = icon)

    @Test fun picturesAndGapsComeFromTheFill() {
        val main = listOf(p("News", 0, 60), p("Film", 60, 180, icon = "own"), p("Late", 240, 300))
        val fill = listOf(p("News at Ten", 0, 55, icon = "news"), p("Film", 60, 180, icon = "other"), p("Quiz", 180, 240, icon = "quiz"),
            p("Late show", 270, 330, icon = "half"))
        val out = fillIn(main, fill)
        assertEquals(listOf("News", "Film", "Quiz", "Late"), out.map { it.title }) // the gap 180–240 filled; titles stay the guide's own
        assertEquals(listOf("news", "own", "quiz", "half"), out.map { it.icon }) // half of "Late" covered is enough
        assertEquals(null, fillIn(listOf(p("Late", 240, 300)), listOf(p("Late show", 280, 330, icon = "x"))).single().icon) // a third isn't
    }

    @Test fun noFillChangesNothing() = assertEquals(listOf("A"), fillIn(listOf(p("A", 0, 10)), emptyList()).map { it.title })
}
