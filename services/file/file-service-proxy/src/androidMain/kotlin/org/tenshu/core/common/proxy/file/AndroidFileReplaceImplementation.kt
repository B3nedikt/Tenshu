package org.tenshu.core.common.proxy.file

import org.tenshu.core.number.TInteger
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.TenshuException
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.read
import org.tenshu.core.file.system.ReplaceSourceFile
import org.tenshu.file.proxy.MotionThumbnailRenderer
import org.tenshu.files.util.ParcelFileDescriptorCache
import org.tenshu.storage.proxy.StorageCapacityHolder
import org.tenshu.sync.common.SyncBlockEmitterHolder

/** Android counterpart of [org.tenshu.file.impl.ReplaceFileImplementation]:
 *  the descriptor is read as [AndroidFileUploadImplementation] reads it, by range where it is a
 *  plain file, and stored with `replaceExisting = true` (in-place overwrite, no tombstone). */
internal class AndroidFileReplaceImplementation(
    private val fileDatabase: FileDatabase,
    private val fileDescriptorCache: ParcelFileDescriptorCache,
    private val syncBlockEmitterHolder: SyncBlockEmitterHolder? = null,
    private val deviceId: String? = null,
    private val storageCapacityHolder: StorageCapacityHolder? = null,
    /** M4: the `MOTION`-class mint — an overwrite re-mints every class. */
    private val motionThumbnailRenderer: MotionThumbnailRenderer? = null,
) : AsyncOperationImplementation {

    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?
    ): T {
        val parentPath: TString = params.read(ReplaceSourceFile.Params.PARENT_PATH)
        val fileName: TString = params.read(ReplaceSourceFile.Params.FILE_NAME)
        val uri: TString = params.read(ReplaceSourceFile.Params.URI)
        // The replacing file's own date — see `ReplaceFile`. Absent, the content is stamped `now`.
        val sourceModifiedAt: Long? = (params?.get(ReplaceSourceFile.Params.SOURCE_MODIFIED_AT) as? TInteger)?.get()

        val result = AndroidFileUploadImplementation(
            fileDatabase, fileDescriptorCache, syncBlockEmitterHolder, deviceId, storageCapacityHolder,
            motionThumbnailRenderer = motionThumbnailRenderer,
        ).uploadFile(
            sessionContext = sessionContext,
            parentPath = parentPath.get(),
            fileName = fileName.get(),
            contentUri = uri.get(),
            clientSourceModifiedAt = sourceModifiedAt,
            replaceExisting = true,
            dateFromDescriptor = false,
        )
        if (result is TResult.Failure<*>) {
            throw TenshuException(result.error)
        }
        @Suppress("UNCHECKED_CAST")
        return (result as TResult.Success<*>).value as T
    }
}
