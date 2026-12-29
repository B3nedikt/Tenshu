package org.tenshu.sync.proxy

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.SyntheticTestData
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.entity.DataId
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.identity.Entitlement
import org.tenshu.identity.common.identityServiceCommonModule
import org.tenshu.sync.ChangesResponse
import org.tenshu.sync.GetChanges
import org.tenshu.sync.GetTombstones
import org.tenshu.sync.SyncService
import org.tenshu.sync.TombstonesResponse
import org.tenshu.sync.common.ContentBlobStore
import org.tenshu.sync.common.PendingContentEmit
import org.tenshu.sync.common.RealmContext
import org.tenshu.sync.common.SyncGate
import org.tenshu.sync.common.SyncRelay
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What the deferred content drain does when the relay refuses a content `PUT` for **entitlement**:
 * a `402`, or a `403 entitlement_owner_mismatch`.
 *
 * ⚠⚠ The backlog here is content **only**. With no block queued, the block drain sees no refusal and
 * clears its own entitlement backoff every pass, so nothing else slows this path down.
 */
class ContentEntitlementRefusalDrainTest {

    private class CountingRelay(
        private val delegate: MockSyncRelay,
        private val onFetch: () -> Unit,
    ) : SyncRelay by delegate {
        override suspend fun fetchEntityBlocks(entityWireId: String) =
            delegate.fetchEntityBlocks(entityWireId).also { onFetch() }
    }

    private inner class Fixture(scope: CoroutineScope? = null, personalStore: ContentBlobStore? = null) {
        val proxy = if (scope == null) {
            TestProxy(schemaRegistry = createSyntheticTestRegistry())
        } else {
            TestProxy(schemaRegistry = createSyntheticTestRegistry(), coroutineScope = scope)
        }
        var now = 1_000L
        val hold = ContentEntitlementHold({ now }, credentialOf = { storedCredential(proxy.sessionContext, it) })
        val crypto = run {
            proxy.schemaRegistry.registerConfig(syncServiceCommonModule)
            proxy.schemaRegistry.registerConfig(identityServiceCommonModule)
            proxy.tContext.syncCryptoManager()
        }
        val syncManager = SyncManagerImpl(
            context = proxy.tContext,
            cryptoManager = crypto,
            storageDelegate = InMemorySecureStorageDelegate(),
        ).also { it.initialize("mock phrase") }
        val fileDatabase = InMemoryFileDatabase()
        val personalSink = InMemoryContentBlobStore(proxy.tContext)
        val sharedSink = InMemoryContentBlobStore(proxy.tContext)
        val personal: ContentBlobStore = personalStore ?: personalSink
        val registry = RealmRegistry(
            syncManager = syncManager,
            contentBlobStoreFactory = { _ -> sharedSink },
        ).also {
            it.register(
                RealmContext(
                    ownerId = SHARED,
                    deviceId = syncManager.currentDeviceId,
                    derivedKeys = SyncCryptoManager.DerivedKeys(
                        sharedIdentityKey = ByteArray(32) { 0x33 },
                        sharedVolumeKey = ByteArray(32) { 0x44 },
                    ),
                    deviceSigningKeyPair = crypto.generateDeviceSigningKeyPair(),
                    masterKeyPair = null,
                ),
            )
        }

        fun observer(gateOpen: Boolean = true) = SyncObserver(
            sessionContext = proxy.sessionContext,
            syncManager = syncManager,
            cryptoManager = crypto,
            tombstoneRegistry = TombstoneRegistry(
                proxy.sessionContext,
                wireIdFor = WireIdResolver(syncManager)::ofOrNull,
            ),
            contentBlobStore = personal,
            fileDatabase = fileDatabase,
            contentGate = SyncGate { gateOpen },
            realmRegistry = registry,
            contentEntitlementHold = hold,
        )

        fun scheduler(scope: CoroutineScope, observer: SyncObserver, relay: SyncRelay? = null) = SyncScheduler(
            sessionContext = proxy.sessionContext,
            syncManager = syncManager,
            syncProcessor = SyncProcessor(
                sessionContext = proxy.sessionContext,
                syncManager = syncManager,
                cryptoManager = crypto,
                wireIdResolver = WireIdResolver(syncManager),
            ),
            cryptoManager = crypto,
            coroutineScope = scope,
            nowMs = { now },
            personalRelay = relay,
            drainDeferredContent = { force, onProgress -> observer.drainDeferredContent(force, onProgress) },
            retryContentEntitlement = observer::retryContentEntitlement,
            takeContentEntitlementRecovery = observer::takeContentEntitlementRecovery,
        )

        /** Serves the pull lanes, failing them while [relayUp] is false. */
        fun servePull(relayUp: () -> Boolean) {
            proxy.additionalImplementations[GetChanges.ID] = pullLane(relayUp) { context ->
                ChangesResponse.create(context = context, blocks = emptyList(), peerTips = emptyList(), nextCursor = 0L)
            }
            proxy.additionalImplementations[GetTombstones.ID] = pullLane(relayUp) { context ->
                TombstonesResponse.create(context = context, tombstones = emptyList(), nextCursor = 0L)
            }
        }

        private fun pullLane(
            relayUp: () -> Boolean,
            response: (org.tenshu.core.core.TContext) -> Data,
        ) = object : SyncOperationImplementation {
            override fun <T : Data?> execute(
                sessionContext: SessionContext,
                operationContext: OperationContext?,
                implementationFactory: OperationImplementationFactory,
                caller: Any?,
                params: Map<String, Data>?,
            ): T {
                check(relayUp()) { "relay unreachable" }
                @Suppress("UNCHECKED_CAST")
                return response(sessionContext.context) as T
            }
        }

        fun entity(key: String): DataId = DataId.StringDataId.create(
            context = proxy.tContext,
            type = SyntheticTestData.ID,
            keyValue = key,
        )

        suspend fun SyncObserver.upload(key: String) {
            val path = "/${key.replace(RealmRegistry.NAMESPACE_SEP, "-")}.jpg"
            fileDatabase.writeRawByteArray(path, ByteArray(64) { it.toByte() })
            emitFileContent(entity(key), "${SyntheticTestData.ID}/data", path)
        }

        suspend fun journal(keys: List<String>): SyncObserver {
            val closed = observer(gateOpen = false)
            keys.forEach { closed.upload(it) }
            assertEquals(keys.size, journalSize(), "precondition: every file is journalled")
            return observer(gateOpen = true)
        }

        suspend fun journalFiles(count: Int) = journal((0 until count).map { "photo-$it" })

        fun journalSize(): Int = proxy.sessionContext.database.getArrayData(
            ArrayDatabaseReference(
                arrayId = DataId.RelationDataId.create(
                    context = proxy.tContext,
                    type = PendingContentEmit.ID,
                    relationId = SyncService.Collections.PENDING_CONTENT_EMITS,
                ),
                isEntity = false,
                elementSchemaId = PendingContentEmit.ID,
            ),
        )?.toList()?.size ?: 0
    }

    @Test
    fun aContentOnlyBacklogCostsOneRefusedPutPerWindow() = runTest {
        val f = Fixture()
        val observer = f.journalFiles(count = 8)
        f.personalSink.failPutsWith = REFUSED_402

        repeat(3) { observer.drainDeferredContent() }
        assertEquals(1, f.personalSink.attemptedRefs.size, "every pass inside the window must send nothing more")

        f.now += 2_000
        repeat(3) { observer.drainDeferredContent() }
        assertEquals(2, f.personalSink.attemptedRefs.size, "one probe when the 2 s window ends")

        f.now += 2_000
        observer.drainDeferredContent()
        assertEquals(2, f.personalSink.attemptedRefs.size, "the second window is 4 s")

        f.now += 2_000
        observer.drainDeferredContent()
        assertEquals(3, f.personalSink.attemptedRefs.size)
        assertEquals(8, f.journalSize(), "a refused backlog stays journalled")
    }

    @Test
    fun theRelaysEntitlementRefusalsHoldTheDrain_throughTheRealStore() = runTest {
        for ((status, body) in listOf(
            HttpStatusCode.PaymentRequired to """{"error":"entitlement_required"}""",
            // ⚠ No reason phrase: production answers over HTTP/2.
            HttpStatusCode(403, "") to """{"error":"entitlement_owner_mismatch"}""",
        )) {
            var requests = 0
            val client = HttpClient(
                MockEngine {
                    requests++
                    respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
                },
            ) { install(ContentNegotiation) { json() } }
            val probe = TestProxy()
            val store = RestContentBlobStore("https://relay.example", client, probe.tContext, { "device-jwt" })
            val f = Fixture(personalStore = store)
            val observer = f.journalFiles(count = 8)

            repeat(3) { observer.drainDeferredContent() }

            assertEquals(1, requests, "$status: one refused PUT for the window")
        }
    }

    @Test
    fun anUnrelated403DoesNotHoldTheDrain() = runTest {
        var requests = 0
        val client = HttpClient(
            MockEngine {
                requests++
                respond("""{"error":"forbidden"}""", HttpStatusCode.Forbidden)
            },
        ) { install(ContentNegotiation) { json() } }
        val probe = TestProxy()
        val f = Fixture(
            personalStore = RestContentBlobStore("https://relay.example", client, probe.tContext, { "device-jwt" }),
        )
        val observer = f.journalFiles(count = 4)

        observer.drainDeferredContent()

        assertEquals(4, requests, "a 403 about this object says nothing about the rest of the journal")
    }

    @Test
    fun aSharedRealmsRefusalDoesNotHoldPersonalUploads() = runTest {
        val f = Fixture()
        val observer = f.journal(listOf("$SHARED_PREFIX/a", "$SHARED_PREFIX/b", "photo-1", "photo-2"))
        f.sharedSink.failPutsWith = REFUSED_402

        observer.drainDeferredContent()

        assertEquals(1, f.sharedSink.attemptedRefs.size, "the shared realm is stopped at its first refusal")
        assertEquals(2, f.personalSink.putCount, "both personal files landed in the same pass")
        assertEquals(2, f.journalSize(), "only the shared realm's entries remain")
        assertTrue(f.hold.isHolding(SHARED))
        assertFalse(f.hold.isHolding(f.syncManager.currentOwnerId!!))
    }

    @Test
    fun aPersonalRefusalDoesNotHoldASharedRealm() = runTest {
        val f = Fixture()
        val observer = f.journal(listOf("photo-1", "photo-2", "$SHARED_PREFIX/a", "$SHARED_PREFIX/b"))
        f.personalSink.failPutsWith = REFUSED_402

        observer.drainDeferredContent()

        assertEquals(1, f.personalSink.attemptedRefs.size)
        assertEquals(2, f.sharedSink.putCount, "the shared realm presents its own credential")
    }

    @Test
    fun aPassWithAnEmptyBlockQueueDoesNotClearTheHold() = runTest {
        val f = Fixture(scope = this)
        val observer = f.journalFiles(count = 8)
        f.personalSink.failPutsWith = REFUSED_402
        val scheduler = f.scheduler(this, observer)

        repeat(3) { scheduler.tickOnce() }

        assertEquals(1, f.personalSink.attemptedRefs.size, "each tick's block drain refused nothing")
    }

    @Test
    fun aCredentialAppearing_sendsTheBacklogOnTheNextTick_insideTheWindow() = runTest {
        val f = Fixture(scope = this)
        val observer = f.journalFiles(count = 8)
        f.personalSink.failPutsWith = REFUSED_402
        val scheduler = f.scheduler(this, observer)
        scheduler.tickOnce()
        assertTrue(f.hold.isHolding(f.syncManager.currentOwnerId!!), "precondition: held")

        f.personalSink.failPutsWith = null
        scheduler.notifyEntitlementCredentialChanged()
        scheduler.tickOnce()

        assertEquals(0, f.journalSize(), "no wait for a window the credential already ended")
    }

    @Test
    fun theNetworkComingBack_sendsTheBacklogOnTheNextTick_insideTheWindow() = runTest {
        val f = Fixture(scope = this)
        var relayUp = false
        f.servePull { relayUp }
        val observer = f.journalFiles(count = 4)
        f.personalSink.failPutsWith = REFUSED_402
        val scheduler = f.scheduler(this, observer)
        scheduler.tickOnce()
        assertTrue(f.hold.isHolding(f.syncManager.currentOwnerId!!), "precondition: held, and offline")

        f.personalSink.failPutsWith = null
        relayUp = true
        scheduler.tickOnce()
        scheduler.tickOnce()

        assertEquals(0, f.journalSize(), "the reconnect ended the hold, as it ends the block drain's backoff")
    }

    @Test
    fun aHeldPersonalRealmFetchesItsEntitlementRow_oncePerWindow() = runTest {
        val f = Fixture(scope = this)
        val observer = f.journalFiles(count = 3)
        f.personalSink.failPutsWith = REFUSED_402
        var fetches = 0
        val relay = CountingRelay(MockSyncRelay(f.proxy.tContext)) { fetches++ }
        val scheduler = f.scheduler(this, observer, relay)

        scheduler.tickOnce()
        assertEquals(0, fetches, "nothing is known to be wrong before the first refusal")

        f.now += 2_000
        scheduler.tickOnce()
        assertEquals(1, fetches, "the row that would end the refusal may be far ahead of the cursor")

        scheduler.tickOnce()
        assertEquals(1, fetches, "and asking again inside the window could not help")
    }

    @Test
    fun anUploadThatLandsEndsTheHold() = runTest {
        val f = Fixture()
        val observer = f.journalFiles(count = 4)
        f.personalSink.failPutsWith = REFUSED_402
        observer.drainDeferredContent()

        f.personalSink.failPutsWith = null
        f.now += 2_000
        observer.drainDeferredContent()

        assertEquals(0, f.journalSize(), "the probe landed, and the rest of the pass went with it")

        // ⚠ The schedule restarts too: without the clear this refusal would open the 4 s window.
        f.personalSink.failPutsWith = REFUSED_402
        with(f) { observer.upload("later") }
        f.now += 2_000
        assertFalse(f.hold.isHolding(f.syncManager.currentOwnerId!!), "a fresh refusal waits the base 2 s")
    }

    @Test
    fun anInlineUploadInsideTheWindowSendsNothing_andStaysJournalled() = runTest {
        val f = Fixture()
        val observer = f.observer()
        f.personalSink.failPutsWith = REFUSED_402
        with(f) {
            observer.upload("first")
            observer.upload("second")
            observer.upload("third")
        }

        assertEquals(1, f.personalSink.attemptedRefs.size)
        assertEquals(3, f.journalSize())
    }

    @Test
    fun aRefusedManifestHoldsTheRealm() = runTest {
        // ⚠ An entry whose chunks all landed retries with the manifest `PUT` alone.
        val f = Fixture()
        val observer = f.observer()
        f.personalSink.failPutsForRefs += manifestContentRef("content-1")
        f.personalSink.failPutsForRefsWith = REFUSED_402
        f.fileDatabase.writeRawByteArray("/doc.bin", ByteArray(64))

        observer.emitFileContent(f.entity("doc"), "${SyntheticTestData.ID}/data", "/doc.bin", "content-1", null)

        assertTrue(f.hold.isHolding(f.syncManager.currentOwnerId!!))
    }

    @Test
    fun aRefusedCopyIntoASharedRealmIsNotRepeatedInsideTheWindow() = runTest {
        val f = Fixture()
        val observer = f.observer()
        f.fileDatabase.writeRawByteArray("/doc.bin", ByteArray(64))
        observer.emitFileContent(f.entity("doc"), "${SyntheticTestData.ID}/data", "/doc.bin", "content-1", null)
        f.sharedSink.failPutsWith = REFUSED_402
        suspend fun copy() = observer.reconcileRealmContent("content-1", SHARED)

        copy()
        val downloads = f.personalSink.getCount
        repeat(5) { assertEquals(RealmContentDescribe.Failed, copy()) }
        assertEquals(1, f.sharedSink.attemptedRefs.size, "one refused upload per window")
        assertEquals(downloads, f.personalSink.getCount, "and nothing downloaded for a copy that would be refused")

        f.sharedSink.failPutsWith = null
        f.now += 2_000
        assertTrue(copy() is RealmContentDescribe.Described, "the copy goes once the window ends")
    }

    @Test
    fun aRenewedRecordLetsTheCopyGoAtOnce() = runTest {
        val f = Fixture()
        val observer = f.observer()
        f.fileDatabase.writeRawByteArray("/doc.bin", ByteArray(64))
        observer.emitFileContent(f.entity("doc"), "${SyntheticTestData.ID}/data", "/doc.bin", "content-1", null)
        f.sharedSink.failPutsWith = REFUSED_402
        observer.reconcileRealmContent("content-1", SHARED)
        f.sharedSink.failPutsWith = null
        assertEquals(RealmContentDescribe.Failed, observer.reconcileRealmContent("content-1", SHARED), "control: held")

        f.proxy.sessionContext.saveData(
            Entitlement.create(
                context = f.proxy.tContext,
                ownerId = SHARED,
                publisherId = "tenshu",
                productId = "tenshu.realm.268435456",
                validFrom = 1L,
                validUntil = 2L,
                publisherSignature = ByteArray(64),
            ),
        )

        assertTrue(observer.reconcileRealmContent("content-1", SHARED) is RealmContentDescribe.Described)
    }

    @Test
    fun theBackfillStillFindsContentAlreadyInAHeldRealm() = runTest {
        val f = Fixture()
        val observer = f.observer()
        f.fileDatabase.writeRawByteArray("/doc.bin", ByteArray(64))
        observer.emitFileContent(f.entity("doc"), "${SyntheticTestData.ID}/data", "/doc.bin", "content-1", null)
        observer.placeRealmContent("content-1", SHARED)
        f.sharedSink.failPutsWith = REFUSED_402
        f.hold.refused(SHARED)

        assertTrue(
            observer.placeRealmContent("content-1", SHARED) is RealmContentDescribe.Described,
            "it needs no upload, and a failure here would take a listed thumbnail off its row",
        )
    }

    @Test
    fun aRefusedManifestOfACopyHoldsTheRealm_andALandedCopyEndsTheHold() = runTest {
        val f = Fixture()
        val observer = f.observer()
        f.fileDatabase.writeRawByteArray("/doc.bin", ByteArray(64))
        observer.emitFileContent(f.entity("doc"), "${SyntheticTestData.ID}/data", "/doc.bin", "content-1", null)
        f.sharedSink.failPutsForRefs += manifestContentRef("content-1")
        f.sharedSink.failPutsForRefsWith = REFUSED_402

        observer.placeRealmContent("content-1", SHARED)
        assertTrue(f.hold.isHolding(SHARED))

        f.sharedSink.failPutsForRefs.clear()
        f.now += 2_000
        observer.placeRealmContent("content-1", SHARED)
        f.hold.refused(SHARED)
        f.now += 2_000
        assertFalse(f.hold.isHolding(SHARED), "the landed copy reset the schedule to its shortest window")
    }

    @Test
    fun aForcedPassGoesThroughTheWindow_butStopsAtItsFirstRefusal() = runTest {
        val f = Fixture()
        val observer = f.journalFiles(count = 8)
        f.personalSink.failPutsWith = REFUSED_402
        observer.drainDeferredContent()

        observer.drainDeferredContent(force = true)

        assertEquals(2, f.personalSink.attemptedRefs.size, "the user's override is one attempt, not eight")
    }

    @Test
    fun aClockSetBackDoesNotStretchAHold() {
        var now = 3_600_000L
        val hold = ContentEntitlementHold({ now }, credentialOf = { null })
        hold.refused(SHARED)

        now = 0

        assertFalse(hold.isHolding(SHARED))
    }

    @Test
    fun aRenewedRecordEndsOnlyItsOwnRealmsHold() {
        val records = mutableMapOf(SHARED to 1, "shared-2" to 1)
        val hold = ContentEntitlementHold(nowMs = { 0L }, credentialOf = { records[it] })
        records.keys.forEach { hold.refused(it) }

        records[SHARED] = 2
        assertFalse(hold.isHolding(SHARED))
        assertTrue(hold.isHolding("shared-2"))

        hold.refused(SHARED)
        assertTrue(hold.isHolding(SHARED), "the renewed record was refused too")
    }

    @Test
    fun onlyTheFirstRefusalOfASpellIsReportedAsOne() {
        val hold = ContentEntitlementHold({ 0L }, credentialOf = { null })
        assertTrue(hold.refused(SHARED))
        assertFalse(hold.refused(SHARED))

        hold.accepted(SHARED, hold.refusals(SHARED))
        assertTrue(hold.refused(SHARED), "a later lapse is news again")
    }

    @Test
    fun concurrentRefusalsCountAsOneWindow() {
        var now = 0L
        val hold = ContentEntitlementHold({ now }, credentialOf = { null })

        repeat(4) { hold.refused(SHARED) }
        now = 2_000

        assertFalse(hold.isHolding(SHARED), "four refusals answered together must not reach the 16 s window")
    }

    @Test
    fun aLandingThatBeganBeforeARefusalDoesNotEndTheHold() {
        val hold = ContentEntitlementHold({ 0L }, credentialOf = { null })
        val startedBefore = hold.refusals(SHARED)
        hold.refused(SHARED)

        hold.accepted(SHARED, startedBefore)
        assertTrue(hold.isHolding(SHARED), "that upload passed the gate before the credential lapsed")

        hold.accepted(SHARED, hold.refusals(SHARED))
        assertFalse(hold.isHolding(SHARED), "one that began after the refusal does prove the credential")
    }

    @Test
    fun recoveryIsOfferedOncePerElapsedWindow() {
        var now = 0L
        val hold = ContentEntitlementHold({ now }, credentialOf = { null })
        assertFalse(hold.takeRecovery(SHARED), "no refusal, nothing to recover")

        hold.refused(SHARED)
        assertFalse(hold.takeRecovery(SHARED), "still inside the window")

        now = 2_000
        assertTrue(hold.takeRecovery(SHARED))
        assertFalse(hold.takeRecovery(SHARED), "a shut gate leaves the window elapsed; this must not repeat")

        hold.refused(SHARED)
        now = 6_000
        assertTrue(hold.takeRecovery(SHARED), "the next window offers it again")
    }

    private companion object {
        const val SHARED = "shared-1"
        const val SHARED_PREFIX = "$SHARED${RealmRegistry.NAMESPACE_SEP}"
        const val REFUSED_402 = "$ENTITLEMENT_REJECTION_MARKER: content PUT rejected (402 Payment Required)"
    }
}
