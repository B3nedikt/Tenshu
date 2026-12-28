package org.tenshu.mail.edge

import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.int
import org.junit.Assume.assumeTrue
import org.tenshu.core.common.security.createDefaultSyncCryptoManager
import org.tenshu.mail.common.OpenedInboxHeader
import org.tenshu.mail.common.dmarcResultFor
import org.tenshu.mail.common.openInboxChunks
import org.tenshu.mail.common.openInboxHeader

/**
 * ⭐ M1b-2's exit, **over Postfix in a container** (§3.10 *Steps*, *M1b-2 as built*): every reply
 * the plan names, as a sender sees it through Postfix 3.8 configured as M1b-0 proved it
 * (`postscreen`, `smtpd_proxy_filter`, no `speed_adjust`), with real rspamd and the real mail server;
 * a multi-recipient message delivered once to each; and the edge killed mid-`DATA`.
 *
 * ⚠ Runs only inside `servers/mail-edge/postfix-test/run.sh`, which starts the containers and sets
 * the `MAIL_EDGE_POSTFIX_*` variables; anywhere else every test is skipped, and the script fails a
 * run in which they were.
 */
class PostfixContainerTest {

    private val smtp = System.getenv("MAIL_EDGE_POSTFIX_SMTP")
    private val mailServer = System.getenv("MAIL_EDGE_POSTFIX_MAIL_SERVER")
    private val box = System.getenv("MAIL_EDGE_POSTFIX_CONTAINER")
    private val mailServerContainer = System.getenv("MAIL_EDGE_POSTFIX_MAIL_SERVER_CONTAINER")
    private val http = HttpClient.newBuilder().proxy(ProxySelector.of(null)).build()
    private val crypto = createDefaultSyncCryptoManager()
    private val json = Json { ignoreUnknownKeys = true }

    @BeforeTest
    fun onlyWithTheStack() {
        assumeTrue("the container stack is not up (run postfix-test/run.sh)", smtp != null && mailServer != null && box != null && mailServerContainer != null)
        waitForMailServer()
        waitForEdge()
    }

    // --- the stack -----------------------------------------------------------------------------

    private fun client(): SmtpTestClient {
        val (host, port) = smtp!!.split(':')
        return SmtpTestClient(host, port.toInt(), timeoutMs = 120_000).also { it.ehlo("sender.example") }
    }

    private fun docker(vararg args: String): Int {
        val p = ProcessBuilder(listOf("docker") + args).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        check(p.waitFor(120, TimeUnit.SECONDS))
        return p.exitValue()
    }

    private fun get(path: String): HttpResponse<ByteArray> =
        http.send(HttpRequest.newBuilder(URI.create("$mailServer$path")).GET().build(), HttpResponse.BodyHandlers.ofByteArray())

    private fun post(path: String, body: String, account: String? = null): Int =
        http.send(
            HttpRequest.newBuilder(URI.create("$mailServer$path"))
                .header("Content-Type", "application/json")
                .apply { account?.let { header("X-Dev-Sender", it) } }
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.discarding(),
        ).statusCode()

    private fun waitForMailServer() = waitFor("the mail server") { runCatching { get("/health").statusCode() == 200 }.getOrDefault(false) }

    /** The edge answers on 10025 inside the box (it restarts after a kill). */
    private fun waitForEdge() = waitFor("the edge") {
        docker("exec", box!!, "bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/10025") == 0
    }

    private fun waitFor(what: String, ok: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 120_000
        while (System.currentTimeMillis() < deadline) {
            if (ok()) return
            // wall-clock: containers starting up, outside this process, with no event to wait on.
            Thread.sleep(500)
        }
        error("$what did not come up")
    }

    /** A registered address: its own account, its own fresh key and inbox. */
    private fun register(name: String): TestInbox {
        val pair = crypto.generateKeyPair()
        val inbox = TestInbox(randomHex(32), randomHex(16), pair.publicKey, pair.privateKey)
        val body = """{"address":"$name@tenshu.example","inboxId":"${inbox.inboxId}","keyId":"${inbox.keyId}","publicKey":"${Base64.getEncoder().encodeToString(inbox.publicKey)}"}"""
        assertEquals(204, post("/registry", body, account = "account-$name"), "registering $name")
        return inbox
    }

    private fun randomHex(chars: Int) = org.tenshu.core.common.util.nextSecureRandomBytes(chars / 2).joinToString("") { "%02x".format(it) }

    /** Everything queued in [inbox], opened with its key, then acked: the header and the raw bytes. */
    private fun drain(inbox: TestInbox): List<Pair<org.tenshu.mail.common.InboxHeader, ByteArray>> {
        val listed = json.parseToJsonElement(String(get("/inbox/${inbox.inboxId}").body())).jsonObject["messages"]!!.jsonArray
        val out = listed.map { m ->
            val o = m.jsonObject
            val seq = o["seq"]!!.jsonPrimitive.long
            val frame = Base64.getDecoder().decode(o["header"]!!.jsonPrimitive.content)
            val header = (openInboxHeader(crypto, frame, inbox.inboxId) { id -> inbox.privateKey.takeIf { id == inbox.keyId } } as OpenedInboxHeader.Opened).header
            val chunks = (0 until o["chunkCount"]!!.jsonPrimitive.int).map { get("/inbox/${inbox.inboxId}/$seq/$it").body() }
            Triple(seq, header, openInboxChunks(crypto, header, chunks) ?: error("chunks did not open"))
        }
        if (out.isNotEmpty()) post("/inbox/${inbox.inboxId}/ack", """{"seqs":[${out.joinToString(",") { it.first.toString() }}]}""")
        return out.map { it.second to it.third }
    }

    /** Postfix prepends its `Received:` line; what follows it is the sender's message, byte for byte. */
    private fun assertCarries(sent: ByteArray, delivered: ByteArray) {
        val text = String(delivered, Charsets.ISO_8859_1)
        assertTrue(text.startsWith("Received: from "), "Postfix's Received line comes first")
        assertContentEquals(sent, delivered.copyOfRange(delivered.size - sent.size, delivered.size))
    }

    private fun message(tag: String, body: String = "PFXMARKER body of $tag\r\n", from: String = "Sender <sender@internet.example>", extraHeaders: String = "") =
        testMessage(subject = "PFXMARKER-$tag", body = body, from = from, extraHeaders = extraHeaders)

    private fun send(to: List<String>, raw: ByteArray, from: String = "sender@internet.example", declareSize: Boolean = true): List<String?> =
        client().use { it.send(from, to, raw, xforwardAddr = null, declareSize = declareSize) }

    // --- the replies ---------------------------------------------------------------------------

    @Test
    fun aMultiRecipientMessage_throughPostfix_isDeliveredOnceToEach() {
        val ana = register("anatest")
        val bob = register("bobtest")
        val raw = message("multi")
        val replies = send(listOf("anatest@tenshu.example", "bobtest@tenshu.example", "ana.test+x@tenshu.example"), raw)
        assertEquals(
            listOf("250 2.1.0 Ok", "250 2.1.5 Ok", "250 2.1.5 Ok", "250 2.1.5 Ok", "354 End data with <CR><LF>.<CR><LF>", "250 2.0.0 Ok: delivered"),
            replies,
        )
        for ((inbox, rcpt) in listOf(ana to "anatest@tenshu.example", bob to "bobtest@tenshu.example")) {
            val (header, delivered) = drain(inbox).single()
            assertCarries(raw, delivered)
            assertEquals(rcpt, header.rcptTo, "the first of ana's two spellings")
            assertEquals(rcpt, header.registered)
            assertTrue(!header.spam)
            assertEquals("sender@internet.example", header.mailFrom)
            assertTrue(header.spf.isNotEmpty())
        }
    }

    @Test
    fun anUnknownRecipient_is550_5_1_1_inTheSession() {
        client().use { c ->
            assertEquals("250 2.1.0 Ok", c.command("MAIL FROM:<sender@internet.example>"))
            assertEquals("550 5.1.1 Recipient address rejected: user unknown", c.command("RCPT TO:<nobody-here@tenshu.example>"))
        }
    }

    @Test
    fun anotherDomain_isRefusedAsRelaying_byPostfix() {
        client().use { c ->
            c.command("MAIL FROM:<sender@internet.example>")
            val reply = c.command("RCPT TO:<someone@elsewhere.example>")!!
            assertTrue(reply.startsWith("554 5.7.1"), reply)
        }
    }

    @Test
    fun aMessageOverTheLimit_is552_5_3_4_declaredOrSent() {
        register("sizetest")
        client().use { c -> assertTrue(c.command("MAIL FROM:<sender@internet.example> SIZE=30000000")!!.startsWith("552 5.3.4")) }
        val big = message("big", body = ("x".repeat(998) + "\r\n").repeat(27_000))
        // Not declared in MAIL FROM, so Postfix finds it while the message arrives.
        val reply = send(listOf("sizetest@tenshu.example"), big, declareSize = false).last()!!
        assertTrue(reply.startsWith("552 5.3.4"), reply)
    }

    @Test
    fun moreThanOneFrom_is550_5_7_1() {
        register("fromtest")
        val reply = send(listOf("fromtest@tenshu.example"), message("twofrom", from = "a@internet.example, b@internet.example")).last()
        assertEquals("550 5.7.1 Message refused: it must have exactly one From address", reply)
    }

    /**
     * A sender with a domain of its own and a real DMARC pass for it (`rspamd-local.d/options.inc`), who writes another
     * in `From`. ⚠⚠ Whatever rspamd makes of the header, the pass must never hold for the domain a device shows.
     */
    @Test
    fun aDmarcPass_namesTheDomainItIsFor_andNeverHoldsForAnother() {
        val inbox = register("dmarctest")
        val to = listOf("dmarctest@tenshu.example")
        fun deliver(tag: String, from: String) = send(to, message(tag, from = from), from = "mallory@evil.example").last()

        assertEquals("250 2.0.0 Ok: delivered", deliver("honest", "Mallory <mallory@evil.example>"))
        val honest = drain(inbox).single().first
        assertEquals("pass" to "evil.example", honest.dmarc to honest.dmarcDomain, "rspamd's own check, with its own records")
        assertEquals("pass", honest.dmarcResultFor("mallory@evil.example"))

        val hidden = ("X-A: a\rFrom: mallory@evil.example\rTo: x@tenshu.example\rSubject: PFXMARKER\r\rjunk\r\n" +
            "From: CEO <ceo@bank.example>\r\nSubject: PFXMARKER-cr\r\n\r\nPFXMARKER\r\n").toByteArray()
        assertEquals("250 2.0.0 Ok: delivered", send(to, hidden, from = "mallory@evil.example").last())
        assertEquals("fail", drain(inbox).single().first.dmarc, "a bare CR ends a line for rspamd alone")

        // Taken, since names may say anything and real mail is sloppy. ⚠⚠ `dmarc` itself must not pass: an app that
        // does not know `dmarcDomain` reads nothing else.
        for ((tag, from) in listOf(
            "plain" to "CEO <ceo@bank.example>",
            "encoded" to "=?utf-8?Q?mallory=40evil.example?= <ceo@bank.example>",
            "angle" to "=?utf-8?Q?=3Cmallory=40evil.example=3E=2C?= <ceo@bank.example>",
            "quoted" to "\"mallory@evil.example\" <ceo@bank.example>",
            "nocomma" to "mallory@evil.example ceo@bank.example",
            "comment" to "<mallory@evil.example> (<ceo@bank.example>)",
            "group" to "mallory@evil.example: <ceo@bank.example>",
            "colon" to "mallory@evil.example x: ceo@bank.example",
            "blankfold" to "mallory@evil.example\r\n \r\n From: ceo@bank.example",
            "unclosed" to "(x <ceo@bank.example>\" mallory@evil.example",
        )) {
            val reply = deliver(tag, from)
            val delivered = drain(inbox)
            assertEquals(if (reply!!.startsWith("250")) 1 else 0, delivered.size, "$tag: $reply")
            delivered.forEach { (header, _) -> assertNotEquals("pass", header.dmarc, tag) }
            if (tag in listOf("colon", "blankfold", "unclosed")) {
                assertEquals("fail", delivered.single().first.dmarc, "$tag: rspamd passes evil.example, and a device shows the bank")
            }
        }
    }

    /** A provider that passes LF.CRLF on lets its user write a second message, from anyone there, into its first. */
    @Test
    fun oneDataIsOneMessage_whateverItsLineEnds() {
        val inbox = register("smuggletest")
        val smuggled = "MAIL FROM:<admin@provider.example>\r\nRCPT TO:<smuggletest@tenshu.example>\r\nDATA\r\n" +
            "From: admin@provider.example\r\nSubject: PFXMARKER-smuggled\r\n\r\nPFXMARKER\r\n"
        client().use { c ->
            c.command("MAIL FROM:<user@provider.example>")
            assertEquals("250 2.1.5 Ok", c.command("RCPT TO:<smuggletest@tenshu.example>"))
            assertEquals("354 End data with <CR><LF>.<CR><LF>", c.command("DATA"))
            c.writeRaw(("From: user@provider.example\r\nSubject: PFXMARKER-outer\r\n\r\nhello\n.\r\n$smuggled").toByteArray())
            assertEquals("250 2.0.0 Ok: delivered", c.body(byteArrayOf()))
            assertEquals("221 2.0.0 Bye", c.command("QUIT"), "nothing more was answered: the rest was message text")
        }
        val (header, raw) = drain(inbox).single()
        assertEquals("user@provider.example", header.mailFrom)
        assertTrue("MAIL FROM:<admin@provider.example>" in String(raw, Charsets.ISO_8859_1), "text of the one message")
    }

    @Test
    fun aQuotedSender_isDelivered_andOneOutsideAscii_isToldAtOnce() {
        val inbox = register("quotedtest")
        val (host, port) = smtp!!.split(':')
        SmtpTestClient(host, port.toInt()).use { c -> assertTrue(c.ehlo("sender.example").none { "SMTPUTF8" in it }) }
        assertEquals("250 2.0.0 Ok: delivered", send(listOf("quotedtest@tenshu.example"), message("quoted"), from = "\"john doe\"@internet.example").last())
        assertEquals("\"john doe\"@internet.example", drain(inbox).single().first.mailFrom)
        client().use { c ->
            val replies = listOf("MAIL FROM:<jörg@internet.example>", "RCPT TO:<quotedtest@tenshu.example>").map { c.command(it) }
            assertTrue(replies.any { it!!.startsWith("5") }, "refused for good before any message: $replies")
        }
    }

    @Test
    fun spamAboveTheRejectScore_is550_5_7_1_fromRealRspamd() {
        val inbox = register("spamtest")
        val gtube = message("gtube", body = "XJS*C4JDBQADN1.NSBN3*2IDNEN*GTUBE-STANDARD-ANTI-UBE-TEST-EMAIL*C.34X\r\n")
        assertEquals("550 5.7.1 Message refused as spam", send(listOf("spamtest@tenshu.example"), gtube).last())
        assertTrue(drain(inbox).isEmpty())
    }

    @Test
    fun pastTheRecipientCap_is452_4_5_3() {
        listOf("captesta", "captestb", "captestc", "captestd").forEach { register(it) }
        client().use { c ->
            c.command("MAIL FROM:<sender@internet.example>")
            listOf("captesta", "captestb", "captestc").forEach { assertEquals("250 2.1.5 Ok", c.command("RCPT TO:<$it@tenshu.example>")) }
            assertEquals("452 4.5.3 Too many recipients", c.command("RCPT TO:<captestd@tenshu.example>"))
        }
    }

    @Test
    fun aFullInbox_is452_4_2_2() {
        val inbox = register("fulltest")
        repeat(3) { assertEquals("250 2.0.0 Ok: delivered", send(listOf("fulltest@tenshu.example"), message("fill$it")).last()) }
        assertEquals("452 4.2.2 Mailbox full, try again later", send(listOf("fulltest@tenshu.example"), message("over")).last())
        assertEquals(3, drain(inbox).size)
    }

    @Test
    fun rspamdThatIsDown_is451_4_3_0() {
        val inbox = register("rspamdtest")
        assertEquals(0, docker("exec", box!!, "pkill", "-9", "-x", "rspamd"))
        try {
            assertEquals("451 4.3.0 Temporary failure, try again later", send(listOf("rspamdtest@tenshu.example"), message("norspamd")).last())
        } finally {
            docker("exec", box, "rspamd", "-u", "_rspamd", "-g", "_rspamd")
            waitFor("rspamd") { docker("exec", box, "bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/11333") == 0 }
        }
        assertTrue(drain(inbox).isEmpty())
    }

    @Test
    fun aMailServerThatIsDown_is451_4_3_0() {
        register("downtest")
        assertEquals(0, docker("stop", mailServerContainer!!))
        try {
            client().use { c ->
                c.command("MAIL FROM:<sender@internet.example>")
                assertEquals("451 4.3.0 Temporary failure, try again later", c.command("RCPT TO:<downtest@tenshu.example>"))
            }
        } finally {
            docker("start", mailServerContainer)
            waitForMailServer()
        }
    }

    // --- the crash test ------------------------------------------------------------------------

    @Test
    fun theEdgeKilledMidData_isA451FromPostfix_andTheRetryIsDeliveredOnce() {
        val inbox = register("crashtest")
        val raw = message("crash", body = ("y".repeat(998) + "\r\n").repeat(4_000))
        val reply = client().use { c ->
            c.command("MAIL FROM:<sender@internet.example>")
            assertEquals("250 2.1.5 Ok", c.command("RCPT TO:<crashtest@tenshu.example>"))
            assertEquals("354 End data with <CR><LF>.<CR><LF>", c.command("DATA"))
            c.writeBody(raw.copyOf(raw.size / 2))
            // The edge has answered 354, so it is mid-DATA. Kill it and wait until that process is
            // gone before sending the rest (the box's restart loop then starts a new one).
            val killed = docker(
                "exec", box!!, "bash", "-c",
                "pid=$(pgrep -o -f 'java.*mail-edge-all.jar') && kill -9 \$pid && while kill -0 \$pid 2>/dev/null; do sleep 0.05; done",
            )
            assertEquals(0, killed)
            c.writeBody(raw.copyOfRange(raw.size / 2, raw.size))
            c.body(byteArrayOf())
        }
        assertTrue(reply != null && reply.startsWith("451 4.3.0"), "Postfix answers the sender 451, so it retries: $reply")
        assertTrue(drain(inbox).isEmpty(), "nothing was committed")
        // The sender retries once the edge is back.
        waitForEdge()
        assertEquals("250 2.0.0 Ok: delivered", send(listOf("crashtest@tenshu.example"), raw).last())
        assertCarries(raw, drain(inbox).single().second)
    }
}
