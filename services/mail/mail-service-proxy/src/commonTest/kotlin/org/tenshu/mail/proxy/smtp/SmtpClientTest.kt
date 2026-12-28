package org.tenshu.mail.proxy.smtp

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.tenshu.mail.proxy.imap.ImapSecurity
import org.tenshu.mail.proxy.imap.ImapTransport

/**
 * [SmtpClient] against a scripted server: its replies are fixed up front, and what the client sends
 * is recorded (`mail-private-email-service.md` §3.11 *Sending from an account*).
 */
class SmtpClientTest {
    private val greeting = "220 smtp.example.com ESMTP"
    private val hello = arrayOf("250-smtp.example.com", "250-SIZE 100000", "250 AUTH PLAIN LOGIN")

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun signsInWithAuthPlainAndSendsToEveryRecipient() = runTest {
        val server = ScriptedSmtp(
            greeting, *hello,
            "235 ok",
            "250 sender ok", "250 bob ok", "250 carol ok", "354 go ahead", "250 queued",
            "221 bye",
        )
        val client = server.client()
        client.login("ann@example.com", "secret")
        val message = "Subject: Hi\r\n\r\nHello\r\n".encodeToByteArray()
        client.send("ann@example.com", listOf("bob@example.org", "carol@example.org"), message)
        client.quit()

        assertEquals(
            listOf(
                "EHLO [127.0.0.1]",
                "AUTH PLAIN ${Base64.encode("\u0000ann@example.com\u0000secret".encodeToByteArray())}",
                "MAIL FROM:<ann@example.com> SIZE=${message.size}",
                "RCPT TO:<bob@example.org>",
                "RCPT TO:<carol@example.org>",
                "DATA",
                "Subject: Hi",
                "Hello",
                ".",
                "QUIT",
            ),
            server.sentLines,
        )
        assertTrue(server.closed)
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun withOnlyAuthLoginTheNameAndPasswordFollowTheirPrompts() = runTest {
        val server = ScriptedSmtp(greeting, "250-smtp.example.com", "250 AUTH LOGIN", "334 VXNlcm5hbWU6", "334 UGFzc3dvcmQ6", "235 ok")
        server.client().login("ann", "pw")

        assertEquals(
            listOf("EHLO [127.0.0.1]", "AUTH LOGIN", Base64.encode("ann".encodeToByteArray()), Base64.encode("pw".encodeToByteArray())),
            server.sentLines,
        )
    }

    @Test
    fun aRefusedLoginIsAuthFailed() = runTest {
        val server = ScriptedSmtp(greeting, *hello, "535 5.7.8 Username and Password not accepted")
        val error = assertFailsWith<SmtpException> { server.client().login("ann", "wrong") }

        assertEquals(SmtpException.Reason.AUTH_FAILED, error.reason)
        assertEquals(535, error.replyCode)
    }

    @Test
    fun startTlsComesBeforeTheLoginAndForgetsWhatThePlainStreamSaid() = runTest {
        // ⚠ The plain stream carries a forged "235" after the STARTTLS answer; it must not be read
        // as the protected server's reply.
        val server = ScriptedSmtp(greeting, "250-smtp.example.com", "250 STARTTLS", "220 ready for TLS", "235 forged")
        server.afterTls("250-smtp.example.com", "250 AUTH PLAIN", "535 no")
        val client = server.client(ImapSecurity.STARTTLS)

        assertTrue(server.tlsStarted)
        assertTrue(client.has("AUTH"), "the extensions are the protected server's")
        assertFailsWith<SmtpException> { client.login("ann", "pw") }
        assertEquals(listOf("EHLO [127.0.0.1]", "STARTTLS", "EHLO [127.0.0.1]"), server.sentLines.take(3))
    }

    @Test
    fun noStartTlsOfferedMeansNoPasswordSent() = runTest {
        val server = ScriptedSmtp(greeting, "250-smtp.example.com", "250 AUTH PLAIN")
        val error = assertFailsWith<SmtpException> { server.client(ImapSecurity.STARTTLS) }

        assertEquals(SmtpException.Reason.INSECURE, error.reason)
        assertEquals(listOf("EHLO [127.0.0.1]"), server.sentLines)
        assertTrue(server.closed)
    }

    @Test
    fun aRefusedRecipientSendsToNobody() = runTest {
        val server = ScriptedSmtp(greeting, *hello, "250 sender ok", "250 bob ok", "550 5.1.1 no such user", "250 reset")
        val client = server.client()
        val error = assertFailsWith<SmtpException> {
            client.send("ann@example.com", listOf("bob@example.org", "nobody@example.org"), "Subject: x\r\n\r\ny\r\n".encodeToByteArray())
        }

        assertEquals(SmtpException.Reason.REFUSED, error.reason)
        assertEquals("RSET", server.sentLines.last())
        assertFalse("DATA" in server.sentLines, "nothing was handed over")
    }

    @Test
    fun aSessionThatEndsAfterTheMessageIsAnUnknownOutcome_notAFailure() = runTest {
        // The script ends after "354": the server never says whether it took the message.
        val server = ScriptedSmtp(greeting, *hello, "250 sender ok", "250 bob ok", "354 go ahead")
        val error = assertFailsWith<SmtpException> {
            server.client().send("ann@example.com", listOf("bob@example.org"), "Subject: x\r\n\r\ny\r\n".encodeToByteArray())
        }
        assertEquals(SmtpException.Reason.UNKNOWN, error.reason)
        assertTrue(server.closed)
    }

    @Test
    fun aTemporaryRefusalIsTemporary() = runTest {
        val server = ScriptedSmtp(greeting, *hello, "451 4.3.0 try later", "250 reset")
        val error = assertFailsWith<SmtpException> {
            server.client().send("ann@example.com", listOf("bob@example.org"), "x".encodeToByteArray())
        }
        assertEquals(SmtpException.Reason.TEMPORARY, error.reason)
    }

    @Test
    fun aMessageOverTheServersSizeIsNeverStarted() = runTest {
        val server = ScriptedSmtp(greeting, *hello)
        val error = assertFailsWith<SmtpException> {
            server.client().send("ann@example.com", listOf("bob@example.org"), ByteArray(100_001) { 'a'.code.toByte() })
        }
        assertEquals(SmtpException.Reason.TOO_LARGE, error.reason)
        assertEquals(listOf("EHLO [127.0.0.1]"), server.sentLines)
    }

    @Test
    fun anAddressThatWouldBreakTheCommandIsRefusedBeforeAnythingIsSent() = runTest {
        val server = ScriptedSmtp(greeting, *hello)
        for (bad in listOf("bob>@example.org", "bob @example.org", "a@b.org,c@d.org", "bob", "bob@", "\"bob\"@example.org")) {
            assertFalse(SmtpClient.isSendable(bad), bad)
        }
        assertFailsWith<SmtpException> { server.client().send("ann@example.com", listOf("x>@y.org"), "x".encodeToByteArray()) }
        assertEquals(listOf("EHLO [127.0.0.1]"), server.sentLines)
    }

    @Test
    fun dataDoublesALeadingDotAndEndsEveryLineWithCrLf() {
        val stuffed = SmtpClient.dotStuffed(".hidden\nline\r\n..two\rend".encodeToByteArray())
        assertContentEquals("..hidden\r\nline\r\n...two\r\nend\r\n.\r\n".encodeToByteArray(), stuffed)
        assertContentEquals("a\r\n.\r\n".encodeToByteArray(), SmtpClient.dotStuffed("a\r\n".encodeToByteArray()))
    }

    @Test
    fun aReplyWhoseLinesDisagreeIsAProtocolError() = runTest {
        val server = ScriptedSmtp(greeting, "250-smtp.example.com", "550 AUTH PLAIN")
        val error = assertFailsWith<SmtpException> { server.client() }
        assertEquals(SmtpException.Reason.PROTOCOL, error.reason)
        assertTrue(server.closed)
    }
}

private class ScriptedSmtp(vararg lines: String) {
    private var pending: ByteArray = lines.joinToString("") { "$it\r\n" }.encodeToByteArray()
    private var position = 0
    private var tlsLines: ByteArray? = null
    private val written = StringBuilder()
    var tlsStarted = false
        private set
    var closed = false
        private set

    val sentLines: List<String> get() = written.split("\r\n").filter { it.isNotEmpty() }

    fun afterTls(vararg lines: String) {
        tlsLines = lines.joinToString("") { "$it\r\n" }.encodeToByteArray()
    }

    suspend fun client(security: ImapSecurity = ImapSecurity.TLS): SmtpClient =
        SmtpClient.connect({ _, _, _ -> transport }, "smtp.example.com", 465, security)

    private val transport = object : ImapTransport {
        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (position >= pending.size) return -1
            // Small pieces, as over a network.
            val count = minOf(length, pending.size - position, 5)
            pending.copyInto(into, offset, position, position + count)
            position += count
            return count
        }

        override suspend fun write(bytes: ByteArray) {
            written.append(bytes.decodeToString())
        }

        override suspend fun startTls() {
            tlsStarted = true
            pending = tlsLines ?: ByteArray(0)
            position = 0
        }

        override fun close() {
            closed = true
        }
    }
}
