package app.tenshu.mail.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.di.mailViewModelsModule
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
 * The Mail panes, rendered. What the view-model tests cannot see: that the screen is readable,
 * and that leaving a composer by clicking elsewhere keeps what was typed.
 */
@OptIn(ExperimentalTestApi::class)
class MailScreenTest {

    private object NoFiles : MailFiles {
        override suspend fun pick(maxBytes: Long): PickedFile? = null
        override suspend fun save(suggestedName: String, bytes: ByteArray): Boolean = false
    }

    /** The screen over [repository], with the real view-model graph resolving the panes. */
    private fun mailScreenTest(repository: FakeMailRepository, body: ComposeUiTest.() -> Unit) {
        startKoin {
            modules(
                module {
                    single<MailRepository> { repository }
                    single<MailFiles> { NoFiles }
                },
                mailViewModelsModule(),
            )
        }
        try {
            runComposeUiTest(effectContext = NoMotion) {
                setContent { TenshuTheme { MailSurface { MailScreen() } } }
                body()
            }
        } finally {
            stopKoin()
        }
    }

    private fun ComposeUiTest.awaitText(text: String) = waitUntil(timeoutMillis = 5_000) {
        onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    private val inbox = FakeMailRepository.message("m1", "t1", MailFolder.INBOX, subject = "Lunch on Friday", body = "Are you free at noon? I booked the table by the window for four.", read = false)

    /** Past the forty characters a row previews, so it is on screen only once the conversation is open. */
    private val onlyInBody = "by the window for four."

    @Test
    fun a_conversation_opens_from_its_row_and_shows_the_body() = mailScreenTest(FakeMailRepository(listOf(inbox))) {
        awaitText("Lunch on Friday")
        onNodeWithText("Lunch on Friday", useUnmergedTree = true).performClick()
        awaitText(onlyInBody)
        onNodeWithText(onlyInBody, substring = true, useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun leaving_a_composer_by_opening_a_conversation_keeps_what_was_typed() {
        val repository = FakeMailRepository(listOf(inbox))
        mailScreenTest(repository) {
            awaitText("Lunch on Friday")
            onNodeWithText("New message", useUnmergedTree = true).performClick()
            awaitText("Write your message")
            // The body is the third text field: the search field is the first, the subject the second.
            onAllNodes(hasSetTextAction())[2].performTextInput("half a thought")
            onNodeWithText("Lunch on Friday", useUnmergedTree = true).performClick()
            awaitText(onlyInBody)
            waitUntil(timeoutMillis = 5_000) { repository.stored.value.any { it.summary.draft } }
            assertEquals("half a thought", repository.stored.value.single { it.summary.draft }.body)
        }
    }

    @Test
    fun a_search_finds_a_message_in_another_folder_by_its_body_and_opens_it() {
        val archived = FakeMailRepository.message(
            "m2", "t2", MailFolder.ARCHIVE, subject = "Invoice for March", at = 2_000,
            body = "Thanks for your order. The reference you asked for is marzipan-42.",
        )
        mailScreenTest(FakeMailRepository(listOf(inbox, archived))) {
            awaitText("Lunch on Friday")
            // The Inbox is showing; the archived message is not in it.
            assertTrue(onAllNodesWithText("Invoice for March", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())

            onAllNodes(hasSetTextAction())[0].performTextInput("MARZIPAN")
            awaitText("Invoice for March")
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText("Lunch on Friday", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
            }
            // The row names its folder, beside the sidebar's own "Archive".
            assertEquals(2, onAllNodesWithText("Archive", useUnmergedTree = true).fetchSemanticsNodes().size)

            onNodeWithText("Invoice for March", useUnmergedTree = true).performClick()
            awaitText("marzipan-42")

            onNodeWithContentDescription("Clear search", useUnmergedTree = true).performClick()
            awaitText("Lunch on Friday")
        }
    }

    @Test
    fun a_search_nothing_matches_says_so_and_choosing_a_folder_leaves_it() = mailScreenTest(FakeMailRepository(listOf(inbox))) {
        awaitText("Lunch on Friday")
        onAllNodes(hasSetTextAction())[0].performTextInput("zebra")
        awaitText("No messages match")

        // Choosing a folder leaves the search for that folder.
        onNodeWithText("Drafts", useUnmergedTree = true).performClick()
        awaitText("Nothing here")
        assertTrue(onAllNodesWithText("No messages match", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        assertTrue(onAllNodesWithText("zebra", useUnmergedTree = true).fetchSemanticsNodes().isEmpty(), "the field kept the query")
    }

    @Test
    fun the_panes_are_drawn_on_the_themes_background() = mailScreenTest(FakeMailRepository()) {
        var background = Color.Unspecified
        setContent {
            TenshuTheme {
                background = MaterialTheme.colorScheme.background
                MailSurface { MailScreen() }
            }
        }
        awaitText("Select a conversation")
        val pixels = onRoot().captureToImage().toPixelMap()
        // The bottom-right corner is empty pane: nothing but the surface is drawn there.
        assertEquals(background.toArgb(), pixels[pixels.width - 4, pixels.height - 4].toArgb(), "the empty pane is not the theme's background")
        assertTrue(background != Color.Unspecified)
    }
}
