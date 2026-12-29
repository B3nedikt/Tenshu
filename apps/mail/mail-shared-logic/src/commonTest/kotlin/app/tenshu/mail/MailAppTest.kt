package app.tenshu.mail

import app.tenshu.mail.model.MailThreads
import app.tenshu.mail.data.MailImportSource
import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.model.MailResult
import app.tenshu.mail.ui.ComposeDone
import app.tenshu.mail.ui.ComposeViewModel
import app.tenshu.mail.ui.ConversationViewModel
import app.tenshu.mail.ui.ImportNote
import app.tenshu.mail.ui.MailProblem
import app.tenshu.mail.ui.MailboxViewModel
import androidx.lifecycle.ViewModelStore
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.mail.MailBodyFormat
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel
import org.tenshu.mail.SetMailMessageRead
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

    /**
     * An imported message's image part reaches the app with the `Content-ID` its body names it by.
     * ⚠⚠ It is the one attachment: the source piece the import keeps beside it is never listed or counted.
     */
    @Test
    fun an_imported_image_part_keeps_its_content_id() = vmTest {
        val world = MailTestWorld(backgroundScope)
        val mail = world.user("ana").repository()
        val raw = listOf(
            "From: Bo <bo@example.com>", "Subject: Logo", "Message-ID: <logo-1@example.com>",
            "Content-Type: multipart/related; boundary=b", "", "--b", "Content-Type: text/html", "",
            "<p><img src=\"cid:logo@example.com\"></p>", "--b", "Content-Type: image/png",
            "Content-ID: <logo@example.com>", "Content-Transfer-Encoding: base64", "", "iVBORw==", "--b--", "",
        ).joinToString("\r\n").encodeToByteArray()
        ok(mail.importMessage(raw))

        val row = mail.messages().first { it.isNotEmpty() }.single()
        assertEquals(1, row.attachmentCount)
        val part = mail.thread(row.threadId).first { it.singleOrNull()?.attachments?.isNotEmpty() == true }.single().attachments.single()
        assertEquals("logo@example.com", part.inlineCid)
        assertContentEquals(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()), ok(mail.attachmentData(part.attachmentId)))
    }

    /**
     * A conversation and a single message are read by their own ids in the store: opening one
     * shows that conversation's messages and never another's.
     */
    @Test
    fun a_thread_and_a_message_read_only_their_own_rows() = vmTest {
        val world = MailTestWorld(backgroundScope)
        val mail = world.user("ana").repository()
        fun raw(subject: String, id: String) = listOf(
            "From: Bo <bo@example.com>", "Subject: $subject", "Message-ID: <$id@example.com>",
            "Content-Type: text/plain", "", "Body of $subject.", "",
        ).joinToString("\r\n").encodeToByteArray()
        ok(mail.importMessage(raw("Lunch", "lunch-1")))
        ok(mail.importMessage(raw("Rent", "rent-1")))

        val rows = mail.messages().first { it.size == 2 }
        val lunch = rows.single { it.subject == "Lunch" }
        val rent = rows.single { it.subject == "Rent" }
        assertTrue(lunch.threadId != rent.threadId, "two conversations")

        val thread = mail.thread(lunch.threadId).first { it.isNotEmpty() }
        assertEquals(listOf("Lunch"), thread.map { it.summary.subject })
        assertEquals("Rent", assertNotNull(mail.message(rent.messageId)).summary.subject)
        assertNull(mail.message("no-such-message"))
    }

    /**
     * The user's own addresses reach the import: mail from one is theirs, in Sent, and its row
     * names the people written to, never the user.
     */
    @Test
    fun mail_imported_from_the_users_own_address_is_theirs() = vmTest {
        val world = MailTestWorld(backgroundScope)
        val mail = world.user("ana").repository()
        val raw = "From: Ana <Ana@Example.org>\r\nTo: Bo <bo@example.com>\r\nSubject: Hi\r\n\r\nhello".encodeToByteArray()
        ok(mail.importMessage(raw, setOf("ana@example.org")))

        val row = mail.messages().first { it.isNotEmpty() }.single()
        assertTrue(row.own)
        assertEquals(MailFolder.SENT, row.folder)
        val listed = MailThreads.conversations(listOf(row), MailFolder.SENT).single()
        assertEquals(listOf("bo@example.com"), listed.participants.map { it.address })
    }

    /**
     * The open conversation's header names the people and never the user, by the list's rule; a
     * note to self names no one, for the screen to call "You". Each message keeps every party.
     */
    @Test
    fun the_conversation_header_leaves_out_the_users_own_addresses() = vmTest { vms ->
        val world = MailTestWorld(backgroundScope)
        val stored = world.user("ana").repository()
        val own = setOf("ana@example.org")
        val mail = object : MailRepository by stored {
            override fun ownAddresses() = kotlinx.coroutines.flow.flowOf(own)
        }
        ok(stored.importMessage("From: Ana <ana@example.org>\r\nTo: Bo <bo@example.com>\r\nCc: Ana <ana@example.org>\r\nSubject: Copy\r\n\r\nhello".encodeToByteArray(), own))
        ok(stored.importMessage("From: Ana <ana@example.org>\r\nTo: Ana <ana@example.org>\r\nSubject: Note\r\n\r\nmilk".encodeToByteArray(), own))
        val rows = stored.messages().first { it.size == 2 }
        fun opened(subject: String): ConversationViewModel {
            val row = rows.single { it.subject == subject }
            return vms.own(ConversationViewModel(mail, row.threadId, row.folder))
        }

        val copy = opened("Copy").uiState.first { it.messages.isNotEmpty() && it.ownAddresses.isNotEmpty() }
        assertEquals(listOf("bo@example.com"), copy.people.map { it.address })
        assertEquals(
            listOf("bo@example.com", "ana@example.org"),
            copy.messages.single().summary.recipients.map { it.address },
            "the message's own To and Cc lines lost the user",
        )

        val note = opened("Note").uiState.first { it.messages.isNotEmpty() && it.ownAddresses.isNotEmpty() }
        assertEquals(emptyList(), note.people)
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
        val rows = mailbox.rows(backgroundScope)
        assertTrue(rows.first { it.isNotEmpty() }.single().unread)
        assertEquals(1, mailbox.uiState.first { !it.loading }.folders.first { it.id == MailFolder.INBOX }.unread)

        val conversation = vms.own(ConversationViewModel(bobMail, threadId, MailFolder.INBOX))
        assertEquals("Hi", conversation.uiState.first { it.messages.isNotEmpty() }.subject)
        rows.first { it.singleOrNull()?.unread == false }

        val reply = assertNotNull(conversation.reply())
        assertEquals(listOf(alice.fingerprint), reply.recipients)
        assertEquals("Re: Hi", reply.subject)

        val composer = vms.own(ComposeViewModel(bobMail, reply = reply))
        composer.setBody("Got it.")
        composer.send()
        assertEquals(ComposeDone.SENT, composer.uiState.first { it.done != null || it.problem != null }.done)
        // Sent means queued; the screen starts the exchange that delivers it.
        ok(bobMail.sync())

        // Bob's Inbox row now stands for both messages, his own reply included.
        assertEquals(2, rows.first { it.singleOrNull()?.count == 2 }.single().count)

        // And for Alice the reply joins the conversation she started. Her clock moves first: each
        // user has one of their own, and the reply must not arrive at the instant she sent.
        alice.clock.nowEpochMs += 60_000
        ok(aliceMail.sync())
        val aliceInbox = vms.own(MailboxViewModel(aliceMail))
        val row = aliceInbox.rows(backgroundScope).first { it.isNotEmpty() }.single()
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
        val rows = mailbox.rows(backgroundScope)
        rows.first { it.singleOrNull()?.count == 2 }
        mailbox.archive(threadId)
        rows.first { it.isEmpty() }

        val folders = bobMail.messages().first { all -> all.any { it.folder == MailFolder.ARCHIVE } }.associate { it.messageId to it.folder }
        assertEquals(MailFolder.SENT, folders[replyId])
        assertEquals(setOf(MailFolder.ARCHIVE, MailFolder.SENT), folders.values.toSet())
    }

    /**
     * "Mark all as read" marks what the view's unread number counts and nothing else: Archive's
     * mail, not the Inbox's; then in Starred, the starred mail only.
     */
    @Test
    fun mark_all_as_read_marks_the_unread_mail_of_the_view_and_no_other() = vmTest { vms ->
        val world = MailTestWorld(backgroundScope)
        val mail = world.user("ana").repository()
        fun takeout(n: Int, labels: String, thread: Int = n) =
            "X-GM-THRID: $thread\r\nX-Gmail-Labels: $labels\r\nFrom: bo@example.com\r\nMessage-ID: <m$n@x>\r\nSubject: $n\r\n\r\n$n".encodeToByteArray()
        for (n in 1..3) ok(mail.importMessage(takeout(n, "Unread"), setOf("ana@example.org")))
        ok(mail.importMessage(takeout(4, "Opened"), setOf("ana@example.org")))
        ok(mail.importMessage(takeout(5, "Unread"), setOf("ana@example.org")))
        ok(mail.importMessage(takeout(6, "Unread"), setOf("ana@example.org")))
        ok(mail.importMessage(takeout(7, "Unread"), setOf("ana@example.org")))
        // One conversation in both folders: Archive's row borrows the Inbox half, which stays unread.
        ok(mail.importMessage(takeout(8, "Unread", thread = 1), setOf("ana@example.org")))
        // An import files nothing in the Inbox; two of the unread ones are moved there, and one
        // starred one to Trash, which a label view leaves out.
        val bySubject = mail.messages().first { it.size == 8 }.associate { it.subject to it.messageId }
        val inbox = listOf(bySubject.getValue("5"), bySubject.getValue("6"), bySubject.getValue("8"))
        val trashed = bySubject.getValue("7")
        ok(mail.move(inbox, MailFolder.INBOX))
        ok(mail.applyLabel(listOf(inbox[0], trashed), MailLabel.STARRED))
        ok(mail.move(listOf(trashed), MailFolder.TRASH))

        val mailbox = vms.own(MailboxViewModel(mail))
        mailbox.selectFolder(MailFolder.ARCHIVE)
        assertEquals(3, mailbox.uiState.first { !it.loading }.unreadInView)
        mailbox.markAllRead()
        mailbox.uiState.first { it.unreadInView == 0 }
        val afterArchive = mail.messages().first { rows -> rows.none { it.folder == MailFolder.ARCHIVE && !it.read } }
        assertTrue(afterArchive.filter { it.folder == MailFolder.INBOX }.none { it.read }, "marking Archive read marked the Inbox, or the Inbox half of its conversation")

        mailbox.selectLabel(MailLabel.STARRED)
        assertEquals(1, mailbox.uiState.first { it.label == MailLabel.STARRED }.unreadInView)
        mailbox.markAllRead()
        mailbox.uiState.first { it.unreadInView == 0 }
        val read = mail.messages().first { rows -> rows.single { it.messageId == inbox[0] }.read }.associate { it.messageId to it.read }
        assertEquals(false, read[inbox[1]], "marking Starred read marked an unstarred message")
        assertEquals(false, read[trashed], "marking Starred read marked a starred message in Trash")
        assertNull(mailbox.uiState.value.problem)
    }

    /**
     * Importing through the mailbox hands each message on with the scan's answer: Gmail labels for
     * a file Gmail wrote in English, none for one in another language.
     */
    @Test
    fun the_mailbox_asks_for_gmail_labels_only_for_a_file_in_english() = vmTest { vms ->
        val world = MailTestWorld(backgroundScope)
        val real = world.user("ana").repository()
        val asked = mutableListOf<Boolean>()
        val askedLock = Mutex()
        val mail = object : MailRepository by real {
            override suspend fun importMessage(bytes: ByteArray, ownAddresses: Set<String>, gmailLabels: Boolean, thunderbirdFlags: Int?): MailResult<Boolean> {
                askedLock.withLock { asked += gmailLabels }
                return MailResult.Success(true)
            }

            // The test world's preference service does not answer a one-shot read.
            override suspend fun readOwnAddresses(): Set<String> = emptySet()
        }
        fun file(vararg labels: String) = labels.withIndex().joinToString("") { (n, l) ->
            "From x Thu\nX-GM-THRID: $n\nX-Gmail-Labels: $l\nSubject: $n\n\n$n\n\n"
        }.encodeToByteArray()
        class Source(private val bytes: ByteArray) : MailImportSource {
            override suspend fun read(onChunk: suspend (chunk: ByteArray, length: Int) -> Unit) = onChunk(bytes, bytes.size)
        }
        val mailbox = vms.own(MailboxViewModel(mail))
        mailbox.uiState.first { !it.loading }

        mailbox.importMail(Source(file("Posteingang,Geöffnet,Reisen")))
        val german = mailbox.uiState.first { it.lastImport != null }
        assertEquals(listOf(false), askedLock.withLock { asked.toList() })
        assertEquals(ImportNote.LABELS_NOT_IMPORTED, german.importNote, "labels left out without a word")
        mailbox.dismissImport()
        mailbox.importMail(Source(file("Work", "Inbox,Opened,Trips")))
        val english = mailbox.uiState.first { it.lastImport != null }
        assertEquals(listOf(false, true, true), askedLock.withLock { asked.toList() })
        assertNull(english.importNote)
        mailbox.dismissImport()
        // A file with no Gmail labels at all has nothing to say about them.
        mailbox.importMail(Source("From x Thu\nSubject: s\n\nb\n\n".encodeToByteArray()))
        assertNull(mailbox.uiState.first { it.lastImport != null }.importNote)
    }

    /** More ids than one call takes go in several calls, and an id that is gone is passed over. */
    @Test
    fun marking_more_messages_than_one_call_takes_marks_every_one() = vmTest {
        val world = MailTestWorld(backgroundScope)
        val mail = world.user("ana").repository()
        for (n in 1..2) {
            ok(mail.importMessage("X-Gmail-Labels: Unread\r\nX-GM-THRID: $n\r\nMessage-ID: <m$n@x>\r\n\r\n$n".encodeToByteArray(), setOf("ana@example.org")))
        }
        val (first, last) = mail.messages().first { it.size == 2 }.map { it.messageId }
        val ids = listOf(first) + List(SetMailMessageRead.MAX_MESSAGE_IDS) { "gone-$it" } + last
        ok(mail.setRead(ids, true))
        assertTrue(mail.messages().first().all { it.read }, "a message past the first call was not marked")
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
    fun a_composer_cleared_before_its_autosave_still_saves_what_was_written() = vmTest { vms ->
        // The screen went away without a close (back out of the app, or a recreation): the autosave
        // is cancelled with the view model, so clearing it must save in its place.
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice").repository()
        val store = ViewModelStore()
        val composer = ComposeViewModel(alice, autosaveDelayMs = 3_600_000, flushScope = backgroundScope)
        store.put("composer", composer)
        composer.setBody("written just before leaving")

        store.clear()

        alice.messages().first { it.isNotEmpty() }
        assertEquals("written just before leaving", alice.message(composer.messageId)?.body)
    }

    @Test
    fun a_cleared_composer_nobody_wrote_in_leaves_no_draft() = vmTest { vms ->
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice").repository()
        val store = ViewModelStore()
        store.put("composer", ComposeViewModel(alice, autosaveDelayMs = 3_600_000, flushScope = backgroundScope))

        store.clear()
        // Lets a save the clear might have launched run before the check.
        advanceUntilIdle()

        assertTrue(alice.messages().first().isEmpty(), "clearing an untouched composer wrote a draft")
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
        val rows = mailbox.rows(backgroundScope).first { it.size == 2 }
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
