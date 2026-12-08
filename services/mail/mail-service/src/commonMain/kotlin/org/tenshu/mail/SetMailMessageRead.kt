package org.tenshu.mail

import org.tenshu.core.Data
import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.boolean
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.string
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/** Mark a message read or unread. Fails for an unknown message. */
suspend fun MailService.setMailMessageRead(
    messageId: String,
    read: Boolean,
): TResult<Data?> =
    findOperation<SetMailMessageRead>(SetMailMessageRead.ID)
        .setMailMessageRead(messageId, read)
        .asTaskInteractor<Data?>()
        .execute()

interface SetMailMessageRead : Operation {

    override val schema: OperationSchema get() = Schema

    fun setMailMessageRead(
        messageId: String,
        read: Boolean,
    ): RequestObject

    companion object {
        const val ID = "${MailService.ID}/setMailMessageRead"

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = {
                string(id = Params.MESSAGE_ID)
                boolean(id = Params.READ)
            },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val MESSAGE_ID = "$ID/messageId"
        const val READ = "$ID/read"
    }
}
