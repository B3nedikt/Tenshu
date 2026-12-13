package org.tenshu.file.proxy

import kotlinx.coroutines.CancellationException
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.onDemandResolution
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.ExtractedText
import org.tenshu.core.file.ExtractedTextCodec
import org.tenshu.core.file.File
import org.tenshu.core.file.TextOcr
import org.tenshu.core.file.GetStoredText
import org.tenshu.core.file.TextLayer
import org.tenshu.core.schema.propertyRef
import org.tenshu.sync.common.ContentResolvability
import org.tenshu.sync.common.SyncBlockEmitterHolder
import org.tenshu.zip.Deflate
import org.tenshu.zip.platformDeflate

/**
 * A file's extracted-text slots ([File.TextLayer], [File.TextOcr], `drive-content-search.md` §24):
 * reading what another device published, and publishing what this one read, per kind
 * ([GetStoredText.KIND_LAYER], [GetStoredText.KIND_OCR]). What the document pass reaches through
 * `SyncedTextStore`.
 *
 * ⚠⚠ Both halves first check that the file at the path still carries the content asked about: the
 * slot's address is derived from the row's **current** content, so a file overwritten since the walk
 * would otherwise be answered, or published, with the new content's text under the old one's name.
 */
class ExtractedTextSlot(
    private val fileDatabase: FileDatabase,
    private val syncBlockEmitterHolder: SyncBlockEmitterHolder?,
    /** What a published text is compressed with (CS3-D7); `null` publishes it uncompressed. */
    private val deflate: Deflate? = platformDeflate,
) {

    sealed interface Read {
        data class Present(val text: ExtractedText) : Read

        /** The relay answered that it holds no blob, or the blob is withdrawn or does not decode. */
        data object Missing : Read

        /** Unanswered, or the file moved on to other content. ⚠ Never publish over this. */
        data object NotNow : Read
    }

    suspend fun read(sessionContext: SessionContext, filePath: String, contentId: String, kind: String): Read {
        val propertyId = propertyOf(kind)
        val dataId = fileId(sessionContext, filePath)
        if (currentContentId(sessionContext, dataId) != contentId) return Read.NotNow
        val path = FileBytesPropertyWriter.textPath(contentId, kind)
        if (fileDatabase.fileSize(path) == null) {
            val resolver = sessionContext.context.onDemandResolution() ?: return Read.NotNow
            try {
                resolver.resolve(sessionContext = sessionContext, entityId = dataId, propertyId = propertyId, params = null)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Throwable) {
                // The relay is asked below, by something that can tell absent from unreachable.
            }
        }
        if (fileDatabase.fileSize(path) == null) {
            // ⚠⚠ A resolve that landed nothing is no absence (`EnsureThumbnailClassImplementation`
            // says why): only the relay's own ABSENT is.
            val emitter = syncBlockEmitterHolder?.fileContentEmitter ?: return Read.NotNow
            val answer = emitter.contentResolvability(dataId, FileBytesPropertyWriter.derivedTextContentId(contentId, kind))
            return if (answer == ContentResolvability.ABSENT) Read.Missing else Read.NotNow
        }
        val text = ExtractedTextCodec.decode(fileDatabase.readBytes(path)?.get())
        return if (text == null || text.withdrawn) Read.Missing else Read.Present(text)
    }

    /** Whether a [publish] can hand anything to the sync plane here. */
    fun canPublish(): Boolean = syncBlockEmitterHolder?.fileContentEmitter != null

    /**
     * Writes [text] into the slot and hands it to the sync plane, **forced** and bound to the slot's
     * derived id (`replaceFileContent`): the id stays when the bytes change, so an unforced emit would
     * skip a blob this runtime already published, a withdrawn one included.
     *
     * @return whether the blob was handed over: emitted now, or journalled for the drain (a closed
     *   Wi-Fi gate, a full quota). ⚠ `false` only when nothing was: no emitter, or the file moved on.
     */
    suspend fun publish(sessionContext: SessionContext, filePath: String, contentId: String, kind: String, text: ExtractedText): Boolean {
        val propertyId = propertyOf(kind)
        val dataId = fileId(sessionContext, filePath)
        if (currentContentId(sessionContext, dataId) != contentId) return false
        val emitter = syncBlockEmitterHolder?.fileContentEmitter ?: return false
        val path = FileBytesPropertyWriter.textPath(contentId, kind)
        fileDatabase.writeRawByteArray(path, ExtractedTextCodec.encode(text, deflate))
        // ⚠ A store may decline the write (the browser's sealed store has no key yet): no blob, no
        // mark, or the realm is told of text that was never handed over.
        if (fileDatabase.fileSize(path) == null) return false
        emitter.replaceFileContent(
            targetEntityId = dataId,
            propertyId = propertyId,
            filePath = path,
            contentId = FileBytesPropertyWriter.derivedTextContentId(contentId, kind),
        )
        return true
    }

    /**
     * Replaces the slot with [ExtractedText.WITHDRAWN] (CS3-D6): it cannot be deleted while its file
     * lives. The local text goes at once.
     *
     * ⚠⚠ The withdrawn blob is written **outside** the text tree, at [withdrawnPath]: an upload only
     * journalled reads its bytes when the drain runs, and [dropLocalCopies] deletes the text tree on
     * every check while an off holds. Inside it, the withdrawal would be deleted before it was sent.
     * It holds no text, so nothing need drop it.
     */
    suspend fun withdraw(sessionContext: SessionContext, filePath: String, contentId: String, kind: String): Boolean {
        val propertyId = propertyOf(kind)
        val dataId = fileId(sessionContext, filePath)
        if (currentContentId(sessionContext, dataId) != contentId) return false
        val emitter = syncBlockEmitterHolder?.fileContentEmitter ?: return false
        val path = withdrawnPath(contentId, kind)
        fileDatabase.writeRawByteArray(path, ExtractedTextCodec.encode(ExtractedText.WITHDRAWN))
        fileDatabase.deleteFile(FileBytesPropertyWriter.textPath(contentId, kind))
        emitter.replaceFileContent(
            targetEntityId = dataId,
            propertyId = propertyId,
            filePath = path,
            contentId = FileBytesPropertyWriter.derivedTextContentId(contentId, kind),
        )
        return true
    }

    /**
     * Deletes every text slot held on this device, fetched or published. ⚠ Local only: the relay's
     * copies are freed with their files, or withdrawn.
     */
    fun dropLocalCopies() {
        // ⚠ Named, not swallowed: a store that cannot delete a tree keeps text this device was asked to drop.
        if (!fileDatabase.deleteTree(TEXT_ROOT)) println("ExtractedTextSlot -> this store kept $TEXT_ROOT: it cannot delete a tree")
    }

    /**
     * Deletes this device's local copies of [kind] for [contentIds]: an off of `TEXT_IN_IMAGES` alone
     * keeps the text layer. ⚠ By content, since the store cannot list the text tree: a copy whose mark
     * was already forgotten is not found here.
     */
    fun dropLocalCopies(kind: String, contentIds: Collection<String>) {
        propertyOf(kind)
        contentIds.forEach { fileDatabase.deleteFile(FileBytesPropertyWriter.textPath(it, kind)) }
    }

    /** ⚠ Throws on a kind with no slot: a typo would otherwise read, publish or withdraw nothing, silently. */
    private fun propertyOf(kind: String): String =
        requireNotNull(FileBytesPropertyWriter.TEXT_SLOTS.firstOrNull { it.second == kind }?.first) { "no text slot of kind $kind" }

    private fun fileId(sessionContext: SessionContext, filePath: String): DataId =
        DataId.StringDataId.create(context = sessionContext.context, type = File.ID, keyValue = filePath)

    private fun currentContentId(sessionContext: SessionContext, dataId: DataId): String? {
        val row = sessionContext.database.getData(dataId) ?: return null
        return runCatching { sessionContext.resolveProperty(row, propertyRef(File.ContentId.id)) as? TString }
            .getOrNull()?.get()?.takeIf { it.isNotEmpty() }
    }

    companion object {
        /** The parent of every `FileBytesPropertyWriter.textPath`. */
        const val TEXT_ROOT = "/.text"

        /** Where a withdrawn blob waits for its upload: outside [TEXT_ROOT], see [withdraw]. */
        fun withdrawnPath(contentId: String, kind: String): String = "/.text-withdrawn/$contentId/$kind"
    }
}
