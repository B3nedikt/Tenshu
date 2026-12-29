package org.tenshu.core.common.proxy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.tenshu.core.StreamCallback
import org.tenshu.core.StreamElement
import org.tenshu.core.TError
import org.tenshu.core.asStreamInteractor
import org.tenshu.core.collection.list.flow
import org.tenshu.core.collection.list.stream
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.SyntheticTestData
import org.tenshu.core.common.initSyntheticService
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.implementationFactory
import org.tenshu.core.common.request.streamId
import org.tenshu.core.common.syntheticService
import org.tenshu.core.common.syntheticServiceModule
import org.tenshu.core.fold
import org.tenshu.core.security.BootstrapSyncCryptoManager
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * ⚠⚠ Two **identical** observations in one client session must be two streams
 * (`docs/tech-debt.md`, "Two identical observers in one session share a stream id").
 *
 * A stream's id used to be its callstack's hash, so every observer of one chain in a session got the
 * same id, and `DefaultInteractorProvider` handed them one shared interactor. Its reference count
 * counts **registered callbacks**, not the callers it handed the interactor to — so an observer that
 * had been handed the shared interactor but not yet registered on it, when the last registered one
 * left, registered on a closed interactor: no start, no element, no end, a read that stays silent for
 * good. That is the shape every per-device preference read takes in Photos: all of them observe the
 * one `deviceSettings` chain, and `DeviceIdentity.observe` cancels and re-subscribes each of them on
 * every sync-health cue, all at the same moment.
 *
 * Runs the real client stack over the real proxy in process (`InProcessProxy`: the same
 * `DefaultInteractorProvider`, `StreamRegistry` and `LocalClientConnection` as iOS route-1 and the web).
 */
class IdenticalObserversStreamIdTest {

    @Test
    fun twoObservationsOfOneChainHaveTheirOwnStreamIds() = withProxy { proxy ->
        val items = proxy.client.syntheticService.items
        assertNotEquals(
            items.stream().requestChain.streamId,
            items.stream().requestChain.streamId,
            "two observations of one chain share a stream id",
        )
        assertNotEquals(
            items.stream(signalOnly = true).requestChain.streamId,
            items.stream(signalOnly = true).requestChain.streamId,
            "two signal-only observations of one chain share a stream id",
        )
    }

    /**
     * Deterministic: the second observer is handed its interactor while the first is live, and the
     * first leaves before the second registers. The second must still be told about a write.
     */
    @Test
    fun theFirstObserverLeavingBeforeTheSecondRegistersDoesNotSilenceTheSecond() = withProxy { proxy ->
        val context = proxy.sessionContext
        context.saveData(SyntheticTestData.Factory.create(context.context, "alpha", 1))
        val items = proxy.client.syntheticService.items

        val first = items.stream().asStreamInteractor<SyntheticTestData>()
        val firstSeen = Recording()
        first.registerCallback(firstSeen)
        firstSeen.await("alpha")

        val second = items.stream().asStreamInteractor<SyntheticTestData>()
        first.endStream(firstSeen)
        val secondSeen = Recording()
        second.registerCallback(secondSeen)

        context.saveData(SyntheticTestData.Factory.create(context.context, "beta", 2))
        secondSeen.await("beta")
        assertTrue(
            "beta" in secondSeen.names,
            "the second observer of the chain went silent when the first left: started=${secondSeen.started}, " +
                "saw ${secondSeen.names}",
        )
        second.endStream(secondSeen)
    }

    /**
     * The production shape: several observers of one chain, each re-subscribed whenever a shared cue
     * ticks (`flatMapLatest`, as `DeviceIdentity.observe` does on every sync-health change). After the
     * storm, a write must reach every one of them.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun observersResubscribingTogetherAllHearTheNextWrite() = withProxy { proxy ->
        val context = proxy.sessionContext
        context.saveData(SyntheticTestData.Factory.create(context.context, "alpha", 1))
        val items = proxy.client.syntheticService.items
        val cue = MutableStateFlow(0)

        val latest = List(OBSERVERS) { MutableStateFlow<Set<String>>(emptySet()) }
        val jobs: List<Job> = latest.map { sink ->
            launch(Dispatchers.Default) {
                cue.flatMapLatest { items.flow() }.collect { result ->
                    sink.value = result.fold(onSuccess = { list -> list.toList().map { it.name.get() }.toSet() }, onFailure = { emptySet() })
                }
            }
        }
        try {
            for (round in 1..ROUNDS) {
                cue.value = round
                delay(STORM_PAUSE_MS)
            }
            context.saveData(SyntheticTestData.Factory.create(context.context, "beta", 2))
            withTimeoutOrNull(WAIT_MS) { while (latest.any { "beta" !in it.value }) delay(POLL_MS) }
            val deaf = latest.indices.filter { "beta" !in latest[it].value }
            assertTrue(deaf.isEmpty(), "observers $deaf of $OBSERVERS never heard the write: ${latest.map { it.value }}")
        } finally {
            jobs.forEach { it.cancel() }
        }
    }

    private class Recording : StreamCallback<SyntheticTestData> {
        @Volatile var started = false
        val names = CopyOnWriteArrayList<String>()

        override fun start(error: TError?) {
            started = true
        }

        override fun element(streamElement: StreamElement<SyntheticTestData>) {
            if (streamElement !is StreamElement.Value) return
            when (val payload: Any? = streamElement.payload) {
                is List<*> -> payload.forEach { (it as? SyntheticTestData)?.let { row -> names += row.name.get() } }
                is SyntheticTestData -> names += payload.name.get()
            }
        }

        override fun catchUp(elements: List<StreamElement<SyntheticTestData>>) = elements.forEach { element(it) }
        override fun end(error: TError?) {}

        suspend fun await(name: String) {
            withTimeoutOrNull(WAIT_MS) { while (name !in names) delay(POLL_MS) }
        }
    }

    private fun withProxy(block: suspend CoroutineScope.(InProcessProxy) -> Unit) = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val proxy = InProcessProxy(
                clientId = "identical-observers-client",
                serviceScope = scope,
                syncCryptoManager = BootstrapSyncCryptoManager(),
                operationImplementationFactory = OperationImplementationFactory { id -> implementationFactory(id) },
                schemaRegistryFactory = { tContextProvider ->
                    createDefaultSchemaRegistry(tContextProvider, extraConfigs = listOf(syntheticServiceModule))
                },
                processInitialization = { initSyntheticService() },
            )
            block(proxy)
        } finally {
            scope.cancel()
        }
    }

    private companion object {
        const val OBSERVERS = 4
        const val ROUNDS = 40
        const val STORM_PAUSE_MS = 5L
        const val WAIT_MS = 5_000L
        const val POLL_MS = 10L
    }
}
