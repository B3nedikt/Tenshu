package org.tenshu.inference

import org.tenshu.core.TError
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.string
import org.tenshu.core.toTString

/**
 * Content search could not run here — thrown by `filesContaining` instead of returning nothing
 * (`drive-content-search.md` CS-D2).
 *
 * ⚠⚠ **An empty list is a lie in every one of these cases**, for [SemanticSearchUnavailable]'s
 * reason: "no file contains that" and "this device cannot look inside your files" are different
 * sentences, and a switched-off feature that answers with an empty success is indistinguishable
 * from a working one with no results — so nobody is ever told to switch it on.
 *
 * ⚠ [reason] is a stable machine-readable token, not a sentence: the caller decides what to say and
 * in which language.
 */
interface ContentSearchUnavailable : TError {

    override val schema: CompositeSchema get() = Schema

    /** One of [Reasons]. */
    val reason: TString
        get() = getField(Fields.REASON)

    val message: TString
        get() = getField(Fields.MESSAGE)

    companion object {
        const val ID = "tenshu/result/error/contentSearchUnavailable"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = TError.Schema,
            fields = {
                string(Fields.REASON)
                string(Fields.MESSAGE)
            },
        )

        fun create(
            context: TContext,
            reason: String,
            message: String,
        ): ContentSearchUnavailable = context.create(
            type = ID,
            fields = listOf(
                reason.toTString(context),
                message.toTString(context),
            ),
        )
    }

    /** ⚠ Four reasons, because they need four different responses from a UI. */
    object Reasons {
        /** `TEXT_IN_DOCUMENTS` is off for this realm or this device. The one a UI turns into an action. */
        const val NO_CONSENT = "noConsent"

        /**
         * Consent, and an index, but **no pass has been through the library yet**: ask again after
         * one. ⚠ Not "nothing matched": once a pass has completed, an index with no text answers an
         * empty result instead (`drive-content-search.md` §17).
         */
        const val NOT_INDEXED = "notIndexed"

        /**
         * The index is there and cannot be trusted as it stands: it was built in a format this
         * build does not read, it will not open, or it belongs to another realm. A pass rebuilds
         * it; nothing a user can do sooner.
         */
        const val INDEX_OUT_OF_STEP = "indexOutOfStep"

        /**
         * This platform has no full-text index at all.
         *
         * ⚠ Distinct from [NOT_INDEXED], which passes: waiting changes nothing here, and a screen
         * that says "still indexing" on a device that never will is the lie this error exists to
         * prevent. ⚠ Reported before [NO_CONSENT] for `photosLike`'s reason — a switch that changes
         * nothing must not be the thing the user is sent to.
         */
        const val NO_INDEX = "noIndex"

        /**
         * Every term of the query is shorter than the index can match on its own (three
         * characters under the trigram tokenizer).
         *
         * ⚠⚠ Refused rather than answered: such a query could only be a scan of every indexed
         * document's text, held under the index's single lock, on every debounced keystroke
         * (`drive-content-search.md` §15). ⚠ The cost is two-character words — 東京 — which a
         * user must search with a longer phrase.
         */
        const val QUERY_TOO_SHORT = "queryTooShort"

        /** The shortest term the index matches by itself. A query of only shorter ones is [QUERY_TOO_SHORT]. */
        const val MIN_TERM_CHARS = 3
    }

    object Fields {
        const val REASON = "$ID/reason"
        const val MESSAGE = "$ID/message"
    }
}
