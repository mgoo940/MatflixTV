package com.matflixtv.app.ui

import com.matflixtv.app.data.db.CountryCount
import org.junit.Assert.assertEquals
import org.junit.Test

class LanguageOptionsTest {
    private fun c(code: String?, n: Int) = CountryCount(code, n, false)
    private val all = listOf(c(null, 900), c("DE", 500), c("GB", 100), c("US", 50), c("FR", 200))

    @Test fun theTvsLanguageFirstOtherLast() {
        assertEquals(listOf("English", "German", "French", "Other"), languageOptions(all, "English").map { it.language })
        assertEquals("German", languageOptions(all, "German").first().language)
        assertEquals(150, languageOptions(all, "English").first().channels)
    }

    @Test fun aLanguageTogglesAllItsCountries() {
        val english = languageOptions(all, "English").first().countries
        assertEquals(setOf("GB", "US"), toggled(setOf("GB"), english))       // partly: the rest too
        assertEquals(emptySet<String?>(), toggled(setOf("GB", "US"), english))
    }
}
