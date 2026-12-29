package org.tenshu.sdk.ios

import kotlin.coroutines.cancellation.CancellationException
import app.tenshu.ingest.backup.BackupUploadSource
import app.tenshu.ingest.foldContentHash
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.file.system.uploadSourceFile
import org.tenshu.file.client.fileService
import platform.Foundation.NSDate
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileModificationDate
import platform.Foundation.timeIntervalSince1970

/**
 * How an iPhone turns one backup item into an upload: the same for every app that drains
 * (`photos-ios-standalone-library.md` §6.3).
 *
 * ⚠⚠ An app that uses this must bind [IosPhotoUploadSource] as its graph's
 * `IosUploadSourceReader`: the op reads the source proxy-side, and the base reader refuses a
 * `phasset://` reference.
 */
object IosBackupUploadSource : BackupUploadSource {

    /**
     * ⚠ Reads the source client-side, and has to: "do we already have these bytes?" is asked
     * before committing to an upload it may avoid. A PhotoKit asset through [PhotoExports], which
     * the op's reader takes its file from; a file through [IosPhotoUploadSource], the reader
     * itself. So the two cannot disagree about what a source reference means.
     *
     * ⚠ `null` means "could not read", never "no match": a caller treating an unreadable
     * candidate as a duplicate would drop it silently.
     */
    override suspend fun contentHashOf(uriString: String): String? = try {
        if (IosPhotoLibrary.localIdentifierOf(uriString) != null) {
            // ⚠ Exported to a file, hashed on the way, and kept for the upload that may follow:
            // the original is fetched once per item and is never in memory.
            return PhotoExports.shared.hashOf(uriString)
        }
        val bytes = IosPhotoUploadSource.readBytes(uriString)
        var offset = 0
        foldContentHash { buffer ->
            if (offset >= bytes.size) {
                -1
            } else {
                val n = minOf(buffer.size, bytes.size - offset)
                bytes.copyInto(buffer, destinationOffset = 0, startIndex = offset, endIndex = offset + n)
                offset += n
                n
            }
        }
    } catch (e: CancellationException) {
        // ⚠ A stopped backup is not an unreadable source: an export can run for minutes.
        throw e
    } catch (_: Throwable) {
        // A lapsed PhotoKit identifier, a document package, or a file the user removed mid-drain.
        null
    }

    override suspend fun upload(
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

    /**
     * The source's own timestamp (epoch millis) for the `File.CreatedAt` seed. For a PhotoKit
     * asset this is the photo's **creation date**; for a file, the filesystem mtime. Null falls
     * back to `now` proxy-side.
     */
    @OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
    fun sourceModifiedAt(uriString: String): Long? {
        if (IosPhotoLibrary.localIdentifierOf(uriString) != null) {
            val asset = IosPhotoLibrary.assetFor(uriString) ?: return null
            return asset.creationDate?.let { (it.timeIntervalSince1970 * 1000.0).toLong() }?.takeIf { it > 0 }
        }
        val path = IosFileUploadSource.pathOf(uriString) ?: return null
        val attributes = NSFileManager.defaultManager.attributesOfItemAtPath(path, error = null) ?: return null
        val date = attributes[NSFileModificationDate] as? NSDate ?: return null
        return (date.timeIntervalSince1970 * 1000.0).toLong().takeIf { it > 0 }
    }
}
