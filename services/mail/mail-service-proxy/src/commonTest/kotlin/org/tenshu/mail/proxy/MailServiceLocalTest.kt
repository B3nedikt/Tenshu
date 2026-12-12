package org.tenshu.mail.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.collection.list.search
import org.tenshu.core.common.TestProxy
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.equalTo
import org.tenshu.core.resolve
import org.tenshu.mail.DeleteMailMessage
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.MailService
import org.tenshu.mail.MoveMailMessage
import org.tenshu.mail.SaveMailDraft
import org.tenshu.mail.SetMailMessageRead
import org.tenshu.mail.deleteMailMessage
import org.tenshu.mail.fingerprintsWithRole
import org.tenshu.mail.isOwn
import org.tenshu.mail.isUnsentDraft
import org.tenshu.mail.moveMailMessage
import org.tenshu.mail.parties
import org.tenshu.mail.saveMailDraft
import org.tenshu.mail.setMailMessageRead
import org.tenshu.mail.test.TestClock
import org.tenshu.mail.test.createMailProxy
import org.tenshu.mail.test.environmentFor
import org.tenshu.mail.test.mailMessage
import org.tenshu.mail.test.mailMessagesRelation
import org.tenshu.mail.values
import org.tenshu.sync.common.TombstoneEmitter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Local single-proxy round trip over the mail operations: each one is called through the SDK
 * chain, and the row it wrote is read back from the store.
 *
 * ⚠ Not a sync test. What two devices do to one message is `MailMessageMergerTest`.
 */
class MailServiceLocalTest {

    private suspend fun service(proxy: TestProxy): MailService =
        environmentFor(proxy).getService(MailService.ID)

    private fun assertOk(result: TResult<*>, what: String) =
        assertTrue(result is TResult.Success<*>, "$what failed: $result")

    /** The typed failure of [result]: which parameter, and why. */
    private fun rejection(result: TResult<*>): Pair<String, String> {
        assertTrue(result is TResult.Failure<*>, "expected a failure, got $result")
        val error = result.error
        assertTrue(error is InvalidParameter, "expected InvalidParameter, got $error")
        return error.name.get() to error.reason.get()
    }

    /** A row written the way the collector writes a received message: every state stamp `0`. */
    private fun TestProxy.seedReceived(messageId: String, sentAt: Long = 400L) {
        sessionContext.saveData(
            MailMessage.create(
                sessionContext.context,
                MailMessageValues(
                    messageId = messageId,
                    threadId = "thread-$messageId",
                    origin = MailOrigin.RECEIVED,
                    parties = listOf(MailParty.from("fp-alice"), MailParty.to("fp-me")),
                    subject = "Hello",
                    body = "Hi there",
                    editedAtEpochMs = sentAt,
                    sentAtEpochMs = sentAt,
                    receivedAtEpochMs = sentAt + 5,
                    folder = MailFolder.INBOX,
                    read = false,
                ),
            )
        )
    }

    private fun recipients(vararg fingerprints: String): List<MailParty> = fingerprints.map { MailParty.to(it) }

    private fun MailMessage.toFingerprints(): List<String> = fingerprintsWithRole(MailParty.Role.TO)

    private fun TestProxy.foldersInRelation(): Map<String, String> =
        mailMessagesRelation().associate { it.text(MailMessage.Field.MESSAGE_ID) to it.text(MailMessage.Field.FOLDER) }

    private fun Data.text(fieldId: String): String = when (this) {
        is Entity<*> -> getFieldValue<TString>(fieldId).get()
        is Composite -> getField<TString>(fieldId).get()
        else -> error("not a row: $this")
    }

    // ---- drafts -------------------------------------------------------------------------------

    @Test
    fun aNewDraftStartsItsOwnThread_inDrafts_andIsReadableThroughTheChain() = runTest {
        val clock = TestClock(1_000L)
        val proxy = createMailProxy(backgroundScope, clock)
        val service = service(proxy)

        assertOk(service.saveMailDraft("d1", recipients("fp-bob", "fp-carol"), "Lunch", "Thursday?"), "saveMailDraft")

        val row = assertNotNull(proxy.mailMessage("d1"), "the draft was not written")
        assertEquals("d1", row.threadId.get(), "a new draft is the first message of its own thread")
        assertTrue(row.isOwn)
        assertEquals(MailSecurity.LOCAL, row.security.get())
        assertEquals(listOf("fp-bob", "fp-carol"), row.toFingerprints())
        assertEquals("Thursday?", row.preview.get())
        assertEquals("Lunch", row.subject.get())
        assertEquals("Thursday?", row.body.get())
        assertEquals(1_000L, row.editedAtEpochMs.get())
        assertEquals(0L, row.sentAtEpochMs.get())
        assertEquals(0L, row.receivedAtEpochMs.get())
        assertEquals(MailFolder.DRAFTS, row.folder.get())
        assertEquals(true, row.read.get())
        assertTrue(row.isUnsentDraft)

        // The maintained relation lists it, and the chain DSL finds it by folder.
        assertEquals(mapOf("d1" to MailFolder.DRAFTS), proxy.foldersInRelation())
        val found = service.messages.search<MailMessage> { folder equalTo MailFolder.DRAFTS }.resolve()
        if (found is TResult.Failure<*>) error("search failed: ${found.error}")
        val entity = assertNotNull((found as TResult.Success<*>).value, "the draft is not reachable through the chain")
        assertEquals("d1", (entity as Composite).getField<TString>(MailMessage.Field.MESSAGE_ID).get())
        val none = service.messages.search<MailMessage> { folder equalTo MailFolder.INBOX }.resolve()
        assertNull((none as? TResult.Success<*>)?.value, "a draft must not be listed under Inbox")
    }

    @Test
    fun aReplyDraftJoinsTheThreadItNames() = runTest {
        val proxy = createMailProxy(backgroundScope)
        assertOk(service(proxy).saveMailDraft("d2", recipients("fp-alice"), "Re: Hello", "Sure", threadId = "thread-7"), "saveMailDraft")
        assertEquals("thread-7", proxy.mailMessage("d2")?.threadId?.get())
    }

    /** ⚠⚠ The replace-write hazard: an edit must not reset anything it did not mean to change. */
    @Test
    fun editingADraftReplacesItsContent_andKeepsItsThreadFolderAndState() = runTest {
        val clock = TestClock(1_000L)
        val proxy = createMailProxy(backgroundScope, clock)
        val service = service(proxy)
        service.saveMailDraft("d1", recipients("fp-bob"), "Lunch", "Thursday?", threadId = "thread-7")
        clock.nowEpochMs = 2_000L
        assertOk(service.moveMailMessage("d1", MailFolder.TRASH), "move to trash")
        val before = proxy.mailMessage("d1")!!.values()

        clock.nowEpochMs = 3_000L
        // A different thread is named here on purpose: an existing draft keeps the one it has.
        assertOk(service.saveMailDraft("d1", recipients("fp-carol"), "Dinner", "Friday?", threadId = "thread-other"), "edit")

        val row = proxy.mailMessage("d1")!!
        assertEquals("Dinner", row.subject.get())
        assertEquals("Friday?", row.body.get())
        assertEquals(listOf("fp-carol"), row.toFingerprints())
        assertEquals(3_000L, row.editedAtEpochMs.get())
        assertEquals("thread-7", row.threadId.get(), "the thread was replaced by the edit")
        assertEquals(MailFolder.TRASH, row.folder.get(), "the edit moved the draft out of Trash")
        assertEquals(before.folderChangedAtEpochMs, row.folderChangedAtEpochMs.get(), "a content edit advanced the folder stamp")
        assertEquals(before.readChangedAtEpochMs, row.readChangedAtEpochMs.get(), "a content edit advanced the read stamp")
        assertEquals(1, proxy.mailMessagesRelation().size, "the edit filed a second row")
    }

    @Test
    fun aSecondSaveSupersedesTheFirst_evenWhenTheClockHasNotMoved() = runTest {
        val clock = TestClock(1_000L)
        val proxy = createMailProxy(backgroundScope, clock)
        val service = service(proxy)
        service.saveMailDraft("d1", emptyList(), "a", "a")
        service.saveMailDraft("d1", emptyList(), "b", "b")
        clock.nowEpochMs = 500L // the clock went backwards
        service.saveMailDraft("d1", emptyList(), "c", "c")
        assertEquals(1_002L, proxy.mailMessage("d1")!!.editedAtEpochMs.get())
    }

    @Test
    fun duplicateRecipientsAreStoredOnce_inOrder() = runTest {
        val proxy = createMailProxy(backgroundScope)
        assertOk(service(proxy).saveMailDraft("d1", recipients("fp-bob", "fp-carol", "fp-bob"), "s", "b"), "saveMailDraft")
        assertEquals(listOf("fp-bob", "fp-carol"), proxy.mailMessage("d1")!!.toFingerprints())
    }

    /** A draft may name anyone, Cc and internet addresses included; sending decides what it can deliver. */
    @Test
    fun aDraftKeepsEveryKindOfRecipient() = runTest {
        val proxy = createMailProxy(backgroundScope)
        val parties = listOf(
            MailParty.to("fp-bob"),
            MailParty(role = MailParty.Role.CC, address = "carol@example.org", displayName = "Carol"),
            MailParty(role = MailParty.Role.BCC, fingerprint = "fp-dave"),
        )
        assertOk(service(proxy).saveMailDraft("d1", parties, "s", "b"), "saveMailDraft")
        assertEquals(parties, proxy.mailMessage("d1")!!.parties())
    }

    @Test
    fun aDraftIsRefused_forABlankId_aBadRecipient_orAMessageThatIsNotADraft() = runTest {
        val proxy = createMailProxy(backgroundScope)
        val service = service(proxy)
        proxy.seedReceived("r1")

        assertEquals(
            SaveMailDraft.Params.MESSAGE_ID to InvalidParameter.Reasons.EMPTY,
            rejection(service.saveMailDraft(" ", recipients("fp-bob"), "s", "b")),
        )
        assertEquals(
            // A draft names no sender: the sender is this user.
            SaveMailDraft.Params.RECIPIENTS to InvalidParameter.Reasons.BAD_FORMAT,
            rejection(service.saveMailDraft("d1", listOf(MailParty.from("fp-bob")), "s", "b")),
        )
        // A role this version does not know cannot be written from here.
        assertEquals(
            SaveMailDraft.Params.RECIPIENTS to InvalidParameter.Reasons.BAD_FORMAT,
            rejection(service.saveMailDraft("d1", listOf(MailParty(role = "SENDER_ON_BEHALF", fingerprint = "fp-bob")), "s", "b")),
        )
        // ⚠⚠ Received mail is never rewritten — and the row must be exactly as it was.
        assertEquals(
            SaveMailDraft.Params.MESSAGE_ID to InvalidParameter.Reasons.OUT_OF_RANGE,
            rejection(service.saveMailDraft("r1", recipients("fp-bob"), "forged subject", "forged body")),
        )
        val untouched = proxy.mailMessage("r1")!!
        assertEquals("Hello", untouched.subject.get())
        assertEquals(listOf(MailParty.from("fp-alice"), MailParty.to("fp-me")), untouched.parties())
        assertNull(proxy.mailMessage("d1"), "a refused draft was written anyway")
    }

    // ---- folders ------------------------------------------------------------------------------

    @Test
    fun movingAMessageChangesItsFolder_andAdvancesOnlyTheFolderStamp() = runTest {
        val clock = TestClock(5_000L)
        val proxy = createMailProxy(backgroundScope, clock)
        val service = service(proxy)
        proxy.seedReceived("r1")

        assertOk(service.moveMailMessage("r1", MailFolder.ARCHIVE), "move")

        val row = proxy.mailMessage("r1")!!
        assertEquals(MailFolder.ARCHIVE, row.folder.get())
        assertEquals(5_000L, row.folderChangedAtEpochMs.get())
        assertEquals(0L, row.readChangedAtEpochMs.get(), "a move advanced the read stamp")
        assertEquals(false, row.read.get(), "a move changed the read flag")
        assertEquals("Hi there", row.body.get(), "a move dropped the content")
        assertEquals(405L, row.receivedAtEpochMs.get())
        assertEquals(mapOf("r1" to MailFolder.ARCHIVE), proxy.foldersInRelation())
    }

    /** ⚠⚠ The merger prefers the greater stamp, so a change stamped too low would be undone. */
    @Test
    fun aStateChangeAlwaysOutranksTheStateItReplaces_evenWhenTheClockIsBehind() = runTest {
        val clock = TestClock(5_000L)
        val proxy = createMailProxy(backgroundScope, clock)
        val service = service(proxy)
        proxy.seedReceived("r1")
        service.moveMailMessage("r1", MailFolder.ARCHIVE)

        clock.nowEpochMs = 10L // this device's clock is far behind the stamp already stored
        assertOk(service.moveMailMessage("r1", MailFolder.TRASH), "move")
        assertEquals(5_001L, proxy.mailMessage("r1")!!.folderChangedAtEpochMs.get())
        assertOk(service.setMailMessageRead(listOf("r1"), true), "read")
        // Past the newest stamp on the row, not just past the read register's own `0`.
        assertEquals(5_002L, proxy.mailMessage("r1")!!.readChangedAtEpochMs.get())
    }

    /** A no-op must not outrank another device's real change. */
    @Test
    fun movingToTheSameFolder_orRepeatingARead_changesNothing() = runTest {
        val clock = TestClock(5_000L)
        val proxy = createMailProxy(backgroundScope, clock)
        val service = service(proxy)
        proxy.seedReceived("r1")

        clock.nowEpochMs = 9_000L
        assertOk(service.moveMailMessage("r1", MailFolder.INBOX), "move to the same folder")
        assertOk(service.setMailMessageRead(listOf("r1"), false), "mark unread what is unread")
        val untouched = proxy.mailMessage("r1")!!
        assertEquals(0L, untouched.folderChangedAtEpochMs.get(), "a no-op advanced the folder stamp")
        assertEquals(0L, untouched.readChangedAtEpochMs.get(), "a no-op advanced the read stamp")
    }

    @Test
    fun aMoveIsRefused_whenTheFolderDoesNotFitTheMessage() = runTest {
        val proxy = createMailProxy(backgroundScope)
        val service = service(proxy)
        proxy.seedReceived("r1")
        service.saveMailDraft("d1", recipients("fp-bob"), "s", "b")

        val notAllowed = MoveMailMessage.Params.FOLDER to InvalidParameter.Reasons.OUT_OF_RANGE
        assertEquals(notAllowed, rejection(service.moveMailMessage("r1", MailFolder.SENT)))
        assertEquals(notAllowed, rejection(service.moveMailMessage("r1", MailFolder.DRAFTS)))
        assertEquals(notAllowed, rejection(service.moveMailMessage("d1", MailFolder.INBOX)))
        assertEquals(notAllowed, rejection(service.moveMailMessage("d1", MailFolder.ARCHIVE)))
        assertEquals(
            MoveMailMessage.Params.FOLDER to InvalidParameter.Reasons.BAD_FORMAT,
            rejection(service.moveMailMessage("r1", "Spam")),
        )
        assertEquals(
            MoveMailMessage.Params.MESSAGE_ID to InvalidParameter.Reasons.GONE,
            rejection(service.moveMailMessage("nope", MailFolder.TRASH)),
        )
        assertEquals(MailFolder.INBOX, proxy.mailMessage("r1")!!.folder.get())
        assertEquals(MailFolder.DRAFTS, proxy.mailMessage("d1")!!.folder.get())

        // A draft may go to Trash and come back.
        assertOk(service.moveMailMessage("d1", MailFolder.TRASH), "draft to trash")
        assertOk(service.moveMailMessage("d1", MailFolder.DRAFTS), "draft back")
    }

    /** ⚠⚠ A newer client's party must survive this version's next write of the row. */
    @Test
    fun aStateChangeKeepsAPartyWhoseRoleThisVersionDoesNotKnow() = runTest {
        val proxy = createMailProxy(backgroundScope, TestClock(5_000L))
        val service = service(proxy)
        val parties = listOf(
            MailParty.from("fp-alice"),
            MailParty(role = "SENDER_ON_BEHALF", address = "assistant@example.org"),
            MailParty.to("fp-me"),
        )
        proxy.sessionContext.saveData(
            MailMessage.create(
                proxy.sessionContext.context,
                MailMessageValues(
                    messageId = "r1", threadId = "r1", origin = MailOrigin.RECEIVED, parties = parties,
                    subject = "s", body = "b", sentAtEpochMs = 400L, editedAtEpochMs = 400L,
                    receivedAtEpochMs = 405L, folder = MailFolder.INBOX,
                ),
            )
        )

        assertOk(service.setMailMessageRead(listOf("r1"), true), "mark read")
        assertOk(service.moveMailMessage("r1", MailFolder.ARCHIVE), "move")

        assertEquals(parties, proxy.mailMessage("r1")!!.parties())
    }

    // ---- read ---------------------------------------------------------------------------------

    @Test
    fun markingReadAndUnread_keepsTheFolderAndTheContent() = runTest {
        val clock = TestClock(5_000L)
        val proxy = createMailProxy(backgroundScope, clock)
        val service = service(proxy)
        proxy.seedReceived("r1")
        service.moveMailMessage("r1", MailFolder.ARCHIVE)

        clock.nowEpochMs = 6_000L
        assertOk(service.setMailMessageRead(listOf("r1"), true), "mark read")
        var row = proxy.mailMessage("r1")!!
        assertEquals(true, row.read.get())
        assertEquals(MailFolder.ARCHIVE, row.folder.get(), "marking read moved the message")
        assertEquals(6_000L, row.readChangedAtEpochMs.get())
        assertEquals(5_000L, row.folderChangedAtEpochMs.get(), "marking read advanced the folder stamp")
        assertEquals("Hello", row.subject.get())

        clock.nowEpochMs = 7_000L
        assertOk(service.setMailMessageRead(listOf("r1"), false), "mark unread")
        row = proxy.mailMessage("r1")!!
        assertEquals(false, row.read.get())
        assertEquals(7_000L, row.readChangedAtEpochMs.get())
    }

    /**
     * "Mark all as read": one call marks every message named. ⚠ A message gone since the list was
     * shown is skipped, not refused, and one already read keeps the stamp of its own change.
     */
    @Test
    fun oneCallMarksEveryMessageNamed_skippingOnesThatAreGone() = runTest {
        val clock = TestClock(5_000L)
        val proxy = createMailProxy(backgroundScope, clock)
        val service = service(proxy)
        proxy.seedReceived("r1")
        proxy.seedReceived("r2")
        proxy.seedReceived("r3")
        proxy.seedReceived("other")
        clock.nowEpochMs = 6_000L
        assertOk(service.setMailMessageRead(listOf("r3"), true), "read before")

        clock.nowEpochMs = 8_000L
        assertOk(service.setMailMessageRead(listOf("r1", "gone", "r2", "r3", "r1"), true), "mark several")

        assertEquals(8_000L, proxy.mailMessage("r1")!!.readChangedAtEpochMs.get())
        assertEquals(true, proxy.mailMessage("r1")!!.read.get())
        assertEquals(true, proxy.mailMessage("r2")!!.read.get(), "a message after a gone one was not marked")
        assertEquals(6_000L, proxy.mailMessage("r3")!!.readChangedAtEpochMs.get(), "an already-read message was stamped again")
        assertEquals(false, proxy.mailMessage("other")!!.read.get(), "a message not named was marked")
        assertEquals(null, proxy.mailMessage("gone"), "a gone id was written")
        assertOk(service.setMailMessageRead(emptyList(), true), "an empty list")
    }

    @Test
    fun moreIdsThanOneCallTakes_areRefused_andNothingIsMarked() = runTest {
        val proxy = createMailProxy(backgroundScope)
        val service = service(proxy)
        proxy.seedReceived("r1")

        val most = List(SetMailMessageRead.MAX_MESSAGE_IDS - 1) { "x$it" } + "r1"
        assertOk(service.setMailMessageRead(most, true), "the most one call takes")
        assertEquals(true, proxy.mailMessage("r1")!!.read.get())

        assertEquals(
            SetMailMessageRead.Params.MESSAGE_IDS to InvalidParameter.Reasons.OUT_OF_RANGE,
            rejection(service.setMailMessageRead(most + "one-more", false)),
        )
        assertEquals(true, proxy.mailMessage("r1")!!.read.get(), "a refused call marked a message")
    }

    // ---- delete -------------------------------------------------------------------------------

    /** ⚠ A fake with no realm: it records the id it was asked to tombstone, not a wire name. */
    private class RecordingTombstones : TombstoneEmitter {
        val emitted = mutableListOf<Pair<String, String>>()

        override fun emit(targetEntityIdHash: String, targetEntityType: String, revokedDeviceId: String?): String? =
            error("the mail service must tombstone by id, never by a hash it computed itself")

        override fun emit(targetEntityId: DataId, targetEntityType: String, revokedDeviceId: String?): String? {
            emitted += (targetEntityId as DataId.StringDataId).keyValue.get() to targetEntityType
            return "block-${emitted.size}"
        }
    }

    @Test
    fun deletingRemovesTheRow_leavesTheOthers_andEmitsItsTombstone() = runTest {
        val tombstones = RecordingTombstones()
        val proxy = createMailProxy(backgroundScope, tombstoneEmitter = tombstones)
        val service = service(proxy)
        proxy.seedReceived("r1")
        proxy.seedReceived("r2")

        assertOk(service.deleteMailMessage("r1"), "delete")

        assertNull(proxy.mailMessage("r1"))
        assertNotNull(proxy.mailMessage("r2"))
        assertEquals(setOf("r2"), proxy.foldersInRelation().keys, "the relation still lists the deleted row")
        assertEquals(listOf("r1" to MailMessage.ID), tombstones.emitted)
    }

    /** Another device may hold a row this one has not pulled yet. */
    @Test
    fun deletingAnUnknownMessageSucceeds_andStillEmitsATombstone() = runTest {
        val tombstones = RecordingTombstones()
        val proxy = createMailProxy(backgroundScope, tombstoneEmitter = tombstones)
        assertOk(service(proxy).deleteMailMessage("never-seen"), "delete")
        assertEquals(listOf("never-seen" to MailMessage.ID), tombstones.emitted)
        assertEquals(DeleteMailMessage.ID, "tenshu/mail/service/deleteMailMessage")
    }
}
