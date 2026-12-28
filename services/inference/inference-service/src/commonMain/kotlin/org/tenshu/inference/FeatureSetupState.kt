package org.tenshu.inference

import org.tenshu.core.Composite
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.number.TInteger
import org.tenshu.core.number.toTInteger
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.int
import org.tenshu.core.schema.string
import org.tenshu.core.toTString

/**
 * Where one feature's setup stands on this device (`photos-feature-onboarding.md` §5, OB-2): one row
 * of [SetUpFeatures]' answer and of [FeatureSetups].
 *
 * ⚠⚠ [phase] is a string from [Phases], never an enum: a phase a client has never heard of must
 * not make the whole list unreadable. A client reads an unknown phase as *still under way*.
 * ⚠ [reason] says why a [Phases.FAILED] or [Phases.REFUSED] row stopped, in [ModelUnavailable.Reasons]'
 * or [Reasons]' words; empty otherwise.
 * ⚠ The byte figures are for the models this feature still fetches; the index figures are the pass
 * this setup started, `0` / `0` before it starts.
 */
interface FeatureSetupState : Composite {

    override val schema: CompositeSchema get() = Schema

    val capabilityId: TString get() = getField(Fields.CAPABILITY_ID)
    val phase: TString get() = getField(Fields.PHASE)
    val reason: TString get() = getField(Fields.REASON)
    val downloadedBytes: TInteger get() = getField(Fields.DOWNLOADED_BYTES)
    val totalBytes: TInteger get() = getField(Fields.TOTAL_BYTES)
    val indexedFiles: TInteger get() = getField(Fields.INDEXED_FILES)
    val totalFiles: TInteger get() = getField(Fields.TOTAL_FILES)

    /** The phases a setup passes through, in order; [FAILED] and [REFUSED] end it early. */
    object Phases {
        /** Consented; its models are asked for and none has started arriving. */
        const val QUEUED = "queued"
        const val DOWNLOADING = "downloading"
        /** Its first pass runs (or waits for the device to allow it). */
        const val INDEXING = "indexing"
        /** Indexing is paused on this device (IN-D6): the user's own *not now*. */
        const val PAUSED = "paused"
        const val DONE = "done"
        const val FAILED = "failed"
        /** Not set up at all: nothing was written for it. */
        const val REFUSED = "refused"
    }

    /** Why a feature was [Phases.REFUSED]. */
    object Reasons {
        /** Not offered at first run ([InferenceCapability.offerableInOnboarding]), or unknown here. */
        const val NOT_OFFERABLE = "notOfferable"
        /** No model in this platform's catalog serves it, so there is nothing to set up. */
        const val NOTHING_HERE = "nothingHere"
        /** Its consent could not be written; nothing else was done for it. */
        const val CONSENT_NOT_SAVED = "consentNotSaved"
        /** The caller is not an app this device can name. */
        const val UNKNOWN_CALLER = "unknownCaller"
        /** The platform can tell which app is in front, and it is not the caller (OB-D6). */
        const val NOT_IN_FRONT = "notInFront"
    }

    companion object {
        const val ID = "tenshu/inference/featureSetupState"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            fields = {
                string(Fields.CAPABILITY_ID)
                string(Fields.PHASE)
                string(Fields.REASON)
                int(Fields.DOWNLOADED_BYTES)
                int(Fields.TOTAL_BYTES)
                int(Fields.INDEXED_FILES)
                int(Fields.TOTAL_FILES)
            },
        )

        fun create(
            context: TContext,
            capabilityId: String,
            phase: String,
            reason: String = "",
            downloadedBytes: Long = 0L,
            totalBytes: Long = 0L,
            indexedFiles: Long = 0L,
            totalFiles: Long = 0L,
        ): FeatureSetupState = context.create(
            type = ID,
            fields = listOf(
                capabilityId.toTString(context),
                phase.toTString(context),
                reason.toTString(context),
                downloadedBytes.toTInteger(context),
                totalBytes.toTInteger(context),
                indexedFiles.toTInteger(context),
                totalFiles.toTInteger(context),
            ),
        )
    }

    object Fields {
        const val CAPABILITY_ID = "$ID/capabilityId"
        const val PHASE = "$ID/phase"
        const val REASON = "$ID/reason"
        const val DOWNLOADED_BYTES = "$ID/downloadedBytes"
        const val TOTAL_BYTES = "$ID/totalBytes"
        const val INDEXED_FILES = "$ID/indexedFiles"
        const val TOTAL_FILES = "$ID/totalFiles"
    }
}
