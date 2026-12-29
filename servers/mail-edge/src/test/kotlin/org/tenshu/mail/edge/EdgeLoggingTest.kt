package org.tenshu.mail.edge

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.PatternLayout
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.LoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxy
import ch.qos.logback.core.read.ListAppender
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.slf4j.LoggerFactory

/**
 * ⚠⚠ The edge logs no address, subject, message id or inbox id (§3.10 *Logging*): only the
 * client's address and each outcome. Every line of a run with a delivered, a refused, an unknown
 * and a failed message is read here, and none may hold any of the session's markers.
 */
class EdgeLoggingTest {

    private val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
    private val captured = ListAppender<ILoggingEvent>().apply { start() }
    private val closeables = ArrayList<AutoCloseable>()

    init {
        root.addAppender(captured)
    }

    @AfterTest
    fun close() {
        root.detachAppender(captured)
        closeables.asReversed().forEach { runCatching { it.close() } }
    }

    @Test
    fun aRunOfEveryOutcome_logsClientAndOutcomeOnly() {
        val mail = MailServerHarness().also { closeables += it }
        val rspamd = FakeRspamd().also { closeables += it }
        val ana = TestInbox.create()
        mail.register("anamarker@tenshu.example", ana)
        val http = edgeHttp().also { h -> closeables += AutoCloseable { h.close() } }
        val server = RestMailServer(mail.url, http, EDGE_SECRET)
        val edge = TestEdge(server, server, RspamdClient(rspamd.url), EdgeConfig(port = 0, domain = "tenshu.example")).also { closeables += it }

        val message = testMessage(subject = "SubjectMarker", body = "BodyMarker\r\n", from = "Fromname <frommarker@internet.example>")
        edge.client().use { c -> assertEquals(Replies.DELIVERED.line(), c.send("envmarker@internet.example", listOf("ana.marker+tag@tenshu.example"), message).last()) }
        edge.client().use { c ->
            c.command("MAIL FROM:<envmarker@internet.example>")
            c.command("RCPT TO:<unknownmarker@tenshu.example>")
            c.command("RCPT TO:<relaymarker@elsewhere.example>")
        }
        rspamd.reply = """{"score":30,"required_score":15,"action":"reject","symbols":{}}"""
        edge.client().use { c -> c.send("envmarker@internet.example", listOf("anamarker@tenshu.example"), message) }
        // A failure whose exception would name the URL, inbox id included, if it were logged whole.
        rspamd.reply = RSPAMD_CLEAN
        mail.close()
        edge.client().use { c -> c.send("envmarker@internet.example", listOf("anamarker@tenshu.example"), message) }

        val lines = captured.list.map { e -> e.formattedMessage + (e.throwableProxy?.let { " " + it.className + " " + it.message } ?: "") }
        assertTrue(lines.any { it == "transaction client=192.0.2.10 outcome=250" }, lines.joinToString("\n"))
        assertTrue(lines.any { it == "recipient client=- outcome=550" })
        val markers = listOf("marker", "Marker", "@tenshu", "@internet", "@elsewhere", ana.inboxId, ana.keyId, "SubjectMarker", "<crash@", "Message-ID")
        for (line in lines) {
            for (m in markers) assertFalse(m in line, "a log line holds $m: $line")
        }
    }

    @Test
    fun theLogPattern_masksAnAddressAndAnId_inAnyLineThatSlipsThrough() {
        val xml = javaClass.classLoader.getResource("logback.xml")!!.readText()
        val pattern = Regex("<pattern>(.*)</pattern>", RegexOption.DOT_MATCHES_ALL).find(xml)!!.groupValues[1]
            .replace("&lt;", "<").replace("&gt;", ">")
        val layout = PatternLayout().apply {
            context = LoggerFactory.getILoggerFactory() as LoggerContext
            this.pattern = pattern
            start()
        }
        val event = LoggingEvent(
            "x", root, ch.qos.logback.classic.Level.WARN,
            "failed for ana@tenshu.example at /inbox/00112233445566778899aabbccddeeff/stage", null, null,
        )
        event.setThrowableProxy(ThrowableProxy(IllegalStateException("POST https://mail/inbox/00112233445566778899aabbccddeeff for bob@tenshu.example")))
        val out = layout.doLayout(event)
        assertFalse("ana@" in out || "bob@" in out || "00112233445566778899aabbccddeeff" in out, out)
        assertTrue("***@tenshu.example" in out && "/inbox/<id>/stage" in out, out)
    }
}
