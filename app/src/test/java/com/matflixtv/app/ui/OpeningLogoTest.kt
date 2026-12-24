package com.matflixtv.app.ui

import android.graphics.BitmapFactory
import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.matflixtv.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OpeningLogoTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun matflixOpeningLogoAssetDecodesCleanly() {
        val bitmap = BitmapFactory.decodeResource(rule.activity.resources, R.drawable.ic_launcher_matflix_foreground)
        assertNotNull("Matflix TV opening logo drawable should decode", bitmap)
        assertTrue(bitmap.width > 0 && bitmap.height > 0)
    }

    @Test fun theScreensWaitForTheLogoAndASkipBringsThem() {
        val opening = Opening(play = true)
        rule.mainClock.autoAdvance = false
        rule.activity.setContentAfterLogo(opening) { BasicText("guide") }
        rule.mainClock.advanceTimeBy(500)
        rule.waitForIdle()
        rule.onNodeWithText("guide").assertDoesNotExist()
        rule.runOnUiThread { opening.end(); androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications() }
        repeat(60) { rule.mainClock.advanceTimeByFrame(); rule.waitForIdle() }
        rule.onNodeWithText("guide").assertExists()
        assertEquals(Opening.Phase.GONE, opening.phase)
    }

    @Test fun noLogoWhenNotCold() {
        rule.activity.setContentAfterLogo(Opening(play = false)) { BasicText("guide") }
        rule.onNodeWithText("guide").assertExists()
    }
}
