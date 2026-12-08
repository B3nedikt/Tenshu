package org.tenshu.identity

import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.collection.list.TList
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.listType
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/**
 * The shared folders this device lost access to ([EndedShare]), for the app's notice and so it can close an
 * open viewer (`shared-realm-lifecycle.md` §5.3, §5.4).
 */
suspend fun IdentityService.getEndedShares(): TResult<TList<EndedShare>> =
    findOperation<GetEndedShares>(GetEndedShares.ID)
        .getEndedShares()
        .asTaskInteractor<TList<EndedShare>>()
        .execute()

interface GetEndedShares : Operation {

    override val schema: OperationSchema
        get() = Schema

    fun getEndedShares(): RequestObject

    companion object {
        const val ID = "${IdentityService.ID}/getEndedShares"

        val Schema = operation(
            id = ID,
            receiver = IdentityService.Schema.toType(),
            params = {},
            returnType = listType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }
}
