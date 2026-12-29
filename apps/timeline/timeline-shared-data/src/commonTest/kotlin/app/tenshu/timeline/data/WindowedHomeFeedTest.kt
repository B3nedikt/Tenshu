package app.tenshu.timeline.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atTime
import kotlinx.datetime.minus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.tenshu.core.common.DefaultTenshuClient
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.timeline.Moment
import org.tenshu.core.timeline.SubjectKind
import org.tenshu.health.client.healthServiceClientModule
import org.tenshu.health.common.healthServiceCommonModule
import org.tenshu.health.proxy.healthServiceProxyImplementationFactory
import org.tenshu.health.proxy.initHealthService
import org.tenshu.place.client.placeServiceClientModule
import org.tenshu.place.common.placeServiceCommonModule
import org.tenshu.place.proxy.initPlaceService
import org.tenshu.place.proxy.placeServiceProxyImplementationFactory
import org.tenshu.sync.common.SemanticMergerRegistry
import org.tenshu.timeline.client.timelineServiceClientModule
import org.tenshu.timeline.common.timelineServiceCommonModule
import org.tenshu.timeline.proxy.initTimelineService
import org.tenshu.timeline.proxy.timelineServiceProxyImplementationFactory
import kotlin.time.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Home reads a window of recent days and grows it on request (`timeline-home-load-performance.md`
 * §7.2), through the real services in one in-process proxy. What each shown day contains is pinned
 * by `WindowedProjectionAgreementTest`; this pins the window itself.
 */
class WindowedHomeFeedTest {

    private val zone = TimeZone.currentSystemDefault()
    private val today = Clock.System.now().toLocalDateTime(zone).date

    @Test
    fun homeShowsTheNewestWeekAndGrowsWhenAskedForEarlierDays() = runTest {
        val (repo, _) = seeded(this, daysAgo = (0 until 60).toList())

        val first = repo.homeDays().first()
        assertEquals((0 until 7).map { day(it) }, first.map { it.date }, "the first frame is the newest week")
        assertTrue(repo.homeHasOlderDays().first())

        repo.showOlderHomeDays()
        val wider = repo.homeDays().first { it.size > 7 }
        assertEquals((0 until 21).map { day(it) }, wider.map { it.date }, "one request adds 14 days")
        assertTrue(repo.homeHasOlderDays().first())
    }

    @Test
    fun anEarlierRequestThatLandsInAGapKeepsGoingUntilItAddsADay() = runTest {
        // The feed's end widens on a change in the day count: a request whose 14 days are all empty
        // adds none, and must carry on by itself or the end would spin for good.
        val (repo, _) = seeded(this, daysAgo = (0 until 7).toList() + (40 until 43).toList())
        assertEquals(7, repo.homeDays().first().size)

        repo.showOlderHomeDays()
        val wider = repo.homeDays().first { it.size > 7 }.map { it.date }
        // It stops at the first window that adds a day, so how far past the gap it reaches is the
        // doubling's arithmetic; what holds is that the newest day beyond the gap arrived.
        assertEquals((0 until 7).map { day(it) }, wider.take(7))
        assertTrue(day(40) in wider, "the request crossed the gap: $wider")
        assertTrue(wider.drop(7).all { it in (40 until 43).map(::day) }, "nothing unseeded: $wider")
    }

    @Test
    fun aMomentOutsideTheWindowStillOpens() = runTest {
        val (repo, _) = seeded(this, daysAgo = (0 until 60).toList())
        repo.homeDays().first()

        val old = assertNotNull(repo.moment(momentId(40)), "a moment 40 days back opens though Home shows 7")
        assertEquals(momentId(40), old.id)
    }

    @Test
    fun aSparseHistoryWidensUntilItShowsWithoutAnEmptyFrameFirst() = runTest {
        // Nothing in the last week, three days a year and more back: the window must reach them on
        // its own, and its first frame must not be empty (that reads as "no history" — the import
        // call to action for a user who has one).
        val (repo, _) = seeded(this, daysAgo = listOf(200, 400, 401))

        val first = repo.homeDays().first()
        assertEquals(listOf(day(200), day(400), day(401)), first.map { it.date })
        assertFalse(repo.homeHasOlderDays().first())
    }

    @Test
    fun withSharedReadsASparseHistoryNeverShowsAnEmptyFrame() = runTest {
        // Shared reads replay the previous window's "older days exist" answer the instant the
        // window moves; taken as "none", it let an empty frame through mid-widening (the import
        // prompt). Only production shares, so this is the one test that can see it.
        val (repo, _) = seeded(this, daysAgo = listOf(200, 400, 401), share = backgroundScope)
        val frames = repo.homeDays().take(1).toList() +
            realTime { repo.homeDays().first { it.size == 3 }.let(::listOf) }
        assertTrue(frames.none { it.isEmpty() }, "an empty frame was shown: ${frames.map { it.size }}")
    }

    @Test
    fun withSharedReadsTheFeedsEndStaysWhileTheWindowMoves() = runTest {
        // The end of the feed is shown while older days exist. Dropping to false on every move
        // (the shared answer still belongs to the old window) removes and re-adds the end, which
        // asks for more days again: one scroll would walk the history.
        val (repo, _) = seeded(this, daysAgo = (0 until 120).toList(), share = backgroundScope)
        val seen = mutableListOf<Boolean>()
        val watcher = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            repo.homeHasOlderDays().collect { seen += it }
        }
        repo.homeDays().first()
        repeat(3) { round ->
            repo.showOlderHomeDays()
            realTime { repo.homeDays().first { it.size == 7 + 14 * (round + 1) } }
        }
        watcher.cancel()
        assertEquals(listOf(true), seen.distinct(), "the end flickered: $seen")
    }

    @Test
    fun aStayThatBeganLongBeforeTheWindowStillReachesIt() = runTest {
        // `timeline-home-load-performance.md` §8.3: the read keeps a moment by its derived end
        // (`Moment.EndsAt`), not by its start from a fixed lookback. A stay that began 10 or 20 days
        // ago and ends inside the window, or whose stored duration runs past now (an import's; a
        // stay the capture is still in is stored with its confirmation-time duration), is read; a fragment of it inside the
        // window merges into it, so the whole history shows that fragment on no window day, and
        // neither may Home. ⚠ Only 20 days is past the 15 the old read spanned: that case is the
        // one a fixed lookback fails.
        listOf(10, 20).forEach { began ->
            listOf(true, false).forEach { stillRunning ->
                val case = "began $began days ago, ${if (stillRunning) "still running" else "ended in the window"}"
                // ⚠ The stay's end and its fragment sit on the window's first day before that day's
                // noon event: any other row between them would end the merge in the projection itself.
                val firstDayMs = { h: Int, m: Int -> day(6).atTime(LocalTime(h, m)).toInstant(zone).toEpochMilliseconds() }
                val startMs = day(began).atTime(LocalTime(9, 0)).toInstant(zone).toEpochMilliseconds()
                val endMs = if (stillRunning) Clock.System.now().toEpochMilliseconds() + 3_600_000L else firstDayMs(5, 0)
                // A dwell inside the stay (still running) or 5 min after it: either way, merged.
                val fragmentMs = if (stillRunning) firstDayMs(6, 0) else firstDayMs(5, 5)
                val (repo, _) = seeded(
                    this, daysAgo = (0 until 7).toList(),
                    extra = listOf(
                        visit("long", startMs, (endMs - startMs) / 1000),
                        visit("fragment", fragmentMs, 3_600),
                    ),
                )

                val shown = repo.homeDays().first()
                assertEquals((0 until 7).map { day(it) }, shown.map { it.date }, case)
                assertFalse(
                    shown.flatMap { it.moments }.any { it.id == "fragment" },
                    "$case: the fragment showed as a stay of its own, so the stay it belongs to was not read",
                )
            }
        }
    }

    @Test
    fun aLegShownInTheWindowKeepsItsTracesMode() = runTest {
        // ⚠ The trace read is cut too (`rawTracesRead`: starts before the window's end, ends no more
        // than a day before its start). A wrong bound loses only the leg's mode, silently.
        val startMs = day(3).atTime(LocalTime(8, 0)).toInstant(zone).toEpochMilliseconds()
        val endMs = startMs + 30 * 60_000L
        val (repo, _) = seeded(
            this, daysAgo = (0 until 7).toList(),
            extra = listOf(
                ImportedMoment(
                    momentId = "leg", timestampMs = startMs, kind = Moment.MomentKind.MOVEMENT, title = "Leg",
                    subjectKind = SubjectKind.TRACE, subjectId = "trace-leg", durationSec = 30 * 60L,
                    sources = listOf("capture"),
                ),
            ),
            traces = listOf(
                ImportedMovementTrace(
                    traceId = "trace-leg", mode = "drive", distanceM = 20_000L, startMs = startMs, endMs = endMs,
                    pointCount = 2, minLatE7 = 481_000_000L, minLngE7 = 115_000_000L, maxLatE7 = 481_100_000L,
                    maxLngE7 = 115_100_000L, polyline = ByteArray(0),
                ),
            ),
        )

        val leg = repo.homeDays().first().flatMap { it.moments }.single { it.id == "leg" }
        assertEquals("drive", leg.movementMode)
    }

    @Test
    fun anEmptyHistoryEmitsAnEmptyFeed() = runTest {
        val (repo, _) = seeded(this, daysAgo = emptyList())
        assertEquals(emptyList(), repo.homeDays().first())
        assertFalse(repo.homeHasOlderDays().first())
    }

    // ── fixtures ──────────────────────────────────────────────────────────────

    /** Shared reads run on the proxy's own dispatchers, so a wait must be in real time. */
    private suspend fun <T> realTime(block: suspend () -> T): T =
        withContext(Dispatchers.Default) { withTimeout(20_000) { block() } }

    private fun day(daysAgo: Int): LocalDate = today.minus(DatePeriod(days = daysAgo))
    private fun momentId(daysAgo: Int) = "moment-$daysAgo"

    private fun visit(id: String, atMs: Long, durationSec: Long) = ImportedMoment(
        momentId = id,
        timestampMs = atMs,
        kind = Moment.MomentKind.VISIT,
        title = "Home",
        subjectKind = SubjectKind.PLACE,
        subjectId = HOME_PLACE,
        durationSec = durationSec,
        sources = listOf("capture"),
    )

    /** One hour-long captured event at noon on each of [daysAgo]. */
    private suspend fun seeded(
        scope: CoroutineScope,
        daysAgo: List<Int>,
        share: CoroutineScope? = null,
        extra: List<ImportedMoment> = emptyList(),
        traces: List<ImportedMovementTrace> = emptyList(),
    ): Pair<TimelineProjectionRepository, TenshuClient> {
        val proxy = stackProxy(scope)
        val client = clientOf(proxy)
        if (daysAgo.isNotEmpty() || extra.isNotEmpty()) {
            TimelineImportWriter(client, proxy.tContext, beforeEachWrite = app.tenshu.reachability.OPEN_REALM_GATE).write(
                ImportedTimeline(
                    moments = daysAgo.map { ago ->
                        ImportedMoment(
                            momentId = momentId(ago),
                            timestampMs = day(ago).atTime(LocalTime(12, 0)).toInstant(zone).toEpochMilliseconds(),
                            kind = Moment.MomentKind.EVENT,
                            title = "Day $ago",
                            durationSec = 3_600,
                            // ⚠ Provenance, as every real moment has: a list field is what broke a
                            // `searchAll` window read (its predicate also ran on these entries).
                            sources = listOf("capture"),
                        )
                    } + extra,
                    traces = traces,
                    places = if (extra.isEmpty()) emptyList() else listOf(
                        ImportedPlace(placeId = HOME_PLACE, latE7 = 481_000_000L, lngE7 = 115_000_000L, capturedAtMs = 0L, label = "Home"),
                    ),
                ),
            )
        }
        val repo = TimelineProjectionRepository(
            client,
            probeScope = share,
            controlHasRealm = app.tenshu.reachability.RealmProbe.None("test: no realm probe"),
        )
        return repo to client
    }

    private fun stackProxy(scope: CoroutineScope): TestProxy {
        val registry = createCoreTestRegistry().apply {
            registerConfig(timelineServiceCommonModule); registerConfig(timelineServiceClientModule)
            registerConfig(placeServiceCommonModule); registerConfig(placeServiceClientModule)
            registerConfig(healthServiceCommonModule); registerConfig(healthServiceClientModule)
        }
        return TestProxy(
            schemaRegistry = registry,
            coroutineScope = scope,
            implementationFactoryOverride = { id, proxy ->
                timelineServiceProxyImplementationFactory(id)
                    ?: placeServiceProxyImplementationFactory(id)
                    ?: healthServiceProxyImplementationFactory(id, proxy.fileDatabase)
            },
        ).also {
            it.sessionContext.initTimelineService(SemanticMergerRegistry())
            it.sessionContext.initPlaceService(SemanticMergerRegistry())
            it.sessionContext.initHealthService()
        }
    }

    private companion object {
        const val HOME_PLACE = "place-home"
    }

    private fun clientOf(proxy: TestProxy): TenshuClient = DefaultTenshuClient(
        TenshuEnvironment(
            taskExecutor = proxy.localTaskExecutor,
            schemaRegistry = proxy.schemaRegistry,
            tContext = proxy.tContext,
            requestChainFactory = { ctx -> LocalRequestChain(proxy.localTaskExecutor, ctx) },
        ),
    )
}
