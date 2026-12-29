package org.tenshu.photo

import org.tenshu.core.Composite
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.entity.CompositeDataIdProvider
import org.tenshu.core.entity.Entity
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId
import org.tenshu.core.schema.timestamp
import org.tenshu.core.time.UnixInstant
import org.tenshu.core.trait.SyncStrategy
import org.tenshu.core.trait.Syncable

/**
 * The caption the user wrote for one photo (`photos-viewer-about-screen.md` D6, PH-16;
 * `photos-embedded-captions.md` CAP-5). One row per captioned photo: no row is no caption.
 *
 * ⚠ Keyed on the photo's `File.ContentId`, for [PhotoFlags]' reason: a move or rename never loses it.
 * ⚠⚠ **Never written into the file** (CAP-D1). It sits beside what the file says, and neither
 * overwrites the other: where both exist the user's is the caption and the file's is shown under it
 * (CAP-D6).
 */
interface PhotoCaption : Composite {

    override val schema: CompositeSchema get() = Schema

    /** The photo's `File.ContentId` — the row key. */
    val contentId: TString get() = getField(Field.CONTENT_ID)

    /** What the user wrote, trimmed and never blank: clearing it deletes the row ([ClearPhotoCaption]). */
    val text: TString get() = getField(Field.TEXT)

    val writtenAt: UnixInstant get() = getField(Field.WRITTEN_AT)

    companion object {
        const val ID = "tenshu/photo/caption"

        /** The longest caption a row keeps. ⚠ Long enough for a paragraph, short enough for a row. */
        const val MAX_CHARS = 2_000

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            traits = listOf(PhotoCaptionDataIdProvider.Schema, Syncable(SyncStrategy.Eager)),
            fields = {
                string(Field.CONTENT_ID)
                string(Field.TEXT)
                timestamp(Field.WRITTEN_AT)
            }
        )

        fun create(
            context: TContext,
            contentId: String,
            text: String,
            writtenAtMs: Long,
        ): PhotoCaption = context.create(
            type = ID,
            fields = listOf(contentId, text, writtenAtMs),
        )
    }

    object Field {
        const val CONTENT_ID = "$ID/contentId"
        const val TEXT = "$ID/text"
        const val WRITTEN_AT = "$ID/writtenAt"
    }
}

val Entity<out PhotoCaption>.contentId: TString get() = getFieldValue(PhotoCaption.Field.CONTENT_ID)
val Entity<out PhotoCaption>.text: TString get() = getFieldValue(PhotoCaption.Field.TEXT)

interface PhotoCaptionDataIdProvider : CompositeDataIdProvider<PhotoCaption> {

    override val schema: StringDataIdProviderSchema get() = Schema

    companion object {
        const val ID = "tenshu/photo/caption/dataIdProvider"

        val Schema: StringDataIdProviderSchema = stringDataId(
            id = ID,
            fieldRef = PhotoCaption.Field.CONTENT_ID,
        )
    }
}
