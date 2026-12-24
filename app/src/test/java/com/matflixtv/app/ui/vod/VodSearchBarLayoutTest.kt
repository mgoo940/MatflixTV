package com.matflixtv.app.ui.vod

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import com.matflixtv.app.data.settings.ThemeColour
import com.matflixtv.app.data.settings.ThemeId
import com.matflixtv.app.data.settings.TopMenuDim
import com.matflixtv.app.data.settings.TopMenuStyle
import com.matflixtv.app.ui.GlassTopBar
import com.matflixtv.app.ui.Tab
import com.matflixtv.app.ui.search.SearchBar
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.themeOf
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class VodSearchBarLayoutTest {
    @get:Rule
    val rule = createComposeRule()

    private fun verifyNoOverlap(themeId: ThemeId, fontScale: Float) {
        rule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalTheme provides themeOf(themeId, ThemeColour.DEFAULT, dark = false),
                LocalDensity provides Density(baseDensity.density, fontScale),
            ) {
                Box(Modifier.size(960.dp, 540.dp)) {
                    VodHomeLayout(
                        nav = {
                            GlassTopBar(
                                selected = Tab.MOVIES,
                                onSelect = {},
                                showClock = true,
                                showDate = true,
                                pingMs = 12,
                                tabs = listOf(Tab.HOME, Tab.LIVE, Tab.MOVIES, Tab.SERIES, Tab.SETTINGS),
                                names = emptyMap(),
                                style = TopMenuStyle.ICON_NAME,
                                dim = TopMenuDim.LIGHT,
                                openOnHighlight = false,
                                playlist = "Matflix",
                            )
                        },
                        searchBar = {
                            SearchBar(
                                query = "",
                                onQuery = {},
                                placeholder = "Search in All Movies",
                                modifier = Modifier.width(410.dp).testTag("vod_search_bar"),
                            )
                        },
                        categoryStatus = { Text("Category: All Movies") },
                        hero = { Text("Sample Movie Title") },
                        content = { Text("Poster Grid") },
                    )
                }
            }
        }

        val navBounds = rule.onNodeWithTag("vod_top_nav").getUnclippedBoundsInRoot()
        val searchBounds = rule.onNodeWithTag("vod_search_bar").getUnclippedBoundsInRoot()
        val heroBounds = rule.onNodeWithTag("vod_hero_slot").getUnclippedBoundsInRoot()

        assertTrue(
            "Search bar top (${searchBounds.top}) must sit cleanly below top nav bottom (${navBounds.bottom}) for $themeId at fontScale=$fontScale",
            searchBounds.top >= navBounds.bottom + 8.dp,
        )
        assertTrue(
            "Hero top (${heroBounds.top}) must sit below search bar bottom (${searchBounds.bottom})",
            heroBounds.top >= searchBounds.bottom,
        )
    }

    @Test
    fun celestialGlassSearchBarDoesNotOverlapTopNav() {
        verifyNoOverlap(ThemeId.CELESTIAL_GLASS, fontScale = 1.0f)
    }

    @Test
    fun liquidGlassSearchBarDoesNotOverlapTopNavWithLargeFontScale() {
        verifyNoOverlap(ThemeId.LIQUID_GLASS, fontScale = 1.3f)
    }
}
