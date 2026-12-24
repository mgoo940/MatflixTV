package com.matflixtv.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import com.matflixtv.app.data.catalogue.PopularCountry
import com.matflixtv.app.data.catalogue.PopularKind
import com.matflixtv.app.data.catalogue.PopularPick
import com.matflixtv.app.data.db.CountryCount
import com.matflixtv.app.data.repo.SyncStage
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The remote's way through the add-playlist screens: focus is always on something, Back never loses picks. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-mdpi")
@OptIn(ExperimentalComposeUiApi::class, ExperimentalTestApi::class)
class PlaylistFlowTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private lateinit var mode: InputModeManager

    private fun show(content: @androidx.compose.runtime.Composable () -> Unit) {
        rule.setContent { mode = LocalInputModeManager.current; Box(androidx.compose.ui.Modifier.fillMaxSize()) { content() } }
        rule.runOnIdle { mode.requestInputMode(InputMode.Keyboard) }
        rule.waitForIdle()
    }
    private fun press(k: Key, times: Int = 1) = repeat(times) { rule.onNode(isFocused()).performKeyInput { pressKey(k) }; rule.waitForIdle() }
    private fun back() { rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; rule.waitForIdle() }
    private fun focusedOn(text: String) = rule.onNode(isFocused()).assert(hasAnyDescendant(hasText(text)).let { d -> androidx.compose.ui.test.SemanticsMatcher("shows $text") { d.matches(it) || hasText(text).matches(it) } })

    /** Every category, 12 channels each. */
    private fun picks(country: String, base: Long) = PopularCountry(country, PopularKind.entries.flatMapIndexed { r, k -> (0 until 12).map { PopularPick(base + r * 100 + it, k, "$country $k $it", null) } })
    private val state = FormState(popular = listOf(picks("GB", 0), picks("DE", 10_000)))

    @Test fun pickThenBackTwiceKeepsThePick() {
        var done: List<Long>? = null
        show { FavouritesScreen(state) { done = it } }
        focusedOn("GB ENTERTAINMENT 0")
        press(Key.DirectionRight); press(Key.DirectionCenter)
        press(Key.DirectionLeft); press(Key.DirectionCenter) // picked second, shown first
        rule.onNodeWithText("Selected: 2").assertIsDisplayed()
        back(); focusedOn("Continue"); assertEquals(null, done)
        back(); assertEquals(listOf(0L, 1L), done)
    }

    @Test fun downReachesEveryRowThenContinueAndUpComesBack() {
        show { FavouritesScreen(state) {} }
        PopularKind.entries.drop(1).forEach { press(Key.DirectionDown); focusedOn("GB $it 0") }
        press(Key.DirectionDown); focusedOn("Continue")
        press(Key.DirectionUp); focusedOn("GB MUSIC 0")
        press(Key.DirectionRight, 11); focusedOn("GB MUSIC 11")
        press(Key.DirectionRight); focusedOn("GB MUSIC 11") // the end stays put
    }

    @Test fun anotherCountryShowsItsChannels() {
        show { FavouritesScreen(state) {} }
        press(Key.DirectionUp); focusedOn("United Kingdom  84")
        press(Key.DirectionRight); focusedOn("Germany  84"); press(Key.DirectionCenter); focusedOn("Germany  84")
        press(Key.DirectionDown); rule.onNodeWithText("Entertainment").assertIsDisplayed()
        press(Key.DirectionCenter); rule.onNodeWithText("Selected: 1").assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithText("GB ENTERTAINMENT 0").fetchSemanticsNodes().size)
    }

    private fun loading(s: FormState, left: () -> Unit) {
        rule.mainClock.autoAdvance = false // the spinner and timer never idle
        show { LoadingScreen(s, left) }
        rule.mainClock.advanceTimeBy(200)
    }
    private val adding = FormState(busy = true, load = LoadState.of().after(SyncStage.Connecting, 0))
    /** Only asked: the answers are in their own window. */
    private fun answer(text: String) { rule.mainClock.advanceTimeBy(300); rule.onNodeWithText(text).assertIsDisplayed(); rule.onNodeWithText(text).performClick(); rule.mainClock.advanceTimeBy(300) }

    @Test fun cancelAsksFirst() {
        var left = 0
        loading(adding) { left++ }
        focusedOn("Cancel"); press(Key.DirectionCenter)
        answer("Keep Loading"); assertEquals(0, left); rule.onNodeWithText("Yes, Cancel").assertDoesNotExist()
        back(); answer("Yes, Cancel"); assertEquals(1, left)
    }

    @Test fun anEditGoesOnWithoutAsking() {
        var left = 0
        loading(adding.copy(job = FormJob.EDIT)) { left++ }
        focusedOn("Continue in the Background"); back(); assertEquals(1, left)
    }

    @Test fun welcomeStartsOnEnterWithTheRemote() {
        val pressed = mutableListOf<String>()
        show { WelcomeScreen({}, { pressed += "remote" }, { pressed += "restore" }, { pressed += "follow" }) }
        focusedOn("Enter with the Remote"); press(Key.DirectionCenter)
        press(Key.DirectionDown); focusedOn("Restore Backup"); press(Key.DirectionCenter)
        press(Key.DirectionDown); focusedOn("Sync as Follower"); press(Key.DirectionCenter)
        assertEquals(listOf("remote", "restore", "follow"), pressed)
    }

    private val countries = FormState(countries = listOf(CountryCount("GB", 900, false), CountryCount("US", 700, false), CountryCount("DE", 500, false), CountryCount("FR", 100, true), CountryCount(null, 20, false)))

    @Test fun initialCountriesDefaultToMatchTvLanguage() {
        var done: Pair<Set<String?>?, Boolean>? = null
        show { CountriesScreen(countries) { s, m -> done = s to m } }
        // Default selection automatically matches TV language (English + Other = GB, US, null).
        rule.onNodeWithText("Selected: 3").assertIsDisplayed()
        back(); focusedOn("Continue"); assertEquals(null, done)
        press(Key.DirectionCenter)
        assertEquals(setOf("GB", "US", null) to true, done)
    }

    @Test fun languagesSwitchTheirCountries() {
        var done: Set<String?>? = null
        show { CountriesScreen(countries) { s, m -> done = s; assertEquals(false, m) } }
        // Starts with English (GB, US) + Other selected; toggling English turns GB and US off, leaving Other.
        press(Key.DirectionDown); focusedOn("English  1,600"); press(Key.DirectionCenter); focusedOn("English  1,600")
        rule.onNodeWithText("Selected: 1").assertIsDisplayed()
        back(); focusedOn("Continue"); assertEquals(null, done)
        press(Key.DirectionCenter); assertEquals(setOf<String?>(null), done)
    }

    @Test fun nothingSelectedDoesNotContinue() {
        var done: Set<String?>? = null; var calls = 0
        show { CountriesScreen(countries) { s, _ -> done = s; calls++ } }
        focusedOn("Match TV Language (English)")
        press(Key.DirectionRight, 2); focusedOn("Select None"); press(Key.DirectionCenter)
        rule.onNodeWithText("Choose at least one").assertIsDisplayed()
        back(); focusedOn("Continue"); press(Key.DirectionCenter); assertEquals(0, calls)
        back(); assertEquals(1, calls); assertEquals(null, done) // as they were
    }

    @Test fun downFromFinalChipsReachesBottomRightContinueAndUpReturns() {
        show { CountriesScreen(countries) { _, _ -> } }
        val continueBounds = rule.onNodeWithText("Continue").fetchSemanticsNode().boundsInRoot
        val selectAllBounds = rule.onNodeWithText("Select All").fetchSemanticsNode().boundsInRoot
        val germanyBounds = rule.onNodeWithText("Germany  500").fetchSemanticsNode().boundsInRoot
        val selectedBounds = rule.onNodeWithText("Selected: 3").fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertTrue("Continue should be below top controls", continueBounds.top > selectAllBounds.bottom)
        org.junit.Assert.assertTrue("Continue should be below chips", continueBounds.top > germanyBounds.bottom)
        org.junit.Assert.assertTrue("Continue should be right-aligned relative to selection count", continueBounds.left > selectedBounds.right)

        press(Key.DirectionDown) // Language chips
        press(Key.DirectionDown) // Country chips
        press(Key.DirectionDown) // Continue footer
        focusedOn("Continue")
        press(Key.DirectionUp)
        val focusedBounds = rule.onNode(isFocused()).fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertTrue("Up from Continue should return to chips above footer", focusedBounds.bottom <= continueBounds.top)
    }

    /** OK twice: only the TV's language (and what has none), and the setting. */
    @Test fun matchTvLanguageThenContinue() {
        var done: Pair<Set<String?>?, Boolean>? = null
        show { CountriesScreen(countries) { s, m -> done = s to m } }
        focusedOn("Match TV Language (English)"); press(Key.DirectionCenter); focusedOn("Continue"); assertEquals(null, done)
        press(Key.DirectionCenter); assertEquals(setOf("GB", "US", null) to true, done)
    }

    @Test fun chipsChangedAfterMatchingAreNotTheSetting() {
        var done: Pair<Set<String?>?, Boolean>? = null
        show { CountriesScreen(countries) { s, m -> done = s to m } }
        press(Key.DirectionCenter); rule.onNodeWithText("Germany  500").performClick(); back(); press(Key.DirectionCenter)
        assertEquals(setOf("GB", "US", "DE", null) to false, done)
    }

    /** A playlist with nothing in the TV's language starts on Select All, falls back cleanly, and keeps Continue accessible. */
    @Test fun nothingToMatchStartsOnSelectAllAndFallsBackCleanly() {
        var done: Pair<Set<String?>?, Boolean>? = null
        show { CountriesScreen(FormState(countries = listOf(CountryCount("DE", 5, false), CountryCount("FR", 5, false)))) { s, m -> done = s to m } }
        focusedOn("Select All"); rule.onNodeWithText("Match TV Language (English)").assertDoesNotExist()
        rule.onNodeWithText("Selected: 2").assertIsDisplayed()
        back(); focusedOn("Continue"); press(Key.DirectionCenter)
        assertEquals(setOf<String?>("DE", "FR") to false, done)
    }

    /** Unsupported TV language with an "Other" bucket falls back to all visible countries instead of leaving only "Other". */
    @Test fun unsupportedTvLanguageFallsBackToVisibleCountries() {
        val list = listOf(CountryCount("GB", 900, false), CountryCount("DE", 500, false), CountryCount("FR", 100, true), CountryCount(null, 20, false))
        val (selected, matched) = initialCountrySelection(list, tvLang = "Japanese")
        assertEquals(setOf("GB", "DE", null), selected)
        assertEquals(false, matched)
    }

    @Test fun findingChannelsCanBeSkipped() {
        var left = 0
        rule.mainClock.autoAdvance = false
        show { LoadingScreen(FormState(busy = true, load = LoadState.popular(0), result = com.matflixtv.app.data.repo.SyncResult(0, 1, 0, 0, 0, 0))) { left++ } }
        rule.mainClock.advanceTimeBy(200)
        focusedOn("Skip"); back(); assertEquals(1, left)
    }

    @Test fun matflixLoadingShowsDedicatedMessageAndVpnCard() {
        loading(adding.copy(matflix = true, name = "Matflix TV")) {}
        rule.onNodeWithText("Connecting to Matflix TV servers").assertIsDisplayed()
        rule.onNodeWithText("VPN Recommended").assertIsDisplayed()
        focusedOn("Cancel")
    }
}
