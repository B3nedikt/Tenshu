package org.tenshu.photo

import org.tenshu.core.Composite
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.entity.CompositeDataIdProvider
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.number.TInteger
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.int
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId

/**
 * How far the preview backfill has got **on this device** — the figures behind the status line in
 * Photos' settings (`suite-sync-status.md` §14.2, SS-4c): *"Previews on this device — 1,240 of
 * 5,000 · Waiting for Wi-Fi"*.
 *
 * ## One row per writer
 *
 * The key is the app id of the runtime that ran the pass — Control on Android and desktop, Photos
 * itself on iOS (route 1). ⚠⚠ Never one shared row (§13's lesson): several route-1 processes open
 * one replica, and a singleton would let one writer's figures overwrite another's. A reader takes
 * the row with the newest [updatedAtMillis] (`PhotoService.previewBackfill()`, `:photo-service-client`), which
 * on every platform today is the only writer's.
 *
 * ## Locally derived, NOT `Syncable`
 *
 * Every figure is a local fact — a directory of rungs and a row count on the device that ran the
 * pass — never a relay question (SS-D6, HR #1). Derived by this device's proxy, never in a block,
 * never on the relay. ⚠ It still rode a `PhotoService` bump to v3 with an empty step, as §14.2
 * asks and as v2 did for `PhotoEdit`: the relation is a new persisted shape on this service, and
 * the empty step is what keeps a v2 store migrating instead of wiping. (`SyncService` takes the
 * other view for its local rows; §15 of the doc records why this one did not.)
 *
 * ⚠ [state] is a string, not a constant family: a newer writer's state an older reader does not
 * know is read as "no reason to give" (SS-D5's rule), never as a parse failure.
 */
interface PreviewBackfillStatus : Composite {

    override val schema: CompositeSchema get() = Schema

    /** The writer: the host app id of the runtime whose pass this describes. */
    val key: TString
        get() = getField(Field.KEY)

    /** One of the `STATE_*` values, or a value from a newer writer (read as "no reason"). */
    val state: TString
        get() = getField(Field.STATE)

    /**
     * Still photos and videos this device had rows for when the run started — the fixed
     * denominator. ⚠ Fixed for a run, not for ever: a library that grows between runs grows here.
     */
    val total: TInteger
        get() = getField(Field.TOTAL)

    /** Of [total], how many have their `LARGE` rung on this device. */
    val present: TInteger
        get() = getField(Field.PRESENT)

    /** Of [total], how many the relay has no `LARGE` for ("· 12 have no preview"). */
    val unavailable: TInteger
        get() = getField(Field.UNAVAILABLE)

    /** Wall-clock time of the write, which a reader uses to pick the newest writer. */
    val updatedAtMillis: TInteger
        get() = getField(Field.UPDATED_AT_MILLIS)

    companion object {
        const val ID = "tenshu/photo/previewBackfillStatus"

        /** The pass is fetching, or has work left and nothing in its way. */
        const val STATE_DOWNLOADING = "downloading"

        /** The device is on a metered network; the pass runs on unmetered networks only (SS-D9). */
        const val STATE_WAITING_WIFI = "waiting_wifi"

        /** A catch-up is bringing rows in; the pass waits so it does not count a moving total. */
        const val STATE_WAITING_CATCH_UP = "waiting_catch_up"

        /** The device is below its free-disk floor; the pass resumes when there is room. */
        const val STATE_LOW_SPACE = "low_space"

        /** The relay could not be reached on the last run; the pass resumes on a later one. */
        const val STATE_WAITING_CONNECTION = "waiting_connection"

        /** Every counted still has its `LARGE` here or is recorded as unavailable. */
        const val STATE_DONE = "done"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            traits = listOf(
                PreviewBackfillStatusDataIdProvider.Schema,
            ),
            fields = {
                string(Field.KEY)
                string(Field.STATE)
                int(Field.TOTAL)
                int(Field.PRESENT)
                int(Field.UNAVAILABLE)
                int(Field.UPDATED_AT_MILLIS)
            },
        )

        fun create(
            context: TContext,
            writerId: String,
            state: String,
            total: Long,
            present: Long,
            unavailable: Long,
            updatedAtMillis: Long,
        ): PreviewBackfillStatus = context.create(
            type = ID,
            fields = listOf(
                writerId,
                state,
                total,
                present,
                unavailable,
                updatedAtMillis,
            ),
        )
    }

    object Field {
        const val KEY = "$ID/key"
        const val STATE = "$ID/state"
        const val TOTAL = "$ID/total"
        const val PRESENT = "$ID/present"
        const val UNAVAILABLE = "$ID/unavailable"
        const val UPDATED_AT_MILLIS = "$ID/updatedAtMillis"
    }
}

/** Stable identity for a [PreviewBackfillStatus] row — keyed on its writer. */
interface PreviewBackfillStatusDataIdProvider : CompositeDataIdProvider<PreviewBackfillStatus> {

    override val schema: StringDataIdProviderSchema
        get() = Schema

    companion object {
        const val ID = "tenshu/photo/previewBackfillStatus/dataIdProvider"

        val Schema: StringDataIdProviderSchema = stringDataId(
            id = ID,
            fieldRef = PreviewBackfillStatus.Field.KEY,
        )
    }
}
