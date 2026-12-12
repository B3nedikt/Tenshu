package org.tenshu.mail.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.entity.Entity
import org.tenshu.core.number.TInteger
import org.tenshu.core.trait.ConflictStrategy
import org.tenshu.core.trait.Syncable
import org.tenshu.mail.MailBodyFormat
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.test.createMailProxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [MailMessageMerger] (`mail-private-email-service.md` §3.6).
 *
 * ⚠⚠ Every case is merged **both ways round**, and the three-state cases in **every order**. A
 * merger sees `existing` = this device's state and `incoming` = the other's, so two devices call
 * it with the arguments swapped; a rule that is not commutative leaves them holding different
 * answers for good, with no later sync to reconcile them.
 */
class MailMessageMergerTest {

    /**
     * The fields these cases vary, so two merges can be compared whole. [folderAt] and [readAt]
     * are the two state registers' stamps; most cases set them together with `stateAt(…)`.
     */
    private data class Row(
        val threadId: String,
        val from: String,
        val to: String,
        val subject: String,
        val body: String,
        val editedAt: Long,
        val sentAt: Long,
        val receivedAt: Long,
        val folder: String,
        val read: Boolean,
        val folderAt: Long,
        val readAt: Long,
        val snoozedUntil: Long = 0L,
        val snoozeAt: Long = 0L,
        val category: String = "",
        val categoryAt: Long = 0L,
        val categoryByUser: Boolean = false,
        val answered: Boolean = false,
        val forwarded: Boolean = false,
    )

    private fun Data.field(id: String): Data = when (this) {
        is Entity<*> -> getFieldValue<Data>(id)
        is Composite -> getField<Data>(id)
        else -> error("not a row: $this")
    }

    private fun Data.row(): Row {
        fun s(id: String) = (field(id) as TString).get()
        fun l(id: String) = (field(id) as TInteger).get()
        fun b(id: String) = (field(id) as TBoolean).get()
        val f = MailMessage.Field
        return MailMessageValues(
            messageId = s(f.MESSAGE_ID), threadId = s(f.THREAD_ID), origin = s(f.ORIGIN),
            parties = MailParty.decode(s(f.PARTIES)), subject = s(f.SUBJECT), body = s(f.BODY),
            editedAtEpochMs = l(f.EDITED_AT_EPOCH_MS), sentAtEpochMs = l(f.SENT_AT_EPOCH_MS),
            receivedAtEpochMs = l(f.RECEIVED_AT_EPOCH_MS), folder = s(f.FOLDER),
            folderChangedAtEpochMs = l(f.FOLDER_CHANGED_AT_EPOCH_MS), read = b(f.READ),
            readChangedAtEpochMs = l(f.READ_CHANGED_AT_EPOCH_MS), snoozedUntilEpochMs = l(f.SNOOZED_UNTIL_EPOCH_MS),
            snoozeChangedAtEpochMs = l(f.SNOOZE_CHANGED_AT_EPOCH_MS), category = s(f.CATEGORY),
            categoryChangedAtEpochMs = l(f.CATEGORY_CHANGED_AT_EPOCH_MS), categoryByUser = b(f.CATEGORY_BY_USER),
            answered = b(f.ANSWERED), forwarded = b(f.FORWARDED),
        ).toRow()
    }

    private fun MailMessageValues.toRow() = Row(
        threadId = threadId,
        from = parties.firstOrNull { it.role == MailParty.Role.FROM }?.fingerprint.orEmpty(),
        to = parties.filter { it.role == MailParty.Role.TO }.joinToString(",") { it.fingerprint },
        subject = subject, body = body, editedAt = editedAtEpochMs, sentAt = sentAtEpochMs,
        receivedAt = receivedAtEpochMs, folder = folder, read = read,
        folderAt = folderChangedAtEpochMs, readAt = readChangedAtEpochMs,
        snoozedUntil = snoozedUntilEpochMs, snoozeAt = snoozeChangedAtEpochMs,
        category = category, categoryAt = categoryChangedAtEpochMs, categoryByUser = categoryByUser,
        answered = answered, forwarded = forwarded,
    )

    private fun SessionContext.message(row: Row): MailMessage =
        MailMessage.create(
            context,
            MailMessageValues(
                messageId = "m1",
                threadId = row.threadId,
                origin = if (row.from.isEmpty()) MailOrigin.OWN else MailOrigin.RECEIVED,
                parties = listOfNotNull(row.from.takeIf { it.isNotEmpty() }?.let { MailParty.from(it) }) +
                    row.to.split(",").filter { it.isNotEmpty() }.map { MailParty.to(it) },
                subject = row.subject,
                body = row.body,
                editedAtEpochMs = row.editedAt,
                sentAtEpochMs = row.sentAt,
                receivedAtEpochMs = row.receivedAt,
                folder = row.folder,
                folderChangedAtEpochMs = row.folderAt,
                read = row.read,
                readChangedAtEpochMs = row.readAt,
                snoozedUntilEpochMs = row.snoozedUntil,
                snoozeChangedAtEpochMs = row.snoozeAt,
                category = row.category,
                categoryChangedAtEpochMs = row.categoryAt,
                categoryByUser = row.categoryByUser,
                answered = row.answered,
                forwarded = row.forwarded,
            ),
        )

    /** A message as a device writes it on collecting it: inbox, unread, state stamp `0`. */
    private fun collected(receivedAt: Long) = Row(
        threadId = "t1", from = "fp-alice", to = "fp-me", subject = "Hello", body = "Hi there",
        editedAt = 400L, sentAt = 400L, receivedAt = receivedAt,
        folder = MailFolder.INBOX, read = false, folderAt = 0L, readAt = 0L,
    )

    private fun draft(subject: String, editedAt: Long, folder: String = MailFolder.DRAFTS, stateChangedAt: Long = 100L) = Row(
        threadId = "m1", from = "", to = "fp-bob", subject = subject, body = "body of $subject",
        editedAt = editedAt, sentAt = 0L, receivedAt = 0L,
        folder = folder, read = true, folderAt = stateChangedAt, readAt = stateChangedAt,
    )

    /**
     * Merges [a] and [b] both ways round and asserts the two devices agree; returns what they
     * agree on. Also asserts the result is stable: merging it with either input changes nothing.
     */
    private fun SessionContext.converge(a: Row, b: Row): Row {
        val merger = MailMessageMerger()
        val ab = merger.merge(this, message(a), message(b)).row()
        val ba = merger.merge(this, message(b), message(a)).row()
        assertEquals(ab, ba, "the two devices disagree")
        for (input in listOf(a, b)) {
            assertEquals(ab, merger.merge(this, message(ab), message(input)).row(), "a second merge moved the result")
            assertEquals(ab, merger.merge(this, message(input), message(ab)).row(), "a second merge moved the result")
        }
        return ab
    }

    /** Folds [rows] in every order and asserts all orders agree. */
    private fun SessionContext.convergeAll(vararg rows: Row): Row {
        val merger = MailMessageMerger()
        fun permutations(list: List<Row>): List<List<Row>> =
            if (list.size <= 1) listOf(list)
            else list.flatMap { head -> permutations(list - head).map { listOf(head) + it } }

        val results = permutations(rows.toList()).map { order ->
            order.drop(1).fold(order.first()) { acc, next -> merger.merge(this, message(acc), message(next)).row() }
        }
        assertEquals(1, results.toSet().size, "the outcome depends on the order blocks arrive in: ${results.toSet()}")
        return results.first()
    }

    // ---- the bug this exists for ---------------------------------------------------------------

    /**
     * ⚠⚠ Sync asks a merger only for a type whose `Syncable` trait declares
     * `ConflictStrategy.Merge`, read exactly this way; any other type is resolved by last writer
     * wins on the whole row and this merger is never called. Without the declaration every case
     * below passes and none of it happens on a device.
     */
    @Test
    fun syncIsToldToMergeMailMessages() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val trait = ctx.traitResolver.getTrait<Syncable>(MailMessage.ID, Syncable.ID)
        assertEquals(ConflictStrategy.Merge, trait?.conflictStrategy)
    }

    /**
     * ⚠ An import's read state carries stamp `0`, so any mark of the user's wins on every device,
     * either way; and an older client's read copy against an unread one settles on read.
     */
    @Test
    fun anImportsReadStateGivesWayToTheUsersMark() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val importedUnread = collected(500L).copy(folder = MailFolder.ARCHIVE, read = false, readAt = 0L)
        val importedRead = importedUnread.copy(read = true)
        assertEquals(true, ctx.converge(importedUnread, importedRead.copy(readAt = 700L)).read, "the user's read mark lost")
        assertEquals(false, ctx.converge(importedRead, importedUnread.copy(readAt = 700L)).read, "the user's unread mark lost")
        assertEquals(true, ctx.converge(importedUnread, importedRead).read)
    }

    /**
     * ⭐⭐ Both devices collect the same message. The phone archives it and marks it read. The
     * laptop's untouched copy syncs afterwards. Under last-writer-wins the laptop's copy would be
     * the whole truth and the message would be back in the inbox, unread.
     */
    @Test
    fun aFreshlyCollectedCopyNeverResetsWhatTheUserDid() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val phone = collected(receivedAt = 500L).copy(folder = MailFolder.ARCHIVE, read = true, folderAt = 600L, readAt = 600L)
        val laptop = collected(receivedAt = 900L) // collected later, by a later clock

        val merged = ctx.converge(phone, laptop)

        assertEquals(MailFolder.ARCHIVE, merged.folder, "the archived message is back in the inbox")
        assertEquals(true, merged.read, "the read message is unread again")
        assertEquals(600L, merged.folderAt)
        assertEquals("Hi there", merged.body)
    }

    @Test
    fun twoUntouchedCopiesMergeToOne_receivedWhenTheFirstDeviceGotIt() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val merged = ctx.converge(collected(receivedAt = 900L), collected(receivedAt = 500L))
        assertEquals(collected(receivedAt = 500L), merged)
    }

    // ---- state ---------------------------------------------------------------------------------

    @Test
    fun theLaterStateChangeWins_whole() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val archivedUnread = collected(500L).copy(folder = MailFolder.ARCHIVE, read = false, folderAt = 600L, readAt = 600L)
        val inboxRead = collected(500L).copy(folder = MailFolder.INBOX, read = true, folderAt = 700L, readAt = 700L)

        val merged = ctx.converge(archivedUnread, inboxRead)

        // Each register from the later change; here one device changed both, so both come from it.
        assertEquals(MailFolder.INBOX, merged.folder)
        assertEquals(true, merged.read)
        assertEquals(700L, merged.folderAt)
    }

    /** "Mark as unread" and "move back to the inbox" are real changes and must be able to win. */
    @Test
    fun aLaterChangeBackToTheDefaultStateWins() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val trashedAndRead = collected(500L).copy(folder = MailFolder.TRASH, read = true, folderAt = 600L, readAt = 600L)
        val restoredUnread = collected(500L).copy(folder = MailFolder.INBOX, read = false, folderAt = 800L, readAt = 800L)

        val merged = ctx.converge(trashedAndRead, restoredUnread)

        assertEquals(MailFolder.INBOX, merged.folder)
        assertEquals(false, merged.read)
    }

    @Test
    fun twoDifferentStatesWithTheSameStampStillConverge() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val archived = collected(500L).copy(folder = MailFolder.ARCHIVE, folderAt = 600L, readAt = 600L)
        val trashed = collected(500L).copy(folder = MailFolder.TRASH, folderAt = 600L, readAt = 600L)
        // Which one is arbitrary; that both devices pick the same one is the point (`converge`).
        ctx.converge(archived, trashed)
        ctx.converge(archived.copy(read = true), archived.copy(read = false))
    }

    // ---- content -------------------------------------------------------------------------------

    @Test
    fun betweenTwoDrafts_theLaterEditWins_whole() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val merged = ctx.converge(draft("first", editedAt = 200L), draft("second", editedAt = 300L))
        // The whole content of the later edit: never one device's subject over the other's body.
        assertEquals("second", merged.subject)
        assertEquals("body of second", merged.body)
    }

    /**
     * ⚠⚠ The phone sends the draft. The laptop, not yet synced, edits its copy afterwards. The
     * message has already gone out; the laptop's later edit must not turn it back into a draft.
     */
    @Test
    fun aSentMessageBeatsALaterEditOfItsDraft() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val sent = draft("as sent", editedAt = 300L).copy(sentAt = 300L, folder = MailFolder.SENT, folderAt = 300L, readAt = 300L)
        val editedAfterwards = draft("edited after sending", editedAt = 900L)

        val merged = ctx.converge(sent, editedAfterwards)

        assertEquals("as sent", merged.subject)
        assertEquals(300L, merged.sentAt)
        assertEquals(MailFolder.SENT, merged.folder)
    }

    @Test
    fun twoDifferentDraftsWithTheSameStampStillConverge() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        ctx.converge(draft("alpha", editedAt = 200L), draft("beta", editedAt = 200L))
        val same = draft("alpha", editedAt = 200L)
        ctx.converge(same, same.copy(to = "fp-carol"))
        ctx.converge(same, same.copy(threadId = "other-thread"))
    }

    // ---- content and state together ------------------------------------------------------------

    /**
     * ⚠⚠ The phone sends the draft. The laptop, not yet synced, moves its copy out of Trash back
     * to Drafts, later. Sent content with the laptop's state would be a sent message in Drafts —
     * a folder it may not occupy, where the app would offer to edit it.
     */
    @Test
    fun aStateThatDoesNotFitTheWinningContentIsRepaired() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val sent = draft("as sent", editedAt = 300L).copy(sentAt = 300L, folder = MailFolder.SENT, folderAt = 300L, readAt = 300L)
        val movedBackToDrafts = draft("as sent", editedAt = 200L, folder = MailFolder.DRAFTS, stateChangedAt = 900L)

        val merged = ctx.converge(sent, movedBackToDrafts)

        assertEquals(300L, merged.sentAt)
        assertEquals(MailFolder.SENT, merged.folder, "a sent message was left in Drafts")
        assertEquals(900L, merged.folderAt)
    }

    @Test
    fun aStateThatDoesFitIsKept_evenFromTheOtherSideThanTheContent() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val sent = draft("as sent", editedAt = 300L).copy(sentAt = 300L, folder = MailFolder.SENT, folderAt = 300L, readAt = 300L)
        val trashedLater = draft("as sent", editedAt = 200L, folder = MailFolder.TRASH, stateChangedAt = 900L)

        val merged = ctx.converge(sent, trashedLater)

        assertEquals(300L, merged.sentAt, "the content is the sent one")
        assertEquals(MailFolder.TRASH, merged.folder, "the user's later move to Trash was dropped")
    }

    /**
     * ⚠⚠ A newer client files the message in a folder this version does not know. Repaired to the
     * default, this device would move it back to the inbox and sync that to every device; the
     * folder must survive, whichever side it arrives on.
     */
    @Test
    fun aFolderFromANewerClientSurvivesTheMerge() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val filedByNewerClient = collected(receivedAt = 500L).copy(folder = "SPAM", read = true, folderAt = 600L, readAt = 600L)

        val merged = ctx.converge(filedByNewerClient, collected(receivedAt = 900L))

        assertEquals("SPAM", merged.folder, "an unknown folder was repaired back to the inbox")
        assertEquals(true, merged.read)
    }

    @Test
    fun aMalformedFolderIsStillRepaired() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val malformed = collected(receivedAt = 500L).copy(folder = "inbox", folderAt = 600L, readAt = 600L)

        val merged = ctx.converge(malformed, collected(receivedAt = 900L))

        assertEquals(MailFolder.INBOX, merged.folder)
    }

    /** Every field of a merged row, so a tie-break can be checked over the whole row. */
    private fun Data.allValues(): MailMessageValues {
        fun s(id: String) = (field(id) as TString).get()
        fun l(id: String) = (field(id) as TInteger).get()
        fun b(id: String) = (field(id) as TBoolean).get()
        val f = MailMessage.Field
        return MailMessageValues(
            messageId = s(f.MESSAGE_ID), threadId = s(f.THREAD_ID), origin = s(f.ORIGIN), identity = s(f.IDENTITY),
            parties = MailParty.decode(s(f.PARTIES)), subject = s(f.SUBJECT), preview = s(f.PREVIEW), body = s(f.BODY),
            bodyFormat = s(f.BODY_FORMAT), contentId = s(f.CONTENT_ID), attachmentCount = l(f.ATTACHMENT_COUNT), sizeBytes = l(f.SIZE_BYTES),
            internetMessageId = s(f.INTERNET_MESSAGE_ID), inReplyTo = s(f.IN_REPLY_TO), references = s(f.REFERENCES),
            security = s(f.SECURITY), spamReason = s(f.SPAM_REASON), listUnsubscribe = s(f.LIST_UNSUBSCRIBE),
            readReceiptTo = s(f.READ_RECEIPT_TO), expiresAtEpochMs = l(f.EXPIRES_AT_EPOCH_MS),
            editedAtEpochMs = l(f.EDITED_AT_EPOCH_MS), sentAtEpochMs = l(f.SENT_AT_EPOCH_MS),
            receivedAtEpochMs = l(f.RECEIVED_AT_EPOCH_MS), folder = s(f.FOLDER),
            folderChangedAtEpochMs = l(f.FOLDER_CHANGED_AT_EPOCH_MS), read = b(f.READ),
            readChangedAtEpochMs = l(f.READ_CHANGED_AT_EPOCH_MS), snoozedUntilEpochMs = l(f.SNOOZED_UNTIL_EPOCH_MS),
            snoozeChangedAtEpochMs = l(f.SNOOZE_CHANGED_AT_EPOCH_MS), category = s(f.CATEGORY),
            categoryChangedAtEpochMs = l(f.CATEGORY_CHANGED_AT_EPOCH_MS), categoryByUser = b(f.CATEGORY_BY_USER),
            answered = b(f.ANSWERED), forwarded = b(f.FORWARDED),
        )
    }

    /**
     * ⚠⚠ Two drafts with the same stamps that differ in exactly **one** content field. Unless the
     * content order breaks the tie on that field, `maxOf` keeps whichever argument came first, and
     * the two devices end up with different content for good — for `contentId`, one device's
     * subject with the other's HTML body. One case per content field, compared over the whole row.
     */
    @Test
    fun twoDraftsThatDifferInAnyOneContentFieldStillConverge_whole() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val base = MailMessageValues(
            messageId = "m1", threadId = "m1", origin = MailOrigin.OWN, parties = listOf(MailParty.to("fp-bob")),
            subject = "s", preview = "b", body = "b", editedAtEpochMs = 200L,
            folder = MailFolder.DRAFTS, folderChangedAtEpochMs = 100L, read = true, readChangedAtEpochMs = 100L,
        )
        val variants = mapOf(
            "threadId" to base.copy(threadId = "t2"),
            "identity" to base.copy(identity = "id-2"),
            "parties" to base.copy(parties = listOf(MailParty(role = MailParty.Role.TO, fingerprint = "fp-bob", displayName = "Bob"))),
            "subject" to base.copy(subject = "s2"),
            "preview" to base.copy(preview = "p2"),
            "body" to base.copy(body = "b2"),
            "bodyFormat" to base.copy(bodyFormat = MailBodyFormat.HTML),
            "contentId" to base.copy(contentId = "c-2"),
            "attachmentCount" to base.copy(attachmentCount = 2L),
            "sizeBytes" to base.copy(sizeBytes = 9L),
            "internetMessageId" to base.copy(internetMessageId = "<x@example.org>"),
            "inReplyTo" to base.copy(inReplyTo = "<y@example.org>"),
            "references" to base.copy(references = "<y@example.org>"),
            "security" to base.copy(security = MailSecurity.LOCAL),
            "spamReason" to base.copy(spamReason = "bulk"),
            "listUnsubscribe" to base.copy(listUnsubscribe = "<mailto:u@example.org>"),
            "readReceiptTo" to base.copy(readReceiptTo = "a@example.org"),
            "expiresAtEpochMs" to base.copy(expiresAtEpochMs = 9_000L),
        )
        val merger = MailMessageMerger()
        for ((name, variant) in variants) {
            val one = MailMessage.create(ctx.context, base)
            val other = MailMessage.create(ctx.context, variant)
            val ab = merger.merge(ctx, one, other).allValues()
            val ba = merger.merge(ctx, other, one).allValues()
            assertEquals(ab, ba, "two devices disagree when the drafts differ only in $name")
            assertTrue(ab == base || ab == variant, "the merge of drafts differing in $name mixed the two: $ab")
        }
    }

    /**
     * ⚠⚠ Two devices edit an HTML draft at once. Each wrote its body as the body piece of its own
     * `contentId`; the merge must carry the body format, the row's start of the body and the
     * `contentId` from the **same** side, or one device's row would name the other's body piece.
     */
    @Test
    fun anOffRowBodyGoesWithItsContentId_whole() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val phone = MailMessageValues(
            messageId = "m1", threadId = "m1", origin = MailOrigin.OWN, subject = "s", preview = "Phone",
            body = "Phone text", bodyFormat = MailBodyFormat.HTML, contentId = "c-phone", sizeBytes = 900L,
            editedAtEpochMs = 300L, folder = MailFolder.DRAFTS, read = true,
        )
        val laptop = phone.copy(
            preview = "Laptop", body = "Laptop text", bodyFormat = MailBodyFormat.TEXT, contentId = "c-laptop",
            sizeBytes = 20_000L, editedAtEpochMs = 400L,
        )
        val merger = MailMessageMerger()
        for ((a, b) in listOf(phone to laptop, laptop to phone)) {
            val merged = merger.merge(ctx, MailMessage.create(ctx.context, a), MailMessage.create(ctx.context, b)).allValues()
            assertEquals(laptop, merged.copy(folderChangedAtEpochMs = 0L, readChangedAtEpochMs = 0L), "the merge mixed two versions")
        }
    }

    // ---- independent registers ----------------------------------------------------------------

    /**
     * ⚠⚠ The phone snoozes the message; the laptop, later and not yet synced, reads it. With one
     * stamp for the whole state, the later change would win whole and the snooze would be lost.
     */
    @Test
    fun aSnoozeOnOneDeviceAndAReadOnAnotherBothSurvive() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val snoozedOnPhone = collected(500L).copy(snoozedUntil = 9_000L, snoozeAt = 600L)
        val readOnLaptop = collected(500L).copy(read = true, readAt = 700L)

        val merged = ctx.converge(snoozedOnPhone, readOnLaptop)

        assertEquals(9_000L, merged.snoozedUntil, "the snooze was lost to a later read")
        assertEquals(true, merged.read, "the read was lost to an earlier snooze")
        assertEquals(MailFolder.INBOX, merged.folder)
    }

    @Test
    fun aMoveOnOneDeviceAndAReadOnAnotherBothSurvive() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val archivedOnPhone = collected(500L).copy(folder = MailFolder.ARCHIVE, folderAt = 800L)
        val readOnLaptop = collected(500L).copy(read = true, readAt = 600L)

        val merged = ctx.converge(archivedOnPhone, readOnLaptop)

        assertEquals(MailFolder.ARCHIVE, merged.folder)
        assertEquals(true, merged.read)
    }

    /** A classifier on another device, later, must not override the category the user chose. */
    @Test
    fun theUsersCategoryBeatsALaterClassifier() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val chosenByUser = collected(500L).copy(category = "PRIMARY", categoryAt = 600L, categoryByUser = true)
        val classifiedLater = collected(500L).copy(category = "PROMOTIONS", categoryAt = 900L)

        val merged = ctx.converge(chosenByUser, classifiedLater)

        assertEquals("PRIMARY", merged.category)
        assertEquals(true, merged.categoryByUser)
    }

    @Test
    fun answeredAndForwardedOnlyEverBecomeTrue() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val merged = ctx.converge(
            collected(500L).copy(answered = true),
            collected(500L).copy(forwarded = true, read = true, readAt = 900L),
        )
        assertEquals(true, merged.answered)
        assertEquals(true, merged.forwarded)
    }

    // ---- three devices -------------------------------------------------------------------------

    @Test
    fun threeDevicesAgreeWhateverOrderTheirBlocksArriveIn() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext

        val received = ctx.convergeAll(
            collected(receivedAt = 900L),
            collected(receivedAt = 500L).copy(folder = MailFolder.ARCHIVE, read = true, folderAt = 600L, readAt = 600L),
            collected(receivedAt = 700L).copy(folder = MailFolder.TRASH, read = false, folderAt = 650L, readAt = 650L),
        )
        assertEquals(MailFolder.TRASH, received.folder)
        assertEquals(500L, received.receivedAt)

        val written = ctx.convergeAll(
            draft("first", editedAt = 200L),
            draft("second", editedAt = 250L, folder = MailFolder.DRAFTS, stateChangedAt = 900L),
            draft("as sent", editedAt = 300L).copy(sentAt = 300L, folder = MailFolder.SENT, folderAt = 300L, readAt = 300L),
        )
        assertEquals("as sent", written.subject)
        assertEquals(MailFolder.SENT, written.folder)
    }

    /** ⚠ The local side of a real merge is an entity over the store, not a bare composite. */
    @Test
    fun itReadsAnEntityAndABareCompositeAlike() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val phone = collected(500L).copy(folder = MailFolder.ARCHIVE, read = true, folderAt = 600L, readAt = 600L)
        val laptop = collected(900L)
        val asEntity = Entity.create<MailMessage>(ctx.context, ctx.message(phone))

        val merged = MailMessageMerger().merge(ctx, existing = asEntity, incoming = ctx.message(laptop)).row()
        val swapped = MailMessageMerger().merge(ctx, existing = ctx.message(laptop), incoming = asEntity).row()

        assertEquals(MailFolder.ARCHIVE, merged.folder)
        assertEquals(merged, swapped)
    }
}
