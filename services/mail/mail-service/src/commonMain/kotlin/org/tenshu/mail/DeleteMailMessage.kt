package org.tenshu.mail

import org.tenshu.core.Data
import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.string
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/**
 * Delete a message for good, on every device.
 *
 * ⚠ This is not "move to Trash" ([moveMailMessage] is). It removes the row and emits its
 * tombstone; there is no undo. Deleting a message that does not exist succeeds.
 */
suspend fun MailService.deleteMailMessage(
    messageId: String,
): TResult<Data?> =
    findOperation<DeleteMailMessage>(DeleteMailMessage.ID)
        .deleteMailMessage(messageId)
        .asTaskInteractor<Data?>()
        .execute()

interface DeleteMailMessage : Operation {

    override val schema: OperationSchema get() = Schema

    fun deleteMailMessage(
        messageId: String,
    ): RequestObject

    companion object {
        const val ID = "${MailService.ID}/deleteMailMessage"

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
