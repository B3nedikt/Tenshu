package org.tenshu.mail.common

/**
 * The mail server's three routes, as the mail service uses them
 * (`docs/proposals/mail-private-email-service.md` §3.5): post a sealed message to an address,
 * list what is queued at one, and acknowledge what has been stored.
 *
 * Addresses are the hex form of [deriveMailAddress]. Every method throws [MailRelayException],
 * and only that, when the server could not do what was asked.
 */
interface MailRelayClient {

    /** One queued message. [seq] only ever grows, and is what [ack] names. */
    class QueuedMail(val seq: Long, val sealed: ByteArray)

    /**
     * Whether this device holds a sending credential at all. `false` on a device with no account
     * session: [post] would be refused, so the caller does not try. ⚠ `true` says nothing about
     * whether the server accepts the credential; only [post] finds that out.
     */
    suspend fun canPost(): Boolean = true

    /** Append [sealed] at [addressHex]; needs a sending credential. Returns its `seq`. */
    suspend fun post(addressHex: String, sealed: ByteArray): Long

    /** The messages queued at [addressHex] after [afterSeq], oldest first, one page. Deletes nothing. */
    suspend fun list(addressHex: String, afterSeq: Long = 0L): List<QueuedMail>

    /** Delete the named messages. Naming one that is already gone is not an error. */
    suspend fun ack(addressHex: String, seqs: List<Long>)
}

class MailRelayException(
    val kind: Kind,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause) {

    enum class Kind {
        /** The server was not reached, or did not answer as a mail server would. Retry later. */
        TRANSPORT,

        /** The server does not accept this device's credential. Retrying without a new one is pointless. */
        NOT_ENTITLED,

        /** This device has no credential to send with. Nothing was asked of the server. */
        NOT_SIGNED_IN,

        /** The sender's or the mailbox's cap is reached. Retry later. */
        THROTTLED,

        /** This message will never be accepted: it is too large. */
        TOO_LARGE,
    }
}
