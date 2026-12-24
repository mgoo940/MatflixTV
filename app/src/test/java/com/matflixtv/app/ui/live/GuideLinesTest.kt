package com.matflixtv.app.ui.live

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.tv.material3.LocalTextStyle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.matflixtv.app.ui.theme.Inter
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/** #130: the shortest rows [forGuide] gives 2 lines (Large header, 6 rows on a 1080p TV: ~29.5dp) really draw 2 lines. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // real font metrics
class GuideLinesTest {
    @get:Rule val rule = createComposeRule()

    @Test fun twoLinesFitTheRowsSizedForThem() {
        val row = 29.5f
        val style = GLASS_GRID.copy(rowHeight = row.dp).forGuide(true)
        assertEquals(2, style.lines)
        var drawn = 0
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(2f, 1f)) {
                MaterialTheme { // its 24sp body line height is what cut names back to 1 line
                    CompositionLocalProvider(LocalTextStyle provides LocalTextStyle.current.copy(fontFamily = Inter)) {
                        GuideLines {
                            Box(Modifier.width(120.dp).height(row.dp)) {
                                Text("Sky Cinema Premiere UHD", fontSize = style.sp(14f), fontWeight = FontWeight.Medium,
                                    maxLines = style.lines, overflow = TextOverflow.Ellipsis, onTextLayout = { drawn = it.lineCount })
                            }
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
        assertEquals(2, drawn)
    }
}
