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
import org.tenshu.core.TString
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.mail.AddMailAccount
import org.tenshu.mail.MailAccount
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.MailService
import org.tenshu.mail.addMailAccount
import org.tenshu.mail.mirrorMailAccounts
import org.tenshu.mail.removeMailAccount
import org.tenshu.mail.setMailMessageRead
import org.tenshu.mail.proxy.impl.MailAccountLogins
import org.tenshu.mail.proxy.impl.labelEntry
import org.tenshu.mail.proxy.impl.mailAccountDataId
import org.tenshu.mail.proxy.impl.mailAccounts
import org.tenshu.mail.proxy.imap.JvmImapConnector
import org.tenshu.mail.test.TestClock
import org.tenshu.mail.test.createMailProxy
import org.tenshu.mail.test.environmentFor
import org.tenshu.mail.test.mailMessages
import java.io.ByteArrayInputStream
import java.util.Date
import java.util.Properties
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Accounts at other providers, end to end (`mail-private-email-service.md` §3.11 *Accounts and the
 * one-way mirror*): the operations through a proxy session, against GreenMail, a real IMAP server in
 * this JVM. A Jakarta Mail client stands for the user's other mail apps, changing the server.
 */
class MailAccountMirrorTest {
    private lateinit var server: GreenMail
    private lateinit var user: com.icegreen.greenmail.user.GreenMailUser
    private val password = "s3cret pass"

    @BeforeTest
    fun start() {
        server = GreenMail(ServerSetupTest.IMAP.dynamicPort())
        server.start()
        user = server.setUser("ann@example.com", "ann", password)
    }

    @AfterTest
    fun stop() {
        server.stop()
    }

    private inner class Device(scope: CoroutineScope, val deviceId: String = "device-a", limits: MailAccountComponents.Limits = MailAccountComponents.Limits()) {
        val secrets = InMemorySecureStorageDelegate()
        val files = InMemoryFileDatabase()
        val clock = TestClock(System.currentTimeMillis())
        val proxy: TestProxy = createMailProxy(
            coroutineScope = scope,
            clock = clock,
            attachments = MailAttachmentStore(fileDatabase = files),
            accounts = MailAccountComponents(
                connector = JvmImapConnector(),
                secrets = secrets,
                deviceId = { deviceId },
                gate = MailSyncGate(),
                limits = limits,
            ),
        )

        suspend fun service(): MailService = environmentFor(proxy).getService(MailService.ID)

        suspend fun add(pass: String = password): String {
            val result = service().addMailAccount("Ann@Example.com", "127.0.0.1", server.imap.port, MailAccount.Security.NONE, "ann", pass)
            assertTrue(result is TResult.Success<*>, "addMailAccount failed: $result")
            return (result.value as TString).get()
        }

        suspend fun mirror() {
            val result = service().mirrorMailAccounts()
            assertTrue(result is TResult.Success<*>, "mirrorMailAccounts failed: $result")
        }

        fun accounts(): List<MailAccount> = proxy.sessionContext.mailAccounts()

        fun mailBySubject(subject: String) = proxy.mailMessages().single { it.subject.get() == subject }
    }

    @Test
    fun aRefusedLoginSavesNothing() = runTest {
        val device = Device(backgroundScope)

        assertEquals(AddMailAccount.Outcome.AUTH_FAILED, device.add(pass = "wrong"))
        assertTrue(device.accounts().isEmpty())
        assertTrue(MailAccountLogins(device.secrets, device.files).held().isEmpty())
    }

    @Test
    fun aServerThatIsNotThereIsUnreachable() = runTest {
        val device = Device(backgroundScope)
        val port = server.imap.port
        server.stop()
        val result = device.service().addMailAccount("ann@example.com", "127.0.0.1", port, MailAccount.Security.NONE, "ann", password)

        assertEquals(AddMailAccount.Outcome.UNREACHABLE, ((result as TResult.Success<*>).value as TString).get())
        assertTrue(device.accounts().isEmpty())
    }

    @Test
    fun anAddedAccountKeepsItsPasswordOnlyOnTheDevice() = runTest {
        val device = Device(backgroundScope)

        assertEquals(AddMailAccount.Outcome.ADDED, device.add())

        val account = device.accounts().single()
        assertEquals("127.0.0.1", account.host.get())
        assertEquals("ann", account.username.get())
        assertEquals("device-a", account.loginDeviceId.get())
        // Nothing on the row is the password; the secret store holds it.
        val stored = listOf(account.address, account.host, account.security, account.username, account.loginDeviceId).map { it.get() }
        assertTrue(password !in stored)
        assertEquals(password, MailAccountLogins(device.secrets, device.files).password(account.accountId.get()))
    }

    @Test
    fun theInboxIsMirroredOnceAsTheAccountsMail() = runTest {
        deliver("Hello", "First message")
        deliver("Grüße", "Zweite Nachricht")
        val device = Device(backgroundScope)
        device.add()
        val accountId = device.accounts().single().accountId.get()

        device.mirror()
        device.mirror()

        val rows = device.proxy.mailMessages()
        assertEquals(setOf("Hello", "Grüße"), rows.map { it.subject.get() }.toSet(), "a repeated run writes the same rows")
        for (row in rows) {
            assertEquals(MailFolder.INBOX, row.folder.get())
            assertEquals(MailOrigin.RECEIVED, row.origin.get())
            assertEquals(MailSecurity.ofAccount(accountId), row.security.get())
            assertEquals("ann@example.com", row.identity.get())
            assertFalse(row.read.get())
        }
        assertTrue(serverMessages("INBOX").none { it.contains(Flags.Flag.SEEN) }, "mirroring leaves the server's mail unread")
    }

    @Test
    fun sentMailIsTheUsersOwnInSent() = runTest {
        append("Sent", "My reply", seen = false)
        val device = Device(backgroundScope)
        device.add()

        device.mirror()

        val row = device.mailBySubject("My reply")
        assertEquals(MailFolder.SENT, row.folder.get())
        assertEquals(MailOrigin.OWN, row.origin.get())
        assertTrue(row.read.get())
        assertTrue(row.sentAtEpochMs.get() > 0, "sent, so never an editable draft")
    }

    @Test
    fun draftsAreNotMirrored() = runTest {
        append("Drafts", "Half written", seen = false)
        val device = Device(backgroundScope)
        device.add()

        device.mirror()

        assertTrue(device.proxy.mailMessages().none { it.subject.get() == "Half written" })
    }

    @Test
    fun newMailArrivesOnTheNextRun() = runTest {
        deliver("Old", "before")
        val device = Device(backgroundScope)
        device.add()
        device.mirror()

        deliver("New", "after")
        device.mirror()

        assertEquals(setOf("Old", "New"), device.proxy.mailMessages().map { it.subject.get() }.toSet())
    }

    @Test
    fun aChangeOnTheServerIsCopied_butAnUnchangedServerDoesNotUndoMail() = runTest {
        deliver("Flag me", "body")
        val device = Device(backgroundScope)
        device.add()
        device.mirror()
        val messageId = device.mailBySubject("Flag me").messageId.get()

        setServerFlags("INBOX", "Flag me", seen = true, flagged = true)
        device.mirror()
        assertTrue(device.mailBySubject("Flag me").read.get())
        assertEquals(true, device.proxy.sessionContext.labelEntry(messageId, MailLabel.STARRED)?.applied?.get())

        // Marked unread in Mail; the server has not changed since, so the next run leaves it.
        device.service().setMailMessageRead(listOf(messageId), read = false)
        device.mirror()
        assertFalse(device.mailBySubject("Flag me").read.get())
    }

    @Test
    fun aLargeMailboxFillsInOverRuns_newestFirst() = runTest {
        for (i in 1..3) deliver("Message $i", "body $i")
        val device = Device(backgroundScope, limits = MailAccountComponents.Limits(messagesPerRun = 1))
        device.add()

        device.mirror()
        assertEquals(listOf("Message 3"), device.proxy.mailMessages().map { it.subject.get() })
        device.mirror()
        device.mirror()
        assertEquals(setOf("Message 1", "Message 2", "Message 3"), device.proxy.mailMessages().map { it.subject.get() }.toSet())
    }

    @Test
    fun mailDeletedOnTheServerGoesFromMail() = runTest {
        deliver("Keep", "body")
        deliver("Delete me", "body")
        val device = Device(backgroundScope)
        device.add()
        device.mirror()

        expunge("INBOX", "Delete me")
        device.mirror()

        assertEquals(listOf("Keep"), device.proxy.mailMessages().map { it.subject.get() })
    }

    @Test
    fun mailMovedOnTheServerIsOneMessage_inItsNewFolder() = runTest {
        deliver("Move me", "body")
        val device = Device(backgroundScope)
        device.add()
        device.mirror()

        move("INBOX", "Projects", "Move me")
        device.mirror()

        val rows = device.proxy.mailMessages().filter { it.subject.get() == "Move me" }
        assertEquals(listOf(MailFolder.ARCHIVE), rows.map { it.folder.get() })
    }

    @Test
    fun nothingIsTakenOut_byARunThatDidNotReachTheNewMail() = runTest {
        deliver("Old one", "body")
        deliver("Old two", "body")
        val device = Device(backgroundScope, limits = MailAccountComponents.Limits(messagesPerRun = 1))
        device.add()
        device.mirror()
        device.mirror()

        // Moved to a mailbox this run has no budget left to read: the old row must wait for it.
        move("INBOX", "Projects", "Old two")
        deliver("New", "body")
        device.mirror()
        assertEquals(1, device.proxy.mailMessages().count { it.subject.get() == "Old two" })

        repeat(3) { device.mirror() }
        assertEquals(listOf(MailFolder.ARCHIVE), device.proxy.mailMessages().filter { it.subject.get() == "Old two" }.map { it.folder.get() })
        assertEquals(setOf("Old one", "Old two", "New"), device.proxy.mailMessages().map { it.subject.get() }.toSet())
    }

    @Test
    fun aMassDeletionOnTheServerLeavesMailAFewAtATime() = runTest {
        for (i in 1..3) deliver("Message $i", "body")
        val device = Device(backgroundScope, limits = MailAccountComponents.Limits(deletionsPerRun = 2))
        device.add()
        device.mirror()

        for (i in 1..3) expunge("INBOX", "Message $i")
        device.mirror()
        assertEquals(1, device.proxy.mailMessages().size)
        device.mirror()
        assertTrue(device.proxy.mailMessages().isEmpty())
    }

    @Test
    fun onlyTheDeviceHoldingTheLoginMirrors() = runTest {
        deliver("Hello", "body")
        val holder = Device(backgroundScope, deviceId = "device-a")
        holder.add()
        val other = Device(backgroundScope, deviceId = "device-b")
        // The row as it reaches another device through the realm; that device has no password.
        other.proxy.sessionContext.saveData(holder.accounts().single())

        other.mirror()

        assertTrue(other.proxy.mailMessages().isEmpty())
    }

    @Test
    fun removingAnAccountKeepsItsMailInArchive_andForgetsTheLogin() = runTest {
        deliver("Keep me", "body")
        val device = Device(backgroundScope)
        device.add()
        device.mirror()
        val accountId = device.accounts().single().accountId.get()

        device.service().removeMailAccount(accountId)

        assertTrue(device.accounts().isEmpty())
        assertNull(MailAccountLogins(device.secrets, device.files).password(accountId))
        assertEquals(MailFolder.ARCHIVE, device.mailBySubject("Keep me").folder.get())
        deliver("After removal", "body")
        device.mirror()
        assertTrue(device.proxy.mailMessages().none { it.subject.get() == "After removal" })
    }

    @Test
    fun anAccountRemovedOnAnotherDevice_isArchivedAndForgottenWhereTheLoginIs() = runTest {
        deliver("Keep me", "body")
        val device = Device(backgroundScope)
        device.add()
        device.mirror()
        val accountId = device.accounts().single().accountId.get()

        // The row's deletion, as it arrives from the device the user removed the account on.
        device.proxy.sessionContext.deleteData(device.proxy.sessionContext.mailAccountDataId(accountId))
        device.mirror()

        assertNull(MailAccountLogins(device.secrets, device.files).password(accountId))
        assertEquals(MailFolder.ARCHIVE, device.mailBySubject("Keep me").folder.get())
    }

    @Test
    fun aLoginLeavesTheDeviceWhenTheAccountIsAddedOnAnother() = runTest {
        val device = Device(backgroundScope)
        device.add()
        val row = device.accounts().single()
        val accountId = row.accountId.get()

        // Added again on device B: the same row, now naming B as the one holding the login.
        device.proxy.sessionContext.saveData(
            MailAccount.create(
                device.proxy.sessionContext.context, accountId, row.address.get(), row.host.get(), row.port.get().toInt(),
                row.security.get(), row.username.get(), "device-b", row.createdAtEpochMs.get(),
            )
        )
        device.mirror()

        assertNull(MailAccountLogins(device.secrets, device.files).password(accountId))
        assertEquals(1, device.accounts().size, "the account itself stays")
    }

    @Test
    fun aHostWithoutAConnectorSaysItCannot() = runTest {
        val proxy = createMailProxy(coroutineScope = backgroundScope)
        val result = environmentFor(proxy).getService<MailService>(MailService.ID)
            .addMailAccount("ann@example.com", "127.0.0.1", server.imap.port, MailAccount.Security.NONE, "ann", password)

        assertEquals(AddMailAccount.Outcome.NOT_SUPPORTED, ((result as TResult.Success<*>).value as TString).get())
    }

    // ── the server, as the user's other mail apps change it ─────────────────────────────

    private fun message(subject: String, body: String): MimeMessage {
        val encoded = java.util.Base64.getEncoder().encodeToString(subject.toByteArray())
        val raw = "From: Bob <bob@example.org>\r\nTo: ann@example.com\r\nSubject: =?UTF-8?B?$encoded?=\r\n" +
            "Date: Thu, 10 Dec 2026 17:53:58 +0100\r\nMessage-ID: <${subject.hashCode()}@example.org>\r\n" +
            "MIME-Version: 1.0\r\nContent-Type: text/plain; charset=UTF-8\r\nContent-Transfer-Encoding: 8bit\r\n\r\n$body\r\n"
        return MimeMessage(Session.getInstance(Properties()), ByteArrayInputStream(raw.toByteArray()))
    }

    private fun deliver(subject: String, body: String) {
        user.deliver(message(subject, body))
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

    private fun append(folder: String, subject: String, seen: Boolean) = withFolder(folder) {
        val message = message(subject, "body")
        message.setFlag(Flags.Flag.SEEN, seen)
        message.sentDate = Date()
        it.appendMessages(arrayOf(message))
    }

    private fun setServerFlags(folder: String, subject: String, seen: Boolean, flagged: Boolean) = withFolder(folder) {
        val message = it.messages.single { m -> m.subject == subject }
        message.setFlag(Flags.Flag.SEEN, seen)
        message.setFlag(Flags.Flag.FLAGGED, flagged)
    }

    private fun expunge(folder: String, subject: String) = withFolder(folder) {
        it.messages.single { m -> m.subject == subject }.setFlag(Flags.Flag.DELETED, true)
        it.expunge()
    }

    private fun move(from: String, to: String, subject: String) {
        withFolder(to) { }
        withFolder(from) {
            val message = it.messages.single { m -> m.subject == subject }
            it.copyMessages(arrayOf(message), it.store.getFolder(to))
            message.setFlag(Flags.Flag.DELETED, true)
            it.expunge()
        }
    }

    private fun serverMessages(folder: String): List<Flags> = withFolder(folder) { it.messages.map { m -> m.flags } }
}
