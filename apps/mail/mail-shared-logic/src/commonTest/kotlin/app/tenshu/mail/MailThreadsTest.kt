package app.tenshu.mail

import app.tenshu.mail.model.MailMessageSummary
import app.tenshu.mail.model.MailPerson
import app.tenshu.mail.model.MailThreads
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.tenshu.mail.MailFolder

class MailThreadsTest {

    private val ana = MailPerson(fingerprint = "fp-ana", address = "", name = "Ana")

    private fun message(
        id: String,
        thread: String,
        folder: String,
        at: Long,
        own: Boolean = false,
        read: Boolean = true,
        attachments: Int = 0,
    ) = MailMessageSummary(
        messageId = id, threadId = thread, own = own, sender = if (own) null else ana,
        recipients = if (own) listOf(ana) else emptyList(), subject = "s-$thread", preview = "", atEpochMs = at,
        folder = folder, read = read, draft = folder == MailFolder.DRAFTS, attachmentCount = attachments,
    )

    /**
     * The user is never one of a row's people: an own message adds whom it was written to, not
     * its sender, and a party at one of the user's own addresses is left out.
     */
    @Test
    fun the_user_is_not_among_a_rows_people() {
        val me = MailPerson(fingerprint = "", address = "Me@Example.org", name = "Me")
        val bo = MailPerson(fingerprint = "", address = "bo@x.example", name = "Bo")
        val sent = message("s1", "t", MailFolder.SENT, at = 1, own = true).copy(sender = me, recipients = listOf(bo, me))
        val row = MailThreads.conversations(listOf(sent), MailFolder.SENT).single()
        assertEquals(listOf(bo, me), row.participants)
        assertEquals(listOf(bo), MailThreads.withoutUser(row, setOf("me@example.org")).participants)
        assertEquals(row, MailThreads.withoutUser(row, emptySet()))
    }

    @Test
    fun an_inbox_row_counts_the_users_own_reply_in_sent() {
        val all = listOf(
            message("a1", "t", MailFolder.INBOX, at = 1),
            message("a2", "t", MailFolder.SENT, at = 2, own = true),
            message("a3", "t", MailFolder.INBOX, at = 3, read = false),
        )
        val row = MailThreads.conversations(all, MailFolder.INBOX).single()
        assertEquals(3, row.count)
        assertEquals("a3", row.latest.messageId)
        assertTrue(row.unread)
    }

    @Test
    fun sent_drafts_and_trash_rows_stand_only_for_their_own_messages() {
        val all = listOf(
            message("a1", "t", MailFolder.INBOX, at = 1),
            message("a2", "t", MailFolder.SENT, at = 2, own = true),
            message("a3", "t", MailFolder.DRAFTS, at = 3, own = true),
            message("a4", "t", MailFolder.TRASH, at = 4),
        )
        for (folder in listOf(MailFolder.SENT, MailFolder.DRAFTS, MailFolder.TRASH)) {
            assertEquals(1, MailThreads.conversations(all, folder).single().count, folder)
        }
    }

    @Test
    fun a_draft_or_trashed_message_is_never_counted_into_another_folder() {
        val all = listOf(
            message("a1", "t", MailFolder.INBOX, at = 1),
            message("a2", "t", MailFolder.DRAFTS, at = 2, own = true),
            message("a3", "t", MailFolder.TRASH, at = 3),
        )
        val row = MailThreads.conversations(all, MailFolder.INBOX).single()
        assertEquals(1, row.count)
        assertEquals("a1", row.latest.messageId)
    }

    @Test
    fun a_thread_with_nothing_in_a_folder_has_no_row_there() {
        val all = listOf(message("a1", "t", MailFolder.SENT, at = 1, own = true))
        assertTrue(MailThreads.conversations(all, MailFolder.INBOX).isEmpty())
        assertTrue(MailThreads.counted(all, "t", MailFolder.INBOX).isEmpty())
    }

    @Test
    fun a_row_is_not_unread_because_of_a_message_in_another_folder() {
        val all = listOf(
            message("a1", "t", MailFolder.ARCHIVE, at = 1),
            message("a2", "t", MailFolder.INBOX, at = 2, read = false),
        )
        assertFalse(MailThreads.conversations(all, MailFolder.ARCHIVE).single().unread)
        assertTrue(MailThreads.conversations(all, MailFolder.INBOX).single().unread)
    }

    @Test
    fun rows_are_newest_first_and_ties_keep_one_order() {
        val all = listOf(
            message("a", "t1", MailFolder.INBOX, at = 5),
            message("b", "t2", MailFolder.INBOX, at = 9),
            message("c", "t3", MailFolder.INBOX, at = 5),
        )
        assertEquals(listOf("t2", "t1", "t3"), MailThreads.conversations(all, MailFolder.INBOX).map { it.threadId })
        assertEquals(listOf("t2", "t1", "t3"), MailThreads.conversations(all.reversed(), MailFolder.INBOX).map { it.threadId })
    }

    @Test
    fun the_sidebar_lists_a_folder_this_version_does_not_know() {
        val all = listOf(
            message("a", "t1", MailFolder.INBOX, at = 1, read = false),
            message("b", "t2", "Receipts", at = 2, read = false),
            message("c", "t2", MailFolder.SENT, at = 3, own = true),
        )
        val folders = MailThreads.folders(all)
        assertEquals(MailThreads.SIDEBAR + "Receipts", folders.map { it.id })
        assertEquals(1, folders.first { it.id == MailFolder.INBOX }.unread)
        assertEquals(1, folders.first { it.id == "Receipts" }.unread)
        // And it takes what Archive takes: the whole conversation.
        assertEquals(2, MailThreads.conversations(all, "Receipts").single().count)
    }

    @Test
    fun a_row_knows_whether_anything_it_stands_for_has_an_attachment() {
        val all = listOf(
            message("a1", "t", MailFolder.INBOX, at = 1),
            message("a2", "t", MailFolder.SENT, at = 2, own = true, attachments = 2),
        )
        assertTrue(MailThreads.conversations(all, MailFolder.INBOX).single().hasAttachments)
    }

    @Test
    fun an_archive_row_stands_for_the_whole_conversation() {
        val all = listOf(
            message("a1", "t", MailFolder.ARCHIVE, at = 1),
            message("a2", "t", MailFolder.SENT, at = 2, own = true),
        )
        assertEquals(2, MailThreads.conversations(all, MailFolder.ARCHIVE).single().count)
    }

    @Test
    fun every_draft_is_a_row_of_its_own() {
        val all = listOf(
            message("d1", "t", MailFolder.DRAFTS, at = 1, own = true),
            message("d2", "t", MailFolder.DRAFTS, at = 2, own = true),
        )
        assertEquals(listOf("d2", "d1"), MailThreads.conversations(all, MailFolder.DRAFTS).map { it.key })
    }
}
