package org.tenshu.mail.proxy.imap

import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetupTest
import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import kotlinx.coroutines.runBlocking
import org.tenshu.mail.mime.MailMime
import java.io.ByteArrayInputStream
import java.util.Properties
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [ImapClient] over [JvmImapConnector] against a real IMAP server (GreenMail) in this JVM, on a
 * loopback port without TLS ([ImapSecurity.NONE] is allowed there).
 */
class ImapClientServerTest {
    private lateinit var server: GreenMail
    private val connector = JvmImapConnector()

    @BeforeTest
    fun start() {
        server = GreenMail(ServerSetupTest.IMAP.dynamicPort())
        server.start()
        val user = server.setUser("ann@example.com", "ann", "s3cret \"quoted\"")
        user.deliver(message("First", "Hello\r\n"))
        user.deliver(message("Zweite Nachricht über Umlaute", "Grüße\r\n"))
    }

    @AfterTest
    fun stop() {
        server.stop()
    }

    @Test
    fun readsTheInboxWithoutMarkingAnythingRead() = runBlocking {
        val client = connect()
        client.login("ann", "s3cret \"quoted\"")

        val inbox = client.listMailboxes().single { it.specialUse == ImapMailbox.INBOX }
        val selected = client.examine(inbox.name)
        assertEquals(2, selected.exists)
        assertTrue(selected.uidValidity > 0)

        val summaries = client.fetchSummaries(fromUid = 1)
        assertEquals(2, summaries.size)
        assertTrue(summaries.none { it.seen })
        assertTrue(summaries.all { (it.size ?: 0) > 0 })

        val raw = assertNotNull(client.fetchMessage(summaries[1].uid))
        assertEquals("Zweite Nachricht über Umlaute", MailMime.read(raw).subject)
        assertEquals(raw.size.toLong(), summaries[1].size)

        assertTrue(client.fetchSummaries(fromUid = 1).none { it.seen }, "BODY.PEEK[] leaves the message unread")
        assertTrue(client.fetchSummaries(fromUid = summaries.last().uid + 1).isEmpty(), "nothing newer")
        client.logout()
    }

    @Test
    fun aWrongPasswordIsAuthFailed() = runBlocking {
        val client = connect()
        val error = assertFailsWith<ImapException> { client.login("ann", "wrong") }
        assertEquals(ImapException.Reason.AUTH_FAILED, error.reason)
        client.close()
    }

    @Test
    fun startTlsWithAnUntrustedCertificateIsRefusedNotContinuedInPlaintext() = runBlocking {
        // GreenMail offers STARTTLS with its own self-signed certificate, which nothing trusts.
        val error = assertFailsWith<ImapException> {
            ImapClient.connect(connector, "127.0.0.1", server.imap.port, ImapSecurity.STARTTLS)
        }
        assertEquals(ImapException.Reason.TLS, error.reason)
    }

    @Test
    fun plaintextToAnotherHostIsRefusedBeforeConnecting() = runBlocking {
        // TEST-NET-1 (RFC 5737): routable nowhere, and an IP needs no lookup.
        val error = assertFailsWith<ImapException> { connector.connect("192.0.2.1", 143, ImapSecurity.NONE) }
        assertEquals(ImapException.Reason.INSECURE, error.reason)
    }

    @Test
    fun aClosedPortIsUnreachable() = runBlocking {
        val port = server.imap.port
        server.stop()
        val error = assertFailsWith<ImapException> { connector.connect("127.0.0.1", port, ImapSecurity.NONE) }
        assertEquals(ImapException.Reason.UNREACHABLE, error.reason)
        assertFalse(error.message.isNullOrBlank())
    }

    private suspend fun connect() = ImapClient.connect(connector, "127.0.0.1", server.imap.port, ImapSecurity.NONE)

    private fun message(subject: String, body: String): MimeMessage {
        val raw = buildString {
            append("From: Bob <bob@example.org>\r\n")
            append("To: ann@example.com\r\n")
            append("Subject: =?UTF-8?B?${java.util.Base64.getEncoder().encodeToString(subject.toByteArray())}?=\r\n")
            append("Message-ID: <${subject.hashCode()}@example.org>\r\n")
            append("MIME-Version: 1.0\r\n")
            append("Content-Type: text/plain; charset=UTF-8\r\n")
            append("Content-Transfer-Encoding: 8bit\r\n\r\n")
            append(body)
        }
        return MimeMessage(Session.getInstance(Properties()), ByteArrayInputStream(raw.toByteArray()))
    }
}
