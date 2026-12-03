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
 * Send a draft.
 *
 * **A local write; it does not touch the network.** The draft becomes a sent message — its
 * content is fixed and it moves to Sent — and one [MailOutboxEntry] is written per recipient.
 * [syncMail] delivers them. So this succeeds offline, and "sent" means "will be delivered".
 *
 * Sending a message that is already sent succeeds and changes nothing.
 *
 * Fails, leaving the draft exactly as it was, with an `InvalidParameter` on the message id:
 *
 * | Reason | Meaning |
 * |---|---|
 * | `gone` | No such message. |
 * | `bad-format` | Not a draft in Drafts: a received message, or a draft in Trash. |
 * | `empty` | No recipients. |
 * | `not-ready` | A recipient is not a contact this user can mail yet. |
 * | `out-of-range` | Too large to send. |
 */
suspend fun MailService.sendMailMessage(messageId: String): TResult<Data?> =
    findOperation<SendMailMessage>(SendMailMessage.ID)
        .sendMailMessage(messageId)
        .asTaskInteractor<Data?>()
        .execute()

interface SendMailMessage : Operation {

    override val schema: OperationSchema get() = Schema

    fun sendMailMessage(messageId: String): RequestObject

    companion object {
        const val ID = "${MailService.ID}/sendMailMessage"

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = { string(id = Params.MESSAGE_ID) },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val MESSAGE_ID = "$ID/messageId"
    }
}
