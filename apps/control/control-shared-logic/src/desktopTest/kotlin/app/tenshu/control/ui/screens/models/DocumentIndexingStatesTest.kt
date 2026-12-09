package app.tenshu.control.ui.screens.models

import app.tenshu.control.inference.DocumentIndexSource
import app.tenshu.control.inference.DocumentIndexStanding
import app.tenshu.control.inference.IndexPassPosition
import app.tenshu.control.inference.LastDocumentPass
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.tenshu.inference.InferenceCapability
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [documentIndexingStates] (`drive-content-search.md` §17): the document row's state from the
 * runner's holder and the index — and, above all, that what the index holds is read AGAIN when it
 * can have changed.
 */
class DocumentIndexingStatesTest {

    private class Source : DocumentIndexSource {
        override val indexedHere = true
        override val progress = MutableStateFlow<IndexPassPosition?>(null)
        override val lastPass = MutableStateFlow<LastDocumentPass?>(null)
        var standing: DocumentIndexStanding? = DocumentIndexStanding(searchable = 0, passCompleted = false)
        var reads = 0
        override suspend fun standing(): DocumentIndexStanding? {
            reads++
            return standing
        }
    }

    private fun consent(on: Boolean) = listOf(CapabilityConsent(InferenceCapability.TEXT_IN_DOCUMENTS, realm = true, device = on))

    @Test
    fun aRunningPass_showsItsPosition_andTheIndexIsReadAgainWhenItEnds() = runTest(UnconfinedTestDispatcher()) {
        val source = Source()
        val consents = MutableStateFlow(consent(true))
        val seen = mutableListOf<DocumentIndexingState>()
        val job = launch { documentIndexingStates(source, consents).collect { seen += it } }

        source.progress.value = IndexPassPosition(done = 1, total = 4)
        assertEquals(DocumentIndexingState(indexing = true, done = 1, total = 4, searchable = 0), seen.last())

        source.standing = DocumentIndexStanding(searchable = 3, passCompleted = true)
        source.lastPass.value = LastDocumentPass(notOnDevice = 1, unreadable = 0)
        source.progress.value = null

        assertEquals(
            DocumentIndexingState(searchable = 3, passCompleted = true, lastPass = LastDocumentPass(1, 0)),
            seen.last(),
        )
        job.cancel()
    }

    /**
     * ⚠⚠ A withdrawal deletes the index: the row must stop saying "3 documents can be searched"
     * when the switch goes off, with no pass to prompt a re-read.
     */
    @Test
    fun aConsentChange_readsTheIndexAgain() = runTest(UnconfinedTestDispatcher()) {
        val source = Source().apply { standing = DocumentIndexStanding(searchable = 3, passCompleted = true) }
        val consents = MutableStateFlow(consent(true))
        // ⚠ One subscription, watched: a fresh `first()` would read the index anew whatever the
        // flow does, and prove nothing about a screen that stays open.
        val seen = mutableListOf<DocumentIndexingState>()
        val job = launch { documentIndexingStates(source, consents).collect { seen += it } }
        assertEquals(3, seen.last().searchable)

        source.standing = DocumentIndexStanding(searchable = 0, passCompleted = false)
        consents.value = consent(false)

        assertEquals(DocumentIndexingState(searchable = 0, passCompleted = false), seen.last())
        job.cancel()
    }

    /** ⚠ Switching scans off deletes their text: the count is read again then too. */
    @Test
    fun aScanConsentChange_readsTheIndexAgain() = runTest(UnconfinedTestDispatcher()) {
        val source = Source().apply { standing = DocumentIndexStanding(searchable = 3, passCompleted = true) }
        val scans = { on: Boolean -> consent(true) + CapabilityConsent(InferenceCapability.TEXT_IN_IMAGES, realm = true, device = on) }
        val consents = MutableStateFlow(scans(true))
        val seen = mutableListOf<DocumentIndexingState>()
        val job = launch { documentIndexingStates(source, consents).collect { seen += it } }
        assertEquals(3, seen.last().searchable)

        source.standing = DocumentIndexStanding(searchable = 2, passCompleted = true)
        consents.value = scans(false)

        assertEquals(2, seen.last().searchable)
        job.cancel()
    }
}
