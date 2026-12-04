package org.tenshu.mail.test

import org.tenshu.mail.common.MailRelayClient
import org.tenshu.mail.common.MailRelayException

/**
 * An in-memory mail server with `:mail-server`'s semantics: append, read without deleting,
 * delete on ack. Share one instance between two test proxies and they can exchange mail.
 *
 * ⚠ It checks no credential and enforces no cap unless a test sets [failPostsWith] /
 * [failEverythingWith]. That the real server and the real client agree is
 * `MailServerEndToEndTest` in `:mail-server`.
 */
class FakeMailRelay : MailRelayClient {

    private class Stored(val seq: Long, val address: String, val sealed: ByteArray)

    private val stored = ArrayList<Stored>()
    private var nextSeq = 1L

    /** When set, every [post] fails this way. */
    var failPostsWith: MailRelayException.Kind? = null

    /** When set, every call fails this way: the server is down. */
    var failEverythingWith: MailRelayException.Kind? = null

    /** Each [post] that was attempted, as its address. */
    val postAttempts = ArrayList<String>()

    /** Each `seq` list passed to [ack]. */
    val acks = ArrayList<List<Long>>()

    /** How many messages are queued, at [addressHex] or in all. */
    fun queued(addressHex: String? = null): Int = stored.count { addressHex == null || it.address == addressHex }

    /** The sealed bytes queued at [addressHex], oldest first — what the server itself can see. */
    fun sealedAt(addressHex: String): List<ByteArray> = stored.filter { it.address == addressHex }.map { it.sealed }

    /** Every address that currently holds mail. */
    fun addresses(): Set<String> = stored.map { it.address }.toSet()

    /** Queue [sealed] at [addressHex] as a stranger would: no sender, no checks. */
    fun inject(addressHex: String, sealed: ByteArray): Long {
        val seq = nextSeq++
        stored += Stored(seq, addressHex, sealed)
        return seq
    }

    /** Queue a second copy of everything queued at [addressHex], as a server replaying mail would. */
    fun replay(addressHex: String) {
        stored.filter { it.address == addressHex }.forEach { inject(addressHex, it.sealed) }
    }

    override suspend fun post(addressHex: String, sealed: ByteArray): Long {
        postAttempts += addressHex
        (failEverythingWith ?: failPostsWith)?.let { throw MailRelayException(it, "post refused by the test") }
        return inject(addressHex, sealed)
    }

    override suspend fun list(addressHex: String, afterSeq: Long): List<MailRelayClient.QueuedMail> {
        failEverythingWith?.let { throw MailRelayException(it, "list refused by the test") }
        return stored
            .filter { it.address == addressHex && it.seq > afterSeq }
            .take(PAGE_SIZE)
            .map { MailRelayClient.QueuedMail(it.seq, it.sealed) }
    }

    override suspend fun ack(addressHex: String, seqs: List<Long>) {
        failEverythingWith?.let { throw MailRelayException(it, "ack refused by the test") }
        acks += seqs
        stored.removeAll { it.address == addressHex && it.seq in seqs }
    }

    private companion object {
        /** Small, so a test with a handful of messages already crosses a page. */
        const val PAGE_SIZE = 3
    }
}

/**
 * [server] as a device with no account session sees it: it can read and acknowledge, and holds
 * no sending credential. Pass one per such device through `MailTestWorld.relayFor`.
 *
 * ⚠ [postAttempts] counts what the device **tried**; nothing it tries reaches [server].
 */
class SignedOutMailRelay(private val server: MailRelayClient) : MailRelayClient by server {

    /** Each post this device attempted although it has no credential. */
    val postAttempts = ArrayList<String>()

    override suspend fun canPost(): Boolean = false

    override suspend fun post(addressHex: String, sealed: ByteArray): Long {
        postAttempts += addressHex
        throw MailRelayException(MailRelayException.Kind.NOT_SIGNED_IN, "no sending credential")
    }
}
