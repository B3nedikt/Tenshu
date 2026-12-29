package app.tenshu.home.ui.screens

import app.tenshu.home.data.AutomationsRepository
import app.tenshu.home.data.MockAutomationsRepository
import app.tenshu.home.data.MockHomeActivityRepository
import app.tenshu.home.data.MockHomeDevicesRepository
import app.tenshu.home.data.notConnectedHomeRepositories
import app.tenshu.home.model.Action
import app.tenshu.home.model.Automation
import app.tenshu.home.model.ActivityKind
import app.tenshu.home.model.SunEvent
import app.tenshu.home.model.Trigger
import app.tenshu.home.ui.screens.activity.ActivityViewModel
import app.tenshu.home.ui.screens.automations.AutomationEditorViewModel
import app.tenshu.home.ui.screens.automations.AutomationsViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.tenshu.viewmodel.test.vmTest

@OptIn(ExperimentalCoroutinesApi::class)
class AutomationViewModelsTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun activity_filterNarrowsAndTogglesBackToAll() = vmTest { vms ->
        val vm = vms.own(ActivityViewModel(MockHomeActivityRepository()))
        val all = vm.uiState.value.filteredEvents
        assertTrue(all.isNotEmpty())

        vm.toggleFilter(ActivityKind.Voice)
        val voiceOnly = vm.uiState.value.filteredEvents
        assertTrue(voiceOnly.isNotEmpty())
        assertTrue(voiceOnly.all { it.kind == ActivityKind.Voice })

        vm.toggleFilter(ActivityKind.Voice)
        assertEquals(all, vm.uiState.value.filteredEvents)
    }

    @Test
    fun activity_eventsArriveNewestFirst() = vmTest { vms ->
        val vm = vms.own(ActivityViewModel(MockHomeActivityRepository()))
        val events = vm.uiState.value.events
        assertEquals(events.sortedByDescending { it.at }, events)
    }

    @Test
    fun automations_toggleAndRemoveRoundTrip() = vmTest { vms ->
        val vm = vms.own(AutomationsViewModel(MockAutomationsRepository(), MockHomeDevicesRepository()))
        val target = vm.uiState.value.automations.first { it.enabled }

        vm.setEnabled(target.id, false)
        assertFalse(vm.uiState.value.automations.first { it.id == target.id }.enabled)

        vm.removeAutomation(target.id)
        assertTrue(vm.uiState.value.automations.none { it.id == target.id })

        // Device names resolve for row summaries.
        assertEquals("Sofa lamp", vm.deviceName("device-lamp-sofa"))
    }

    @Test
    fun editor_createRequiresNameTriggerAndAction() = vmTest { vms ->
        val repository = MockAutomationsRepository()
        val vm = vms.own(AutomationEditorViewModel(repository, MockHomeDevicesRepository(), automationId = null))
        assertFalse(vm.uiState.value.canSave)

        vm.setName("Evening wind-down")
        vm.setTrigger(Trigger.Sun(SunEvent.Sunset, offsetMinutes = -30))
        assertFalse(vm.uiState.value.canSave)

        vm.addAction(Action.DeviceCommand(deviceId = "device-lamp-sofa", turnOn = true))
        assertTrue(vm.uiState.value.canSave)

        val before = repository.automations().first().size
        vm.save()
        assertTrue(vm.uiState.value.saved)
        val after = repository.automations().first()
        assertEquals(before + 1, after.size)
        assertEquals("Evening wind-down", after.last().name)
        assertTrue(after.last().enabled)
    }

    @Test
    fun editor_editPrefillsAndUpdatesInPlace() = vmTest { vms ->
        val repository = MockAutomationsRepository()
        val existing = repository.automations().first().first { it.id == "automation-night" }
        val vm = vms.own(AutomationEditorViewModel(repository, MockHomeDevicesRepository(), automationId = existing.id))

        assertEquals(existing.name, vm.uiState.value.name)
        assertEquals(existing.trigger, vm.uiState.value.trigger)
        // The RunAutomation picker excludes the automation being edited.
        assertTrue(vm.uiState.value.otherAutomations.none { it.id == existing.id })

        vm.setName("Lights out early")
        vm.save()

        val after = repository.automations().first()
        val updated = after.first { it.id == existing.id }
        assertEquals("Lights out early", updated.name)
        // Enabled + lastRunAt survive an edit.
        assertEquals(existing.enabled, updated.enabled)
        assertEquals(existing.lastRunAt, updated.lastRunAt)
        assertEquals(after.map { it.id }, repository.automations().first().map { it.id })
    }

    /**
     * ⚠ A refused write reaches the screen as state. Uncaught, it would leave `viewModelScope` and
     * end the process on iOS. Paired with the round trip above over a repository that accepts.
     */
    @Test
    fun automations_aRefusedSwitchOrDeleteIsReported_notThrown() = vmTest { vms ->
        val vm = vms.own(AutomationsViewModel(notConnectedHomeRepositories().automations, MockHomeDevicesRepository()))
        assertFalse(vm.uiState.value.writeFailed)

        vm.setEnabled("r1", false)
        assertTrue(vm.uiState.value.writeFailed)

        vm.dismissWriteFailure()
        assertFalse(vm.uiState.value.writeFailed)

        vm.removeAutomation("r1")
        assertTrue(vm.uiState.value.writeFailed)
    }

    @Test
    fun editor_aRefusedSaveKeepsTheDraftAndSaysSo() = vmTest { vms ->
        val vm = vms.own(
            AutomationEditorViewModel(
                notConnectedHomeRepositories().automations,
                MockHomeDevicesRepository(),
                automationId = null,
            ),
        )
        vm.setName("Evening")
        vm.setTrigger(Trigger.Schedule(22 * 60))
        vm.addAction(Action.DeviceCommand(deviceId = "device-lamp-sofa", turnOn = true))

        vm.save()

        assertTrue(vm.uiState.value.saveFailed)
        assertFalse(vm.uiState.value.saved)
        assertEquals("Evening", vm.uiState.value.name)

        vm.dismissSaveFailure()
        assertFalse(vm.uiState.value.saveFailed)
        assertTrue(vm.uiState.value.canSave, "a refused save can be tried again")
    }

    /** A repository whose list arrives late and whose writes can be held open. */
    private class LateAutomations(private val gate: CompletableDeferred<Unit>? = null) : AutomationsRepository {
        val rows = MutableStateFlow<List<Automation>>(emptyList())
        val added = mutableListOf<Automation>()
        val updated = mutableListOf<Automation>()

        override fun automations(): Flow<List<Automation>> = rows

        override suspend fun addAutomation(automation: Automation): String {
            gate?.await()
            added += automation
            return "new"
        }

        override suspend fun updateAutomation(automation: Automation) {
            updated += automation
        }

        override suspend fun removeAutomation(automationId: String) = Unit

        override suspend fun setEnabled(automationId: String, enabled: Boolean) = Unit
    }

    private fun stored() = Automation(
        id = "r1",
        name = "Evening",
        enabled = false,
        trigger = Trigger.Schedule(22 * 60),
        conditions = emptyList(),
        actions = listOf(Action.DeviceCommand("device-lamp-sofa", true)),
        lastRunAt = null,
    )

    /**
     * ⚠⚠ An edit whose row has not arrived yet cannot be saved, and once it arrives it is an
     * UPDATE of that row. Sampling the first (empty) emission made it a blank draft that saved as
     * a second automation.
     */
    @Test
    fun editor_anEditWaitsForItsRow_andNeverSavesAsNew() = vmTest { vms ->
        val repository = LateAutomations()
        val vm = vms.own(AutomationEditorViewModel(repository, MockHomeDevicesRepository(), automationId = "r1"))

        // What a user could do with the blank sheet: fill it in and tap Save.
        vm.setName("Typed too early")
        vm.setTrigger(Trigger.Schedule(8 * 60))
        vm.addAction(Action.DeviceCommand("device-lamp-sofa", false))
        assertFalse(vm.uiState.value.canSave)
        vm.save()
        assertTrue(repository.added.isEmpty())

        repository.rows.value = listOf(stored())
        assertTrue(vm.uiState.value.ready)
        assertEquals("Evening", vm.uiState.value.name)

        vm.setName("Late evening")
        // A later emission of the same list keeps what was typed after the prefill.
        repository.rows.value = listOf(stored(), stored().copy(id = "r2", name = "Other"))
        assertEquals("Late evening", vm.uiState.value.name)
        assertEquals(listOf("Other"), vm.uiState.value.otherAutomations.map { it.name })

        vm.save()
        assertTrue(repository.added.isEmpty(), "an edit never adds")
        assertEquals(listOf("r1" to "Late evening"), repository.updated.map { it.id to it.name })
        assertFalse(repository.updated.single().enabled, "the stored enabled flag survives")
    }

    /** ⚠ A second tap while the first save is still writing must not write a second automation. */
    @Test
    fun editor_aSecondSaveWhileTheFirstIsWritingIsIgnored() = vmTest { vms ->
        val gate = CompletableDeferred<Unit>()
        val repository = LateAutomations(gate)
        val vm = vms.own(AutomationEditorViewModel(repository, MockHomeDevicesRepository(), automationId = null))
        vm.setName("Evening")
        vm.setTrigger(Trigger.Schedule(22 * 60))
        vm.addAction(Action.DeviceCommand("device-lamp-sofa", true))

        vm.save()
        assertFalse(vm.uiState.value.canSave, "a save under way turns Save off")
        vm.save()
        gate.complete(Unit)

        assertTrue(vm.uiState.value.saved)
        assertEquals(1, repository.added.size)
    }
}
