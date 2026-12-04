package org.tenshu.inference.proxy

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.common.inferenceServiceCommonModule
import org.tenshu.preference.common.preferenceServiceCommonModule
import org.tenshu.sync.ScheduledRunDeferred
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The scheduled document pass (`drive-content-search.md` §14): [DocumentIndexPassImplementation]
 * over a real [DocumentIndexer] and an in-memory index.
 */
class DocumentIndexPassTest {

    private fun proxy(): TestProxy = TestProxy(
        schemaRegistry = createCoreTestRegistry().apply {
            registerConfig(preferenceServiceCommonModule)
            registerConfig(inferenceServiceCommonModule)
        },
    )

    private class Counted(val library: FakeLibrary) : DocumentSource {
        var walks = 0
        override suspend fun walk(executionContext: org.tenshu.core.common.proxy.ExecutionContext): DocumentWalk {
            walks++
            return library.completeWalk()
        }
    }

    private class Fixture(
        scope: CoroutineScope,
        allow: Boolean = true,
        val exclusion: PassExclusion = PassExclusion.shared(),
    ) {
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/notes.txt", "c1", "remember the marmalade") }
        val source = Counted(library)
        var allowed = allow
        val pass = DocumentIndexPassImplementation(
            DocumentPassComponents(
                DocumentPassRunner(
                    indexer = DocumentIndexer(index, deviceId = { CONTENT_SEARCH_DEVICE }),
                    source = source,
                    exclusion = exclusion,
                    conditions = IndexingConditions { allowed },
                    scope = scope,
                ),
            ),
        )
    }

    private suspend fun DocumentIndexPassImplementation.run(proxy: TestProxy) {
        execute<org.tenshu.core.Data?>(
            proxy.executionContext,
            null,
            org.tenshu.core.common.proxy.executor.OperationImplementationFactory { null },
            null,
            null,
        )
    }

    @Test
    fun underConsent_aScheduledPassIndexesTheLibrary() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val f = Fixture(backgroundScope)

        f.pass.run(proxy)

        assertEquals(listOf("c1"), f.index.search(listOf("marmalade"), 10, 0, 160).map { it.contentId })
    }

    /** ⚠⚠ A device that never switched this on is not walked at all, and not woken again to be told so. */
    @Test
    fun withTheFeatureOff_nothingIsWalked_andNothingIsDeferred() = runTest {
        val proxy = proxy()
        val f = Fixture(backgroundScope, allow = false)

        f.pass.run(proxy)

        assertEquals(0, f.source.walks)
        assertEquals(0, f.library.totalReads)
    }

    /** A withdrawal deletes the index without walking the library to do it. */
    @Test
    fun aWithdrawal_deletesTheIndex_withoutAWalk() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val f = Fixture(backgroundScope)
        f.pass.run(proxy)
        assertEquals(1, f.index.indexedCount(), "precondition")

        proxy.write(InferenceCapability.TEXT_IN_DOCUMENTS.deviceConsent, false, deviceId = CONTENT_SEARCH_DEVICE)
        val walksBefore = f.source.walks
        f.pass.run(proxy)

        assertEquals(0, f.index.indexedCount())
        assertEquals(walksBefore, f.source.walks, "the library was walked to delete an index")
    }

    @Test
    fun whenTheDeviceIsNotIdleAndCharging_thePassIsDeferred_beforeAnyWalk() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val f = Fixture(backgroundScope, allow = false)

        assertFailsWith<ScheduledRunDeferred> { f.pass.run(proxy) }
        assertEquals(0, f.source.walks)
    }

    /** ⚠⚠ The image pass and the document pass take one slot in turn; neither starts while the other runs. */
    @Test
    fun aDocumentPass_waitsForTheImagePassHoldingTheSharedSlot() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val slot = PassExclusion.shared()
        val f = Fixture(backgroundScope, exclusion = slot)
        val imagePassMayEnd = CompletableDeferred<Unit>()

        val imagePass = launch { slot.around { imagePassMayEnd.await() } }
        runCurrent()
        val documentPass = launch { f.pass.run(proxy) }
        runCurrent()

        assertEquals(0, f.library.totalReads, "the document pass ran while the image pass held the slot")

        imagePassMayEnd.complete(Unit)
        imagePass.join()
        documentPass.join()
        assertTrue(f.library.totalReads > 0, "the document pass never ran once the slot was free")
    }

    /** ⚠ A paused device is not walked: the pause is the user's "stop". */
    @Test
    fun aPausedDevice_isNotWalked() = runTest {
        val proxy = proxy().apply {
            consentToDocumentText()
            write(org.tenshu.inference.IndexingPaused, true, deviceId = CONTENT_SEARCH_DEVICE)
        }
        val f = Fixture(backgroundScope)

        f.pass.run(proxy)

        assertEquals(0, f.source.walks)
    }

    /**
     * ⚠⚠ The device stops being idle mid-library: the pass stops at the next document and asks for
     * a retry, rather than holding the shared slot until the library is done.
     */
    @Test
    fun aDeviceThatStopsBeingIdleMidPass_endsThePassAtTheNextDocument_andIsRetried() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        var idle = true
        val library = FakeLibrary().apply {
            put("/a.txt", "c1", "apricots")
            put("/b.txt", "c2", "quinces")
            onRead = { idle = false }
        }
        val conditions = IndexingConditions { idle }
        val pass = DocumentIndexPassImplementation(
            DocumentPassComponents(
                DocumentPassRunner(
                    indexer = DocumentIndexer(InMemoryTextIndex(), deviceId = { CONTENT_SEARCH_DEVICE }, conditions = conditions),
                    source = object : DocumentSource {
                        override suspend fun walk(executionContext: org.tenshu.core.common.proxy.ExecutionContext) = library.completeWalk()
                    },
                    exclusion = PassExclusion.shared(),
                    conditions = conditions,
                    scope = backgroundScope,
                ),
            ),
        )

        assertFailsWith<ScheduledRunDeferred> { pass.run(proxy) }
        assertEquals(1, library.totalReads, "documents were read after the device stopped being idle")
    }
}
