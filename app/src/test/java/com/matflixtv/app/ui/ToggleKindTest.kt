package com.matflixtv.app.ui

import com.matflixtv.app.data.model.Kind
import org.junit.Assert.assertEquals
import org.junit.Test

class ToggleKindTest {
    @Test fun switchesOffAndOnButNeverTheLast() {
        assertEquals("MOVIE", toggleKind("", Kind.MOVIE)); assertEquals("", toggleKind("MOVIE", Kind.MOVIE))
        assertEquals("MOVIE,SERIES", toggleKind("MOVIE", Kind.SERIES)); assertEquals("MOVIE,SERIES", toggleKind("MOVIE,SERIES", Kind.LIVE))
    }
}
