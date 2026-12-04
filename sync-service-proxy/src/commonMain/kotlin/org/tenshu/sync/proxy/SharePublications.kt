package org.tenshu.sync.proxy

import kotlinx.atomicfu.locks.withLock as locked

import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.util.HlcStamp
import org.tenshu.core.common.util.decodeHlcStamp
import org.tenshu.core.common.util.toStamp
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.time.HybridLogicalClock
import org.tenshu.identity.SharePublication
import org.tenshu.sync.common.SemanticMerger

/** One [SharePublication], read into plain values. */
internal data class Publication(
    val realmId: String,
    val fileId: String,
    val sourcePath: String,
    val sourceVersion: HlcStamp?,
    val rowVersion: HlcStamp?,
    val edged: Boolean,
    /** The shared folder's identity, on the share's root row only (`SharePublication.sourceIdentity`). */
    val sourceIdentity: String = "",
)

/**
 * The [SharePublication] rows of the shared realms this account owns (`shared-realm-lifecycle.md` §3.3).
 *
 * ⚠⚠ [explains] is the guard every writer of an existing realm row goes through, the reconciler and the two passes that
 * re-emit rows (SL-4's backfill, SL-3's re-seal): a row is acted on only while no write newer than the one its
 * publication describes has reached this device, unless that newest write is this device's own.
 */
internal class SharePublications(
    private val executionContext: ExecutionContext,
    /** The realm row's version here, and whether this device made its newest write ([SyncObserver.sharedRowVersion]). */
    private val rowVersion: (DataId) -> SharedRowVersion?,
) {

    fun of(realmId: String, fileId: String): Publication? = runCatching {
        executionContext.database.getData(idOf(realmId, fileId))?.let(::read)
    }.getOrNull()

    /**
     * Saves [publication] unless the one stored already ranks at or above it ([rank]): a local write follows the same
     * order the merger keeps, so two devices that each describe one write end with the same row.
     */
    fun save(publication: Publication) {
        of(publication.realmId, publication.fileId)?.let { if (rank(it, publication) >= 0) return }
        executionContext.saveData(
            SharePublication.create(
                context = executionContext.context,
                realmId = publication.realmId,
                fileId = publication.fileId,
                sourcePath = publication.sourcePath,
                sourceVersion = publication.sourceVersion?.encode().orEmpty(),
                rowVersion = publication.rowVersion?.encode().orEmpty(),
                edged = publication.edged,
                sourceIdentity = publication.sourceIdentity,
            ),
        )
    }

    /**
     * ⚠⚠ Whether [publication] explains the realm row as this device holds it: the row is no newer than the write the
     * publication describes, or its newest write is this device's own (a write whose publication a crash lost, or a
     * re-emit by a pass). Anything else is a newer write from another owner device whose personal cause has not reached
     * this one yet, and acting on the row would undo it.
     *
     * ⚠ No publication explains nothing: callers adopt such a row first, and never delete it.
     */
    fun explains(publication: Publication?, realmRowId: DataId): Boolean {
        val version = rowVersion(realmRowId) ?: return false
        if (authoredHere(realmRowId, version)) return true
        val recorded = publication?.rowVersion ?: return false
        return version.version.toStamp() <= recorded
    }

    /** The row's version here as a stamp, or null when this device holds none. */
    fun versionOf(realmRowId: DataId): HlcStamp? = rowVersion(realmRowId)?.version?.toStamp()

    /**
     * ⚠⚠ The row's version only when this device made the write it names: what a publication may record after this
     * device wrote the row. Read after a write, the version can already be another owner device's newer write, ingested
     * meanwhile, and recording that would explain a write whose personal cause this device has not seen.
     */
    fun ownVersionOf(realmRowId: DataId): HlcStamp? =
        rowVersion(realmRowId)?.takeIf { authoredHere(realmRowId, it) }?.version?.toStamp()

    /**
     * ⚠⚠ "Written here" counts only a write this device **authored**, never one a pass only re-sent (SL-4's backfill,
     * SL-3's re-seal). A re-send of a row another owner device changed makes that row this device's last write without
     * this device knowing its cause; taken for authored, it would let this device's stale personal state go out over the
     * change, and the device holding the change would then refuse the row as unexplained, leaving members on the stale
     * state. Re-sends are recorded here ([noteReSent]) and only ever carry a publication forward ([carryForward]).
     *
     * ⚠ In memory: after a restart a re-sent row reads as authored again. Re-senders re-send only rows their
     * publication explains ([mayReSend]), so that case is left to a row with no publication (§10.2).
     */
    private fun authoredHere(realmRowId: DataId, version: SharedRowVersion): Boolean =
        version.writtenHere && reSentLock.locked { "${keyOf(realmRowId)}@${version.version.toStamp().encode()}" !in reSent }

    private val reSent = mutableSetOf<String>()

    /** `row@reSentVersion` → the version the re-send replaced, for a publication that arrives after it ([settleReSend]). */
    private val reSentOver = mutableMapOf<String, HlcStamp?>()
    private val reSentLock = kotlinx.atomicfu.locks.reentrantLock()

    private fun keyOf(realmRowId: DataId): String = (realmRowId as? DataId.StringDataId)?.keyValue?.get().orEmpty()

    /**
     * Records that this device's current write of the row is a pass's re-send of the version [before], not a change it
     * authored.
     */
    fun noteReSent(realmRowId: DataId, before: HlcStamp?) {
        val version = rowVersion(realmRowId)?.takeIf { it.writtenHere } ?: return
        val key = "${keyOf(realmRowId)}@${version.version.toStamp().encode()}"
        reSentLock.locked {
            reSent += key
            reSentOver[key] = before
        }
    }

    /**
     * ⚠⚠ A publication that arrived after a pass re-sent its row: it explains the version the re-send replaced, so it
     * explains the re-send too, and is carried forward to it now (as [carryForward] would have, had it been here).
     * Without this the row would stay unexplained on this device, and its later personal changes would never go out.
     * Returns the publication to use.
     */
    fun settleReSend(publication: Publication, realmRowId: DataId): Publication {
        val version = rowVersion(realmRowId)?.takeIf { it.writtenHere } ?: return publication
        val stamp = version.version.toStamp()
        val key = "${keyOf(realmRowId)}@${stamp.encode()}"
        val over = reSentLock.locked { if (key in reSent) reSentOver[key] else null } ?: return publication
        val recorded = publication.rowVersion ?: return publication
        if (over > recorded || stamp <= recorded) return publication
        return publication.copy(rowVersion = stamp).also(::save)
    }

    /**
     * ⚠⚠ Whether a pass may re-send the row: only while its publication explains it (or it has none). A re-send of a
     * row whose newer write this device cannot explain would stamp that write as this device's own; the pass waits for
     * the publication instead.
     */
    fun mayReSend(realmId: String, fileId: String, realmRowId: DataId): Boolean {
        val publication = of(realmId, fileId) ?: return true
        return explains(publication, realmRowId) || rowVersion(realmRowId) == null
    }

    /**
     * After a pass re-emitted [fileId] of [realmId], whose version was [before]: carry its publication forward to the new
     * write, so other owner devices read the re-emit as explained. ⚠ Only a publication that explained the row before
     * the re-emit: one that did not stays as it was, still refusing.
     */
    fun carryForward(
        realmId: String,
        fileId: String,
        realmRowId: DataId,
        before: HlcStamp?,
        edged: Boolean? = null,
        /**
         * ⚠ After a rotation a row's version is read under its new wire name, so a row nobody wrote since has none.
         * The re-seal pass re-sends it only after a complete pull of the realm, so no write newer than its publication
         * reached this device under the new key: it carries the publication forward.
         */
        unversionedIsExplained: Boolean = false,
    ) {
        val publication = of(realmId, fileId) ?: return
        val recorded = publication.rowVersion ?: return
        if (before == null && !unversionedIsExplained) return
        if (before != null && before > recorded) return
        // ⚠⚠ Only this device's own re-emit: an ingest landing while the pass waited for its emitter is not ours to explain.
        val after = rowVersion(realmRowId)?.takeIf { it.writtenHere }?.version?.toStamp() ?: return
        if (after <= recorded) return
        save(publication.copy(rowVersion = after, edged = edged ?: publication.edged))
    }

    private fun idOf(realmId: String, fileId: String) = DataId.StringDataId.create(
        executionContext.context, SharePublication.ID, SharePublication.compositeKey(realmId, fileId),
    )
}

/** A realm row's version on this device, and whether this device made the write that version names. */
internal data class SharedRowVersion(val version: HybridLogicalClock, val writtenHere: Boolean)

/**
 * Keeps the [SharePublication] with the higher realm-row version, so the publication follows the realm row's own
 * last-writer-wins winner (`shared-realm-lifecycle.md` §3.3). Two owner devices that wrote one row concurrently each
 * describe their own write; the one whose write the realm keeps is the one every device must read.
 */
class SharePublicationMerger : SemanticMerger {

    override val typeId: String = SharePublication.ID

    override fun merge(executionContext: ExecutionContext, existing: Data, incoming: Data): Data {
        val a = read(existing) ?: return incoming
        val b = read(incoming) ?: return existing
        return if (rank(a, b) >= 0) existing else incoming
    }
}

/**
 * The one order of two publications of a row: the higher realm-row version, then the higher source version, then the
 * path and [Publication.edged], so a tie never lets two devices keep different rows. Positive when [a] ranks higher.
 */
internal fun rank(a: Publication, b: Publication): Int {
    fun <T : Comparable<T>> cmp(x: T?, y: T?): Int = when {
        x == null && y == null -> 0
        x == null -> -1
        y == null -> 1
        else -> x.compareTo(y)
    }
    return cmp(a.rowVersion, b.rowVersion).takeIf { it != 0 }
        ?: cmp(a.sourceVersion, b.sourceVersion).takeIf { it != 0 }
        ?: a.sourcePath.compareTo(b.sourcePath).takeIf { it != 0 }
        ?: a.edged.compareTo(b.edged).takeIf { it != 0 }
        ?: a.sourceIdentity.compareTo(b.sourceIdentity)
}

private fun read(row: Data): Publication? {
    fun text(field: String): String? = runCatching {
        when (row) {
            is Entity<*> -> row.getFieldValue<TString>(field).get()
            is Composite -> row.getField<TString>(field).get()
            else -> null
        }
    }.getOrNull()
    val edged = runCatching {
        when (row) {
            is Entity<*> -> row.getFieldValue<TBoolean>(SharePublication.Fields.EDGED).get()
            is Composite -> row.getField<TBoolean>(SharePublication.Fields.EDGED).get()
            else -> null
        }
    }.getOrNull() ?: false
    return Publication(
        realmId = text(SharePublication.Fields.REALM_ID) ?: return null,
        fileId = text(SharePublication.Fields.FILE_ID) ?: return null,
        sourcePath = text(SharePublication.Fields.SOURCE_PATH) ?: return null,
        sourceVersion = decodeHlcStamp(text(SharePublication.Fields.SOURCE_VERSION)),
        rowVersion = decodeHlcStamp(text(SharePublication.Fields.ROW_VERSION)),
        edged = edged,
        sourceIdentity = text(SharePublication.Fields.SOURCE_IDENTITY).orEmpty(),
    )
}
