package app.tenshu.mail.model

import org.tenshu.mail.MailFolder

/**
 * How a folder listing turns messages into conversation rows
 * (`docs/proposals/mail-private-email-service.md` §3.6, the click-throughs, and §3.9).
 *
 * A thread has no folder of its own: every message keeps its own. So a row is built per folder:
 *
 *  - a thread appears in a folder when **at least one** of its messages is in that folder;
 *  - in **Drafts** every draft is a row of its own: a draft is opened to be written, and two
 *    drafts in one thread grouped into a row would leave one of them unreachable;
 *  - in **Sent and Trash** the row stands for the messages in that folder only;
 *  - in **every other folder** (Inbox, Archive, a folder this version does not know) it stands for
 *    the whole conversation except what is in Drafts or Trash. That is what puts the user's own
 *    sent message into the Inbox conversation its reply arrived in.
 *
 * ⚠ Pure and total: no clock, no I/O. `MailThreadsTest` pins each rule.
 */
object MailThreads {

    /** Folders whose rows stand only for the messages actually in them. */
    private val OWN_MESSAGES_ONLY = setOf(MailFolder.SENT, MailFolder.DRAFTS, MailFolder.TRASH)

    /** Never counted into another folder's conversation. */
    private val NEVER_BORROWED = setOf(MailFolder.DRAFTS, MailFolder.TRASH)

    /** The messages a row for [threadId] in [folder] stands for, oldest first. */
    fun counted(all: List<MailMessageSummary>, threadId: String, folder: String): List<MailMessageSummary> {
        val thread = all.filter { it.threadId == threadId }
        val inFolder = thread.filter { it.folder == folder }
        if (inFolder.isEmpty()) return emptyList()
        val counted = if (folder in OWN_MESSAGES_ONLY) inFolder else thread.filter { it.folder == folder || it.folder !in NEVER_BORROWED }
        return counted.sortedWith(compareBy<MailMessageSummary> { it.atEpochMs }.thenBy { it.messageId })
    }

    /** The rows of [folder], newest conversation first. */
    fun conversations(all: List<MailMessageSummary>, folder: String): List<MailConversation> =
        if (folder == MailFolder.DRAFTS) {
            all.filter { it.folder == folder }.map { draft ->
                MailConversation(
                    key = draft.messageId,
                    threadId = draft.threadId,
                    latest = draft,
                    participants = draft.recipients.distinctBy { it.fingerprint.ifEmpty { it.address } },
                    count = 1,
                    unread = !draft.read,
                    hasAttachments = draft.attachmentCount > 0,
                )
            }.sortedWith(compareByDescending<MailConversation> { it.latest.atEpochMs }.thenBy { it.key })
        } else {
            threadRows(all, folder)
        }

    private fun threadRows(all: List<MailMessageSummary>, folder: String): List<MailConversation> =
        all.asSequence()
            .filter { it.folder == folder }
            .map { it.threadId }
            .distinct()
            .mapNotNull { threadId ->
                val counted = counted(all, threadId, folder)
                val latest = counted.lastOrNull() ?: return@mapNotNull null
                MailConversation(
                    key = threadId,
                    threadId = threadId,
                    latest = latest,
                    participants = counted.asReversed()
                        .flatMap { listOfNotNull(it.sender) + if (it.own) it.recipients else emptyList() }
                        .distinctBy { it.fingerprint.ifEmpty { it.address } },
                    count = counted.size,
                    // ⚠ Unread is about what is *in this folder*: a row must not look unread
                    // because of a message the user can only reach from another folder.
                    unread = counted.any { !it.read && it.folder == folder },
                    hasAttachments = counted.any { it.attachmentCount > 0 },
                )
            }
            // The id breaks ties, so two conversations with the same newest time keep one order.
            .sortedWith(compareByDescending<MailConversation> { it.latest.atEpochMs }.thenBy { it.threadId })
            .toList()

    /**
     * The sidebar: the known folders, always, then any folder a message is in that this version
     * does not know (a newer client's), by name. ⚠ Those are listed, never hidden: a message in a
     * folder nothing shows is a message the user cannot find.
     */
    fun folders(all: List<MailMessageSummary>): List<MailboxFolder> =
        (SIDEBAR + all.map { it.folder }.filter { it !in SIDEBAR }.distinct().sorted())
            .map { folder -> MailboxFolder(folder, all.count { it.folder == folder && !it.read }) }

    /** The order the sidebar lists the known folders in. */
    val SIDEBAR: List<String> = listOf(MailFolder.INBOX, MailFolder.DRAFTS, MailFolder.SENT, MailFolder.ARCHIVE, MailFolder.TRASH)
}
