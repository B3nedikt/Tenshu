package org.tenshu.mail.server.mailbox

/**
 * In-memory [MailRegistry] — the test backend, and the dev one when no database is configured.
 * ⚠⚠ Not durable: a restart drops every queued message. One lock around a plain list. Durable
 * sibling: `org.tenshu.mail.server.storage.SqliteMailStore`.
 */
class MailStore : MailRegistry {

    private class Record(
        val seq: Long,
        val address: String,
        val senderKey: String,
        val sealedMessage: ByteArray,
        val expiresAtMs: Long,
    )

    private val lock = Any()
    private val records = ArrayList<Record>()
    private var nextSeq = 1L

    override fun append(
        address: String,
        senderKey: String,
        sealedMessage: ByteArray,
        expiresAtMs: Long,
        nowMs: Long,
        maxOpenPerSender: Int,
        maxPerAddress: Int,
    ): MailRegistry.AppendResult = synchronized(lock) {
        val live = records.filter { nowMs < it.expiresAtMs }
        if (live.count { it.senderKey == senderKey } >= maxOpenPerSender) {
            return MailRegistry.AppendResult.SenderCapExceeded
        }
        if (live.count { it.address == address } >= maxPerAddress) {
            return MailRegistry.AppendResult.MailboxFull
        }
        val seq = nextSeq++
        records += Record(seq, address, senderKey, sealedMessage, expiresAtMs)
        MailRegistry.AppendResult.Stored(seq)
    }

    override fun list(address: String, afterSeq: Long, limit: Int, nowMs: Long): List<MailRegistry.Message> =
        synchronized(lock) {
            records.asSequence()
                .filter { it.address == address && it.seq > afterSeq && nowMs < it.expiresAtMs }
                .take(limit)
                .map { MailRegistry.Message(it.seq, it.sealedMessage) }
                .toList()
        }

    override fun ack(address: String, seqs: Collection<Long>): Int = synchronized(lock) {
        val wanted = seqs.toSet()
        val before = records.size
        records.removeAll { it.address == address && it.seq in wanted }
        before - records.size
    }

    override fun gcSweep(nowMs: Long): Int = synchronized(lock) {
        val before = records.size
        records.removeAll { nowMs >= it.expiresAtMs }
        before - records.size
    }

    override fun recordCount(): Int = synchronized(lock) { records.size }

}
