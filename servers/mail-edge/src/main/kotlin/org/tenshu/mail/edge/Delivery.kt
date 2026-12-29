package org.tenshu.mail.edge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.tenshu.core.common.util.nextSecureRandomBytes
import org.tenshu.core.common.util.toHexLower
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.mail.common.InboxEnvelope
import org.tenshu.mail.common.MailInboxRegistration
import org.tenshu.mail.common.dmarcResultFor
import org.tenshu.mail.common.sealInboxDelivery
import org.tenshu.mail.mime.MailMime

/** One accepted recipient: the address as the sender gave it, its canonical form, and where it goes. */
class AcceptedRecipient(val rcptTo: String, val canonical: String, val registration: MailInboxRegistration)

/**
 * What happens between the end of `DATA` and the reply (§3.10 *How a message passes the edge*,
 * steps 3 to 5), in this order:
 *  1. the size limit ([Replies.TOO_BIG]);
 *  2. one author ([FromHeaderCheck], [Replies.MULTIPLE_FROM]) and no more attachments than a device takes in
 *     ([AttachmentCheck], [Replies.TOO_MANY_ATTACHMENTS]);
 *  3. rspamd ([SpamFilter]): `reject` is [Replies.SPAM], `soft reject` [Replies.SOFT_REJECT];
 *  4. for each recipient, the message sealed to its inbox key (`sealInboxDelivery`) and its chunks
 *     staged on the mail server, one recipient at a time, so at most one sealed copy is in memory;
 *  5. one batch commit of every recipient's header.
 *
 * ⚠⚠ Every way out but a commit drops what this delivery staged ([InboxCommitter.dropStage]): staged
 * bytes count against the inbox's cap, and the sender's retry is a new session with new stage ids,
 * so a stage left behind would only ever be freed by the mail server's 24-hour sweep. Left behind
 * on every refused delivery, they would fill a recipient's cap and refuse its legitimate mail.
 *
 * ⚠⚠ [Replies.DELIVERED] is returned only when step 5 answered [InboxCommitter.BatchOutcome.Committed].
 * Every other way out, an exception included, is a `4xx` unless it is one of the six refusals,
 * so nothing the sender was told is delivered can be missing from the mail server.
 * ⚠⚠ The whole of it runs under [EdgeConfig.deliveryDeadlineMs], below Postfix's own timeout.
 */
class Delivery(
    private val config: EdgeConfig,
    private val crypto: SyncCryptoManager,
    private val spamFilter: SpamFilter,
    private val committer: InboxCommitter,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val faults: DeliveryFaults = DeliveryFaults.NONE,
) {
    private val permits = Semaphore(config.maxConcurrentDeliveries)
    private val attachmentCheck = AttachmentCheck()

    /** Shared by every session: what they hold of messages being read or waiting here. */
    val messageMemory = MessageMemory(config.messageMemoryBytes)

    /** @param onFull hears which inbox was full before [Replies.MAILBOX_FULL] is answered; `null` if the server did not say. */
    suspend fun deliver(
        facts: SessionFacts,
        recipients: List<AcceptedRecipient>,
        raw: ByteArray,
        onFull: (inboxId: String?) -> Unit = {},
    ): SmtpReply {
        if (raw.size > config.maxMessageBytes || raw.isEmpty()) return Replies.TOO_BIG
        return try {
            withTimeout(config.deliveryDeadlineMs) {
                permits.withPermit {
                    // Under the permit: the check decodes the header section, a copy as large as it.
                    val author = FromHeaderCheck.authorOf(raw) ?: return@withPermit Replies.MULTIPLE_FROM
                    if (attachmentCheck.hasTooMany(raw)) return@withPermit Replies.TOO_MANY_ATTACHMENTS
                    filterAndCommit(facts, recipients, raw, author, onFull)
                }
            }
        } catch (e: TimeoutCancellationException) {
            Replies.MAIL_SERVER_UNAVAILABLE
        } catch (e: CancellationException) {
            throw e
        } catch (e: EdgeUnavailable) {
            Replies.MAIL_SERVER_UNAVAILABLE
        } catch (e: Exception) {
            // Anything unforeseen (a seal the format refuses, a bug) defers: the sender retries.
            EdgeLog.failure(facts.clientAddress, e)
            Replies.MAIL_SERVER_UNAVAILABLE
        }
    }

    private suspend fun filterAndCommit(
        facts: SessionFacts,
        recipients: List<AcceptedRecipient>,
        raw: ByteArray,
        author: FromHeaderCheck.Author,
        onFull: (inboxId: String?) -> Unit,
    ): SmtpReply {
        faults.beforeSpamCheck()
        val verdict = try {
            spamFilter.check(raw, facts)
        } catch (e: EdgeUnavailable) {
            return Replies.SPAM_CHECK_UNAVAILABLE
        }
        when (verdict.action) {
            SpamVerdict.Action.REJECT -> return Replies.SPAM
            SpamVerdict.Action.SOFT_REJECT -> return Replies.SOFT_REJECT
            SpamVerdict.Action.ACCEPT, SpamVerdict.Action.SUSPECT -> Unit
        }
        val dmarc = dmarcOf(verdict, author, raw)
        val arrivedAt = nowMs()
        val items = ArrayList<InboxCommitter.BatchItem>(recipients.size)
        val stages = ArrayList<Pair<String, String>>(recipients.size)
        var committed = false
        try {
            return sealStageAndCommit(facts, recipients, raw, verdict, dmarc, arrivedAt, items, stages, onFull) { committed = true }
        } finally {
            if (!committed && stages.isNotEmpty()) withContext(NonCancellable) { dropStages(stages) }
        }
    }

    /**
     * The DMARC result to seal. ⚠⚠ A pass is compared here as well as on the device: an app that does not read the
     * domain would show any pass.
     *
     * A pass for another domain than the one a device shows is a `fail`, not a `none`: it took a header written to be
     * read two ways, and the sender it shows would have failed, with a warning, had it stood there alone.
     */
    private fun dmarcOf(verdict: SpamVerdict, author: FromHeaderCheck.Author, raw: ByteArray): String {
        val held = dmarcResultFor(verdict.dmarc, verdict.dmarcDomain, author.address)
        if (verdict.dmarc != "pass" || held == "pass" || verdict.dmarcDomain.isEmpty()) return held
        val shown = MailMime.readHeaders(raw).from.firstOrNull()?.address ?: return "none"
        // A domain outside ASCII has a second spelling, so a difference proves nothing.
        if (shown.substringAfterLast('@').any { it.code > 0x7E }) return "none"
        return if (dmarcResultFor("pass", verdict.dmarcDomain, shown) == "pass") "none" else "fail"
    }

    /** Best effort, and bounded, so the reply is not held up: a stage it misses goes in the sweep. */
    private suspend fun dropStages(stages: List<Pair<String, String>>) {
        withTimeoutOrNull(STAGE_DROP_BUDGET_MS) {
            for ((inboxId, stageId) in stages) {
                try {
                    committer.dropStage(inboxId, stageId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Nothing to tell the sender: the reply is already decided.
                }
            }
        }
    }

    private suspend fun sealStageAndCommit(
        facts: SessionFacts,
        recipients: List<AcceptedRecipient>,
        raw: ByteArray,
        verdict: SpamVerdict,
        dmarc: String,
        arrivedAt: Long,
        items: MutableList<InboxCommitter.BatchItem>,
        stages: MutableList<Pair<String, String>>,
        onFull: (inboxId: String?) -> Unit,
        onCommitted: () -> Unit,
    ): SmtpReply {
        for (recipient in recipients) {
            val sealed = sealInboxDelivery(
                crypto = crypto,
                raw = raw,
                inboxId = recipient.registration.inboxId,
                keyId = recipient.registration.keyId,
                publicKey = recipient.registration.publicKey,
                envelope = InboxEnvelope(
                    mailFrom = facts.mailFrom,
                    rcptTo = recipient.rcptTo,
                    registered = recipient.canonical,
                    spf = verdict.spf,
                    dkim = verdict.dkim,
                    dmarc = dmarc,
                    dmarcDomain = if (dmarc == "pass") verdict.dmarcDomain else "",
                    arc = verdict.arc,
                    spamScore = verdict.score,
                    spam = verdict.action == SpamVerdict.Action.SUSPECT,
                ),
                arrivedAt = arrivedAt,
            )
            val stageId = nextSecureRandomBytes(16).toHexLower()
            stages += recipient.registration.inboxId to stageId
            sealed.chunks.forEachIndexed { index, chunk ->
                faults.beforeStage(index)
                if (committer.stage(recipient.registration.inboxId, stageId, index, chunk) == InboxCommitter.StageOutcome.FULL) {
                    onFull(recipient.registration.inboxId)
                    return Replies.MAILBOX_FULL
                }
            }
            items += InboxCommitter.BatchItem(recipient.canonical, recipient.registration, stageId, sealed.header, sealed.chunks.size)
        }
        faults.beforeCommit()
        return when (val outcome = committer.commitBatch(items)) {
            InboxCommitter.BatchOutcome.Committed -> {
                onCommitted()
                faults.afterCommit()
                Replies.DELIVERED
            }
            is InboxCommitter.BatchOutcome.Full -> {
                onFull(outcome.inboxId)
                Replies.MAILBOX_FULL
            }
            InboxCommitter.BatchOutcome.RegistryChanged -> Replies.REGISTRY_CHANGED
            InboxCommitter.BatchOutcome.ChunksMissing -> Replies.MAIL_SERVER_UNAVAILABLE
        }
    }
}

/** How long a delivery that will not commit may spend dropping its stages. */
private const val STAGE_DROP_BUDGET_MS = 2_000L

/**
 * Points where a test makes the edge fail, as a crash would: `MailEdgeCrashTest` stops the process
 * at each. ⚠ Production uses [NONE]; [Main] never sets one.
 */
interface DeliveryFaults {
    suspend fun beforeSpamCheck() {}
    suspend fun beforeStage(index: Int) {}
    suspend fun beforeCommit() {}
    suspend fun afterCommit() {}

    companion object {
        val NONE: DeliveryFaults = object : DeliveryFaults {}
    }
}
