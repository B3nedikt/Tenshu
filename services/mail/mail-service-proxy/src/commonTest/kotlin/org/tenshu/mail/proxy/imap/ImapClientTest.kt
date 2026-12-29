package org.tenshu.mail.proxy.imap

import kotlinx.coroutines.test.runTest
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [ImapClient] against a scripted server: what the server sends is fixed up front (the client's
 * tags are numbered, so the replies can be), and what the client sends is recorded.
 */
class ImapClientTest {
    private val greeting = "* OK [CAPABILITY IMAP4rev1 AUTH=PLAIN SASL-IR] ready"

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun logsInWithAuthenticatePlainAndTakesTheNewCapabilities() = runTest {
        val server = ScriptedServer(
            greeting,
            "T1 OK [CAPABILITY IMAP4rev1 SPECIAL-USE X-GM-EXT-1] logged in",
        )
        val client = server.client()

        client.login("ann@example.com", "secret")

        val sent = server.sentLines.single()
        assertEquals("T1 AUTHENTICATE PLAIN ${Base64.encode("\u0000ann@example.com\u0000secret".encodeToByteArray())}", sent)
        assertTrue(client.has("SPECIAL-USE"))
        assertTrue(client.has("X-GM-EXT-1"))
        assertFalse(client.has("SASL-IR"), "the capabilities after login replace the greeting's")
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun withoutSaslIrTheCredentialsFollowTheContinuation() = runTest {
        val server = ScriptedServer(
            "* OK [CAPABILITY IMAP4rev1 AUTH=PLAIN] ready",
            "+ ",
            "T1 OK [CAPABILITY IMAP4rev1] logged in",
        )
        server.client().login("ann", "pw")

        assertEquals(listOf("T1 AUTHENTICATE PLAIN", Base64.encode("\u0000ann\u0000pw".encodeToByteArray())), server.sentLines)
    }

    @Test
    fun withoutAuthPlainLoginQuotesBothValues() = runTest {
        val server = ScriptedServer("* OK [CAPABILITY IMAP4rev1] ready", "T1 OK [CAPABILITY IMAP4rev1] in")
        server.client().login("ann", "pa\"ss\\word")

        assertEquals("T1 LOGIN \"ann\" \"pa\\\"ss\\\\word\"", server.sentLines.single())
    }

    @Test
    fun aRefusedLoginIsAuthFailedWithTheServersWords() = runTest {
        val server = ScriptedServer(greeting, "T1 NO [AUTHENTICATIONFAILED] Invalid credentials")
        val error = assertFailsWith<ImapException> { server.client().login("ann", "wrong") }

        assertEquals(ImapException.Reason.AUTH_FAILED, error.reason)
        assertEquals("Invalid credentials", error.message)
    }

    @Test
    fun noLoginWhereTheServerDisallowsIt() = runTest {
        val server = ScriptedServer("* OK [CAPABILITY IMAP4rev1 LOGINDISABLED] ready")
        val error = assertFailsWith<ImapException> { server.client().login("ann", "pw") }

        assertEquals(ImapException.Reason.INSECURE, error.reason)
        assertTrue(server.sentLines.isEmpty(), "the password is never sent")
    }

    @Test
    fun aLineBreakInAPasswordIsNeverSent() = runTest {
        val server = ScriptedServer(greeting)
        val error = assertFailsWith<ImapException> { server.client().login("ann", "pw\r\nT9 DELETE INBOX") }

        assertEquals(ImapException.Reason.AUTH_FAILED, error.reason)
        assertTrue(server.sentLines.isEmpty())
    }

    @Test
    fun preauthNeedsNoLogin() = runTest {
        val server = ScriptedServer("* PREAUTH [CAPABILITY IMAP4rev1] already in")
        val client = server.client()
        client.login("ann", "pw")

        assertTrue(client.authenticated)
        assertTrue(server.sentLines.isEmpty())
    }

    @Test
    fun startTlsUpgradesThenAsksForTheCapabilitiesAgain() = runTest {
        val server = ScriptedServer(
            "* OK [CAPABILITY IMAP4rev1 STARTTLS LOGINDISABLED] ready",
            "T1 OK begin TLS",
        )
        server.afterTls("* CAPABILITY IMAP4rev1 AUTH=PLAIN", "T2 OK done")
        val client = server.client(ImapSecurity.STARTTLS)

        assertTrue(server.tlsStarted)
        assertEquals(listOf("T1 STARTTLS", "T2 CAPABILITY"), server.sentLines)
        assertTrue(client.has("AUTH=PLAIN"))
        assertFalse(client.has("LOGINDISABLED"))
    }

    @Test
    fun noStartTlsOfferedIsRefusedNotDowngraded() = runTest {
        val server = ScriptedServer("* OK [CAPABILITY IMAP4rev1 AUTH=PLAIN] ready")
        val error = assertFailsWith<ImapException> { server.client(ImapSecurity.STARTTLS) }

        assertEquals(ImapException.Reason.INSECURE, error.reason)
        assertTrue(server.closed)
    }

    @Test
    fun bytesSentBeforeTlsBeganAreRefused() = runTest {
        // A man in the middle appends a response for the client to read as if it came over TLS.
        val server = ScriptedServer(
            "* OK [CAPABILITY IMAP4rev1 STARTTLS] ready",
            "T1 OK begin TLS\r\n* CAPABILITY IMAP4rev1 AUTH=PLAIN",
        )
        // In one read, as the injected bytes would arrive in the same packet.
        server.chunk = 4096
        val error = assertFailsWith<ImapException> { server.client(ImapSecurity.STARTTLS) }

        assertEquals(ImapException.Reason.INSECURE, error.reason)
        assertFalse(server.tlsStarted)
    }

    @Test
    fun listsMailboxesWithTheirRolesAndReadableNames() = runTest {
        val server = ScriptedServer(
            "* OK [CAPABILITY IMAP4rev1 SPECIAL-USE] ready",
            "* LIST (\\HasNoChildren) \"/\" INBOX",
            "* LIST (\\HasNoChildren \\Sent) \"/\" \"Sent Items\"",
            "* LIST (\\Noselect \\HasChildren) \"/\" \"[Gmail]\"",
            "* LIST (\\HasNoChildren \\Drafts) \"/\" \"Entw&APw-rfe\"",
            "* LIST (\\HasNoChildren) NIL {12}\r\nquoted \"one\"",
            "T1 OK done",
        )
        val mailboxes = server.client().listMailboxes()

        assertEquals("T1 LIST \"\" \"*\" RETURN (SPECIAL-USE)", server.sentLines.single())
        assertEquals(listOf("INBOX", "Sent Items", "[Gmail]", "Entw&APw-rfe", "quoted \"one\""), mailboxes.map { it.name })
        assertEquals(listOf("\\Inbox", "\\Sent", null, "\\Drafts", null), mailboxes.map { it.specialUse })
        assertEquals("Entwürfe", mailboxes[3].displayName)
        assertFalse(mailboxes[2].selectable)
        assertNull(mailboxes[4].delimiter)
    }

    @Test
    fun examineReadsWhatMakesUidsMeanOneMessage() = runTest {
        val server = ScriptedServer(
            greeting,
            "* FLAGS (\\Answered \\Flagged \\Deleted \\Seen \\Draft)",
            "* 172 EXISTS",
            "* OK [UIDVALIDITY 3857529045] UIDs valid",
            "* OK [UIDNEXT 4392] Predicted next UID",
            "* OK [HIGHESTMODSEQ 715194045007]",
            "T1 OK [READ-ONLY] EXAMINE completed",
        )
        val selected = server.client().examine("Sent Items")

        assertEquals("T1 EXAMINE \"Sent Items\"", server.sentLines.single())
        assertEquals(ImapSelected("Sent Items", 172, 3857529045, 4392, 715194045007), selected)
    }

    @Test
    fun aMailboxWithoutUidValidityIsRefused() = runTest {
        val server = ScriptedServer(greeting, "* 1 EXISTS", "T1 OK done")
        val error = assertFailsWith<ImapException> { server.client().examine("INBOX") }

        assertEquals(ImapException.Reason.PROTOCOL, error.reason)
    }

    @Test
    fun aMissingMailboxIsNo() = runTest {
        val server = ScriptedServer(greeting, "T1 NO [NONEXISTENT] Unknown Mailbox")
        val error = assertFailsWith<ImapException> { server.client().examine("Nope") }

        assertEquals(ImapException.Reason.NO, error.reason)
    }

    @Test
    fun summariesLeaveOutTheNewestMessageAStarRangeAlwaysNames() = runTest {
        val server = ScriptedServer(
            "* OK [CAPABILITY IMAP4rev1 X-GM-EXT-1] ready",
            "* 1 FETCH (UID 7 FLAGS (\\Seen) RFC822.SIZE 1200 INTERNALDATE \"17-Jul-1996 02:44:25 -0700\" " +
                "X-GM-MSGID 1278455344230334865 X-GM-LABELS (\\Inbox \"Work &- Life\"))",
            // A flag change the server reports on its own, for a message the client did not ask for.
            "* 3 FETCH (FLAGS (\\Flagged))",
            "T1 OK done",
        )
        val summaries = server.client().fetchSummaries(fromUid = 8)

        assertEquals("T1 UID FETCH 8:* (UID FLAGS RFC822.SIZE INTERNALDATE X-GM-MSGID X-GM-LABELS)", server.sentLines.single())
        assertTrue(summaries.isEmpty(), "UID 7 is below 8: the server named it only because of the star")
    }

    @Test
    fun summariesCarryFlagsSizeAndGmailsIds() = runTest {
        val server = ScriptedServer(
            "* OK [CAPABILITY IMAP4rev1 X-GM-EXT-1] ready",
            "* 2 FETCH (UID 12 FLAGS () RFC822.SIZE 99 INTERNALDATE \"01-Jan-2026 00:00:00 +0000\" X-GM-MSGID 2 X-GM-LABELS ())",
            "* 1 FETCH (UID 9 FLAGS (\\Seen \\Flagged \$Important) RFC822.SIZE 1200 INTERNALDATE \"17-Jul-1996 02:44:25 -0700\" " +
                "X-GM-MSGID 1278455344230334865 X-GM-LABELS (\\Inbox \"Work &- Life\"))",
            "T1 OK done",
        )
        val summaries = server.client().fetchSummaries(fromUid = 1)

        assertEquals(listOf(9L, 12L), summaries.map { it.uid })
        val first = summaries.first()
        assertTrue(first.seen)
        assertTrue(first.flagged)
        assertEquals(setOf("\\Seen", "\\Flagged", "\$Important"), first.flags)
        assertEquals(1200L, first.size)
        assertEquals("17-Jul-1996 02:44:25 -0700", first.internalDate)
        assertEquals("1278455344230334865", first.gmailMessageId)
        assertEquals(listOf("\\Inbox", "Work &- Life"), first.gmailLabels)
        assertFalse(summaries[1].seen)
    }

    @Test
    fun withoutGmailsExtensionNoGmailItemsAreAsked() = runTest {
        val server = ScriptedServer(greeting, "T1 OK done")
        server.client().fetchSummaries(fromUid = 1, toUid = 50)

        assertEquals("T1 UID FETCH 1:50 (UID FLAGS RFC822.SIZE INTERNALDATE)", server.sentLines.single())
    }

    @Test
    fun aMessagesBytesComeBackExactlyEvenWhenTheyLookLikeImap() = runTest {
        val message = "Subject: (not a list)\r\n\r\n* OK this line is mail\r\nT1 OK nor is this\r\n) { } \"\r\n"
        val server = ScriptedServer(
            greeting,
            "* 4 FETCH (UID 42 BODY[] {${message.encodeToByteArray().size}}\r\n$message)",
            "T1 OK done",
        )
        val bytes = server.client().fetchMessage(42)

        assertEquals("T1 UID FETCH 42 (UID BODY.PEEK[])", server.sentLines.single())
        assertContentEquals(message.encodeToByteArray(), bytes)
    }

    @Test
    fun aGoneMessageIsNull() = runTest {
        val server = ScriptedServer(greeting, "T1 OK done")

        assertNull(server.client().fetchMessage(42))
    }

    @Test
    fun aMessageOverTheLimitIsTooLarge() = runTest {
        val server = ScriptedServer(greeting, "* 1 FETCH (UID 1 BODY[] {1000}\r\n")
        val client = server.client(limits = ImapLimits(maxMessageBytes = 999, maxResponseBytes = 500))
        val error = assertFailsWith<ImapException> { client.fetchMessage(1) }

        assertEquals(ImapException.Reason.TOO_LARGE, error.reason)
    }

    @Test
    fun afterALimitTheSessionIsOverNotReadOn() = runTest {
        // The first message's body holds what would read as a reply to the next command.
        val forged = "* 9 FETCH (UID 2 BODY[] {6}\r\nforged)\r\nT2 OK done"
        val server = ScriptedServer(greeting, "* 1 FETCH (UID 1 BODY[] {${forged.length}}\r\n$forged")
        val client = server.client(limits = ImapLimits(maxMessageBytes = 10, maxResponseBytes = 60))
        assertFailsWith<ImapException> { client.fetchMessage(1) }

        assertTrue(server.closed)
        val next = assertFailsWith<ImapException> { client.fetchMessage(2) }
        assertEquals(ImapException.Reason.CLOSED, next.reason)
        assertEquals(1, server.sentLines.size, "nothing more is sent")
    }

    @Test
    fun literalsCountAgainstTheResponseAndOnlyOneMayBeMessageSized() = runTest {
        val big = "x".repeat(100)
        val server = ScriptedServer(greeting, "* 1 FETCH (UID 1 BODY[] {100}\r\n$big BODY[1] {100}\r\n$big)", "T1 OK done")
        val client = server.client(limits = ImapLimits(maxMessageBytes = 200, maxResponseBytes = 60))
        val error = assertFailsWith<ImapException> { client.fetchMessage(1) }

        assertEquals(ImapException.Reason.TOO_LARGE, error.reason)
    }

    @Test
    fun oneMessageSizedLiteralIsRead() = runTest {
        val body = "y".repeat(100)
        val server = ScriptedServer(greeting, "* 1 FETCH (UID 1 BODY[] {100}\r\n$body)", "T1 OK done")
        val client = server.client(limits = ImapLimits(maxMessageBytes = 200, maxResponseBytes = 60))

        assertContentEquals(body.encodeToByteArray(), client.fetchMessage(1))
    }

    @Test
    fun aResponseWithTooManyValuesIsRefused() = runTest {
        val server = ScriptedServer(greeting, "* SEARCH " + "1 ".repeat(200), "T1 OK done")
        val client = server.client(limits = ImapLimits(maxValuesPerResponse = 100))
        val error = assertFailsWith<ImapException> { client.listMailboxes() }

        assertEquals(ImapException.Reason.PROTOCOL, error.reason)
    }

    @Test
    fun repliesToOneCommandAreBoundedTogether() = runTest {
        val lines = (1..100).map { "* LIST () \"/\" box$it" }
        val server = ScriptedServer(greeting, *lines.toTypedArray(), "T1 OK done")
        val client = server.client(limits = ImapLimits(maxCommandBytes = 1000))
        val error = assertFailsWith<ImapException> { client.listMailboxes() }

        assertEquals(ImapException.Reason.PROTOCOL, error.reason)
        assertTrue(server.closed)
    }

    @Test
    fun aLoginBeforeTlsIsRefusedWhenTlsIsRequired() = runTest {
        // An attacker on the path rewrites the greeting so the client never logs in over TLS.
        val server = ScriptedServer("* PREAUTH [CAPABILITY IMAP4rev1 STARTTLS] in")
        val error = assertFailsWith<ImapException> { server.client(ImapSecurity.STARTTLS) }

        assertEquals(ImapException.Reason.INSECURE, error.reason)
        assertFalse(server.tlsStarted)
    }

    @Test
    fun aMessageReportedTwiceIsOneSummary() = runTest {
        val server = ScriptedServer(
            greeting,
            "* 1 FETCH (UID 9 FLAGS () RFC822.SIZE 50 INTERNALDATE \"01-Jan-2026 00:00:00 +0000\")",
            "* 1 FETCH (FLAGS (\\Seen) UID 9)",
            "T1 OK done",
        )
        val summary = server.client().fetchSummaries(fromUid = 1).single()

        assertTrue(summary.seen)
        assertEquals(50L, summary.size)
    }

    @Test
    fun aNonAsciiLoginGoesAsALiteralWhereTheServerTakesOne() = runTest {
        val server = ScriptedServer("* OK [CAPABILITY IMAP4rev1 LITERAL+] ready", "T1 OK [CAPABILITY IMAP4rev1] in")
        server.client().login("ann", "pässwört")

        assertEquals(listOf("T1 LOGIN \"ann\" {10+}", "pässwört"), server.sentLines)
    }

    @Test
    fun aResponseOverTheLimitIsRefused() = runTest {
        val server = ScriptedServer(greeting, "* SEARCH " + "1 ".repeat(1000), "T1 OK done")
        val client = server.client(limits = ImapLimits(maxResponseBytes = 500))
        val error = assertFailsWith<ImapException> { client.listMailboxes() }

        assertEquals(ImapException.Reason.PROTOCOL, error.reason)
    }

    @Test
    fun listsNestedTooDeepAreRefused() = runTest {
        val server = ScriptedServer(greeting, "* LIST " + "(".repeat(40) + ")".repeat(40) + " \"/\" x", "T1 OK done")
        val client = server.client(limits = ImapLimits(maxDepth = 32))
        val error = assertFailsWith<ImapException> { client.listMailboxes() }

        assertEquals(ImapException.Reason.PROTOCOL, error.reason)
    }

    @Test
    fun byeInTheMiddleOfACommandClosesTheSession() = runTest {
        val server = ScriptedServer(greeting, "* BYE Autologout; idle for too long")
        val client = server.client()
        val error = assertFailsWith<ImapException> { client.listMailboxes() }

        assertEquals(ImapException.Reason.CLOSED, error.reason)
        assertTrue(server.closed)
    }

    @Test
    fun aServerThatHangsUpIsClosed() = runTest {
        val server = ScriptedServer(greeting)
        val error = assertFailsWith<ImapException> { server.client().listMailboxes() }

        assertEquals(ImapException.Reason.CLOSED, error.reason)
    }

    @Test
    fun garbageIsAProtocolError() = runTest {
        val server = ScriptedServer(greeting, "T1 MAYBE")
        val error = assertFailsWith<ImapException> { server.client().listMailboxes() }

        assertEquals(ImapException.Reason.PROTOCOL, error.reason)
    }

    @Test
    fun mailboxNamesDecodeFromModifiedUtf7() {
        assertEquals("~peter/mail/台北/日本語", ImapMailboxNames.decode("~peter/mail/&U,BTFw-/&ZeVnLIqe-"))
        assertEquals("Tom & Jerry", ImapMailboxNames.decode("Tom &- Jerry"))
        assertEquals("plain", ImapMailboxNames.decode("plain"))
        // Malformed: shown as the server sent it.
        assertEquals("&U,BTF", ImapMailboxNames.decode("&U,BTF"))
        assertEquals("&!!-", ImapMailboxNames.decode("&!!-"))
    }

    @Test
    fun quotingRefusesLineBreaks() {
        assertEquals("\"a \\\"b\\\" \\\\c\"", ImapClient.quote("a \"b\" \\c"))
        assertFailsWith<ImapException> { ImapClient.quote("INBOX\r\nT2 DELETE x") }
    }
}

/**
 * A server whose replies are fixed: [lines] before TLS, the [afterTls] lines after. Each line gets
 * its `CRLF`; a line may hold more than one response, or a literal's bytes.
 */
private class ScriptedServer(vararg lines: String) {
    private var pending: ByteArray = lines.joinToString("") { "$it\r\n" }.encodeToByteArray()
    private var position = 0
    private var tlsLines: ByteArray? = null
    private val written = StringBuilder()
    var tlsStarted = false
        private set

    /** The most one read returns: small, so a response arrives in pieces as over a network. */
    var chunk = 7
    var closed = false
        private set

    val sentLines: List<String> get() = written.split("\r\n").filter { it.isNotEmpty() }

    fun afterTls(vararg lines: String) {
        tlsLines = lines.joinToString("") { "$it\r\n" }.encodeToByteArray()
    }

    suspend fun client(
        security: ImapSecurity = ImapSecurity.TLS,
        limits: ImapLimits = ImapLimits(),
    ): ImapClient = ImapClient.connect({ _, _, _ -> transport }, "imap.example.com", 993, security, limits)

    private val transport = object : ImapTransport {
        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (position >= pending.size) return -1
            val count = minOf(length, pending.size - position, chunk)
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
