package app.tenshu.mail.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The searches the user ran on this device, newest first, offered while the search field is empty
 * (`mail-private-email-service.md` §3.9, *Search*).
 *
 * ⚠ Device-local by design: the list is kept in the app's own storage on this device, never in the
 * realm, so it is not synced and no other device sees it. [clear] removes all of it.
 */
interface MailRecentSearches {
    /** Newest first, at most [MAX] entries. */
    val recent: StateFlow<List<String>>

    /** Puts [query], trimmed, first; an earlier copy of it (ignoring case) is dropped. Blank is ignored. */
    fun add(query: String)

    /** Removes [query] from the list. */
    fun remove(query: String)

    /** Removes every entry. */
    fun clear()

    companion object {
        /** How many searches are kept. */
        const val MAX = 8

        /** Between entries in [encode]'s text; a query never holds it ([added] takes it out). */
        private const val SEPARATOR = '\u001F'

        /** The list as one line of text, for a platform's key-value store. */
        fun encode(recent: List<String>): String = recent.joinToString(SEPARATOR.toString())

        /** [encode]'s text as a list again; blank entries are dropped. */
        fun decode(text: String?): List<String> = text.orEmpty().split(SEPARATOR).filter { it.isNotBlank() }.take(MAX)

        /** [recent] after [query] is added to it. */
        fun added(recent: List<String>, query: String): List<String> {
            val trimmed = query.replace(SEPARATOR, ' ').trim()
            if (trimmed.isEmpty()) return recent
            return (listOf(trimmed) + recent.filterNot { it.equals(trimmed, ignoreCase = true) }).take(MAX)
        }
    }
}

/**
 * [MailRecentSearches] kept in memory and, when the platform passes a store, there too: [load] reads it once at
 * construction, [save] is called with the whole list after every change.
 */
open class StoredMailRecentSearches(
    private val load: () -> List<String> = { emptyList() },
    private val save: (List<String>) -> Unit = {},
) : MailRecentSearches {
    private val state = MutableStateFlow(runCatching(load).getOrDefault(emptyList()).take(MailRecentSearches.MAX))
    override val recent: StateFlow<List<String>> = state.asStateFlow()

    override fun add(query: String) = change { MailRecentSearches.added(it, query) }

    override fun remove(query: String) = change { list -> list.filterNot { it == query } }

    override fun clear() = change { emptyList() }

    private fun change(transform: (List<String>) -> List<String>) {
        val before = state.value
        val after = transform(before)
        if (after == before) return
        state.value = after
        // A list that could not be written stays in memory for this run.
        runCatching { save(after) }
    }
}

/** Recent searches for this run only: tests, previews and platforms without a store. */
class InMemoryMailRecentSearches : StoredMailRecentSearches()
