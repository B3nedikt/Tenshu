package org.tenshu.mail.mime

import org.tenshu.mail.MailLabel

/**
 * The labels the user made in Gmail, out of everything Takeout writes in `X-Gmail-Labels`
 * (`docs/proposals/mail-private-email-service.md` §3.9 *Importing mail*).
 *
 * Takeout writes, beside the user's own labels:
 *  - the system labels, in the account's language ([GmailSystemLabels], matched in every one);
 *  - pseudo-labels for state Gmail keeps elsewhere: `Opened`, `Unread`, `Archived`, `Important`,
 *    `Chat`, and its inbox categories (`Category Updates`, [CATEGORIES]);
 *  - IMAP keywords set by other mail clients (`IMAP_…`), and the folders such a client made
 *    under `[Imap]`.
 *
 * ⚠ A label of the user's that has one of those names (`Opened`, `Category Updates`) is left out
 * with them. One that only starts like them (`Category Theory`, `$$ Bills`) is kept.
 *
 * ⚠⚠ The pseudo-labels are matched in **English only**: no source names their translations. So a
 * caller asks for an export's labels only once it knows Gmail wrote that export in English
 * ([isEnglishExport]); in another language every pseudo-label would become a label on most of
 * the user's mail.
 */
object GmailUserLabels {

    /** English pseudo-labels, upper-cased. */
    private val PSEUDO: Set<String> = setOf("OPENED", "ARCHIVED", "IMPORTANT", "DRAFT", "DRAFTS", "CHAT", "CHATS")

    /** Gmail's inbox categories, as Takeout names them after `Category `, upper-cased. */
    private val CATEGORIES: Set<String> = setOf(
        "PERSONAL", "PRIMARY", "SOCIAL", "PROMOTIONS", "UPDATES", "FORUMS", "PURCHASES", "BILLS", "TRAVEL",
    )

    /**
     * Whether [labels] show that Gmail wrote its export in English: `Opened` or `Unread`, which
     * Takeout puts on nearly every message. ⚠ Not `Inbox`: other languages' Gmail call it that too.
     */
    fun isEnglishExport(labels: List<String>): Boolean =
        labels.any { it.uppercase() == "OPENED" || it.uppercase() in GmailSystemLabels.UNREAD }

    /**
     * The user's own labels among [labels], each as its path: `Work/Clients` is `["Work",
     * "Clients"]`. A path deeper than [MailLabel.MAX_DEPTH] keeps the rest in its last name
     * (`["A", "B", "C/D"]`), empty segments are dropped, and a path with a name [MailLabel] would
     * refuse is left out. Each path once, compared without case, as Gmail compares label names.
     */
    fun of(labels: List<String>): List<List<String>> {
        val seen = HashSet<String>()
        return labels.mapNotNull { label ->
            if (!isUsers(label)) return@mapNotNull null
            val segments = label.split('/').map { it.trim() }.filter { it.isNotEmpty() }
            val path = if (segments.size <= MailLabel.MAX_DEPTH) segments
            else segments.take(MailLabel.MAX_DEPTH - 1) + segments.drop(MailLabel.MAX_DEPTH - 1).joinToString("/")
            path.takeIf { it.isNotEmpty() && it.all(MailLabel::isValidName) && seen.add(keyOf(it)) }
        }
    }

    /** How a path is compared: without case, as Gmail compares label names. */
    fun keyOf(path: List<String>): String = path.joinToString("/") { it.lowercase() }

    private fun isUsers(label: String): Boolean {
        val upper = label.trim().uppercase()
        return upper.isNotEmpty() &&
            upper !in PSEUDO &&
            !(upper.startsWith("CATEGORY ") && upper.removePrefix("CATEGORY ").trim() in CATEGORIES) &&
            !upper.startsWith("IMAP_") &&
            upper != "[IMAP]" && !upper.startsWith("[IMAP]/") &&
            upper !in GmailSystemLabels.INBOX &&
            upper !in GmailSystemLabels.SENT &&
            upper !in GmailSystemLabels.TRASH &&
            upper !in GmailSystemLabels.SPAM &&
            upper !in GmailSystemLabels.DRAFTS &&
            upper !in GmailSystemLabels.STARRED &&
            upper !in GmailSystemLabels.UNREAD
    }
}
