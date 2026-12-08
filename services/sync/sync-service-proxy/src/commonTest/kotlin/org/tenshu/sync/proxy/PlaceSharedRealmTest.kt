package org.tenshu.sync.proxy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TenshuException
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.relation.installRelationMaintainer
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.File
import org.tenshu.core.file.Folder
import org.tenshu.core.file.placement.Placement
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.core.toTString
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.identity.EndedShare
import org.tenshu.identity.MemberAuthorityKey
import org.tenshu.identity.OwnedRealmMaster
import org.tenshu.identity.SharedRealmMembership
import org.tenshu.identity.common.identityServiceCommonModule
import org.tenshu.sync.PlaceSharedRealm
import org.tenshu.sync.PlaceSharedRealm.Refusal.Kind
import org.tenshu.sync.common.TombstoneEmitter
import org.tenshu.sync.common.syncServiceCommonModule
import org.tenshu.sync.proxy.impl.PlaceSharedRealmImplementation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * `placeSharedRealm` (`drive-shared-placements.md` §4.5): a member's own placement, and every refusal that keeps it
 * from reaching an owner's live folder or a place the personal tree cannot hold.
 */
class PlaceSharedRealmTest {

    private class Emitted : TombstoneEmitter {
        val ids = mutableListOf<DataId>()
        override fun emit(targetEntityIdHash: String, targetEntityType: String, revokedDeviceId: String?): String? =
            error("hash form")

        override fun emit(targetEntityId: DataId, targetEntityType: String, revokedDeviceId: String?): String? {
            ids += targetEntityId
            return "block"
        }
    }

    private class Fixture(scope: CoroutineScope) {
        val proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry(), coroutineScope = scope).apply {
            schemaRegistry.registerConfig(syncServiceCommonModule)
            schemaRegistry.registerConfig(fileServiceCommonModule)
            schemaRegistry.registerConfig(identityServiceCommonModule)
            sessionContext.installRelationMaintainer()
        }
        val ctx get() = proxy.sessionContext
        val crypto = proxy.tContext.syncCryptoManager()
        val manager = SyncManagerImpl(crypto, InMemorySecureStorageDelegate(), proxy.tContext).apply {
            initialize("personal phrase placeholder words go here now")
        }
        val registry = RealmRegistry(manager)
        val emitted = Emitted()
        val ender = SharedRealmEnder(
            ctx, manager, crypto, registry, MockSyncRelay(proxy.tContext, simulateLatency = false),
            InMemoryFileDatabase(), scope, { 0L },
        ).also { registry.sharedRealmEnder = it }

        fun membership(realm: String, role: String = SharedRealmMembership.Role.MEMBER) = ctx.saveData(
            SharedRealmMembership.create(proxy.tContext, realm, byteArrayOf(1, 2, 3), role),
            origin = WriteOrigin.SYNC_INGEST,
        )

        fun folder(path: String) = ctx.saveData(
            Entity.create<Folder>(proxy.tContext, Folder.create(proxy.tContext, path, emptyList())),
        )

        fun ownerPlacement(realm: String, parent: String, name: String) {
            ctx.saveData(OwnedRealmMaster.create(proxy.tContext, realm, ByteArray(32), ByteArray(64)))
            membership(realm, SharedRealmMembership.Role.OWNER)
            ctx.saveData(Entity.create<Placement>(proxy.tContext, Placement.create(proxy.tContext, realm, parent, name)))
        }

        fun placement(realm: String): Placement? = ctx.database.getData(
            DataId.StringDataId.create(proxy.tContext, Placement.ID, realm),
        ) as? Placement

        suspend fun place(realm: String, parent: String?, name: String?) =
            PlaceSharedRealmImplementation(registry) { emitted }.execute<Data?>(
                sessionContext = ctx,
                operationContext = null,
                implementationFactory = { null },
                caller = null,
                params = buildMap {
                    put(PlaceSharedRealm.Params.REALM_ID, realm.toTString(proxy.tContext))
                    if (parent != null) put(PlaceSharedRealm.Params.PARENT_PATH, parent.toTString(proxy.tContext))
                    if (name != null) put(PlaceSharedRealm.Params.NAME, name.toTString(proxy.tContext))
                },
            )
    }

    @Test
    fun aMember_placesMovesAndRemovesTheirShare() = runTest {
        val f = Fixture(backgroundScope)
        f.membership("realm-a")
        f.folder("/Work")

        f.place("realm-a", "/", "Trip")
        assertEquals("/" to "Trip", f.placement("realm-a")!!.let { it.parentPath.get() to it.name.get() })

        f.place("realm-a", "/Work/", "Trip 2026")
        assertEquals("/Work" to "Trip 2026", f.placement("realm-a")!!.let { it.parentPath.get() to it.name.get() })

        f.place("realm-a", null, null)
        assertNull(f.placement("realm-a"))
        assertEquals(1, f.emitted.ids.size, "the removal reaches the account's other devices")
    }

    @Test
    fun anOwnedRealm_isRefused_soTheLiveFolderNeverMoves() = runTest {
        val f = Fixture(backgroundScope)
        f.ownerPlacement("realm-o", "/", "Holiday")

        assertFailsWith<SharedRealmGrantException> { f.place("realm-o", "/", "Elsewhere") }
        assertFailsWith<SharedRealmGrantException> { f.place("realm-o", null, null) }
        assertEquals("Holiday", f.placement("realm-o")!!.name.get())
    }

    @Test
    fun noMemberMembership_isRefused() = runTest {
        val f = Fixture(backgroundScope)
        assertFailsWith<SharedRealmGrantException> { f.place("realm-x", "/", "Trip") }
        assertNull(f.placement("realm-x"))
    }

    @Test
    fun anEndedShare_isRefused() = runTest {
        val f = Fixture(backgroundScope)
        f.membership("realm-a")
        val key = ByteArray(32) { 4 }
        f.ctx.saveData(
            MemberAuthorityKey.create(f.proxy.tContext, "realm-a", key, ByteArray(32) { 9 }, ByteArray(80)),
            origin = WriteOrigin.SYNC_INGEST,
        )
        f.ctx.saveData(
            EndedShare.create(
                f.proxy.tContext, "realm-a", "Trip", EndedShare.Reason.REMOVED, 1L, key, 1L,
                learnedFromRecord = true, cleanedUp = true,
            ),
        )

        assertRefused(PlaceSharedRealm.Refusal.Kind.ENDED) { f.place("realm-a", "/", "Trip") }
    }

    @Test
    fun targetsTheTreeCannotHold_areRefused() = runTest {
        val f = Fixture(backgroundScope)
        f.membership("realm-a")
        f.membership("realm-b")
        f.ownerPlacement("realm-o", "/", "Holiday")
        f.folder("/Holiday")
        f.folder("/Notes")
        f.ctx.saveData(Entity.create<File>(f.proxy.tContext, File.create(f.proxy.tContext, "/notes.txt")))
        f.place("realm-b", "/", "Other")

        val refused = listOf(
            Triple("/Trash", "Trip", Kind.TRASH),
            Triple("/Trash/old", "Trip", Kind.TRASH),
            Triple("/Holiday", "Trip", Kind.INSIDE_SHARE), // inside a folder this account shares
            Triple("/Other", "Trip", Kind.INSIDE_SHARE), // inside another placement
            Triple("/", "Other", Kind.NAME_TAKEN), // another placement's own path
            Triple("/", "Notes", Kind.NAME_TAKEN), // a personal folder already there
            Triple("/Missing", "Trip", Kind.PARENT_GONE), // a parent that is not there
            Triple("/notes.txt", "Trip", Kind.PARENT_GONE), // a parent that is a file
            Triple("/", "a/b", Kind.BAD_NAME),
            Triple("/", " ", Kind.BAD_NAME),
        )
        refused.forEach { (parent, name, kind) ->
            assertRefused(kind, "$parent + $name") { f.place("realm-a", parent, name) }
        }
        assertNull(f.placement("realm-a"))
        assertNotNull(f.placement("realm-b"))
    }

    @Test
    fun eachRefusalReadsBackAsItsOwnKind_andNothingElseDoes() = runTest {
        val ctx = Fixture(backgroundScope).proxy.tContext
        PlaceSharedRealm.Refusal.Kind.entries.forEach { kind ->
            val (name, reason) = PlaceSharedRealm.Refusal.carrier(kind)
            assertEquals(kind, PlaceSharedRealm.Refusal.of(InvalidParameter.create(ctx, name, reason)))
        }
        assertEquals(PlaceSharedRealm.Refusal.Kind.entries.size, PlaceSharedRealm.Refusal.Kind.entries.map { PlaceSharedRealm.Refusal.carrier(it) }.toSet().size)
        assertNull(PlaceSharedRealm.Refusal.of(InvalidParameter.create(ctx, PlaceSharedRealm.Params.NAME, InvalidParameter.Reasons.EMPTY)))
    }

    private suspend fun assertRefused(kind: PlaceSharedRealm.Refusal.Kind, message: String? = null, block: suspend () -> Unit) {
        val e = assertFailsWith<TenshuException>(message) { block() }
        assertEquals(kind, PlaceSharedRealm.Refusal.of(e.error), message)
    }
}
