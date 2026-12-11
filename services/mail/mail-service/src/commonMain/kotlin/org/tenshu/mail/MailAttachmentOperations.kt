package org.tenshu.mail

import org.tenshu.core.Data
import org.tenshu.core.Operation
import org.tenshu.core.TByteArray
import org.tenshu.core.TResult
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.byteArray
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.string
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/**
 * Attach a file to an unsent draft (`docs/proposals/mail-private-email-service.md` §3.8).
 *
 * The draft's attachments are written again as a whole under a new `MailMessage.contentId`, with
 * the new one last; see [MailAttachment] for why. The bytes are stored on this device.
 *
 * Fails if [messageId] is not an unsent draft, the name or type is malformed, or the message
 * would carry more than [MailAttachment.MAX_PER_MESSAGE] attachments or
 * [MailAttachment.MAX_BYTES_PER_MESSAGE] bytes of them.
 */
suspend fun MailService.addMailAttachment(
    messageId: String,
    fileName: String,
    mimeType: String,
    data: TByteArray,
    inlineCid: String? = null,
): TResult<Data?> =
    findOperation<AddMailAttachment>(AddMailAttachment.ID)
        .addMailAttachment(messageId, fileName, mimeType, data, inlineCid)
        .asTaskInteractor<Data?>()
        .execute()

interface AddMailAttachment : Operation {

    override val schema: OperationSchema get() = Schema

    fun addMailAttachment(
        messageId: String,
        fileName: String,
        mimeType: String,
        data: TByteArray,
        inlineCid: String?,
    ): RequestObject

    companion object {
        const val ID = "${MailService.ID}/addMailAttachment"

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = {
                string(id = Params.MESSAGE_ID)
                string(id = Params.FILE_NAME)
                string(id = Params.MIME_TYPE)
                byteArray(id = Params.DATA)
                string(id = Params.INLINE_CID, isOptional = true)
            },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val MESSAGE_ID = "$ID/messageId"
        const val FILE_NAME = "$ID/fileName"
        const val MIME_TYPE = "$ID/mimeType"
        const val DATA = "$ID/data"
        const val INLINE_CID = "$ID/inlineCid"
    }
}

/**
 * Take one attachment off an unsent draft. The rest are written again under a new
 * `MailMessage.contentId`, closing the gap in their positions.
 *
 * Fails if [messageId] is not an unsent draft or [attachmentId] is not one of its attachments.
 */
suspend fun MailService.removeMailAttachment(messageId: String, attachmentId: String): TResult<Data?> =
    findOperation<RemoveMailAttachment>(RemoveMailAttachment.ID)
        .removeMailAttachment(messageId, attachmentId)
        .asTaskInteractor<Data?>()
        .execute()

interface RemoveMailAttachment : Operation {

    override val schema: OperationSchema get() = Schema

    fun removeMailAttachment(messageId: String, attachmentId: String): RequestObject

    companion object {
        const val ID = "${MailService.ID}/removeMailAttachment"

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = {
                string(id = Params.MESSAGE_ID)
                string(id = Params.ATTACHMENT_ID)
            },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val MESSAGE_ID = "$ID/messageId"
        const val ATTACHMENT_ID = "$ID/attachmentId"
    }
}

/**
 * Hand a draft's current pieces (its off-row body and its attachments) that this device holds to
 * the realm's content plane now, rather than at the next `SyncMail`, so the user's other devices
 * can open it. Called when the composer closes; an autosave publishes nothing, since each one is a
 * new version of the body (§3.8).
 *
 * Does nothing for a message with no such pieces, one this device holds none of, or one already
 * published. A piece that could not be handed over is left for the next `SyncMail`.
 */
suspend fun MailService.publishMailDraft(messageId: String): TResult<Data?> =
    findOperation<PublishMailDraft>(PublishMailDraft.ID)
        .publishMailDraft(messageId)
        .asTaskInteractor<Data?>()
        .execute()

interface PublishMailDraft : Operation {

    override val schema: OperationSchema get() = Schema

    fun publishMailDraft(messageId: String): RequestObject

    companion object {
        const val ID = "${MailService.ID}/publishMailDraft"

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = {
                string(id = Params.MESSAGE_ID)
            },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val MESSAGE_ID = "$ID/messageId"
    }
}

/**
 * The bytes of an attachment, if **this device** has them; `null` if it does not yet (they are
 * fetched by `SyncMail`) or never will ([MailAttachment.unavailable]).
 */
suspend fun MailService.getMailAttachmentData(attachmentId: String): TResult<TByteArray?> =
    findOperation<GetMailAttachmentData>(GetMailAttachmentData.ID)
        .getMailAttachmentData(attachmentId)
        .asTaskInteractor<TByteArray?>()
        .execute()

interface GetMailAttachmentData : Operation {

    override val schema: OperationSchema get() = Schema

    fun getMailAttachmentData(attachmentId: String): RequestObject

    companion object {
        const val ID = "${MailService.ID}/getMailAttachmentData"

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = {
                string(id = Params.ATTACHMENT_ID)
            },
            returnType = TByteArray.Schema.toType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val ATTACHMENT_ID = "$ID/attachmentId"
    }
}
