@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.tenshu.sdk.ios

import app.tenshu.drive.data.FilesRepositoryPlatformDelegate
import app.tenshu.drive.data.FolderListing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.file.system.replaceSourceFile
import org.tenshu.core.file.system.uploadSourceFile
import org.tenshu.file.client.fileService

/**
 * iOS [FilesRepositoryPlatformDelegate] — the ingest half of the route-1 client
 * (ios-drive-parity.md P3a).
 *
 * ⭐ **This no longer reads bytes.** Since Ph1b of `drive-upload-source-read.md` it hands the
 * *source reference* to `UploadSourceFile` / `ReplaceSourceFile` and the read happens inside the
 * operation, where `LocalTaskExecutor`'s catch-all converts a failure into a `TResult`. Reading
 * here meant the read ran while evaluating the op's arguments — before any `TResult` existed — so
 * an unreadable source threw past every handler and `abort()`ed the app. `IosPhotoUploadSource` is the
 * one reader now, and it runs proxy-side.
 *
 * `sourceModifiedAt` stays client-side deliberately: it follows the settled cross-platform
 * decision (tech-debt "`File.CreatedAt` from the source file's timestamp") and, for a PhotoKit
 * asset, the *creation* date is closer to the truth than the import-moment mtime a picker copy
 * carries. The proxy cannot see either.
 *
 * Folder enumeration stays unimplemented: iOS has no SAF-tree grant — bulk/folder ingest is
 * the P6 Synced-Folders reframe (PhotoKit + background `URLSession`), not a picker concern.
 */
class IosFilesRepositoryPlatformDelegate : FilesRepositoryPlatformDelegate {

    override fun getPlatformFileName(uriString: String): String =
        (IosFileUploadSource.pathOf(uriString) ?: uriString).substringAfterLast('/')

    override suspend fun listFolderEntries(uriString: String): FolderListing =
        throw NotImplementedError("iOS folder ingest is the P6 Synced-Folders reframe — no SAF tree to enumerate.")

    override suspend fun uploadPlatformFile(
        client: TenshuClient,
        parentPath: String,
        fileName: String,
        uriString: String,
    ): TResult<Data?> = client.fileService.defaultFileSystem.uploadSourceFile(
        parentPath = parentPath,
        fileName = fileName,
        uri = uriString,
        sourceModifiedAt = sourceModifiedAt(uriString),
    )

    override suspend fun replacePlatformFile(
        client: TenshuClient,
        parentPath: String,
        fileName: String,
        uriString: String,
    ): TResult<Data?> = client.fileService.defaultFileSystem.replaceSourceFile(
        parentPath = parentPath,
        fileName = fileName,
        uri = uriString,
       sourceModifiedAt = sourceModifiedAt(uriString),
    )

    /** The backup's own reading of a source's bytes: one implementation for every app that drains. */
    override suspend fun contentHashOf(uriString: String): String? =
        IosBackupUploadSource.contentHashOf(uriString)

    internal fun sourceModifiedAt(uriString: String): Long? = IosBackupUploadSource.sourceModifiedAt(uriString)
}
