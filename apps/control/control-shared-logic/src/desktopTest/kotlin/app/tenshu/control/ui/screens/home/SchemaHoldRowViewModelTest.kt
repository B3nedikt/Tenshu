package app.tenshu.control.ui.screens.home

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.tenshu.viewmodel.test.vmTest
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Control's passive "waiting for a Control update" row shows iff a service is held and the
 * device is not fenced: never for "not yet known", and never beside the fence banner.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SchemaHoldRowViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(testDispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private val held = listOf("tenshu/photos/service")

    @Test
    fun visible_whenAServiceIsHeld() = vmTest { vms ->
        val vm = vms.own(SchemaHoldRowViewModel(MutableStateFlow(held), MutableStateFlow(emptyList())))
        advanceUntilIdle()
        assertTrue(vm.visible.value)
    }

    @Test
    fun hidden_whenUnknownOrNothingIsHeld() = vmTest { vms ->
        val unknown = vms.own(SchemaHoldRowViewModel(MutableStateFlow(null), MutableStateFlow(emptyList())))
        val none = vms.own(SchemaHoldRowViewModel(MutableStateFlow(emptyList()), MutableStateFlow(emptyList())))
        advanceUntilIdle()
        assertFalse(unknown.visible.value)
        assertFalse(none.visible.value)
    }

    /** The fence verdict may not have arrived yet; the hold is true either way. */
    @Test
    fun visible_whileTheFenceIsStillUnknown() = vmTest { vms ->
        val vm = vms.own(SchemaHoldRowViewModel(MutableStateFlow(held), MutableStateFlow(null)))
        advanceUntilIdle()
        assertTrue(vm.visible.value)
    }

    @Test
    fun aFenceOutranksIt_andItFollowsBothWays() = vmTest { vms ->
        val hold = MutableStateFlow<List<String>?>(held)
        val fence = MutableStateFlow<List<String>?>(listOf("tenshu/sync/service"))
        val vm = vms.own(SchemaHoldRowViewModel(hold, fence))
        advanceUntilIdle()
        assertFalse(vm.visible.value, "the fence banner already says nothing is arriving")

        fence.value = emptyList()
        advanceUntilIdle()
        assertTrue(vm.visible.value)

        hold.value = emptyList()
        advanceUntilIdle()
        assertFalse(vm.visible.value, "the update landed and the replay emptied the hold")
    }
}
