package org.tenshu.mail.test

import org.tenshu.core.common.util.nextSecureRandomBytes
import org.tenshu.core.common.util.toHexLower
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.mail.common.InboxEnvelope
import org.tenshu.mail.common.MailInboxAppender
import org.tenshu.mail.common.MailInboxRegistration
import org.tenshu.mail.common.SealedInboxDelivery
import org.tenshu.mail.common.append
import org.tenshu.mail.common.sealInboxDelivery
import org.tenshu.mail.mime.MailMime

/**
 * The **test edge** (`docs/proposals/mail-private-email-service.md` §3.10 *Build order*, M1a): what
 * the mail edge does once it has accepted a message, with no SMTP. It looks the recipient up in
 * the address registry, seals the raw `.eml` bytes exactly as §3.10 *What the edge stores* says
 * (`sealInboxDelivery`), and appends header and chunks to the user's inbox.
 *
 * The authentication results and spam verdict are whatever the caller says: there is no SMTP
 * session to check. The JVM tool `:mail-test-edge` does the same against a real mail server.
 *
 * @param lookup the registry's answer for an address, or `null` when nobody registered it.
 */
class TestEdge(
    private val crypto: SyncCryptoManager,
    private val lookup: suspend (address: String) -> MailInboxRegistration?,
    private val appender: MailInboxAppender,
    private val nowEpochMs: () -> Long,
    private val random: (Int) -> ByteArray = ::nextSecureRandomBytes,
) {
    /** What one delivery came to: the sealed delivery and the seq the inbox gave its header. */
    class Delivered(val inboxId: String, val seq: Long, val delivery: SealedInboxDelivery)

    /**
     * Delivers [raw] to [to], as accepted from [mailFrom] with the given verdicts. Throws when no
     * inbox is registered for [to]: a real edge refuses such a recipient in the SMTP session (`550`).
     */
    suspend fun deliver(
        raw: ByteArray,
        to: String,
        mailFrom: String = "sender@internet.example",
        spf: String = "pass",
        dkim: String = "pass",
        dmarc: String = "pass",
        dmarcDomain: String = fromDomainOf(raw).takeIf { dmarc == "pass" }.orEmpty(),
        spamScore: Double = 0.0,
        spam: Boolean = false,
    ): Delivered {
        val registration = lookup(to.trim().lowercase()) ?: error("no inbox is registered for $to")
        val delivery = sealInboxDelivery(
            crypto = crypto,
            raw = raw,
            inboxId = registration.inboxId,
            keyId = registration.keyId,
            publicKey = registration.publicKey,
            envelope = InboxEnvelope(mailFrom = mailFrom, rcptTo = to.trim().lowercase(), spf = spf, dkim = dkim, dmarc = dmarc, dmarcDomain = dmarcDomain, spamScore = spamScore, spam = spam),
            arrivedAt = nowEpochMs(),
            random = random,
        )
        val seq = appender.append(registration.inboxId, random(16).toHexLower(), delivery)
        return Delivered(registration.inboxId, seq, delivery)
    }

    private companion object {
        /** The domain an honest check of [raw] judges: its `From`'s. */
        fun fromDomainOf(raw: ByteArray): String =
            MailMime.readHeaders(raw).from.firstOrNull()?.address.orEmpty().substringAfterLast('@', "")
    }
}
