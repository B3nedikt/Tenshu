package org.tenshu.sync.proxy

import org.tenshu.core.Data
import org.tenshu.core.TBoolean
import org.tenshu.core.TResult
import org.tenshu.core.messageOrNull
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.parser.BinaryParser
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.core.dataFactory
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.SharedFileThumbnails
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.core.common.content.contentSegmentBytes
import org.tenshu.core.common.content.segmentContentId
import org.tenshu.sync.FileContentManifestPayload
import org.tenshu.sync.FileSegmentIndexPayload
import org.tenshu.sync.common.BlockPayloadEnvelope
import org.tenshu.sync.common.BlockStampScope
import org.tenshu.sync.common.ContentBlobStore
import org.tenshu.sync.common.RecordedVersionCap
import org.tenshu.sync.common.keyScopedManifestRefOf
import org.tenshu.sync.common.manifestKeyTag

/**
 * One **re-seal pass** over a shared realm after its key rotated (`shared-realm-lifecycle.md` §5.6, SL-3).
 *
 * A member invited after a removal holds only the new key, so it can open neither the rows nor the manifests
 * written before it. The pass makes them readable under the new key without handing anyone a retired one:
 *
 * 1. For each live leaf whose original manifest is sealed under an older key, a **key-scoped copy** of that
 *    manifest, sealed under the current key, at [keyScopedManifestRefOf]. It reuses the realm's own chunks and
 *    re-wraps only their CEK, so no bytes are uploaded again.
 * 2. Each live `SharedFile` row saved again, so it goes out as a fresh block sealed under the current key —
 *    after its manifest copy, so a row never names content its readers cannot open (R3).
 *
 * ⚠⚠ The original manifest is **never** written: a remaining member may not hold the new key yet (re-key delivery
 * is best effort), or ever, and it keeps reading through the original.
 * ⚠ Built from the realm's **own** manifest — the one that names the realm's chunks — so it carries the
 * unanchored-manifest residual (T-R-09) until manifest anchoring.
 * ⚠ Live rows only: walked from the realm root, keeping a child only when its own parent is the folder walked from, so
 * a row soft-deleted out of the tree is not re-emitted and a later member never learns its name through this path.
 *
 * Idempotent, so a pass interrupted anywhere is simply run again, by this device or another owner device: a copy
 * already present and opening under the current key is not written twice. The caller records completion
 * (`RealmRewrap`).
 */
internal class RealmRewrapPass(
    private val sessionContext: SessionContext,
    private val cryptoManager: SyncCryptoManager,
    /** Waits until every row this pass saved is sealed into an outbound block, under the key at that moment. */
    private val awaitSealed: suspend () -> Boolean,
    /** What this runtime stamps below its declared version, so a copy is stamped as the row it copies was. */
    private val versionCaps: List<RecordedVersionCap>,
    /** Test seam ([RealmRegistry.rewrapCheckpoint]): called before each leaf, so a test can interrupt a pass. */
    private val checkpoint: (realmId: String) -> Unit = {},
    /** The realm row version guard (`shared-realm-lifecycle.md` §10.2, SL-5); null where no live folder is wired. */
    private val publications: SharePublications? = null,
) {

    private val manifests = KeyScopedManifests(sessionContext, cryptoManager, versionCaps)

    enum class Outcome {
        /** Every live row and manifest is readable under the current key. */
        COMPLETE,

        /** Something could not be re-sealed now (a fetch or `PUT` failed); run again later. */
        INCOMPLETE,
    }

    /**
     * Re-seal [realmId] under [current], reading what was written under [retired] (the realm's retired keys, newest
     * first). [store] is the realm's own content store. ⚠ The caller must already have checked that [current] is the
     * realm's current key on this device and that its runtime seals under it: this pass trusts both.
     */
    suspend fun run(
        realmId: String,
        current: SyncCryptoManager.DerivedKeys,
        retired: List<SyncCryptoManager.DerivedKeys>,
        store: ContentBlobStore,
        /**
         * The rows this process already re-sent under [current] (`RealmRuntime.rewrapResent`), added to as rows go out.
         * ⚠⚠ What keeps a pass that cannot finish (one leaf whose copy is refused, every poll) from re-sending the whole
         * share to every device every 30 s: a repeat touches only what is still missing.
         */
        alreadyResent: MutableSet<String> = mutableSetOf(),
    ): Outcome {
        var complete = true
        var leaves = 0
        var copies = 0
        val visited = mutableSetOf<String>()
        val resent = mutableMapOf<String, org.tenshu.core.common.util.HlcStamp?>()
        suspend fun walk(parentFileId: String) {
            for (listed in children(realmId, parentFileId)) {
                val fileId = listed.text(SharedFile.Field.FILE_ID) ?: continue
                val rowId = DataId.StringDataId.create(
                    sessionContext.context, SharedFile.ID, SharedFile.compositeKey(realmId, fileId),
                )
                // ⚠⚠ The version this pass plans from, read **before** the row: a write landing before the re-save below
                // is newer than it. And the row as stored now, never the [listed] copy, which this folder's listing read
                // before the walk went down into an earlier sibling (a write can land in between).
                val planned = publications?.versionOf(rowId)
                // ⚠⚠ As an entity: the re-save below replaces the stored row, and a bare composite carries no slots, so
                // every member would lose the file's size and date (`drive-shared-placements.md` §4.3).
                val row = sessionContext.database.getData(rowId, asEntity = true) ?: listed
                // ⚠⚠ The children array never drops a member: a row moved away, or soft-deleted to `.removed` (SL-4),
                // stays listed under its old parent. Only a row whose own parent is this folder is live here.
                if (row.text(SharedFile.Field.PARENT_FILE_ID) != parentFileId) continue
                if (!visited.add(fileId)) continue
                if (fileId in alreadyResent) {
                    walk(fileId)
                    continue
                }
                val contentId = row.text(SharedFile.Field.CONTENT_ID).orEmpty()
                var resave: Data = row
                if (row.flag(SharedFile.Field.IS_FOLDER) != true && contentId.isNotEmpty()) {
                    leaves++
                    checkpoint(realmId)
                    when (manifests.ensureCopy(contentId, current, retired, store)) {
                        KeyScopedManifests.Result.COPIED -> copies++
                        KeyScopedManifests.Result.NOT_NEEDED -> Unit
                        KeyScopedManifests.Result.FAILED -> {
                            // ⚠ Its row is not re-emitted either (R3): a new member would list a file it cannot open.
                            complete = false
                            continue
                        }
                    }
                    // ⚠ Its thumbnails too (`drive-shared-placements.md` §11.5): each listed class is content of its own,
                    // sealed under the old key. One that cannot be re-sealed is dropped from the re-saved row rather than
                    // holding the file back, so no member is sent an edge to a thumbnail it cannot open; the owner's
                    // reconciler places it again.
                    val listed = SharedFileThumbnails.ofRow(row)
                    val kept = listed.filterTo(mutableSetOf()) { thumbnailClass ->
                        when (manifests.ensureCopy(sharedThumbnailContentId(contentId, thumbnailClass), current, retired, store)) {
                            KeyScopedManifests.Result.COPIED -> { copies++; true }
                            KeyScopedManifests.Result.NOT_NEEDED -> true
                            KeyScopedManifests.Result.FAILED -> false
                        }
                    }
                    if (kept != listed) resave = sharedRowWithThumbnails(sessionContext, row, kept) ?: row
                }
                // ⚠⚠ SL-5 precondition 1 (§10.2): re-saved only as stored now, and only if no write landed since it was
                // read, or this pass would send the older row at a fresh HLC over the newer one. It is then re-read next
                // poll, because the pass is not complete.
                if (publications != null && publications.versionOf(rowId) != planned) {
                    complete = false
                    continue
                }
                // ⚠⚠ Not a row whose newer write this device cannot explain yet: re-sending it would stamp that write as
                // this device's own (SL-5, `SharePublications.authoredHere`). The pass stays open until its publication arrives.
                if (publications != null && !publications.mayReSend(realmId, fileId, rowId)) {
                    complete = false
                    continue
                }
                sessionContext.saveData(resave)
                resent[fileId] = planned
                alreadyResent += fileId
                walk(fileId)
            }
        }
        walk(SharedFile.ROOT_PARENT)
        // ⚠ A share always has its root folder row. None here means this device has not got the realm's rows (or cannot
        // open them), and a pass over nothing must not be recorded as one over everything.
        if (visited.isEmpty()) complete = false
        // ⚠⚠ Before the caller records completion: a row still in the emitter's queue is sealed under the key current
        // when the emitter reaches it, and a crash before that would lose it with the pass already marked done. A barrier
        // that timed out therefore leaves the pass open.
        if (!awaitSealed()) complete = false
        // Other owner devices read the re-sent rows as explained: their publications name the new writes (§3.3).
        publications?.let { p ->
            resent.forEach { (fileId, before) ->
                val rowId = DataId.StringDataId.create(sessionContext.context, SharedFile.ID, SharedFile.compositeKey(realmId, fileId))
                p.noteReSent(rowId, before)
                p.carryForward(realmId, fileId, rowId, before, unversionedIsExplained = true)
            }
        }
        println(
            "RealmRewrapPass -> realm $realmId: re-sealed ${visited.size} rows, $copies of $leaves manifests copied" +
                if (complete) "" else " (incomplete; will run again)",
        )
        return if (complete) Outcome.COMPLETE else Outcome.INCOMPLETE
    }

    private fun children(realmId: String, parentFileId: String): List<Data> {
        val ref = ArrayDatabaseReference(
            arrayId = DataId.EntityPropertyDataId.create(
                context = sessionContext.context,
                type = TList.ID,
                parentEntity = DataId.StringDataId.create(
                    sessionContext.context, SharedFile.ID, SharedFile.compositeKey(realmId, parentFileId),
                ),
                propertyId = SharedFile.CHILDREN_RELATION_ID,
            ),
            isEntity = true, // the fallback row is re-saved too; see `walk`
            elementSchemaId = SharedFile.ID,
        )
        return sessionContext.getArrayData(ref)?.toList().orEmpty()
    }

    private fun Data.text(fieldId: String): String? = runCatching {
        when (this) {
            is Entity<*> -> getFieldValue<TString>(fieldId).get()
            is org.tenshu.core.Composite -> getField<TString>(fieldId).get()
            else -> null
        }
    }.getOrNull()

    private fun Data.flag(fieldId: String): Boolean? = runCatching {
        when (this) {
            is Entity<*> -> getFieldValue<TBoolean>(fieldId).get()
            is org.tenshu.core.Composite -> getField<TBoolean>(fieldId).get()
            else -> null
        }
    }.getOrNull()
}

/**
 * The key-scoped copies of a shared realm's manifests (`shared-realm-lifecycle.md` §5.6): written by the re-seal pass, and
 * by `SyncObserver.shareContentToRealm` when content it shares is already in the realm under an older key.
 */
internal class KeyScopedManifests(
    private val sessionContext: SessionContext,
    private val cryptoManager: SyncCryptoManager,
    /** What this runtime stamps below its declared version, so a copy is stamped as the row it copies was. */
    private val versionCaps: List<RecordedVersionCap>,
) {
    enum class Result { COPIED, NOT_NEEDED, FAILED }


    /**
     * Make [contentId]'s manifest readable under [current]: nothing to do when the original already opens under it
     * or a copy is there, else a copy of the realm's own manifest, which some key in [retired] opens, re-sealed under
     * [current] at its key-scoped ref. ⚠⚠ Never writes the original.
     */
    suspend fun ensureCopy(
        contentId: String,
        current: SyncCryptoManager.DerivedKeys,
        retired: List<SyncCryptoManager.DerivedKeys>,
        store: ContentBlobStore,
        /** Told why the copy's `PUT` was refused. */
        onPutRefused: (String?) -> Unit = {},
    ): Result {
        val target = keyScopedManifestRefOf(contentId, manifestKeyTag(current.sharedIdentityKey))
        val cut = sessionContext.context.contentSegmentBytes()
        // Resume: a copy another pass already wrote. ⚠ An index's copy is written after its segments', so one that is
        // there says they are; they are asked again all the same, since a relay may have lost one.
        fetch(store, target)?.let { there ->
            openIndex(there, contentId, current, cut)?.let { return ensureSegments(it, current, retired, store, onPutRefused) }
        }
        val original = fetch(store, manifestContentRef(contentId))
        if (original != null) {
            openIndex(original, contentId, current, cut)?.let { return ensureSegments(it, current, retired, store, onPutRefused) }
            retired.firstNotNullOfOrNull { openIndex(original, contentId, it, cut) }?.let { index ->
                return ensureIndexCopy(index, target, current, retired, store, onPutRefused)
            }
        }
        return ensureManifestCopy(contentId, current, retired, store, onPutRefused) { true }
    }

    /**
     * [ensureCopy] for content that is one object. [agrees] is asked of whichever manifest would serve a reader on
     * [current]; one it refuses fails the content, since its readers would refuse it too.
     */
    private suspend fun ensureManifestCopy(
        contentId: String,
        current: SyncCryptoManager.DerivedKeys,
        retired: List<SyncCryptoManager.DerivedKeys>,
        store: ContentBlobStore,
        onPutRefused: (String?) -> Unit,
        agrees: (FileContentManifestPayload) -> Boolean,
    ): Result {
        val target = keyScopedManifestRefOf(contentId, manifestKeyTag(current.sharedIdentityKey))
        fetch(store, target)?.let { there ->
            open(there, contentId, current)?.let { return if (agrees(it)) Result.NOT_NEEDED else Result.FAILED }
        }

        val original = fetch(store, manifestContentRef(contentId))
        // Written since the rotation: its readers open the original.
        original?.let { open(it, contentId, current) }?.let { return if (agrees(it)) Result.NOT_NEEDED else Result.FAILED }
        // The realm's own manifest, under whichever older key opens it. ⚠ Absent or unopenable fails this leaf: the
        // relay chose that answer, and the pass retries rather than guessing.
        val source = original?.let { cipher -> retired.firstNotNullOfOrNull { open(cipher, contentId, it) } }
            ?.takeIf(agrees)
            ?: return Result.FAILED

        val cek = unwrapCek(source.wrappedCek.get(), contentId, retired.map { it.sharedVolumeKey })
            ?: return Result.FAILED
        val copy = FileContentManifestPayload.create(
            context = sessionContext.context,
            fileId = contentId,
            propertyId = source.propertyId.get(),
            chunkCount = source.chunkCount.get().toInt(),
            totalSize = source.totalSize.get(),
            wholeFileHash = source.wholeFileHash.get(),
            chunks = source.chunks.toList(),
            wrappedCek = cryptoManager.encryptWithAad(cek, current.sharedVolumeKey, cekWrapAad(contentId)),
        )
        val sealed = cryptoManager.encrypt(
            BlockPayloadEnvelope.seal(BinarySerializer().serialize(copy), stampScope.stampFor(copy)),
            current.sharedIdentityKey,
        )
        val put = store.putChunk(target, sealed)
        if (put is TResult.Success) return Result.COPIED
        onPutRefused((put as? TResult.Failure)?.error?.messageOrNull())
        return Result.FAILED
    }

    /**
     * The copy of each segment of [index]'s content (`file-large-file-segments.md` §11.13), every one a content
     * object with a manifest of its own. Stops at the first that fails.
     * ⚠ Like a manifest's, the copy carries what the retired key opened: a member's forgery travels with it (T-R-09).
     */
    private suspend fun ensureSegments(
        index: FileSegmentIndexPayload,
        current: SyncCryptoManager.DerivedKeys,
        retired: List<SyncCryptoManager.DerivedKeys>,
        store: ContentBlobStore,
        onPutRefused: (String?) -> Unit,
    ): Result {
        var copied = false
        for (k in index.segments.toList().indices) {
            // ⚠ A segment is one object, held to the index as a reader holds it: an index at a segment's id, or a
            // manifest that disagrees, fails the content rather than being copied for readers who would refuse it.
            val copy = ensureManifestCopy(segmentContentId(index.fileId.get(), k), current, retired, store, onPutRefused) {
                index.ifSegment(k, it) != null
            }
            when (copy) {
                Result.COPIED -> copied = true
                Result.NOT_NEEDED -> Unit
                Result.FAILED -> return Result.FAILED
            }
        }
        return if (copied) Result.COPIED else Result.NOT_NEEDED
    }

    /**
     * The key-scoped copy of [index], which a retired key opened: its segments' copies first, then the index sealed
     * under [current] at [target]. ⚠ In that order: a reader that finds the index opens every segment.
     */
    private suspend fun ensureIndexCopy(
        index: FileSegmentIndexPayload,
        target: String,
        current: SyncCryptoManager.DerivedKeys,
        retired: List<SyncCryptoManager.DerivedKeys>,
        store: ContentBlobStore,
        onPutRefused: (String?) -> Unit,
    ): Result {
        if (ensureSegments(index, current, retired, store, onPutRefused) == Result.FAILED) return Result.FAILED
        val copy = FileSegmentIndexPayload.create(
            context = sessionContext.context,
            fileId = index.fileId.get(),
            propertyId = index.propertyId.get(),
            totalSize = index.totalSize.get(),
            wholeFileHash = index.wholeFileHash.get(),
            segments = index.segments.toList(),
        )
        val sealed = cryptoManager.encrypt(
            BlockPayloadEnvelope.seal(BinarySerializer().serialize(copy), stampScope.stampFor(copy)),
            current.sharedIdentityKey,
        )
        val put = store.putChunk(target, sealed)
        if (put is TResult.Success) return Result.COPIED
        onPutRefused((put as? TResult.Failure)?.error?.messageOrNull())
        return Result.FAILED
    }

    private val stampScope by lazy { BlockStampScope(sessionContext.schemaProvider, sessionContext.context, versionCaps) }

    private val parser by lazy {
        BinaryParser(sessionContext.schemaProvider, sessionContext.context.dataFactory())
    }

    suspend fun fetch(store: ContentBlobStore, ref: String): ByteArray? =
        (store.getChunk(ref) as? TResult.Success)?.value?.get()

    /** [cipher] opened under [keys] alone as [contentId]'s manifest, else `null`. */
    fun open(cipher: ByteArray, contentId: String, keys: SyncCryptoManager.DerivedKeys): FileContentManifestPayload? =
        runCatching {
            val plain = cryptoManager.decrypt(cipher, keys.sharedIdentityKey)
            val opened = BlockPayloadEnvelope.open(plain) ?: return null
            parser.parse<Data>(opened.payloadBytes) as? FileContentManifestPayload
        }.getOrNull()?.takeIf { it.fileId.get() == contentId }

    /** [cipher] opened under [keys] alone as the index of [contentId]'s segments, else `null`. */
    fun openIndex(cipher: ByteArray, contentId: String, keys: SyncCryptoManager.DerivedKeys, segmentBytes: Long): FileSegmentIndexPayload? =
        runCatching {
            val plain = cryptoManager.decrypt(cipher, keys.sharedIdentityKey)
            val opened = BlockPayloadEnvelope.open(plain) ?: return null
            parser.parse<Data>(opened.payloadBytes) as? FileSegmentIndexPayload
        }.getOrNull()?.ifIndexOf(contentId, segmentBytes)

    private fun unwrapCek(wrappedCek: ByteArray, contentId: String, volumeKeys: List<ByteArray>): ByteArray? {
        if (wrappedCek.isEmpty()) return null
        val aad = cekWrapAad(contentId)
        return volumeKeys.firstNotNullOfOrNull { key ->
            runCatching { cryptoManager.decryptWithAad(wrappedCek, key, aad) }.getOrNull()
        }
    }

}
