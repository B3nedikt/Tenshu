package org.tenshu.sync.proxy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.GenericError
import org.tenshu.core.TenshuException
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.content.ContentEdge
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.entity.DataId
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.core.toTString
import org.tenshu.identity.Entitlement
import org.tenshu.identity.common.identityServiceCommonModule
import org.tenshu.sync.ChangesResponse
import org.tenshu.sync.GetChanges
import org.tenshu.sync.GetTombstones
import org.tenshu.sync.SignedHlcTip
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.TombstonesResponse
import org.tenshu.sync.common.PushOutcome
import org.tenshu.sync.common.RealmContext
import org.tenshu.sync.common.RevivedContent
import org.tenshu.sync.common.SyncRelay
import org.tenshu.sync.common.syncServiceCommonModule
import org.tenshu.sync.proxy.RealmRegistry.Companion.NAMESPACE_SEP
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** How `SyncScheduler.drainSharedRealms` paces a shared realm whose pushes the relay refuses for entitlement. */
class SharedRealmPushHoldTest {

    private class RefusingRelay(private val proxy: TestProxy, val delegate: MockSyncRelay) : SyncRelay by delegate {
        var refusal: String? = null
        var pushes = 0
        var pulls = 0

        override suspend fun pushEdged(
            block: SyncBlock,
            edges: List<ContentEdge>,
            revive: List<RevivedContent>,
        ): PushOutcome {
            pushes++
            return refusal?.let { PushOutcome.Failed(GenericError.create(proxy.tContext, it)) }
                ?: delegate.pushEdged(block, edges, revive)
        }

        override suspend fun getChanges(sinceTimestamp: Long, tip: SignedHlcTip) =
            delegate.getChanges(sinceTimestamp, tip).also { pulls++ }
    }

    private inner class Fixture(scope: CoroutineScope) {
        val proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry(), coroutineScope = scope)
        var now = 1_000_000L
        var personalRelayUp = true
        private val crypto = proxy.tContext.syncCryptoManager()
        private val syncManager = SyncManagerImpl(crypto, InMemorySecureStorageDelegate(), proxy.tContext)
        val components: SyncProxyComponents

        init {
            proxy.schemaRegistry.registerConfig(syncServiceCommonModule)
            proxy.schemaRegistry.registerConfig(identityServiceCommonModule)
            proxy.additionalImplementations[GetChanges.ID] = serving {
                ChangesResponse.create(proxy.tContext, emptyList(), emptyList(), 0L)
            }
            proxy.additionalImplementations[GetTombstones.ID] = serving {
                TombstonesResponse.create(proxy.tContext, emptyList(), 0L)
            }
            syncManager.initialize("personal phrase placeholder words go here now")
            components = proxy.sessionContext.initSyncService(
                syncManager,
                crypto,
                startBackgroundLoops = false,
                platformScheduler = NoOpPlatformScheduler,
                nowMs = { now },
            )
        }

        private fun serving(answer: () -> Data) = object : SyncOperationImplementation {
            override fun <T : Data?> execute(
                sessionContext: SessionContext,
                operationContext: OperationContext?,
                implementationFactory: OperationImplementationFactory,
                caller: Any?,
                params: Map<String, Data>?,
            ): T {
                if (!personalRelayUp) throw TenshuException(GenericError.create(proxy.tContext, "offline"))
                @Suppress("UNCHECKED_CAST")
                return answer() as T
            }
        }

        fun realm(id: String) = RefusingRelay(proxy, MockSyncRelay(proxy.tContext)).also { relay ->
            components.realmRegistry.register(
                RealmContext(
                    ownerId = id,
                    deviceId = "$id-device",
                    derivedKeys = SyncCryptoManager.DerivedKeys(ByteArray(32) { 0x33 }, ByteArray(32) { 0x44 }),
                    deviceSigningKeyPair = crypto.generateDeviceSigningKeyPair(),
                    masterKeyPair = null,
                ),
                relay,
            )
        }

        suspend fun queue(realmId: String, key: String = "x") {
            components.syncObserver.emitPropertyBlock(
                targetEntityId = DataId.StringDataId.create(proxy.tContext, "test/entity", "$realmId$NAMESPACE_SEP/$key"),
                propertyId = "test/prop",
                value = "payload".toTString(proxy.tContext),
            )
        }

        fun storeRecord(realmId: String, validFrom: Long) = proxy.sessionContext.saveData(
            Entitlement.create(
                context = proxy.tContext,
                ownerId = realmId,
                publisherId = "tenshu",
                productId = "tenshu.realm.268435456",
                validFrom = validFrom,
                validUntil = validFrom + 1_000_000L,
                publisherSignature = ByteArray(64),
            ),
        )

        /** [ticks] ticks at the cadence an open app polls at. */
        suspend fun run(ticks: Int) = repeat(ticks) {
            components.scheduler.tickOnce()
            now += HOT_TICK_MS
        }
    }

    @Test
    fun aRefusedRealmIsAskedLessAndLessOften() = runTest {
        val f = Fixture(this)
        val relay = f.realm("shared-1").apply { refusal = REFUSED }
        f.queue("shared-1")

        f.run(ticks = 400) // ten minutes

        // 2+4+8+16+32+64 s of growing windows, then one attempt per two minutes.
        assertTrue(relay.pushes in 9..11, "expected about ten attempts in ten minutes, got ${relay.pushes}")
    }

    @Test
    fun aRefusedRealmStillPulls() = runTest {
        val f = Fixture(this)
        val relay = f.realm("shared-1").apply { refusal = REFUSED }
        f.queue("shared-1")

        f.run(ticks = 20)

        assertEquals(20, relay.pulls, "reading needs no entitlement")
    }

    @Test
    fun oneRefusedRealmHoldsNoOther() = runTest {
        val f = Fixture(this)
        val refused = f.realm("shared-1").apply { refusal = REFUSED }
        val healthy = f.realm("shared-2")
        f.queue("shared-1")
        f.run(ticks = 1)
        assertEquals(1, refused.pushes)

        f.queue("shared-2")
        f.run(ticks = 1)

        assertEquals(1, refused.pushes, "still inside its window")
        assertEquals(1, healthy.delegate.pushedBlocks().size)
    }

    @Test
    fun anAcceptedPushStartsTheNextRefusalFromTheShortestWindow() = runTest {
        val f = Fixture(this)
        val relay = f.realm("shared-1").apply { refusal = REFUSED }
        f.queue("shared-1")
        f.run(ticks = 100)

        relay.refusal = null
        f.now += RejectionBackoff.DEFAULT_MAX_DELAY_MS
        f.run(ticks = 1)
        assertEquals(1, relay.delegate.pushedBlocks().size, "the queued block goes once the relay accepts it")

        relay.refusal = REFUSED
        f.queue("shared-1", key = "y")
        relay.pushes = 0
        f.run(ticks = 3)
        assertEquals(2, relay.pushes, "refused, held for two seconds, refused again")
    }

    @Test
    fun aNewPersonalCredentialEndsTheWait() = runTest {
        val f = Fixture(this)
        val relay = f.realm("shared-1").apply { refusal = REFUSED }
        f.queue("shared-1")
        f.run(ticks = 100)
        relay.refusal = null
        f.run(ticks = 1)
        assertEquals(0, relay.delegate.pushedBlocks().size, "control: still inside its window")

        f.components.scheduler.notifyEntitlementCredentialChanged()
        f.run(ticks = 1)

        assertEquals(1, relay.delegate.pushedBlocks().size)
    }

    @Test
    fun aRenewedRecordOfTheRealmEndsItsWait_andNoOther() = runTest {
        val f = Fixture(this)
        val renewed = f.realm("shared-1").apply { refusal = REFUSED }
        val lapsed = f.realm("shared-2").apply { refusal = REFUSED }
        listOf("shared-1", "shared-2").forEach { f.storeRecord(it, validFrom = 1L); f.queue(it) }
        f.run(ticks = 100)
        renewed.refusal = null
        lapsed.pushes = 0
        f.run(ticks = 1)
        assertEquals(0, renewed.delegate.pushedBlocks().size, "control: still inside its window")

        f.storeRecord("shared-1", validFrom = 2L)
        f.run(ticks = 1)

        assertEquals(1, renewed.delegate.pushedBlocks().size)
        assertEquals(0, lapsed.pushes)
    }

    @Test
    fun aRefusalEndsThatRealmsPass() = runTest {
        val f = Fixture(this)
        val relay = f.realm("shared-1").apply { refusal = REFUSED }
        repeat(5) { f.queue("shared-1", key = "x$it") }

        f.run(ticks = 1)

        assertEquals(1, relay.pushes, "the rest of the queue would be refused for the same reason")
    }

    @Test
    fun aReturningConnectionEndsTheWait() = runTest {
        val f = Fixture(this)
        val relay = f.realm("shared-1").apply { refusal = REFUSED }
        f.queue("shared-1")
        f.run(ticks = 100)
        relay.refusal = null
        f.personalRelayUp = false
        f.run(ticks = 1)
        assertEquals(0, relay.delegate.pushedBlocks().size, "control: still inside its window")

        f.personalRelayUp = true
        f.run(ticks = 2) // the first sees the connection return, the second pushes

        assertEquals(1, relay.delegate.pushedBlocks().size)
    }

    @Test
    fun aFailureThatIsNotARefusalIsRetriedOnTheNextTick() = runTest {
        val f = Fixture(this)
        val relay = f.realm("shared-1").apply { refusal = "connection reset" }
        f.queue("shared-1")

        f.run(ticks = 5)

        assertEquals(5, relay.pushes)
    }

    private companion object {
        const val HOT_TICK_MS = 1_500L
        const val REFUSED = "push refused: $ENTITLEMENT_REJECTION_MARKER"
    }
}
