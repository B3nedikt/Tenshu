package org.tenshu.file.proxy

import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.entity.get
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.util.FileContentChunkSizeBytes
import org.tenshu.core.common.util.IncrementalSha256
import org.tenshu.core.common.util.toHexLower
import org.tenshu.core.file.ContentHash
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.Size
import org.tenshu.core.file.File
import org.tenshu.core.file.isTrashedPath

/** One document a library walk returned: where it is, and what content it carries. */
class DocumentFile(
    val path: String,
    /** `File.contentId`, or `null` for a file that has none — never uploaded, or older than content addressing. */
    val contentId: String?,
)

/**
 * What [walkDocumentLibrary] found, and whether it saw the whole tree — [ImageLibraryWalk]'s
 * contract, word for word: `complete` is `false` when any part of the tree could not be read, and
 * even `true` is not a snapshot, so nothing may delete on it without [liveContentIdsAt] as a
 * second proof per path.
 */
class DocumentLibraryWalk(val files: List<DocumentFile>, val complete: Boolean)

/**
 * Every live, untrashed file whose **name** [wanted] accepts, with its content id
 * (`drive-content-search.md` CS-1) — the document counterpart of [walkImageLibrary], over the same
 * tree walk ([walkLibraryFiles]).
 *
 * ⚠ [wanted] is asked about the file's name, not the walk: which names hold text is the
 * extractors' knowledge ([TextExtractors.forName]), and a walk that listed extensions itself would
 * be a second list to keep in step with them.
 *
 * ⚠⚠ Trashed files are skipped, for the image walk's reason with more at stake: a deleted
 * document that stayed indexed would be quoted in a search result.
 */
fun SessionContext.walkDocumentLibrary(wanted: (fileName: String) -> Boolean): DocumentLibraryWalk =
    walkDocumentLibrary { fileName, _ -> wanted(fileName) }

/**
 * [walkDocumentLibrary], asking [wanted] about the content too: a file no reader here takes is still
 * wanted when another device published its text (`drive-content-search.md` §24.9).
 */
fun SessionContext.walkDocumentLibrary(wanted: (fileName: String, contentId: String?) -> Boolean): DocumentLibraryWalk {
    val out = mutableListOf<DocumentFile>()
    val complete = walkLibraryFiles { entity, path ->
        val contentId = entity.contentIdOrNull()
        if (wanted(path.substringAfterLast('/'), contentId)) out += DocumentFile(path, contentId)
    }
    return DocumentLibraryWalk(out, complete)
}

/**
 * `path → contentId` for each of [paths] that still names a live, untrashed file carrying content
 * — the read filter of a content search, and the second proof of its reconcile.
 *
 * ⚠⚠ **[livePathsAmong] with the half a text result needs.** "The file still exists" is enough to
 * rank a photograph; it is not enough to quote a document, because the file at that path may have
 * been overwritten since it was indexed. The caller compares the content id it indexed with the
 * one returned here, and shows nothing when they differ.
 *
 * ⚠⚠ **A store that cannot answer throws [LivenessUnanswered]**, never an empty map, for
 * [livePathsAmong]'s reason: an empty answer from a store mid-wipe would hide every result, and a
 * reconcile would forget every document. Vouched for by the realm root, read after the paths.
 *
 * ⚠ A live file with no content id is absent from the answer: it has no content to quote.
 */
fun SessionContext.liveContentIdsAt(paths: Collection<String>): Map<String, String> {
    if (paths.isEmpty()) return emptyMap()
    val live = LinkedHashMap<String, String>()
    for (path in paths) {
        if (isTrashedPath(path)) continue
        val entity = database.getData(
            DataId.StringDataId.create(context = context, type = File.ID, keyValue = path),
            asEntity = true,
        ) as? Entity<*> ?: continue
        entity.contentIdOrNull()?.let { live[path] = it }
    }
    if (!database.contains(DataId.StringDataId.create(context = context, type = File.ID, keyValue = "/"))) {
        throw LivenessUnanswered("the realm root does not read, so no path's absence can be trusted")
    }
    return live
}

private fun Entity<*>.contentIdOrNull(): String? =
    runCatching { get(File.ContentId)?.get() }.getOrNull()?.takeIf { it.isNotEmpty() }

/**
 * Whether the bytes at [path] are still the content [contentId] names — asked AFTER text has been
 * extracted from them, before the text is filed under that content (`drive-content-search.md`
 * §10.11).
 *
 * ⚠⚠ **Two proofs, because one closes only half the window.** The row must still name
 * [contentId] — that catches an overwrite that has finished. And the bytes on disk must hash to
 * the row's `contentHash` — that catches the half the row cannot see: `UploadFile` writes the new
 * bytes before it saves the row, so mid-upload the row names the old content over new bytes. The
 * same comparison catches the reverse, a row that already names newer content over bytes this
 * device has not received yet.
 *
 * ⚠ A row with no `contentHash` (written before hashes were stamped) is confirmed on its id alone:
 * nothing on it can be compared, and refusing would leave every such document unindexed for good.
 *
 * ⚠ Hashes the whole file, streamed in the content plane's own chunks, so the result is the value
 * `UploadFile` stamped. One full read per document that is about to be indexed — never for one
 * already current, because the pass checks its stamp before any of this runs.
 *
 * @throws LivenessUnanswered when the store cannot say, as [liveContentIdsAt] does. A caller must
 *   read that as "not now", never as a verdict on the document.
 */
fun SessionContext.confirmsContent(files: FileDatabase, path: String, contentId: String): Boolean {
    if (isTrashedPath(path)) return false
    val entity = database.getData(
        DataId.StringDataId.create(context = context, type = File.ID, keyValue = path),
        asEntity = true,
    ) as? Entity<*>
    if (entity == null) {
        if (!database.contains(DataId.StringDataId.create(context = context, type = File.ID, keyValue = "/"))) {
            throw LivenessUnanswered("the realm root does not read, so no path's absence can be trusted")
        }
        return false
    }
    if (entity.contentIdOrNull() != contentId) return false
    // ⚠ Absent is "older than hash stamping" and confirms on the id; a hash that will not READ is
    // not absent, and must not quietly drop the check to the id alone.
    val stamped = try {
        entity.get(File.ContentHash)?.get()?.takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
        return false
    } ?: return true
    // ⚠ The cheap refusal first: a size that differs from the row's needs no hash. A document whose
    // bytes never catch up with its row is then a stat per pass, not a full read.
    val rowSize = try { entity.get(File.Size)?.get() } catch (_: Exception) { null }
    if (rowSize != null && files.fileSize(path) != rowSize) return false
    return files.wholeFileHashAt(path) == stamped
}

/**
 * The whole-file hash of the bytes stored at [path], streamed [FileContentChunkSizeBytes] at a
 * time — byte-identical to `wholeFileHashOf` over the same bytes, without holding the file. `null`
 * when the bytes are not all here.
 */
fun FileDatabase.wholeFileHashAt(path: String): String? {
    val size = fileSize(path) ?: return null
    val hasher = IncrementalSha256()
    if (size == 0L) {
        hasher.update(ByteArray(0))
    } else {
        var offset = 0L
        while (offset < size) {
            val length = minOf(FileContentChunkSizeBytes.toLong(), size - offset).toInt()
            val chunk = readBytesRange(path, offset, length) ?: return null
            if (chunk.size != length) return null
            hasher.update(chunk)
            offset += length
        }
    }
    return hasher.digest().toHexLower()
}

