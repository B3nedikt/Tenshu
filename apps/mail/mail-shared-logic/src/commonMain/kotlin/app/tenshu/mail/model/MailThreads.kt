package app.tenshu.mail.model

import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailThreadRow
import org.tenshu.mail.MailThreadRules

/**
 * How a folder listing turns messages into conversation rows
 * (`docs/proposals/mail-private-email-service.md` §3.6, the click-throughs, and §3.9).
 *
 * ⚠⚠ The rules themselves are [MailThreadRules], in `:mail-service`: Control's thread index builds
 * its rows from the same copy (`mail-mailbox-thread-index.md` §5.2), so the two can never disagree
 * about which conversation a folder lists. This object turns their rows into [MailConversation]s and
 * keeps what only the screen needs: the user left out of a row's people, the sidebar and the tree.
 *
 * ⚠ Pure and total: no clock, no I/O. `MailThreadsTest` pins each rule.
 */
object MailThreads {

    /** The messages a row for [threadId] in [folder] stands for, oldest first. */
    fun counted(all: List<MailMessageSummary>, threadId: String, folder: String): List<MailMessageSummary> =
        MailThreadRules.counted(all, threadId, folder)

    /** The rows of [folder], newest conversation first. */
    fun conversations(all: List<MailMessageSummary>, folder: String): List<MailConversation> =
        MailThreadRules.folderRows<MailPerson, MailMessageSummary>(all, folder).map { it.toConversation() }

    /**
     * The messages a row for [threadId] in the view of [labelId] stands for, oldest first: those
     * of the thread that carry the label, except what is in Spam or Trash.
     */
    fun countedInLabel(all: List<MailMessageSummary>, threadId: String, labelId: String): List<MailMessageSummary> =
        MailThreadRules.countedInLabel(all, threadId, labelId)

    /** The rows of the view of [labelId] (a label, or `MailLabel.STARRED`), newest conversation first. */
    fun labelConversations(all: List<MailMessageSummary>, labelId: String): List<MailConversation> =
        MailThreadRules.labelRows<MailPerson, MailMessageSummary>(all, labelId).map { it.toConversation() }

    /**
     * A row without the user among its people: a party at one of [own] (the user's own internet
     * addresses, lower-cased) is the user, never one of "the people" a row names.
     *
     * ⚠ A conversation the user is alone in (a note to self) is left with no people; the screen
     * names it "You" then. The list, the search results and the open conversation's header all
     * read their people through here.
     */
    fun withoutUser(row: MailConversation, own: Set<String>): MailConversation =
        if (own.isEmpty()) row else row.copy(participants = withoutUser(row.participants, own))

    /**
     * [row] with its contacts named from [names] (fingerprint to the contact's name): a contact's
     * name wins over the one the message gave, as `TenshuMailRepository` names a message's parties.
     * ⚠ A listing stores only the message's names (`mail-mailbox-thread-index.md` §9.3), so a paged
     * row is named here, never in Control: renaming a contact rewrites no listing.
     */
    fun named(row: MailConversation, names: Map<String, String>): MailConversation {
        if (names.isEmpty()) return row
        fun MailPerson.named(): MailPerson = names[fingerprint]?.takeIf { fingerprint.isNotEmpty() && it.isNotBlank() }?.let { copy(name = it) } ?: this
        val latest = row.latest
        return row.copy(
            latest = latest.copy(sender = latest.sender?.named(), recipients = latest.recipients.map { it.named() }),
            participants = row.participants.map { it.named() },
        )
    }

    /** [people] without a party at one of [own], in the same order. */
    fun withoutUser(people: List<MailPerson>, own: Set<String>): List<MailPerson> =
        if (own.isEmpty()) people else people.filter { it.address.lowercase() !in own }

    /**
     * Everyone in [counted] (oldest first), newest first, without repeats. The user's own message
     * adds whom it was written to, never its sender: the user.
     */
    fun people(counted: List<MailMessageSummary>): List<MailPerson> = MailThreadRules.people(counted)

    /**
     * The row [folder] lists for [threadId], or `null` if none of its messages is there. [all] may
     * be every message or only the thread's. ⚠ Not for Drafts, where a row is one draft.
     */
    fun threadRow(all: List<MailMessageSummary>, threadId: String, folder: String): MailConversation? =
        MailThreadRules.threadRow<MailPerson, MailMessageSummary>(all, threadId, folder)?.toConversation()

    /** The row Drafts lists for [draft]: every draft is a row of its own. */
    fun draftRow(draft: MailMessageSummary): MailConversation =
        MailThreadRules.draftRow<MailPerson, MailMessageSummary>(draft).toConversation()

    private fun MailThreadRow<MailPerson, MailMessageSummary>.toConversation() = MailConversation(
        key = key,
        threadId = threadId,
        latest = latest,
        participants = participants,
        count = count,
        unread = unread,
        hasAttachments = hasAttachments,
        labels = labels,
        folders = folders,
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
     * The sidebar from Control's per-view numbers rather than from every message
     * (`mail-mailbox-thread-index.md` §5.4): the same list [folders] makes from the mail, rule 7
     * included, since a folder this version does not know has totals of its own while it lists
     * anything. ⚠ `MailPagedListingTest` holds the two to the same answer.
     */
    fun foldersFromTotals(totals: List<MailViewTotal>, userFolders: List<MailLabelInfo> = emptyList()): List<MailboxFolder> {
        val user = tree(userFolders.filter { it.kind == MailLabel.Kind.FOLDER })
        val userIds = user.map { it.labelId }.toSet()
        val unread = totals.filter { !it.label }.associate { it.viewId to it.unread }
        val system = SIDEBAR + unread.keys.filter { it !in SIDEBAR && it !in userIds }.sorted()
        return system.map { MailboxFolder(it, unread[it] ?: 0) } +
            user.map { MailboxFolder(it.labelId, unread[it.labelId] ?: 0, name = it.name, depth = it.depth) }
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
    val SIDEBAR: List<String> = listOf(MailFolder.INBOX, MailFolder.DRAFTS, MailFolder.SENT, MailFolder.ARCHIVE, MailFolder.SPAM, MailFolder.TRASH)

    /** Folders a label view leaves out: what is being emptied, and what is suspected spam. */
    val OUTSIDE_LABEL_VIEWS: Set<String> = MailThreadRules.OUTSIDE_LABEL_VIEWS
}
