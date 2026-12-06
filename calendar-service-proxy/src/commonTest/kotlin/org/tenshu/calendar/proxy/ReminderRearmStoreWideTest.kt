package org.tenshu.calendar.proxy

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.calendar.Calendar
import org.tenshu.calendar.DeliverDueReminders
import org.tenshu.calendar.proxy.impl.ReminderRearmObserver
import org.tenshu.calendar.test.createCalendarTestRegistry
import org.tenshu.core.Data
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.common.storeWideCopiesOf
import org.tenshu.core.entity.DataId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * `core-session-proxy-context.md` SC1b: the reminder re-arm is one store-wide copy on the proxy, so a
 * calendar change through any session or the proxy caller re-plans once, on the proxy caller.
 */
class ReminderRearmStoreWideTest {

    /** Stands in for `DeliverDueReminders`: counts plans and remembers what they ran on. */
    private class Plans : SyncOperationImplementation {
        val ranOn = mutableListOf<ExecutionContext>()

        @Suppress("UNCHECKED_CAST")
        override fun <T : Data?> execute(
            executionContext: ExecutionContext,
            operationContext: OperationContext?,
            implementationFactory: OperationImplementationFactory,
            caller: Any?,
            params: Map<String, Data>?,
        ): T {
            ranOn += executionContext
            return null as T
        }
    }

    private val plans = Plans()
    private val factory = OperationImplementationFactory { id -> plans.takeIf { id == DeliverDueReminders.ID } }

    private fun TestScope.twoSessions(): Pair<TestProxy, List<ExecutionContext>> {
        val proxy = TestProxy(schemaRegistry = createCalendarTestRegistry(), coroutineScope = backgroundScope)
        val sessions = listOf("app.calendar", "app.control").map { clientId ->
            proxy.clientRegistry.getExecutionContext(clientId).also { it.initCalendarService(implementationFactory = factory) }
        }
        return proxy to sessions
    }

    @Test
    fun theRearmIsOneCopyOnTheProxy() = runTest {
        val (proxy, sessions) = twoSessions()
        val store = proxy.clientRegistry.proxy
        assertEquals(listOf("proxy"), storeWideCopiesOf(store, sessions + store.caller) { it is ReminderRearmObserver })
    }

    /**
     * Three changes through three contexts inside one debounce window: the first plan, then one for
     * the rest. One loop drains the one conflated channel; a second loop on it (each session that
     * installs starting the one copy again) would plan a third time.
     */
    @Test
    fun aBurstThroughSeveralSessionsIsDebouncedByOneLoop() = runTest {
        val (proxy, sessions) = twoSessions()
        val contexts = sessions + proxy.clientRegistry.proxy.caller
        contexts.forEachIndexed { i, context ->
            context.deleteData(DataId.StringDataId.create(context.context, Calendar.ID, "c$i"), WriteOrigin.SYNC_INGEST)
            advanceTimeBy(50)
            runCurrent()
        }
        advanceTimeBy(2_000)
        runCurrent()

        assertEquals(2, plans.ranOn.size)
    }

    /** An ingested calendar delete, through the proxy caller, re-plans once, and the plan runs as no app. */
    @Test
    fun aCalendarChangeThroughTheProxyCaller_plansOnceOnTheProxyCaller() = runTest {
        val (proxy, _) = twoSessions()
        val caller = proxy.clientRegistry.proxy.caller
        caller.deleteData(DataId.StringDataId.create(caller.context, Calendar.ID, "work"), WriteOrigin.SYNC_INGEST)

        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(1, plans.ranOn.size)
        assertSame(caller, plans.ranOn.single())
    }
}
