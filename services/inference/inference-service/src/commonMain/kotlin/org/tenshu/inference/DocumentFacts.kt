package org.tenshu.inference

import org.tenshu.core.Composite
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.entity.CompositeDataIdProvider
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.number.TInteger
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.int
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId
import org.tenshu.core.trait.ConflictStrategy
import org.tenshu.core.trait.SyncStrategy
import org.tenshu.core.trait.Syncable

/**
 * **What a document says about itself as a whole** — today, its date (`core-chain-aggregates.md`
 * §4.6). One row per content, beside that content's [AmountMention]s, so a question can be asked
 * over a span of time ("how much did I spend on coffee last month").
 *
 * ⚠ A row of its own, never a field on [AmountMention]: a date belongs to the document, not to each
 * amount in it, and a new field on the mention would reshape every row of it (HR 9). This is the
 * `DocumentFacts` the proposal foresaw in §5.2 for exactly that reason.
 *
 * ⚠⚠ **The date the document states, never the file's.** An upload date says when a file reached
 * the library, which for an imported folder is one day for years of receipts. A document whose
 * date the rules cannot read has [epochDay] absent, and a question over a span names it rather
 * than guessing.
 *
 * Realm data, synced and sealed as the mentions are (threat model A48).
 */
interface DocumentFacts : Composite {

    override val schema: CompositeSchema get() = Schema

    /** The document's `File.contentId` — the primary key. */
    val contentId: TString
        get() = getField(Fields.CONTENT_ID)

    /**
     * The document's own date, as days since 1970-01-01 — a calendar day, no time and no zone, as a
     * receipt prints it. Absent when the document does not say.
     */
    val epochDay: TInteger?
        get() = getOptionalField(Fields.EPOCH_DAY)

    /** The rules that read it, so a better reader replaces its rows. */
    val producedBy: TString
        get() = getField(Fields.PRODUCED_BY)

    companion object {
        const val ID = "tenshu/inference/documentFacts"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            traits = listOf(
                DocumentFactsDataIdProvider.Schema,
                Syncable(SyncStrategy.Eager, ConflictStrategy.LastWriterWins),
            ),
            fields = {
                string(Fields.CONTENT_ID)
                int(Fields.EPOCH_DAY, isOptional = true)
                string(Fields.PRODUCED_BY)
            },
        )

        fun create(context: TContext, contentId: String, epochDay: Long?, producedBy: String): DocumentFacts = context.create(
            type = ID,
            fields = listOf(contentId, epochDay, producedBy),
        )
    }

    object Fields {
        const val CONTENT_ID = "$ID/contentId"
        const val EPOCH_DAY = "$ID/epochDay"
        const val PRODUCED_BY = "$ID/producedBy"
    }
}

interface DocumentFactsDataIdProvider : CompositeDataIdProvider<DocumentFacts> {

    override val schema: StringDataIdProviderSchema get() = Schema

    companion object {
        const val ID = "tenshu/inference/documentFacts/dataIdProvider"

        val Schema: StringDataIdProviderSchema = stringDataId(
            id = ID,
            fieldRef = DocumentFacts.Fields.CONTENT_ID,
        )
    }
}
