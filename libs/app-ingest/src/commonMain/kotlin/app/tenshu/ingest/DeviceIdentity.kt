package app.tenshu.ingest

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.getOrNull
import org.tenshu.sync.client.syncHealth
import org.tenshu.sync.client.syncService
import org.tenshu.sync.getSyncStatus

/**
 * This device's sync identity, resolved from the proxy — the key every per-device row
 * is stored under: Drive's display / offline / sync-rules / backup preferences and its ingest
 * registry, and (since PH-4) Photos' view of that registry.
 *
 * ⚠ It lives here rather than in an app so there is **one** copy of the retry below. It was
 * Drive-private until Photos needed the same answer, and a startup-race fix duplicated is a
 * startup-race fix that gets repaired in one place only.
 *
 * ⚠ **Resolution is retried, not one-shot.** Each of those seams used to resolve the id
 * once at subscribe time and, when it came back blank, emit a default and let the read
 * flow **complete** — permanently, because a screen holds its subscription for its whole
 * lifetime, so `stateIn` never restarts the upstream. A screen that opened before sync
 * identity was up therefore stayed on the default for the rest of the session: its writes
 * no-op'd (`?: return`) and its reads never re-emitted. That is a race the caller cannot
 * see or recover from, and it bites iOS route-1 hardest — `DriveLocalRuntime.install()`
 * and the Files screen come up in the same breath (the "Sort by does nothing" report).
 *
 * [await] instead suspends until the id is available, so a flow built on it emits its seed
 * immediately and switches to the real rows the moment identity lands. Cancellation is the
 * exit: when the collector goes away, so does the retry.
 *
 * ⚠⚠ **The id is not constant for the process's life.** *Forget this device* in Control mints a new one
 * while the apps beside it keep running, so every read asks again, and a long-lived stream is built on
 * [ids] or [observe], never on one [await]: rows read under the old id are another device's.
 *
 * @param changes a cue that the id may have moved; each emission makes [ids] ask again.
 */
class DeviceIdentity(
    private val changes: Flow<*> = emptyFlow<Unit>(),
    private val resolve: suspend () -> String?,
) {

    constructor(client: TenshuClient) : this(
        // ⚠ Reached on collection, not here: a holder may be built before the client is connected.
        // ⚠ Not connectivity alone: a forget and a new pairing can both read `online`. The first sync with
        // the new realm moves the time.
        changes = flow {
            emitAll(
                client.syncService.syncHealth()
                    .map { it?.connectivity?.get() to it?.lastSyncedAtMillis?.get() }
                    .distinctUntilChanged()
            )
        },
        resolve = {
            client.syncService.getSyncStatus().getOrNull()?.deviceId?.get()?.takeIf { it.isNotBlank() }
        },
    )

    private val mutex = Mutex()

    /** The last id the proxy gave: what [ids] follows, and what stands in while the proxy does not answer. */
    private val seen = MutableStateFlow<String?>(null)

    /**
     * Suspends until this device's id is known, polling the proxy on a backoff. Never
     * returns blank. Callers that must not hang (a write behind a user gesture) use
     * [awaitOrNull] instead.
     */
    suspend fun await(): String {
        var delayMs = INITIAL_RETRY_MS
        while (true) {
            resolveOnce()?.let { return it }
            delay(delayMs)
            delayMs = (delayMs * 2).coerceAtMost(MAX_RETRY_MS)
        }
    }

    /**
     * [await], bounded by [timeoutMs] — `null` when identity is still unresolved by then.
     * The shape writes want: retry across the startup race, but give up rather than leave a
     * coroutine parked on a tap that will never complete.
     */
    suspend fun awaitOrNull(timeoutMs: Long = WRITE_TIMEOUT_MS): String? =
        withTimeoutOrNull(timeoutMs) { await() }

    /**
     * This device's id, then the new one whenever it moves: on a cue from [changes], and at once when any
     * read or write through this holder meets a new id. Never completes.
     */
    fun ids(): Flow<String> = flow {
        await()
        // ⚠ A cue stream that fails (Control restarting) ends the cues, never the reader's stream.
        val asked = changes.map { }.catch { e -> if (e is CancellationException) throw e }
            .conflate()
            .transform<Unit, String> { await() }
        emitAll(merge(seen.filterNotNull(), asked))
    }

    /**
     * A screen's stream over this device's own rows: [seed] at once, then [read] for the current id. A
     * new id starts from [seed] again: its rows may not exist yet, and a relation with no row is silent.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun <T> observe(seed: T, read: (deviceId: String) -> Flow<T>): Flow<T> = flow {
        emit(seed)
        var current: String? = null
        emitAll(
            ids().flatMapLatest { id ->
                val moved = current != null
                current = id
                if (moved) read(id).onStart { emit(seed) } else read(id)
            }
        )
    }

    /**
     * One resolution attempt. A throw means the proxy is unreachable *right now* (no Control
     * paired yet, IPC not up) — which is the state to retry through, not to propagate into the
     * collector's flow, so it counts as "unresolved", and the last id [seen] stands in.
     * ⚠ [CancellationException] must not be swallowed: it is how the retry loop exits.
     * ⚠ One at a time: an older answer landing after a newer one would put [seen] back.
     */
    private suspend fun resolveOnce(): String? = mutex.withLock {
        val now = try {
            resolve()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (now != null) seen.value = now
        now ?: seen.value
    }

    private companion object {
        const val INITIAL_RETRY_MS = 100L
        const val MAX_RETRY_MS = 2_000L

        /**
         * Long enough to ride out the startup race, short enough that a caller which genuinely
         * has no proxy (Drive with no Control paired) degrades to the old no-op instead of
         * stalling a suspending read behind it.
         */
        const val WRITE_TIMEOUT_MS = 10_000L
    }
}
