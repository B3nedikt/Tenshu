package org.tenshu.inference

import org.tenshu.core.Composite
import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.number.TInteger
import org.tenshu.core.number.toTInteger
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.boolean
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.int
import org.tenshu.core.schema.string
import org.tenshu.core.toTBoolean
import org.tenshu.core.toTString

/**
 * One row of [ModelDownloads]: a download this device has under way (`photos-feature-onboarding.md`
 * OB-1).
 *
 * ⚠⚠ [allowsCellular] is the download's own choice, as the journal holds it: a caller that joins it
 * must ask with the same one, or it is refused as a download under the other choice.
 * ⚠ [downloadedBytes] is what this process saw arrive; `0` is not *nothing held*.
 */
interface ModelDownloadUnderWay : Composite {

    override val schema: CompositeSchema get() = Schema

    val modelId: TString
        get() = getField(Fields.MODEL_ID)

    val allowsCellular: TBoolean
        get() = getField(Fields.ALLOWS_CELLULAR)

    val downloadedBytes: TInteger
        get() = getField(Fields.DOWNLOADED_BYTES)

    /** The signed catalog's figure for the whole checkpoint. */
    val totalBytes: TInteger
        get() = getField(Fields.TOTAL_BYTES)

    companion object {
        const val ID = "tenshu/inference/modelDownloadUnderWay"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            fields = {
                string(Fields.MODEL_ID)
                boolean(Fields.ALLOWS_CELLULAR)
                int(Fields.DOWNLOADED_BYTES)
                int(Fields.TOTAL_BYTES)
            },
        )

        fun create(
            context: TContext,
            modelId: String,
            allowsCellular: Boolean,
            downloadedBytes: Long,
            totalBytes: Long,
        ): ModelDownloadUnderWay = context.create(
            type = ID,
            fields = listOf(
                modelId.toTString(context),
                allowsCellular.toTBoolean(context),
                downloadedBytes.toTInteger(context),
                totalBytes.toTInteger(context),
            ),
        )
    }

    object Fields {
        const val MODEL_ID = "$ID/modelId"
        const val ALLOWS_CELLULAR = "$ID/allowsCellular"
        const val DOWNLOADED_BYTES = "$ID/downloadedBytes"
        const val TOTAL_BYTES = "$ID/totalBytes"
    }
}
