package app.tenshu.timeline.data.geocode

import app.tenshu.timeline.data.ImportedMoment
import app.tenshu.timeline.data.ImportedMovementTrace
import app.tenshu.timeline.data.ImportedTimeline
import app.tenshu.timeline.data.TimelineImportWriter
import app.tenshu.timeline.data.TimelineProjectionRepository
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import app.tenshu.timeline.data.capture.MOVEMENT_CLASSIFIER_VERSION
import app.tenshu.timeline.data.capture.MovementMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.DefaultTenshuClient
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.timeline.Moment
import org.tenshu.core.timeline.SubjectKind
import org.tenshu.health.client.healthServiceClientModule
import org.tenshu.health.common.healthServiceCommonModule
import org.tenshu.health.proxy.healthServiceProxyImplementationFactory
import org.tenshu.health.proxy.initHealthService
import org.tenshu.mapregion.proxy.ProxyReverseGeocoderEgress
import org.tenshu.mapregion.proxy.RegionDownloadProgressHolder
import org.tenshu.mapregion.proxy.StreamingRegionSource
import org.tenshu.mapregion.proxy.mapRegionServiceProxyImplementationFactory
import org.tenshu.mapregion.test.FakeRegionCatalogSource
import org.tenshu.mapregion.test.FakeRegionDownloader
import org.tenshu.mapregion.test.FakeRegionRangeFetcher
import org.tenshu.mapregion.test.FakeRegionStore
import org.tenshu.mapregion.test.createMapRegionTestRegistry
import org.tenshu.place.client.placeServiceClientModule
import org.tenshu.place.common.placeServiceCommonModule
import org.tenshu.place.proxy.initPlaceService
import org.tenshu.place.proxy.placeServiceProxyImplementationFactory
import org.tenshu.sync.common.SemanticMergerRegistry
import org.tenshu.timeline.client.timelineServiceClientModule
import org.tenshu.timeline.common.timelineServiceCommonModule
import org.tenshu.timeline.proxy.initTimelineService
import org.tenshu.timeline.proxy.timelineServiceProxyImplementationFactory
import org.tenshu.timeline.proxy.transit.TransitStopResolver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * **With place-name lookups off, no coordinate reaches the third-party geocoder** — not from the
 * transit-stop fallback, not from the place picker (`place-geocoding.md` D5, threat model A35(d)).
 *
 * ### The defect this pins
 *
 * `TimelineProjectionRepository` resolved every transit leg's stops by calling `nearestTransitStop`
 * itself, with no opt-in check. The proxy answers from its tiles first and falls back to komoot's
 * public Photon, so every leg the tiles could not name sent both endpoints to Photon — with the
 * opt-in off and before the user had ever been asked. The picker's `reverseGeocodeCandidates` had
 * the same hole.
 *
 * ### Why it is driven end to end
 *
 * The real repository, over a real client, over a real in-process proxy whose `:map-region-service`
 * is the production implementation — with a **recording egress where Photon would be** and a tile
 * tier that never answers, so every lookup the app lets through reaches the recorder. A fake at the
 * repository's edge could not show the bug: the leak was the repository choosing to call at all.
 */
class GeocodingConsentEgressTest {

    /** Ostbahnhof → Odeonsplatz: the two endpoints of the seeded transit leg. */
    private val origin = 481_272_000L to 116_045_000L
    private val destination = 481_425_000L to 115_775_000L

    /**
     * What crossed the last seam before the network. ⚠ Safe under concurrency: Control asks a
     * leg's two stops in parallel, and a plain list dropped one of them.
     */
    private class RecordingEgress : ProxyReverseGeocoderEgress {
        private val stops = MutableStateFlow<List<Pair<Double, Double>>>(emptyList())
        private val candidateCalls = MutableStateFlow<List<Pair<Double, Double>>>(emptyList())
        private val placeCalls = MutableStateFlow<List<Pair<Double, Double>>>(emptyList())
        val stopLookups get() = stops.value
        val candidateLookups get() = candidateCalls.value
        val placeLookups get() = placeCalls.value

        override suspend fun label(lat: Double, lng: Double): String? {
            placeCalls.update { it + (lat to lng) }
            return "Somewhere"
        }

        override suspend fun candidates(lat: Double, lng: Double): List<String> {
            candidateCalls.update { it + (lat to lng) }
            return listOf("Café Kreutzkamm", "Odeonsplatz")
        }

        override suspend fun transitStop(lat: Double, lng: Double, withinM: Double): String? {
            stops.update { it + (lat to lng) }
            return if (lat > 48.14) "Odeonsplatz" else "München Ost"
        }

        val total get() = stopLookups.size + candidateLookups.size + placeLookups.size
    }

    @Test
    fun withTheOptInOffATransitLegSendsNothingToTheGeocoder() = runTest {
        val egress = RecordingEgress()
        val (proxy, client) = stack(this, egress)
        seedTransitLeg(client, proxy)

        val repo = repository(client, FakePlaceGeocodingControl(initiallyEnabled = false))
        // ⚠ Wait for Control's answer first: the feed's first frame goes out before any lookup
        // runs, so reading it alone would pass with the lookup never attempted.
        awaitStops(repo)
        val leg = assertNotNull(repo.moment(LEG_MOMENT_ID))

        assertEquals(emptyList(), egress.stopLookups, "a transit endpoint was sent to the geocoder with the opt-in off")
        // ⚠ Degrades, never fails: the leg is still on the feed, just without stop names.
        assertEquals(null, leg.originPlace)
        assertEquals(null, leg.destinationPlace)
    }

    @Test
    fun withNoControlBoundAtAllNothingIsSentEither() = runTest {
        // ⚠⚠ Absence is NO. A platform that binds no PlaceGeocodingControl must not read as "ungated".
        val egress = RecordingEgress()
        val (proxy, client) = stack(this, egress)
        seedTransitLeg(client, proxy)

        val repo = repository(client, consent = null)
        awaitStops(repo)
        repo.placeSuggestions(destination.first, destination.second)

        assertEquals(0, egress.total, "lookups reached the geocoder with no opt-in bound at all")
    }

    @Test
    fun withTheOptInOnControlNamesTheStopsOnceForEveryReader() = runTest {
        val egress = RecordingEgress()
        val (proxy, client) = stack(this, egress)
        seedTransitLeg(client, proxy)
        val consent = FakePlaceGeocodingControl(initiallyEnabled = true)

        // The names land on a later frame than the first: Control patches them into the stream.
        val leg = namedLeg(repository(client, consent))
        assertEquals("München Ost", leg.originPlace)
        assertEquals("Odeonsplatz", leg.destinationPlace)

        // ⚠ A second reader (another repository, as after Timeline restarts) gets Control's memo:
        // the coordinates are not sent again.
        namedLeg(repository(client, consent))
        assertEquals(2, egress.stopLookups.size, "one lookup per endpoint, kept in Control thereafter")
    }

    @Test
    fun namesLandingOneTraceAtATimeDoNotReprojectHomeForEachTrace() = runTest {
        // ⚠⚠ Control patches the traces list once per trace as its names resolve, walks included.
        // Before the read coalesced them, a phone's Home re-projected ~140 times in the ~10 s after
        // its first frame (`timeline-home-load-performance.md` §6.2).
        val (proxy, client) = stack(this, RecordingEgress())
        seedTransitLeg(client, proxy, walks = 24)

        val repo = repository(client, FakePlaceGeocodingControl(initiallyEnabled = true))
        val projections = MutableStateFlow(0)
        val feed = backgroundScope.launch(Dispatchers.Default) { repo.homeDays().collect { projections.update { it + 1 } } }
        withContext(Dispatchers.Default) {
            withTimeout(10.seconds) { while (!repo.stopsAnswered(LEG_TRACE_ID)) kotlinx.coroutines.delay(10) }
            kotlinx.coroutines.delay(1_000)
        }
        feed.cancelAndJoin()

        assertTrue(projections.value <= 6, "Home re-projected ${projections.value} times for 25 traces' names")
        assertNotNull(namedLeg(repo).originPlace)
    }

    @Test
    fun aWalkThatEndsBesideAStationIsNeverNamedAfterIt() = runTest {
        // ⚠⚠ The transit gate is the whole safety argument (§32.14), and it now lives in Control's
        // `resolveTransitStops`, the only place that can see the trace's mode.
        val egress = RecordingEgress()
        val (proxy, client) = stack(this, egress)
        seedTransitLeg(client, proxy, mode = MovementMode.WALK)

        val repo = repository(client, FakePlaceGeocodingControl(initiallyEnabled = true))
        awaitStops(repo)

        assertEquals(emptyList(), egress.stopLookups, "a walk's endpoint was sent to the geocoder")
        assertEquals(null, assertNotNull(repo.moment(LEG_MOMENT_ID)).originPlace)
    }

    @Test
    fun optingInLaterNamesTheLegsWithoutAColdStart() = runTest {
        val egress = RecordingEgress()
        val (proxy, client) = stack(this, egress)
        seedTransitLeg(client, proxy)
        val consent = FakePlaceGeocodingControl(initiallyEnabled = false)
        val repo = repository(client, consent)

        awaitStops(repo)
        assertEquals(emptyList(), egress.stopLookups)

        // The opt-in is the property's parameter, so changing it resubscribes under the new answer.
        consent.setEnabled(true)
        assertEquals("München Ost", namedLeg(repo).originPlace)
    }

    @Test
    fun aLookupThatNeverAnswersDoesNotHoldTheFeed() = runTest {
        // ⚠⚠ The defect behind timeline-home-load-performance.md: the feed waited for every leg's
        // names, so one hung call kept Home blank. The first frame must not wait for any lookup.
        val egress = object : ProxyReverseGeocoderEgress {
            override suspend fun label(lat: Double, lng: Double): String? = null
            override suspend fun candidates(lat: Double, lng: Double): List<String> = emptyList()
            override suspend fun transitStop(lat: Double, lng: Double, withinM: Double): String? = awaitCancellation()
        }
        val (proxy, client) = stack(this, egress)
        seedTransitLeg(client, proxy)

        val repo = repository(client, FakePlaceGeocodingControl(initiallyEnabled = true))
        val started = TimeSource.Monotonic.markNow()
        val leg = repo.homeDays().first().flatMap { it.moments }.single { it.id == LEG_MOMENT_ID }
        val waited = started.elapsedNow()

        // ⚠ Wall clock, not the test's virtual one: the lookups run on `Dispatchers.Default`, where
        // their timeout (8 s) is real. A feed that waited for them would still emit once they gave
        // up, only late, so the check is that the frame came well before that.
        assertTrue(waited < 4.seconds, "the first frame waited $waited for a lookup")
        assertEquals(null, leg.originPlace)
    }

    /** Collects the feed until Control has answered for the seeded leg. */
    private suspend fun kotlinx.coroutines.test.TestScope.awaitStops(repo: TimelineProjectionRepository) {
        val feed = backgroundScope.launch(Dispatchers.Default) { repo.homeDays().collect {} }
        withContext(Dispatchers.Default) {
            withTimeout(10.seconds) { while (!repo.stopsAnswered(LEG_TRACE_ID)) kotlinx.coroutines.delay(10) }
        }
        feed.cancelAndJoin()
    }

    /** The seeded leg, once both of its stops are named. */
    private suspend fun namedLeg(repo: TimelineProjectionRepository) = withContext(Dispatchers.Default) {
        withTimeout(10.seconds) {
            repo.homeDays()
                .map { days -> days.flatMap { it.moments }.single { it.id == LEG_MOMENT_ID } }
                .first { it.originPlace != null && it.destinationPlace != null }
        }
    }

    @Test
    fun thePickerOffersNoSuggestionsWithTheOptInOffAndDoesWithItOn() = runTest {
        val egress = RecordingEgress()
        val (_, client) = stack(this, egress)
        val consent = FakePlaceGeocodingControl(initiallyEnabled = false)
        val repo = repository(client, consent)

        assertEquals(emptyList(), repo.placeSuggestions(destination.first, destination.second))
        assertEquals(0, egress.candidateLookups.size, "the picker sent the coordinate with the opt-in off")

        // Read per call, not captured at construction: opting in takes effect on the next lookup.
        consent.setEnabled(true)
        assertEquals(
            listOf("Café Kreutzkamm", "Odeonsplatz"),
            repo.placeSuggestions(destination.first, destination.second),
        )
        assertEquals(1, egress.candidateLookups.size)
    }

    @Test
    fun theGateRefusesEveryOpItOwnsWhenOff() = runTest {
        // The single door, op by op — including `place`, which only the Android proxy tier uses.
        val egress = RecordingEgress()
        val (_, client) = stack(this, egress)
        val gate = PlaceGeocodingEgress(client, FakePlaceGeocodingControl(initiallyEnabled = false))

        assertEquals(null, gate.transitStopNear(origin.first, origin.second, 300))
        assertEquals(emptyList(), gate.placeCandidates(origin.first, origin.second))
        assertEquals(null, gate.placeAt(origin.first, origin.second))
        assertEquals(0, egress.total)

        val open = PlaceGeocodingEgress(client, FakePlaceGeocodingControl(initiallyEnabled = true))
        assertEquals("München Ost", open.transitStopNear(origin.first, origin.second, 300))
        assertEquals("Somewhere", open.placeAt(origin.first, origin.second)?.label?.get())
        assertTrue(egress.total >= 2)
    }

    // ── fixtures ──────────────────────────────────────────────────────────────

    private fun repository(
        client: TenshuClient,
        consent: PlaceGeocodingControl?,
    ) =
        TimelineProjectionRepository(
            client,
            geocodingConsent = consent,
            controlHasRealm = app.tenshu.reachability.RealmProbe.None("test: no realm probe"),
        )

    /** One transit trace plus the movement moment that points at it — no bracketing visits. */
    private suspend fun seedTransitLeg(
        client: TenshuClient,
        proxy: TestProxy,
        mode: String = MovementMode.TRANSIT,
        walks: Int = 0,
    ) {
        val t0 = 1_800_000_000_000L
        TimelineImportWriter(client, proxy.tContext, beforeEachWrite = app.tenshu.reachability.OPEN_REALM_GATE).write(
            ImportedTimeline(
                traces = listOf(
                    ImportedMovementTrace(
                        traceId = LEG_TRACE_ID,
                        mode = mode,
                        distanceM = 3_000,
                        startMs = t0,
                        endMs = t0 + 10 * 60_000,
                        pointCount = 2,
                        minLatE7 = origin.first,
                        minLngE7 = destination.second,
                        maxLatE7 = destination.first,
                        maxLngE7 = origin.second,
                        polyline = ByteArray(0),
                        classifierVersion = MOVEMENT_CLASSIFIER_VERSION.toLong(),
                        modeConfidence = 80,
                        medianSpeedMmPerS = 9_000,
                        rawPointCount = 2,
                        startLatE7 = origin.first,
                        startLngE7 = origin.second,
                        endLatE7 = destination.first,
                        endLngE7 = destination.second,
                    ),
                ) + (1..walks).map { i ->
                    ImportedMovementTrace(
                        traceId = "cap-trace:walk-$i", mode = MovementMode.WALK, distanceM = 800,
                        startMs = t0 - i * 3_600_000L, endMs = t0 - i * 3_600_000L + 600_000,
                        pointCount = 2, minLatE7 = origin.first, minLngE7 = origin.second,
                        maxLatE7 = origin.first, maxLngE7 = origin.second, polyline = ByteArray(0),
                        classifierVersion = MOVEMENT_CLASSIFIER_VERSION.toLong(), modeConfidence = 80,
                        medianSpeedMmPerS = 1_300, rawPointCount = 2,
                        startLatE7 = origin.first, startLngE7 = origin.second,
                        endLatE7 = origin.first, endLngE7 = origin.second,
                    )
                },
                moments = listOf(
                    ImportedMoment(
                        momentId = LEG_MOMENT_ID,
                        timestampMs = t0,
                        kind = Moment.MomentKind.MOVEMENT,
                        title = "",
                        subjectKind = SubjectKind.TRACE,
                        subjectId = LEG_TRACE_ID,
                        durationSec = 600,
                    ),
                ),
            ),
        )
    }

    /** Timeline + place + health + the real map-region proxy, with [egress] where Photon would be. */
    private fun stack(scope: CoroutineScope, egress: ProxyReverseGeocoderEgress): Pair<TestProxy, TenshuClient> {
        val registry = createMapRegionTestRegistry().apply {
            registerConfig(timelineServiceCommonModule); registerConfig(timelineServiceClientModule)
            registerConfig(placeServiceCommonModule); registerConfig(placeServiceClientModule)
            registerConfig(healthServiceCommonModule); registerConfig(healthServiceClientModule)
        }
        val catalog = FakeRegionCatalogSource()
        val store = FakeRegionStore()
        val streaming = StreamingRegionSource(catalogSource = catalog, store = store, fetcher = FakeRegionRangeFetcher())
        val progress = RegionDownloadProgressHolder()
        // ⚠ One per proxy, as in Control: it is the memo every reader shares.
        val transitStops = TransitStopResolver()
        val proxy = TestProxy(
            schemaRegistry = registry,
            coroutineScope = scope,
            implementationFactoryOverride = { id, p ->
                timelineServiceProxyImplementationFactory(id, transitStops)
                    ?: placeServiceProxyImplementationFactory(id)
                    ?: healthServiceProxyImplementationFactory(id, p.fileDatabase)
                    ?: mapRegionServiceProxyImplementationFactory(
                        id, catalog, store, FakeRegionDownloader(), streaming, progress,
                        reverseGeocoder = egress,
                        // An uncatalogued region: the tiles never answer, so every lookup the app
                        // lets through goes on to the network tier — the case that leaked.
                        transitStopTiles = { _, _, _ -> null },
                    )
            },
        ).also {
            it.sessionContext.initTimelineService(SemanticMergerRegistry())
            it.sessionContext.initPlaceService(SemanticMergerRegistry())
            it.sessionContext.initHealthService()
        }
        val client = DefaultTenshuClient(
            TenshuEnvironment(
                taskExecutor = proxy.localTaskExecutor,
                schemaRegistry = proxy.schemaRegistry,
                tContext = proxy.tContext,
                requestChainFactory = { ctx -> LocalRequestChain(proxy.localTaskExecutor, ctx) },
            ),
        )
        return proxy to client
    }

    private companion object {
        const val LEG_TRACE_ID = "cap-trace:consent"
        const val LEG_MOMENT_ID = "cap-move:consent"
    }
}
