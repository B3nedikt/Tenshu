package org.tenshu.inference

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
 * The downloads this device has under way, whether or not anybody is waiting on them
 * (`photos-feature-onboarding.md` OB-1): a download outlives the call that asked for it and the
 * process that ran it, so a screen that opens later learns of it here and nowhere else.
 *
 * ⚠⚠ Read from the download journal, so a download **waiting** for its network is listed with
 * nothing fetched yet. Each row carries the download's mobile-data choice ([ModelDownloadUnderWay]).
 * ⚠ An empty list where downloads do not outlive the call (web): there, nothing runs unasked.
 */
suspend fun InferenceService.modelDownloads(): TResult<TList<ModelDownloadUnderWay>> =
    findOperation<ModelDownloads>(ModelDownloads.ID)
        .modelDownloads()
        .asTaskInteractor<TList<ModelDownloadUnderWay>>()
        .execute()

interface ModelDownloads : Operation {

    override val schema: OperationSchema get() = Schema

    fun modelDownloads(): RequestObject

    companion object {
        const val ID = "${InferenceService.ID}/modelDownloads"

        val Schema = operation(
            id = ID,
            receiver = InferenceService.Schema.toType(),
            params = {},
            returnType = listType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }
}
