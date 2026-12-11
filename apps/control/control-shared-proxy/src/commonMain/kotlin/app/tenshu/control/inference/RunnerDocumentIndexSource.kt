package app.tenshu.control.inference

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.tenshu.inference.proxy.DocumentIndexer
import org.tenshu.inference.proxy.DocumentPassRunner
import org.tenshu.inference.proxy.IndexProgressHolder

/**
 * [DocumentIndexSource] over the proxy's document runner, its progress holder and its indexer —
 * the SAME instances the scheduled pass and `startDocumentIndexPass` use (`drive-content-search.md`
 * §17). ⚠ Process-local, as [HolderIndexProgressSource]: Control's UI shares the proxy's process.
 */
class RunnerDocumentIndexSource(
    private val indexer: DocumentIndexer,
    runner: DocumentPassRunner,
    progress: IndexProgressHolder,
    override val indexedHere: Boolean,
    /** Asked each time: a downloaded engine can land or go while Control runs (CS5-D25). */
    private val readsTextInImagesNow: () -> Boolean = { false },
) : DocumentIndexSource {

    override val readsTextInImages: Boolean get() = readsTextInImagesNow()

    override val progress: Flow<IndexPassPosition?> =
        progress.progress.map { snapshot -> snapshot?.let { IndexPassPosition(done = it.done, total = it.total) } }

    override val lastPass: Flow<LastDocumentPass?> = runner.lastResult.map { result ->
        // ⚠ A pass that stopped before the walk (no consent, paused, no index) reached nothing,
        // and says nothing about what it could not reach.
        // ⚠ Nor did a pass under an off, which walks only to delete or withdraw.
        result?.takeIf { it.documentsWalked > 0 && !it.noIndex && !it.clearedOnWithdrawal && it.skippedNoConsent < it.documentsWalked }?.let {
            LastDocumentPass(
                notOnDevice = it.notOnDevice,
                unreadable = it.failed + it.readFailed + it.noReader,
                awaitingText = it.awaitingText,
            )
        }
    }

    override suspend fun standing(): DocumentIndexStanding? =
        indexer.indexStatus()?.let { DocumentIndexStanding(searchable = it.searchable, passCompleted = it.passCompleted) }
}
