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
    /** In Gmail's Sent: written by the user. */
    val sent: Boolean,
    /** In Gmail's Inbox. */
    val inbox: Boolean,
    /** Starred in Gmail, or flagged in Thunderbird. */
    val starred: Boolean,
    /** Deleted in Thunderbird, which keeps a deleted message in the file until it compacts it. */
    val deleted: Boolean,
    /**
     * Not yet read: Gmail's `Unread` label. A message the exporter said nothing about is read.
     * ⚠ Thunderbird's read flag is not read: in an IMAP account's offline store its
     * `X-Mozilla-Status` may keep the flags from when the message was downloaded, unread, so
     * years of read mail would import unread. It waits for a real Thunderbird export.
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

        fun of(message: MailMimeMessage): MailExportMarks {
            val labels = message.gmailLabels.mapTo(HashSet()) { it.uppercase() }
            fun any(names: Set<String>) = labels.any { it in names }
            val status = message.mozillaStatus ?: 0
            return MailExportMarks(
                discarded = any(GmailSystemLabels.TRASH) || any(GmailSystemLabels.SPAM),
                sent = any(GmailSystemLabels.SENT),
                inbox = any(GmailSystemLabels.INBOX),
                starred = any(GmailSystemLabels.STARRED) || status and MOZILLA_MARKED != 0,
                deleted = status and MOZILLA_EXPUNGED != 0,
                unread = any(GmailSystemLabels.UNREAD),
                draft = any(GmailSystemLabels.DRAFTS),
            )
        }
    }
}
