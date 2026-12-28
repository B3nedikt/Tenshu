package app.tenshu.photos.ui

import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import app.tenshu.ingest.IngestSourceInfo
import app.tenshu.photos.data.MockPhotosRepository
import app.tenshu.photos.edit.EditorTab
import app.tenshu.photos.edit.PhotoEditorViewModel
import app.tenshu.photos.model.Photo
import app.tenshu.photos.time.DateWords
import app.tenshu.photos.time.PhotoDates
import app.tenshu.photos.ui.components.PHOTO_TILE_TAG
import app.tenshu.photos.ui.components.PhotoTile
import app.tenshu.photos.ui.screens.editor.ComposePhotoEditRenderer
import app.tenshu.photos.ui.screens.editor.EDITOR_CANVAS_TAG
import app.tenshu.photos.ui.screens.editor.PhotoEditorRoute
import app.tenshu.photos.ui.screens.editor.editorTabTag
import app.tenshu.photos.ui.screens.editor.writeArgbRows
import app.tenshu.photos.ui.screens.settings.SettingsScreen
import app.tenshu.photos.ui.screens.settings.SettingsUiState
import app.tenshu.ui.image.ImageEncodeFormat
import app.tenshu.ui.image.encodeToBytes
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.setMain
import org.tenshu.ui.test.NoMotion
import org.tenshu.viewmodel.test.OwnedViewModels
import org.tenshu.viewmodel.test.closeAndResetMain

/**
 * Photos on a short window (a phone on its side) at the largest text: what must stay reachable,
 * and what a screen reader must be able to name.
 */
@OptIn(ExperimentalTestApi::class)
class PhotosLargeTextTest {

    // The editor's view model runs on `Dispatchers.Main`, which a desktop test has none of.
    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest fun tearDown() = viewModels.closeAndResetMain()

    private val viewModels = OwnedViewModels()

    @Composable
    private fun LargeText(content: @Composable () -> Unit) {
        val density = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
            TenshuTheme { content() }
        }
    }

    private fun source(id: String, enabled: Boolean = true) = IngestSourceInfo(
        sourceId = id,
        appId = "app.tenshu.drive",
        displayName = id,
        kind = "GALLERY",
        enabled = enabled,
        status = "UP_TO_DATE",
        pendingCount = 0,
        lastRunAtMs = 0,
        lastError = "",
    )

    @Test
    fun theLegalRowsAreReachableWhenControlCannotBeReached() = runDesktopComposeUiTest(
        width = SHORT_WIDTH,
        height = SHORT_HEIGHT,
        effectContext = NoMotion,
    ) {
        setContent {
            LargeText {
                SettingsScreen(state = SettingsUiState(loading = false, readFailed = true), onToggle = { _, _ -> }, onRetry = {})
            }
        }
        onNodeWithText("Try again").performScrollTo().assertIsDisplayed()
        onNodeWithText("Privacy policy").performScrollTo().assertIsDisplayed()
        onNodeWithText("Open-source licences").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun theLegalRowsAreReachableUnderAListOfSources() = runDesktopComposeUiTest(
        width = SHORT_WIDTH,
        height = SHORT_HEIGHT,
        effectContext = NoMotion,
    ) {
        setContent {
            LargeText {
                SettingsScreen(
                    state = SettingsUiState(sources = listOf(source("Camera"), source("Screenshots")), loading = false),
                    onToggle = { _, _ -> },
                    onRetry = {},
                )
            }
        }
        // A lazy list: scrolled to the row, which is not composed until it is near.
        onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Open-source licences"))
        onNodeWithText("Open-source licences").assertIsDisplayed()
    }

    @Test
    fun everySettingsSwitchIsNamedByItsRow() = runDesktopComposeUiTest(
        width = SHORT_WIDTH,
        height = SHORT_HEIGHT,
        effectContext = NoMotion,
    ) {
        val toggled = mutableListOf<Pair<String, Boolean>>()
        setContent {
            LargeText {
                SettingsScreen(
                    state = SettingsUiState(sources = listOf(source("Camera")), loading = false),
                    onToggle = { id, on -> toggled += id to on },
                    onRetry = {},
                )
            }
        }
        onNode(hasScrollToIndexAction()).performScrollToNode(isToggleable() and hasText("Skip photos already in Tenshu"))
        onNode(isToggleable() and hasText("Skip photos already in Tenshu")).assertIsDisplayed()
        onNode(hasScrollToIndexAction()).performScrollToNode(isToggleable() and hasText("Play videos in the grid"))
        onNode(isToggleable() and hasText("Play videos in the grid")).assertIsDisplayed()
        onNode(hasScrollToIndexAction()).performScrollToNode(isToggleable() and hasText("Camera"))
        onNode(isToggleable() and hasText("Camera")).performClick()
        assertEquals(listOf("Camera" to false), toggled)
    }

    @Test
    fun aTileIsNamedByItsKindAndDay() = runDesktopComposeUiTest(effectContext = NoMotion) {
        val takenAt = 1_734_436_800_000L
        setContent {
            TenshuTheme {
                PhotoTile(photo = Photo("/Camera/IMG_0421.jpg", takenAt, isVideo = false), loadPreview = { _, _ -> null }, onClick = {})
            }
        }
        val day = PhotoDates.dayLabel(takenAt, DateWords.English)
        onNodeWithTag(PHOTO_TILE_TAG).assert(
            SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Photo, $day")),
        )
    }

    @Test
    fun onAShortWindowTheToolsSitBesideThePhoto() = runDesktopComposeUiTest(
        width = 800,
        height = SHORT_HEIGHT,
        effectContext = NoMotion,
    ) {
        val photo = Photo("/Camera/IMG_1.jpg", capturedAtMs = 42_000L, isVideo = false, contentId = "c1")
        val repo = MockPhotosRepository(photos = listOf(photo)).apply { originals[photo.path] = grey() }
        val vm = viewModels.own(PhotoEditorViewModel(repo, photo, ComposePhotoEditRenderer()))
        setContent { LargeText { PhotoEditorRoute(vm, onClose = {}, onSaved = { _, _ -> }) } }

        waitUntil(timeoutMillis = 10_000) {
            onAllNodesWithTag(EDITOR_CANVAS_TAG).fetchSemanticsNodes().isNotEmpty()
        }
        val canvas = onNodeWithTag(EDITOR_CANVAS_TAG).fetchSemanticsNode().boundsInRoot
        assertTrue(canvas.height >= SHORT_HEIGHT / 2f, "the photo keeps the height there is: $canvas")

        val markup = onNodeWithTag(editorTabTag(EditorTab.MARKUP))
        markup.performScrollTo().assertIsDisplayed()
        val tab = markup.fetchSemanticsNode().boundsInRoot
        assertTrue(tab.left >= canvas.right, "the tools are beside the photo, not under it: tab $tab, photo $canvas")
        for (name in listOf("Perspective", "Filters")) {
            val layouts = mutableListOf<TextLayoutResult>()
            onNodeWithText(name, useUnmergedTree = true).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult]
                .action?.invoke(layouts)
            val layout = layouts.single()
            assertTrue(layout.lineCount == 1 && !layout.isLineEllipsized(0), "$name is broken or cut off")
        }
    }

    /** Names wider together than the panel: they stay whole and the row scrolls to the last. */
    @Test
    fun theMarkupToolsScrollWhenTheirNamesDoNotFit() = runDesktopComposeUiTest(
        width = 800,
        height = SHORT_HEIGHT,
        effectContext = NoMotion,
    ) {
        val photo = Photo("/Camera/IMG_1.jpg", capturedAtMs = 42_000L, isVideo = false, contentId = "c1")
        val repo = MockPhotosRepository(photos = listOf(photo)).apply { originals[photo.path] = grey() }
        val vm = viewModels.own(PhotoEditorViewModel(repo, photo, ComposePhotoEditRenderer()))
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2.6f)) {
                TenshuTheme { PhotoEditorRoute(vm, onClose = {}, onSaved = { _, _ -> }) }
            }
        }
        waitUntil(timeoutMillis = 10_000) {
            onAllNodesWithTag(EDITOR_CANVAS_TAG).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag(editorTabTag(EditorTab.MARKUP)).performScrollTo().performClick()
        waitForIdle()
        for (name in listOf("Highlighter", "Text")) {
            val layouts = mutableListOf<TextLayoutResult>()
            onNodeWithText(name, useUnmergedTree = true).performScrollTo().assertIsDisplayed().fetchSemanticsNode()
                .config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
            val drawn = layouts.single()
            assertTrue(drawn.size.width >= drawn.multiParagraph.intrinsics.maxIntrinsicWidth.toInt(), "$name is cut off: ${drawn.size}")
        }
    }

    /** Half of an upright phone's split screen: short, and too narrow for a photo beside the tools. */
    @Test
    fun onAShortNarrowWindowThePhotoKeepsItsWidth() = runDesktopComposeUiTest(
        width = 411,
        height = 400,
        effectContext = NoMotion,
    ) {
        val photo = Photo("/Camera/IMG_1.jpg", capturedAtMs = 42_000L, isVideo = false, contentId = "c1")
        val repo = MockPhotosRepository(photos = listOf(photo)).apply { originals[photo.path] = grey() }
        val vm = viewModels.own(PhotoEditorViewModel(repo, photo, ComposePhotoEditRenderer()))
        setContent { TenshuTheme { PhotoEditorRoute(vm, onClose = {}, onSaved = { _, _ -> }) } }

        waitUntil(timeoutMillis = 10_000) {
            onAllNodesWithTag(EDITOR_CANVAS_TAG).fetchSemanticsNodes().isNotEmpty()
        }
        val canvas = onNodeWithTag(EDITOR_CANVAS_TAG).fetchSemanticsNode().boundsInRoot
        assertTrue(canvas.width >= 300f && canvas.height >= 100f, "the photo is squeezed out: $canvas")
    }

    /** A plain mid-grey photograph. */
    private fun grey(): ByteArray = androidx.compose.ui.graphics.ImageBitmap(320, 240)
        .apply { writeArgbRows(IntArray(320 * 240) { 0xFF808080.toInt() }, 0, 240) }
        .encodeToBytes(ImageEncodeFormat.PNG)

    private companion object {
        const val SHORT_WIDTH = 640
        const val SHORT_HEIGHT = 360
    }
}
