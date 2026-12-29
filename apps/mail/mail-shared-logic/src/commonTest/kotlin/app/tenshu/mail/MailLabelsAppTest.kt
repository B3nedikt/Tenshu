package app.tenshu.mail

import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.model.MailResult
import app.tenshu.mail.ui.ConversationViewModel
import app.tenshu.mail.ui.MailActions
import app.tenshu.mail.ui.MailboxViewModel
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel
import org.tenshu.mail.test.MailTestWorld
import org.tenshu.viewmodel.test.vmTest

/**
 * Labels, Starred and user folders in the Mail app, over real mail proxies: the view models' new
 * actions, end to end through the repository and the service.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MailLabelsAppTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private fun <T> ok(result: MailResult<T>): T = assertIs<MailResult.Success<T>>(result, "expected success, got $result").value

    /** Alice writes Bob; Bob replies. Returns Bob's repository, the thread, and the reply's id. */
    private suspend fun conversationWithAReply(world: MailTestWorld): Triple<MailRepository, String, String> {
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        val aliceMail = alice.repository()
        val bobMail = bob.repository()
        val id = aliceMail.newDraftId()
        ok(aliceMail.saveDraft(id, listOf(bob.fingerprint), "Hi", "Hello"))
        ok(aliceMail.send(id))
        ok(aliceMail.sync())
        ok(bobMail.sync())
        val threadId = bobMail.messages().first { it.isNotEmpty() }.single().threadId
        val replyId = bobMail.newDraftId()
        ok(bobMail.saveDraft(replyId, listOf(alice.fingerprint), "Re: Hi", "ok", threadId))
        ok(bobMail.send(replyId))
        return Triple(bobMail, threadId, replyId)
    }

    /**
     * ⚠⚠ A set holding received mail and the user's own reply (a label view, Archive, a user
     * folder) moves what the folder can hold and leaves the rest: the service refuses the others,
     * and the repository stops at the first refusal, so moving all of them failed partway.
     */
    @Test
    fun a_move_skips_what_the_folder_cannot_hold_and_moves_the_rest() = vmTest {
        val (bobMail, _, replyId) = conversationWithAReply(MailTestWorld(backgroundScope))
        val both = bobMail.messages().first { it.size == 2 }
        ok(MailActions.move(bobMail, both, MailFolder.ARCHIVE))
        val archived = bobMail.messages().first { list -> list.size == 2 && list.all { it.folder == MailFolder.ARCHIVE } }

        ok(MailActions.move(bobMail, archived, MailFolder.INBOX))
        val inInbox = bobMail.messages().first { list -> list.any { it.folder == MailFolder.INBOX } }
        assertEquals(MailFolder.ARCHIVE, inInbox.single { it.messageId == replyId }.folder, "the reply cannot be in the Inbox")

        ok(MailActions.move(bobMail, inInbox, MailFolder.SENT))
        val inSent = bobMail.messages().first { list -> list.single { it.messageId == replyId }.folder == MailFolder.SENT }
        assertEquals(MailFolder.INBOX, inSent.single { it.messageId != replyId }.folder, "received mail cannot be in Sent")
    }

    /**
     * ⚠ The conversation rule (§3.9): "Label as…" from the Inbox labels the user's own reply too,
     * so the label view shows the whole conversation; *Also archive* moves only what is in the Inbox.
     */
    @Test
    fun label_as_with_also_archive_labels_the_conversation_and_archives_only_the_inbox_message() = vmTest { vms ->
        val (bobMail, threadId, replyId) = conversationWithAReply(MailTestWorld(backgroundScope))
        val mailbox = vms.own(MailboxViewModel(bobMail))
        val rows = mailbox.rows(backgroundScope)
        rows.first { it.singleOrNull()?.count == 2 }

        mailbox.createLabel(MailLabel.Kind.LABEL, " Work ", "#1E88E5", parentId = null)
        val work = mailbox.uiState.first { it.labels.isNotEmpty() }.labels.single()
        assertEquals("Work", work.name, "the name is trimmed")

        mailbox.labelAs(threadId, threadId, add = setOf(work.labelId), remove = emptySet(), alsoArchive = true)
        val all = bobMail.messages().first { list -> list.all { work.labelId in it.labels } && list.any { it.folder == MailFolder.ARCHIVE } }
        assertEquals(MailFolder.SENT, all.single { it.messageId == replyId }.folder, "the reply stays in Sent")

        mailbox.selectLabel(work.labelId)
        mailbox.uiState.first { it.label == work.labelId }
        val row = rows.first { it.singleOrNull()?.labels?.contains(work.labelId) == true && it.single().count == 2 }.single()
        assertEquals(2, row.count)
        assertEquals(setOf(MailFolder.ARCHIVE, MailFolder.SENT), row.folders.toSet(), "the row says where its mail lives")

        mailbox.labelAs(threadId, threadId, add = emptySet(), remove = setOf(work.labelId), alsoArchive = false)
        rows.first { it.isEmpty() }
    }

    @Test
    fun a_star_toggles_on_the_row_and_the_conversation_shows_in_starred() = vmTest { vms ->
        val (bobMail, threadId, _) = conversationWithAReply(MailTestWorld(backgroundScope))
        val mailbox = vms.own(MailboxViewModel(bobMail))
        val rows = mailbox.rows(backgroundScope)
        rows.first { it.singleOrNull()?.count == 2 }

        mailbox.toggleStar(threadId, threadId)
        rows.first { it.singleOrNull()?.starred == true }
        mailbox.selectLabel(MailLabel.STARRED)
        mailbox.uiState.first { it.label == MailLabel.STARRED }
        assertEquals(threadId, rows.first { it.isNotEmpty() }.single().threadId)

        // Opened from Starred, the conversation unstars itself, leaves the view, and closes.
        val conversation = vms.own(ConversationViewModel(bobMail, threadId, MailFolder.INBOX, label = MailLabel.STARRED))
        assertTrue(conversation.uiState.first { !it.loading }.starred)
        conversation.toggleStar()
        conversation.uiState.first { it.gone }
        rows.first { it.isEmpty() }
        assertTrue(bobMail.messages().first().none { MailLabel.STARRED in it.labels })
    }

    @Test
    fun mail_moves_into_a_nested_user_folder_and_shows_under_archive_once_the_folder_is_deleted() = vmTest { vms ->
        val (bobMail, threadId, replyId) = conversationWithAReply(MailTestWorld(backgroundScope))
        val mailbox = vms.own(MailboxViewModel(bobMail))
        val rows = mailbox.rows(backgroundScope)
        rows.first { it.singleOrNull()?.count == 2 }

        mailbox.createLabel(MailLabel.Kind.FOLDER, "Projects", "", parentId = null)
        val parent = mailbox.uiState.first { it.userFolders.isNotEmpty() }.userFolders.single()
        mailbox.createLabel(MailLabel.Kind.FOLDER, "Tenshu", "", parentId = parent.labelId)
        val state = mailbox.uiState.first { it.userFolders.size == 2 }
        val child = state.userFolders.single { it.parentId == parent.labelId }
        assertEquals(listOf(0, 1), state.folders.filter { it.name.isNotEmpty() }.map { it.depth }, "the child is listed under its parent")

        // "Move to…" from the open conversation: only the Inbox message moves.
        val conversation = vms.own(ConversationViewModel(bobMail, threadId, MailFolder.INBOX))
        conversation.uiState.first { !it.loading && it.labels.size == 2 }
        assertTrue(child.labelId in conversation.moveTargets())
        conversation.moveTo(child.labelId)
        mailbox.selectFolder(child.labelId)
        mailbox.uiState.first { it.folder == child.labelId }
        rows.first { it.singleOrNull()?.folders?.contains(child.labelId) == true && it.single().count == 2 }
        assertEquals(MailFolder.SENT, bobMail.messages().first().single { it.messageId == replyId }.folder)

        mailbox.deleteLabel(child.labelId)
        val after = mailbox.uiState.first { it.userFolders.size == 1 }
        assertEquals(MailFolder.INBOX, after.folder, "the deleted folder's view closes")
        mailbox.selectFolder(MailFolder.ARCHIVE)
        mailbox.uiState.first { it.folder == MailFolder.ARCHIVE }
        rows.first { it.isNotEmpty() }
    }

    @Test
    fun a_label_is_renamed_and_reordered() = vmTest { vms ->
        val world = MailTestWorld(backgroundScope)
        val mail = world.user("alice").repository()
        val mailbox = vms.own(MailboxViewModel(mail))
        mailbox.createLabel(MailLabel.Kind.LABEL, "First", "", null)
        mailbox.uiState.first { it.labels.size == 1 }
        mailbox.createLabel(MailLabel.Kind.LABEL, "Second", "", null)
        val labels = mailbox.uiState.first { it.labels.size == 2 }.labels
        assertEquals(listOf("First", "Second"), labels.map { it.name })

        mailbox.moveLabel(labels[1].labelId, by = -1)
        mailbox.uiState.first { it.labels.map { l -> l.name } == listOf("Second", "First") }
        mailbox.updateLabel(labels[0].labelId, "Renamed", "#43A047", notify = true)
        mailbox.uiState.first { it.labels.map { l -> l.name } == listOf("Second", "Renamed") }
    }

    /**
     * ⚠⚠ Opened from a label view, a conversation stays open through a first answer that carries no
     * labels yet: the repository lists the label entries as empty until Control answers
     * (`quiet()`), and the conversation took that answer for "no longer in this view" and closed
     * before the labels came.
     */
    @Test
    fun a_conversation_opened_from_starred_outlives_a_first_answer_without_labels() = vmTest { vms ->
        val (bobMail, threadId, _) = conversationWithAReply(MailTestWorld(backgroundScope))
        ok(MailActions.toggleStar(bobMail, bobMail.messages().first { it.size == 2 }))
        bobMail.messages().first { list -> list.all { MailLabel.STARRED in it.labels } }

        val labelsLate = object : MailRepository by bobMail {
            override fun thread(threadId: String) = bobMail.thread(threadId).onStart {
                emit(bobMail.thread(threadId).first().map { it.copy(summary = it.summary.copy(labels = emptySet())) })
            }
        }
        val conversation = vms.own(ConversationViewModel(labelsLate, threadId, MailFolder.INBOX, label = MailLabel.STARRED))
        val shown = conversation.uiState.first { it.messages.isNotEmpty() || it.gone }
        assertFalse(shown.gone, "the conversation closed on an answer without labels")
        assertEquals(2, shown.messages.size)
        assertTrue(shown.starred)
    }
}
