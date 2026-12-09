package org.tenshu.mail.client.impl

import org.tenshu.core.TByteArray
import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.impl.OperationRo
import org.tenshu.core.core.TContext
import org.tenshu.core.request.RequestChain
import org.tenshu.core.request.roProvider
import org.tenshu.core.schema.toType
import org.tenshu.mail.GetMailAttachmentBytes
import org.tenshu.mail.MailAttachment

/** The request-object binding for the `MailAttachment.Bytes` on-demand resolver. */
internal class GetMailAttachmentBytesRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), GetMailAttachmentBytes {

    override fun getBytes(attachment: MailAttachment): TByteArray {
        val nextChain = requestChain.addArray(
            OperationDto(
                params = mapOf(GetMailAttachmentBytes.Params.ATTACHMENT to attachment),
                schema = schema,
            )
        )
        return context.roProvider().createRequestObject(TByteArray.Schema.toType(), nextChain, context)
    }
}
