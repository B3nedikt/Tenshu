package app.tenshu.photos.ui.setup

import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.util.runCatchingCancellable
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.availableModels
import org.tenshu.inference.capabilityIds
import org.tenshu.inference.client.inferenceService

/**
 * Which model features the Control on this device can offer a download for (`photos-ai-windows.md` §3.5).
 *
 * ⚠⚠ **Photos' build facts say what THIS build can show, not what the Control beside it can do.**
 * `faceGroupingRunsHere` is true on every desktop, and an older Windows or Linux Control has no face
 * backend: it answers People with `NO_BACKEND` for good, and "download the face models in Control" would
 * send the user to a page with nothing to download. What Control can offer is the catalog it lists
 * (`availableModels`): the proxy filters it to the runtimes Control itself declares, so a Control
 * without a face runtime lists no face entry.
 *
 * ⚠ Unknown is not no: a read that failed (no catalog yet, Control unreachable) is `null`, and the lines
 * keep what they said before. Only a list that answered without the capability is "not offered". It is
 * also not offered while the catalog has no entry for it at all (`photos-ai-windows.md` §3.6): equally
 * nothing to download.
 */
interface ModelOfferSource {
    /** The capability ids of every model Control lists for this device, or `null` when unknown. */
    suspend fun offeredCapabilityIds(): Set<String>?
}

/** [ModelOfferSource] over the client: Control's catalog, as filtered for this device. */
class ClientModelOfferSource(private val client: TenshuClient) : ModelOfferSource {
    override suspend fun offeredCapabilityIds(): Set<String>? = runCatchingCancellable {
        val result = client.inferenceService.availableModels()
        if (result is TResult.Success) result.value?.toList()?.flatMapTo(mutableSetOf()) { it.capabilityIds() } else null
    }.getOrNull()
}

/**
 * The answer for this app run, held outside any screen ([FeatureOfferState]'s reason: a screen-held
 * read would run again on every return to the tab).
 *
 * ⚠ [refresh] reads again only while the answer could still change what is shown: while it is unknown,
 * or while it lacks one of [watched] (a Control updated mid-run then counts on a later visit). Once
 * every watched capability is offered it stops asking.
 *
 * ⚠⚠ **A known "not offered" is asked again at most once per [minInterval].** Every window-focus gain calls [refresh], and each read is a catalog fetch through Control; a
 * Control that will never list faces would otherwise be asked for the life of the window. An unknown
 * answer (the first read, or one that failed) is asked again at once.
 *
 * ⚠ At most one read at a time, claimed with [Mutex.tryLock] so two callers racing on different threads
 * cannot both start one.
 */
class ControlModelOffer(
    private val source: ModelOfferSource,
    private val scope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, _ -> }),
    /** The capabilities whose lines depend on the answer: faces, today. */
    private val watched: Set<InferenceCapability> = setOf(InferenceCapability.FACE_CLUSTERING),
    /** The time since some fixed start; a test passes its own. */
    private val clock: () -> Duration = TimeSource.Monotonic.markNow().let { start -> { start.elapsedNow() } },
    /** How long a known answer lacking a watched capability stands before it is asked again. */
    private val minInterval: Duration = MIN_INTERVAL,
) {
    private val _offered = MutableStateFlow<Set<String>?>(null)

    /** The offered capability ids, or `null` while unknown. */
    val offered: StateFlow<Set<String>?> = _offered.asStateFlow()

    private val reading = Mutex()

    /** When [offered] last got a known answer; meaningful only once it has one. */
    @Volatile
    private var answeredAtNanos: Long = 0L

    /**
     * Reads again unless every watched capability is known to be offered, a read is in flight, or the
     * known answer is younger than [minInterval].
     */
    fun refresh() {
        val known = _offered.value
        if (known != null && watched.all { it.id in known }) return
        if (known != null && clock().inWholeNanoseconds - answeredAtNanos < minInterval.inWholeNanoseconds) return
        if (!reading.tryLock()) return
        // ⚠ Released on completion, so a launch on a cancelled scope (the block never runs) still frees it.
        scope.launch {
            // ⚠ An unknown answer never replaces a known one: a slow Control is not an old one.
            source.offeredCapabilityIds()?.let {
                answeredAtNanos = clock().inWholeNanoseconds
                _offered.value = it
            }
        }.invokeOnCompletion { reading.unlock() }
    }

    companion object {
        /** Ten minutes: a Control updated meanwhile is noticed on a later focus, without a fetch on each. */
        val MIN_INTERVAL: Duration = 10.minutes

        /** Whether [capability] is offered: `null` while [ids] is unknown. */
        fun offers(ids: Set<String>?, capability: InferenceCapability): Boolean? = ids?.let { capability.id in it }
    }
}
