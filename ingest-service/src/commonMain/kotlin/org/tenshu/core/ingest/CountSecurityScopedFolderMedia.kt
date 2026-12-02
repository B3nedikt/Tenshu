package org.tenshu.core.ingest

import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.core.findOperation
import org.tenshu.core.number.TInteger
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.string
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/**
 * How many files backup would take from a Control-owned folder grant. Control answers because only
 * it can open the bookmark; the caller sends the opaque handle and learns a number, never a path.
 * Fails when the folder cannot be opened, so "unknown" is never reported as an empty folder.
 */
suspend fun IngestService.countSecurityScopedFolderMedia(grant: String): TResult<TInteger> =
    findOperation<CountSecurityScopedFolderMedia>(CountSecurityScopedFolderMedia.ID)
        .countSecurityScopedFolderMedia(grant)
        .asTaskInteractor<TInteger>()
        .execute()

interface CountSecurityScopedFolderMedia : Operation {
    override val schema get() = Schema

    fun countSecurityScopedFolderMedia(grant: String): RequestObject

    companion object {
        const val ID = "${IngestService.ID}/countSecurityScopedFolderMedia"

        val Schema = operation(
            id = ID,
            receiver = IngestService.Schema.toType(),
            params = { string(Params.GRANT) },
            returnType = TInteger.Schema.toType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val GRANT = "$ID/grant"
    }
}
