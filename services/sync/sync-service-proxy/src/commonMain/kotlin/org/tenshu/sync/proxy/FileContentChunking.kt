package org.tenshu.sync.proxy

// The whole-file hash-chain (IncrementalSha256), the 2 MiB chunk stride
// (FileContentChunkSizeBytes) and toHexLower now live in :core-common
// (org.tenshu.core.common.util.WholeFileHash) so the upload/emit/read planes
// share one construction — re-exported here as type aliases / consts so the
// existing internal call sites (SyncObserver, FileContentManifestApplier,
// FileChunkDecryptor, StreamingContentSession) keep compiling unchanged.
import org.tenshu.core.common.util.FileContentChunkSizeBytes as SharedFileContentChunkSizeBytes
import org.tenshu.core.common.util.sha256
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.content.ContentSegmentBytes
import org.tenshu.core.common.content.contentSegmentsOf
import org.tenshu.core.common.content.segmentContentId
import org.tenshu.sync.FileContentManifestPayload
import org.tenshu.sync.FileSegmentIndexPayload
import org.tenshu.sync.common.manifestRefOf
import org.tenshu.core.common.util.toHexLower as sharedToHexLower

/**
 * Shared chunk-plane helpers for the two-plane file-content design
 * (`docs/adr/0017-file-content-two-plane-channel.md`). The whole-file anchor + chunk
 * stride are the `:core-common` shared symbols (above); the AAD + the manifest
 * content-ref helper below are chunk-plane specifics that stay here, next to the
 * only two consumers (emit + read).
 */

internal typealias IncrementalSha256 = org.tenshu.core.common.util.IncrementalSha256

internal const val FileContentChunkSizeBytes: Int = SharedFileContentChunkSizeBytes

internal fun ByteArray.toHexLower(): String = sharedToHexLower()

/**
 * The per-chunk AEAD associated data. Binds `(fileId, chunkIndex,
 * chunkCount)` so a chunk ciphertext cannot be silently reordered,
 * truncated, replayed across files, or spliced — any tamper of the
 * bound context fails [org.tenshu.core.security.SyncCryptoManager.decryptWithAad]
 * (threat-model T-R-09 / `docs/adr/0017-file-content-two-plane-channel.md`). The reader
 * MUST reconstruct this identically; that is the whole point of
 * sharing it here rather than duplicating the format string.
 *
 * `fileId` is the file's stable random `contentId` (content-addressing Phase 1):
 * binding the AAD to it — not to the mutable path-hash — is what lets a moved
 * file's chunks stay valid without re-encryption.
 */
internal fun fileChunkAad(fileId: String, chunkIndex: Int, chunkCount: Int): ByteArray =
    "tenshu/file-chunk/v1|$fileId|$chunkIndex|$chunkCount".encodeToByteArray()

/**
 * AAD binding the CEK-wrap (content-addressing §3.4) to its content ([fileId] = the file's
 * `contentId` / DataId hash), domain-separated from chunk encryption ([fileChunkAad]) so a
 * wrapped CEK can't be lifted onto another file's manifest.
 */
internal fun cekWrapAad(fileId: String): ByteArray =
    "tenshu/cek-wrap/v1|$fileId".encodeToByteArray()

/**
 * The content-plane ref a file's **manifest** is stored/fetched under, in the same
 * [org.tenshu.sync.common.ContentBlobStore] as the chunks' `blob-<sha256(ciphertext)>`.
 *
 * Shaped `blob-<sha256(...)>` so it satisfies the relay's
 * `ContentRouting.REF_PATTERN` (`^blob-[0-9a-f]{64}$`, enforced on **both** PUT and GET). It is
 * derived from the file's `contentId` — **not** the manifest ciphertext — because the reader
 * knows the `contentId` from the `File` entity but not the manifest bytes it is trying to fetch;
 * a distinct `"manifest:"` domain tag keeps it from ever colliding with a chunk ref. The
 * `contentId` is a random id (not a content hash), so the ref is not a confirmation-of-file
 * oracle. The relay is content-blind and does not special-case manifests (GC is per-blob PUT/GET
 * recency — `ContentBlobStore`), so sharing the `blob-` key space is safe.
 *
 * ⚠ Was `manifest-<contentId>` (content-addressing Phase 1 §8.3) — but that shape fails the
 * relay's `REF_PATTERN`, so cross-device manifest PUT/GET 400'd and OnDemand byte delivery broke
 * on every real relay (unit tests use in-process mailboxes that don't enforce the ref shape; the
 * `:system-test-utils` file-bytes tests caught it). Pre-release Phase-0 reset ⇒ no stored
 * manifests to migrate.
 */
internal fun manifestContentRef(contentId: String): String = manifestRefOf(contentId)

/**
 * This manifest if it describes [contentId], else `null`. Every read that fetches a manifest by
 * content id goes through this before using it.
 *
 * ⚠⚠ A manifest blob is a plain AEAD under the realm identity key with no associated data, so a
 * relay can serve one content's manifest at another's ref and it still decrypts. The chunk AAD and
 * the whole-file hash bind the bytes to the manifest's **own** `fileId`, so they all verify for the
 * substituted file: this comparison is the only thing tying the answer to the question.
 *
 * ⚠ A refusal is an unavailable file. It must not be read as a missing manifest, which is what
 * starts [ContentRepair]: the relay chose this answer, and nothing may be re-uploaded or deleted
 * because of it. Threat model T-R-09 records what this does not stop (a realm-key holder can forge
 * a manifest naming the right id).
 */
internal fun FileContentManifestPayload.ifManifestOf(contentId: String): FileContentManifestPayload? {
    if (fileId.get() == contentId) return this
    println("WARN file-content: refused a manifest served for content $contentId that names other content")
    return null
}

/**
 * This index if it describes [contentId] as the segments content of its size is cut into
 * (`file-large-file-segments.md` §3), else `null`.
 *
 * ⚠⚠ Like [ifManifestOf], the only thing tying a served blob to the content asked for. And the cut
 * is not the index's to choose: the segment ids and the row's edges follow from the size alone, so
 * an index stating other lengths describes content no row keeps alive.
 */
internal fun FileSegmentIndexPayload.ifIndexOf(
    contentId: String,
    segmentBytes: Long = ContentSegmentBytes,
): FileSegmentIndexPayload? {
    val expected = contentSegmentsOf(contentId, totalSize.get(), segmentBytes)
    val stated = runCatching { segments.toList().map { it.size.get() } }.getOrNull()
    if (fileId.get() == contentId && expected.isNotEmpty() && stated == expected.map { it.size }) return this
    println("WARN file-content: refused a segment index served for content $contentId that does not describe it")
    return null
}

/**
 * [manifest] if it is segment [index] of the content this index describes, as the index states it:
 * that segment's id, its property, its length and its hash. Else `null`.
 */
internal fun FileSegmentIndexPayload.ifSegment(index: Int, manifest: FileContentManifestPayload): FileContentManifestPayload? {
    val entry = segments.toList().getOrNull(index) ?: return null
    val agrees = manifest.fileId.get() == segmentContentId(fileId.get(), index) &&
        manifest.propertyId.get() == propertyId.get() &&
        manifest.totalSize.get() == entry.size.get() &&
        manifest.wholeFileHash.get() == entry.hash.get()
    if (agrees) return manifest
    println("WARN file-content: refused segment $index of content ${fileId.get()}: its manifest disagrees with the index")
    return null
}

/**
 * Raised by a chunk transfer that failed, to abort the whole batch.
 *
 * Chunk transfers run concurrently (`mapChunksBounded`), and a `TResult.Failure` return can only
 * end the *one* transfer that saw it — the siblings would keep pushing bytes for a manifest that
 * is already doomed. Throwing instead cancels them through the enclosing `coroutineScope`, which
 * is how the concurrent path keeps the sequential loop's "first failure ends the upload"
 * behaviour.
 *
 * ⚠ Deliberately a plain [Exception] and not a [kotlinx.coroutines.CancellationException]: the
 * caller catches exactly this type and converts it back to the `false` its contract promises, and
 * a cancellation subtype would be swallowed as ordinary cooperative cancellation instead.
 *
 * ⚠⚠ **[reason] is the transport's own failure text, and omitting it was a real bug.** The message
 * this is constructed with names the *file and chunk*; only [reason] names **why**. Without it the
 * rejection markers ([STORAGE_REJECTION_MARKER], [ENTITLEMENT_REJECTION_MARKER]) were stripped at
 * the throw site, so a doomed write was indistinguishable from a transient one by the time it
 * reached the scheduler — and the log line printed 176,000 times on a real phone (2026-09-06) said
 * "chunk PUT failed" without ever once saying it was a `507`. Callers classify on this exception,
 * so the reason must travel *on* it, not merely be logged.
 */
internal class ChunkPutFailed(
    message: String,
    /** The failing transport's own error text — carries the rejection marker, when there is one. */
    val reason: String? = null,
) : Exception(if (reason == null) message else "$message — $reason")
