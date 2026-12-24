package com.matflixtv.app.data.logos

/** tv-logos folders to choose from and the countries (detectCountry codes) they hold, checked against the real tree (2026-12-01). */
val LOGO_FOLDERS: Map<String, List<String>> = mapOf(
    "albania" to listOf("AL"), "argentina" to listOf("AR"), "australia" to listOf("AU"), "austria" to listOf("AT"), "azerbaijan" to listOf("AZ"),
    "belgium" to listOf("BE"), "brazil" to listOf("BR"), "bulgaria" to listOf("BG"), "canada" to listOf("CA"), "chile" to listOf("CL"),
    "costa-rica" to listOf("CR"), "croatia" to listOf("HR"), "czech-republic" to listOf("CZ"), "france" to listOf("FR"), "germany" to listOf("DE"),
    "greece" to listOf("GR"), "hong-kong" to listOf("HK"), "hungary" to listOf("HU"), "india" to listOf("IN"), "indonesia" to listOf("ID"),
    "ireland" to listOf("IE"), "israel" to listOf("IL"), "italy" to listOf("IT"), "lebanon" to listOf("LB"), "lithuania" to listOf("LT"),
    "luxembourg" to listOf("LU"), "malaysia" to listOf("MY"), "malta" to listOf("MT"), "mexico" to listOf("MX"), "netherlands" to listOf("NL"),
    "new-zealand" to listOf("NZ"), "nordic" to listOf("DK", "FI", "IS", "NO", "SE"), "philippines" to listOf("PH"), "poland" to listOf("PL"),
    "portugal" to listOf("PT"), "romania" to listOf("RO"), "russia" to listOf("RU"), "serbia" to listOf("RS"), "singapore" to listOf("SG"),
    "slovakia" to listOf("SK"), "slovenia" to listOf("SI"), "south-africa" to listOf("ZA"), "spain" to listOf("ES"), "switzerland" to listOf("CH"),
    "turkey" to listOf("TR"), "ukraine" to listOf("UA"), "united-arab-emirates" to listOf("AE"), "united-kingdom" to listOf("GB"),
    "united-states" to listOf("US"),
    "international" to emptyList(), "caribbean" to listOf("JM", "HT", "DO", "CU"), "world-africa" to listOf("NG", "KE", "SN", "CI", "SO", "ET"),
    "world-asia" to listOf("TH", "VN", "BD", "PK", "LK", "NP", "JP", "KR", "CN", "TW", "AF"),
    "world-europe" to listOf("CY", "MK", "BA", "ME", "LV", "EE", "MD", "XK", "BY"),
    "world-latin-america" to listOf("CO", "PE", "VE", "EC", "UY", "PY", "BO", "GT", "HN", "SV", "PA"),
    "world-middle-east" to listOf("SA", "EG", "QA", "KW", "MA", "DZ", "TN", "JO", "IQ", "SY", "OM", "BH", "YE", "LY", "SD", "IR", "KU"),
)

/** Folders named as a region (or "International"), not by their countries. */
val LOGO_REGIONS = setOf("international", "caribbean", "world-africa", "world-asia", "world-europe", "world-latin-america", "world-middle-east")

private val FOLDER_OF = LOGO_FOLDERS.flatMap { (f, cs) -> cs.map { it to f } }.toMap()

/** The folder of a detectCountry code; null for none, a script or a language. */
fun logoFolderOf(country: String?): String? = FOLDER_OF[country]

/**
 * "Automatic": the TV's country, the playlists' countries and the international channels. [upgraded]: people who had
 * open-source logos before countries could be chosen also keep the UK and US ones they had.
 */
fun automaticFolders(playlistCountries: Collection<String>, tvCountry: String?, upgraded: Boolean): Set<String> =
    (playlistCountries + tvCountry).mapNotNullTo(LinkedHashSet(), ::logoFolderOf) + "international" +
        if (upgraded) setOf("united-kingdom", "united-states") else emptySet()
