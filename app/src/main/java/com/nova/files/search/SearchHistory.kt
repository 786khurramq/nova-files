package com.nova.files.search

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray

/** Recent searches, kept on this device only (its own small preferences file). History can be turned off. */
class SearchHistory(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("nova_search", Context.MODE_PRIVATE)

    private val _items = MutableStateFlow(load())
    val items: StateFlow<List<String>> = _items
    private val _enabled = MutableStateFlow(prefs.getBoolean(KEY_ENABLED, true))
    val enabled: StateFlow<Boolean> = _enabled

    private fun load(): List<String> = runCatching {
        val a = JSONArray(prefs.getString(KEY_ITEMS, "[]")); (0 until a.length()).map { a.getString(it) }
    }.getOrDefault(emptyList())

    private fun save(list: List<String>) { prefs.edit().putString(KEY_ITEMS, JSONArray(list).toString()).apply(); _items.value = list }

    fun add(q: String) {
        val t = q.trim()
        if (!_enabled.value || t.isEmpty()) return
        save(Companion.add(_items.value, t))
    }

    fun remove(q: String) = save(_items.value - q)
    fun clear() = save(emptyList())

    fun setEnabled(on: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, on).apply(); _enabled.value = on
        if (!on) clear()
    }

    companion object {
        private const val KEY_ITEMS = "history"; private const val KEY_ENABLED = "history_enabled"
        const val MAX = 20
        /** Most recent first, case-insensitive de-duplication, capped at [MAX]. */
        fun add(list: List<String>, q: String): List<String> = (listOf(q) + list.filterNot { it.equals(q, ignoreCase = true) }).take(MAX)
    }
}
