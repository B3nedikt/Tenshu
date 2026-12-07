package app.tenshu.sdk.internal

import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.promise
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `core-session-proxy-context.md` SC1b: [WorkoutChanges] is one store-wide copy, on the runtime's
 * proxy registry and on no session's, so a workout saved through any context moves it once.
 */
@OptIn(DelicateCoroutinesApi::class)
class WorkoutChangesStoreWideTest {

    @Test
    fun theCounterIsOneCopyOnTheProxy() = GlobalScope.promise {
        JsRuntime.awaitReady()
        val context = JsRuntime.executionContext
        assertEquals(1, context.proxy.observerRegistry.snapshot().count { it === WorkoutChanges }, "on the proxy")
    }
}
