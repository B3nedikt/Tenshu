package org.tenshu.inference

import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.core.findOperation
import org.tenshu.core.number.TInteger
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.list
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

suspend fun InferenceService.rejectPetGrouping(
    filePaths: List<String>,
    boxesPerMille: List<Int>,
): TResult<TInteger> =
    findOperation<RejectPetGrouping>(RejectPetGrouping.ID)
        .rejectPetGrouping(filePaths, boxesPerMille)
        .asTaskInteractor<TInteger>()
        .execute()

/**
 * *"Not the same"* (`photos-pets.md` PT-5a, §11.4): a cannot-link per PAIR of animals, so
 * `petGroupingCandidates` never asks across it again.
 *
 * ⚠ Pairs in order: [Params.FILE_PATHS] holds two paths per pair and [Params.BOXES_PER_MILLE] eight
 * thousandths (each endpoint's left, top, right, bottom, as `GroupedFace` gave them).
 *
 * ⚠⚠ **Device-local, no realm write** — the pet store's rejections, with `pets.log`'s custody (threat
 * model A40, *Same pet?*). Returns how many pairs were new; a re-sent No folds.
 */
interface RejectPetGrouping : Operation {

    override val schema: OperationSchema
        get() = Schema

    fun rejectPetGrouping(filePaths: List<String>, boxesPerMille: List<Int>): RequestObject

    companion object {
        const val ID = "tenshu/inference/rejectPetGrouping"

        /** One card's pairs at most: 12 members make 66. ⚠ A bound on one call, not a product number. */
        const val MAX_PAIRS: Int = 66

        val Schema = operation(
            id = ID,
            receiver = InferenceService.Schema.toType(),
            params = {
                list(id = Params.FILE_PATHS, of = TString.Schema)
                list(id = Params.BOXES_PER_MILLE, of = TInteger.Schema)
            },
            returnType = TInteger.Schema.toType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val FILE_PATHS = "$ID/filePaths"
        const val BOXES_PER_MILLE = "$ID/boxesPerMille"
    }
}
