package app.tenshu.mail

import androidx.paging.LoadState
import androidx.paging.LoadStates
import androidx.paging.PagingData
import androidx.paging.testing.asSnapshot
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlin.coroutines.CoroutineContext
import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.data.TenshuMailRepository
import app.tenshu.mail.model.MailConversation
import app.tenshu.mail.model.MailMessageSummary
import app.tenshu.mail.model.MailThreads
import app.tenshu.mail.ui.MailboxListBinding
import app.tenshu.mail.ui.MailboxViewModel
import app.tenshu.mail.model.MailIndexReadiness
import app.tenshu.mail.model.MailIndexState
import app.tenshu.mail.ui.MailClock
import app.tenshu.mail.ui.MailListStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlin.test.assertFalse
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.core.collection.list.TList
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.entity.DataId
import org.tenshu.mail.MailService
import org.tenshu.mail.MailThreadIndex
import org.tenshu.mail.MailThreadIndexState
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailLabelEntry
import org.tenshu.mail.MailLabelEntryValues
import org.tenshu.mail.MailLabelValues
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailParty
import org.tenshu.mail.test.MailTestUser
import org.tenshu.mail.test.MailTestWorld
import org.tenshu.viewmodel.test.vmTest

/**
 * The mailbox read a page at a time from Control's thread index
 * (`mail-mailbox-thread-index.md` MR-2): the rows equal what [MailThreads] makes from every
 * message, so `MailThreadsTest`'s rules hold against the paged read, and the mailbox never reads
 * every message to show them.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MailPagedListingTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    // ── seeding ──────────────────────────────────────────────────────────────

    private fun MailTestUser.save(
        id: String,
        thread: String,
        folder: String,
        at: Long,
        own: Boolean = false,
        read: Boolean = true,
        attachments: Long = 0L,
        from: String = "fp-ana",
    ) {
        val ctx = proxy.sessionContext
        val values = MailMessageValues(
            messageId = id, threadId = thread, origin = if (own) MailOrigin.OWN else MailOrigin.RECEIVED,
            parties = if (own) listOf(MailParty(role = MailParty.Role.TO, fingerprint = from)) else listOf(MailParty.from(from)),
            subject = "s-$thread", preview = "p-$id", attachmentCount = attachments,
            editedAtEpochMs = at, sentAtEpochMs = at, receivedAtEpochMs = if (own) 0L else at,
            folder = folder, read = read,
        )
        ctx.saveData(MailMessage.create(ctx.context, values), WriteOrigin.USER)
    }

    private fun MailTestUser.label(id: String, kind: String = MailLabel.Kind.LABEL) {
        val ctx = proxy.sessionContext
        ctx.saveData(MailLabel.create(ctx.context, MailLabelValues(labelId = id, kind = kind, name = id)), WriteOrigin.USER)
    }

    private fun MailTestUser.apply(messageId: String, labelId: String) {
        val ctx = proxy.sessionContext
        ctx.saveData(
            MailLabelEntry.create(ctx.context, MailLabelEntryValues(messageId, labelId, applied = true, byUser = true)),
            WriteOrigin.USER,
        )
    }

    /** The cases `MailThreadsTest` names, written as messages into one store. */
    private fun MailTestUser.everyRuleCase() {
        // A reply in Sent counts into the Inbox row, and makes it newest; an unread one makes it unread.
        save("a1", "reply", MailFolder.INBOX, at = 10)
        save("a2", "reply", MailFolder.SENT, at = 20, own = true)
        save("a3", "reply", MailFolder.INBOX, at = 30, read = false)
        // Drafts and Trash stand only for their own messages, and are never counted elsewhere.
        save("b1", "drafty", MailFolder.INBOX, at = 11)
        save("b2", "drafty", MailFolder.DRAFTS, at = 21, own = true)
        save("b3", "drafty", MailFolder.TRASH, at = 31)
        // Unread in another folder is not unread here.
        save("c1", "elsewhere", MailFolder.ARCHIVE, at = 12)
        save("c2", "elsewhere", MailFolder.INBOX, at = 22, read = false)
        // Ties keep one order (rule 9).
        save("d1", "tie-x", MailFolder.INBOX, at = 50)
        save("d2", "tie-y", MailFolder.INBOX, at = 50)
        save("d3", "tie-z", MailFolder.INBOX, at = 50)
        // A folder this version does not know is listed, and takes the whole conversation.
        save("e1", "receipts", "RECEIPTS", at = 13, read = false)
        save("e2", "receipts", MailFolder.SENT, at = 23, own = true)
        // An attachment anywhere in what a row stands for.
        save("f1", "attached", MailFolder.INBOX, at = 14)
        save("f2", "attached", MailFolder.SENT, at = 24, own = true, attachments = 2)
        // Archive stands for the whole conversation.
        save("g1", "archived", MailFolder.ARCHIVE, at = 15)
        save("g2", "archived", MailFolder.SENT, at = 25, own = true)
        // A user folder, and one whose folder row was never written (its mail is in Archive).
        label("f-work", MailLabel.Kind.FOLDER)
        save("h1", "work", "f-work", at = 16, read = false)
        save("i1", "orphan", "f-gone", at = 17)
        // A label on one message of a thread, Starred on another; Trash and Spam stay out of a label view.
        label("l-red")
        apply("a1", "l-red")
        apply("c1", "l-red")
        apply("b3", "l-red")
        save("j1", "spammy", MailFolder.SPAM, at = 18)
        apply("j1", "l-red")
        apply("a3", MailLabel.STARRED)
    }

    private suspend fun MailRepository.allRows(folder: String, label: String? = null): List<MailConversation> =
        conversationsPaged(folder, label).asSnapshot { appendScrollWhile { true } }

    /** Every message, once their labels are read: `messages()` answers first without them. */
    private suspend fun MailRepository.all(labelled: Boolean = false): List<MailMessageSummary> =
        messages().first { rows -> !labelled || rows.any { it.labels.isNotEmpty() } }

    private val folderViews = MailThreads.SIDEBAR + listOf("RECEIPTS", "f-work", "f-gone")

    // ── the rules hold against the paged read ────────────────────────────────

    @Test
    fun every_view_pages_the_rows_the_rules_make_from_every_message() = vmTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        ana.everyRuleCase()
        val mail = ana.repository()
        val all = mail.all(labelled = true)
        for (folder in folderViews) {
            assertEquals(MailThreads.conversations(all, folder), mail.allRows(folder), folder)
        }
        for (label in listOf("l-red", MailLabel.STARRED)) {
            assertEquals(MailThreads.labelConversations(all, label), mail.allRows(MailFolder.INBOX, label), label)
        }
        // And it is not an empty answer agreeing with an empty one.
        assertEquals(listOf("tie-x", "tie-y", "tie-z", "reply", "attached", "elsewhere", "drafty"), mail.allRows(MailFolder.INBOX).map { it.threadId })
        assertEquals(listOf("elsewhere", "reply"), mail.allRows(MailFolder.INBOX, "l-red").map { it.threadId })
    }

    @Test
    fun the_sidebar_from_the_totals_is_the_sidebar_from_every_message() = vmTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        ana.everyRuleCase()
        val mail = ana.repository()
        val userFolders = mail.labels().first()
        val expected = MailThreads.folders(mail.all(labelled = true), userFolders)
        assertEquals(expected, MailThreads.foldersFromTotals(mail.viewTotals().first(), userFolders))
        assertTrue(expected.any { it.id == "RECEIPTS" && it.unread == 1 }, "$expected")
    }

    // ── a page at a time ─────────────────────────────────────────────────────

    private fun MailTestUser.inboxThreads(count: Int) {
        for (n in 1..count) save("m$n", "t$n", MailFolder.INBOX, at = n * 10L)
    }

    /** A mailbox over [mail] that fails if it ever reads every message, as the paged mailbox must not. */
    private fun TestScope.mailbox(mail: TenshuMailRepository): MailboxViewModel =
        MailboxViewModel(object : MailRepository by mail {
            override fun messages(): Flow<List<MailMessageSummary>> = error("the mailbox read every message")
        })

    @Test
    fun the_mailbox_shows_twenty_rows_and_the_next_twenty_as_the_reader_reaches_them() = vmTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        ana.inboxThreads(45)
        val mail = ana.repository()
        val list = mailbox(mail).binding(backgroundScope)
        val first = list.rows.first { it.isNotEmpty() }
        assertEquals((45 downTo 26).map { "t$it" }, first.map { it.threadId }, "the first load is one page of twenty")

        list.touch(first.lastIndex)
        val second = list.rows.first { it.size > 20 }
        assertEquals((45 downTo 6).map { "t$it" }, second.map { it.threadId })
        list.touch(second.lastIndex)
        assertEquals(MailThreads.conversations(mail.all(), MailFolder.INBOX), list.rows.first { it.size == 45 })
    }

    /**
     * ⚠⚠ The reactivity guard (`core-paging-scroll-restoration.md` G2): a message arriving while
     * the folder is open is listed without leaving it, and moves its conversation to the top.
     */
    @Test
    fun a_message_arriving_while_the_folder_is_open_is_listed_without_leaving_it() = vmTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        ana.inboxThreads(3)
        val list = mailbox(ana.repository()).binding(backgroundScope)
        assertEquals(listOf("t3", "t2", "t1"), list.rows.first { it.size == 3 }.map { it.threadId })

        ana.save("late", "t1", MailFolder.INBOX, at = 99, read = false)
        val moved = list.rows.first { it.firstOrNull()?.threadId == "t1" }
        assertEquals(listOf("t1", "t3", "t2"), moved.map { it.threadId })
        assertTrue(moved.first().unread)
        assertEquals(2, moved.first().count)
    }

    /**
     * Reads the open view to its end the way a scrolling reader does, and stays on the last row:
     * [count] rows, newest first. ⚠ The last touch is what Paging anchors a reload at.
     */
    private suspend fun MailboxListBinding.readToTheEnd(count: Int): List<MailConversation> {
        var rows = this.rows.first { it.isNotEmpty() }
        while (rows.size < count) {
            touch(rows.lastIndex)
            val before = rows.size
            rows = this.rows.first { it.size > before }
        }
        touch(rows.lastIndex)
        return rows
    }

    /**
     * ⚠⚠ A change in another view reloads nothing here (`mail-mailbox-thread-index.md` §11): each
     * view keeps its listings in its own array, and the page watches only that one. With one flat
     * array for every view, mail arriving in Spam reloaded the open Inbox at the Inbox's full cost.
     */
    @Test
    fun mail_arriving_in_spam_does_not_reload_the_open_inbox() = vmTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        ana.inboxThreads(60)
        ana.save("old-junk", "old-junk", MailFolder.SPAM, at = 5, read = false)
        val list = mailbox(ana.repository()).binding(backgroundScope)
        val loaded = list.readToTheEnd(60)

        // A new row in Spam and in Archive, and a read flag on a row Spam already lists.
        ana.save("junk", "junk", MailFolder.SPAM, at = 999, read = false)
        ana.save("m-late", "t-late", MailFolder.ARCHIVE, at = 998, read = false)
        ana.save("old-junk", "old-junk", MailFolder.SPAM, at = 5, read = true)
        // Real time, past the reload's 400 ms settle: a reload would have shown by then.
        val reloaded = withContext(Dispatchers.Default) { withTimeoutOrNull(2_000) { list.rows.first { it != loaded } } }

        assertEquals(null, reloaded?.size, "a change in Spam and Archive reloaded the open Inbox")
    }

    /**
     * ⚠⚠ A change in the view reloads one window of listings, never the whole mailbox, and at the
     * reader's place: with all 60 rows loaded and the reader on the last, the next generation is
     * the 20 rows around them. The changed row at the head reaches them when they scroll back up.
     */
    @Test
    fun a_change_reloads_one_window_where_the_reader_is() = vmTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        ana.inboxThreads(60)
        val list = mailbox(ana.repository()).binding(backgroundScope)
        val loaded = list.readToTheEnd(60)

        ana.save("m60", "t60", MailFolder.INBOX, at = 600, read = false)
        val after = list.rows.first { it.isNotEmpty() && it != loaded }
        assertEquals((20 downTo 1).map { "t$it" }, after.map { it.threadId }, "a change reloaded ${after.size} of 60 rows")

        var rows = after
        while (rows.first().threadId != "t60") {
            list.touch(0)
            val top = rows.first().threadId
            rows = list.rows.first { it.first().threadId != top }
        }
        assertTrue(rows.first().unread, "scrolling back up reaches the change")
    }

    /**
     * ⚠⚠ A row action means what it meant where the row was drawn: after a switch to Trash the
     * list still draws the Inbox rows until Trash's first page arrives, and "Delete forever" on one
     * of them deletes the thread's Inbox message, never its trashed one.
     */
    @Test
    fun a_row_still_drawn_after_a_folder_switch_is_acted_on_in_the_folder_it_was_drawn_in() = vmTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        ana.save("in-inbox", "t", MailFolder.INBOX, at = 10)
        ana.save("in-trash", "t", MailFolder.TRASH, at = 20)
        val mail = ana.repository()
        val mailbox = mailbox(mail)
        assertEquals(listOf("t"), mailbox.conversations.asSnapshot().map { it.threadId })

        mailbox.selectFolder(MailFolder.TRASH) // nothing has drawn Trash's rows yet
        mailbox.deleteForever("t")
        val left = mail.all().let { rows -> if (rows.size == 2) mail.messages().first { it.size < 2 } else rows }
        assertEquals(listOf("in-trash"), left.map { it.messageId })
    }

    /**
     * Scrolls the open view back to its head, one row at a time as a reader does, and returns the
     * rows presented once no further page arrives.
     */
    private suspend fun MailboxListBinding.scrollToTheHead(): List<MailConversation> {
        var rows = this.rows.value
        while (true) {
            touch(0)
            val top = rows.first().threadId
            val next = withTimeoutOrNull(2_000) { this@scrollToTheHead.rows.first { it.isNotEmpty() && it.first().threadId != top } }
                ?: return this.rows.value
            rows = next
        }
    }

    /**
     * ⚠⚠ After a reload at the reader's place, the whole view is still exactly right: scrolled back
     * to the head, every row once and none missing. A reload that carried the old list's rank or
     * tie skip into the new one re-served a row above the reader (a duplicate `MailConversation.key`,
     * which `MailScreen`'s `LazyColumn` throws on) or skipped one (§10.2).
     */
    @Test
    fun a_conversation_archived_above_a_deep_reader_leaves_every_row_once() = vmTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        ana.inboxThreads(60)
        val list = mailbox(ana.repository()).binding(backgroundScope)
        val loaded = list.readToTheEnd(60)

        ana.save("m45", "t45", MailFolder.ARCHIVE, at = 450) // t45 leaves the Inbox, above the reader
        list.rows.first { it.isNotEmpty() && it != loaded }

        val all = list.scrollToTheHead()
        assertEquals(all.map { it.key }.distinct(), all.map { it.key }, "no row twice")
        assertEquals((60 downTo 1).filter { it != 45 }.map { "t$it" }, all.map { it.threadId })
    }

    /** The same for mail arriving at the head while the reader is deep: nothing above them is skipped. */
    @Test
    fun mail_arriving_while_a_reader_is_deep_leaves_every_row_once() = vmTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        ana.inboxThreads(60)
        val list = mailbox(ana.repository()).binding(backgroundScope)
        val loaded = list.readToTheEnd(60)

        ana.save("m61", "t61", MailFolder.INBOX, at = 610, read = false)
        list.rows.first { it.isNotEmpty() && it != loaded }

        val all = list.scrollToTheHead()
        assertEquals(all.map { it.key }.distinct(), all.map { it.key }, "no row twice")
        assertEquals((61 downTo 1).map { "t$it" }, all.map { it.threadId })
    }

    /**
     * ⚠⚠ The round trip (`core-paging-scroll-restoration.md` G3): a shell that stops drawing the
     * mailbox and comes back (a pushed conversation, a rotation) finds the rows it had loaded,
     * not a first page: `cachedIn` keeps them in the view model.
     */
    @Test
    fun coming_back_to_the_mailbox_keeps_the_rows_already_loaded() = vmTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        ana.inboxThreads(45)
        val mailbox = mailbox(ana.repository())
        val away = kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + kotlinx.coroutines.Job())
        val list = mailbox.binding(away)
        val first = list.rows.first { it.isNotEmpty() }
        list.touch(first.lastIndex)
        assertEquals(40, list.rows.first { it.size > 20 }.size)
        away.coroutineContext[kotlinx.coroutines.Job]!!.cancel()

        val back = mailbox.binding(backgroundScope)
        assertEquals(40, back.rows.first { it.isNotEmpty() }.size, "the rows a reader had loaded were read again from the top")
    }

    // ── while the index is being built (§10.3) ───────────────────────────────
    // ⚠ These tests hand their view models to `owned`: a failed assertion otherwise leaves the
    // view model's subscription retrying in virtual time, and the run never reports.

    /** A wall clock that moves only when the test moves it: a lease runs out on the test's word. */
    private class ManualClock(start: Long = 1_000_000L) : MailClock {
        val now = MutableStateFlow(start)
        override fun nowMs(): Long = now.value
        override suspend fun waitUntil(epochMs: Long) {
            now.first { it >= epochMs }
        }
    }

    private fun mailbox(mail: MailRepository, clock: MailClock): MailboxViewModel =
        MailboxViewModel(object : MailRepository by mail {
            override fun messages(): Flow<List<MailMessageSummary>> = error("the mailbox read every message")
        }, clock = clock)

    /**
     * ⚠⚠ The defect MR-2's review left: the first time Control runs with the index, it builds it
     * from the mail already stored, and until that build is stamped the listings hold only what it
     * has reached. A mailbox full of mail must say it is getting ready, never "Nothing here" and
     * never a count of nothing; and once the build is stamped, the rows are there.
     */
    @Test
    fun a_mailbox_whose_index_is_being_built_says_so_and_never_empty_then_shows_its_rows() = vmTest { owned ->
        val held = mutableListOf<() -> Unit>()
        // Control's build held back: the store has mail, and no index yet.
        val ana = MailTestWorld(backgroundScope).user("ana", threadIndexWork = { held += it })
        ana.inboxThreads(3)
        ana.save("unread", "t3", MailFolder.INBOX, at = 99, read = false)
        val mail = ana.repository()
        assertEquals(emptyList(), mail.allRows(MailFolder.INBOX), "the listings really hold nothing yet")

        val mailbox = owned.own(mailbox(mail, ManualClock()))
        val list = mailbox.binding(backgroundScope)
        assertEquals(MailListStatus.PREPARING, list.status.first { it != MailListStatus.LOADING }, "an index being built is not an empty folder")
        val building = mailbox.uiState.first { !it.loading }
        assertEquals(MailIndexReadiness.PREPARING, building.index)
        assertFalse(building.mailShown, "the counts are withheld")
        assertEquals(MailListStatus.PREPARING, list.status.value)

        // Control's build runs and stamps its generation.
        held.toList().also { held.clear() }.forEach { it() }
        assertEquals(listOf("t3", "t2", "t1"), list.rows.first { it.size == 3 }.map { it.threadId })
        assertEquals(MailListStatus.LOADED, list.status.first { it == MailListStatus.LOADED })
        val built = mailbox.uiState.first { it.index == MailIndexReadiness.READY && it.unreadInView == 1 }
        assertEquals(1, built.folders.first { it.id == MailFolder.INBOX }.unread)
        assertFalse(built.mailIncomplete)
    }

    /** And the other half: once the index is built, a folder with nothing in it is empty, and says so. */
    @Test
    fun a_folder_with_nothing_in_it_is_empty_once_the_index_is_built() = vmTest { owned ->
        val ana = MailTestWorld(backgroundScope).user("ana")
        ana.inboxThreads(3)
        val mailbox = owned.own(mailbox(ana.repository(), ManualClock()))
        mailbox.selectFolder(MailFolder.SPAM)
        val list = mailbox.binding(backgroundScope)
        assertEquals(MailListStatus.EMPTY, list.status.first { it != MailListStatus.LOADING })
        assertEquals(MailIndexReadiness.READY, mailbox.uiState.value.index)
    }

    /**
     * ⚠⚠ A build that stops must not leave the reader on "getting ready" for ever. Its lease is
     * renewed by every slice; while it is, the mailbox waits, showing neither the partial rows nor
     * their counts. Once it runs out with nothing new from Control, the mailbox says the mail is
     * not ready and offers what is there, said to be incomplete; and a build stamped later makes
     * it whole.
     */
    @Test
    fun a_build_that_stops_says_so_and_offers_the_mail_so_far() = vmTest { owned ->
        val ana = MailTestWorld(backgroundScope).user("ana")
        ana.inboxThreads(3)
        ana.save("unread", "t3", MailFolder.INBOX, at = 99, read = false)
        val mail = ana.repository()
        val clock = ManualClock()
        // What the rows and totals hold stays the store's; only the state says a build is under way.
        val state = MutableStateFlow<MailIndexState?>(MailIndexState(generation = 0L, leaseUntilEpochMs = clock.nowMs() + 60_000L))
        val mailbox = owned.own(mailbox(object : MailRepository by mail {
            override fun threadIndexState(): Flow<MailIndexState?> = state
        }, clock))
        val list = mailbox.binding(backgroundScope)

        assertEquals(MailListStatus.PREPARING, list.status.first { it != MailListStatus.LOADING }, "rows so far are not the folder's")
        val building = mailbox.uiState.first { !it.loading }
        assertEquals(0, building.folders.first { it.id == MailFolder.INBOX }.unread, "a count the build has not finished is withheld")
        assertEquals(0, building.unreadInView)

        // A slice renews the lease; the old one running out changes nothing.
        state.value = MailIndexState(generation = 0L, leaseUntilEpochMs = clock.nowMs() + 120_000L)
        clock.now.value += 90_000L
        assertEquals(MailListStatus.PREPARING, list.status.value)

        // No slice for longer than the lease: the build has stopped.
        clock.now.value += 60_000L
        assertEquals(MailListStatus.NOT_READY, list.status.first { it == MailListStatus.NOT_READY })
        assertEquals(MailIndexReadiness.STALLED, mailbox.uiState.value.index)

        mailbox.showMailSoFar()
        assertEquals(listOf("t3", "t2", "t1"), list.rows.first { it.size == 3 }.map { it.threadId })
        assertEquals(MailListStatus.LOADED, list.status.first { it == MailListStatus.LOADED })
        val soFar = mailbox.uiState.first { it.unreadInView == 1 }
        assertTrue(soFar.mailIncomplete, "what is shown is said to be incomplete")
        assertEquals(1, soFar.folders.first { it.id == MailFolder.INBOX }.unread)

        // The next start of Control builds again, and stamps it.
        state.value = MailIndexState(generation = 1L, leaseUntilEpochMs = 0L)
        assertFalse(mailbox.uiState.first { it.index == MailIndexReadiness.READY }.mailIncomplete)
    }

    /** A state row that never comes (no build ever claimed the index) is not a wait for ever either. */
    @Test
    fun no_build_at_all_is_not_a_wait_for_ever() = vmTest { owned ->
        val ana = MailTestWorld(backgroundScope).user("ana")
        ana.inboxThreads(1)
        val mail = ana.repository()
        val clock = ManualClock()
        val mailbox = owned.own(mailbox(object : MailRepository by mail {
            override fun threadIndexState(): Flow<MailIndexState?> = flowOf(null)
        }, clock))
        val list = mailbox.binding(backgroundScope)
        assertEquals(MailListStatus.PREPARING, list.status.first { it != MailListStatus.LOADING })
        clock.now.value += MailIndexReadiness.NO_STATE_GRACE_MS - 1
        assertEquals(MailListStatus.PREPARING, list.status.value, "a Control about to claim its build is given the time a lease is")
        clock.now.value += 1
        assertEquals(MailListStatus.NOT_READY, list.status.first { it == MailListStatus.NOT_READY })
    }

    /**
     * ⚠⚠ A store an older generation indexed (`mail-mailbox-thread-index.md` §11.6): after the
     * update its state row still says generation 1, while this version reads listings where that
     * one never put them. It is not READY (every folder would read empty), and not a stopped
     * build either (its lease is long gone): it is the moment before Control claims the rebuild.
     */
    @Test
    fun a_state_an_older_generation_stamped_is_not_ready_and_not_stalled() = vmTest { owned ->
        val ana = MailTestWorld(backgroundScope).user("ana")
        ana.inboxThreads(1)
        val ctx = ana.proxy.sessionContext
        val stateRef = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(context = ctx.context, type = TList.ID, relationId = MailService.Relations.THREAD_INDEX_STATE),
            isEntity = false,
            elementSchemaId = MailThreadIndexState.ID,
        )
        ctx.database.transaction {
            ctx.database.removeFromArray(stateRef, DataId.StringDataId.create(ctx.context, MailThreadIndexState.ID, MailThreadIndexState.SINGLETON_KEY))
            ctx.database.addToArray(stateRef, MailThreadIndexState.create(ctx.context, generation = MailThreadIndex.GENERATION - 1, emptySet(), emptySet()))
        }
        val clock = ManualClock()
        val list = owned.own(mailbox(ana.repository(), clock)).binding(backgroundScope)

        assertEquals(MailListStatus.PREPARING, list.status.first { it != MailListStatus.LOADING }, "an older generation's index is not this one's")
        clock.now.value += MailIndexReadiness.NO_STATE_GRACE_MS - 1
        assertEquals(MailListStatus.PREPARING, list.status.value, "and not a build that stopped")
    }

    /**
     * ⚠⚠ A state read that never answers (Control unreachable, or refusing the read) is not a
     * spinner for ever: the grace runs from the moment the mailbox asked, not from a first answer.
     */
    @Test
    fun a_state_read_that_never_answers_is_not_a_wait_for_ever() = vmTest { owned ->
        val ana = MailTestWorld(backgroundScope).user("ana")
        ana.inboxThreads(1)
        val mail = ana.repository()
        val clock = ManualClock()
        val mailbox = owned.own(mailbox(object : MailRepository by mail {
            override fun threadIndexState(): Flow<MailIndexState?> = flow { awaitCancellation() }
        }, clock))
        val list = mailbox.binding(backgroundScope)
        assertEquals(MailListStatus.PREPARING, list.status.first { it != MailListStatus.LOADING })
        clock.now.value += MailIndexReadiness.NO_STATE_GRACE_MS
        assertEquals(MailListStatus.NOT_READY, list.status.first { it == MailListStatus.NOT_READY })
    }

    /** ⚠⚠ A first page that failed says so, even while the index is not built: never "getting your mail ready" over it. */
    @Test
    fun a_failed_first_page_is_failed_not_preparing() = vmTest { owned ->
        val ana = MailTestWorld(backgroundScope).user("ana")
        val mail = ana.repository()
        val failed = LoadState.Error(IllegalStateException("Control refused the read"))
        val mailbox = owned.own(mailbox(object : MailRepository by mail {
            override fun threadIndexState(): Flow<MailIndexState?> = flow { awaitCancellation() }
            override fun conversationsPaged(folder: String, label: String?, readContext: CoroutineContext): Flow<PagingData<MailConversation>> =
                flowOf(PagingData.from(emptyList(), sourceLoadStates = LoadStates(refresh = failed, prepend = LoadState.NotLoading(false), append = LoadState.NotLoading(false))))
        }, ManualClock()))
        val list = mailbox.binding(backgroundScope)
        assertEquals(MailListStatus.FAILED, list.status.first { it != MailListStatus.LOADING && it != MailListStatus.PREPARING })
    }
}
