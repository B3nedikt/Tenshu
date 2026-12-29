package org.tenshu.mail

/**
 * One party a listing row can name: a contact by [fingerprint], or anyone else by [address].
 * Exactly one is set ([MailParty]). The app's `MailPerson` and the service's own [MailParty] both
 * are one, so the row rules below serve both.
 */
interface MailRowParty {
    val fingerprint: String
    val address: String
}

/**
 * What the row rules need to know of one message: the app's `MailMessageSummary`, and the thread
 * index's own digest entry (`docs/proposals/mail-mailbox-thread-index.md` §5.1).
 *
 * ⚠ [folder] is the folder the message is **listed** in ([MailFolder.listedAs]), not necessarily
 * the stored one: mail in a deleted user folder is listed under Archive.
 */
interface MailRowMessage<out P : MailRowParty> {
    val messageId: String
    val threadId: String
    /** Whether the user wrote it (`MailOrigin.OWN`): its recipients, never its sender, are its people. */
    val own: Boolean
    val sender: P?
    val recipients: List<P>
    /** When to sort and show it by: sent for own mail, received otherwise, last edit for a draft (`MailLabelEntry.listingDateOf`). */
    val atEpochMs: Long
    val folder: String
    val read: Boolean
    val attachmentCount: Int
    /** The labels it carries: applied entries of labels that exist, `MailLabel.STARRED` included. */
    val labels: Set<String>
}

/**
 * One row of a folder or label view, as the row rules build it from the messages it stands for.
 * The app turns one into a `MailConversation`; the thread index stores one as a `MailListing`.
 */
data class MailThreadRow<out P : MailRowParty, out M : MailRowMessage<P>>(
    /** What tells this row from every other in its view: the thread, or in Drafts the draft. */
    val key: String,
    val threadId: String,
    /** The newest message the row stands for. */
    val latest: M,
    /** Everyone in the counted messages, newest first, without repeats ([MailThreadRules.people]). */
    val participants: List<P>,
    /** How many messages the row stands for. */
    val count: Int,
    /** Whether the row shows as unread ([MailThreadRules] rule 4). */
    val unread: Boolean,
    /**
     * How many of the counted messages are unread **and counted by the view's unread number**:
     * summed over a view's rows it is the sidebar's number for the view (rule 8).
     */
    val unreadHere: Int,
    val hasAttachments: Boolean,
    /** Every label on the counted messages, in the order they are first met, oldest message first. */
    val labels: Set<String>,
    /** Where the counted messages live, in the order they are first met. */
    val folders: List<String>,
)

/**
 * How a folder or label view turns messages into conversation rows
 * (`docs/proposals/mail-private-email-service.md` §3.6, the click-throughs, and §3.9 *What a folder
 * shows*; the rules are numbered in `mail-mailbox-thread-index.md` §3).
 *
 * ⚠⚠ The **one** copy. The Mail app's `MailThreads` builds its rows through here, and so does the
 * thread index Control keeps (`MailThreadIndexMaintainer`): a rule changed in one place only would
 * make the index list a conversation where the app's own reading would not.
 *
 * A thread has no folder of its own: every message keeps its own. So a row is built per view:
 *
 *  - a thread appears in a folder when **at least one** of its messages is in that folder;
 *  - in **Drafts** every draft is a row of its own: a draft is opened to be written, and two
 *    drafts in one thread grouped into a row would leave one of them unreachable;
 *  - in **Sent, Drafts, Spam and Trash** the row stands for the messages in that folder only;
 *  - in **every other folder** (Inbox, Archive, a user folder, a folder this version does not
 *    know) it stands for the whole conversation except what is in Drafts, Spam or Trash. That is
 *    what puts the user's own sent message into the Inbox conversation its reply arrived in.
 *
 * A **label view** (a label, or Starred) is not a folder: a thread has a row there when one of its
 * messages carries the label outside Spam and Trash, and the row stands for those messages only
 * ([countedInLabel]).
 *
 * ⚠ Pure and total: no clock, no I/O. `MailThreadsTest` pins each rule, through the app.
 */
object MailThreadRules {

    /** Folders whose rows stand only for the messages actually in them. */
    val OWN_MESSAGES_ONLY: Set<String> = setOf(MailFolder.SENT, MailFolder.DRAFTS, MailFolder.SPAM, MailFolder.TRASH)

    /** Never counted into another folder's conversation. */
    val NEVER_BORROWED: Set<String> = setOf(MailFolder.DRAFTS, MailFolder.SPAM, MailFolder.TRASH)

    /** Folders a label view leaves out: what is being emptied, and what is suspected spam. */
    val OUTSIDE_LABEL_VIEWS: Set<String> = setOf(MailFolder.SPAM, MailFolder.TRASH)

    /** Oldest first; the id breaks a tie in time. */
    private val OLDEST_FIRST: Comparator<MailRowMessage<*>> =
        compareBy<MailRowMessage<*>> { it.atEpochMs }.thenBy { it.messageId }

    /**
     * The order a view lists its rows in (rules 3 and 9): newest first, then the row's key
     * **ascending**, so two conversations with the same newest time keep one order.
     */
    val ROW_ORDER: Comparator<MailThreadRow<*, *>> =
        compareByDescending<MailThreadRow<*, *>> { it.latest.atEpochMs }.thenBy { it.key }

    /** The messages a row for [threadId] in [folder] stands for, oldest first. */
    fun <M : MailRowMessage<*>> counted(all: List<M>, threadId: String, folder: String): List<M> {
        val thread = all.filter { it.threadId == threadId }
        val inFolder = thread.filter { it.folder == folder }
        if (inFolder.isEmpty()) return emptyList()
        val counted = if (folder in OWN_MESSAGES_ONLY) inFolder else thread.filter { it.folder == folder || it.folder !in NEVER_BORROWED }
        return counted.sortedWith(OLDEST_FIRST)
    }

    /**
     * The messages a row for [threadId] in the view of [labelId] stands for, oldest first: those
     * of the thread that carry the label, except what is in Spam or Trash. A label is orthogonal to
     * the folder, so a label view gathers its messages from every folder but the one being emptied
     * and the one holding suspected spam.
     */
    fun <M : MailRowMessage<*>> countedInLabel(all: List<M>, threadId: String, labelId: String): List<M> =
        all.filter { it.threadId == threadId && labelId in it.labels && it.folder !in OUTSIDE_LABEL_VIEWS }
            .sortedWith(OLDEST_FIRST)

    /** The rows of [folder], in [ROW_ORDER]. [all] may be every message or only some threads'. */
    fun <P : MailRowParty, M : MailRowMessage<P>> folderRows(all: List<M>, folder: String): List<MailThreadRow<P, M>> =
        if (folder == MailFolder.DRAFTS) {
            all.filter { it.folder == folder }.map { draftRow<P, M>(it) }.sortedWith(ROW_ORDER)
        } else {
            all.filter { it.folder == folder }.map { it.threadId }.distinct()
                .mapNotNull { threadId -> threadRow<P, M>(all, threadId, folder) }
                .sortedWith(ROW_ORDER)
        }

    /** The rows of the view of [labelId] (a label, or `MailLabel.STARRED`), in [ROW_ORDER]. */
    fun <P : MailRowParty, M : MailRowMessage<P>> labelRows(all: List<M>, labelId: String): List<MailThreadRow<P, M>> =
        all.filter { labelId in it.labels && it.folder !in OUTSIDE_LABEL_VIEWS }.map { it.threadId }.distinct()
            .mapNotNull { threadId -> labelRow<P, M>(all, threadId, labelId) }
            .sortedWith(ROW_ORDER)

    /**
     * The row [folder] lists for [threadId], or `null` if none of its messages is there. [all] may
     * be every message or only the thread's. ⚠ Not for Drafts, where a row is one draft.
     */
    fun <P : MailRowParty, M : MailRowMessage<P>> threadRow(all: List<M>, threadId: String, folder: String): MailThreadRow<P, M>? =
        row(threadId, counted(all, threadId, folder)) { it.folder == folder }

    /**
     * The row the view of [labelId] lists for [threadId], or `null` if none of its messages carries
     * the label there. ⚠ Unread differs from a folder's (rule 4): any unread message the row
     * stands for makes it unread.
     */
    fun <P : MailRowParty, M : MailRowMessage<P>> labelRow(all: List<M>, threadId: String, labelId: String): MailThreadRow<P, M>? =
        row(threadId, countedInLabel(all, threadId, labelId)) { true }

    /**
     * Everyone in [counted] (oldest first), newest first, without repeats. The user's own message
     * adds whom it was written to, never its sender: the user.
     */
    fun <P : MailRowParty> people(counted: List<MailRowMessage<P>>): List<P> =
        counted.asReversed()
            .flatMap { if (it.own) it.recipients else listOfNotNull(it.sender) }
            .distinctBy(::partyKey)

    /**
     * The row for [threadId] standing for [counted] (oldest first), or `null` when it is empty.
     * [here] tells which of them count towards its being unread.
     */
    fun <P : MailRowParty, M : MailRowMessage<P>> row(
        threadId: String,
        counted: List<M>,
        here: (M) -> Boolean,
    ): MailThreadRow<P, M>? {
        val latest = counted.lastOrNull() ?: return null
        // ⚠ Unread is about what is *in this folder*: a row must not look unread
        // because of a message the user can only reach from another folder.
        val unreadHere = counted.count { !it.read && here(it) }
        return MailThreadRow(
            key = threadId,
            threadId = threadId,
            latest = latest,
            participants = people(counted),
            count = counted.size,
            unread = unreadHere > 0,
            unreadHere = unreadHere,
            hasAttachments = counted.any { it.attachmentCount > 0 },
            labels = counted.flatMapTo(LinkedHashSet()) { it.labels },
            folders = counted.map { it.folder }.distinct(),
        )
    }

    /** The row Drafts lists for [draft]: every draft is a row of its own. */
    fun <P : MailRowParty, M : MailRowMessage<P>> draftRow(draft: M): MailThreadRow<P, M> = MailThreadRow(
        key = draft.messageId,
        threadId = draft.threadId,
        latest = draft,
        participants = draft.recipients.distinctBy(::partyKey),
        count = 1,
        unread = !draft.read,
        unreadHere = if (draft.read) 0 else 1,
        hasAttachments = draft.attachmentCount > 0,
        labels = draft.labels,
        folders = listOf(draft.folder),
    )

    /** What makes two parties one person: the contact key, else the address. */
    fun partyKey(party: MailRowParty): String = party.fingerprint.ifEmpty { party.address }
}
