package com.matflixtv.app.recording

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import com.matflixtv.app.IptvApp
import com.matflixtv.app.R
import com.matflixtv.app.data.catalogue.cleaned
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.ui.ContextMenu
import com.matflixtv.app.ui.MenuFrame
import com.matflixtv.app.ui.MenuItem
import com.matflixtv.app.ui.TextPrompt

/** Series and keywords that record by themselves (#219): add a keyword, change where a rule looks, delete it. */
@Composable
fun RecordRulesMenu(onDismiss: () -> Unit) {
    val c = (LocalContext.current.applicationContext as IptvApp).container
    val scope = c.background // saving goes on when the menu is closed
    val rules by remember { c.recordRules.observe() }.collectAsState(null)
    var adding by remember { mutableStateOf(false) }
    var open by remember { mutableStateOf<RecordRuleEntity?>(null) }
    var picking by remember { mutableStateOf(false) }
    val rule = open
    when {
        adding -> TextPrompt(stringResource(R.string.vod_rule_add), "", stringResource(R.string.vod_rule_hint), onSave = { t ->
            adding = false
            if (t.isNotBlank()) scope.launch {
                c.providerRepository.activeProviderId.first()?.let { c.recordRules.save(RecordRuleEntity(providerId = it, text = t.trim(), keyword = true, channelId = null, anyChannel = true)) }
            }
        }) { adding = false }
        rule != null && picking -> CategoryPicker(rule) { ids ->
            picking = false
            val new = rule.copy(categoryIds = ids.joinToString(","))
            if (new != rule) { open = new; scope.launch { c.recordRules.save(new) } }
        }
        rule != null -> ContextMenu(rule.text, buildList {
            if (rule.channelId != null) add(stringResource(if (rule.anyChannel) R.string.vod_rule_any_channel else R.string.vod_rule_this_channel) to {
                val new = rule.copy(anyChannel = !rule.anyChannel); open = new; scope.launch { c.recordRules.save(new) } })
            if (rule.anyChannel) add((if (rule.categories.isEmpty()) stringResource(R.string.vod_rule_all_categories) else stringResource(R.string.vod_rule_categories, rule.categories.size)) to { picking = true })
            add(stringResource(R.string.vod_rule_delete) to { open = null; scope.launch { c.recordRules.delete(rule.id) } })
        }) { open = null }
        else -> {
            val list = rules ?: return
            ContextMenu(stringResource(R.string.vod_rule_title), listOf(stringResource(R.string.vod_rule_add) to { adding = true }) +
                list.map { r -> (if (r.keyword) "“${r.text}”" else r.text) to { open = r } }, onDismiss)
        }
    }
}

/** All, or any number of the playlist's shown categories; Back keeps the choice. */
@Composable
private fun CategoryPicker(rule: RecordRuleEntity, onDone: (Set<Long>) -> Unit) {
    val c = (LocalContext.current.applicationContext as IptvApp).container
    val all by produceState<List<CategoryEntity>?>(null, rule.providerId) { value = c.db.categoryDao().observeVisible(rule.providerId, Kind.LIVE).first() }
    var picked by remember { mutableStateOf(rule.categories) }
    val list = all ?: return
    MenuFrame(stringResource(R.string.vod_rule_pick), onDismiss = { onDone(picked) }) { first ->
        fun mark(on: Boolean) = if (on) "✓  " else "     "
        MenuItem(mark(picked.isEmpty()) + stringResource(R.string.vod_rule_all_categories), Modifier.focusRequester(first)) { picked = emptySet() }
        // Lazy inside the menu's own scroll: a playlist can have a thousand categories.
        LazyColumn(Modifier.heightIn(max = 320.dp)) {
            itemsIndexed(list, key = { _, x -> x.id }) { _, x ->
                MenuItem(mark(x.id in picked) + x.cleaned(emptyList()).name, Modifier) { picked = if (x.id in picked) picked - x.id else picked + x.id }
            }
        }
    }
}
