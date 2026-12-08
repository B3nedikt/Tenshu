package app.tenshu.control.ui.screens.models

import app.tenshu.control.inference.DocumentIndexSource
import app.tenshu.control.inference.ModelActionResult
import app.tenshu.control.inference.ModelsAvailability
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.fold
import org.tenshu.core.get
import org.tenshu.inference.IndexPassRefused
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.client.inferenceService
import org.tenshu.inference.startDocumentIndexPass
import kotlin.coroutines.CoroutineContext

/**
 * What a screen of the **document switch alone** can do (`drive-content-search.md` §22): the one
 * feature, no models, no photo indexing section, no other devices.
 */
val DocumentSearchCapabilities: ModelsCapabilities = ModelsCapabilities(
    cancel = false,
    cellularChoice = false,
    oneDownloadAtATime = false,
    spaceReturns = ModelsCapabilities.SpaceReturns.TOWERS_AT_ONCE,
    features = listOf(InferenceCapability.TEXT_IN_DOCUMENTS),
    indexing = false,
    otherDevices = false,
)

/**
 * [DocumentSearchCapabilities], with `TEXT_IN_IMAGES` wherever [documentIndex] is here, and
 * [ModelsCapabilities.readsTextInImagesHere] where its pass reads scans (§23, Drive on an iPhone whose
 * Vision runs the pinned revision). ⚠⚠ Offered without an engine too, for
 * `controlModelsCapabilities`' reason (`drive-content-search.md` CS5-D22).
 */
fun documentSearchCapabilities(documentIndex: DocumentIndexSource): ModelsCapabilities =
    if (documentIndex.indexedHere) {
        DocumentSearchCapabilities.copy(
            features = DocumentSearchCapabilities.features + InferenceCapability.TEXT_IN_IMAGES,
            readsTextInImagesHere = documentIndex.readsTextInImages,
        )
    } else {
        DocumentSearchCapabilities
    }

/**
 * [ModelsRepository] for a screen that offers *Search inside documents* and nothing else: Drive's
 * Settings on iOS, where Drive's own graph holds the index and runs the pass (§21, CS3-D7).
 *
 * ⚠⚠ **Driven by [ModelsViewModel], not a view model of its own.** The two switches' write order
 * is a safety property (realm first on, this device first off) and the view model is where it is
 * kept and tested; a second copy for one screen would be the copy that drifts.
 *
 * ⚠ It holds no models and offers none: [models] says so and stays, and every model action
 * refuses. Nothing on the screen calls them ([ModelsViewModel] is built with
 * `forTheModelsScreen = false`).
 *
 * @param documentIndex the pass and the index **in this process** — the graph that runs them.
 * @param startPass *Index now*, the `startDocumentIndexPass` operation.
 */
class DocumentSearchRepository(
    private val consents: ModelsConsents,
    private val documentIndex: DocumentIndexSource,
    private val pause: IndexingPause,
    private val startPass: suspend () -> IndexStartOutcome,
) : ModelsRepository, ModelsConsents by consents {

    override val capabilities: ModelsCapabilities = documentSearchCapabilities(documentIndex)

    override fun models(): Flow<ModelsState> = flow {
        emit(ModelsState(ModelsAvailability.NotOffered(ModelsAvailability.NotOffered.Why.NOT_IN_THIS_BUILD)))
        // ⚠ Stays: a list that completes is read as *not connected*.
        awaitCancellation()
    }

    override suspend fun download(modelId: String, allowsCellular: Boolean): ModelActionResult =
        ModelActionResult.Refused(ModelActionResult.Why.Unnamed)

    override suspend fun cancel(modelId: String): ModelActionResult =
        ModelActionResult.Refused(ModelActionResult.Why.Unnamed)

    override suspend fun checkAgain() = Unit

    override suspend fun delete(modelId: String): ModelDeleteOutcome = ModelDeleteOutcome.Failed

    /** ⚠ The photo pass's: none here. */
    override fun indexProgress(): Flow<IndexProgressState> = flowOf(IndexProgressState())

    /** ⚠⚠ The one pause, which stops the document pass too: a paused phone must be able to resume here. */
    override fun indexingPaused(): Flow<Boolean> = pause.paused()

    override suspend fun setIndexingPaused(paused: Boolean) = pause.set(paused)

    override suspend fun startIndexing(): IndexStartOutcome = IndexStartOutcome.Failed

    // ⚠ `null` where the graph has no index: the screen then draws no status and no *Index now*.
    override fun documentIndexing(): Flow<DocumentIndexingState?> =
        if (documentIndex.indexedHere) documentIndexingStates(documentIndex, consents.consents()) else flowOf(null)

    override suspend fun startDocumentIndexing(): IndexStartOutcome = startPass()

    companion object {
        /**
         * Over an in-process [client] and the [documentIndex] its graph binds.
         *
         * ⚠⚠ Every read and write runs on [work], off the caller's thread: the client is in-process
         * and switches no dispatcher, and the caller is the main thread on iOS
         * ([ClientModelsConsents.work]).
         */
        fun over(
            client: TenshuClient,
            documentIndex: DocumentIndexSource,
            work: CoroutineContext = Dispatchers.Default,
        ): DocumentSearchRepository {
            // ⚠ The same features the screen offers: a consent it draws is one it reads.
            val consents = ClientModelsConsents(client, ClientModelsDevices(client), documentSearchCapabilities(documentIndex).features, work)
            return DocumentSearchRepository(
                consents = consents,
                documentIndex = documentIndex,
                pause = ClientIndexingPause(client, consents, work),
                startPass = {
                    withContext(work) {
                        client.inferenceService.startDocumentIndexPass().fold(
                            onSuccess = { IndexStartOutcome.Started },
                            onFailure = { error -> documentStartOutcomeFor((error as? IndexPassRefused)?.reason?.get()) },
                        )
                    }
                },
            )
        }
    }
}
