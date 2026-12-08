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
 * Put a message in another folder: a system folder ([MailFolder.ALL]) or a user folder that
 * exists (the id of a `MailLabel` of kind `FOLDER`).
 *
 * Fails for an unknown message, an unknown folder, or a folder this message may not occupy
 * ([MailFolder.isAllowed]): received mail cannot be moved to Sent, an unsent draft only to Trash
 * and back.
 */
suspend fun MailService.moveMailMessage(
    messageId: String,
    folder: String,
): TResult<Data?> =
    findOperation<MoveMailMessage>(MoveMailMessage.ID)
        .moveMailMessage(messageId, folder)
        .asTaskInteractor<Data?>()
        .execute()

interface MoveMailMessage : Operation {

    override val schema: OperationSchema get() = Schema

    fun moveMailMessage(
        messageId: String,
        folder: String,
    ): RequestObject

    companion object {
        const val ID = "${MailService.ID}/moveMailMessage"

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = {
                string(id = Params.MESSAGE_ID)
                string(id = Params.FOLDER)
            },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val MESSAGE_ID = "$ID/messageId"
        const val FOLDER = "$ID/folder"
    }
}
