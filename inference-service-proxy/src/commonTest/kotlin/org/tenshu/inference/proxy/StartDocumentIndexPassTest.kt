package org.tenshu.inference.proxy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.LocalTaskExecutor
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.inference.IndexPassRefused
import org.tenshu.inference.IndexingPaused
import org.tenshu.inference.InferenceService
import org.tenshu.inference.client.inferenceServiceClientModule
import org.tenshu.inference.common.inferenceServiceCommonModule
import org.tenshu.inference.startDocumentIndexPass
import org.tenshu.preference.common.preferenceServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * `startDocumentIndexPass` over the op wire (`drive-content-search.md` §17): the client RO, the
 * proxy op, and its refusals read back typed through the caller's registry.
 */
class StartDocumentIndexPassTest {

    private class World(scope: CoroutineScope, index: TextIndex? = InMemoryTextIndex()) {
        val library = FakeLibrary().apply { put("/notes.txt", "c1", "remember the marmalade") }
        val runner = DocumentPassRunner(
            indexer = DocumentIndexer(index, deviceId = { CONTENT_SEARCH_DEVICE }),
            source = DocumentSource { _: ExecutionContext -> library.completeWalk() },
            exclusion = PassExclusion.shared(),
            conditions = object : IndexingConditions {
                override fun allowIndexing() = false
                override fun allowManualIndexing() = batteryNotLow
            },
            scope = scope,
        )
        var batteryNotLow = true
    }

    private fun proxy(documentPass: DocumentPassComponents?): TestProxy = TestProxy(
        schemaRegistry = createCoreTestRegistry().apply {
            registerConfig(preferenceServiceCommonModule)
            registerConfig(inferenceServiceCommonModule)
            registerConfig(inferenceServiceClientModule)
        },
        implementationFactoryOverride = { id, _ ->
            inferenceServiceProxyImplementationFactory(
                id = id,
                registry = InferenceBackendRegistry.Empty,
                embeddings = InMemoryEmbeddingStore(),
                deviceId = CONTENT_SEARCH_DEVICE,
                documentPass = documentPass,
            )
        },
    )

    private fun service(proxy: TestProxy): InferenceService {
        val executor = LocalTaskExecutor(proxy.executionContext)
        val env = TenshuEnvironment(
            taskExecutor = executor,
            schemaRegistry = proxy.schemaRegistry,
            requestChainFactory = { context -> LocalRequestChain(executor, context) },
            tContext = proxy.tContext,
        )
        return env.getService(InferenceService.ID)
    }

    private fun TResult<*>.refusal(): String {
        val failure = this as? TResult.Failure ?: error("expected a refusal, got $this")
        return assertIs<IndexPassRefused>(failure.error).reason.get()
    }

    @Test
    fun aPressUnderConsent_startsAPass_heldToTheManualBar() = runTest {
        val w = World(backgroundScope)
        val proxy = proxy(DocumentPassComponents(w.runner)).apply { consentToDocumentText() }

        assertIs<TResult.Success<*>>(service(proxy).startDocumentIndexPass())
        runCurrent()

        assertTrue(assertNotNull(w.runner.lastResult.value).completed, "the pressed pass did not run to the end")
    }

    @Test
    fun eachRefusalCrossesTheWireTyped() = runTest {
        val w = World(backgroundScope)
        val proxy = proxy(DocumentPassComponents(w.runner))

        assertEquals(IndexPassRefused.Reasons.NO_CONSENT, service(proxy).startDocumentIndexPass().refusal())

        proxy.consentToDocumentText()
        w.batteryNotLow = false
        assertEquals(IndexPassRefused.Reasons.NOT_READY, service(proxy).startDocumentIndexPass().refusal())

        proxy.write(IndexingPaused, true, deviceId = CONTENT_SEARCH_DEVICE)
        assertEquals(IndexPassRefused.Reasons.PAUSED, service(proxy).startDocumentIndexPass().refusal())

        runCurrent()
        assertEquals(0, w.library.totalReads)
    }

    @Test
    fun whereThereIsNoIndex_thePressIsRefusedAsNoIndex() = runTest {
        val w = World(backgroundScope, index = null)
        val proxy = proxy(DocumentPassComponents(w.runner)).apply { consentToDocumentText() }

        assertEquals(IndexPassRefused.Reasons.NO_INDEX, service(proxy).startDocumentIndexPass().refusal())
    }
}
