package app.tenshu.control.ui.screens.recovery

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import app.tenshu.control.data.SyncRepository
import app.tenshu.control.ui.screens.sync.FakeSyncRepository
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import org.tenshu.ui.test.NoMotion

/**
 * Typing a recovery phrase back in at font scale 2.0 in a landscape phone
 * window. Every one of the 24 fields and the Recover button can be scrolled to, and the fields
 * sit two to a row so each has room for its number and its word.
 */
@OptIn(ExperimentalTestApi::class)
class RecoveryScreenLargeTextTest {

    private val store = ViewModelStore()

    @AfterTest
    fun tearDown() {
        store.clear()
        stopKoin()
    }

    @Test
    fun everyFieldAndTheRecoverButtonCanBeReached() =
        runDesktopComposeUiTest(width = 640, height = 360, effectContext = NoMotion) {
            startKoin {
                modules(module {
                    single<SyncRepository> { FakeSyncRepository() }
                    viewModel { RecoveryViewModel(get()) }
                })
            }
            val owner = object : ViewModelStoreOwner {
                override val viewModelStore: ViewModelStore = store
            }
            setContent {
                CompositionLocalProvider(
                    LocalViewModelStoreOwner provides owner,
                    LocalDensity provides Density(1f, fontScale = 2f),
                ) {
                    TenshuTheme { RecoveryScreen(onBack = {}, onComplete = {}) }
                }
            }
            waitForIdle()

            val fields = onAllNodes(hasSetTextAction())
            assertEquals(24, fields.fetchSemanticsNodes().size)
            fields[23].performScrollTo().assertIsDisplayed()

            // Two columns: the third field starts a new row instead of sitting beside the second.
            val first = fields[0].performScrollTo().getBoundsInRoot()
            val third = fields[2].getBoundsInRoot()
            assertTrue(third.top >= first.bottom, "field 3 ($third) must be below field 1 ($first)")

            onNode(hasText("Recover") and !hasSetTextAction()).performScrollTo().assertIsDisplayed()
        }

    @Test
    fun columnsFollowWidthAndFontScale() {
        assertEquals(4, mnemonicGridColumns(560.dp, 1f))
        assertEquals(2, mnemonicGridColumns(360.dp, 1f), "a phone in portrait gets two columns")
        assertEquals(2, mnemonicGridColumns(560.dp, 2f), "large text gets two columns")
    }
}
