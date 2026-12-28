package org.tenshu.mail.common

/**
 * The inbox routes of the mail server, as a **device** uses them
 * (`docs/proposals/mail-private-email-service.md` §3.10 *Draining*): list headers, fetch chunks,
 * ack. All anonymous: the inbox id is the capability. Every method throws [MailRelayException],
 * and only that, when the server could not do what was asked.
 */
interface MailInboxReader {

    /** One queued header frame. [seq] only ever grows, and is what [ack] names. */
    class QueuedHeader(val seq: Long, val header: ByteArray, val chunkCount: Int)

    /** Headers queued in [inboxId] after [afterSeq], oldest first, one page. Deletes nothing. */
    suspend fun list(inboxId: String, afterSeq: Long = 0L): List<QueuedHeader>

    /** Chunk [index] of message [seq], or `null` when the server holds no such chunk. */
    suspend fun chunk(inboxId: String, seq: Long, index: Int): ByteArray?

    /** Deletes the named headers and their chunks. Naming one already gone is not an error. */
    suspend fun ack(inboxId: String, seqs: List<Long>)
}

/**
 * The inbox routes as **the edge** uses them: stage each sealed chunk, then commit the header.
 * Both need the edge's service credential.
 */
interface MailInboxAppender {

    suspend fun stage(inboxId: String, stageId: String, index: Int, sealedChunk: ByteArray)

    /** Commits the header once every chunk is staged; returns its `seq`. Only after this may the edge answer `250`. */
    suspend fun commit(inboxId: String, stageId: String, header: ByteArray, chunkCount: Int): Long
}

/**
 * Appends [delivery] to [inboxId] as the edge does (§3.10 *What the edge stores*): every chunk
 * staged under [stageId], then the header committed with them. Returns the header's `seq`.
 *
 * @param stageId 32 hex characters, fresh per delivery.
 */
suspend fun MailInboxAppender.append(inboxId: String, stageId: String, delivery: SealedInboxDelivery): Long {
    delivery.chunks.forEachIndexed { index, chunk -> stage(inboxId, stageId, index, chunk) }
    return commit(inboxId, stageId, delivery.header, delivery.chunks.size)
}
