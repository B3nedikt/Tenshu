package org.tenshu.photo

/**
 * A [PreviewBackfillStatus] row as plain values — what the pass publishes and what Photos' settings
 * read (`suite-sync-status.md` §14.2, SS-4c). Kept free of the schema so both ends, and their
 * tests, can build one without a registry.
 *
 * @property state one of `PreviewBackfillStatus.STATE_*`, or a newer writer's value this build
 *   does not know — which a reader must treat as "no reason to give", never as an error.
 */
data class PreviewBackfillFigures(
    val state: String,
    val total: Long,
    val present: Long,
    val unavailable: Long,
    val updatedAtMillis: Long = 0L,
) {
    /** Stills accounted for: their `LARGE` is here, or the relay has none to give. */
    val done: Long get() = present + unavailable

    companion object {
        /**
         * The row a reader shows when several writers left one: the **newest**.
         *
         * ⚠ Not "this runtime's own row" as `SyncService.catchUp` reads: on Android and desktop the
         * reader is Photos and the writer is Control, so there is no own row to read. A stale row
         * from a killed writer is harmless here in a way a stale `catchingUp = true` is not — the
         * figures describe rungs on disk, which do not go away when the writer does.
         */
        fun newest(rows: List<PreviewBackfillFigures>): PreviewBackfillFigures? =
            rows.maxByOrNull { it.updatedAtMillis }
    }
}

/** This row's values. */
fun PreviewBackfillStatus.toFigures(): PreviewBackfillFigures = PreviewBackfillFigures(
    state = state.get(),
    total = total.get(),
    present = present.get(),
    unavailable = unavailable.get(),
    updatedAtMillis = updatedAtMillis.get(),
)
