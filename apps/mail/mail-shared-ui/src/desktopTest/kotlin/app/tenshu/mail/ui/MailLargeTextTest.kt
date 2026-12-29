package app.tenshu.mail.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.di.mailViewModelsModule
import app.tenshu.ui.layout.WindowHeightSizeClass
import app.tenshu.ui.layout.WindowWidthSizeClass
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.tenshu.mail.MailFolder
import org.tenshu.ui.test.NoMotion

/**
 * Mail on a phone on its side and at large text: the layout counts the height and the text size,
 * the composer scrolls with a message field that keeps its height, and the small buttons are
 * full-size touch targets.
 */
@OptIn(ExperimentalTestApi::class)
class MailLargeTextTest {

    private object NoFiles : MailFiles {
        override suspend fun pick(maxBytes: Long): PickedFile? = null
        override suspend fun save(suggestedName: String, bytes: ByteArray): Boolean = false
        override suspend fun pickImport(): app.tenshu.mail.data.MailImportSource? = null
    }

    private object NoImages : MailImages {
        override suspend fun load(source: String): ImageBitmap? = null
        override suspend fun decode(bytes: ByteArray): ImageBitmap? = null
    }

    private val inbox = FakeMailRepository.message("m1", "t1", MailFolder.INBOX, subject = "Lunch on Friday", body = "Are you free?", read = false)

    private fun mail(width: Int, height: Int, fontScale: Float, body: ComposeUiTest.() -> Unit) {
        startKoin {
            modules(
                module {
                    single<MailRepository> { FakeMailRepository(listOf(inbox)) }
                    single<MailFiles> { NoFiles }
                    single<MailImages> { NoImages }
                },
                mailViewModelsModule(),
            )
        }
        try {
            runDesktopComposeUiTest(width = width, height = height, effectContext = NoMotion) {
                setContent {
                    TenshuTheme {
                        val density = LocalDensity.current
                        CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                            MailSurface { MailScreen() }
                        }
                    }
                }
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("Lunch on Friday", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
                body()
            }
        } finally {
            stopKoin()
        }
    }

    @Test
    fun a_short_window_or_large_text_shows_fewer_panes() {
        // As before at the usual size and height.
        assertEquals(MailLayout.THREE_PANE, mailLayoutFor(WindowWidthSizeClass.Expanded))
        // A phone on its side is wide but short: no three panes.
        assertEquals(MailLayout.TWO_PANE, mailLayoutFor(WindowWidthSizeClass.Expanded, WindowHeightSizeClass.Compact))
        assertEquals(MailLayout.TWO_PANE, mailLayoutFor(WindowWidthSizeClass.Medium, WindowHeightSizeClass.Compact))
        // Large text takes one pane away.
        assertEquals(MailLayout.TWO_PANE, mailLayoutFor(WindowWidthSizeClass.Expanded, fontScale = 2f))
        assertEquals(MailLayout.PHONE, mailLayoutFor(WindowWidthSizeClass.Medium, fontScale = 2f))
        assertEquals(MailLayout.PHONE, mailLayoutFor(WindowWidthSizeClass.Expanded, WindowHeightSizeClass.Compact, 2f))
        assertEquals(MailLayout.PHONE, mailLayoutFor(WindowWidthSizeClass.Compact, fontScale = 2f))
    }

    /** A phone on its side at twice the text size: the composer's Send is still reachable. */
    @Test
    fun on_a_phone_on_its_side_at_large_text_the_composer_scrolls_to_send() = mail(width = 800, height = 360, fontScale = 2f) {
        onNodeWithTag("mail-compose-fab").performClick()
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithText("Send", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        val field = onNodeWithTag("mail-compose-body").performScrollTo().assertIsDisplayed()
        val fieldHeight = field.fetchSemanticsNode().boundsInRoot.height
        assertTrue(fieldHeight >= COMPOSER_BODY_MIN_HEIGHT.value, "the message field is $fieldHeight px tall")
        onNode(hasText("Send") and hasClickAction()).performScrollTo().assertIsDisplayed()
    }

    /**
     * The star on a row is drawn at the full icon-button size, not squeezed to 28 dp, and is a
     * 48 dp touch target. Compose widens a small node's hit area to 48 dp on its own, so the
     * touch bounds alone would pass a squeezed button: the drawn size is what tells them apart.
     */
    @Test
    fun the_star_on_a_row_is_a_full_size_touch_target() = mail(width = 420, height = 800, fontScale = 1f) {
        val star = SemanticsMatcher("a row's star") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("star-") == true
        }
        val node = onNode(star).assertExists().fetchSemanticsNode()
        val drawn = node.boundsInRoot
        assertTrue(drawn.width >= 40f && drawn.height >= 40f, "the star is drawn at ${drawn.width} x ${drawn.height}")
        val touch = node.touchBoundsInRoot
        assertTrue(touch.width >= 48f && touch.height >= 48f, "the star's target is ${touch.width} x ${touch.height}")
    }

    /**
     * ⚠ Large text on a tablet is the phone layout, so it gets the phone's search: the menu button
     * in the bar and the full-screen view, whatever the width says.
     */
    @Test
    fun a_tablet_at_large_text_searches_as_a_phone_does() = mail(width = 700, height = 900, fontScale = 1.5f) {
        onNodeWithTag("mail-menu", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("mail-search", useUnmergedTree = true).performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("mail-search-back", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        onNode(hasSetTextAction()).performTextInput("lunch")
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("mail-filter-unread", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("mail-filter-unread", useUnmergedTree = true).assertIsDisplayed()
    }
}
