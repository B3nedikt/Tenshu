package org.tenshu.file.proxy

import org.tenshu.core.Data
import org.tenshu.core.TByteArray
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.ExternalPropertyWriter
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.content.contentEdgeOf
import org.tenshu.core.common.content.deriveContentId
import org.tenshu.core.common.proxy.SchemaRegistry
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.ContentHash
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.Data
import org.tenshu.core.file.File
import org.tenshu.core.file.GetStoredText
import org.tenshu.core.file.TEXT_CONTENT_NAMESPACE
import org.tenshu.core.file.THUMBNAIL_CONTENT_NAMESPACE
import org.tenshu.core.file.TextLayer
import org.tenshu.core.file.TextOcr
import org.tenshu.core.file.Thumbnail
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.SharedFileThumbnails
import org.tenshu.core.file.system.hasDotSegment
import org.tenshu.core.schema.propertyRef
import org.tenshu.sync.common.SyncBlockEmitterHolder

/**
 * Joiner-side counterpart to the host's `UploadFileImplementation`-driven
 * byte emit: when `SyncProcessor.attachPropertyAndSave` receives a
 * decrypted `DataBlockPayload(propertyId = File.Relation.Data.id, value
 * = TByteArray(bytes))`, this writer looks up the `File` composite by
 * its already-synced `StringDataId`, reads its `path` field, and writes
 * the bytes to the local [FileDatabase] under that path.
 *
 * Without this the joiner stores nothing — the OnDemand `Maybe.get()` /
 * `.flow()` paths would dispatch the resolver, fetch the bytes from the
 * relay, run them through `SyncProcessor`, and drop them on the floor
 * because there's no entity-properties slot for externally-stored bytes.
 * The visible symptom is `AndroidFileDatabaseImpl`'s "File not found"
 * warning when the UI tries to render a synced file.
 *
 * `database.getData(...)` returns the unwrapped `File` composite (not
 * `Entity<File>`) — the entity-wrapping shape is a render-time concern
 * for the SDK call sites, not a storage shape. `File.path` is a direct
 * field accessor on the composite, so we use that rather than
 * `Entity<File>.path`.
 *
 * Ordering note: the byte block always arrives AFTER its parent `File`
 * entity in production — `UploadFileImplementation` saves the entity,
 * then `awaitEmitIdle()`s so the (async, ADR 0015) entity block is
 * HLC-stamped *before* it emits the byte block; both `getChanges`
 * (HLC-ordered) and `fetchEntityBlocks` (push-ordered) then preserve that
 * order. Without that barrier the inline byte block would race ahead of
 * the async entity block (see ADR 0015 Consequences). If the entity
 * hasn't landed yet for some reason, [write] no-ops; the OnDemand resolve
 * cycle picks it up once the entity is present (the proactive push does
 * not retry — hence the barrier).
 */
class FileBytesPropertyWriter(
    private val fileDatabase: FileDatabase,
    /** Knows which uploads still have to read their bytes. `null` only where nothing is ever uploaded. */
    private val emitterHolder: SyncBlockEmitterHolder? = null,
) : ExternalPropertyWriter {

    override fun supports(propertyId: String): Boolean =
        propertyId == File.Data.id ||
            propertyId == SharedFile.DATA_PROPERTY_ID ||
            SharedFileThumbnails.classOf(propertyId) != null ||
            propertyId in THUMBNAIL_PROPERTY_IDS ||
            propertyId in TEXT_PROPERTY_IDS

    override fun write(
        sessionContext: SessionContext,
        targetEntityId: DataId,
        propertyId: String,
        value: Data
    ) {
        val bytes = value as? TByteArray ?: return
        val path = resolveExternalPath(sessionContext, targetEntityId, propertyId)
            ?: return
        // ⚠⚠ A dot-segment key holds no bytes of its own. Refused here and in the manifest applier, not
        // by a null path: a null reads as "no local bytes" to the revive path, which then retires the row.
        if (hasDotSegment(path)) return
        // ⚠⚠ Before the bytes change: a record left standing would vouch for content that is no longer there.
        verifiedCopyRecordPath(sessionContext, targetEntityId, propertyId)?.let(fileDatabase::deleteFile)
        fileDatabase.writeByteArray(filePath = path, bytes = bytes)
        // A class written here is present again, so the keeper's "deliberately gone" sentinel is stale
        // (`drive-xxlarge-thumbnail-rung.md` §4.7). ⚠ Belt-and-braces only: a thumbnail
        // arrives as a content-plane blob promoted by `FileContentManifestApplier.moveFile`, which
        // never reaches a writer, so the self-heal on the read path is the one that actually fires.
        thumbnailClassFor(propertyId)?.let { thumbnailClass ->
            resolveFileStringValue(sessionContext, targetEntityId, propertyId, File.ContentId.id)
                ?.let { contentId -> ThumbnailCacheSidecars.clearEvicted(fileDatabase, contentId, thumbnailClass) }
        }
    }

    /**
     * The `File`'s on-disk `FileDatabase` path. Used by the
     * two-plane read path (`docs/adr/0017-file-content-two-plane-channel.md`): the
     * manifest applier in `:sync-service-proxy` cannot see the
     * `:file-service` `File` type, so it resolves the destination path
     * through this `:core-common` port, reassembles the verified file
     * itself one bounded chunk at a time, and promotes it here. Returns
     * `null` if the parent `File` entity hasn't synced yet (the
     * documented "entity-before-bytes" ordering tolerance — the next
     * resolve retries once the entity has landed).
     */
    override fun resolveExternalPath(
        sessionContext: SessionContext,
        targetEntityId: DataId,
        propertyId: String
    ): String? {
        // Thumbnail bytes are content-plane blobs of their own, stored beside the
        // file's under a reserved prefix and keyed by the file's **contentId** rather
        // than its path — so a move stays pure metadata for the thumbnail exactly as
        // it is for the file's bytes (`file-content-addressing.md`).
        thumbnailClassFor(propertyId)?.let { thumbnailClass ->
            val contentId = resolveFileStringValue(sessionContext, targetEntityId, propertyId, File.ContentId.id)
                ?: return null
            return thumbnailPath(contentId, thumbnailClass)
        }
        textKindFor(propertyId)?.let { kind ->
            val contentId = resolveFileStringValue(sessionContext, targetEntityId, propertyId, File.ContentId.id)
                ?: return null
            return textPath(contentId, kind)
        }
        // A shared file's thumbnail (`drive-shared-placements.md` §11.4): beside the realm's byte paths, keyed like them by
        // (realmId, fileId), so ending the share removes it with the rest of `/.shared/<realmId>`.
        SharedFileThumbnails.classOf(propertyId)?.let { thumbnailClass ->
            val shared = sessionContext.database.getData(targetEntityId) as? SharedFile ?: return null
            return runCatching {
                SharedFileThumbnails.bytePath(shared.realmId.get(), shared.fileId.get(), thumbnailClass)
            }.getOrNull()
        }
        val data = sessionContext.database.getData(targetEntityId) ?: return null
        return when (data) {
            // Personal file: bytes live at the file's own path.
            is File -> runCatching { data.getField<TString>(File.Field.PATH).get() }.getOrNull()
            // Shared-realm file: the recipient has no personal path for
            // it, so reassemble under a deterministic realm byte-path keyed by its
            // stable (realmId, fileId) — decoupled from the human-facing name/tree
            // (which lives on the SharedFile's parentFileId/name). The reserved
            // `/.shared/…` prefix never collides with a personal "/…" path.
            is SharedFile -> runCatching {
                val realmId = data.getField<TString>(SharedFile.Field.REALM_ID).get()
                val fileId = data.getField<TString>(SharedFile.Field.FILE_ID).get()
                "/.shared/$realmId/$fileId"
            }.getOrNull()
            else -> null
        }
    }

    /**
     * ⚠⚠ A fetch can end after the user wrote a version of their own, and is allowed over an older copy that is still here
     * ([ReplacedCopies]). So it never goes over bytes that are still to be uploaded or were written by somebody else, and
     * never puts an older content under a row that has moved on: nothing would ever find that copy.
     */
    override suspend fun replacing(
        sessionContext: SessionContext,
        targetEntityId: DataId,
        propertyId: String,
        contentId: String,
        path: String,
        promote: suspend () -> Boolean,
    ): Boolean {
        if (propertyId != File.Data.id) return promote()
        return LocalFileWrites.ifIdle(fileDatabase, path) {
            val named = resolveContentId(sessionContext, targetEntityId, propertyId)
            when {
                named != null && named != contentId -> false
                resolveExternalPath(sessionContext, targetEntityId, propertyId) != path -> false
                fileDatabase.fileSize(path) != null && isNeeded(sessionContext, path, contentId) -> false
                else -> promote().also { if (it) LocalFileWrites.forget(fileDatabase, path) }
            }
        } ?: false
    }

    private suspend fun isNeeded(sessionContext: SessionContext, path: String, contentId: String): Boolean =
        LocalFileWrites.isUnfinished(fileDatabase, path, contentId) || sessionContext.isAnotherFilesCopy(fileDatabase, path) ||
            (emitterHolder != null && emitterHolder.fileContentEmitter?.hasQueuedContentAt(path) ?: true)

    /**
     * A shared file's content keeps a verified-copy record, so a member can open it with no relay
     * (`drive-streaming-preview.md` §3.6). ⚠ Its byte path is keyed by `fileId`, not by content, so an
     * owner's edit leaves the old bytes in place: only the record says which content they are.
     *
     * ⚠ A personal `File` has none. Its bytes are read through `File.Data`, which trusts the bytes at the
     * row's path ([ReplacedCopies] removes those a peer's edit made outdated), and a record beside a personal path would be stranded by a move or a received delete,
     * which [OrphanedBytesSweep] does not know about. Everything under `/.shared/<realmId>` goes with the
     * realm (`SharedRealmEnder`).
     */
    override fun verifiedCopyRecordPath(
        sessionContext: SessionContext,
        targetEntityId: DataId,
        propertyId: String
    ): String? {
        if (propertyId != SharedFile.DATA_PROPERTY_ID) return null
        if (sessionContext.database.getData(targetEntityId) !is SharedFile) return null
        val path = resolveExternalPath(sessionContext, targetEntityId, propertyId) ?: return null
        if (hasDotSegment(path)) return null
        return path + ExternalPropertyWriter.VERIFIED_COPY_RECORD_SUFFIX
    }

    /**
     * The file's stable random `contentId` — the content-plane address of its
     * manifest.
     *
     * - A personal [File]: `contentId` is a *value* property, read through the
     *   property resolver (as `UploadFileImplementation` does for `CreatedAt`).
     * - A [SharedFile]: `contentId` is a plain composite **field** carrying the
     *   *personal* contentId of the shared file (§3.4.1). When non-empty this routes
     *   the realm's content manifest through the content plane exactly like a
     *   personal file's; empty (a folder, or a shared file minted before the field
     *   existed) returns `null` → the legacy entity-id mailbox block.
     */
    override fun resolveContentId(
        sessionContext: SessionContext,
        targetEntityId: DataId,
        propertyId: String
    ): String? {
        if (!supports(propertyId)) return null
        // ⚠⚠ A thumbnail must NOT answer with the file's own contentId. The
        // manifest's relay address is `manifestContentRef(contentId)` — keyed on the
        // content id **alone** — and a File has exactly one, so Data, Thumbnail and
        // ThumbnailLarge would all PUT their manifests to the same ref and overwrite
        // each other. Deriving a per-property id is what keeps them apart, and it
        // needs no change to that shipped derivation. ⚠ A ref outside the relay's `REF_PATTERN`
        // (`^blob-[0-9a-f]{64}$`) is refused by every content route. It also domain-separates the
        // chunk AAD for free, since `fileChunkAad` binds whatever id is handed to the emit.
        val data = sessionContext.database.getData(targetEntityId)
        val sharedThumbnailClass = SharedFileThumbnails.classOf(propertyId)
        return when (data) {
            // ⚠ A shared file has none of a personal file's rungs. Its own thumbnails (§11.2) answer with the owner's
            // personal derived id, which the copy into the realm kept; its content slot with its content id.
            is SharedFile -> {
                val contentId = data.contentId.get().takeIf { it.isNotEmpty() }
                when {
                    thumbnailClassFor(propertyId) != null || textKindFor(propertyId) != null -> null
                    sharedThumbnailClass != null -> contentId?.let { derivedThumbnailContentId(it, sharedThumbnailClass) }
                    else -> contentId
                }
            }
            // ⚠⚠ Never a personal file's content id for a shared thumbnail property: its manifest would be the file's.
            is File -> if (sharedThumbnailClass != null) null else declaredContentId(sessionContext, targetEntityId, propertyId)
            else -> null
        }
    }

    /**
     * ⭐ A `File`'s content ids come from the schema's declaration (`content-plane-cr2-quorumless.md`
     * §10.11) — `File.ContentId` bound to `ContentReferencing.CONTENT_ID`, and a `ContentDerivation`
     * on each content-bearing property — through the same `ContentDeclarations` the backfill walk
     * and the push's block builder use (through [contentEdgeOf], its one-property path), so the id
     * this emits under and the edge a push names cannot disagree.
     *
     * ⚠ Reads the **stored** row, because this port takes a `DataId`. The block builder builds edges
     * from the payload instead (`content-plane-cr2-b2-audit.md` §2.1).
     *
     * ⚠ A property the declaration does not cover (`SharedFile.DATA_PROPERTY_ID` asked of a `File`
     * row) answers with the row's own `File.ContentId`.
     */
    private fun declaredContentId(
        sessionContext: SessionContext,
        targetEntityId: DataId,
        propertyId: String,
    ): String? {
        val registry = sessionContext.schemaProvider as? SchemaRegistry
        val row = sessionContext.database.getData(targetEntityId, asEntity = true) ?: return null
        // ⚠ The one-property path, not `ContentDeclarations.of`: this port is asked per row per
        // property on read paths (a thumbnail grid), and building the declarations walks every
        // registered relation. Same declaration, same answer.
        val edge = registry?.let { contentEdgeOf(it, row, propertyId) }
        if (edge != null) return edge.contentId
        // ⚠⚠ Loud: a File row the declaration cannot answer is a schema wiring defect, and the
        // fallback below derives the same ids so the emit stays correct while it is fixed.
        if (thumbnailClassFor(propertyId) != null) {
            println("FileBytesPropertyWriter -> no content declaration answered for $propertyId; using the legacy derivation")
            val fileContentId = resolveFileStringValue(sessionContext, targetEntityId, propertyId, File.ContentId.id)
                ?: return null
            return derivedThumbnailContentId(fileContentId, thumbnailClassFor(propertyId)!!)
        }
        // ⚠⚠ Never the row's own `ContentId` for a text slot: that is the address of the FILE's
        // manifest, and a text emit under it would replace the document with its own text.
        if (textKindFor(propertyId) != null) return null
        return resolveFileStringValue(sessionContext, targetEntityId, propertyId, File.ContentId.id)
    }

    /**
     * The personal file's whole-file `contentHash` (the manifest's integrity anchor).
     *
     * ⚠ `null` for a thumbnail property, deliberately: `File.ContentHash` is the hash of
     * the file's *own* bytes, and handing it back for a thumbnail emit would stamp the
     * manifest with an anchor the reassembled thumbnail can never match — the integrity
     * gate would then reject every thumbnail it fetched. Null makes the emit hash the
     * bytes it is actually streaming (`SyncObserver`'s `precomputedHash ?: wholeFileHasher`).
     */
    override fun resolveContentHash(
        sessionContext: SessionContext,
        targetEntityId: DataId,
        propertyId: String
    ): String? {
        if (thumbnailClassFor(propertyId) != null || textKindFor(propertyId) != null) return null
        if (SharedFileThumbnails.classOf(propertyId) != null) return null
        return resolveFileStringValue(sessionContext, targetEntityId, propertyId, File.ContentHash.id)
    }

    private fun resolveFileStringValue(
        sessionContext: SessionContext,
        targetEntityId: DataId,
        propertyId: String,
        valuePropertyId: String,
    ): String? {
        if (!supports(propertyId)) return null
        val data = sessionContext.database.getData(targetEntityId) as? File ?: return null
        return runCatching {
            (sessionContext.resolveProperty(data, propertyRef(valuePropertyId)) as? TString)?.get()
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    companion object {

        // ⚠ Derived from the one rung table (`ThumbnailClasses`), never spelled out here.
        private val THUMBNAIL_PROPERTY_IDS: Map<String, String> =
            ThumbnailClasses.ALL.associate { thumbnailClass -> thumbnailClass.property.id to thumbnailClass.id }

        /** The thumbnail class [propertyId] addresses, or null if it is not a thumbnail. */
        fun thumbnailClassFor(propertyId: String): String? = THUMBNAIL_PROPERTY_IDS[propertyId]

        /**
         * The inverse: the `File.Thumbnail*` property id that carries [thumbnailClass], or null for
         * a class this writer does not know. The backfill emits by class and needs the
         * property id the upload emits under, from the same table, so the two cannot drift.
         */
        fun propertyIdFor(thumbnailClass: String): String? =
            THUMBNAIL_PROPERTY_IDS.entries.firstOrNull { it.value == thumbnailClass }?.key

        /**
         * Every thumbnail class this writer declares content for.
         *
         * ⚠⚠ Exposed so the **live walk derives from the same table the emit declares from**
         * (`ProxyLiveContentIds`). `content-plane-refcount.md` §9.6's invariant is *declared ⇒
         * walkable*, and the only way to keep two lists in step is not to have two: adding a
         * thumbnail class here extends both sides at once.
         */
        val THUMBNAIL_CLASSES: Set<String> = THUMBNAIL_PROPERTY_IDS.values.toSet()

        /**
         * Local [FileDatabase] path for a thumbnail blob. Keyed by the file's `contentId`,
         * so it survives a move for the same reason the file's own bytes do. The reserved
         * `/.thumbnails/…` prefix cannot collide with a personal `"/…"` path, mirroring
         * `/.shared/…` and health's `/.health/streams/…`.
         */
        fun thumbnailPath(fileContentId: String, thumbnailClass: String): String =
            "/.thumbnails/$fileContentId/$thumbnailClass"

        /**
         * The per-property content id a thumbnail's manifest is addressed by — see
         * [resolveContentId] for why it must not be the file's own.
         *
         * ⚠ Derived (rather than a second stored field) so it needs no schema slot and
         * stays stable across a move: the file's `contentId` is already random and
         * move-invariant, and hashing it with a domain tag keeps both properties true
         * while making the two classes' addresses independent. ⚠ It is fed to
         * `manifestContentRef`, which hashes again — the double hash is intentional, not
         * redundant: this value has to *be* a content id, not a ref.
         */
        fun derivedThumbnailContentId(fileContentId: String, thumbnailClass: String): String =
            // ⚠⚠ The schema's derivation (`DerivedContent(THUMBNAIL_CONTENT_NAMESPACE, class)` on each
            // rung), not a second copy of it: one function, so the two can never drift.
            deriveContentId(THUMBNAIL_CONTENT_NAMESPACE, fileContentId, thumbnailClass)

        /**
         * The extracted-text slots by property id, to their kind (`drive-content-search.md` §24).
         * ⚠ The one table the emit, the live walk and the declarable walk all read, as
         * [THUMBNAIL_CLASSES] is for the rungs: a slot added here is declared and walkable at once.
         */
        private val TEXT_PROPERTY_IDS: Map<String, String> =
            mapOf(File.TextLayer.id to GetStoredText.KIND_LAYER, File.TextOcr.id to GetStoredText.KIND_OCR)

        /** The text kind [propertyId] addresses, or null if it is not a text slot. */
        fun textKindFor(propertyId: String): String? = TEXT_PROPERTY_IDS[propertyId]

        /** Every text kind, with the property id that carries it. */
        val TEXT_SLOTS: List<Pair<String, String>> = TEXT_PROPERTY_IDS.entries.map { it.key to it.value }

        /** Every text kind this writer declares content for. */
        val TEXT_KINDS: Set<String> = TEXT_PROPERTY_IDS.values.toSet()

        /**
         * Local [FileDatabase] path of a text blob: keyed by the file's `contentId`, under the reserved
         * `/.text/…` prefix, which no personal `"/…"` path can collide with
         * (`OrphanedBytesPolicy.isReservedNamespace`).
         */
        fun textPath(fileContentId: String, kind: String): String = "/.text/$fileContentId/$kind"

        /** A text slot's content id: the schema's derivation (`DerivedContent(TEXT_CONTENT_NAMESPACE, kind)`). */
        fun derivedTextContentId(fileContentId: String, kind: String): String =
            deriveContentId(TEXT_CONTENT_NAMESPACE, fileContentId, kind)
    }
}
