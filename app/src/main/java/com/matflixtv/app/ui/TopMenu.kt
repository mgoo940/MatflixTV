package com.matflixtv.app.ui

/** The glass themes' top menu: its default order, and the user's order, hidden tabs and names applied to it. */
val DEFAULT_TOP_ORDER: List<Tab> = listOf(Tab.HOME, Tab.LIVE, Tab.MOVIES, Tab.SERIES, Tab.RECORDINGS, Tab.SPORTS, Tab.SEARCH, Tab.SETTINGS)

/** Never hidden, so the menu can't lock anyone out (Live can be: Home and full screen still reach the guide). */
val UNHIDEABLE_TABS: Set<Tab> = setOf(Tab.HOME, Tab.SETTINGS)

/** Every tab in the user's order: unknown keys are dropped, a tab missing from [saved] goes right after its default predecessor. */
fun topMenuOrder(saved: List<String>): List<Tab> {
    val out = saved.mapNotNull { key -> Tab.entries.find { it.name == key } }.distinct().toMutableList()
    DEFAULT_TOP_ORDER.forEachIndexed { i, t ->
        if (t !in out) out.add(if (i == 0) 0 else out.indexOf(DEFAULT_TOP_ORDER[i - 1]) + 1, t)
    }
    return out
}

/** What the bar shows: the user's order, minus hidden tabs, limited to the tabs the features allow ([available] = [visibleTabs]). */
fun topMenuTabs(saved: List<String>, hidden: Set<String>, available: List<Tab>): List<Tab> =
    topMenuOrder(saved).filter { it in available && (it in UNHIDEABLE_TABS || it.name !in hidden) }

/** The full order as keys after moving [tab] one place ([dir] -1 or +1); unchanged at the ends. */
fun moveTab(saved: List<String>, tab: Tab, to: Int): List<String> {
    val order = topMenuOrder(saved).toMutableList()
    val i = order.indexOf(tab)
    if (to in order.indices) { order[i] = order[to]; order[to] = tab } // swaps with the tab that was there
    return order.map { it.name }
}

/** A typed tab name, trimmed, on one line and at most 24 characters; null (blank) means the usual translated name. */
fun cleanTabName(typed: String): String? =
    typed.replace(Regex("\\s+"), " ").trim().take(24).trim().ifEmpty { null }
