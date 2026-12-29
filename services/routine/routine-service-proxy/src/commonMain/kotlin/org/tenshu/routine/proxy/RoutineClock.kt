package org.tenshu.routine.proxy

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.tenshu.core.Data
import org.tenshu.core.common.proxy.DataObserver
import org.tenshu.core.common.proxy.ObserverPhase
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.entity.DataId
import org.tenshu.hub.management.HubStatus
import org.tenshu.identity.Device
import org.tenshu.routine.Routine

/**
 * Makes this process run its routines on time (`routines-engine.md` RE-D5, *Startup*).
 *
 * ⚠⚠ The engine arms the next wake only from inside a wake, so something has to bring about the first one: the start of
 * the process, a routine that was saved here or on another device, a device that joined or was revoked.
 *
 * It also waits for the next firing itself. The armed schedule item is for the OS, which wakes a closed app; the
 * in-process schedule loop counts its own ticks instead of the time, and falls behind for as long as a laptop sleeps.
 *
 * ⚠ It only decides when to look. Whether something is run, and whether another device has to be heard from first, is the
 * engine's, because the OS wakes that one without asking here.
 */
internal class RoutineClock(
    sessionContext: SessionContext,
    private val nowEpochMs: () -> Long,
    private val thisDeviceId: () -> String?,
    lastSyncedAtEpochMs: () -> Long?,
    implementationFactory: OperationImplementationFactory,
) : DataObserver {

    private val engine = RoutineEngineFactory.create(
        sessionContext = sessionContext,
        implementationFactory = implementationFactory,
        nowEpochMs = nowEpochMs,
        thisDeviceId = thisDeviceId,
        roster = RoutineEngineFactory.realmRoster(sessionContext, thisDeviceId),
        hostsDeviceBridge = false,
        lastSyncedAtEpochMs = lastSyncedAtEpochMs,
    )
    private val changed = Channel<Unit>(Channel.CONFLATED)
    private val knownHubs = MutableStateFlow(emptySet<String>())

    override fun onDataSaved(data: Data, origin: WriteOrigin) {
        when (data) {
            is Routine, is Device -> changed.trySend(Unit)
            // ⚠ A hub writes its status every few minutes; only that there is one decides who runs a routine.
            is HubStatus -> data.deviceId.get().let { hub ->
                if (hub !in knownHubs.value) {
                    knownHubs.update { it + hub }
                    changed.trySend(Unit)
                }
            }
        }
    }

    override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) {
        if (dataId is DataId.StringDataId && dataId.type.get() in setOf(Routine.ID, Device.ID)) changed.trySend(Unit)
    }

    suspend fun run() {
        var me: String? = null
        var lookAt: Long? = nowEpochMs()
        while (true) {
            val before = nowEpochMs()
            val longest = if (me == null) WHO_AM_I_MS else MAX_WAIT_MS
            val waitMs = (lookAt?.minus(before) ?: longest).coerceIn(0, longest)
            val rowsChanged = withTimeoutOrNull(waitMs) { changed.receive() } != null
            val now = nowEpochMs()
            // ⚠ After a sleep, or when the clock was set, an instant worked out before says nothing any more.
            val clockJumped = now < before || now - before > waitMs + SLEPT_MS
            // ⚠ The id is not known at once after a start.
            val meNow = attempt { thisDeviceId() }.getOrNull()
            if (rowsChanged || clockJumped || meNow != me || lookAt != null && lookAt <= now) lookAt = look(now)
            me = meNow
        }
    }

    /** Runs what is due and answers when to look again. */
    private suspend fun look(now: Long): Long? {
        val again = attempt {
            val waits = engine.evaluateDue().any { it is FiringResult.AwaitingSync }
            val next = engine.nextLookAt
            if (waits) minOf(now + RETRY_MS, next ?: Long.MAX_VALUE) else next
        }
        // ⚠ A store that was busy for a second must not cost the day's routine, or all that follow.
        return again.getOrElse { now + RETRY_MS }
    }

    private suspend fun <T> attempt(block: () -> T): Result<T> = runCatching(block).onFailure {
        currentCoroutineContext().ensureActive()
        println("tenshu-routines: ${it::class.simpleName} while looking for due routines")
    }

    private companion object {
        /** ⚠ Waiting for hours at once would miss that the clock was set, or that the machine slept. */
        const val MAX_WAIT_MS = 60_000L
        const val SLEPT_MS = 30_000L

        /** How soon to ask again for a sync, or after a failure. */
        const val RETRY_MS = 10_000L

        /** How soon to ask again who this device is: a phone with the recovery phrase works it out for seconds. */
        const val WHO_AM_I_MS = 2_000L
    }
}

/**
 * Runs this device's routines for as long as the proxy lives, once however many sessions ask. ⚠⚠ Only where
 * `RoutineExecution.EXECUTES` is wired, and without it no timed routine ever fires there.
 */
fun SessionContext.startRoutineClock(
    implementationFactory: OperationImplementationFactory,
    nowEpochMs: () -> Long,
    thisDeviceId: () -> String?,
    lastSyncedAtEpochMs: () -> Long?,
) {
    val store = proxy
    var built: RoutineClock? = null
    val installed = store.observerRegistry.addIfAbsent(
        phase = ObserverPhase.POLICY,
        present = { it is RoutineClock },
        create = { RoutineClock(store.caller, nowEpochMs, thisDeviceId, lastSyncedAtEpochMs, implementationFactory).also { built = it } },
    )
    if (installed === built) store.scope.launch { (installed as RoutineClock).run() }
}
