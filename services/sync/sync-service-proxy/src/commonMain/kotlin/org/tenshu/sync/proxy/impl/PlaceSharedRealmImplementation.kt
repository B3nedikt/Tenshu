package org.tenshu.sync.proxy.impl

import kotlinx.coroutines.sync.withLock
import org.tenshu.core.Data
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TString
import org.tenshu.core.TenshuException
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.File
import org.tenshu.core.file.FileService
import org.tenshu.core.file.Folder
import org.tenshu.core.file.TRASH_ROOT
import org.tenshu.core.file.placement.Placement
import org.tenshu.identity.OwnedRealmMaster
import org.tenshu.identity.SharedRealmMembership
import org.tenshu.sync.PlaceSharedRealm
import org.tenshu.sync.common.TombstoneEmitter
import org.tenshu.sync.proxy.RealmRegistry
import org.tenshu.sync.proxy.SharedRealmGrantException

/**
 * [PlaceSharedRealm]: a member adds a share to their Drive, moves it, or takes it out (`drive-shared-placements.md`
 * §4.5). A refusal the user can act on is a [PlaceSharedRealm.Refusal] the app words; an owned realm or one with no
 * member's membership is a caller's defect, never offered by Drive, and stays an untyped failure.
 *
 * ⚠⚠ Refuses an owned realm first: an owner's placement is the path its live folder publishes from, and moving it
 * would publish whatever sits at the new path to every member. That case belongs to `moveFile`'s
 * `followSharedRoots`, which moves the folder with it.
 *
 * ⚠ A removal emits a tombstone, unlike the end of a share (`SharedRealmEnder`, which every device observes for
 * itself): here only this device knows the user took it out, and the account's other devices must follow.
 */
internal class PlaceSharedRealmImplementation(
    private val realmRegistry: RealmRegistry,
    private val tombstoneEmitter: () -> TombstoneEmitter?,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val realmId = (params?.get(PlaceSharedRealm.Params.REALM_ID) as? TString)?.get()
            ?: error("PlaceSharedRealm requires realmId")
        val parentPath = (params[PlaceSharedRealm.Params.PARENT_PATH] as? TString)?.get()
        val name = (params[PlaceSharedRealm.Params.NAME] as? TString)?.get()
        if ((parentPath == null) != (name == null)) error("PlaceSharedRealm takes a parentPath and a name together")

        realmRegistry.grantOps.withLock {
            refuseUnlessMemberRealm(sessionContext, realmId)
            if (parentPath == null || name == null) remove(sessionContext, realmId)
            else place(sessionContext, realmId, normalise(parentPath), name)
        }
        return null as T
    }

    private fun refuseUnlessMemberRealm(sessionContext: SessionContext, realmId: String) {
        val owned = sessionContext.database.getData(
            DataId.StringDataId.create(sessionContext.context, OwnedRealmMaster.ID, realmId),
        ) != null
        if (owned) throw SharedRealmGrantException("this folder is one you share; move the folder itself instead")
        val membership = sessionContext.database.getData(
            DataId.StringDataId.create(sessionContext.context, SharedRealmMembership.ID, realmId),
        ) as? SharedRealmMembership
        if (membership?.role?.get() != SharedRealmMembership.Role.MEMBER) {
            throw SharedRealmGrantException("this folder is not one shared with you")
        }
        if (realmRegistry.isEnded(realmId)) throw refusal(sessionContext, PlaceSharedRealm.Refusal.Kind.ENDED)
    }

    private fun refusal(sessionContext: SessionContext, kind: PlaceSharedRealm.Refusal.Kind): TenshuException {
        val (name, reason) = PlaceSharedRealm.Refusal.carrier(kind)
        return TenshuException(InvalidParameter.create(sessionContext.context, name = name, reason = reason))
    }

    private fun place(sessionContext: SessionContext, realmId: String, parentPath: String, name: String) {
        if (name.isBlank() || '/' in name || name == "." || name == "..") {
            throw refusal(sessionContext, PlaceSharedRealm.Refusal.Kind.BAD_NAME)
        }
        if (parentPath == TRASH_ROOT || parentPath.startsWith("$TRASH_ROOT/")) {
            throw refusal(sessionContext, PlaceSharedRealm.Refusal.Kind.TRASH)
        }
        // ⚠ Never inside a placement (its tree is the realm's, not the personal one) nor inside a folder this account
        // shares (the reconciler would publish the placement's folder into that share as an empty folder) (§4.2).
        placements(sessionContext)
            .filter { it.sharedRealmId.get() != realmId }
            .forEach { other ->
                val otherPath = join(other.parentPath.get(), other.name.get())
                if (parentPath == otherPath || parentPath.startsWith("$otherPath/")) {
                    throw refusal(sessionContext, PlaceSharedRealm.Refusal.Kind.INSIDE_SHARE)
                }
                if (join(parentPath, name) == otherPath) {
                    throw refusal(sessionContext, PlaceSharedRealm.Refusal.Kind.NAME_TAKEN)
                }
            }
        if (parentPath != "/" && personalFile(sessionContext, parentPath) !is Folder) {
            throw refusal(sessionContext, PlaceSharedRealm.Refusal.Kind.PARENT_GONE)
        }
        // ⚠ `followSharedRoots` matches placements by path, so a personal entry at the same path would drag this
        // placement along when it moves (§4.8, §8 Q1): the caller picks a free name first.
        if (personalFile(sessionContext, join(parentPath, name)) != null) {
            throw refusal(sessionContext, PlaceSharedRealm.Refusal.Kind.NAME_TAKEN)
        }
        sessionContext.saveData(
            Entity.create<Placement>(
                context = sessionContext.context,
                composite = Placement.create(
                    context = sessionContext.context,
                    sharedRealmId = realmId,
                    parentPath = parentPath,
                    name = name,
                ),
            ),
        )
    }

    private fun remove(sessionContext: SessionContext, realmId: String) {
        val id = DataId.StringDataId.create(sessionContext.context, Placement.ID, realmId)
        if (sessionContext.database.getData(id) == null) return
        tombstoneEmitter()?.emit(id, Placement.ID)
        sessionContext.deleteData(id)
    }

    private fun placements(sessionContext: SessionContext): List<Placement> = sessionContext.database
        .getArrayData(sessionContext.relationReference(FileService.Relations.PLACEMENTS))
        ?.toList().orEmpty().filterIsInstance<Placement>()

    private fun personalFile(sessionContext: SessionContext, path: String): Data? =
        sessionContext.database.getData(DataId.StringDataId.create(sessionContext.context, File.ID, path))

    private fun normalise(path: String): String = "/" + path.trim('/').trim()

    private fun join(parent: String, name: String): String = if (parent == "/") "/$name" else "$parent/$name"
}
