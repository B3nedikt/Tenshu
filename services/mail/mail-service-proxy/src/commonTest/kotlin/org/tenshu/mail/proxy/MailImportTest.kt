package org.tenshu.mail.proxy

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TByteArray
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.entity.DataId
import org.tenshu.core.toTByteArray
import org.tenshu.core.toTString
import org.tenshu.mail.ImportMailMessage
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailBodyFormat
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailLabelEntry
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.MailService
import org.tenshu.mail.MailAttachmentValues
import org.tenshu.mail.addMailAttachment
import org.tenshu.mail.createMailLabel
import org.tenshu.mail.updateMailLabel
import org.tenshu.mail.deleteMailMessage
import org.tenshu.mail.common.importedMailContentId
import org.tenshu.mail.common.importedMailMessageId
import org.tenshu.mail.isSource
import org.tenshu.mail.mime.ThunderbirdIndex
import org.tenshu.mail.proxy.impl.attachmentsOf
import org.tenshu.mail.proxy.impl.importedLabelId
import org.tenshu.mail.proxy.impl.labelEntry
import org.tenshu.mail.proxy.impl.mailLabelRows
import org.tenshu.mail.proxy.impl.completePiecesOf
import org.tenshu.mail.proxy.impl.saveMailAttachmentRow
import org.tenshu.mail.saveMailDraft
import org.tenshu.mail.setMailMessageRead
import org.tenshu.mail.sendMailMessage
import org.tenshu.mail.syncMail
import org.tenshu.mail.test.attachmentRows
import org.tenshu.mail.test.sourcePieceOf
import org.tenshu.mail.getMailAttachmentData
import org.tenshu.mail.importMailMessage
import org.tenshu.mail.isUnsentDraft
import org.tenshu.mail.moveMailMessage
import org.tenshu.mail.test.MailTestUser
import org.tenshu.mail.test.MailTestWorld
import org.tenshu.mail.test.attachmentsOf
import org.tenshu.mail.test.bodyPieceOf
import org.tenshu.mail.test.environmentFor
import org.tenshu.mail.test.mailMessage
import org.tenshu.mail.test.mailMessages
import org.tenshu.mail.test.recordingEmitterHolder
import org.tenshu.mail.values

/** Importing internet mail from a file (`mail-private-email-service.md` §3.9 *Importing mail*). */
class MailImportTest {

    private suspend fun MailTestUser.service(): MailService = environmentFor(proxy).getService(MailService.ID)

    private suspend fun MailTestUser.import(raw: ByteArray, thunderbirdFlags: Int? = null): TResult<*> =
        service().importMailMessage(raw.toTByteArray(proxy.tContext), thunderbirdFlags = thunderbirdFlags)

    private suspend fun MailTestUser.importOk(
        raw: ByteArray,
        own: String? = null,
        gmailLabels: Boolean = false,
        thunderbirdFlags: Int? = null,
    ): String {
        val result = service().importMailMessage(raw.toTByteArray(proxy.tContext), own?.toTString(proxy.tContext), gmailLabels, thunderbirdFlags)
        assertTrue(result is TResult.Success<*>, "$name: importMailMessage failed: $result")
        return importedMailMessageId(raw)
    }

    private fun mail(vararg lines: String): ByteArray = lines.joinToString("\r\n").encodeToByteArray()

    private val newsletter = mail(
        "From: Shop <news@shop.example>",
        "To: Ana <ana@example.org>",
        "Reply-To: help@shop.example",
        "Subject: Winter sale",
        "Date: Thu, 10 Dec 2026 17:53:58 +0100",
        "Message-ID: <sale-1@shop.example>",
        "References: <root@shop.example> <prev@shop.example>",
        "In-Reply-To: <prev@shop.example>",
        "List-Unsubscribe: <mailto:leave@shop.example>, <https://shop.example/u?id=1>",
        "Content-Type: multipart/mixed; boundary=outer",
        "",
        "--outer",
        "Content-Type: multipart/related; boundary=inner",
        "",
        "--inner",
        "Content-Type: multipart/alternative; boundary=alt",
        "",
        "--alt",
        "Content-Type: text/plain; charset=utf-8",
        "",
        "Everything half off.",
        "--alt",
        "Content-Type: text/html; charset=utf-8",
        "",
        "<p>Everything <b>half</b> off. <img src=\"cid:logo@shop\"></p>",
        "--alt--",
        "--inner",
        "Content-Type: image/png",
        "Content-ID: <logo@shop>",
        "Content-Transfer-Encoding: base64",
        "",
        "iVBORw0K",
        "--inner--",
        "--outer",
        "Content-Type: application/pdf",
        "Content-Disposition: attachment; filename=\"terms.pdf\"",
        "",
        "%PDF",
        "--outer--",
    )

    @Test
    fun anImportedMessageIsReceivedInternetMailInArchive() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        // Past the message's date: a date after now is clamped to now.
        ana.clock.nowEpochMs = 1_800_000_000_000L
        val id = ana.importOk(newsletter)

        val row = assertNotNull(ana.proxy.mailMessage(id))
        val values = row.values()
        assertEquals(MailOrigin.RECEIVED, values.origin)
        assertEquals(MailSecurity.IMPORTED, values.security)
        assertEquals(MailFolder.ARCHIVE, values.folder)
        assertTrue(values.read, "imported mail arrives read")
        assertEquals("Winter sale", values.subject)
        assertEquals(1_796_921_638_000L, values.sentAtEpochMs)
        assertEquals("sale-1@shop.example", values.internetMessageId)
        assertEquals("prev@shop.example", values.inReplyTo)
        assertEquals("root@shop.example prev@shop.example", values.references)
        assertEquals("https://shop.example/u?id=1", values.listUnsubscribe, "the link is preferred over the address")
        assertEquals(
            listOf(
                MailParty(role = MailParty.Role.FROM, address = "news@shop.example", displayName = "Shop"),
                MailParty(role = MailParty.Role.REPLY_TO, address = "help@shop.example"),
                MailParty(role = MailParty.Role.TO, address = "ana@example.org", displayName = "Ana"),
            ),
            values.parties,
        )
        // ⚠⚠ Never a contact: nothing about the sender was checked.
        assertTrue(values.parties.all { it.fingerprint.isEmpty() })

        // The HTML is the body piece; the row holds the plain text alternative.
        assertEquals(MailBodyFormat.HTML, values.bodyFormat)
        assertEquals("Everything half off.", values.body)
        val body = assertNotNull(ana.proxy.bodyPieceOf(id))
        assertContentEquals("<p>Everything <b>half</b> off. <img src=\"cid:logo@shop\"></p>".encodeToByteArray(), ana.bytesOf(body))

        val (logo, terms) = ana.proxy.attachmentsOf(id)
        assertEquals("logo@shop", logo.inlineCid.get())
        assertEquals("image/png", logo.mimeType.get())
        assertContentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A), ana.bytesOf(logo))
        assertEquals("terms.pdf", terms.fileName.get())
        assertContentEquals("%PDF".encodeToByteArray(), ana.bytesOf(terms))
        assertEquals(2L, values.attachmentCount)
    }

    /** The second import of the same file changes nothing, not even where the user has filed it. */
    @Test
    fun importingTheSameBytesAgainLeavesTheMessageAsFiled() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        val id = ana.importOk(newsletter)
        assertTrue(ana.service().moveMailMessage(id, MailFolder.INBOX) is TResult.Success<*>)

        ana.importOk(newsletter)
        assertEquals(1, ana.proxy.mailMessages().size)
        assertEquals(MailFolder.INBOX, ana.proxy.mailMessage(id)!!.values().folder)
    }

    /**
     * ⚠⚠ The key is the bytes, not `Message-ID`: a file naming another message's id is a message of
     * its own and cannot overwrite that one (T-ML-02).
     */
    @Test
    fun aMessageNamingAnotherMessagesIdCannotReplaceIt() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        val first = ana.importOk(mail("Message-ID: <same@x>", "Subject: real", "", "real body"))
        val second = ana.importOk(mail("Message-ID: <same@x>", "Subject: forged", "", "forged body"))

        assertNotEquals(first, second)
        assertEquals("real", ana.proxy.mailMessage(first)!!.values().subject)
        assertEquals(2, ana.proxy.mailMessages().size)
    }

    @Test
    fun aLongPlainBodyIsAPieceAndAShortOneStaysOnTheRow() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        val long = "word ".repeat(MailBodyFormat.INLINE_MAX_CHARS)
        val longId = ana.importOk(mail("Subject: long", "", long))
        val shortId = ana.importOk(mail("Subject: short", "", "short"))

        val longRow = ana.proxy.mailMessage(longId)!!.values()
        assertEquals(MailBodyFormat.TEXT, longRow.bodyFormat)
        assertContentEquals(long.encodeToByteArray(), ana.bytesOf(assertNotNull(ana.proxy.bodyPieceOf(longId))))
        val shortRow = ana.proxy.mailMessage(shortId)!!.values()
        assertEquals(MailBodyFormat.INLINE, shortRow.bodyFormat)
        assertEquals("short", shortRow.body)
        assertEquals(null, ana.proxy.bodyPieceOf(shortId))
        assertEquals(emptyList(), ana.proxy.attachmentsOf(shortId))
    }

    /** Messages in the same thread share one, derived from the root of their `References`. */
    @Test
    fun aReplyJoinsTheThreadOfWhatItReplies() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        val root = ana.importOk(mail("Message-ID: <root@x>", "Subject: plans", "", "a"))
        val reply = ana.importOk(mail("Message-ID: <r1@x>", "In-Reply-To: <root@x>", "References: <root@x>", "Subject: Re: plans", "", "b"))
        val alone = ana.importOk(mail("Subject: nothing to thread by", "", "c"))

        assertEquals(ana.proxy.mailMessage(root)!!.values().threadId, ana.proxy.mailMessage(reply)!!.values().threadId)
        assertEquals(alone, ana.proxy.mailMessage(alone)!!.values().threadId, "a message with no ids is a thread of its own")
    }

    /** A display name keeps its letters, never a control that would reorder how it reads. */
    @Test
    fun aDisplayNameLosesItsFormatCharacters() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        val id = ana.importOk(mail("From: \"Bank\u202Ekcab\" <x@evil.example>", "", "x"))
        assertEquals("Bankkcab", ana.proxy.mailMessage(id)!!.values().parties.single().displayName)
    }

    /** An HTML message whose plain alternative shows nothing is previewed and found by its HTML. */
    @Test
    fun anEmptyPlainAlternativeGivesWayToTheHtml() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        val id = ana.importOk(
            mail(
                "Content-Type: multipart/alternative; boundary=a", "", "--a", "Content-Type: text/plain", "",
                "\r\n\r\n\u200C ", "--a", "Content-Type: text/html", "", "<p>Your order shipped</p>", "--a--", "",
            ),
        )
        val values = ana.proxy.mailMessage(id)!!.values()
        assertEquals("Your order shipped", values.preview)
        val blank = ana.importOk(mail("Subject: nothing", "", "   "))
        assertEquals("", ana.proxy.mailMessage(blank)!!.values().preview)
    }

    /** ⚠⚠ Received mail lists by when it arrived: an import's is its date, never the import's. */
    @Test
    fun receivedMailKeepsItsOwnDate() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        ana.clock.nowEpochMs = 1_800_000_000_000L
        val id = ana.importOk(mail("Date: 1 Dec 2026 09:00:00 +0100", "", "x"))
        val values = ana.proxy.mailMessage(id)!!.values()
        assertEquals(MailOrigin.RECEIVED, values.origin)
        assertEquals(1_796_112_000_000L, values.receivedAtEpochMs)
        assertEquals(values.sentAtEpochMs, values.receivedAtEpochMs)
    }

    @Test
    fun aFutureDateIsClampedToNow() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        val id = ana.importOk(mail("Date: 1 Jan 2099 00:00:00 +0000", "", "x"))
        val values = ana.proxy.mailMessage(id)!!.values()
        assertEquals(values.receivedAtEpochMs, values.sentAtEpochMs)
    }

    @Test
    fun moreAttachmentsThanAMessageMayHoldAreRefused() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        val lines = mutableListOf("Content-Type: multipart/mixed; boundary=b", "")
        repeat(MailAttachment.MAX_PER_MESSAGE + 1) {
            lines += "--b"
            lines += "Content-Type: application/octet-stream"
            lines += ""
            lines += "x"
        }
        lines += "--b--"
        val result = ana.import(mail(*lines.toTypedArray()))
        assertTrue(result is TResult.Failure<*>, "expected a refusal, got $result")
        assertEquals(InvalidParameter.Reasons.OUT_OF_RANGE, (result.error as InvalidParameter).reason.get())
        assertTrue(ana.proxy.mailMessages().isEmpty())
    }

    /** The pieces reach the content plane at once, so the user's other devices can open the message. */
    @Test
    fun anImportPublishesItsPieces() = runTest {
        val (holder, plane) = recordingEmitterHolder()
        val ana = MailTestWorld(backgroundScope).user("ana", blockEmitterHolder = holder)
        val id = ana.importOk(newsletter)

        val pieces = ana.proxy.attachmentsOf(id) + listOfNotNull(ana.proxy.bodyPieceOf(id), ana.proxy.sourcePieceOf(id))
        assertEquals(4, pieces.size)
        assertEquals(pieces.map { it.blobId.get() }.toSet(), plane.published.map { it.third }.toSet())
    }

    // ---- the source piece ------------------------------------------------------------------------

    /** A message whose bytes are not UTF-8: the source must be the file's bytes, never a reading of them. */
    private val latin1 = mail("Subject: caf\u00e9", "Content-Type: text/plain; charset=iso-8859-1", "").let {
        it + byteArrayOf(0x63, 0x61, 0x66, 0xE9.toByte(), 0x0D, 0x0A, 0x00, 0x7F)
    }

    /**
     * ⚠⚠ The bytes the message was read from are kept exactly, under ids derived from the file, so
     * a later reader can read it again and two devices importing it write the same piece.
     */
    @Test
    fun theSourceIsKeptByteForByte() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        for (raw in listOf(newsletter, latin1, mail("Subject: short", "", "short"))) {
            val id = ana.importOk(raw)
            val contentId = ana.proxy.mailMessage(id)!!.contentId.get()
            assertEquals(importedMailContentId(id), contentId, "the content id is derived from the file")

            val source = assertNotNull(ana.proxy.sourcePieceOf(id), "no source piece")
            assertEquals(MailAttachment.Kind.SOURCE, source.kind.get())
            assertEquals(MailAttachment.sourceIdFor(contentId), source.attachmentId.get())
            assertEquals("$contentId-source", source.blobId.get())
            assertEquals(raw.size.toLong(), source.sizeBytes.get())
            assertContentEquals(raw, ana.bytesOf(source))
        }
    }

    /**
     * ⚠⚠ The source is not an attachment: not in the listing, not in `attachmentCount`, not in the
     * message's size, and not among the pieces a message is sent with.
     */
    @Test
    fun theSourceIsNeitherListedNorCounted() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        val id = ana.importOk(newsletter)
        val message = ana.proxy.mailMessage(id)!!
        val source = assertNotNull(ana.proxy.sourcePieceOf(id))

        val listed = ana.proxy.sessionContext.attachmentsOf(message)
        assertEquals(listOf("logo@shop", ""), listed.map { it.inlineCid.get() })
        assertTrue(listed.none { it.isSource }, "the source is listed")
        assertEquals(2L, message.attachmentCount.get())
        val pieces = assertNotNull(ana.proxy.sessionContext.completePiecesOf(message), "the content is incomplete")
        assertTrue(pieces.all.none { it.attachmentId.get() == source.attachmentId.get() }, "the source is among the pieces")
        assertEquals(
            (pieces.all.sumOf { it.sizeBytes.get() } + "Winter sale".length + "Everything half off.".length),
            message.sizeBytes.get(),
            "the source was counted in the message's size",
        )
    }

    /**
     * ⚠⚠ A source piece among a message's rows is never sent: the message goes out with its
     * attachments alone, and no share is made for the source. This one is placed by hand on a
     * draft written here (an imported Gmail draft has one too, `MailImportDraftTest`), and the send
     * drops it with the draft's other rows that are not among its pieces.
     */
    @Test
    fun theSourceIsNeverSent() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        val service = alice.service()
        assertTrue(service.saveMailDraft("m1", listOf(MailParty.to(bob.fingerprint)), "Hello", "Hi") is TResult.Success<*>)
        assertTrue(service.addMailAttachment("m1", "a.txt", "text/plain", "attached".encodeToByteArray().toTByteArray(alice.proxy.tContext)) is TResult.Success<*>)
        // A source piece under the draft's current content, as an import writes one.
        val contentId = alice.proxy.mailMessage("m1")!!.contentId.get()
        alice.files.writeRawByteArray(MailAttachment.localPathOf("$contentId-source"), newsletter)
        alice.proxy.sessionContext.saveMailAttachmentRow(
            MailAttachmentValues(
                messageId = "m1",
                contentId = contentId,
                position = 0,
                kind = MailAttachment.Kind.SOURCE,
                blobId = "$contentId-source",
                fileName = "message.eml",
                mimeType = "message/rfc822",
                sizeBytes = newsletter.size.toLong(),
            ),
        )

        assertTrue(service.sendMailMessage("m1") is TResult.Success<*>, "the source made the message unsendable")
        assertTrue(service.syncMail() is TResult.Success<*>)
        assertEquals(1, world.shareRelay.shareIds().size, "the source was uploaded")
        assertTrue(bob.service().syncMail() is TResult.Success<*>)

        val received = bob.proxy.mailMessages().single()
        assertEquals(1L, received.attachmentCount.get())
        assertEquals(listOf("a.txt"), bob.proxy.attachmentsOf(received.messageId.get()).map { it.fileName.get() })
        assertTrue(bob.proxy.attachmentRows().none { it.isSource }, "the source reached the recipient")
    }

    /** ⚠ Deleting an imported message deletes its source piece: the row and the file. */
    @Test
    fun deletingAnImportedMessageDeletesItsSource() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        val id = ana.importOk(newsletter)
        val source = assertNotNull(ana.proxy.sourcePieceOf(id))
        val path = MailAttachment.localPathOf(source.blobId.get())
        assertNotNull(ana.files.readBytes(path))

        assertTrue(ana.service().deleteMailMessage(id) is TResult.Success<*>)
        assertEquals(null, ana.proxy.sourcePieceOf(id), "the source row outlived its message")
        assertTrue(ana.proxy.attachmentRows().none { it.messageId.get() == id }, "a piece outlived its message")
        assertEquals(null, ana.files.readBytes(path), "the source file outlived its message")
    }

    /**
     * ⚠ Takeout's mail is in the thread Gmail put it in: two messages with no reply headers but one
     * `X-GM-THRID` are one conversation, and a reply whose `References` name another thread's root
     * still follows Gmail. Mail without Takeout's fields at the top threads by its headers.
     */
    @Test
    fun takeoutMailKeepsGmailsThreads() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        fun takeout(thread: String, n: Int, vararg headers: String) =
            mail("X-GM-THRID: $thread", "X-Gmail-Labels: Inbox", "Message-ID: <g$n@x>", *headers, "Subject: Order", "", "x$n")
        suspend fun threadOf(raw: ByteArray) = ana.proxy.mailMessage(ana.importOk(raw))!!.threadId.get()
        val first = threadOf(takeout("1700000000000000001", 1))
        assertEquals(first, threadOf(takeout("1700000000000000001", 2)), "one Gmail thread became two")
        assertEquals(first, threadOf(takeout("1700000000000000001", 3, "References: <elsewhere@x>")), "References overrode Gmail")
        val other = threadOf(takeout("1700000000000000002", 4))
        assertNotEquals(first, other, "two Gmail threads became one")
        // A message whose own id is a Gmail thread's number is not in that thread.
        assertNotEquals(first, threadOf(mail("Message-ID: <1700000000000000001>", "", "n")), "a Message-ID joined a Gmail thread")
        // Without Takeout's fields at the top, a reply joins its root by References as before.
        val root = threadOf(mail("Message-ID: <root@x>", "", "r"))
        assertEquals(root, threadOf(mail("Message-ID: <reply@x>", "References: <root@x>", "", "re")))
        // A sender's own X-GM-THRID lower down names no thread.
        assertEquals(root, threadOf(mail("Message-ID: <forged@x>", "References: <root@x>", "X-GM-THRID: 1700000000000000001", "X-Gmail-Labels: Inbox", "", "f")))
    }

    /** ⚠⚠ The second import of a file writes nothing: no row, no file and nothing published. */
    @Test
    fun importingTheSameBytesAgainWritesNothingNew() = runTest {
        val (holder, plane) = recordingEmitterHolder()
        val ana = MailTestWorld(backgroundScope).user("ana", blockEmitterHolder = holder)
        val id = ana.importOk(newsletter)
        val rows = ana.proxy.attachmentRows().map { it.values() }
        val message = ana.proxy.mailMessage(id)!!.values()
        val published = plane.published.toList()
        // Marked, so a rewrite of the file would show.
        val sourcePath = MailAttachment.localPathOf(ana.proxy.sourcePieceOf(id)!!.blobId.get())
        val marked = "marked".encodeToByteArray()
        ana.files.writeRawByteArray(sourcePath, marked)
        ana.clock.nowEpochMs += 60_000L

        ana.importOk(newsletter)
        assertEquals(rows, ana.proxy.attachmentRows().map { it.values() })
        assertEquals(message, ana.proxy.mailMessage(id)!!.values())
        assertEquals(published, plane.published)
        assertContentEquals(marked, ana.files.readBytes(sourcePath)?.get(), "the source was written again")
    }

    private fun MailTestUser.starEntry(messageId: String): MailLabelEntry? =
        proxy.sessionContext.database.getData(
            DataId.StringDataId.create(proxy.sessionContext.context, MailLabelEntry.ID, MailLabelEntry.keyOf(messageId, MailLabel.STARRED))
        ) as? MailLabelEntry

    /**
     * ⚠⚠ Gmail's labels file a message in any language Takeout writes them in: Sent mail is the
     * user's, Trash goes to Trash and Spam to Spam (in both, to Trash), Starred stars it, and Inbox does not reach the Inbox.
     */
    @Test
    fun gmailLabelsFileAMessageInAnyLanguage() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        fun labelled(labels: String, n: Int) = mail("X-GM-THRID: $n", "X-Gmail-Labels: $labels", "Message-ID: <l$n@x>", "Date: 1 Jan 2020 00:00:00 +0000", "", "x$n")
        val cases = listOf(
            "Archived,Sent,Opened" to (MailOrigin.OWN to MailFolder.SENT),
            "Posteingang,Gesendet" to (MailOrigin.OWN to MailFolder.ARCHIVE),
            "Papierkorb,Geöffnet" to (MailOrigin.RECEIVED to MailFolder.TRASH),
            "Spam" to (MailOrigin.RECEIVED to MailFolder.SPAM),
            "Spam,Unread" to (MailOrigin.RECEIVED to MailFolder.SPAM),
            "Spam,Trash" to (MailOrigin.RECEIVED to MailFolder.TRASH),
            "Inbox,Unread,\"Travel, 2024\"" to (MailOrigin.RECEIVED to MailFolder.ARCHIVE),
            "boîte de réception,messages envoyés" to (MailOrigin.OWN to MailFolder.ARCHIVE),
        )
        cases.forEachIndexed { n, (labels, expected) ->
            val row = ana.proxy.mailMessage(ana.importOk(labelled(labels, n)))!!.values()
            assertEquals(expected, row.origin to row.folder, labels)
        }
        val starred = ana.importOk(labelled("Archived,Markiert", 99))
        val entry = assertNotNull(ana.starEntry(starred))
        assertTrue(entry.applied.get() && !entry.byUser.get(), "an import's star is automatic")
        assertEquals(null, ana.starEntry(ana.importOk(labelled("Archived", 98))))
    }

    /** The labels on [messageId], each as its path of names, applied ones only. */
    private fun MailTestUser.labelPathsOf(messageId: String): Set<String> {
        val labels = proxy.sessionContext.mailLabelRows().associateBy { it.labelId.get() }
        fun pathOf(labelId: String): String {
            val label = labels.getValue(labelId)
            val parent = label.parentId.get()
            return if (parent.isEmpty()) label.name.get() else pathOf(parent) + "/" + label.name.get()
        }
        return labels.keys.filter { proxy.sessionContext.labelEntry(messageId, it)?.applied?.get() == true }.map(::pathOf).toSet()
    }

    /**
     * The labels the user made in Gmail become labels, nested as Gmail nests them, each made once
     * and put on automatically. Gmail's own labels, its pseudo-labels and other clients' keywords
     * are not. ⚠ A label the user already has by that name is used, not made again.
     */
    @Test
    fun theUsersOwnGmailLabelsBecomeLabels() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        assertTrue(ana.service().createMailLabel("l-work", MailLabel.Kind.LABEL, "Work", "").let { it is TResult.Success<*> })
        fun labelled(labels: String, n: Int) = mail("X-GM-THRID: $n", "X-Gmail-Labels: $labels", "Message-ID: <g$n@x>", "", "x$n")

        val first = ana.importOk(
            labelled("Inbox,Opened,Important,Category Updates,IMAP_\$Junk,[Imap]/Archive,work,Trips/2024,\"Bills, paid\"", 1),
            gmailLabels = true,
        )
        assertEquals(setOf("Work", "Trips/2024", "Bills, paid"), ana.labelPathsOf(first))
        val entry = assertNotNull(ana.proxy.sessionContext.labelEntry(first, importedLabelId(importedLabelId("", "trips"), "2024")))
        assertTrue(!entry.byUser.get(), "an imported label is not the user's own act")

        val second = ana.importOk(labelled("Unread,trips/2024,Trips/2025,A/B/C/D", 2), gmailLabels = true)
        assertEquals(setOf("Trips/2024", "Trips/2025", "A/B/C/D"), ana.labelPathsOf(second))
        val made = ana.proxy.sessionContext.mailLabelRows()
        assertEquals(1, made.count { it.name.get().equals("work", ignoreCase = true) }, "the user's Work was made again")
        assertEquals(1, made.count { it.name.get() == "Trips" }, "a parent was made twice")
        assertEquals("C/D", made.single { it.labelId.get() == importedLabelId(importedLabelId(importedLabelId("", "a"), "b"), "c/d") }.name.get(), "deeper than labels nest")
        assertTrue(made.all { it.kind.get() == MailLabel.Kind.LABEL })

        // A label the import made and the user renamed still takes its Gmail label's mail.
        assertTrue(ana.service().updateMailLabel(importedLabelId("", "trips"), "Journeys", "", false) is TResult.Success<*>)
        val renamed = ana.importOk(labelled("Opened,Trips/2026", 4), gmailLabels = true)
        assertEquals(setOf("Journeys/2026"), ana.labelPathsOf(renamed))
        assertTrue(ana.proxy.sessionContext.mailLabelRows().none { it.name.get() == "Trips" }, "a renamed label was made again")
        val made2 = ana.proxy.sessionContext.mailLabelRows()

        // Without the caller's word that the export is in English, no label is made or put on.
        val before = made2.size
        val third = ana.importOk(labelled("Opened,Travel", 3))
        assertEquals(emptySet(), ana.labelPathsOf(third))
        assertEquals(before, ana.proxy.sessionContext.mailLabelRows().size)
    }

    /**
     * ⚠ Mail Gmail's `Unread` label marks imports unread, except in Trash. Where the exporter said
     * nothing, or in a language whose label is not known, or where only the sender wrote it, or
     * in Thunderbird's `X-Mozilla-Status` (only its index is trusted for this), the mail is read.
     */
    @Test
    fun theExportersUnreadStateIsKept() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        suspend fun readOf(vararg lines: String) = ana.proxy.mailMessage(ana.importOk(mail(*lines)))!!.values().read
        val unread = ana.importOk(mail("X-GM-THRID: 1", "X-Gmail-Labels: Inbox,Unread", "Message-ID: <u1@x>", "", "1"))
        assertEquals(false, ana.proxy.mailMessage(unread)!!.values().read, "Gmail's unread mail imported read")
        assertEquals(true, readOf("X-GM-THRID: 2", "X-Gmail-Labels: Inbox,Opened", "Message-ID: <u2@x>", "", "2"))
        assertEquals(true, readOf("X-GM-THRID: 3", "X-Gmail-Labels: Posteingang", "Message-ID: <u3@x>", "", "3"))
        assertEquals(true, readOf("Message-ID: <u4@x>", "X-GM-THRID: 4", "X-Gmail-Labels: Unread", "", "4"), "a sender made it unread")
        assertEquals(true, readOf("X-Mozilla-Status: 0004", "Message-ID: <u5@x>", "", "5"), "Thunderbird's flags made it unread")
        assertEquals(true, readOf("X-GM-THRID: 8", "X-Gmail-Labels: Spam,Unread", "Message-ID: <u8@x>", "", "8"), "unread mail in Spam")
        assertEquals(true, readOf("X-Mozilla-Status: 0001", "Message-ID: <u6@x>", "", "6"))
        assertEquals(true, readOf("Message-ID: <u7@x>", "", "7"))

        ana.clock.nowEpochMs += 60_000L
        assertTrue(ana.service().setMailMessageRead(listOf(unread), true) is TResult.Success<*>)
        assertEquals(true, ana.proxy.mailMessage(unread)!!.values().read, "the user's mark did not win")
    }

    /** ⚠⚠ Sent mail dated at or before 1970 is still sent mail, never an unsent draft. */
    @Test
    fun sentMailDatedAtTheEpochIsNeverADraft() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        ana.clock.nowEpochMs = 1_800_000_000_000L
        for ((n, date) in listOf("1 Jan 1970 00:00:00 +0000", "1 Jan 1960 00:00:00 +0000").withIndex()) {
            val row = ana.proxy.mailMessage(ana.importOk(mail("X-GM-THRID: $n", "X-Gmail-Labels: Sent", "Date: $date", "Message-ID: <e$n@x>", "", "x$n")))!!
            assertEquals(MailOrigin.OWN, row.values().origin)
            assertTrue(!row.isUnsentDraft, date)
            assertEquals(MailFolder.SENT, row.values().folder)
        }
    }

    /**
     * ⚠⚠ Where the exporter said nothing, mail from the user's own address is the user's, in
     * Sent, or in Archive when it was also to them; it stays an import, trusted with nothing more.
     * Gmail's labels, where there are any, decide instead.
     */
    @Test
    fun mailFromTheUsersOwnAddressIsTheirs() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        val own = "Ana@Example.org other@x.example"
        fun at(id: String) = ana.proxy.mailMessage(id)!!.values().let { Triple(it.origin, it.folder, it.security) }
        val sent = ana.importOk(mail("From: Ana <ANA@example.org>", "To: bob@x.example", "", "1"), own)
        assertEquals(Triple(MailOrigin.OWN, MailFolder.SENT, MailSecurity.IMPORTED), at(sent))
        assertTrue(!ana.proxy.mailMessage(sent)!!.isUnsentDraft)
        val toSelf = ana.importOk(mail("From: ana@example.org", "Cc: Other@x.example", "", "2"), own)
        assertEquals(Triple(MailOrigin.OWN, MailFolder.ARCHIVE, MailSecurity.IMPORTED), at(toSelf))
        val received = ana.importOk(mail("From: bob@x.example", "To: ana@example.org", "", "3"), own)
        assertEquals(Triple(MailOrigin.RECEIVED, MailFolder.ARCHIVE, MailSecurity.IMPORTED), at(received))
        // Shown as sent by bob, so not the user's, though the user is named after him.
        val twoFrom = ana.importOk(mail("From: bob@x.example, ana@example.org", "", "3b"), own)
        assertEquals(MailOrigin.RECEIVED, at(twoFrom).first)
        val noList = ana.importOk(mail("From: ana@example.org", "", "4"))
        assertEquals(MailOrigin.RECEIVED, at(noList).first)
        // Gmail filed it as spam: its labels decide, whatever `From` says.
        val spam = ana.importOk(mail("X-GM-THRID: 5", "X-Gmail-Labels: Spam", "From: ana@example.org", "", "5"), own)
        assertEquals(Triple(MailOrigin.RECEIVED, MailFolder.SPAM, MailSecurity.IMPORTED), at(spam))
    }

    /** ⚠⚠ A sender's own export headers neither make mail the user's nor leave it out. */
    @Test
    fun aSendersForgedExportMarksChangeNothing() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        val id = ana.importOk(mail("Received: from mx.example", "X-Gmail-Labels: Sent,Trash", "X-Mozilla-Status: 0008", "From: a@x", "", "x"))
        val row = ana.proxy.mailMessage(id)!!.values()
        assertEquals(MailOrigin.RECEIVED to MailFolder.ARCHIVE, row.origin to row.folder)
    }

    /** ⚠ A message Thunderbird had deleted stays deleted; one it had flagged is starred. */
    @Test
    fun thunderbirdsDeletedMessageIsLeftOutAndItsFlaggedOneStarred() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        val deleted = mail("X-Mozilla-Status: 0009", "Subject: gone", "", "x")
        val result = ana.import(deleted)
        assertEquals(ImportMailMessage.LEFT_OUT, ((result as TResult.Success<*>).value as TString).get())
        assertEquals(null, ana.proxy.mailMessage(importedMailMessageId(deleted)))

        val flagged = ana.importOk(mail("X-Mozilla-Status: 0005", "Subject: kept", "", "y"))
        assertEquals(MailFolder.ARCHIVE, ana.proxy.mailMessage(flagged)!!.values().folder)
        assertNotNull(ana.starEntry(flagged))
    }

    /**
     * ⚠⚠ Thunderbird's index decides how its mail imports: unread without its read flag, starred
     * with its flag, left out when deleted, whatever the message's own `X-Mozilla-Status` says.
     */
    @Test
    fun thunderbirdsIndexDecidesReadStarredAndDeleted() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        fun read(id: String) = ana.proxy.mailMessage(id)!!.values().read
        val unread = ana.importOk(mail("X-Mozilla-Status: 0001", "Message-ID: <t1@x>", "", "1"), thunderbirdFlags = 0)
        assertEquals(false, read(unread), "the index's unread mail imported read")
        assertEquals(null, ana.starEntry(unread))

        val opened = ana.importOk(mail("Message-ID: <t2@x>", "", "2"), thunderbirdFlags = ThunderbirdIndex.READ)
        assertEquals(true, read(opened))

        // Flagged in the file once, not any more in the index: not starred.
        val unflagged = ana.importOk(mail("X-Mozilla-Status: 0005", "Message-ID: <t3@x>", "", "3"), thunderbirdFlags = ThunderbirdIndex.READ)
        assertEquals(null, ana.starEntry(unflagged))
        val flagged = ana.importOk(mail("Message-ID: <t4@x>", "", "4"), thunderbirdFlags = ThunderbirdIndex.READ or ThunderbirdIndex.MARKED)
        assertNotNull(ana.starEntry(flagged))

        for ((n, flags) in listOf(ThunderbirdIndex.EXPUNGED, ThunderbirdIndex.IMAP_DELETED or ThunderbirdIndex.READ).withIndex()) {
            val deleted = mail("Message-ID: <d$n@x>", "", "gone $n")
            val result = ana.import(deleted, thunderbirdFlags = flags)
            assertEquals(ImportMailMessage.LEFT_OUT, ((result as TResult.Success<*>).value as TString).get(), "flags $flags")
            assertEquals(null, ana.proxy.mailMessage(importedMailMessageId(deleted)))
        }
        // ⚠⚠ Deleted in the file, not yet in the index: Thunderbird commits its index later, and a
        // deleted copy never comes back, so it stays left out.
        val stale = mail("X-Mozilla-Status: 0009", "Message-ID: <t5@x>", "", "5")
        assertEquals(ImportMailMessage.LEFT_OUT, ((ana.import(stale, thunderbirdFlags = ThunderbirdIndex.READ) as TResult.Success<*>).value as TString).get())
        // A flag word with its top bit set still arrives whole.
        assertEquals(false, read(ana.importOk(mail("Message-ID: <t6@x>", "", "6"), thunderbirdFlags = 0x80000000.toInt())))
    }

    private suspend fun MailTestUser.bytesOf(piece: MailAttachment): ByteArray? {
        val result = service().getMailAttachmentData(piece.attachmentId.get())
        assertTrue(result is TResult.Success<*>, "$name: getMailAttachmentData failed: $result")
        return (result.value as? TByteArray)?.get()
    }
}
