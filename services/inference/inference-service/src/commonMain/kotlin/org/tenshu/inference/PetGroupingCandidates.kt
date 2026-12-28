package org.tenshu.inference

import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.collection.list.TList
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.int
import org.tenshu.core.schema.listType
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

suspend fun InferenceService.petGroupingCandidates(
    limit: Int,
): TResult<TList<GroupedFace>> =
    findOperation<PetGroupingCandidates>(PetGroupingCandidates.ID)
        .petGroupingCandidates(limit)
        .asTaskInteractor<TList<GroupedFace>>()
        .execute()

/**
 * *"Are these the same pet?"* (`photos-pets.md` PT-5a, §11.2): animals the 0.85 automatic cut left
 * alone that look enough alike to be worth ASKING about. Read-only.
 *
 * ⚠⚠ A question, never a group: nothing here is drawn as a pet until the user says *Same pet* and names
 * it (`namePetGroup`). The same return shape and refusal as [PetGroups] — [GroupedFace] rows, one card
 * per `groupId` (derived for this call, never stored), the anchor first; [FaceGroupsUnavailable] for
 * every refusal, never an empty list.
 */
interface PetGroupingCandidates : Operation {

    override val schema: OperationSchema
        get() = Schema

    fun petGroupingCandidates(limit: Int): RequestObject

    companion object {
        const val ID = "tenshu/inference/petGroupingCandidates"

        val Schema = operation(
            id = ID,
            receiver = InferenceService.Schema.toType(),
            params = {
                int(id = Params.LIMIT)
            },
            returnType = listType(GroupedFace.Schema),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val LIMIT = "$ID/limit"
    }
}
