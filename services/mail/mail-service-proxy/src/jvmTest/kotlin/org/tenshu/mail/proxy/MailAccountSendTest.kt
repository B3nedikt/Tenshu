package org.tenshu.mail.proxy

import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetupTest
import jakarta.mail.Flags
import jakarta.mail.Folder
import jakarta.mail.Message
import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import java.util.Properties
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.mail.AddMailAccount
import org.tenshu.mail.MailAccount
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailOutboxEntry
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.MailService
import org.tenshu.mail.addMailAccount
import org.tenshu.mail.mirrorMailAccounts
import org.tenshu.mail.removeMailAccount
import org.tenshu.mail.saveMailDraft
import org.tenshu.mail.sendMailMessage
import org.tenshu.mail.setMailAccountSending
import org.tenshu.mail.proxy.impl.mailAccounts
import org.tenshu.mail.proxy.impl.outboxEntries
import org.tenshu.mail.proxy.imap.JvmImapConnector
import org.tenshu.mail.test.TestClock
import org.tenshu.mail.test.createMailProxy
import org.tenshu.mail.test.environmentFor
import org.tenshu.mail.test.mailMessages
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Mail sent from an account at another provider (`mail-private-email-service.md` §3.11 *Sending
 * from an account*), through GreenMail, a real SMTP and IMAP server in this JVM: the login device
 * sends what the outbox owes on its next run, keeps a copy in Sent, and reads that copy back as the
 * sent row it already has.
 */
class MailAccountSendTest {
    private lateinit var server: GreenMail
    private val password = "s3cret pass"

    @BeforeTest
    fun start() {
        server = GreenMail(arrayOf(ServerSetupTest.IMAP.dynamicPort(), ServerSetupTest.SMTP.dynamicPort()))
        server.start()
        server.setUser("ann@example.com", "ann", password)
        server.setUser("bob@example.org", "bob", "bob")
        server.setUser("carol@example.org", "carol", "carol")
        withFolder("ann", password, "Sent") { }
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

        /** Adds the account and its SMTP server; its id. */
        suspend fun add(sending: Boolean = true): String {
            val added = service().addMailAccount("ann@example.com", "127.0.0.1", server.imap.port, MailAccount.Security.NONE, "ann", password)
            assertEquals(AddMailAccount.Outcome.ADDED, outcome(added))
            val id = proxy.sessionContext.mailAccounts().single().accountId.get()
            if (sending) {
                val set = service().setMailAccountSending(id, "127.0.0.1", server.smtp.port, MailAccount.Security.NONE)
                assertEquals(AddMailAccount.Outcome.ADDED, outcome(set))
            }
            return id
        }

        suspend fun mirror() {
            assertTrue(service().mirrorMailAccounts() is TResult.Success<*>)
        }

        suspend fun send(id: String, accountId: String, subject: String, vararg recipients: MailParty, replyTo: String? = null) {
            val saved = service().saveMailDraft(id, recipients.toList(), subject, "Hello from Mail", fromAccountId = accountId, replyToMessageId = replyTo)
            assertTrue(saved is TResult.Success<*>, "saveMailDraft: $saved")
            val sent = service().sendMailMessage(id)
            assertTrue(sent is TResult.Success<*>, "sendMailMessage: $sent")
        }

        fun outbox(): List<MailOutboxEntry> = proxy.sessionContext.outboxEntries()
    }

    private fun outcome(result: TResult<*>): String? = ((result as? TResult.Success<*>)?.value as? TString)?.get()

    @Test
    fun aMessageFromTheAccountReachesEveryRecipient_andItsSentCopyIsTheSameRow() = runTest {
        val device = Device(backgroundScope)
        val accountId = device.add()
        device.mirror()

        device.send(
            "m-1", accountId, "Hi from Mail",
            MailParty(MailParty.Role.TO, address = "bob@example.org", displayName = "Bob"),
            MailParty(MailParty.Role.BCC, address = "carol@example.org"),
        )
        val row = device.proxy.mailMessages().single { it.messageId.get() == "m-1" }
        assertEquals(MailFolder.SENT, row.folder.get())
        assertEquals(MailSecurity.ofAccount(accountId), row.security.get())
        assertEquals(1, device.outbox().size, "sent on the next run, by the login device")

        device.mirror()
        assertTrue(device.outbox().isEmpty())
        val atBob = messagesOf("bob", "bob", "INBOX").single()
        assertEquals("Hi from Mail", atBob.subject)
        assertEquals("<${row.internetMessageId.get()}>", atBob.getHeader("Message-ID")!!.single())
        assertNull(atBob.getHeader("Bcc"), "a blind copy names nobody")
        assertEquals(1, messagesOf("carol", "carol", "INBOX").size)
        val sentCopy = messagesOf("ann", password, "Sent").single()
        assertTrue(sentCopy.flags.contains(Flags.Flag.SEEN))

        // The copy in Sent is read as the row that sent it, now and on every later run.
        device.mirror()
        device.mirror()
        val rows = device.proxy.mailMessages().filter { it.subject.get() == "Hi from Mail" }
        assertEquals(listOf("m-1"), rows.map { it.messageId.get() })
        assertEquals(1, messagesOf("bob", "bob", "INBOX").size, "never sent twice")
    }

    @Test
    fun anAnswerCarriesTheHeadersItsRecipientsThreadBy() = runTest {
        deliver("Question", "<question-1@example.org>")
        val device = Device(backgroundScope)
        val accountId = device.add()
        device.mirror()
        val question = device.proxy.mailMessages().single { it.subject.get() == "Question" }

        device.send("m-2", accountId, "Re: Question", MailParty(MailParty.Role.TO, address = "bob@example.org"), replyTo = question.messageId.get())
        device.mirror()

        val answer = messagesOf("bob", "bob", "INBOX").single { it.subject == "Re: Question" }
        assertEquals("<question-1@example.org>", answer.getHeader("In-Reply-To")!!.single())
        assertTrue(answer.getHeader("References")!!.single().contains("<question-1@example.org>"))
    }

    @Test
    fun anAccountThatCannotSendIsRefusedAsTheSender() = runTest {
        val device = Device(backgroundScope)
        val accountId = device.add(sending = false)

        val saved = device.service().saveMailDraft(
            "m-3", listOf(MailParty(MailParty.Role.TO, address = "bob@example.org")), "x", "y", fromAccountId = accountId,
        )
        assertTrue(saved is TResult.Failure<*>, "$saved")
        assertTrue(device.proxy.mailMessages().none { it.messageId.get() == "m-3" })
    }

    @Test
    fun aWrongSmtpPasswordIsSaidAndNothingIsWritten() = runTest {
        val device = Device(backgroundScope)
        val accountId = device.add(sending = false)
        server.getUserManager().getUser("ann").password = "changed"

        val set = device.service().setMailAccountSending(accountId, "127.0.0.1", server.smtp.port, MailAccount.Security.NONE)
        assertEquals(AddMailAccount.Outcome.AUTH_FAILED, outcome(set))
        assertFalse(device.proxy.sessionContext.mailAccounts().single().canSend)
    }

    @Test
    fun removingTheAccountFailsWhatItStillOwed() = runTest {
        val device = Device(backgroundScope)
        val accountId = device.add()
        device.send("m-4", accountId, "Never sent", MailParty(MailParty.Role.TO, address = "bob@example.org"))

        device.service().removeMailAccount(accountId)
        device.mirror()

        val entry = device.outbox().single()
        assertEquals(MailOutboxEntry.State.FAILED, entry.state.get())
        assertEquals(MailOutboxEntry.Failure.NO_ACCOUNT, entry.failure.get())
        assertTrue(messagesOf("bob", "bob", "INBOX").isEmpty())
    }

    @Test
    fun aRecipientWithoutAnAddressIsRefusedNotDropped() = runTest {
        val device = Device(backgroundScope)
        val accountId = device.add()
        device.service().saveMailDraft("m-5", listOf(MailParty(MailParty.Role.TO, fingerprint = "a".repeat(64))), "x", "y", fromAccountId = accountId)

        assertTrue(device.service().sendMailMessage("m-5") is TResult.Failure<*>)
        assertTrue(device.outbox().isEmpty())
    }

    private fun deliver(subject: String, messageId: String) {
        val raw = "From: Bob <bob@example.org>\r\nTo: ann@example.com\r\nSubject: $subject\r\n" +
            "Date: Thu, 10 Dec 2026 17:53:58 +0100\r\nMessage-ID: $messageId\r\n" +
            "Content-Type: text/plain; charset=UTF-8\r\n\r\nbody\r\n"
        server.getUserManager().getUser("ann").deliver(MimeMessage(Session.getInstance(Properties()), raw.byteInputStream()))
    }

    /** Each message's subject, headers and flags, read while the folder is open. */
    private class Seen(val subject: String, val flags: Flags, private val headers: Map<String, List<String>>) {
        fun getHeader(name: String): List<String>? = headers[name.lowercase()]
    }

    private fun messagesOf(user: String, secret: String, folder: String): List<Seen> = withFolder(user, secret, folder) { open ->
        open.messages.map { m: Message ->
            val headers = mutableMapOf<String, MutableList<String>>()
            for (h in m.allHeaders) headers.getOrPut(h.name.lowercase()) { mutableListOf() } += h.value
            Seen(m.subject, m.flags, headers)
        }
    }

    private fun <T> withFolder(user: String, secret: String, name: String, block: (Folder) -> T): T {
        val store = Session.getInstance(Properties()).getStore("imap")
        store.connect("127.0.0.1", server.imap.port, user, secret)
        try {
            val folder = store.getFolder(name)
            if (!folder.exists()) folder.create(Folder.HOLDS_MESSAGES)
            folder.open(Folder.READ_ONLY)
            try {
                return block(folder)
            } finally {
                folder.close(false)
            }
        } finally {
            store.close()
        }
    }
}
