package org.tenshu.mail

import org.tenshu.core.Data
import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.boolean
import org.tenshu.core.schema.list
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/**
 * Mark messages read or unread, at most [SetMailMessageRead.MAX_MESSAGE_IDS] in one call. An id
 * with no message (deleted on another device meanwhile) is skipped.
 */
suspend fun MailService.setMailMessageRead(
    messageIds: List<String>,
    read: Boolean,
): TResult<Data?> =
    findOperation<SetMailMessageRead>(SetMailMessageRead.ID)
        .setMailMessageRead(messageIds, read)
        .asTaskInteractor<Data?>()
        .execute()

interface SetMailMessageRead : Operation {

    override val schema: OperationSchema get() = Schema

    fun setMailMessageRead(
        messageIds: List<String>,
        read: Boolean,
    ): RequestObject

    companion object {
        const val ID = "${MailService.ID}/setMailMessageRead"

        /**
         * The most ids one call takes. "Mark all as read" on a large folder is several calls: one
         * call is one write batch and one request, and an unbounded list would make either as
         * large as the folder.
         */
        const val MAX_MESSAGE_IDS: Int = 500

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = {
                list(id = Params.MESSAGE_IDS, of = TString.Schema)
                boolean(id = Params.READ)
            },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val MESSAGE_IDS = "$ID/messageIds"
        const val READ = "$ID/read"
    }
}
