package org.tenshu.mail.edge

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.tenshu.mail.MailAttachment

/**
 * ⭐ Every reply of the edge's mapping (§3.10 *How a message passes the edge*, *M1b-2 as built*),
 * each reached over a real socket the way Postfix's proxy side reaches it, and the fact behind it:
 * what was staged and committed. The mail server and rspamd are fakes here, so each failure can be
 * reached; `MailEdgeEndToEndTest` runs the same session against the real mail server and
 * `PostfixContainerTest` through Postfix.
 */
class SmtpReplyMappingTest {

    private val ana = TestInbox.create()
    private val bob = TestInbox.create()
    private val registry = FakeRegistry().apply {
        put("ana@tenshu.example", ana)
        put("bob@tenshu.example", bob)
        put("postmaster@tenshu.example", bob)
    }
    private val committer = FakeCommitter()
    private val spam = FakeSpam()
    private val edges = ArrayList<TestEdge>()

    private fun edge(config: EdgeConfig = EdgeConfig(port = 0, domain = "tenshu.example", hostname = "mx.tenshu.example"), floodCap: FloodCap? = null): TestEdge =
        TestEdge(registry, committer, spam, config, floodCap ?: FloodCap(config.floodCapPerHour, config.floodCapBytesPerHour)).also { edges += it }

    @AfterTest
    fun close() = edges.forEach { it.close() }

    private fun line(reply: SmtpReply) = reply.line()

    @Test
    fun theGreetingAndEhlo_advertiseXforwardAndTheSizeLimit_andNoChunking() {
        val e = edge()
        SmtpTestClient("127.0.0.1", e.port).use { c ->
            assertEquals("220 mx.tenshu.example ESMTP", c.greeting)
            val ehlo = c.ehlo()
            assertEquals("250-mx.tenshu.example", ehlo.first())
            assertTrue("250-SIZE 26214400" in ehlo)
            assertTrue(ehlo.last().startsWith("250 XFORWARD NAME ADDR"), "XFORWARD is how the edge learns the real client")
            assertFalse(ehlo.any { "CHUNKING" in it || "PIPELINING" in it || "STARTTLS" in it || "SMTPUTF8" in it })
            assertEquals(line(Replies.OK), c.command("XFORWARD NAME=client.example ADDR=192.0.2.10 PORT=4711 HELO=client.example PROTO=ESMTP"))
        }
    }

    @Test
    fun aDeliveredMessage_is250_onlyAfterTheBatchCommit_andOpensToTheSameBytes() {
        val e = edge()
        val raw = testMessage(body = "Line one.\r\n.A line that starts with a dot.\r\n..two dots\r\n")
        e.client().use { c ->
            val replies = c.send("sender@internet.example", listOf("Ana@tenshu.example"), raw)
            assertEquals(listOf(line(Replies.SENDER_OK), line(Replies.RECIPIENT_OK), line(Replies.START_DATA), line(Replies.DELIVERED)), replies)
        }
        assertEquals(1, committer.batches.size)
        val (header, opened) = committer.opened(ana).single()
        assertContentEquals(raw, opened, "dot-unstuffed, byte for byte")
        assertEquals("Ana@tenshu.example", header.rcptTo, "RCPT TO as the sender gave it")
        assertEquals("ana@tenshu.example", header.registered)
        assertEquals("sender@internet.example", header.mailFrom)
        assertEquals("pass", header.dmarc)
        assertFalse(header.spam)
        assertEquals("192.0.2.10", spam.seen.single().clientAddress, "rspamd checks SPF against the client XFORWARD named")
    }

    @Test
    fun anUnknownRecipient_is550_5_1_1_inTheSession() {
        val e = edge()
        e.client().use { c ->
            c.command("MAIL FROM:<sender@internet.example>")
            assertEquals(line(Replies.UNKNOWN_RECIPIENT), c.command("RCPT TO:<nobody@tenshu.example>"))
            // A local part with nothing left once folded is no address here either.
            assertEquals(line(Replies.UNKNOWN_RECIPIENT), c.command("RCPT TO:<+tag@tenshu.example>"))
            assertEquals(line(Replies.NO_VALID_RECIPIENTS), c.command("DATA"))
        }
        assertTrue(committer.batches.isEmpty())
    }

    @Test
    fun anotherDomain_isRefusedAsRelaying_withoutAskingTheRegistry() {
        val e = edge()
        e.client().use { c ->
            c.command("MAIL FROM:<sender@internet.example>")
            assertEquals(line(Replies.RELAY_DENIED), c.command("RCPT TO:<ana@elsewhere.example>"))
            assertEquals(line(Replies.RELAY_DENIED), c.command("RCPT TO:<ana@sub.tenshu.example>"))
        }
        assertTrue(registry.asked.isEmpty())
    }

    @Test
    fun aRegistryThatCannotBeReached_is451_neverUnknown() {
        val e = edge()
        registry.unavailable = true
        e.client().use { c ->
            c.command("MAIL FROM:<sender@internet.example>")
            assertEquals(line(Replies.REGISTRY_UNAVAILABLE), c.command("RCPT TO:<ana@tenshu.example>"))
            assertEquals("451 4.3.0 Temporary failure, try again later", line(Replies.REGISTRY_UNAVAILABLE))
        }
    }

    @Test
    fun pastTheRecipientCap_is452_4_5_3() {
        val e = edge(EdgeConfig(port = 0, domain = "tenshu.example", maxRecipients = 1))
        e.client().use { c ->
            c.command("MAIL FROM:<sender@internet.example>")
            assertEquals(line(Replies.RECIPIENT_OK), c.command("RCPT TO:<ana@tenshu.example>"))
            assertEquals(line(Replies.TOO_MANY_RECIPIENTS), c.command("RCPT TO:<bob@tenshu.example>"))
            assertEquals(line(Replies.START_DATA), c.command("DATA"))
            assertEquals(line(Replies.DELIVERED), c.body(testMessage()))
        }
        assertEquals(listOf(ana.inboxId), committer.batches.single().map { it.registration.inboxId })
    }

    @Test
    fun aMessageOverTheLimit_is552_5_3_4_declaredOrSent_andNothingIsStaged() {
        val e = edge(EdgeConfig(port = 0, domain = "tenshu.example", maxMessageBytes = 2_000))
        e.client().use { c ->
            assertEquals(line(Replies.TOO_BIG), c.command("MAIL FROM:<sender@internet.example> SIZE=2001"))
            assertEquals(line(Replies.SENDER_OK), c.command("MAIL FROM:<sender@internet.example> SIZE=100 BODY=8BITMIME"))
            c.command("RCPT TO:<ana@tenshu.example>")
            c.command("DATA")
            assertEquals(line(Replies.TOO_BIG), c.body(testMessage(body = "x".repeat(3_000) + "\r\n")))
            // The session goes on: the next transaction is answered.
            assertEquals(line(Replies.SENDER_OK), c.command("MAIL FROM:<sender@internet.example>"))
        }
        assertTrue(committer.staged.isEmpty())
        assertTrue(spam.seen.isEmpty())
    }

    @Test
    fun moreThanOneFrom_is550_5_7_1_beforeRspamdIsAsked() {
        val e = edge()
        val twoHeaders = testMessage(extraHeaders = "From: other@internet.example\r\n")
        val twoMailboxes = testMessage(from = "a@internet.example, b@internet.example")
        val aGroup = testMessage(from = "friends: a@internet.example, b@internet.example;")
        for (raw in listOf(twoHeaders, twoMailboxes, aGroup)) {
            e.client().use { c ->
                assertEquals(line(Replies.MULTIPLE_FROM), c.send("sender@internet.example", listOf("ana@tenshu.example"), raw).last())
            }
        }
        assertTrue(spam.seen.isEmpty())
        // A comma inside a quoted display name or a comment is one mailbox.
        e.client().use { c ->
            val quoted = testMessage(from = "\"Doe, Jane\" (work, home) <jane@internet.example>")
            assertEquals(line(Replies.DELIVERED), c.send("jane@internet.example", listOf("ana@tenshu.example"), quoted).last())
        }
    }

    @Test
    fun aPass_isSealedOnlyForTheSenderShown_andAsAFailForAnother() {
        val expected = listOf(
            "mallory@evil.example" to "pass",
            "ceo@bank.example" to "fail",
            "mallory@evil.example x: ceo@bank.example" to "fail",
            "(x <ceo@bank.example>\" mallory@evil.example" to "fail",
            // Not plainly one mailbox, and the right sender all the same: no pass, and no warning either.
            "Doe, John <john@evil.example>" to "none",
            "Evil Ltd: Support <a@mail.evil.example>" to "none",
            "Mail Delivery Subsystem <MAILER-DAEMON>" to "none",
            "a@b\u00FCcher.example" to "none",
        )
        val mail = MailServerHarness()
        val ana = TestInbox.create()
        try {
            mail.register("ana@tenshu.example", ana)
            spam.verdict = SpamVerdict(SpamVerdict.Action.ACCEPT, 0.5, spf = "pass", dkim = "pass", dmarc = "pass", dmarcDomain = "evil.example")
            val server = RestMailServer(mail.url, edgeHttp(), EDGE_SECRET)
            TestEdge(server, server, spam).use { e ->
                fun send(from: String) =
                    e.client().use { c -> assertEquals(line(Replies.DELIVERED), c.send("s@evil.example", listOf("ana@tenshu.example"), testMessage(from = from)).last()) }
                for (from in expected.map { it.first }) send(from)
                spam.verdict = SpamVerdict(SpamVerdict.Action.ACCEPT, 0.5, spf = "pass", dkim = "pass", dmarc = "pass")
                send("ceo@bank.example")
            }
            val sealed = mail.drain(ana).map { it.first.dmarc to it.first.dmarcDomain }
            assertEquals(expected.map { it.second to if (it.second == "pass") "evil.example" else "" } + ("none" to ""), sealed)
        } finally {
            mail.close()
        }
    }

    @Test
    fun aQuotedSender_isTaken_andOneOutsideAscii_isRefusedAtOnce() {
        edge().client().use { c ->
            for (bad in listOf("jörg@internet.example", "a b@internet.example", "\"a b\" c@internet.example")) {
                assertEquals(line(Replies.BAD_SENDER), c.command("MAIL FROM:<$bad>"), bad)
            }
            val quoted = "\"john > doe\"@internet.example"
            assertEquals(line(Replies.DELIVERED), c.send(quoted, listOf("ana@tenshu.example"), testMessage()).last())
            assertEquals(quoted, spam.seen.single().mailFrom)
            c.command("MAIL FROM:<>")
            assertEquals(line(Replies.BAD_RECIPIENT), c.command("RCPT TO:<änna@tenshu.example>"))
        }
    }

    @Test
    fun aMessageThatStalls_isDroppedWithItsMemory() {
        val e = edge(EdgeConfig(port = 0, domain = "tenshu.example", hostname = "mx.tenshu.example", idleTimeoutMs = 500))
        e.client().use { c ->
            c.command("MAIL FROM:<s@internet.example>")
            c.command("RCPT TO:<ana@tenshu.example>")
            assertEquals(line(Replies.START_DATA), c.command("DATA"))
            c.writeBody(testMessage(body = "x".repeat(300_000)))
            assertEquals(line(Replies.TIMEOUT), c.awaitUnsolicited())
            assertNull(c.awaitUnsolicited(), "the session has ended")
        }
        assertEquals(0, e.delivery.messageMemory.heldBytes)
        assertTrue(committer.batches.isEmpty())
    }

    @Test
    fun rspamdsReject_is550_5_7_1_andItsSoftReject_is451_4_7_1_andNothingIsStaged() {
        val e = edge()
        spam.verdict = SpamVerdict(SpamVerdict.Action.REJECT, 20.0)
        e.client().use { c -> assertEquals(line(Replies.SPAM), c.send("s@internet.example", listOf("ana@tenshu.example"), testMessage()).last()) }
        spam.verdict = SpamVerdict(SpamVerdict.Action.SOFT_REJECT, 1.0)
        e.client().use { c -> assertEquals(line(Replies.SOFT_REJECT), c.send("s@internet.example", listOf("ana@tenshu.example"), testMessage()).last()) }
        assertTrue(committer.staged.isEmpty())
    }

    @Test
    fun rspamdThatCannotBeReached_is451_andNothingIsStaged() {
        val e = edge()
        spam.verdict = null
        e.client().use { c ->
            assertEquals(line(Replies.SPAM_CHECK_UNAVAILABLE), c.send("s@internet.example", listOf("ana@tenshu.example"), testMessage()).last())
        }
        assertTrue(committer.staged.isEmpty())
    }

    @Test
    fun suspectedSpam_isDelivered_andSealedAsSpam_withRspamdsVerdicts() {
        val e = edge()
        spam.verdict = SpamVerdict(SpamVerdict.Action.SUSPECT, 7.5, spf = "softfail", dkim = "none", dmarc = "fail", arc = "none")
        e.client().use { c -> assertEquals(line(Replies.DELIVERED), c.send("s@internet.example", listOf("ana@tenshu.example"), testMessage()).last()) }
        val header = committer.opened(ana).single().first
        assertTrue(header.spam)
        assertEquals(7.5, header.spamScore)
        assertEquals("softfail", header.spf)
        assertEquals("fail", header.dmarc)
    }

    @Test
    fun aFullInbox_is452_4_2_2_whetherStagingOrCommittingSaidIt() {
        val e = edge()
        committer.stageOutcome = InboxCommitter.StageOutcome.FULL
        e.client().use { c -> assertEquals(line(Replies.MAILBOX_FULL), c.send("s@internet.example", listOf("ana@tenshu.example"), testMessage()).last()) }
        assertTrue(committer.batches.isEmpty())
        committer.stageOutcome = InboxCommitter.StageOutcome.STAGED
        committer.batchOutcome = InboxCommitter.BatchOutcome.Full(ana.inboxId)
        e.client().use { c -> assertEquals(line(Replies.MAILBOX_FULL), c.send("s@internet.example", listOf("ana@tenshu.example"), testMessage()).last()) }
    }

    @Test
    fun aRegistryChangedBetweenRcptAndData_is451() {
        val e = edge()
        committer.batchOutcome = InboxCommitter.BatchOutcome.RegistryChanged
        e.client().use { c -> assertEquals(line(Replies.REGISTRY_CHANGED), c.send("s@internet.example", listOf("ana@tenshu.example"), testMessage()).last()) }
    }

    @Test
    fun aMailServerThatCannotBeReached_is451_atStagingOrAtTheCommit() {
        val e = edge()
        committer.stageOutcome = null
        e.client().use { c -> assertEquals(line(Replies.MAIL_SERVER_UNAVAILABLE), c.send("s@internet.example", listOf("ana@tenshu.example"), testMessage()).last()) }
        assertTrue(committer.batches.isEmpty())
        committer.stageOutcome = InboxCommitter.StageOutcome.STAGED
        committer.batchOutcome = null
        e.client().use { c -> assertEquals(line(Replies.MAIL_SERVER_UNAVAILABLE), c.send("s@internet.example", listOf("ana@tenshu.example"), testMessage()).last()) }
        committer.batchOutcome = InboxCommitter.BatchOutcome.ChunksMissing
        e.client().use { c -> assertEquals(line(Replies.MAIL_SERVER_UNAVAILABLE), c.send("s@internet.example", listOf("ana@tenshu.example"), testMessage()).last()) }
    }

    @Test
    fun aDeliveryPastItsDeadline_is451_andIsNeverCommitted() {
        val e = edge(EdgeConfig(port = 0, domain = "tenshu.example", deliveryDeadlineMs = 300))
        committer.stageDelayMs = 2_000
        e.client().use { c -> assertEquals(line(Replies.MAIL_SERVER_UNAVAILABLE), c.send("s@internet.example", listOf("ana@tenshu.example"), testMessage()).last()) }
        assertTrue(committer.batches.isEmpty())
    }

    @Test
    fun theFloodCap_defersOneNetworksMailToOneInbox_andNoOtherNetworks() {
        val e = edge(EdgeConfig(port = 0, domain = "tenshu.example", floodCapPerHour = 1))
        e.client().use { c -> assertEquals(line(Replies.DELIVERED), c.send("s@internet.example", listOf("ana@tenshu.example"), testMessage(), xforwardAddr = "198.51.100.7").last()) }
        e.client().use { c ->
            c.command("XFORWARD ADDR=198.51.100.99")
            c.command("MAIL FROM:<s@internet.example>")
            assertEquals(line(Replies.FLOOD_CAP), c.command("RCPT TO:<ana@tenshu.example>"), "the same /24, the same inbox")
            assertEquals(line(Replies.RECIPIENT_OK), c.command("RCPT TO:<bob@tenshu.example>"), "another inbox")
        }
        e.client().use { c -> assertEquals(line(Replies.DELIVERED), c.send("s@internet.example", listOf("ana@tenshu.example"), testMessage(), xforwardAddr = "203.0.113.7").last()) }
    }

    @Test
    fun theFloodCap_holdsAPlaceFromRcpt_soParallelSessionsCannotPassItTogether() {
        val e = edge(EdgeConfig(port = 0, domain = "tenshu.example", floodCapPerHour = 1))
        e.client().use { first ->
            first.command("XFORWARD ADDR=198.51.100.7")
            first.command("MAIL FROM:<s@internet.example>")
            assertEquals(line(Replies.RECIPIENT_OK), first.command("RCPT TO:<ana@tenshu.example>"))
            e.client().use { second ->
                second.command("XFORWARD ADDR=198.51.100.8")
                second.command("MAIL FROM:<s@internet.example>")
                assertEquals(line(Replies.FLOOD_CAP), second.command("RCPT TO:<ana@tenshu.example>"), "the first session holds the only place")
            }
            assertEquals(line(Replies.OK), first.command("RSET"))
        }
        // RSET let the place go, so the network may still queue its one message.
        e.client().use { c -> assertEquals(line(Replies.DELIVERED), c.send("s@internet.example", listOf("ana@tenshu.example"), testMessage(), xforwardAddr = "198.51.100.9").last()) }
        e.client().use { c -> assertEquals(line(Replies.FLOOD_CAP), c.send("s@internet.example", listOf("ana@tenshu.example"), testMessage(), xforwardAddr = "198.51.100.10")[1]) }
    }

    /** 40 messages at the size limit fill an inbox, so the messages' bytes are capped beside their number. */
    @Test
    fun theFloodCap_countsBytes_asDeclaredAtRcpt_andAsReadAtData() {
        val small = testMessage()
        val big = testMessage(body = "x".repeat(1_000) + "\r\n")
        val e = edge(EdgeConfig(port = 0, domain = "tenshu.example", maxMessageBytes = 2_000, floodCapBytesPerHour = 2_000))
        fun send(raw: ByteArray, addr: String, to: List<String> = listOf("ana@tenshu.example")) =
            e.client().use { c -> c.send("s@internet.example", to, raw, xforwardAddr = addr, declareSize = false).last() }

        assertEquals(line(Replies.DELIVERED), send(big, "198.51.100.7"))
        // Nothing declared: found out once the message was read, for all its recipients, and charged to none.
        assertEquals(line(Replies.FLOOD_CAP), send(big, "198.51.100.8", listOf("bob@tenshu.example", "ana@tenshu.example")))
        assertEquals(1, committer.batches.size)
        // Declared: the one recipient hears it at RCPT.
        e.client().use { c ->
            c.command("XFORWARD ADDR=198.51.100.9")
            c.command("MAIL FROM:<s@internet.example> SIZE=${big.size}")
            assertEquals(line(Replies.FLOOD_CAP), c.command("RCPT TO:<ana@tenshu.example>"))
            assertEquals(line(Replies.RECIPIENT_OK), c.command("RCPT TO:<bob@tenshu.example>"))
        }
        assertEquals(line(Replies.DELIVERED), send(big, "198.51.100.8", listOf("bob@tenshu.example")))
        assertEquals(line(Replies.DELIVERED), send(small, "198.51.100.8"), "what still fits is taken")
        assertEquals(line(Replies.DELIVERED), send(big, "203.0.113.7"), "another network has its own")
    }

    /** A failure on our side costs the sender nothing; a full inbox does, or a network could ask without end. */
    @Test
    fun theFloodCap_givesBackAFailedDelivery_butNotOneToAFullInbox() {
        val e = edge(EdgeConfig(port = 0, domain = "tenshu.example", maxMessageBytes = 2_000, floodCapPerHour = 2, floodCapBytesPerHour = 2_000))
        val raw = testMessage(body = "x".repeat(600) + "\r\n")
        fun send() = e.client().use { c -> c.send("s@internet.example", listOf("ana@tenshu.example"), raw) }

        committer.batchOutcome = InboxCommitter.BatchOutcome.RegistryChanged
        repeat(3) { assertEquals(line(Replies.REGISTRY_CHANGED), send().last()) }
        committer.batchOutcome = InboxCommitter.BatchOutcome.Full(ana.inboxId)
        repeat(2) { assertEquals(line(Replies.MAILBOX_FULL), send().last()) }
        assertEquals(line(Replies.FLOOD_CAP), send()[1])
    }

    /**
     * ⚠⚠ A stranger can name its own full inbox beside a user's, whose mail is then never delivered. Charged to both,
     * it would use up what that network may send the user. A server that names no inbox charges every one.
     */
    @Test
    fun theFloodCap_chargesAFullInbox_andNotTheOthersOfTheMessage() {
        val e = edge(EdgeConfig(port = 0, domain = "tenshu.example", maxMessageBytes = 2_000, floodCapPerHour = 1, floodCapBytesPerHour = 2_000))
        fun rcpt(address: String, network: Int) = e.client().use { c ->
            c.command("XFORWARD ADDR=198.51.$network.9")
            c.command("MAIL FROM:<s@internet.example> SIZE=1900")
            c.command("RCPT TO:<$address>")
        }
        fun sendBoth(network: Int) = e.client().use { c ->
            c.send("s@internet.example", listOf("bob@tenshu.example", "ana@tenshu.example"), testMessage(), xforwardAddr = "198.51.$network.7").last()
        }
        committer.batchOutcome = InboxCommitter.BatchOutcome.Full(ana.inboxId)
        assertEquals(line(Replies.MAILBOX_FULL), sendBoth(100))
        assertEquals(line(Replies.FLOOD_CAP), rcpt("ana@tenshu.example", 100))
        assertEquals(line(Replies.RECIPIENT_OK), rcpt("bob@tenshu.example", 100))

        committer.batchOutcome = InboxCommitter.BatchOutcome.Full(null)
        assertEquals(line(Replies.MAILBOX_FULL), sendBoth(101))
        assertEquals(line(Replies.FLOOD_CAP), rcpt("bob@tenshu.example", 101))
    }

    /** Two addresses may name one inbox (the operator's): it holds a copy for each, and each is settled. */
    @Test
    fun theFloodCap_countsACopyPerRecipient_inASharedInbox() {
        val cap = FloodCap(maxPerWindow = 0, maxBytesPerWindow = 100)
        fun transaction(bytes: Long, counted: Boolean): Boolean {
            val both = listOf("shared", "shared")
            both.forEach { assertTrue(cap.reserve("198.51.100.7", it)) }
            val claimed = cap.claim("198.51.100.7", both, bytes)
            both.forEach { cap.settle("198.51.100.7", it, counted, if (claimed) bytes else 0) }
            return claimed
        }
        assertFalse(transaction(51, counted = true), "two copies of 51 pass 100")
        assertTrue(transaction(20, counted = true))
        assertTrue(transaction(30, counted = false))
        assertFalse(transaction(31, counted = true), "the failed one gave back its own two copies, not the delivered ones")
        assertTrue(transaction(30, counted = true))
    }

    /** ⚠⚠ A device never acks such a message: taken in, it would sit in the inbox, unseen, until it expires. */
    @Test
    fun moreAttachmentsThanADeviceTakesIn_is552_andNothingIsStaged() {
        val e = edge()
        fun message(attachments: Int) = testMessage(
            extraHeaders = "Content-Type: multipart/mixed; boundary=b\r\n",
            body = "--b\r\n\r\nHello\r\n" +
                "--b\r\nContent-Type: image/png\r\nContent-Disposition: attachment; filename=a.png\r\n\r\nx\r\n".repeat(attachments) + "--b--\r\n",
        )
        fun send(raw: ByteArray) = e.client().use { c -> c.send("s@internet.example", listOf("ana@tenshu.example"), raw).last() }

        assertEquals(line(Replies.TOO_MANY_ATTACHMENTS), send(message(MailAttachment.MAX_PER_MESSAGE + 1)))
        assertTrue(committer.staged.isEmpty())
        assertEquals(line(Replies.DELIVERED), send(message(MailAttachment.MAX_PER_MESSAGE)))
        assertEquals(line(Replies.DELIVERED), send(testMessage(body = "-- not a part\r\n".repeat(500))))
    }

    @Test
    fun everyWayOutButACommit_dropsWhatItStaged() {
        val e = edge()
        val to = listOf("ana@tenshu.example", "bob@tenshu.example")
        fun stagesOf(run: () -> Unit): Set<Pair<String, String>> {
            val before = synchronized(committer.staged) { committer.staged.map { it.first to it.second }.toSet() }
            run()
            return synchronized(committer.staged) { committer.staged.map { it.first to it.second }.toSet() } - before
        }
        for (outcome in listOf(InboxCommitter.BatchOutcome.Full(ana.inboxId), InboxCommitter.BatchOutcome.RegistryChanged, InboxCommitter.BatchOutcome.ChunksMissing, null)) {
            committer.batchOutcome = outcome
            val staged = stagesOf { e.client().use { c -> assertFalse(c.send("s@internet.example", to, testMessage()).last()!!.startsWith("250")) } }
            assertEquals(2, staged.size, "both recipients staged: $outcome")
            assertTrue(committer.dropped.containsAll(staged), "every stage dropped after $outcome")
        }
        committer.batchOutcome = InboxCommitter.BatchOutcome.Committed
        committer.stageOutcome = InboxCommitter.StageOutcome.FULL
        val refused = stagesOf { e.client().use { c -> assertEquals(line(Replies.MAILBOX_FULL), c.send("s@internet.example", to, testMessage()).last()) } }
        assertTrue(committer.dropped.containsAll(refused), "a stage the server refused is dropped too")
        committer.stageOutcome = InboxCommitter.StageOutcome.STAGED
        committer.dropped.clear()
        e.client().use { c -> assertEquals(line(Replies.DELIVERED), c.send("s@internet.example", to, testMessage()).last()) }
        assertTrue(committer.dropped.isEmpty(), "a committed delivery drops nothing")
    }

    @Test
    fun pastTheEdgesMessageMemory_aMessageIsDeferred_andNothingStaysCharged() {
        val e = edge()
        val memory = e.delivery.messageMemory
        // One line far longer than a read piece, starting with a dot, so only its first piece is unstuffed.
        val raw = testMessage(body = "." + "x".repeat(3 * SmtpSession.DATA_PIECE_BYTES + 17) + "\r\nlast line\r\n")
        e.client().use { c -> assertEquals(line(Replies.DELIVERED), c.send("s@internet.example", listOf("ana@tenshu.example"), raw).last()) }
        assertContentEquals(raw, committer.opened(ana).single().second)
        assertEquals(0, memory.heldBytes)

        // Other sessions hold all but a little of the edge's message memory.
        val held = e.config.messageMemoryBytes - MessageBuffer.BLOCK_BYTES
        assertTrue(memory.tryReserve(held))
        e.client().use { c ->
            assertEquals(line(Replies.EDGE_BUSY), c.send("s@internet.example", listOf("bob@tenshu.example"), raw).last())
            assertEquals(held, memory.heldBytes, "the deferred message charged nothing")
            assertEquals(line(Replies.DELIVERED), c.send("s@internet.example", listOf("bob@tenshu.example"), testMessage()).last(), "a small one still fits")
        }
        memory.release(held)
        assertEquals(0, memory.heldBytes)
    }

    @Test
    fun oneRegisteredAddressGivenTwice_isOneDelivery_andABarePostmaster_isThisDomains() {
        val e = edge()
        e.client().use { c ->
            c.command("MAIL FROM:<s@internet.example>")
            assertEquals(line(Replies.RECIPIENT_OK), c.command("RCPT TO:<ana@tenshu.example>"))
            assertEquals(line(Replies.RECIPIENT_OK), c.command("RCPT TO:<a.na+news@tenshu.example>"))
            assertEquals(line(Replies.RECIPIENT_OK), c.command("RCPT TO:<Postmaster>"))
            c.command("DATA")
            assertEquals(line(Replies.DELIVERED), c.body(testMessage()))
        }
        assertEquals(listOf("ana@tenshu.example", "postmaster@tenshu.example"), committer.batches.single().map { it.canonicalAddress })
    }

    @Test
    fun commandsOutOfOrderOrMalformed_areRefused_andRefuseNoMessage() {
        val e = edge(EdgeConfig(port = 0, domain = "tenshu.example"))
        e.client().use { c ->
            assertEquals(line(Replies.BAD_SEQUENCE), c.command("RCPT TO:<ana@tenshu.example>"))
            assertEquals(line(Replies.BAD_SEQUENCE), c.command("DATA"))
            assertEquals(line(Replies.SYNTAX), c.command("MAIL sender@internet.example"))
            assertEquals(line(Replies.BAD_SENDER), c.command("MAIL FROM:<sender @internet.example>"))
            assertEquals(line(Replies.BAD_SENDER), c.command("MAIL FROM:<sender@internet.example"))
            assertEquals(line(Replies.SENDER_OK), c.command("MAIL FROM:<>"), "the null sender: a bounce")
            assertEquals(line(Replies.BAD_SEQUENCE), c.command("MAIL FROM:<sender@internet.example>"))
            assertEquals(line(Replies.BAD_RECIPIENT), c.command("RCPT TO:<>"))
            assertEquals(line(Replies.OK), c.command("RSET"))
            assertEquals(line(Replies.BAD_SEQUENCE), c.command("RCPT TO:<ana@tenshu.example>"), "RSET ended the transaction")
            assertEquals(line(Replies.OK), c.command("NOOP"))
            assertEquals(line(Replies.NOT_IMPLEMENTED), c.command("VRFY ana@tenshu.example"))
            assertEquals(line(Replies.NOT_IMPLEMENTED), c.command("BDAT 10 LAST"))
            assertEquals(line(Replies.UNRECOGNIZED), c.command("HELLO"))
            assertEquals(line(Replies.LINE_TOO_LONG), c.command("NOOP " + "x".repeat(5_000)))
            assertEquals(line(Replies.BYE), c.command("QUIT"))
            assertNull(c.command("NOOP"), "QUIT closed the session")
        }
        assertTrue(registry.asked.isEmpty())
    }

    @Test
    fun anIdleSession_is421_4_4_2() {
        val e = edge(EdgeConfig(port = 0, domain = "tenshu.example", idleTimeoutMs = 300))
        SmtpTestClient("127.0.0.1", e.port).use { c ->
            // Sends nothing: the edge's own read times out and it says so before closing.
            assertEquals(line(Replies.TIMEOUT), c.awaitUnsolicited())
        }
    }

    @Test
    fun aSessionPastTheCap_is421_4_3_2() {
        val e = edge(EdgeConfig(port = 0, domain = "tenshu.example", maxSessions = 1))
        SmtpTestClient("127.0.0.1", e.port).use { first ->
            first.ehlo()
            SmtpTestClient("127.0.0.1", e.port).use { second -> assertEquals(line(Replies.BUSY), second.greeting) }
        }
    }

    @Test
    fun theOnly5xxThatRefuseAMessage_areTheSix() {
        assertEquals(
            setOf("550 5.1.1", "550 5.7.1", "552 5.3.4"),
            Replies.REFUSALS.map { "${it.code} ${it.enhanced}" }.toSet(),
        )
        val temporary = listOf(
            Replies.MAIL_SERVER_UNAVAILABLE, Replies.REGISTRY_UNAVAILABLE, Replies.REGISTRY_CHANGED,
            Replies.SPAM_CHECK_UNAVAILABLE, Replies.SOFT_REJECT, Replies.MAILBOX_FULL, Replies.FLOOD_CAP,
            Replies.TOO_MANY_RECIPIENTS, Replies.BUSY, Replies.TIMEOUT,
        )
        assertTrue(temporary.all { it.isTemporary })
        // No reply text names anything the session carried.
        val all = Replies::class.java.declaredFields.mapNotNull { f -> f.isAccessible = true; f.get(Replies) as? SmtpReply }
        assertTrue(all.size >= 25)
        assertTrue(all.none { '@' in it.text })
    }
}
