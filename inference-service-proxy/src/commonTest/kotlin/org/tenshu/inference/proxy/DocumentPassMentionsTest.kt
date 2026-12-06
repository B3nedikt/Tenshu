package org.tenshu.inference.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.entity.getDataIdHash
import org.tenshu.core.money.Amount
import org.tenshu.core.money.CurrencyCode
import org.tenshu.inference.AmountMention
import org.tenshu.inference.DocumentFacts
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.InferenceService
import org.tenshu.inference.common.inferenceServiceCommonModule
import org.tenshu.preference.common.preferenceServiceCommonModule
import org.tenshu.sync.common.TombstoneEmitter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The document pass writing `AmountMention` rows (`core-chain-aggregates.md` A3) — every rule
 * threat model A48 makes of the writer.
 */
class DocumentPassMentionsTest {

    private val capability = InferenceCapability.TEXT_IN_DOCUMENTS

    private fun proxy(): TestProxy = TestProxy(
        schemaRegistry = createCoreTestRegistry().apply {
            registerConfig(preferenceServiceCommonModule)
            registerConfig(inferenceServiceCommonModule)
        },
    )

    /** Records what was tombstoned; [answer] `null` plays a realm that cannot name the rows. */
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

    private fun indexer(index: TextIndex, emitter: TombstoneEmitter? = null, mentions: Boolean = true) = DocumentIndexer(
        index,
        deviceId = { CONTENT_SEARCH_DEVICE },
        mentions = if (mentions) AmountMentionWriter(tombstoneEmitter = { emitter }) else null,
    )

    /** `mentionKey → line` of every mention row. */
    private fun TestProxy.mentions(): Map<String, String> {
        val ref = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(context = tContext, type = TList.ID, relationId = InferenceService.Relations.AMOUNT_MENTIONS),
            isEntity = true,
            elementSchemaId = AmountMention.ID,
        )
        return executionContext.getArrayData(ref)?.toList().orEmpty().associate { row ->
            val entity = row as Entity<*>
            entity.getFieldValue<TString>(AmountMention.Fields.MENTION_KEY).get() to entity.getFieldValue<TString>(AmountMention.Fields.LINE).get()
        }
    }

    private val receipt = "MARMELADE    2,49\nBROT    1,99 A\nSUMME EUR 4,48"

    @Test
    fun aPassWritesTheMoneyADocumentMentions_underTheRulesProducer() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val library = FakeLibrary().apply { put("/rewe.txt", "c1", receipt) }

        val result = indexer(InMemoryTextIndex()).index(proxy.executionContext, library.completeWalk())

        // Three mentions and the document's facts row (§4.6).
        assertEquals(4, result.mentions.written, result.summaryLine())
        assertEquals(
            setOf("MARMELADE    2,49", "BROT    1,99 A", "SUMME EUR 4,48"),
            proxy.mentions().values.toSet(),
        )
        assertTrue(proxy.mentions().keys.all { it.startsWith("c1/${AmountRules.PRODUCER}/") })
    }

    /**
     * ⚠⚠ One document read by two devices before either has the other's rows: a desktop and a
     * phone lay out the same PDF with different whitespace (`drive-content-search.md` §20.2). An
     * amount both find has one key, so the realm holds each amount once, never two sets to be
     * summed. (The phone's single spaces hide the item lines from the rules: it finds the total only.)
     */
    @Test
    fun twoReadersOfOneDocument_differingInWhitespace_writeTheSameKeys() = runTest {
        val desktop = "Rechnung  Nr 7\r\nMARMELADE    2,49\nBROT\t1,99 A\n\nSUMME EUR  4,48\n"
        val phone = "Rechnung Nr 7\nMARMELADE 2,49\nBROT 1,99 A\nSUMME EUR 4,48"
        val keys = listOf(desktop, phone).map { text ->
            val proxy = proxy()
            AmountMentionWriter().session(proxy.executionContext).replace("c1", text)
            proxy.mentions().keys
        }
        assertEquals(3, keys[0].size, "${keys[0]}")
        assertEquals(1, keys[1].size, "${keys[1]}")
        assertTrue(keys[0].containsAll(keys[1]), "$keys")
    }

    @Test
    fun keyPositions_countLettersAndDigits_inAnyOrder() {
        val text = "ab 1,00\n  cd 2,00"
        val found = listOf(text.indexOf("2,00"), text.indexOf("1,00")).map { FoundAmount(it, "", 100, null, null) }
        assertEquals(listOf(7, 2), AmountMentionWriter.keyPositions(text, found).toList())
    }

    /** ⚠⚠ A library indexed before mentions existed gets them — read once more, and only once. */
    @Test
    fun anIndexBuiltWithoutMentions_isReadOnceMore_andThenNotAgain() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/rewe.txt", "c1", receipt) }

        indexer(index, mentions = false).index(proxy.executionContext, library.completeWalk())
        assertEquals(1, library.totalReads)
        assertEquals(emptyMap(), proxy.mentions())

        indexer(index).index(proxy.executionContext, library.completeWalk())
        assertEquals(2, library.totalReads, "the rules' version is in the stamp, so the document is read again")
        assertEquals(3, proxy.mentions().size)

        indexer(index).index(proxy.executionContext, library.completeWalk())
        assertEquals(2, library.totalReads, "and then it is current")
    }

    @Test
    fun aContentsMentionsAreReplacedWhole_soAnEarlierProducersRowsGo() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val emitter = RecordingEmitter()
        // A row an earlier version of the rules wrote for the same content.
        proxy.executionContext.saveData(
            Entity.create<AmountMention>(
                context = proxy.tContext,
                composite = AmountMention.create(
                    context = proxy.tContext,
                    contentId = "c1",
                    amount = Amount.create(proxy.tContext, 249, CurrencyCode.create(proxy.tContext, "EUR")),
                    position = 10,
                    line = "MARMELADE 2,49",
                    role = null,
                    producedBy = "amountRules/0",
                ),
            ),
        )
        val library = FakeLibrary().apply { put("/rewe.txt", "c1", receipt) }

        val result = indexer(InMemoryTextIndex(), emitter).index(proxy.executionContext, library.completeWalk())

        assertTrue(proxy.mentions().keys.none { it.contains("amountRules/0") }, proxy.mentions().keys.toString())
        assertEquals(1, result.mentions.deleted)
        assertEquals(listOf(AmountMention.ID), emitter.targets.map { it.entityType })
    }

    @Test
    fun anOverwrittenDocument_dropsTheOldContentsMentions() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/rewe.txt", "c1", receipt) }
        indexer(index).index(proxy.executionContext, library.completeWalk())

        library.put("/rewe.txt", "c2", "Kaffee    3,20\nSUMME EUR 3,20")
        indexer(index).index(proxy.executionContext, library.completeWalk())

        assertTrue(proxy.mentions().keys.all { it.startsWith("c2/") }, proxy.mentions().keys.toString())
        assertEquals(2, proxy.mentions().size)
    }

    @Test
    fun aDeletedDocument_dropsItsMentions_butOnlyAfterACompleteWalk() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            put("/rewe.txt", "c1", receipt)
            put("/kept.txt", "c2", "Kaffee    3,20\nSUMME EUR 3,20")
        }
        indexer(index).index(proxy.executionContext, library.completeWalk())
        library.files.remove("/rewe.txt")

        // ⚠ A partial walk is no evidence that a document is gone.
        indexer(index).index(proxy.executionContext, library.partialWalk())
        assertEquals(5, proxy.mentions().size)

        indexer(index).index(proxy.executionContext, library.completeWalk())
        assertTrue(proxy.mentions().keys.all { it.startsWith("c2/") }, proxy.mentions().keys.toString())
    }

    /**
     * ⚠⚠ A mention of a content this device never linked is not an orphan: it may be a file another
     * device has and this one has not synced yet. Only what this pass itself unlinked goes.
     */
    @Test
    fun anotherDevicesMention_ofAContentThisDeviceNeverSaw_survivesAReconcile() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        proxy.executionContext.saveData(
            Entity.create<AmountMention>(
                context = proxy.tContext,
                composite = AmountMention.create(
                    context = proxy.tContext,
                    contentId = "c-elsewhere",
                    amount = Amount.create(proxy.tContext, 990, CurrencyCode.create(proxy.tContext, "EUR")),
                    position = 0,
                    line = "Abo 9,90 €",
                    role = null,
                    producedBy = AmountRules.PRODUCER,
                ),
            ),
        )
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            put("/rewe.txt", "c1", receipt)
            put("/gone.txt", "c2", "Kaffee    3,20\nSUMME EUR 3,20")
        }
        indexer(index).index(proxy.executionContext, library.completeWalk())
        library.files.remove("/gone.txt")

        // A reconcile that drops something, so the orphan step runs.
        indexer(index).index(proxy.executionContext, library.completeWalk())

        assertTrue(proxy.mentions().keys.any { it.startsWith("c-elsewhere/") }, proxy.mentions().keys.toString())
        assertTrue(proxy.mentions().keys.none { it.startsWith("c2/") }, proxy.mentions().keys.toString())
    }

    /** ⚠⚠ The realm switch-off deletes every mention; a device switch-off deletes none (A48). */
    @Test
    fun aRealmWithdrawalDeletesEveryMention_aDeviceWithdrawalDeletesNone() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val library = FakeLibrary().apply { put("/rewe.txt", "c1", receipt) }
        indexer(InMemoryTextIndex()).index(proxy.executionContext, library.completeWalk())
        assertEquals(3, proxy.mentions().size)

        proxy.write(capability.deviceConsent, false, deviceId = CONTENT_SEARCH_DEVICE)
        indexer(InMemoryTextIndex()).index(proxy.executionContext, library.completeWalk())
        assertEquals(3, proxy.mentions().size, "this device stopped; another may still hold the realm's consent")

        proxy.write(capability.realmConsent, false)
        val result = indexer(InMemoryTextIndex()).index(proxy.executionContext, library.completeWalk())
        assertEquals(emptyMap(), proxy.mentions())
        // Three mentions and the facts row.
        assertEquals(4, result.mentions.deleted)
    }

    @Test
    fun aRealmWithdrawalFoundByTheReadinessCheck_deletesToo_withNoWalk() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val library = FakeLibrary().apply { put("/rewe.txt", "c1", receipt) }
        val indexer = indexer(InMemoryTextIndex())
        indexer.index(proxy.executionContext, library.completeWalk())

        proxy.write(capability.realmConsent, false)
        indexer.hasWork(proxy.executionContext)

        assertEquals(emptyMap(), proxy.mentions())
    }

    @Test
    fun withoutConsent_nothingIsWritten() = runTest {
        val proxy = proxy()
        val library = FakeLibrary().apply { put("/rewe.txt", "c1", receipt) }

        indexer(InMemoryTextIndex()).index(proxy.executionContext, library.completeWalk())

        assertEquals(emptyMap(), proxy.mentions())
    }

    @Test
    fun rowsThatCannotBeTombstoned_areKept_andCounted() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val emitter = RecordingEmitter()
        val library = FakeLibrary().apply { put("/rewe.txt", "c1", receipt) }
        indexer(InMemoryTextIndex(), emitter).index(proxy.executionContext, library.completeWalk())

        emitter.answer = false
        proxy.write(capability.realmConsent, false)
        val result = indexer(InMemoryTextIndex(), emitter).index(proxy.executionContext, library.completeWalk())

        // ⚠ Deleting without a tombstone would let the next device that syncs them bring them back,
        // and lose the ids a later tombstone needs.
        assertEquals(3, proxy.mentions().size)
        assertEquals(4, result.mentions.kept)
    }

    private fun TestProxy.mention(contentId: String, producedBy: String, line: String = "MARMELADE 2,49") {
        executionContext.saveData(
            Entity.create<AmountMention>(
                context = tContext,
                composite = AmountMention.create(
                    context = tContext,
                    contentId = contentId,
                    amount = Amount.create(tContext, 249, CurrencyCode.create(tContext, "EUR")),
                    position = 10,
                    line = line,
                    role = null,
                    producedBy = producedBy,
                ),
            ),
        )
    }

    /**
     * ⚠⚠ The blocker this order exists for: a replace whose old rows could not be tombstoned (a
     * locked realm) must not stamp the content current, or the old rows beside the new would be
     * summed twice for ever. The next pass reads it again and finishes the job.
     */
    @Test
    fun aReplaceThatCouldNotTombstone_leavesTheDocumentToBeReadAgain_andTheNextPassFinishes() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        proxy.mention("c1", producedBy = "amountRules/0")
        val emitter = RecordingEmitter(answer = false)
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply { put("/rewe.txt", "c1", receipt) }

        val first = indexer(index, emitter).index(proxy.executionContext, library.completeWalk())
        assertEquals(1, first.mentions.kept, first.summaryLine())
        assertTrue(proxy.mentions().keys.any { it.contains("amountRules/0") })

        emitter.answer = true
        indexer(index, emitter).index(proxy.executionContext, library.completeWalk())

        assertEquals(2, library.totalReads, "read again, because the stamp was not made current")
        assertTrue(proxy.mentions().keys.none { it.contains("amountRules/0") }, proxy.mentions().keys.toString())
        assertEquals(3, proxy.mentions().size)
    }

    /** ⚠⚠ The orphan half: a content whose mentions could not be tombstoned stays in the index, so the next pass finds it again. */
    @Test
    fun anOrphanThatCouldNotTombstone_isKeptInTheIndex_andForgottenByTheNextPass() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val emitter = RecordingEmitter()
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            put("/rewe.txt", "c1", receipt)
            put("/gone.txt", "c2", "Kaffee    3,20\nSUMME EUR 3,20")
        }
        indexer(index, emitter).index(proxy.executionContext, library.completeWalk())
        library.files.remove("/gone.txt")

        emitter.answer = false
        val stuck = indexer(index, emitter).index(proxy.executionContext, library.completeWalk())
        // Two mentions and the facts row, all kept for the next pass.
        assertEquals(3, stuck.mentions.kept, stuck.summaryLine())
        assertEquals(0, stuck.contentsForgotten, "the content is what remembers the rows still owed a tombstone")

        emitter.answer = true
        indexer(index, emitter).index(proxy.executionContext, library.completeWalk())
        assertTrue(proxy.mentions().keys.none { it.startsWith("c2/") }, proxy.mentions().keys.toString())
    }

    /**
     * ⚠⚠ A device that could not extract a document writes nothing: the same bytes may have been read
     * on another device, whose rows are right, and a replace with nothing would tombstone them.
     */
    @Test
    fun aFailedExtraction_leavesAnotherDevicesRowsAlone() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        proxy.mention("c1", producedBy = AmountRules.PRODUCER)
        val library = FakeLibrary().apply { put("/big.pdf", "c1", DocumentText.Failed("over the size cap")) }

        indexer(InMemoryTextIndex()).index(proxy.executionContext, library.completeWalk())

        assertEquals(1, proxy.mentions().size)
    }

    /** `contentId → epochDay` of every [DocumentFacts] row (§4.6). */
    private fun TestProxy.facts(): Map<String, Long?> {
        val ref = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(context = tContext, type = TList.ID, relationId = InferenceService.Relations.DOCUMENT_FACTS),
            isEntity = true,
            elementSchemaId = DocumentFacts.ID,
        )
        return executionContext.getArrayData(ref)?.toList().orEmpty().associate { row ->
            val entity = row as Entity<*>
            entity.getFieldValue<TString>(DocumentFacts.Fields.CONTENT_ID).get() to
                entity.getOptionalFieldValue<org.tenshu.core.number.TInteger>(DocumentFacts.Fields.EPOCH_DAY)?.get()
        }
    }

    @Test
    fun aPassRecordsEachDocumentsDate_andItGoesWithTheDocument() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val index = InMemoryTextIndex()
        val library = FakeLibrary().apply {
            put("/dated.txt", "c1", "Rechnung\nDatum: 05.02.2026\nBrot    1,99\nSUMME EUR 1,99")
            put("/undated.txt", "c2", "Kaffee    3,20\nSUMME EUR 3,20")
        }
        indexer(index).index(proxy.executionContext, library.completeWalk())

        // ⚠ The undated one has a row with no date, so an earlier reader's date cannot outlive it.
        assertEquals(mapOf("c1" to DocumentDates.day(2026, 2, 5), "c2" to null), proxy.facts())

        library.files.remove("/dated.txt")
        indexer(index).index(proxy.executionContext, library.completeWalk())
        assertEquals(setOf("c2"), proxy.facts().keys)
    }

    @Test
    fun aDocumentWithNoMoneyInIt_hasNoMentions() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val library = FakeLibrary().apply { put("/letter.txt", "c1", "Dear aunt, thank you for the socks.") }

        indexer(InMemoryTextIndex()).index(proxy.executionContext, library.completeWalk())

        assertEquals(emptyMap(), proxy.mentions())
    }
}
