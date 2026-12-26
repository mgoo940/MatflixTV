package com.matflixtv.app.ui.live

import androidx.compose.ui.graphics.ImageBitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

class KeptBitmapsTest {
    private var made = 0
    private fun picture() = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ImageBitmap::class.java)) { _, _, _ -> null } as ImageBitmap
    private fun get(key: String) = keptBitmaps(listOf(key)) { made++; listOf(picture()) }[0]

    @Before fun reset() {
        clearKeptBitmaps()
        made = 0
    }

    @Test fun drawnOnceUntilThreeOthersAreUsed() {
        val a = get("a")
        assertSame(a, get("a")); assertEquals(1, made)
        get("b"); get("c"); get("a"); get("d") // "b" is the one unused the longest
        assertSame(a, get("a")); assertEquals(4, made)
        get("b"); assertEquals(5, made)
    }

    @Test fun clearKeptBitmapsReleasesEntriesAndUpdatesCount() {
        get("k1")
        get("k2")
        assertEquals(2, keptBitmapCount())
        clearKeptBitmaps()
        assertEquals(0, keptBitmapCount())
        get("k1")
        assertEquals(3, made)
    }
}

