package org.tenshu.sync.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.common.SyntheticTestData
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.common.proxy.LostWriteObserver
import org.tenshu.core.common.proxy.ObserverPhase
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.value
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.core.common.util.HlcStamp
import org.tenshu.core.time.HybridLogicalClock
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.common.BlockPayloadEnvelope
import org.tenshu.sync.common.EnvelopeAuth
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Which refused block is reported as a write that two devices made without knowing of each other
 * ([LostWriteObserver]): another device's, older than the last write made here, and newer than anything taken in.
 */
class SyncProcessorLostWriteTest {

    private lateinit var testProxy: TestProxy
    private lateinit var processor: SyncProcessor
    private lateinit var syncManager: SyncManagerImpl

    /** What was reported: the value that stays, the one that lost, and whose it was. */
    private val lost = mutableListOf<Triple<Long, Long, String>>()
    private val stamps = mutableListOf<HlcStamp>()

    @BeforeTest
    fun setup() {
        testProxy = TestProxy(schemaRegistry = createSyntheticTestRegistry())
        testProxy.schemaRegistry.registerConfig(syncServiceCommonModule)
        val crypto = testProxy.tContext.syncCryptoManager()
        syncManager = SyncManagerImpl(
            context = testProxy.tContext,
            cryptoManager = crypto,
            storageDelegate = InMemorySecureStorageDelegate(),
        )
        syncManager.initialize("mock phrase")
        processor = SyncProcessor(
            wireIdResolver = WireIdResolver(syncManager),
            sessionContext = testProxy.sessionContext,
            syncManager = syncManager,
            cryptoManager = crypto,
            tombstoneRegistry = TombstoneRegistry(
                sessionContext = testProxy.sessionContext,
                wireIdFor = WireIdResolver(syncManager)::ofOrNull,
                localEventHlc = { syncManager.hlcManager.tick() },
            ),
        )
        testProxy.sessionContext.proxy.observerRegistry.addIfAbsent(
            phase = ObserverPhase.POLICY,
            present = { false },
            create = {
                object : LostWriteObserver {
                    override fun onIncomingWriteLost(kept: Data, lost: Data, lostAt: HlcStamp) {
                        this@SyncProcessorLostWriteTest.lost += Triple(valueOf(kept), valueOf(lost), lostAt.deviceId)
                        stamps += lostAt
                    }
                    override fun onDataSaved(data: Data, origin: WriteOrigin) = Unit
                    override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) = Unit
                }
            },
        )
    }

    private fun row(value: Long) = Entity.create<SyntheticTestData>(
        context = testProxy.tContext,
        composite = SyntheticTestData.Factory.create(testProxy.tContext, "invite", value),
        properties = emptyMap(),
    )

    @Suppress("UNCHECKED_CAST")
    private fun valueOf(data: Data): Long = when (data) {
        is Entity<*> -> (data as Entity<SyntheticTestData>).value.get()
        is SyntheticTestData -> data.value.get()
        else -> error("unexpected shape ${data::class}")
    }

    private fun stored(): Long = valueOf(testProxy.database.getData(testProxy.sessionContext.getDataId(row(0))!!)!!)

    /** A stamp of [deviceId], [byMs] before or after this device's clock as it is now. */
    private fun stampOf(deviceId: String, byMs: Long): HybridLogicalClock {
        val now = syncManager.hlcManager.current()
        return HybridLogicalClock.create(testProxy.tContext, now.physicalTime.get() + byMs, 0, deviceId)
    }

    private fun blockFor(data: Data, hlc: HybridLogicalClock): SyncBlock {
        val payload = org.tenshu.sync.DataBlockPayload.create(context = testProxy.tContext, propertyId = null, value = data)
        return EnvelopeAuth.sealSyncBlock(
            crypto = testProxy.tContext.syncCryptoManager(),
            context = testProxy.tContext,
            blockId = "block-${hlc.deviceId.get()}-${hlc.physicalTime.get()}-${hlc.logicalCounter.get()}",
            ownerId = "user-1",
            hlc = hlc,
            targetEntityIdHash = null,
            plaintext = BlockPayloadEnvelope.seal(BinarySerializer().serialize(payload), testProxy.versionStampBytes()),
            identityKey = syncManager.getDerivedKeys()!!.sharedIdentityKey,
        )
    }

    @Test
    fun anotherDevicesOlderWrite_thatThisDeviceHadNotSeen_isReported() = runTest {
        val theirs = stampOf("laptop", byMs = -60_000)
        testProxy.sessionContext.saveData(row(2))

        processor.processSyncBlock(blockFor(row(7), theirs))

        assertEquals(2L, stored(), "the later write stays")
        assertEquals(listOf(Triple(2L, 7L, "laptop")), lost)
        assertEquals(listOf(HlcStamp(theirs.physicalTime.get(), theirs.logicalCounter.get(), "laptop")), stamps, "with the time it was written at")
    }

    @Test
    fun theSame_afterAnEarlierVersionWasTakenIn() = runTest {
        processor.processSyncBlock(blockFor(row(1), stampOf("laptop", byMs = -120_000)))
        val theirs = stampOf("laptop", byMs = -60_000)
        testProxy.sessionContext.saveData(row(2))

        processor.processSyncBlock(blockFor(row(7), theirs))

        assertEquals(listOf(Triple(2L, 7L, "laptop")), lost)
    }

    /** ⚠⚠ The relay serves a device its own blocks again, and an older one of them loses in the same way. */
    @Test
    fun thisDevicesOwnOlderWrite_isNot() = runTest {
        testProxy.sessionContext.saveData(row(2))
        val own = syncManager.hlcManager.tick()
        testProxy.sessionContext.saveData(row(3))

        processor.processSyncBlock(blockFor(row(2), own))

        assertEquals(3L, stored())
        assertEquals(emptyList(), lost)
    }

    /** ⚠⚠ A bystander that took in the later of two versions first made no write of its own: nothing lost to it. */
    @Test
    fun aVersionOlderThanOneAlreadyTakenIn_isNot() = runTest {
        val earlier = stampOf("laptop", byMs = -60_000)
        processor.processSyncBlock(blockFor(row(8), stampOf("phone", byMs = -30_000)))

        processor.processSyncBlock(blockFor(row(7), earlier))

        assertEquals(8L, stored())
        assertEquals(emptyList(), lost)
    }

    /** ⚠⚠ The writer of a version this device took in before its own write had been seen: that is an ordinary edit. */
    @Test
    fun aVersionThisDeviceSawBeforeItsOwnWrite_isNot_whenItComesAgain() = runTest {
        val theirs = stampOf("laptop", byMs = -60_000)
        processor.processSyncBlock(blockFor(row(7), theirs))
        testProxy.sessionContext.saveData(row(2))

        processor.processSyncBlock(blockFor(row(7), theirs))

        assertEquals(2L, stored())
        assertEquals(emptyList(), lost)
    }

    @Test
    fun aNewerWriteOfAnotherDevice_isTakenIn_andNothingIsReported() = runTest {
        testProxy.sessionContext.saveData(row(2))

        processor.processSyncBlock(blockFor(row(7), stampOf("laptop", byMs = 60_000)))

        assertEquals(7L, stored())
        assertEquals(emptyList(), lost)
    }
}
