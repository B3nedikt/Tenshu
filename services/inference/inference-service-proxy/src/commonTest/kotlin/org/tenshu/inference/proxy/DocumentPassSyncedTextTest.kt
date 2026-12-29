package org.tenshu.inference.proxy

import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.entity.getDataIdHash
import org.tenshu.inference.ExtractedTextMark
import org.tenshu.inference.FileTextMatch
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.InferenceService
import org.tenshu.inference.common.inferenceServiceCommonModule
import org.tenshu.preference.common.preferenceServiceCommonModule
import org.tenshu.sync.common.TombstoneEmitter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The document pass sharing text across devices (`drive-content-search.md` §24, CS3-D5): what it
 * indexes from, what it publishes, and when it forgets a mark (CS3-D3).
 */
class DocumentPassSyncedTextTest {

    private val capability = InferenceCapability.TEXT_IN_DOCUMENTS

    private fun proxy(): TestProxy = TestProxy(
        schemaRegistry = createCoreTestRegistry().apply {
            registerConfig(preferenceServiceCommonModule)
            registerConfig(inferenceServiceCommonModule)
        },
    ).apply { consentToDocumentText() }

    /**
     * The relay's text slots, as a map keyed by content (the text layer) or `"$content/ocr"`; every
     * publish is recorded the same way.
     */
    private class FakeStore : SyncedTextStore {
        val relay = HashMap<String, SyncedTextRead>()
        val published = mutableListOf<Pair<String, SyncedDocumentText>>()
        val reads = mutableListOf<String>()
        var accepts = true
        var syncs = true
        var onPublish: (SessionContext) -> Unit = {}

        override fun canPublish(): Boolean = syncs

        val withdrawn = mutableListOf<String>()
        var withdrawals = true
        var localDrops = 0
        val kindDrops = mutableListOf<Pair<String, Set<String>>>()

        private fun key(contentId: String, kind: String) = if (kind == SyncedText.KIND_LAYER) contentId else "$contentId/$kind"

        override suspend fun withdraw(sessionContext: SessionContext, filePath: String, contentId: String, kind: String): Boolean {
            if (!withdrawals || !syncs) return false
            withdrawn += key(contentId, kind)
            relay[key(contentId, kind)] = SyncedTextRead.Missing
            return true
        }

        override fun dropLocalCopies() {
            localDrops++
        }

        override fun dropLocalCopies(kind: String, contentIds: Collection<String>) {
            kindDrops += kind to contentIds.toSet()
        }

        override suspend fun read(sessionContext: SessionContext, filePath: String, contentId: String, kind: String): SyncedTextRead {
            reads += key(contentId, kind)
            return relay[key(contentId, kind)] ?: SyncedTextRead.Missing
        }

        override suspend fun publish(sessionContext: SessionContext, filePath: String, contentId: String, kind: String, text: SyncedDocumentText): Boolean {
            onPublish(sessionContext)
            if (!accepts) return false
            published += key(contentId, kind) to text
            relay[key(contentId, kind)] = SyncedTextRead.Present(text)
            return true
        }
    }

    private class RecordingEmitter(var answer: Boolean = true) : TombstoneEmitter {
        val targets = mutableListOf<TombstoneEmitter.Target>()
        override fun emit(targetEntityId: DataId, targetEntityType: String, revokedDeviceId: String?): String? =
            emit(targetEntityId.getDataIdHash().toString(), targetEntityType, revokedDeviceId)
        override fun emit(targetEntityIdHash: String, targetEntityType: String, revokedDeviceId: String?): String = "block"
        override fun emitWithCascade(targetEntityId: DataId, targetEntityType: String, cascadedEntityIds: List<DataId>): String? =
            emit(targetEntityId, targetEntityType)
        override fun emitAll(targets: List<TombstoneEmitter.Target>): List<String>? {
            if (!answer) return null
            this.targets += targets
            return targets.map { "block" }
        }
    }

    private fun indexer(
        index: TextIndex?,
        store: FakeStore?,
        emitter: TombstoneEmitter? = null,
        mentions: Boolean = false,
    ) = DocumentIndexer(
        index,
        deviceId = { CONTENT_SEARCH_DEVICE },
        mentions = if (mentions) AmountMentionWriter() else null,
        syncedText = store?.let { SyncedText(it, tombstoneEmitter = { emitter }) },
    )

    private fun TestProxy.marks(): Set<String> = sessionContext.getArrayData(
        ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(context = tContext, type = TList.ID, relationId = InferenceService.Relations.EXTRACTED_TEXT_MARKS),
            isEntity = true,
            elementSchemaId = ExtractedTextMark.ID,
        ),
    )?.toList().orEmpty().mapTo(HashSet()) { (it as Entity<*>).getFieldValue<TString>(ExtractedTextMark.Fields.KEY).get() }

    private fun TestProxy.consentToTextInImages() {
        write(InferenceCapability.TEXT_IN_IMAGES.realmConsent, true)
        write(InferenceCapability.TEXT_IN_IMAGES.deviceConsent, true, deviceId = CONTENT_SEARCH_DEVICE)
    }

    private fun TestProxy.mark(contentId: String, kind: String = SyncedText.KIND_LAYER) {
        sessionContext.saveData(
            Entity.create<ExtractedTextMark>(context = tContext, composite = ExtractedTextMark.create(tContext, contentId, kind)),
        )
    }

    private suspend fun TextIndex.find(term: String): Set<String> =
        search(listOf(term), limit = 10, offset = 0, maxSnippetChars = 80).mapTo(HashSet()) { it.contentId }

    /** CS3-D5 case 3: no mark and the bytes here. Read, indexed, published, then marked. */
    @Test
    fun aDocumentNobodyPublished_isReadHere_publishedAndMarked() = runTest {
        val proxy = proxy()
        val store = FakeStore()
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/letter.txt", "c1", "dear landlord") }

        val result = indexer(index, store).index(proxy.sessionContext, library.completeWalk())

        assertEquals(1, library.totalReads)
        assertEquals(setOf("c1"), index.find("landlord"))
        assertEquals(listOf("c1"), store.published.map { it.first })
        assertEquals(SyncedDocumentText("dear landlord", PLAIN_TEXT.token, truncated = false), store.published.single().second)
        assertEquals(setOf(ExtractedTextMark.keyOf("c1", SyncedText.KIND_LAYER)), proxy.marks())
        assertEquals(1, result.textPublished, result.summaryLine())

        indexer(index, store).index(proxy.sessionContext, library.completeWalk())
        assertEquals(1, library.totalReads, "and then it is current")
        assertEquals(1, store.published.size)
    }

    /**
     * ⚠⚠ CS3-D5 case 1: a marked content is indexed from the published text EVEN WHERE THE BYTES ARE
     * HERE, so every device searches identical text — and its mentions are the publisher's.
     */
    @Test
    fun aMarkedDocument_isIndexedFromThePublishedText_andNotReadHere() = runTest {
        val proxy = proxy().apply { mark("c1") }
        val store = FakeStore().apply { relay["c1"] = SyncedTextRead.Present(SyncedDocumentText("SUMME EUR 4,48 published", "pdfText/3", truncated = true)) }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/rewe.pdf", "c1", "SUMME EUR 4,48 local") }

        val result = indexer(index, store, mentions = true).index(proxy.sessionContext, library.completeWalk())

        assertEquals(0, library.totalReads)
        assertEquals(setOf("c1"), index.find("published"))
        assertEquals(emptySet(), index.find("local"))
        assertEquals(0, result.mentions.written, "the publisher wrote this content's mentions")
        assertEquals(1, result.fromSyncedText, result.summaryLine())
        assertEquals(1, result.truncated)
        assertTrue(store.published.isEmpty())
    }

    /** ⚠⚠ An unanswered read is no absence: nothing read, nothing stamped, nothing published over it. */
    @Test
    fun aMarkedDocumentWhoseTextCannotBeFetchedNow_waits() = runTest {
        val proxy = proxy().apply { mark("c1") }
        val store = FakeStore().apply { relay["c1"] = SyncedTextRead.NotNow }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/letter.txt", "c1", "dear landlord") }

        val result = indexer(index, store).index(proxy.sessionContext, library.completeWalk())

        assertEquals(0, library.totalReads)
        assertNull(index.stampOf("c1"))
        assertTrue(store.published.isEmpty())
        assertEquals(1, result.awaitingText, result.summaryLine())

        store.relay["c1"] = SyncedTextRead.Present(SyncedDocumentText("dear landlord", PLAIN_TEXT.token, false))
        indexer(index, store).index(proxy.sessionContext, library.completeWalk())
        assertEquals(setOf("c1"), index.find("landlord"), "the next pass asks again")
    }

    /** ⚠ A mark of another slot (OCR text, CS-3b) says nothing about the text layer's. */
    @Test
    fun aMarkOfAnotherKind_isNotATextLayerMark() = runTest {
        val proxy = proxy()
        proxy.sessionContext.saveData(
            Entity.create<ExtractedTextMark>(context = proxy.tContext, composite = ExtractedTextMark.create(proxy.tContext, "c1", "ocr")),
        )
        val store = FakeStore().apply { relay["c1"] = SyncedTextRead.NotNow }
        val library = FakeLibrary().apply { put("/letter.txt", "c1", "dear landlord") }

        val result = indexer(InMemoryTextIndex(), store).index(proxy.sessionContext, library.completeWalk())

        assertEquals(0, result.awaitingText, result.summaryLine())
        assertEquals(1, library.totalReads)
        assertTrue(store.reads.isEmpty())
    }

    /** CS3-D5 case 2: marked, the blob gone or withdrawn, the bytes here. Read and published again. */
    @Test
    fun aMarkedDocumentWhoseTextIsMissing_isReadHereAndPublishedAgain() = runTest {
        val proxy = proxy().apply { mark("c1") }
        val store = FakeStore().apply { relay["c1"] = SyncedTextRead.Missing }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/letter.txt", "c1", "dear landlord") }

        indexer(index, store).index(proxy.sessionContext, library.completeWalk())

        assertEquals(1, library.totalReads)
        assertEquals(listOf("c1"), store.published.map { it.first })
    }

    /** ⚠ A publish that did not land leaves no mark, and the next pass reads and publishes again. */
    @Test
    fun aPublishThatDidNotLand_isTriedAgainByTheNextPass() = runTest {
        val proxy = proxy()
        val store = FakeStore().apply { accepts = false }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/letter.txt", "c1", "dear landlord") }

        indexer(index, store).index(proxy.sessionContext, library.completeWalk())
        assertEquals(setOf("c1"), index.find("landlord"), "indexed here all the same")
        assertEquals(emptySet(), proxy.marks())

        store.accepts = true
        indexer(index, store).index(proxy.sessionContext, library.completeWalk())
        assertEquals(2, library.totalReads)
        assertEquals(listOf("c1"), store.published.map { it.first })
        assertEquals(1, proxy.marks().size)
    }

    /** ⚠ The same for a blank document: "nothing here" is a verdict, and it is published. */
    @Test
    fun aBlankDocumentThatDidNotPublish_isTriedAgain_andABlankIsPublished() = runTest {
        val proxy = proxy()
        val store = FakeStore().apply { accepts = false }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/empty.txt", "c1", "   ") }

        indexer(index, store).index(proxy.sessionContext, library.completeWalk())
        store.accepts = true
        indexer(index, store).index(proxy.sessionContext, library.completeWalk())

        assertEquals(2, library.totalReads)
        assertEquals("   ", store.published.single().second.text)
    }

    /**
     * ⚠⚠ Never a failure (another reader may do better). Each kind to its own slot (§24.10): an
     * image's text to the OCR slot alone, a scan's to the OCR slot beside its empty layer, a mixed
     * PDF's layer pages to the layer and the whole document to the OCR slot. A photo with no text
     * in it publishes nothing.
     */
    @Test
    fun failuresAreNeverPublished_andEachKindGoesToItsOwnSlot() = runTest {
        val proxy = proxy().apply { consentToTextInImages() }
        val store = FakeStore()
        val library = FakeLibrary().apply {
            put("/broken.pdf", "c1", DocumentText.Failed("malformed"))
            put("/receipt.jpg", "c2", DocumentText.Extracted("SUMME 4,48", FileTextMatch.Sources.OCR, mentionsNeedATotal = true))
            put("/scan.pdf", "c3", DocumentText.Extracted("scanned page", FileTextMatch.Sources.OCR))
            put(
                "/mixed.pdf",
                "c4",
                DocumentText.Extracted("typed page\nscanned page", FileTextMatch.Sources.OCR, mentionText = "typed page", mentionsFromPixels = false),
            )
            put("/photo.jpg", "c5", DocumentText.Extracted("", FileTextMatch.Sources.OCR))
        }

        indexer(InMemoryTextIndex(), store).index(proxy.sessionContext, library.completeWalk())

        assertEquals(
            mapOf("c2/ocr" to "SUMME 4,48", "c3" to "", "c3/ocr" to "scanned page", "c4" to "typed page", "c4/ocr" to "typed page\nscanned page"),
            store.published.associate { (key, text) -> key to text.text },
        )
        assertEquals(
            setOf("c2/ocr", "c3/layer", "c3/ocr", "c4/layer", "c4/ocr"),
            proxy.marks(),
        )
    }

    /**
     * A photo's caption (`photos-embedded-captions.md` CAP-D4): the extractor names its layer. ⚠⚠ A
     * photo with no caption publishes nothing, whichever reader read it: a library of uncaptioned
     * photos must not become a realm of empty blobs. A captioned one publishes its caption as its
     * layer, and with OCR, the caption and the OCR text together to the OCR slot.
     */
    @Test
    fun aCaptionIsTheLayerTheExtractorNames_andNoCaptionPublishesNothing() = runTest {
        val proxy = proxy().apply { consentToTextInImages() }
        val store = FakeStore()
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            // The plain caption reader, with and without a caption.
            put("/lake.jpg", "c1", DocumentText.Extracted("Lake at dawn", FileTextMatch.Sources.TEXT_LAYER, mentionText = "", layerGiven = true, layer = "Lake at dawn"))
            put("/plain.jpg", "c2", DocumentText.Extracted("", FileTextMatch.Sources.TEXT_LAYER, mentionText = "", layerGiven = true, layer = null))
            // The OCR reader carrying a caption, and carrying none.
            put(
                "/receipt.jpg",
                "c3",
                DocumentText.Extracted(
                    "Team dinner\n\nSUMME 4,48", FileTextMatch.Sources.OCR,
                    mentionsNeedATotal = true, layerGiven = true, layer = "Team dinner",
                ),
            )
            put("/sign.jpg", "c4", DocumentText.Extracted("EXIT", FileTextMatch.Sources.OCR, mentionsNeedATotal = true, layerGiven = true, layer = null))
        }

        indexer(index, store).index(proxy.sessionContext, library.completeWalk())

        assertEquals(
            mapOf(
                "c1" to "Lake at dawn",
                "c3" to "Team dinner",
                "c3/ocr" to "Team dinner\n\nSUMME 4,48",
                "c4/ocr" to "EXIT",
            ),
            store.published.associate { (key, text) -> key to text.text },
        )
        assertEquals(setOf("c1"), index.find("dawn"))
        assertEquals(setOf("c3"), index.find("dinner"))
    }

    /** ⚠⚠ Without `TEXT_IN_IMAGES` here, OCR text is neither published nor read: the layer is. */
    @Test
    fun withoutTextInImages_ocrTextIsNeitherPublishedNorRead() = runTest {
        val proxy = proxy().apply { mark("c1"); mark("c1", SyncedText.KIND_OCR) }
        val store = FakeStore().apply {
            relay["c1"] = SyncedTextRead.Present(SyncedDocumentText("typed page", "pdfText/3", false))
            relay["c1/ocr"] = SyncedTextRead.Present(SyncedDocumentText("typed page scanned page", "pdfOcr/3", false))
        }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            put("/mixed.pdf", "c1", DocumentText.NoReader)
            put("/receipt.jpg", "c2", DocumentText.Extracted("SUMME 4,48", FileTextMatch.Sources.OCR, mentionsNeedATotal = true))
        }

        indexer(index, store).index(proxy.sessionContext, library.completeWalk())

        assertEquals(listOf("c1"), store.reads)
        assertEquals(setOf("c1"), index.find("typed"))
        assertEquals(emptySet(), index.find("scanned"))
        assertTrue(store.published.isEmpty())
    }

    // ── §24.10: OCR text across devices ─────────────────────────────────────────────────────

    /**
     * ⚠⚠ A photo OCR'd before its caption was read (`photos-embedded-captions.md` §9): the synced
     * OCR text is from a reader without the caption, so the bytes are read here and the caption
     * published, not the old text indexed and stamped current. Without the bytes, the old text is
     * indexed as before.
     */
    @Test
    fun ocrTextFromAReaderWithoutTheCaption_isReadAgainHere_onlyWhileTheBytesAreHere() = runTest {
        val proxy = proxy().apply { consentToTextInImages(); mark("c1", SyncedText.KIND_OCR); mark("c2", SyncedText.KIND_OCR) }
        val store = FakeStore().apply {
            relay["c1/ocr"] = SyncedTextRead.Present(SyncedDocumentText("SUMME 4,48", "imageOcr/1", false))
            relay["c2/ocr"] = SyncedTextRead.Present(SyncedDocumentText("EXIT", "imageOcr/1", false))
        }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            put(
                "/receipt.jpg",
                "c1",
                DocumentText.Extracted(
                    "Team dinner\n\nSUMME 4,48", FileTextMatch.Sources.OCR,
                    mentionText = "SUMME 4,48", layerGiven = true, layer = "Team dinner",
                ),
            )
            put("/elsewhere.jpg", "c2", DocumentText.NotOnDevice)
        }
        val reader = ExtractorStamp("imageOcr+caption1", 1)
        val documents = library.files.map { (path, contentId) ->
            IndexableDocument(path, contentId, reader, readsPixels = true, rereadsSyncedOcr = { "+caption" !in it }) {
                library.reads[path] = (library.reads[path] ?: 0) + 1
                library.texts.getValue(path)
            }
        }

        indexer(index, store).index(proxy.sessionContext, DocumentWalk.complete(documents, library.live))

        assertEquals(setOf("c1"), index.find("dinner"))
        assertEquals(setOf("c2"), index.find("EXIT"), "bytes elsewhere: the synced text, as before")
        assertEquals(
            mapOf("c1" to "Team dinner", "c1/ocr" to "Team dinner\n\nSUMME 4,48"),
            store.published.associate { (key, text) -> key to text.text },
        )
    }

    /** Another device's OCR text is indexed here as OCR text, even where no reader here takes the file. */
    @Test
    fun anOcrMarkedDocument_isIndexedFromTheOcrText() = runTest {
        val proxy = proxy().apply { consentToTextInImages(); mark("c1", SyncedText.KIND_OCR) }
        val store = FakeStore().apply { relay["c1/ocr"] = SyncedTextRead.Present(SyncedDocumentText("SUMME 4,48", "imageOcr/1", false)) }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/receipt.jpg", "c1", DocumentText.NoReader) }

        val result = indexer(index, store).index(proxy.sessionContext, library.completeWalk())

        assertEquals(setOf("c1"), index.find("SUMME"))
        assertEquals(setOf("c1"), index.contentIdsFrom(FileTextMatch.Sources.OCR).toSet())
        assertEquals(1, result.fromSyncedText, result.summaryLine())
        assertEquals(0, library.totalReads)
    }

    /** ⚠⚠ A document indexed from its text layer is read again once an OCR mark arrives, and only then. */
    @Test
    fun aDocumentIndexedFromItsLayer_isReadAgainOnceAnOcrMarkArrives() = runTest {
        val proxy = proxy().apply { consentToTextInImages(); mark("c1") }
        val store = FakeStore().apply { relay["c1"] = SyncedTextRead.Present(SyncedDocumentText("typed page", "pdfText/3", false)) }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/mixed.pdf", "c1", DocumentText.NoReader) }
        indexer(index, store).index(proxy.sessionContext, library.completeWalk())
        assertEquals(1, indexer(index, store).index(proxy.sessionContext, library.completeWalk()).alreadyCurrent)

        proxy.mark("c1", SyncedText.KIND_OCR)
        store.relay["c1/ocr"] = SyncedTextRead.Present(SyncedDocumentText("typed page scanned page", "pdfOcr/3", false))
        indexer(index, store).index(proxy.sessionContext, library.completeWalk())

        assertEquals(setOf("c1"), index.find("scanned"))
        assertEquals(1, indexer(index, store).index(proxy.sessionContext, library.completeWalk()).alreadyCurrent)
    }

    /**
     * ⚠⚠ A document this device reads pixels of, its bytes elsewhere: indexed from another device's
     * layer, not indexed again while nothing changes, and read from OCR text once that arrives.
     */
    @Test
    fun aDocumentReadFromPixels_withItsBytesElsewhere_isIndexedFromTheLayerUntilOcrTextArrives() = runTest {
        val proxy = proxy().apply { consentToTextInImages(); mark("c1") }
        val store = FakeStore().apply { relay["c1"] = SyncedTextRead.Present(SyncedDocumentText("typed page", "pdfText/3", false)) }
        val index = InMemoryTextIndex()
        val document = IndexableDocument("/mixed.pdf", "c1", ExtractorStamp("pdfOcr", 1), readsPixels = true, text = { DocumentText.NotOnDevice })
        val walk = DocumentWalk.partial(listOf(document))

        indexer(index, store).index(proxy.sessionContext, walk)
        assertEquals(setOf("c1"), index.find("typed"))
        val again = indexer(index, store).index(proxy.sessionContext, walk)
        assertEquals(1, again.alreadyCurrent, again.summaryLine())
        assertEquals(1, store.reads.size, "the layer blob is not read again: ${store.reads}")

        proxy.mark("c1", SyncedText.KIND_OCR)
        store.relay["c1/ocr"] = SyncedTextRead.Present(SyncedDocumentText("typed page scanned page", "pdfOcr/3", false))
        indexer(index, store).index(proxy.sessionContext, walk)
        assertEquals(setOf("c1"), index.find("scanned"))
    }

    /** ⚠ A document read from pixels publishes its OCR text, but not over another device's layer. */
    @Test
    fun aDocumentReadFromPixels_publishesItsOcrText_butNotOverAMarkedLayer() = runTest {
        val proxy = proxy().apply { consentToTextInImages(); mark("c1") }
        val store = FakeStore().apply { relay["c1"] = SyncedTextRead.Present(SyncedDocumentText("", "pdfText/3", false)) }
        val index = InMemoryTextIndex()
        val document = IndexableDocument("/scan.pdf", "c1", ExtractorStamp("pdfOcr", 1), readsPixels = true, text = {
            DocumentText.Extracted("SUMME EUR 4,48", FileTextMatch.Sources.OCR)
        })

        indexer(index, store).index(proxy.sessionContext, DocumentWalk.partial(listOf(document)))

        assertEquals(setOf("c1"), index.find("SUMME"))
        assertEquals(listOf("c1/ocr"), store.published.map { it.first })
        assertTrue(store.reads.isEmpty(), "the layer is never read while the bytes are here: ${store.reads}")
    }

    // ── §24.10: CS3-D6 for OCR text ──────────────────────────────────────────────────────────

    /** ⚠⚠ A realm-wide `TEXT_IN_IMAGES` off withdraws the OCR slots alone, while documents stay on. */
    @Test
    fun aRealmOffOfTextInImages_withdrawsTheOcrSlotsAlone() = runTest {
        val proxy = proxy().apply { consentToTextInImages() }
        val store = FakeStore()
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            put("/scan.pdf", "c1", DocumentText.Extracted("scanned page", FileTextMatch.Sources.OCR))
            put("/letter.txt", "c2", "dear landlord")
        }
        indexer(index, store).index(proxy.sessionContext, library.completeWalk())
        assertEquals(setOf("c1/layer", "c1/ocr", "c2/layer"), proxy.marks())

        proxy.write(InferenceCapability.TEXT_IN_IMAGES.realmConsent, false)
        val indexer = indexer(index, store)
        val result = indexer.index(proxy.sessionContext, library.completeWalk())

        assertEquals(listOf("c1/ocr"), store.withdrawn)
        assertEquals(setOf("c1/layer", "c2/layer"), proxy.marks())
        assertEquals(1, result.textWithdrawn, result.summaryLine())
        assertFalse(indexer.owesWithdrawal(proxy.sessionContext))
        assertEquals(setOf("c2"), index.find("landlord"))
    }

    /** ⚠⚠ A realm-wide documents off withdraws both kinds: text read with OCR is a document's text too. */
    @Test
    fun aRealmOffOfDocuments_withdrawsBothKinds() = runTest {
        val proxy = proxy().apply { mark("c1"); mark("c1", SyncedText.KIND_OCR) }
        val store = FakeStore()
        val library = FakeLibrary().apply { put("/scan.pdf", "c1", DocumentText.NoReader) }
        proxy.write(capability.realmConsent, false)

        indexer(InMemoryTextIndex(), store).index(proxy.sessionContext, library.completeWalk())

        assertEquals(setOf("c1", "c1/ocr"), store.withdrawn.toSet())
        assertEquals(emptySet(), proxy.marks())
    }

    /** ⚠ A device that never switched documents on still withdraws under a realm-wide OCR off. */
    @Test
    fun aRealmOffOfTextInImages_isWithdrawnByADeviceWithDocumentsOff() = runTest {
        val proxy = proxy().apply { mark("c1", SyncedText.KIND_OCR) }
        proxy.write(capability.deviceConsent, false, deviceId = CONTENT_SEARCH_DEVICE)
        proxy.write(InferenceCapability.TEXT_IN_IMAGES.realmConsent, false)
        val store = FakeStore()
        val library = FakeLibrary().apply { put("/receipt.jpg", "c1", DocumentText.NoReader) }
        val indexer = indexer(InMemoryTextIndex(), store)
        assertTrue(indexer.hasWork(proxy.sessionContext))

        indexer.index(proxy.sessionContext, library.completeWalk())

        assertEquals(listOf("c1/ocr"), store.withdrawn)
        assertEquals(emptySet(), proxy.marks())
    }

    /**
     * ⚠ The other two ways a pass ends before its walk withdraw too: a device whose documents switch
     * was never set, and one with no index.
     */
    @Test
    fun aRealmOffOfTextInImages_isWithdrawnWithNoDocumentsConsentAndWithNoIndex() = runTest {
        val unset = TestProxy(
            schemaRegistry = createCoreTestRegistry().apply {
                registerConfig(preferenceServiceCommonModule)
                registerConfig(inferenceServiceCommonModule)
            },
        ).apply { mark("c1", SyncedText.KIND_OCR); write(InferenceCapability.TEXT_IN_IMAGES.realmConsent, false) }
        val noIndex = proxy().apply { mark("c1", SyncedText.KIND_OCR); write(InferenceCapability.TEXT_IN_IMAGES.realmConsent, false) }
        val library = FakeLibrary().apply { put("/receipt.jpg", "c1", DocumentText.NoReader) }

        for ((name, proxy, index) in listOf(Triple("unset", unset, InMemoryTextIndex()), Triple("no index", noIndex, null))) {
            val store = FakeStore()
            indexer(index, store).index(proxy.sessionContext, library.completeWalk())
            assertEquals(listOf("c1/ocr"), store.withdrawn, name)
        }
    }

    /**
     * ⚠⚠ An OCR mark whose blob the relay does not hold yet: the layer is indexed meanwhile, never
     * under the OCR-current stamp, so the OCR text is read once it lands.
     */
    @Test
    fun anOcrMarkWhoseBlobIsMissing_isIndexedFromTheLayer_andReadAgainOnceItLands() = runTest {
        val proxy = proxy().apply { consentToTextInImages(); mark("c1"); mark("c1", SyncedText.KIND_OCR) }
        val store = FakeStore().apply { relay["c1"] = SyncedTextRead.Present(SyncedDocumentText("", "pdfText/3", false)) }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/scan.pdf", "c1", DocumentText.NoReader) }
        indexer(index, store).index(proxy.sessionContext, library.completeWalk())

        store.relay["c1/ocr"] = SyncedTextRead.Present(SyncedDocumentText("SUMME 4,48", "pdfOcr/3", false))
        indexer(index, store).index(proxy.sessionContext, library.completeWalk())

        assertEquals(setOf("c1"), index.find("SUMME"))
    }

    /**
     * ⚠⚠ Under a realm-wide OCR off whose marks another device already withdrew and forgot, the OCR
     * text this device fetched and indexed still leaves it.
     */
    @Test
    fun aRealmOcrOffWithItsMarksAlreadyGone_stillDropsTheOcrCopiesThisDeviceIndexed() = runTest {
        val proxy = proxy().apply { consentToTextInImages(); mark("c1", SyncedText.KIND_OCR) }
        val store = FakeStore().apply { relay["c1/ocr"] = SyncedTextRead.Present(SyncedDocumentText("SUMME 4,48", "imageOcr/1", false)) }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/receipt.jpg", "c1", DocumentText.NoReader) }
        indexer(index, store).index(proxy.sessionContext, library.completeWalk())
        SyncedText(store).session(proxy.sessionContext).forget(listOf("c1"))

        proxy.write(InferenceCapability.TEXT_IN_IMAGES.realmConsent, false)
        indexer(index, store).index(proxy.sessionContext, library.completeWalk())

        assertTrue(store.kindDrops.any { (kind, ids) -> kind == SyncedText.KIND_OCR && "c1" in ids }, "${store.kindDrops}")
        assertEquals(emptySet(), index.find("SUMME"))
    }

    /** ⚠ This device's own `TEXT_IN_IMAGES` off withdraws nothing, and drops its local OCR copies. */
    @Test
    fun aDeviceOffOfTextInImages_dropsTheLocalOcrCopies_andWithdrawsNothing() = runTest {
        val proxy = proxy().apply { consentToTextInImages(); mark("c1", SyncedText.KIND_OCR) }
        proxy.write(InferenceCapability.TEXT_IN_IMAGES.deviceConsent, false, deviceId = CONTENT_SEARCH_DEVICE)
        val store = FakeStore()
        val library = FakeLibrary().apply { put("/letter.txt", "c2", "dear landlord") }

        indexer(InMemoryTextIndex(), store).index(proxy.sessionContext, library.completeWalk())

        assertTrue(store.withdrawn.isEmpty())
        assertTrue(SyncedText.KIND_OCR to setOf("c1") in store.kindDrops, "${store.kindDrops}")
        assertEquals(0, store.localDrops, "the text layer is kept")
    }

    /** The walk includes OCR-marked contents only where their text can be used, or their withdrawal is owed. */
    @Test
    fun theWalkIncludesOcrMarksOnlyUnderTextInImages_orItsRealmOff() = runTest {
        val proxy = proxy().apply { mark("c1"); mark("c2", SyncedText.KIND_OCR) }
        val synced = SyncedText(FakeStore())

        assertEquals(setOf("c1"), synced.contentsToWalk(proxy.sessionContext, CONTENT_SEARCH_DEVICE))
        proxy.consentToTextInImages()
        assertEquals(setOf("c1", "c2"), synced.contentsToWalk(proxy.sessionContext, CONTENT_SEARCH_DEVICE))
        proxy.write(InferenceCapability.TEXT_IN_IMAGES.realmConsent, false)
        assertEquals(setOf("c1", "c2"), synced.contentsToWalk(proxy.sessionContext, CONTENT_SEARCH_DEVICE))
    }

    /**
     * ⚠⚠ A blob handed over is marked even when the realm switch went off meanwhile: the mark is how
     * the realm-wide withdrawal finds it (CS3-D6), and an unmarked blob would outlive the off.
     */
    @Test
    fun aSwitchOffBetweenTheBlobAndTheMark_stillMarksTheBlob_forTheWithdrawal() = runTest {
        val proxy = proxy()
        val store = FakeStore().apply { onPublish = { proxy.write(capability.realmConsent, false) } }
        val library = FakeLibrary().apply { put("/letter.txt", "c1", "dear landlord") }

        indexer(InMemoryTextIndex(), store).index(proxy.sessionContext, library.completeWalk())

        assertEquals(1, store.published.size)
        assertEquals(1, proxy.marks().size)
    }

    /**
     * ⚠⚠ A document an OCR reader reads is never indexed from another device's text layer while its
     * bytes are here: a scan's blank layer, published by a device that cannot read pixels, must not
     * replace the text this one reads out of them. Nor is its layer published over that one.
     */
    @Test
    fun aDocumentReadFromPixels_withItsBytesHere_neitherReadsNorPublishesOverAMarkedLayer() = runTest {
        val proxy = proxy().apply { mark("c1") }
        val store = FakeStore().apply { relay["c1"] = SyncedTextRead.Present(SyncedDocumentText("", "pdfText/1", false)) }
        val index = InMemoryTextIndex()
        val document = IndexableDocument("/scan.pdf", "c1", ExtractorStamp("pdfOcr", 1), readsPixels = true, text = {
            DocumentText.Extracted("SUMME EUR 4,48", FileTextMatch.Sources.TEXT_LAYER)
        })

        indexer(index, store).index(proxy.sessionContext, DocumentWalk.partial(listOf(document)))

        assertEquals(setOf("c1"), index.find("SUMME"))
        assertTrue(store.reads.isEmpty())
        assertTrue(store.published.isEmpty())
    }

    /** Where nothing can be published yet, a library is not re-read; once it can, each document once. */
    @Test
    fun aDeviceWhoseSyncArrivesLater_readsEachDocumentOnceMore_andPublishes() = runTest {
        val proxy = proxy()
        val store = FakeStore().apply { syncs = false }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/letter.txt", "c1", "dear landlord") }

        indexer(index, store).index(proxy.sessionContext, library.completeWalk())
        indexer(index, store).index(proxy.sessionContext, library.completeWalk())
        assertEquals(1, library.totalReads)

        store.syncs = true
        indexer(index, store).index(proxy.sessionContext, library.completeWalk())
        indexer(index, store).index(proxy.sessionContext, library.completeWalk())
        assertEquals(2, library.totalReads)
        assertEquals(1, store.published.size)
    }

    /** ⚠ Text that exists and could not be fetched is no verdict: the pass does not say it has looked. */
    @Test
    fun textAwaited_keepsThePassFromCompleting() = runTest {
        val proxy = proxy().apply { mark("c1") }
        val store = FakeStore().apply { relay["c1"] = SyncedTextRead.NotNow }
        val library = FakeLibrary().apply { put("/letter.txt", "c1", "dear landlord") }

        val result = indexer(InMemoryTextIndex(), store).index(proxy.sessionContext, library.completeWalk())

        assertEquals(false, result.completed, result.summaryLine())
    }

    /** A library indexed before synced text existed is read once more, to publish it, and only once. */
    @Test
    fun anIndexBuiltWithoutSyncedText_isReadOnceMoreToPublish() = runTest {
        val proxy = proxy()
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/letter.txt", "c1", "dear landlord") }

        indexer(index, store = null).index(proxy.sessionContext, library.completeWalk())
        val store = FakeStore()
        indexer(index, store).index(proxy.sessionContext, library.completeWalk())
        indexer(index, store).index(proxy.sessionContext, library.completeWalk())

        assertEquals(2, library.totalReads)
        assertEquals(1, store.published.size)
    }

    /**
     * ⚠⚠ CS3-D3: a mark goes with the content this device's index linked and then dropped, by the
     * reconcile's two proofs. Never a mark of a content this device never linked: its file may not
     * have synced here yet.
     */
    @Test
    fun theReconcileForgetsTheMarksOfContentsItDropped_andNoOthers() = runTest {
        val proxy = proxy().apply { mark("elsewhere") }
        val emitter = RecordingEmitter()
        val store = FakeStore()
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            put("/gone.txt", "c1", "dear landlord")
            put("/kept.txt", "c2", "dear tenant")
        }
        indexer(index, store, emitter).index(proxy.sessionContext, library.completeWalk())
        assertEquals(3, proxy.marks().size)

        library.files.remove("/gone.txt")
        indexer(index, store, emitter).index(proxy.sessionContext, library.completeWalk())

        assertEquals(setOf(ExtractedTextMark.keyOf("c2", SyncedText.KIND_LAYER), ExtractedTextMark.keyOf("elsewhere", SyncedText.KIND_LAYER)), proxy.marks())
        assertEquals(listOf(ExtractedTextMark.ID), emitter.targets.map { it.entityType })
    }

    /** ⚠ A mark that could not be tombstoned is kept, and so is its content, so a later pass retries. */
    @Test
    fun aMarkThatCannotBeTombstoned_keepsItsContent_forTheNextPass() = runTest {
        val proxy = proxy()
        val emitter = RecordingEmitter()
        val store = FakeStore()
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/gone.txt", "c1", "dear landlord") }
        indexer(index, store, emitter).index(proxy.sessionContext, library.completeWalk())

        library.files.remove("/gone.txt")
        emitter.answer = false
        indexer(index, store, emitter).index(proxy.sessionContext, library.completeWalk())
        assertEquals(1, proxy.marks().size)
        assertEquals(listOf("c1"), index.unlinkedContentIds())

        emitter.answer = true
        indexer(index, store, emitter).index(proxy.sessionContext, library.completeWalk())
        assertEquals(emptySet(), proxy.marks())
        assertEquals(emptyList(), index.unlinkedContentIds())
    }

    // ── CS3-D6: the realm-wide withdrawal ───────────────────────────────────────────────────

    /** ⚠⚠ A realm-wide off withdraws every marked text the walk can place, blob first, then the mark. */
    @Test
    fun aRealmOff_withdrawsEachMarkedTextInTheWalk_andForgetsItsMark() = runTest {
        val proxy = proxy()
        val store = FakeStore()
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            put("/a.txt", "c1", "dear landlord")
            put("/b.txt", "c2", "dear tenant")
        }
        indexer(index, store).index(proxy.sessionContext, library.completeWalk())
        assertEquals(2, proxy.marks().size)

        proxy.write(capability.realmConsent, false)
        val indexer = indexer(index, store, RecordingEmitter())
        assertTrue(indexer.hasWork(proxy.sessionContext), "a switched-off device walks to withdraw")
        val result = indexer.index(proxy.sessionContext, library.completeWalk())

        assertEquals(setOf("c1", "c2"), store.withdrawn.toSet())
        assertEquals(emptySet(), proxy.marks())
        assertEquals(2, result.textWithdrawn, result.summaryLine())
        assertFalse(indexer.hasWork(proxy.sessionContext), "and once withdrawn, it does not walk again")
    }

    /** ⚠⚠ A device-level off withdraws nothing realm-wide, and drops this device's own copies. */
    @Test
    fun aDeviceOff_keepsTheRealmsText_andDropsThisDevicesCopies() = runTest {
        val proxy = proxy()
        val store = FakeStore()
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/a.txt", "c1", "dear landlord") }
        indexer(index, store).index(proxy.sessionContext, library.completeWalk())

        proxy.write(capability.deviceConsent, false, deviceId = CONTENT_SEARCH_DEVICE)
        val indexer = indexer(index, store)
        assertFalse(indexer.hasWork(proxy.sessionContext))
        indexer.index(proxy.sessionContext, library.completeWalk())

        assertTrue(store.withdrawn.isEmpty())
        assertEquals(1, proxy.marks().size)
        assertTrue(store.localDrops >= 2, "the readiness check and the pass both drop them: ${store.localDrops}")
    }

    /** ⚠ A withdrawn blob not handed over keeps its mark: the mark is the only record of what to withdraw. */
    @Test
    fun aWithdrawalNotHandedOver_keepsTheMark_andTheDebt() = runTest {
        val proxy = proxy().apply { mark("c1") }
        val store = FakeStore().apply { withdrawals = false }
        val library = FakeLibrary().apply { put("/a.txt", "c1", "dear landlord") }
        proxy.write(capability.realmConsent, false)
        val indexer = indexer(InMemoryTextIndex(), store)

        indexer.index(proxy.sessionContext, library.completeWalk())

        assertEquals(1, proxy.marks().size)
        assertFalse(indexer.hasWork(proxy.sessionContext), "tried once in this process: no walk every tick")
        assertTrue(indexer(InMemoryTextIndex(), store).hasWork(proxy.sessionContext), "the next start tries again")
    }

    /**
     * ⚠⚠ A mark no file in the walk carries is KEPT: absence from this device's walk is no evidence the
     * content is gone (a file still syncing, one in the trash, one on another device's library), and
     * forgetting it would leave its text published. It is tried once per process, not per tick.
     */
    @Test
    fun aMarkTheWalkCannotPlace_isKept_andTriedOncePerProcess() = runTest {
        val proxy = proxy().apply { mark("elsewhere") }
        val store = FakeStore()
        val library = FakeLibrary().apply { put("/a.txt", "c1", "dear landlord") }
        proxy.write(capability.realmConsent, false)
        val indexer = indexer(InMemoryTextIndex(), store)
        assertTrue(indexer.hasWork(proxy.sessionContext))

        indexer.index(proxy.sessionContext, library.completeWalk())

        assertEquals(1, proxy.marks().size)
        assertTrue(store.withdrawn.isEmpty())
        assertFalse(indexer.hasWork(proxy.sessionContext))
        assertTrue(indexer(InMemoryTextIndex(), store).hasWork(proxy.sessionContext))
    }

    /** ⚠ An index that cannot be cleared under the off ends nothing: the withdrawal still runs. */
    @Test
    fun anIndexThatCannotBeCleared_stillWithdraws() = runTest {
        val proxy = proxy().apply { mark("c1") }
        val store = FakeStore()
        val library = FakeLibrary().apply { put("/a.txt", "c1", "dear landlord") }
        proxy.write(capability.realmConsent, false)
        val stuck = object : TextIndex by InMemoryTextIndex() {
            override suspend fun clear() = throw TextIndexOutOfStep("closed")
        }

        val indexer = indexer(stuck, store)

        assertTrue(indexer.hasWork(proxy.sessionContext), "the readiness check clears it too, and must not throw")
        indexer.index(proxy.sessionContext, library.completeWalk())

        assertEquals(listOf("c1"), store.withdrawn)
    }

    // ── documents no reader here takes, walked for their published text ───────────────────

    /** A marked document with no reader here is indexed from the published text, and stamped. */
    @Test
    fun aMarkedDocumentWithNoReaderHere_isIndexedFromThePublishedText() = runTest {
        val proxy = proxy().apply { mark("c1") }
        val store = FakeStore().apply { relay["c1"] = SyncedTextRead.Present(SyncedDocumentText("dear landlord", "pdfText/3", false)) }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/a.pdf", "c1", DocumentText.NoReader) }

        val result = indexer(index, store).index(proxy.sessionContext, library.completeWalk())

        assertEquals(setOf("c1"), index.find("landlord"))
        assertEquals(1, result.fromSyncedText, result.summaryLine())
        assertTrue(index.stampOf("c1") != null)
        assertEquals(0, library.totalReads)
        assertTrue(store.published.isEmpty())
    }

    /**
     * ⚠⚠ Overwritten with content nobody marked, such a document drops out of the walk; the file at
     * its path now carrying other content proves the old link stale, and its text goes.
     */
    @Test
    fun anOverwrittenDocumentWithNoReader_losesItsOldText() = runTest {
        val proxy = proxy().apply { mark("c1") }
        val store = FakeStore().apply { relay["c1"] = SyncedTextRead.Present(SyncedDocumentText("dear landlord", "pdfText/3", false)) }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/a.pdf", "c1", DocumentText.NoReader) }
        indexer(index, store).index(proxy.sessionContext, library.completeWalk())

        library.files["/a.pdf"] = "c2"
        val result = indexer(index, store).index(proxy.sessionContext, DocumentWalk.complete(emptyList(), library.live))

        assertEquals(1, result.pathsForgotten, result.summaryLine())
        assertEquals(emptySet(), index.find("landlord"))
        assertEquals(emptySet(), proxy.marks(), "the content this index linked and dropped: CS3-D3")
    }

    /** ⚠ A file still carrying its linked content is never dropped, though the walk missed it. */
    @Test
    fun aDocumentTheWalkMissedButStillLive_keepsItsText() = runTest {
        val proxy = proxy()
        val store = FakeStore()
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/a.txt", "c1", "dear landlord") }
        indexer(index, store).index(proxy.sessionContext, library.completeWalk())

        indexer(index, store).index(proxy.sessionContext, DocumentWalk.complete(emptyList(), library.live))

        assertEquals(setOf("c1"), index.find("landlord"))
    }

    /**
     * ⚠⚠ A realm off before sync has started (nothing to upload through) walks nothing and records
     * nothing as tried: once sync starts, the same process withdraws.
     */
    @Test
    fun aWithdrawalBeforeSyncStarts_waitsForSync_notForARestart() = runTest {
        val proxy = proxy().apply { mark("c1") }
        val store = FakeStore().apply { syncs = false }
        val library = FakeLibrary().apply { put("/a.txt", "c1", "dear landlord") }
        proxy.write(capability.realmConsent, false)
        val indexer = indexer(InMemoryTextIndex(), store)
        assertFalse(indexer.hasWork(proxy.sessionContext))
        indexer.index(proxy.sessionContext, library.completeWalk())
        assertTrue(store.withdrawn.isEmpty())

        store.syncs = true
        assertTrue(indexer.hasWork(proxy.sessionContext))
        indexer.index(proxy.sessionContext, library.completeWalk())

        assertEquals(listOf("c1"), store.withdrawn)
        assertEquals(emptySet(), proxy.marks())
    }

    /** ⚠ With no text to fetch, it is counted, never stamped, and never published: a later pass tries again. */
    @Test
    fun aDocumentWithNoReaderAndNoText_isCountedAndLeftUnstamped() = runTest {
        val proxy = proxy().apply { mark("c1") }
        val store = FakeStore()
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/a.pdf", "c1", DocumentText.NoReader) }

        val result = indexer(index, store).index(proxy.sessionContext, library.completeWalk())

        assertEquals(1, result.noReader, result.summaryLine())
        assertNull(index.stampOf("c1"))
        assertTrue(store.published.isEmpty())
    }

    /** ⚠ A platform with no index withdraws too: the text is the realm's, not the index's. */
    @Test
    fun withNoIndexHere_aRealmOffStillWithdraws() = runTest {
        val proxy = proxy().apply { mark("c1") }
        val store = FakeStore()
        val library = FakeLibrary().apply { put("/a.txt", "c1", "dear landlord") }
        proxy.write(capability.realmConsent, false)

        val result = indexer(null, store).index(proxy.sessionContext, library.completeWalk())

        assertEquals(listOf("c1"), store.withdrawn)
        assertEquals(1, result.textWithdrawn, result.summaryLine())
    }

    /**
     * ⚠⚠ A press (on iOS, the only start there is) under a realm-wide off still runs the withdrawal,
     * and still answers that the feature is off.
     */
    @Test
    fun aPressUnderARealmOff_runsTheWithdrawal_andAnswersOff() = runTest {
        val proxy = proxy().apply { mark("c1") }
        val store = FakeStore()
        val library = FakeLibrary().apply { put("/a.txt", "c1", "dear landlord") }
        proxy.write(capability.realmConsent, false)
        val runner = DocumentPassRunner(
            indexer = indexer(InMemoryTextIndex(), store),
            source = DocumentSource { library.completeWalk() },
            exclusion = PassExclusion.shared(),
            // ⚠ Not ready for a manual pass: a withdrawal reads no bytes, and is not held to that bar.
            conditions = object : IndexingConditions {
                override fun allowIndexing() = false
                override fun allowManualIndexing() = false
            },
            scope = backgroundScope,
        )

        assertEquals(DocumentPassStart.NO_CONSENT, runner.start(proxy.sessionContext))
        runCurrent()

        assertEquals(listOf("c1"), store.withdrawn)
        assertEquals(emptySet(), proxy.marks())
    }
}
