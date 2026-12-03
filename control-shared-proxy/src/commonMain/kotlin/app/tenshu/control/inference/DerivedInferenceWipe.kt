package app.tenshu.control.inference

import kotlinx.coroutines.CancellationException
import org.tenshu.inference.proxy.ArrivalQueue
import org.tenshu.inference.proxy.EmbeddingStore
import org.tenshu.inference.proxy.FaceTemplateStore
import org.tenshu.inference.proxy.MediaIndexRunner
import org.tenshu.inference.proxy.TextIndex

/**
 * What the realm's local copy going takes with it (`inference-service.md` §34.6) — every store
 * DERIVED from it, all keyed by file path, where a path means a different photograph in the next
 * realm. Every platform's `SyncManagerImpl.onLocalStoreWiped` calls this one function.
 *
 * - ⚠⚠ **The pass is stopped first**, then the stores cleared: a pass suspended in the model holds
 *   paths of the realm being wiped and would repopulate the stores with them after the clear.
 * - The vectors.
 * - ⚠⚠⚠ The **face templates** — biometric (threat model A40): left behind, the next face pass groups
 *   people from a realm this device no longer belongs to.
 * - ⚠⚠ **IN-D6a's arrived paths**, memory and file: names of the old realm's photographs, which the
 *   next realm's first batch would otherwise work.
 * - ⚠⚠⚠ The **document text index** (`drive-content-search.md` CS-1, threat model A47) — the words
 *   of the old realm's documents, in the clear. Left behind, the next realm's search would quote
 *   them for whatever file now sits at the same path with the same content id — or simply keep
 *   them on disk after the user left the realm. ⚠ It needs no pass stopped first: every write to
 *   it names the generation it started under, and the clear moves it (`TextIndex`).
 */
suspend fun wipeDerivedInferenceState(
    runner: MediaIndexRunner,
    embeddings: EmbeddingStore,
    faces: FaceTemplateStore,
    arrivals: ArrivalQueue,
    /**
     * The graph's text index, or `null` where the platform has none (iOS, the web).
     *
     * ⚠⚠ **Required, with no default, on purpose.** A defaulted `null` would let a platform that
     * gained an index go on wiping everything but it, and nothing would fail: the caller must say
     * which it is.
     */
    textIndex: TextIndex?,
    /** Pets' `pets.log` where the graph has one (`photos-pets.md` §2); keyed by path, so it goes too. */
    pets: FaceTemplateStore? = null,
) {
    runner.cancelRunningPass()
    // ⚠ Every store is tried: one that will not clear must not keep the others' content — least
    // of all the text index's, which is the one holding the documents' own words.
    val failures = listOfNotNull(
        attempt { embeddings.clear() },
        attempt { faces.clear() },
        attempt { pets?.clear() },
        attempt { textIndex?.clear() },
        attempt { arrivals.clear() },
    )
    failures.firstOrNull()?.let { throw it }
}

private suspend fun attempt(step: suspend () -> Unit): Throwable? = try {
    step()
    null
} catch (cancellation: CancellationException) {
    throw cancellation
} catch (failure: Throwable) {
    failure
}
