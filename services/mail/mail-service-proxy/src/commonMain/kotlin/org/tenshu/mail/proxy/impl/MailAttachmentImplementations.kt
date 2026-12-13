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
import org.tenshu.core.common.util.compare
import org.tenshu.core.entity.DataId
import org.tenshu.core.time.HybridLogicalClock
import org.tenshu.mail.AddMailAttachment
import org.tenshu.mail.GetMailAttachmentData
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailAttachmentValues
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailService
import org.tenshu.mail.PublishMailDraft
import org.tenshu.mail.RemoveMailAttachment
import org.tenshu.mail.isAttachment
import org.tenshu.mail.isSource
import org.tenshu.mail.isUnsentDraft
import org.tenshu.mail.proxy.MailAttachmentStore
import org.tenshu.mail.proxy.MailProxyComponents
import org.tenshu.mail.values
import org.tenshu.sync.common.SubtreeReapOrdering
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

/**
 * Removes [row] here and, through the tombstone, on every device. The tombstone is stamped now, or
 * at [authoredAt] when given.
 */
internal fun SessionContext.deleteAttachmentRow(
    row: MailAttachment,
    tombstoneEmitter: TombstoneEmitter?,
    authoredAt: HybridLogicalClock? = null,
) {
    val dataId = mailAttachmentDataId(row.attachmentId.get())
    deleteData(dataId)
    if (authoredAt == null) {
        tombstoneEmitter?.emit(targetEntityId = dataId, targetEntityType = MailAttachment.ID)
    } else {
        tombstoneEmitter?.emitAt(dataId, MailAttachment.ID, revokedDeviceId = null, authoredAt = authoredAt)
    }
}

/**
 * Removes every attachment row of [messageId] that [keep] does not hold, and the local bytes no
 * kept row names. Run when a message's content is fixed (sent) or the message is deleted. Before
 * that, only the device that minted a superseded version collects it, and only some
 * ([removeOwnSupersededVersions]): another device's concurrent edit may still win the merge and
 * name the rest.
 */
internal fun SessionContext.removeAttachmentRowsExcept(
    messageId: String,
    keep: List<MailAttachment>,
    components: MailProxyComponents,
) {
    val keptIds = keep.map { it.attachmentId.get() }.toSet()
    val keptBlobs = keep.map { it.blobId.get() }.toSet()
    val keptVersions = keep.map { it.contentId.get() }.toSet()
    for (row in attachmentRows().filter { it.messageId.get() == messageId && it.attachmentId.get() !in keptIds }) {
        if (row.blobId.get() !in keptBlobs) {
            // The content plane frees the bytes once the last row naming them is gone.
            components.attachments?.fileDatabase?.deleteFile(MailAttachment.localPathOf(row.blobId.get()))
        }
        components.attachments?.fileDatabase?.deleteFile(row.publishedMarker)
        if (row.contentId.get() !in keptVersions) {
            components.attachments?.fileDatabase?.deleteFile(mintedMarkerOf(row.contentId.get()))
        }
        deleteAttachmentRow(row, components.tombstoneEmitter)
    }
}

/** Where this device notes that it minted the content version [contentId] of a draft. */
internal fun mintedMarkerOf(contentId: String): String = "/.mail/minted/$contentId"

/** Notes that this device minted [contentId]; see [removeOwnSupersededVersions]. */
internal fun MailAttachmentStore.markMinted(contentId: String) {
    if (contentId.isNotEmpty()) fileDatabase.writeRawByteArray(mintedMarkerOf(contentId), MINTED)
}

/** This device minted [contentId]. `false` for `""`, which names no rows. */
internal fun MailAttachmentStore.isMinted(contentId: String): Boolean =
    contentId.isNotEmpty() && fileDatabase.fileSize(mintedMarkerOf(contentId)) != null

private val MINTED = byteArrayOf(1)

/**
 * Removes the earlier content versions of the draft [messageId] that this device minted and has
 * just superseded with [currentContentId]: each one holding a body piece and naming the same
 * attachment files, in order, as the current version. Their rows go with tombstones, and the body
 * bytes no remaining row names go from this device and, once the relay sees no row naming them,
 * from the content plane. Run by `SaveMailDraft` after it writes the message row of a new version.
 *
 * ⚠⚠ Safe while the draft is open only because of two rules together:
 *  - only the device that minted a version collects it, after its own message row has moved past
 *    it with a later stamp;
 *  - no device keeps a version it did not mint (`SaveMailDraft` writes a copy instead).
 * So the only message rows that name a collected version are the minting device's own earlier
 * ones, and those never win the merge again. "Keeps" covers every writer: `SaveMailDraft` writes
 * a copy, `SendMailMessage` writes one before it sends, and `AddMailAttachment` and
 * `RemoveMailAttachment` write a new version whose body has a blob of its own ([bodyToCarry]).
 *
 * ⚠ Only versions with a body piece: a runtime with no file store (the web) can keep an inline
 * version, but never one with a body piece. Only versions naming the same attachment files: a
 * device still showing an older version may copy it, and must find every attachment it names.
 * ⚠⚠ Never an imported draft's version (one holding a source piece): its ids are derived from the
 * file, so two devices that each imported the file both minted it and may both keep it. It goes
 * when the draft is sent or deleted (`removeAttachmentRowsExcept`).
 */
internal fun SessionContext.removeOwnSupersededVersions(
    messageId: String,
    currentContentId: String,
    store: MailAttachmentStore,
    tombstoneEmitter: TombstoneEmitter?,
) {
    val rows = attachmentRows().filter { it.messageId.get() == messageId }
    fun attachmentFilesOf(version: List<MailAttachment>) =
        version.filter { it.isAttachment }.sortedBy { it.position.get() }.map { it.blobId.get() }
    val versions = rows.groupBy { it.contentId.get() }
    val currentFiles = attachmentFilesOf(versions[currentContentId].orEmpty())
    val collected = versions.filter { (contentId, version) ->
        contentId != currentContentId &&
            store.isMinted(contentId) &&
            version.any { it.kind.get() == MailAttachment.Kind.BODY } &&
            version.none { it.isSource } &&
            attachmentFilesOf(version) == currentFiles
    }
    if (collected.isEmpty()) return
    val remainingBlobs = rows.filter { it.contentId.get() !in collected.keys }.map { it.blobId.get() }.toSet()
    for ((contentId, version) in collected) {
        for (row in version) {
            if (row.blobId.get() !in remainingBlobs) {
                store.fileDatabase.deleteFile(MailAttachment.localPathOf(row.blobId.get()))
            }
            store.fileDatabase.deleteFile(row.publishedMarker)
            deleteAttachmentRow(row, tombstoneEmitter)
        }
        store.fileDatabase.deleteFile(mintedMarkerOf(contentId))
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
        removeAttachmentRowsExcept(
            messageId,
            keep = rows.filter { it.contentId.get() == contentId || isAnotherReading(messageId, it.contentId.get(), contentId) },
            components,
        )
    }
}

/**
 * Whether [rowContentId] and [headContentId] are both readings of the imported message
 * [messageId] (`ImportedReading`), which a sweep leaves alone: only the device that read the
 * message again removes the older reading, and only once the newer one is on the content plane
 * (`rereadImportedMail`).
 * ⚠⚠ Rows sync on their own, so a device can hold a newer reading's pieces while its row still
 * names the older one: swept there, they would go on every device, and the newer row would land
 * naming nothing. And an older reading swept here, by a device that does not hold the newer one's
 * bytes, could be freed before those bytes reach the relay.
 */
internal fun isAnotherReading(messageId: String, rowContentId: String, headContentId: String): Boolean =
    importedReaderVersionOf(messageId, rowContentId) != null && importedReaderVersionOf(messageId, headContentId) != null

/**
 * Removes the piece rows left behind by a message deleted for good: rows whose message is not here
 * because it is **tombstoned**, and that are no newer than its tombstone. They go as a delete for
 * good takes them, each with a tombstone (so the relay drops its content edge) and with the bytes
 * no remaining row of the message names. Run on every `SyncMail`.
 *
 * Such a row comes from a device that wrote to the message (an attachment added, a long body
 * edited) before it saw the delete, and reaches this device after the tombstone. The message row
 * that device wrote with it is at or below the tombstone too, so sync refuses it, and nothing else
 * would ever remove the piece.
 *
 * ⚠⚠ Tombstoned, never merely absent: a row whose message has no tombstone here may simply have
 * arrived before its message, and is kept.
 * ⚠⚠ Below the tombstone only. A newer row belongs to the message **recreated** over the tombstone
 * (the same message imported or collected again, whose ids are derived from its bytes): its message
 * row is newer still, since a writer saves its pieces before the message, and is on its way.
 * ⚠⚠ A row with **no version** is kept, unlike the rule [SubtreeReapOrdering] states for a local
 * reap: a slice-snapshot row has none until the log reaches it, and may be the recreated message's
 * piece. It is removed by a later sync once its version is known.
 * ⚠⚠ Each tombstone is stamped **at the message's tombstone**, never now. A tombstone stamped now
 * would outrank a recreated message's piece under the same derived id on every device, should this
 * device be wrong about the piece; stamped at the deletion point it removes only what the delete
 * already covered.
 * ⚠ Does nothing without a [SubtreeReapOrdering] (a host with no sync), where no tombstone is known.
 */
internal fun SessionContext.removeOrphanedAttachmentRows(components: MailProxyComponents) {
    val ordering = components.tombstoneEmitter?.reapOrdering ?: return
    for ((messageId, rows) in attachmentRows().groupBy { it.messageId.get() }) {
        if (mailMessageById(messageId) != null) continue
        val deletedAt = ordering.deletionPointOf(mailMessageDataId(messageId)) ?: continue
        val (orphaned, kept) = rows.partition { row ->
            val version = ordering.versionOf(mailAttachmentDataId(row.attachmentId.get()))
            version != null && version.compare(deletedAt) < 0
        }
        if (orphaned.isEmpty()) continue
        val keptBlobs = kept.map { it.blobId.get() }.toSet()
        val keptVersions = kept.map { it.contentId.get() }.toSet()
        for (row in orphaned) {
            if (row.blobId.get() !in keptBlobs) {
                components.attachments?.fileDatabase?.deleteFile(MailAttachment.localPathOf(row.blobId.get()))
            }
            components.attachments?.fileDatabase?.deleteFile(row.publishedMarker)
            if (row.contentId.get() !in keptVersions) {
                components.attachments?.fileDatabase?.deleteFile(mintedMarkerOf(row.contentId.get()))
            }
            deleteAttachmentRow(row, components.tombstoneEmitter, authoredAt = deletedAt)
        }
    }
}

/**
 * [body], the body piece of [draft]'s current version, as a version this device writes may carry
 * it: as it is when this device minted that version (or there is no file store), else under a
 * blob of its own, written from the bytes this device holds. `null` for no body piece.
 *
 * ⚠⚠ Never the minting device's blob: that device collects its own superseded versions
 * ([removeOwnSupersededVersions]) and frees the body bytes no row of its own names, so a version
 * written elsewhere naming that blob could lose its body. Attachment blobs are carried as they
 * are, since a collected version names only files the current one names too.
 *
 * Throws NOT_READY when the bytes are not here: the composer opens a draft only with its whole
 * body, so a write from it always has them.
 */
internal fun SessionContext.bodyToCarry(
    draft: MailMessage,
    body: MailAttachment?,
    store: MailAttachmentStore?,
    paramId: String,
): MailAttachmentValues? {
    body ?: return null
    if (store == null || store.isMinted(draft.contentId.get())) return body.values()
    val bytes = store.fileDatabase.wholeBytesOf(body) ?: throw invalid(paramId, InvalidParameter.Reasons.NOT_READY)
    val blobId = store.newId()
    store.fileDatabase.writeRawByteArray(MailAttachment.localPathOf(blobId), bytes)
    return body.values().copy(blobId = blobId)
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
internal fun SessionContext.writeAttachmentSet(
    draft: MailMessage,
    set: List<MailAttachmentValues>,
    body: MailAttachmentValues?,
    store: MailAttachmentStore,
    nowEpochMs: Long,
) {
    val messageId = draft.messageId.get()
    val contentId = if (set.isEmpty() && body == null) "" else store.newId()
    store.markMinted(contentId)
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
        // Before the new file is written, so a refusal leaves no file behind.
        val body = sessionContext.bodyToCarry(draft, pieces.body, store, AddMailAttachment.Params.MESSAGE_ID)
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
        sessionContext.writeAttachmentSet(draft, existing + added, body, store, components.nowEpochMs())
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
            sessionContext.bodyToCarry(draft, pieces.body, store, RemoveMailAttachment.Params.MESSAGE_ID),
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
