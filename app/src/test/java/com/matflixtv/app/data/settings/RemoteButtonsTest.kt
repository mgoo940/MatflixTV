package com.matflixtv.app.data.settings

import android.view.KeyEvent
import com.matflixtv.app.ui.live.ChannelHistory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteButtonsTest {
    @Test fun defaultsAndReservedKeysAreProtected() {
        val defaults = AppSettings()
        assertTrue(defaults.remoteButtons.isEmpty())
        assertTrue(defaults.numberKeysForChannels)

        // Core D-pad, Back, Home, Volume, Media, Channel keys can never be overridden
        val reserved = listOf(
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_HOME,
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_CHANNEL_UP,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        )
        for (key in reserved) {
            assertFalse("Reserved key $key should not be assignable", isAssignableRemoteKey(key, allowNumberKeys = true))
        }

        // Spare keys are assignable regardless of number-key setting
        assertTrue(isAssignableRemoteKey(KeyEvent.KEYCODE_PROG_RED, allowNumberKeys = false))
        assertTrue(isAssignableRemoteKey(KeyEvent.KEYCODE_PROG_GREEN, allowNumberKeys = false))
        assertTrue(isAssignableRemoteKey(KeyEvent.KEYCODE_LAST_CHANNEL, allowNumberKeys = false))
    }

    @Test fun numberKeysAreAssignableAndActiveOnlyWhenNumberEntryIsOff() {
        val key1 = KeyEvent.KEYCODE_1
        assertFalse(isAssignableRemoteKey(key1, allowNumberKeys = false))
        assertTrue(isAssignableRemoteKey(key1, allowNumberKeys = true))

        val assignments = mapOf(
            key1 to RemoteAction.HOME,
            KeyEvent.KEYCODE_PROG_RED to RemoteAction.LAST_CHANNEL,
        )
        // Number entry ON: number key shortcut is paused, non-number shortcut stays active
        assertNull(resolveRemoteAction(key1, assignments, numberKeysForChannels = true))
        assertEquals(RemoteAction.LAST_CHANNEL, resolveRemoteAction(KeyEvent.KEYCODE_PROG_RED, assignments, numberKeysForChannels = true))

        // Number entry OFF: assigned number key dispatches its custom action
        assertEquals(RemoteAction.HOME, resolveRemoteAction(key1, assignments, numberKeysForChannels = false))
    }

    @Test fun parseAndEncodeRoundTripsAndIgnoresUnknownActionsOrReservedKeys() {
        val map = mapOf(
            KeyEvent.KEYCODE_PROG_RED to RemoteAction.LAST_CHANNEL,
            KeyEvent.KEYCODE_1 to RemoteAction.MOVIES,
        )
        val encoded = map.encodeRemoteButtons()
        assertEquals(map, parseRemoteButtons(encoded))

        val noisy = "${KeyEvent.KEYCODE_DPAD_UP}=HOME,${KeyEvent.KEYCODE_PROG_BLUE}=UNKNOWN_FUTURE_ACT,${KeyEvent.KEYCODE_PROG_GREEN}=SETTINGS"
        assertEquals(mapOf(KeyEvent.KEYCODE_PROG_GREEN to RemoteAction.SETTINGS), parseRemoteButtons(noisy))
    }

    @Test fun channelHistoryToggleLastSwitchesBetweenTwoMostRecentChannels() {
        val history = ChannelHistory<Long> { it }
        // Fewer than 2 channels -> nothing to toggle
        assertNull(history.toggleLast(null))
        history.played(10L)
        assertNull(history.toggleLast(10L))

        // Watch channel 20 -> toggle returns 10, then 20, then 10 cleanly
        history.played(20L)
        assertEquals(10L, history.toggleLast(20L))
        history.played(10L)
        assertEquals(20L, history.toggleLast(10L))
        history.played(20L)
        assertEquals(10L, history.toggleLast(20L))

        // Watching a third channel updates the pair to (10, 30)
        history.played(10L)
        history.played(30L)
        assertEquals(10L, history.toggleLast(30L))
    }
}
