package app.tenshu.mail

import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.model.MailResult
import app.tenshu.mail.ui.ComposeDone
import app.tenshu.mail.ui.ComposeViewModel
import app.tenshu.mail.ui.ConversationViewModel
import app.tenshu.mail.ui.MailProblem
import app.tenshu.mail.ui.MailboxViewModel
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.mail.MailBodyFormat
import org.tenshu.mail.MailFolder
import org.tenshu.mail.test.environmentFor
import org.tenshu.mail.saveMailDraft
import org.tenshu.mail.MailService
import org.tenshu.mail.MailParty
import org.tenshu.core.TResult
import org.tenshu.mail.test.MailTestWorld
import org.tenshu.viewmodel.test.vmTest

/**
 * The Mail app's logic over two real mail proxies and a shared fake server: what the screens do,
 * end to end, without Compose.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MailAppTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private fun <T> ok(result: MailResult<T>): T = assertIs<MailResult.Success<T>>(result, "expected success, got $result").value

    /** Alice writes Bob a message with one attachment and sends it; Bob collects it. Returns the thread id. */
    private suspend fun aliceWritesBob(alice: MailRepository, bob: MailRepository, bobFingerprint: String, file: ByteArray): String {
        val id = alice.newDraftId()
        ok(alice.saveDraft(id, listOf(bobFingerprint), "Hi", "First line.\nSecond."))
        ok(alice.addAttachment(id, "notes.txt", "text/plain", file))
        ok(alice.send(id))
        ok(alice.sync())
        ok(bob.sync())
        return bob.messages().first { it.isNotEmpty() }.single().threadId
    }

    @Test
    fun a_message_with_an_attachment_arrives_named_and_whole() = vmTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        bob.namePerson(alice, "Alice A.")
        val file = "attached".encodeToByteArray()
        val threadId = aliceWritesBob(alice.repository(), bob.repository(), bob.fingerprint, file)
        val bobMail = bob.repository()

        val row = bobMail.messages().first { it.isNotEmpty() && it.single().sender?.name == "Alice A." }.single()
        assertEquals(MailFolder.INBOX, row.folder)
        assertEquals(alice.fingerprint, row.sender?.fingerprint)
        assertEquals("Hi", row.subject)
        assertEquals(1, row.attachmentCount)
        assertTrue(!row.read && !row.own && !row.draft)

        val detail = bobMail.thread(threadId).first { it.singleOrNull()?.attachments?.isNotEmpty() == true }.single()
        assertEquals("First line.\nSecond.", detail.body)
        val attachment = detail.attachments.single()
        assertEquals("notes.txt", attachment.fileName)
        assertEquals(file.size.toLong(), attachment.sizeBytes)
        assertContentEquals(file, ok(bobMail.attachmentData(attachment.attachmentId)))

        assertEquals(listOf("Alice A."), bobMail.contacts().first { it.isNotEmpty() && it.single().name.isNotEmpty() }.map { it.name })
    }

    /**
     * An HTML body travels whole and is shown as text: the conversation starts with the row's
     * plain start of it and replaces it with the whole body once read, and the body piece is never
     * listed as an attachment.
     */
    @Test
    fun an_html_message_is_shown_whole_as_text_and_its_body_is_not_an_attachment() = vmTest { vms ->
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        val paragraphs = (1..1_200).joinToString("") { "<p>Line $it &amp; more</p>" }
        val html = "<html><body><img src=\"https://tracker.example/p.gif\"><script>steal()</script>$paragraphs</body></html>"
        val service = environmentFor(alice.proxy).getService<MailService>(MailService.ID)
        assertIs<TResult.Success<*>>(service.saveMailDraft("m1", listOf(MailParty.to(bob.fingerprint)), "Letter", "", htmlBody = html))
        val aliceMail = alice.repository()
        ok(aliceMail.addAttachment("m1", "a.txt", "text/plain", "x".encodeToByteArray()))
        ok(aliceMail.send("m1"))
        ok(aliceMail.sync())
        val bobMail = bob.repository()
        ok(bobMail.sync())
        val threadId = bobMail.messages().first { it.isNotEmpty() }.single().threadId

        val conversation = vms.own(ConversationViewModel(bobMail, threadId, MailFolder.INBOX))
        val shown = conversation.uiState.first { it.messages.singleOrNull()?.body?.endsWith("Line 1200 & more") == true }
            .messages.single()
        assertTrue(shown.body.startsWith("Line 1 & more\n\nLine 2 & more"), shown.body.take(80))
        assertTrue("steal" !in shown.body && "tracker" !in shown.body && "<" !in shown.body)
        assertEquals(listOf("a.txt"), shown.attachments.map { it.fileName })

        // The composer is given the whole body, never the row's start of it.
        val draftOfAlice = assertNotNull(aliceMail.message("m1"))
        assertTrue(draftOfAlice.body.endsWith("Line 1200 & more"))
    }

    /**
     * ⚠⚠ A draft whose whole body is not on this device yet (another device wrote it and has not
     * published it) never seeds the composer: its next save would write the row's start back as the
     * whole body. It is not reported as gone either.
     */
    @Test
    fun a_draft_whose_whole_body_is_not_here_yet_is_not_opened_and_is_not_missing() = vmTest { vms ->
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val long = "word ".repeat(4_000)
        val service = environmentFor(alice.proxy).getService<MailService>(MailService.ID)
        assertIs<TResult.Success<*>>(service.saveMailDraft("m1", emptyList(), "Long", long))
        // What another device's draft looks like here: the rows, and no bytes on this device.
        alice.files.deleteTree("/.mail")
        val aliceMail = alice.repository()

        val draft = assertNotNull(aliceMail.message("m1"))
        assertEquals(false, draft.wholeBody)
        val composer = vms.own(ComposeViewModel(aliceMail, draftId = "m1"))
        assertEquals(ComposeDone.BODY_NOT_HERE, composer.uiState.first { it.done != null }.done)
        assertTrue(long.startsWith(assertNotNull(aliceMail.message("m1")).body), "the stored draft is untouched")
    }

    /**
     * ⚠⚠ An HTML draft never seeds the composer, which edits plain text: its first save would write
     * the text reading of the body over the markup.
     */
    @Test
    fun an_html_draft_is_not_opened_in_the_composer_and_keeps_its_markup() = vmTest { vms ->
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val html = "<p>Hello <b>there</b></p>"
        val service = environmentFor(alice.proxy).getService<MailService>(MailService.ID)
        assertIs<TResult.Success<*>>(service.saveMailDraft("m1", emptyList(), "Formatted", "", htmlBody = html))
        val aliceMail = alice.repository()

        val composer = vms.own(ComposeViewModel(aliceMail, draftId = "m1"))
        assertEquals(ComposeDone.FORMATTED, composer.uiState.first { it.done != null }.done)
        val stored = assertNotNull(aliceMail.message("m1"))
        assertEquals(MailBodyFormat.HTML, stored.bodyFormat)
        val bytes = (aliceMail.attachmentData(assertNotNull(stored.fullBodyId)) as MailResult.Success).value
        assertEquals(html, assertNotNull(bytes).decodeToString())
    }

    @Test
    fun a_refused_write_is_a_failure_with_the_services_reason_and_no_sentence() = vmTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice").repository()
        val failure = assertIs<MailResult.Failure>(alice.send("no-such-message"))
        assertTrue(failure.key.value.startsWith("error_"), "not a copy key: ${failure.key}")
        assertNotNull(failure.reason, "a refused parameter carries the service's reason code")
    }

    @Test
    fun opening_a_conversation_reads_it_and_a_reply_lands_in_the_senders_thread() = vmTest { vms ->
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        val aliceMail = alice.repository()
        val bobMail = bob.repository()
        val threadId = aliceWritesBob(aliceMail, bobMail, bob.fingerprint, "x".encodeToByteArray())

        val mailbox = vms.own(MailboxViewModel(bobMail))
        val unreadRow = mailbox.uiState.first { !it.loading && it.conversations.isNotEmpty() }
        assertTrue(unreadRow.conversations.single().unread)
        assertEquals(1, unreadRow.folders.first { it.id == MailFolder.INBOX }.unread)

        val conversation = vms.own(ConversationViewModel(bobMail, threadId, MailFolder.INBOX))
        assertEquals("Hi", conversation.uiState.first { it.messages.isNotEmpty() }.subject)
        mailbox.uiState.first { it.conversations.singleOrNull()?.unread == false }

        val reply = assertNotNull(conversation.reply())
        assertEquals(listOf(alice.fingerprint), reply.recipientFingerprints)
        assertEquals("Re: Hi", reply.subject)

        val composer = vms.own(ComposeViewModel(bobMail, reply = reply))
        composer.setBody("Got it.")
        composer.send()
        assertEquals(ComposeDone.SENT, composer.uiState.first { it.done != null || it.problem != null }.done)
        // Sent means queued; the screen starts the exchange that delivers it.
        ok(bobMail.sync())

        // Bob's Inbox row now stands for both messages, his own reply included.
        assertEquals(2, mailbox.uiState.first { it.conversations.singleOrNull()?.count == 2 }.conversations.single().count)

        // And for Alice the reply joins the conversation she started. Her clock moves first: each
        // user has one of their own, and the reply must not arrive at the instant she sent.
        alice.clock.nowEpochMs += 60_000
        ok(aliceMail.sync())
        val aliceInbox = vms.own(MailboxViewModel(aliceMail))
        val row = aliceInbox.uiState.first { it.conversations.isNotEmpty() }.conversations.single()
        assertEquals(2, row.count, "the reply did not join the thread of the message it answers")
        assertEquals("Re: Hi", row.latest.subject)
    }

    @Test
    fun archiving_an_inbox_conversation_leaves_the_users_own_reply_in_sent() = vmTest { vms ->
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        val bobMail = bob.repository()
        val threadId = aliceWritesBob(alice.repository(), bobMail, bob.fingerprint, "x".encodeToByteArray())
        val replyId = bobMail.newDraftId()
        ok(bobMail.saveDraft(replyId, listOf(alice.fingerprint), "Re: Hi", "ok", threadId))
        ok(bobMail.send(replyId))

        val mailbox = vms.own(MailboxViewModel(bobMail))
        mailbox.uiState.first { it.conversations.singleOrNull()?.count == 2 }
        mailbox.archive(threadId)
        mailbox.uiState.first { !it.loading && it.conversations.isEmpty() }

        val folders = bobMail.messages().first { all -> all.any { it.folder == MailFolder.ARCHIVE } }.associate { it.messageId to it.folder }
        assertEquals(MailFolder.SENT, folders[replyId])
        assertEquals(setOf(MailFolder.ARCHIVE, MailFolder.SENT), folders.values.toSet())
    }

    @Test
    fun a_composer_opened_and_closed_leaves_no_draft_and_send_needs_a_recipient() = vmTest { vms ->
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice").repository()

        val untouched = vms.own(ComposeViewModel(alice))
        untouched.close()
        assertEquals(ComposeDone.SAVED, untouched.uiState.first { it.done != null }.done)
        assertTrue(alice.messages().first().isEmpty(), "closing an untouched composer wrote a draft")

        val nobody = vms.own(ComposeViewModel(alice))
        nobody.setBody("to nobody")
        nobody.send()
        assertEquals(MailProblem.NoRecipient, nobody.uiState.first { it.problem != null }.problem)
        assertNull(nobody.uiState.value.done)

        // Closing it keeps the text as a draft; opening that draft shows it again, and discarding deletes it.
        nobody.close()
        nobody.uiState.first { it.done != null }
        val draft = alice.messages().first { it.isNotEmpty() }.single()
        assertTrue(draft.draft && draft.folder == MailFolder.DRAFTS)
        val reopened = vms.own(ComposeViewModel(alice, draftId = draft.messageId))
        assertEquals("to nobody", reopened.uiState.first { !it.loading }.body)
        reopened.discard()
        assertEquals(ComposeDone.DISCARDED, reopened.uiState.first { it.done != null }.done)
        assertTrue(alice.messages().first { it.isEmpty() }.isEmpty())
    }

    @Test
    fun marking_a_conversation_unread_is_not_undone_by_the_screen_that_did_it() = vmTest { vms ->
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        val bobMail = bob.repository()
        val threadId = aliceWritesBob(alice.repository(), bobMail, bob.fingerprint, "x".encodeToByteArray())
        // Read before the conversation is opened: the case where this screen never marked it itself.
        val messageId = bobMail.messages().first { it.isNotEmpty() }.single().messageId
        ok(bobMail.setRead(listOf(messageId), true))
        bobMail.messages().first { it.single().read }

        val conversation = vms.own(ConversationViewModel(bobMail, threadId, MailFolder.INBOX))
        conversation.uiState.first { it.messages.isNotEmpty() }
        conversation.markUnread()
        conversation.uiState.first { it.gone }
        // Let every emission the write caused reach the screen before looking.
        bob.clock.nowEpochMs += 1
        bobMail.thread(threadId).first { it.isNotEmpty() }
        kotlinx.coroutines.yield()
        assertTrue(!bobMail.messages().first { it.isNotEmpty() }.single().read, "the open conversation marked it read again")
    }

    /**
     * A draft is edited on another device while its composer is open here. The store is the same
     * row either way, so a second write to it stands in for the change sync applies.
     */
    @Test
    fun an_open_composer_follows_the_stored_draft_until_something_is_typed() = vmTest { vms ->
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice").repository()
        val id = alice.newDraftId()
        ok(alice.saveDraft(id, emptyList(), "Plan", "written first"))

        // Nothing unsaved here: the other device's text replaces what is shown.
        val clean = vms.own(ComposeViewModel(alice, draftId = id, autosaveDelayMs = 3_600_000))
        clean.uiState.first { !it.loading }
        ok(alice.saveDraft(id, emptyList(), "Plan B", "replaced elsewhere"))
        val followed = clean.uiState.first { it.body == "replaced elsewhere" }
        assertEquals("Plan B", followed.subject)

        // Unsaved typing is kept, and its save is what the draft becomes.
        clean.setBody("typed here, not saved yet")
        ok(alice.saveDraft(id, emptyList(), "Plan C", "replaced again"))
        alice.messages().first { list -> list.any { it.subject == "Plan C" } }
        kotlinx.coroutines.yield()
        assertEquals("typed here, not saved yet", clean.uiState.value.body)
        clean.close()
        assertEquals(ComposeDone.SAVED, clean.uiState.first { it.done != null }.done)
        assertEquals("typed here, not saved yet", alice.message(id)?.body)
    }

    /** Typing does not wait for the composer's lock, so it can land while the changed row is being read. */
    @Test
    fun text_typed_while_the_changed_draft_is_being_read_is_kept() = vmTest { vms ->
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice").repository()
        val id = alice.newDraftId()
        ok(alice.saveDraft(id, emptyList(), "Plan", "written first"))

        var duringRead: (() -> Unit)? = null
        val slowReads = object : MailRepository by alice {
            override suspend fun message(messageId: String) = alice.message(messageId).also { duringRead?.invoke() }
        }
        val composer = vms.own(ComposeViewModel(slowReads, draftId = id, autosaveDelayMs = 3_600_000))
        composer.uiState.first { !it.loading }
        duringRead = {
            duringRead = null
            composer.setBody("typed during the read")
        }
        ok(alice.saveDraft(id, emptyList(), "Plan B", "replaced elsewhere"))
        alice.messages().first { list -> list.any { it.subject == "Plan B" } }
        kotlinx.coroutines.yield()

        assertEquals("typed during the read", composer.uiState.value.body)
        composer.close()
        assertEquals(ComposeDone.SAVED, composer.uiState.first { it.done != null }.done)
        assertEquals("typed during the read", alice.message(id)?.body, "the save was skipped as if nothing had changed")
    }

    @Test
    fun an_open_composer_closes_when_its_draft_is_deleted_elsewhere() = vmTest { vms ->
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice").repository()
        val id = alice.newDraftId()
        ok(alice.saveDraft(id, emptyList(), "Gone soon", "body"))

        val composer = vms.own(ComposeViewModel(alice, draftId = id))
        composer.uiState.first { !it.loading }
        ok(alice.delete(listOf(id)))
        assertEquals(ComposeDone.MISSING, composer.uiState.first { it.done != null }.done)
    }

    @Test
    fun two_drafts_in_one_thread_are_two_rows_and_a_missing_draft_is_never_written_over() = vmTest { vms ->
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice").repository()
        val first = alice.newDraftId()
        ok(alice.saveDraft(first, emptyList(), "One", "first", threadId = "t"))
        val second = alice.newDraftId()
        ok(alice.saveDraft(second, emptyList(), "Two", "second", threadId = "t"))

        val mailbox = vms.own(MailboxViewModel(alice))
        mailbox.selectFolder(MailFolder.DRAFTS)
        val rows = mailbox.uiState.first { it.conversations.size == 2 }.conversations
        assertEquals(setOf(first, second), rows.map { it.key }.toSet())
        assertTrue(rows.all { it.count == 1 })

        // A draft that is not there closes the composer and writes nothing.
        val missing = vms.own(ComposeViewModel(alice, draftId = "no-such-draft"))
        assertEquals(ComposeDone.MISSING, missing.uiState.first { it.done != null }.done)
        missing.setBody("typed into a composer that should not exist")
        missing.close()
        assertEquals(setOf(first, second), alice.messages().first { it.size == 2 }.map { it.messageId }.toSet())
    }

    @Test
    fun a_composer_keeps_one_id_however_often_it_saves() = vmTest { vms ->
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice").repository()
        val composer = vms.own(ComposeViewModel(alice))
        composer.setBody("one")
        composer.attach("a.txt", "text/plain", "a".encodeToByteArray())
        composer.uiState.first { it.attachments.size == 1 }
        composer.setBody("two")
        composer.close()
        composer.uiState.first { it.done != null }
        val draft = alice.messages().first { it.isNotEmpty() }.single()
        assertEquals(1, draft.attachmentCount)
        assertEquals("two", alice.message(draft.messageId)?.body)
    }

    /**
     * ⚠⚠ A whole body that is not on the content plane yet is read again while the conversation is
     * open: its arriving changes no row here, so nothing else would ask for it. Until then the
     * conversation shows the row's start, marked as a start.
     */
    @Test
    fun a_whole_body_not_published_yet_is_read_again_and_the_start_is_marked_until_then() = vmTest { vms ->
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        val aliceMail = alice.repository()
        val bobMail = bob.repository()
        val long = (1..900).joinToString("\n") { "Line $it of a long body." }
        val id = aliceMail.newDraftId()
        ok(aliceMail.saveDraft(id, listOf(bob.fingerprint), "Long", long))
        ok(aliceMail.send(id))
        ok(aliceMail.sync())
        ok(bobMail.sync())
        val threadId = bobMail.messages().first { it.isNotEmpty() }.single().threadId

        // The body reads as not here twice, as a piece not yet published does, then arrives. The
        // thread answers once: a body arriving changes no row, so no later answer prompts a read.
        var reads = 0
        val notYet = object : MailRepository by bobMail {
            override fun thread(threadId: String) = bobMail.thread(threadId).take(1)
            override suspend fun attachmentData(attachmentId: String): MailResult<ByteArray?> =
                if (++reads <= 2) MailResult.Success(null) else bobMail.attachmentData(attachmentId)
        }
        val conversation = vms.own(ConversationViewModel(notYet, threadId, MailFolder.INBOX))
        val start = conversation.uiState.first { state -> state.messages.any { !it.wholeBody } }.messages.single()
        assertNotNull(start.fullBodyId)
        assertTrue(long.startsWith(start.body) && start.body != long, "the row's start, marked as a start")

        val whole = conversation.uiState.first { it.messages.single().wholeBody }.messages.single()
        assertEquals(long, whole.body)
        assertEquals(3, reads, "read again until it arrived, and not after")
    }
}
