package app.tenshu.mail.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import app.tenshu.ui.layout.LocalWindowWidthSizeClass
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.di.mailViewModelsModule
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
 * The mailbox at a phone's and a tablet's width (`mail-private-email-service.md` §9 *The phone
 * apps' layout*): one screen at a time with the folders in a drawer, list and conversation side by
 * side on a tablet, and the three desktop panes from 840 dp up. Rendered in a real window of each
 * width, so `TenshuTheme` decides the size class exactly as it does on a device.
 */
@OptIn(ExperimentalTestApi::class)
class MailPhoneLayoutTest {

    private object NoFiles : MailFiles {
        override suspend fun pick(maxBytes: Long): PickedFile? = null
        override suspend fun save(suggestedName: String, bytes: ByteArray): Boolean = false
        override suspend fun pickImport(): app.tenshu.mail.data.MailImportSource? = null
    }

    private object NoImages : MailImages {
        override suspend fun load(source: String): ImageBitmap? = null
        override suspend fun decode(bytes: ByteArray): ImageBitmap? = null
    }

    private val inbox = FakeMailRepository.message("m1", "t1", MailFolder.INBOX, subject = "Lunch on Friday", body = "Are you free at noon? I booked the table by the window for four.", read = false)
    private val second = FakeMailRepository.message("m3", "t3", MailFolder.INBOX, subject = "Tickets", body = "Got them.")
    private val sent = FakeMailRepository.message("m2", "t2", MailFolder.SENT, subject = "Train times", body = "The 8:15 is the one that stops at the lake.")

    /** Past what a row previews, so it is on screen only once the conversation is open. */
    private val onlyInBody = "by the window for four."

    private fun mailAtWidth(
        width: Int,
        repository: FakeMailRepository = FakeMailRepository(listOf(inbox, second, sent)),
        body: ComposeUiTest.() -> Unit,
    ) {
        startKoin {
            modules(
                module {
                    single<MailRepository> { repository }
                    single<MailFiles> { NoFiles }
                    single<MailImages> { NoImages }
                },
                mailViewModelsModule(),
            )
        }
        try {
            runDesktopComposeUiTest(width = width, height = 900, effectContext = NoMotion) {
                setContent { TenshuTheme { MailSurface { MailScreen() } } }
                awaitText("Lunch on Friday")
                body()
            }
        } finally {
            stopKoin()
        }
    }

    private fun ComposeUiTest.awaitText(text: String) = waitUntil(timeoutMillis = 5_000) {
        onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    private fun ComposeUiTest.awaitGone(text: String) = waitUntil(timeoutMillis = 5_000) {
        onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
    }

    /**
     * Whether a node with [tag] is on screen. ⚠ Not "in the tree": a closed drawer keeps its
     * content composed, off the edge of the window.
     */
    private fun ComposeUiTest.isShown(tag: String): Boolean =
        onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
            runCatching { onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed() }.isSuccess

    @Test
    fun the_widths_pick_the_layouts() {
        assertEquals(MailLayout.PHONE, mailLayoutFor(WindowWidthSizeClass.Compact))
        assertEquals(MailLayout.TWO_PANE, mailLayoutFor(WindowWidthSizeClass.Medium))
        assertEquals(MailLayout.THREE_PANE, mailLayoutFor(WindowWidthSizeClass.Expanded))
        assertEquals(MailLayout.THREE_PANE, mailLayoutFor(WindowWidthSizeClass.ExtraLarge))
    }

    /** On a phone a row opens the conversation in place of the list, and back returns to the list. */
    @Test
    fun on_a_phone_a_conversation_replaces_the_list_and_back_returns_to_it() = mailAtWidth(PHONE) {
        onNodeWithTag("mail-title", useUnmergedTree = true).assertTextEquals("Inbox")
        // The folders are in the drawer, not beside the list.
        assertTrue(!isShown("mail-own-addresses"), "the sidebar is not on screen until the drawer opens")

        onNodeWithText("Lunch on Friday", useUnmergedTree = true).performClick()
        awaitText(onlyInBody)
        onNodeWithText(onlyInBody, substring = true, useUnmergedTree = true).assertIsDisplayed()
        // Full screen: the list, its search field and the compose button have gone.
        assertTrue(!isShown("mail-compose-fab"), "the list's compose button is not over the conversation")
        assertTrue(!isShown("mail-menu"), "the conversation has a way back, not the drawer")
        // The actions sit on their own row under the subject, rather than squeezing it.
        onNodeWithTag("conversation-actions", useUnmergedTree = true).assertIsDisplayed()

        onNodeWithTag("mail-back", useUnmergedTree = true).performClick()
        awaitGone(onlyInBody)
        onNodeWithTag("mail-compose-fab", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText("Tickets", useUnmergedTree = true).assertIsDisplayed()
    }

    /** The drawer holds the folders; choosing one closes it and shows that folder's list. */
    @Test
    fun on_a_phone_the_drawer_opens_a_folder() = mailAtWidth(PHONE) {
        onNodeWithTag("mail-menu", useUnmergedTree = true).performClick()
        waitUntil(timeoutMillis = 5_000) { isShown("mail-own-addresses") }
        onNodeWithTag("mail-drawer", useUnmergedTree = true).assertIsDisplayed()
        // The floating button writes a message; the drawer does not offer a second one.
        assertTrue(onAllNodesWithText("New message", useUnmergedTree = true).fetchSemanticsNodes().size == 1, "one compose control")
        // Its name for a screen reader: the drawn text alone gives the button none.
        onNodeWithTag("mail-compose-fab").assertContentDescriptionEquals("New message")

        onNodeWithText("Sent", useUnmergedTree = true).performClick()
        awaitText("Train times")
        awaitGone("Tickets")
        onNodeWithTag("mail-title", useUnmergedTree = true).assertTextEquals("Sent")
        waitUntil(timeoutMillis = 5_000) { !isShown("mail-own-addresses") }
    }

    /**
     * The floating button opens the composer full screen, and back from it keeps what was typed:
     * a composer is never dropped, on a phone as on the desktop.
     */
    @Test
    fun on_a_phone_back_from_the_composer_saves_the_draft() {
        val repository = FakeMailRepository(listOf(inbox, sent))
        mailAtWidth(PHONE, repository) {
            onNodeWithTag("mail-compose-fab", useUnmergedTree = true).performClick()
            awaitText("Write your message")
            onNodeWithTag("mail-title", useUnmergedTree = true).assertTextEquals("New message")
            // The composer alone is on screen: its subject is the first field, its body the second.
            onAllNodes(hasSetTextAction())[1].performTextInput("half a thought")

            onNodeWithTag("mail-back", useUnmergedTree = true).performClick()
            waitUntil(timeoutMillis = 5_000) { repository.stored.value.any { it.summary.draft } }
            assertEquals("half a thought", repository.stored.value.single { it.summary.draft }.body)
            awaitGone("Write your message")
            onNodeWithTag("mail-compose-fab", useUnmergedTree = true).assertIsDisplayed()
        }
    }

    /** A tablet in portrait keeps list and conversation side by side, with the folders in the drawer. */
    @Test
    fun on_a_tablet_the_list_stays_beside_the_conversation() = mailAtWidth(TABLET) {
        assertTrue(isShown("mail-menu"), "the folders are behind the drawer")
        assertTrue(!isShown("mail-own-addresses"), "the sidebar is not on screen")
        awaitText("Select a conversation")

        onNodeWithText("Lunch on Friday", useUnmergedTree = true).performClick()
        awaitText(onlyInBody)
        onNodeWithText(onlyInBody, substring = true, useUnmergedTree = true).assertIsDisplayed()
        // The list is still there, and so is the button that writes a message.
        onNodeWithText("Tickets", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("mail-compose-fab", useUnmergedTree = true).assertIsDisplayed()
        assertTrue(!isShown("mail-back"), "nothing to go back to: the list is on screen")
    }

    /**
     * ⚠⚠ A rotation crosses widths (a phone in landscape is Medium): the open composer moves to
     * where the new layout puts it, with what was typed, rather than being rebuilt empty.
     */
    @Test
    fun a_layout_change_keeps_the_open_composer_and_what_was_typed() {
        startKoin {
            modules(
                module {
                    single<MailRepository> { FakeMailRepository(listOf(inbox, second, sent)) }
                    single<MailFiles> { NoFiles }
                    single<MailImages> { NoImages }
                },
                mailViewModelsModule(),
            )
        }
        try {
            runDesktopComposeUiTest(width = TABLET, height = 900, effectContext = NoMotion) {
                var sizeClass by mutableStateOf(WindowWidthSizeClass.Medium)
                setContent {
                    TenshuTheme {
                        CompositionLocalProvider(LocalWindowWidthSizeClass provides sizeClass) {
                            MailSurface { MailScreen() }
                        }
                    }
                }
                awaitText("Lunch on Friday")
                onNodeWithTag("mail-compose-fab", useUnmergedTree = true).performClick()
                awaitText("Write your message")
                // Beside the list: the search field first, then the subject and the body.
                onAllNodes(hasSetTextAction())[2].performTextInput("half a thought")

                sizeClass = WindowWidthSizeClass.Compact
                waitUntil(timeoutMillis = 5_000) { isShown("mail-back") }
                awaitText("half a thought")
                onNodeWithText("half a thought", useUnmergedTree = true).assertIsDisplayed()

                sizeClass = WindowWidthSizeClass.Expanded
                waitUntil(timeoutMillis = 5_000) { isShown("mail-own-addresses") }
                onNodeWithText("half a thought", useUnmergedTree = true).assertIsDisplayed()
            }
        } finally {
            stopKoin()
        }
    }

    /** ⚠ The desktop window keeps its three panes: no drawer, no floating button, the sidebar's own. */
    @Test
    fun a_desktop_window_keeps_the_three_panes() = mailAtWidth(DESKTOP) {
        onNodeWithTag("mail-own-addresses", useUnmergedTree = true).assertIsDisplayed()
        awaitText("Select a conversation")
        assertTrue(!isShown("mail-menu"), "no drawer on the desktop")
        assertTrue(!isShown("mail-compose-fab"), "no floating button on the desktop")
        assertTrue(!isShown("mail-rail-INBOX"), "no rail on the desktop: the whole menu is beside the list")
        onNodeWithText("New message", useUnmergedTree = true).assertIsDisplayed()
    }

    /**
     * On a phone the search bar is the top bar: tapping it opens the full-screen search view over
     * the list, typing shows the chips and the results there, a chip narrows them, and the view's
     * back arrow returns to the folder with the search emptied.
     */
    @Test
    fun on_a_phone_the_search_bar_opens_a_full_screen_search() = mailAtWidth(PHONE) {
        onNodeWithTag("mail-title", useUnmergedTree = true).assertTextEquals("Inbox")
        onNodeWithText("Search mail", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText("Search mail", useUnmergedTree = true).performClick()
        waitUntil(timeoutMillis = 5_000) { isShown("mail-search-back") }
        assertTrue(!isShown("mail-compose-fab"), "the search view covers the floating button")
        assertTrue(!isShown("mail-title"), "the search view covers the list")

        onNode(hasSetTextAction()).performTextInput("lunch")
        awaitText("Lunch on Friday")
        onNodeWithTag("mail-filter-unread", useUnmergedTree = true).assertIsDisplayed()
        // The one match is unread: the chip keeps it, and the starred chip leaves nothing.
        onNodeWithTag("mail-filter-starred", useUnmergedTree = true).performClick()
        awaitText("No messages match")
        onNodeWithTag("mail-filter-starred", useUnmergedTree = true).performClick()
        awaitText("Lunch on Friday")

        onNodeWithTag("mail-search-back", useUnmergedTree = true).performClick()
        waitUntil(timeoutMillis = 5_000) { isShown("mail-compose-fab") }
        onNodeWithText("Tickets", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText("Search mail", useUnmergedTree = true).assertIsDisplayed()
    }

    /** A result read from the search view goes back to the search view, its results still there. */
    @Test
    fun on_a_phone_back_from_a_result_returns_to_the_results() = mailAtWidth(PHONE) {
        onNodeWithText("Search mail", useUnmergedTree = true).performClick()
        waitUntil(timeoutMillis = 5_000) { isShown("mail-search-back") }
        onNode(hasSetTextAction()).performTextInput("lunch")
        awaitText("Lunch on Friday")
        onNodeWithText("Lunch on Friday", useUnmergedTree = true).performClick()
        awaitText(onlyInBody)
        onNodeWithTag("mail-back", useUnmergedTree = true).performClick()
        awaitGone(onlyInBody)
        waitUntil(timeoutMillis = 5_000) { isShown("mail-search-back") }
        onNodeWithText("Lunch on Friday", useUnmergedTree = true).assertIsDisplayed()
        // Opening a result remembered the search: an empty search view offers it.
        onNodeWithTag("mail-search-back", useUnmergedTree = true).performClick()
        waitUntil(timeoutMillis = 5_000) { isShown("mail-compose-fab") }
        onNodeWithText("Search mail", useUnmergedTree = true).performClick()
        waitUntil(timeoutMillis = 5_000) { isShown("mail-recent-searches") }
        onNodeWithText("lunch", useUnmergedTree = true).performClick()
        awaitText("Lunch on Friday")
    }

    /** The menu's order: Inbox, then Starred, then the other system folders; each group ends in a create row. */
    @Test
    fun on_a_phone_the_menu_lists_starred_after_the_inbox() = mailAtWidth(PHONE) {
        onNodeWithTag("mail-menu", useUnmergedTree = true).performClick()
        waitUntil(timeoutMillis = 5_000) { isShown("mail-drawer") }
        fun top(text: String) = onAllNodes(hasText(text) and hasAnyAncestor(hasTestTag("mail-drawer")), useUnmergedTree = true)
            .fetchSemanticsNodes().single().boundsInRoot.top
        val inbox = top("Inbox")
        val starred = top("Starred")
        val drafts = top("Drafts")
        assertTrue(inbox < starred && starred < drafts, "Inbox, Starred, Drafts: $inbox, $starred, $drafts")
        onNodeWithTag("mail-create-folder", useUnmergedTree = true).assertExists()
        onNodeWithTag("mail-create-label", useUnmergedTree = true).assertExists()
    }

    /** A tablet's rail opens the views used most; the rest of the menu is in the drawer. */
    @Test
    fun on_a_tablet_the_rail_opens_a_view() = mailAtWidth(TABLET) {
        onNodeWithTag("mail-rail-${MailFolder.SENT}", useUnmergedTree = true).performClick()
        awaitText("Train times")
        awaitGone("Tickets")
        onNodeWithTag("mail-title", useUnmergedTree = true).assertTextEquals("Sent")
    }

    /** From a tablet's width up, results take the list's place under the docked bar. */
    @Test
    fun on_the_desktop_results_take_the_lists_place() = mailAtWidth(DESKTOP) {
        onNode(hasSetTextAction()).performTextInput("train")
        awaitText("Train times")
        awaitGone("Tickets")
        onNodeWithTag("mail-filter-unread", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithContentDescription("Clear search", useUnmergedTree = true).performClick()
        awaitText("Tickets")
    }

    /**
     * ⚠⚠ Docked, the bar stays open while the field is in use. Material's field drops its focus
     * about 100 ms after the bar closes, and a bar that closed on the first keystroke once a recent
     * search existed stopped the typing there.
     */
    @Test
    fun on_the_desktop_typing_keeps_the_field_once_a_search_is_remembered() = mailAtWidth(DESKTOP) {
        onNode(hasSetTextAction()).performTextInput("train")
        onNode(hasSetTextAction()).performImeAction()
        awaitText("Train times")
        onNodeWithContentDescription("Clear search", useUnmergedTree = true).performClick()
        awaitText("Tickets")

        onNode(hasSetTextAction()).performClick()
        waitUntil(timeoutMillis = 5_000) { isShown("mail-recent-searches") }
        onNode(hasSetTextAction()).performTextInput("t")
        mainClock.advanceTimeBy(500)
        onNode(hasSetTextAction()).assertIsFocused()
        waitUntil(timeoutMillis = 5_000) { !isShown("mail-recent-searches") }
    }

    private companion object {
        /** A phone in portrait: `Compact`. */
        const val PHONE = 400

        /** A tablet in portrait: `Medium`. */
        const val TABLET = 720

        /** The default desktop window: `Expanded`. */
        const val DESKTOP = 1024
    }
}
