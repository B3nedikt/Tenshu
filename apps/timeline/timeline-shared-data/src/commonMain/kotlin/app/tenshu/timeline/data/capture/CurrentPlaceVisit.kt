package app.tenshu.timeline.data.capture

/**
 * The visit Timeline opens **from one fix, because the user asked for it**: turning capture on, or
 * *Add this place* (`docs/proposals/timeline-movement-capture.md` §41).
 *
 * On the event model the platform is the dwell authority ([EventDrivenCaptureSession]), and iOS
 * reports a stay only after the user has left it. A phone that does not move therefore records
 * nothing, however long capture has been on. This opens the stay from the one thing known at that
 * moment, a fix taken when the user asked, and then hands it over to the platform's own report of
 * the same stay.
 *
 * ⚠⚠ **Never an inferred dwell.** [begin] runs only on a user action and writes only where the
 * device is and when it was asked: the arrival is the moment of asking, never an earlier guess, and
 * the departure stays open until something reports one. That is what lets it skip
 * [VisitDetectionConfig.minDwellMs], which exists to tell a stay from passing through; a user who
 * says "I am here" has answered that.
 *
 * ⚠⚠ **One stay, one row** (§29's rule). A visit is content-addressed by `(place, arrival)`, so the
 * platform's later report of this stay is rewritten onto this arrival and these coordinates
 * ([onPlatformVisit]); written as it came, it would be a second row for the stay. Its departure is
 * kept, which is how the row gets its real length.
 *
 * Durable through [journal] (the open stay, then the first fix that left it): iOS relaunches the
 * app for each location event, so an in-memory record would be gone before the report it waits for.
 * ⚠ The journal needs a store of its own, as every [OpenMoveJournal] does.
 *
 * Not thread-safe: the capture's single worker is the only caller.
 */
class CurrentPlaceVisit(
    private val config: VisitDetectionConfig = VisitDetectionConfig(),
    /** ⚠ Required: the open stay lives nowhere else, so without one every later call finds none. */
    private val journal: OpenMoveJournal,
) {

    /** The open stay: where and since when, and the first fix that showed the user had left. */
    private data class Open(val arrival: CapturedFix, val leftBy: CapturedFix?)

    private fun open(): Open? {
        val path = journal.read()
        val arrival = path.firstOrNull() ?: return null
        return Open(arrival, path.getOrNull(1))
    }

    /**
     * The stay as the live "now" row (§11.2), or null once the user has left or none is open. Read
     * at launch: iOS has reported no significant move since the stay was opened, or [onFix] would
     * have recorded it.
     */
    val ongoing: OngoingVisit?
        get() = open()?.takeIf { it.leftBy == null }
            ?.let { OngoingVisit(it.arrival.latE7, it.arrival.lngE7, it.arrival.timestampMs) }

    /**
     * The user asked, and the device is at [fix]. Returns the visits to write, the opened one last.
     *
     * ⚠ A stay already open here is returned again, still open and lasting until now: the journal
     * is written before the row is, and the row's write can fail or die with the process, so asking
     * again has to be what puts a missing row there. The write is content-addressed, so a row that
     * did land is the same row.
     *
     * ⚠ A stay open somewhere else that no fix saw the user leave is left as it stands, at zero
     * length: it has no known end, and "until now" would be a guess.
     */
    fun begin(fix: CapturedFix, nowMs: Long): List<CapturedVisit> {
        val previous = open()
        if (previous != null && previous.leftBy == null && config.holdsInCluster(previous.arrival, fix)) {
            return listOf(previous.arrival.asVisit(maxOf(nowMs, previous.arrival.timestampMs)))
        }
        val arrival = fix.copy(timestampMs = nowMs, stepsSinceLastFix = null, stepsDroppedBefore = 0)
        journal.checkpoint(listOf(arrival))
        return listOfNotNull(previous?.closedAt(previous.leftBy?.timestampMs), arrival.asVisit(nowMs))
    }

    /** A movement fix. True when it is the first to show the user has left the open stay. */
    fun onFix(fix: CapturedFix): Boolean {
        val current = open() ?: return false
        if (current.leftBy != null || fix.timestampMs <= current.arrival.timestampMs) return false
        if (config.holdsInCluster(current.arrival, fix)) return false
        journal.checkpoint(listOf(current.arrival, fix.copy(stepsSinceLastFix = null, stepsDroppedBefore = 0)))
        return true
    }

    /**
     * The platform reported [visit]. Returns the visits to write in its place, the reported one
     * last: itself when no stay is open or it ended before the open one began; rewritten onto the
     * open stay when it is that stay; otherwise preceded by the open stay's close.
     *
     * [arrivalKnown] is false when the platform gave no arrival (monitoring began mid-stay) and
     * [visit]'s is a stand-in. [ongoing] marks an arrival report, whose stay is still open.
     */
    fun onPlatformVisit(visit: CapturedVisit, arrivalKnown: Boolean, ongoing: Boolean): List<CapturedVisit> {
        val current = open() ?: return listOf(visit)
        val openedMs = current.arrival.timestampMs
        if (visit.departureMs < openedMs) return listOf(visit)

        val centroid = CapturedFix(visit.latE7, visit.lngE7, visit.arrivalMs, visit.accuracyM)
        val leftMs = current.leftBy?.timestampMs
        // A known arrival after the user was seen to leave is a later stay at the same place.
        val returned = arrivalKnown && leftMs != null && visit.arrivalMs >= leftMs
        if (config.holdsInCluster(current.arrival, centroid) && !returned) {
            if (ongoing) journal.checkpoint(listOf(current.arrival)) else journal.clear()
            return listOf(current.arrival.asVisit(visit.departureMs))
        }

        journal.clear()
        // No fix saw the user leave: a known arrival elsewhere is the latest they can have left.
        val departedMs = leftMs ?: visit.arrivalMs.takeIf { arrivalKnown && it > openedMs }
        return listOfNotNull(current.closedAt(departedMs), visit)
    }

    /** Capture stopped. Returns the open stay's close, if one is open, and forgets it. */
    fun end(nowMs: Long): List<CapturedVisit> {
        val current = open() ?: return emptyList()
        journal.clear()
        return listOfNotNull(current.closedAt(current.leftBy?.timestampMs ?: nowMs))
    }

    private fun Open.closedAt(departureMs: Long?): CapturedVisit? =
        departureMs?.takeIf { it > arrival.timestampMs }?.let { arrival.asVisit(it) }

    private fun CapturedFix.asVisit(departureMs: Long) = CapturedVisit(
        latE7 = latE7,
        lngE7 = lngE7,
        arrivalMs = timestampMs,
        departureMs = departureMs,
        accuracyM = accuracyM,
    )
}
