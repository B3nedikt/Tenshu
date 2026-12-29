package app.tenshu.timeline.data.capture

/**
 * **S9 — re-join the runs [ModeSplitter] cut that classification then turned out to agree about**
 * (`timeline-movement-capture.md` §32.2).
 *
 * ### The gap this closes
 *
 * The two halves of the flush disagree about what a "mode" is, and nothing reconciled them:
 *
 * | stage | decides on |
 * |---|---|
 * | [ModeSplitter] | [LegMode] — raw per-leg speed + cadence bands, over the fixes as delivered |
 * | [toCapturedMoveOrNull] → [classifyMode] → `promoteIfUnderground` | the **refined** verdict, after `TransitKinematics` and the §27 underground promotion have had their say |
 *
 * So a boundary is chosen on evidence that a later tier then overrules, and the cut stands anyway.
 * Measured on the reported U5 ride (2026-08-12): two runs, cut apart because their raw leg speeds sat
 * in different bands (2.54 m/s and 0.18 m/s), **both promoted to `TRANSIT` by `UndergroundHop`** — one
 * ride, rendered as `Transit · 1.8 km` immediately followed by `Transit · 1.2 km`. The split bought
 * nothing and cost a row.
 *
 * ⚠⚠ **Read-time cannot rescue this.** `TimelineProjection.collapseTransitStationStops` folds
 * `move → stop → move`, and `isPassThroughStop` returns false for anything that is not a `Visit` — so
 * two *adjacent* movement rows with no stay between them are the one shape it structurally cannot
 * reach. Fixing it there would mean teaching the projector to merge captured legs, which is exactly
 * the "one journey, many rows" problem S2 created; fixing it here means the second row is never
 * written.
 *
 * ### The rule, and why it is safe
 *
 * Adjacent runs join **iff their final classifications agree and the joined path still classifies the
 * same way**. Both conjuncts are load-bearing:
 *
 *  - *agree* — if the refined verdicts differ, S2's cut did real work (train → walk) and must stand.
 *    This is the case S2 was written for and it is untouched.
 *    ⚠ One exception since §40: `drive` beside `cycle` with no sign anyone got out is a car crawling
 *    through town, not a change of vehicle — see [joinVehicleCrawl].
 *  - *and the join still says so* — distance, extent, median speed and confidence are all computed
 *    over the whole path, so a join is a genuinely different measurement, not a relabelling. A pair
 *    whose union classifies as something neither half was is evidence the two really were different
 *    movement, so the split is kept. Fail toward the status quo, the same posture [ModeSplitter]
 *    takes.
 *
 * ⚠ A run that is not recordable on its own ([finalise] returning `null`) **breaks the chain** rather
 * than being skipped over. Joining across a dropped run would silently attribute its distance to a
 * neighbour it was never contiguous with.
 *
 * ⚠ A single run is returned unchanged, so a flush with no mode change is byte-identical to the
 * pre-S9 path — this is additive, never a re-shaping of the simple case.
 */
internal object ModeCoalescer {

    /**
     * Fold [runs] (in time order, sharing boundary fixes as [ModeSplitter.split] emits them) into the
     * moves that should actually be recorded.
     *
     * @param finalise turns a candidate path into the move it would be recorded as — the *whole*
     *   flush-time pipeline (thresholds, classification, underground promotion), not just the mode.
     *   Passed in rather than called directly because the §27 promotion needs the segmenter's
     *   dwell → move → dwell span, which is not derivable from the runs.
     */
    fun coalesce(
        runs: List<List<CapturedFix>>,
        finalise: (List<CapturedFix>) -> CapturedMove?,
    ): List<CapturedMove> {
        val out = ArrayList<CapturedMove>(runs.size)
        var openPath: List<CapturedFix> = emptyList()
        var openMove: CapturedMove? = null

        fun close() {
            openMove?.let { out += it }
            openPath = emptyList()
            openMove = null
        }

        for (run in runs) {
            val move = finalise(run)
            if (move == null) {
                // Unrecordable on its own. ModeSplitter.mergeUnviable normally prevents this; when it
                // does happen the run is dropped exactly as it was before S9 — but it also severs the
                // chain, so nothing joins across the hole it leaves.
                close()
                continue
            }
            val open = openMove
            if (open == null) {
                openPath = run
                openMove = move
                continue
            }
            if (move.classification.mode != open.classification.mode) {
                // §40: the one disagreement that is not a mode change — a car crawling through town.
                val crawlJoin = joinVehicleCrawl(openPath, open, run, move, finalise)
                if (crawlJoin != null) {
                    openPath = crawlJoin.first
                    openMove = crawlJoin.second
                    continue
                }
                close()
                openPath = run
                openMove = move
                continue
            }
            // ⚠ `drop(1)`: runs share their boundary fix, so concatenating raw would repeat it and add
            // a zero-length leg — which drags the median speed down and can flip the joined verdict.
            val joinedPath = openPath + run.drop(1)
            val joined = finalise(joinedPath)
            if (joined != null && joined.classification.mode == move.classification.mode) {
                openPath = joinedPath
                openMove = joined
            } else {
                close()
                openPath = run
                openMove = move
            }
        }
        close()
        return out
    }

    /**
     * **§40 — a `cycle` run beside a `drive` run with no change of vehicle between them is the drive.**
     *
     * ### The shape
     *
     * A drive that reaches town streets — or leaves them — slows to 25–35 km/h on the road, and the
     * straight-line leg speed [LegMode] votes on reads lower still, because a fix taken every 20 s
     * cuts the corners. Under [LegMode.DRIVE_MIN_SPEED_MPS] (29 km/h) with no steps the honest vote
     * is `cycle`, three of them open a boundary, and the rule above then keeps the two runs apart
     * because their verdicts differ. Measured on 17 days of the maintainer's store (2026-12-16): 18 of
     * 99 back-to-back movement pairs were a `Drive` beside a short `Cycle`, e.g. `Drive · 80.4 km
     * 49min` then `Cycle · 2.2 km 4min`.
     *
     * ### ⚠⚠ Why the evidence is the *transfer*, not the speed
     *
     * Speed cannot separate the two: the store's crawl legs averaged 15–45 km/h, which straddles any
     * cycling bar. What a real car → bike change cannot avoid is **getting out** — the car stops and
     * someone walks round it — and that is what is asked for here: [hasTransfer] over the whole slow
     * run plus [TRANSFER_WINDOW_MS] of the drive on the other side of the seam. The whole slow run,
     * because a crawl into the car park and the ride after it both vote `cycle`, so the cut lands
     * where the crawl begins and the stop can sit minutes inside the run.
     *
     * ⚠ Only `drive` + `cycle`. `walk`/`run` beside a drive is a person on foot and is real; a
     * `transit` verdict has had the T0/§27 tiers speak and is not this shape. Widening it needs its
     * own measurement.
     *
     * ⚠ The join must still classify `drive`, the same second conjunct as the agreeing case: a crawl
     * long enough to outvote the drive is not "the end of a drive", and the cut stands.
     *
     * @return the joined path and move, or `null` to keep the cut.
     */
    private fun joinVehicleCrawl(
        openPath: List<CapturedFix>,
        open: CapturedMove,
        run: List<CapturedFix>,
        move: CapturedMove,
        finalise: (List<CapturedFix>) -> CapturedMove?,
    ): Pair<List<CapturedFix>, CapturedMove>? {
        val modes = setOf(open.classification.mode, move.classification.mode)
        if (modes != setOf(MovementMode.DRIVE, MovementMode.CYCLE)) return null
        val seamMs = run.first().timestampMs
        val evidence = if (open.classification.mode == MovementMode.CYCLE) {
            openPath + run.drop(1).takeWhile { it.timestampMs - seamMs <= TRANSFER_WINDOW_MS }
        } else {
            openPath.dropWhile { seamMs - it.timestampMs > TRANSFER_WINDOW_MS } + run.drop(1)
        }
        if (hasTransfer(evidence)) return null
        val joinedPath = openPath + run.drop(1)
        val joined = finalise(joinedPath) ?: return null
        if (joined.classification.mode != MovementMode.DRIVE) return null
        return joinedPath to joined
    }

    /**
     * Could someone have **got out** anywhere in [fixes]? Any one of these says yes:
     *
     *  - **A leg at walking cadence** ([LegMode.PEDESTRIAN_MIN_SPM]), at any speed — a short walk
     *    [ModeSplitter.mergeUnviable] folded into a neighbour still carries its steps.
     *  - ⚠⚠ **Walking pace held for [ON_FOOT_HOLD_MS] with no pedometer.** Without a step count a
     *    walk to the bike that never stops would leave no evidence at all, and iOS captures carry no
     *    step count. A car creeping that slowly that long keeps its cut: the status quo.
     *  - **A standstill whose steps were not a hard zero.** ⚠⚠ `null` counts as a transfer: no
     *    pedometer means the stop is the only evidence there is, and a stop long enough to unload a
     *    bike must keep the cut. A hard zero across a stop is a red light — the same "nobody walked"
     *    claim `ModeSplitter.isAbsorbable` rests on — ⚠ but only up to [MAX_RED_LIGHT_MS]: a phone
     *    left in the cradle or a bag while the bike comes off the rack also reads zero.
     *  - **A silent gap** of [MAX_SILENT_GAP_MS] — a transfer could have happened in it, unseen —
     *    or a shorter one ([STEPS_GAP_MS]) across which more than [STEPS_ACROSS_GAP] steps were
     *    counted: spread over the gap they read as a cadence below walking.
     *
     * Every branch fails toward the status quo — a kept cut is the row the user saw before §40.
     */
    private fun hasTransfer(fixes: List<CapturedFix>): Boolean {
        val legs = LegMode.legsOf(fixes)
        if (legs.any { (it.cadenceSpm ?: 0.0) >= LegMode.PEDESTRIAN_MIN_SPM }) return true
        var onFootMs = 0L
        for (leg in legs) {
            val walking = leg.cadenceSpm == null &&
                leg.speedMps >= LegMode.INDETERMINATE_SPEED_MPS && leg.speedMps < LegMode.RUN_MIN_SPEED_MPS
            onFootMs = if (walking) onFootMs + leg.durationMs else 0L
            if (onFootMs >= ON_FOOT_HOLD_MS) return true
        }
        for (i in 1 until fixes.size) {
            val gapMs = fixes[i].timestampMs - fixes[i - 1].timestampMs
            if (gapMs >= MAX_SILENT_GAP_MS) return true
            if (gapMs >= STEPS_GAP_MS && (fixes[i].stepsSinceLastFix ?: 0) > STEPS_ACROSS_GAP) return true
        }
        for (from in fixes.indices) {
            for (to in from + 1 until fixes.size) {
                val ms = fixes[to].timestampMs - fixes[from].timestampMs
                if (ms < ModeSplitter.MIN_STANDSTILL_MS) continue
                if (capturedDistanceMeters(fixes[from], fixes[to]) > STOP_SPEED_MPS * (ms / 1000.0)) continue
                val steps = (from + 1..to).map { fixes[it].stepsSinceLastFix }
                if (ms > MAX_RED_LIGHT_MS || steps.any { it == null || it > 0 }) return true
            }
        }
        return false
    }

    /**
     * How far into the drive side of the seam [hasTransfer] looks, in millis.
     *
     * ⚠ Three minutes: a walk too short to be its own row is folded into the run before it by
     * [ModeSplitter.mergeUnviable], so it sits at the drive's end, next to the seam — and the drive's
     * own earlier red lights are no evidence about this seam.
     */
    private const val TRANSFER_WINDOW_MS = 3 * 60 * 1000L

    /**
     * A gap between fixes this long hides whatever happened in it, in millis. ⚠ Above the 1 fix/min
     * a Doze-batched drive still delivers, so an ordinary drive never trips it.
     */
    private const val MAX_SILENT_GAP_MS = 2 * 60 * 1000L

    /** No pedometer, walking pace this long in a row: someone on foot, in millis. */
    private const val ON_FOOT_HOLD_MS = 30_000L

    /**
     * The longest standstill a hard zero still explains as a red light, in millis. ⚠ Under
     * `ModeSplitter.MAX_BRAKING_MS`, the cap the same "nobody walked" claim carries there.
     */
    private const val MAX_RED_LIGHT_MS = 150_000L

    /** A gap this long can hide a short walk whose steps then arrive in one count, in millis. */
    private const val STEPS_GAP_MS = 45_000L

    /** Steps across a [STEPS_GAP_MS] gap that are someone walking, not phone jostle. */
    private const val STEPS_ACROSS_GAP = 15
}
