package org.tenshu.mail.edge

import io.ktor.http.HttpStatusCode
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.tenshu.mail.common.INBOX_CHUNK_BYTES
import org.tenshu.mail.server.inbox.MemoryInboxStore

/**
 * ⭐ The edge against the **real** mail server (its routes, registry and inbox store) and its real
 * HTTP clients, with rspamd's `/checkv2` answered by [FakeRspamd]: what a sender is told is what
 * the mail server holds, and every device opens it with real cryptography.
 */
class MailEdgeEndToEndTest {

    private val closeables = ArrayList<AutoCloseable>()
    private fun <T : AutoCloseable> T.closing(): T = also { closeables += it }

    @AfterTest
    fun close() = closeables.asReversed().forEach { runCatching { it.close() } }

    private fun edgeOver(mail: MailServerHarness, rspamd: FakeRspamd, config: EdgeConfig = EdgeConfig(port = 0, domain = "tenshu.example")): TestEdge {
        val http = edgeHttp().also { h -> closeables += AutoCloseable { h.close() } }
        val server = RestMailServer(mail.url, http, EDGE_SECRET)
        return TestEdge(server, server, RspamdClient(rspamd.url), config).closing()
    }

    @Test
    fun aMultiRecipientMessage_isDeliveredOnceToEachRecipient() {
        val mail = MailServerHarness().closing()
        val rspamd = FakeRspamd().closing()
        val ana = TestInbox.create()
        val bob = TestInbox.create()
        val cyd = TestInbox.create()
        mail.register("anab@tenshu.example", ana)
        mail.register("bob@tenshu.example", bob)
        mail.register("cyd@tenshu.example", cyd)
        val edge = edgeOver(mail, rspamd)
        // Three chunks, so each recipient's copy is staged in pieces before the one commit.
        val raw = testMessage(body = "A".repeat(INBOX_CHUNK_BYTES * 2 + 10) + "\r\n")
        edge.client().use { c ->
            val replies = c.send(
                "sender@internet.example",
                // `ana.b+news` and `anab` are one registered address: one copy, not two.
                listOf("ana.b+news@tenshu.example", "bob@tenshu.example", "anab@tenshu.example", "nobody@tenshu.example", "cyd@tenshu.example"),
                raw,
            )
            assertEquals(
                listOf(Replies.SENDER_OK, Replies.RECIPIENT_OK, Replies.RECIPIENT_OK, Replies.RECIPIENT_OK, Replies.UNKNOWN_RECIPIENT, Replies.RECIPIENT_OK, Replies.START_DATA, Replies.DELIVERED).map { it.line() },
                replies,
            )
        }
        for ((inbox, rcpt, registered) in listOf(
            Triple(ana, "ana.b+news@tenshu.example", "anab@tenshu.example"),
            Triple(bob, "bob@tenshu.example", "bob@tenshu.example"),
            Triple(cyd, "cyd@tenshu.example", "cyd@tenshu.example"),
        )) {
            val (header, opened) = mail.drain(inbox).single()
            assertContentEquals(raw, opened)
            assertEquals(3, header.chunks)
            assertEquals(rcpt, header.rcptTo)
            assertEquals(registered, header.registered)
            assertEquals("pass", header.spf)
            assertEquals("pass", header.dmarc)
            assertEquals("internet.example", header.dmarcDomain)
        }
        val ids = listOf(ana, bob, cyd).map { mail.drain(it).single().first.deliveryId }
        assertEquals(3, ids.toSet().size, "each copy has its own delivery id")
        assertEquals(3 to 9, mail.store.counts(), "three headers, three chunks each, nothing left staged")
        // rspamd was asked once, with the real client and every recipient.
        val asked = rspamd.requests.single()
        assertEquals(listOf("192.0.2.10"), asked["IP"])
        assertEquals(listOf(raw.size.toString()), asked["_size"], "rspamd got the whole message")
        assertEquals(null, asked["Upgrade"], "plain HTTP/1.1, no h2c upgrade")
        assertEquals(listOf("ana.b+news@tenshu.example", "bob@tenshu.example", "cyd@tenshu.example"), asked["Rcpt"])
    }

    @Test
    fun oneFullInbox_deliversToNobody_andTheSenderRetriesAll() {
        val mail = MailServerHarness(maxMessagesPerInbox = 1).closing()
        val rspamd = FakeRspamd().closing()
        val ana = TestInbox.create()
        val bob = TestInbox.create()
        mail.register("ana@tenshu.example", ana)
        mail.register("bob@tenshu.example", bob)
        val edge = edgeOver(mail, rspamd)
        edge.client().use { c -> assertEquals(Replies.DELIVERED.line(), c.send("s@internet.example", listOf("bob@tenshu.example"), testMessage("first")).last()) }
        edge.client().use { c ->
            assertEquals(Replies.MAILBOX_FULL.line(), c.send("s@internet.example", listOf("ana@tenshu.example", "bob@tenshu.example"), testMessage("second")).last())
        }
        assertTrue(mail.drain(ana).isEmpty(), "no partial delivery: ana got nothing either")
        assertEquals(1, mail.drain(bob).size)
    }

    @Test
    fun anAddressReleasedBetweenRcptAndData_isNotDelivered_andIs451() {
        val mail = MailServerHarness().closing()
        val rspamd = FakeRspamd().closing()
        val ana = TestInbox.create()
        val bob = TestInbox.create()
        mail.register("ana@tenshu.example", ana, account = "account-ana")
        mail.register("bob@tenshu.example", bob)
        val edge = edgeOver(mail, rspamd)
        edge.client().use { c ->
            c.command("XFORWARD ADDR=192.0.2.10")
            c.command("MAIL FROM:<s@internet.example>")
            assertEquals(Replies.RECIPIENT_OK.line(), c.command("RCPT TO:<ana@tenshu.example>"))
            assertEquals(Replies.RECIPIENT_OK.line(), c.command("RCPT TO:<bob@tenshu.example>"))
            // The holder gives the address up while the message is on its way.
            mail.registry.release("ana@tenshu.example", "account-ana", nowMs = 0)
            c.command("DATA")
            assertEquals(Replies.REGISTRY_CHANGED.line(), c.body(testMessage()))
        }
        assertTrue(mail.drain(ana).isEmpty())
        assertTrue(mail.drain(bob).isEmpty(), "all or nothing")
        assertEquals(0, mail.store.counts().first)
    }

    @Test
    fun aKeyRotatedBetweenRcptAndData_isNotSealedToTheOldKey() {
        val mail = MailServerHarness().closing()
        val rspamd = FakeRspamd().closing()
        val old = TestInbox.create()
        val new = TestInbox.create()
        mail.register("ana@tenshu.example", old, account = "account-ana")
        val edge = edgeOver(mail, rspamd)
        edge.client().use { c ->
            c.command("MAIL FROM:<s@internet.example>")
            c.command("RCPT TO:<ana@tenshu.example>")
            mail.register("ana@tenshu.example", new, account = "account-ana")
            c.command("DATA")
            assertEquals(Replies.REGISTRY_CHANGED.line(), c.body(testMessage()))
        }
        // The sender's retry looks the address up again, and reaches the new key.
        edge.client().use { c -> assertEquals(Replies.DELIVERED.line(), c.send("s@internet.example", listOf("ana@tenshu.example"), testMessage()).last()) }
        assertTrue(mail.drain(old).isEmpty())
        assertEquals(1, mail.drain(new).size)
    }

    @Test
    fun rspamdThroughItsRealClient_rejectsSuspectsAndDefers() {
        val mail = MailServerHarness().closing()
        val rspamd = FakeRspamd().closing()
        val ana = TestInbox.create()
        mail.register("ana@tenshu.example", ana)
        val edge = edgeOver(mail, rspamd)
        fun deliver() = edge.client().use { c -> c.send("s@internet.example", listOf("ana@tenshu.example"), testMessage()).last() }

        rspamd.reply = """{"score":20.1,"required_score":15,"action":"reject","symbols":{"GTUBE":{}}}"""
        assertEquals(Replies.SPAM.line(), deliver())
        rspamd.reply = """{"score":3,"required_score":15,"action":"soft reject","symbols":{}}"""
        assertEquals(Replies.SOFT_REJECT.line(), deliver())
        rspamd.status = HttpStatusCode.InternalServerError
        assertEquals(Replies.SPAM_CHECK_UNAVAILABLE.line(), deliver())
        rspamd.status = HttpStatusCode.OK
        rspamd.reply = "not json"
        assertEquals(Replies.SPAM_CHECK_UNAVAILABLE.line(), deliver())
        assertEquals(0, mail.store.counts().first, "nothing so far was stored")

        rspamd.reply = """{"score":7.2,"required_score":15,"action":"add header","symbols":{"R_SPF_SOFTFAIL":{},"R_DKIM_NA":{},"DMARC_POLICY_QUARANTINE":{}}}"""
        assertEquals(Replies.DELIVERED.line(), deliver())
        val header = mail.drain(ana).single().first
        assertTrue(header.spam)
        assertEquals("softfail", header.spf)
        assertEquals("none", header.dkim)
        assertEquals("fail", header.dmarc)
    }

    @Test
    fun aMailServerOrRspamdThatIsDown_is451() {
        val rspamd = FakeRspamd().closing()
        val mail = MailServerHarness()
        val ana = TestInbox.create()
        mail.register("ana@tenshu.example", ana)
        val edge = edgeOver(mail, rspamd)
        mail.close()
        edge.client().use { c ->
            c.command("MAIL FROM:<s@internet.example>")
            assertEquals(Replies.REGISTRY_UNAVAILABLE.line(), c.command("RCPT TO:<ana@tenshu.example>"))
        }
        val mail2 = MailServerHarness().closing()
        mail2.register("ana@tenshu.example", ana)
        rspamd.close()
        val edge2 = edgeOver(mail2, rspamd)
        edge2.client().use { c -> assertEquals(Replies.SPAM_CHECK_UNAVAILABLE.line(), c.send("s@internet.example", listOf("ana@tenshu.example"), testMessage()).last()) }
        assertEquals(0, mail2.store.counts().first)
    }

    @Test
    fun aTombstonedAddress_isUnknown() {
        val mail = MailServerHarness().closing()
        val rspamd = FakeRspamd().closing()
        mail.register("ana@tenshu.example", TestInbox.create(), account = "account-ana")
        mail.registry.release("ana@tenshu.example", "account-ana", nowMs = 0)
        val edge = edgeOver(mail, rspamd)
        edge.client().use { c ->
            c.command("MAIL FROM:<s@internet.example>")
            assertEquals(Replies.UNKNOWN_RECIPIENT.line(), c.command("RCPT TO:<ana@tenshu.example>"))
            assertEquals(Replies.UNKNOWN_RECIPIENT.line(), c.command("RCPT TO:<a.n.a@tenshu.example>"))
        }
    }

    @Test
    fun twoSessionsAtOnce_eachGetTheirOwnCopy() {
        val mail = MailServerHarness().closing()
        val rspamd = FakeRspamd().closing()
        val ana = TestInbox.create()
        mail.register("ana@tenshu.example", ana)
        val edge = edgeOver(mail, rspamd)
        val threads = (1..6).map { n ->
            Thread { edge.client().use { c -> check(c.send("s$n@internet.example", listOf("ana@tenshu.example"), testMessage("m$n")).last() == Replies.DELIVERED.line()) } }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        val subjects = mail.drain(ana).map { String(it.second).substringAfter("Subject: ").substringBefore("\r\n") }.toSet()
        assertEquals((1..6).map { "m$it" }.toSet(), subjects)
    }

    @Test
    fun theMailServersOwnStore_isLeftWithNoStage_afterAnyRefusal() {
        val store = MemoryInboxStore()
        val mail = MailServerHarness(store = store).closing()
        val rspamd = FakeRspamd().closing()
        mail.register("ana@tenshu.example", TestInbox.create())
        val edge = edgeOver(mail, rspamd)
        rspamd.reply = """{"score":20,"required_score":15,"action":"reject","symbols":{}}"""
        edge.client().use { c -> c.send("s@internet.example", listOf("ana@tenshu.example"), testMessage()) }
        assertEquals(0 to 0, store.counts(), "rspamd refused before anything was staged")
    }

    @Test
    fun anUnusableKey_defersItsOwnRecipient_andNobodyElse() {
        val mail = MailServerHarness().closing()
        val rspamd = FakeRspamd().closing()
        val ana = TestInbox.create()
        mail.register("ana@tenshu.example", ana)
        // Past the route that refuses it: nothing can be sealed to it.
        mail.register("zero@tenshu.example", TestInbox("%032x".format(1), "%016x".format(1), ByteArray(32), ByteArray(32)))
        edgeOver(mail, rspamd).client().use { c ->
            val replies = c.send("s@internet.example", listOf("zero@tenshu.example", "ana@tenshu.example"), testMessage())
            assertEquals(listOf(Replies.SENDER_OK, Replies.REGISTRY_UNAVAILABLE, Replies.RECIPIENT_OK, Replies.START_DATA, Replies.DELIVERED).map { it.line() }, replies)
        }
        assertEquals(1, mail.drain(ana).size)
    }

    @Test
    fun a404ThatIsNotTheRegistrys_isNeverUnknown() {
        val rspamd = FakeRspamd().closing()
        val mail = MailServerHarness().closing()
        // A base URL one path off: the same server, and no such route.
        val lost = TestEdge(RestMailServer(mail.url + "/v2", edgeHttp(), EDGE_SECRET), FakeCommitter(), RspamdClient(rspamd.url)).closing()
        lost.client().use { c ->
            c.command("MAIL FROM:<s@internet.example>")
            assertEquals(Replies.REGISTRY_UNAVAILABLE.line(), c.command("RCPT TO:<ana@tenshu.example>"))
        }
        edgeOver(mail, rspamd).client().use { c ->
            c.command("MAIL FROM:<s@internet.example>")
            assertEquals(Replies.UNKNOWN_RECIPIENT.line(), c.command("RCPT TO:<ana@tenshu.example>"))
        }
    }

    @Test
    fun aQuotedSender_andAHeloNoHeaderCarries_reachRspamd() {
        val mail = MailServerHarness().closing()
        val rspamd = FakeRspamd().closing()
        val ana = TestInbox.create()
        mail.register("ana@tenshu.example", ana)
        edgeOver(mail, rspamd).client().use { c ->
            c.command("XFORWARD NAME=client.example ADDR=192.0.2.10 HELO=b+00d+F6se")
            assertEquals(Replies.DELIVERED.line(), c.send("\"john doe\"@internet.example", listOf("ana@tenshu.example"), testMessage(), xforwardAddr = null).last())
        }
        val asked = rspamd.requests.single()
        assertEquals(listOf("\"john doe\"@internet.example"), asked["From"])
        assertEquals(null, asked["Helo"])
        assertEquals(listOf("client.example"), asked["Hostname"])
        assertEquals("\"john doe\"@internet.example", mail.drain(ana).single().first.mailFrom)
    }
}
