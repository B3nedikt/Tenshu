package org.tenshu.core.common.proxy.file

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.TenshuException
import org.tenshu.core.number.TInteger
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.read
import org.tenshu.core.file.system.UploadSourceFile
import org.tenshu.core.common.content.largestUploadBytes
import org.tenshu.core.common.util.LargestArrayBytes
import org.tenshu.file.impl.InMemoryUploadSource
import org.tenshu.file.impl.RangedUploadSource
import org.tenshu.file.impl.UploadFileImplementation
import org.tenshu.file.impl.UploadSource
import org.tenshu.file.proxy.MotionThumbnailRenderer
import org.tenshu.files.util.ParcelFileDescriptorCache
import org.tenshu.storage.proxy.StorageCapacityHolder
import org.tenshu.sync.common.SyncBlockEmitterHolder
import java.io.FileInputStream

internal class AndroidFileUploadImplementation(
    private val fileDatabase: FileDatabase,
    private val fileDescriptorCache: ParcelFileDescriptorCache,
    private val syncBlockEmitterHolder: SyncBlockEmitterHolder? = null,
    private val deviceId: String? = null,
    private val storageCapacityHolder: StorageCapacityHolder? = null,
    /** M4: the `MOTION`-class mint, threaded to the shared upload core — see [UploadFileImplementation]. */
    private val motionThumbnailRenderer: MotionThumbnailRenderer? = null,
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
        // Optional — present only when the client (Drive) could read the source
        // file's date via its content:// grant (see AndroidFilesRepositoryPlatformDelegate).
        val clientSourceModifiedAt: Long? =
            (params?.get(UploadSourceFile.Params.SOURCE_MODIFIED_AT) as? TInteger)?.get()

        val result = uploadFile(
            sessionContext = sessionContext,
            parentPath = parentPath.get(),
            fileName = fileName.get(),
            contentUri = uri.get(),
            clientSourceModifiedAt = clientSourceModifiedAt,
        )
        if (result is TResult.Failure<*>) {
            throw TenshuException(result.error)
        }
        @Suppress("UNCHECKED_CAST")
        return (result as TResult.Success<*>).value as T
    }

    /**
     * Suspends: the shared core chunks the file's bytes and PUTs them on the content plane
     * (docs/adr/0017-file-content-two-plane-channel.md P1), which is network IO.
     *
     * [replaceExisting] is the overwrite `AndroidFileReplaceImplementation` asks for: the same read of
     * the same descriptor, stored in the place of the file that is there. ⚠ An overwrite with no date
     * from the client is stamped now, never with the descriptor's own ([dateFromDescriptor]).
     */
    internal suspend fun uploadFile(
        sessionContext: SessionContext,
        parentPath: String,
        fileName: String,
        contentUri: String,
        clientSourceModifiedAt: Long?,
        replaceExisting: Boolean = false,
        dateFromDescriptor: Boolean = true,
    ): TResult<Data?> {

        // Scoped to the client this session belongs to: the cache is one process-wide map
        // shared by every Binder client, and `contentUri` is a string the caller chose, so an
        // unscoped lookup could pick up a descriptor a *different* client had planted under
        // the same uri. The sender's identity is attested (uid → package), so this binds the
        // bytes we upload to the client that actually sent them.
        val clientId = sessionContext.clientId
            ?: error("${if (replaceExisting) "Replace" else "Upload"} has no client identity — refusing to read a descriptor for $contentUri")
        // ⚠ Taken, not looked up: the upload reads it for as long as it runs, and a descriptor sent again under
        // the same uri meanwhile must neither close this one nor be closed when this upload ends.
        val parcelFileDescriptor = fileDescriptorCache.takeFrom(clientId, contentUri)
            ?: error("File descriptor not found for $contentUri")

        // ⚠ Closed here, after the upload that reads it by range: a dup'd fd left open stays open in the proxy
        // for the life of the process.
        try {
            // Prefer the client-supplied date: Drive holds the content:// grant and can
            // read the authoritative capture time (e.g. MediaStore DATE_TAKEN), which
            // the Photo Picker's redacted descriptor does NOT expose to a proxy-side
            // `fstat`. Fall back to `fstat` (then `now`) only when the client couldn't
            // determine one — e.g. an older Drive build or an unqueryable provider.
            val sourceModifiedAt = clientSourceModifiedAt ?: if (dateFromDescriptor) sourceLastModified(parcelFileDescriptor) else null
            return UploadFileImplementation(
                fileDatabase,
                syncBlockEmitterHolder,
                deviceId,
                storageCapacityHolder,
                motionThumbnailRenderer = motionThumbnailRenderer,
                // `AndroidGetPreviewImplementation` reads a video's frame from the stored file by its path.
                stillsFromStoredFile = true,
            ).apply {
                // ⚠ What is read whole for stills must fit this process's heap, which on a phone is smaller
                // than the budget: over it the file is already in place, and the upload would fail there.
                derivedFromWholeFileMaxBytes = minOf(derivedFromWholeFileMaxBytes, Runtime.getRuntime().maxMemory() / 2)
            }.uploadFile(
                sessionContext = sessionContext,
                parentPath = parentPath,
                fileName = fileName,
                source = sourceOf(parcelFileDescriptor, sessionContext.context.largestUploadBytes()),
                replaceExisting = replaceExisting,
                sourceModifiedAt = sourceModifiedAt,
            )
        } finally {
            runCatching { parcelFileDescriptor.close() }
        }
    }

    /**
     * The descriptor as the upload reads it: by range, holding none of it, when it is a plain file and the
     * upload can take a streamed source (a store with an incoming area, a proxy with a content emitter).
     * ⚠ Anything else is read whole, as one array: a pipe or socket of a provider has no size and no offset.
     */
    private fun sourceOf(pfd: ParcelFileDescriptor, largest: Long): UploadSource {
        val size = regularFileSize(pfd)
        val streams = fileDatabase.incomingFiles() != null &&
            (syncBlockEmitterHolder == null || syncBlockEmitterHolder.fileContentEmitter != null)
        if (size == null || !streams) {
            check(size == null || size <= LargestArrayBytes) { "the file is $size bytes; this upload takes $LargestArrayBytes at most" }
            return InMemoryUploadSource(FileInputStream(pfd.fileDescriptor).use(FileInputStream::readBytes))
        }
        check(size <= largest) { "the file is $size bytes; uploads are limited to $largest" }
        val descriptor = pfd.fileDescriptor
        return RangedUploadSource(size) { offset, into, at, length -> Os.pread(descriptor, into, at, length, offset) }
    }

    /** The length of the file behind [pfd], or `null` when it is no plain file or cannot be asked. */
    private fun regularFileSize(pfd: ParcelFileDescriptor): Long? = try {
        val stat = Os.fstat(pfd.fileDescriptor)
        // ⚠ Zero is "does not say" as well: some providers state no size, and such a file is read to its end.
        stat.st_size.takeIf { OsConstants.S_ISREG(stat.st_mode) && it > 0L }
    } catch (_: Throwable) {
        null
    }

    /**
     * The source file's last-modified time (epoch millis) read straight from the
     * descriptor the client pushed across the Binder boundary. Fallback for when
     * the client didn't supply a date: `File.CreatedAt` still reflects the picked
     * file's own date rather than the import moment where the descriptor exposes a
     * real `st_mtime`. This runs proxy-side (Control has no permission on Drive's
     * `content://` URI, so the ContentResolver route is unavailable), but `fstat`
     * on the dup'd fd needs no grant.
     *
     * ⚠ Note this is *not* reliable for the Android Photo Picker: it serves bytes
     * through a redacted/on-access copy whose `st_mtime` is ~the access moment, so
     * the client-side ContentResolver value (preferred above) is what actually
     * fixes picker imports.
     *
     * Returns `null` — falling the caller back to `now` — for anything that isn't
     * a plain seekable file with a sane timestamp: a pipe/socket-backed provider
     * (cloud docs, generated content) reports a meaningless `st_mtime`, so it's
     * gated on `S_ISREG` and a positive value. Best-effort: any failure is
     * swallowed, an import never fails over a missing timestamp.
     */
    private fun sourceLastModified(pfd: ParcelFileDescriptor): Long? = try {
        val stat = Os.fstat(pfd.fileDescriptor)
        if (OsConstants.S_ISREG(stat.st_mode) && stat.st_mtime > 0L) {
            stat.st_mtime * 1000L
        } else {
            null
        }
    } catch (e: Throwable) {
        null
    }
}

