package org.tenshu.sdk.ios

import app.tenshu.home.model.Action as HomeAction
import app.tenshu.home.model.Automation
import app.tenshu.home.model.Trigger as HomeTrigger
import app.tenshu.home.data.MockHomeDevicesRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.routine.client.routineService
import org.tenshu.routine.client.save
import org.tenshu.routine.common.program.Action
import org.tenshu.routine.common.program.JsonRoutineProgramCodec
import org.tenshu.routine.common.program.RoutineProgram
import org.tenshu.routine.common.program.Trigger
import org.tenshu.viewmodel.test.OwnedViewModels
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The route-1 in-process Home runtime assembles the FULL production proxy graph in this process
 * and serves Home's reads over a replica directory — the Home twin of [ContactsLocalRuntimeTest].
 *
 * It pins that the iOS proxy graph hosts `:home-device-service`, `:hub-management-service` and
 * `:routine-service`, so a route-1 Home needs no service wiring of its own.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeLocalRuntimeTest {

    /** Stops the graphs this class assembled (`TestGraphs`, `docs/testing-flakes.md`). */
    @AfterTest
    fun stopTestGraphs() = TestGraphs.stopAll()

    private fun assemble() = HomeLocalRuntime.assemble(
        replicaDirectory = NSTemporaryDirectory() + "home-local-runtime-test-" + Random.nextLong().toString(16),
        secureStorage = InMemorySecureStorageDelegate(),
    )

    @Test
    fun theRuntimeReachesTheInProcessHomeDeviceService() = runBlocking {
        // ⚠ Emptiness alone proves nothing — an unwired service folds to the same empty list
        // (`emptyOnUnreachable`). The reachability probe is a `homeDevices` read that must come
        // back `Success`. ⚠⚠ Wait for it: `null` is "not yet known".
        val assembly = assemble()
        val reachable = withTimeout(30_000) { assembly.reachability.state.first { it == true } }
        assertEquals(true, reachable)
    }

    @Test
    fun aFreshReplicaHasNoDevicesNoAutomationsAndNoActivity() = runBlocking {
        val home = assemble().repositories
        assertTrue(home.devices.devices().first().isEmpty(), "no hub and no bridged devices: no tiles")
        assertTrue(home.automations.automations().first().isEmpty())
        assertTrue(home.activity.events().first().isEmpty())
    }

    /**
     * The read path end to end, over a row written through the **raw client** — so the listing is
     * proved separately from the repository's own writes below.
     */
    @Test
    fun aRoutineOnTheReplicaIsListed() = runBlocking {
        val assembly = assemble()
        val encoded = JsonRoutineProgramCodec().encode(
            RoutineProgram(
                trigger = Trigger.TimeOfDay(22 * 60),
                actions = listOf(Action.SetPower("lamp-1", true)),
            ),
        )
        assembly.tenshuClient.routineService.save(
            routineId = "evening",
            name = "Evening",
            timeZoneId = "Europe/Berlin",
            programJson = encoded.programJson,
            programVersion = encoded.programVersion,
        )

        val automations = assembly.repositories.automations
        // ⚠ Wait for the row rather than sampling the first frame (the subscribe-window race
        // `ContactsLocalRuntimeTest` records).
        val listed = withTimeout(30_000) { automations.automations().first { it.isNotEmpty() } }
        assertEquals(listOf("Evening"), listed.map { it.name })
        assertTrue(listed.single().enabled)
    }

    /**
     * What the iPhone's Automations tab does, through the repository the surface gets: create,
     * edit, switch off and delete, each read back from the replica.
     */
    @Test
    fun anAutomationIsCreatedEditedSwitchedOffAndDeleted() = runBlocking {
        val automations = assemble().repositories.automations
        val draft = Automation(
            id = "",
            name = "Evening",
            enabled = true,
            trigger = HomeTrigger.Schedule(22 * 60),
            conditions = emptyList(),
            actions = listOf(HomeAction.DeviceCommand("lamp-1", true)),
            lastRunAt = null,
        )

        val id = automations.addAutomation(draft)
        val created = withTimeout(30_000) { automations.automations().first { it.isNotEmpty() } }.single()
        assertEquals(id, created.id)
        assertEquals("Evening", created.name)
        assertEquals(HomeTrigger.Schedule(22 * 60), created.trigger)
        assertEquals(listOf<HomeAction>(HomeAction.DeviceCommand("lamp-1", true)), created.actions)

        automations.updateAutomation(created.copy(name = "Late evening", trigger = HomeTrigger.Schedule(23 * 60)))
        val edited = withTimeout(30_000) {
            automations.automations().first { rows -> rows.singleOrNull()?.name == "Late evening" }
        }.single()
        assertEquals(HomeTrigger.Schedule(23 * 60), edited.trigger)
        assertTrue(edited.enabled, "an edit does not switch the automation off")

        automations.setEnabled(id, false)
        withTimeout(30_000) { automations.automations().first { rows -> rows.singleOrNull()?.enabled == false } }

        automations.removeAutomation(id)
        withTimeout(30_000) { automations.automations().first { it.isEmpty() } }
        Unit
    }

    /** ⚠ An action nothing can run is refused at save, and nothing is written. */
    @Test
    fun anAutomationTheEngineCannotRunIsRefused_andNothingIsStored() = runBlocking {
        val automations = assemble().repositories.automations
        assertFailsWith<IllegalArgumentException> {
            automations.addAutomation(
                Automation(
                    id = "",
                    name = "Tell me",
                    enabled = true,
                    trigger = HomeTrigger.Schedule(8 * 60),
                    conditions = emptyList(),
                    actions = listOf(HomeAction.Notify("Good morning")),
                    lastRunAt = null,
                ),
            )
        }
        // ⚠ Not `first().isEmpty()`: the listing lags a write, so an empty first frame would pass
        // even if the refused row had been stored. A later, accepted write is the marker: once it
        // is listed, it must be listed alone.
        automations.addAutomation(
            Automation(
                id = "",
                name = "Evening",
                enabled = true,
                trigger = HomeTrigger.Schedule(22 * 60),
                conditions = emptyList(),
                actions = listOf(HomeAction.DeviceCommand("lamp-1", true)),
                lastRunAt = null,
            ),
        )
        val listed = withTimeout(30_000) { automations.automations().first { it.isNotEmpty() } }
        assertEquals(listOf("Evening"), listed.map { it.name })
    }

    @Test
    fun theSurfaceDefaultIsNotConnected_neverTheMockHousehold() = runBlocking {
        HomeSurface.installNotConnected()
        assertEquals(
            false,
            HomeSurface.controlReachable().first(),
            "not-connected is a KNOWN state — null would mean 'still deciding'",
        )

        // ⚠ `viewModelScope` is `Main.immediate` and `runBlocking` owns the main thread here, so
        // without a live Main the collection would never run and `loaded` would stay false.
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val owned = OwnedViewModels()
        try {
            val devices = owned.own(HomeSurface.devicesViewModel())
            val state = withTimeout(30_000) { devices.uiState.first { it.loaded } }
            assertTrue(state.devices.isEmpty(), "an unprovisioned Home shows no devices: ${state.devices}")
            assertTrue(state.controls.isEmpty())

            val automations = owned.own(HomeSurface.automationsViewModel())
            assertTrue(withTimeout(30_000) { automations.uiState.first { it.loaded } }.automations.isEmpty())

            val activity = owned.own(HomeSurface.activityViewModel())
            assertTrue(withTimeout(30_000) { activity.uiState.first { it.loaded } }.events.isEmpty())
        } finally {
            // ⚠ Joined BEFORE `Main` is reset (`docs/testing.md` §11): a model still collecting
            // when it is swapped resumes onto the main queue this binary never drains.
            owned.closeAll()
            Dispatchers.resetMain()
        }
        owned.assertNothingActive()

        // The pairing case: the mock household is NOT empty, so the assertions above would fail
        // if the surface defaulted to it.
        assertTrue(MockHomeDevicesRepository().devices().first().isNotEmpty())
    }

    @Test
    fun installingARuntimeSwapsTheSurface_andTeardownRestoresIt() = runBlocking {
        HomeSurface.installNotConnected()
        val assembly = assemble()
        HomeSurface.install(assembly.repositories, assembly.reachability.state)
        assertEquals(
            true,
            withTimeout(30_000) { HomeSurface.controlReachable().first { it == true } },
            "installing a runtime makes the surface reachable",
        )

        HomeSurface.installNotConnected()
        assertEquals(false, HomeSurface.controlReachable().first())
    }
}
