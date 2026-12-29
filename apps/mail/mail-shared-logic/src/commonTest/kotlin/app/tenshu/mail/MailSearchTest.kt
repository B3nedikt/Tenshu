package app.tenshu.mail

import app.tenshu.mail.model.MailMessageSummary
import app.tenshu.mail.model.MailPerson
import app.tenshu.mail.model.MailSearch
import app.tenshu.mail.model.MailSearchEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel
import app.tenshu.mail.model.MailSearchFilter

/** The matching rules and the result rows of device-local mail search. */
class MailSearchTest {

    private val ana = MailPerson(fingerprint = "fp-ana", address = "", name = "Ana Müller")
    private val zoe = MailPerson(fingerprint = "", address = "zoe.dupont@example.org", name = "Zoë Dupont")

    private fun entry(
        id: String,
        thread: String = id,
        folder: String = MailFolder.INBOX,
        subject: String = "",
        body: String = "",
        preview: String = body.take(200),
        sender: MailPerson? = ana,
        recipients: List<MailPerson> = emptyList(),
        at: Long = 1_000,
        own: Boolean = false,
    ) = MailSearchEntry(
        summary = MailMessageSummary(
            messageId = id, threadId = thread, own = own, sender = sender, recipients = recipients,
            subject = subject, preview = preview, atEpochMs = at, folder = folder, read = true,
            draft = folder == MailFolder.DRAFTS, attachmentCount = 0,
        ),
        body = body,
    )

    private fun matches(entry: MailSearchEntry, query: String) = MailSearch.matches(entry, MailSearch.terms(query))

    @Test
    fun case_is_ignored_in_the_query_and_the_message() {
        val message = entry("m1", subject = "Quarterly REPORT")
        assertTrue(matches(message, "report"))
        assertTrue(matches(message, "quarterly Report"))
        assertTrue(matches(entry("m2", subject = "report"), "REPORT"))
    }

    @Test
    fun diacritics_are_ignored_both_ways() {
        val message = entry("m1", subject = "Café in der Straße", recipients = listOf(zoe))
        assertTrue(matches(message, "cafe"))
        assertTrue(matches(message, "strasse"))
        assertTrue(matches(message, "zoe"))
        assertTrue(matches(message, "müller"))
        assertTrue(matches(message, "muller"))
        assertTrue(matches(entry("m2", subject = "cafe"), "café"))
        // Text written decomposed: `e` followed by a combining acute accent.
        assertTrue(matches(entry("m3", subject = "Cafe\u0301"), "café"))
    }

    @Test
    fun every_word_must_occur_but_each_may_be_in_a_different_field() {
        val message = entry("m1", subject = "Lunch", body = "See you at noon.", recipients = listOf(zoe))
        assertTrue(matches(message, "lunch noon"))
        assertTrue(matches(message, "  zoe   lunch  "))
        assertTrue(matches(message, "noon ana"))
        assertFalse(matches(message, "lunch dinner"))
    }

    @Test
    fun a_word_does_not_match_across_the_end_of_one_field_and_the_start_of_the_next() {
        val message = entry("m1", subject = "ab", body = "cd", preview = "cd", sender = null)
        assertFalse(matches(message, "bc"))
    }

    @Test
    fun a_hit_in_the_body_alone_matches() {
        val longBody = "x".repeat(300) + " the passphrase is in the safe"
        val message = entry("m1", subject = "Hello", body = longBody, preview = longBody.take(200))
        assertTrue(matches(message, "passphrase"))
    }

    @Test
    fun a_row_without_a_body_still_matches_on_its_preview() {
        val message = entry("m1", subject = "Hello", body = "", preview = "Tickets for Saturday attached")
        assertTrue(matches(message, "saturday"))
    }

    @Test
    fun a_hit_in_a_recipient_matches_by_name_or_address() {
        val message = entry("m1", own = true, sender = null, recipients = listOf(zoe))
        assertTrue(matches(message, "dupont"))
        assertTrue(matches(message, "example.org"))
        assertFalse(matches(message, "ana"))
    }

    @Test
    fun a_hit_in_the_sender_matches() {
        assertTrue(matches(entry("m1"), "ana"))
    }

    @Test
    fun a_blank_query_matches_nothing() {
        val entries = listOf(entry("m1", subject = "anything"))
        assertTrue(MailSearch.results(entries, "").isEmpty())
        assertTrue(MailSearch.results(entries, "   ").isEmpty())
    }

    @Test
    fun results_are_conversations_across_folders_newest_first_each_with_its_folder() {
        val entries = listOf(
            entry("a1", thread = "a", folder = MailFolder.INBOX, subject = "Invoice", at = 1_000),
            entry("b1", thread = "b", folder = MailFolder.ARCHIVE, subject = "Invoice", at = 3_000),
            entry("c1", thread = "c", folder = MailFolder.TRASH, subject = "Invoice", at = 2_000),
            entry("d1", thread = "d", folder = MailFolder.INBOX, subject = "Something else", at = 4_000),
        )
        val results = MailSearch.results(entries, "invoice")
        assertEquals(listOf("b" to MailFolder.ARCHIVE, "c" to MailFolder.TRASH, "a" to MailFolder.INBOX), results.map { it.conversation.threadId to it.folder })
    }

    @Test
    fun a_thread_matching_in_two_folders_is_one_result_in_the_folder_of_its_newest_match() {
        val entries = listOf(
            entry("t-in", thread = "t", folder = MailFolder.INBOX, subject = "Plans", body = "the venue", at = 1_000),
            entry("t-arch", thread = "t", folder = MailFolder.ARCHIVE, subject = "Re: Plans", body = "the venue is booked", at = 2_000),
        )
        val result = MailSearch.results(entries, "venue").single()
        assertEquals(MailFolder.ARCHIVE, result.folder)
        assertEquals("t-arch", result.conversation.latest.messageId)
    }

    @Test
    fun a_match_in_sent_opens_in_the_conversation_row_that_counts_it() {
        val entries = listOf(
            entry("t-in", thread = "t", folder = MailFolder.INBOX, subject = "Plans", body = "where to meet", at = 1_000),
            entry("t-out", thread = "t", folder = MailFolder.SENT, subject = "Re: Plans", body = "the venue works", at = 2_000, own = true, sender = null, recipients = listOf(ana)),
        )
        val result = MailSearch.results(entries, "venue").single()
        // The Inbox row counts the user's own reply and shows the whole conversation.
        assertEquals(MailFolder.INBOX, result.folder)
        assertEquals("t-out", result.conversation.latest.messageId)
        assertEquals(2, result.conversation.count)

        // With no such row, it opens in Sent.
        assertEquals(MailFolder.SENT, MailSearch.results(entries.drop(1), "venue").single().folder)
    }

    @Test
    fun a_match_in_trash_opens_there_only_when_no_other_match_is_live() {
        val entries = listOf(
            entry("t-in", thread = "t", folder = MailFolder.INBOX, subject = "Keys", at = 1_000),
            entry("t-bin", thread = "t", folder = MailFolder.TRASH, subject = "Re: Keys", at = 2_000),
        )
        assertEquals(MailFolder.INBOX, MailSearch.results(entries, "keys").single().folder)
        assertEquals(MailFolder.TRASH, MailSearch.results(entries.drop(1), "keys").single().folder)
    }

    @Test
    fun a_matching_draft_is_its_own_result_and_its_thread_keeps_its_row() {
        val entries = listOf(
            entry("t1", thread = "t", folder = MailFolder.INBOX, subject = "Trip", at = 1_000),
            entry("draft", thread = "t", folder = MailFolder.DRAFTS, subject = "Re: Trip", at = 2_000, own = true, sender = null),
        )
        val results = MailSearch.results(entries, "trip")
        assertEquals(listOf(MailFolder.DRAFTS to "draft", MailFolder.INBOX to "t"), results.map { it.folder to it.conversation.key })
    }

    @Test
    fun no_match_is_no_result() {
        assertTrue(MailSearch.results(listOf(entry("m1", subject = "Hello")), "goodbye").isEmpty())
    }

    @Test
    fun each_filter_narrows_the_matches_and_all_of_them_must_hold() {
        fun summary(id: String, read: Boolean = true, starred: Boolean = false, attachments: Int = 0) = entry(id, subject = "Report $id").let {
            it.copy(summary = it.summary.copy(read = read, attachmentCount = attachments, labels = if (starred) setOf(MailLabel.STARRED) else emptySet()))
        }
        val mailbox = listOf(
            summary("plain"),
            summary("unread", read = false),
            summary("starred", starred = true),
            summary("attached", attachments = 2),
            summary("all", read = false, starred = true, attachments = 1),
        )
        fun ids(vararg filters: MailSearchFilter) = MailSearch.results(mailbox, "report", filters.toSet()).map { it.conversation.threadId }.toSet()

        assertEquals(mailbox.map { it.summary.threadId }.toSet(), ids())
        assertEquals(setOf("unread", "all"), ids(MailSearchFilter.UNREAD))
        assertEquals(setOf("starred", "all"), ids(MailSearchFilter.STARRED))
        assertEquals(setOf("attached", "all"), ids(MailSearchFilter.ATTACHMENT))
        assertEquals(setOf("all"), ids(MailSearchFilter.UNREAD, MailSearchFilter.STARRED, MailSearchFilter.ATTACHMENT))
    }

    @Test
    fun a_filter_without_a_query_matches_nothing() {
        val unread = entry("m1", subject = "Hello").let { it.copy(summary = it.summary.copy(read = false)) }
        assertTrue(MailSearch.results(listOf(unread), "", setOf(MailSearchFilter.UNREAD)).isEmpty())
    }
}
