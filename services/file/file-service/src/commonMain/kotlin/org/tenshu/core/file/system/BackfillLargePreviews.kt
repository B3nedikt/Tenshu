package org.tenshu.core.file.system

import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.operation
import org.tenshu.core.trait.HeadlessSafe
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/**
 * The **preview backfill** on the receiving device (`suite-sync-status.md` §14.2, SS-4b): a
 * param-less, self-driving background op that walks the library's photos and videos and fetches each
 * one's `LARGE` (256 px) rung that is not on this device yet, through the same on-demand pull a tile
 * triggers — so a joiner's grid is recognisable offline instead of grey.
 *
 * ⚠⚠ **Done means `LARGE` present, never `XLARGE`** (§14.2): the cache keeper evicts every rung
 * above `LARGE`, so a count that accepted one would go backwards.
 *
 * ⚠⚠ **Never correctness-bearing** (§15.3's rule, restated at §14.2): a device that never runs it
 * has today's on-demand grid.
 *
 * `HeadlessSafe` like [BackfillThumbnailClasses]: only the scheduler dispatches it, behind an
 * **unmetered** `ScheduleItem` (SS-D9) — and the op refuses a metered network itself, because
 * desktop's in-process drain loop does not enforce constraints. Never called from a client.
 */
object BackfillLargePreviews {

    const val ID = "tenshu/file/system/backfillLargePreviews"

    val Schema: OperationSchema = operation(
        id = ID,
        traits = listOf(
            IoOperation.Schema,
            TerminalOperation.Schema,
            HeadlessSafe.Schema,
        ),
    )
}
