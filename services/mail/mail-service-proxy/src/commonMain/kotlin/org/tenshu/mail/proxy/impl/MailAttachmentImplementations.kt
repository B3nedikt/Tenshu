package org.tenshu.mail.proxy.impl

import org.tenshu.core.Data
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TByteArray
import org.tenshu.core.TString
import org.tenshu.core.toTByteArray
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.common.proxy.executor.read
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.entity.DataId
import org.tenshu.mail.AddMailAttachment
import org.tenshu.mail.GetMailAttachmentData
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailAttachmentValues
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailService
import org.tenshu.mail.PublishMailDraft
import org.tenshu.mail.RemoveMailAttachment
import org.tenshu.mail.isAttachment
import org.tenshu.mail.isUnsentDraft
import org.tenshu.mail.proxy.MailAttachmentStore
import org.tenshu.mail.proxy.MailProxyComponents
import org.tenshu.mail.values
import org.tenshu.sync.common.TombstoneEmitter

/*
 * Content-piece rows and the operations on a draft's attachments
 * (`docs/proposals/mail-private-email-service.md` §3.8). The bytes travel between the user's own
 * devices over the content plane (`MailContent.kt`) and to other users over the transit share
 * (`MailAttachmentTransfer`).
 */

internal fun SessionContext.mailAttachmentDataId(attachmentId: String): DataId =
    DataId.StringDataId.create(context = context, type = MailAttachment.ID, keyValue = attachmentId)

/**
 * Every piece row this device holds, of every message and every content version: attachments,
 * body pieces and source pieces alike.
 */
internal fun SessionContext.attachmentRows(): List<MailAttachment> =
    (database.getArrayData(relationReference(MailService.Relations.ATTACHMENTS))?.toList() ?: emptyList())
        .filterIsInstance<MailAttachment>()

/**
 * The attachments of [message]: the rows of its **current** `contentId` whose kind is
 * `MailAttachment.Kind.ATTACHMENT`, in order.
 * ⚠⚠ Never "every row naming the message" — see [MailAttachment].
 * ⚠⚠ Never "every piece that is not the body": the source piece of an imported message, and any
 * kind a newer version writes, is not an attachment, so it is never counted against
 * `attachmentCount`, never sent and never listed.
 */
internal fun SessionContext.attachmentsOf(message: MailMessage): List<MailAttachment> {
    val contentId = message.contentId.get()
    if (contentId.isEmpty()) return emptyList()
    val messageId = message.messageId.get()
    return attachmentRows()
        .filter { it.messageId.get() == messageId && it.contentId.get() == contentId && it.isAttachment }
        .sortedBy { it.position.get() }
}

/**
 * The attachments of [message] if **all of them** are on this device, else `null`.
 *
 * ⚠⚠ The rows are separate from the message row and arrive by sync on their own, so a device can
 * hold a message that names three attachments and only two of the rows. The message row carries
 * the count; anything that acts on the set as a whole — sending, posting, changing it — must use
 * this, or it would act on a short set.
 */
internal fun SessionContext.completeAttachmentsOf(message: MailMessage): List<MailAttachment>? {
    val rows = attachmentsOf(message)
    if (rows.size.toLong() != message.attachmentCount.get()) return null
    if (rows.indices.any { rows[it].position.get() != it.toLong() }) return null
    return rows
}

/** Removes [row] here and, through the tombstone, on every device. */
internal fun SessionContext.deleteAttachmentRow(row: MailAttachment, tombstoneEmitter: TombstoneEmitter?) {
    val dataId = mailAttachmentDataId(row.attachmentId.get())
    deleteData(dataId)
    tombstoneEmitter?.emit(targetEntityId = dataId, targetEntityType = MailAttachment.ID)
}

/**
 * Removes every attachment row of [messageId] that [keep] does not hold, and the local bytes no
 * kept row names. Run when a message's content is fixed (sent) or the message is deleted: until
 * then a superseded set stays, because another device's concurrent edit may still win the merge
 * and name it.
 */
internal fun SessionContext.removeAttachmentRowsExcept(
    messageId: String,
    keep: List<MailAttachment>,
    components: MailProxyComponents,
) {
    val keptIds = keep.map { it.attachmentId.get() }.toSet()
    val keptBlobs = keep.map { it.blobId.get() }.toSet()
    for (row in attachmentRows().filter { it.messageId.get() == messageId && it.attachmentId.get() !in keptIds }) {
        if (row.blobId.get() !in keptBlobs) {
            components.attachments?.fileDatabase?.deleteFile(MailAttachment.localPathOf(row.blobId.get()))
            // The content plane frees the bytes once the last row naming them is gone.
            components.attachments?.fileDatabase?.deleteFile(publishedMarkerOf(row.blobId.get()))
        }
        deleteAttachmentRow(row, components.tombstoneEmitter)
    }
}

/**
 * Removes the attachment rows a **fixed** message no longer names: sets left by a draft edit that
 * lost the merge, or by another device's collection of a replayed message, which reached this
 * device after the message was sent or received. Run on every `SyncMail`.
 *
 * ⚠ Only for a message that is here and is not an unsent draft. A draft's other sets may still
 * win, and a row whose message is not here may simply have arrived first.
 */
internal fun SessionContext.removeSupersededAttachmentRows(components: MailProxyComponents) {
    for ((messageId, rows) in attachmentRows().groupBy { it.messageId.get() }) {
        val message = mailMessageById(messageId) ?: continue
        if (message.isUnsentDraft) continue
        val contentId = message.contentId.get()
        if (rows.all { it.contentId.get() == contentId }) continue
        removeAttachmentRowsExcept(messageId, keep = rows.filter { it.contentId.get() == contentId }, components)
    }
}

internal fun textSizeOf(message: MailMessage): Long =
    (message.subject.get().encodeToByteArray().size + message.body.get().encodeToByteArray().size).toLong()

/**
 * Writes [set] as the whole attachment set of the draft [draft], with [body] as its body piece,
 * under a **new** `contentId`, and points the draft at it.
 *
 * ⚠⚠ Rows first, then the message. A crash in between leaves rows no message names, which is
 * harmless; the other order would leave a message naming a set that is not there.
 * ⚠⚠ The body piece is written again with the attachments: a version of the content is every
 * piece under one `contentId`, and the merge picks one version whole.
 * ⚠ The previous set is left in place: see [removeAttachmentRowsExcept].
 */
private fun SessionContext.writeAttachmentSet(
    draft: MailMessage,
    set: List<MailAttachmentValues>,
    body: MailAttachmentValues?,
    store: MailAttachmentStore,
    nowEpochMs: Long,
) {
    val messageId = draft.messageId.get()
    val contentId = if (set.isEmpty() && body == null) "" else store.newId()
    set.forEachIndexed { position, values ->
        saveMailAttachmentRow(values.copy(messageId = messageId, contentId = contentId, position = position))
    }
    body?.let { saveMailAttachmentRow(it.copy(messageId = messageId, contentId = contentId, position = 0)) }
    val values = draft.values()
    saveData(
        MailMessage.create(
            context,
            values.copy(
                contentId = contentId,
                attachmentCount = set.size.toLong(),
                sizeBytes = textSizeOf(draft) + set.sumOf { it.sizeBytes } + (body?.sizeBytes ?: 0L),
                editedAtEpochMs = advancedStamp(nowEpochMs, values.editedAtEpochMs),
            ),
        )
    )
}

private fun SessionContext.requireDraft(messageId: String, paramId: String): MailMessage {
    val message = requireMailMessage(messageId, paramId)
    // Sent and received mail is never rewritten.
    if (!message.isUnsentDraft) throw invalid(paramId, InvalidParameter.Reasons.OUT_OF_RANGE)
    return message
}

/**
 * Adds a file to a draft, then publishes it to the realm's content plane so the user's other
 * devices can open the draft with it.
 */
internal class AddMailAttachmentImplementation(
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
        val messageId = params.read<TString>(AddMailAttachment.Params.MESSAGE_ID).get()
        val fileName = params.read<TString>(AddMailAttachment.Params.FILE_NAME).get()
        val mimeType = params.read<TString>(AddMailAttachment.Params.MIME_TYPE).get()
        val inlineCid = (params?.get(AddMailAttachment.Params.INLINE_CID) as? TString)?.get().orEmpty()

        val store = components.attachments
            ?: throw sessionContext.invalid(AddMailAttachment.Params.DATA, InvalidParameter.Reasons.NOT_READY)
        if (!MailAttachment.isValidFileName(fileName)) {
            throw sessionContext.invalid(AddMailAttachment.Params.FILE_NAME, InvalidParameter.Reasons.BAD_FORMAT)
        }
        if (!MailAttachment.isValidMimeType(mimeType)) {
            throw sessionContext.invalid(AddMailAttachment.Params.MIME_TYPE, InvalidParameter.Reasons.BAD_FORMAT)
        }
        if (!MailAttachment.isValidInlineCid(inlineCid)) {
            throw sessionContext.invalid(AddMailAttachment.Params.INLINE_CID, InvalidParameter.Reasons.BAD_FORMAT)
        }
        val draft = sessionContext.requireDraft(messageId, AddMailAttachment.Params.MESSAGE_ID)
        // ⚠ The whole set is written again, so it must all be here: a set still arriving by sync
        // would be written back short.
        val pieces = sessionContext.completePiecesOf(draft)
            ?: throw sessionContext.invalid(AddMailAttachment.Params.MESSAGE_ID, InvalidParameter.Reasons.NOT_READY)
        val existing = pieces.attachments.map { it.values() }

        val data = params.read<TByteArray>(AddMailAttachment.Params.DATA)
        // ⚠ Refused before the bytes are read or written: the size is known without them.
        if (existing.size >= MailAttachment.MAX_PER_MESSAGE ||
            existing.sumOf { it.sizeBytes } + data.size > MailAttachment.MAX_BYTES_PER_MESSAGE
        ) {
            throw sessionContext.invalid(AddMailAttachment.Params.DATA, InvalidParameter.Reasons.OUT_OF_RANGE)
        }
        val bytes = data.get()

        val blobId = store.newId()
        // The bytes before the row that names them.
        store.fileDatabase.writeRawByteArray(MailAttachment.localPathOf(blobId), bytes)
        val added = MailAttachmentValues(
            messageId = messageId,
            contentId = "",
            position = 0,
            blobId = blobId,
            fileName = fileName,
            mimeType = mimeType,
            sizeBytes = bytes.size.toLong(),
            inlineCid = inlineCid,
        )
        sessionContext.writeAttachmentSet(draft, existing + added, pieces.body?.values(), store, components.nowEpochMs())
        // This draft's pieces only: the rest waits for SyncMail, so adding a file never waits on it.
        sessionContext.publishMailContent(components, onlyMessageId = messageId)
        return null as T
    }
}

/** Publishes one message's pieces now (`publishMailContent`); see [PublishMailDraft]. */
internal class PublishMailDraftImplementation(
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
        val messageId = params.read<TString>(PublishMailDraft.Params.MESSAGE_ID).get()
        sessionContext.publishMailContent(components, onlyMessageId = messageId)
        return null as T
    }
}

internal class RemoveMailAttachmentImplementation(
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
        val messageId = params.read<TString>(RemoveMailAttachment.Params.MESSAGE_ID).get()
        val attachmentId = params.read<TString>(RemoveMailAttachment.Params.ATTACHMENT_ID).get()

        val store = components.attachments
            ?: throw sessionContext.invalid(RemoveMailAttachment.Params.ATTACHMENT_ID, InvalidParameter.Reasons.NOT_READY)
        val draft = sessionContext.requireDraft(messageId, RemoveMailAttachment.Params.MESSAGE_ID)
        val pieces = sessionContext.completePiecesOf(draft)
            ?: throw sessionContext.invalid(RemoveMailAttachment.Params.MESSAGE_ID, InvalidParameter.Reasons.NOT_READY)
        val existing = pieces.attachments
        if (existing.none { it.attachmentId.get() == attachmentId }) {
            throw sessionContext.invalid(RemoveMailAttachment.Params.ATTACHMENT_ID, InvalidParameter.Reasons.GONE)
        }
        sessionContext.writeAttachmentSet(
            draft,
            existing.filter { it.attachmentId.get() != attachmentId }.map { it.values() },
            pieces.body?.values(),
            store,
            components.nowEpochMs(),
        )
        return null as T
    }
}

/**
 * The bytes of a piece (an attachment, or a body piece): this device's copy, else pulled from the
 * realm's content plane. `null` when neither has them yet; a typed `gone` for a piece that does
 * not exist.
 */
internal class GetMailAttachmentDataImplementation(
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
        val attachmentId = params.read<TString>(GetMailAttachmentData.Params.ATTACHMENT_ID).get()
        val row = sessionContext.database.getData(sessionContext.mailAttachmentDataId(attachmentId)) as? MailAttachment
            ?: throw sessionContext.invalid(GetMailAttachmentData.Params.ATTACHMENT_ID, InvalidParameter.Reasons.GONE)
        val files = components.attachments?.fileDatabase ?: return null as T
        val bytes = sessionContext.pieceBytes(row, files) ?: return null as T
        return bytes.toTByteArray(sessionContext.context) as T
    }
}
