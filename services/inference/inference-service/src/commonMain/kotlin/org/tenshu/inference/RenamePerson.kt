package org.tenshu.inference

import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.number.TInteger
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
 * Renames the person called [from] to [to] on every photograph (IN-6 F6c-1,
 * `photos-people-and-pets.md` §6a F6c.4). ⚠ **A merge is this op**: when [to] is already a person,
 * [from]'s photographs fold into them, because `MediaLabel.labelKey` is `"$file/$capability/$label"`.
 *
 * ⚠⚠ **Not a field update.** The name is part of a label's identity, so per photograph this writes
 * the row under [to] and only then deletes the row under [from] — interrupted anywhere, every
 * photograph carries [from], [to] or both, never neither. Two people on screen is a half-state the
 * user can see and finish by repeating the rename; a photograph that silently lost its name is not.
 *
 * ⚠⚠ **Two strings, never a path list**: the proxy finds [from]'s rows itself, so the app's view of
 * the person and the realm cannot disagree, and no Binder chunking applies.
 *
 * ⚠ [from] matches case-insensitively, as People groups names (`groupPhotosByLabel` lowercases):
 * "Anna" and "anna" are one person on screen, so both rename. Only rows a person typed
 * ([ModelProvenance.User]) are touched.
 *
 * @return how many photographs **still carry [from]** once it returns: `0` is a finished rename. A
 *   positive count is a torn one, and running the same rename again finishes it.
 */
suspend fun InferenceService.renamePerson(from: String, to: String): TResult<TInteger> =
    findOperation<RenamePerson>(RenamePerson.ID)
        .renamePerson(from, to)
        .asTaskInteractor<TInteger>()
        .execute()

interface RenamePerson : Operation {

    override val schema: OperationSchema
        get() = Schema

    fun renamePerson(from: String, to: String): RequestObject

    companion object {
        const val ID = "tenshu/inference/renamePerson"

        val Schema = operation(
            id = ID,
            receiver = InferenceService.Schema.toType(),
            params = {
                string(id = Params.FROM)
                string(id = Params.TO)
            },
            returnType = TInteger.Schema.toType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val FROM = "$ID/from"
        const val TO = "$ID/to"
    }
}
