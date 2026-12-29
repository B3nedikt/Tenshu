package org.tenshu.mail.mime

/**
 * What the program that exported a message said about it, as an import acts on it
 * (`docs/proposals/mail-private-email-service.md` §3.9 *Importing mail*): Gmail's labels from a
 * Takeout export, Thunderbird's flags from its mbox files.
 *
 * ⚠ Gmail's system labels are matched in every language Takeout writes them in
 * ([GmailSystemLabels]): an English-only match would read a German export's `Posteingang` as a
 * label of the user's.
 */
data class MailExportMarks(
    /** In Gmail's Trash or Spam. */
    val discarded: Boolean,
    /** In Gmail's Spam. */
    val spam: Boolean = false,
    /** In Gmail's Trash. */
    val trash: Boolean = false,
    /** In Gmail's Sent: written by the user. */
    val sent: Boolean,
    /** In Gmail's Inbox. */
    val inbox: Boolean,
    /** Starred in Gmail, or flagged in Thunderbird. */
    val starred: Boolean,
    /** Deleted in Thunderbird, which keeps a deleted message in the file until it compacts it. */
    val deleted: Boolean,
    /**
     * Not yet read: Gmail's `Unread` label, or Thunderbird's index without its read flag. A message
     * the exporter said nothing about is read.
     * ⚠ Thunderbird's `X-Mozilla-Status` is never read for this: in an IMAP account's offline
     * store it may keep the flags from when the message was downloaded, unread, so years of read
     * mail would import unread. Only its index (`ThunderbirdIndex`) says.
     */
    val unread: Boolean = false,
    /** In Gmail's Drafts: written by the user and not sent when the export was made. */
    val draft: Boolean = false,
) {
    companion object {
        /** Thunderbird's `X-Mozilla-Status` flag for a flagged (starred) message. */
        const val MOZILLA_MARKED = 0x0004

        /** Thunderbird's `X-Mozilla-Status` flag for a deleted message not yet compacted away. */
        const val MOZILLA_EXPUNGED = 0x0008

        /**
         * [thunderbirdFlags] are the message's flags in Thunderbird's index (`ThunderbirdIndex`),
         * `null` when there is none. ⚠ Where given they replace its `X-Mozilla-Status`: the index
         * is what Thunderbird showed, the field what it wrote into the file once. ⚠⚠ Except a
         * deletion: Thunderbird marks the message in the file at once and commits its index later,
         * and a deleted copy never comes back (undoing writes a new one), so either says deleted.
         */
        fun of(message: MailMimeMessage, thunderbirdFlags: Int? = null): MailExportMarks {
            val labels = message.gmailLabels.mapTo(HashSet()) { it.uppercase() }
            fun any(names: Set<String>) = labels.any { it in names }
            val status = thunderbirdFlags ?: message.mozillaStatus ?: 0
            val fileStatus = message.mozillaStatus ?: 0
            val indexDeleted = thunderbirdFlags != null && thunderbirdFlags and (MOZILLA_EXPUNGED or ThunderbirdIndex.IMAP_DELETED) != 0
            return MailExportMarks(
                discarded = any(GmailSystemLabels.TRASH) || any(GmailSystemLabels.SPAM),
                spam = any(GmailSystemLabels.SPAM),
                trash = any(GmailSystemLabels.TRASH),
                sent = any(GmailSystemLabels.SENT),
                inbox = any(GmailSystemLabels.INBOX),
                starred = any(GmailSystemLabels.STARRED) || status and MOZILLA_MARKED != 0,
                deleted = fileStatus and MOZILLA_EXPUNGED != 0 || indexDeleted,
                unread = any(GmailSystemLabels.UNREAD) || (thunderbirdFlags != null && thunderbirdFlags and ThunderbirdIndex.READ == 0),
                draft = any(GmailSystemLabels.DRAFTS),
            )
        }
    }
}
