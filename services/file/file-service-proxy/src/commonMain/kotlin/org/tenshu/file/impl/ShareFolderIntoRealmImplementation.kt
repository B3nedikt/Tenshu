package org.tenshu.file.impl

import org.tenshu.sync.common.EmitWaitResult
import org.tenshu.sync.common.awaitEmitIdleResult
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.GenericError
import org.tenshu.core.NotFoundError
import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.TenshuException
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.read
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.optionalFieldValue
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.Data
import org.tenshu.core.file.File
import org.tenshu.core.file.Folder
import org.tenshu.core.common.content.contentSegmentBytes
import org.tenshu.core.common.content.contentSegmentCount
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.SharedFileMetadata
import org.tenshu.core.file.shared.SharedFileThumbnails
import org.tenshu.file.proxy.FileBytesPropertyWriter
import org.tenshu.core.file.system.ShareFolderIntoRealm
import org.tenshu.core.schema.isSubtypeOf
import org.tenshu.core.schema.propertyRef
import org.tenshu.storage.proxy.StorageCapacityHolder
import org.tenshu.storage.proxy.ensureCapacity
import org.tenshu.sync.common.ContentResolvability
import org.tenshu.sync.common.SyncBlockEmitterHolder
import org.tenshu.sync.common.derivedSharedFileId

/**
 * Phase 3a/3b.2 of `docs/proposals/drive-shared-realm-file-model.md` (additive
 * model): shares the personal folder at `folderPath` into the already-bootstrapped
 * shared realm `realmId`.
 *
 * **3a — structure:** the shared folder itself becomes a single **wrapper root**
 * [SharedFile] at [SharedFile.ROOT_PARENT] (carrying the folder's `name`,
 * `isFolder = true`); then give each descendant its `fileId` ([fileIdFor]) and save a [SharedFile]
 * for it under the wrapper (direct children under the wrapper's `fileId`; deeper
 * descendants under their parent's `fileId`). The wrapper is what carries the folder's
 * human-readable name into the realm so a joiner — who only sees realm content, never the
 * owner's personal path or `Placement` — can read it (3d.2b). The personal path-keyed
 * `File` records are **untouched**; the `SharedFileRelationMaintainer` builds the realm's tree.
 *
 * **3b.2 — content fan-out (host side):** for each placed *file* (not folder), emit
 * its bytes into the **realm's** content store via the realm-aware
 * [org.tenshu.sync.common.FileContentSyncEmitter] — chunks are AEAD'd under the
 * realm's keys and the manifest binds to the `SharedFile`'s namespaced DataId
 * (routing keys off the `"$realmId::"` prefix). Reads the plaintext from the host's
 * own `FileDatabase` at the file's personal path — which the host does **not**
 * necessarily have (`File.Data` is `Syncable(OnDemand)`), so a pass-0 pre-flight
 * fetches every descendant's bytes first and refuses the share if any can't be
 * materialised. The recipient-side reassembly + on-demand read is Phase 3b.2b.
 *
 * ⚠⚠ Ordering (`shared-realm-lifecycle.md` R3): **content first, then the rows that name it.**
 * A reader fetches a manifest by the row's `contentId`, so content that lands early is simply
 * waiting, while a row whose copy failed is a file nobody can ever open. A failed copy therefore
 * fails the share with no row written.
 *
 * ⚠⚠ The relay is asked for **every** file before the first copy, so a share that was never going to
 * finish (one file still parked behind the Wi-Fi gate, say) writes nothing into the realm. ⚠ The realm
 * itself already holds its first shared-folder allowance: an owner device reserves it as it creates the
 * realm (`SharedRealmBootstrapper`, `shared-realm-lifecycle.md` §13.1).
 *
 * ⚠⚠ **Safe to run again** for the same folder and realm, after a run that finished or one that stopped partway. A
 * row's `fileId` is not random: it is the id of the row already at that place, or else derived from the place itself
 * ([fileIdFor]), so every run addresses the same rows and writes each one again as the folder holds it now. Nothing
 * records that a run happened, so a half-finished run cannot be mistaken for a finished one. ⚠ The op only writes
 * rows for what the folder holds: removing a row whose file is gone stays with the live folder (`ShareReconciler`).
 *
 * Pure `:file-service`: it takes an already-bootstrapped `realmId` (the caller
 * runs `SyncService.createSharedRealm()` first), so realm bootstrap stays in
 * `:sync-service` and this op needs no cross-service collaborator beyond the
 * nullable emit holder (null in test harnesses without sync ⇒ structure only).
 */
internal class ShareFolderIntoRealmImplementation(
    private val syncBlockEmitterHolder: SyncBlockEmitterHolder? = null,
    private val storageCapacityHolder: StorageCapacityHolder? = null,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?
    ): T {
        val folderPath: TString = params.read(ShareFolderIntoRealm.Params.FOLDER_PATH)
        val realmId: TString = params.read(ShareFolderIntoRealm.Params.REALM_ID)

        // Tier-2 storage gate (storage-capacity-gating.md §2). Folder sizes need a
        // tree walk, so v1 enforces the account requirement up-front (the
        // meaningful gate while usage is mock/zero), before minting any SharedFile.
        // Byte-precise folder enforcement lands with relay-reported usage (a size
        // pre-pass here). No-op when storage isn't wired/known.
        storageCapacityHolder.ensureCapacity(sessionContext, requiredBytes = 0L)

        val folderDataId = DataId.StringDataId.create(
            context = sessionContext.context,
            type = File.ID,
            keyValue = folderPath.get(),
        )

        // Pass 0 — refuse before minting if any file isn't shareable. Content-addressing
        // §3.4.1 3-2b: a file is shared cross-realm by re-wrapping its per-content key and
        // COPYING its already-encrypted chunk blobs from the relay into the target realm —
        // NOT by reading this device's plaintext. So the precondition is no longer "the
        // bytes are on THIS device" (they come from the relay-backed content store, which
        // holds them for any file any device uploaded) but "the file is content-addressed"
        // (has a `File.contentId`). Post-Phase-0-reset every uploaded file has one; the only
        // way this fails is a file whose upload hasn't finished stamping it — a genuine
        // "not ready yet" the caller should retry. Runs before any SharedFile is minted so
        // a folder that can't be fully shared fails cleanly instead of half-sharing.
        requireContentAddressed(sessionContext, folderDataId)

        // The shared folder is represented in the realm by a single **wrapper root**
        // SharedFile at ROOT_PARENT, carrying the folder's name (`isFolder = true`);
        // its contents nest under that node's `fileId`. This is what lets a joiner —
        // who only ever sees realm content, never the owner's personal path or
        // `Placement` — read the folder's human-readable name straight from the realm
        // (`listSharedFolder(realmId, ROOT_PARENT)` surfaces the named folder). The
        // realm-name lives in the file domain (a SharedFile), not on the generic
        // `SharedRealmMembership`. See drive-shared-realm-file-model.md §6 (3d.2b).
        //
        // Pass 1 — plan every SharedFile (the wrapper + the tree), saving none yet.
        val folderName = folderPath.get().substringAfterLast("/").ifEmpty { folderPath.get() }
        val existing = ExistingRows(sessionContext, realmId.get())
        val rootFileId = fileIdFor(
            existing, realmId.get(), SharedFile.ROOT_PARENT, folderName, isFolder = true, contentId = "",
        )
        val rows = mutableListOf(
            PlannedRow(
                SharedFile.create(
                    context = sessionContext.context,
                    realmId = realmId.get(),
                    fileId = rootFileId,
                    parentFileId = SharedFile.ROOT_PARENT,
                    name = folderName,
                    isFolder = true,
                ),
                SharedFileMetadata.NONE,
            ),
        )

        // A non-folder / missing path simply places nothing under the wrapper (the SDK
        // caller validates folder-ness; typed not-found errors are a follow-up).
        // Each leaf file contributes its personal `contentId` for the content re-share.
        val contentShares = mutableListOf<ContentShare>()
        placeChildren(
            sessionContext = sessionContext,
            parentFolderDataId = folderDataId,
            realmId = realmId.get(),
            parentFileId = rootFileId,
            existing = existing,
            rows = rows,
            contentShares = contentShares,
        )

        // Pass 2 — content re-share into the realm (§3.4.1 3-2b). No plaintext, no
        // re-encrypt: each file's per-content key is re-wrapped to the realm's volume key
        // and its already-encrypted chunk blobs are copied by ref from the relay-backed
        // personal store into the realm's content store.
        val fileContentEmitter = syncBlockEmitterHolder?.fileContentEmitter
        // contentId → the thumbnail classes copied for it, which its rows list (`drive-shared-placements.md` §11.3).
        val thumbnails = mutableMapOf<String, Set<String>>()
        // contentId → its size as its index states it, for content stored as segments (`file-large-file-segments.md`).
        val segmentedSizes = mutableMapOf<String, Long>()
        fileContentEmitter?.let { emitter ->
            contentShares.forEach { share ->
                if (emitter.contentResolvability(share.fileId, share.contentId) != ContentResolvability.RESOLVABLE) {
                    // Nothing was shared: a file's content is not on the relay yet. ⚠ Typed so the app can say "wait for the
                    // upload to finish" (`ShareFolderIntoRealm.Refusal.isContentNotUploaded`, SL-8's D1).
                    throw TenshuException(
                        org.tenshu.core.InvalidParameter.create(
                            context = sessionContext.context,
                            name = ShareFolderIntoRealm.Params.FOLDER_PATH,
                            reason = org.tenshu.core.InvalidParameter.Reasons.NOT_READY,
                        ),
                    )
                }
            }
            val copies = contentShares.map { share ->
                emitter.copyContentOrSegmentsToRealm(
                    contentId = share.contentId,
                    targetRealmOwnerId = realmId.get(),
                    targetPropertyId = SharedFile.DATA_PROPERTY_ID,
                )?.also { copy -> copy.segmentedSize?.let { segmentedSizes[share.contentId] = it } } ?: throw TenshuException(
                    GenericError.create(
                        context = sessionContext.context,
                        message = "Cannot share this folder: a file's content could not be copied " +
                            "into the shared folder. Nothing was shared. Try again.",
                    ),
                )
            }
            // Each photo's, video's and PDF's thumbnails (`drive-shared-placements.md` §11.2), under their own properties.
            // ⚠ Best effort: a class the owner does not hold yet (an upload's still on its way, an XLARGE not made) is
            // left for the reconciler, and never fails the share. Described with the files, so a listed one has an edge.
            // Filtered before the de-duplication: two files sharing content keep its thumbnails if either is a photo.
            val thumbnailCopies = contentShares.filter { SharedFileThumbnails.carriedBy(it.name) }
                .distinctBy { it.contentId }
                .flatMap { share ->
                    SharedFileThumbnails.CLASSES.mapNotNull { thumbnailClass ->
                        emitter.copyContentToRealm(
                            contentId = FileBytesPropertyWriter.derivedThumbnailContentId(share.contentId, thumbnailClass),
                            targetRealmOwnerId = realmId.get(),
                            targetPropertyId = SharedFileThumbnails.propertyId(thumbnailClass),
                        )?.also { thumbnails[share.contentId] = thumbnails[share.contentId].orEmpty() + thumbnailClass }
                    }
                }
            // ⚠ R3 includes the description (`shared-realm-lifecycle.md` §4.2): in a realm whose rows push content
            // edges, a row naming undescribed content would stall the realm's byte drain.
            if (!emitter.admitRealmRows(realmId.get(), copies + thumbnailCopies)) {
                throw TenshuException(
                    GenericError.create(
                        context = sessionContext.context,
                        message = "Cannot share this folder: the shared folder's storage did not confirm a file. " +
                            "Nothing was shared. Try again.",
                    ),
                )
            }
        }

        // Pass 3 — every content is in the realm, so the rows may name it. Parents before children.
        // ⚠ Every row is saved, one that already reads the same included: an earlier run may have saved it
        // without it ever being sealed (below), and only a save sends it.
        rows.forEach { planned ->
            sessionContext.saveData(
                Entity.create<SharedFile>(context = sessionContext.context, composite = planned.row) {
                    // ⚠⚠ A row naming segmented content carries the index's size, whatever the personal row said: its
                    // segment edges follow from it, and the relay frees a segment no row names. And a row naming one
                    // object carries no size over the cut, which would name segments that do not exist.
                    val size = segmentedSizes[planned.row.contentId.get()]
                    val personal = planned.metadata.size
                    val cut = sessionContext.context.contentSegmentBytes()
                    when {
                        size != null -> planned.metadata.copy(size = size)
                        personal != null && contentSegmentCount(personal, cut) > 0 -> planned.metadata.copy(size = null)
                        else -> planned.metadata
                    }.applyTo(this)
                    planned.row.contentId.get().takeIf { it.isNotEmpty() }?.let { contentId ->
                        SharedFileThumbnails.applyTo(this, thumbnails[contentId].orEmpty())
                    }
                },
            )
        }
        if (fileContentEmitter != null && contentShares.isNotEmpty()) {
            // ⚠⚠ The rows are saved, and this call succeeds whatever the wait says. Failing here would
            // report a share that is stored (and, on a wait that only looked gone, sent) as not made.
            // ⚠ A consumer that is gone sealed none of the rows: they are on this device and in no
            // outbound queue. Running the share again saves every row again, under the same ids, and
            // that sends them. ⚠⚠ Without that, `ShareReconciler` re-sends only part of them. Its next
            // pass adopts each row (none has a publication) and saves again only a file's row, and only
            // in a realm whose rows push content edges (an adopted row counts as unedged). A folder's
            // row, the wrapper's included, already matches and is not saved again: it goes at its next change.
            if (syncBlockEmitterHolder.awaitEmitIdleResult(sessionContext) == EmitWaitResult.ConsumerGone) {
                println("ShareFolderIntoRealm -> this session's emit consumer is gone; the share's rows are saved and were not sealed")
            }
        }

        return null as T
    }

    /**
     * Refuse the share (before minting any `SharedFile`) if any leaf file isn't
     * content-addressed — i.e. has no `File.contentId`. That id is what 3-2b re-wraps
     * the CEK + copies the encrypted blobs against; without it the file's content
     * cannot be re-shared. Throws a typed [NotFoundError] naming the offenders so a
     * folder that would only be *partly* shareable is refused outright rather than
     * minting records members can never open. Post-Phase-0-reset every uploaded file
     * carries a contentId, so this only fires mid-upload (a retryable "not ready").
     * The bytes themselves need NOT be on this device — the re-share reads them from
     * the relay-backed content store (§3.4.1 3-2b).
     */
    private fun requireContentAddressed(
        sessionContext: SessionContext,
        folderDataId: DataId,
    ) {
        val paths = mutableListOf<String>()
        collectFilePaths(sessionContext, folderDataId, paths)

        val unaddressed = paths.filter { path ->
            val entity = sessionContext.database.getData(
                DataId.StringDataId.create(
                    context = sessionContext.context,
                    type = File.ID,
                    keyValue = path,
                ),
                asEntity = true,
            )
            entity == null || contentIdOf(sessionContext, entity).isEmpty()
        }

        if (unaddressed.isNotEmpty()) {
            throw TenshuException(
                NotFoundError.create(
                    context = sessionContext.context,
                    message = "Cannot share this folder: ${unaddressed.size} file(s) have " +
                        "no shareable content yet (e.g. '${unaddressed.first()}'). Wait for " +
                        "upload to finish, then share the folder."
                )
            )
        }
    }

    /**
     * Depth-first collect of every **leaf file** path under [dataId] (folders
     * excluded). Mirrors `OfflineKeeperImplementation.collectFilePaths`.
     */
    private fun collectFilePaths(
        sessionContext: SessionContext,
        dataId: DataId,
        out: MutableList<String>,
    ) {
        val data = sessionContext.database.getData(dataId, asEntity = true) ?: return
        if (data !is Entity<*>) return
        val isFolder = sessionContext.schemaProvider.getSchema(data.type.get())
            ?.isSubtypeOf(Folder.ID) == true
        if (isFolder) {
            val filesField = data.getFieldValue<Data>(Folder.Fields.FILES)
            val children = sessionContext.resolveList(filesField) ?: emptySequence()
            children.forEach { child ->
                sessionContext.getDataId(child)?.let { collectFilePaths(sessionContext, it, out) }
            }
        } else {
            runCatching { data.optionalFieldValue<TString>(File.Field.PATH)?.get() }
                .getOrNull()
                ?.let { out += it }
        }
    }

    /**
     * Plan a [SharedFile] for each child of [parentFolderDataId] into [rows], recursing into
     * subfolders. Each file's `contentId` is appended to [contentShares] for the content pass.
     */
    private fun placeChildren(
        sessionContext: SessionContext,
        parentFolderDataId: DataId,
        realmId: String,
        parentFileId: String,
        existing: ExistingRows,
        rows: MutableList<PlannedRow>,
        contentShares: MutableList<ContentShare>,
    ) {
        val folder = sessionContext.database.getData(parentFolderDataId, asEntity = true)
        if (!isFolder(sessionContext, folder)) return

        @Suppress("UNCHECKED_CAST")
        val folderEntity = folder as Entity<Folder>
        val filesField = folderEntity.getFieldValue<Data>(Folder.Fields.FILES)
        val children = sessionContext.resolveList(filesField) ?: emptySequence()

        children.forEach { child ->
            val childId = sessionContext.getDataId(child) ?: return@forEach
            // Re-fetch the full entity so a subfolder's own FILES array resolves on recursion.
            val childEntity = sessionContext.database.getData(childId, asEntity = true) ?: return@forEach
            val childPath = pathOf(childEntity) ?: return@forEach
            val name = childPath.substringAfterLast("/").ifEmpty { childPath }
            val childIsFolder = isFolder(sessionContext, childEntity)

            // Content-addressing Phase 3-2a (§3.4.1): carry the *personal* file's
            // stable `contentId` onto the SharedFile so its realm content manifest is
            // addressed on the content plane by that id (like a personal file), not by
            // the legacy entity-id mailbox block. Empty for a folder. This is also the
            // handle 3-2b re-wraps the CEK + copies the encrypted chunk blobs against.
            val contentId = if (childIsFolder) "" else contentIdOf(sessionContext, childEntity)

            val fileId = fileIdFor(existing, realmId, parentFileId, name, childIsFolder, contentId)
            rows += PlannedRow(
                SharedFile.create(
                    context = sessionContext.context,
                    realmId = realmId,
                    fileId = fileId,
                    parentFileId = parentFileId,
                    name = name,
                    isFolder = childIsFolder,
                    contentId = contentId,
                ),
                // Size and date for a member's file manager (`drive-shared-placements.md` §4.3); a folder has none.
                if (childIsFolder) SharedFileMetadata.NONE
                else (childEntity as? Entity<*>)?.let(SharedFileMetadata::ofPersonal) ?: SharedFileMetadata.NONE,
            )

            if (childIsFolder) {
                placeChildren(sessionContext, childId, realmId, fileId, existing, rows, contentShares)
            } else {
                // A file: schedule its content for cross-realm re-share by contentId. The
                // guard (requireContentAddressed) already refused an empty contentId, so
                // this is non-empty; the belt-and-braces filter keeps a stray legacy row
                // from emitting a no-op share rather than crashing.
                if (contentId.isNotEmpty()) contentShares += ContentShare(childId, contentId, name)
            }
        }
    }

    /**
     * The `fileId` of the row for [name] in folder [parentFileId] of [realmId], the same on every run:
     *
     * 1. The live row already at that place (same folder, name and kind), whatever its id. This keeps the row of a
     *    file whose content changed since it was shared, and a row whose id is not a derived one.
     * 2. Else the id derived from the place and the content ([derivedSharedFileId], the rule `ShareReconciler` adds
     *    rows by), so a run that stopped partway, a second run, and another owner device's run all write one row.
     *    A deleted row found at that id under the same name is written again rather than left beside a new one.
     * 3. ⚠ A derived id held by a row that now sits somewhere else (it was moved or renamed, and an identical file
     *    was added in its place) is not written over: the next id in the derived sequence is taken.
     */
    private fun fileIdFor(
        existing: ExistingRows,
        realmId: String,
        parentFileId: String,
        name: String,
        isFolder: Boolean,
        contentId: String,
    ): String = existing.liveAt(parentFileId, name, isFolder)
        ?: derivedSharedFileId(realmId, parentFileId, name, if (isFolder) null else contentId) { candidate ->
            existing.heldByAnotherRow(candidate, parentFileId, name, isFolder)
        }

    /** The realm's rows as this device holds them when the run starts. */
    private class ExistingRows(private val sessionContext: SessionContext, private val realmId: String) {

        private class Row(val fileId: String, val parent: String, val name: String, val isFolder: Boolean)

        private val liveByParent = mutableMapOf<String, List<Row>>()

        /** The lowest id among the live rows named [name], of kind [isFolder], whose current folder is [parentFileId]. */
        fun liveAt(parentFileId: String, name: String, isFolder: Boolean): String? =
            liveByParent.getOrPut(parentFileId) { liveChildren(parentFileId) }
                .filter { it.name == name && it.isFolder == isFolder }
                .minOfOrNull { it.fileId }

        /**
         * Whether [fileId] names a row that is not the one for [name] in [parentFileId]. A deleted row
         * ([SharedFile.REMOVED_PARENT]) of that name and kind is that one.
         */
        fun heldByAnotherRow(fileId: String, parentFileId: String, name: String, isFolder: Boolean): Boolean {
            val row = row(fileId) ?: return false
            val samePlace = row.parent == parentFileId || row.parent == SharedFile.REMOVED_PARENT
            return !(samePlace && row.name == name && row.isFolder == isFolder)
        }

        /**
         * ⚠ The children array is where to look and the row is what decides: the array keeps a row that was moved
         * away or deleted, and holds the copy saved at the time.
         */
        private fun liveChildren(parentFileId: String): List<Row> {
            val array = ArrayDatabaseReference(
                arrayId = DataId.EntityPropertyDataId.create(
                    context = sessionContext.context,
                    type = TList.ID,
                    parentEntity = idOf(parentFileId),
                    propertyId = SharedFile.CHILDREN_RELATION_ID,
                ),
                isEntity = false,
                elementSchemaId = SharedFile.ID,
            )
            return (sessionContext.getArrayData(array)?.toList() ?: emptyList())
                .mapNotNull { text(it, SharedFile.Field.FILE_ID) }
                .distinct()
                .mapNotNull(::row)
                .filter { it.parent == parentFileId }
        }

        private fun row(fileId: String): Row? {
            val data = sessionContext.database.getData(idOf(fileId), asEntity = true) ?: return null
            return Row(
                fileId = fileId,
                parent = text(data, SharedFile.Field.PARENT_FILE_ID) ?: return null,
                name = text(data, SharedFile.Field.NAME) ?: return null,
                isFolder = when (data) {
                    is Entity<*> -> data.getFieldValue<TBoolean>(SharedFile.Field.IS_FOLDER).get()
                    is Composite -> data.getField<TBoolean>(SharedFile.Field.IS_FOLDER).get()
                    else -> return null
                },
            )
        }

        private fun idOf(fileId: String): DataId.StringDataId = DataId.StringDataId.create(
            context = sessionContext.context,
            type = SharedFile.ID,
            keyValue = SharedFile.compositeKey(realmId, fileId),
        )

        private fun text(row: Data, fieldId: String): String? = when (row) {
            is Entity<*> -> row.getFieldValue<TString>(fieldId).get()
            is Composite -> row.getField<TString>(fieldId).get()
            else -> null
        }
    }

    /** A file to copy into the realm: its personal row, which routes the relay check, and its content. */
    private data class ContentShare(val fileId: DataId, val contentId: String, val name: String)

    private fun isFolder(sessionContext: SessionContext, data: Data?): Boolean {
        if (data !is Entity<*>) return false
        return sessionContext.schemaProvider.getSchema(data.type.get())
            ?.isSubtypeOf(Folder.ID) == true
    }

    private fun pathOf(data: Data): String? = when (data) {
        is Entity<*> -> runCatching { data.optionalFieldValue<TString>(File.Field.PATH)?.get() }.getOrNull()
        is Composite -> runCatching { data.getField<TString>(File.Field.PATH).get() }.getOrNull()
        else -> null
    }

    /**
     * Resolve a personal file entity's `File.ContentId` value property (Phase 1 stamps
     * it at upload). Returns `""` if unresolvable (a legacy/test file with no stamped
     * contentId) — the SharedFile then falls back to the legacy mailbox manifest,
     * byte-identical to pre-3-2a Mode-B.
     */
    /** A row this run will save, with the slots it carries. */
    private class PlannedRow(val row: SharedFile, val metadata: SharedFileMetadata)

    private fun contentIdOf(sessionContext: SessionContext, entity: Data): String =
        runCatching {
            (sessionContext.resolveProperty(entity, propertyRef(File.ContentId.id)) as? TString)?.get()
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: ""
}
