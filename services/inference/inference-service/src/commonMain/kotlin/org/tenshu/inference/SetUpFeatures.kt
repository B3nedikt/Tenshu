package org.tenshu.inference

import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.collection.list.TList
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.boolean
import org.tenshu.core.schema.listType
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.string
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/**
 * **The user's yes to features, done by the proxy** (`photos-feature-onboarding.md` §5, OB-D1): for
 * each of [capabilities], in order, it writes the realm's and this device's consent (a prerequisite
 * first), queues the models it needs here with [allowsCellular], and starts one indexing pass when
 * they are installed. One call per press; it returns once all of that is *asked for*, with each
 * feature's state, and [featureSetups] follows it from there.
 *
 * ⚠⚠ **A press, never a background act.** The caller must have shown the user what each feature is
 * and what it downloads (OB-D7). The proxy guards itself (OB-D6): a capability not offered at first
 * run, or one with nothing to set up on this platform, is answered [FeatureSetupState.Phases.REFUSED]
 * and nothing is written for it.
 * ⚠ Not a way to switch anything off: that stays the feature pages' and Settings' business.
 */
suspend fun InferenceService.setUpFeatures(
    capabilities: List<InferenceCapability>,
    allowsCellular: Boolean,
): TResult<TList<FeatureSetupState>> =
    findOperation<SetUpFeatures>(SetUpFeatures.ID)
        .setUpFeatures(capabilities.map { it.id }, allowsCellular)
        .asTaskInteractor<TList<FeatureSetupState>>()
        .execute()

interface SetUpFeatures : Operation {

    override val schema: OperationSchema get() = Schema

    fun setUpFeatures(capabilityIds: List<String>, allowsCellular: Boolean): RequestObject

    companion object {
        const val ID = "${InferenceService.ID}/setUpFeatures"

        /** Joins the capability ids of one call, as [AvailableModel] joins its capabilities. */
        const val SEPARATOR = ","

        val Schema = operation(
            id = ID,
            receiver = InferenceService.Schema.toType(),
            params = {
                string(Params.CAPABILITIES)
                boolean(Params.ALLOWS_CELLULAR)
            },
            returnType = listType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val CAPABILITIES = "$ID/capabilities"
        const val ALLOWS_CELLULAR = "$ID/allowsCellular"
    }
}
