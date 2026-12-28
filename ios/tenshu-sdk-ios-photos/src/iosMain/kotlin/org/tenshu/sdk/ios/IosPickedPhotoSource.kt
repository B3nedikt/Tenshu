package org.tenshu.sdk.ios

import app.tenshu.ingest.foldContentHash
import app.tenshu.photos.data.PickedPhotoSource
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.file.system.uploadSourceFile
import org.tenshu.file.client.fileService

/**
 * How Photos reads a photo the user picked (`photos-ios-standalone-library.md` §5): a file the
 * system picker handed over, staged in this app's temporary directory.
 *
 * ⚠ Uploaded by reference (`UploadSourceFile`), so the read happens inside the operation and a file
 * that cannot be read is a failed result, not an abort. The reader that op uses is
 * [IosFileUploadSource], the same one [contentHash] reads through, so the two cannot disagree about
 * what a staged file holds.
 */
internal object IosPickedPhotoSource : PickedPhotoSource {

    override suspend fun contentHash(uri: String): String? = try {
        val bytes = IosFileUploadSource.readBytes(uri)
        var offset = 0
        foldContentHash { into ->
            if (offset >= bytes.size) {
                -1
            } else {
                val n = minOf(into.size, bytes.size - offset)
                bytes.copyInto(into, destinationOffset = 0, startIndex = offset, endIndex = offset + n)
                offset += n
                n
            }
        }
    } catch (e: kotlin.coroutines.cancellation.CancellationException) {
        throw e
    } catch (_: Throwable) {
        // The staged copy is gone or was never a flat file.
        null
    }

    override suspend fun upload(
        client: TenshuClient,
        folder: String,
        fileName: String,
        uri: String,
        capturedAtMs: Long?,
    ): TResult<Data?> = client.fileService.defaultFileSystem.uploadSourceFile(
        parentPath = folder,
        fileName = fileName,
        uri = uri,
        sourceModifiedAt = capturedAtMs,
    )
}
