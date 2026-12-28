package org.tenshu.mail.server.inbox

/**
 * The **inbox queue and its chunk store** (`docs/proposals/mail-private-email-service.md` §3.10
 * *What the edge stores*; threat model A52): per inbox id, an ordered queue of sealed **headers**,
 * each with the sealed chunks of its raw message beside it.
 *
 * How the edge appends, so that its `250` follows a commit of everything:
 *  1. [stageChunk] each sealed chunk under a stage id the edge drew. A staged chunk is invisible
 *     to readers.
 *  2. [commit] the header with the stage id and chunk count. In one transaction it checks every
 *     chunk `0 until chunkCount` is staged, makes them the message's, and queues the header.
 *     Only after this returns may the edge answer `250`.
 *
 * Reading ([list], [chunk]) deletes nothing; [ack] deletes a header **and its chunks**. Unacked
 * mail expires after 30 days, as M0's does; a stage nobody committed after [STAGE_TTL_MS].
 *
 * ⚠⚠ It is a delivery log (`retention-quota-model.md` §2): the durable copy is the row a device
 * writes into the user's realm before it acks. It stores ciphertext the server cannot open, the
 * inbox id, sizes and times, and nothing else: no address, recipient, sender or account.
 */
interface InboxStore {

    sealed interface StageResult {
        data object Staged : StageResult

        /** With this chunk the inbox would pass a cap of [MailInboxLimits]: 429. */
        data object Full : StageResult
    }

    sealed interface CommitResult {
        data class Stored(val seq: Long) : CommitResult

        /** A chunk of `0 until chunkCount` is not staged, or one beyond it is: 409. Nothing changed. */
        data object ChunksMissing : CommitResult

        /** The message would pass the inbox's cap of queued messages or bytes: 429. Nothing changed. */
        data object InboxFull : CommitResult
    }

    class Header(val seq: Long, val header: ByteArray, val chunkCount: Int)

    /** One message of a [commitBatch]: a header for [inboxId], over the chunks staged under [stageId]. */
    class BatchItem(val inboxId: String, val stageId: String, val header: ByteArray, val chunkCount: Int)

    sealed interface BatchResult {
        /** Every item queued; [seqs] in the items' order. */
        data class Stored(val seqs: List<Long>) : BatchResult

        /** An item's chunks are not exactly `0 until chunkCount`: 409. Nothing changed. */
        data object ChunksMissing : BatchResult

        /** [inboxId], an item's inbox, would pass its cap: 429. Nothing changed. */
        data class InboxFull(val inboxId: String) : BatchResult

        /** [commitBatch]'s `stillRouted` answered false: 409. Nothing changed. */
        data object NotRouted : BatchResult
    }

    /**
     * Stages chunk [index] of [stageId]; staging the same index again replaces it. [StageResult.Full]
     * when the inbox already holds [MailInboxLimits.maxMessagesPerInbox] messages, or its queued bytes and
     * this stage would pass [MailInboxLimits.maxBytesPerInbox], so a message that could not be committed is
     * not staged whole (unless another is staged beside it: the commit checks again), or when the staged bytes of all its stages would pass their cap.
     */
    fun stageChunk(inboxId: String, stageId: String, index: Int, bytes: ByteArray, nowMs: Long, limits: MailInboxLimits): StageResult

    fun commit(
        inboxId: String,
        stageId: String,
        header: ByteArray,
        chunkCount: Int,
        nowMs: Long,
        expiresAtMs: Long,
        limits: MailInboxLimits,
    ): CommitResult

    /**
     * Commits every item of [items] in one transaction, or none (§3.10 *How a message passes the
     * edge*, the **batch commit**): one honest answer to `DATA` for all of a message's recipients, with
     * no partial delivery. [stillRouted] runs inside the transaction, before anything is written: the
     * route uses it to check the registry still sends each address where the edge sealed it.
     * ⚠⚠ Only after this returns [BatchResult.Stored] may the edge answer `250`.
     */
    fun commitBatch(
        items: List<BatchItem>,
        nowMs: Long,
        expiresAtMs: Long,
        limits: MailInboxLimits,
        stillRouted: () -> Boolean = { true },
    ): BatchResult

    /**
     * Drops every chunk staged under [stageId] for [inboxId] and not yet committed. Committed chunks
     * are untouched, so a drop after a commit is a no-op. ⚠⚠ Staged chunks count against the inbox's
     * staged-bytes cap until they go: a stage nobody will commit must be dropped, not left to the sweep.
     */
    fun dropStage(inboxId: String, stageId: String)

    /** Live headers with `seq > afterSeq`, oldest first, at most [limit]. Unknown inbox: empty. */
    fun list(inboxId: String, afterSeq: Long, limit: Int, nowMs: Long): List<Header>

    /** Chunk [index] of the live message [seq] in [inboxId], or `null`. */
    fun chunk(inboxId: String, seq: Long, index: Int, nowMs: Long): ByteArray?

    /** Deletes the named headers and their chunks; returns how many headers went. */
    fun ack(inboxId: String, seqs: Collection<Long>): Int

    /** Drops expired messages with their chunks, and stale stages. Returns headers dropped. */
    fun gcSweep(nowMs: Long): Int

    /** Headers and chunks held, committed or staged (test and health hook). */
    fun counts(): Pair<Int, Int>

    companion object {
        /** A stage nobody committed is dropped after a day: the edge commits within one SMTP session. */
        const val STAGE_TTL_MS: Long = 24L * 60L * 60L * 1_000L
    }
}

/** The inbox's caps; [MailServerConfig] fills them. */
data class MailInboxLimits(
    val maxMessagesPerInbox: Int = 1_000,
    val maxStagedBytesPerInbox: Long = 4L * MAX_INBOX_CHUNKS * MAX_INBOX_CHUNK_BYTES,
    /** Sealed chunk bytes of the queued messages. ⚠ The count alone lets one inbox hold 26 GB (T-ML-14). */
    val maxBytesPerInbox: Long = 1L shl 30,
)

/**
 * The largest sealed chunk: 1 MiB of message plus the AEAD's overhead and framing, with room.
 * ⚠ The edge cuts messages into 1 MiB chunks (`MailInboxWire`); a chunk past this is refused.
 */
const val MAX_INBOX_CHUNK_BYTES: Int = 1024 * 1024 + 1024

/** Chunks per message: 25 MiB (D11) in 1 MiB chunks, plus one. */
const val MAX_INBOX_CHUNKS: Int = 26

/** The largest sealed header. */
const val MAX_INBOX_HEADER_BYTES: Int = 16 * 1024

/** In-memory [InboxStore]; tests and dev mode without a database. ⚠ Not durable. */
class MemoryInboxStore : InboxStore {
    private class Message(val seq: Long, val inboxId: String, val header: ByteArray, val chunks: List<ByteArray>, val expiresAtMs: Long)
    private class Staged(val bytes: ByteArray, val createdAtMs: Long)

    private val lock = Any()
    private val messages = ArrayList<Message>()

    private fun queuedBytes(inboxId: String, nowMs: Long): Long =
        messages.filter { it.inboxId == inboxId && nowMs < it.expiresAtMs }.sumOf { m -> m.chunks.sumOf { it.size.toLong() } }

    private fun stagedBytes(inboxId: String, stageId: String): Long =
        staged.filterKeys { it.first == inboxId && it.second == stageId }.values.sumOf { it.bytes.size.toLong() }

    private val staged = HashMap<Triple<String, String, Int>, Staged>()
    private var nextSeq = 1L

    override fun stageChunk(inboxId: String, stageId: String, index: Int, bytes: ByteArray, nowMs: Long, limits: MailInboxLimits): InboxStore.StageResult =
        synchronized(lock) {
            val key = Triple(inboxId, stageId, index)
            if (messages.count { it.inboxId == inboxId && nowMs < it.expiresAtMs } >= limits.maxMessagesPerInbox) {
                return InboxStore.StageResult.Full
            }
            val held = staged.filterKeys { it.first == inboxId && it != key }.values.sumOf { it.bytes.size.toLong() }
            if (held + bytes.size > limits.maxStagedBytesPerInbox) return InboxStore.StageResult.Full
            val mine = stagedBytes(inboxId, stageId) - (staged[key]?.bytes?.size ?: 0)
            if (queuedBytes(inboxId, nowMs) + mine + bytes.size > limits.maxBytesPerInbox) return InboxStore.StageResult.Full
            staged[key] = Staged(bytes, nowMs)
            InboxStore.StageResult.Staged
        }

    override fun commit(
        inboxId: String,
        stageId: String,
        header: ByteArray,
        chunkCount: Int,
        nowMs: Long,
        expiresAtMs: Long,
        limits: MailInboxLimits,
    ): InboxStore.CommitResult = synchronized(lock) {
        val mine = staged.keys.filter { it.first == inboxId && it.second == stageId }.map { it.third }.toSet()
        if (mine != (0 until chunkCount).toSet()) return InboxStore.CommitResult.ChunksMissing
        if (messages.count { it.inboxId == inboxId && nowMs < it.expiresAtMs } >= limits.maxMessagesPerInbox) {
            return InboxStore.CommitResult.InboxFull
        }
        if (queuedBytes(inboxId, nowMs) + stagedBytes(inboxId, stageId) > limits.maxBytesPerInbox) return InboxStore.CommitResult.InboxFull
        val chunks = (0 until chunkCount).map { staged.remove(Triple(inboxId, stageId, it))!!.bytes }
        val seq = nextSeq++
        messages += Message(seq, inboxId, header, chunks, expiresAtMs)
        InboxStore.CommitResult.Stored(seq)
    }

    override fun commitBatch(
        items: List<InboxStore.BatchItem>,
        nowMs: Long,
        expiresAtMs: Long,
        limits: MailInboxLimits,
        stillRouted: () -> Boolean,
    ): InboxStore.BatchResult = synchronized(lock) {
        // A refused batch drops every item's stage: the edge's retry is a new session with new stage ids.
        fun refuse(result: InboxStore.BatchResult): InboxStore.BatchResult {
            items.forEach { item -> staged.keys.removeAll { it.first == item.inboxId && it.second == item.stageId } }
            return result
        }
        for (item in items) {
            val mine = staged.keys.filter { it.first == item.inboxId && it.second == item.stageId }.map { it.third }.toSet()
            if (mine != (0 until item.chunkCount).toSet()) return refuse(InboxStore.BatchResult.ChunksMissing)
        }
        for ((inboxId, adding) in items.groupingBy { it.inboxId }.eachCount()) {
            val queued = messages.count { it.inboxId == inboxId && nowMs < it.expiresAtMs }
            if (queued + adding > limits.maxMessagesPerInbox) return refuse(InboxStore.BatchResult.InboxFull(inboxId))
            val bytes = items.filter { it.inboxId == inboxId }.sumOf { stagedBytes(inboxId, it.stageId) }
            if (queuedBytes(inboxId, nowMs) + bytes > limits.maxBytesPerInbox) return refuse(InboxStore.BatchResult.InboxFull(inboxId))
        }
        if (!stillRouted()) return refuse(InboxStore.BatchResult.NotRouted)
        val seqs = items.map { item ->
            val chunks = (0 until item.chunkCount).map { staged.remove(Triple(item.inboxId, item.stageId, it))!!.bytes }
            val seq = nextSeq++
            messages += Message(seq, item.inboxId, item.header, chunks, expiresAtMs)
            seq
        }
        InboxStore.BatchResult.Stored(seqs)
    }

    override fun dropStage(inboxId: String, stageId: String): Unit = synchronized(lock) {
        staged.keys.removeAll { it.first == inboxId && it.second == stageId }
    }

    override fun list(inboxId: String, afterSeq: Long, limit: Int, nowMs: Long): List<InboxStore.Header> = synchronized(lock) {
        messages.asSequence()
            .filter { it.inboxId == inboxId && it.seq > afterSeq && nowMs < it.expiresAtMs }
            .take(limit)
            .map { InboxStore.Header(it.seq, it.header, it.chunks.size) }
            .toList()
    }

    override fun chunk(inboxId: String, seq: Long, index: Int, nowMs: Long): ByteArray? = synchronized(lock) {
        messages.firstOrNull { it.inboxId == inboxId && it.seq == seq && nowMs < it.expiresAtMs }?.chunks?.getOrNull(index)
    }

    override fun ack(inboxId: String, seqs: Collection<Long>): Int = synchronized(lock) {
        val wanted = seqs.toSet()
        val before = messages.size
        messages.removeAll { it.inboxId == inboxId && it.seq in wanted }
        before - messages.size
    }

    override fun gcSweep(nowMs: Long): Int = synchronized(lock) {
        val before = messages.size
        messages.removeAll { nowMs >= it.expiresAtMs }
        staged.entries.removeAll { nowMs - it.value.createdAtMs >= InboxStore.STAGE_TTL_MS }
        before - messages.size
    }

    override fun counts(): Pair<Int, Int> = synchronized(lock) { messages.size to (messages.sumOf { it.chunks.size } + staged.size) }
}
