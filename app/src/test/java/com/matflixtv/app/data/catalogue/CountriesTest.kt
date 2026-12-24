package com.matflixtv.app.data.catalogue

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CountriesTest {
    @Test fun prefixes() = mapOf(
        "UK| ENTERTAINMENT" to "GB", "UK | SPORTS" to "GB", "GB: News" to "GB", "US | NEWS" to "US", "USA - Movies" to "US",
        "DE: Sport" to "DE", "4K-AR Movies" to "SA", "AR| MBC" to "SA", "ARAB | Kids" to "SA", "FR| Cinéma" to "FR",
        "|IN| Hindi" to "IN", "[PL] Filmy" to "PL", "CY| Sports" to "CY", "EXYU: Sport" to "RS", "SK| Šport" to "SK",
    ).forEach { (name, code) -> assertEquals(name, code, detectCountry(name)) }

    @Test fun scripts() {
        assertEquals("script:Arab", detectCountry("قنوات رياضية"))
        assertEquals("script:Cyrl", detectCountry("Кино"))
        assertEquals("script:Grek", detectCountry("Ταινίες"))
    }

    /** #123: "EU| SCHWEIZ" had no country, so Switzerland was missing from Languages & countries. */
    @Test fun regionThenCountryName() = mapOf(
        "EU| SCHWEIZ" to "CH", "EU | Suisse" to "CH", "EU: FRANCE SPORT" to "FR", "EU| ÖSTERREICH" to "AT", "EU| UNITED KINGDOM" to "GB",
    ).forEach { (name, code) -> assertEquals(name, code, detectCountry(name)) }

    @Test fun regionWithoutCountryName() = listOf("EU| SPORTS", "EU| FRANCEINFO TV", "EUROSPORT").forEach { assertNull(it, detectCountry(it)) }

    @Test fun noCountry() = listOf("Sports", "Movies 2024", "Kids", "UKTV Play", "USA Network").forEach { assertNull(it, detectCountry(it)) }

    @Test fun cyprusIsGreekNotOther() {
        assertEquals("Greek", languageOf(detectCountry("CY| Cytavision")))
        assertFalse(matchesLanguage(detectCountry("CY| Cytavision"), "English"))
    }

    @Test fun languages() {
        assertEquals("English", languageOf("GB")); assertEquals("English", languageOf("US"))
        assertEquals("Arabic", languageOf("SA")); assertEquals("Arabic", languageOf("script:Arab")); assertEquals("Other", languageOf(null))
    }

    @Test fun labels() {
        assertEquals("United Kingdom", countryLabel("GB"))
        assertEquals("Arabic script", countryLabel("script:Arab"))
        assertEquals("Other", countryLabel(null))
    }

    @Test fun languageWords() {
        assertEquals("lang:English", detectCountry("ENGLISH SERIES ⁴ᴷ"))
        assertEquals("lang:English", detectCountry("English Kids"))
        assertEquals("lang:Turkish", detectCountry("TURKISH ATV SERIES"))
        assertEquals("GB", detectCountry("UK| ENGLISH MOVIES")) // a country prefix wins
        assertNull(detectCountry("NETFLIX SERIES"))
        assertEquals("English", languageOf("lang:English"))
        assertEquals("Any country", countryLabel("lang:English"))
    }

    @Test fun matchesTvLanguage() {
        assertTrue(matchesLanguage("GB", "English"))
        assertTrue(matchesLanguage("lang:English", "English"))
        assertTrue(matchesLanguage(null, "English")) // no language detected: keep it
        assertFalse(matchesLanguage("SA", "English"))
        assertFalse(matchesLanguage("lang:Turkish", "English"))
    }

    @Test fun englishCountries() {
        assertEquals(setOf("GB", "US", "CA", "AU", "IE", "NZ"), countriesOfLanguage("English"))
        assertEquals(emptySet<String>(), countriesOfLanguage("Klingon"))
    }
}
