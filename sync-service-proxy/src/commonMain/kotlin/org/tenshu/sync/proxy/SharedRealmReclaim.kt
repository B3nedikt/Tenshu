package org.tenshu.sync.proxy

import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.common.content.ContentEdge
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.id
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.identity.RealmReclaim
import org.tenshu.sync.common.SemanticMerger

/**
 * The [RealmReclaim] marker of each realm this account owns (`shared-realm-lifecycle.md` §4.3).
 *
 * ⚠⚠ A state only ever moves forward. [advance] never writes a lower state than the stored one, and
 * [RealmReclaimMerger] keeps the higher of two, so a device that has not yet seen `COMPLETE` cannot move a realm back.
 */
class RealmReclaims(private val executionContext: ExecutionContext) {

    /** [realmId]'s state, or [RealmReclaim.State.OFF] when this device holds no marker. */
    fun stateOf(realmId: String): String {
        val row = runCatching { executionContext.database.getData(idOf(realmId)) }.getOrNull() ?: return RealmReclaim.State.OFF
        return stateField(row) ?: RealmReclaim.State.OFF
    }

    /** Moves [realmId] to [state] if that is later than its stored state; returns whether it wrote. */
    fun advance(realmId: String, state: String): Boolean {
        if (RealmReclaim.State.rank(state) <= RealmReclaim.State.rank(stateOf(realmId))) return false
        executionContext.saveData(RealmReclaim.create(executionContext.context, realmId, state))
        return true
    }

    private fun idOf(realmId: String) = DataId.StringDataId.create(executionContext.context, RealmReclaim.ID, realmId)
}

/** Keeps the later of two [RealmReclaim] states, so the marker never moves back (`shared-realm-lifecycle.md` §4.3). */
class RealmReclaimMerger : SemanticMerger {

    override val typeId: String = RealmReclaim.ID

    override fun merge(executionContext: ExecutionContext, existing: Data, incoming: Data): Data =
        if (RealmReclaim.State.rank(stateField(incoming)) >= RealmReclaim.State.rank(stateField(existing))) incoming else existing
}

private fun stateField(row: Data): String? = runCatching {
    when (row) {
        is Entity<*> -> row.getFieldValue<TString>(RealmReclaim.Fields.STATE).get()
        is Composite -> row.getField<TString>(RealmReclaim.Fields.STATE).get()
        else -> null
    }
}.getOrNull()

/**
 * ⭐ The content edge a [SharedFile] row pushes (`shared-realm-lifecycle.md` §4.2): `(DATA_PROPERTY_ID, contentId |
 * none)` for a leaf, nothing for a folder, and nothing at all while its realm's marker is `OFF`.
 *
 * ## ⚠⚠ Why this is not the schema's `ContentReferencing` binding
 *
 * Every other content-bearing type answers through `ContentDeclarations.edgesOf`, from its schema. A shared file's
 * edge also depends on its **realm's** state: a realm holding any content it cannot describe must push no edge at
 * all, because an edge with no description pauses that realm's byte drain while freed bytes go uncharged
 * (§4.3 step 1). No schema declaration can say that, so the binding lives here, where the sync layer already names
 * [SharedFile] (`RealmWriteBoundary`). `SharedFile`'s composite is untouched (R7).
 *
 * ⚠ An empty list is "push no edge", which the relay reads as "keep this holder's registers": a device that has
 * not yet seen the marker re-emits a row harmlessly.
 */
internal object SharedFileContentEdges {

    /** [row]'s edges, or `null` when [row] is not a [SharedFile] (ask the schema instead). */
    fun of(executionContext: ExecutionContext, row: Data): List<ContentEdge>? {
        if (typeIdOf(row) != SharedFile.ID) return null
        if (boolField(row, SharedFile.Field.IS_FOLDER) != false) return emptyList()
        val realmId = textField(row, SharedFile.Field.REALM_ID) ?: return emptyList()
        if (!RealmReclaim.State.emitsEdges(RealmReclaims(executionContext).stateOf(realmId))) return emptyList()
        val contentId = textField(row, SharedFile.Field.CONTENT_ID)?.takeIf { it.isNotBlank() }
        return listOf(ContentEdge(propertyId = SharedFile.DATA_PROPERTY_ID, contentId = contentId, regenerable = false))
    }

    private fun typeIdOf(row: Data): String = (row as? Entity<*>)?.type?.get() ?: row.id

    private fun textField(row: Data, fieldId: String): String? = runCatching {
        when (row) {
            is Entity<*> -> row.getFieldValue<TString>(fieldId).get()
            is Composite -> row.getField<TString>(fieldId).get()
            else -> null
        }
    }.getOrNull()

    private fun boolField(row: Data, fieldId: String): Boolean? = runCatching {
        when (row) {
            is Entity<*> -> row.getFieldValue<TBoolean>(fieldId).get()
            is Composite -> row.getField<TBoolean>(fieldId).get()
            else -> null
        }
    }.getOrNull()
}

/** What the reclaim backfill's describe step did for one content ([SyncObserver.placeRealmContent], [SyncObserver.reviveRealmContent]). */
internal sealed interface RealmContentDescribe {
    /** In the realm as [refs], every one of which it holds (described, when the caller describes). */
    data class Described(val refs: List<String>) : RealmContentDescribe

    /** The realm's relay had freed it. The bytes are back as [refs], and the row's next push must revive them. */
    data class Freed(val refs: List<String>) : RealmContentDescribe

    /** The personal relay has no manifest of it, or it cannot be opened: nothing may describe it (§4.3 step 1). */
    data object Unsourced : RealmContentDescribe

    /** Could not be done now (offline, locked, a failed `PUT` or describe). A later pass tries again. */
    data object Failed : RealmContentDescribe
}
