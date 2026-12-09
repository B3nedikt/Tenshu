package org.tenshu.mail.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TResult
import org.tenshu.core.common.TestProxy
import org.tenshu.core.entity.DataId
import org.tenshu.mail.ApplyMailLabel
import org.tenshu.mail.CreateMailLabel
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailLabelEntry
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailService
import org.tenshu.mail.MoveMailMessage
import org.tenshu.mail.ReorderMailLabel
import org.tenshu.mail.UpdateMailLabel
import org.tenshu.mail.DeleteMailLabel
import org.tenshu.mail.applyMailLabel
import org.tenshu.mail.createMailLabel
import org.tenshu.mail.deleteMailLabel
import org.tenshu.mail.deleteMailMessage
import org.tenshu.mail.moveMailMessage
import org.tenshu.mail.proxy.impl.applyMailLabelAutomatically
import org.tenshu.mail.removeMailLabel
import org.tenshu.mail.reorderMailLabel
import org.tenshu.mail.starMailMessage
import org.tenshu.mail.test.RecordingTombstoneEmitter
import org.tenshu.mail.test.TestClock
import org.tenshu.mail.test.createMailProxy
import org.tenshu.mail.test.environmentFor
import org.tenshu.mail.test.mailMessage
import org.tenshu.mail.unstarMailMessage
import org.tenshu.mail.updateMailLabel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The label, star and user-folder operations on one proxy (`mail-private-email-service.md` §3.6).
 * What two devices do to one row is `MailLabelMergersTest` and `MailLabelSyncSystemTest`.
 */
class MailLabelOperationsTest {

    private suspend fun service(proxy: TestProxy): MailService = environmentFor(proxy).getService(MailService.ID)

    private fun assertOk(result: TResult<*>, what: String) = assertTrue(result is TResult.Success<*>, "$what failed: $result")

    private fun rejection(result: TResult<*>): Pair<String, String> {
        assertTrue(result is TResult.Failure<*>, "expected a failure, got $result")
        val error = result.error
        assertTrue(error is InvalidParameter, "expected InvalidParameter, got $error")
        return error.name.get() to error.reason.get()
    }

    private fun TestProxy.seedReceived(messageId: String, receivedAt: Long = 405L) {
        sessionContext.saveData(
            MailMessage.create(
                sessionContext.context,
                MailMessageValues(
                    messageId = messageId, threadId = "thread-$messageId", origin = MailOrigin.RECEIVED,
                    parties = listOf(MailParty.from("fp-alice")), subject = "Hello", body = "Hi",
                    editedAtEpochMs = 400L, sentAtEpochMs = 400L, receivedAtEpochMs = receivedAt, folder = MailFolder.INBOX,
                ),
            )
        )
    }

    private fun TestProxy.label(labelId: String): MailLabel? =
        sessionContext.database.getData(DataId.StringDataId.create(sessionContext.context, MailLabel.ID, labelId)) as? MailLabel

    private fun TestProxy.entry(messageId: String, labelId: String): MailLabelEntry? =
        sessionContext.database.getData(
            DataId.StringDataId.create(sessionContext.context, MailLabelEntry.ID, MailLabelEntry.keyOf(messageId, labelId))
        ) as? MailLabelEntry

    // ── labels and folders ───────────────────────────────────────────────────

    @Test
    fun aLabelIsCreatedLastAmongItsSiblings_andARetryChangesNothing() = runTest {
        val clock = TestClock(1_000L)
        val proxy = createMailProxy(backgroundScope, clock)
        val mail = service(proxy)
        assertOk(mail.createMailLabel("l-work", MailLabel.Kind.LABEL, "Work", "#336699"), "create work")
        assertOk(mail.createMailLabel("l-home", MailLabel.Kind.LABEL, "Home", ""), "create home")
        val home = assertNotNull(proxy.label("l-home"))
        assertTrue(home.order.get() > assertNotNull(proxy.label("l-work")).order.get())

        clock.nowEpochMs = 5_000L
        assertOk(mail.createMailLabel("l-home", MailLabel.Kind.LABEL, "Home again", ""), "retry")
        assertEquals("Home", assertNotNull(proxy.label("l-home")).name.get(), "a retry writes nothing")
    }

    @Test
    fun aCreateIsRefusedWithATypedReason() = runTest {
        val proxy = createMailProxy(backgroundScope)
        val mail = service(proxy)
        val p = CreateMailLabel.Params
        assertEquals(p.LABEL_ID to InvalidParameter.Reasons.BAD_FORMAT, rejection(mail.createMailLabel("SPAM", MailLabel.Kind.FOLDER, "Spam", "")))
        assertEquals(p.LABEL_ID to InvalidParameter.Reasons.BAD_FORMAT, rejection(mail.createMailLabel(MailLabel.STARRED, MailLabel.Kind.LABEL, "S", "")))
        assertEquals(p.LABEL_ID to InvalidParameter.Reasons.BAD_FORMAT, rejection(mail.createMailLabel("a|b", MailLabel.Kind.LABEL, "S", "")))
        // A later version's `SPAM` would make `spam` a respelling of it.
        assertEquals(p.LABEL_ID to InvalidParameter.Reasons.BAD_FORMAT, rejection(mail.createMailLabel("spam", MailLabel.Kind.FOLDER, "Spam", "")))
        assertEquals(p.KIND to InvalidParameter.Reasons.BAD_FORMAT, rejection(mail.createMailLabel("l-x1", "TAG", "S", "")))
        assertEquals(p.NAME to InvalidParameter.Reasons.EMPTY, rejection(mail.createMailLabel("l-x1", MailLabel.Kind.LABEL, " ", "")))
        assertEquals(p.COLOR to InvalidParameter.Reasons.BAD_FORMAT, rejection(mail.createMailLabel("l-x1", MailLabel.Kind.LABEL, "S", "red")))
        assertEquals(p.PARENT_ID to InvalidParameter.Reasons.GONE, rejection(mail.createMailLabel("l-x1", MailLabel.Kind.LABEL, "S", "", parentId = "nope")))

        assertOk(mail.createMailLabel("l-f1", MailLabel.Kind.FOLDER, "Folder", ""), "folder")
        assertEquals(
            p.PARENT_ID to InvalidParameter.Reasons.OUT_OF_RANGE,
            rejection(mail.createMailLabel("l-x1", MailLabel.Kind.LABEL, "S", "", parentId = "l-f1")),
            "a label cannot nest under a folder",
        )
        assertEquals(p.LABEL_ID to InvalidParameter.Reasons.OUT_OF_RANGE, rejection(mail.createMailLabel("l-f1", MailLabel.Kind.LABEL, "S", "")))
    }

    @Test
    fun foldersNestToTheMaximumDepthAndNoFurther() = runTest {
        val proxy = createMailProxy(backgroundScope)
        val mail = service(proxy)
        assertOk(mail.createMailLabel("l-f1", MailLabel.Kind.FOLDER, "One", ""), "l-f1")
        assertOk(mail.createMailLabel("l-f2", MailLabel.Kind.FOLDER, "Two", "", parentId = "l-f1"), "l-f2")
        assertOk(mail.createMailLabel("l-f3", MailLabel.Kind.FOLDER, "Three", "", parentId = "l-f2"), "l-f3")
        assertEquals("l-f2", assertNotNull(proxy.label("l-f3")).parentId.get())
        assertEquals(
            CreateMailLabel.Params.PARENT_ID to InvalidParameter.Reasons.OUT_OF_RANGE,
            rejection(mail.createMailLabel("l-f4", MailLabel.Kind.FOLDER, "Four", "", parentId = "l-f3")),
        )
    }

    @Test
    fun anUpdateAdvancesItsStamp_andANoOpWritesNothing() = runTest {
        val clock = TestClock(1_000L)
        val proxy = createMailProxy(backgroundScope, clock)
        val mail = service(proxy)
        assertOk(mail.createMailLabel("l-work", MailLabel.Kind.LABEL, "Work", ""), "create")
        clock.nowEpochMs = 2_000L
        assertOk(mail.updateMailLabel("l-work", "Job", "#112233", notify = false), "rename")
        val renamed = assertNotNull(proxy.label("l-work"))
        assertEquals("Job", renamed.name.get())
        assertEquals(2_000L, renamed.editedAtEpochMs.get())
        clock.nowEpochMs = 3_000L
        assertOk(mail.updateMailLabel("l-work", "Job", "#112233", notify = false), "same again")
        assertEquals(2_000L, assertNotNull(proxy.label("l-work")).editedAtEpochMs.get(), "a no-op is not stamped")

        assertEquals(UpdateMailLabel.Params.LABEL_ID to InvalidParameter.Reasons.GONE, rejection(mail.updateMailLabel("nope", "X", "", true)))
        assertEquals(
            UpdateMailLabel.Params.LABEL_ID to InvalidParameter.Reasons.OUT_OF_RANGE,
            rejection(mail.updateMailLabel(MailLabel.STARRED, "X", "", true)),
        )
    }

    @Test
    fun aReorderIsOneWriteWhileThereIsAGap_andRenumbersWhenThereIsNone() = runTest {
        val clock = TestClock(1_000L)
        val proxy = createMailProxy(backgroundScope, clock)
        val mail = service(proxy)
        for (id in listOf("l-a1", "l-b1", "l-c1")) assertOk(mail.createMailLabel(id, MailLabel.Kind.LABEL, id, ""), id)
        fun order() = listOf("l-a1", "l-b1", "l-c1").sortedBy { proxy.label(it)!!.order.get() }

        clock.nowEpochMs = 2_000L
        assertOk(mail.reorderMailLabel("l-c1", beforeLabelId = "l-a1"), "c before a")
        assertEquals(listOf("l-c1", "l-a1", "l-b1"), order())
        assertEquals(1_000L, proxy.label("l-a1")!!.orderChangedAtEpochMs.get(), "only the moved label is written")

        assertOk(mail.reorderMailLabel("l-c1"), "c last")
        assertEquals(listOf("l-a1", "l-b1", "l-c1"), order())
        val stamp = proxy.label("l-c1")!!.orderChangedAtEpochMs.get()
        clock.nowEpochMs = 9_000L
        assertOk(mail.reorderMailLabel("l-c1"), "c last again")
        assertEquals(stamp, proxy.label("l-c1")!!.orderChangedAtEpochMs.get(), "already there: nothing written")

        // Squeeze until there is no gap left between a1 and b1.
        repeat(12) {
            assertOk(mail.reorderMailLabel("l-c1", beforeLabelId = "l-b1"), "c between")
            assertOk(mail.reorderMailLabel("l-b1", beforeLabelId = "l-c1"), "b between")
        }
        assertEquals(3, listOf("l-a1", "l-b1", "l-c1").map { proxy.label(it)!!.order.get() }.toSet().size, "orders stay distinct")

        assertEquals(
            ReorderMailLabel.Params.BEFORE_LABEL_ID to InvalidParameter.Reasons.OUT_OF_RANGE,
            rejection(mail.reorderMailLabel("l-a1", beforeLabelId = "nope")),
        )
    }

    // ── membership ───────────────────────────────────────────────────────────

    @Test
    fun applyAndRemove_keepTheRemovalAsTheUsersRow() = runTest {
        val clock = TestClock(1_000L)
        val proxy = createMailProxy(backgroundScope, clock)
        val mail = service(proxy)
        proxy.seedReceived("m1")
        assertOk(mail.createMailLabel("l-work", MailLabel.Kind.LABEL, "Work", ""), "create")

        assertOk(mail.applyMailLabel("m1", "l-work"), "apply")
        val applied = assertNotNull(proxy.entry("m1", "l-work"))
        assertTrue(applied.applied.get() && applied.byUser.get())
        assertEquals(405L, applied.sortKey.get(), "sorted by when the message arrived")

        clock.nowEpochMs = 2_000L
        assertOk(mail.removeMailLabel("m1", "l-work"), "remove")
        val removed = assertNotNull(proxy.entry("m1", "l-work"), "⚠⚠ a removal stays a row")
        assertEquals(false, removed.applied.get())
        assertEquals(true, removed.byUser.get())
        assertEquals(2_000L, removed.changedAtEpochMs.get())

        clock.nowEpochMs = 3_000L
        assertOk(mail.removeMailLabel("m1", "l-work"), "remove again")
        assertEquals(2_000L, proxy.entry("m1", "l-work")!!.changedAtEpochMs.get(), "a no-op is not stamped")
    }

    @Test
    fun starIsTheSystemLabel() = runTest {
        val proxy = createMailProxy(backgroundScope)
        val mail = service(proxy)
        proxy.seedReceived("m1")
        assertOk(mail.starMailMessage("m1"), "star")
        assertEquals(true, proxy.entry("m1", MailLabel.STARRED)?.applied?.get())
        assertOk(mail.unstarMailMessage("m1"), "unstar")
        assertEquals(false, proxy.entry("m1", MailLabel.STARRED)?.applied?.get())
        assertEquals(
            DeleteMailLabel.Params.LABEL_ID to InvalidParameter.Reasons.OUT_OF_RANGE,
            rejection(mail.deleteMailLabel(MailLabel.STARRED)),
        )
    }

    @Test
    fun applyIsRefusedForAFolder_aMissingLabel_andAMissingMessage() = runTest {
        val proxy = createMailProxy(backgroundScope)
        val mail = service(proxy)
        proxy.seedReceived("m1")
        assertOk(mail.createMailLabel("l-f1", MailLabel.Kind.FOLDER, "Folder", ""), "folder")
        assertOk(mail.createMailLabel("l-work", MailLabel.Kind.LABEL, "Work", ""), "label")
        val p = ApplyMailLabel.Params
        assertEquals(p.LABEL_ID to InvalidParameter.Reasons.OUT_OF_RANGE, rejection(mail.applyMailLabel("m1", "l-f1")))
        assertEquals(p.LABEL_ID to InvalidParameter.Reasons.GONE, rejection(mail.applyMailLabel("m1", "nope")))
        assertEquals(p.MESSAGE_ID to InvalidParameter.Reasons.GONE, rejection(mail.applyMailLabel("nope", "l-work")))
    }

    /** ⚠⚠ The automatic seam never touches a row the user wrote, applied or removed. */
    @Test
    fun anAutomaticApplicationWritesOnlyWhereThereIsNoRow() = runTest {
        val proxy = createMailProxy(backgroundScope)
        val mail = service(proxy)
        proxy.seedReceived("m1")
        proxy.seedReceived("m2")
        assertOk(mail.createMailLabel("l-work", MailLabel.Kind.LABEL, "Work", ""), "label")
        assertOk(mail.applyMailLabel("m1", "l-work"), "apply")
        assertOk(mail.removeMailLabel("m1", "l-work"), "remove")

        assertEquals(false, proxy.sessionContext.applyMailLabelAutomatically("m1", "l-work"))
        assertEquals(false, proxy.entry("m1", "l-work")!!.applied.get(), "the user's removal stands")

        assertEquals(true, proxy.sessionContext.applyMailLabelAutomatically("m2", "l-work"))
        val automatic = assertNotNull(proxy.entry("m2", "l-work"))
        assertTrue(automatic.applied.get() && !automatic.byUser.get())
        assertEquals(0L, automatic.changedAtEpochMs.get())
    }

    // ── user folders ─────────────────────────────────────────────────────────

    @Test
    fun aMessageMovesIntoAUserFolderThatExists_andNoOther() = runTest {
        val proxy = createMailProxy(backgroundScope)
        val mail = service(proxy)
        proxy.seedReceived("m1")
        assertOk(mail.createMailLabel("l-f1", MailLabel.Kind.FOLDER, "Receipts", ""), "folder")
        assertOk(mail.createMailLabel("l-work", MailLabel.Kind.LABEL, "Work", ""), "label")

        assertOk(mail.moveMailMessage("m1", "l-f1"), "move to a user folder")
        assertEquals("l-f1", proxy.mailMessage("m1")!!.folder.get())
        assertEquals(MoveMailMessage.Params.FOLDER to InvalidParameter.Reasons.BAD_FORMAT, rejection(mail.moveMailMessage("m1", "l-work")))
        assertEquals(MoveMailMessage.Params.FOLDER to InvalidParameter.Reasons.BAD_FORMAT, rejection(mail.moveMailMessage("m1", "nope")))
    }

    @Test
    fun deletingAFolderLeavesItsMailWhereItIs_listedUnderArchive() = runTest {
        val tombstones = RecordingTombstoneEmitter()
        val proxy = createMailProxy(backgroundScope, tombstoneEmitter = tombstones)
        val mail = service(proxy)
        proxy.seedReceived("m1")
        assertOk(mail.createMailLabel("l-f1", MailLabel.Kind.FOLDER, "Receipts", ""), "folder")
        assertOk(mail.moveMailMessage("m1", "l-f1"), "move")
        assertOk(mail.deleteMailLabel("l-f1"), "delete")

        assertNull(proxy.label("l-f1"))
        assertEquals(listOf("l-f1" to MailLabel.ID), tombstones.emitted)
        assertEquals("l-f1", proxy.mailMessage("m1")!!.folder.get(), "the message is not rewritten")
        assertEquals(MailFolder.ARCHIVE, MailFolder.listedAs("l-f1", userFolders = emptySet()))
        assertEquals("SPAM", MailFolder.listedAs("SPAM", userFolders = emptySet()), "a newer version's folder is shown by name")
    }

    // ── cascades ─────────────────────────────────────────────────────────────

    @Test
    fun deletingALabelTombstonesEveryRowOfIt() = runTest {
        val tombstones = RecordingTombstoneEmitter()
        val proxy = createMailProxy(backgroundScope, tombstoneEmitter = tombstones)
        val mail = service(proxy)
        proxy.seedReceived("m1")
        proxy.seedReceived("m2")
        assertOk(mail.createMailLabel("l-work", MailLabel.Kind.LABEL, "Work", ""), "label")
        assertOk(mail.applyMailLabel("m1", "l-work"), "apply")
        assertOk(mail.applyMailLabel("m2", "l-work"), "apply")
        assertOk(mail.removeMailLabel("m2", "l-work"), "remove")
        assertOk(mail.starMailMessage("m1"), "star")

        assertOk(mail.deleteMailLabel("l-work"), "delete")
        assertNull(proxy.entry("m1", "l-work"))
        assertNull(proxy.entry("m2", "l-work"))
        assertNotNull(proxy.entry("m1", MailLabel.STARRED), "another label's row is untouched")
        assertEquals(
            setOf("l-work" to MailLabel.ID, "m1|l-work" to MailLabelEntry.ID, "m2|l-work" to MailLabelEntry.ID),
            tombstones.emitted.toSet(),
        )
    }

    @Test
    fun deletingAMessageForGoodTombstonesEachOfItsLabelRows() = runTest {
        val tombstones = RecordingTombstoneEmitter()
        val proxy = createMailProxy(backgroundScope, tombstoneEmitter = tombstones)
        val mail = service(proxy)
        proxy.seedReceived("m1")
        proxy.seedReceived("m2")
        assertOk(mail.createMailLabel("l-work", MailLabel.Kind.LABEL, "Work", ""), "label")
        assertOk(mail.applyMailLabel("m1", "l-work"), "apply")
        assertOk(mail.starMailMessage("m1"), "star")
        assertOk(mail.starMailMessage("m2"), "star other")

        assertOk(mail.deleteMailMessage("m1"), "delete")
        assertNull(proxy.entry("m1", "l-work"))
        assertNull(proxy.entry("m1", MailLabel.STARRED))
        assertNotNull(proxy.entry("m2", MailLabel.STARRED), "another message's row is untouched")
        assertEquals(
            setOf("m1" to MailMessage.ID, "m1|l-work" to MailLabelEntry.ID, "m1|STARRED" to MailLabelEntry.ID),
            tombstones.emitted.toSet(),
        )
    }
}
