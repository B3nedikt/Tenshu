package org.tenshu.file.proxy.jvm

import org.tenshu.core.common.util.LargestArrayBytes
import org.tenshu.core.common.content.largestUploadBytes
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.TenshuException
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.read
import org.tenshu.core.file.FileCategory
import org.tenshu.core.file.fileCategoryForName
import org.tenshu.core.file.system.ReplaceSourceFile
import org.tenshu.core.file.system.UploadSourceFile
import org.tenshu.core.number.TInteger
import org.tenshu.file.impl.InMemoryUploadSource
import org.tenshu.file.impl.UploadFileImplementation
import org.tenshu.file.impl.UploadSource
import org.tenshu.file.proxy.MotionThumbnailRenderer
import org.tenshu.file.proxy.OfferedSourceFiles
import org.tenshu.file.proxy.ThumbnailLadderRenderer
import org.tenshu.storage.proxy.StorageCapacityHolder
import org.tenshu.sync.common.SyncBlockEmitterHolder
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

/**
 * The desktop's [UploadSourceFile] and, with [replaceExisting], `ReplaceSourceFile`
 * (`file-streaming-upload.md` D5): the source reference is a name in [offered], and the file
 * behind it is read by range, written and hashed in one pass, never held whole.
 *
 * ⚠ The two ops name their parameters apart: each id carries its op's.
 */
internal class JvmSourceFileUploadImplementation(
    private val fileDatabase: FileDatabase,
    private val offered: OfferedSourceFiles,
    private val replaceExisting: Boolean,
    private val syncBlockEmitterHolder: SyncBlockEmitterHolder? = null,
    private val deviceId: String? = null,
    private val storageCapacityHolder: StorageCapacityHolder? = null,
    private val motionThumbnailRenderer: MotionThumbnailRenderer? = null,
    private val thumbnailLadderRenderer: ThumbnailLadderRenderer? = null,
    /**
     * Whether a video's poster can be made here (Windows, a Mac): elsewhere a movie is not read whole for
     * one. ⚠ Asked for a video only: the first answer on Windows starts Media Foundation.
     */
    private val videoStills: () -> Boolean = { JvmVideoPosterExtractor.Default.isAvailable },
    /** Whether that poster is read from the stored file by its path (a Mac): a streamed movie is then not read whole. */
    private val videoStillsFromStoredFile: () -> Boolean = { JvmVideoPosterExtractor.Default.readsStoredFiles },
) : AsyncOperationImplementation {

    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val parentPath: TString = params.read(
            if (replaceExisting) ReplaceSourceFile.Params.PARENT_PATH else UploadSourceFile.Params.PARENT_PATH,
        )
        val fileName: TString = params.read(
            if (replaceExisting) ReplaceSourceFile.Params.FILE_NAME else UploadSourceFile.Params.FILE_NAME,
        )
        val name: TString = params.read(if (replaceExisting) ReplaceSourceFile.Params.URI else UploadSourceFile.Params.URI)
        val modifiedAtId =
            if (replaceExisting) ReplaceSourceFile.Params.SOURCE_MODIFIED_AT else UploadSourceFile.Params.SOURCE_MODIFIED_AT
        val sourceModifiedAt: Long? = (params?.get(modifiedAtId) as? TInteger)?.get()

        val opened = offered.open(name.get()) ?: error("No file is offered or staged under the name this upload gave")
        val isVideo = fileCategoryForName(fileName.get()) == FileCategory.Video
        val rendersStills = !isVideo || videoStills()
        val result = try {
            UploadFileImplementation(
                fileDatabase, syncBlockEmitterHolder, deviceId, storageCapacityHolder,
                motionThumbnailRenderer = motionThumbnailRenderer,
                thumbnailLadderRenderer = thumbnailLadderRenderer,
                videoStills = rendersStills,
                stillsFromStoredFile = isVideo && rendersStills && videoStillsFromStoredFile(),
            ).uploadFile(
                sessionContext = sessionContext,
                parentPath = parentPath.get(),
                fileName = fileName.get(),
                source = sourceOf(opened.channel, sessionContext.context.largestUploadBytes()),
                replaceExisting = replaceExisting,
                sourceModifiedAt = sourceModifiedAt,
            )
        } finally {
            opened.release()
        }
        if (result is TResult.Failure<*>) throw TenshuException(result.error)
        @Suppress("UNCHECKED_CAST")
        return (result as TResult.Success<*>).value as T
    }

    /**
     * ⚠ Streamed only where the upload can take a streamed source: a store with no incoming
     * area, or a proxy with no content emitter, takes a file's bytes alone and would refuse it.
     */
    private fun sourceOf(channel: SeekableByteChannel, largest: Long): UploadSource {
        val streams = fileDatabase.incomingFiles() != null &&
            (syncBlockEmitterHolder == null || syncBlockEmitterHolder.fileContentEmitter != null)
        val source = ChannelUploadSource(channel)
        // ⚠ Here, of the file as opened, and not only where a caller staged it: every connected
        // app can name a file, and one can grow after its size was looked at.
        check(source.size <= largest) { "the file is ${source.size} bytes; uploads are limited to $largest" }
        if (streams) return source
        // ⚠ One array, so its own limit: narrowed unchecked, a larger size reads a negative length.
        check(source.size <= LargestArrayBytes) { "the file is ${source.size} bytes; this store takes $LargestArrayBytes at most" }
        return InMemoryUploadSource(source.readRange(0L, source.size.toInt()))
    }
}

/**
 * A file open for reading as an [UploadSource].
 *
 * ⚠ [size] is read once. A file that shrinks under the upload fails its next read; one that
 * grows is uploaded as long as it was when the upload began.
 */
internal class ChannelUploadSource(private val channel: SeekableByteChannel) : UploadSource {
    override val size: Long = channel.size()

    @Synchronized
    override fun readRange(offset: Long, length: Int): ByteArray {
        require(offset >= 0 && length >= 0 && offset + length <= size) {
            "range $offset+$length is outside a source of $size bytes"
        }
        val out = ByteBuffer.allocate(length)
        channel.position(offset)
        while (out.hasRemaining()) {
            check(channel.read(out) >= 0) { "the source ended at byte ${offset + out.position()} of $size" }
        }
        return out.array()
    }
}
