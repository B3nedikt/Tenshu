package app.tenshu.mail.model

import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel

/** One message as search reads it: what a listing shows, plus the plain-text body on its row. */
data class MailSearchEntry(
    val summary: MailMessageSummary,
    /** The plain-text body the row carries, `""` when it carries none. */
    val body: String,
)

/** One search result: a conversation row as [folder] lists it. Opening it opens it in [folder]. */
data class MailSearchResult(val folder: String, val conversation: MailConversation)

/** A chip under the search field: a message matches only if it also has this property. */
enum class MailSearchFilter {
    /** Not read yet. */
    UNREAD,

    /** Carries the Starred label. */
    STARRED,

    /** Has at least one attachment. */
    ATTACHMENT,
}

/**
 * Device-local mail search (`docs/proposals/mail-private-email-service.md` §3.9, *Search*).
 *
 * ## What matches
 *
 * The query is split on whitespace into terms, and a message matches when **every** term occurs
 * somewhere in it: the name and address of the sender and of every To and Cc recipient (not Bcc),
 * the subject, the preview and the plain-text body. A term may occur in a different field from the next one, as in Proton.
 * Matching is a substring test after [fold]: case and the common Latin diacritics are ignored.
 *
 * Each [MailSearchFilter] chosen narrows the matches further: a message must have every one of
 * them. ⚠ The filters refine a query and never stand alone: no terms still matches nothing.
 *
 * ⚠ The preview is searched as well as the body, so a message whose row carries no body still
 * matches on its first 200 characters.
 *
 * ## Which rows are results
 *
 * A result is a conversation row exactly as a folder lists it ([MailThreads]), so opening it shows
 * what that folder shows:
 *
 *  - a matching draft in Drafts is a result of its own, as it is a row of its own there;
 *  - every other thread with a match is **one** result, in the folder of its newest match outside
 *    Trash ([folderFor]). The row of that folder counts that message, so it is on screen when the
 *    result is opened.
 *
 * Results are newest first, by the row's newest message, as a folder listing sorts.
 *
 * ⚠ Pure and total: no clock, no I/O. `MailSearchTest` pins each rule.
 */
object MailSearch {

    /** More terms than this are dropped: a pasted paragraph is not a query. */
    const val MAX_TERMS = 8

    /** The terms of [query], folded. Empty for a blank query. */
    fun terms(query: String): List<String> =
        query.split(WHITESPACE).map(::fold).filter { it.isNotEmpty() }.distinct().take(MAX_TERMS)

    /** Whether [entry] contains every one of [terms]. ⚠ No terms matches nothing. */
    fun matches(entry: MailSearchEntry, terms: List<String>): Boolean {
        if (terms.isEmpty()) return false
        val haystack = haystackOf(entry)
        return terms.all { haystack.contains(it) }
    }

    /** The results for [query] over [entries]. ⚠ Empty for a blank query, never "everything". */
    fun results(
        entries: List<MailSearchEntry>,
        query: String,
        filters: Set<MailSearchFilter> = emptySet(),
    ): List<MailSearchResult> {
        val terms = terms(query)
        if (terms.isEmpty()) return emptyList()
        val hits = entries.filter { matches(it, terms) && passes(it.summary, filters) }.map { it.summary }
        if (hits.isEmpty()) return emptyList()
        // Each row is built from its own thread's messages only: the cost is the hits' threads,
        // not every folder that holds a hit.
        val threads = entries.groupBy({ it.summary.threadId }, { it.summary })

        val draftRows = hits.filter { it.folder == MailFolder.DRAFTS }.map { MailSearchResult(MailFolder.DRAFTS, MailThreads.draftRow(it)) }
        val threadRows = hits.filter { it.folder != MailFolder.DRAFTS }
            .groupBy { it.threadId }
            .mapNotNull { (threadId, matched) ->
                val thread = threads[threadId].orEmpty()
                val folder = folderFor(thread, matched)
                MailThreads.threadRow(thread, threadId, folder)?.let { MailSearchResult(folder, it) }
            }

        return (draftRows + threadRows)
            .sortedWith(compareByDescending<MailSearchResult> { it.conversation.latest.atEpochMs }.thenBy { it.folder }.thenBy { it.conversation.key })
    }

    /** Whether [message] has every one of [filters]. */
    fun passes(message: MailMessageSummary, filters: Set<MailSearchFilter>): Boolean = filters.all { filter ->
        when (filter) {
            MailSearchFilter.UNREAD -> !message.read
            MailSearchFilter.STARRED -> MailLabel.STARRED in message.labels
            MailSearchFilter.ATTACHMENT -> message.attachmentCount > 0
        }
    }

    /**
     * The folder a thread's result opens in: that of its newest match outside Spam and Trash (there only
     * if every match is). A match in Sent opens in the thread's Inbox, Archive or other folder row
     * when it has one, because that row counts the user's own messages too and shows the whole
     * conversation; the Sent row shows only what was sent.
     */
    private fun folderFor(thread: List<MailMessageSummary>, matched: List<MailMessageSummary>): String {
        val live = matched.filter { it.folder != MailFolder.TRASH && it.folder != MailFolder.SPAM }.ifEmpty { matched }
        val newest = live.maxWith(NEWEST)
        if (newest.folder != MailFolder.SENT) return newest.folder
        val borrowing = thread.filter { it.folder !in SHOWS_ONLY_ITS_OWN }
        return borrowing.maxWithOrNull(NEWEST)?.folder ?: newest.folder
    }

    private val NEWEST = compareBy<MailMessageSummary> { it.atEpochMs }.thenBy { it.messageId }

    /** Folders whose row does not count a message from Sent. */
    private val SHOWS_ONLY_ITS_OWN = setOf(MailFolder.SENT, MailFolder.DRAFTS, MailFolder.SPAM, MailFolder.TRASH)

    /**
     * Lower-cases and strips the diacritics of Latin-script languages, so `zoe` finds `Zoë` and
     * `strasse` finds `Straße`.
     *
     * ⚠ A table, not Unicode normalisation: `commonMain` has no `java.text.Normalizer`. A
     * precomposed character outside it is compared as written; a combining mark is always dropped.
     */
    fun fold(text: String): String = buildString(text.length) {
        for (ch in text.lowercase()) {
            // A combining mark (text written decomposed, `e` + U+0301) is dropped like a precomposed one.
            if (ch in COMBINING_MARKS) continue
            val folded = FOLDS[ch]
            if (folded == null) append(ch) else append(folded)
        }
    }

    private fun haystackOf(entry: MailSearchEntry): String {
        val message = entry.summary
        val parties = listOfNotNull(message.sender) + message.recipients
        return buildString {
            for (party in parties) {
                append(fold(party.name)).append(SEPARATOR)
                append(fold(party.address)).append(SEPARATOR)
            }
            append(fold(message.subject)).append(SEPARATOR)
            append(fold(message.preview)).append(SEPARATOR)
            append(fold(entry.body))
        }
    }

    /** Between fields, so a term never matches across the end of one field and the start of the next. */
    private const val SEPARATOR = '\u0000'

    private val WHITESPACE = Regex("\\s+")

    private val COMBINING_MARKS = '\u0300'..'\u036F'

    private val FOLDS: Map<Char, String> = buildMap {
        "àáâãäåāăą".forEach { put(it, "a") }
        "çćĉċč".forEach { put(it, "c") }
        "ďđ".forEach { put(it, "d") }
        "èéêëēĕėęě".forEach { put(it, "e") }
        "ĝğġģ".forEach { put(it, "g") }
        "ĥħ".forEach { put(it, "h") }
        "ìíîïĩīĭįı".forEach { put(it, "i") }
        "ĵ".forEach { put(it, "j") }
        "ķ".forEach { put(it, "k") }
        "ĺļľŀł".forEach { put(it, "l") }
        "ñńņňŉ".forEach { put(it, "n") }
        "òóôõöøōŏő".forEach { put(it, "o") }
        "ŕŗř".forEach { put(it, "r") }
        "śŝşšș".forEach { put(it, "s") }
        "ţťŧț".forEach { put(it, "t") }
        "ùúûüũūŭůűų".forEach { put(it, "u") }
        "ŵ".forEach { put(it, "w") }
        "ýÿŷ".forEach { put(it, "y") }
        "źżž".forEach { put(it, "z") }
        put('ß', "ss")
        put('æ', "ae")
        put('œ', "oe")
        put('þ', "th")
        put('ð', "d")
    }
}
