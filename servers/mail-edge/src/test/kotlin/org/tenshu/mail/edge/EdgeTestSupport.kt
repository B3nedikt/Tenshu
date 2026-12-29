package org.tenshu.mail.edge

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Socket
import org.tenshu.core.common.security.createDefaultSyncCryptoManager
import org.tenshu.mail.common.MailInboxRegistration

/** A plain SMTP client, as Postfix's proxy side speaks to the edge: one command, one reply. */
class SmtpTestClient(host: String, port: Int, timeoutMs: Int = 30_000) : AutoCloseable {
    private val socket = Socket(host, port).apply { soTimeout = timeoutMs }
    private val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
    private val out: OutputStream = socket.getOutputStream()

    /** The greeting. */
    val greeting: String = readReply()

    /** Sends [line] and answers the last line of the reply (`250 2.1.5 Ok`), or `null` if the connection ended. */
    fun command(line: String): String? {
        out.write("$line\r\n".toByteArray(Charsets.UTF_8))
        out.flush()
        return readReplyOrNull()
    }

    /** `EHLO`'s whole reply, one line per entry. */
    fun ehlo(name: String = "postfix.test"): List<String> {
        out.write("EHLO $name\r\n".toByteArray())
        out.flush()
        val lines = ArrayList<String>()
        while (true) {
            val line = reader.readLine() ?: break
            lines += line
            if (line.length < 4 || line[3] != '-') break
        }
        return lines
    }

    /** Sends [raw], dot-stuffed, then the final `.`, and answers the reply; `null` if the connection ended. */
    fun body(raw: ByteArray): String? {
        writeBody(raw)
        out.write(".\r\n".toByteArray())
        out.flush()
        return readReplyOrNull()
    }

    /** Sends [raw], dot-stuffed, and no final `.`: a client still sending. */
    fun writeBody(raw: ByteArray) {
        val text = String(raw, Charsets.ISO_8859_1)
        val stuffed = text.split("\r\n").joinToString("\r\n") { if (it.startsWith(".")) ".$it" else it }
        out.write(stuffed.toByteArray(Charsets.ISO_8859_1))
        if (!text.endsWith("\r\n")) out.write("\r\n".toByteArray())
        out.flush()
    }

    /** Sends [bytes] as they are: nothing here starts a line with a dot. */
    fun writeRaw(bytes: ByteArray) {
        out.write(bytes)
        out.flush()
    }

    /** One whole transaction; answers each reply in order (MAIL, every RCPT, DATA, end of data). */
    fun send(from: String, to: List<String>, raw: ByteArray, xforwardAddr: String? = "192.0.2.10", declareSize: Boolean = true): List<String?> {
        val replies = ArrayList<String?>()
        xforwardAddr?.let { command("XFORWARD NAME=client.example ADDR=$it HELO=client.example") }
        replies += command("MAIL FROM:<$from>" + if (declareSize) " SIZE=${raw.size}" else "")
        to.forEach { replies += command("RCPT TO:<$it>") }
        val data = command("DATA")
        replies += data
        replies += if (data?.startsWith("354") == true) body(raw) else null
        return replies
    }

    private fun readReply(): String = readReplyOrNull() ?: error("connection closed")

    /** The next reply the server sends unasked (an idle timeout), `null` once the session closed. */
    fun awaitUnsolicited(): String? = readReplyOrNull()

    private fun readReplyOrNull(): String? = try {
        var last: String? = null
        while (true) {
            val line = reader.readLine() ?: break
            last = line
            if (line.length < 4 || line[3] != '-') break
        }
        last
    } catch (e: java.net.SocketException) {
        null
    }

    override fun close() {
        runCatching { socket.close() }
    }
}

/** A message with [subject] and [body]; [from] is its `From` header's value. */
fun testMessage(
    subject: String = "Hello",
    body: String = "Hi there.\r\n",
    from: String = "Sender <sender@internet.example>",
    extraHeaders: String = "",
): ByteArray =
    ("From: $from\r\nTo: someone@tenshu.example\r\nSubject: $subject\r\nMessage-ID: <$subject@internet.example>\r\n$extraHeaders" +
        "Date: Tue, 15 Dec 2026 10:00:00 +0000\r\n\r\n$body").toByteArray(Charsets.UTF_8)

/** A registered inbox with its private key, for tests that open what the edge sealed. */
class TestInbox(val inboxId: String, val keyId: String, val publicKey: ByteArray, val privateKey: ByteArray) {
    val registration get() = MailInboxRegistration(inboxId, keyId, publicKey)

    companion object {
        private var counter = 0
        fun create(): TestInbox {
            val pair = createDefaultSyncCryptoManager().generateKeyPair()
            val n = synchronized(this) { ++counter }
            return TestInbox("%032x".format(n.toLong() + 0xab00), "%016x".format(n.toLong() + 0xcd00), pair.publicKey, pair.privateKey)
        }
    }
}

class FakeRegistry(private val entries: MutableMap<String, MailInboxRegistration> = HashMap()) : EdgeRegistry {
    @Volatile var unavailable = false
    val asked = ArrayList<String>()

    fun put(canonical: String, inbox: TestInbox) { entries[canonical] = inbox.registration }

    override suspend fun lookup(canonicalAddress: String): MailInboxRegistration? {
        synchronized(asked) { asked += canonicalAddress }
        if (unavailable) throw EdgeUnavailable()
        return entries[canonicalAddress]
    }
}

class FakeCommitter : InboxCommitter {
    val staged = ArrayList<Triple<String, String, Int>>()
    val chunks = HashMap<Pair<String, Int>, ByteArray>()
    val batches = ArrayList<List<InboxCommitter.BatchItem>>()
    @Volatile var stageOutcome: InboxCommitter.StageOutcome? = InboxCommitter.StageOutcome.STAGED
    @Volatile var batchOutcome: InboxCommitter.BatchOutcome? = InboxCommitter.BatchOutcome.Committed
    @Volatile var stageDelayMs = 0L

    override suspend fun stage(inboxId: String, stageId: String, index: Int, sealedChunk: ByteArray): InboxCommitter.StageOutcome {
        if (stageDelayMs > 0) kotlinx.coroutines.delay(stageDelayMs)
        synchronized(staged) {
            staged += Triple(inboxId, stageId, index)
            chunks[stageId to index] = sealedChunk
        }
        return stageOutcome ?: throw EdgeUnavailable()
    }

    override suspend fun commitBatch(items: List<InboxCommitter.BatchItem>): InboxCommitter.BatchOutcome {
        synchronized(batches) { batches += items }
        return batchOutcome ?: throw EdgeUnavailable()
    }
    val dropped = ArrayList<Pair<String, String>>()

    override suspend fun dropStage(inboxId: String, stageId: String) {
        synchronized(dropped) { dropped += inboxId to stageId }
    }
}

/** Opens what [committer] was given for [inbox]: the header and the raw message, with real cryptography. */
fun FakeCommitter.opened(inbox: TestInbox): List<Pair<org.tenshu.mail.common.InboxHeader, ByteArray>> {
    val crypto = createDefaultSyncCryptoManager()
    return batches.flatten().filter { it.registration.inboxId == inbox.inboxId }.map { item ->
        val opened = org.tenshu.mail.common.openInboxHeader(crypto, item.header, inbox.inboxId) { id -> inbox.privateKey.takeIf { id == inbox.keyId } }
        val header = (opened as org.tenshu.mail.common.OpenedInboxHeader.Opened).header
        val raw = org.tenshu.mail.common.openInboxChunks(crypto, header, (0 until item.chunkCount).map { chunks[item.stageId to it] })
        header to (raw ?: error("chunks did not open"))
    }
}

class FakeSpam : SpamFilter {
    @Volatile var verdict: SpamVerdict? = SpamVerdict(SpamVerdict.Action.ACCEPT, 0.5, spf = "pass", dkim = "pass", dmarc = "pass", dmarcDomain = "internet.example")
    val seen = ArrayList<SessionFacts>()

    override suspend fun check(raw: ByteArray, facts: SessionFacts): SpamVerdict {
        synchronized(seen) { seen += facts }
        return verdict ?: throw EdgeUnavailable()
    }
}

/** An edge on a free loopback port over the given fakes. */
class TestEdge(
    val registry: EdgeRegistry = FakeRegistry(),
    val committer: InboxCommitter = FakeCommitter(),
    val spam: SpamFilter = FakeSpam(),
    config: EdgeConfig = EdgeConfig(port = 0, domain = "tenshu.example", hostname = "mx.tenshu.example"),
    floodCap: FloodCap = FloodCap(config.floodCapPerHour, config.floodCapBytesPerHour),
) : AutoCloseable {
    val config = config
    val delivery = Delivery(config, createDefaultSyncCryptoManager(), spam, committer)
    private val server = MailEdgeServer(config, registry, delivery, floodCap).start()

    val port: Int get() = server.port

    fun client(): SmtpTestClient = SmtpTestClient("127.0.0.1", port).also { it.ehlo() }

    override fun close() = server.close()
}
