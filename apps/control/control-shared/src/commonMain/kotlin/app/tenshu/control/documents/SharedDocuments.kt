package app.tenshu.control.documents

import app.tenshu.control.bridge.MemberPlacements
import app.tenshu.control.bridge.sharedThumbnailClass
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import org.tenshu.core.TByteArray
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.SharedFileRow
import org.tenshu.core.file.system.listPlacements
import org.tenshu.core.file.system.listSharedFolder
import org.tenshu.core.file.system.readSharedThumbnail
import org.tenshu.core.fold
import org.tenshu.file.client.fileService
import org.tenshu.identity.SharedRealmMembership
import org.tenshu.identity.client.identityService
import org.tenshu.identity.getSharedRealmMemberships
import org.tenshu.sync.client.syncService
import org.tenshu.sync.closeContentStream
import org.tenshu.sync.getEndedSharedRealms
import org.tenshu.sync.openContentStream
import org.tenshu.sync.readContentRange
import kotlin.time.Duration

/**
 * What the picker needs from the realm for a member's placements (`drive-shared-placements.md` PL5). A seam, so the
 * rules are tested without a second account; [ClientSharedDocumentsAccess] is the real one. Every call throws a
 * [DriveDocumentsException] on failure.
 */
interface SharedDocumentsAccess {
    /** The placements and what §4.1's rule needs to draw them. Throws when any part cannot be read. */
    suspend fun placements(): PlacementInputs

    /** The children of the shared folder [parentFileId] (`SharedFile.ROOT_PARENT` for the realm's top). */
    suspend fun list(realmId: String, parentFileId: String): List<SharedFileRow>

    /** The shared file's bytes, by range, through its content stream. */
    suspend fun open(realmId: String, fileId: String): DriveDocumentContent

    /** The stored thumbnail class [thumbnailClass] of the shared file; `null` for none. */
    suspend fun thumbnail(realmId: String, fileId: String, thumbnailClass: String): ByteArray?
}

/** The `Placement` rows, and which realms this account is a member of, owns, or saw end. */
data class PlacementInputs(
    val placements: List<MemberPlacements.Placement>,
    val memberRealms: Set<String>,
    val ownerRealms: Set<String>,
    val ended: Set<String>,
) {
    /**
     * The realms whose placement may be drawn at all (§4.1): a member's, not owned, not ended. ⚠ Every shared request
     * checks its realm against this, so a grant an app holds stops working once the share ends or the placement is
     * removed, as in Drive.
     */
    val drawable: Map<String, MemberPlacements.Placement>
        get() = placements.sortedBy { it.realmId }
            .filter { it.realmId in memberRealms && it.realmId !in ownerRealms && it.realmId !in ended }
            .associateBy { it.realmId }
}

/**
 * Document ids of a member's shared items (PL5): `shared:<realm>` for the placement folder, `shared:<realm>/<parent
 * file id>/<file id>` for anything in it. ⚠ Unlike a personal id (a path), these name the file, not where it is
 * shown: a grant survives the placement being moved or renamed, and never opens a different file.
 */
object SharedDocumentIds {
    private const val PREFIX = "shared:"

    sealed interface Id {
        val realmId: String
    }

    data class Placement(override val realmId: String) : Id

    data class Item(override val realmId: String, val parentFileId: String, val fileId: String) : Id

    fun isShared(documentId: String): Boolean = documentId.startsWith(PREFIX)

    fun placement(realmId: String): String = "$PREFIX$realmId"

    fun item(realmId: String, parentFileId: String, fileId: String): String = "$PREFIX$realmId/$parentFileId/$fileId"

    /** The id [documentId] names; a malformed one is `NOT_FOUND`, as for a personal id. */
    fun parse(documentId: String): Id {
        val parts = documentId.removePrefix(PREFIX).split('/')
        val valid = isShared(documentId) && (parts.size == 1 || parts.size == 3) && parts.all { it.isNotEmpty() && it != "." && it != ".." }
        if (!valid) throw DriveDocumentsException(DriveDocumentsException.Kind.NOT_FOUND, "malformed id '$documentId'")
        return if (parts.size == 1) Placement(parts[0]) else Item(parts[0], parts[1], parts[2])
    }
}

/**
 * A member's placements in the picker (PL5): read-only like everything the picker serves (D-H). The placements are
 * drawn by the desktop surfaces' rule ([MemberPlacements.shown]); a placement's folder opens into its realm's tree.
 */
class SharedDocuments(
    private val access: SharedDocumentsAccess,
    private val now: () -> Long,
) {
    /** The last read of the placements, kept [CACHE_MILLIS]: the picker asks for every row's thumbnail on its own. */
    @Volatile private var cached: Pair<Long, PlacementInputs>? = null

    private suspend fun inputs(): PlacementInputs {
        val at = now()
        cached?.let { (readAt, inputs) -> if (at - readAt < CACHE_MILLIS) return inputs }
        return access.placements().also { cached = at to it }
    }

    /**
     * The placements drawn in the personal folder [folderPath], whose own children are [personal]. [folderExists]
     * answers for a placement's parent, which decides whether it is drawn there or at the top level (§4.8).
     */
    suspend fun inFolder(folderPath: String, personal: List<DriveDocument>, folderExists: suspend (String) -> Boolean): List<DriveDocument> {
        val inputs = inputs()
        val drawable = inputs.drawable.values.toList()
        if (drawable.isEmpty()) return emptyList()
        val personalPaths = HashMap<String, Boolean>()
        personal.forEach { personalPaths[it.documentId] = it.isFolder }
        if (folderPath != DriveDocumentIds.ROOT) personalPaths[folderPath] = true
        // At the top level, every placement whose parent has gone is drawn here too: ask once per parent.
        if (folderPath == DriveDocumentIds.ROOT) {
            for (parent in drawable.map { "/" + it.parentPath.trim('/') }.toSet()) {
                if (parent != DriveDocumentIds.ROOT && parent !in personalPaths) personalPaths[parent] = folderExists(parent)
            }
        }
        val shown = MemberPlacements.shown(drawable, inputs.memberRealms, inputs.ownerRealms, inputs.ended, personalPaths)
        return shown.member.filterKeys { it.substringBeforeLast('/').ifEmpty { DriveDocumentIds.ROOT } == folderPath }
            .values.map { placementDocument(it) }
    }

    suspend fun document(documentId: String): DriveDocument = when (val id = SharedDocumentIds.parse(documentId)) {
        is SharedDocumentIds.Placement -> placementDocument(placementOf(id))
        is SharedDocumentIds.Item -> toDocument(id.realmId, rowOf(id))
    }

    suspend fun children(documentId: String): List<DriveDocument> {
        val id = SharedDocumentIds.parse(documentId)
        placementOf(id)
        val folderId = when (id) {
            // The realm's top holds its wrapper root, the folder that was shared; the placement shows what is in it.
            is SharedDocumentIds.Placement -> access.list(id.realmId, SharedFile.ROOT_PARENT)
                .firstOrNull { it.isFolder && it.parentFileId == SharedFile.ROOT_PARENT }?.fileId ?: return emptyList()
            is SharedDocumentIds.Item -> rowOf(id).also { if (!it.isFolder) throw notFound(documentId) }.fileId
        }
        return drawnIn(id.realmId, folderId).map { toDocument(id.realmId, it) }
    }

    /**
     * The rows of [folderId] the picker draws: a name no folder can hold is not, nor a name taken by a sibling, as on
     * the desktop surfaces. ⚠ Lookups by id go through this too, so a row the listing hides never serves by id.
     */
    private suspend fun drawnIn(realmId: String, folderId: String): List<SharedFileRow> {
        val names = HashSet<String>()
        return access.list(realmId, folderId)
            .filter { it.parentFileId == folderId && isNameDrawn(it.name) }
            .sortedBy { it.fileId }
            .filter { names.add(it.name) }
    }

    suspend fun openContent(documentId: String): DriveDocumentContent {
        val id = SharedDocumentIds.parse(documentId) as? SharedDocumentIds.Item ?: throw notFound(documentId)
        val row = rowOf(id)
        if (row.isFolder) throw notFound(documentId)
        return access.open(id.realmId, id.fileId)
    }

    suspend fun thumbnail(documentId: String, maxEdge: Int): ByteArray? {
        val id = SharedDocumentIds.parse(documentId) as? SharedDocumentIds.Item ?: return null
        val row = rowOf(id)
        if (row.isFolder) return null
        val wanted = sharedThumbnailClass(maxEdge, row.thumbnails) ?: return null
        return access.thumbnail(id.realmId, id.fileId, wanted)
    }

    /** The drawable placement of [id]'s realm; `NOT_FOUND` once it is not (removed, ended, never a member's). */
    private suspend fun placementOf(id: SharedDocumentIds.Id): MemberPlacements.Placement =
        inputs().drawable[id.realmId] ?: throw notFound("shared:${id.realmId}")

    private suspend fun rowOf(id: SharedDocumentIds.Item): SharedFileRow {
        placementOf(id)
        return drawnIn(id.realmId, id.parentFileId).firstOrNull { it.fileId == id.fileId }
            ?: throw notFound(SharedDocumentIds.item(id.realmId, id.parentFileId, id.fileId))
    }

    private fun placementDocument(p: MemberPlacements.Placement) = DriveDocument(
        documentId = SharedDocumentIds.placement(p.realmId),
        name = p.name,
        isFolder = true,
        size = 0L,
        modifiedAtMillis = null,
        hasStillThumbnail = false,
    )

    private fun toDocument(realmId: String, row: SharedFileRow) = DriveDocument(
        documentId = SharedDocumentIds.item(realmId, row.parentFileId, row.fileId),
        name = row.name,
        isFolder = row.isFolder,
        size = if (row.isFolder) 0L else row.metadata.size ?: 0L,
        modifiedAtMillis = row.metadata.modifiedAt,
        // Only what the realm holds a stored class for: a shared file's original is never read for a picture.
        hasStillThumbnail = !row.isFolder && row.thumbnails.isNotEmpty(),
    )

    private fun isNameDrawn(name: String) = name.isNotEmpty() && '/' !in name && name != "." && name != ".."

    private fun notFound(what: String) = DriveDocumentsException(DriveDocumentsException.Kind.NOT_FOUND, "no shared item '$what'")

    companion object {
        /** How long a read of the placements answers for: a folder's rows ask one after another. */
        const val CACHE_MILLIS = 10_000L
    }
}

/** [SharedDocumentsAccess] over the in-process client. */
class ClientSharedDocumentsAccess(
    private val client: () -> TenshuClient,
    private val readTimeout: Duration,
) : SharedDocumentsAccess {

    override suspend fun placements(): PlacementInputs {
        val c = client()
        val memberships = c.identityService.getSharedRealmMemberships().fold(
            onSuccess = { it?.toList().orEmpty() },
            onFailure = { throw unavailable("memberships: $it") },
        )
        val ended = c.syncService.getEndedSharedRealms().fold(
            onSuccess = { list -> list?.toList()?.map { it.get() }?.toSet().orEmpty() },
            onFailure = { throw unavailable("ended shares: $it") },
        )
        val placements = c.fileService.defaultFileSystem.listPlacements().fold(
            onSuccess = { list -> list.toList().map { MemberPlacements.Placement(it.sharedRealmId.get(), it.parentPath.get(), it.name.get()) } },
            onFailure = { throw unavailable("placements: $it") },
        )
        val roles = memberships.groupBy({ it.sharedRealmId.get() }, { it.role.get() })
        return PlacementInputs(
            placements,
            memberRealms = roles.filterValues { SharedRealmMembership.Role.MEMBER in it }.keys,
            ownerRealms = roles.filterValues { SharedRealmMembership.Role.OWNER in it }.keys,
            ended = ended,
        )
    }

    override suspend fun list(realmId: String, parentFileId: String): List<SharedFileRow> =
        client().fileService.defaultFileSystem.listSharedFolder(realmId, parentFileId).fold(
            onSuccess = { list -> list.toList().mapNotNull(SharedFileRow::of) },
            onFailure = { throw unavailable("shared folder '$parentFileId' of '$realmId': $it") },
        )

    override suspend fun open(realmId: String, fileId: String): DriveDocumentContent {
        val sync = client().syncService
        val opening = sync.openContentStream(SharedFile.ID, SharedFile.compositeKey(realmId, fileId), SharedFile.DATA_PROPERTY_ID)
            .fold(onSuccess = { it }, onFailure = { throw unavailable("shared file '$fileId' could not be opened: $it") })
        val handle = opening.handle.get()
        return StreamedContent(
            size = opening.totalSize.get(),
            readRange = { offset, length ->
                withTimeoutOrNull(readTimeout) {
                    sync.readContentRange(handle, offset, length).fold(onSuccess = { it.getOrNull() }, onFailure = { null })
                }
            },
            closeStream = { sync.closeContentStream(handle) },
        )
    }

    override suspend fun thumbnail(realmId: String, fileId: String, thumbnailClass: String): ByteArray? =
        client().fileService.defaultFileSystem.readSharedThumbnail(realmId, fileId, thumbnailClass).fold(
            onSuccess = { (it as? TByteArray)?.get() },
            onFailure = { throw unavailable("thumbnail '$thumbnailClass' of shared file '$fileId': $it") },
        )

    private fun unavailable(message: String) = DriveDocumentsException(DriveDocumentsException.Kind.UNAVAILABLE, message)
}
