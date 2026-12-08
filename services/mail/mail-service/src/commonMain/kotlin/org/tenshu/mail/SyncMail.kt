package org.tenshu.mail

import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/**
 * Exchange mail with the mail server: deliver what the outbox owes, then collect what has
 * arrived from each contact.
 *
 * Safe to run at any time and as often as wanted; a run that is cut short leaves nothing
 * half-done. A host runs it on every sync cycle.
 *
 * ⚠ It **does not fail** because the server was unreachable, the device could not send, or a
 * forged message was found: those are outcomes, reported in the [MailSyncResult]. It fails only
 * for a fault in this device's own state.
 */
suspend fun MailService.syncMail(): TResult<MailSyncResult> =
    findOperation<SyncMail>(SyncMail.ID)
        .syncMail()
        .asTaskInteractor<MailSyncResult>()
        .execute()

interface SyncMail : Operation {

    override val schema: OperationSchema get() = Schema

    fun syncMail(): RequestObject

    companion object {
        const val ID = "${MailService.ID}/syncMail"

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = { },
            returnType = MailSyncResult.Schema.toType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }
}
