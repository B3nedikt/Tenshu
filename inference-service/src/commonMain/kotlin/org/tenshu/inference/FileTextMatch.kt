package org.tenshu.inference

import org.tenshu.core.Composite
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.number.TInteger
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.int
import org.tenshu.core.schema.string

/**
 * One result of a content search: a file, the piece of its text that matched, and how well
 * (`drive-content-search.md` CS-D2).
 *
 * ⚠⚠ **Not a stored row, and never synced** — the return shape of [FilesContaining], like
 * [SimilarPhoto]. Nothing saves one: a match is a fact about a query.
 *
 * ⚠⚠ **[snippet] is the user's content.** It is plaintext from inside a document, which no other
 * result shape on this service carries. [create] cuts it to [MAX_SNIPPET_CHARS] whatever the caller
 * hands it, so the cap is a property of the type rather than of one implementation's care.
 *
 * ⚠ The path is `:file-service`'s and stays opaque here, as [SimilarPhoto.filePath] does.
 */
interface FileTextMatch : Composite {

    override val schema: CompositeSchema get() = Schema

    val filePath: TString
        get() = getField(Fields.FILE_PATH)

    /** The matched text in its surroundings, at most [MAX_SNIPPET_CHARS] characters. */
    val snippet: TString
        get() = getField(Fields.SNIPPET)

    /**
     * How well it matched, `0…1000`, higher is better.
     *
     * ⚠ **A rank within one answer, not a measure.** It orders the results of one call; it is not
     * comparable across queries and says nothing about a threshold. ⚠ `0` is also what a match the
     * index could not rank carries (a term too short for the index, found by a scan).
     */
    val scorePerMille: TInteger
        get() = getField(Fields.SCORE_PER_MILLE)

    /** One of [Sources]: where the matched text came from. */
    val source: TString
        get() = getField(Fields.SOURCE)

    /**
     * The `File.contentId` the text was indexed from — and, by the search's own check, the content
     * [filePath] carries now. What joins a match to its [AmountMention]s without a file-plane read
     * (`core-chain-aggregates.md` §5.3).
     */
    val contentId: TString
        get() = getField(Fields.CONTENT_ID)

    companion object {
        const val ID = "tenshu/inference/fileTextMatch"

        /** The longest [snippet] a result carries — a few lines of a result row, never a page. */
        const val MAX_SNIPPET_CHARS = 160

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            fields = {
                string(Fields.FILE_PATH)
                string(Fields.SNIPPET)
                int(Fields.SCORE_PER_MILLE)
                string(Fields.SOURCE)
                string(Fields.CONTENT_ID)
            },
        )

        fun create(
            context: TContext,
            filePath: String,
            snippet: String,
            scorePerMille: Int,
            source: String,
            contentId: String,
        ): FileTextMatch = context.create(
            type = ID,
            fields = listOf(
                filePath,
                // ⚠⚠ Cut HERE, not only where the snippet is made: this is the last line before
                // the wire, and the cap must hold for every implementation that ever builds one.
                snippet.take(MAX_SNIPPET_CHARS),
                // ⚠ A LONG on the wire; an Int compiles and fails at save time (IN-3a found this).
                scorePerMille.coerceIn(0, 1_000).toLong(),
                source,
                contentId,
            ),
        )
    }

    /**
     * Where a match's text came from. ⚠ A token a UI may show as a badge, and what a caller that
     * trusts a text layer more than a model's reading filters on.
     */
    object Sources {
        /** The document's own text: a text file, or the text layer of a PDF. */
        const val TEXT_LAYER = "textLayer"

        /** Text a model read out of pixels. ⚠ Nothing produces it yet (CS-5). */
        const val OCR = "ocr"
    }

    object Fields {
        const val FILE_PATH = "$ID/filePath"
        const val SNIPPET = "$ID/snippet"
        const val SCORE_PER_MILLE = "$ID/scorePerMille"
        const val SOURCE = "$ID/source"
        const val CONTENT_ID = "$ID/contentId"
    }
}
