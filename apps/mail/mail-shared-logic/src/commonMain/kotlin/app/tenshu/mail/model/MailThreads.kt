package app.tenshu.mail.model

import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel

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
 * A **label view** (a label, or Starred) is not a folder: a thread has a row there when one of its
 * messages carries the label outside Trash, and the row stands for those messages only
 * ([countedInLabel]).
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
            all.filter { it.folder == folder }.map(::draftRow).sortedWith(compareByDescending<MailConversation> { it.latest.atEpochMs }.thenBy { it.key })
        } else {
            threadRows(all, folder)
        }

    private fun threadRows(all: List<MailMessageSummary>, folder: String): List<MailConversation> =
        rows(all, all.filter { it.folder == folder }.map { it.threadId }.distinct()) { threadId ->
            counted(all, threadId, folder) to { message: MailMessageSummary -> message.folder == folder }
        }

    /**
     * The messages a row for [threadId] in the view of [labelId] stands for, oldest first: those
     * of the thread that carry the label, except what is in Trash. A label is orthogonal to the
     * folder, so a label view gathers its messages from every folder but the one being emptied.
     */
    fun countedInLabel(all: List<MailMessageSummary>, threadId: String, labelId: String): List<MailMessageSummary> =
        all.filter { it.threadId == threadId && labelId in it.labels && it.folder != MailFolder.TRASH }
            .sortedWith(compareBy<MailMessageSummary> { it.atEpochMs }.thenBy { it.messageId })

    /** The rows of the view of [labelId] (a label, or `MailLabel.STARRED`), newest conversation first. */
    fun labelConversations(all: List<MailMessageSummary>, labelId: String): List<MailConversation> =
        rows(all, all.filter { labelId in it.labels && it.folder != MailFolder.TRASH }.map { it.threadId }.distinct()) { threadId ->
            countedInLabel(all, threadId, labelId) to { _: MailMessageSummary -> true }
        }

    /**
     * One row per thread of [threadIds]. [select] gives the messages a row stands for, and which of
     * them count towards its being unread.
     */
    private fun rows(
        all: List<MailMessageSummary>,
        threadIds: List<String>,
        select: (String) -> Pair<List<MailMessageSummary>, (MailMessageSummary) -> Boolean>,
    ): List<MailConversation> =
        threadIds.asSequence()
            .mapNotNull { threadId ->
                val (counted, here) = select(threadId)
                row(threadId, counted, here)
            }
            // The id breaks ties, so two conversations with the same newest time keep one order.
            .sortedWith(compareByDescending<MailConversation> { it.latest.atEpochMs }.thenBy { it.threadId })
            .toList()

    /**
     * [row] without the user among its people: a party at one of [own] (the user's own internet
     * addresses, lower-cased) is the user, never one of "the people" a row names.
     *
     * ⚠ A conversation the user is alone in (a note to self) is left with no people; the screen
     * names it "You" then. The list, the search results and the open conversation's header all
     * read their people through here.
     */
    fun withoutUser(row: MailConversation, own: Set<String>): MailConversation =
        if (own.isEmpty()) row else row.copy(participants = withoutUser(row.participants, own))

    /** [people] without a party at one of [own], in the same order. */
    fun withoutUser(people: List<MailPerson>, own: Set<String>): List<MailPerson> =
        if (own.isEmpty()) people else people.filter { it.address.lowercase() !in own }

    /**
     * Everyone in [counted] (oldest first), newest first, without repeats. The user's own message
     * adds whom it was written to, never its sender: the user.
     */
    fun people(counted: List<MailMessageSummary>): List<MailPerson> =
        counted.asReversed()
            .flatMap { if (it.own) it.recipients else listOfNotNull(it.sender) }
            .distinctBy { it.fingerprint.ifEmpty { it.address } }

    /**
     * The row [folder] lists for [threadId], or `null` if none of its messages is there. [all] may
     * be every message or only the thread's. ⚠ Not for Drafts, where a row is one draft.
     */
    fun threadRow(all: List<MailMessageSummary>, threadId: String, folder: String): MailConversation? =
        row(threadId, counted(all, threadId, folder)) { it.folder == folder }

    /**
     * The row for [threadId] standing for [counted] (oldest first), or `null` when it is empty.
     * [here] tells which of them count towards its being unread.
     */
    private fun row(
        threadId: String,
        counted: List<MailMessageSummary>,
        here: (MailMessageSummary) -> Boolean,
    ): MailConversation? {
        val latest = counted.lastOrNull() ?: return null
        return MailConversation(
            key = threadId,
            threadId = threadId,
            latest = latest,
            participants = people(counted),
            count = counted.size,
            // ⚠ Unread is about what is *in this folder*: a row must not look unread
            // because of a message the user can only reach from another folder.
            unread = counted.any { !it.read && here(it) },
            hasAttachments = counted.any { it.attachmentCount > 0 },
            labels = counted.flatMapTo(LinkedHashSet()) { it.labels },
            folders = counted.map { it.folder }.distinct(),
        )
    }

    /** The row Drafts lists for [draft]: every draft is a row of its own. */
    fun draftRow(draft: MailMessageSummary): MailConversation = MailConversation(
        key = draft.messageId,
        threadId = draft.threadId,
        latest = draft,
        participants = draft.recipients.distinctBy { it.fingerprint.ifEmpty { it.address } },
        count = 1,
        unread = !draft.read,
        hasAttachments = draft.attachmentCount > 0,
        labels = draft.labels,
        folders = listOf(draft.folder),
    )

    /**
     * The sidebar: the known folders, always, then any folder a message is in that this version
     * does not know (a newer client's), by name. ⚠ Those are listed, never hidden: a message in a
     * folder nothing shows is a message the user cannot find.
     */
    fun folders(all: List<MailMessageSummary>, userFolders: List<MailLabelInfo> = emptyList()): List<MailboxFolder> {
        val user = tree(userFolders.filter { it.kind == MailLabel.Kind.FOLDER })
        val userIds = user.map { it.labelId }.toSet()
        val system = SIDEBAR + all.map { it.folder }.filter { it !in SIDEBAR && it !in userIds }.distinct().sorted()
        fun unread(folder: String) = all.count { it.folder == folder && !it.read }
        return system.map { MailboxFolder(it, unread(it)) } +
            user.map { MailboxFolder(it.labelId, unread(it.labelId), name = it.name, depth = it.depth) }
    }

    /**
     * [labels] as a tree, depth first, siblings by order then id, each with its [MailLabelInfo.depth].
     * ⚠ A label whose parent is not among [labels] (deleted, or not synced yet) is listed at the
     * top level, and a loop of parents is broken there too: nothing is hidden.
     */
    fun tree(labels: List<MailLabelInfo>): List<MailLabelInfo> {
        val ids = labels.map { it.labelId }.toSet()
        val byParent = labels.groupBy { it.parentId.takeIf { parent -> parent in ids && parent != it.labelId }.orEmpty() }
        val order = compareBy<MailLabelInfo> { it.order }.thenBy { it.labelId }
        val out = ArrayList<MailLabelInfo>()
        val placed = HashSet<String>()
        fun walk(parent: String, depth: Int) {
            for (label in byParent[parent].orEmpty().sortedWith(order)) {
                if (!placed.add(label.labelId)) continue
                out += label.copy(depth = depth)
                walk(label.labelId, depth + 1)
            }
        }
        walk("", 0)
        // Whatever a loop of parents kept from the top level.
        labels.sortedWith(order).forEach { label ->
            if (!placed.add(label.labelId)) return@forEach
            out += label.copy(depth = 0)
            walk(label.labelId, 1)
        }
        return out
    }

    /** The order the sidebar lists the known folders in. */
    val SIDEBAR: List<String> = listOf(MailFolder.INBOX, MailFolder.DRAFTS, MailFolder.SENT, MailFolder.ARCHIVE, MailFolder.TRASH)
}
