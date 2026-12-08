package app.tenshu.drive.integration

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import app.tenshu.drive.composeDesktopVmTest
import app.tenshu.drive.data.FilesRepository
import app.tenshu.drive.data.RepositoryResult
import app.tenshu.drive.data.TenshuFilesRepository
import app.tenshu.drive.integration.utils.IdlingFilesRepository
import app.tenshu.drive.integration.utils.InferenceFixture
import app.tenshu.drive.integration.utils.RepositoryIdling
import app.tenshu.drive.integration.utils.ScriptedPictureBackend
import app.tenshu.drive.integration.utils.startGlobalAppIntegrationKoin
import app.tenshu.drive.integration.utils.stopAppIntegrationKoin
import app.tenshu.drive.integration.utils.switchPictureSearchOn
import app.tenshu.drive.ui.App
import app.tenshu.ui.theme.TenshuTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.koin.core.context.GlobalContext
import org.koin.dsl.module
import org.tenshu.core.common.TenshuClient
import org.tenshu.inference.ModelProvenance
import org.tenshu.inference.proxy.InMemoryEmbeddingStore
import kotlin.test.assertTrue

/** Hang guard for the condition waits below; it only elapses on a genuine failure. */
private const val UI_WAIT_TIMEOUT_MS = 10_000L

/**
 * The whole of CS-0 in one window (`drive-content-search.md` §11): the real app and DI graph over
 * the real in-process proxy, with a scripted model and a hand-filled index standing in for the two
 * things a test machine does not have.
 *
 * `FilesScreenIntegrationTest.testSearchSaysWhyPicturesCouldNotBeSearched` is the other half: the
 * same window on a device with no model.
 */
class FileSearchPicturesUiTest {

    private val viewModelStoreOwner = object : ViewModelStoreOwner {
        override val viewModelStore: ViewModelStore = ViewModelStore()
    }
    private val idling = RepositoryIdling()
    private val embeddings = InMemoryEmbeddingStore()

    private val filesRepository: FilesRepository get() = GlobalContext.get().get()

    @Before
    fun setup() {
        startGlobalAppIntegrationKoin(
            clientId = "app.tenshu.drive.test",
            inference = InferenceFixture(backends = listOf(ScriptedPictureBackend()), embeddings = embeddings),
            // The static paged source, for the reason `FilesScreenIntegrationTest.setup` gives.
            additionalModules = listOf(
                module {
                    single<FilesRepository> {
                        IdlingFilesRepository(TenshuFilesRepository(get(), get(), get(), get()), idling)
                    }
                }
            ),
        )
    }

    @After
    fun tearDown() {
        stopAppIntegrationKoin()
    }

    private fun seed(fileName: String) = runBlocking {
        val result = filesRepository.uploadFile("mock://$fileName", "/", fileName)
        assertTrue(result is RepositoryResult.Success, "seeding $fileName: $result")
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aPictureThatLooksLikeTheQuery_isListedUnderItsOwnHeading_andOneFoundBothWaysOnlyOnce() =
        composeDesktopVmTest { vms ->
            // `cat.jpg` matches the query by name AND by look; `IMG_0042.jpg` only by look;
            // `invoice.jpg` by neither.
            seed("cat.jpg")
            seed("IMG_0042.jpg")
            seed("invoice.jpg")
            runBlocking {
                GlobalContext.get().get<TenshuClient>().switchPictureSearchOn()
                // What an index pass would have written. The query embeds to (1, 0, 0).
                embeddings.put("/cat.jpg", floatArrayOf(1f, 0f, 0f), ModelProvenance.Fake)
                embeddings.put("/IMG_0042.jpg", floatArrayOf(0.8f, 0.6f, 0f), ModelProvenance.Fake)
                embeddings.put("/invoice.jpg", floatArrayOf(0f, 0f, 1f), ModelProvenance.Fake)
            }

            vms.ownStore(viewModelStoreOwner.viewModelStore)
            registerIdlingResource(idling)
            setContent {
                TenshuTheme {
                    CompositionLocalProvider(LocalViewModelStoreOwner provides viewModelStoreOwner) { App() }
                }
            }
            awaitUi { onAllNodesWithText("Files").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("Files").performClick()

            onNodeWithText("Search").performClick()
            onNodeWithText("Search").performTextReplacement("cat")

            // ⚠ Condition waits: the debounce and the model call run on the view model's scope.
            // ⚠⚠ BOTH answers, names first. The two pipelines are independent, and counting
            // `cat.jpg` before its name hit has arrived would read 2 even with the dedup broken.
            awaitUi { onAllNodesWithText("cat.jpg").fetchSemanticsNodes().size >= 2 }
            awaitUi { onAllNodesWithText("Pictures that look like this").fetchSemanticsNodes().isNotEmpty() }

            // Each name is also a row of the folder listing behind the overlay, so a result adds one.
            onAllNodesWithText("IMG_0042.jpg").assertCountEquals(2) // listing + its picture hit
            onAllNodesWithText("cat.jpg").assertCountEquals(2) // listing + its name hit, NOT a third
            onAllNodesWithText("invoice.jpg").assertCountEquals(1) // listing only: it looks nothing like it
        }
}

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.awaitUi(condition: () -> Boolean) =
    waitUntil(timeoutMillis = UI_WAIT_TIMEOUT_MS, condition = condition)
