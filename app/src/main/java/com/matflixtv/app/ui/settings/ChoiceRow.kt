package com.matflixtv.app.ui.settings

import androidx.compose.ui.res.stringResource
import com.matflixtv.app.R
import androidx.annotation.StringRes

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import com.matflixtv.app.data.settings.priorityChoices
import com.matflixtv.app.data.settings.withPriority
import com.matflixtv.app.ui.MenuFrame
import com.matflixtv.app.ui.MenuItem

/** "No default given" for [ChoiceRow]/[StepperRow] (null can be a real default, e.g. the TV's subtitle language). */
object NoDefault

/** " (Default)" after the default option's label, in the drop-down list only (user, 2026-11-17). */
@Composable
fun defaultTag(o: Any?, default: Any?) = if (default !== NoDefault && o == default) stringResource(R.string.set_a_default_tag) else ""

/**
 * A multiple-choice setting: OK opens a drop-down list, so nothing changes (or starts downloading) by a stray press.
 * Picking the current value again changes nothing.
 */
@Composable
fun <T> ChoiceRow(
    title: String, explanation: String, options: List<T>, current: T, label: @Composable (T) -> String,
    modifier: Modifier = Modifier, busy: Boolean = false, default: Any? = NoDefault,
    /** A highlighted tag on an option in the list (NEW!); read when the list opens, so it stays while that list is open. */
    badge: (T) -> String? = { null }, /** A smaller second line under an option in the list. */ note: (T) -> String? = { null }, onFocusOption: (T) -> Unit = {},
    /** Shown beside the open list for the highlighted option (theme pictures). */ preview: (@Composable (T) -> Unit)? = null, onPick: (T) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    var highlighted by remember(open) { mutableStateOf(current) }
    SettingRow(title, explanation, label(current) + "  ▾", modifier, busy) { open = true }
    val badges = remember(open) { if (open) options.associateWith(badge) else emptyMap() }
    if (open) MenuFrame(title, onDismiss = { open = false }, side = preview?.let { p -> { p(highlighted) } }) { first ->
        options.forEach { o ->
            MenuItem((if (o == current) "✓  " else "     ") + label(o) + defaultTag(o, default), if (o == current) Modifier.focusRequester(first) else Modifier,
                note = note(o)?.let { "     $it" }, badge = badges[o], onFocused = { highlighted = o; onFocusOption(o) }) {
                open = false
                if (o != current) onPick(o)
            }
        }
    }
}

/** First / Second / Third priority drop-downs over [all]; a level shows once the level above it is set. */
@Composable
fun <K> PriorityRows(
    @StringRes firstExplanation: Int, order: List<K>, all: List<K>, levels: Int, label: @Composable (K) -> String,
    firstModifier: Modifier = Modifier, busy: (K?) -> Boolean = { false }, defaults: List<K> = emptyList(), onChange: (List<K>) -> Unit,
) {
    val names = listOf(R.string.set_a_priority_first, R.string.set_a_priority_second, R.string.set_a_priority_third, R.string.set_a_priority_fourth)
    for (level in 0 until minOf(levels, order.size + 1, all.size)) {
        val current = order.getOrNull(level)
        ChoiceRow(
            stringResource(names[level]), if (level == 0) stringResource(firstExplanation) else stringResource(R.string.set_a_priority_used_when),
            priorityChoices(order, level, all), current, { if (it == null) stringResource(R.string.set_a_none) else label(it) },
            if (level == 0) firstModifier else Modifier, busy(current), default = defaults.getOrNull(level),
        ) { onChange(withPriority(order, level, it)) }
    }
}
