package app.tenshu.maps.data

import app.tenshu.maps.model.PlaceSection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.tenshu.core.TString
import org.tenshu.core.collection.list.fields
import org.tenshu.core.collection.list.getAll
import org.tenshu.core.collection.list.select
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.DefaultTenshuClient
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.impl.UnixInstantDto
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.entity.Entity
import org.tenshu.core.fold
import org.tenshu.core.orThrow
import org.tenshu.core.place.LabelSource
import org.tenshu.core.place.Place as SvcPlace
import org.tenshu.core.place.PlaceRole
import org.tenshu.core.time.UnixInstant
import org.tenshu.core.place.PlaceRoles
import org.tenshu.core.place.RoleSource
import org.tenshu.core.place.recordPlaceRole
import org.tenshu.place.client.placeService
import org.tenshu.place.common.placeServiceCommonModule
import org.tenshu.place.client.placeServiceClientModule
import org.tenshu.place.proxy.initPlaceService
import org.tenshu.place.proxy.placeServiceProxyImplementationFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.tenshu.sync.common.SemanticMergerRegistry

/**
 * The Ph9 runtime-exercise (mirrors Timeline's `TimelinePipelineIntegrationTest`): stand up
 * `:place-service` in an in-process proxy + a real `TenshuClient`, seed the Maps mock POIs through
 * the real `recordPlace` op ([MapsPlaceSeeder] — seed==import), and drive
 * [PlaceProjectionRepository] end-to-end — proving the whole pipe (seed → service → relation
 * maintainer → client read → projector → Maps UI model) with **real coordinates from the store**.
 */
class MapsPlacePipelineIntegrationTest {

    @Test
    fun seededMockPlacesProjectThroughTheRepositoryWithRealLocation() = runTest {
        val proxy = stackProxy(this)
        val client = clientOf(proxy)

        MapsPlaceSeeder(client, proxy.tContext).seed()

        val repo = PlaceProjectionRepository(client, reach = mapsControlReachability(client, probeScope = null, controlHasRealm = app.tenshu.reachability.RealmProbe.None("test: no realm probe")))
        val places = repo.places().first()

        // Every mock POI lands, each with a real Firenze location read from the store's latE7/lngE7.
        assertEquals(MapsMockData.places.size, places.size)
        val home = places.single { it.id == "home" }
        assertEquals("Home", home.name)
        assertNotNull(home.location)
        assertTrue(home.location!!.latitude in MapsMockData.FIRENZE_MIN_LAT..MapsMockData.FIRENZE_MAX_LAT)
        assertTrue(home.location!!.longitude in MapsMockData.FIRENZE_MIN_LNG..MapsMockData.FIRENZE_MAX_LNG)

        // Thin-screens tradeoff: all under Yours; no saved-list source.
        assertTrue(places.all { it.section == PlaceSection.Yours })
        assertTrue(repo.savedLists().first().isEmpty())

        // Single-entity lookup projects the same store row.
        assertEquals("Café Aurora", repo.place("aurora")?.name)

        // Re-seeding is idempotent (content-addressed by placeId) — no duplicate rows.
        MapsPlaceSeeder(client, proxy.tContext).seed()
        assertEquals(MapsMockData.places.size, repo.places().first().size)
    }

    /**
     * A place made in Maps: `addPlace` → `recordPlace` → the relation → the same read the list
     * observes. The row carries a user label, so no later lookup may rename it.
     */
    @Test
    fun aPlaceAddedInMapsIsStoredAndListedWithItsPin() = runTest {
        val proxy = stackProxy(this)
        val client = clientOf(proxy)
        val repo = repository(client, now = { 5_000L })

        val id = repo.addPlace("  Ponte Vecchio ", latitude = 43.7679, longitude = 11.2531)

        assertEquals("pin:437679000,112531000", id)
        val listed = repo.places().first().single()
        assertEquals("Ponte Vecchio", listed.name)
        assertEquals(43.7679, listed.location!!.latitude, 1e-7)
        assertEquals(11.2531, listed.location!!.longitude, 1e-7)
        assertEquals("Ponte Vecchio", repo.place(id!!)?.name)
        assertEquals(listOf(Triple("Ponte Vecchio", LabelSource.USER, 5_000L)), readLabels(client))

        // The same pin under the same name is the same place: nothing is written again.
        val later = repository(client, now = { 9_000L })
        assertEquals(id, later.addPlace("Ponte Vecchio", latitude = 43.7679, longitude = 11.2531))
        assertEquals(listOf(Triple("Ponte Vecchio", LabelSource.USER, 5_000L)), readLabels(client))
    }

    /**
     * Save is live before the map has been moved, so a second place can land on the spot of the
     * first. It must be a second place: writing it under the first one's id would rename that one
     * and show nothing for it.
     */
    @Test
    fun aSecondNameOnATakenSpotIsASecondPlace() = runTest {
        val proxy = stackProxy(this)
        val client = clientOf(proxy)
        val repo = repository(client, now = { 5_000L })

        val first = repo.addPlace("Ponte Vecchio", latitude = 43.7679, longitude = 11.2531)
        val second = repo.addPlace("Gelateria", latitude = 43.7679, longitude = 11.2531)
        val third = repo.addPlace("Kiosk", latitude = 43.7679, longitude = 11.2531)

        assertEquals("pin:437679000,112531000", first)
        assertEquals("pin:437679000,112531000#2", second)
        assertEquals("pin:437679000,112531000#3", third)
        assertEquals(
            setOf("Ponte Vecchio", "Gelateria", "Kiosk"),
            readLabels(client).map { it.first }.toSet(),
        )
        assertEquals("Ponte Vecchio", repo.place(first!!)?.name)
    }

    @Test
    fun nothingIsStoredForADraftThatCannotBeAPlace() = runTest {
        val proxy = stackProxy(this)
        val client = clientOf(proxy)
        val repo = repository(client)

        assertNull(repo.addPlace("   ", latitude = 43.77, longitude = 11.25))
        assertNull(repo.addPlace("Null Island", latitude = 0.0, longitude = 0.0))
        assertNull(repo.addPlace("Off the globe", latitude = 91.0, longitude = 11.25))
        assertTrue(repo.places().first().isEmpty())
    }

    /** Renaming keeps the pin: the row is written again whole, so a dropped field would move it. */
    @Test
    fun renamingAPlaceKeepsItsCoordinate() = runTest {
        val proxy = stackProxy(this)
        val client = clientOf(proxy)
        MapsPlaceSeeder(client, proxy.tContext).seed()
        val repo = repository(client)
        val before = repo.place("aurora")!!

        assertTrue(repo.renamePlace("aurora", " Aurora "))

        val after = repo.place("aurora")!!
        assertEquals("Aurora", after.name)
        assertEquals(before.location, after.location)
        assertEquals(MapsMockData.places.size, repo.places().first().size)

        assertFalse(repo.renamePlace("aurora", "  "))
        assertFalse(repo.renamePlace("no-such-place", "Somewhere"))
        assertEquals("Aurora", repo.place("aurora")?.name)
    }

    private fun repository(client: TenshuClient, now: () -> Long = { 1L }) = PlaceProjectionRepository(
        client,
        reach = mapsControlReachability(client, probeScope = null, controlHasRealm = app.tenshu.reachability.RealmProbe.None("test: no realm probe")),
        now = now,
    )

    /** `(label, labelSource, capturedAt ms)` for every stored place row. */
    private suspend fun readLabels(client: TenshuClient): List<Triple<String, String, Long>> =
        client.placeService.places
            .select { fields(SvcPlace.Fields.LABEL, SvcPlace.Fields.LABEL_SOURCE, SvcPlace.Fields.CAPTURED_AT) }
            .getAll()
            .fold(
                onSuccess = { rows ->
                    rows.toList().map { row: Entity<out SvcPlace> ->
                        Triple(
                            row.getFieldValue<TString>(SvcPlace.Fields.LABEL).get(),
                            row.getFieldValue<TString>(SvcPlace.Fields.LABEL_SOURCE).get(),
                            row.getFieldValue<UnixInstant>(SvcPlace.Fields.CAPTURED_AT).toEpochMilliseconds(),
                        )
                    }
                },
                onFailure = { error("reading PlaceService.places failed: ${it.schema.id}") },
            )

    /**
     * `PlaceRole` through the same stack: `recordPlaceRole` → proxy implementation → relation
     * maintainer → the `roles` relation read back over the client.
     *
     * This is the cheapest guard there is against a **missed registration** — the role's composite +
     * trait in the common module, its `type(...)` + `operation(...)` in the *client* module, the
     * factory dispatch branch and the service relation must all be present for one call to survive
     * the round trip, and each of them fails silently (or as an opaque `error/internal`) on its own.
     */
    @Test
    fun aPlaceRoleRoundTripsThroughTheServiceRelation() = runTest {
        val proxy = stackProxy(this)
        val client = clientOf(proxy)

        client.placeService.recordPlaceRole(
            PlaceRole.create(
                context = proxy.tContext,
                placeId = "home",
                role = PlaceRoles.HOME,
                roleSource = RoleSource.USER,
                decidedAt = UnixInstantDto(1_000L),
            ),
        ).orThrow("recordPlaceRole")

        assertEquals(
            listOf(Triple("home", PlaceRoles.HOME, RoleSource.USER)),
            readRoles(client),
        )

        // Content-addressed by placeId: re-recording upserts the one row rather than adding a
        // second — the same idempotence the places assertion above relies on.
        client.placeService.recordPlaceRole(
            PlaceRole.create(
                context = proxy.tContext,
                placeId = "home",
                role = PlaceRoles.WORK,
                roleSource = RoleSource.USER,
                decidedAt = UnixInstantDto(2_000L),
            ),
        ).orThrow("recordPlaceRole")

        assertEquals(
            listOf(Triple("home", PlaceRoles.WORK, RoleSource.USER)),
            readRoles(client),
        )
    }

    /** `(placeId, role, roleSource)` for every stored role row, read over the client. */
    private suspend fun readRoles(client: TenshuClient): List<Triple<String, String, String>> =
        client.placeService.roles
            .select {
                fields(
                    PlaceRole.Fields.PLACE_ID,
                    PlaceRole.Fields.ROLE,
                    PlaceRole.Fields.ROLE_SOURCE,
                )
            }
            .getAll()
            .fold(
                onSuccess = { rows ->
                    rows.toList().map { row: Entity<out PlaceRole> ->
                        Triple(
                            row.getFieldValue<TString>(PlaceRole.Fields.PLACE_ID).get(),
                            row.getFieldValue<TString>(PlaceRole.Fields.ROLE).get(),
                            row.getFieldValue<TString>(PlaceRole.Fields.ROLE_SOURCE).get(),
                        )
                    }
                },
                onFailure = { error("reading PlaceService.roles failed: ${it.schema.id}") },
            )

    // ── one in-process proxy hosting :place-service ──────────────────────────

    private fun stackProxy(scope: CoroutineScope): TestProxy {
        val registry = createCoreTestRegistry().apply {
            registerConfig(placeServiceCommonModule)
            registerConfig(placeServiceClientModule)
        }
        return TestProxy(
            schemaRegistry = registry,
            coroutineScope = scope,
            implementationFactoryOverride = { id, _ -> placeServiceProxyImplementationFactory(id) },
        ).also {
            it.sessionContext.initPlaceService(SemanticMergerRegistry())
        }
    }

    private fun clientOf(proxy: TestProxy): TenshuClient {
        val env = TenshuEnvironment(
            taskExecutor = proxy.localTaskExecutor,
            schemaRegistry = proxy.schemaRegistry,
            tContext = proxy.tContext,
            requestChainFactory = { ctx -> LocalRequestChain(proxy.localTaskExecutor, ctx) },
        )
        return DefaultTenshuClient(env)
    }
}
