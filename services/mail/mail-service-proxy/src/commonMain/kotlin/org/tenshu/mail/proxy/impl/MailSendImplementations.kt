package org.tenshu.mail.proxy.impl

import org.tenshu.core.Data
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.common.proxy.executor.read
import org.tenshu.mail.MailAccount
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailOutboxEntry
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.MailSyncResult
import org.tenshu.mail.SendMailMessage
import org.tenshu.mail.common.fitsInOneMessage
import org.tenshu.mail.isOwn
import org.tenshu.mail.isUnsentDraft
import org.tenshu.mail.parties
import org.tenshu.mail.proxy.MailProxyComponents
import org.tenshu.mail.proxy.smtp.SmtpClient
import org.tenshu.mail.values

/**
 * Turns a draft into a sent message and queues one delivery per recipient. A local write: no
 * network, no keys (`mail-private-email-service.md` §3.7).
 *
 * ⚠⚠ **Every check comes before the first write**, so a refused send leaves the draft exactly as
 * it was. The one write before the send itself is the copy of a version another device minted,
 * which nothing after it can refuse. And **the outbox entries are written before the message is fixed**: a crash between the
 * two leaves entries that name a draft, which the flush skips and a second send repairs. The
 * other order would leave a message that says "sent" and is owed to nobody.
 */
internal class SendMailMessageImplementation(
    private val components: MailProxyComponents,
) : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val param = SendMailMessage.Params.MESSAGE_ID
        val messageId = params.read<TString>(param).get()
        var message = sessionContext.requireMailMessage(messageId, param)

        // Already sent: a second tap on Send is not an error, and changes nothing.
        if (message.isOwn && !message.isUnsentDraft) return null as T
        if (!message.isUnsentDraft || message.folder.get() != MailFolder.DRAFTS) {
            throw sessionContext.invalid(param, InvalidParameter.Reasons.BAD_FORMAT)
        }

        // From one of the user's accounts at another provider (§3.11 *Sending from an account*), or
        // to Tenshu contacts.
        val account = sessionContext.sendingAccountOf(message, param)
        val parties = message.parties().filter { it.role != MailParty.Role.FROM }
        if (parties.isEmpty()) throw sessionContext.invalid(param, InvalidParameter.Reasons.EMPTY)
        val recipients = if (account != null) {
            // ⚠ Internet addresses only, every one sendable as it is: To, Cc and Bcc go out, Reply-To
            // is written in the header. A contact named by key has no address the account could use.
            if (parties.none { it.role in SMTP_RECIPIENT_ROLES } ||
                parties.any { it.fingerprint.isNotEmpty() || !SmtpClient.isSendable(it.address) || !it.isKnownRole }
            ) {
                throw sessionContext.invalid(param, InvalidParameter.Reasons.OUT_OF_RANGE)
            }
            listOf(MailOutboxEntry.forAccount(account.accountId.get()))
        } else {
            // ⚠ M0 delivers only to contacts named as TO. Cc, Bcc, Reply-To and internet addresses are
            // refused, not dropped: a send that silently left someone off would be worse than none.
            if (parties.any { it.role != MailParty.Role.TO || it.fingerprint.isEmpty() }) {
                throw sessionContext.invalid(param, InvalidParameter.Reasons.OUT_OF_RANGE)
            }
            val fingerprints = parties.map { it.fingerprint }.distinct()
            val contacts = MailContactDirectory(sessionContext)
            if (fingerprints.any { contacts.byFingerprint(it) == null }) {
                throw sessionContext.invalid(param, InvalidParameter.Reasons.NOT_READY)
            }
            fingerprints
        }

        // ⚠⚠ Every piece the draft names, or none: a set that has not finished syncing to this
        // device is refused here rather than sent short. The bytes need not be here.
        var pieces = sessionContext.completePiecesOf(message)
            ?: throw sessionContext.invalid(param, InvalidParameter.Reasons.NOT_READY)
        if (pieces.attachments.size > MailAttachment.MAX_PER_MESSAGE ||
            pieces.attachments.sumOf { it.sizeBytes.get() } > MailAttachment.MAX_BYTES_PER_MESSAGE
        ) {
            throw sessionContext.invalid(param, InvalidParameter.Reasons.OUT_OF_RANGE)
        }
        val now = components.nowEpochMs()
        // Strictly positive: `0` is what marks a draft.
        val sentAt = maxOf(now, 1L)
        fun sentOf(draft: MailMessage): MailMessage {
            val values = draft.values()
            val sent = values.copy(
                sentAtEpochMs = sentAt,
                folder = MailFolder.SENT,
                folderChangedAtEpochMs = advancedStamp(now, values.latestStateStamp()),
            )
            return MailMessage.create(
                sessionContext.context,
                if (account == null) {
                    sent
                } else {
                    // ⚠ Not end to end: the account's provider stores and reads it (§4). Its
                    // `Message-ID` is fixed now, so a second try sends the same message, and the
                    // server's copy of it is known when it is mirrored.
                    sent.copy(
                        security = MailSecurity.ofAccount(account.accountId.get()),
                        internetMessageId = internetMessageIdFor(messageId, account.address.get()),
                    )
                },
            )
        }
        // Checked on the version as it is: a copy below carries the same body and attachments.
        // ⚠ Only Tenshu mail is one sealed envelope; an account's server takes its own sizes.
        if (account == null && !sentOf(message).toEnvelope(pieces.attachments, pieces.body).fitsInOneMessage()) {
            throw sessionContext.invalid(param, InvalidParameter.Reasons.OUT_OF_RANGE)
        }

        // ⚠⚠ A version with a body piece that another device minted is copied before it is sent:
        // that device may collect it (`removeOwnSupersededVersions`), and a sent message naming
        // it would lose its body and attachments everywhere. Without a file store no copy can be
        // written, so it is not sent here.
        val store = components.attachments
        if (pieces.body != null && (store == null || !store.isMinted(message.contentId.get()))) {
            if (store == null) throw sessionContext.invalid(param, InvalidParameter.Reasons.NOT_READY)
            val body = sessionContext.bodyToCarry(message, pieces.body, store, param)
            sessionContext.writeAttachmentSet(message, pieces.attachments.map { it.values() }, body, store, now)
            message = sessionContext.mailMessageById(messageId) ?: throw sessionContext.invalid(param, InvalidParameter.Reasons.GONE)
            pieces = sessionContext.completePiecesOf(message)
                ?: throw sessionContext.invalid(param, InvalidParameter.Reasons.NOT_READY)
        }
        val sent = sentOf(message)

        for (recipient in recipients) {
            sessionContext.saveData(
                MailOutboxEntry.create(
                    context = sessionContext.context,
                    messageId = messageId,
                    recipientFingerprint = recipient,
                    queuedAtEpochMs = now,
                )
            )
        }
        sessionContext.saveData(sent)
        // The content is fixed now, so no other version of it can win a merge any more: the
        // attachment sets earlier edits left behind go, with the bytes only they named.
        sessionContext.removeAttachmentRowsExcept(messageId, keep = pieces.all, components)
        // Sent content is never superseded, so this device's note that it minted it is done with.
        store?.fileDatabase?.deleteFile(mintedMarkerOf(message.contentId.get()))
        return null as T
    }
}

/** The roles an account's SMTP server sends to; Reply-To is only written in the header. */
private val SMTP_RECIPIENT_ROLES = setOf(MailParty.Role.TO, MailParty.Role.CC, MailParty.Role.BCC)

/**
 * The account [message] is sent from, by its identity, or `null` for Tenshu mail. Throws
 * `not-ready` for an identity that names no account that can send, rather than sending it as
 * Tenshu mail.
 */
private fun SessionContext.sendingAccountOf(message: MailMessage, param: String): MailAccount? {
    val identity = message.identity.get()
    if (identity.isEmpty()) return null
    return mailAccounts().firstOrNull { it.address.get().lowercase() == identity && it.canSend }
        ?: throw invalid(param, InvalidParameter.Reasons.NOT_READY)
}

/**
 * The `Message-ID` of [messageId] sent from [address], without angle brackets: the row's own id at
 * the address's domain (RFC 5322 §3.6.4). ⚠ Only what the row id already is, so it names nothing new.
 */
internal fun internetMessageIdFor(messageId: String, address: String): String {
    val local = messageId.filter { it.isLetterOrDigit() && it.code < 0x80 || it in "-._" }.ifEmpty { "tenshu" }
    val domain = address.substringAfterLast('@').lowercase().filter { it.isLetterOrDigit() && it.code < 0x80 || it in "-." }
    return "$local@${domain.ifEmpty { "localhost" }}"
}

/** Delivers what the outbox owes, then collects what has arrived. See [MailOutboxFlush], [MailCollector]. */
internal class SyncMailImplementation(
    private val components: MailProxyComponents,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        fun result(
            send: MailOutboxFlush.Tally,
            collect: MailCollector.Tally,
            drain: MailInboxDrain.Tally = MailInboxDrain.Tally(),
            attachmentsFetched: Int = 0,
        ): T = MailSyncResult.create(
            context = sessionContext.context,
            delivered = send.delivered,
            // Counted from the store, after the run: what is owed now, whatever happened above.
            pending = sessionContext.outboxEntries().count { it.state.get() == MailOutboxEntry.State.PENDING },
            failed = send.failed,
            received = collect.received + drain.received,
            rejected = collect.rejected,
            deferred = collect.deferred + drain.deferred,
            held = drain.held,
            attachmentsFetched = attachmentsFetched,
            sendOutcome = send.outcome,
            // The contacts' mailboxes first: both halves read the same server.
            collectOutcome = if (collect.outcome != MailSyncResult.Outcome.COMPLETE) collect.outcome else drain.outcome,
        ) as T

        fun neither(outcome: String): T =
            result(MailOutboxFlush.Tally(outcome = outcome), MailCollector.Tally(outcome = outcome))

        // Pieces of messages deleted for good that arrived after the delete. Before the publish, so
        // none is published again, and with or without a mail server: drafts are deleted without one.
        sessionContext.removeOrphanedAttachmentRows(components)
        // Imported mail an older reader read, read again from its source. Before the publish, so
        // the new pieces go up in this run.
        sessionContext.rereadImportedMail(components)
        // The files of pieces removed on this device, another device's delete included, that no
        // row names any more.
        sessionContext.sweepRemovedMailBytes(components)
        // The user's own devices first, and with or without a mail server: bodies and attachments
        // this device holds go to the realm's content plane.
        sessionContext.publishMailContent(components)

        val transport = components.transport ?: return neither(MailSyncResult.Outcome.NOT_CONFIGURED)
        val keyPair = transport.identityKeyPair() ?: return neither(MailSyncResult.Outcome.LOCKED)

        // ⚠⚠ One exchange at a time. Two at once would each post the same outbox entry and each
        // upload the same attachment to a share of its own. The second caller does not wait: the
        // first is doing its work.
        val exchange = components.syncGate?.exchange
        if (exchange != null && !exchange.tryLock()) return neither(MailSyncResult.Outcome.BUSY)
        try {
            // ⚠ Independent halves: a device that cannot send (no credential, or offline for the
            // post) still collects.
            val send = MailOutboxFlush(sessionContext, components, transport, keyPair).run()
            val collect = MailCollector(sessionContext, components, transport, keyPair).run()
            // The user's internet inbox (§3.10 *Draining*): after the contacts' mail, inside the
            // exchange lock, so two runs on this device never drain the same header at once.
            val inbox = MailInboxDrain(sessionContext, components, transport)
            val drain = inbox.run()
            // After collecting, so the attachments of mail that arrived in this run are fetched in it.
            val fetch = components.attachmentTransfer(sessionContext, transport)?.fetchPending()
            sessionContext.removeSupersededAttachmentRows(components)
            // What this run fetched from transit shares, and drained from the inbox, is the user's
            // now: onto the content plane.
            sessionContext.publishMailContent(components, ackOwedFor = drain.owed.mapTo(HashSet()) { it.messageId })
            // ⚠⚠ After the publish: the inbox deletes on ack and holds the only other copy.
            inbox.ackOwed(drain)
            return result(send, collect, drain, fetch?.fetched ?: 0)
        } finally {
            exchange?.unlock()
        }
    }
}
