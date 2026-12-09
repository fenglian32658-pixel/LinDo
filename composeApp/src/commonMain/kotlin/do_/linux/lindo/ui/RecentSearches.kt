package do_.linux.lindo.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal object RecentSearches {
    private var history by mutableStateOf(emptyMap<String, List<String>>())
    var onPersist: ((String) -> Unit)? = null

    fun restore(encoded: String?) {
        history = encoded?.let { runCatching { Json.decodeFromString<Map<String, List<String>>>(it) }.getOrNull() }.orEmpty()
    }

    fun entries(owner: String): List<String> = history[owner].orEmpty()

    fun record(owner: String, raw: String) {
        val term = raw.trim()
        if (term.isEmpty()) return
        val previous = entries(owner)
        if (previous.firstOrNull() == term) return
        replace(owner, (listOf(term) + previous.filterNot { it.equals(term, ignoreCase = true) }).take(20))
    }

    fun remove(owner: String, term: String) = replace(owner, entries(owner) - term)
    fun clear(owner: String) = replace(owner, emptyList())

    private fun replace(owner: String, next: List<String>) {
        history = if (next.isEmpty()) history - owner else history + (owner to next)
        onPersist?.invoke(Json.encodeToString(history))
    }
}
