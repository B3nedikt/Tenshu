package org.tenshu.inference

import org.tenshu.core.Service
import org.tenshu.core.collection.list.TList
import org.tenshu.core.schema.ServiceSchema
import org.tenshu.core.schema.service
import org.tenshu.core.schema.serviceDataRelation
import org.tenshu.core.schema.typeOf

/**
 * The inference service (`inference-service.md` IN-D12) — the owner of **derived rows**: labels
 * from photographs, and the amounts of money found in documents (A2).
 *
 * ⚠ `:file-service` stays free of ML concepts: a file does not know what a model thinks of it, and
 * the labels live here precisely so improving a model never reshapes the platform's hottest
 * composite.
 *
 * ⚠ Only labels are synced state. Embeddings, templates and the models themselves are device-local
 * (IN-D4/IN-D5) and appear nowhere in this schema.
 */
interface InferenceService : Service {

    override val schema: ServiceSchema get() = Schema

    /** Everything any model has said about the user's files. */
    val labels: TList<MediaLabel>

    /** Every sum of money found in the text of the user's documents (`core-chain-aggregates.md` §5.2). */
    val amountMentions: TList<AmountMention>

    /** What each document says about itself — its date (`core-chain-aggregates.md` §4.6). */
    val documentFacts: TList<DocumentFacts>

    /** Which contents' extracted text is published on the content plane (`drive-content-search.md` §24). */
    val extractedTextMarks: TList<ExtractedTextMark>

    companion object {
        const val ID = "tenshu/inference/service"

        val Schema: ServiceSchema = service(
            id = ID,
            // v1 = release baseline (`core-schema-evolution.md` Appendix A).
            // v2 = Pets PT-3b: the four pet operations (`photos-pets.md` §3); empty migration step.
            // v3 = `peopleIndexChanges`, People & pets' revision stream (`photos-pets.md` §10.19); empty step.
            // v4 = `renamePerson`, person-wide rename and merge (`photos-people-and-pets.md` F6c.4); empty step.
            // v5 = content search's `filesContaining` and the scheduled `documentIndexPass`
            //      (`drive-content-search.md` §10.6, §14); empty step.
            // v6 = `startDocumentIndexPass`, *Index now* for documents (`drive-content-search.md` §17); empty step.
            // v7 = `AmountMention` rows and their relation, and `FileTextMatch.contentId`
            //      (`core-chain-aggregates.md` A2); empty step — no stored row reshaped.
            // v8 = `DocumentFacts` rows and their relation, a document's date (§4.6); empty step.
            // v9 = `ExtractedTextMark` rows and their relation, synced text's marks
            //      (`drive-content-search.md` §24); empty step.
            version = 9,
            relations = listOf(
                serviceDataRelation(
                    id = Relations.LABELS,
                    type = TList.typeOf(MediaLabel.Schema),
                    maintained = true,
                ),
                serviceDataRelation(
                    id = Relations.AMOUNT_MENTIONS,
                    type = TList.typeOf(AmountMention.Schema),
                    maintained = true,
                ),
                serviceDataRelation(
                    id = Relations.DOCUMENT_FACTS,
                    type = TList.typeOf(DocumentFacts.Schema),
                    maintained = true,
                ),
                serviceDataRelation(
                    id = Relations.EXTRACTED_TEXT_MARKS,
                    type = TList.typeOf(ExtractedTextMark.Schema),
                    maintained = true,
                ),
            ),
        )
    }

    object Relations {
        const val LABELS = "$ID/labels"
        const val AMOUNT_MENTIONS = "$ID/amountMentions"
        const val DOCUMENT_FACTS = "$ID/documentFacts"
        const val EXTRACTED_TEXT_MARKS = "$ID/extractedTextMarks"
    }
}
