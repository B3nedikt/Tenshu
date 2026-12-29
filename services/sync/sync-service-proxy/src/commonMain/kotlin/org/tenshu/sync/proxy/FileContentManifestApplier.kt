package org.tenshu.sync.proxy

import kotlinx.coroutines.currentCoroutineContext
import org.tenshu.core.common.proxy.ExternalPropertyWriter
import org.tenshu.core.common.proxy.RefusedFilePathException
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.proxy.externalPropertyWriter
import org.tenshu.core.file.system.hasDotSegment
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.sync.FileContentManifestPayload
import org.tenshu.sync.common.ContentBlobStore
import org.tenshu.sync.common.SyncManager
import org.tenshu.sync.common.SyncMetadata

/**
 * Joiner-side counterpart to [SyncObserver.emitFileContent] — the
 * **read path** of the two-plane file-content design
 * (`docs/adr/0017-file-content-two-plane-channel.md`, Phase P2). It is
 * the exact mirror of the P1 emit:
 *
 *  1. The small [FileContentManifestPayload] already arrived on the
 *     ordered metadata drain (P1) — it lists, *inside the ciphertext*,
 *     this file's `(fileId, propertyId, chunkCount, totalSize,
 *     wholeFileHash, ordered chunk refs + per-chunk cipher hashes)`.
 *  2. [apply] fetches **only this file's** chunks by opaque ref from
 *     the content plane via [ContentBlobStore.getChunk], **one at a
 *     time** (selective fetch: opening file A never pulls file B's
 *     blobs; a multi-TB realm syncs only manifests and pulls bytes
 *     lazily per opened file).
 *  3. Each ciphertext is integrity-checked **before** it is trusted:
 *     its `sha256` must equal the manifest's `cipherHash` (catches a
 *     relay serving a wrong/old blob under a ref before spending an
 *     AEAD decrypt), then [SyncCryptoManager.decryptWithAad] re-binds
 *     the SAME AAD the emitter used —
 *     `tenshu/file-chunk/v1|fileId|chunkIndex|chunkCount` under the
 *     shared *volume* key (see [fileChunkAad]) — so a reordered /
 *     cross-file-spliced / truncated chunk fails authenticated
 *     decryption.
 *  4. The whole-file hash-chain anchor is folded with the SAME shared
 *     [IncrementalSha256] the emitter used and must match after every
 *     chunk is consumed.
 *
 * **Bounded memory (`O(CHUNK)`), integrity-gated, no partial write.**
 * Decrypted plaintext is streamed one chunk at a time into a *temp*
 * path via [FileDatabase.writeBytesRange] (never the whole file in
 * heap). The file only surfaces — the temp is atomically promoted onto
 * the real path via [FileDatabase.moveFile] — when **all** of:
 *  - every `chunkCount` chunk was fetched and present,
 *  - every chunk's `cipherHash` + AEAD + AAD verified,
 *  - the total bytes written equal `totalSize`,
 *  - the folded whole-file hash equals `wholeFileHash`,
 *
 * hold. On *any* failure (missing chunk, tampered ciphertext, AAD
 * mismatch, wrong whole-file hash) the temp is deleted and the real
 * path is left untouched: a partial/tampered set never surfaces as a
 * valid file. A transient absence (relay hasn't got the blob yet, or
 * the parent `File` entity hasn't synced yet — the "entity-before-
 * bytes" ordering note from [org.tenshu.file.proxy.FileBytesPropertyWriter])
 * is a clean no-op; the next OnDemand resolve retries (chunks are
 * immutable + content-addressed ⇒ idempotent). A *tamper* fails the
 * same way structurally — it just won't ever succeed on retry, which
 * is the correct outcome.
 *
 * Selective-fetch note: [apply] is only ever invoked from the
 * **suspend** OnDemand resolve path ([SyncProcessor.processSyncBlockAsync]
 * ← `OnDemandResolutionImpl.resolve` ← `Maybe.get()`/`.flow()` on the
 * `File.Relation.Data` OnDemand property). The eager, non-suspend
 * scheduler drain ([SyncProcessor.processSyncBlock]) deliberately does
 * NOT apply manifests — it would defeat the whole point of the split by
 * draining every chunk of every file. The manifest itself still rides
 * the eager drain (small + bounded); only the *bytes* are lazy.
 */
class FileContentManifestApplier(
    private val syncManager: SyncManager,
    private val cryptoManager: SyncCryptoManager,
    private val fileDatabase: FileDatabase,
    private val contentBlobStore: ContentBlobStore,
    /**
     * Fixed realm keys to decrypt under, for a **shared-realm** applier
     * (`drive-shared-realm-file-model.md` §6 Phase 3b.2). A shared file's chunks
     * are AEAD'd under the *realm's* `sharedVolumeKey` and stored in the realm's
     * own [ContentBlobStore], so the per-realm `SyncProcessor` wires an applier
     * with that realm's keys + store — mirroring `SyncProcessor.realmKeys`. `null`
     * (the default) = the personal applier, which uses
     * `syncManager.getDerivedKeys()` exactly as before (byte-identical, no
     * behaviour change for the single-realm path).
     */
    private val realmKeys: SyncCryptoManager.DerivedKeys? = null,
    /**
     * GR-7 retained keyring (`shared-realm-membership-grant.md` §13.4): the retired
     * realm keys to fall back to when a chunk fails to decrypt under the current
     * [realmKeys] volume key — a file written before a member-removal rotation stays
     * encrypted under the old `Kr` (ADR-0017, no bulk re-encryption). Empty for the
     * personal applier (never rotates) and a freshly-registered shared realm; the
     * per-realm processor factory supplies `RealmContext.historicalDerivedKeys`.
     */
    private val realmHistoricalKeys: List<SyncCryptoManager.DerivedKeys> = emptyList(),
    /**
     * Whether access to this applier's shared realm has ended since it was built
     * (`shared-realm-lifecycle.md` §5.3). ⚠⚠ Asked after the write, so a download already running
     * cannot put bytes back behind the cleanup.
     */
    private val hasEnded: () -> Boolean = { false },
) {

    /**
     * Materialise the file described by [manifest]. [targetEntityHash]
     * is `block.targetEntityIdHash` (used to resolve the local `File`
     * entity → its on-disk path, exactly as `FileBytesPropertyWriter`
     * does); [tombstoneRegistry] is the same hash→DataId reverse index
     * `SyncProcessor.attachPropertyAndSave` uses.
     *
     * Returns `true` iff the file fully verified and was promoted onto
     * its real path (subsequent OnDemand resolves then read real bytes
     * and short-circuit on the bumped [SyncMetadata]); `false` for a
     * clean no-op / failed gate (no partial write performed).
     */
    suspend fun apply(
        sessionContext: SessionContext,
        manifest: FileContentManifestPayload,
        targetEntityHash: String,
        tombstoneRegistry: TombstoneRegistry
    ): Boolean = applyContent(
        sessionContext = sessionContext,
        content = ContentToApply(
            contentId = manifest.fileId.get(),
            propertyId = manifest.propertyId.get(),
            totalSize = manifest.totalSize.get(),
            wholeFileHash = manifest.wholeFileHash.get(),
            partCount = 1,
            manifestOf = { manifest },
        ),
        targetEntityHash = targetEntityHash,
        tombstoneRegistry = tombstoneRegistry,
    )

    /**
     * What [applyContent] materialises: one content object ([partCount] 1, its manifest) or segmented
     * content (`file-large-file-segments.md`), whose parts are its segments' manifests in order.
     *
     * ⚠⚠ [manifestOf] answers only a manifest that **agrees with the index**: the segment's id, its
     * stated size and its stated hash. [applyContent] then holds each part to its own manifest and
     * the whole to [totalSize] and [wholeFileHash]; it cannot know what the index said of a part.
     */
    internal class ContentToApply(
        val contentId: String,
        val propertyId: String,
        val totalSize: Long,
        val wholeFileHash: String,
        val partCount: Int,
        /** Part [index]'s manifest, or `null` when it cannot be had now: nothing is written. */
        val manifestOf: suspend (index: Int) -> FileContentManifestPayload?,
    )

    /**
     * [apply] for content of any number of parts: every part into **one** partial file at a running
     * offset, under one whole-file hasher, promoted once and only when every part and the whole
     * verify. A part that is missing or wrong leaves the real path as it was.
     */
    internal suspend fun applyContent(
        sessionContext: SessionContext,
        content: ContentToApply,
        targetEntityHash: String,
        tombstoneRegistry: TombstoneRegistry
    ): Boolean {
        // Shared-realm applier decrypts under its fixed realm keys; the personal
        // applier (realmKeys == null) uses the device's current derived keys.
        val keys = realmKeys ?: syncManager.getDerivedKeys() ?: return false

        // Resolve the entity → its external FileDatabase path through
        // the `:core-common` ExternalPropertyWriter port. This applier
        // lives in `:sync-service-proxy`, which deliberately cannot see
        // the `:file-service` `File` type (commonMain layering — same
        // reason `SyncProcessor.attachPropertyAndSave` routes via this
        // port). If the parent entity hasn't synced yet the path is
        // null — documented "entity-before-bytes" ordering tolerance:
        // clean no-op, the next resolve retries once it lands.
        val dataId = tombstoneRegistry.resolveDataId(targetEntityHash) ?: return false
        val propertyId = content.propertyId
        val writer = sessionContext.context.externalPropertyWriter() ?: return false
        if (!writer.supports(propertyId)) return false
        val path = writer.resolveExternalPath(
            sessionContext = sessionContext,
            targetEntityId = dataId,
            propertyId = propertyId
        ) ?: return false
        // ⚠⚠ A dot-segment key holds no bytes of its own, so nothing is written for it.
        if (hasDotSegment(path)) return false

        val totalSize = content.totalSize
        val expectedWholeFileHash = content.wholeFileHash
        // The resolve that asked for this property watches it; a manifest of another property applied by the same
        // entity-keyed fetch (its thumbnails) reports nothing.
        val progress = currentCoroutineContext()[ContentFetchProgressElement]
            ?.takeIf { it.propertyId == propertyId }?.sink
        progress?.total(totalSize)

        // The per-chunk fetch + cipherHash-gate + AEAD-decrypt is shared with the
        // streaming read path (D2b S1, drive-streaming-preview.md §3.5); this path
        // layers the whole-file hash/size gate on top.
        val first = content.manifestOf(0) ?: return false
        if (!buildDecryptor(first, keys).isWellFormed) return false

        // Reassemble into a temp sibling path so a failed/tampered set
        // never even momentarily exists at the real path.
        val tempPath = path + ExternalPropertyWriter.PARTIAL_SUFFIX
        fileDatabase.deleteFile(tempPath)

        val wholeFileHasher = IncrementalSha256()
        val chunkDigests = ArrayList<String>()
        var offset = 0L
        var ok = true

        try {
            parts@ for (part in 0 until content.partCount) {
                val manifest = (if (part == 0) first else content.manifestOf(part)) ?: run {
                    ok = false
                    break@parts
                }
                val decryptor = buildDecryptor(manifest, keys)
                if (!decryptor.isWellFormed) {
                    ok = false
                    break@parts
                }
                // A part of several is held to its own manifest too; the one part of one content
                // object is the whole, which the gate below checks.
                val partHasher = if (content.partCount > 1) IncrementalSha256() else null
                val partStart = offset
                for (index in 0 until manifest.chunkCount.get().toInt()) {
                    // A null is a clean gate fail (missing blob, cipherHash mismatch, or no
                    // candidate key authenticates it) — drop the partial set and retry later.
                    val plain = decryptor.decryptChunk(index)
                    if (plain == null) {
                        ok = false
                        break@parts
                    }

                    wholeFileHasher.update(plain)
                    partHasher?.update(plain)
                    chunkDigests += chunkDigest(plain)
                    // ⚠⚠ Checked right before the write, with no suspension between: the browser's store writes in the
                    // background, so a write issued after the cleanup's flush could land after it was recorded done.
                    if (hasEnded()) {
                        fileDatabase.deleteFile(tempPath)
                        return false
                    }
                    fileDatabase.writeBytesRange(tempPath, offset, plain)
                    offset += plain.size
                    progress?.written(offset)
                    if (hasEnded()) {
                        fileDatabase.deleteFile(tempPath)
                        return false
                    }
                }
                if (partHasher != null &&
                    (offset - partStart != manifest.totalSize.get() ||
                        partHasher.digest().toHexLower() != manifest.wholeFileHash.get())
                ) {
                    ok = false
                    break@parts
                }
            }

            if (!ok ||
                offset != totalSize ||
                wholeFileHasher.digest().toHexLower() != expectedWholeFileHash
            ) {
                // Integrity gate failed: drop the partial reassembly, leave
                // the real path untouched. The file does not surface; a
                // later resolve retries (idempotent — chunks immutable).
                fileDatabase.deleteFile(tempPath)
                return false
            }

            // Gate passed → atomically promote onto the real path. Only now
            // does the file become readable; OnDemand re-resolve reads real
            // bytes from FileDatabase.
            //
            // ⚠⚠ Through [VerifiedCopies.promote], which asks [hasEnded] around the move as this did, and drops
            // the path's verified-copy record before the bytes change. The record is rewritten only when these
            // bytes are the content the row names now (§3.6), so a stream never serves them as another content.
            val recordPath = writer.verifiedCopyRecordPath(sessionContext, dataId, propertyId)
            val record = recordPath?.let {
                val rowContentId = writer.resolveContentId(sessionContext, dataId, propertyId)
                if (rowContentId != null && rowContentId == content.contentId) {
                    VerifiedCopyRecord(rowContentId, totalSize, expectedWholeFileHash, chunkDigests)
                } else {
                    null
                }
            }
            // ⚠⚠ The fetch took a while: by now the user may have written a version of their own to the path.
            val promoted = writer.replacing(sessionContext, dataId, propertyId, content.contentId, path) {
                VerifiedCopies.promote(fileDatabase, tempPath, path, recordPath, record, hasEnded)
            }
            if (!promoted) {
                fileDatabase.deleteFile(tempPath)
                return false
            }
        } catch (_: RefusedFilePathException) {
            // The row names a path the store will not use. Nothing surfaces, the decrypted
            // partial is not left behind, and the page this may be part of keeps moving.
            fileDatabase.deleteFile(tempPath)
            println("FileContentManifestApplier: dropping content — the store refused its path")
            return false
        } catch (e: Throwable) {
            // ⚠ A full disk or a cancelled fetch: nothing else removes the partial until this path is fetched again.
            runCatching { fileDatabase.deleteFile(tempPath) }
            throw e
        }

        // Bump the per-property sync metadata so subsequent resolves
        // can short-circuit on HLC — keyed "entityHash/propertyId",
        // mirroring SyncProcessor.attachPropertyAndSave.
        sessionContext.saveData(
            SyncMetadata.create(
                context = sessionContext.context,
                hlc = syncManager.hlcManager.tick(),
                targetDataIdHash = "$targetEntityHash/$propertyId",
                isConflicted = false
            ),
            origin = WriteOrigin.SYNC_INGEST
        )
        return true
    }

    /**
     * Open a [StreamingContentSession] for [manifest] (D2b S2,
     * `drive-streaming-preview.md` §3.5) — the pull read path's counterpart to [apply]'s
     * reassemble. Reuses this applier's exact key wiring (the realm/personal volume key + GR-7
     * historical keys) and content store via the same [FileChunkDecryptor], but reads ranges
     * lazily ([StreamingContentSession.readRange]) instead of reassembling the whole file to
     * disk. The whole-file gate applies to a reader that takes the chunks in order (see the
     * session). Returns `null` if no realm keys are available (locked / pre-realm), which the
     * caller surfaces as "not openable yet", or if the manifest's chunk list contradicts its count.
     */
    internal fun openStreamingSession(
        manifest: FileContentManifestPayload,
        /** Where to keep a verified copy if the stream is read whole, in order (§3.6). `null` keeps none. */
        keepAt: VerifiedCopyTarget? = null,
    ): StreamingContentSession? {
        val keys = realmKeys ?: syncManager.getDerivedKeys() ?: return null
        val decryptor = buildDecryptor(manifest, keys)
        if (!decryptor.isWellFormed || !manifest.sizeReachesLastChunk()) return null
        val totalSize = manifest.totalSize.get()
        val wholeFileHash = manifest.wholeFileHash.get()
        // ⚠ Only a manifest of the content the row names: a copy is recorded as that content.
        val copy = keepAt?.takeIf { it.contentId == manifest.fileId.get() }?.let {
            InOrderCopy(fileDatabase, it, totalSize, wholeFileHash, hasEnded)
        }
        return StreamingContentSession(
            decryptor = decryptor,
            totalSize = totalSize,
            expectedWholeFileHash = wholeFileHash,
            hasEnded = hasEnded,
            copy = copy,
        )
    }

    /**
     * A stream over content stored as [segmentCount] segments of [segmentBytes], [totalSize] bytes
     * in all; [manifestOf] gives a segment's manifest, already held to the index. `null` with no
     * realm keys.
     */
    internal fun openSegmentedSession(
        totalSize: Long,
        segmentCount: Int,
        segmentBytes: Long,
        manifestOf: suspend (index: Int) -> FileContentManifestPayload?,
    ): SegmentedContentSession? {
        realmKeys ?: syncManager.getDerivedKeys() ?: return null
        return SegmentedContentSession(totalSize, segmentBytes, segmentCount, hasEnded) { index ->
            manifestOf(index)?.let { openStreamingSession(it) }
        }
    }

    /**
     * A stream over this device's verified copy of [target] (`drive-streaming-preview.md` §3.6), or `null` when
     * there is none for the content the row names now. Needs no relay, so a member can open a file offline.
     */
    internal fun openVerifiedCopy(target: VerifiedCopyTarget): LocalContentSession? {
        if (hasEnded()) return null
        val record = VerifiedCopies.recordFor(fileDatabase, target) ?: return null
        return LocalContentSession(
            fileDatabase = fileDatabase,
            path = target.path,
            record = record,
            hasEnded = hasEnded,
            onCorrupt = { VerifiedCopies.discard(fileDatabase, target.recordPath) },
        )
    }

    /**
     * Whether a reader stopping at `totalSize` still reads the last chunk. Only then does the
     * in-order whole-file check run, so a manifest declaring less than its chunks hold opens no
     * stream. An empty file is one empty chunk.
     */
    private fun FileContentManifestPayload.sizeReachesLastChunk(): Boolean {
        val count = chunkCount.get()
        val size = totalSize.get()
        if (size == 0L) return count <= 1L
        return count >= 1L &&
            size > (count - 1) * FileContentChunkSizeBytes &&
            size <= count * FileContentChunkSizeBytes
    }

    /**
     * Fetch the raw (still identity-key-encrypted) **manifest** bytes for [contentId]
     * from the content plane — at `manifestContentRef(contentId)` (a `blob-<sha256(...)>` ref),
     * the sibling blob of this file's chunks (content-addressing Phase 1 §8.3). Returns `null`
     * on a missing blob /
     * transport error — the reader treats it as "not synced yet" and a later resolve
     * retries (immutable + content-addressed ⇒ idempotent), exactly like a missing
     * chunk. The caller ([SyncProcessor.resolveContentManifest]) owns the identity-key
     * decrypt + parse; this only performs the opaque GET, keeping the store content-blind.
     */
    internal suspend fun fetchManifestCiphertext(contentId: String): ByteArray? = fetchCiphertext(manifestContentRef(contentId))

    /** The raw blob at [ref] in this applier's content store, or `null` if absent or the fetch failed. */
    internal suspend fun fetchCiphertext(ref: String): ByteArray? =
        (contentBlobStore.getChunk(ref) as? org.tenshu.core.TResult.Success)?.value?.get()

    /**
     * Build the shared [FileChunkDecryptor] for [manifest] under [keys] (+ any GR-7 retired
     * keys). Trial-decrypt candidates: the current volume key first, then each retired key. A
     * whole file is written under a single Kr, so chunk 0 settles on a working key and the rest
     * reuse it (memoised inside the decryptor); the empty-keyring case is a single candidate =
     * byte-identical to the pre-GR-7 path. Shared by [apply] (reassemble) and
     * [openStreamingSession] (stream).
     */
    private fun buildDecryptor(
        manifest: FileContentManifestPayload,
        keys: SyncCryptoManager.DerivedKeys
    ): FileChunkDecryptor {
        val candidateVolumeKeys = if (realmHistoricalKeys.isEmpty()) {
            listOf(keys.sharedVolumeKey)
        } else {
            listOf(keys.sharedVolumeKey) + realmHistoricalKeys.map { it.sharedVolumeKey }
        }
        // Content-addressing §3.4: chunks are encrypted under a per-content key (CEK) carried on
        // the manifest, wrapped under the realm volume key. Unwrap it here — trying the current
        // volume key then each retired one (GR-7 moves from per-chunk trial to this one-shot
        // unwrap) — and hand the chunk decryptor the single CEK.
        // ⚠ No CEK (absent, or no key this device holds opens it) ⇒ the content is undecryptable
        // here: the decryptor gets no key and every chunk read is a clean null ("not available"),
        // never a throw. Chunks are never decrypted under the volume key directly.
        val wrappedCek = manifest.wrappedCek.get()
        val cek = if (wrappedCek.isEmpty()) {
            null
        } else {
            unwrapCek(wrappedCek, manifest.fileId.get(), candidateVolumeKeys)
        }
        return FileChunkDecryptor(
            cryptoManager = cryptoManager,
            contentBlobStore = contentBlobStore,
            manifest = manifest,
            candidateChunkKeys = listOfNotNull(cek)
        )
    }

    /** Unwrap the CEK from [wrappedCek], trying each candidate volume key (GR-7). */
    private fun unwrapCek(
        wrappedCek: ByteArray,
        fileId: String,
        candidateVolumeKeys: List<ByteArray>,
    ): ByteArray? {
        val aad = cekWrapAad(fileId)
        for (volumeKey in candidateVolumeKeys) {
            try {
                return cryptoManager.decryptWithAad(wrappedCek, volumeKey, aad)
            } catch (_: Exception) {
                // wrong key ⇒ AEAD tag fails; try the next retired key.
            }
        }
        return null
    }
}
