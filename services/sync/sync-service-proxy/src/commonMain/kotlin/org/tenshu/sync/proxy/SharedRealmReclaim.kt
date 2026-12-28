package org.tenshu.sync.proxy

import org.tenshu.core.common.content.contentSegmentBytes
import org.tenshu.core.common.content.contentSegmentsOf
import org.tenshu.core.common.content.segmentPropertyId
import org.tenshu.core.file.shared.SharedFileMetadata
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.common.content.ContentEdge
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.id
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.SharedFileRow
import org.tenshu.core.file.shared.SharedFileThumbnails
import org.tenshu.identity.RealmReclaim
import org.tenshu.sync.common.SemanticMerger

/**
 * The [RealmReclaim] marker of each realm this account owns (`shared-realm-lifecycle.md` §4.3).
 *
 * ⚠⚠ A state only ever moves forward. [advance] never writes a lower state than the stored one, and
 * [RealmReclaimMerger] keeps the higher of two, so a device that has not yet seen `COMPLETE` cannot move a realm back.
 */
class RealmReclaims(private val sessionContext: SessionContext) {

    /** [realmId]'s state, or [RealmReclaim.State.OFF] when this device holds no marker. */
    fun stateOf(realmId: String): String {
        val row = runCatching { sessionContext.database.getData(idOf(realmId)) }.getOrNull() ?: return RealmReclaim.State.OFF
        return stateField(row) ?: RealmReclaim.State.OFF
    }

    /** Moves [realmId] to [state] if that is later than its stored state; returns whether it wrote. */
    fun advance(realmId: String, state: String): Boolean {
        if (RealmReclaim.State.rank(state) <= RealmReclaim.State.rank(stateOf(realmId))) return false
        sessionContext.saveData(RealmReclaim.create(sessionContext.context, realmId, state))
        return true
    }

    private fun idOf(realmId: String) = DataId.StringDataId.create(sessionContext.context, RealmReclaim.ID, realmId)
}

/** Keeps the later of two [RealmReclaim] states, so the marker never moves back (`shared-realm-lifecycle.md` §4.3). */
class RealmReclaimMerger : SemanticMerger {

    override val typeId: String = RealmReclaim.ID

    override fun merge(sessionContext: SessionContext, existing: Data, incoming: Data): Data =
        if (RealmReclaim.State.rank(stateField(incoming)) >= RealmReclaim.State.rank(stateField(existing))) incoming else existing
}

private fun stateField(row: Data): String? = runCatching {
    when (row) {
        is Entity<*> -> row.getFieldValue<TString>(RealmReclaim.Fields.STATE).get()
        is Composite -> row.getField<TString>(RealmReclaim.Fields.STATE).get()
        else -> null
    }
}.getOrNull()

/**
 * ⭐ The content edges a [SharedFile] row pushes (`shared-realm-lifecycle.md` §4.2): `(DATA_PROPERTY_ID, contentId |
 * none)` for a leaf, nothing for a folder, and nothing at all while its realm's marker is `OFF`. Beside it, one edge
 * per thumbnail class (`drive-shared-placements.md` §11.3): the class's content id when the row's
 * [SharedFile.Thumbnails] slot lists it, else none.
 *
 * ⚠⚠ The thumbnail edges follow the **slot**, never the class list: an edge naming a thumbnail nobody described would
 * pause the realm's byte drain, so only a writer that placed and described a class lists it. Every class is always
 * sent, so a class leaving the slot clears its register instead of keeping a stale one alive. They are regenerable,
 * like the personal rungs: a push naming a freed one clears it rather than being refused, so a missing thumbnail can
 * never hold a row's rename or move back; the member then draws the icon.
 *
 * ## ⚠⚠ Why this is not the schema's `ContentReferencing` binding
 *
 * Every other content-bearing type answers through `ContentDeclarations.edgesOf`, from its schema. A shared file's
 * edge also depends on its **realm's** state: a realm holding any content it cannot describe must push no edge at
 * all, because an edge with no description pauses that realm's byte drain while freed bytes go uncharged
 * (§4.3 step 1). No schema declaration can say that, so the binding lives here, where the sync layer already names
 * [SharedFile] (`RealmWriteBoundary`). `SharedFile`'s composite is untouched (R7).
 *
 * ⚠ An empty list is "push no edge", which the relay reads as "keep this holder's registers": a device that has
 * not yet seen the marker re-emits a row harmlessly.
 */
internal object SharedFileContentEdges {

    /** [row]'s edges, or `null` when [row] is not a [SharedFile] (ask the schema instead). */
    fun of(sessionContext: SessionContext, row: Data): List<ContentEdge>? {
        if (typeIdOf(row) != SharedFile.ID) return null
        if (boolField(row, SharedFile.Field.IS_FOLDER) != false) return emptyList()
        val realmId = textField(row, SharedFile.Field.REALM_ID) ?: return emptyList()
        if (!RealmReclaim.State.emitsEdges(RealmReclaims(sessionContext).stateOf(realmId))) return emptyList()
        val contentId = textField(row, SharedFile.Field.CONTENT_ID)?.takeIf { it.isNotBlank() }
        val listed = SharedFileThumbnails.ofRow(row)
        return listOf(ContentEdge(propertyId = SharedFile.DATA_PROPERTY_ID, contentId = contentId, regenerable = false)) +
            SharedFileThumbnails.CLASSES.map { thumbnailClass ->
                ContentEdge(
                    propertyId = SharedFileThumbnails.propertyId(thumbnailClass),
                    contentId = contentId?.takeIf { thumbnailClass in listed }?.let { sharedThumbnailContentId(it, thumbnailClass) },
                    regenerable = true,
                )
            } + segmentEdges(sessionContext, row, contentId)
    }

    /**
     * One edge per segment of [contentId] when the row's size puts it over the cut
     * (`file-large-file-segments.md` §3.3), as a personal file's row names them.
     *
     * ⚠⚠ None for a row that carries no size (a bare composite carries no slots). Left out, a segment's
     * register stands; named `none`, the relay frees bytes the row still means.
     */
    private fun segmentEdges(sessionContext: SessionContext, row: Data, contentId: String?): List<ContentEdge> {
        val size = SharedFileMetadata.ofRow(row).size ?: return emptyList()
        return contentSegmentsOf(contentId ?: return emptyList(), size, sessionContext.context.contentSegmentBytes())
            .map { ContentEdge(segmentPropertyId(SharedFile.DATA_PROPERTY_ID, it.index), it.contentId, regenerable = false) }
    }

    private fun typeIdOf(row: Data): String = (row as? Entity<*>)?.type?.get() ?: row.id

    private fun textField(row: Data, fieldId: String): String? = runCatching {
        when (row) {
            is Entity<*> -> row.getFieldValue<TString>(fieldId).get()
            is Composite -> row.getField<TString>(fieldId).get()
            else -> null
        }
    }.getOrNull()

    private fun boolField(row: Data, fieldId: String): Boolean? = runCatching {
        when (row) {
            is Entity<*> -> row.getFieldValue<TBoolean>(fieldId).get()
            is Composite -> row.getField<TBoolean>(fieldId).get()
            else -> null
        }
    }.getOrNull()
}

/**
 * The content id of [thumbnailClass]'s thumbnail of the file whose content is [contentId]: the owner's personal one
 * (`deriveContentId(THUMBNAIL_CONTENT_NAMESPACE, …)`), which the copy into the realm keeps (`drive-shared-placements.md`
 * §11.2).
 */
internal fun sharedThumbnailContentId(contentId: String, thumbnailClass: String): String =
    org.tenshu.core.common.content.deriveContentId(org.tenshu.core.file.THUMBNAIL_CONTENT_NAMESPACE, contentId, thumbnailClass)

/**
 * [row] as an entity to save, listing [classes] as its thumbnails and keeping its size and date; `null` for a row
 * that is not a readable [SharedFile].
 */
internal fun sharedRowWithThumbnails(sessionContext: SessionContext, row: Data, classes: Set<String>): Data? {
    val parsed = SharedFileRow.of(row) ?: return null
    val realmId = runCatching {
        when (row) {
            is Entity<*> -> row.getFieldValue<TString>(SharedFile.Field.REALM_ID).get()
            is Composite -> row.getField<TString>(SharedFile.Field.REALM_ID).get()
            else -> null
        }
    }.getOrNull() ?: return null
    val composite = SharedFile.create(
        context = sessionContext.context,
        realmId = realmId,
        fileId = parsed.fileId,
        parentFileId = parsed.parentFileId,
        name = parsed.name,
        isFolder = parsed.isFolder,
        contentId = parsed.contentId,
    )
    return Entity.create<SharedFile>(sessionContext.context, composite) {
        parsed.metadata.applyTo(this)
        SharedFileThumbnails.applyTo(this, classes)
    }
}

/** `thumbnail content id → its realm property` for each class [row] lists: what places, describes and re-seals them. */
internal fun sharedThumbnailContents(row: Data, contentId: String?): Map<String, String> {
    if (contentId.isNullOrBlank()) return emptyMap()
    return SharedFileThumbnails.ofRow(row).associate { sharedThumbnailContentId(contentId, it) to SharedFileThumbnails.propertyId(it) }
}

/** What the reclaim backfill's describe step did for one content ([SyncObserver.placeRealmContent], [SyncObserver.reviveRealmContent]). */
internal sealed interface RealmContentDescribe {
    /**
     * For content stored as segments (`file-large-file-segments.md` §11.12): each segment's refs by its content id, to
     * be described with the content, whose own refs are then its index's alone.
     */
    val segments: Map<String, List<String>> get() = emptyMap()

    /** ⚠⚠ The size a row naming segmented content carries: its segment edges follow from it. Null for one object. */
    val segmentedSize: Long? get() = null

    /** In the realm as [refs], every one of which it holds (described, when the caller describes). */
    data class Described(
        val refs: List<String>,
        override val segments: Map<String, List<String>> = emptyMap(),
        override val segmentedSize: Long? = null,
    ) : RealmContentDescribe

    /** The realm's relay had freed it. The bytes are back as [refs], and the row's next push must revive them. */
    data class Freed(
        val refs: List<String>,
        override val segments: Map<String, List<String>> = emptyMap(),
        override val segmentedSize: Long? = null,
    ) : RealmContentDescribe

    /** The personal relay has no manifest of it, or it cannot be opened: nothing may describe it (§4.3 step 1). */
    data object Unsourced : RealmContentDescribe

    /** Could not be done now (offline, locked, a failed `PUT` or describe). A later pass tries again. */
    data object Failed : RealmContentDescribe
}

/** Every content [this] placed for [contentId], to describe in one request: the content and each of its segments. */
internal fun RealmContentDescribe.contentsOf(contentId: String): Map<String, List<String>> = when (this) {
    is RealmContentDescribe.Described -> mapOf(contentId to refs) + segments
    is RealmContentDescribe.Freed -> mapOf(contentId to refs) + segments
    RealmContentDescribe.Unsourced, RealmContentDescribe.Failed -> emptyMap()
}
