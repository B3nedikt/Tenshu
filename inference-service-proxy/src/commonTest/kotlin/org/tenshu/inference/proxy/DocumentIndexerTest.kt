package org.tenshu.inference.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.inference.IndexingPaused
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.common.inferenceServiceCommonModule
import org.tenshu.preference.common.preferenceServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The document pass (`drive-content-search.md` CS-1), with a fake extractor — the IN-4b method:
 * the walk, the stamps, the consent gate and the index are real, and the only fake is where the
 * text comes from.
 */
class DocumentIndexerTest {

    private val capability = InferenceCapability.TEXT_IN_DOCUMENTS

    private fun proxy(): TestProxy = TestProxy(
        schemaRegistry = createCoreTestRegistry().apply {
            registerConfig(preferenceServiceCommonModule)
            registerConfig(inferenceServiceCommonModule)
        },
    )

    private fun indexer(index: TextIndex?, gate: InferenceStoreGate = InferenceStoreGate.Unstamped) =
        DocumentIndexer(index, deviceId = { CONTENT_SEARCH_DEVICE }, storeGate = gate)

    private suspend fun TextIndex.find(term: String): List<String> =
        search(listOf(term), 50, 0, 160).map { it.contentId }

    @Test
    fun aDocumentIsExtractedAndBecomesSearchable() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            put("/notes.txt", "c1", "remember the marmalade")
            put("/other.md", "c2", "nothing of note")
        }

        val result = indexer(index).index(proxy.executionContext, library.completeWalk())

        assertEquals(2, result.indexed)
        assertEquals(listOf("c1"), index.find("marmalade"))
        assertEquals(listOf("/notes.txt"), index.pathsOf("c1"))
        assertEquals(PLAIN_TEXT, index.stampOf("c1"))
    }

    /**
     * ⚠⚠ The property a periodic pass is affordable on: a second pass over an unchanged library
     * reads **no bytes**. Counted at the seam, not taken from a number the indexer computed.
     */
    @Test
    fun aSecondPassOverAnUnchangedLibraryReadsNoBytes() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            put("/a.txt", "c1", "apricots")
            put("/b.txt", "c2", "quinces")
            put("/broken.txt", "c3", DocumentText.Failed("not text"))
            put("/empty.txt", "c4", "   ")
        }
        val indexer = indexer(index)
        indexer.index(proxy.executionContext, library.completeWalk())
        assertEquals(4, library.totalReads, "precondition: the first pass read every document once")

        val second = indexer.index(proxy.executionContext, library.completeWalk())

        assertEquals(4, library.totalReads, "the second pass read bytes: ${library.reads}")
        assertEquals(4, second.alreadyCurrent)
        assertEquals(0, second.indexed + second.failed + second.empty)
    }

    /** ⚠⚠ Consent is the pass's own gate: whoever calls it may be a timer that knows nothing. */
    @Test
    fun withNoConsentNothingIsReadAndNothingIsWritten() = runTest {
        val proxy = proxy()
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/a.txt", "c1", "apricots") }

        val result = indexer(index).index(proxy.executionContext, library.completeWalk())

        assertEquals(0, library.totalReads)
        assertEquals(1, result.skippedNoConsent)
        assertEquals(0, index.indexedCount())
        assertEquals(emptyList(), index.links(10, 0))
    }

    /** Both switches: the realm's yes alone is another device's answer, not this one's. */
    @Test
    fun theRealmSwitchAloneIsNotConsentForThisDevice() = runTest {
        val proxy = proxy().apply { write(capability.realmConsent, true) }
        val library = FakeLibrary().apply { put("/a.txt", "c1", "apricots") }

        val result = indexer(InMemoryTextIndex()).index(proxy.executionContext, library.completeWalk())

        assertEquals(0, library.totalReads)
        assertEquals(1, result.skippedNoConsent)
    }

    /** ⚠ Another capability's consent is not this one's: search-by-description does not index text. */
    @Test
    fun consentForAnotherCapabilityIndexesNoText() = runTest {
        val proxy = proxy().apply {
            write(InferenceCapability.SEMANTIC_IMAGE_SEARCH.realmConsent, true)
            write(InferenceCapability.SEMANTIC_IMAGE_SEARCH.deviceConsent, true, deviceId = CONTENT_SEARCH_DEVICE)
            write(InferenceCapability.TEXT_IN_IMAGES.realmConsent, true)
            write(InferenceCapability.TEXT_IN_IMAGES.deviceConsent, true, deviceId = CONTENT_SEARCH_DEVICE)
        }
        val library = FakeLibrary().apply { put("/a.txt", "c1", "apricots") }

        indexer(InMemoryTextIndex()).index(proxy.executionContext, library.completeWalk())

        assertEquals(0, library.totalReads)
    }

    /** ⚠⚠ A revocation takes effect at the next document, not at the next pass. */
    @Test
    fun consentWithdrawnMidPassStopsTheReads() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val library = FakeLibrary().apply {
            put("/a.txt", "c1", "apricots")
            put("/b.txt", "c2", "quinces")
            put("/c.txt", "c3", "medlars")
        }
        library.onRead = { path ->
            if (path == "/a.txt") proxy.write(capability.deviceConsent, false, deviceId = CONTENT_SEARCH_DEVICE)
        }

        val result = indexer(InMemoryTextIndex()).index(proxy.executionContext, library.completeWalk())

        assertEquals(1, library.totalReads, "documents were read after consent was withdrawn: ${library.reads}")
        assertEquals(2, result.skippedNoConsent)
    }

    /**
     * ⚠⚠ A failing extractor is a counted outcome, never the end of the pass — and the file is
     * stamped, or a format this device cannot read would be re-read at every pass for ever.
     */
    @Test
    fun anExtractorFailureIsCountedStampedAndDoesNotEndThePass() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            put("/broken.txt", "c1", DocumentText.Failed("not text"))
            put("/after.txt", "c2", "quinces")
        }
        val indexer = indexer(index)

        val first = indexer.index(proxy.executionContext, library.completeWalk())

        assertEquals(1, first.failed)
        assertEquals(1, first.indexed, "the document after the failure was not indexed")
        assertEquals(PLAIN_TEXT, index.stampOf("c1"), "the failed content carries no stamp")

        indexer.index(proxy.executionContext, library.completeWalk())
        assertEquals(1, library.reads["/broken.txt"], "a failed document was handed to the same extractor again")
    }

    /** ⚠⚠ The same for an extractor that THROWS — a parser meeting a hostile file. */
    @Test
    fun anExtractorThatThrowsIsCountedStampedAndDoesNotEndThePass() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            put("/hostile.txt", "c1", "never returned")
            put("/after.txt", "c2", "quinces")
        }
        library.onRead = { path -> if (path == "/hostile.txt") throw IllegalStateException("stack of a parser") }
        val indexer = indexer(index)

        val first = indexer.index(proxy.executionContext, library.completeWalk())

        assertEquals(1, first.failed)
        assertEquals(1, first.indexed)
        assertEquals(listOf("c2"), index.find("quinces"))

        indexer.index(proxy.executionContext, library.completeWalk())
        assertEquals(1, library.reads["/hostile.txt"])
    }

    /** A new version of the extractor looks again at what the old one failed on, and at everything else. */
    @Test
    fun aNewExtractorVersionReadsAgain() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            put("/a.txt", "c1", "apricots")
            put("/broken.txt", "c2", DocumentText.Failed("not text"))
        }
        val indexer = indexer(index)
        indexer.index(proxy.executionContext, library.completeWalk())

        val newer = ExtractorStamp("plainText", 2)
        indexer.index(proxy.executionContext, library.completeWalk(newer))

        assertEquals(4, library.totalReads)
        assertEquals(newer, index.stampOf("c1"))
        assertEquals(newer, index.stampOf("c2"))
    }

    /**
     * ⚠⚠ A file whose bytes are not on this device is counted, not downloaded — and NOT stamped:
     * the bytes may arrive, and then the next pass indexes them.
     */
    @Test
    fun aDocumentNotOnThisDeviceIsCountedAndLookedAtAgain() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/remote.txt", "c1", DocumentText.NotOnDevice) }
        val indexer = indexer(index)

        val first = indexer.index(proxy.executionContext, library.completeWalk())
        assertEquals(1, first.notOnDevice)
        assertNull(index.stampOf("c1"))

        library.put("/remote.txt", "c1", "the bytes arrived with marmalade")
        val second = indexer.index(proxy.executionContext, library.completeWalk())

        assertEquals(1, second.indexed)
        assertEquals(listOf("c1"), index.find("marmalade"))
    }

    @Test
    fun aReadThatFailedIsCountedAndNotStamped() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/a.txt", "c1", DocumentText.ReadFailed("EIO")) }

        val result = indexer(index).index(proxy.executionContext, library.completeWalk())

        assertEquals(1, result.readFailed)
        assertNull(index.stampOf("c1"))
    }

    /** ⚠⚠ CS-D8: a rename re-links and reads nothing; an overwrite is new content and is read. */
    @Test
    fun aRenameReadsNothingAndAnOverwriteReadsAgain() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/old.txt", "c1", "apricots") }
        val indexer = indexer(index)
        indexer.index(proxy.executionContext, library.completeWalk())

        // Renamed: the same content at another path.
        library.files.remove("/old.txt")
        library.put("/new.txt", "c1", "apricots")
        val renamed = indexer.index(proxy.executionContext, library.completeWalk())

        assertEquals(1, renamed.alreadyCurrent)
        assertEquals(0, library.reads["/new.txt"] ?: 0, "a rename read the file")
        assertEquals(listOf("/new.txt"), index.pathsOf("c1"))
        assertEquals(1, renamed.pathsForgotten)

        // Overwritten: the same path, other content.
        library.put("/new.txt", "c2", "quinces")
        val overwritten = indexer.index(proxy.executionContext, library.completeWalk())

        assertEquals(1, overwritten.indexed)
        assertEquals(listOf("c2"), index.find("quinces"))
        assertEquals(emptyList(), index.find("apricots"), "the replaced content's text is still searchable")
        assertEquals(1, overwritten.contentsForgotten)
    }

    @Test
    fun aFileWithNoContentIdIsCountedAndNotRead() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val library = FakeLibrary().apply { put("/a.txt", null, "apricots") }

        val result = indexer(InMemoryTextIndex()).index(proxy.executionContext, library.completeWalk())

        assertEquals(1, result.noContentId)
        assertEquals(0, library.totalReads)
    }

    /** A document the complete walk no longer returns, and that is not live, leaves the index. */
    @Test
    fun aDeletedDocumentsTextLeavesTheIndexAtTheNextCompletePass() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            put("/kept.txt", "c1", "apricots")
            put("/deleted.txt", "c2", "zanzibar")
        }
        val indexer = indexer(index)
        indexer.index(proxy.executionContext, library.completeWalk())

        library.files.remove("/deleted.txt")
        val result = indexer.index(proxy.executionContext, library.completeWalk())

        assertEquals(1, result.pathsForgotten)
        assertEquals(1, result.contentsForgotten)
        assertEquals(emptyList(), index.find("zanzibar"))
        assertEquals(listOf("c1"), index.find("apricots"))
    }

    /**
     * ⚠⚠ Deletion by absence needs a walk that read EVERYTHING. A partial walk — a subtree the
     * file walk could not read on a device mid-sync — that dropped what it did not return would
     * erase the index of documents the user still has.
     */
    @Test
    fun aPartialWalkForgetsNothing() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            put("/a.txt", "c1", "apricots")
            put("/b.txt", "c2", "quinces")
        }
        val indexer = indexer(index)
        indexer.index(proxy.executionContext, library.completeWalk())

        library.files.remove("/b.txt")
        val result = indexer.index(proxy.executionContext, library.partialWalk())

        assertEquals(0, result.pathsForgotten + result.contentsForgotten)
        assertEquals(listOf("c2"), index.find("quinces"))
    }

    /**
     * ⚠⚠ The second proof: a walk is not a snapshot (a move unlinks its source before it saves its
     * destination), so a path absent from a complete walk whose file is still live is kept.
     */
    @Test
    fun aPathTheWalkMissedButThatIsStillLiveIsKept() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            put("/a.txt", "c1", "apricots")
            put("/moving.txt", "c2", "quinces")
        }
        val indexer = indexer(index)
        indexer.index(proxy.executionContext, library.completeWalk())

        // The walk comes back without `/moving.txt`, and the point read still finds it.
        val walkWithoutIt = DocumentWalk.complete(library.documents().filter { it.filePath != "/moving.txt" }, library.live)
        val result = indexer.index(proxy.executionContext, walkWithoutIt)

        assertEquals(0, result.pathsForgotten)
        assertEquals(listOf("c2"), index.find("quinces"))
    }

    /** A liveness read that cannot answer drops nothing: "cannot tell" is not "all dead". */
    @Test
    fun aLivenessReadThatThrowsForgetsNothing() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            put("/a.txt", "c1", "apricots")
            put("/b.txt", "c2", "quinces")
        }
        val indexer = indexer(index)
        indexer.index(proxy.executionContext, library.completeWalk())

        val unanswering = LiveDocuments { _, _ -> throw IllegalStateException("the realm root does not read") }
        val result = indexer.index(
            proxy.executionContext,
            DocumentWalk.complete(library.documents().filter { it.filePath == "/a.txt" }, unanswering),
        )

        assertEquals(0, result.pathsForgotten + result.contentsForgotten)
        assertEquals(listOf("c2"), index.find("quinces"))
    }

    /**
     * ⚠⚠ A realm reset that lands while the pass is suspended in an extractor: the pass holds the
     * old realm's documents, and must write none of them into the cleared index.
     */
    @Test
    fun aPassThatOutlivesAClearWritesNothingAfterIt() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            put("/a.txt", "c1", "apricots of the old realm")
            put("/b.txt", "c2", "quinces of the old realm")
        }
        library.onRead = { path -> if (path == "/a.txt") index.clear() }

        val result = indexer(index).index(proxy.executionContext, library.completeWalk())

        assertTrue(result.indexLost)
        assertEquals(0, result.indexed, "a document that did not land was reported indexed")
        assertEquals(2, result.notAttempted)
        assertEquals(0, index.indexedCount())
        assertEquals(emptyList(), index.links(10, 0), "the old realm's paths were linked after the clear")
        assertEquals(1, library.totalReads, "the pass went on reading after the index was lost")
    }

    /** ⚠⚠ Switching the capability off deletes the index — the copy goes, it does not stop growing. */
    @Test
    fun anExplicitWithdrawalClearsTheIndex() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/a.txt", "c1", "apricots") }
        val indexer = indexer(index)
        indexer.index(proxy.executionContext, library.completeWalk())
        assertEquals(1, index.indexedCount())

        proxy.write(capability.realmConsent, false)
        val result = indexer.index(proxy.executionContext, library.completeWalk())

        assertTrue(result.clearedOnWithdrawal)
        assertEquals(0, index.indexedCount())
        assertEquals(emptyList(), index.links(10, 0))
    }

    /** ⚠ Absence is not withdrawal: a consent row that was never written deletes nothing. */
    @Test
    fun consentThatWasNeverGivenDeletesNothing() = runTest {
        val proxy = proxy()
        val index = InMemoryTextIndex()
        index.put(index.generation(), "c1", PLAIN_TEXT, "apricots", "textLayer", false)

        val result = indexer(index).index(proxy.executionContext, FakeLibrary().completeWalk())

        assertFalse(result.clearedOnWithdrawal)
        assertEquals(1, index.indexedCount())
    }

    @Test
    fun aPauseStopsThePassAndForgetsNothing() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            put("/a.txt", "c1", "apricots")
            put("/b.txt", "c2", "quinces")
        }
        val indexer = indexer(index)
        indexer.index(proxy.executionContext, library.completeWalk())
        library.files.remove("/b.txt")
        proxy.write(IndexingPaused, true, deviceId = CONTENT_SEARCH_DEVICE)

        val result = indexer.index(proxy.executionContext, library.completeWalk())

        assertTrue(result.paused)
        assertEquals(1, result.notAttempted)
        assertEquals(0, result.pathsForgotten, "a paused pass reconciled")
    }

    /** An index out of step is rebuilt by the pass, never searched and never added to as it is. */
    @Test
    fun anIndexOutOfStepIsRebuiltByThePass() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        index.put(index.generation(), "old", PLAIN_TEXT, "text in a form this build does not read", "textLayer", false)
        index.breakStep("another tokenizer")
        val library = FakeLibrary().apply { put("/a.txt", "c1", "apricots") }

        val result = indexer(index).index(proxy.executionContext, library.completeWalk())

        assertTrue(result.rebuilt)
        assertEquals(1, result.indexed)
        assertNull(index.stampOf("old"))
        assertEquals(listOf("c1"), index.find("apricots"))
    }

    /** A platform with no index, or a closed gate: a counted no-op that reads nothing. */
    @Test
    fun withNoIndexOrAClosedGateNothingIsRead() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val library = FakeLibrary().apply { put("/a.txt", "c1", "apricots") }

        val none = indexer(index = null).index(proxy.executionContext, library.completeWalk())
        val index = InMemoryTextIndex()
        val closed = indexer(index, gate = { false }).index(proxy.executionContext, library.completeWalk())

        assertTrue(none.noIndex && closed.noIndex)
        assertEquals(0, library.totalReads)
        assertEquals(0, index.indexedCount())
    }

    @Test
    fun everyDocumentWalkedLandsInExactlyOneCounter() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val library = FakeLibrary().apply {
            put("/a.txt", "c1", "apricots")
            put("/b.txt", "c2", "  ")
            put("/c.txt", "c3", DocumentText.Failed("x"))
            put("/d.txt", "c4", DocumentText.NotOnDevice)
            put("/e.txt", "c5", DocumentText.ReadFailed("x"))
            put("/f.txt", null, "no id")
            put("/g.txt", "c1", "apricots")
            put("/h.txt", "c8", DocumentText.Extracted("long", "textLayer", truncated = true))
        }

        val r = indexer(InMemoryTextIndex()).index(proxy.executionContext, library.completeWalk())

        assertEquals(
            r.documentsWalked,
            r.indexed + r.alreadyCurrent + r.empty + r.notOnDevice + r.readFailed + r.failed + r.noContentId +
                r.skippedNoConsent + r.notAttempted,
            r.summaryLine(),
        )
        assertEquals(1, r.truncated)
        assertEquals(1, r.alreadyCurrent, "the copy of c1 was read again")
    }

    /**
     * ⚠⚠ A write that was tried and failed is one document's problem. It used to be answered like a
     * lost index, so a full disk ended every pass at the same document and skipped the reconcile.
     */
    @Test
    fun aWriteThatFails_isCounted_leftUnstamped_andDoesNotEndThePass() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val real = InMemoryTextIndex()
        val index = object : TextIndex by real {
            override suspend fun put(
                generation: Long, contentId: String, extractor: ExtractorStamp, text: String, source: String, truncated: Boolean,
            ): Boolean =
                if (contentId == "c1") throw TextIndexWriteFailed("the disk is full")
                else real.put(generation, contentId, extractor, text, source, truncated)
        }
        val library = FakeLibrary().apply {
            put("/a.txt", "c1", "apricots")
            put("/b.txt", "c2", "quinces")
        }

        val result = indexer(index).index(proxy.executionContext, library.completeWalk())

        assertEquals(1, result.writeFailed, result.summaryLine())
        assertEquals(1, result.indexed, "the document after the failed one was still indexed")
        assertEquals(false, result.indexLost)
        assertEquals(null, real.stampOf("c1"), "unstamped, so the next pass reads it again")
        assertEquals(listOf("c2"), real.find("quinces"))
    }

    /** ⚠⚠ An index that did not open THIS time is not rebuilt: a rebuild deletes every indexed document. */
    @Test
    fun anIndexThatWillNotOpenThisTime_isLeftAlone_notRebuilt() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val real = InMemoryTextIndex()
        var rebuilds = 0
        val index = object : TextIndex by real {
            override suspend fun state(): TextIndexState = TextIndexState.Unavailable("no file descriptors")
            override suspend fun rebuild() { rebuilds++ }
        }
        val library = FakeLibrary().apply { put("/a.txt", "c1", "apricots") }

        val result = indexer(index).index(proxy.executionContext, library.completeWalk())

        assertEquals(0, rebuilds)
        assertEquals(true, result.indexUnavailable)
        assertEquals(0, library.totalReads, "nothing is read for an index that cannot take it")
        assertEquals(1, result.notAttempted)
    }

    /** ⚠⚠ After a write that did not land, nothing is forgotten: the link that failed may be the only one left. */
    @Test
    fun afterAFailedWrite_theReconcileForgetsNothing() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val real = InMemoryTextIndex()
        val moved = FakeLibrary().apply { put("/old/a.txt", "c1", "apricots") }
        indexer(real).index(proxy.executionContext, moved.completeWalk())
        assertEquals(listOf("c1"), real.find("apricots"), "precondition")

        // The file moved; the pass sees only the new path, and linking it fails.
        val index = object : TextIndex by real {
            override suspend fun link(generation: Long, filePath: String, contentId: String): Boolean =
                throw TextIndexWriteFailed("the disk is full")
        }
        val after = FakeLibrary().apply { put("/new/a.txt", "c1", "apricots") }
        val result = indexer(index).index(proxy.executionContext, after.completeWalk())

        assertEquals(1, result.writeFailed, result.summaryLine())
        assertEquals(0, result.contentsForgotten, "the text was dropped as unlinked: ${result.summaryLine()}")
        assertEquals(listOf("c1"), real.find("apricots"))
    }

    /** A disk that fails every write must not have every document read and extracted for nothing. */
    @Test
    fun aRunOfFailedWrites_endsThePass() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val real = InMemoryTextIndex()
        val index = object : TextIndex by real {
            override suspend fun put(
                generation: Long, contentId: String, extractor: ExtractorStamp, text: String, source: String, truncated: Boolean,
            ): Boolean = throw TextIndexWriteFailed("the disk is full")
        }
        val library = FakeLibrary().apply { repeat(10) { put("/f$it.txt", "c$it", "text $it") } }

        val result = indexer(index).index(proxy.executionContext, library.completeWalk())

        assertEquals(3, result.writeFailed, result.summaryLine())
        assertEquals(3, library.totalReads, "documents were still read after the disk had failed three times running")
    }

    /** A read of the index that fails mid-pass ends the pass with an answer, never an escaped throw. */
    @Test
    fun anIndexThatStopsAnsweringMidPass_endsThePassWithoutThrowing() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val real = InMemoryTextIndex()
        val index = object : TextIndex by real {
            override suspend fun stampOf(contentId: String): ExtractorStamp? = throw TextIndexOutOfStep("read failed")
        }
        val library = FakeLibrary().apply { put("/a.txt", "c1", "apricots") }

        val result = indexer(index).index(proxy.executionContext, library.completeWalk())

        assertEquals(true, result.indexUnavailable)
    }

    // ── the completed-pass marker (`drive-content-search.md` §17) ───────────────────────────

    /** ⚠⚠ Only a pass that reached the end of a complete walk under consent marks the index. */
    @Test
    fun aCompletePass_marksTheIndexAsThroughTheLibrary_evenWithNothingReadable() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/scan.pdf", "c1", DocumentText.Failed("no reader")) }

        val result = indexer(index).index(proxy.executionContext, library.completeWalk())

        assertTrue(result.completed)
        assertTrue(index.passCompleted())
    }

    /** A failed read says nothing about the content, so "nothing matched" would be a claim never checked. */
    @Test
    fun aPassWithAFailedRead_doesNotMarkTheIndex() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            put("/a.txt", "c1", "apricots")
            put("/b.txt", "c2", DocumentText.ReadFailed("EIO"))
        }

        val result = indexer(index).index(proxy.executionContext, library.completeWalk())

        assertEquals(1, result.readFailed, "precondition")
        assertEquals(false, result.completed)
        assertEquals(false, index.passCompleted())
    }

    @Test
    fun aPartialWalk_doesNotMarkTheIndex() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/a.txt", "c1", "apricots") }

        val result = indexer(index).index(proxy.executionContext, library.partialWalk())

        assertEquals(false, result.completed)
        assertEquals(false, index.passCompleted())
    }

    @Test
    fun aPassThatStopsBeforeTheEnd_doesNotMarkTheIndex() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        var idle = true
        val library = FakeLibrary().apply {
            put("/a.txt", "c1", "apricots")
            put("/b.txt", "c2", "quinces")
            onRead = { idle = false }
        }
        val indexer = DocumentIndexer(index, deviceId = { CONTENT_SEARCH_DEVICE }, conditions = IndexingConditions { idle })

        val result = indexer.index(proxy.executionContext, library.completeWalk())

        assertTrue(result.deferred, "precondition")
        assertEquals(false, index.passCompleted())
    }

    @Test
    fun withNoConsent_thePassDoesNotMarkTheIndex() = runTest {
        val proxy = proxy()
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/a.txt", "c1", "apricots") }

        indexer(index).index(proxy.executionContext, library.completeWalk())

        assertEquals(false, index.passCompleted())
    }

    /** ⚠⚠ A withdrawal found by a pass deletes the marker with everything else. */
    @Test
    fun aWithdrawalFoundByAPass_clearsTheMarker() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/a.txt", "c1", "apricots") }
        indexer(index).index(proxy.executionContext, library.completeWalk())
        assertTrue(index.passCompleted(), "precondition")

        proxy.write(capability.deviceConsent, false, deviceId = CONTENT_SEARCH_DEVICE)
        indexer(index).index(proxy.executionContext, library.completeWalk())

        assertEquals(false, index.passCompleted())
    }

    /** ⚠ And one found before any walk — the scheduled op's `hasWork` — too. */
    @Test
    fun aWithdrawalFoundBeforeAWalk_clearsTheMarker() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        indexer(index).index(proxy.executionContext, FakeLibrary().completeWalk())
        assertTrue(index.passCompleted(), "precondition")

        proxy.write(capability.deviceConsent, false, deviceId = CONTENT_SEARCH_DEVICE)

        assertEquals(DocumentPassReadiness.NO_CONSENT, indexer(index).readiness(proxy.executionContext))
        assertEquals(false, index.passCompleted())
    }

    /** Counts what touches the index's storage: what opens (and so creates) its file. */
    private class Touches(private val inner: TextIndex = InMemoryTextIndex()) : TextIndex by inner {
        var count = 0
        override suspend fun contentIdsFrom(source: String): List<String> { count++; return inner.contentIdsFrom(source) }
        override suspend fun forgetContents(contentIds: Collection<String>): Int { count++; return inner.forgetContents(contentIds) }
        override suspend fun clear() { count++; inner.clear() }
    }

    /**
     * ⚠⚠ A closed store gate keeps every withdrawal step off the index (`drive-content-search.md`
     * §21): on iOS it is a realm custody, closed with no realm or when its directory would be backed
     * up, and touching the index there creates its file.
     */
    @Test
    fun aClosedGate_keepsWithdrawalsOffTheIndex() = runTest {
        val proxy = proxy().apply {
            consentToDocumentText()
            write(InferenceCapability.TEXT_IN_IMAGES.deviceConsent, false, deviceId = CONTENT_SEARCH_DEVICE)
            write(capability.deviceConsent, false, deviceId = CONTENT_SEARCH_DEVICE)
        }
        val closed = Touches()
        assertEquals(DocumentPassReadiness.NO_CONSENT, indexer(closed, gate = { false }).readiness(proxy.executionContext))
        indexer(closed, gate = { false }).index(proxy.executionContext, FakeLibrary().completeWalk())
        assertEquals(0, closed.count, "a closed gate's index was touched")

        // Anti-vacuity: an open gate takes the same withdrawals to the index.
        val open = Touches()
        indexer(open).readiness(proxy.executionContext)
        assertTrue(open.count >= 2, "the withdrawals never reach an open index (${open.count})")
        val before = open.count
        indexer(open).index(proxy.executionContext, FakeLibrary().completeWalk())
        assertTrue(open.count > before, "the pass's withdrawal never clears an open index")
    }

    /** ⚠⚠ The status asks the gate too: reading the state opens the index and makes its file. */
    @Test
    fun aClosedGate_keepsTheStatusOffTheIndex() = runTest {
        var opened = 0
        val counted = object : TextIndex by InMemoryTextIndex() {
            override suspend fun state(): TextIndexState { opened++; return TextIndexState.Ready }
        }
        assertNull(indexer(counted, gate = { false }).indexStatus())
        assertEquals(0, opened, "a closed gate's index was opened for its status")

        // Anti-vacuity: an open gate reads it.
        assertNotNull(indexer(counted).indexStatus())
        assertTrue(opened > 0)
    }
}

