package org.tenshu.inference.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.getDataIdHash
import org.tenshu.inference.AmountMention
import org.tenshu.inference.DocumentFacts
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
 * Text read out of pixels in the document pass (`drive-content-search.md` CS-5a, §18): kept only
 * under `TEXT_IN_IMAGES` (CS5-D7), and deleted when that is switched off (CS5-D6).
 */
class DocumentPassOcrTest {

    private val ocrCapability = InferenceCapability.TEXT_IN_IMAGES
    private val ocrStamp = ExtractorStamp("pdfOcr-fake1", 2)

    private fun proxy(): TestProxy = TestProxy(
        schemaRegistry = createCoreTestRegistry().apply {
            registerConfig(preferenceServiceCommonModule)
            registerConfig(inferenceServiceCommonModule)
        },
    )

    private fun TestProxy.consentToOcr() {
        write(ocrCapability.realmConsent, true)
        write(ocrCapability.deviceConsent, true, deviceId = CONTENT_SEARCH_DEVICE)
    }

    private class Emitter(var answer: Boolean = true) : TombstoneEmitter {
        override fun emit(targetEntityId: DataId, targetEntityType: String, revokedDeviceId: String?): String? =
            emit(targetEntityId.getDataIdHash().toString(), targetEntityType, revokedDeviceId)
        override fun emit(targetEntityIdHash: String, targetEntityType: String, revokedDeviceId: String?): String = "block"
        override fun emitWithCascade(targetEntityId: DataId, targetEntityType: String, cascadedEntityIds: List<DataId>): String? =
            emit(targetEntityId, targetEntityType)
        override fun emitAll(targets: List<TombstoneEmitter.Target>): List<String>? = if (answer) targets.map { "block" } else null
    }

    private fun indexer(index: TextIndex, emitter: TombstoneEmitter = Emitter()) = DocumentIndexer(
        index,
        deviceId = { CONTENT_SEARCH_DEVICE },
        mentions = AmountMentionWriter(tombstoneEmitter = { emitter }),
    )

    private fun TestProxy.mentionLines(): List<String> {
        val ref = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(context = tContext, type = TList.ID, relationId = InferenceService.Relations.AMOUNT_MENTIONS),
            isEntity = true,
            elementSchemaId = AmountMention.ID,
        )
        return executionContext.getArrayData(ref)?.toList().orEmpty().map { row ->
            (row as org.tenshu.core.entity.Entity<*>).getFieldValue<org.tenshu.core.TString>(AmountMention.Fields.LINE).get()
        }
    }

    /** A scan read by OCR and a typed PDF, both under the OCR reader's stamp, as a walk with OCR gives them. */
    private fun library() = FakeLibrary().apply {
        put("/scan.pdf", "scan", DocumentText.Extracted("RECHNUNG\nGesamtbetrag  45,90 EUR", FileTextMatch.Sources.OCR))
        put("/typed.pdf", "typed", DocumentText.Extracted("Invoice\nTotal due  12.00 EUR", FileTextMatch.Sources.TEXT_LAYER))
    }

    private fun TestProxy.rows(relation: String, schema: String) = executionContext.getArrayData(
        ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(context = tContext, type = TList.ID, relationId = relation),
            isEntity = true,
            elementSchemaId = schema,
        ),
    )?.toList().orEmpty().map { it as org.tenshu.core.entity.Entity<*> }

    private fun TestProxy.mentionProducers(): List<String> =
        rows(InferenceService.Relations.AMOUNT_MENTIONS, AmountMention.ID).map { it.getFieldValue<org.tenshu.core.TString>(AmountMention.Fields.PRODUCED_BY).get() }

    private fun TestProxy.factsProducers(): List<String> =
        rows(InferenceService.Relations.DOCUMENT_FACTS, DocumentFacts.ID).map { it.getFieldValue<org.tenshu.core.TString>(DocumentFacts.Fields.PRODUCED_BY).get() }

    private suspend fun TextIndex.find(term: String): List<String> = search(listOf(term), 50, 0, 160).map { it.contentId }

    @Test
    fun underBothSwitches_aScansTextIsIndexed_asOcr_andItsAmountsWritten() = runTest {
        val proxy = proxy().apply { consentToDocumentText(); consentToOcr() }
        val index = InMemoryTextIndex()

        val result = indexer(index).index(proxy.executionContext, library().completeWalk(ocrStamp))

        assertEquals(2, result.indexed)
        assertEquals(listOf("scan"), index.find("Gesamtbetrag"))
        assertEquals(listOf("scan"), index.contentIdsFrom(FileTextMatch.Sources.OCR))
        assertTrue(proxy.mentionLines().any { "45,90" in it }, "${proxy.mentionLines()}")
        assertTrue(result.completed)
    }

    /** ⚠⚠ CS5-D7: the walk chose its reader under consent; a switch-off since stops at the next document. */
    @Test
    fun withoutTextInImages_aScansTextIsNeitherKeptNorStamped_andTheTypedOneIs() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()

        val result = indexer(index).index(proxy.executionContext, library().completeWalk(ocrStamp))

        assertEquals(1, result.indexed)
        assertEquals(1, result.skippedNoConsent)
        assertNull(index.stampOf("scan"), "a refused read must be read again, never stamped")
        assertEquals(emptyList(), index.find("Gesamtbetrag"))
        assertFalse(proxy.mentionLines().any { "45,90" in it }, "${proxy.mentionLines()}")
        assertEquals(listOf("typed"), index.find("Invoice"))
        // A pass consent kept something out of reconciles nothing and does not say it has looked.
        assertFalse(result.completed)
    }

    @Test
    fun switchedOffMidPass_theNextScanIsNotKept() = runTest {
        val proxy = proxy().apply { consentToDocumentText(); consentToOcr() }
        val index = InMemoryTextIndex()
        val library = library().apply {
            put("/second-scan.pdf", "scan2", DocumentText.Extracted("Summe  9,99 EUR", FileTextMatch.Sources.OCR))
            onRead = { path -> if (path == "/scan.pdf") proxy.write(ocrCapability.deviceConsent, false, deviceId = CONTENT_SEARCH_DEVICE) }
        }

        indexer(index).index(proxy.executionContext, library.completeWalk(ocrStamp))

        assertEquals(emptyList(), index.contentIdsFrom(FileTextMatch.Sources.OCR))
    }

    /** ⚠⚠ CS5-D6, this device only: the text read from scans goes; the realm's amount rows stay. */
    @Test
    fun aDeviceSwitchOff_deletesTheOcrText_keepsItsLinks_theTypedText_andTheMentions() = runTest {
        val proxy = proxy().apply { consentToDocumentText(); consentToOcr() }
        val index = InMemoryTextIndex()
        val indexer = indexer(index)
        indexer.index(proxy.executionContext, library().completeWalk(ocrStamp))
        val mentionsBefore = proxy.mentionLines()

        proxy.write(ocrCapability.deviceConsent, false, deviceId = CONTENT_SEARCH_DEVICE)
        // The walk after a switch-off uses the plain reader: its stamp is the text layer's.
        val plain = FakeLibrary().apply {
            put("/scan.pdf", "scan", DocumentText.Extracted("", FileTextMatch.Sources.TEXT_LAYER))
            put("/typed.pdf", "typed", DocumentText.Extracted("Invoice\nTotal due  12.00 EUR", FileTextMatch.Sources.TEXT_LAYER))
        }
        assertTrue(indexer.hasWork(proxy.executionContext))

        assertEquals(emptyList(), index.find("Gesamtbetrag"), "the readiness check deletes it before any pass")
        assertEquals(listOf("/scan.pdf"), index.pathsOf("scan"))
        assertEquals(listOf("typed"), index.find("Invoice"))
        assertEquals(mentionsBefore, proxy.mentionLines())

        val after = indexer.index(proxy.executionContext, plain.completeWalk(ExtractorStamp("pdfTextLayer", 2)))
        assertEquals(1, after.empty)
        assertTrue(after.completed)
    }

    /** ⚠⚠ Realm-wide: the amounts found in scans go too, and FIRST. */
    @Test
    fun aRealmSwitchOff_deletesTheScansMentionsToo_butNotTheTypedOnes() = runTest {
        val proxy = proxy().apply { consentToDocumentText(); consentToOcr() }
        val index = InMemoryTextIndex()
        val indexer = indexer(index)
        indexer.index(proxy.executionContext, library().completeWalk(ocrStamp))
        assertTrue(proxy.mentionLines().any { "45,90" in it })

        proxy.write(ocrCapability.realmConsent, false)
        // ⚠ The same library: an empty complete walk would forget the typed document as gone.
        val result = indexer.index(proxy.executionContext, library().partialWalk())

        assertTrue(result.mentions.deleted > 0)
        assertFalse(proxy.mentionLines().any { "45,90" in it }, "${proxy.mentionLines()}")
        assertTrue(proxy.mentionLines().any { "12.00" in it }, "${proxy.mentionLines()}")
        assertEquals(emptyList(), index.contentIdsFrom(FileTextMatch.Sources.OCR))
    }

    /** ⚠ Rows that cannot be tombstoned are kept and tried again; the text goes at once either way. */
    @Test
    fun mentionsThatCannotBeDeleted_areTriedAgain_theTextGoesAtOnce() = runTest {
        val proxy = proxy().apply { consentToDocumentText(); consentToOcr() }
        val index = InMemoryTextIndex()
        val emitter = Emitter()
        val indexer = indexer(index, emitter)
        indexer.index(proxy.executionContext, library().completeWalk(ocrStamp))

        proxy.write(ocrCapability.realmConsent, false)
        emitter.answer = false
        indexer.hasWork(proxy.executionContext)
        assertEquals(emptyList(), index.contentIdsFrom(FileTextMatch.Sources.OCR))
        assertTrue(proxy.mentionLines().any { "45,90" in it })

        emitter.answer = true
        indexer.hasWork(proxy.executionContext)
        assertFalse(proxy.mentionLines().any { "45,90" in it }, "${proxy.mentionLines()}")
    }

    /**
     * ⚠⚠ The rows carry their own mark: a realm off finds them after this device forgot its scans'
     * text on an earlier device-only off, and from a device that never read a scan at all.
     */
    @Test
    fun aRealmOff_deletesTheScansMentions_withoutTheIndexThatReadThem() = runTest {
        val proxy = proxy().apply { consentToDocumentText(); consentToOcr() }
        val index = InMemoryTextIndex()
        val indexer = indexer(index)
        indexer.index(proxy.executionContext, library().completeWalk(ocrStamp))
        assertTrue(proxy.mentionProducers().any { it.endsWith(AmountMentionWriter.FROM_PIXELS) }, "${proxy.mentionProducers()}")

        proxy.write(ocrCapability.deviceConsent, false, deviceId = CONTENT_SEARCH_DEVICE)
        indexer.hasWork(proxy.executionContext)
        assertEquals(emptyList(), index.contentIdsFrom(FileTextMatch.Sources.OCR))
        assertTrue(proxy.mentionLines().any { "45,90" in it }, "a device-only off keeps the realm's rows")

        proxy.write(ocrCapability.realmConsent, false)
        // Another device, with an index that never held a scan.
        indexer(InMemoryTextIndex()).hasWork(proxy.executionContext)

        assertFalse(proxy.mentionLines().any { "45,90" in it }, "${proxy.mentionLines()}")
        assertTrue(proxy.mentionLines().any { "12.00" in it }, "${proxy.mentionLines()}")
        assertTrue(proxy.factsProducers().none { it.endsWith(AmountMentionWriter.FROM_PIXELS) }, "${proxy.factsProducers()}")
        assertEquals(1, proxy.factsProducers().size, "the typed document's date row stays")
    }

    /** ⚠⚠ CS5-D10: a PDF with a text layer has its amounts from that layer, unmarked, so a realm off keeps them. */
    @Test
    fun aMixedPdf_writesTheAmountsOfItsTextLayerOnly_andARealmOffKeepsThem() = runTest {
        val proxy = proxy().apply { consentToDocumentText(); consentToOcr() }
        val index = InMemoryTextIndex()
        val indexer = indexer(index)
        val mixed = FakeLibrary().apply {
            put(
                "/mixed.pdf",
                "mixed",
                DocumentText.Extracted(
                    text = "Invoice\nTotal due  12.00 EUR\nKassenbon\nSumme  9,99 EUR",
                    source = FileTextMatch.Sources.OCR,
                    mentionText = "Invoice\nTotal due  12.00 EUR",
                    mentionsFromPixels = false,
                ),
            )
        }
        indexer.index(proxy.executionContext, mixed.completeWalk(ocrStamp))
        assertEquals(listOf("mixed"), index.find("Kassenbon"))
        assertFalse(proxy.mentionLines().any { "9,99" in it }, "${proxy.mentionLines()}")
        assertTrue(proxy.mentionProducers().none { it.endsWith(AmountMentionWriter.FROM_PIXELS) }, "${proxy.mentionProducers()}")

        proxy.write(ocrCapability.realmConsent, false)
        indexer.hasWork(proxy.executionContext)

        assertTrue(proxy.mentionLines().any { "12.00" in it }, "${proxy.mentionLines()}")
    }

    /** ⚠ A pass that holds the lock is not raced: the readiness check leaves the deleting to it. */
    @Test
    fun theReadinessCheck_deletesNothingWhileAPassRuns() = runTest {
        val proxy = proxy().apply { consentToDocumentText(); consentToOcr() }
        val index = InMemoryTextIndex()
        val indexer = indexer(index)
        indexer.index(proxy.executionContext, library().completeWalk(ocrStamp))
        proxy.write(ocrCapability.deviceConsent, false, deviceId = CONTENT_SEARCH_DEVICE)

        val during = FakeLibrary().apply {
            put("/other.txt", "other", "nothing")
            // ⚠ The pass deleted the OCR text before its first read: written back here, the check must leave it.
            onRead = {
                index.put(index.generation(), "scan", ocrStamp, "Gesamtbetrag", FileTextMatch.Sources.OCR, truncated = false)
                indexer.hasWork(proxy.executionContext)
                assertEquals(listOf("scan"), index.contentIdsFrom(FileTextMatch.Sources.OCR))
            }
        }
        val pass = indexer.index(proxy.executionContext, during.partialWalk())
        assertEquals(1, pass.indexed, "$pass")
    }

    /** Absence is no, but it is not a user's act: nothing is deleted for a switch never touched. */
    @Test
    fun aSwitchNeverSet_deletesNothing() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        index.put(index.generation(), "scan", ocrStamp, "Gesamtbetrag 45,90 EUR", FileTextMatch.Sources.OCR, truncated = false)

        indexer(index).hasWork(proxy.executionContext)

        assertEquals(listOf("scan"), index.contentIdsFrom(FileTextMatch.Sources.OCR))
    }

    @Test
    fun theIndex_namesItsOcrContents_andForgetsThemWithoutTheirLinks() = runTest {
        val index = InMemoryTextIndex()
        val generation = index.generation()
        index.put(generation, "a", ocrStamp, "alpha", FileTextMatch.Sources.OCR, truncated = false)
        index.put(generation, "b", ocrStamp, "beta", FileTextMatch.Sources.TEXT_LAYER, truncated = false)
        index.markWithoutText(generation, "c", ocrStamp)
        index.link(generation, "/a.pdf", "a")

        assertEquals(listOf("a"), index.contentIdsFrom(FileTextMatch.Sources.OCR))
        assertEquals(1, index.forgetContents(listOf("a", "a", "zzz")))
        assertNull(index.stampOf("a"))
        assertEquals(listOf("/a.pdf"), index.pathsOf("a"))
        assertEquals(ocrStamp, index.stampOf("b"))
    }

    // ── CS-5b: images (`drive-content-search.md` §19) ─────────────────────────────────────────────

    private fun photo(text: String) = DocumentText.Extracted(text, FileTextMatch.Sources.OCR, mentionsNeedATotal = true)

    /**
     * ⚠⚠ CS5-D13: every image's text is searchable, but only a receipt's amounts are written, marked
     * as read from pixels; a price on a sign in a holiday photo is not money spent.
     */
    @Test
    fun aPhotosAmounts_areWrittenOnlyWhenItHasATotal() = runTest {
        val proxy = proxy().apply { consentToDocumentText(); consentToOcr() }
        val index = InMemoryTextIndex()
        val photos = FakeLibrary().apply {
            put("/receipt.jpg", "receipt", photo("CAFE ROMA\nCappuccino  3,80\nSumme  3,80 EUR"))
            put("/holiday.jpg", "holiday", photo("SALE\nSandals  19,99 EUR"))
        }

        indexer(index).index(proxy.executionContext, photos.completeWalk(ExtractorStamp("imageOcr-fake1", 1)))

        assertEquals(listOf("holiday"), index.find("Sandals"))
        assertFalse(proxy.mentionLines().any { "19,99" in it }, "${proxy.mentionLines()}")
        assertTrue(proxy.mentionLines().any { "3,80" in it }, "${proxy.mentionLines()}")
        assertTrue(proxy.mentionProducers().all { it.endsWith(AmountMentionWriter.FROM_PIXELS) }, "${proxy.mentionProducers()}")
        assertEquals(1, proxy.factsProducers().size, "no date row for a photo that is not a receipt")
    }

    /** ⚠ A photo read again that no longer has a total loses the rows an earlier read wrote. */
    @Test
    fun aPhotoThatNoLongerReadsAsAReceipt_losesItsEarlierRows() = runTest {
        val proxy = proxy().apply { consentToDocumentText(); consentToOcr() }
        val index = InMemoryTextIndex()
        val indexer = indexer(index)
        indexer.index(
            proxy.executionContext,
            FakeLibrary().apply { put("/r.jpg", "r", photo("Summe  3,80 EUR")) }.completeWalk(ExtractorStamp("imageOcr-fake1", 1)),
        )
        assertTrue(proxy.mentionLines().any { "3,80" in it })

        indexer.index(
            proxy.executionContext,
            FakeLibrary().apply { put("/r.jpg", "r", photo("Cappuccino  3,80 EUR")) }.completeWalk(ExtractorStamp("imageOcr-fake2", 1)),
        )

        assertEquals(emptyList(), proxy.mentionLines())
        assertEquals(emptyList(), proxy.factsProducers())
    }

    /**
     * ⚠⚠ A receipt photo switched off on this device only, then deleted: no plain reader walks
     * images, so only the index still knows its content, and the reconcile must forget its rows.
     */
    @Test
    fun aReceiptSwitchedOffHere_thenDeleted_hasItsRowsForgotten() = runTest {
        val proxy = proxy().apply { consentToDocumentText(); consentToOcr() }
        val index = InMemoryTextIndex()
        val indexer = indexer(index)
        val photos = FakeLibrary().apply {
            put("/receipt.jpg", "receipt", photo("Summe  3,80 EUR"))
            put("/typed.pdf", "typed", DocumentText.Extracted("Invoice\nTotal due  12.00 EUR", FileTextMatch.Sources.TEXT_LAYER))
        }
        indexer.index(proxy.executionContext, photos.completeWalk(ExtractorStamp("imageOcr-fake1", 1)))
        proxy.write(ocrCapability.deviceConsent, false, deviceId = CONTENT_SEARCH_DEVICE)
        indexer.hasWork(proxy.executionContext)
        assertTrue(proxy.mentionLines().any { "3,80" in it }, "a device-only off keeps the realm's rows")

        // The image is deleted; the walk without OCR never listed it anyway.
        val plain = FakeLibrary().apply {
            put("/typed.pdf", "typed", DocumentText.Extracted("Invoice\nTotal due  12.00 EUR", FileTextMatch.Sources.TEXT_LAYER))
        }
        indexer.index(proxy.executionContext, plain.completeWalk(ExtractorStamp("pdfTextLayer", 2)))

        assertFalse(proxy.mentionLines().any { "3,80" in it }, "${proxy.mentionLines()}")
        assertTrue(proxy.mentionLines().any { "12.00" in it }, "${proxy.mentionLines()}")
    }
}
