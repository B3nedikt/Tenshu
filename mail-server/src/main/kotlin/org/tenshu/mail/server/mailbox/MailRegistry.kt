package org.tenshu.mail.server.mailbox

/**
 * The **mail delivery mailbox** (`docs/proposals/mail-private-email-service.md` §3.5): per
 * address, an ordered queue of **sealed** messages, each with its routing metadata.
 *
 * **Append-only, read without deleting, deleted only on ack.** A recipient that crashes between
 * reading a message and writing it into its own realm reads it again next time. (The relay's grant
 * mailbox keeps one blob per address, overwrites it and deletes on read — each of which would lose
 * mail.)
 *
 * ⚠⚠ **It is a delivery log, not storage** (`retention-quota-model.md` §2). A message lives here
 * until the recipient acks it or the TTL passes; the durable copy is the row the recipient writes
 * into its own realm.
 *
 * What is stored per message: the address (an HKDF of the two contacts' handshake secret), a
 * sender key for the cap (`SenderAuth.senderKeyOf`), the sealed bytes, and two timestamps. There
 * is no recipient, and nothing here can decrypt a message.
 *
 * ⚠ **No account-closure hook, on purpose.** Every row expires 30 days after it was sent and a
 * closed account can obtain no new token, so a closed account's queued mail is gone within the
 * same 30 days closure allows for the realm itself (`retention-quota-model.md` P3).
 *
 * Two backends:
 *   - [MailStore] — in-memory; tests and `DEV_MODE` without a database.
 *   - `org.tenshu.mail.server.storage.SqliteMailStore` — durable.
 */
interface MailRegistry {

    /** Outcome of `POST /sync/mail/{address}`. */
    sealed interface AppendResult {
        /** Stored under [seq], which only ever grows. */
        data class Stored(val seq: Long) : AppendResult

        /** The sender is at its cap of undelivered messages — 429. */
        data object SenderCapExceeded : AppendResult

        /** This address already holds its cap of undelivered messages — 429. */
        data object MailboxFull : AppendResult
    }

    /** One queued message as a reader sees it. */
    class Message(val seq: Long, val sealedMessage: ByteArray)

    /**
     * Append a sealed message at [address] for the sender counted under [senderKey]. Never
     * replaces anything. [maxOpenPerSender] caps that sender's live messages across all addresses,
     * [maxPerAddress] the live messages at this one address.
     */
    fun append(
        address: String,
        senderKey: String,
        sealedMessage: ByteArray,
        expiresAtMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        maxOpenPerSender: Int,
        maxPerAddress: Int,
    ): AppendResult

    /**
     * The live messages at [address] with `seq > afterSeq`, oldest first, at most [limit].
     * **Reads delete nothing.** An unknown address is an empty list.
     */
    fun list(
        address: String,
        afterSeq: Long,
        limit: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): List<Message>

    /** Delete the messages at [address] named by [seqs]. Returns the count deleted; unknown seqs are ignored. */
    fun ack(address: String, seqs: Collection<Long>): Int

    /** Drop messages past their TTL. Returns the count dropped. */
    fun gcSweep(nowMs: Long = System.currentTimeMillis()): Int

    /** Number of messages currently held (test/diagnostics hook). */
    fun recordCount(): Int
}
