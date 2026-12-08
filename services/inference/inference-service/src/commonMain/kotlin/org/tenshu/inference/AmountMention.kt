package org.tenshu.inference

import org.tenshu.core.Composite
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.entity.CompositeDataIdProvider
import org.tenshu.core.entity.Entity
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.money.Amount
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
 * **One sum of money found in a document's text, with the line it sits on**
 * (`core-chain-aggregates.md` §5.2, A2). Nothing here knows what a receipt is: the question decides
 * which mentions count (§5.1).
 *
 * ⚠⚠ **Realm data that quotes the document.** [line] is up to [MAX_LINE_CHARS] characters of the
 * document's own text, and these rows sync — unlike the text index, which never leaves the device
 * (threat model A47). Custody is the ordinary sealed sync plane (A48): House Rule #1 holds, the
 * relay sees ciphertext. ⚠ Made only from documents in the **personal** realm; a document in a
 * shared folder is not read for mentions (A48).
 *
 * - **Keyed by content, never a path** ([contentId]): a rename moves nothing, a copy shares its
 *   mentions, an overwrite is new content. ⚠ The same bytes uploaded twice are two contents, so a
 *   sum counts a document once per `File.ContentHash` (§5.2).
 * - **[mentionKey] = content + producer + [position]**, so the same rules find the same keys
 *   again, on any device and through any reader of the format, and a better producer
 *   ([producedBy]) replaces only its own rows.
 * - ⚠ A flat row, not a list inside a document row: the chain has no `flatMap`, and small
 *   independent rows sync and tombstone one by one, as [MediaLabel] does.
 */
interface AmountMention : Composite {

    override val schema: CompositeSchema get() = Schema

    /** [key] — the primary key. */
    val mentionKey: TString
        get() = getField(Fields.MENTION_KEY)

    /** The document's `File.contentId`. */
    val contentId: TString
        get() = getField(Fields.CONTENT_ID)

    val amount: Amount
        get() = getField(Fields.AMOUNT)

    /**
     * Where in the document the amount starts: the letters and digits of its extracted text before
     * it. ⚠ Not a character offset: whitespace differs between readers, and this is in the key.
     */
    val position: TInteger
        get() = getField(Fields.POSITION)

    /** The text line the amount sits on, at most [MAX_LINE_CHARS] characters. */
    val line: TString
        get() = getField(Fields.LINE)

    /** One of [Roles], when the extractor can tell; absent when it cannot. */
    val role: TString?
        get() = getOptionalField(Fields.ROLE)

    /** The extractor's id and version, so a better extractor replaces its rows and nobody else's. */
    val producedBy: TString
        get() = getField(Fields.PRODUCED_BY)

    companion object {
        const val ID = "tenshu/inference/amountMention"

        /** The longest [line] a row carries — a line of a receipt, never a paragraph. */
        const val MAX_LINE_CHARS = 160

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            traits = listOf(
                AmountMentionDataIdProvider.Schema,
                // ⚠ Eager, as labels are (IN-D5): small, and useful on every device at once.
                Syncable(SyncStrategy.Eager, ConflictStrategy.LastWriterWins),
            ),
            fields = {
                string(Fields.MENTION_KEY)
                string(Fields.CONTENT_ID)
                composite(Fields.AMOUNT, Amount.Schema)
                int(Fields.POSITION)
                string(Fields.LINE)
                string(Fields.ROLE, isOptional = true)
                string(Fields.PRODUCED_BY)
            },
        )

        fun create(
            context: TContext,
            contentId: String,
            amount: Amount,
            position: Int,
            line: String,
            role: String?,
            producedBy: String,
        ): AmountMention = context.create(
            type = ID,
            fields = listOf(
                key(contentId, producedBy, position),
                contentId,
                amount,
                // ⚠ A LONG on the wire; an Int compiles and fails at save time.
                position.toLong(),
                // ⚠⚠ Cut HERE, the last line before storage and sync, so the cap is the type's.
                line.take(MAX_LINE_CHARS),
                role,
                producedBy,
            ),
        )

        /** Built here so a reader can name a row without materialising it. */
        fun key(contentId: String, producedBy: String, position: Int): String = "$contentId/$producedBy/$position"
    }

    /**
     * What an extractor may say about an amount: the **kind of document** it is in, when the
     * document's title says so, and whether its line **totals** the document — joined as
     * `"kind:total"`, either alone, or absent (`core-chain-aggregates.md` §4.5).
     *
     * ⚠ A hint, never a schema: the values are strings in [role], so a new kind is a new constant
     * and a rules version, not a reshape. ⚠ Absent kind is the ordinary case — an invoice, a
     * receipt — and is never guessed.
     */
    object Roles {
        /** The amount on a line that totals the document: "Total", "Summe", "Gesamt". */
        const val TOTAL = "total"

        /** An offer, quote or estimate ("Angebot", "Kostenvoranschlag"): nothing was paid by it. */
        const val QUOTE = "quote"

        /** An order confirmation ("Auftragsbestätigung"): often repeated by an invoice or a receipt. */
        const val ORDER = "order"

        /** An installment invoice ("Abschlagsrechnung"): a final invoice may already contain it. */
        const val INSTALLMENT = "installment"

        /** A final invoice ("Schlussrechnung"): may contain the installments invoiced before it. */
        const val FINAL = "final"

        val KINDS: Set<String> = setOf(QUOTE, ORDER, INSTALLMENT, FINAL)

        /** [role] for an amount in a document of [kind] (or none) on a [total] line (or not). */
        fun of(kind: String?, total: Boolean): String? = when {
            kind == null -> if (total) TOTAL else null
            total -> "$kind:$TOTAL"
            else -> kind
        }

        /** Whether [role] marks a total line, of any kind of document. */
        fun isTotal(role: String?): Boolean = role == TOTAL || role?.endsWith(":$TOTAL") == true

        /** The kind of document [role] names, or `null`. */
        fun kindOf(role: String?): String? = role?.substringBefore(':')?.takeIf { it in KINDS }

        /** Every role value that marks a total — what a reader filters on with `oneOf`. */
        val TOTALS: List<String> = listOf(TOTAL) + KINDS.map { "$it:$TOTAL" }
    }

    object Fields {
        const val MENTION_KEY = "$ID/mentionKey"
        const val CONTENT_ID = "$ID/contentId"
        const val AMOUNT = "$ID/amount"
        const val POSITION = "$ID/position"
        const val LINE = "$ID/line"
        const val ROLE = "$ID/role"
        const val PRODUCED_BY = "$ID/producedBy"
    }
}

interface AmountMentionDataIdProvider : CompositeDataIdProvider<AmountMention> {

    override val schema: StringDataIdProviderSchema get() = Schema

    companion object {
        const val ID = "tenshu/inference/amountMention/dataIdProvider"

        val Schema: StringDataIdProviderSchema = stringDataId(
            id = ID,
            fieldRef = AmountMention.Fields.MENTION_KEY,
        )
    }
}

// Projected-row reads: a `select { fields(…) }` chain yields `Entity<AmountMention>`.

val Entity<out AmountMention>.mentionKey: TString
    get() = getFieldValue(AmountMention.Fields.MENTION_KEY)

val Entity<out AmountMention>.contentId: TString
    get() = getFieldValue(AmountMention.Fields.CONTENT_ID)

val Entity<out AmountMention>.amount: Amount
    get() = getFieldValue(AmountMention.Fields.AMOUNT)

val Entity<out AmountMention>.line: TString
    get() = getFieldValue(AmountMention.Fields.LINE)

val Entity<out AmountMention>.producedBy: TString
    get() = getFieldValue(AmountMention.Fields.PRODUCED_BY)
