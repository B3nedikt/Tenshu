package app.tenshu.timeline.data.capture

/**
 * Where the rail sweep's last pass left off: device-local, never synced
 * (`timeline-home-load-performance.md` §8.3).
 *
 * The sweep's candidate test needs each trace's fixes, and a trace that fails it (most walks) is
 * never stamped, so without this every pass re-read every unrefined trace's polyline. The mark lets
 * a pass read only the traces that ended since the last one.
 *
 * ⚠ An optimisation, never a source of truth: losing it costs one full pass, nothing more.
 * [RailRefinementSweep] reads from [Mark.fromEndMs] **minus a margin** (traces arriving late by
 * sync) and still runs a full pass whenever [Mark.generation] is not the code's or the last full
 * pass is old.
 */
interface RailSweepMark {
    fun read(): Mark?
    fun write(mark: Mark)

    data class Mark(
        /** `RailRefinementSweep.CANDIDACY_GENERATION` when this mark was written. */
        val generation: Int,
        /** The next pass reads traces that ended at or after this, less the late-arrival margin. */
        val fromEndMs: Long,
        /** When the sweep last read every unrefined trace. */
        val lastFullPassMs: Long,
    )

    /** No mark kept: every pass is a full pass, as before the mark existed. */
    object None : RailSweepMark {
        override fun read(): Mark? = null
        override fun write(mark: Mark) = Unit
    }
}
