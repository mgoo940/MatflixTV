package com.matflixtv.app.data.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NameGuideTest {
    @Test fun eventNamesGiveTheirEvent() {
        assertEquals("Duke vs UNC 7:00 PM", eventTitle("ESPN+ 07: Duke vs UNC 7:00 PM"))
        assertEquals("16:30 Arsenal v Spurs", eventTitle("EPL 03: 16:30 Arsenal v Spurs"))
        assertEquals("Ohio State @ Michigan 12/6", eventTitle("Big Ten+ 2 | Ohio State @ Michigan 12/6"))
        assertEquals("DAZN PPV 1", eventTitle("DAZN PPV 1"))
        assertEquals("Sky Sports+ Event 3", eventTitle("Sky Sports+ Event 3"))
    }

    @Test fun ordinaryNamesAreNotEvents() {
        assertNull(eventTitle("BBC One HD"))
        assertNull(eventTitle("EPL 04"))
        assertNull(eventTitle("ESPN+ 07:"))
        assertNull(eventTitle("Eventide TV"))
    }

    @Test fun byHandTakesThePartAfterTheSeparatorOrTheWholeName() {
        assertEquals("Sky Sports Main Event", nameGuideTitle("UK: Sky Sports Main Event"))
        assertEquals("EPL 04", nameGuideTitle("EPL 04"))
        assertEquals("ESPN+ 07:", nameGuideTitle("ESPN+ 07:"))
    }
}
