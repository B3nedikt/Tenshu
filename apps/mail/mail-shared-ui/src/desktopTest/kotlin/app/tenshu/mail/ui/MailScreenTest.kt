package app.tenshu.mail.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.text.LinkAnnotation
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
import app.tenshu.mail.model.MailPerson
import app.tenshu.mail.di.mailViewModelsModule
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.tenshu.mail.MailBodyFormat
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
    private fun mailScreenTest(
        repository: FakeMailRepository,
        uriHandler: UriHandler? = null,
        images: MailImages = CountingImages(),
        body: ComposeUiTest.() -> Unit,
    ) {
        startKoin {
            modules(
                module {
                    single<MailRepository> { repository }
                    single<MailFiles> { NoFiles }
                    single<MailImages> { images }
                },
                mailViewModelsModule(),
            )
        }
        try {
            runComposeUiTest(effectContext = NoMotion) {
                setContent {
                    if (uriHandler == null) {
                        TenshuTheme { MailSurface { MailScreen() } }
                    } else {
                        CompositionLocalProvider(LocalUriHandler provides uriHandler) { TenshuTheme { MailSurface { MailScreen() } } }
                    }
                }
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

    /** A body whose whole is not on this device says it is only the start. */
    @Test
    fun a_body_whose_whole_is_not_here_is_marked_as_its_start() {
        val partial = inbox.copy(fullBodyId = "body-c1")
        mailScreenTest(FakeMailRepository(listOf(partial))) {
            awaitText("Lunch on Friday")
            onNodeWithText("Lunch on Friday", useUnmergedTree = true).performClick()
            awaitText(onlyInBody)
            awaitText("The rest has not reached this device yet.")
        }
    }

    private val newsletter = """
        <html><head><style>h1 { color: red }</style><script>track()</script></head><body>
        <h1>Spring news</h1>
        <p>Our <b>garden</b> opens on <a href="https://garden.example/open?id=7">Saturday</a>.</p>
        <ul><li>Tulips</li><li>Daffodils</li></ul>
        <p><img src="https://tracker.example/open.gif" alt="Garden map"><img src="http://plain.example/x.gif" alt="Plain"></p>
        <a href="javascript:steal()">Unsubscribe</a>
        </body></html>
    """.trimIndent()

    private fun htmlRepository() = FakeMailRepository(
        listOf(inbox.copy(body = "Spring news Our garden opens", bodyFormat = MailBodyFormat.HTML, fullBodyId = "body-h1")),
    ).apply { pieces["body-h1"] = newsletter.encodeToByteArray() }

    /** ⚠⚠ An HTML body is rendered from its sanitised document: its text, never its markup or images. */
    @Test
    fun an_html_body_is_rendered_without_its_markup_or_images() = mailScreenTest(htmlRepository()) {
        awaitText("Lunch on Friday")
        onNodeWithText("Lunch on Friday", useUnmergedTree = true).performClick()
        awaitText("Daffodils")
        for (shown in listOf("Spring news", "garden", "Tulips", "•", "[Image: Garden map]", "Unsubscribe", "Images in this message are not loaded")) {
            awaitText(shown)
        }
        for (hidden in listOf("<", "track()", "color: red", "tracker.example")) {
            assertTrue(onAllNodesWithText(hidden, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isEmpty(), hidden)
        }
    }

    /** ⚠⚠ A link opens only after the user has seen its whole target, and a script link is no link. */
    @Test
    fun a_link_shows_its_target_and_opens_only_when_asked() {
        val opened = mutableListOf<String>()
        val handler = object : UriHandler {
            override fun openUri(uri: String) {
                opened += uri
            }
        }
        mailScreenTest(htmlRepository(), handler) {
            awaitText("Lunch on Friday")
            onNodeWithText("Lunch on Friday", useUnmergedTree = true).performClick()
            awaitText("Saturday")
            assertEquals(listOf("https://garden.example/open?id=7"), links().map { it.first })
            assertTrue(links().none { it.second.contains("Unsubscribe") }, "a javascript: link is plain text")

            clickLink("https://garden.example/open?id=7")
            awaitText("Open this link?")
            awaitText("https://garden.example/open?id=7")
            // The host stands on its own line.
            onNodeWithText("garden.example", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithText("Cancel", useUnmergedTree = true).performClick()
            waitForIdle()
            assertEquals(emptyList(), opened)

            clickLink("https://garden.example/open?id=7")
            awaitText("Open this link?")
            onNodeWithText("Open", useUnmergedTree = true).performClick()
            waitForIdle()
            assertEquals(listOf("https://garden.example/open?id=7"), opened)
        }
    }

    /** Every link on screen: its target, and the text it is in. */
    private fun ComposeUiTest.links(): List<Pair<String, String>> = linkAnnotations().map { (link, text) -> link.tag to text }

    private fun ComposeUiTest.clickLink(target: String) {
        val link = linkAnnotations().map { it.first }.first { it.tag == target }
        runOnUiThread { link.linkInteractionListener!!.onClick(link) }
    }

    private fun ComposeUiTest.linkAnnotations(): List<Pair<LinkAnnotation.Clickable, String>> =
        onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { node -> node.config[SemanticsProperties.Text] }
            .flatMap { text -> text.getLinkAnnotations(0, text.length).map { (it.item as LinkAnnotation.Clickable) to text.text } }

    /** ⚠⚠ Remote images load only when the user asks, and only the `https` ones. */
    @Test
    fun images_load_only_when_asked_and_only_over_https() {
        val images = CountingImages()
        mailScreenTest(htmlRepository(), images = images) {
            awaitText("Lunch on Friday")
            onNodeWithText("Lunch on Friday", useUnmergedTree = true).performClick()
            awaitText("[Image: Garden map]")
            awaitText("Load images")
            waitForIdle()
            assertEquals(emptyList(), images.asked, "nothing is fetched before the user asks")
            assertTrue(onAllNodesWithTag("mail-inline-image", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())

            onNodeWithText("Load images", useUnmergedTree = true).performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("mail-inline-image", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(listOf("https://tracker.example/open.gif"), images.asked)
            awaitText("[Image: Plain]")
            awaitText("were loaded from the sender's servers")
            assertTrue(onAllNodesWithText("Load images", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        }
    }

    /** Loading one message's images loads no other message's. */
    @Test
    fun loading_images_is_for_one_message_only() {
        val images = CountingImages()
        val second = FakeMailRepository.message("m2", "t1", MailFolder.INBOX, subject = "Lunch on Friday", body = "Second start", read = true)
            .copy(bodyFormat = MailBodyFormat.HTML, fullBodyId = "body-h2")
        val repository = htmlRepository().apply {
            stored.value = stored.value + second
            pieces["body-h2"] = "<p>Second letter</p><img src='https://second.example/b.gif' alt='Second'>".encodeToByteArray()
        }
        mailScreenTest(repository, images = images) {
            awaitText("Lunch on Friday")
            onAllNodesWithText("Lunch on Friday", useUnmergedTree = true)[0].performClick()
            awaitText("Second letter")
            awaitText("Daffodils")
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Load images", useUnmergedTree = true).fetchSemanticsNodes().size == 2 }
            onAllNodesWithText("Load images", useUnmergedTree = true)[0].performClick()
            waitUntil(timeoutMillis = 5_000) { images.asked.isNotEmpty() }
            waitForIdle()
            assertEquals(1, images.asked.size, "one message's images: ${images.asked}")
            assertEquals(1, onAllNodesWithText("Load images", useUnmergedTree = true).fetchSemanticsNodes().size)
        }
    }

    /** A click whose every fetch failed says so, and does not claim the images were loaded. */
    @Test
    fun images_that_could_not_be_loaded_are_said_to_be() {
        val failing = object : MailImages {
            override suspend fun load(source: String): ImageBitmap? = null
        }
        mailScreenTest(htmlRepository(), images = failing) {
            awaitText("Lunch on Friday")
            onNodeWithText("Lunch on Friday", useUnmergedTree = true).performClick()
            awaitText("Load images")
            onNodeWithText("Load images", useUnmergedTree = true).performClick()
            awaitText("could not be loaded")
            assertTrue(onAllNodesWithText("were loaded", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
            awaitText("[Image: Garden map]")
        }
    }

    /** ⚠⚠ Trusting a contact loads their images at once and from then on; asking again undoes it. */
    @Test
    fun always_loading_from_a_contact_is_stored_and_can_be_undone() {
        val images = CountingImages()
        val repository = htmlRepository()
        mailScreenTest(repository, images = images) {
            awaitText("Lunch on Friday")
            onNodeWithText("Lunch on Friday", useUnmergedTree = true).performClick()
            awaitText("Always load from Ana")
            waitForIdle()
            assertEquals(emptyList(), images.asked)

            onNodeWithText("Always load from Ana", useUnmergedTree = true).performClick()
            waitUntil(timeoutMillis = 5_000) { images.asked.isNotEmpty() }
            assertEquals(setOf("fp-ana"), repository.alwaysFrom.value)
            awaitText("Images from Ana always load")
            assertTrue(onAllNodesWithText("Load images", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())

            onNodeWithText("Ask each time", useUnmergedTree = true).performClick()
            waitUntil(timeoutMillis = 5_000) { repository.alwaysFrom.value.isEmpty() }
        }
    }

    /** ⚠⚠ A choice that could not be stored is taken back, rather than shown as made. */
    @Test
    fun always_loading_that_could_not_be_stored_is_taken_back() {
        val repository = htmlRepository().apply { failImagesAlwaysFrom = true }
        mailScreenTest(repository, images = CountingImages()) {
            awaitText("Lunch on Friday")
            onNodeWithText("Lunch on Friday", useUnmergedTree = true).performClick()
            awaitText("Always load from Ana")
            onNodeWithText("Always load from Ana", useUnmergedTree = true).performClick()
            waitForIdle()
            awaitText("Always load from Ana")
            assertTrue(onAllNodesWithText("Images from Ana always load", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        }
    }

    /** A message from a trusted contact loads its images when it opens, with no click. */
    @Test
    fun a_trusted_contacts_images_load_when_the_message_opens() {
        val images = CountingImages()
        val repository = htmlRepository().apply { alwaysFrom.value = setOf("fp-ana") }
        mailScreenTest(repository, images = images) {
            awaitText("Lunch on Friday")
            onNodeWithText("Lunch on Friday", useUnmergedTree = true).performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("mail-inline-image", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(listOf("https://tracker.example/open.gif"), images.asked)
        }
    }

    /** ⚠⚠ An internet sender's address is whatever the message claims: it is never offered trust. */
    @Test
    fun an_internet_sender_is_never_offered_always_loading() {
        val images = CountingImages()
        val repository = htmlRepository().apply {
            stored.value = stored.value.map { it.copy(summary = it.summary.copy(sender = MailPerson("", "ana@example.org", "Ana"))) }
            // Even a stored blank entry must not match an internet sender.
            alwaysFrom.value = setOf("")
        }
        mailScreenTest(repository, images = images) {
            awaitText("Lunch on Friday")
            onNodeWithText("Lunch on Friday", useUnmergedTree = true).performClick()
            awaitText("Load images")
            waitForIdle()
            assertTrue(onAllNodesWithText("Always load from", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
            assertEquals(emptyList(), images.asked)
        }
    }

    private class CountingImages : MailImages {
        val asked = mutableListOf<String>()

        override suspend fun load(source: String): ImageBitmap? {
            asked += source
            return ImageBitmap(8, 8)
        }
    }

    /** A draft the composer cannot open closes it with a reason, not in silence. */
    @Test
    fun a_draft_whose_body_is_not_here_says_why_it_did_not_open() {
        val draft = FakeMailRepository.message("d1", "t9", MailFolder.DRAFTS, own = true, subject = "Half a letter")
            .copy(fullBodyId = "body-c9", wholeBody = false)
        mailScreenTest(FakeMailRepository(listOf(draft))) {
            awaitText("Drafts")
            onNodeWithText("Drafts", useUnmergedTree = true).performClick()
            awaitText("Half a letter")
            onNodeWithText("Half a letter", useUnmergedTree = true).performClick()
            awaitText("This draft has not fully reached this device yet.")
        }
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

    /**
     * A draft kept by closing the composer is published for the user's other devices at once; a
     * discarded one is not.
     */
    @Test
    fun a_draft_kept_on_close_is_published_and_a_discarded_one_is_not() {
        val repository = FakeMailRepository(listOf(inbox))
        mailScreenTest(repository) {
            awaitText("Lunch on Friday")
            onNodeWithText("New message", useUnmergedTree = true).performClick()
            awaitText("Write your message")
            onAllNodes(hasSetTextAction())[2].performTextInput("half a thought")
            onNodeWithText("Lunch on Friday", useUnmergedTree = true).performClick()
            awaitText(onlyInBody)
            waitUntil(timeoutMillis = 5_000) { repository.published.isNotEmpty() }
            val kept = repository.stored.value.single { it.summary.draft }.summary.messageId
            assertEquals(listOf(kept), repository.published)

            onNodeWithText("New message", useUnmergedTree = true).performClick()
            awaitText("Write your message")
            onAllNodes(hasSetTextAction())[2].performTextInput("never mind")
            onNodeWithText("Discard", useUnmergedTree = true).performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Write your message", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
            waitForIdle()
            assertEquals(listOf(kept), repository.published, "a discarded draft was published")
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
