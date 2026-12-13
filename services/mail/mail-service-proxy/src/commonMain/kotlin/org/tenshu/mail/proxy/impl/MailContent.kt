package org.tenshu.mail.proxy.impl

import kotlinx.coroutines.CancellationException
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.common.proxy.onDemandResolution
import org.tenshu.core.entity.Entity
import org.tenshu.mail.Bytes
import org.tenshu.mail.ContentRef
import org.tenshu.mail.GetMailAttachmentBytes
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailAttachmentValues
import org.tenshu.mail.MailBodyFormat
import org.tenshu.mail.MailMessage
import org.tenshu.mail.hasOffRowBody
import org.tenshu.mail.isBody
import org.tenshu.mail.proxy.MailProxyComponents
import org.tenshu.sync.common.EmitWaitResult
import org.tenshu.sync.common.awaitEmitIdleResult

/*
 * A message's content pieces and their bytes on the realm's content plane
 * (`docs/proposals/mail-private-email-service.md` §3.8).
 *
 *  - A **piece** is a `MailAttachment` row: an attachment, the full body of a message whose
 *    body is off the row (`MailAttachment.Kind.BODY`), or the bytes an imported message was read
 *    from (`MailAttachment.Kind.SOURCE`).
 *  - Its bytes are `MailAttachment.Bytes`, content-plane content addressed by the row's `blobId`.
 *    A device that holds them publishes them ([publishMailContent]); a device that does not pulls
 *    them on demand ([pieceBytes]).
 */

/**
 * Saves a piece row. ⚠⚠ The one writer: it always sets `MailAttachment.ContentRef`, the slot the
 * row declares its content by. A bare composite would declare none, and the relay would free bytes
 * the row still names.
 */
internal fun SessionContext.saveMailAttachmentRow(values: MailAttachmentValues): MailAttachment {
    val row = MailAttachment.create(context, values)
    saveData(Entity.create<MailAttachment>(context = context, composite = row) { set(MailAttachment.ContentRef, values.blobId) })
    return row
}

/** The body piece of [message]'s current content, or `null`: none on this device, or none at all. */
internal fun SessionContext.bodyPieceOf(message: MailMessage): MailAttachment? {
    val contentId = message.contentId.get()
    if (contentId.isEmpty() || !message.hasOffRowBody) return null
    return (database.getData(mailAttachmentDataId(MailAttachment.bodyIdFor(contentId))) as? MailAttachment)
        ?.takeIf { it.isBody && it.messageId.get() == message.messageId.get() }
}

/** Every piece of one version of a message's content. */
internal class MailPieces(val attachments: List<MailAttachment>, val body: MailAttachment?) {
    val all: List<MailAttachment> get() = attachments + listOfNotNull(body)
}

/**
 * Every piece of [message]'s current content if **all of them** are on this device, else `null`.
 * As `completeAttachmentsOf`, plus the body piece when the body is off the row.
 */
internal fun SessionContext.completePiecesOf(message: MailMessage): MailPieces? {
    // ⚠ A format a newer client wrote: its body is somewhere this version cannot tell, so the
    // content is never complete here, and nothing sends or rewrites it without the body.
    if (!MailBodyFormat.isKnown(message.bodyFormat.get())) return null
    val attachments = completeAttachmentsOf(message) ?: return null
    val body = bodyPieceOf(message)
    if (message.hasOffRowBody && body == null) return null
    return MailPieces(attachments, body)
}

/** The bytes of [row] if this device holds the whole file, else `null`. */
internal fun FileDatabase.wholeBytesOf(row: MailAttachment): ByteArray? {
    val path = MailAttachment.localPathOf(row.blobId.get())
    // ⚠ A file of another size is a write that was cut short, not the piece.
    if (fileSize(path) != row.sizeBytes.get()) return null
    return readBytes(path)?.get()?.takeIf { it.size.toLong() == row.sizeBytes.get() }
}

/**
 * Where this device notes that the piece row [attachmentId] holds its edge on the content plane.
 *
 * ⚠⚠ Per row, never per blob: the relay keeps content while **some row** declares it, and each row
 * declares its own edge. Rows of two content versions can name one blob (a draft's attachment
 * carried into its next version, an imported message's source under each reading); a marker per
 * blob let the second row skip its declaration, and removing the first row then freed bytes the
 * second still names.
 */
internal fun publishedMarkerOf(attachmentId: String): String = "/.mail/declared/${attachmentId.replace('|', '~')}"

internal val MailAttachment.publishedMarker: String get() = publishedMarkerOf(attachmentId.get())

/**
 * The bytes of [row]: this device's copy, else pulled from the realm's content plane and kept
 * here. `null` when neither has them (not published yet, or no content plane on this host).
 *
 * ⚠ Pulling is how a device added after the transit window, or a device opening a draft another
 * device attached to, gets the bytes. The transit share is never read here.
 */
internal suspend fun SessionContext.pieceBytes(row: MailAttachment, files: FileDatabase): ByteArray? {
    files.wholeBytesOf(row)?.let { return it }
    val resolution = context.onDemandResolution() ?: return null
    try {
        resolution.resolve(this, mailAttachmentDataId(row.attachmentId.get()), MailAttachment.Bytes.id, null)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        println("MailContent -> pulling a piece from the content plane failed: ${e.message}")
        return null
    }
    files.awaitWrites()
    val bytes = files.wholeBytesOf(row) ?: return null
    // Pulled from the content plane: it is there already.
    files.writeRawByteArray(row.publishedMarker, PUBLISHED)
    return bytes
}

/**
 * Publishes to the realm's content plane the bytes of every piece of every message's **current**
 * content that this device holds whole and has not published yet. Run after `AddMailAttachment`
 * and on every `SyncMail`, so a draft's attachments, a sent message's body and a received
 * message's bytes all reach the user's other devices without waiting for the transit share.
 *
 * ⚠ Idempotent across devices: `ensureContentOnRelay` uploads nothing when the content is already
 * resolvable, and only declares this row's edge. Rows first, then bytes: the rows' blocks are
 * drained before the upload, so a receiver never gets bytes it has no row for.
 *
 * @param onlyMessageId publish only this message's pieces, or every message's when `null`.
 * @param candidates the rows to consider instead of every piece row in the store: a caller that
 *   has just written its rows passes them, so that publishing one message never reads them all.
 * @return how many pieces were handed to the content plane.
 */
internal suspend fun SessionContext.publishMailContent(
    components: MailProxyComponents,
    onlyMessageId: String? = null,
    candidates: List<MailAttachment>? = null,
): Int {
    val files = components.attachments?.fileDatabase ?: return 0
    val holder = components.blockEmitterHolder ?: return 0
    if (holder.fileContentEmitter == null) return 0

    val messages = HashMap<String, MailMessage?>()
    val owed = (candidates ?: attachmentRows()).filter { row ->
        if (onlyMessageId != null && row.messageId.get() != onlyMessageId) return@filter false
        val message = messages.getOrPut(row.messageId.get()) { mailMessageById(row.messageId.get()) }
        message != null && row.contentId.get() == message.contentId.get() &&
            files.fileSize(row.publishedMarker) == null &&
            files.fileSize(MailAttachment.localPathOf(row.blobId.get())) == row.sizeBytes.get()
    }
    if (owed.isEmpty()) return 0

    if (holder.awaitEmitIdleResult(this) == EmitWaitResult.ConsumerGone) {
        println("MailContent -> this session's emit consumer is gone; publishing without draining the rows first")
    }
    val emitter = holder.fileContentEmitter ?: return 0
    var published = 0
    // ⚠ Every row, even of a blob another row has published: each row declares its own edge.
    for (row in owed) {
        val blobId = row.blobId.get()
        try {
            emitter.ensureContentOnRelay(
                targetEntityId = mailAttachmentDataId(row.attachmentId.get()),
                propertyId = MailAttachment.Bytes.id,
                filePath = MailAttachment.localPathOf(blobId),
                contentId = blobId,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Left unmarked: the next run tries again.
            println("MailContent -> publishing a piece failed: ${e.message}")
            continue
        }
        files.writeRawByteArray(row.publishedMarker, PUBLISHED)
        published++
    }
    return published
}

private val PUBLISHED = byteArrayOf(1)

/**
 * The on-demand resolver of `MailAttachment.Bytes`: this device's copy, or `null` when it has none
 * (the content plane then fetches it). ⚠ Never reads the transit share.
 */
internal class GetMailAttachmentBytesImplementation(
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
        val composite = caller as? Composite
            ?: params?.get(GetMailAttachmentBytes.Params.ATTACHMENT) as? Composite
            ?: return null as T
        val row = composite as? MailAttachment
            ?: (composite.getOptionalField(MailAttachment.Field.ATTACHMENT_ID) as? TString)?.get()
                ?.let { sessionContext.database.getData(sessionContext.mailAttachmentDataId(it)) as? MailAttachment }
            ?: return null as T
        val files = components.attachments?.fileDatabase ?: return null as T
        if (files.wholeBytesOf(row) == null) return null as T
        return files.readBytes(MailAttachment.localPathOf(row.blobId.get())) as T
    }
}
