package org.tenshu.mail.client.impl

import org.tenshu.core.Data
import org.tenshu.core.TByteArray
import org.tenshu.core.TString
import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.impl.OperationRo
import org.tenshu.core.core.TContext
import org.tenshu.core.core.dataFactory
import org.tenshu.core.number.toTInteger
import org.tenshu.core.request.RequestChain
import org.tenshu.core.request.RequestObject
import org.tenshu.core.request.roProvider
import org.tenshu.core.schema.toType
import org.tenshu.core.toTBoolean
import org.tenshu.core.toTString
import org.tenshu.mail.AddMailAttachment
import org.tenshu.mail.DeleteMailMessage
import org.tenshu.mail.GetMailAttachmentData
import org.tenshu.mail.MailSyncResult
import org.tenshu.mail.MoveMailMessage
import org.tenshu.mail.ImportMailMessage
import org.tenshu.mail.PublishMailDraft
import org.tenshu.mail.RemoveMailAttachment
import org.tenshu.mail.SaveMailDraft
import org.tenshu.mail.SendMailMessage
import org.tenshu.mail.SetMailMessageRead
import org.tenshu.mail.SyncMail

/*
 * Client ROs for the mail operations.
 *
 * ⚠⚠ Each of these MUST also be registered in `mailServiceClientModule` with its `roFactory`:
 * dispatch goes through the client module's registration, and a miss surfaces as an opaque
 * `error/internal` at the first call, not as a missing-registration error.
 */

internal class SaveMailDraftRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), SaveMailDraft {

    override fun saveMailDraft(
        messageId: String,
        recipients: String,
        subject: String,
        body: String,
        threadId: String?,
        htmlBody: String?,
    ): RequestObject = send(
        buildMap {
            put(SaveMailDraft.Params.MESSAGE_ID, messageId.toTString(context))
            put(SaveMailDraft.Params.RECIPIENTS, recipients.toTString(context))
            put(SaveMailDraft.Params.SUBJECT, subject.toTString(context))
            put(SaveMailDraft.Params.BODY, body.toTString(context))
            if (threadId != null) put(SaveMailDraft.Params.THREAD_ID, threadId.toTString(context))
            if (htmlBody != null) put(SaveMailDraft.Params.HTML_BODY, htmlBody.toTString(context))
        }
    )
}

internal class MoveMailMessageRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), MoveMailMessage {

    override fun moveMailMessage(messageId: String, folder: String): RequestObject = send(
        buildMap {
            put(MoveMailMessage.Params.MESSAGE_ID, messageId.toTString(context))
            put(MoveMailMessage.Params.FOLDER, folder.toTString(context))
        }
    )
}

internal class SetMailMessageReadRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), SetMailMessageRead {

    override fun setMailMessageRead(messageIds: List<String>, read: Boolean): RequestObject = send(
        buildMap {
            put(SetMailMessageRead.Params.MESSAGE_IDS, context.dataFactory().createList<Data>(messageIds.map { it.toTString(context) }))
            put(SetMailMessageRead.Params.READ, read.toTBoolean(context))
        }
    )
}

internal class DeleteMailMessageRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), DeleteMailMessage {

    override fun deleteMailMessage(messageId: String): RequestObject = send(
        buildMap {
            put(DeleteMailMessage.Params.MESSAGE_ID, messageId.toTString(context))
        }
    )
}

internal class SendMailMessageRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), SendMailMessage {

    override fun sendMailMessage(messageId: String): RequestObject = send(
        buildMap {
            put(SendMailMessage.Params.MESSAGE_ID, messageId.toTString(context))
        }
    )
}

internal class SyncMailRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), SyncMail {

    override fun syncMail(): RequestObject {
        val nextChain = requestChain.addArray(OperationDto(params = emptyMap(), schema = schema))
        return context.roProvider().createRequestObject(
            type = MailSyncResult.Schema.toType(),
            requestChain = nextChain,
            context = context,
        )
    }
}

internal class AddMailAttachmentRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), AddMailAttachment {

    override fun addMailAttachment(
        messageId: String,
        fileName: String,
        mimeType: String,
        data: TByteArray,
        inlineCid: String?,
    ): RequestObject = send(
        buildMap {
            put(AddMailAttachment.Params.MESSAGE_ID, messageId.toTString(context))
            put(AddMailAttachment.Params.FILE_NAME, fileName.toTString(context))
            put(AddMailAttachment.Params.MIME_TYPE, mimeType.toTString(context))
            put(AddMailAttachment.Params.DATA, data)
            if (inlineCid != null) put(AddMailAttachment.Params.INLINE_CID, inlineCid.toTString(context))
        }
    )
}

internal class RemoveMailAttachmentRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), RemoveMailAttachment {

    override fun removeMailAttachment(messageId: String, attachmentId: String): RequestObject = send(
        buildMap {
            put(RemoveMailAttachment.Params.MESSAGE_ID, messageId.toTString(context))
            put(RemoveMailAttachment.Params.ATTACHMENT_ID, attachmentId.toTString(context))
        }
    )
}

internal class PublishMailDraftRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), PublishMailDraft {

    override fun publishMailDraft(messageId: String): RequestObject = send(
        buildMap {
            put(PublishMailDraft.Params.MESSAGE_ID, messageId.toTString(context))
        }
    )
}

internal class GetMailAttachmentDataRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), GetMailAttachmentData {

    override fun getMailAttachmentData(attachmentId: String): RequestObject {
        val params = mapOf<String, Data>(GetMailAttachmentData.Params.ATTACHMENT_ID to attachmentId.toTString(context))
        val nextChain = requestChain.addArray(OperationDto(params = params, schema = schema))
        return context.roProvider().createRequestObject(
            type = TByteArray.Schema.toType(),
            requestChain = nextChain,
            context = context,
        )
    }
}

/** Appends this operation with [params] to the chain, for an operation that returns nothing. */
internal fun OperationRo.send(params: Map<String, Data>): RequestObject {
    val nextChain = requestChain.addArray(OperationDto(params = params, schema = schema))
    return context.roProvider().createRequestObject(
        type = Data.Schema.toType(),
        requestChain = nextChain,
        context = context,
    )
}

internal class ImportMailMessageRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), ImportMailMessage {

    override fun importMailMessage(data: TByteArray, ownAddresses: TString?, gmailLabels: Boolean, thunderbirdFlags: Int?): RequestObject = send(
        buildMap {
            put(ImportMailMessage.Params.DATA, data)
            if (ownAddresses != null) put(ImportMailMessage.Params.OWN_ADDRESSES, ownAddresses)
            if (gmailLabels) put(ImportMailMessage.Params.GMAIL_LABELS, true.toTBoolean(context))
            if (thunderbirdFlags != null) put(ImportMailMessage.Params.THUNDERBIRD_FLAGS, (thunderbirdFlags.toLong() and 0xFFFFFFFFL).toTInteger(context))
        }
    )
}
