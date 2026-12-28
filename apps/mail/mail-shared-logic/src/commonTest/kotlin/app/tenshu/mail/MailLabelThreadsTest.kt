package app.tenshu.mail

import app.tenshu.mail.model.MailLabelInfo
import app.tenshu.mail.model.MailMessageSummary
import app.tenshu.mail.model.MailPerson
import app.tenshu.mail.model.MailThreads
import app.tenshu.mail.ui.MailActions
import app.tenshu.mail.ui.MailView
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel

/** The label views, the folder tree and which messages an action reaches (`MailThreads`, `MailActions`). */
class MailLabelThreadsTest {

    private val ana = MailPerson(fingerprint = "fp-ana", address = "", name = "Ana")

    private fun message(id: String, thread: String, folder: String, at: Long, own: Boolean = false, labels: Set<String> = emptySet(), read: Boolean = true) =
        MailMessageSummary(
            messageId = id, threadId = thread, own = own, sender = if (own) null else ana,
            recipients = if (own) listOf(ana) else emptyList(), subject = "s-$thread", preview = "", atEpochMs = at,
            folder = folder, read = read, draft = folder == MailFolder.DRAFTS, attachmentCount = 0, labels = labels,
        )

    private fun label(id: String, parent: String = "", order: Long = 1_000L, kind: String = MailLabel.Kind.FOLDER) =
        MailLabelInfo(id, kind, parent, name = "n-$id", color = "", notify = true, order = order)

    @Test
    fun a_label_view_gathers_the_labelled_messages_from_every_folder_but_trash() {
        val all = listOf(
            message("a1", "t", MailFolder.ARCHIVE, at = 1, labels = setOf("work")),
            message("a2", "t", MailFolder.SENT, at = 2, own = true, labels = setOf("work")),
            message("a3", "t", MailFolder.INBOX, at = 3),
            message("b1", "u", MailFolder.TRASH, at = 4, labels = setOf("work")),
        )
        val row = MailThreads.labelConversations(all, "work").single()
        assertEquals(2, row.count, "the unlabelled message and the trashed thread are not in it")
        assertEquals(listOf(MailFolder.ARCHIVE, MailFolder.SENT), row.folders)
        assertEquals("a2", row.latest.messageId)
    }

    @Test
    fun a_row_carries_every_label_of_its_messages_and_is_starred_if_one_is() {
        val all = listOf(
            message("a1", "t", MailFolder.INBOX, at = 1, labels = setOf("work")),
            message("a2", "t", MailFolder.INBOX, at = 2, labels = setOf(MailLabel.STARRED)),
        )
        val row = MailThreads.conversations(all, MailFolder.INBOX).single()
        assertEquals(setOf("work", MailLabel.STARRED), row.labels)
        assertTrue(row.starred)
    }

    @Test
    fun the_tree_nests_children_under_parents_and_lists_an_orphan_at_the_top() {
        val tree = MailThreads.tree(
            listOf(
                label("child", parent = "top", order = 1_000L),
                label("top", order = 2_000L),
                label("first", order = 1_000L),
                label("orphan", parent = "deleted", order = 3_000L),
                label("loopA", parent = "loopB"),
                label("loopB", parent = "loopA"),
            )
        )
        assertEquals(listOf("first", "top", "child", "orphan", "loopA", "loopB"), tree.map { it.labelId })
        assertEquals(listOf(0, 0, 1, 0, 0, 1), tree.map { it.depth })
    }

    @Test
    fun the_sidebar_lists_user_folders_by_name_after_the_system_ones() {
        val all = listOf(message("a1", "t", "f1", at = 1, read = false), message("a2", "t", "PROMOTIONS", at = 2))
        val folders = MailThreads.folders(all, listOf(label("f1")))
        assertEquals(MailThreads.SIDEBAR + listOf("PROMOTIONS", "f1"), folders.map { it.id })
        assertEquals("n-f1", folders.last().name)
        assertEquals(1, folders.last().unread)
    }

    /** ⚠ The conversation rule (§3.9): a label reaches the borrowed reply, a move does not. */
    @Test
    fun a_label_reaches_every_message_of_the_row_and_a_move_only_those_in_the_folder() {
        val all = listOf(
            message("a1", "t", MailFolder.INBOX, at = 1),
            message("a2", "t", MailFolder.SENT, at = 2, own = true),
            message("a3", "t", MailFolder.DRAFTS, at = 3, own = true),
        )
        val view = MailView.Folder(MailFolder.INBOX)
        assertEquals(listOf("a1", "a2"), MailActions.rowMessages(all, "t", view).map { it.messageId })
        assertEquals(listOf("a1"), MailActions.viewMessages(all, "t", view).map { it.messageId })
    }

    @Test
    fun move_to_offers_what_the_messages_may_go_to_and_not_where_they_are() {
        val received = listOf(message("a1", "t", MailFolder.INBOX, at = 1))
        assertEquals(listOf(MailFolder.ARCHIVE, MailFolder.SPAM, MailFolder.TRASH, "f1"), MailActions.moveTargets(received, listOf(label("f1"))))
        val sent = listOf(message("a2", "t", "f1", at = 1, own = true))
        assertEquals(listOf(MailFolder.SENT, MailFolder.ARCHIVE, MailFolder.TRASH), MailActions.moveTargets(sent, listOf(label("f1"))))
    }

    @Test
    fun the_label_as_dialog_starts_from_the_labels_every_message_carries() {
        val messages = listOf(
            message("a1", "t", MailFolder.INBOX, at = 1, labels = setOf("work", "home")),
            message("a2", "t", MailFolder.INBOX, at = 2, labels = setOf("work")),
        )
        assertEquals(setOf("work"), MailActions.labelsOnAll(messages))
    }
}
