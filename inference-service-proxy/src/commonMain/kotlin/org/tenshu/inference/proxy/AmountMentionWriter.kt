package org.tenshu.inference.proxy

import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.money.Amount
import org.tenshu.core.money.CurrencyCode
import org.tenshu.inference.AmountMention
import org.tenshu.inference.DocumentFacts
import org.tenshu.inference.InferenceService
import org.tenshu.sync.common.TombstoneEmitter

/**
 * Writes and deletes `AmountMention` rows for the document pass (`core-chain-aggregates.md` A3).
 *
 * ⚠⚠ **These rows are realm data that quote documents** (threat model A48). Every rule here is one
 * that entry makes:
 *  - **One content's mentions are replaced whole.** Writing a content's mentions deletes every
 *    other row for that content — a row the same rules no longer find, and every row of an earlier
 *    producer — so a new [AmountRules.VERSION] never leaves two sets to be summed twice.
 *  - **Deleting is a tombstone first**, then the local row, as `renamePerson` does: a row deleted
 *    only here would come back from the next device that syncs it. ⚠ When the emitter cannot name
 *    the rows for the wire (`null`), they are KEPT: deleting them would lose the only ids a later
 *    tombstone could name. ⚠⚠ The CALLER makes the retry happen — `DocumentIndexer` stores a stale
 *    stamp after a replace that kept rows, and keeps a content in the index after a forget that
 *    kept rows — so a kept row is never a row nobody will look at again.
 *
 * ⚠ It never checks consent: the pass does, per document, before it calls in.
 */
class AmountMentionWriter(
    /** `null` where nothing syncs (a test, a platform without the sync service): deletes are local. */
    private val tombstoneEmitter: () -> TombstoneEmitter? = { null },
) {

    /** What the pass folds into every document's freshness stamp, so a rules change re-reads it once. */
    val stampSuffix: String get() = "+${AmountRules.ID}${AmountRules.VERSION}+${DocumentDates.ID}${DocumentDates.VERSION}"

    /** One pass's view of the mention rows, read once and kept current as it writes. */
    fun session(executionContext: ExecutionContext): Session = Session(executionContext)

    inner class Session internal constructor(private val executionContext: ExecutionContext) {

        /** contentId → the keys of its rows. ⚠ Read on first use, never per document: see the class note. */
        private val byContent: MutableMap<String, MutableSet<String>> by lazy { readAll() }

        /** The contents that have a [DocumentFacts] row — read once, like [byContent]. */
        private val factsOf: MutableSet<String> by lazy { readFacts() }

        /**
         * [AmountRules.find] over [text], as [contentId]'s complete set of mentions.
         *
         * @param fromPixels [text] was read out of pixels: every row's producer carries [FROM_PIXELS],
         *   which is how [deleteFromPixels] finds them (CS5-D6).
         * @param onlyWithATotal write nothing unless a total is among the amounts found: an image's
         *   text, where only a receipt's amounts are money spent (CS5-D13). ⚠ Then the content's
         *   rows are FORGOTTEN, not left: an earlier rules version may have found a total in it.
         * @return how many rows were written. ⚠ Rows that could not be tombstoned are kept and
         *   counted in [Outcome.kept].
         */
        fun replace(contentId: String, text: String, fromPixels: Boolean = false, onlyWithATotal: Boolean = false): Outcome {
            val context = executionContext.context
            val found = AmountRules.find(text)
            if (onlyWithATotal && found.none { it.role == AmountMention.Roles.TOTAL }) return forget(listOf(contentId))
            val written = HashSet<String>()
            val positions = keyPositions(text, found)
            for ((index, amount) in found.withIndex()) {
                val currency = amount.currency?.let { code ->
                    runCatching { CurrencyCode.create(context, code) }.getOrNull()
                }
                val row = AmountMention.create(
                    context = context,
                    contentId = contentId,
                    amount = Amount.create(context, amount.minor, currency),
                    position = positions[index],
                    line = amount.line,
                    role = amount.role,
                    producedBy = if (fromPixels) AmountRules.PRODUCER + FROM_PIXELS else AmountRules.PRODUCER,
                )
                executionContext.saveData(Entity.create<AmountMention>(context = context, composite = row))
                written += row.mentionKey.get()
            }
            val stale = byContent[contentId].orEmpty() - written
            val kept = delete(stale, AmountMention.ID)
            byContent[contentId] = (written + kept).toMutableSet()
            // The document's date (§4.6), one row per content, keyed by it: a re-read overwrites it.
            // ⚠ Written even when no date was found, so an earlier reader's date does not outlive it.
            executionContext.saveData(
                Entity.create<DocumentFacts>(
                    context = context,
                    composite = DocumentFacts.create(context, contentId, DocumentDates.find(text), if (fromPixels) FACTS_PRODUCER + FROM_PIXELS else FACTS_PRODUCER),
                ),
            )
            factsOf += contentId
            return Outcome(written = written.size + 1, deleted = stale.size - kept.size, kept = kept.size)
        }

        /**
         * Every mention of [contentIds] — the contents the text index forgot because no live file
         * carries them any more (A48's orphans). ⚠ Only contents the index itself dropped, under
         * its two-proof reconcile: a content this device never linked may be a file another device
         * has and this one has not synced yet.
         */
        fun forget(contentIds: Collection<String>): Outcome {
            val doomed = contentIds.flatMap { byContent[it].orEmpty() }.toSet()
            val kept = delete(doomed, AmountMention.ID)
            contentIds.forEach { id -> byContent[id]?.retainAll(kept) }
            val facts = contentIds.filter { it in factsOf }.toSet()
            val factsKept = delete(facts, DocumentFacts.ID)
            factsOf -= (facts - factsKept)
            return Outcome(written = 0, deleted = doomed.size - kept.size + facts.size - factsKept.size, kept = kept.size + factsKept.size)
        }

        /** Every mention in the realm — an explicit **realm** withdrawal of the document switch. */
        fun deleteAll(): Outcome {
            val doomed = byContent.values.flatten().toSet()
            val kept = delete(doomed, AmountMention.ID)
            byContent.values.forEach { it.retainAll(kept) }
            val facts = factsOf.toSet()
            val factsKept = delete(facts, DocumentFacts.ID)
            factsOf -= (facts - factsKept)
            return Outcome(written = 0, deleted = doomed.size - kept.size + facts.size - factsKept.size, kept = kept.size + factsKept.size)
        }

        /**
         * Every mention and document date read out of pixels, by any device — an explicit **realm**
         * withdrawal of `TEXT_IN_IMAGES` (CS5-D6). ⚠ Found by their producer's [FROM_PIXELS] mark,
         * read here and not kept: it is asked rarely, and only while that withdrawal holds.
         */
        fun deleteFromPixels(): Outcome {
            val (mentionKeys, factContents) = readFromPixels()
            val kept = delete(mentionKeys, AmountMention.ID)
            if (mentionKeys.isNotEmpty()) byContent.values.forEach { it.removeAll(mentionKeys - kept) }
            val factsKept = delete(factContents, DocumentFacts.ID)
            factsOf -= (factContents - factsKept)
            return Outcome(
                written = 0,
                deleted = mentionKeys.size - kept.size + factContents.size - factsKept.size,
                kept = kept.size + factsKept.size,
            )
        }

        private fun readFromPixels(): Pair<Set<String>, Set<String>> {
            val mentions = rows(InferenceService.Relations.AMOUNT_MENTIONS, AmountMention.ID).mapNotNullTo(HashSet()) { row ->
                row.text(AmountMention.Fields.MENTION_KEY)
                    ?.takeIf { row.text(AmountMention.Fields.PRODUCED_BY)?.endsWith(FROM_PIXELS) == true }
            }
            val facts = rows(InferenceService.Relations.DOCUMENT_FACTS, DocumentFacts.ID).mapNotNullTo(HashSet()) { row ->
                row.text(DocumentFacts.Fields.CONTENT_ID)
                    ?.takeIf { row.text(DocumentFacts.Fields.PRODUCED_BY)?.endsWith(FROM_PIXELS) == true }
            }
            return mentions to facts
        }

        private fun rows(relation: String, schema: String) = executionContext.getArrayData(
            ArrayDatabaseReference(
                arrayId = DataId.RelationDataId.create(context = executionContext.context, type = TList.ID, relationId = relation),
                isEntity = true,
                elementSchemaId = schema,
            ),
        )?.toList().orEmpty()

        /** @return the keys that were NOT deleted because they could not be tombstoned. */
        private fun delete(keys: Set<String>, type: String): Set<String> {
            if (keys.isEmpty()) return emptySet()
            val ids = keys.associateWith { key ->
                DataId.StringDataId.create(context = executionContext.context, type = type, keyValue = key)
            }
            val emitter = tombstoneEmitter()
            if (emitter != null) {
                val named = emitter.emitAll(ids.values.map { TombstoneEmitter.Target(it, type) })
                if (named == null) {
                    println("AmountMentions -> ${keys.size} rows could not be tombstoned; kept for the next pass")
                    return keys
                }
            }
            ids.values.forEach { executionContext.deleteData(it) }
            return emptySet()
        }

        private fun readAll(): MutableMap<String, MutableSet<String>> {
            val ref = ArrayDatabaseReference(
                arrayId = DataId.RelationDataId.create(
                    context = executionContext.context,
                    type = TList.ID,
                    relationId = InferenceService.Relations.AMOUNT_MENTIONS,
                ),
                isEntity = true,
                elementSchemaId = AmountMention.ID,
            )
            val out = HashMap<String, MutableSet<String>>()
            executionContext.getArrayData(ref)?.toList().orEmpty().forEach { row ->
                val contentId = row.text(AmountMention.Fields.CONTENT_ID) ?: return@forEach
                val key = row.text(AmountMention.Fields.MENTION_KEY) ?: return@forEach
                out.getOrPut(contentId) { HashSet() } += key
            }
            return out
        }

        private fun readFacts(): MutableSet<String> {
            val ref = ArrayDatabaseReference(
                arrayId = DataId.RelationDataId.create(
                    context = executionContext.context,
                    type = TList.ID,
                    relationId = InferenceService.Relations.DOCUMENT_FACTS,
                ),
                isEntity = true,
                elementSchemaId = DocumentFacts.ID,
            )
            return executionContext.getArrayData(ref)?.toList().orEmpty()
                .mapNotNullTo(HashSet()) { it.text(DocumentFacts.Fields.CONTENT_ID) }
        }
    }

    companion object {
        /**
         * Each of [found]'s positions as the number of letters and digits in [text] before it: the
         * row's [AmountMention.position], and so part of its key.
         *
         * ⚠⚠ **Never the character offset.** Two readers of one PDF give the same letters and digits
         * and different whitespace (`drive-content-search.md` §20.2), so offsets differ by device.
         * Two devices that read a document before either synced the other's rows would then each
         * keep their own set, and a sum would count every amount twice. Counted this way, an amount
         * both find has one key, whichever device wrote it last.
         */
        fun keyPositions(text: String, found: List<FoundAmount>): IntArray {
            val out = IntArray(found.size)
            val order = found.indices.sortedBy { found[it].position }
            var counted = 0
            var at = 0
            for (index in order) {
                val until = found[index].position.coerceIn(0, text.length)
                while (at < until) {
                    if (text[at].isLetterOrDigit()) counted++
                    at++
                }
                out[index] = counted
            }
            return out
        }

        /** [DocumentFacts.producedBy]. */
        val FACTS_PRODUCER: String = "${DocumentDates.ID}/${DocumentDates.VERSION}"

        /**
         * Ends the producer of a row read out of pixels (CS5-D6). ⚠⚠ The only record, realm-wide, of
         * which rows came from a scan: no reader filters on the producer, and none may strip it.
         */
        const val FROM_PIXELS: String = "+ocr"
    }

    data class Outcome(val written: Int, val deleted: Int, val kept: Int) {
        operator fun plus(other: Outcome) = Outcome(written + other.written, deleted + other.deleted, kept + other.kept)

        companion object {
            val NONE = Outcome(0, 0, 0)
        }
    }

    private fun Data.text(fieldId: String): String? = runCatching {
        when (this) {
            is Entity<*> -> getFieldValue<TString>(fieldId).get()
            is Composite -> getField<TString>(fieldId).get()
            else -> null
        }
    }.getOrNull()
}
