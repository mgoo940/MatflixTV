package com.matflixtv.app.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.matflixtv.app.ui.vod.Btn
import com.matflixtv.app.ui.vod.PlayButtons
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalComposeUiApi::class)
class PlayButtonFocusTest {
    @get:Rule val rule = createComposeRule()

    @Test fun playKeepsTheFocusWhenTheEpisodesLoad() {
        var loaded by mutableStateOf(false)
        val play = FocusRequester()
        lateinit var mode: InputModeManager
        rule.setContent {
            mode = LocalInputModeManager.current
            Row {
                PlayButtons(if (loaded) "Resume" else "Play", play, onFromStart = if (loaded) ({}) else null) {}
                Btn("Favourite") {}
            }
        }
        rule.runOnIdle { mode.requestInputMode(InputMode.Keyboard); play.requestFocus() }
        rule.onNodeWithText("Play").assertIsFocused()
        loaded = true
        rule.onNodeWithText("Resume").assertIsFocused()
    }
}
