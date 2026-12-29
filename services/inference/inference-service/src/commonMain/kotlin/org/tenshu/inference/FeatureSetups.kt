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
 * Where each setup [setUpFeatures] started on this device stands (`photos-feature-onboarding.md` §5):
 * the strip's source. One row per feature set up since this process started, until it is done.
 *
 * ⚠ A snapshot, read again whenever a download or index tick says something moved; not a stream.
 * ⚠ Device state held in the proxy's memory, never in the realm: after a restart a setup's downloads
 * go on (OB-1's journal) and the row is gone, so the strip ends while the Models page still shows them.
 */
suspend fun InferenceService.featureSetups(): TResult<TList<FeatureSetupState>> =
    findOperation<FeatureSetups>(FeatureSetups.ID)
        .featureSetups()
        .asTaskInteractor<TList<FeatureSetupState>>()
        .execute()

interface FeatureSetups : Operation {

    override val schema: OperationSchema get() = Schema

    fun featureSetups(): RequestObject

    companion object {
        const val ID = "${InferenceService.ID}/featureSetups"

        val Schema = operation(
            id = ID,
            receiver = InferenceService.Schema.toType(),
            params = {},
            returnType = listType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }
}
