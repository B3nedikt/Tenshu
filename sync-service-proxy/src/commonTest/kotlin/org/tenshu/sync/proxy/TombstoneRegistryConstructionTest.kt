package org.tenshu.sync.proxy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.tenshu.core.common.SyntheticTestData
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.proxy.Database
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * ⚠⚠ The registry is store-wide: the moment it is on the proxy's registry, a save through ANY
 * session dispatches to it, on whatever thread that session runs. So it must be whole before it
 * registers. Registering half-built, an app's save could reach maps not yet initialised, throw out
 * of dispatch after its row was written, and so skip that session's `SyncObserver`: the row would
 * never be emitted.
 *
 * Deterministic here: the store saves once, on the constructing thread, as soon as the
 * registration's transaction closes, which is the earliest any other session could.
 */
class TombstoneRegistryConstructionTest {

    @Test
    fun aSaveDispatchedTheMomentTheRegistryRegisters_findsItWhole() {
        val proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry())
            .also { it.schemaRegistry.registerConfig(syncServiceCommonModule) }
        val registry = proxy.clientRegistry
        val scope = CoroutineScope(Job())
        lateinit var context: ExecutionContext
        var saveOnNextTransactionEnd = false
        val store = object : Database by proxy.database {
            override fun <R> transaction(block: () -> R): R {
                val result = proxy.database.transaction(block)
                if (saveOnNextTransactionEnd) {
                    saveOnNextTransactionEnd = false
                    context.saveData(SyntheticTestData.Factory.create(proxy.tContext, "saved-while-registering", 1))
                }
                return result
            }
        }
        context = ExecutionContext(
            context = registry.baseContext,
            database = store,
            traitResolver = registry.traitResolver,
            implementationFactory = registry.implementationFactory,
            clientConnection = registry.proxy.caller.clientConnection,
            pureOperationRunner = registry.pureOperationRunner,
            materializer = registry.materializer,
            sessionScope = scope,
        )
        try {
            saveOnNextTransactionEnd = true
            // `wireIdFor` names nothing, as with a locked realm: the save takes the unnamed-save path.
            val tombstones = TombstoneRegistry(context, wireIdFor = { null })

            assertTrue(!saveOnNextTransactionEnd, "the fixture never saved during construction")
            assertTrue(context.proxy.observerRegistry.any { it === tombstones }, "the registry is not on the proxy")
        } finally {
            scope.cancel()
        }
    }
}
