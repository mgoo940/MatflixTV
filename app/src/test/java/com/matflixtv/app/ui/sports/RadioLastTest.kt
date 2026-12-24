package com.matflixtv.app.ui.sports

import org.junit.Assert.assertEquals
import org.junit.Test

class RadioLastTest {
    /** Alpha tester, 19 Dec: these two were the first choice for Man City v Hull and Leeds v Fulham. */
    @Test fun radioStationsComeAfterTv() {
        val names = listOf("UK: BBC RADIO 5 LIVE SPORTS EXTRA", "UK: BBC RADIO 5 LIVE", "UK: talkSPORT 2", "UK: SKY SPORTS MAIN EVENT", "UK: TNT SPORTS 1", "FR: RADIOLA TV")
        assertEquals(listOf("UK: SKY SPORTS MAIN EVENT", "UK: TNT SPORTS 1", "FR: RADIOLA TV") + names.take(3), names.sortedBy(::isRadio))
    }
}
