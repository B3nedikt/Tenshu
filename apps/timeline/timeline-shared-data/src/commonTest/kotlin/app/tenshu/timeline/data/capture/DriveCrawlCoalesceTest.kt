package app.tenshu.timeline.data.capture

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * §40 — **a car crawling through town at either end of a drive is still the drive, not a `Cycle` leg.**
 *
 * Measured on Control's store, 2026-12-16 (393 moments, 17 days): 18 of the 99 back-to-back movement
 * pairs were a `Drive` beside a short `Cycle` — `Drive · 80.4 km 49min` then `Cycle · 2.2 km 4min`,
 * `Cycle · 1.9 km 5min` then `Drive · 65.1 km 47min`, and so on. Nobody got out of the car: the drive
 * reached town streets, the straight-line leg speeds dropped under [LegMode.DRIVE_MIN_SPEED_MPS]
 * (29 km/h), three `cycle` votes opened a boundary, and [ModeCoalescer] then — correctly by its own
 * rule — refused to re-join two runs whose verdicts differ.
 *
 * ⚠⚠ Every join case is twinned with a real `Drive → Cycle` trip that must stay two rows. A rule that
 * passed only the join cases could be one that welds every bike ride onto the car that came before it.
 */
class DriveCrawlCoalesceTest {

    private val t0 = 1_900_000_000_000L
    private val originLat = 481_400_000L
    private val originLng = 115_800_000L

    private fun latE7(m: Double): Long = (m / 0.011132).roundToLong()
    private fun lngE7(m: Double): Long = (m / (0.011132 * cos(48.14 * PI / 180.0))).roundToLong()

    /**
     * One journey, segment by segment, one fix every [TICK_S] seconds.
     *
     * ⚠ Built by accumulation for the same reason as `ModeSplitBrakingTest.journey`: the point of
     * every case is where the splitter cuts, and a hand-computed offset would move it silently.
     */
    private class Journey(private val test: DriveCrawlCoalesceTest) {
        var sec = 0
        var east = 0.0
        var north = 0.0
        val fixes = ArrayList<CapturedFix>()

        init { emit(steps = 0) }

        fun emit(steps: Int?) {
            fixes += CapturedFix(
                latE7 = test.originLat + test.latE7(north),
                lngE7 = test.originLng + test.lngE7(east),
                timestampMs = test.t0 + sec * 1000L,
                accuracyM = 10,
                stepsSinceLastFix = steps,
            )
        }

        /** Straight east at [mps] for [ticks] fixes. */
        fun straight(ticks: Int, mps: Double, steps: Int?) = repeat(ticks) {
            east += mps * TICK_S; sec += TICK_S; emit(steps)
        }

        /**
         * Town streets: a steady [mps] **along the road**, turning a block corner between every pair
         * of fixes, so each fix is a diagonal step from the last. The straight-line leg speed is
         * therefore `mps / √2` — 33 km/h on the road reads as ~23 km/h fix to fix, which is the
         * `Cycle · 1.9 km 5min` the store shows.
         */
        fun townStreets(ticks: Int, mps: Double, steps: Int?) = repeat(ticks) {
            val side = mps * TICK_S / 2.0
            east += side; north += if (it % 2 == 0) side else -side
            sec += TICK_S; emit(steps)
        }

        /** Standing still for [ticks] fixes, counting [steps] per fix. */
        fun stand(ticks: Int, steps: Int?) = repeat(ticks) { sec += TICK_S; emit(steps) }

        /** No fix for [seconds] while [metres] are covered — the providers went quiet. */
        fun silence(seconds: Int, metres: Double, steps: Int?) {
            sec += seconds; east += metres; emit(steps)
        }
    }

    private fun journey(build: Journey.() -> Unit): List<CapturedFix> = Journey(this).apply(build).fixes

    /** The flush pipeline exactly as [MovementSegmenter] runs it, minus the §27 underground span. */
    private fun rows(path: List<CapturedFix>): List<CapturedMove> {
        val config = MovementDetectionConfig()
        return ModeCoalescer.coalesce(ModeSplitter.split(path, config)) { it.toCapturedMoveOrNull(config) }
    }

    private fun describe(rows: List<CapturedMove>) =
        rows.joinToString(" | ") { "${it.mode} ${(it.distanceM / 100).toInt() / 10.0} km" }

    /**
     * ⚠⚠ The evidence that a fixture actually reaches the rule: the splitter must cut it into a
     * `drive` and a `cycle` run. Without this, a case passes whenever the splitter happens not to cut.
     */
    private fun assertSplitsIntoDriveAndCycle(path: List<CapturedFix>) {
        val config = MovementDetectionConfig()
        val modes = ModeSplitter.split(path, config).mapNotNull { it.toCapturedMoveOrNull(config)?.mode }
        assertEquals(
            setOf(MovementMode.DRIVE, MovementMode.CYCLE),
            modes.toSet(),
            "fixture no longer splits into drive + cycle (was $modes) — the coalescer is not being reached",
        )
    }

    // ── the reported shape: one car, one row ─────────────────────────────────────────

    @Test
    fun aDriveThatEndsInTownIsOneDrive() {
        // `Drive · 80.4 km 49min` then `Cycle · 2.2 km 4min`: motorway, then four minutes of town.
        val path = journey {
            straight(ticks = 60, mps = 25.0, steps = 0) // 20 min at 90 km/h
            townStreets(ticks = 15, mps = 9.2, steps = 0) // 5 min at 33 km/h on the road
        }
        assertSplitsIntoDriveAndCycle(path)

        val rows = rows(path)
        assertEquals(listOf(MovementMode.DRIVE), rows.map { it.mode }, describe(rows))
        assertEquals(path.last().timestampMs, rows.single().endMs, "and it carries the town stretch")
    }

    @Test
    fun aDriveThatStartsInTownIsOneDrive() {
        // `Cycle · 1.9 km 5min` then `Drive · 65.1 km 47min` — the mirror image.
        val path = journey {
            townStreets(ticks = 15, mps = 9.2, steps = 0)
            straight(ticks = 60, mps = 25.0, steps = 0)
        }
        assertSplitsIntoDriveAndCycle(path)

        val rows = rows(path)
        assertEquals(listOf(MovementMode.DRIVE), rows.map { it.mode }, describe(rows))
        assertEquals(path.first().timestampMs, rows.single().startMs, "and it carries the town stretch")
    }

    @Test
    fun aRedLightInTheCrawlIsStillTheCar() {
        // ⚠ A standstill alone is not a transfer: a traffic light holds a car for a minute, and the
        // pedometer's hard zero across it is the claim that nobody got out.
        val path = journey {
            straight(ticks = 60, mps = 25.0, steps = 0)
            townStreets(ticks = 6, mps = 9.2, steps = 0)
            stand(ticks = 4, steps = 0) // 80 s at a red light
            townStreets(ticks = 9, mps = 9.2, steps = 0)
        }
        assertSplitsIntoDriveAndCycle(path)

        val rows = rows(path)
        assertEquals(listOf(MovementMode.DRIVE), rows.map { it.mode }, describe(rows))
    }

    @Test
    fun aCrawlWithNoPedometerAndNoStopIsStillTheCar() {
        // `null` is no evidence either way — but nobody changes vehicle without stopping, and there is
        // no stop here, so there is nothing a transfer could have happened in.
        val path = journey {
            straight(ticks = 60, mps = 25.0, steps = null)
            townStreets(ticks = 15, mps = 9.2, steps = null)
        }
        assertSplitsIntoDriveAndCycle(path)

        val rows = rows(path)
        assertEquals(listOf(MovementMode.DRIVE), rows.map { it.mode }, describe(rows))
    }

    // ── the twins: a real car → bike change stays two rows ───────────────────────────

    @Test
    fun parkingAndRidingOffIsTwoRows() {
        // Park, walk round to the rack, unlock — two minutes with steps — then ride at 18 km/h.
        val path = journey {
            straight(ticks = 60, mps = 25.0, steps = 0)
            townStreets(ticks = 4, mps = 9.2, steps = 0) // into the car park
            stand(ticks = 6, steps = 25) // 2 min on foot round the car
            straight(ticks = 30, mps = 5.0, steps = 10) // 10 min of pedalling
        }
        assertSplitsIntoDriveAndCycle(path)

        val rows = rows(path)
        assertEquals(listOf(MovementMode.DRIVE, MovementMode.CYCLE), rows.map { it.mode }, describe(rows))
    }

    @Test
    fun parkingAndRidingOffWithNoPedometerIsTwoRows() {
        // ⚠⚠ No steps to read, so the stop itself is the evidence — and `null` across it must count
        // as "someone may have got out", never as the hard zero a red light shows.
        val path = journey {
            straight(ticks = 60, mps = 25.0, steps = null)
            townStreets(ticks = 4, mps = 9.2, steps = null)
            stand(ticks = 6, steps = null)
            straight(ticks = 30, mps = 5.0, steps = null)
        }
        assertSplitsIntoDriveAndCycle(path)

        val rows = rows(path)
        assertEquals(listOf(MovementMode.DRIVE, MovementMode.CYCLE), rows.map { it.mode }, describe(rows))
    }

    @Test
    fun aLongCrawlIntoTheCarParkBeforeTheRideIsStillTwoRows() {
        // ⚠ The transfer sits well inside the slow run, minutes from the cut: the crawl and the ride
        // both vote `cycle`, so the boundary lands where the crawl begins. Looking only near the cut
        // would weld the whole bike ride onto the car.
        val path = journey {
            straight(ticks = 60, mps = 25.0, steps = 0)
            townStreets(ticks = 15, mps = 9.2, steps = 0) // 5 min of town
            stand(ticks = 6, steps = 25)
            straight(ticks = 30, mps = 5.0, steps = 10)
        }
        assertSplitsIntoDriveAndCycle(path)

        val rows = rows(path)
        assertEquals(MovementMode.CYCLE, rows.last().mode, describe(rows))
        assertEquals(2, rows.size, describe(rows))
    }

    @Test
    fun aRideThenLoadingTheBikeIntoTheCarIsTwoRows() {
        val path = journey {
            straight(ticks = 30, mps = 5.0, steps = 10)
            stand(ticks = 6, steps = 25)
            straight(ticks = 60, mps = 25.0, steps = 0)
        }
        assertSplitsIntoDriveAndCycle(path)

        val rows = rows(path)
        assertEquals(listOf(MovementMode.CYCLE, MovementMode.DRIVE), rows.map { it.mode }, describe(rows))
    }

    @Test
    fun aWalkToTheBikeWithNoStopIsTwoRows() {
        // ⚠ No standstill at all — two minutes of walking at 5 km/h is too fast to be one — so the
        // steps are the only evidence. The walk is too short to be its own row, which is why it is
        // still visible to the rule: `mergeUnviable` folds it into the drive's tail, by the seam.
        val path = journey {
            straight(ticks = 60, mps = 25.0, steps = 0)
            straight(ticks = 6, mps = 1.4, steps = 35) // ~105 spm
            straight(ticks = 30, mps = 5.0, steps = 0)
        }
        assertSplitsIntoDriveAndCycle(path)

        val rows = rows(path)
        assertEquals(listOf(MovementMode.DRIVE, MovementMode.CYCLE), rows.map { it.mode }, describe(rows))
    }

    @Test
    fun aWalkToTheBikeWithNoPedometerAndNoStopIsTwoRows() {
        // The twin of the case above on a phone with no step count (every iOS capture): walking
        // pace held is the only evidence left, and it must keep the cut.
        val path = journey {
            straight(ticks = 60, mps = 25.0, steps = null)
            straight(ticks = 6, mps = 1.4, steps = null)
            straight(ticks = 30, mps = 5.0, steps = null)
        }
        assertSplitsIntoDriveAndCycle(path)

        val rows = rows(path)
        assertEquals(listOf(MovementMode.DRIVE, MovementMode.CYCLE), rows.map { it.mode }, describe(rows))
    }

    @Test
    fun aLongZeroStepStopBeforeTheRideIsTwoRows() {
        // ⚠ Four minutes parked with the phone in the cradle while the bike comes off the rack: the
        // counter's hard zero is true, and still nobody's red light lasts that long.
        val path = journey {
            straight(ticks = 60, mps = 25.0, steps = 0)
            stand(ticks = 12, steps = 0)
            straight(ticks = 30, mps = 5.0, steps = 0)
        }
        assertSplitsIntoDriveAndCycle(path)

        val rows = rows(path)
        assertEquals(listOf(MovementMode.DRIVE, MovementMode.CYCLE), rows.map { it.mode }, describe(rows))
    }

    @Test
    fun stepsCountedAcrossAShortGapAreTheWalk() {
        // A 90 s gap, under the silent-gap bar, and 40 steps in it: spread over the gap that is a
        // cadence below walking, but forty steps is someone walking.
        val path = journey {
            straight(ticks = 60, mps = 25.0, steps = 0)
            silence(seconds = 90, metres = 100.0, steps = 40)
            straight(ticks = 30, mps = 5.0, steps = 0)
        }
        assertSplitsIntoDriveAndCycle(path)

        val rows = rows(path)
        assertEquals(listOf(MovementMode.DRIVE, MovementMode.CYCLE), rows.map { it.mode }, describe(rows))
    }

    @Test
    fun aStopFarBackInTheDriveSaysNothingAboutTheSeam() {
        // ⚠ Pins the drive-side window from outside: a no-pedometer stop (which would count as a
        // transfer) ten minutes before the town stretch is not evidence about this seam.
        val path = journey {
            straight(ticks = 30, mps = 25.0, steps = null)
            stand(ticks = 4, steps = null)
            straight(ticks = 30, mps = 25.0, steps = null)
            townStreets(ticks = 15, mps = 9.2, steps = null)
        }
        assertSplitsIntoDriveAndCycle(path)

        val rows = rows(path)
        assertEquals(listOf(MovementMode.DRIVE), rows.map { it.mode }, describe(rows))
    }

    @Test
    fun aWalkJustBeforeTheSeamIsInsideTheWindow() {
        // ⚠ Pins the window from inside: the walk ends a minute before the seam, so a window that
        // looked only at the boundary fix would miss it.
        val path = journey {
            straight(ticks = 60, mps = 25.0, steps = 0)
            straight(ticks = 6, mps = 1.4, steps = 35)
            straight(ticks = 3, mps = 25.0, steps = 0)
            townStreets(ticks = 15, mps = 9.2, steps = 0)
        }
        assertSplitsIntoDriveAndCycle(path)

        val rows = rows(path)
        assertEquals(listOf(MovementMode.DRIVE, MovementMode.CYCLE), rows.map { it.mode }, describe(rows))
    }

    @Test
    fun aTransferHiddenInASilentGapIsTwoRows() {
        // ⚠ Three minutes with no fix is room for anyone to get out, and the pedometer's zeros
        // either side of it say nothing about the gap. Unseen is not "nobody walked".
        val path = journey {
            straight(ticks = 60, mps = 25.0, steps = 0)
            silence(seconds = 180, metres = 150.0, steps = 0)
            straight(ticks = 30, mps = 5.0, steps = 0)
        }
        assertSplitsIntoDriveAndCycle(path)

        val rows = rows(path)
        assertEquals(listOf(MovementMode.DRIVE, MovementMode.CYCLE), rows.map { it.mode }, describe(rows))
    }

    @Test
    fun aCrawlLongEnoughToOutvoteTheDriveKeepsTheCut() {
        // ⚠ The join is a new measurement. Here it would come back `cycle` and relabel 4 km of real
        // driving as a bike ride — a worse lie than the extra row, so the cut stands.
        val path = journey {
            straight(ticks = 9, mps = 25.0, steps = 0) // 3 min of fast road
            townStreets(ticks = 45, mps = 9.2, steps = 0) // 15 min of town
        }
        assertSplitsIntoDriveAndCycle(path)

        val rows = rows(path)
        assertEquals(listOf(MovementMode.DRIVE, MovementMode.CYCLE), rows.map { it.mode }, describe(rows))
    }

    private companion object {
        const val TICK_S = 20
    }
}
