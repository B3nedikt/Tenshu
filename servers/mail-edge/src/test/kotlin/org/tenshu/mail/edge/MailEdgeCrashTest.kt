package org.tenshu.mail.edge

import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.tenshu.mail.common.INBOX_CHUNK_BYTES
import org.tenshu.mail.server.inbox.InboxStore
import org.tenshu.mail.server.inbox.MailInboxLimits
import org.tenshu.mail.server.inbox.MemoryInboxStore

/**
 * ⭐ The crash test of M1b-2's exit (§3.10 *Steps*): **no `250` followed by lost mail.**
 *
 * The edge runs as production runs it, its own `main` in its own JVM, against the real mail server
 * in this JVM, and is killed with SIGKILL at each point a delivery can be in:
 *  - while the message is still arriving;
 *  - while rspamd checks it;
 *  - while the second recipient's chunks are being staged;
 *  - inside the batch commit, **after** the mail server committed it and before the edge could
 *    answer;
 * and, as the control, not at all.
 *
 * In every case the invariant is checked from both sides: whenever the client was told `250`,
 * every recipient's inbox holds the message, byte for byte; and a killed edge told nobody `250`, so
 * Postfix answers its client `451` and the sender retries. The last kill is the one way to get a
 * second copy (§3.10 *Known limits*): the retry is delivered again under a new delivery id, which is
 * the side to fail on.
 */
class MailEdgeCrashTest {

    private val store = HookedStore(MemoryInboxStore())
    private val mail = MailServerHarness(store = store)
    private val rspamd = FakeRspamd()
    private val ana = TestInbox.create()
    private val bob = TestInbox.create()
    private var edge: Process? = null
    private var port = 0

    init {
        mail.register("ana@tenshu.example", ana)
        mail.register("bob@tenshu.example", bob)
    }

    @AfterTest
    fun close() {
        edge?.destroyForcibly()?.waitFor()
        mail.close()
        rspamd.close()
    }

    /** Two recipients, three chunks each. */
    private val raw = testMessage(subject = "crash", body = "B".repeat(INBOX_CHUNK_BYTES * 2 + 100) + "\r\n")

    private fun startEdge(heap: String = "256m", environment: Map<String, String> = emptyMap()) {
        port = ServerSocket(0).use { it.localPort }
        val java = ProcessHandle.current().info().command().orElse("java")
        val builder = ProcessBuilder(
            java, "-XX:-CreateCoredumpOnCrash", "-Xmx$heap",
            "-cp", System.getProperty("java.class.path"),
            "org.tenshu.mail.edge.MainKt",
        )
        builder.environment().apply {
            put("PORT", port.toString())
            put("MAIL_SERVER_URL", mail.url)
            put("EDGE_CREDENTIAL", EDGE_SECRET)
            put("RSPAMD_URL", rspamd.url)
            put("MAIL_DOMAIN", "tenshu.example")
            putAll(environment)
        }
        builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD)
        edge = builder.start()
        val deadline = System.currentTimeMillis() + 60_000
        while (System.currentTimeMillis() < deadline) {
            if (runCatching { Socket("127.0.0.1", port).close() }.isSuccess) return
            check(edge!!.isAlive) { "the edge exited at start" }
            // wall-clock: the edge is a separate JVM starting up, with no event to wait on but its port.
            Thread.sleep(100)
        }
        error("the edge did not start")
    }

    private fun kill() {
        val p = edge ?: return
        p.destroyForcibly()
        check(p.waitFor(30, TimeUnit.SECONDS)) { "the edge did not die" }
    }

    /** Sends [raw] to both and answers the end-of-data reply, `null` when the edge died first. */
    private fun deliver(): String? = SmtpTestClient("127.0.0.1", port).use { c ->
        c.ehlo()
        c.command("XFORWARD ADDR=192.0.2.10")
        c.command("MAIL FROM:<sender@internet.example>")
        c.command("RCPT TO:<ana@tenshu.example>")
        c.command("RCPT TO:<bob@tenshu.example>")
        c.command("DATA")
        c.body(raw)
    }

    /** The invariant, from both sides. */
    private fun assertNoLostMail(reply: String?, expectCopies: Int) {
        if (reply?.startsWith("250") == true) {
            assertTrue(expectCopies >= 1)
        }
        for (inbox in listOf(ana, bob)) {
            val held = mail.drain(inbox)
            assertEquals(expectCopies, held.size)
            held.forEach { assertContentEquals(raw, it.second) }
        }
    }

    @Test
    fun noCrash_isTheControl() {
        startEdge()
        val reply = deliver()
        assertEquals(Replies.DELIVERED.line(), reply)
        assertNoLostMail(reply, expectCopies = 1)
    }

    /**
     * A message of nothing but empty lines, in the heap [EdgeConfig.messageMemoryBytes] asks for: it must hold no more
     * than its charge. An object per line takes about 350 MiB here.
     */
    @Test
    fun aMessageOfEmptyLines_fitsTheDocumentedHeap() {
        val mib = 1024 * 1024
        startEdge(heap = "325m", environment = mapOf("MESSAGE_MEMORY_BYTES" to (25 * mib).toString(), "MAX_CONCURRENT_DELIVERIES" to "1"))
        val body = ByteArray(24 * mib) { if (it % 2 == 0) SmtpSession.CR else SmtpSession.LF }
        val message = "From: s@internet.example\r\n".toByteArray() + body
        repeat(2) {
            SmtpTestClient("127.0.0.1", port, timeoutMs = 120_000).use { c ->
                c.ehlo()
                c.command("MAIL FROM:<s@internet.example>")
                c.command("RCPT TO:<ana@tenshu.example>")
                c.command("DATA")
                c.writeRaw(message)
                assertEquals(Replies.DELIVERED.line(), c.body(byteArrayOf()))
            }
        }
        assertEquals(2, mail.drain(ana).size)
    }

    @Test
    fun killedWhileTheMessageArrives_noReply_nothingStored() {
        startEdge()
        val reply = SmtpTestClient("127.0.0.1", port).use { c ->
            c.ehlo()
            c.command("MAIL FROM:<sender@internet.example>")
            c.command("RCPT TO:<ana@tenshu.example>")
            c.command("RCPT TO:<bob@tenshu.example>")
            c.command("DATA")
            c.writeBody(raw.copyOf(raw.size / 2))
            kill()
            runCatching { c.body(byteArrayOf()) }.getOrNull()
        }
        assertNull(reply)
        assertNoLostMail(reply, expectCopies = 0)
        assertEquals(0 to 0, store.counts())
    }

    @Test
    fun killedWhileRspamdChecks_noReply_nothingStored() {
        startEdge()
        rspamd.onCheck = { kill() }
        val reply = runCatching { deliver() }.getOrNull()
        assertNull(reply)
        assertNoLostMail(reply, expectCopies = 0)
        assertEquals(0 to 0, store.counts())
    }

    @Test
    fun killedWhileStaging_noReply_nothingCommitted_andTheRetryDelivers() {
        startEdge()
        var staged = 0
        store.onStage = { if (++staged == 4) kill() }
        val reply = runCatching { deliver() }.getOrNull()
        assertNull(reply)
        assertNoLostMail(reply, expectCopies = 0)
        assertTrue(store.counts().second > 0, "chunks were staged, invisibly; the mail server sweeps them after a day")

        // The sender retries, as Postfix's 451 told it to.
        store.onStage = {}
        startEdge()
        val retry = deliver()
        assertEquals(Replies.DELIVERED.line(), retry)
        assertNoLostMail(retry, expectCopies = 1)
    }

    @Test
    fun killedAfterTheCommit_beforeTheReply_noReply_andTheRetryIsADuplicate_neverALoss() {
        startEdge()
        store.afterCommit = { kill() }
        val reply = runCatching { deliver() }.getOrNull()
        assertNull(reply, "the edge died before it could answer 250")
        assertNoLostMail(reply, expectCopies = 1)

        store.afterCommit = {}
        startEdge()
        val retry = deliver()
        assertEquals(Replies.DELIVERED.line(), retry)
        assertNoLostMail(retry, expectCopies = 2)
        val ids = mail.drain(ana).map { it.first.deliveryId }
        assertNotEquals(ids[0], ids[1], "each copy has its own delivery id, so a device shows both")
    }

    /** The real store, with a hook in staging and one after a batch commit. */
    private class HookedStore(private val inner: InboxStore) : InboxStore by inner {
        @Volatile var onStage: () -> Unit = {}
        @Volatile var afterCommit: () -> Unit = {}

        override fun stageChunk(inboxId: String, stageId: String, index: Int, bytes: ByteArray, nowMs: Long, limits: MailInboxLimits): InboxStore.StageResult {
            onStage()
            return inner.stageChunk(inboxId, stageId, index, bytes, nowMs, limits)
        }

        override fun commitBatch(
            items: List<InboxStore.BatchItem>,
            nowMs: Long,
            expiresAtMs: Long,
            limits: MailInboxLimits,
            stillRouted: () -> Boolean,
        ): InboxStore.BatchResult = inner.commitBatch(items, nowMs, expiresAtMs, limits, stillRouted).also { afterCommit() }
    }
}
