package org.tenshu.inference.proxy

import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.TenshuException
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.get
import org.tenshu.core.number.TInteger
import org.tenshu.core.number.toTInteger
import org.tenshu.inference.FaceGroupsUnavailable
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.InferenceService
import org.tenshu.inference.MediaLabel
import org.tenshu.inference.ModelProvenance
import org.tenshu.inference.PetGroupingCandidates
import org.tenshu.inference.RejectPetGrouping

/**
 * `petGroupingCandidates` (`photos-pets.md` PT-5a, §11.5): `petGroups`' implementation — the same
 * `PET_RECOGNITION` consent, store gate, withdrawal-first deletion, backend check and refusals — serving
 * [petGroupingCandidates] instead of the automatic groups.
 *
 * ⚠⚠ Read-only. Its two extra reads happen only after every gate has passed:
 * - the photographs that already carry a user-typed pet name (rule 1) — synced realm labels;
 * - the pet store's cannot-links (rule 4). ⚠⚠ An unreadable rejections file FAILS the op
 *   (`RejectionsUnreadable`): answering without it would ask again across every No this device recorded.
 */
internal fun petGroupingCandidatesImplementation(
    registry: InferenceBackendRegistry,
    grouping: FaceGroupingComponents,
    deviceId: String,
    storeGate: (suspend () -> Boolean)?,
    petBackend: PetBackend?,
    rules: PetCandidateRules = PetCandidateRules.BestGuess,
): AsyncOperationImplementation = FaceGroupsImplementation(
    registry, grouping.store, grouping.clustering, deviceId, grouping.livePaths, storeGate,
    capability = InferenceCapability.PET_RECOGNITION,
    limitParam = PetGroupingCandidates.Params.LIMIT,
    backendFor = { petBackend?.takeIf { backend -> backend.available() } },
    group = { session, rows ->
        val cannotLink = grouping.store.rejections().mapNotNullTo(HashSet()) { PetPairs.pairOf(it) }
        petGroupingCandidates(rows, grouping.clustering, session.userNamedPetPaths(), cannotLink, rules)
    },
)

/**
 * Every photograph carrying a pet name a person typed — a `petRecognition` [MediaLabel] whose
 * provenance is user-authored. ⚠ A model's row is never a name, as `renamePerson` reads it.
 */
private fun SessionContext.userNamedPetPaths(): Set<String> {
    val ref = ArrayDatabaseReference(
        arrayId = DataId.RelationDataId.create(
            context = context,
            type = TList.ID,
            relationId = InferenceService.Relations.LABELS,
        ),
        isEntity = true,
        elementSchemaId = MediaLabel.ID,
    )
    return getArrayData(ref)?.toList().orEmpty().mapNotNullTo(HashSet()) { data ->
        if (data.text(MediaLabel.Fields.CAPABILITY) != InferenceCapability.PET_RECOGNITION.id) return@mapNotNullTo null
        val producedBy = data.text(MediaLabel.Fields.PRODUCED_BY) ?: return@mapNotNullTo null
        if (ModelProvenance.parse(producedBy)?.isUserAuthored != true) return@mapNotNullTo null
        data.text(MediaLabel.Fields.FILE_PATH)
    }
}

private fun Data.text(fieldId: String): String? = runCatching {
    when (this) {
        is Entity<*> -> getFieldValue<TString>(fieldId).get()
        is Composite -> getField<TString>(fieldId).get()
        else -> null
    }
}.getOrNull()

/**
 * [RejectPetGrouping] — *"Not the same"*, one cannot-link per pair (`photos-pets.md` §11.4).
 *
 * ⚠⚠ **No realm write.** The records go to the pet store's `FaceRejections` ([PetPairs]), which share
 * `pets.log`'s custody (threat model A40 *Same pet?*). Consent gates it as `rejectPetSuggestion` is gated:
 * a "No" arriving after a withdrawal must not create pet data the switch was just used to stop.
 * ⚠ Pairs on a photograph the store holds no template for — either side — are dropped (`reject`'s custody).
 */
internal class RejectPetGroupingImplementation(
    private val pets: FaceTemplateStore,
    private val deviceId: String,
    private val storeGate: (suspend () -> Boolean)? = null,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?
    ): T {
        val paths = (params?.get(RejectPetGrouping.Params.FILE_PATHS) as? TList<*>)
            ?.toList()?.map { (it as? TString)?.get().orEmpty() }.orEmpty()
        val boxes = (params?.get(RejectPetGrouping.Params.BOXES_PER_MILLE) as? TList<*>)
            ?.toList()?.map { ((it as? TInteger)?.get() ?: -1L).toInt() }.orEmpty()

        // ⚠ A caller mistake writes nothing and claims nothing — before consent, as `rejectPetSuggestion`.
        val zero = 0L.toTInteger(sessionContext.context) as T
        if (paths.isEmpty() || paths.size % 2 != 0 || boxes.size != paths.size * 4) return zero
        if (paths.size / 2 > RejectPetGrouping.MAX_PAIRS) return zero
        if (paths.any { it.isBlank() } || boxes.any { it !in 0..1000 }) return zero
        val endpoints = paths.mapIndexed { i, path ->
            PetEndpoint(path, boxes[4 * i], boxes[4 * i + 1], boxes[4 * i + 2], boxes[4 * i + 3])
        }
        val records = endpoints.chunked(2).map { (a, b) -> PetPairs.record(a, b) ?: return zero }

        if (storeGate != null && !storeGate.invoke()) {
            unavailable(sessionContext, FaceGroupsUnavailable.Reasons.NO_BACKEND, "this device's pet data cannot be used right now")
        }
        val capability = InferenceCapability.PET_RECOGNITION
        if (!sessionContext.hasInferenceConsent(capability, deviceId)) {
            unavailable(
                sessionContext,
                FaceGroupsUnavailable.Reasons.NO_CONSENT,
                "${capability.id} consent absent for realm or device $deviceId",
            )
        }
        return pets.reject(records).toLong().toTInteger(sessionContext.context) as T
    }

    private fun unavailable(sessionContext: SessionContext, reason: String, message: String): Nothing =
        throw TenshuException(
            FaceGroupsUnavailable.create(context = sessionContext.context, reason = reason, message = message),
        )
}
