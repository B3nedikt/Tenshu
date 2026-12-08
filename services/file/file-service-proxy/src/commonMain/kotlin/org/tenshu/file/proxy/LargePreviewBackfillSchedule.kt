package org.tenshu.file.proxy

import kotlinx.coroutines.CancellationException
import org.tenshu.core.Data
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.file.system.BackfillLargePreviews
import org.tenshu.core.toTString
import org.tenshu.sync.ConstraintSpec
import org.tenshu.sync.RetryPolicy
import org.tenshu.sync.Schedule
import org.tenshu.sync.ScheduleSpec

/** Stable schedule id for the preview backfill; coalesces re-registration on each startup. */
const val LARGE_PREVIEW_BACKFILL_DEDUP_KEY = "tenshu/file/largePreviewBackfill"

/**
 * How often the pass runs. ⚠⚠ **PROVISIONAL — §14's estimate, not a measurement** (SS-4a owes the
 * fetch time per blob and the relay's egress). Half an hour, so a 5,000-still library at
 * [LargePreviewBackfill.DEFAULT_MAX_FILES_PER_RUN] a run drains in an evening on Wi-Fi — "minutes,
 * not the index's hours" for the first screenfuls (SS-D12). ⚠ Android's floor for a periodic
 * `WorkManager` job is 15 minutes; below it this is silently raised.
 */
const val LARGE_PREVIEW_BACKFILL_PERIOD_MS = 30L * 60 * 1000

/**
 * ⚠ PROVISIONAL, as above. Short, unlike its neighbours' 15–20 minutes: the pass does nothing while
 * a catch-up is running (it says so and returns), so it needs no head start to stay out of the
 * first sync's way — and a joiner's grey grid is the case it exists for.
 */
const val LARGE_PREVIEW_BACKFILL_INITIAL_DELAY_MS = 2L * 60 * 1000

/**
 * Register [BackfillLargePreviews] as a periodic **unmetered** `HeadlessSafe` `ScheduleItem`
 * (`suite-sync-status.md` §14.2, SS-4b), beside the thumbnail backfill's.
 *
 * ⚠⚠ **Unmetered only** (SS-D9): it downloads ~15 KB a still. Not charging- or idle-gated: it is
 * cheap next to the T-3 mint, and a recognisable grid is wanted the evening the phone was paired,
 * not after a night on the charger. Battery-not-low, because it is still work nobody tapped for.
 *
 * ⚠ `ScheduleDrainLoop` does not enforce `ConstraintSpec` (desktop), so the op asks the metered
 * signal itself, before the walk and before every fetch.
 */
suspend fun SessionContext.registerLargePreviewBackfillSchedule(
    periodMs: Long = LARGE_PREVIEW_BACKFILL_PERIOD_MS,
    initialDelayMs: Long = LARGE_PREVIEW_BACKFILL_INITIAL_DELAY_MS,
) {
    try {
        executeAsync<Data>(
            operationId = Schedule.ID,
            caller = null,
            params = mapOf(
                Schedule.Params.OP_ID to BackfillLargePreviews.ID.toTString(context),
                Schedule.Params.SCHEDULE_SPEC to ScheduleSpec.create(
                    context = context,
                    kind = ScheduleSpec.KIND_PERIODIC,
                    minPeriodMs = periodMs,
                    initialDelayMs = initialDelayMs,
                ),
                Schedule.Params.CONSTRAINT_SPEC to ConstraintSpec.create(
                    context = context,
                    network = ConstraintSpec.NETWORK_UNMETERED,
                    battery = ConstraintSpec.BATTERY_NOT_LOW,
                ),
                Schedule.Params.RETRY_POLICY to RetryPolicy.create(context),
                Schedule.Params.DEDUP_KEY to LARGE_PREVIEW_BACKFILL_DEDUP_KEY.toTString(context),
            ),
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        // ⚠⚠ Best-effort BY DECISION, for `registerThumbnailBackfillSchedule`'s reason: the call site
        // is a bare `sessionScope.launch { … }` at proxy init, and a throw there kills Control on
        // Android. Named, so a grid that never fills ahead of the scroll has a line to point at.
        println("LargePreviewBackfill -> schedule registration failed, the backfill will not run: $e")
    }
}
