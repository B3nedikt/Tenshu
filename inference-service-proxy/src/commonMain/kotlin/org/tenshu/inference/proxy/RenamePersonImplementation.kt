package org.tenshu.inference.proxy

import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.TenshuException
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.number.toTInteger
import org.tenshu.inference.FaceGroupsUnavailable
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.InferenceService
import org.tenshu.inference.MediaLabel
import org.tenshu.inference.ModelProvenance
import org.tenshu.inference.RenamePerson
import org.tenshu.sync.common.TombstoneEmitter

/**
 * [RenamePerson]: every photograph's `User` row under `from` gets a twin under `to`, then the old
 * rows are tombstoned and deleted (`photos-people-and-pets.md` §6a F6c.4).
 *
 * ⚠⚠⚠ **This op deletes realm data**, which nothing else in `:inference-service-proxy` does. A bare
 * `deleteData` removes the local row only: peers never hear of it, and the relay's echo of this
 * device's earlier save brings it back. So the old rows go as tombstones first, through
 * [tombstoneEmitter], and are deleted locally only once the batch was named for the wire (threat
 * model A40 *Label edits*).
 *
 * ⚠⚠ **New before old.** All the new rows are written before any old one is deleted: interrupted
 * anywhere, a photograph carries `from`, `to` or both — never neither. What the user then sees is two
 * people, and the same rename finishes it ([RenamePerson] returns what is left).
 *
 * ⚠ [tombstoneEmitter] `null` means this wiring has no sync plane (a test, or a proxy built without
 * one): the old rows are deleted locally, the long-standing local-only behaviour. An emitter that
 * answers `null` (a locked realm, say) deletes **nothing**: the new rows stay, so the user sees both
 * names and can repeat the rename once the realm is open.
 *
 * ⚠ Consent gates it exactly as it gates naming (D9): a device without the switch cannot rename, as
 * it cannot name.
 */
internal class RenamePersonImplementation(
    private val deviceId: String,
    private val tombstoneEmitter: () -> TombstoneEmitter?,
    /** Where this device's "not Anna" answers live, so they follow the rename (D6). `null`: none here. */
    private val rejections: FaceTemplateStore? = null,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        executionContext: ExecutionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val from = (params?.get(RenamePerson.Params.FROM) as? TString)?.get().orEmpty().trim()
        val to = (params?.get(RenamePerson.Params.TO) as? TString)?.get().orEmpty().trim()
        // ⚠ A caller mistake writes nothing and claims nothing, ahead of consent for
        // `NameFaceGroupImplementation`'s reason. An unchanged name is not a rename.
        if (from.isEmpty() || to.isEmpty() || from == to) return null as T

        if (!executionContext.hasInferenceConsent(CAPABILITY, deviceId)) {
            throw TenshuException(
                FaceGroupsUnavailable.create(
                    context = executionContext.context,
                    reason = FaceGroupsUnavailable.Reasons.NO_CONSENT,
                    // ⚠ Diagnostics, never copy (see `NameFaceGroupImplementation`).
                    message = "${CAPABILITY.id} consent absent for realm or device $deviceId",
                ),
            )
        }

        val old = executionContext.userRowsNamed(from)
        // 1 — the new rows, all of them. ⚠ The stamp and confidence are COPIED from the old row,
        // never re-derived: only a person's own rows are here, and they stay a person's.
        old.forEach { row ->
            executionContext.saveData(
                Entity.create<MediaLabel>(
                    context = executionContext.context,
                    composite = MediaLabel.create(
                        context = executionContext.context,
                        filePath = row.path,
                        capability = CAPABILITY,
                        label = to,
                        confidencePerMille = row.confidencePerMille,
                        producedBy = ModelProvenance.User,
                    ),
                ),
            )
        }

        // 2 — the old rows, as tombstones first. ⚠ A row whose key is also the new one's (a case-only
        // change folds: "anna" → "Anna" are two keys; "Anna" → "Anna" never reaches here) is never
        // deleted, because the new row IS it.
        val doomed = old.filter { it.label != to }.map { it.id(executionContext) }
        if (doomed.isNotEmpty()) {
            val emitter = tombstoneEmitter()
            val named = emitter?.emitAll(doomed.map { TombstoneEmitter.Target(it, MediaLabel.ID) })
            // ⚠⚠ `null` from an emitter is "could not be named for the wire": deleting anyway would
            // destroy the only ids that could tombstone these rows later. Keep them; the user sees
            // both names and repeats the rename.
            if (emitter == null || named != null) doomed.forEach { executionContext.deleteData(it) }
        }

        // D6: a merge asserts one person, so "not Anna" is "not Anne". ⚠ Best effort: a rejections
        // file that cannot be read costs a repeated question, never the rename.
        runCatching { rejections?.renameRejections(from, to) }

        val left = executionContext.userRowsNamed(from).count { it.label != to }
        return left.toLong().toTInteger(executionContext.context) as T
    }

    private class Row(val path: String, val label: String, val confidencePerMille: Int) {
        fun id(executionContext: ExecutionContext): DataId = DataId.StringDataId.create(
            context = executionContext.context,
            type = MediaLabel.ID,
            keyValue = MediaLabel.labelKey(path, CAPABILITY, label),
        )
    }

    /** Every face row a person typed whose name is [name], ignoring case (People's grouping rule). */
    private fun ExecutionContext.userRowsNamed(name: String): List<Row> {
        val ref = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(
                context = context,
                type = TList.ID,
                relationId = InferenceService.Relations.LABELS,
            ),
            isEntity = true,
            elementSchemaId = MediaLabel.ID,
        )
        return getArrayData(ref)?.toList().orEmpty().mapNotNull { data ->
            val capability = data.text(MediaLabel.Fields.CAPABILITY) ?: return@mapNotNull null
            if (capability != CAPABILITY.id) return@mapNotNull null
            val label = data.text(MediaLabel.Fields.LABEL)?.trim() ?: return@mapNotNull null
            if (!label.equals(name, ignoreCase = true)) return@mapNotNull null
            val producedBy = data.text(MediaLabel.Fields.PRODUCED_BY) ?: return@mapNotNull null
            // ⚠⚠ Only a person's own words: a row a model produced is never promoted to a name.
            if (ModelProvenance.parse(producedBy)?.isUserAuthored != true) return@mapNotNull null
            val path = data.text(MediaLabel.Fields.FILE_PATH) ?: return@mapNotNull null
            val confidence = data.number(MediaLabel.Fields.CONFIDENCE_PER_MILLE)?.toInt() ?: 1_000
            Row(path, data.text(MediaLabel.Fields.LABEL) ?: label, confidence)
        }
    }

    private fun Data.text(fieldId: String): String? = runCatching {
        when (this) {
            is Entity<*> -> getFieldValue<TString>(fieldId).get()
            is Composite -> getField<TString>(fieldId).get()
            else -> null
        }
    }.getOrNull()

    private fun Data.number(fieldId: String): Long? = runCatching {
        when (this) {
            is Entity<*> -> getFieldValue<org.tenshu.core.number.TInteger>(fieldId).get()
            is Composite -> getField<org.tenshu.core.number.TInteger>(fieldId).get()
            else -> null
        }
    }.getOrNull()

    private companion object {
        val CAPABILITY = InferenceCapability.FACE_CLUSTERING
    }
}
