package org.tenshu.inference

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
 * Ends [DownloadModel]'s download of a model and drops what it had fetched
 * (`photos-feature-onboarding.md` OB-1). A `DownloadModel` call waiting on it fails as cancelled.
 *
 * ⚠ Nothing to cancel is success: what the user asked for is that nothing downloads.
 * ⚠ Typed [ModelUnavailable] `TRANSPORT_FAILED` where this device's downloads cannot be ended.
 */
suspend fun InferenceService.cancelModelDownload(modelId: String): TResult<Data?> =
    findOperation<CancelModelDownload>(CancelModelDownload.ID)
        .cancelModelDownload(modelId)
        .asTaskInteractor<Data?>()
        .execute()

interface CancelModelDownload : Operation {

    override val schema: OperationSchema get() = Schema

    fun cancelModelDownload(modelId: String): RequestObject

    companion object {
        const val ID = "${InferenceService.ID}/cancelModelDownload"

        val Schema = operation(
            id = ID,
            receiver = InferenceService.Schema.toType(),
            params = {
                string(Params.MODEL_ID)
            },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val MODEL_ID = "$ID/modelId"
    }
}
