package org.tenshu.mail.common

import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.schema.hasTrait
import org.tenshu.core.trait.Syncable
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailAttachmentValues
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailOutboxEntry
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.MailService
import org.tenshu.mail.fingerprintsWithRole
import org.tenshu.mail.isOwn
import org.tenshu.mail.isUnsentDraft
import org.tenshu.mail.values
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The stored shape of [MailMessage], and the key a received message is filed under
 * (`mail-private-email-service.md` §3.6).
 */
class MailSchemaTest {

    private fun proxy() = TestProxy().apply {
        schemaRegistry.registerConfig(mailServiceCommonModule)
    }

    /**
     * ⚠⚠ Composites serialize **positionally**. Adding, removing or reordering a field changes how
     * every stored row and every synced block decodes, so it needs a `MailService` version bump
     * and a `SchemaMigration` in the same change (House Rule 9). This is the mail service's own
     * pin until its `-common` module joins `:system-test-utils` and `SchemaShapeBaseline`.
     */
    @Test
    fun theStoredFieldOrderIsPinned() {
        assertEquals(
            listOf(
                "tenshu/mail/message/messageId",
                "tenshu/mail/message/threadId",
                "tenshu/mail/message/origin",
                "tenshu/mail/message/identity",
                "tenshu/mail/message/parties",
                "tenshu/mail/message/subject",
                "tenshu/mail/message/preview",
                "tenshu/mail/message/body",
                "tenshu/mail/message/bodyFormat",
                "tenshu/mail/message/contentId",
                "tenshu/mail/message/attachmentCount",
                "tenshu/mail/message/sizeBytes",
                "tenshu/mail/message/internetMessageId",
                "tenshu/mail/message/inReplyTo",
                "tenshu/mail/message/references",
                "tenshu/mail/message/security",
                "tenshu/mail/message/spamReason",
                "tenshu/mail/message/listUnsubscribe",
                "tenshu/mail/message/readReceiptTo",
                "tenshu/mail/message/expiresAtEpochMs",
                "tenshu/mail/message/editedAtEpochMs",
                "tenshu/mail/message/sentAtEpochMs",
                "tenshu/mail/message/receivedAtEpochMs",
                "tenshu/mail/message/folder",
                "tenshu/mail/message/folderChangedAtEpochMs",
                "tenshu/mail/message/read",
                "tenshu/mail/message/readChangedAtEpochMs",
                "tenshu/mail/message/snoozedUntilEpochMs",
                "tenshu/mail/message/snoozeChangedAtEpochMs",
                "tenshu/mail/message/category",
                "tenshu/mail/message/categoryChangedAtEpochMs",
                "tenshu/mail/message/categoryByUser",
                "tenshu/mail/message/answered",
                "tenshu/mail/message/forwarded",
            ),
            MailMessage.Schema.values.toList().map { it.id.get() },
        )
        assertTrue(MailMessage.Schema.values.toList().none { it.isOptional.get() }, "no field is optional")
        // v2 added the thread index's own types and reshaped no stored row (`mail-mailbox-thread-index.md` §5.5).
        // v3 added accounts at other providers and reshaped no stored row (`mail-private-email-service.md` §3.11).
        // v4 added the `threadIndexState` relation and reshaped no stored row either (§10.3).
        // v5 added the changes Mail makes on an account's server and reshaped no stored row (§3.11).
        // v6 reshaped `MailAccount` (its SMTP server) with a step, and no message row (§3.11 *Sending from an account*).
        // v7 moved the derived listings into one array per view (§11); only derived rows moved.
        assertEquals(7, MailService.Schema.version)
    }

    /** The same pin for the outbox row. */
    @Test
    fun theOutboxEntryFieldOrderIsPinned() {
        assertEquals(
            listOf(
                "tenshu/mail/outboxEntry/entryId",
                "tenshu/mail/outboxEntry/messageId",
                "tenshu/mail/outboxEntry/recipientFingerprint",
                "tenshu/mail/outboxEntry/queuedAtEpochMs",
                "tenshu/mail/outboxEntry/state",
                "tenshu/mail/outboxEntry/failure",
            ),
            MailOutboxEntry.Schema.values.toList().map { it.id.get() },
        )
        assertTrue(MailOutboxEntry.Schema.values.toList().none { it.isOptional.get() })
    }

    /** The same pin for the attachment row, and for the service's relations. */
    @Test
    fun theAttachmentFieldOrderIsPinned() {
        assertEquals(
            listOf(
                "tenshu/mail/attachment/attachmentId",
                "tenshu/mail/attachment/messageId",
                "tenshu/mail/attachment/contentId",
                "tenshu/mail/attachment/position",
                "tenshu/mail/attachment/kind",
                "tenshu/mail/attachment/blobId",
                "tenshu/mail/attachment/fileName",
                "tenshu/mail/attachment/mimeType",
                "tenshu/mail/attachment/sizeBytes",
                "tenshu/mail/attachment/inlineCid",
                "tenshu/mail/attachment/shareId",
                "tenshu/mail/attachment/shareKey",
                "tenshu/mail/attachment/shareExpiresAtEpochMs",
                "tenshu/mail/attachment/unavailable",
            ),
            MailAttachment.Schema.values.toList().map { it.id.get() },
        )
        assertTrue(MailAttachment.Schema.values.toList().none { it.isOptional.get() })
        assertTrue(MailAttachment.Schema.hasTrait(Syncable.ID))
    }

    @Test
    fun anAttachmentRoundTrips_andIsKeyedByContentAndPosition() {
        val p = proxy()
        val values = MailAttachmentValues(
            messageId = "m-1", contentId = "c-1", position = 2, blobId = "b-1", fileName = "Q3 — report.pdf",
            mimeType = "application/pdf", sizeBytes = 4_096L, inlineCid = "cid-1", shareId = "share-1",
            shareKey = "k".repeat(43), shareExpiresAtEpochMs = 9_000L, unavailable = true,
        )
        val row = MailAttachment.create(p.tContext, values)
        assertEquals(values, row.values())
        assertEquals("c-1|2", row.attachmentId.get())
        val dataId = p.sessionContext.getDataId(Entity.create<MailAttachment>(p.tContext, row))
        assertEquals("c-1|2", (dataId as DataId.StringDataId).keyValue.get())
        // The same file in a later version of the content is a different row.
        assertNotEquals(row.attachmentId.get(), MailAttachment.idFor("c-2", 2))
    }

    @Test
    fun anAttachmentNameIsAFileName_notAPath() {
        for (name in listOf("a.pdf", "Q3 — report (final).pdf", "x".repeat(MailAttachment.MAX_NAME_LENGTH))) {
            assertTrue(MailAttachment.isValidFileName(name), name)
        }
        for (name in listOf("", " ", "a/b.pdf", "..\\b.pdf", "a\u0000.pdf", "line\nbreak", "x".repeat(MailAttachment.MAX_NAME_LENGTH + 1))) {
            assertFalse(MailAttachment.isValidFileName(name), name)
        }
    }

    @Test
    fun anOutboxEntryIsKeyedByMessageAndRecipient() {
        val p = proxy()
        val entry = MailOutboxEntry.create(p.tContext, messageId = "m-1", recipientFingerprint = "fp-bob", queuedAtEpochMs = 5L)
        assertEquals(MailOutboxEntry.idFor("m-1", "fp-bob"), entry.entryId.get())
        assertEquals(MailOutboxEntry.State.PENDING, entry.state.get())
        assertEquals("", entry.failure.get())
        // One entry per message per recipient, and no two pairs share a key.
        assertNotEquals(MailOutboxEntry.idFor("m-1", "fp-bob"), MailOutboxEntry.idFor("m-1", "fp-carol"))
        assertNotEquals(MailOutboxEntry.idFor("m-1", "fp-bob"), MailOutboxEntry.idFor("m-2", "fp-bob"))
        val dataId = p.sessionContext.getDataId(Entity.create<MailOutboxEntry>(p.tContext, entry))
        assertEquals(entry.entryId.get(), (dataId as DataId.StringDataId).keyValue.get())
    }

    @Test
    fun theRowsAreSyncable() {
        assertTrue(MailMessage.Schema.hasTrait(Syncable.ID))
        assertTrue(MailOutboxEntry.Schema.hasTrait(Syncable.ID))
    }

    /**
     * Every field survives a write and a read back, each with a value distinct from its default,
     * so a field written into the wrong position fails here rather than in a merge.
     */
    @Test
    fun everyFieldRoundTrips_andTheKeyIsTheMessageId() {
        val p = proxy()
        val values = MailMessageValues(
            messageId = "m-1",
            threadId = "t-1",
            origin = MailOrigin.RECEIVED,
            identity = "id-1",
            parties = listOf(
                MailParty.from("fp-alice"),
                MailParty.to("fp-me"),
                MailParty(role = MailParty.Role.CC, address = "carol@example.org", displayName = "Carol"),
            ),
            subject = "Lunch",
            preview = "Thursday?",
            body = "Thursday?",
            contentId = "c-1",
            attachmentCount = 3L,
            sizeBytes = 4_096L,
            internetMessageId = "<a@example.org>",
            inReplyTo = "<b@example.org>",
            references = "<c@example.org> <b@example.org>",
            security = MailSecurity.CONTACT_SEALED,
            spamReason = "bulk",
            listUnsubscribe = "<mailto:unsub@example.org>",
            readReceiptTo = "alice@example.org",
            expiresAtEpochMs = 9_000L,
            editedAtEpochMs = 100L,
            sentAtEpochMs = 110L,
            receivedAtEpochMs = 120L,
            folder = MailFolder.ARCHIVE,
            folderChangedAtEpochMs = 130L,
            read = true,
            readChangedAtEpochMs = 140L,
            snoozedUntilEpochMs = 5_000L,
            snoozeChangedAtEpochMs = 150L,
            category = "SOCIAL",
            categoryChangedAtEpochMs = 160L,
            categoryByUser = true,
            answered = true,
            forwarded = true,
        )
        val message = MailMessage.create(p.tContext, values)

        assertEquals(values, message.values())
        assertEquals(listOf("fp-me"), message.fingerprintsWithRole(MailParty.Role.TO))
        assertFalse(message.isOwn)
        assertFalse(message.isUnsentDraft)

        val dataId = p.sessionContext.getDataId(Entity.create<MailMessage>(p.tContext, message))
        assertTrue(dataId is DataId.StringDataId)
        assertEquals(MailMessage.ID, dataId.type.get())
        assertEquals("m-1", dataId.keyValue.get())
    }

    @Test
    fun theOriginIsTheTestForMine() {
        val p = proxy()
        val draft = MailMessage.create(p.tContext, MailMessageValues(messageId = "d", threadId = "d", origin = MailOrigin.OWN, folder = MailFolder.DRAFTS))
        assertTrue(draft.isOwn)
        assertTrue(draft.isUnsentDraft)
    }

    @Test
    fun thePreviewCollapsesWhitespace_andIsCapped() {
        assertEquals("a b c", MailMessageValues.previewOf("  a\n\n b\t c  "))
        assertEquals(MailMessageValues.PREVIEW_LENGTH, MailMessageValues.previewOf("x".repeat(1_000)).length)
    }

    // ---- the key of a received message --------------------------------------------------------

    @Test
    fun aReceivedMessageIdIsStable_soTwoDevicesWriteTheSameRow() {
        assertEquals(receivedMailMessageId("fp-alice", "wire-1"), receivedMailMessageId("fp-alice", "wire-1"))
        assertEquals(64, receivedMailMessageId("fp-alice", "wire-1").length)
    }

    /** ⚠⚠ The property the hash exists for: one contact cannot name another contact's row. */
    @Test
    fun twoSendersUsingTheSameIdGetDifferentRows() {
        assertNotEquals(receivedMailMessageId("fp-alice", "wire-1"), receivedMailMessageId("fp-mallory", "wire-1"))
    }

    @Test
    fun aSenderCannotChooseAnIdThatLandsOnAnotherSendersRow() {
        val victim = receivedMailMessageId("fp-alice", "wire-1")
        // The id is the sender's free text, including the separator the hash input uses.
        for (crafted in listOf("fp-alice\nwire-1", "\nfp-alice\nwire-1", "wire-1\n", "alice\nwire-1")) {
            assertNotEquals(victim, receivedMailMessageId("fp-mallory", crafted), "crafted id `$crafted`")
            assertNotEquals(victim, receivedMailMessageId("fp-", crafted), "crafted id `$crafted` under a prefix")
        }
        // Nor can it land on a row keyed by an id this user chose for a draft.
        assertNotEquals("my-draft-1", receivedMailMessageId("fp-mallory", "my-draft-1"))
    }

    /**
     * ⚠⚠ Two devices collecting the same message must write the same attachment rows, and two
     * copies of one message id with different attachments must not interleave into one set.
     */
    @Test
    fun aReceivedAttachmentSetIsNamedByItsContent() {
        fun pointer(share: String, name: String = "a.pdf", size: Long = 3) =
            MailEnvelopeAttachment(share = share, key = "k".repeat(43), name = name, size = size)
        val set = listOf(pointer("s1"), pointer("s2"))

        assertEquals(receivedAttachmentContentId("m-1", set), receivedAttachmentContentId("m-1", set.toList()))
        assertEquals(64, receivedAttachmentContentId("m-1", set).length)
        for (other in listOf(
            listOf(pointer("s1")),
            listOf(pointer("s2"), pointer("s1")),
            listOf(pointer("s1"), pointer("s3")),
            listOf(pointer("s1"), pointer("s2", name = "b.pdf")),
            listOf(pointer("s1"), pointer("s2", size = 4)),
        )) {
            assertNotEquals(receivedAttachmentContentId("m-1", set), receivedAttachmentContentId("m-1", other), "$other")
        }
        assertNotEquals(receivedAttachmentContentId("m-1", set), receivedAttachmentContentId("m-2", set))
    }

    @Test
    fun aReceivedMessageNeedsItsSender() {
        assertFailsWith<IllegalArgumentException> { receivedMailMessageId("", "wire-1") }
        assertFailsWith<IllegalArgumentException> { receivedMailMessageId("fp\nalice", "wire-1") }
    }
}
