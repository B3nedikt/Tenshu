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
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailOutboxEntry
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailSyncResult
import org.tenshu.mail.SendMailMessage
import org.tenshu.mail.common.fitsInOneMessage
import org.tenshu.mail.isOwn
import org.tenshu.mail.isUnsentDraft
import org.tenshu.mail.parties
import org.tenshu.mail.proxy.MailProxyComponents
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

        // ⚠ M0 delivers only to contacts named as TO. Cc, Bcc, Reply-To and internet addresses are
        // refused, not dropped: a send that silently left someone off would be worse than none.
        val parties = message.parties()
        if (parties.isEmpty()) throw sessionContext.invalid(param, InvalidParameter.Reasons.EMPTY)
        if (parties.any { it.role != MailParty.Role.TO || it.fingerprint.isEmpty() }) {
            throw sessionContext.invalid(param, InvalidParameter.Reasons.OUT_OF_RANGE)
        }
        val recipients = parties.map { it.fingerprint }.distinct()
        val contacts = MailContactDirectory(sessionContext)
        if (recipients.any { contacts.byFingerprint(it) == null }) {
            throw sessionContext.invalid(param, InvalidParameter.Reasons.NOT_READY)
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
            return MailMessage.create(
                sessionContext.context,
                values.copy(
                    sentAtEpochMs = sentAt,
                    folder = MailFolder.SENT,
                    folderChangedAtEpochMs = advancedStamp(now, values.latestStateStamp()),
                ),
            )
        }
        // Checked on the version as it is: a copy below carries the same body and attachments.
        if (!sentOf(message).toEnvelope(pieces.attachments, pieces.body).fitsInOneMessage()) {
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
        fun result(send: MailOutboxFlush.Tally, collect: MailCollector.Tally, attachmentsFetched: Int = 0): T = MailSyncResult.create(
            context = sessionContext.context,
            delivered = send.delivered,
            // Counted from the store, after the run: what is owed now, whatever happened above.
            pending = sessionContext.outboxEntries().count { it.state.get() == MailOutboxEntry.State.PENDING },
            failed = send.failed,
            received = collect.received,
            rejected = collect.rejected,
            deferred = collect.deferred,
            attachmentsFetched = attachmentsFetched,
            sendOutcome = send.outcome,
            collectOutcome = collect.outcome,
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
            // After collecting, so the attachments of mail that arrived in this run are fetched in it.
            val fetch = components.attachmentTransfer(sessionContext, transport)?.fetchPending()
            sessionContext.removeSupersededAttachmentRows(components)
            // What this run fetched from transit shares is the user's now: onto the content plane.
            sessionContext.publishMailContent(components)
            return result(send, collect, fetch?.fetched ?: 0)
        } finally {
            exchange?.unlock()
        }
    }
}
