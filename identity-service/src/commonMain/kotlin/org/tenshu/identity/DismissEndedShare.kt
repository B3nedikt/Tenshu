package org.tenshu.identity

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
 * The user has read the notice for [realmId]. ⚠ A cleanup still running keeps its row, because that row is
 * how it resumes after a crash.
 */
suspend fun IdentityService.dismissEndedShare(realmId: String): TResult<Data?> =
    findOperation<DismissEndedShare>(DismissEndedShare.ID)
        .dismissEndedShare(realmId)
        .asTaskInteractor<Data?>()
        .execute()

interface DismissEndedShare : Operation {

    override val schema: OperationSchema
        get() = Schema

    fun dismissEndedShare(realmId: String): RequestObject

    companion object {
        const val ID = "${IdentityService.ID}/dismissEndedShare"

        val Schema = operation(
            id = ID,
            receiver = IdentityService.Schema.toType(),
            params = {
                string(Params.REALM_ID)
            },
            returnType = Data.Schema.toType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val REALM_ID = "$ID/realmId"
    }
}
