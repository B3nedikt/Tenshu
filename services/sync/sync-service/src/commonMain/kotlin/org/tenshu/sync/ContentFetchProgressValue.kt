package org.tenshu.sync

import org.tenshu.core.Composite
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.number.TInteger
import org.tenshu.core.number.toTInteger
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.int

/**
 * One tick of [ContentFetchProgress]: [writtenBytes] of a file's [totalBytes] fetched so far
 * (`drive-content-preview.md` §2.2). Device-local, never synced.
 *
 * [totalBytes] is [UNKNOWN_TOTAL] until the file's manifest names its size; from then on it is the manifest's exact
 * plaintext size, so `writtenBytes / totalBytes` is an honest fraction.
 */
interface ContentFetchProgressValue : Composite {

    override val schema: CompositeSchema
        get() = Schema

    val writtenBytes: TInteger
        get() = getField(Fields.WRITTEN_BYTES)

    val totalBytes: TInteger
        get() = getField(Fields.TOTAL_BYTES)

    companion object {
        const val ID = "tenshu/sync/contentFetchProgressValue"

        /** [totalBytes] before the manifest names the size. */
        const val UNKNOWN_TOTAL = -1L

        val Schema: CompositeSchema = composite(
            id = ID,
            fields = {
                int(Fields.WRITTEN_BYTES)
                int(Fields.TOTAL_BYTES)
            }
        )

        fun create(
            context: TContext,
            writtenBytes: Long,
            totalBytes: Long,
        ): ContentFetchProgressValue = context.create(
            type = ID,
            fields = listOf(
                writtenBytes.toTInteger(context),
                totalBytes.toTInteger(context),
            )
        )
    }

    object Fields {
        const val WRITTEN_BYTES = "$ID/writtenBytes"
        const val TOTAL_BYTES = "$ID/totalBytes"
    }
}
