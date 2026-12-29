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
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.model.MailAttachmentInfo
import app.tenshu.mail.model.MailPerson
import app.tenshu.mail.di.mailViewModelsModule
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
        override suspend fun pickImport(): app.tenshu.mail.data.MailImportSource? = null
    }

    /** The screen over [repository], with the real view-model graph resolving the panes. */
    private fun mailScreenTest(
        repository: FakeMailRepository,
        uriHandler: UriHandler? = null,
        images: MailImages = CountingImages(),
        files: MailFiles = NoFiles,
        body: ComposeUiTest.() -> Unit,
    ) {
        startKoin {
            modules(
                module {
                    single<MailRepository> { repository }
                    single<MailFiles> { files }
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

    /**
     * "Mark all as read" asks first, naming how many, and marks nothing until confirmed; once
     * nothing here is unread it is gone.
     */
    @Test
    fun mark_all_as_read_asks_first_and_then_marks_the_folder_read() {
        val second = FakeMailRepository.message("m2", "t2", MailFolder.INBOX, subject = "Tickets", body = "Got them.", read = false)
        val repository = FakeMailRepository(listOf(inbox, second))
        mailScreenTest(repository) {
            awaitText("Lunch on Friday")
            onNodeWithTag("mark-all-read", useUnmergedTree = true).performClick()
            awaitText("All 2 unread messages here")
            onNodeWithText("Cancel", useUnmergedTree = true).performClick()
            waitForIdle()
            assertTrue(runBlocking { repository.messages().first() }.none { it.read }, "cancelling marked mail read")

            onNodeWithTag("mark-all-read", useUnmergedTree = true).performClick()
            onNodeWithText("Mark as read", useUnmergedTree = true).performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("mark-all-read", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
            assertTrue(runBlocking { repository.messages().first() }.all { it.read })
        }
    }

    /**
     * ⚠⚠ While Control builds the thread index the screen says the mail is being made ready, never
     * "Nothing here", and withholds the counts (`mail-mailbox-thread-index.md` §10.3). Once the
     * build is stamped, an empty folder is empty.
     */
    @Test
    fun a_mailbox_whose_index_is_being_built_says_so_and_an_empty_one_once_built_is_empty() {
        val repository = FakeMailRepository()
        repository.indexState.value = app.tenshu.mail.model.MailIndexState(generation = 0L, leaseUntilEpochMs = Long.MAX_VALUE)
        mailScreenTest(repository) {
            awaitText("Getting your mail ready")
            onNodeWithTag("mail-counting", useUnmergedTree = true).assertIsDisplayed()
            assertTrue(onAllNodesWithText("Nothing here", useUnmergedTree = true).fetchSemanticsNodes().isEmpty(), "a build under way read as an empty folder")

            repository.indexState.value = app.tenshu.mail.model.MailIndexState(generation = 1L, leaseUntilEpochMs = 0L)
            awaitText("Nothing here")
            assertTrue(onAllNodesWithText("Getting your mail ready", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
            assertTrue(onAllNodesWithTag("mail-counting", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        }
    }

    /** A build that has stopped says so, and "Show mail so far" shows what is there, said to be incomplete. */
    @Test
    fun a_build_that_stopped_offers_the_mail_so_far() {
        val repository = FakeMailRepository(listOf(inbox))
        repository.indexState.value = app.tenshu.mail.model.MailIndexState(generation = 0L, leaseUntilEpochMs = 0L)
        mailScreenTest(repository) {
            awaitText("Your mail is not ready yet")
            assertTrue(onAllNodesWithText("Lunch on Friday", useUnmergedTree = true).fetchSemanticsNodes().isEmpty(), "a partial index was shown as the folder")
            onNodeWithText("Show mail so far", useUnmergedTree = true).performClick()
            awaitText("Lunch on Friday")
            onNodeWithTag("mail-index-incomplete", useUnmergedTree = true).assertIsDisplayed()
        }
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
            override suspend fun decode(bytes: ByteArray): ImageBitmap? = null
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

    private class CountingImages(private val decodes: Boolean = true) : MailImages {
        val asked = mutableListOf<String>()
        val decoded = mutableListOf<Int>()

        override suspend fun load(source: String): ImageBitmap? {
            asked += source
            return ImageBitmap(8, 8)
        }

        override suspend fun decode(bytes: ByteArray): ImageBitmap? {
            decoded += bytes.size
            return if (decodes) ImageBitmap(8, 8) else null
        }
    }

    /** One message with the part `Logo@Example` its body draws, and a report it does not. */
    private val logo = MailAttachmentInfo("a-logo", "logo.png", "image/png", sizeBytes = 5, unavailable = false, inlineCid = "Logo@Example")

    private fun logoRepository(vararg more: app.tenshu.mail.model.MailMessageDetail) = FakeMailRepository(
        listOf(
            inbox.copy(
                body = "Our logo:", bodyFormat = MailBodyFormat.HTML, fullBodyId = "body-c1",
                attachments = listOf(logo, MailAttachmentInfo("a-report", "report.pdf", "application/pdf", sizeBytes = 9, unavailable = false)),
            ),
        ) + more,
    ).apply {
        pieces["body-c1"] = "<p>Our logo:</p><p><img src=\"cid:logo%40example\" alt=\"Logo\"></p>".encodeToByteArray()
        pieces["a-logo"] = byteArrayOf(1, 2, 3, 4, 5)
    }

    /**
     * ⚠⚠ A message draws only its own parts: a reply in the thread naming the same `Content-ID`
     * shows a placeholder, never the other message's image.
     */
    @Test
    fun a_message_never_draws_another_messages_part() {
        val images = CountingImages()
        val reply = FakeMailRepository.message("m2", "t1", MailFolder.INBOX, subject = "Lunch on Friday", body = "Look:")
            .copy(bodyFormat = MailBodyFormat.HTML, fullBodyId = "body-c2")
        mailScreenTest(logoRepository(reply).apply { pieces["body-c2"] = "<p>Look:</p><p><img src=\"cid:logo@example\" alt=\"Borrowed\"></p>".encodeToByteArray() }, images = images) {
            awaitText("Lunch on Friday")
            onAllNodesWithText("Lunch on Friday", useUnmergedTree = true).onFirst().performClick()
            awaitText("Look:")
            awaitText("Our logo:")
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("mail-inline-image", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            waitForIdle()
            assertEquals(1, onAllNodesWithTag("mail-inline-image", useUnmergedTree = true).fetchSemanticsNodes().size)
            awaitText("[Image: Borrowed]")
        }
    }

    /** A part the body names but that cannot be drawn stays listed, so it can still be saved. */
    @Test
    fun a_part_that_cannot_be_drawn_stays_an_attachment() {
        val images = CountingImages(decodes = false)
        mailScreenTest(logoRepository(), images = images) {
            awaitText("Lunch on Friday")
            onNodeWithText("Lunch on Friday", useUnmergedTree = true).performClick()
            awaitText("Our logo:")
            waitUntil(timeoutMillis = 5_000) { images.decoded.isNotEmpty() }
            awaitText("logo.png")
            awaitText("[Image: Logo]")
            assertTrue(onAllNodesWithTag("mail-inline-image", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        }
    }

    /**
     * ⚠⚠ A part of the message that the body names (`cid:`) is drawn without asking, fetches
     * nothing, and is not listed again as an attachment; another attachment still is.
     */
    @Test
    fun an_image_of_the_message_itself_is_drawn_in_place_without_asking() {
        val images = CountingImages()
        mailScreenTest(logoRepository(), images = images) {
            awaitText("Lunch on Friday")
            onNodeWithText("Lunch on Friday", useUnmergedTree = true).performClick()
            awaitText("Our logo:")
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("mail-inline-image", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(listOf(5), images.decoded)
            assertEquals(emptyList(), images.asked, "nothing is fetched")
            awaitText("report.pdf")
            for (hidden in listOf("logo.png", "Load images", "not loaded")) {
                assertTrue(onAllNodesWithText(hidden, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isEmpty(), hidden)
            }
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

    /** A chosen mbox is imported message by message, and the sidebar says how many. */
    @Test
    fun import_mail_imports_the_chosen_file_and_says_how_many() {
        val repository = FakeMailRepository(listOf(inbox))
        val mbox = "From a@x Thu\nSubject: one\n\n1\n\nFrom b@x Thu\nSubject: two\n\n2\n".encodeToByteArray()
        val files = object : MailFiles by NoFiles {
            override suspend fun pickImport(): app.tenshu.mail.data.MailImportSource =
                object : app.tenshu.mail.data.MailImportSource {
                    override suspend fun read(onChunk: suspend (chunk: ByteArray, length: Int) -> Unit) = onChunk(mbox, mbox.size)
                }
        }
        mailScreenTest(repository, files = files) {
            awaitText("Lunch on Friday")
            onNodeWithText("Import mail…", useUnmergedTree = true).performScrollTo().performClick()
            awaitText("Imported: 2.")
            assertEquals(listOf("Subject: one\n\n1\n", "Subject: two\n\n2\n"), repository.imported.map { it.decodeToString() })
        }
    }

    /**
     * Before importing, the user is asked whether the address the file's mail was delivered to is
     * theirs: "Yes" adds it and imports with it, "No" imports without, and nothing is imported
     * while the question is open.
     */
    @Test
    fun the_import_asks_whether_the_files_mailbox_is_the_users() {
        val mbox = "From a@x Thu\nDelivered-To: me@example.org\nSubject: one\n\n1\n".encodeToByteArray()
        for (mine in listOf(true, false)) {
            val repository = FakeMailRepository(listOf(inbox))
            val files = object : MailFiles by NoFiles {
                override suspend fun pickImport(): app.tenshu.mail.data.MailImportSource =
                    object : app.tenshu.mail.data.MailImportSource {
                        override suspend fun read(onChunk: suspend (chunk: ByteArray, length: Int) -> Unit) = onChunk(mbox, mbox.size)
                    }
            }
            mailScreenTest(repository, files = files) {
                awaitText("Lunch on Friday")
                onNodeWithText("Import mail…", useUnmergedTree = true).performScrollTo().performClick()
                awaitText("Is this your address?")
                assertTrue(repository.imported.isEmpty())
                onNodeWithText(if (mine) "Yes, it's mine" else "No").performClick()
                awaitText("Imported: 1.")
                val expected = if (mine) setOf("me@example.org") else emptySet()
                assertEquals(expected, repository.own.value)
                assertEquals(listOf(expected), repository.importedOwn)
            }
        }
    }

    /**
     * ⚠⚠ An import never runs without the user's addresses: filing stays once imported. When
     * they cannot be read nothing is imported; when the user's "Yes" cannot be saved, this import
     * still uses it. Both are said.
     */
    @Test
    fun an_import_never_files_without_the_users_addresses() {
        val mbox = "From a@x Thu\nDelivered-To: me@example.org\nSubject: one\n\n1\n".encodeToByteArray()
        val files = object : MailFiles by NoFiles {
            override suspend fun pickImport(): app.tenshu.mail.data.MailImportSource =
                object : app.tenshu.mail.data.MailImportSource {
                    override suspend fun read(onChunk: suspend (chunk: ByteArray, length: Int) -> Unit) = onChunk(mbox, mbox.size)
                }
        }
        val unreadable = FakeMailRepository(listOf(inbox)).apply { ownReadFails = true }
        mailScreenTest(unreadable, files = files) {
            awaitText("Lunch on Friday")
            onNodeWithText("Import mail…", useUnmergedTree = true).performScrollTo().performClick()
            awaitText("Your addresses could not be read, so nothing was imported. Try again.")
            assertTrue(unreadable.imported.isEmpty())
        }
        val unsaved = FakeMailRepository(listOf(inbox)).apply { ownWriteFails = true }
        mailScreenTest(unsaved, files = files) {
            awaitText("Lunch on Friday")
            onNodeWithText("Import mail…", useUnmergedTree = true).performScrollTo().performClick()
            awaitText("Is this your address?")
            onNodeWithText("Yes, it's mine").performClick()
            awaitText("Imported: 1.")
            awaitText("Your address was used for this import but could not be saved.")
            assertEquals(listOf(setOf("me@example.org")), unsaved.importedOwn)
        }
    }

    /** The user's own addresses are listed, added to and taken from in their dialog. */
    @Test
    fun the_users_own_addresses_are_added_and_removed() = mailScreenTest(FakeMailRepository(listOf(inbox))) {
        awaitText("Lunch on Friday")
        onNodeWithText("Your addresses…").performScrollTo().performClick()
        onNodeWithTag("mail-own-address-field").performTextInput("Me@Example.org")
        onNodeWithText("Add").performClick()
        awaitText("me@example.org")
        onNodeWithContentDescription("Remove me@example.org").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("me@example.org").fetchSemanticsNodes().isEmpty() }
    }

    /**
     * An address to receive internet mail at is registered from its dialog: a name, on `tenshu.me`
     * alone, and each of the registry's refusals says why.
     */
    @Test
    fun an_address_is_registered_to_receive_internet_mail() {
        val repository = FakeMailRepository(listOf(inbox))
        mailScreenTest(repository) {
            awaitText("Lunch on Friday")
            onNodeWithText("Receive internet mail…").performScrollTo().performClick()
            awaitText("No address yet.")
            // The one domain on offer.
            onNodeWithTag("mail-receiving-domain").assertTextEquals("@tenshu.me")
            onNodeWithTag("mail-receiving-field").performTextInput("Me.B")
            onNodeWithTag("mail-receiving-register").performClick()
            awaitText("Registered. Mail to this address now reaches your Inbox.")
            awaitText("me.b@tenshu.me")
            assertEquals(listOf("me.b@tenshu.me"), repository.registerCalls)
            // The field is cleared for the next address.
            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasTestTag("mail-receiving-field") and hasText("Me.B")).fetchSemanticsNodes().isEmpty()
            }

            // A second in a row clears the field too, though it ends as the first did.
            onNodeWithTag("mail-receiving-field").performTextInput("me2")
            onNodeWithTag("mail-receiving-register").performClick()
            awaitText("me2@tenshu.me")
            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasTestTag("mail-receiving-field") and hasText("me2")).fetchSemanticsNodes().isEmpty()
            }

            // Each of the registry's refusals, in its own words.
            for ((answer, words) in listOf(
                app.tenshu.mail.model.AddressRegistration.TAKEN to "This address is not available. Someone has it, or it was given up before, and a given-up address never goes to anyone else.",
                app.tenshu.mail.model.AddressRegistration.LIMIT to "Your account already has me.b@tenshu.me, and each account has one address for now. If its mail does not arrive here, register that address on this device.",
                app.tenshu.mail.model.AddressRegistration.YEARLY_LIMIT to "You have registered as many new addresses as one account can in a year. You can still take back one you gave up in the last 30 days.",
                app.tenshu.mail.model.AddressRegistration.RESERVED to "That name is reserved. Choose another.",
                app.tenshu.mail.model.AddressRegistration.NOT_ALLOWED to "The mail server does not hand out this address. Check the name and try again.",
            )) {
                repository.registration = answer
                onNodeWithTag("mail-receiving-field").performTextClearance()
                onNodeWithTag("mail-receiving-field").performTextInput("ana")
                onNodeWithTag("mail-receiving-register").performClick()
                awaitText(words)
            }

            // Closed and opened again: the last outcome is not shown.
            onNodeWithText("Done").performClick()
            onNodeWithText("Receive internet mail…").performScrollTo().performClick()
            awaitText("me.b@tenshu.me")
            assertTrue(onAllNodesWithTag("mail-receiving-outcome").fetchSemanticsNodes().isEmpty())

            // Removed: off the list, and said so.
            val before = onAllNodesWithTag("mail-receiving-address").fetchSemanticsNodes().size
            onAllNodesWithTag("mail-receiving-release")[0].performClick()
            // ⚠⚠ It asks first, and says what removing means: given up, the user's to take back for 30 days, then nobody's.
            awaitText("Give up me.b@tenshu.me? New mail to it will be refused from then on. You can take it back for 30 days. After that nobody can register it again, not even you.")
            assertTrue(repository.releaseCalls.isEmpty())
            onNodeWithTag("mail-receiving-release-confirm").performClick()
            awaitText("Removed. New mail to this address is refused; mail already on its way still arrives. The account that gave an address up can register it again for 30 days after that.")
            assertEquals(listOf("me.b@tenshu.me"), repository.releaseCalls)
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("mail-receiving-address").fetchSemanticsNodes().size == before - 1 }
        }
    }

    /** The registry's rules are said as the name is typed, and nothing is asked until it passes them. */
    @Test
    fun the_name_field_says_what_the_rules_refuse_before_asking() {
        val repository = FakeMailRepository(listOf(inbox))
        mailScreenTest(repository) {
            awaitText("Lunch on Friday")
            onNodeWithText("Receive internet mail…").performScrollTo().performClick()
            awaitText("No address yet.")
            for ((typed, words) in listOf(
                "an" to "Use at least 3 letters or digits.",
                "a.b" to "Use at least 3 letters or digits.",
                "a".repeat(41) to "Use at most 40 characters.",
                "ana+news" to "Use only the letters a to z, digits, and . _ or -.",
                "ana@tenshu.me" to "Use only the letters a to z, digits, and . _ or -.",
                ".ana" to "Start and end with a letter or a digit.",
                "ana..b" to "Put a letter or a digit between two of . _ and -.",
                "Ad.Min" to "That name is reserved. Choose another.",
            )) {
                onNodeWithTag("mail-receiving-field").performTextClearance()
                onNodeWithTag("mail-receiving-field").performTextInput(typed)
                onNodeWithTag("mail-receiving-rule").assertTextEquals(words)
                onNodeWithTag("mail-receiving-register").assertIsNotEnabled()
            }
            onNodeWithTag("mail-receiving-field").performTextClearance()
            assertTrue(onAllNodesWithTag("mail-receiving-rule").fetchSemanticsNodes().isEmpty(), "an empty field says nothing")
            onNodeWithTag("mail-receiving-field").performTextInput("ana.b")
            assertTrue(onAllNodesWithTag("mail-receiving-rule").fetchSemanticsNodes().isEmpty())
            onNodeWithTag("mail-receiving-register").assertIsEnabled()
            assertTrue(repository.registerCalls.isEmpty(), "nothing was asked of the registry")
        }
    }

    /** *Rotate key* asks first, and only the confirmation rotates. */
    @Test
    fun the_inbox_key_is_rotated_only_after_the_user_confirms() {
        val repository = FakeMailRepository(listOf(inbox))
        repository.receiving.value = setOf("me@example.org")
        mailScreenTest(repository) {
            awaitText("Lunch on Friday")
            onNodeWithText("Receive internet mail…").performScrollTo().performClick()
            awaitText("me@example.org")

            onNodeWithTag("mail-receiving-rotate").performClick()
            awaitText("Rotate the inbox key?")
            onNodeWithText("Cancel").performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("mail-receiving-rotate-confirm").fetchSemanticsNodes().isEmpty() }
            assertEquals(0, repository.rotateCalls, "cancelled: nothing rotated")

            onNodeWithTag("mail-receiving-rotate").performClick()
            onNodeWithTag("mail-receiving-rotate-confirm").performClick()
            awaitText("Key rotated.")
            assertEquals(1, repository.rotateCalls)
        }
    }

    /** Held internet mail is said whatever else the check did: nothing else shows it. */
    @Test
    fun a_check_says_how_much_internet_mail_could_not_be_opened() {
        val repository = FakeMailRepository(listOf(inbox))
        repository.syncSummary = repository.syncSummary.copy(received = 1, held = 2)
        mailScreenTest(repository) {
            awaitText("Lunch on Friday")
            onNodeWithContentDescription("Check for mail").performClick()
            awaitText("1 received, 0 delivered. Messages that could not be opened on this device: 2.")
        }
    }

    /** ⚠⚠ Verified only on a DMARC pass; a failed check names the address it could not confirm. */
    @Test
    fun a_message_from_the_internet_shows_what_the_sender_check_found() {
        val from = app.tenshu.mail.model.MailPerson("", "bank@bank.example", "Your Bank")
        val failed = inbox.copy(
            summary = inbox.summary.copy(sender = from),
            senderCheck = app.tenshu.mail.model.SenderCheck.FAILED,
            senderResults = mapOf("spf" to "fail", "dkim" to "none", "dmarc" to "fail", "arc" to "none"),
        )
        mailScreenTest(FakeMailRepository(listOf(failed))) {
            awaitText("Lunch on Friday")
            onNodeWithText("Lunch on Friday", useUnmergedTree = true).performClick()
            awaitText("The sender check failed: this message may not be from bank@bank.example.")
            awaitText("SPF fail, DKIM none, DMARC fail")
        }
        // ⚠⚠ A pass names the domain DMARC vouched for, never the display name.
        val verified = failed.copy(senderCheck = app.tenshu.mail.model.SenderCheck.VERIFIED)
        mailScreenTest(FakeMailRepository(listOf(verified))) {
            awaitText("Lunch on Friday")
            onNodeWithText("Lunch on Friday", useUnmergedTree = true).performClick()
            awaitText("Verified: sent from bank.example")
        }
        // A contact's message is not the edge's to judge: no line at all.
        mailScreenTest(FakeMailRepository(listOf(inbox))) {
            awaitText("Lunch on Friday")
            onNodeWithText("Lunch on Friday", useUnmergedTree = true).performClick()
            awaitText("Are you free at noon?")
            assertTrue(onAllNodesWithTag("mail-sender-check", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        }
    }

    /** "Report spam" files the received mail in Spam, read; "Not spam" there takes it back. */
    @Test
    fun report_spam_files_received_mail_in_spam_and_not_spam_takes_it_back() {
        val repository = FakeMailRepository(listOf(inbox))
        mailScreenTest(repository) {
            awaitText("Lunch on Friday")
            onNodeWithText("Lunch on Friday", useUnmergedTree = true).performClick()
            awaitText("Are you free at noon?")
            onNodeWithContentDescription("Report spam").performClick()
            waitUntil(timeoutMillis = 5_000) { repository.stored.value.single().summary.folder == MailFolder.SPAM }
            assertTrue(repository.stored.value.single().summary.read, "never unread in Spam")

            onNodeWithText("Spam", useUnmergedTree = true).performClick()
            // The folder's rows are paged in after the switch, not drawn with it.
            awaitText("Lunch on Friday")
            onNodeWithText("Lunch on Friday", useUnmergedTree = true).performClick()
            awaitText("Are you free at noon?")
            onNodeWithContentDescription("Not spam").performClick()
            waitUntil(timeoutMillis = 5_000) { repository.stored.value.single().summary.folder == MailFolder.INBOX }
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

    /**
     * A search result and the open conversation's header leave out the user's own addresses, as the
     * list does; a note to self is "You"; the message itself still names its sender.
     */
    @Test
    fun search_results_and_the_conversation_header_never_name_the_user() {
        val me = MailPerson("", "me@example.org", "Me Elsewhere")
        fun fromMe(message: app.tenshu.mail.model.MailMessageDetail) = message.copy(summary = message.summary.copy(sender = me))
        val repository = FakeMailRepository(
            listOf(
                FakeMailRepository.message("m5", "t5", MailFolder.INBOX, subject = "Garden plans", at = 1_000),
                fromMe(FakeMailRepository.message("m6", "t5", MailFolder.INBOX, subject = "Garden plans", body = "Tulips by the gate", at = 2_000)),
                fromMe(FakeMailRepository.message("m7", "t7", MailFolder.INBOX, subject = "Shopping note", at = 3_000)),
            ),
        )
        repository.own.value = setOf("me@example.org")
        mailScreenTest(repository) {
            awaitText("Garden plans")
            onAllNodes(hasSetTextAction())[0].performTextInput("garden")
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText("Shopping note", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
            }
            // The result is named by its people, the user left out.
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Ana", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            assertTrue(onAllNodesWithText("Me Elsewhere, Ana", useUnmergedTree = true).fetchSemanticsNodes().isEmpty(), "a result named the user")

            onNodeWithText("Garden plans", useUnmergedTree = true).performClick()
            awaitText("Tulips by the gate")
            onNodeWithTag("conversation-people", useUnmergedTree = true).assertTextEquals("Ana")
            // The message's own From line is not filtered.
            awaitText("Me Elsewhere")

            onNodeWithContentDescription("Clear search", useUnmergedTree = true).performClick()
            onAllNodes(hasSetTextAction())[0].performTextInput("shopping")
            awaitText("Shopping note")
            onNodeWithText("Shopping note", useUnmergedTree = true).performClick()
            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasTestTag("conversation-people") and hasText("You"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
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
