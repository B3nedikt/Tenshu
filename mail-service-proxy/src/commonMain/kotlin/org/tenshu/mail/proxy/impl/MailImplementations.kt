package org.tenshu.mail.proxy.impl

import org.tenshu.core.Data
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.common.proxy.executor.read
import org.tenshu.mail.DeleteMailMessage
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.MoveMailMessage
import org.tenshu.mail.SaveMailDraft
import org.tenshu.mail.SetMailMessageRead
import org.tenshu.mail.isUnsentDraft
import org.tenshu.mail.values
import org.tenshu.mail.proxy.MailProxyComponents

/*
 * The mail operations that only ever touch the user's own realm
 * (`docs/proposals/mail-private-email-service.md` §3.6): no network, no crypto. The rows are
 * `Syncable(Eager)`, so ordinary sync carries them to the user's other devices. Sending and the
 * exchange with the mail server are in `MailSendImplementations.kt`.
 */

/**
 * Creates a draft, or replaces the content of one.
 *
 * ⚠⚠ A replace-write: on an edit, the thread and every state register are read from the stored
 * row and carried across. Only the content and its stamp change.
 */
internal class SaveMailDraftImplementation(
    private val nowEpochMs: () -> Long,
) : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        executionContext: ExecutionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val messageId = params.read<TString>(SaveMailDraft.Params.MESSAGE_ID).get()
        val recipientsEncoded = params.read<TString>(SaveMailDraft.Params.RECIPIENTS).get()
        val subject = params.read<TString>(SaveMailDraft.Params.SUBJECT).get()
        val body = params.read<TString>(SaveMailDraft.Params.BODY).get()
        val threadId = (params?.get(SaveMailDraft.Params.THREAD_ID) as? TString)?.get()

        if (messageId.isBlank()) {
            throw executionContext.invalid(SaveMailDraft.Params.MESSAGE_ID, InvalidParameter.Reasons.EMPTY)
        }
        // Every entry must survive the round trip, name a role this version knows, and not be a
        // FROM: the sender of a draft is this user.
        val recipients = MailParty.decode(recipientsEncoded)
        if (MailParty.encode(recipients) != recipientsEncoded && recipientsEncoded.isNotEmpty() ||
            recipients.any { !it.isKnownRole || it.role == MailParty.Role.FROM }
        ) {
            throw executionContext.invalid(SaveMailDraft.Params.RECIPIENTS, InvalidParameter.Reasons.BAD_FORMAT)
        }

        val now = nowEpochMs()
        val existing = executionContext.mailMessageById(messageId)
        if (existing != null && !existing.isUnsentDraft) {
            // Sent and received mail is never rewritten.
            throw executionContext.invalid(SaveMailDraft.Params.MESSAGE_ID, InvalidParameter.Reasons.OUT_OF_RANGE)
        }

        // ⚠⚠ On an edit only the content and its stamp change; every register is carried across.
        val base = existing?.values() ?: MailMessageValues(
            messageId = messageId,
            threadId = threadId?.takeIf { it.isNotBlank() } ?: messageId,
            origin = MailOrigin.OWN,
            security = MailSecurity.LOCAL,
            folder = MailFolder.DRAFTS,
            folderChangedAtEpochMs = now,
            read = true,
            readChangedAtEpochMs = now,
        )
        executionContext.saveData(
            MailMessage.create(
                executionContext.context,
                base.copy(
                    parties = recipients,
                    subject = subject,
                    preview = MailMessageValues.previewOf(body),
                    body = body,
                    // The attachments' share of the size is carried across from the row, not recounted
                    // from the attachment rows: those may not all be on this device.
                    sizeBytes = (subject.encodeToByteArray().size + body.encodeToByteArray().size).toLong() +
                        (existing?.let { it.sizeBytes.get() - textSizeOf(it) }?.coerceAtLeast(0L) ?: 0L),
                    // Past the stored stamp as well as the clock, so a second save always supersedes
                    // the first even when the clock has not moved.
                    editedAtEpochMs = advancedStamp(now, base.editedAtEpochMs),
                ),
            )
        )
        return null as T
    }
}

internal class MoveMailMessageImplementation(
    private val nowEpochMs: () -> Long,
) : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        executionContext: ExecutionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val messageId = params.read<TString>(MoveMailMessage.Params.MESSAGE_ID).get()
        val folder = params.read<TString>(MoveMailMessage.Params.FOLDER).get()

        if (folder !in MailFolder.ALL) {
            throw executionContext.invalid(MoveMailMessage.Params.FOLDER, InvalidParameter.Reasons.BAD_FORMAT)
        }
        val existing = executionContext.requireMailMessage(messageId, MoveMailMessage.Params.MESSAGE_ID)
        if (!MailFolder.isAllowed(existing.origin.get(), existing.sentAtEpochMs.get(), folder)) {
            throw executionContext.invalid(MoveMailMessage.Params.FOLDER, InvalidParameter.Reasons.OUT_OF_RANGE)
        }
        // Moving a message to where it already is changes nothing, and must not advance the stamp:
        // a no-op that outranks another device's real change would undo it.
        if (existing.folder.get() != folder) {
            executionContext.saveData(
                executionContext.withFolder(existing, folder = folder, nowEpochMs = nowEpochMs())
            )
        }
        return null as T
    }
}

internal class SetMailMessageReadImplementation(
    private val nowEpochMs: () -> Long,
) : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        executionContext: ExecutionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val messageId = params.read<TString>(SetMailMessageRead.Params.MESSAGE_ID).get()
        val read = params.read<TBoolean>(SetMailMessageRead.Params.READ).get()

        val existing = executionContext.requireMailMessage(messageId, SetMailMessageRead.Params.MESSAGE_ID)
        // As for a move: opening an already-read message is not a change.
        if (existing.read.get() != read) {
            executionContext.saveData(
                executionContext.withRead(existing, read = read, nowEpochMs = nowEpochMs())
            )
        }
        return null as T
    }
}

/**
 * Removes the row and emits its tombstone.
 *
 * ⚠⚠ `SyncObserver.onDataDeleted` is a deliberate no-op, so the tombstone is this operation's
 * duty: without one the delete never leaves the device, and the row comes back with the next
 * write from anywhere else. ⚠ Emitted even when this device holds no such row — another device
 * may hold one this device has not pulled yet.
 */
internal class DeleteMailMessageImplementation(
    private val components: MailProxyComponents,
) : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        executionContext: ExecutionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val messageId = params.read<TString>(DeleteMailMessage.Params.MESSAGE_ID).get()
        val dataId = executionContext.mailMessageDataId(messageId)
        executionContext.deleteData(dataId)
        components.tombstoneEmitter?.emit(targetEntityId = dataId, targetEntityType = MailMessage.ID)
        // ⚠ Every attachment row of every content version goes with it, each with its own
        // tombstone, and the bytes this device holds for them.
        executionContext.removeAttachmentRowsExcept(messageId, keep = emptyList(), components)
        return null as T
    }
}
