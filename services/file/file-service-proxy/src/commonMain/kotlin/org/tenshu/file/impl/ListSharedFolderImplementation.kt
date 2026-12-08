package org.tenshu.file.impl

import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.collection.list.SimpleTList
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.read
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.system.ListSharedFolder

/**
 * Phase 3c of `docs/proposals/drive-shared-realm-file-model.md`: lists the children
 * of folder `parentFileId` in shared realm `realmId` — the per-parent `SharedFile`
 * array the `SharedFileRelationMaintainer` derives, keyed on the parent's DataId
 * (an `EntityPropertyDataId` under `SharedFile.CHILDREN_RELATION_ID`). The browse
 * UI drills by passing a child folder's `fileId` as the next `parentFileId`
 * (`SharedFile.ROOT_PARENT` is the realm root).
 */
internal class ListSharedFolderImplementation : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?
    ): T {
        val realmId: TString = params.read(ListSharedFolder.Params.REALM_ID)
        val parentFileId: TString = params.read(ListSharedFolder.Params.PARENT_FILE_ID)

        val childrenRef = ArrayDatabaseReference(
            arrayId = DataId.EntityPropertyDataId.create(
                context = sessionContext.context,
                type = TList.ID,
                parentEntity = DataId.StringDataId.create(
                    context = sessionContext.context,
                    type = SharedFile.ID,
                    keyValue = SharedFile.compositeKey(realmId.get(), parentFileId.get()),
                ),
                propertyId = SharedFile.CHILDREN_RELATION_ID,
            ),
            // ⚠ Entities, so each row brings its size and date (`drive-shared-placements.md` §4.3). A reader goes through
            // `SharedFileRow.of`: an entity does not implement `SharedFile`.
            isEntity = true,
            elementSchemaId = SharedFile.ID,
        )
        // ⚠⚠ Only rows whose CURRENT parent is this folder (`shared-realm-lifecycle.md` §4.1). The relation adds a
        // row to its parent's array and never removes it, so a moved row is still in its old folder's array and a
        // soft-deleted one ([SharedFile.REMOVED_PARENT]) in its last folder's. The array is where to look, the row is
        // what decides.
        if (parentFileId.get() == SharedFile.REMOVED_PARENT) return SimpleTList(emptyList<Data>()) as T
        val children = (sessionContext.getArrayData(childrenRef)?.toList() ?: emptyList())
            .filter { currentParentOf(it) == parentFileId.get() }
        return SimpleTList(children) as T
    }

    /** The row's own `parentFileId`, whichever shape the store returned it in; null if unreadable. */
    private fun currentParentOf(row: Data): String? = when (row) {
        is Entity<*> -> runCatching { row.getFieldValue<TString>(SharedFile.Field.PARENT_FILE_ID).get() }.getOrNull()
        is Composite -> runCatching { row.getField<TString>(SharedFile.Field.PARENT_FILE_ID).get() }.getOrNull()
        else -> null
    }
}
