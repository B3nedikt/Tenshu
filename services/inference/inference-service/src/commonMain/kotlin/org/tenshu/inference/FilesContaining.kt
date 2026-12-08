package org.tenshu.inference

import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.collection.list.TList
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.int
import org.tenshu.core.schema.listType
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.string
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/**
 * The files whose **content** contains [text], best first, capped at [limit]
 * (`drive-content-search.md` CS-D2) — the lexical sibling of [photosLike], and deliberately the same
 * shape.
 *
 * **Why an op.** A ranked text query is not a filter any more than a nearest-neighbour search is:
 * it scores what matched and keeps the best few, and the thing it reads is a device-local index
 * that is no realm row, so the chain DSL has nothing to run a predicate against. IN-D12's argument
 * for `photosLike`, one index later.
 *
 * ⚠⚠ **The first op here that returns content rather than a path.** A [FileTextMatch] carries a
 * snippet — a piece of the user's document, in plaintext, across IPC. It is capped in length
 * ([FileTextMatch.MAX_SNIPPET_CHARS]) and the op caps how many come back
 * ([MAX_RESULTS]); a caller that may read file *names* is not thereby a caller that may quote file
 * *contents* (threat model A47, T-C-23).
 *
 * ⚠⚠ **Throws [ContentSearchUnavailable] rather than returning an empty list** when the capability
 * is off, nothing is indexed yet, the index is out of step, or this platform has no index at all.
 * "Nothing matched" and "this cannot run here" are different answers — see that error.
 *
 * ⚠ **What matches is the proxy's index's to say, and it is lexical.** Every whitespace-separated
 * term of [text] must occur in the document. Nothing is stemmed and nothing is semantic
 * (CS-D1): "invoices" does not find "invoice" unless the index matches substrings.
 *
 * @param text the words to find; blank returns nothing
 * @param limit maximum results, clamped to [MAX_RESULTS]; `0` or less returns nothing
 */
suspend fun InferenceService.filesContaining(
    text: String,
    limit: Int,
): TResult<TList<FileTextMatch>> =
    findOperation<FilesContaining>(FilesContaining.ID)
        .filesContaining(text, limit)
        .asTaskInteractor<TList<FileTextMatch>>()
        .execute()

interface FilesContaining : Operation {

    override val schema: OperationSchema
        get() = Schema

    fun filesContaining(text: String, limit: Int): RequestObject

    companion object {
        const val ID = "tenshu/inference/filesContaining"

        /**
         * The most results one call returns, whatever [Params.LIMIT] asks for.
         *
         * ⚠ A bound on **content crossing IPC**, not on work: each result carries a snippet, so an
         * unbounded limit would be a way to read a library out through the search box.
         */
        const val MAX_RESULTS = 100

        /** The longest query the proxy reads; the rest is ignored rather than refused. */
        const val MAX_QUERY_CHARS = 256

        val Schema = operation(
            id = ID,
            receiver = InferenceService.Schema.toType(),
            params = {
                string(id = Params.TEXT)
                int(id = Params.LIMIT)
            },
            returnType = listType(FileTextMatch.Schema),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val TEXT = "$ID/text"
        const val LIMIT = "$ID/limit"
    }
}
