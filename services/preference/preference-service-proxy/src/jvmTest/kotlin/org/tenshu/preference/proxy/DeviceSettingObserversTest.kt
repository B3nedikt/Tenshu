package org.tenshu.preference.proxy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.tenshu.core.TResult
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.LocalTaskExecutor
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.preference.BooleanAdapter
import org.tenshu.preference.Preference
import org.tenshu.preference.PreferenceScope
import org.tenshu.preference.PreferenceService
import org.tenshu.preference.client.readForDevice
import org.tenshu.preference.client.setForDevice
import org.tenshu.preference.test.createPreferenceProxy
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * ⚠⚠ Every per-device preference read observes the **one** `deviceSettings` chain, so a screen's
 * switches are several identical observers in one session — and Photos' `DeviceIdentity.observe`
 * re-subscribes each of them (`flatMapLatest`) on every sync-health cue, all at the same moment.
 * While a stream's id was its callstack's hash they shared one stream, and an observer that rejoined
 * it just as the last registered one left was handed a closed stream and heard nothing again: the
 * places map's *Load it online* switch was written, read back true in Control's store, and never
 * reached the running app (`docs/tech-debt.md`, "Two identical observers in one session share a
 * stream id"; `IdenticalObserversStreamIdTest` in `:core-common` pins the mechanism).
 */
class DeviceSettingObserversTest {

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun switchesResubscribedTogetherAllHearTheirNextWrite() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val service = environmentFor(createPreferenceProxy(scope)).getService<PreferenceService>(PreferenceService.ID)
            val switches = List(SWITCHES) { i ->
                Preference(id = "test.switch$i", scope = PreferenceScope.DEVICE, default = false, adapter = BooleanAdapter)
            }
            val cue = MutableStateFlow(0)
            val seen = switches.map { MutableStateFlow(false) }
            switches.forEachIndexed { i, pref ->
                scope.launch { cue.flatMapLatest { service.readForDevice(pref, DEVICE) }.collect { seen[i].value = it } }
            }

            for (round in 1..ROUNDS) {
                cue.value = round
                delay(STORM_PAUSE_MS)
            }
            switches.forEach { pref ->
                val write = service.setForDevice(pref, true, DEVICE)
                assertTrue(write is TResult.Success<*>, "the write was refused: $write")
            }

            withTimeoutOrNull(WAIT_MS) { while (seen.any { !it.value }) delay(POLL_MS) }
            val deaf = seen.indices.filter { !seen[it].value }
            assertTrue(deaf.isEmpty(), "switches $deaf of $SWITCHES were stored and never observed")
        } finally {
            scope.cancel()
        }
    }

    private fun environmentFor(proxy: TestProxy): TenshuEnvironment {
        val executor = LocalTaskExecutor(proxy.sessionContext)
        return TenshuEnvironment(
            taskExecutor = executor,
            schemaRegistry = proxy.schemaRegistry,
            requestChainFactory = { ctx -> LocalRequestChain(executor, ctx) },
            tContext = proxy.tContext,
        )
    }

    private companion object {
        const val DEVICE = "device-A"
        const val SWITCHES = 4
        const val ROUNDS = 40
        const val STORM_PAUSE_MS = 5L
        const val WAIT_MS = 5_000L
        const val POLL_MS = 10L
    }
}
