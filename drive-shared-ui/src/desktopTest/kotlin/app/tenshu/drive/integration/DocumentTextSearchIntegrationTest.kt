package app.tenshu.drive.integration

import app.tenshu.drive.data.DocumentTextResult
import app.tenshu.drive.data.FileModel
import app.tenshu.drive.data.FilesRepository
import app.tenshu.drive.data.TenshuDocumentTextSearch
import app.tenshu.drive.integration.utils.AppIntegrationKoin
import app.tenshu.drive.integration.utils.INTEGRATION_DEVICE_ID
import app.tenshu.drive.integration.utils.InferenceFixture
import app.tenshu.drive.integration.utils.startAppIntegrationKoin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.tenshu.core.TResult
import org.tenshu.core.common.TenshuClient
import org.tenshu.file.proxy.liveContentIdsAt
import org.tenshu.inference.ContentSearchUnavailable
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.proxy.ExtractorStamp
import org.tenshu.inference.proxy.InMemoryTextIndex
import org.tenshu.preference.client.preferenceService
import org.tenshu.preference.client.set
import org.tenshu.preference.client.setForDevice
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Document hits in file search over the real in-process proxy (`drive-content-search.md` §15): the
 * real `filesContaining`, its read filter over the real file plane, and Drive's client reading it.
 * ⚠ The index is filled by hand, as a pass would have filled it; the pass has its own tests.
 */
class DocumentTextSearchIntegrationTest {

    private lateinit var filesRepository: FilesRepository
    private lateinit var appKoin: AppIntegrationKoin
    private val index = InMemoryTextIndex()

    @Before
    fun setup() {
        appKoin = startAppIntegrationKoin(clientId = "app.tenshu.drive.test", inference = InferenceFixture(textIndex = index))
        filesRepository = appKoin.get()
    }

    @After
    fun tearDown() {
        appKoin.stop()
    }

    private suspend fun switchOn() {
        val client: TenshuClient = appKoin.get()
        val docs = InferenceCapability.TEXT_IN_DOCUMENTS
        assertIs<TResult.Success<*>>(client.preferenceService.set(docs.realmConsent, true))
        assertIs<TResult.Success<*>>(client.preferenceService.setForDevice(docs.deviceConsent, true, INTEGRATION_DEVICE_ID))
    }

    /** Indexes [path]'s current content under [text], as a pass would. */
    private suspend fun indexed(path: String, text: String) {
        val contentId = filesRepository.contentIdOf(path)
        val g = index.generation()
        index.put(g, contentId, ExtractorStamp("plainText", 1), text, "textLayer", false)
        index.link(g, path, contentId)
    }

    /** The content id the realm's row names, read where production's liveness reads it. */
    private fun FilesRepository.contentIdOf(path: String): String {
        val proxy = appKoin.get<org.tenshu.core.common.proxy.ClientRegistry>().getExecutionContext("app.tenshu.drive.test")
        return checkNotNull(proxy.liveContentIdsAt(listOf(path))[path]) { "no content id for $path" }
    }

    @Test
    fun documentsComeBackAsRows_withTheirPassage() = runBlocking {
        filesRepository.uploadFile("mock://scan.txt", "/", "scan-17.txt")
        switchOn()
        indexed("/scan-17.txt", "reference invoice 2024-113 for the marmalade order")

        val found = assertIs<DocumentTextResult.Found>(TenshuDocumentTextSearch(appKoin.get(), filesRepository).search("marmalade", 10))

        val hit = found.hits.single()
        assertEquals("/scan-17.txt", hit.file.path)
        assertIs<FileModel.File>(hit.file)
        assert("marmalade" in hit.snippet) { hit.snippet }
    }

    /** ⚠ The refusals that name a cause come before the query's length: a switched-off device is told so. */
    @Test
    fun aShortQueryOnASwitchedOffDevice_isToldItIsOff_notThatTheQueryIsShort() = runBlocking {
        val result = TenshuDocumentTextSearch(appKoin.get(), filesRepository).search("東京", 10)

        assertEquals(DocumentTextResult.Unavailable(ContentSearchUnavailable.Reasons.NO_CONSENT), result)
    }

    @Test
    fun rowsThatCannotBeRead_areAFailure_neverNoHits() = runBlocking {
        filesRepository.uploadFile("mock://scan.txt", "/", "scan-17.txt")
        switchOn()
        indexed("/scan-17.txt", "the marmalade order")
        val unreadable = object : FilesRepository by filesRepository {
            override suspend fun filesAt(paths: List<String>): List<FileModel>? = null
        }

        assertEquals(DocumentTextResult.Failed, TenshuDocumentTextSearch(appKoin.get(), unreadable).search("marmalade", 10))
    }

    /** ⚠⚠ The search leaves the caller's context: on iOS that is the main thread, and the client is in-process. */
    @Test
    fun theSearchRunsInItsWorkContext_notTheCallers() = runBlocking {
        filesRepository.uploadFile("mock://scan.txt", "/", "scan-17.txt")
        switchOn()
        indexed("/scan-17.txt", "the marmalade order")
        var readIn: String? = null
        val recording = object : FilesRepository by filesRepository {
            override suspend fun filesAt(paths: List<String>): List<FileModel>? {
                readIn = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.CoroutineName]?.name
                return filesRepository.filesAt(paths)
            }
        }
        val search = TenshuDocumentTextSearch(appKoin.get(), recording, work = kotlinx.coroutines.CoroutineName("document-search"))

        assertIs<DocumentTextResult.Found>(search.search("marmalade", 10))
        assertEquals("document-search", readIn)
    }
}
