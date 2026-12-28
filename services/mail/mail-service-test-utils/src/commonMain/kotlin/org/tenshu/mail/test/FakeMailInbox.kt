package org.tenshu.mail.test

import org.tenshu.mail.common.MailInboxAppender
import org.tenshu.mail.common.MailInboxReader
import org.tenshu.mail.common.MailRelayException

/**
 * An in-memory inbox queue with the mail server's semantics (`:mail-server`'s `InboxStore`):
 * chunks are staged, a commit makes them a message only when every one is there, reading deletes
 * nothing, and an ack deletes a header with its chunks. The test hooks below break it on purpose.
 */
class FakeMailInbox : MailInboxReader, MailInboxAppender {

    class Message(val seq: Long, val inboxId: String, val header: ByteArray, val chunks: MutableList<ByteArray?>)

    private val staged = HashMap<Pair<String, String>, MutableMap<Int, ByteArray>>()
    val messages = ArrayList<Message>()
    private var nextSeq = 1L

    /** While set, every device call fails this way, as an unreachable server does. */
    var failWith: MailRelayException.Kind? = null

    /** The next this many acks fail as a transport failure, after which acks work again: a crash between the write and the ack. */
    var failAcks: Int = 0

    /** While set, every ack waits for it: two devices then both read a header before either acks it. */
    var ackGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    /** Every ack asked for, in order, as `(inboxId, seqs)`. */
    val acked = ArrayList<Pair<String, List<Long>>>()

    override suspend fun stage(inboxId: String, stageId: String, index: Int, sealedChunk: ByteArray) {
        staged.getOrPut(inboxId to stageId) { HashMap() }[index] = sealedChunk
    }

    override suspend fun commit(inboxId: String, stageId: String, header: ByteArray, chunkCount: Int): Long {
        val chunks = staged[inboxId to stageId] ?: emptyMap()
        if (chunks.keys != (0 until chunkCount).toSet()) throw MailRelayException(MailRelayException.Kind.TRANSPORT, "chunks missing")
        staged.remove(inboxId to stageId)
        val seq = nextSeq++
        messages += Message(seq, inboxId, header, (0 until chunkCount).map { chunks.getValue(it) }.toMutableList())
        return seq
    }

    override suspend fun list(inboxId: String, afterSeq: Long): List<MailInboxReader.QueuedHeader> {
        failWith?.let { throw MailRelayException(it, "list: $it") }
        return messages.filter { it.inboxId == inboxId && it.seq > afterSeq }.take(PAGE)
            .map { MailInboxReader.QueuedHeader(it.seq, it.header, it.chunks.size) }
    }

    /** How many chunk reads were asked of this inbox. */
    var chunkReads: Int = 0

    override suspend fun chunk(inboxId: String, seq: Long, index: Int): ByteArray? {
        failWith?.let { throw MailRelayException(it, "chunk: $it") }
        chunkReads++
        return messages.firstOrNull { it.inboxId == inboxId && it.seq == seq }?.chunks?.getOrNull(index)
    }

    override suspend fun ack(inboxId: String, seqs: List<Long>) {
        failWith?.let { throw MailRelayException(it, "ack: $it") }
        if (failAcks > 0) {
            failAcks--
            throw MailRelayException(MailRelayException.Kind.TRANSPORT, "ack lost")
        }
        if (seqs.isEmpty()) return
        ackGate?.await()
        acked += inboxId to seqs
        messages.removeAll { it.inboxId == inboxId && it.seq in seqs }
    }

    /** Queues a copy of [message] again under a new seq, as a server replaying an old header would. */
    fun replay(message: Message): Long {
        val seq = nextSeq++
        messages += Message(seq, message.inboxId, message.header.copyOf(), message.chunks.map { it?.copyOf() }.toMutableList())
        return seq
    }

    /** Headers and chunks queued in [inboxId]. */
    fun queued(inboxId: String): List<Message> = messages.filter { it.inboxId == inboxId }

    private companion object {
        const val PAGE = 64
    }
}
