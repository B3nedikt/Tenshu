package app.tenshu.hub

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import org.tenshu.core.TResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tenshu.core.TString
import org.tenshu.core.collection.list.flow
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.ClientRegistry
import org.tenshu.core.entity.DataId
import org.tenshu.core.toTString
import org.tenshu.home.device.DeviceCommand
import org.tenshu.home.device.DeviceState
import org.tenshu.home.device.HomeDevice
import org.tenshu.home.device.client.homeDeviceService

/** How long after an unconfirmed outcome the device's report still passes the rate limit. */
private const val LATE_CONFIRMATION_MS = 30_000L

/**
 * The hub side of `HomeDeviceService` (`home-device-service.md` HD-D1/HD-D6)
 * — [HubManagementAgent]'s shape generalised over a pluggable [DeviceBridge]:
 *
 *  - *Inventory*: publishes one [HomeDevice] row per bridged device.
 *    Change-gated on the **hub-authored** fields only (kind, manufacturer,
 *    model, capabilities, bridge id): a re-announce that changed nothing
 *    writes nothing, and a re-publish preserves the user-editable
 *    `name`/`room` from the existing row — so a user rename is never
 *    clobbered by state chatter (the two authors touch disjoint fields, and
 *    the hub only writes this row when identity actually changed).
 *  - *State*: publishes [DeviceState] rows through [DeviceStatePublishGate]
 *    — quantised change-gate + per-device minimum publish interval, so a
 *    drifting sensor cannot flood the realm with sync blocks. A change
 *    suppressed by the interval is remembered and flushed when the interval
 *    expires (never lost).
 *  - *Commands*: consumes [DeviceCommand] rows **at most once** — consumed
 *    ids persist in a durable [ConsumedCommandJournal] written *before*
 *    execution, and the [HubCommandGate] decision table is reused with the
 *    tight [DeviceCommand.STALE_WINDOW_MS] (2 min, HD-D7: physical actuation
 *    — a backlog-replayed toggle must never fire hours later). Outcomes ride
 *    the device's [DeviceState] row.
 */
class DeviceBridgeHost(
    private val runtime: HubRuntime,
    private val bridge: DeviceBridge,
    journalFile: File = File(runtime.dataRoot, "consumed-device-commands.log"),
    private val publishGate: DeviceStatePublishGate = DeviceStatePublishGate(),
    private val staleWindowMs: Long = DeviceCommand.STALE_WINDOW_MS,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    /**
     * The RE-2 routines fast path (`routines-engine.md` RE-D11).
     *
     * ⭐⭐ Called at the TOP of [onBridgeState] — **before** the publish gate and
     * therefore before the `DeviceState` row is written. Two consequences, both
     * intended: a device-event routine reacts in milliseconds rather than at the
     * 3–5 s poll cadence a remote observer sees, and it still reacts when the
     * publish gate *suppresses* the row (a rate-limited state change is still a
     * real event — the gate exists to brake sync traffic, not to hide events
     * from the engine that runs in the same process).
     *
     * Called once per change ([DeviceEventCauses]), with the id of the command of ours that caused it, or `""`.
     */
    private val onDeviceEvent: (BridgeDeviceState, String) -> Unit = { _, _ -> },
    private val eventCauses: DeviceEventCauses = DeviceEventCauses(),
    /**
     * How long the outcome of an accepted command waits for the device's own
     * report of its effect ([CommandConfirmation]). Only the outcome waits:
     * the next command is handed to the bridge at once.
     */
    private val confirmWindowMs: Long = CommandConfirmation.WINDOW_MS,
) {
    private val journal = ConsumedCommandJournal(journalFile)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var inventoryJob: Job? = null
    private var statesJob: Job? = null
    private var commandsJob: Job? = null

    /** Bridge-owned devices — the command ownership check. */
    private val knownDevices = LinkedHashMap<String, BridgeDevice>()

    /** Latest bridge-reported state per device (outcome publishes reuse it). */
    private val lastStates = HashMap<String, BridgeDeviceState>()

    /** Last consumed command per device — rides every state publish. */
    private val lastCommandInfo = HashMap<String, Pair<String, String>>()

    /** States suppressed by the rate limit, awaiting their flush slot. */
    private val pendingStates = HashMap<String, BridgeDeviceState>()
    private val flushJobs = HashMap<String, Job>()

    private val lock = Any()

    /**
     * Serialises every write of a [DeviceState] row: the gate's decision, the
     * read of [lastCommandInfo] and the save happen as one step.
     *
     * ⚠⚠ Two coroutines author the same row — the bridge's state stream and
     * the command executor — and a bridge reports the state a command caused
     * *while* [handleCommand] is still recording its outcome. Unserialised,
     * the state publish can snapshot "no command yet", lose the CPU, and save
     * after the outcome publish: the row then carries the new state with the
     * command id erased, the gate calls every later report `NoChange`, and
     * the issuer waits for an echo that is never sent again.
     *
     * Always taken before [lock], never the other way round.
     */
    private val publishLock = Any()

    /** Executed commands this process — the system tests' exactly-once probe. */
    @Volatile
    var executedCommandCount: Long = 0L
        private set

    /** State rows actually written — the rate-limit tests' probe. */
    @Volatile
    var publishedStateCount: Long = 0L
        private set

    /** What [handleCommand] last decided for a command id, and for which issue of it. */
    data class HandledCommand(val issuedAtEpochMs: Long, val decision: HubCommandGate.Decision)

    private val handledCommands = java.util.concurrent.ConcurrentHashMap<String, HandledCommand>()

    private val outcomeStates = java.util.concurrent.ConcurrentHashMap<String, BridgeDeviceState>()

    /** An accepted command whose outcome row is not written yet. */
    private class PendingOutcome(val commandId: String, val outcome: String)

    /** Device id → the outcome that waits for its device's report. At most one per device. */
    private val pendingOutcomes = java.util.concurrent.ConcurrentHashMap<String, PendingOutcome>()

    /** Device id → the job that last wrote, or will write, a waiting outcome. */
    private val outcomeJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()

    /** A command whose outcome was written without the device's report, which may still come. */
    private class LateConfirmation(
        val verb: String,
        val argValue: String,
        val before: BridgeDeviceState?,
        val untilMs: Long,
    )

    /** Guarded by [lock]. */
    private val lateConfirmations = HashMap<String, LateConfirmation>()

    /** Device id → how many of its states were taken in from the bridge. Guarded by [lock]. */
    private val seenByDevice = HashMap<String, Long>()

    /** Counts every state taken in from the bridge: what a waiting outcome wakes on. */
    private val statesSeen = MutableStateFlow(0L)

    /** The tests' probe for the state an executed command's outcome row was written with. */
    fun outcomeState(commandId: String): BridgeDeviceState? = outcomeStates[commandId]

    /** The last state per device that went all the way through the gate (and its publish, if any). */
    private val handledStates = java.util.concurrent.ConcurrentHashMap<String, BridgeDeviceState>()

    /**
     * The system tests' "it arrived and was declined" probe: the gate's last decision for
     * [commandId], with the `issuedAt` it was made for — a re-issued command carries a newer one.
     * ⚠ A test that proves a command did NOT run must first prove the hub saw it; waiting a few
     * sync cycles proves neither.
     */
    fun handledCommand(commandId: String): HandledCommand? = handledCommands[commandId]

    /** The rate-limit tests' "this state has been decided on" probe (see [handledCommand]). */
    fun handledState(deviceId: String): BridgeDeviceState? = handledStates[deviceId]

    /** Whether a rate-limited state is still waiting for its flush slot. */
    fun hasPendingFlush(): Boolean = synchronized(lock) { flushJobs.values.any { it.isActive } }

    /** Start the publisher + executor. Idempotent; call after `runtime.start()`. */
    fun start() {
        if (inventoryJob?.isActive == true) return
        inventoryJob = scope.launch {
            bridge.devices().collect { devices ->
                try {
                    publishInventory(devices)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    println("tenshu-hub: device inventory publish failed (will retry on next change): $t")
                }
            }
        }
        statesJob = scope.launch {
            bridge.states().collect { states ->
                for (state in states) {
                    try {
                        onBridgeState(state)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        println("tenshu-hub: device state publish failed: $t")
                    }
                }
            }
        }
        commandsJob = scope.launch {
            runtime.client.homeDeviceService.deviceCommands.flow().collect { result ->
                val commands = (result as? TResult.Success)?.value?.toList().orEmpty()
                for (command in commands) {
                    try {
                        handleCommand(command)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        println("tenshu-hub: device command handling failed: $t")
                    }
                }
            }
        }
        bridge.start(scope)
    }

    suspend fun stop() {
        // No further command first: one that started now could leave an outcome waiting that nobody writes.
        commandsJob?.cancelAndJoin()
        commandsJob = null
        // An outcome that is still waiting is written now, with the state as it is.
        pendingOutcomes.keys.toList().forEach { target -> settlePendingOutcome(target) }
        bridge.stop()
        inventoryJob?.cancelAndJoin()
        inventoryJob = null
        statesJob?.cancelAndJoin()
        statesJob = null
        scope.coroutineContext[Job]?.cancelAndJoin()
    }

    /**
     * Publish/refresh the [HomeDevice] rows for [devices] — change-gated on
     * hub-authored fields, user fields preserved (class KDoc).
     */
    internal fun publishInventory(devices: List<BridgeDevice>) {
        if (!runtime.isPaired()) return
        synchronized(lock) {
            knownDevices.clear()
            devices.forEach { knownDevices[it.deviceId] = it }
        }
        val context = sessionContext()
        for (device in devices) {
            val existing = context.database.getData(
                DataId.StringDataId.create(
                    context = context.context,
                    type = HomeDevice.ID,
                    keyValue = device.deviceId,
                )
            ) as? HomeDevice

            val capabilityIds = device.capabilityIds.joinToString(" ")
            val existingExtras = (existing?.extras as? TString)?.get().orEmpty()
            val unchanged = existing != null &&
                existing.bridgeId.get() == bridge.bridgeId &&
                existing.kind.get() == device.kind &&
                existing.manufacturer.get() == device.manufacturer &&
                existing.model.get() == device.model &&
                existing.capabilityIds.get() == capabilityIds &&
                (device.extras.isEmpty() || existingExtras == device.extras)
            if (unchanged) continue

            val entity = HomeDevice.create(
                context = context.context,
                deviceId = device.deviceId,
                bridgeId = bridge.bridgeId,
                kind = device.kind,
                manufacturer = device.manufacturer,
                model = device.model,
                capabilityIds = capabilityIds,
                // User-editable fields: preserved from the existing row; the
                // bridge default only seeds the very first publish.
                name = existing?.name?.get()?.takeIf { it.isNotBlank() } ?: device.defaultName,
                room = existing?.room?.get() ?: "",
                joinedAtEpochMs = existing?.joinedAtEpochMs?.get() ?: nowMs(),
                // Bridge-authored identity extras (HD-2: IEEE address, the
                // friendly name z2m addresses the device by, power source);
                // a bridge that says nothing leaves the existing slot alone.
                extras = if (device.extras.isNotEmpty()) {
                    device.extras.toTString(context.context)
                } else {
                    existing?.extras
                },
            )
            context.saveData(entity)
        }
    }

    /** Route one bridge state through the quantised change-gate + rate limit. */
    internal fun onBridgeState(state: BridgeDeviceState) {
        if (!runtime.isPaired()) return
        // ⚠ Before the gate, by design (see the constructor parameter). Failures
        // here must never stop the state from being published.
        eventCauses.causeOf(state)?.let { causedBy ->
            runCatching { onDeviceEvent(state, causedBy) }
                .onFailure { println("tenshu-hub: routine fast path failed: $it") }
        }
        offerState(state)
    }

    /** The publish half of [onBridgeState]. A held-back state comes here again when it is due, and is no second event. */
    private fun offerState(state: BridgeDeviceState) {
        synchronized(publishLock) {
            synchronized(lock) {
                lastStates[state.deviceId] = state
                seenByDevice[state.deviceId] = (seenByDevice[state.deviceId] ?: 0L) + 1
            }
            statesSeen.update { it + 1 }
            when (publishGate.decide(state, nowMs(), force = confirmsLate(state))) {
                DeviceStatePublishGate.Decision.Publish -> {
                    cancelPendingFlush(state.deviceId)
                    publishState(state)
                }

                DeviceStatePublishGate.Decision.NoChange -> Unit

                DeviceStatePublishGate.Decision.RateLimited -> scheduleFlush(state)
            }
            // Last, so a reader that sees this state also sees whatever the gate did with it.
            handledStates[state.deviceId] = state
        }
    }

    private fun scheduleFlush(state: BridgeDeviceState) {
        val deviceId = state.deviceId
        synchronized(lock) {
            pendingStates[deviceId] = state
            if (flushJobs[deviceId]?.isActive == true) return
            flushJobs[deviceId] = scope.launch {
                // ⚠ Until nothing is held back: a state that is refused once more, after the clock stepped back, or that
                // arrives while this one is written finds this job running and starts none of its own.
                while (true) {
                    delay((publishGate.dueAtMs(deviceId) - nowMs()).coerceAtLeast(1))
                    val pending = synchronized(lock) { pendingStates.remove(deviceId) }
                    try {
                        pending?.let(::offerState)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        println("tenshu-hub: deferred device state publish failed: $t")
                    }
                    synchronized(lock) {
                        if (deviceId !in pendingStates) {
                            flushJobs.remove(deviceId, coroutineContext[Job])
                            return@launch
                        }
                    }
                }
            }
        }
    }

    private fun cancelPendingFlush(deviceId: String) {
        synchronized(lock) {
            pendingStates.remove(deviceId)
            flushJobs.remove(deviceId)?.cancel()
        }
    }

    /** Whether [target] can report the effect of [verb] at all: it is reachable and has the capability. */
    private fun canConfirm(target: String, verb: String): Boolean {
        val (device, now) = synchronized(lock) { knownDevices[target] to lastStates[target] }
        if (device == null || now?.online == false) return false
        val capability = when (verb) {
            DeviceCommand.VERB_SET_LEVEL -> HomeDevice.CAP_LEVEL
            DeviceCommand.VERB_SET_COLOR_TEMP -> HomeDevice.CAP_COLOR_TEMP
            DeviceCommand.VERB_SET_COLOR -> HomeDevice.CAP_COLOR
            else -> HomeDevice.CAP_POWER
        }
        return capability in device.capabilityIds
    }

    /**
     * Write [commandId]'s outcome once the bridge has reported the state the
     * command asked for, or after [confirmWindowMs] without it. The outcome
     * row is then written with the state the device reported, not with the
     * one from before the command, which the issuer would show as the
     * confirmed result.
     *
     * A device that does not report in time gets its outcome with the state
     * it last reported; the report it still owes then passes the rate limit
     * ([confirmsLate]).
     *
     * [afterSeen] is set when the command follows one whose own report is
     * still owed. The state held for the device is then older than both, so
     * it confirms nothing: only a state of this device taken in after [afterSeen] counts,
     * and a toggle, whose result depends on a state nobody has seen, waits
     * for the whole window.
     */
    private fun deferOutcome(
        target: String,
        commandId: String,
        outcome: String,
        verb: String,
        argValue: String,
        before: BridgeDeviceState?,
        afterSeen: Long?,
    ) {
        val unknowable = afterSeen != null && verb == DeviceCommand.VERB_TOGGLE
        val pending = PendingOutcome(commandId, outcome)
        pendingOutcomes[target] = pending
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val confirmed = withTimeoutOrNull(confirmWindowMs) {
                statesSeen.first {
                    !unknowable && synchronized(lock) {
                        (afterSeen == null || (seenByDevice[target] ?: 0L) > afterSeen) &&
                            CommandConfirmation.confirms(verb, argValue, before, lastStates[target]) == true
                    }
                }
            } != null
            // Whoever takes the entry out writes the outcome: this job, or a later command for the device.
            if (!pendingOutcomes.remove(target, pending)) return@launch
            val late = if (confirmed || unknowable) {
                null
            } else {
                LateConfirmation(verb, argValue, before, nowMs() + LATE_CONFIRMATION_MS)
            }
            writeOutcome(target, commandId, outcome, late)
        }
        outcomeJobs[target] = job
        job.start()
    }

    /**
     * Before the next command for [target] runs: write the outcome that is
     * still waiting for this device, so that outcomes land in command order.
     * Returns whether one was waiting, which means its device's report is
     * still owed.
     */
    private suspend fun settlePendingOutcome(target: String): Boolean {
        val job = outcomeJobs[target]
        val pending = pendingOutcomes.remove(target)
        if (pending == null) {
            // Nothing waits, but its job may be in the middle of writing.
            job?.join()
            return false
        }
        job?.cancelAndJoin()
        writeOutcome(target, pending.commandId, pending.outcome, late = null)
        return true
    }

    /** [publishOutcome] for an outcome that waited. A failed write is reported and costs only this outcome. */
    private fun writeOutcome(target: String, commandId: String, outcome: String, late: LateConfirmation?) {
        try {
            publishOutcome(target, commandId, outcome, newState = null, late = late)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            println("tenshu-hub: the outcome of device command $commandId was not written: $t")
        }
    }

    /**
     * Whether [state] is the report an already-written outcome was waiting
     * for. It is then published at once: held back by the rate limit, the
     * issuer would go on showing the state from before its command.
     */
    private fun confirmsLate(state: BridgeDeviceState): Boolean = synchronized(lock) {
        val late = lateConfirmations[state.deviceId] ?: return false
        if (nowMs() > late.untilMs) {
            lateConfirmations.remove(state.deviceId)
            return false
        }
        if (CommandConfirmation.confirms(late.verb, late.argValue, late.before, state) != true) return false
        lateConfirmations.remove(state.deviceId)
        true
    }

    /** Record [outcome] for [commandId] on the device's state row and write the row. */
    private fun publishOutcome(
        target: String,
        commandId: String,
        outcome: String,
        newState: BridgeDeviceState?,
        /** The report this outcome did not get in time, when it may still come. */
        late: LateConfirmation? = null,
    ) {
        // One step with the row write ([publishLock]): once the outcome is
        // recorded, no state publish that read the previous command may land
        // after it.
        synchronized(publishLock) {
            val outcomeState = newState
                ?: synchronized(lock) { lastStates[target] }
                ?: BridgeDeviceState(deviceId = target)
            synchronized(lock) {
                lastStates[target] = outcomeState
                lastCommandInfo[target] = commandId to outcome
                // Under [publishLock], so the late report cannot be published before this outcome.
                if (late != null) lateConfirmations[target] = late
            }
            outcomeStates[commandId] = outcomeState
            // Outcome publishes bypass the rate limit (`force`) — the issuer is
            // waiting on this row for feedback.
            publishGate.decide(outcomeState, nowMs(), force = true)
            cancelPendingFlush(target)
            publishState(outcomeState)
        }
    }

    /** At-most-once command execution — see class KDoc. */
    internal suspend fun handleCommand(command: DeviceCommand) {
        if (!runtime.isPaired()) return
        val target = command.targetDeviceId.get()
        // The bridge itself is addressable (HD-2 permit-join): `bridgeId` is
        // a legitimate target even before any device has ever joined — which
        // is exactly the state a first pairing starts from.
        val owned = target == bridge.bridgeId ||
            synchronized(lock) { knownDevices.containsKey(target) }
        if (!owned) return // another hub's device (or not yet discovered) — not ours.

        val commandId = command.commandId.get()
        // Reuse the H4 decision table verbatim: ownership was checked above,
        // so target==own is passed pre-satisfied and the gate contributes the
        // journal + staleness legs (2-min window — HD-D7).
        val decision = HubCommandGate.decide(
            targetDeviceId = target,
            issuedAtEpochMs = command.issuedAtEpochMs.get(),
            ownDeviceId = target,
            nowEpochMs = nowMs(),
            alreadyConsumed = journal.isConsumed(commandId),
            staleWindowMs = staleWindowMs,
        )
        if (decision != HubCommandGate.Decision.Execute) {
            if (decision == HubCommandGate.Decision.FromTheFuture) {
                println("tenshu-hub: refused a device command issued later than this hub's clock says it is: check both clocks")
                journal.markConsumed(commandId)
            }
            handledCommands[commandId] = HandledCommand(command.issuedAtEpochMs.get(), decision)
            return
        }

        // Before anything of this command is recorded: the outcome that still
        // waits for this device is written first.
        val reportOwed = settlePendingOutcome(target)

        // Persist BEFORE executing: at-MOST-once. A crash between here and
        // the radio loses the command (the issuer re-issues off the stale
        // state row) — never doubles a physical actuation.
        journal.markConsumed(commandId)
        executedCommandCount += 1
        handledCommands[commandId] = HandledCommand(command.issuedAtEpochMs.get(), decision)

        val verb = command.verb.get()
        val argValue = command.argValue.get()
        val stateBefore = synchronized(lock) {
            lateConfirmations.remove(target)
            lastStates[target]
        }
        val seenBefore = synchronized(lock) { seenByDevice[target] ?: 0L }
        eventCauses.commandStarts(target, commandId)
        val result = try {
            if (verb == DeviceCommand.VERB_PERMIT_JOIN) {
                // The admission gate (HD-D7). The window is clamped HERE, so
                // every bridge inherits the bound regardless of what the
                // caller asked for and regardless of what the radio would
                // have accepted; a request the hub cannot parse closes rather
                // than opens the window, and one that names no time gets the default.
                val requested = command.argValue.get().trim()
                    .let { if (it.isEmpty()) DeviceCommand.PERMIT_JOIN_DEFAULT_SECONDS else it.toIntOrNull() ?: 0 }
                bridge.setPermitJoin(
                    requested.coerceIn(0, DeviceCommand.PERMIT_JOIN_MAX_SECONDS),
                )
            } else {
                bridge.execute(target, verb, argValue)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            println("tenshu-hub: device command $commandId failed: $t")
            BridgeCommandResult(DeviceState.OUTCOME_FAILED)
        } finally {
            eventCauses.commandEnded(target)
        }

        val accepted = verb != DeviceCommand.VERB_PERMIT_JOIN &&
            result.outcome == DeviceState.OUTCOME_OK &&
            result.newState == null &&
            canConfirm(target, verb)
        // What the state held now says about this command: `false` = not yet,
        // `true` = already so, `null` = this verb shows in no state.
        val shown = CommandConfirmation.confirms(verb, argValue, stateBefore, synchronized(lock) { lastStates[target] })
        if (accepted && reportOwed && shown != null) {
            // The held state is older than the previous command's effect: it says nothing yet.
            deferOutcome(target, commandId, result.outcome, verb, argValue, stateBefore, afterSeen = seenBefore)
        } else if (accepted && shown == false) {
            deferOutcome(target, commandId, result.outcome, verb, argValue, stateBefore, afterSeen = null)
        } else {
            publishOutcome(target, commandId, result.outcome, result.newState)
        }
    }

    /** Callers hold [publishLock]. */
    private fun publishState(state: BridgeDeviceState) {
        val context = sessionContext()
        val (lastCommandId, lastCommandOutcome) =
            synchronized(lock) { lastCommandInfo[state.deviceId] } ?: ("" to "")
        val entity = DeviceState.create(
            context = context.context,
            deviceId = state.deviceId,
            online = state.online,
            power = when (state.powerOn) {
                true -> DeviceState.POWER_ON
                false -> DeviceState.POWER_OFF
                null -> DeviceState.POWER_NOT_APPLICABLE
            },
            levelPercent = state.levelPercent?.toLong() ?: DeviceState.NO_PERCENT,
            temperatureDeciC = state.temperatureDeciC?.toLong()
                ?: DeviceState.NO_TEMPERATURE_DECI_C,
            humidityPercent = state.humidityPercent?.toLong() ?: DeviceState.NO_PERCENT,
            batteryPercent = state.batteryPercent?.toLong() ?: DeviceState.NO_PERCENT,
            colorTempMireds = state.colorTempMireds?.toLong() ?: DeviceState.NO_VALUE,
            powerDrawDeciW = state.powerDrawDeciW?.toLong() ?: DeviceState.NO_VALUE,
            lastCommandId = lastCommandId,
            lastCommandOutcome = lastCommandOutcome,
            freshAsOf = nowMs(),
            // Unmapped bridge attributes (HD-2: linkquality, voltage, …) —
            // carried, never dropped, and never a reason to publish (see
            // BridgeDeviceState.extras).
            extras = rowExtras(state).takeIf { it.isNotEmpty() }?.toTString(context.context),
        )
        context.saveData(entity)
        publishedStateCount += 1
    }

    /**
     * The row's extras: what the bridge passed through, plus the colour the
     * state row has no field for (`DeviceState.EXTRA_COLOR_HUE` and its
     * siblings).
     */
    private fun rowExtras(state: BridgeDeviceState): String {
        val hue = state.colorHue
        val saturation = state.colorSaturation
        val color = hue != null && saturation != null
        if (!color && state.colorMode == null) return state.extras
        val passedThrough = try {
            if (state.extras.isBlank()) null else Json.parseToJsonElement(state.extras) as? JsonObject
        } catch (e: IllegalArgumentException) {
            null
        }
        return buildJsonObject {
            // First, so that what the bridge passed through cannot claim these keys.
            passedThrough?.forEach { (key, value) -> put(key, value) }
            if (hue != null && saturation != null) {
                put(DeviceState.EXTRA_COLOR_HUE, hue)
                put(DeviceState.EXTRA_COLOR_SATURATION, saturation)
            }
            state.colorMode?.let { put(DeviceState.EXTRA_COLOR_MODE, it) }
        }.toString()
    }

    private fun sessionContext() =
        runtime.koin.get<ClientRegistry>().getSessionContext(HubRuntime.PACKAGE_NAME)

    companion object {
        /**
         * HD-D2 v1: the hub's fast-poll sync cadence whenever bridged devices
         * exist (a plugged-in node doesn't care about battery; empty polls
         * are trivial relay cost). The real fix is relay long-poll — HD-4.
         */
        const val DEVICE_FAST_POLL_INTERVAL_MS = 5_000L
    }
}

/**
 * Pure quantised change-gate + per-device rate limit for [DeviceState]
 * publishes — separated from the host so the decision table is
 * unit-testable without a runtime (the [HubCommandGate] pattern).
 *
 * Quantisation (HD-D1): analog values compare in coarse steps — temperature
 * in 0.5 °C, percent values in 5-point steps — so sensor jitter inside a
 * step publishes nothing; any publish still carries the *exact* figures
 * (quantisation gates the decision, never the data — the
 * `DISK_FREE_CHANGE_QUANTUM_BYTES` precedent).
 */
class DeviceStatePublishGate(
    private val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
    private val heartbeatMs: Long = DEFAULT_HEARTBEAT_MS,
) {
    enum class Decision {
        /** Write the row now (the gate has recorded it as published). */
        Publish,

        /** Quantised-equal to the last published snapshot — drop. */
        NoChange,

        /** Changed, but inside the per-device minimum interval — hold + flush later. */
        RateLimited,
    }

    private class Entry(
        var lastQuantised: QuantisedState? = null,
        var lastPublishedAtMs: Long = 0L,
    )

    /** The comparison unit — every analog dimension already quantised. */
    data class QuantisedState(
        val online: Boolean,
        val powerOn: Boolean?,
        val levelStep: Int?,
        val temperatureStep: Int?,
        val humidityStep: Int?,
        val batteryStep: Int?,
        val colorTempStep: Int?,
        val colorHueStep: Int?,
        val colorSaturationStep: Int?,
        val colorMode: String?,
        val powerDrawStep: Int?,
    )

    private val entries = HashMap<String, Entry>()

    fun quantise(state: BridgeDeviceState): QuantisedState = QuantisedState(
        online = state.online,
        powerOn = state.powerOn,
        levelStep = state.levelPercent?.floorDiv(PERCENT_QUANTUM),
        temperatureStep = state.temperatureDeciC?.floorDiv(TEMPERATURE_QUANTUM_DECI_C),
        humidityStep = state.humidityPercent?.floorDiv(PERCENT_QUANTUM),
        batteryStep = state.batteryPercent?.floorDiv(PERCENT_QUANTUM),
        colorTempStep = state.colorTempMireds?.floorDiv(COLOR_TEMP_QUANTUM_MIREDS),
        colorHueStep = state.colorHue?.floorDiv(COLOR_HUE_QUANTUM_DEGREES),
        colorSaturationStep = state.colorSaturation?.floorDiv(PERCENT_QUANTUM),
        colorMode = state.colorMode,
        powerDrawStep = state.powerDrawDeciW?.floorDiv(POWER_DRAW_QUANTUM_DECI_W),
    )

    /**
     * Decide for one state snapshot at [nowMs]; a [Decision.Publish] records
     * the snapshot as published. [force] (command outcomes) always publishes
     * and re-bases the interval.
     */
    @Synchronized
    fun decide(state: BridgeDeviceState, nowMs: Long, force: Boolean = false): Decision {
        val quantised = quantise(state)
        val entry = entries.getOrPut(state.deviceId) { Entry() }
        if (!force) {
            // ⚠ Negative once the clock stepped back (a Pi that gets its time after a boot). That is no reason to hold a
            // state: it would be held until the clock has caught up.
            val sincePublishedMs = nowMs - entry.lastPublishedAtMs
            val heartbeatDue = sincePublishedMs !in 0 until heartbeatMs
            if (quantised == entry.lastQuantised && !heartbeatDue) return Decision.NoChange
            if (entry.lastQuantised != null &&
                sincePublishedMs in 0 until minIntervalMs
            ) {
                return Decision.RateLimited
            }
        }
        entry.lastQuantised = quantised
        entry.lastPublishedAtMs = nowMs
        return Decision.Publish
    }

    /** Earliest epoch ms a rate-limited [deviceId] may publish again. */
    @Synchronized
    fun dueAtMs(deviceId: String): Long =
        (entries[deviceId]?.lastPublishedAtMs ?: 0L) + minIntervalMs

    companion object {
        /** Per-device minimum publish interval (10 s) — the flood brake. */
        const val DEFAULT_MIN_INTERVAL_MS = 10_000L

        /** Bounded staleness for an otherwise-unchanged state row (1 h). */
        const val DEFAULT_HEARTBEAT_MS = 60L * 60 * 1000

        /** Temperature compares in 0.5 °C steps. */
        const val TEMPERATURE_QUANTUM_DECI_C = 5

        /** Percent values (level, humidity, battery) compare in 5-point steps. */
        const val PERCENT_QUANTUM = 5

        /** Colour temperature compares in 10-mired steps. */
        const val COLOR_TEMP_QUANTUM_MIREDS = 10

        /** A hue step below this is no visible change. */
        const val COLOR_HUE_QUANTUM_DEGREES = 5

        /** Power draw compares in 1 W steps. */
        const val POWER_DRAW_QUANTUM_DECI_W = 10
    }
}
