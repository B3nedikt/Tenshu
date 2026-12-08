package org.tenshu.inference

import org.tenshu.core.Composite
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.entity.CompositeDataIdProvider
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId
import org.tenshu.core.trait.ConflictStrategy
import org.tenshu.core.trait.SyncStrategy
import org.tenshu.core.trait.Syncable

/**
 * That a content's extracted text of one [kind] is published on the content plane
 * (`drive-content-search.md` §24, CS3-D3): what tells a device without the bytes which documents it
 * can index from synced text, so it never probes the relay for every file.
 *
 * ⚠⚠ **A row of its own, never a value on `File`.** `File` syncs under whole-row last-writer-wins,
 * so a marker written there by a device that did not upload the file would race every overwrite of
 * it. One row per content and kind, keyed by [key], so two devices publishing different kinds never
 * write the same row.
 *
 * ⚠ Keyed by content, never a path: an overwrite is new content with no mark, a copy shares its
 * content's mark, a rename touches nothing. Forgotten only by a device whose own index linked the
 * content and then dropped it (CS3-D3), never because no file is seen yet: a mark can arrive before
 * its file.
 */
interface ExtractedTextMark : Composite {

    override val schema: CompositeSchema get() = Schema

    /** `"$contentId/$kind"`, the row's identity. */
    val key: TString
        get() = getField(Fields.KEY)

    val contentId: TString
        get() = getField(Fields.CONTENT_ID)

    /** The text slot's kind: `GetStoredText.KIND_LAYER` or `GetStoredText.KIND_OCR`. */
    val kind: TString
        get() = getField(Fields.KIND)

    companion object {
        const val ID = "tenshu/inference/extractedTextMark"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            traits = listOf(
                ExtractedTextMarkDataIdProvider.Schema,
                Syncable(SyncStrategy.Eager, ConflictStrategy.LastWriterWins),
            ),
            fields = {
                string(Fields.KEY)
                string(Fields.CONTENT_ID)
                string(Fields.KIND)
            },
        )

        fun keyOf(contentId: String, kind: String): String = "$contentId/$kind"

        fun create(context: TContext, contentId: String, kind: String): ExtractedTextMark = context.create(
            type = ID,
            fields = listOf(keyOf(contentId, kind), contentId, kind),
        )
    }

    object Fields {
        const val KEY = "$ID/key"
        const val CONTENT_ID = "$ID/contentId"
        const val KIND = "$ID/kind"
    }
}

interface ExtractedTextMarkDataIdProvider : CompositeDataIdProvider<ExtractedTextMark> {

    override val schema: StringDataIdProviderSchema get() = Schema

    companion object {
        const val ID = "tenshu/inference/extractedTextMark/dataIdProvider"

        val Schema: StringDataIdProviderSchema = stringDataId(
            id = ID,
            fieldRef = ExtractedTextMark.Fields.KEY,
        )
    }
}
