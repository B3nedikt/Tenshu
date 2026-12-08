package app.tenshu.drive.integration

import app.tenshu.drive.data.FilesRepository
import app.tenshu.drive.data.PictureSearchResult
import app.tenshu.drive.data.TenshuPictureSearch
import app.tenshu.drive.data.FileModel
import app.tenshu.drive.integration.utils.AppIntegrationKoin
import app.tenshu.drive.integration.utils.InferenceFixture
import app.tenshu.drive.integration.utils.ScriptedPictureBackend
import app.tenshu.drive.integration.utils.switchPictureSearchOn
import app.tenshu.drive.integration.utils.startAppIntegrationKoin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.tenshu.core.common.TenshuClient
import org.tenshu.inference.ModelProvenance
import org.tenshu.inference.SemanticSearchUnavailable
import org.tenshu.inference.proxy.InMemoryEmbeddingStore
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Picture hits in file search, over the real in-process proxy chain
 * (`drive-content-search.md` CS-0).
 *
 * ⚠⚠ What only this level can show: that Drive's **client graph** reaches the inference service
 * at all. `getService` throws on a schema the client never registered, and a typed refusal only
 * parses as [SemanticSearchUnavailable] when the client knows that type — neither is visible to a
 * test that hands the view model a fake source.
 */
class PictureSearchIntegrationTest {

    private lateinit var filesRepository: FilesRepository
    private lateinit var appKoin: AppIntegrationKoin

    /** The proxy's vector store — a test that wants hits puts vectors here, as an index pass would. */
    private val embeddings = InMemoryEmbeddingStore()

    @Before
    fun setup() {
        appKoin = startAppIntegrationKoin(
            clientId = "app.tenshu.drive.test",
            inference = InferenceFixture(backends = listOf(ScriptedPictureBackend()), embeddings = embeddings),
        )
        filesRepository = appKoin.get()
    }

    private suspend fun upload(parent: String, name: String) {
        filesRepository.uploadFile(uriString = "mock://$name", parentPath = parent, fileName = name)
    }

    @After
    fun tearDown() {
        appKoin.stop()
    }

    @Test
    fun filesAt_returnsTheNamedRows_andOnlyThose() = runBlocking {
        filesRepository.createFolder("/pics")
        filesRepository.uploadFile(uriString = "mock://a.jpg", parentPath = "/pics", fileName = "a.jpg")
        filesRepository.uploadFile(uriString = "mock://b.jpg", parentPath = "/pics", fileName = "b.jpg")
        filesRepository.uploadFile(uriString = "mock://top.jpg", parentPath = "/", fileName = "top.jpg")

        val rows = assertNotNull(
            filesRepository.filesAt(listOf("/pics/b.jpg", "/top.jpg", "/pics/never-existed.jpg")),
            "the rows were read",
        )

        assertEquals(setOf("/pics/b.jpg", "/top.jpg"), rows.map { it.path }.toSet())
        assertEquals(setOf("b.jpg", "top.jpg"), rows.map { it.name }.toSet(), "each row is a full search row")
    }

    @Test
    fun filesAt_nothingAsked_isNothingFound() = runBlocking {
        assertEquals(emptyList(), filesRepository.filesAt(emptyList()))
    }

    @Test
    fun filesAt_aPathWhoseFolderIsGone_isAbsent_notAFailedRead() = runBlocking {
        upload("/", "top.jpg")

        val rows = assertNotNull(
            filesRepository.filesAt(listOf("/no-such-folder/deep/a.jpg", "/top.jpg", "/top.jpg")),
            "a missing folder is a missing row, and the rows that exist still come back",
        )

        assertEquals(listOf("/top.jpg"), rows.map { it.path }, "once, though it was asked for twice")
    }

    @Test
    fun aDeviceThatHasNotSwitchedPictureSearchOn_getsANamedRefusal_notAnEmptyResult() = runBlocking {
        filesRepository.uploadFile(uriString = "mock://cat.jpg", parentPath = "/", fileName = "cat.jpg")
        val search = TenshuPictureSearch(appKoin.get(), filesRepository)

        val result = search.search("a cat", limit = 5)

        // ⚠ A model is here but nobody has said yes, which is every device until Settings →
        // Models is visited. The proxy must say so, and Drive's client must be able to read it.
        val refusal = assertIs<PictureSearchResult.Unavailable>(result, "got $result")
        assertEquals(SemanticSearchUnavailable.Reasons.NO_CONSENT, refusal.reason)
    }

    @Test
    fun consentedButNeverIndexed_isANamedRefusalToo() = runBlocking {
        appKoin.get<TenshuClient>().switchPictureSearchOn()

        val result = TenshuPictureSearch(appKoin.get(), filesRepository).search("a cat", limit = 5)

        val refusal = assertIs<PictureSearchResult.Unavailable>(result, "got $result")
        assertEquals(SemanticSearchUnavailable.Reasons.NOT_INDEXED, refusal.reason)
    }

    @Test
    fun picturesThatLookLikeTheQuery_comeBackAsRows_bestFirst_andOnlyTheLiveOnes() = runBlocking {
        filesRepository.createFolder("/pics")
        upload("/pics", "a-near.jpg")
        upload("/", "z-nearest.jpg")
        upload("/pics", "unrelated.jpg")
        appKoin.get<TenshuClient>().switchPictureSearchOn()
        // What an index pass would have written. The query vector is `SCRIPTED_QUERY_VECTOR`, (1, 0, 0).
        embeddings.put("/z-nearest.jpg", floatArrayOf(1f, 0f, 0f), ModelProvenance.Fake)
        embeddings.put("/pics/a-near.jpg", floatArrayOf(0.8f, 0.6f, 0f), ModelProvenance.Fake)
        embeddings.put("/pics/unrelated.jpg", floatArrayOf(0f, 0f, 1f), ModelProvenance.Fake)
        // Indexed once, deleted since: the index still ranks it, the file plane no longer has it.
        embeddings.put("/pics/deleted-since.jpg", floatArrayOf(0.99f, 0.1f, 0f), ModelProvenance.Fake)

        val result = TenshuPictureSearch(appKoin.get(), filesRepository).search("a cat", limit = 10)

        val found = assertIs<PictureSearchResult.Found>(result, "got $result")
        assertEquals(
            listOf("/z-nearest.jpg", "/pics/a-near.jpg"),
            found.files.map { it.path },
            "the index's order, over rows the file plane still has, without the poor match",
        )
        assertTrue(found.files.all { it is FileModel.File && it.name.isNotEmpty() }, "each hit is a full search row")
    }

    @Test
    fun rowsThatCannotBeRead_areAFailure_neverNoHits() = runBlocking {
        upload("/", "cat.jpg")
        appKoin.get<TenshuClient>().switchPictureSearchOn()
        embeddings.put("/cat.jpg", floatArrayOf(1f, 0f, 0f), ModelProvenance.Fake)
        val unreadable = object : FilesRepository by filesRepository {
            override suspend fun filesAt(paths: List<String>): List<FileModel>? = null
        }

        val result = TenshuPictureSearch(appKoin.get(), unreadable).search("a cat", limit = 10)

        assertEquals(PictureSearchResult.Failed, result, "the index found a picture; the rows did not come back")
    }

    @Test
    fun anEmptyQuery_asksNothing_andIsNotARefusal() = runBlocking {
        val search = TenshuPictureSearch(appKoin.get(), filesRepository)

        assertEquals(PictureSearchResult.Found(emptyList()), search.search("   ", limit = 5))
    }
}
