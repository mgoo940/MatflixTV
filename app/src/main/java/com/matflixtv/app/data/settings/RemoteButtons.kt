package com.matflixtv.app.data.settings

import android.view.KeyEvent
import androidx.annotation.StringRes
import com.matflixtv.app.R

/** Actions assignable to spare physical remote control buttons under Settings › Remote Control › Remote Buttons. */
enum class RemoteAction(@StringRes val labelRes: Int) {
    LAST_CHANNEL(R.string.set_b_remote_act_last_channel),
    HOME(R.string.live_tab_home),
    LIVE(R.string.live_tv_guide),
    MOVIES(R.string.live_tab_movies),
    SERIES(R.string.live_tab_series),
    SEARCH(R.string.live_tab_search),
    RECORDINGS(R.string.live_tab_recordings),
    RECORD(R.string.set_b_remote_act_record),
    SETTINGS(R.string.live_tab_settings),
}

/** Default remote button mapping applied once on fresh installations: Menu (KEYCODE_MENU = 82) → Home. */
val DEFAULT_FRESH_REMOTE_BUTTONS: String = "${KeyEvent.KEYCODE_MENU}=${RemoteAction.HOME.name}"

/** Shared capture-mode flag so global remote shortcut dispatch ignores keys while the user is binding a button. */
object RemoteCaptureState {
    @Volatile
    var capturing: Boolean = false
}

/**
 * Pure guard deciding whether a physical remote shortcut press may be dispatched on the current screen.
 * Blocks shortcuts during onboarding, initial loading, button capture, trailer playback, text entry,
 * parental PIN dialogs, and critical confirmation/system modals.
 */
fun canDispatchRemoteShortcut(
    isOnboardingOrLoading: Boolean,
    capturing: Boolean,
    trailerActive: Boolean,
    parentalOpen: Boolean,
    inSearchTyping: Boolean,
    criticalModalOpen: Boolean,
): Boolean =
    !isOnboardingOrLoading &&
        !capturing &&
        !trailerActive &&
        !parentalOpen &&
        !inSearchTyping &&
        !criticalModalOpen

/** True for physical 0–9 and numpad 0–9 keys. */
fun isNumberKeyCode(keyCode: Int): Boolean =
    keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ||
        keyCode in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9

/** Keys reserved for core navigation, system controls, or media transport that must never be overridden. */
private val RESERVED_REMOTE_KEYS = setOf(
    KeyEvent.KEYCODE_UNKNOWN,
    KeyEvent.KEYCODE_DPAD_UP,
    KeyEvent.KEYCODE_DPAD_DOWN,
    KeyEvent.KEYCODE_DPAD_LEFT,
    KeyEvent.KEYCODE_DPAD_RIGHT,
    KeyEvent.KEYCODE_DPAD_CENTER,
    KeyEvent.KEYCODE_ENTER,
    KeyEvent.KEYCODE_NUMPAD_ENTER,
    KeyEvent.KEYCODE_BACK,
    KeyEvent.KEYCODE_ESCAPE,
    KeyEvent.KEYCODE_HOME,
    KeyEvent.KEYCODE_POWER,
    KeyEvent.KEYCODE_SLEEP,
    KeyEvent.KEYCODE_WAKEUP,
    KeyEvent.KEYCODE_VOLUME_UP,
    KeyEvent.KEYCODE_VOLUME_DOWN,
    KeyEvent.KEYCODE_VOLUME_MUTE,
    KeyEvent.KEYCODE_MUTE,
    KeyEvent.KEYCODE_APP_SWITCH,
    KeyEvent.KEYCODE_ASSIST,
    KeyEvent.KEYCODE_VOICE_ASSIST,
    KeyEvent.KEYCODE_MEDIA_PLAY,
    KeyEvent.KEYCODE_MEDIA_PAUSE,
    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
    KeyEvent.KEYCODE_MEDIA_STOP,
    KeyEvent.KEYCODE_MEDIA_REWIND,
    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
    KeyEvent.KEYCODE_MEDIA_NEXT,
    KeyEvent.KEYCODE_MEDIA_PREVIOUS,
    KeyEvent.KEYCODE_CHANNEL_UP,
    KeyEvent.KEYCODE_CHANNEL_DOWN,
)

/**
 * Whether [keyCode] may be assigned as a custom remote shortcut.
 * Number keys are assignable only when normal channel-number entry is disabled ([allowNumberKeys] == true),
 * independent of the Channel Numbers display preference.
 */
fun isAssignableRemoteKey(keyCode: Int, allowNumberKeys: Boolean): Boolean {
    if (keyCode <= 0 || keyCode in RESERVED_REMOTE_KEYS) return false
    if (isNumberKeyCode(keyCode) && !allowNumberKeys) return false
    return true
}

/**
 * Resolves the active [RemoteAction] for a pressed [keyCode] given the configured [assignments]
 * and whether normal channel-number entry is enabled ([numberKeysForChannels]).
 */
fun resolveRemoteAction(
    keyCode: Int,
    assignments: Map<Int, RemoteAction>,
    numberKeysForChannels: Boolean,
): RemoteAction? {
    if (keyCode <= 0 || keyCode in RESERVED_REMOTE_KEYS) return null
    if (isNumberKeyCode(keyCode) && numberKeysForChannels) return null
    return assignments[keyCode]
}

/**
 * Parses `"keyCode=ACTION,keyCode=ACTION"` (comma or newline separated) into a deterministic map,
 * skipping unknown actions or invalid key codes so backups from other versions never fail.
 */
fun parseRemoteButtons(encoded: String): Map<Int, RemoteAction> {
    if (encoded.isBlank()) return emptyMap()
    val out = LinkedHashMap<Int, RemoteAction>()
    encoded.split(',', '\n').forEach { token ->
        val trimmed = token.trim()
        if (trimmed.isEmpty()) return@forEach
        val keyCode = trimmed.substringBefore('=').trim().toIntOrNull() ?: return@forEach
        val actionName = trimmed.substringAfter('=', "").trim()
        val action = RemoteAction.entries.find { it.name == actionName } ?: return@forEach
        if (keyCode > 0 && keyCode !in RESERVED_REMOTE_KEYS) {
            out[keyCode] = action
        }
    }
    return out
}

/** Serialises custom remote button assignments into a compact, stable string for DataStore and backups. */
fun Map<Int, RemoteAction>.encodeRemoteButtons(): String =
    entries
        .filter { (code, _) -> code > 0 && code !in RESERVED_REMOTE_KEYS }
        .sortedBy { it.key }
        .joinToString(",") { (code, action) -> "$code=${action.name}" }

/** Human-readable label for a captured Android TV remote [keyCode]. */
fun remoteKeyLabel(keyCode: Int): String = when (keyCode) {
    KeyEvent.KEYCODE_PROG_RED -> "Red"
    KeyEvent.KEYCODE_PROG_GREEN -> "Green"
    KeyEvent.KEYCODE_PROG_YELLOW -> "Yellow"
    KeyEvent.KEYCODE_PROG_BLUE -> "Blue"
    KeyEvent.KEYCODE_INFO -> "Info"
    KeyEvent.KEYCODE_GUIDE -> "Guide"
    KeyEvent.KEYCODE_MENU -> "Menu"
    KeyEvent.KEYCODE_DVR -> "DVR"
    KeyEvent.KEYCODE_TV -> "TV"
    KeyEvent.KEYCODE_LAST_CHANNEL -> "Last Channel"
    KeyEvent.KEYCODE_BOOKMARK -> "Bookmark"
    KeyEvent.KEYCODE_MEDIA_RECORD -> "Record"
    KeyEvent.KEYCODE_SETTINGS -> "Settings"
    KeyEvent.KEYCODE_CAPTIONS -> "Subtitles"
    KeyEvent.KEYCODE_SEARCH -> "Search"
    KeyEvent.KEYCODE_STAR -> "*"
    KeyEvent.KEYCODE_POUND -> "#"
    in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> (keyCode - KeyEvent.KEYCODE_0).toString()
    in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> "Numpad ${keyCode - KeyEvent.KEYCODE_NUMPAD_0}"
    else -> KeyEvent.keyCodeToString(keyCode)
        .removePrefix("KEYCODE_")
        .replace('_', ' ')
        .lowercase()
        .split(' ')
        .joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
        .ifBlank { "Key $keyCode" }
}
