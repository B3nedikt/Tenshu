package org.tenshu.file.proxy.ios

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
import org.tenshu.core.file.system.UploadSourceFile
import org.tenshu.core.number.TInteger
import org.tenshu.file.impl.InMemoryUploadSource
import org.tenshu.file.impl.StagedUploadSource
import org.tenshu.file.impl.UploadFileImplementation
import org.tenshu.file.impl.UploadSource
import org.tenshu.storage.proxy.StorageCapacityHolder
import org.tenshu.sync.common.SyncBlockEmitterHolder

/**
 * iOS implementation of [UploadSourceFile] — the structural twin of
 * `AndroidFileUploadImplementation`, differing only in how the source reference becomes bytes.
 *
 * Android's twin exists to cross a Binder boundary: Drive holds the `content://` grant, Control
 * does not, so the client plants a descriptor and this step resolves it. iOS route-1 has no such
 * boundary — the runtime is in-process — so the op exists here for the *other* reason the Android
 * one gets for free: the read happens **inside** the operation, where `LocalTaskExecutor`'s
 * catch-all turns a failure into a `TResult` instead of an `abort()`.
 * See `docs/proposals/drive-upload-source-read.md`.
 */
internal class IosUploadSourceFileImplementation(
    private val fileDatabase: FileDatabase,
    private val reader: IosUploadSourceReader,
    private val syncBlockEmitterHolder: SyncBlockEmitterHolder? = null,
    private val deviceId: String? = null,
    private val storageCapacityHolder: StorageCapacityHolder? = null,
) : AsyncOperationImplementation {

    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?
    ): T {
        val parentPath: TString = params.read(UploadSourceFile.Params.PARENT_PATH)
        val fileName: TString = params.read(UploadSourceFile.Params.FILE_NAME)
        val uri: TString = params.read(UploadSourceFile.Params.URI)
        // Optional. The client reads the source's own date where it holds the grant to do so — for
        // a PhotoKit asset that is the photo's creationDate, which is closer to the truth than the
        // import-moment mtime a picker copy carries. Absent means "fall back to now", proxy-side.
        val sourceModifiedAt: Long? =
            (params?.get(UploadSourceFile.Params.SOURCE_MODIFIED_AT) as? TInteger)?.get()

        val upload = UploadFileImplementation(
            fileDatabase, syncBlockEmitterHolder, deviceId, storageCapacityHolder,
            stillsFromStoredFile = true,
        )
        val source = uploadSourceOf(uri.get(), reader, fileDatabase, syncBlockEmitterHolder) { size ->
            upload.admit(sessionContext, parentPath.get(), fileName.get(), size)
        }
        val result = upload.uploadFile(
            sessionContext = sessionContext,
            parentPath = parentPath.get(),
            fileName = fileName.get(),
            source = source,
            sourceModifiedAt = sourceModifiedAt,
        )
        if (result is TResult.Failure<*>) {
            throw TenshuException(result.error)
        }
        @Suppress("UNCHECKED_CAST")
        return (result as TResult.Success<*>).value as T
    }
}

/**
 * iOS implementation of [ReplaceSourceFile] — the "Overwrite" conflict choice. Same shared upload
 * core with `replaceExisting = true`: an in-place overwrite, no delete and no tombstone.
 */
internal class IosReplaceSourceFileImplementation(
    private val fileDatabase: FileDatabase,
    private val reader: IosUploadSourceReader,
    private val syncBlockEmitterHolder: SyncBlockEmitterHolder? = null,
    private val deviceId: String? = null,
    private val storageCapacityHolder: StorageCapacityHolder? = null,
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

        val upload = UploadFileImplementation(
            fileDatabase, syncBlockEmitterHolder, deviceId, storageCapacityHolder,
            stillsFromStoredFile = true,
        )
        val source = uploadSourceOf(uri.get(), reader, fileDatabase, syncBlockEmitterHolder) { size ->
            upload.admit(sessionContext, parentPath.get(), fileName.get(), size, replaceExisting = true)
        }
        val result = upload.uploadFile(
            sessionContext = sessionContext,
            parentPath = parentPath.get(),
            fileName = fileName.get(),
            source = source,
            replaceExisting = true,
            sourceModifiedAt = sourceModifiedAt,
        )
        if (result is TResult.Failure<*>) {
            throw TenshuException(result.error)
        }
        @Suppress("UNCHECKED_CAST")
        return (result as TResult.Success<*>).value as T
    }
}

/**
 * What an upload of [uri] reads: the file [reader] staged, where it stages this source and the
 * store has somewhere to stage it, else the source's bytes.
 *
 * ⚠ Staged only where the upload can take a staged file: a proxy with no content emitter takes
 * bytes alone (`UploadFileImplementation.incomingForStreamedUpload`), and would refuse what was
 * just written.
 *
 * [admit] is handed to the reader, which asks it before it writes ([IosUploadSourceReader.stage]).
 */
private suspend fun uploadSourceOf(
    uri: String,
    reader: IosUploadSourceReader,
    fileDatabase: FileDatabase,
    syncBlockEmitterHolder: SyncBlockEmitterHolder?,
    admit: suspend (size: Long) -> Unit,
): UploadSource {
    val incoming = fileDatabase.incomingFiles()
        ?.takeIf { syncBlockEmitterHolder == null || syncBlockEmitterHolder.fileContentEmitter != null }
    val staged = incoming?.let { reader.stage(uri, it, admit) }
    return if (incoming != null && staged != null) {
        StagedUploadSource(incoming, staged.name, staged.contentHash)
    } else {
        InMemoryUploadSource(reader.readBytes(uri))
    }
}
