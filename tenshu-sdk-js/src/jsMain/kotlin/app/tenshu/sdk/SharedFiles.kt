@file:OptIn(ExperimentalJsExport::class, DelicateCoroutinesApi::class)

package app.tenshu.sdk

import app.tenshu.sdk.internal.JsRuntime
import app.tenshu.sdk.internal.failureResult
import app.tenshu.sdk.internal.okResult
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.promise
import org.tenshu.core.TByteArray
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.collection.list.toList
import org.tenshu.core.file.placement.Placement
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.SharedFileRow
import org.tenshu.core.file.system.listPlacements
import org.tenshu.core.file.system.listSharedFolder
import org.tenshu.core.file.system.mountSharedRealm
import org.tenshu.core.file.system.readSharedFile
import org.tenshu.core.file.system.readSharedThumbnail
import org.tenshu.core.file.system.shareFolderIntoRealm
import org.tenshu.file.client.FolderShareAttempts
import org.tenshu.core.fold
import org.tenshu.core.getOrNull
import org.tenshu.file.client.fileService
import org.tenshu.identity.SharedRealmMembership
import org.tenshu.identity.client.identityService
import org.tenshu.identity.getSharedRealmMemberships
import org.tenshu.sync.client.syncService
import org.tenshu.sync.createSharedRealm
import org.tenshu.sync.getEndedSharedRealms
import org.tenshu.sync.placeSharedRealm
import kotlin.js.Promise

/**
 * Web rendering of the Mode-B file *read* path (`drive-web-mode-b-sharing.md`
 * MB-3 / `drive-shared-realm-file-model.md`). The thin `@JsExport` *operation*
 * surface (House Rule #5): dedicated read ops — `getSharedRealmMemberships`
 * (identity), `listSharedFolder` / `readSharedFile` (file) — dispatched through
 * the in-process [JsRuntime] proxy, the same op code natives run.
 *
 * Inbound is **membership-driven, mount optional** (doc §7): [sharedWithMe]
 * lists the realms a member belongs to, [browseSharedFolder] walks a realm's
 * tree, and [readSharedFile] fetches a file's bytes **lazily on open** through
 * the realm runtime's `OnDemandResolution` (wired in [JsRuntime]; chunks AEAD'd
 * under the realm keys, GR-7 retained-key trial-decrypt across Kr rotations
 * automatic). A member puts a share in their own Files as a `Placement`
 * (`drive-shared-placements.md` §4.2, §4.5): [sharedWithMe] carries each realm's placement,
 * [memberPlacements] lists the ones Files draws, and [placeSharedFolder] / [removeSharedFolder]
 * write them through `placeSharedRealm`, the member's op (never `mountSharedRealm`, which
 * checks nothing and would re-point an owner's live folder).
 */
@JsExport
object SharedFiles {

    /**
     * The realms shared *with* this member — the "Shared with me" list. Each
     * realm's display name is its wrapper-root `SharedFile`'s name, or null if
     * that node hasn't synced in yet (the joiner just joined; the UI shows a
     * fallback label). A share whose access ended here is left out (an older Control
     * names none, and then every membership is listed).
     *
     * Each item carries the member's [InboundRealmItem.placement] in their Files, or null.
     * ⚠ When the placements could not be read, `placementKnown` is false and `placement`
     * null: that is "unknown", never "not in Files" — offering *Add* for a share already
     * added would place it twice.
     */
    fun sharedWithMe(): Promise<Array<InboundRealmItem>> =
        GlobalScope.promise {
            JsRuntime.awaitReady()
            val client = JsRuntime.tenshuClient
            val memberships = client.identityService.getSharedRealmMemberships()
                .getOrNull()
                ?.toList()
                ?: return@promise emptyArray<InboundRealmItem>()
            val ended = endedRealmIds()
            val placements = placementsByRealm()
            memberships
                .filter { it.role.get() == SharedRealmMembership.Role.MEMBER }
                .map { it.sharedRealmId.get() }
                .filter { it !in ended }
                .map { realmId ->
                    InboundRealmItem(
                        sharedRealmId = realmId,
                        name = wrapperName(realmId),
                        placement = placements?.get(realmId),
                        placementKnown = placements != null,
                    )
                }
                .toTypedArray()
        }

    /**
     * The member placements Files draws (`drive-shared-placements.md` §4.1): a placement
     * whose realm this account holds a **member**-role membership for, and whose share has
     * not ended here. An owner's placement is never in it (P-D7: the owner's folder is drawn
     * as itself).
     *
     * ⚠ Rejects when the memberships or the placements cannot be read — never an empty
     * answer, which would make every placed share vanish from Files.
     */
    fun memberPlacements(): Promise<Array<SharedFolderItem>> =
        GlobalScope.promise {
            JsRuntime.awaitReady()
            val memberships = JsRuntime.tenshuClient.identityService.getSharedRealmMemberships()
            if (memberships !is TResult.Success) error("Couldn't read shared-realm memberships")
            val memberRealms = (memberships.value?.toList() ?: emptyList())
                .filter { it.role.get() == SharedRealmMembership.Role.MEMBER }
                .map { it.sharedRealmId.get() }
                .toSet()
            if (memberRealms.isEmpty()) return@promise emptyArray<SharedFolderItem>()
            val ended = endedRealmIds()
            val placements = placementsByRealm() ?: error("Couldn't list shared-folder placements")
            placements.values
                .filter { it.sharedRealmId in memberRealms && it.sharedRealmId !in ended }
                .toTypedArray()
        }

    /**
     * Put the share [realmId] in this member's Files at `parentPath/name`, or move / rename
     * it there when it is already placed (§4.2, §4.5). Only the member's own `Placement` row
     * changes, never the realm.
     *
     * Resolves `{ ok: true }` or `{ ok: false, error: { kind: 'place', message, refusal? } }`. `refusal` names a
     * refusal the user can act on (`drive-shared-placements.md` §16): `trash`, `inside_share`, `name_taken`,
     * `bad_name`, `parent_gone` or `ended`; it is absent for any other failure, and for every failure of an older
     * runtime, whose refusals were untyped.
     */
    fun placeSharedFolder(realmId: String, parentPath: String, name: String): Promise<dynamic> =
        GlobalScope.promise {
            JsRuntime.awaitReady()
            JsRuntime.tenshuClient.syncService.placeSharedRealm(realmId, parentPath, name).fold(
                onSuccess = { okResult() },
                onFailure = { error -> placementFailure("place", error) },
            )
        }

    /**
     * Take the share [realmId] out of this member's Files, on every device of the account.
     * The share itself stays in *Shared with me*, where it can be added again.
     *
     * Resolves `{ ok: true }` or `{ ok: false, error: { kind: 'remove', message, refusal? } }`, as [placeSharedFolder].
     */
    fun removeSharedFolder(realmId: String): Promise<dynamic> =
        GlobalScope.promise {
            JsRuntime.awaitReady()
            JsRuntime.tenshuClient.syncService.placeSharedRealm(realmId, parentPath = null, name = null).fold(
                onSuccess = { okResult() },
                onFailure = { error -> placementFailure("remove", error) },
            )
        }

    /**
     * The children of folder [parentFileId] in shared realm [realmId]
     * (`SharedFile.ROOT_PARENT` / `""` = the realm root).
     */
    fun browseSharedFolder(realmId: String, parentFileId: String): Promise<Array<SharedEntryItem>> =
        GlobalScope.promise {
            JsRuntime.awaitReady()
            JsRuntime.tenshuClient.fileService.defaultFileSystem
                .listSharedFolder(realmId, parentFileId)
                .fold(
                    onSuccess = { children ->
                        (children?.toList() ?: emptyList()).mapNotNull(SharedFileRow::of)
                            .filter { it.parentFileId == parentFileId }
                            .map { row ->
                                SharedEntryItem(
                                    fileId = row.fileId,
                                    name = row.name,
                                    isFolder = row.isFolder,
                                    size = row.metadata.size?.toDouble(),
                                    modified = row.metadata.modifiedAt?.toDouble(),
                                    thumbnails = row.thumbnails.toTypedArray(),
                                )
                            }.toTypedArray()
                    },
                    onFailure = { emptyArray() },
                )
        }

    /**
     * Bytes of file [fileId] inside shared realm [realmId] — fetched lazily on open (no proactive
     * push). Wrap as a Blob on the JS side to download / preview.
     *
     * Resolves `{ ok: true, bytes }` — `bytes` null when the read produced nothing to hand back
     * (not yet available) — or `{ ok: false, error }` when the read failed.
     *
     * ⚠ Both used to be `null`, so a member opening a shared file could not be told apart from a
     * member whose read was refused — on the one path where the *other* realm's permissions are
     * the likeliest cause, and therefore the one where the reason matters most.
     */
    fun readSharedFile(realmId: String, fileId: String): Promise<dynamic> =
        GlobalScope.promise {
            JsRuntime.awaitReady()
            JsRuntime.tenshuClient.fileService.defaultFileSystem
                .readSharedFile(realmId, fileId)
                .fold(
                    onSuccess = { data -> okResult { it.bytes = (data as? TByteArray)?.get() } },
                    onFailure = { error -> failureResult("read", error.toString()) },
                )
        }

    /**
     * The stored thumbnail [thumbnailClass] (one of [SharedEntryItem.thumbnails]) of file [fileId] in shared realm
     * [realmId], fetched on demand (`drive-shared-placements.md` §11.4). Resolves as [readSharedFile] does: `bytes`
     * null while it has not arrived. ⚠ Never the file's own bytes.
     */
    fun readSharedThumbnail(realmId: String, fileId: String, thumbnailClass: String): Promise<dynamic> =
        GlobalScope.promise {
            JsRuntime.awaitReady()
            JsRuntime.tenshuClient.fileService.defaultFileSystem
                .readSharedThumbnail(realmId, fileId, thumbnailClass)
                .fold(
                    onSuccess = { data -> okResult { it.bytes = (data as? TByteArray)?.get() } },
                    onFailure = { error -> failureResult("read", error.toString()) },
                )
        }

    /**
     * Share folder [folderPath] *out* (MB-4 outbound; doc §10). Bootstraps a shared realm,
     * populates it with the folder's contents (metadata + a content fan-out into the realm's
     * content plane), and self-mounts it so it shows in [sharedFolders]. None of this touches the
     * personal folder. The returned realm id is what `Membership.grant` targets.
     *
     * Resolves `{ ok: true, item }` or `{ ok: false, error: { kind, message } }` where `kind`
     * names **which step** failed — `realm`, `share` or `mount`.
     *
     * ⚠⚠ The step matters more here than anywhere else on this surface, because this is a
     * MULTI-STEP WRITE and the steps are not undone. All four failure paths used to return the
     * same `null`, so a failure at `share` or `mount` left a shared realm created (and possibly
     * populated) on the relay while the user was told only that sharing "didn't work" — with no
     * way for them or us to know a realm was now sitting there. Naming the step does not clean
     * it up, but it stops the partial state being invisible.
     */
    private val folderShareAttempts = FolderShareAttempts()

    fun shareFolder(folderPath: String): Promise<dynamic> =
        GlobalScope.promise {
            JsRuntime.awaitReady()
            val client = JsRuntime.tenshuClient
            // shareFolderIntoRealm is Shape A (null on success) — only a Failure is an error.
            val attempt = folderShareAttempts.attempt(
                folderPath = folderPath,
                ownedRealmIds = {
                    (client.identityService.getSharedRealmMemberships() as? TResult.Success)?.value?.toList()
                        ?.filter { it.role.get() == SharedRealmMembership.Role.OWNER }
                        ?.map { it.sharedRealmId.get() }
                        ?.toSet()
                },
                createRealm = { (client.syncService.createSharedRealm().getOrNull() as? TString)?.get() },
                shareInto = { realmId ->
                    client.fileService.defaultFileSystem
                        .shareFolderIntoRealm(folderPath = folderPath, realmId = realmId) !is TResult.Failure
                },
            )
            val realmId = when (attempt) {
                FolderShareAttempts.Outcome.NoRealm ->
                    return@promise failureResult("realm", "could not create a shared realm")
                is FolderShareAttempts.Outcome.ShareFailed -> return@promise failureResult(
                    "share",
                    "realm ${attempt.realmId} was created but the folder could not be shared into it",
                )
                is FolderShareAttempts.Outcome.Shared -> attempt.realmId
            }

            val name = folderPath.substringAfterLast('/').ifEmpty { folderPath }
            val parentPath = folderPath.substringBeforeLast('/').ifEmpty { "/" }
            client.fileService.defaultFileSystem
                .mountSharedRealm(sharedRealmId = realmId, parentPath = parentPath, name = name)
                .fold(
                    onSuccess = {
                        okResult {
                            it.item = SharedFolderItem(
                                sharedRealmId = realmId,
                                name = name,
                                parentPath = parentPath,
                            )
                        }
                    },
                    onFailure = { error ->
                        failureResult(
                            "mount",
                            "realm $realmId holds the shared folder but it could not be mounted: $error",
                        )
                    },
                )
        }

    /**
     * The shared folders this owner shares *out* — `listPlacements` filtered to
     * realms they own (a joined realm's mount belongs in [sharedWithMe], not
     * here). Backs the outbound *Shared folders* listing + its Manage-access.
     */
    fun sharedFolders(): Promise<Array<SharedFolderItem>> =
        GlobalScope.promise {
            JsRuntime.awaitReady()
            val client = JsRuntime.tenshuClient
            // ⚠ A failed read REJECTS, never answers "nothing shared": Drive's Share screen
            // shares a folder it believes unshared, so an empty answer here mints a second
            // realm for an already-shared folder (drive-manage-access-ux.md §11).
            val memberships = client.identityService.getSharedRealmMemberships()
            if (memberships !is TResult.Success) error("Couldn't read shared-realm memberships")
            val ownedRealmIds = (memberships.value?.toList() ?: emptyList())
                .filter { it.role.get() == SharedRealmMembership.Role.OWNER }
                .map { it.sharedRealmId.get() }
                .toSet()
            client.fileService.defaultFileSystem.listPlacements().fold(
                onSuccess = { placements ->
                    (placements?.toList() ?: emptyList())
                        .filter { it.sharedRealmId.get() in ownedRealmIds }
                        .map { p: Placement ->
                            SharedFolderItem(
                                sharedRealmId = p.sharedRealmId.get(),
                                name = p.name.get(),
                                parentPath = p.parentPath.get(),
                            )
                        }
                        .toTypedArray()
                },
                onFailure = { error("Couldn't list shared-folder placements") },
            )
        }

    /** The realms whose share ended on this device; empty from an older Control that names none. */
    private suspend fun endedRealmIds(): Set<String> =
        (JsRuntime.tenshuClient.syncService.getEndedSharedRealms() as? TResult.Success)
            ?.value?.toList()?.map { it.get() }?.toSet().orEmpty()

    /** Every placement this account holds, by realm, or `null` when they could not be read. */
    private suspend fun placementsByRealm(): Map<String, SharedFolderItem>? {
        val result = JsRuntime.tenshuClient.fileService.defaultFileSystem.listPlacements()
        if (result !is TResult.Success) return null
        return (result.value?.toList() ?: emptyList()).associate { p: Placement ->
            p.sharedRealmId.get() to SharedFolderItem(
                sharedRealmId = p.sharedRealmId.get(),
                name = p.name.get(),
                parentPath = p.parentPath.get(),
            )
        }
    }

    private suspend fun wrapperName(realmId: String): String? =
        JsRuntime.tenshuClient.fileService.defaultFileSystem
            .listSharedFolder(realmId, SharedFile.ROOT_PARENT)
            .getOrNull()
            ?.toList()
            ?.firstNotNullOfOrNull(SharedFileRow::of)
            ?.name
}

@JsExport
class InboundRealmItem internal constructor(
    /** The shared realm's owner id — the browse key. */
    val sharedRealmId: String,
    /** The wrapper-root folder's name, or null until it syncs in. */
    val name: String?,
    /** Where this member put the share in their Files, or null when it is not there (or unknown). */
    val placement: SharedFolderItem?,
    /** Whether [placement] could be read; false means unknown, never "not in Files". */
    val placementKnown: Boolean,
)

@JsExport
class SharedEntryItem internal constructor(
    /** Location-independent identity within the realm — the browse / read key. */
    val fileId: String,
    val name: String,
    val isFolder: Boolean,
    /** Byte length; `null` for a folder, and for a file its owner has not written it on yet. */
    val size: Double?,
    /** The file's own "Modified" date in epoch millis; `null` as [size] is. */
    val modified: Double?,
    /** The thumbnail classes its owner placed in the realm, smallest first (`drive-shared-placements.md` §11.3). */
    val thumbnails: Array<String>,
)

/** A placement: an owner's shared folder ([SharedFiles.sharedFolders]) or a member's ([SharedFiles.memberPlacements]). */
@JsExport
class SharedFolderItem internal constructor(
    /** The shared realm's owner id — the `Membership.grant` target + browse key. */
    val sharedRealmId: String,
    val name: String,
    /** The personal folder the placement sits in (`/` = the top level of Files). */
    val parentPath: String,
)

/** A `placeSharedRealm` failure, with its typed refusal named when it has one (`drive-shared-placements.md` §16). */
private fun placementFailure(kind: String, error: org.tenshu.core.TError): dynamic {
    val result = failureResult(kind, error.toString())
    org.tenshu.sync.PlaceSharedRealm.Refusal.of(error)?.let { result.error.refusal = it.name.lowercase() }
    return result
}
