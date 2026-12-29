package org.tenshu.mail.proxy

import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetupTest
import jakarta.mail.Flags
import jakarta.mail.Folder
import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.core.TString
import org.tenshu.core.toTByteArray
import org.tenshu.mail.AddMailAccount
import org.tenshu.mail.MailAccount
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailService
import org.tenshu.mail.addMailAccount
import org.tenshu.mail.applyMailLabel
import org.tenshu.mail.deleteMailMessage
import org.tenshu.mail.importMailMessage
import org.tenshu.mail.mirrorMailAccounts
import org.tenshu.mail.moveMailMessage
import org.tenshu.mail.removeMailAccount
import org.tenshu.mail.removeMailLabel
import org.tenshu.mail.setMailMessageRead
import org.tenshu.mail.proxy.impl.labelEntry
import org.tenshu.mail.proxy.impl.mailAccountChanges
import org.tenshu.mail.proxy.impl.mailAccounts
import org.tenshu.mail.proxy.impl.MailAccountState
import org.tenshu.mail.proxy.imap.JvmImapConnector
import org.tenshu.mail.test.TestClock
import org.tenshu.mail.test.createMailProxy
import org.tenshu.mail.test.environmentFor
import org.tenshu.mail.test.mailMessages
import java.io.ByteArrayInputStream
import java.util.Properties
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Mail's own changes reach the account's server (`mail-private-email-service.md` §3.11 *Mail's
 * changes on the server*): read, starred, moved and deleted in Mail, made on GreenMail, a real IMAP
 * server in this JVM, by the device holding the login on its next run. A Jakarta Mail client looks
 * at the server as the user's other mail apps would.
 */
class MailAccountWriteBackTest {
    private lateinit var server: GreenMail
    private val password = "s3cret pass"

    @BeforeTest
    fun start() {
        server = GreenMail(ServerSetupTest.IMAP.dynamicPort())
        server.start()
        server.setUser("ann@example.com", "ann", password)
    }

    @AfterTest
    fun stop() {
        server.stop()
    }

    private inner class Device(scope: CoroutineScope) {
        val files = InMemoryFileDatabase()
        val proxy = createMailProxy(
            coroutineScope = scope,
            clock = TestClock(System.currentTimeMillis()),
            attachments = MailAttachmentStore(fileDatabase = files),
            accounts = MailAccountComponents(
                connector = JvmImapConnector(),
                secrets = InMemorySecureStorageDelegate(),
                deviceId = { "device-a" },
                gate = MailSyncGate(),
            ),
        )

        suspend fun service(): MailService = environmentFor(proxy).getService(MailService.ID)

        /** Adds the account; its id. */
        suspend fun add(): String {
            val result = service().addMailAccount("ann@example.com", "127.0.0.1", server.imap.port, MailAccount.Security.NONE, "ann", password)
            assertTrue(result is TResult.Success<*> && (result.value as TString).get() == AddMailAccount.Outcome.ADDED, "addMailAccount failed: $result")
            return proxy.sessionContext.mailAccounts().single().accountId.get()
        }

        suspend fun mirror() {
            assertTrue(service().mirrorMailAccounts() is TResult.Success<*>)
        }

        fun idOf(subject: String): String = proxy.mailMessages().single { it.subject.get() == subject }.messageId.get()

        fun folders(): Map<String, String> = proxy.mailMessages().associate { it.subject.get() to it.folder.get() }

        fun queued(): Int = proxy.sessionContext.mailAccountChanges().size
    }

    @Test
    fun readAndStarredInMail_reachTheServer_andBackAgain() = runTest {
        deliver("Hello")
        val device = Device(backgroundScope)
        device.add()
        device.mirror()
        val id = device.idOf("Hello")

        device.service().setMailMessageRead(listOf(id), read = true)
        device.service().applyMailLabel(id, MailLabel.STARRED)
        assertEquals(2, device.queued())
        device.mirror()
        assertEquals(0, device.queued())
        val flags = serverFlags("INBOX").single()
        assertTrue(flags.contains(Flags.Flag.SEEN) && flags.contains(Flags.Flag.FLAGGED))

        device.service().setMailMessageRead(listOf(id), read = false)
        device.service().removeMailLabel(id, MailLabel.STARRED)
        device.mirror()
        val cleared = serverFlags("INBOX").single()
        assertTrue(!cleared.contains(Flags.Flag.SEEN) && !cleared.contains(Flags.Flag.FLAGGED))
        // And the run after reads none of it as a change on the server.
        assertTrue(!device.proxy.mailMessages().single().read.get())
        assertEquals(false, device.proxy.sessionContext.labelEntry(id, MailLabel.STARRED)?.applied?.get())
    }

    @Test
    fun movedToArchiveInMail_movesOnTheServer_andKeepsItsRow() = runTest {
        deliver("Move me")
        createFolder("Archive")
        val device = Device(backgroundScope)
        device.add()
        device.mirror()
        val id = device.idOf("Move me")

        device.service().moveMailMessage(id, MailFolder.ARCHIVE)
        device.mirror()
        assertEquals(0, serverFlags("INBOX").size)
        assertEquals(1, serverFlags("Archive").size)

        // The message under its new UID is the same row: not fetched again, not taken out.
        device.mirror()
        assertEquals(listOf(id), device.proxy.mailMessages().map { it.messageId.get() })
        assertEquals(mapOf("Move me" to MailFolder.ARCHIVE), device.folders())
        // A change on the server there reaches the same row.
        setServerFlags("Archive", "Move me", seen = true, flagged = false)
        device.mirror()
        assertTrue(device.proxy.mailMessages().single().read.get())

        // And it moves back, from where it is now.
        device.service().moveMailMessage(id, MailFolder.INBOX)
        device.mirror()
        device.mirror()
        assertEquals(1, serverFlags("INBOX").size)
        assertEquals(0, serverFlags("Archive").size)
        assertEquals(listOf(id), device.proxy.mailMessages().map { it.messageId.get() })
        assertEquals(mapOf("Move me" to MailFolder.INBOX), device.folders())

        // Deleted on the server where it is now, the row goes.
        withFolder("INBOX") {
            it.messages.single().setFlag(Flags.Flag.DELETED, true)
            it.expunge()
        }
        device.mirror()
        assertEquals(emptyMap(), device.folders())
    }

    @Test
    fun aMoveIntoAMailboxNotMirroredYet_keepsItsRow() = runTest {
        deliver("Move me")
        val device = Device(backgroundScope)
        device.add()
        device.mirror()
        val id = device.idOf("Move me")

        createFolder("Archive")
        device.service().moveMailMessage(id, MailFolder.ARCHIVE)
        device.mirror()
        device.mirror()

        assertEquals(1, serverFlags("Archive").size)
        assertEquals(listOf(id), device.proxy.mailMessages().map { it.messageId.get() })
    }

    @Test
    fun aMailboxWhoseUidsChanged_isNotChanged_soNoOtherMessageIsDeleted() = runTest {
        deliver("Keep me")
        createFolder("Trash")
        val device = Device(backgroundScope)
        val accountId = device.add()
        device.mirror()

        // As if the Inbox were made again on the server: the state's UIDs name other messages now.
        val state = MailAccountState.load(device.files, accountId)
        val inbox = state.mailboxes.getValue("INBOX")
        state.mailboxes["INBOX"] = MailAccountState.Mailbox(inbox.uidValidity + 1, inbox.top, inbox.bottom, inbox.exists, inbox.seen, inbox.gmailIds)
        MailAccountState.save(device.files, accountId, state)
        val stale = org.tenshu.mail.common.accountMailMessageId(accountId, "INBOX", inbox.uidValidity + 1, inbox.seen.keys.single())
        // A delete of the message the stale state says that UID is.
        val session = device.proxy.sessionContext
        session.saveData(
            org.tenshu.mail.MailAccountChange.create(session.context, "00000000000000aa", accountId, org.tenshu.mail.MailAccountChange.Kind.DELETE, listOf(stale), "", 1L),
        )
        assertEquals(1, device.queued())
        device.mirror()

        assertEquals(0, device.queued())
        assertEquals(1, serverFlags("INBOX").size)
        assertEquals(0, serverFlags("Trash").size)
    }

    @Test
    fun deletedForGoodInMail_isDeletedOnTheServer() = runTest {
        deliver("Keep")
        deliver("Delete me")
        createFolder("Trash")
        val device = Device(backgroundScope)
        device.add()
        device.mirror()

        device.service().deleteMailMessage(device.idOf("Delete me"))
        device.mirror()
        device.mirror()

        assertEquals(1, serverFlags("INBOX").size)
        assertEquals(0, serverFlags("Trash").size)
        assertEquals(mapOf("Keep" to MailFolder.INBOX), device.folders())
    }

    @Test
    fun movedToTrashThenDeletedInMail_isDeletedFromTheServersTrash() = runTest {
        deliver("Bin me")
        createFolder("Trash")
        val device = Device(backgroundScope)
        device.add()
        device.mirror()
        val id = device.idOf("Bin me")

        device.service().moveMailMessage(id, MailFolder.TRASH)
        device.mirror()
        assertEquals(1, serverFlags("Trash").size)
        device.service().deleteMailMessage(id)
        device.mirror()
        device.mirror()

        assertEquals(0, serverFlags("INBOX").size)
        assertEquals(0, serverFlags("Trash").size)
        assertEquals(emptyMap(), device.folders())
    }

    @Test
    fun aMoveTheServerHasNoFolderFor_staysInMail_andChangesNothingThere() = runTest {
        deliver("Archive me")
        val device = Device(backgroundScope)
        device.add()
        device.mirror()
        val id = device.idOf("Archive me")

        device.service().moveMailMessage(id, MailFolder.ARCHIVE)
        device.mirror()
        device.mirror()

        assertEquals(0, device.queued())
        assertEquals(1, serverFlags("INBOX").size)
        assertEquals(mapOf("Archive me" to MailFolder.ARCHIVE), device.folders())
    }

    @Test
    fun whatTheMirrorCopiesFromTheServer_isNeverSentBack() = runTest {
        deliver("Flag me")
        val device = Device(backgroundScope)
        device.add()
        device.mirror()

        setServerFlags("INBOX", "Flag me", seen = true, flagged = true)
        device.mirror()

        assertTrue(device.proxy.mailMessages().single().read.get())
        assertEquals(0, device.queued())
    }

    @Test
    fun mailOutsideAnyAccount_queuesNothing_andARemovedAccountsChangesGo() = runTest {
        deliver("Hello")
        val device = Device(backgroundScope)
        val accountId = device.add()
        device.mirror()

        device.service().setMailMessageRead(listOf(device.idOf("Hello")), read = true)
        assertEquals(1, device.queued())
        // Mail of no account (an imported message, a Tenshu one) queues nothing.
        val raw = "From: Carl <carl@example.org>\r\nSubject: Imported\r\nMessage-ID: <imported@example.org>\r\n\r\nbody\r\n"
        assertTrue(device.service().importMailMessage(raw.encodeToByteArray().toTByteArray(device.proxy.tContext)) is TResult.Success<*>)
        device.service().setMailMessageRead(listOf(device.idOf("Imported")), read = false)
        device.service().moveMailMessage(device.idOf("Imported"), MailFolder.INBOX)
        assertEquals(1, device.queued())
        assertTrue(device.service().removeMailAccount(accountId) is TResult.Success<*>)
        assertEquals(0, device.queued())
    }

    // ── the server, as the user's other mail apps see it ────────────────────────────────

    private fun deliver(subject: String) {
        val raw = "From: Bob <bob@example.org>\r\nTo: ann@example.com\r\nSubject: $subject\r\n" +
            "Date: Thu, 10 Dec 2026 17:53:58 +0100\r\nMessage-ID: <${subject.hashCode()}@example.org>\r\n" +
            "Content-Type: text/plain; charset=UTF-8\r\n\r\nbody\r\n"
        server.getUserManager().getUser("ann").deliver(MimeMessage(Session.getInstance(Properties()), ByteArrayInputStream(raw.toByteArray())))
    }

    private fun <T> withFolder(name: String, block: (Folder) -> T): T {
        val store = Session.getInstance(Properties()).getStore("imap")
        store.connect("127.0.0.1", server.imap.port, "ann", password)
        try {
            val folder = store.getFolder(name)
            if (!folder.exists()) folder.create(Folder.HOLDS_MESSAGES)
            folder.open(Folder.READ_WRITE)
            try {
                return block(folder)
            } finally {
                folder.close(false)
            }
        } finally {
            store.close()
        }
    }

    private fun createFolder(name: String) = withFolder(name) { }

    private fun serverFlags(folder: String): List<Flags> = withFolder(folder) { it.messages.map { m -> m.flags } }

    private fun setServerFlags(folder: String, subject: String, seen: Boolean, flagged: Boolean) = withFolder(folder) {
        val message = it.messages.single { m -> m.subject == subject }
        message.setFlag(Flags.Flag.SEEN, seen)
        message.setFlag(Flags.Flag.FLAGGED, flagged)
    }
}
