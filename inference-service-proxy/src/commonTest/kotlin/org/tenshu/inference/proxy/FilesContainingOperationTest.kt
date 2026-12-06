package org.tenshu.inference.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.proxy.LocalTaskExecutor
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.get
import org.tenshu.inference.ContentSearchUnavailable
import org.tenshu.inference.FileTextMatch
import org.tenshu.inference.FilesContaining
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.InferenceService
import org.tenshu.inference.client.inferenceServiceClientModule
import org.tenshu.inference.common.inferenceServiceCommonModule
import org.tenshu.inference.filesContaining
import org.tenshu.preference.common.preferenceServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `filesContaining` end-to-end over the op wire (`drive-content-search.md` CS-1) — RO → param map
 * → proxy → returned composites, and every refusal path. The client registration is exercised
 * rather than assumed, and the typed error is read back through the caller's registry.
 */
class FilesContainingOperationTest {

    private val capability = InferenceCapability.TEXT_IN_DOCUMENTS

    private var storeGate: (suspend () -> Boolean)? = null

    private fun proxy(components: ContentSearchComponents?): TestProxy = TestProxy(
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
                storeGate = storeGate,
                contentSearch = components,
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

    /** A library, indexed by the real pass, with the op reading the same index. */
    private class Indexed(val proxy: TestProxy, val index: InMemoryTextIndex, val library: FakeLibrary)

    private suspend fun indexed(build: FakeLibrary.() -> Unit): Indexed {
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply(build)
        val proxy = proxy(ContentSearchComponents(index, library.live)).apply { consentToDocumentText() }
        DocumentIndexer(index, { CONTENT_SEARCH_DEVICE }).index(proxy.executionContext, library.completeWalk())
        return Indexed(proxy, index, library)
    }

    private fun TResult<*>.matches(): List<FileTextMatch> {
        val success = this as? TResult.Success ?: error("expected a success, got $this")
        return (success.value as TList<*>).toList().filterIsInstance<FileTextMatch>()
    }

    private fun TResult<*>.errorReason(): String {
        val failure = this as? TResult.Failure ?: error("expected a failure, got $this")
        val error = failure.error as? ContentSearchUnavailable
            ?: error("expected ContentSearchUnavailable, got ${failure.error}")
        return error.reason.get()
    }

    @Test
    fun theFileThatHoldsTheTextComesBackWithASnippet() = runTest {
        val world = indexed {
            put("/letters/aunt.txt", "c1", "Dear aunt, thank you for the socks.")
            put("/recipes/breakfast.md", "c2", "Toast, butter, and a spoon of marmalade from Seville.")
        }

        val hit = service(world.proxy).filesContaining("marmalade", 10).matches().single()

        assertEquals("/recipes/breakfast.md", hit.filePath.get())
        assertTrue("marmalade" in hit.snippet.get(), hit.snippet.get())
        assertEquals(FileTextMatch.Sources.TEXT_LAYER, hit.source.get())
        assertTrue(hit.scorePerMille.get() in 0L..1000L)
        // The content the text was indexed from — what joins a hit to its amount mentions (A2).
        assertEquals("c2", hit.contentId.get())
    }

    /**
     * ⚠⚠ `drive-content-search.md` CS5-D6: text read out of pixels is shown only while text in images
     * is on — a switch-off hides it at once, before the pass that deletes it has run.
     */
    @Test
    fun aScansText_isFoundOnlyWhileTextInImagesIsOn() = runTest {
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            put("/scan.pdf", "c1", DocumentText.Extracted("Gesamtbetrag marmalade 45,90", FileTextMatch.Sources.OCR))
            put("/typed.txt", "c2", "marmalade")
        }
        val proxy = proxy(ContentSearchComponents(index, library.live)).apply {
            consentToDocumentText()
            write(InferenceCapability.TEXT_IN_IMAGES.realmConsent, true)
            write(InferenceCapability.TEXT_IN_IMAGES.deviceConsent, true, deviceId = CONTENT_SEARCH_DEVICE)
        }
        DocumentIndexer(index, { CONTENT_SEARCH_DEVICE }).index(proxy.executionContext, library.completeWalk())
        val service = service(proxy)

        val both = service.filesContaining("marmalade", 10).matches()
        assertEquals(setOf("/scan.pdf", "/typed.txt"), both.map { it.filePath.get() }.toSet())
        assertEquals(FileTextMatch.Sources.OCR, both.single { it.filePath.get() == "/scan.pdf" }.source.get())

        proxy.write(InferenceCapability.TEXT_IN_IMAGES.deviceConsent, false, deviceId = CONTENT_SEARCH_DEVICE)
        assertEquals(listOf("/typed.txt"), service.filesContaining("marmalade", 10).matches().map { it.filePath.get() })
    }

    @Test
    fun theBetterMatchComesFirst() = runTest {
        // ⚠ The stronger match is seeded LAST, so insertion order cannot pass for a ranking.
        val world = indexed {
            put("/once.txt", "c1", "marmalade")
            put("/none.txt", "c2", "jam")
            put("/thrice.txt", "c3", "marmalade marmalade marmalade")
        }

        val paths = service(world.proxy).filesContaining("marmalade", 10).matches().map { it.filePath.get() }

        assertEquals(listOf("/thrice.txt", "/once.txt"), paths)
    }

    /** ⚠ A query nothing matches is an empty SUCCESS: the device looked, and that is the answer. */
    @Test
    fun aQueryNothingMatchesIsAnEmptySuccess() = runTest {
        val world = indexed { put("/a.txt", "c1", "apricots") }

        assertEquals(emptyList(), service(world.proxy).filesContaining("xylophone", 10).matches())
    }

    /** ⚠ Asking for nothing is not an unavailable feature — even where every refusal would apply. */
    @Test
    fun anEmptyQueryOrANonPositiveLimitReturnsNothingAndRefusesNothing() = runTest {
        val service = service(proxy(components = null))

        assertEquals(emptyList(), service.filesContaining("", 10).matches())
        assertEquals(emptyList(), service.filesContaining("   \n", 10).matches())
        assertEquals(emptyList(), service.filesContaining("marmalade", 0).matches())
        assertEquals(emptyList(), service.filesContaining("marmalade", -3).matches())
    }

    /** ⚠⚠ A platform with no index says so — and says it before it mentions a switch. */
    @Test
    fun aPlatformWithNoIndexAnswersNoIndexEvenWithoutConsent() = runTest {
        val withoutConsent = service(proxy(components = null))
        val withConsent = service(proxy(components = null).apply { consentToDocumentText() })

        assertEquals(ContentSearchUnavailable.Reasons.NO_INDEX, withoutConsent.filesContaining("marmalade", 10).errorReason())
        assertEquals(ContentSearchUnavailable.Reasons.NO_INDEX, withConsent.filesContaining("marmalade", 10).errorReason())
    }

    /** ⚠⚠ A switched-off feature is an error, never "nothing matched". */
    @Test
    fun withoutConsentTheOpRefusesRatherThanReturningNothing() = runTest {
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/a.txt", "c1", "marmalade") }
        index.put(index.generation(), "c1", PLAIN_TEXT, "marmalade", "textLayer", false)
        index.link(index.generation(), "/a.txt", "c1")
        val proxy = proxy(ContentSearchComponents(index, library.live))

        assertEquals(ContentSearchUnavailable.Reasons.NO_CONSENT, service(proxy).filesContaining("marmalade", 10).errorReason())
        // The realm's yes alone is not this device's.
        proxy.write(capability.realmConsent, true)
        assertEquals(ContentSearchUnavailable.Reasons.NO_CONSENT, service(proxy).filesContaining("marmalade", 10).errorReason())
        assertEquals(1, index.indexedCount(), "an absent consent row is not a withdrawal and deletes nothing")
    }

    /** ⚠⚠ An explicit withdrawal deletes the index at the op too — no pass may ever run again. */
    @Test
    fun anExplicitWithdrawalClearsTheIndexWhenTheOpIsAsked() = runTest {
        val world = indexed { put("/a.txt", "c1", "marmalade") }
        world.proxy.write(capability.deviceConsent, false, deviceId = CONTENT_SEARCH_DEVICE)

        assertEquals(
            ContentSearchUnavailable.Reasons.NO_CONSENT,
            service(world.proxy).filesContaining("marmalade", 10).errorReason(),
        )
        assertEquals(0, world.index.indexedCount())
        assertEquals(emptyList(), world.index.links(10, 0))
    }

    @Test
    fun withConsentAndNothingIndexedTheOpAnswersNotIndexed() = runTest {
        val proxy = proxy(ContentSearchComponents(InMemoryTextIndex(), FakeLibrary().live)).apply { consentToDocumentText() }

        assertEquals(ContentSearchUnavailable.Reasons.NOT_INDEXED, service(proxy).filesContaining("marmalade", 10).errorReason())
    }

    /**
     * An index holding only the text of files that are gone, and no pass through this library, has
     * not indexed it. (Written directly, as a pass that did not reach the end would leave it.)
     */
    @Test
    fun anIndexOfOnlyDeletedFilesAnswersNotIndexed() = runTest {
        val index = InMemoryTextIndex().apply {
            val g = generation()
            put(g, "c1", PLAIN_TEXT, "marmalade", "textLayer", false)
            link(g, "/a.txt", "c1")
        }
        val proxy = proxy(ContentSearchComponents(index, FakeLibrary().live)).apply { consentToDocumentText() }

        assertEquals(
            ContentSearchUnavailable.Reasons.NOT_INDEXED,
            service(proxy).filesContaining("marmalade", 10).errorReason(),
        )
    }

    // ── the completed-pass marker (`drive-content-search.md` §17) ───────────────────────────

    /**
     * ⚠⚠ A library with nothing this build can read — every document a PDF on a phone — after a
     * pass that went through all of it: an honest empty result, never "nothing indexed yet" for
     * ever.
     */
    @Test
    fun afterACompletedPass_anIndexWithNoText_answersAnEmptyResult_notNotIndexed() = runTest {
        val world = indexed { put("/scan.pdf", "c1", DocumentText.Failed("no reader for this format here")) }
        assertEquals(0, world.index.indexedCount(), "precondition: nothing readable")
        assertTrue(world.index.passCompleted(), "precondition: the pass completed")

        assertEquals(emptyList(), service(world.proxy).filesContaining("marmalade", 10).matches())
    }

    /** ⚠ A pass that did not reach the end of a complete walk says nothing about the library. */
    @Test
    fun beforeAnyPassHasCompleted_anEmptyIndexStillAnswersNotIndexed() = runTest {
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/scan.pdf", "c1", DocumentText.Failed("no reader")) }
        val proxy = proxy(ContentSearchComponents(index, library.live)).apply { consentToDocumentText() }
        DocumentIndexer(index, { CONTENT_SEARCH_DEVICE }).index(proxy.executionContext, library.partialWalk())

        assertEquals(false, index.passCompleted())
        assertEquals(ContentSearchUnavailable.Reasons.NOT_INDEXED, service(proxy).filesContaining("marmalade", 10).errorReason())
    }

    /** After a completed pass, documents deleted since leave an empty result, not `notIndexed`. */
    @Test
    fun afterACompletedPass_documentsDeletedSince_leaveAnEmptyResult() = runTest {
        val world = indexed { put("/a.txt", "c1", "marmalade") }
        world.library.files.clear()

        assertEquals(emptyList(), service(world.proxy).filesContaining("marmalade", 10).matches())
    }

    /** ⚠⚠ A withdrawal takes the marker with the index: switched back on, nothing has been looked at. */
    @Test
    fun aWithdrawal_clearsTheCompletedMarker() = runTest {
        val world = indexed { put("/scan.pdf", "c1", DocumentText.Failed("no reader")) }
        world.proxy.write(capability.deviceConsent, false, deviceId = CONTENT_SEARCH_DEVICE)
        assertEquals(ContentSearchUnavailable.Reasons.NO_CONSENT, service(world.proxy).filesContaining("marmalade", 10).errorReason())

        world.proxy.write(capability.deviceConsent, true, deviceId = CONTENT_SEARCH_DEVICE)

        assertEquals(false, world.index.passCompleted())
        assertEquals(ContentSearchUnavailable.Reasons.NOT_INDEXED, service(world.proxy).filesContaining("marmalade", 10).errorReason())
    }

    /** ⚠⚠ A realm wipe (`wipeDerivedInferenceState` clears the index) takes the marker too. */
    @Test
    fun aRealmWipe_clearsTheCompletedMarker() = runTest {
        val world = indexed { put("/scan.pdf", "c1", DocumentText.Failed("no reader")) }

        world.index.clear()

        assertEquals(ContentSearchUnavailable.Reasons.NOT_INDEXED, service(world.proxy).filesContaining("marmalade", 10).errorReason())
    }

    @Test
    fun anIndexOutOfStepIsItsOwnReason() = runTest {
        val world = indexed { put("/a.txt", "c1", "marmalade") }
        world.index.breakStep("built with another tokenizer")

        assertEquals(
            ContentSearchUnavailable.Reasons.INDEX_OUT_OF_STEP,
            service(world.proxy).filesContaining("marmalade", 10).errorReason(),
        )
    }

    /** An index that fails while it is being read is out of step, not an empty answer. */
    @Test
    fun anIndexThatCannotBeReadIsOutOfStepNotEmpty() = runTest {
        val broken = object : TextIndex by InMemoryTextIndex() {
            override suspend fun indexedCount(): Int = throw TextIndexOutOfStep("read failed: disk I/O error")
        }
        val proxy = proxy(ContentSearchComponents(broken, FakeLibrary().live)).apply { consentToDocumentText() }

        assertEquals(
            ContentSearchUnavailable.Reasons.INDEX_OUT_OF_STEP,
            service(proxy).filesContaining("marmalade", 10).errorReason(),
        )
    }

    @Test
    fun aClosedStoreGateIsOutOfStep() = runTest {
        val world = indexed { put("/a.txt", "c1", "marmalade") }
        storeGate = { false }

        assertEquals(
            ContentSearchUnavailable.Reasons.INDEX_OUT_OF_STEP,
            service(world.proxy).filesContaining("marmalade", 10).errorReason(),
        )
    }

    /**
     * ⚠⚠ A deleted file's words are not quoted. The index still holds them until a pass
     * reconciles — and no pass may run for hours — so the read filter is what makes a delete hold.
     */
    @Test
    fun aDeletedFileIsNotReturnedBeforeAnyPassHasRun() = runTest {
        val world = indexed {
            put("/kept.txt", "c1", "marmalade on toast")
            put("/deleted.txt", "c2", "marmalade, and a secret")
        }
        world.library.files.remove("/deleted.txt")

        val paths = service(world.proxy).filesContaining("marmalade", 10).matches().map { it.filePath.get() }

        assertEquals(listOf("/kept.txt"), paths)
    }

    /**
     * ⚠⚠ Nor an overwritten one. The path is live, but it carries other content now: the old text
     * shown for it would be words the file no longer holds.
     */
    @Test
    fun aFileOverwrittenSinceThePassIsNotAnsweredWithItsOldText() = runTest {
        val world = indexed {
            put("/kept.txt", "c1", "marmalade on toast")
            put("/rewritten.txt", "c2", "marmalade, in the old version")
        }
        world.library.files["/rewritten.txt"] = "c3"

        val paths = service(world.proxy).filesContaining("marmalade", 10).matches().map { it.filePath.get() }

        assertEquals(listOf("/kept.txt"), paths)
    }

    /** A dead hit costs a slot to nobody: the next live one moves up into the cap. */
    @Test
    fun deadHitsDoNotUseUpTheLimit() = runTest {
        val world = indexed {
            repeat(60) { i -> put("/dead$i.txt", "d$i", "marmalade ".repeat(5)) }
            put("/live1.txt", "l1", "marmalade")
            put("/live2.txt", "l2", "marmalade")
        }
        repeat(60) { i -> world.library.files.remove("/dead$i.txt") }

        val paths = service(world.proxy).filesContaining("marmalade", 2).matches().map { it.filePath.get() }

        assertEquals(setOf("/live1.txt", "/live2.txt"), paths.toSet())
    }

    @Test
    fun aCopyIsReturnedAtBothOfItsPaths() = runTest {
        val world = indexed {
            put("/a.txt", "c1", "marmalade")
            put("/backup/a.txt", "c1", "marmalade")
        }

        val paths = service(world.proxy).filesContaining("marmalade", 10).matches().map { it.filePath.get() }

        assertEquals(listOf("/a.txt", "/backup/a.txt"), paths.sorted())
        assertEquals(1, world.library.totalReads, "the copy's bytes were read")
    }

    /** ⚠⚠ The snippet is content on the wire, and it is capped whatever the document holds. */
    @Test
    fun aSnippetIsCappedAndTheNumberOfResultsIsToo() = runTest {
        val long = "x".repeat(5_000) + " marmalade " + "y".repeat(5_000)
        val world = indexed {
            repeat(FilesContaining.MAX_RESULTS + 20) { i -> put("/f$i.txt", "c$i", long) }
        }

        val hits = service(world.proxy).filesContaining("marmalade", 100_000).matches()

        assertEquals(FilesContaining.MAX_RESULTS, hits.size)
        assertTrue(hits.all { it.snippet.get().length <= FileTextMatch.MAX_SNIPPET_CHARS })
        assertTrue(hits.all { "marmalade" in it.snippet.get() })
    }

    /** The cap is the type's, not one index's care: an index that hands back a page is still cut. */
    @Test
    fun anIndexThatIgnoresTheSnippetCapIsCutAtTheWire() = runTest {
        val careless = object : TextIndex by InMemoryTextIndex() {
            override suspend fun indexedCount(): Int = 1
            override suspend fun links(limit: Int, offset: Int) = if (offset == 0) listOf("/a.txt" to "c1") else emptyList()
            override suspend fun pathsOf(contentId: String) = listOf("/a.txt")
            override suspend fun search(terms: List<String>, limit: Int, offset: Int, maxSnippetChars: Int) =
                if (offset == 0) listOf(TextHit("c1", "z".repeat(50_000), 0.5f, "textLayer")) else emptyList()
        }
        val library = FakeLibrary().apply { put("/a.txt", "c1", "irrelevant") }
        val proxy = proxy(ContentSearchComponents(careless, library.live)).apply { consentToDocumentText() }

        val hit = service(proxy).filesContaining("zzz", 10).matches().single()

        assertEquals(FileTextMatch.MAX_SNIPPET_CHARS, hit.snippet.get().length)
    }

    @Test
    fun aMatchTheIndexCouldNotRankCarriesZero() = runTest {
        val unranked = object : TextIndex by InMemoryTextIndex() {
            override suspend fun indexedCount(): Int = 1
            override suspend fun links(limit: Int, offset: Int) = if (offset == 0) listOf("/a.txt" to "c1") else emptyList()
            override suspend fun pathsOf(contentId: String) = listOf("/a.txt")
            override suspend fun search(terms: List<String>, limit: Int, offset: Int, maxSnippetChars: Int) =
                if (offset == 0) listOf(TextHit("c1", "東京", null, "textLayer")) else emptyList()
        }
        val library = FakeLibrary().apply { put("/a.txt", "c1", "irrelevant") }
        val proxy = proxy(ContentSearchComponents(unranked, library.live)).apply { consentToDocumentText() }

        assertEquals(0L, service(proxy).filesContaining("東京タワー", 10).matches().single().scorePerMille.get())
    }

    /**
     * ⚠⚠ A query of only words too short for the index would be a scan of every document's text
     * under the index's lock, on every keystroke: refused, with its own reason, never an empty list.
     */
    @Test
    fun aQueryOfOnlyShortWords_isRefusedAsTooShort_neverAnsweredEmpty() = runTest {
        val index = InMemoryTextIndex().apply {
            val g = generation()
            put(g, "c1", PLAIN_TEXT, "東京 ab cd", "textLayer", false)
            link(g, "/a.txt", "c1")
        }
        val library = FakeLibrary().apply { put("/a.txt", "c1", "東京 ab cd") }
        val proxy = proxy(ContentSearchComponents(index, library.live)).apply { consentToDocumentText() }

        assertEquals(ContentSearchUnavailable.Reasons.QUERY_TOO_SHORT, service(proxy).filesContaining("東京 ab", 10).errorReason())
        // A word long enough for the index beside them is a search as before: not refused.
        assertTrue(service(proxy).filesContaining("東京 abcd", 10) is TResult.Success<*>)
    }
}
