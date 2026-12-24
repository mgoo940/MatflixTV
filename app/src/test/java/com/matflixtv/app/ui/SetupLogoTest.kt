package com.matflixtv.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import com.matflixtv.app.R
import com.matflixtv.app.data.catalogue.PopularCountry
import com.matflixtv.app.data.catalogue.PopularKind
import com.matflixtv.app.data.catalogue.PopularPick
import com.matflixtv.app.data.db.CountryCount
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale

/** Nothing on the setup screens is under the logo, in any of the app's languages. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE) // real text widths
class SetupLogoTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val logo = Rect(848f, 24f, 912f, 88f)
    private val codes = listOf("GB", "DE", "FR", "ES", "IT", "PT", "PL", "NL", "SE", "GR", "RO", "AL", "TR", "BA", "US", "BR")
    private val countries = FormState(countries = codes.map { CountryCount(it, 1_600, false) })
    private val popular = FormState(popular = codes.map { PopularCountry(it, listOf(PopularPick(it.hashCode().toLong(), PopularKind.NEWS, it, null))) })
    private val name = "A playlist with a name that is far too long for one line of any screen it is ever shown on"

    private fun heading(title: Int, expl: Int?, top: Int) = @androidx.compose.runtime.Composable {
        Column(Modifier.fillMaxSize().padding(horizontal = 48.dp).padding(top = top.dp)) { Heading(stringResource(title, name), expl?.let { stringResource(it) }.orEmpty()) }
    }

    @Test fun nothingIsUnderTheLogo() {
        val pages = listOf<Pair<String, @androidx.compose.runtime.Composable () -> Unit>>(
            "countries" to { CountriesScreen(countries) { _, _ -> } },
            "favourites" to { FavouritesScreen(popular) {} },
            "restore" to heading(R.string.pl_restore_backup, R.string.pl_restore_expl, 28),
            "follower" to heading(R.string.pl_sync_follower, R.string.pl_follow_expl, 28),
            "updating" to heading(R.string.pl_updating_title, R.string.pl_loading_expl, 64),
            "restoring" to heading(R.string.pl_restoring_title, R.string.pl_loading_expl, 64),
            "copying" to heading(R.string.pl_copying_title, R.string.pl_loading_expl, 64),
            "done" to heading(R.string.pl_done_title, null, 64),
        )
        var shown by mutableStateOf("en" to pages[0])
        rule.setContent {
            val config = android.content.res.Configuration(LocalConfiguration.current).apply { setLocale(Locale(shown.first)) }
            val context = LocalContext.current.createConfigurationContext(config)
            CompositionLocalProvider(LocalConfiguration provides config, LocalContext provides context) {
                key(shown) { Box(Modifier.fillMaxSize()) { shown.second.second() } }
            }
        }
        val titles = HashSet<String>()
        val covered = ArrayList<String>()
        for (lang in listOf("en", "de", "el", "es", "fr", "it", "nl", "pl", "pt", "ro", "sq", "sv", "tr", "ja")) for (p in pages) {
            rule.runOnIdle { shown = lang to p }
            rule.waitForIdle()
            val nodes = rule.onAllNodes(SemanticsMatcher("text or button") { SemanticsProperties.Text in it.config || SemanticsActions.OnClick in it.config }, useUnmergedTree = true).fetchSemanticsNodes()
            titles += nodes.first().config.getOrNull(SemanticsProperties.Text).toString()
            nodes.filter { it.boundsInRoot.overlaps(logo) }.forEach { covered += "$lang ${p.first} ${it.boundsInRoot} ${it.config.getOrNull(SemanticsProperties.Text)}" }
        }
        assertEquals("the languages were shown", true, titles.size > 40)
        assertEquals(emptyList<String>(), covered)
    }
}
