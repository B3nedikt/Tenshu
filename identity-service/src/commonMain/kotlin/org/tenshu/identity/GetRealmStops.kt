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
 * The folders this account stopped sharing ([RealmStop]), for *Stopped, undo until …* (`shared-realm-lifecycle.md`
 * §6.2). Owner-side; empty on a member's device. ⚠ A Control without this op answers `UnsupportedOperationError`,
 * which an app must route to "update Control", never read as "nothing stopped".
 */
suspend fun IdentityService.getRealmStops(): TResult<TList<RealmStop>> =
    findOperation<GetRealmStops>(GetRealmStops.ID)
        .getRealmStops()
        .asTaskInteractor<TList<RealmStop>>()
        .execute()

interface GetRealmStops : Operation {

    override val schema: OperationSchema
        get() = Schema

    fun getRealmStops(): RequestObject

    companion object {
        const val ID = "${IdentityService.ID}/getRealmStops"

        val Schema = operation(
            id = ID,
            receiver = IdentityService.Schema.toType(),
            params = {},
            returnType = listType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }
}
