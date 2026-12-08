package org.tenshu.file.impl

import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.read
import org.tenshu.core.common.proxy.onDemandResolution
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.SharedFileThumbnails
import org.tenshu.core.file.system.ReadSharedThumbnail

/**
 * Reads stored thumbnail `thumbnailClass` of shared file `fileId` in realm `realmId` (`drive-shared-placements.md`
 * §11.4), the way [ReadSharedFileImplementation] reads the file: drive the on-demand fetch of the class's own property
 * ([SharedFileThumbnails.propertyId]), which the realm-aware applier decrypts and lands on
 * [SharedFileThumbnails.bytePath], then read those bytes. `null` when the class is unknown, not listed, or not here yet.
 */
internal class ReadSharedThumbnailImplementation(
    private val fileDatabase: FileDatabase,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?
    ): T {
        val realmId = params.read<TString>(ReadSharedThumbnail.Params.REALM_ID).get()
        val fileId = params.read<TString>(ReadSharedThumbnail.Params.FILE_ID).get()
        val thumbnailClass = params.read<TString>(ReadSharedThumbnail.Params.THUMBNAIL_CLASS).get()
        if (thumbnailClass !in SharedFileThumbnails.CLASSES) return null as T

        val sharedFileDataId = DataId.StringDataId.create(
            context = sessionContext.context,
            type = SharedFile.ID,
            keyValue = SharedFile.compositeKey(realmId, fileId),
        )
        // ⚠ Only a class the row lists: anything else was never placed, and asking would cost a relay round trip.
        val row = sessionContext.database.getData(sharedFileDataId, asEntity = true) ?: return null as T
        if (thumbnailClass !in SharedFileThumbnails.ofRow(row)) return null as T
        sessionContext.context.onDemandResolution()?.resolve(
            sessionContext = sessionContext,
            entityId = sharedFileDataId,
            propertyId = SharedFileThumbnails.propertyId(thumbnailClass),
            params = null,
        )
        return fileDatabase.readBytes(SharedFileThumbnails.bytePath(realmId, fileId, thumbnailClass)) as T
    }
}
