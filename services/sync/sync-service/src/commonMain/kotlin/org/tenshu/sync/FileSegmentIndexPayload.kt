package org.tenshu.sync

import org.tenshu.core.Composite
import org.tenshu.core.TString
import org.tenshu.core.collection.list.SimpleTList
import org.tenshu.core.collection.list.TList
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.number.TInteger
import org.tenshu.core.number.toTInteger
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.int
import org.tenshu.core.schema.list
import org.tenshu.core.schema.string
import org.tenshu.core.toTString

/**
 * One segment as its index states it: how long it is and what its own bytes hash to (the chain
 * over the segment's chunks, from zero, which is its manifest's `wholeFileHash`).
 */
interface FileSegmentRef : Composite {

    override val schema: CompositeSchema
        get() = Schema

    val size: TInteger
        get() = getField(Fields.SIZE)

    val hash: TString
        get() = getField(Fields.HASH)

    companion object {
        const val ID = "tenshu/sync/fileSegmentRef"

        val Schema: CompositeSchema = composite(
            id = ID,
            fields = {
                int(Fields.SIZE)
                string(Fields.HASH)
            }
        )

        fun create(context: TContext, size: Long, hash: String): FileSegmentRef = context.create(
            type = ID,
            fields = listOf(size.toTInteger(context), hash.toTString(context))
        )
    }

    object Fields {
        const val SIZE = "$ID/size"
        const val HASH = "$ID/hash"
    }
}

/**
 * What sits at a content id whose content is stored as **segments**
 * (`file-large-file-segments.md` §3.2), where smaller content has its
 * [FileContentManifestPayload]. It names no chunk: each segment is a content object of its own,
 * with its own manifest at an id derived from [fileId] and the segment's number.
 *
 * ⚠⚠ The index is what makes the segments one file. A relay chooses which blobs it serves, and
 * each segment verifies by itself, so only this says how many there are, how long each is and what
 * each must hash to. A reader takes a segment's manifest only if it agrees with its entry here.
 *
 * ⚠ Written after every segment, and read first: a reader that finds no index has found content
 * still being uploaded, or none.
 */
interface FileSegmentIndexPayload : Composite {

    override val schema: CompositeSchema
        get() = Schema

    /** The content id. As on a manifest, it ties the answer to the question a reader asked. */
    val fileId: TString
        get() = getField(Fields.FILE_ID)

    val propertyId: TString
        get() = getField(Fields.PROPERTY_ID)

    /** Plaintext length of the whole content. */
    val totalSize: TInteger
        get() = getField(Fields.TOTAL_SIZE)

    /** The chain over every chunk of the whole content, in order: the row's content hash. */
    val wholeFileHash: TString
        get() = getField(Fields.WHOLE_FILE_HASH)

    /** In order; segment `k` is entry `k`. */
    val segments: TList<FileSegmentRef>
        get() = getField(Fields.SEGMENTS)

    companion object {
        const val ID = "tenshu/sync/fileSegmentIndexPayload"

        val Schema: CompositeSchema = composite(
            id = ID,
            fields = {
                string(Fields.FILE_ID)
                string(Fields.PROPERTY_ID)
                int(Fields.TOTAL_SIZE)
                string(Fields.WHOLE_FILE_HASH)
                list(Fields.SEGMENTS, of = FileSegmentRef.Schema)
            }
        )

        fun create(
            context: TContext,
            fileId: String,
            propertyId: String,
            totalSize: Long,
            wholeFileHash: String,
            segments: List<FileSegmentRef>,
        ): FileSegmentIndexPayload = context.create(
            type = ID,
            fields = listOf(
                fileId.toTString(context),
                propertyId.toTString(context),
                totalSize.toTInteger(context),
                wholeFileHash.toTString(context),
                SimpleTList(segments),
            )
        )
    }

    object Fields {
        const val FILE_ID = "$ID/fileId"
        const val PROPERTY_ID = "$ID/propertyId"
        const val TOTAL_SIZE = "$ID/totalSize"
        const val WHOLE_FILE_HASH = "$ID/wholeFileHash"
        const val SEGMENTS = "$ID/segments"
    }
}
