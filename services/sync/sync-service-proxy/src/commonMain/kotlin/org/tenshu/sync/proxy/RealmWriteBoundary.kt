package org.tenshu.sync.proxy

import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TConstant
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.DataIdProvider
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.File
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.SharedFileThumbnails
import org.tenshu.core.id
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.isSubtypeOf

/**
 * What one shared realm's stream may write on this device (threat model T-GR-09).
 *
 * A block that opens under a realm's key proves only that a holder of that key sealed it, so
 * everything it writes must stay inside that realm:
 *
 * - **A row's key carries this realm's `"$realmId::"` namespace**, read by the same parse that routes
 *   the row ([RealmRegistry.namespaceOf]), so the two cannot disagree. That covers every row a save
 *   would store, including a nested member with an identity of its own.
 * - **A `File` is never realm data.** Its key is a local path, and shared content is a [SharedFile].
 * - **A [SharedFile] describes itself consistently**: its `realmId` is this realm, its key is the one
 *   [SharedFile.compositeKey] derives, and its `fileId` is a single path segment, because that id
 *   names the file's place in local storage.
 * - **Content arrives only through a manifest** for [SharedFile.DATA_PROPERTY_ID] on an admitted row.
 *   A property block has neither a hash check nor a clock comparison, so [SyncProcessor] applies none
 *   from a shared realm.
 *
 * The personal processor has no boundary: its stream is written by the user's own devices.
 */
internal class RealmWriteBoundary(
    private val realmId: String,
    private val sessionContext: SessionContext,
) {

    /** Whether saving [row] would write only inside this realm. A row that cannot be read is refused. */
    fun admitsRow(row: Data): Boolean =
        runCatching { staysInRealm(row, MAX_NESTING) }.getOrDefault(false)

    /** Whether content may be materialised for [target]: a stored, admitted [SharedFile]. */
    fun admitsContentTarget(target: DataId): Boolean {
        val row = runCatching { sessionContext.database.getData(target) }.getOrNull() ?: return false
        return typeIdOf(row) == SharedFile.ID && admitsRow(row)
    }

    /**
     * [admitsContentTarget], for a manifest naming [propertyId]: the file's own data, or one of its thumbnail classes
     * (`drive-shared-placements.md` §11.4), each landing on a path of its own under the realm.
     */
    fun admitsManifest(target: DataId, propertyId: String): Boolean =
        (propertyId == SharedFile.DATA_PROPERTY_ID || SharedFileThumbnails.classOf(propertyId) != null) &&
            admitsContentTarget(target)

    private fun staysInRealm(row: Data, depth: Int): Boolean {
        if (depth == 0) return false
        val typeId = typeIdOf(row)
        val schema = sessionContext.schemaProvider.getSchema(typeId) as? CompositeSchema ?: return false
        if (schema.isSubtypeOf(File.ID)) return false
        val hasOwnIdentity =
            sessionContext.traitResolver.getTrait<DataIdProvider<out Data>>(typeId, DataIdProvider.ID) != null
        if (hasOwnIdentity && !isKeyInRealm(sessionContext.getDataId(row))) return false
        if (typeId == SharedFile.ID && !isConsistentSharedFile(row)) return false
        return nestedValues(row, schema).all { valueStaysInRealm(it, depth - 1) }
    }

    private fun valueStaysInRealm(value: Data, depth: Int): Boolean = when (value) {
        is TConstant -> true
        is TList<*> -> value.toList().all { valueStaysInRealm(it, depth) }
        is Composite -> staysInRealm(value, depth)
        else -> true
    }

    private fun nestedValues(row: Data, schema: CompositeSchema): List<Data> {
        val fields = schema.values.toList().mapNotNull { field ->
            val fieldId = field.id.get()
            when {
                row is Entity<*> -> row.getFieldValue<Data?>(fieldId)
                field.isOptional.get() -> (row as Composite).getOptionalField(fieldId)
                else -> (row as Composite).getField<Data>(fieldId)
            }
        }
        return fields + (row as? Entity<*>)?.properties?.values.orEmpty()
    }

    private fun isKeyInRealm(dataId: DataId?): Boolean {
        val key = (dataId as? DataId.StringDataId)?.keyValue?.get() ?: return false
        return RealmRegistry.namespaceOf(key) == realmId
    }

    private fun isConsistentSharedFile(row: Data): Boolean {
        val fileId = stringField(row, SharedFile.Field.FILE_ID)
        return stringField(row, SharedFile.Field.REALM_ID) == realmId &&
            stringField(row, SharedFile.Field.COMPOSITE_KEY) == SharedFile.compositeKey(realmId, fileId) &&
            isSinglePathSegment(fileId)
    }

    private fun isSinglePathSegment(id: String): Boolean =
        id.isNotEmpty() && id != "." && id != ".." && id != SharedFileThumbnails.DIRECTORY &&
            id.none { it == '/' || it == '\\' || it == '\u0000' }

    private fun stringField(row: Data, fieldId: String): String =
        if (row is Entity<*>) row.getFieldValue<TString>(fieldId).get()
        else (row as Composite).getField<TString>(fieldId).get()

    private fun typeIdOf(row: Data): String = if (row is Entity<*>) row.type.get() else row.id

    private companion object {
        /** Deeper than any schema nests. A row past it is refused rather than partly checked. */
        const val MAX_NESTING = 16
    }
}
