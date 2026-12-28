package app.tenshu.mail.ui

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.di.mailViewModelsModule
import app.tenshu.mail.model.MailAttachmentInfo
import app.tenshu.mail.model.MailLabelInfo
import app.tenshu.ui.theme.TenshuTheme
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel
import org.tenshu.ui.test.NoMotion

/**
 * The parts of the Mail panes [MailScreenTest] and [LabelDialogsTest] leave unrendered: an open
 * message's attachment rows, and the dialogs the conversation pane and the sidebar open.
 */
@OptIn(ExperimentalTestApi::class)
class MailDialogsTest {

    /** What [MailFiles.save] was asked to write, answered with [answer]. */
    private class RecordingFiles(private val answer: () -> Boolean = { true }) : MailFiles {
        val saved = mutableListOf<Pair<String, ByteArray>>()

        override suspend fun pick(maxBytes: Long): PickedFile? = null

        override suspend fun pickImport(): app.tenshu.mail.data.MailImportSource? = null

        override suspend fun save(suggestedName: String, bytes: ByteArray): Boolean {
            saved += suggestedName to bytes
            return answer()
        }
    }

    private object NoImages : MailImages {
        override suspend fun load(source: String) = null
        override suspend fun decode(bytes: ByteArray) = null
    }

    /** The whole screen over [repository], as [MailScreenTest] renders it, with [files] for the file dialogs. */
    private fun mailScreenTest(
        repository: FakeMailRepository,
        files: MailFiles = RecordingFiles(),
        body: ComposeUiTest.() -> Unit,
    ) {
        startKoin {
            modules(
                module {
                    single<MailRepository> { repository }
                    single<MailFiles> { files }
                    single<MailImages> { NoImages }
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

    private fun ComposeUiTest.awaitGone(text: String) = waitUntil(timeoutMillis = 5_000) {
        onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
    }

    private fun ComposeUiTest.awaitTag(tag: String) = waitUntil(timeoutMillis = 5_000) {
        onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    private fun ComposeUiTest.awaitNoTag(tag: String) = waitUntil(timeoutMillis = 5_000) {
        onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
    }

    private fun ComposeUiTest.count(text: String) = onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().size

    /** Opens the conversation whose row shows [subject], from [folder] in the sidebar. */
    private fun ComposeUiTest.open(subject: String, folder: String? = null) {
        if (folder != null) {
            awaitText(folder)
            onNodeWithText(folder, useUnmergedTree = true).performClick()
        }
        awaitText(subject)
        onNodeWithText(subject, useUnmergedTree = true).performClick()
        awaitTag("conversation-star")
    }

    /** The node of the label editor, not of the sidebar behind it, that shows [text]. */
    private fun ComposeUiTest.inEditor(text: String): SemanticsNodeInteraction =
        onNode(hasText(text) and hasAnyAncestor(hasTestTag("label-editor")))

    private fun message(id: String, folder: String, subject: String, own: Boolean = false, labels: Set<String> = emptySet()) =
        FakeMailRepository.message(id, "t-$id", folder, own = own, subject = subject, labels = labels)

    private fun label(id: String, name: String, kind: String = MailLabel.Kind.LABEL, parent: String = "", order: Long = 1_000) =
        MailLabelInfo(labelId = id, kind = kind, parentId = parent, name = name, color = "", notify = true, order = order)

    // ── Attachment rows ─────────────────────────────────────────────────────────

    private val report = MailAttachmentInfo("a-report", "report.pdf", "application/pdf", sizeBytes = 2_500_000, unavailable = false)
    private val notes = MailAttachmentInfo("a-notes", "notes.txt", "text/plain", sizeBytes = 300, unavailable = false)
    private val reportBytes = byteArrayOf(1, 2, 3, 4, 5)

    private fun withAttachments(vararg attachments: MailAttachmentInfo) =
        message("m1", MailFolder.INBOX, "Quarterly report").copy(attachments = attachments.toList())

    /** Each attachment is a row of its name, its size and a Save button; Save writes that attachment's bytes under its name. */
    @Test
    fun an_attachment_row_shows_name_and_size_and_saves_its_bytes() {
        val files = RecordingFiles()
        val repository = FakeMailRepository(listOf(withAttachments(report, notes))).apply { pieces[report.attachmentId] = reportBytes }
        mailScreenTest(repository, files) {
            open("Quarterly report")
            awaitText("report.pdf")
            awaitText("notes.txt")
            // 2 500 000 bytes is 2.4 MiB: whole units, rounded to the nearest.
            onNodeWithText("2 MB", useUnmergedTree = true).assertExists()
            onNodeWithText("300 B", useUnmergedTree = true).assertExists()
            assertEquals(2, count("Save"), "one Save per attachment")

            onAllNodesWithText("Save", useUnmergedTree = true)[0].performClick()
            waitUntil(timeoutMillis = 5_000) { files.saved.isNotEmpty() }
            assertEquals(listOf("report.pdf"), files.saved.map { it.first })
            assertContentEquals(reportBytes, files.saved.single().second)
        }
    }

    /** An attachment whose bytes are not on this device opens no file dialog, and says why. */
    @Test
    fun saving_an_attachment_not_here_says_so_and_opens_no_dialog() {
        val files = RecordingFiles()
        mailScreenTest(FakeMailRepository(listOf(withAttachments(notes))), files) {
            open("Quarterly report")
            awaitText("notes.txt")
            onNodeWithText("Save", useUnmergedTree = true).performClick()
            awaitText("This attachment has not reached this device yet.")
            assertEquals(emptyList(), files.saved.map { it.first })
        }
    }

    /** One the transit copy of which is gone says it is gone for good, not that it is on its way. */
    @Test
    fun saving_an_unavailable_attachment_says_it_is_gone() {
        val files = RecordingFiles()
        mailScreenTest(FakeMailRepository(listOf(withAttachments(notes.copy(unavailable = true)))), files) {
            open("Quarterly report")
            awaitText("notes.txt")
            onNodeWithText("Save", useUnmergedTree = true).performClick()
            awaitText("This attachment is no longer available.")
            assertEquals(emptyList(), files.saved.map { it.first })
        }
    }

    /** A write the platform refused is a problem on screen, not a crash and not silence. */
    @Test
    fun a_failed_write_says_the_file_could_not_be_saved() {
        val files = RecordingFiles(answer = { throw IOException("read-only disk") })
        val repository = FakeMailRepository(listOf(withAttachments(report))).apply { pieces[report.attachmentId] = reportBytes }
        mailScreenTest(repository, files) {
            open("Quarterly report")
            awaitText("report.pdf")
            onNodeWithText("Save", useUnmergedTree = true).performClick()
            awaitText("Could not save the file there.")
        }
    }

    // ── Delete for good ─────────────────────────────────────────────────────────

    /** ⚠ Deleting for good asks first: Cancel keeps the message, the confirm button deletes it and closes the pane. */
    @Test
    fun delete_for_good_asks_first_and_cancel_keeps_the_message() {
        val repository = FakeMailRepository(listOf(message("m1", MailFolder.TRASH, "Old coupon")))
        mailScreenTest(repository) {
            open("Old coupon", folder = "Trash")
            onNodeWithContentDescription("Delete for good", useUnmergedTree = true).performClick()
            awaitText("Delete for good?")
            awaitText("cannot be undone")
            assertEquals(1, repository.stored.value.size, "asking deletes nothing")

            onNodeWithText("Cancel", useUnmergedTree = true).performClick()
            awaitGone("Delete for good?")
            waitForIdle()
            assertEquals(listOf("m1"), repository.stored.value.map { it.summary.messageId })

            onNodeWithContentDescription("Delete for good", useUnmergedTree = true).performClick()
            awaitText("Delete for good?")
            // The dialog's button; the toolbar's is an icon, whose name is a description, not text.
            onNodeWithText("Delete for good", useUnmergedTree = true).performClick()
            waitUntil(timeoutMillis = 5_000) { repository.stored.value.isEmpty() }
            awaitText("Select a conversation")
        }
    }

    /** Outside Trash the toolbar trashes, and nothing deletes for good. */
    @Test
    fun outside_trash_there_is_no_delete_for_good() = mailScreenTest(FakeMailRepository(listOf(message("m1", MailFolder.INBOX, "Old coupon")))) {
        open("Old coupon")
        onNodeWithContentDescription("Move to Trash", useUnmergedTree = true).assertExists()
        assertTrue(onAllNodes(hasContentDescription("Delete for good")).fetchSemanticsNodes().isEmpty())
    }

    // ── Move to… ────────────────────────────────────────────────────────────────

    private val folders = listOf(
        label("f-projects", "Projects", MailLabel.Kind.FOLDER, order = 1_000),
        label("f-tenshu", "Tenshu", MailLabel.Kind.FOLDER, parent = "f-projects", order = 2_000),
    )

    /**
     * ⚠ A received message is offered Archive, Trash and the user folders, never Sent (it was not
     * sent) and never the folder it is in; choosing one moves it and closes the pane.
     */
    @Test
    fun move_to_offers_the_folders_a_received_message_can_go_to_and_moves_it() {
        val repository = FakeMailRepository(listOf(message("m1", MailFolder.INBOX, "Lunch on Friday")), folders)
        mailScreenTest(repository) {
            open("Lunch on Friday")
            onNodeWithTag("conversation-move-to").performClick()
            awaitTag("move-to-dialog")
            awaitText("Move to")
            for (offered in listOf(MailFolder.ARCHIVE, MailFolder.TRASH, "f-projects", "f-tenshu")) {
                onNodeWithTag("move-to-$offered").assertExists()
            }
            for (notOffered in listOf(MailFolder.SENT, MailFolder.INBOX, MailFolder.DRAFTS)) {
                assertTrue(onAllNodesWithTag("move-to-$notOffered").fetchSemanticsNodes().isEmpty(), "$notOffered is offered")
            }
            // A user folder by its name, not its id.
            onNode(hasText("Tenshu") and hasAnyAncestor(hasTestTag("move-to-dialog")), useUnmergedTree = true).assertExists()

            onNodeWithTag("move-to-f-tenshu").performClick()
            waitUntil(timeoutMillis = 5_000) { repository.stored.value.single().summary.folder == "f-tenshu" }
            awaitNoTag("move-to-dialog")
            awaitText("Select a conversation")
        }
    }

    /** Cancel closes "Move to…" and moves nothing. */
    @Test
    fun cancelling_move_to_moves_nothing() {
        val repository = FakeMailRepository(listOf(message("m1", MailFolder.INBOX, "Lunch on Friday")), folders)
        mailScreenTest(repository) {
            open("Lunch on Friday")
            onNodeWithTag("conversation-move-to").performClick()
            awaitTag("move-to-dialog")
            onNode(hasText("Cancel") and hasAnyAncestor(hasTestTag("move-to-dialog"))).performClick()
            awaitNoTag("move-to-dialog")
            waitForIdle()
            assertEquals(MailFolder.INBOX, repository.stored.value.single().summary.folder)
            onNodeWithTag("conversation-star").assertExists()
        }
    }

    /** The mirror case: the user's own sent mail, archived, is offered Sent and never the Inbox. */
    @Test
    fun own_mail_is_offered_sent_and_not_the_inbox() {
        val repository = FakeMailRepository(listOf(message("m1", MailFolder.ARCHIVE, "Minutes", own = true)))
        mailScreenTest(repository) {
            open("Minutes", folder = "Archive")
            onNodeWithTag("conversation-move-to").performClick()
            awaitTag("move-to-dialog")
            onNodeWithTag("move-to-${MailFolder.SENT}").assertExists()
            onNodeWithTag("move-to-${MailFolder.TRASH}").assertExists()
            assertTrue(onAllNodesWithTag("move-to-${MailFolder.INBOX}").fetchSemanticsNodes().isEmpty(), "own mail offered the Inbox")
            assertTrue(onAllNodesWithTag("move-to-${MailFolder.ARCHIVE}").fetchSemanticsNodes().isEmpty(), "offered the folder it is in")
        }
    }

    // ── Label as…, from the pane ────────────────────────────────────────────────

    /** The pane's "Label as…" writes the ticked label, and *Also archive* moves the message out of the Inbox. */
    @Test
    fun label_as_from_the_pane_labels_and_archives() {
        val repository = FakeMailRepository(listOf(message("m1", MailFolder.INBOX, "Lunch on Friday")), listOf(label("l-work", "Work")))
        mailScreenTest(repository) {
            open("Lunch on Friday")
            onNodeWithTag("conversation-label-as").performClick()
            awaitTag("label-as-dialog")
            onNodeWithTag("label-as-archive").assertIsOff()
            onNodeWithTag("label-as-l-work").performClick()
            onNodeWithTag("label-as-archive").performClick()
            onNodeWithTag("label-as-apply").performClick()
            waitUntil(timeoutMillis = 5_000) { repository.stored.value.single().summary.folder == MailFolder.ARCHIVE }
            assertEquals(setOf("l-work"), repository.stored.value.single().summary.labels)
            awaitNoTag("label-as-dialog")
        }
    }

    /** From Archive, *Also archive* is no step and is not offered. */
    @Test
    fun label_as_from_archive_offers_no_archive_switch() {
        val repository = FakeMailRepository(listOf(message("m1", MailFolder.ARCHIVE, "Minutes")), listOf(label("l-work", "Work")))
        mailScreenTest(repository) {
            open("Minutes", folder = "Archive")
            onNodeWithTag("conversation-label-as").performClick()
            awaitTag("label-as-dialog")
            onNodeWithTag("label-as-l-work").assertExists()
            assertTrue(onAllNodesWithTag("label-as-archive").fetchSemanticsNodes().isEmpty())
        }
    }

    // ── The label editor, from the sidebar ──────────────────────────────────────

    /** "New label" makes a label of the name and colour chosen; Save stays off until the name is valid. */
    @Test
    fun new_label_creates_one_with_the_name_and_colour_chosen() {
        val repository = FakeMailRepository(listOf(message("m1", MailFolder.INBOX, "Lunch on Friday")))
        mailScreenTest(repository) {
            awaitText("Lunch on Friday")
            onNodeWithTag("mail-create-label").performScrollTo().performClick()
            awaitTag("label-editor")
            // A new label has nothing to move or delete, and no notification switch.
            assertTrue(onAllNodesWithTag("label-editor-delete").fetchSemanticsNodes().isEmpty())
            assertTrue(onAllNodes(isToggleable() and hasAnyAncestor(hasTestTag("label-editor"))).fetchSemanticsNodes().isEmpty())
            onNodeWithTag("label-editor-save").assertIsNotEnabled()

            onNodeWithTag("label-editor-name").performTextInput("  Receipts ")
            onNodeWithTag("label-editor-color-#E53935").performClick()
            onNodeWithTag("label-editor-save").performClick()
            waitUntil(timeoutMillis = 5_000) { repository.storedLabels.value.isNotEmpty() }
            val made = repository.storedLabels.value.single()
            assertEquals(Triple(MailLabel.Kind.LABEL, "Receipts", "#E53935"), Triple(made.kind, made.name, made.color), "the name is trimmed")
            awaitNoTag("label-editor")
            awaitTag("label-row-${made.labelId}")
        }
    }

    /** "New folder" offers the folders it can go inside, and makes it there. */
    @Test
    fun new_folder_can_be_made_inside_another() {
        val repository = FakeMailRepository(labels = folders.take(1))
        mailScreenTest(repository) {
            awaitText("Projects")
            onNodeWithTag("mail-create-folder").performScrollTo().performClick()
            awaitTag("label-editor")
            inEditor("Nothing (top level)").assertExists()
            inEditor("Projects").performClick()
            onNodeWithTag("label-editor-name").performTextInput("Invoices")
            onNodeWithTag("label-editor-save").performClick()
            waitUntil(timeoutMillis = 5_000) { repository.storedLabels.value.size == 2 }
            val made = repository.storedLabels.value.last()
            assertEquals(Triple(MailLabel.Kind.FOLDER, "Invoices", "f-projects"), Triple(made.kind, made.name, made.parentId))
            awaitNoTag("label-editor")
        }
    }

    /** Editing a folder renames it and saves the notification switch. */
    @Test
    fun editing_a_folder_renames_it_and_saves_notify() {
        val repository = FakeMailRepository(labels = folders.take(1))
        mailScreenTest(repository) {
            awaitText("Projects")
            onNodeWithContentDescription("Edit Projects").performScrollTo().performClick()
            awaitTag("label-editor")
            inEditor("Edit Projects").assertExists()
            // An existing one cannot change its parent here.
            assertTrue(onAllNodes(hasText("Nothing (top level)")).fetchSemanticsNodes().isEmpty())
            onNodeWithTag("label-editor-name").performTextClearance()
            onNodeWithTag("label-editor-name").performTextInput("Clients")
            onNode(isToggleable() and hasAnyAncestor(hasTestTag("label-editor"))).performClick()
            onNodeWithTag("label-editor-save").performClick()
            waitUntil(timeoutMillis = 5_000) { repository.storedLabels.value.single().name == "Clients" }
            assertEquals(false, repository.storedLabels.value.single().notify)
            awaitNoTag("label-editor")
            awaitText("Clients")
        }
    }

    /** Move up and Move down reorder a label among its siblings, and leave the editor open. */
    @Test
    fun move_up_and_down_reorder_the_label_among_its_siblings() {
        val labels = listOf(label("l-a", "Alpha", order = 1_000), label("l-b", "Beta", order = 2_000), label("l-c", "Gamma", order = 3_000))
        val repository = FakeMailRepository(labels = labels)
        mailScreenTest(repository) {
            awaitText("Beta")
            onNodeWithContentDescription("Edit Beta").performScrollTo().performClick()
            awaitTag("label-editor")
            inEditor("Move up").performClick()
            waitUntil(timeoutMillis = 5_000) { repository.reorders.size == 1 }
            inEditor("Move down").performClick()
            waitUntil(timeoutMillis = 5_000) { repository.reorders.size == 2 }
            assertEquals(listOf<Pair<String, String?>>("l-b" to "l-a", "l-b" to null), repository.reorders)
            onNodeWithTag("label-editor").assertExists()
        }
    }

    /**
     * ⚠ Deleting a label asks first, in words that say the messages stay: Cancel goes back to the
     * editor and keeps the label; confirming deletes it and takes it off its messages.
     */
    @Test
    fun deleting_a_label_asks_first_and_cancel_keeps_it() {
        val repository = FakeMailRepository(listOf(message("m1", MailFolder.INBOX, "Lunch on Friday", labels = setOf("l-work"))), listOf(label("l-work", "Work")))
        mailScreenTest(repository) {
            awaitText("Work")
            onNodeWithContentDescription("Edit Work").performScrollTo().performClick()
            awaitTag("label-editor")
            onNodeWithTag("label-editor-delete").performClick()
            awaitText("Delete Work?")
            awaitText("The label comes off every message")

            // Two Cancels are on screen: the editor's, and the confirmation's, which is drawn last.
            onAllNodesWithText("Cancel", useUnmergedTree = true).let { it[it.fetchSemanticsNodes().size - 1] }.performClick()
            awaitGone("Delete Work?")
            onNodeWithTag("label-editor").assertExists()
            waitForIdle()
            assertEquals(listOf("l-work"), repository.storedLabels.value.map { it.labelId })

            onNodeWithTag("label-editor-delete").performClick()
            awaitTag("label-editor-delete-confirm")
            onNodeWithTag("label-editor-delete-confirm").performClick()
            waitUntil(timeoutMillis = 5_000) {
                repository.storedLabels.value.isEmpty() && repository.stored.value.single().summary.labels.isEmpty()
            }
            awaitNoTag("label-editor")
        }
    }

    /** A folder's confirmation says its mail stays and is shown under Archive. */
    @Test
    fun deleting_a_folder_says_its_mail_goes_to_archive() {
        val repository = FakeMailRepository(labels = folders.take(1))
        mailScreenTest(repository) {
            awaitText("Projects")
            onNodeWithContentDescription("Edit Projects").performScrollTo().performClick()
            awaitTag("label-editor")
            onNodeWithTag("label-editor-delete").performClick()
            awaitText("Delete Projects?")
            awaitText("Its mail stays, and is shown under Archive.")
            onNodeWithTag("label-editor-delete-confirm").performClick()
            waitUntil(timeoutMillis = 5_000) { repository.storedLabels.value.isEmpty() }
        }
    }
}
