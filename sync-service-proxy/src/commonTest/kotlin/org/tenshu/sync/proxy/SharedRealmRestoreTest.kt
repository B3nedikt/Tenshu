package org.tenshu.sync.proxy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.GenericError
import org.tenshu.core.TResult
import org.tenshu.core.common.SyntheticTestData
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.common.util.sha256
import org.tenshu.core.common.util.toHexLower
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.identity.MemberAuthorityKey
import org.tenshu.identity.RetainedRealmKey
import org.tenshu.identity.SharedRealmMembership
import org.tenshu.identity.common.identityServiceCommonModule
import org.tenshu.sync.ChangesResponse
import org.tenshu.sync.GetChanges
import org.tenshu.core.common.content.ContentEdge
import org.tenshu.sync.GetTombstones
import org.tenshu.sync.SignedHlcTip
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.TombstonesResponse
import org.tenshu.sync.common.MemberDeviceBinding
import org.tenshu.sync.common.MembershipCapability
import org.tenshu.sync.common.SyncManager
import org.tenshu.sync.common.SyncRelay
import org.tenshu.sync.common.syncServiceCommonModule
import org.tenshu.sync.common.toStoredBytes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A shared realm comes back after a restart, under the device identity the relay already knows.
 *
 * The registry is in memory and used to be filled only by a create, an accept or a membership save.
 * After a restart a member's reads then fell through to their **personal** relay and answered 404.
 * "Restart" here is a second runtime over the same store and the same secure storage.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SharedRealmRestoreTest {

    private val phrase = "personal phrase placeholder words go here now"

    private class RecordingRelay(
        private val inner: MockSyncRelay,
        private val attempts: MutableList<String>,
        private val refuse: () -> Boolean,
        private val context: org.tenshu.core.core.TContext,
        private val refusePull: () -> Boolean = { false },
        private val pushes: MutableList<String> = mutableListOf(),
    ) : SyncRelay by inner {
        override suspend fun getChanges(sinceTimestamp: Long, tip: SignedHlcTip): TResult<ChangesResponse> =
            if (refusePull()) {
                TResult.Failure.create(context, GenericError.create(context, UNAUTHORIZED_REJECTION_MARKER))
            } else {
                inner.getChanges(sinceTimestamp, tip)
            }

        override suspend fun pushBlock(block: SyncBlock, edges: List<ContentEdge>): TResult<Data?> {
            pushes += block.blockId.get()
            return inner.pushBlock(block, edges)
        }

        // ⚠ The shared drain pushes through `pushEdged` (a revive can follow a `content_freed`), so it counts too.
        override suspend fun pushEdged(
            block: SyncBlock,
            edges: List<ContentEdge>,
            revive: List<org.tenshu.sync.common.RevivedContent>,
        ): org.tenshu.sync.common.PushOutcome {
            pushes += block.blockId.get()
            return inner.pushEdged(block, edges, revive)
        }

        override suspend fun admitMember(
            realmId: String,
            capability: MembershipCapability,
            binding: MemberDeviceBinding,
            admittedAtHlc: String?,
        ): TResult<Data?> {
            attempts += binding.deviceId
            return if (refuse()) {
                TResult.Failure.create(context, GenericError.create(context, "refused"))
            } else {
                TResult.Success.create<Data?>(context = context, value = null)
            }
        }
    }

    private inner class Fixture(scope: CoroutineScope) {
        val storage = InMemorySecureStorageDelegate()
        val proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry(), coroutineScope = scope).apply {
            schemaRegistry.registerConfig(syncServiceCommonModule)
            schemaRegistry.registerConfig(identityServiceCommonModule)
            additionalImplementations[GetChanges.ID] = emptyChanges()
            additionalImplementations[GetTombstones.ID] = emptyTombstones()
        }
        val crypto: SyncCryptoManager = proxy.tContext.syncCryptoManager()
        val admissions = mutableListOf<String>()
        var refuseAdmission = false
        var locked = false
        var refusePull = false
        val pushes = mutableListOf<String>()
        var a13Reads = 0

        lateinit var manager: SyncManagerImpl
        lateinit var components: SyncProxyComponents
        val registry: RealmRegistry get() = components.realmRegistry

        fun start(firstRun: Boolean = false) {
            val real = SyncManagerImpl(cryptoManager = crypto, storageDelegate = storage, context = proxy.tContext)
            if (firstRun) real.initialize(phrase)
            manager = real
            val lockable = object : SyncManager by real {
                override fun getRealmEncryptionKeyPair(): SyncCryptoManager.KeyPair? {
                    a13Reads++
                    return if (locked) null else real.getRealmEncryptionKeyPair()
                }
            }
            components = proxy.executionContext.initSyncService(
                syncManager = lockable,
                cryptoManager = crypto,
                grantedRelayFactory = { _ ->
                    RecordingRelay(
                        MockSyncRelay(proxy.tContext, simulateLatency = false),
                        admissions,
                        { refuseAdmission },
                        proxy.tContext,
                        { refusePull },
                        pushes,
                    )
                },
                startBackgroundLoops = false,
                platformScheduler = NoOpPlatformScheduler,
            )
        }

        /** The rows a member's device holds once it has joined, arriving the way sync delivers them. */
        fun joinAsMember(realmId: String) {
            val kr = crypto.generateSharedRealmMasterKey()
            val a13 = crypto.deriveRealmEncryptionKeyPair(phrase)
            val authority = crypto.generateDeviceSigningKeyPair()
            val capability = MembershipCapability(realmId, authority.publicKey, 1L, 1L, ByteArray(64) { 1 })
            proxy.executionContext.saveData(
                MemberAuthorityKey.create(
                    context = proxy.tContext,
                    sharedRealmId = realmId,
                    publicKey = authority.publicKey,
                    privateKey = authority.privateKey,
                    capability = capability.toStoredBytes(),
                ),
                origin = WriteOrigin.SYNC_INGEST,
            )
            proxy.executionContext.saveData(
                SharedRealmMembership.create(
                    context = proxy.tContext,
                    sharedRealmId = realmId,
                    wrappedMasterKey = crypto.wrapKeyForIdentity(kr, a13.publicKey),
                    role = SharedRealmMembership.Role.MEMBER,
                ),
                origin = WriteOrigin.SYNC_INGEST,
            )
        }

        fun deviceIdIn(realmId: String): String? = registry.runtimeFor(realmId)?.context?.deviceId
    }

    private fun TestScope.fixture() = Fixture(backgroundScope).apply { start(firstRun = true) }

    @Test
    fun aMemberComesBackAfterARestartAsTheSameDevice() = runTest {
        val f = fixture()
        f.joinAsMember("realm-1")
        runCurrent()
        val deviceId = assertNotNull(f.deviceIdIn("realm-1"))
        assertEquals(listOf(deviceId), f.admissions, "control: the join admitted this device once")

        f.start()
        runCurrent()

        assertEquals(deviceId, f.deviceIdIn("realm-1"), "the relay already knows this id")
        assertEquals(listOf(deviceId), f.admissions, "a restart adds no device at the relay")
        assertNotNull(f.registry.runtimeFor("realm-1")?.relay, "the realm can reach its own relay")
    }

    @Test
    fun anAdmissionThatFailedIsRetriedAfterARestartAndThenLeftAlone() = runTest {
        val f = fixture()
        f.refuseAdmission = true
        f.joinAsMember("realm-1")
        runCurrent()
        val deviceId = assertNotNull(f.deviceIdIn("realm-1"))
        val attemptsWhileRefused = f.admissions.size

        f.refuseAdmission = false
        f.start()
        runCurrent()
        assertEquals(deviceId, f.deviceIdIn("realm-1"))
        assertEquals(attemptsWhileRefused + 1, f.admissions.size, "the owed admission is sent")

        f.start()
        runCurrent()
        assertEquals(attemptsWhileRefused + 1, f.admissions.size, "and not sent again once it landed")
    }

    @Test
    fun anOwnerComesBackAfterARestartAsTheSameDeviceWithItsMaster() = runTest {
        val f = fixture()
        val created = SharedRealmBootstrapper(
            executionContext = f.proxy.executionContext,
            syncManager = f.manager,
            cryptoManager = f.crypto,
            relay = MockSyncRelay(f.proxy.tContext, simulateLatency = false),
            realmRegistry = f.registry,
        ).createSharedRealm()
        runCurrent()

        f.start()
        runCurrent()

        val restored = assertNotNull(f.registry.runtimeFor(created.ownerId)?.context)
        assertEquals(created.deviceId, restored.deviceId)
        assertEquals(created.derivedKeys, restored.derivedKeys)
        assertContentEquals(created.masterKeyPair?.publicKey, restored.masterKeyPair?.publicKey)
    }

    @Test
    fun aDeviceStartedLockedRestoresOnceItIsUnlocked() = runTest {
        val f = fixture()
        f.joinAsMember("realm-1")
        runCurrent()
        val deviceId = f.deviceIdIn("realm-1")

        f.locked = true
        f.start()
        runCurrent()
        assertFalse(f.registry.isRegistered("realm-1"), "no key can open the realm yet")

        f.locked = false
        f.registry.restoreMissingRealms()
        runCurrent()

        assertEquals(deviceId, f.deviceIdIn("realm-1"))
    }

    @Test
    fun aMembershipWrappedToSomeoneElseIsNotRestored() = runTest {
        val f = fixture()
        val other = f.crypto.deriveRealmEncryptionKeyPair("a different member's recovery phrase")
        f.proxy.executionContext.saveData(
            SharedRealmMembership.create(
                context = f.proxy.tContext,
                sharedRealmId = "not-for-us",
                wrappedMasterKey = f.crypto.wrapKeyForIdentity(f.crypto.generateSharedRealmMasterKey(), other.publicKey),
                role = SharedRealmMembership.Role.MEMBER,
            ),
            origin = WriteOrigin.SYNC_INGEST,
        )

        f.start()
        runCurrent()

        assertFalse(f.registry.isRegistered("not-for-us"))
        assertNull(f.manager.realmDeviceKey("not-for-us"), "and no key is minted for it")
    }

    @Test
    fun nothingIsRestoredWhileTheDeviceIsBeingForgotten() = runTest {
        val f = fixture()
        f.joinAsMember("realm-1")
        runCurrent()
        f.registry.unregister("realm-1")

        f.registry.whileForgetting {
            f.registry.restoreMissingRealms()
            assertFalse(f.registry.isRegistered("realm-1"))
        }
        runCurrent()

        assertFalse(f.registry.isRegistered("realm-1"))
    }

    @Test
    fun forgettingTheDeviceForgetsItsRealmKeys() = runTest {
        val f = fixture()
        f.joinAsMember("realm-1")
        runCurrent()
        assertNotNull(f.manager.realmDeviceKey("realm-1"), "control: the join stored a key")

        f.manager.forgetThisDevice()

        assertNull(f.manager.realmDeviceKey("realm-1"))
        val reopened = SyncManagerImpl(cryptoManager = f.crypto, storageDelegate = f.storage, context = f.proxy.tContext)
        assertNull(reopened.realmDeviceKey("realm-1"), "nothing is left at rest")
    }

    @Test
    fun aRefusedMemberCanAskToBeAdmittedAgain() = runTest {
        val f = fixture()
        f.joinAsMember("realm-1")
        runCurrent()
        val deviceId = assertNotNull(f.deviceIdIn("realm-1"))
        f.start()
        runCurrent()
        val before = f.admissions.size

        f.registry.readmitMember("realm-1")
        runCurrent()

        assertEquals(before + 1, f.admissions.size)
        assertEquals(deviceId, f.admissions.last(), "under the same key, so nothing new is registered")
    }

    @Test
    fun aLateAdmissionReplyCannotBringAKeyBackAfterAForget() = runTest {
        val f = fixture()
        val key = f.crypto.generateDeviceSigningKeyPair()
        f.manager.storeRealmDeviceKey("realm-1", key, admitted = false)

        f.manager.forgetThisDevice()
        f.manager.markRealmDeviceKeyAdmitted("realm-1", key.publicKey)

        assertNull(f.manager.realmDeviceKey("realm-1"))
    }

    @Test
    fun aWriteFromBeforeAForgetCannotRestoreItsKeys() = runTest {
        val f = fixture()
        f.manager.storeRealmDeviceKey("realm-1", f.crypto.generateDeviceSigningKeyPair(), admitted = true)
        val blobBeforeForget = assertNotNull(f.storage.getSecret(SyncManagerImpl.Keys.REALM_DEVICE_KEYS))

        f.manager.forgetThisDevice()
        f.storage.storeSecret(SyncManagerImpl.Keys.REALM_DEVICE_KEYS, blobBeforeForget)

        assertNull(f.manager.realmDeviceKey("realm-1"), "a key belongs to the identity that minted it")
    }

    @Test
    fun joiningAnotherPersonalRealmLeavesTheOldKeysBehind() = runTest {
        val f = fixture()
        f.manager.storeRealmDeviceKey("realm-1", f.crypto.generateDeviceSigningKeyPair(), admitted = true)

        f.manager.discardSupersededRealm()

        assertNull(f.manager.realmDeviceKey("realm-1"))
    }

    @Test
    fun twoCallersEndUpOnOneMintedKey() = runTest {
        val f = fixture()
        val first = f.crypto.generateDeviceSigningKeyPair()
        val second = f.crypto.generateDeviceSigningKeyPair()

        val a = f.manager.getOrStoreRealmDeviceKey("realm-1") { first }
        val b = f.manager.getOrStoreRealmDeviceKey("realm-1") { second }

        assertContentEquals(first.publicKey, a.keyPair.publicKey)
        assertContentEquals(first.publicKey, b.keyPair.publicKey)
    }

    @Test
    fun aRealmWhoseStoredKeyWasRetiredWaitsForItsNewKey() = runTest {
        val f = fixture()
        f.joinAsMember("realm-1")
        runCurrent()
        val membership = f.proxy.executionContext.database.getData(
            DataId.StringDataId.create(f.proxy.tContext, SharedRealmMembership.ID, "realm-1"),
        ) as SharedRealmMembership
        val wrapped = membership.wrappedMasterKey.get()
        f.proxy.executionContext.saveData(
            RetainedRealmKey.create(
                context = f.proxy.tContext,
                sharedRealmId = "realm-1",
                keyId = sha256(wrapped).toHexLower(),
                wrappedMasterKey = wrapped,
                retiredAt = 1L,
            ),
            origin = WriteOrigin.SYNC_INGEST,
        )

        f.start()
        runCurrent()

        assertFalse(f.registry.isRegistered("realm-1"), "it must not seal new content under a retired key")
    }

    @Test
    fun aTickWithNothingMissingDoesNotDeriveTheRealmKey() = runTest {
        val f = fixture()
        f.joinAsMember("realm-1")
        runCurrent()
        val reads = f.a13Reads

        repeat(3) { f.registry.restoreMissingRealms() }

        assertEquals(reads, f.a13Reads)
    }

    @Test
    fun aRealmThatRefusedThisDeviceIsNotPushedToDuringItsBackoff() = runTest {
        val f = fixture()
        f.joinAsMember("realm-1")
        runCurrent()
        f.refusePull = true
        f.components.scheduler.pullSharedRealms()
        f.proxy.executionContext.saveData(
            Entity.create<SyntheticTestData>(
                context = f.proxy.tContext,
                composite = SyntheticTestData.Factory.create(f.proxy.tContext, name = "realm-1::row", value = 1L),
                properties = emptyMap(),
            ),
        )
        runCurrent()

        f.components.scheduler.drainSharedRealms()
        assertTrue(f.pushes.isEmpty(), "a doomed push per tick is what the backoff exists to stop")

        f.components.scheduler.resetSharedRealmBackoffForTest("realm-1")
        f.components.scheduler.drainSharedRealms()
        assertEquals(1, f.pushes.size, "control: the block was queued, and goes once the backoff ends")
    }

    @Test
    fun realmDeviceKeysSurviveANewInstanceAndStayApart() = runTest {
        val f = fixture()
        val first = f.crypto.generateDeviceSigningKeyPair()
        val second = f.crypto.generateDeviceSigningKeyPair()
        f.manager.storeRealmDeviceKey("realm-a", first, admitted = false)
        f.manager.storeRealmDeviceKey("realm-b", second, admitted = true)
        f.manager.storeRealmDeviceKey("realm-a", first, admitted = true)

        val reopened = SyncManagerImpl(cryptoManager = f.crypto, storageDelegate = f.storage, context = f.proxy.tContext)

        val a = assertNotNull(reopened.realmDeviceKey("realm-a"))
        val b = assertNotNull(reopened.realmDeviceKey("realm-b"))
        assertContentEquals(first.privateKey, a.keyPair.privateKey)
        assertContentEquals(second.publicKey, b.keyPair.publicKey)
        assertTrue(a.admitted && b.admitted)
        assertNull(reopened.realmDeviceKey("realm-c"))
    }

    private fun emptyChanges() = object : SyncOperationImplementation {
        override fun <T : Data?> execute(
            executionContext: ExecutionContext,
            operationContext: OperationContext?,
            implementationFactory: OperationImplementationFactory,
            caller: Any?,
            params: Map<String, Data>?,
        ): T {
            @Suppress("UNCHECKED_CAST")
            return ChangesResponse.create(executionContext.context, emptyList(), emptyList(), 0L) as T
        }
    }

    private fun emptyTombstones() = object : SyncOperationImplementation {
        override fun <T : Data?> execute(
            executionContext: ExecutionContext,
            operationContext: OperationContext?,
            implementationFactory: OperationImplementationFactory,
            caller: Any?,
            params: Map<String, Data>?,
        ): T {
            @Suppress("UNCHECKED_CAST")
            return TombstonesResponse.create(executionContext.context, emptyList(), 0L) as T
        }
    }
}
