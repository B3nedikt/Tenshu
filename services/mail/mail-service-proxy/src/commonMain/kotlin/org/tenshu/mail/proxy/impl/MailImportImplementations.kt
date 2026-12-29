package org.tenshu.mail.proxy.impl

import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.number.TInteger
import org.tenshu.mail.MailOwnAddresses
import org.tenshu.core.Data
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TByteArray
import org.tenshu.core.toTString
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.read
import org.tenshu.mail.ImportMailMessage
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailAttachmentValues
import org.tenshu.mail.MailBodyFormat
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailHtml
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.common.importedDraftContentId
import org.tenshu.mail.common.importedMailContentId
import org.tenshu.mail.common.importedMailMessageId
import org.tenshu.mail.common.internetThreadId
import org.tenshu.mail.mime.GmailUserLabels
import org.tenshu.mail.mime.MailExportMarks
import org.tenshu.mail.mime.MailMime
import org.tenshu.mail.mime.MailMimeAddress
import org.tenshu.mail.mime.MailMimeMessage
import org.tenshu.mail.proxy.MailAttachmentStore
import org.tenshu.mail.proxy.MailProxyComponents

/**
 * Imports one internet message from a file the user chose
 * (`docs/proposals/mail-private-email-service.md` §3.9 *Importing mail*): read by `MailMime`,
 * read or unread as the exporter had it, filed by what the exporter said of it ([Filing]), with its body and attachments
 * as pieces on this device, then published to the realm's content plane like a draft's.
 *
 * The bytes it was read from are kept too, as the message's source piece
 * (`MailAttachment.Kind.SOURCE`), so a later `MailMime` can read the message again. ⚠⚠ That piece
 * is not an attachment: it is not counted in `attachmentCount`, nor in `sizeBytes`, and nothing
 * lists or sends it.
 *
 * ⚠⚠ **Every field is the file's claim.** Nothing about who sent it was checked, so the row says
 * [MailSecurity.IMPORTED], and its parties are internet addresses, never a contact: an imported
 * message can never pass as a contact's sealed mail, nor earn a contact's trust (always load
 * images).
 */
internal class ImportMailMessageImplementation(
    private val components: MailProxyComponents,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val data = params.read<TByteArray>(ImportMailMessage.Params.DATA)
        // ⚠ Refused before the bytes are read: the size is known without them.
        if (data.size > MailMime.MAX_BYTES) {
            throw sessionContext.invalid(ImportMailMessage.Params.DATA, InvalidParameter.Reasons.OUT_OF_RANGE)
        }
        val store = components.attachments
            ?: throw sessionContext.invalid(ImportMailMessage.Params.DATA, InvalidParameter.Reasons.NOT_READY)
        val raw = data.get()

        // ⚠⚠ Keyed by the bytes, never by `Message-ID`: the file's id is anyone's to choose, and
        // a key taken from it would let one message overwrite another (T-ML-02).
        val messageId = importedMailMessageId(raw)
        // Already here: left exactly as the user filed it since.
        if (sessionContext.mailMessageById(messageId) != null) return null as T

        val mime = MailMime.read(raw)
        // Thunderbird's index says how it showed the message: read, flagged, deleted. ⚠ Only bits a
        // 32-bit flag word holds; anything else is no flags Mail knows.
        val thunderbirdFlags = (params?.get(ImportMailMessage.Params.THUNDERBIRD_FLAGS) as? TInteger)?.get()
            ?.takeIf { it in 0L..0xFFFFFFFFL }?.toInt()
        val marks = MailExportMarks.of(mime, thunderbirdFlags)
        val filing = Filing.of(mime, marks, MailOwnAddresses.decode((params?.get(ImportMailMessage.Params.OWN_ADDRESSES) as? TString)?.get().orEmpty()))
        // Deleted before the export: the user's own decision, so it stays deleted.
        if (marks.deleted) return ImportMailMessage.LEFT_OUT.toTString(sessionContext.context) as T
        val now = components.nowEpochMs()
        // ⚠⚠ Derived ids, not minted ones: two devices importing the same file write the same rows
        // and name the same bytes. Every imported message has a source piece, so every one has content.
        val reading = ImportedReading.of(mime, raw.size.toLong(), messageId, components.readerVersion, draft = filing.draft)
            ?: throw sessionContext.invalid(ImportMailMessage.Params.DATA, InvalidParameter.Reasons.OUT_OF_RANGE)

        // ⚠⚠ This device wrote the draft's version, so it may keep it and build on it as on one of its
        // own; another device copies it first (§3.8). `removeOwnSupersededVersions` never collects
        // it, since two devices importing one file both mint it.
        val rows = sessionContext.keepInternetMessage(store, raw, reading, minted = filing.draft)

        // The user's own Gmail labels, only when the caller has seen the export is in English.
        // Made before the message is written, so a failure leaves no message without them.
        val labelIds = if ((params?.get(ImportMailMessage.Params.GMAIL_LABELS) as? TBoolean)?.get() == true) {
            sessionContext.importedLabels(GmailUserLabels.of(mime.gmailLabels), now)
        } else {
            emptyList()
        }

        // The file's clock is the sender's word; a time in the future would pin it to the top.
        // ⚠⚠ Never below 1: an own message sent at 0 is an unsent draft, which can be edited and
        // sent (`MailMessage.isUnsentDraft`), and a file dated 1970 must not make one.
        val sentAt = (mime.dateEpochMs ?: now).coerceIn(1L, maxOf(1L, now))
        // ⚠⚠ An unsent draft is the user's, sent at `0`, and was written, never received.
        val draft = filing.draft
        sessionContext.saveData(
            MailMessage.create(
                sessionContext.context,
                reading.applyTo(
                    MailMessageValues(
                        messageId = messageId,
                        threadId = internetThreadId(mime) ?: messageId,
                        // ⚠ Sent mail is the user's, so it lists by when it was sent and is never
                        // offered to send again; anything else is received.
                        origin = if (filing.own) MailOrigin.OWN else MailOrigin.RECEIVED,
                        security = MailSecurity.IMPORTED,
                        sentAtEpochMs = if (draft) 0L else sentAt,
                        // ⚠⚠ The file's date, never the import's: received mail lists and shows by
                        // this, and two devices importing one dated file must write the same row.
                        receivedAtEpochMs = if (draft) 0L else sentAt,
                        // A draft, whose `sentAt` is `0`, is ordered by when it was written.
                        editedAtEpochMs = if (draft) sentAt else 0L,
                        folder = filing.folder,
                        // As the exporter had it, but never unread in Trash or Spam: Gmail's spam is
                        // mostly unread, and a count of it helps no one. The user's own mark later wins.
                        // ⚠ A draft is never unread: nothing arrived.
                        read = !marks.unread || filing.folder == MailFolder.TRASH || filing.folder == MailFolder.SPAM || draft,
                        // Every register stamp stays `0`: the user has not touched it.
                    ),
                ),
            ),
        )
        // Automatic, so a star the user removes later stays removed on every device.
        if (marks.starred) sessionContext.applyMailLabelAutomatically(messageId, MailLabel.STARRED)
        for (labelId in labelIds) sessionContext.applyMailLabelAutomatically(messageId, labelId)
        // This message's pieces only, the source with them, so the user's other devices can open it
        // and any of them can read it again. ⚠ From its own rows:
        // reading every piece row in the store once per message makes a large import quadratic.
        sessionContext.publishMailContent(components, onlyMessageId = messageId, candidates = rows)
        return null as T
    }

    /**
     * Whose an imported message is and where it is filed.
     * - Gmail's Spam goes to Spam (D14), and its Trash to Trash; a message in both to Trash, the
     *   user's later decision. Its Sent is the user's, in Sent unless it was also in the Inbox.
     * - Where the exporter said nothing (no Gmail labels), a message from one of [own] is the
     *   user's, in Sent unless one of its recipients is also the user's (mail to oneself).
     *   ⚠⚠ Filing only: `From` is the sender's word, so the row stays `IMPORTED` and gains no trust.
     * - Gmail's Drafts, unless also its Sent, Trash or Spam, is the user's unsent draft, in Drafts.
     * - Everything else goes to Archive. ⚠ Not the Inbox, even mail that was in Gmail's: an import
     *   of years of mail must not bury the mail that arrives.
     */
    private class Filing(val own: Boolean, val folder: String, val draft: Boolean = false) {
        companion object {
            fun of(mime: MailMimeMessage, marks: MailExportMarks, own: Set<String>): Filing {
                val exporterSpoke = mime.gmailLabels.isNotEmpty()
                // The first `From` only: it is the one shown as the sender, so a message from
                // someone else that also names the user cannot show as "You".
                val fromOwn = !exporterSpoke && mime.from.firstOrNull()?.address?.lowercase() in own
                val toSelf = (mime.to + mime.cc + mime.bcc).any { it.address.lowercase() in own }
                if (marks.draft && !marks.sent && !marks.discarded) return Filing(own = true, folder = MailFolder.DRAFTS, draft = true)
                return Filing(
                    own = marks.sent || fromOwn,
                    folder = when {
                        marks.spam && !marks.trash -> MailFolder.SPAM
                        marks.discarded -> MailFolder.TRASH
                        marks.sent && !marks.inbox -> MailFolder.SENT
                        fromOwn && !toSelf -> MailFolder.SENT
                        else -> MailFolder.ARCHIVE
                    },
                )
            }
        }
    }

}

/**
 * **The receive path for an internet message's bytes** (`mail-private-email-service.md` §3.9
 * *Importing mail*, §3.10 *Draining*): whatever brought them (an import file, the inbox), the
 * pieces of [reading] and the raw bytes as its source piece, then the rows that name them.
 * Returns the rows, for the caller to publish; the message's own row is the caller's to write,
 * after this.
 *
 * ⚠ The bytes before the rows, and derived ids a removed row may have named off the sweep's list
 * first. ⚠⚠ The raw bytes are always kept as they are: a reader fix reads the message again from
 * them (`rereadImportedMail`).
 *
 * @param minted this device wrote this content version (an imported draft), so it may build on it.
 */
internal suspend fun SessionContext.keepInternetMessage(
    store: MailAttachmentStore,
    raw: ByteArray,
    reading: ImportedReading,
    minted: Boolean = false,
): List<MailAttachment> {
    keepMailBytes(store.fileDatabase, reading.rows)
    reading.writeBytes(store)
    store.fileDatabase.writeRawByteArray(MailAttachment.localPathOf(reading.source.blobId), raw)
    if (minted) store.markMinted(reading.contentId)
    store.fileDatabase.awaitWrites()
    return reading.rows.map { saveMailAttachmentRow(it) }
}

/**
 * How an imported message's body is held: the HTML, if it has one and it fits, as an off-row
 * piece; else its plain text, inline or, when longer than the row holds, as a piece.
 *
 * @property rowText what the row's `body` holds: the whole body inline, else the start of a
 *   plain-text reading of it.
 */
internal class ImportedBody(val format: String, val rowText: String, val piece: ByteArray?) {
    companion object {
        /** With [plainOnly], the plain text even when there is HTML (a draft's). */
        fun of(mime: MailMimeMessage, plainOnly: Boolean = false): ImportedBody {
            val html = mime.htmlBody
            val htmlBytes = html?.encodeToByteArray()
            // ⚠ A plain alternative that shows nothing is no text: senders of HTML mail often send
            // an empty one, and taking it would leave the row with no preview and nothing to find.
            val plain = mime.textBody?.takeIf { text -> text.any { !MailHtml.isInvisible(it) } }
            val text = plain ?: html?.let(MailHtml::toPlainText) ?: mime.textBody.orEmpty()
            if (!plainOnly && htmlBytes != null && htmlBytes.size <= MailBodyFormat.MAX_BYTES) {
                return ImportedBody(MailBodyFormat.HTML, MailBodyFormat.rowStartOf(text), htmlBytes)
            }
            if (text.length <= MailBodyFormat.INLINE_MAX_CHARS) return ImportedBody(MailBodyFormat.INLINE, text, null)
            // ⚠ A plain text past the piece's limit is cut there, on a character boundary.
            return ImportedBody(MailBodyFormat.TEXT, MailBodyFormat.rowStartOf(text), utf8Prefix(text, MailBodyFormat.MAX_BYTES.toInt()))
        }

        private fun utf8Prefix(text: String, maxBytes: Int): ByteArray {
            val bytes = text.encodeToByteArray()
            if (bytes.size <= maxBytes) return bytes
            var end = maxBytes
            // Back off continuation bytes (10xxxxxx) so the cut never splits a character.
            while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
            return bytes.copyOf(end)
        }
    }
}

/**
 * One reading of an imported message by this device's `MailMime`, under the `contentId` that
 * reader's version derives ([importedMailContentId]): its pieces with their bytes, and the fields
 * of its row that come from the file. The import writes it, and so does a re-read from the source
 * piece (`rereadImportedMail`), so the two can never read a message differently.
 *
 * ⚠⚠ Everything here follows from the file's bytes, [readerVersion] and [draft] alone, so two
 * devices with one reader produce the same rows and the same bytes. A draft's reading is under
 * [importedDraftContentId], so it never shares an id with a received reading of the same file.
 */
internal class ImportedReading private constructor(
    val readerVersion: Int,
    /** A draft's reading: its plain text, and whom it is to, never its sender. */
    val draft: Boolean,
    val contentId: String,
    val attachments: List<Piece>,
    val body: Piece?,
    val source: MailAttachmentValues,
    private val text: ImportedBody,
    private val mime: MailMimeMessage,
) {
    class Piece(val values: MailAttachmentValues, val bytes: ByteArray)

    /** Every piece row, the source last. */
    val rows: List<MailAttachmentValues> get() = attachments.map { it.values } + listOfNotNull(body?.values, source)

    /** Writes the attachments' and the body's bytes. ⚠ Not the source: the caller holds those. */
    suspend fun writeBytes(store: MailAttachmentStore) {
        for (piece in attachments + listOfNotNull(body)) {
            store.fileDatabase.writeRawByteArray(MailAttachment.localPathOf(piece.values.blobId), piece.bytes)
        }
        store.fileDatabase.awaitWrites()
    }

    /**
     * [values] with this reading's content: what a better reader can change. ⚠⚠ The rest is left
     * as it is: the thread, the origin, the dates and every register the user sets. A date read
     * again would move the message, and `sentAt` orders the merge above everything else.
     *
     * `editedAt` is `sentAt` plus the reader's version, so of two readings of one message the
     * later reader's content wins the merge on every device, whichever wrote last. ⚠ Not a
     * draft's: it is never read again, and is ordered by the `editedAt` its import gives it.
     */
    fun applyTo(values: MailMessageValues): MailMessageValues {
        val textSize = (mime.subject.encodeToByteArray().size + text.rowText.encodeToByteArray().size).toLong()
        return values.copy(
            // A draft names whom it is to, never its sender: the user (as `SaveMailDraft`).
            parties = partiesOf(mime).filter { !draft || it.role in DRAFT_ROLES },
            subject = mime.subject,
            preview = MailMessageValues.previewOf(text.rowText),
            body = text.rowText,
            bodyFormat = text.format,
            contentId = contentId,
            // ⚠⚠ The attachments alone: the source piece is a copy of what the message already
            // holds, and counting it would show an attachment that is not there.
            attachmentCount = attachments.size.toLong(),
            sizeBytes = textSize + attachments.sumOf { it.values.sizeBytes } + (body?.values?.sizeBytes ?: 0L),
            internetMessageId = mime.messageId.takeIf(::isStorableId).orEmpty(),
            inReplyTo = mime.inReplyTo.firstOrNull { isStorableId(it) }.orEmpty(),
            references = mime.references.filter(::isStorableId).joinToString(" "),
            listUnsubscribe = listUnsubscribeOf(mime),
            readReceiptTo = mime.readReceiptTo,
            editedAtEpochMs = if (draft) values.editedAtEpochMs else values.sentAtEpochMs + (readerVersion - 1),
        )
    }

    companion object {
        /**
         * The reading of [mime], whose file was [sourceSize] bytes, for the message [messageId].
         * `null` when it holds more attachments than a message may.
         */
        fun of(mime: MailMimeMessage, sourceSize: Long, messageId: String, readerVersion: Int, draft: Boolean = false): ImportedReading? {
            val found = mime.attachments
            if (found.size > MailAttachment.MAX_PER_MESSAGE ||
                found.sumOf { it.bytes.size.toLong() } > MailAttachment.MAX_BYTES_PER_MESSAGE
            ) {
                return null
            }
            // ⚠⚠ A draft's reading has ids of its own: another build, or this one before the draft
            // was recognised, reads the same file as received mail, with other bytes.
            val contentId = if (draft) importedDraftContentId(messageId) else importedMailContentId(messageId, readerVersion)
            val attachments = found.mapIndexed { position, attachment ->
                Piece(
                    MailAttachmentValues(
                        messageId = messageId,
                        contentId = contentId,
                        position = position,
                        blobId = "$contentId-$position",
                        fileName = attachment.fileName,
                        mimeType = attachment.mimeType.takeIf(MailAttachment::isValidMimeType).orEmpty(),
                        sizeBytes = attachment.bytes.size.toLong(),
                        inlineCid = attachment.contentId.takeIf(MailAttachment::isValidInlineCid).orEmpty(),
                    ),
                    attachment.bytes,
                )
            }
            // ⚠ A draft's body is plain text: the composer edits nothing else, and refuses an HTML one.
            val text = ImportedBody.of(mime, plainOnly = draft)
            val body = text.piece?.let { bytes ->
                Piece(
                    MailAttachmentValues(
                        messageId = messageId,
                        contentId = contentId,
                        position = 0,
                        kind = MailAttachment.Kind.BODY,
                        blobId = "$contentId-body",
                        fileName = if (text.format == MailBodyFormat.HTML) "body.html" else "body.txt",
                        mimeType = text.format,
                        sizeBytes = bytes.size.toLong(),
                    ),
                    bytes,
                )
            }
            val source = MailAttachmentValues(
                messageId = messageId,
                contentId = contentId,
                position = 0,
                kind = MailAttachment.Kind.SOURCE,
                blobId = importedMailSourceBlobId(messageId),
                fileName = "message.eml",
                mimeType = "message/rfc822",
                sizeBytes = sourceSize,
            )
            return ImportedReading(readerVersion, draft, contentId, attachments, body, source, text, mime)
        }
    }
}

/**
 * The blob of an imported message's source: one per message whatever reader read it, so a reading
 * by a newer reader names the bytes already here and already on the content plane.
 */
internal fun importedMailSourceBlobId(messageId: String): String = "${importedMailContentId(messageId)}-source"

/** Every address the message names, as internet parties, the ones a row cannot hold left out. */
private fun partiesOf(mime: MailMimeMessage): List<MailParty> {
    fun of(role: String, addresses: List<MailMimeAddress>) = addresses.map {
        // Without control or format characters: a right-to-left override would reorder the name.
        MailParty(role = role, address = it.address, displayName = it.name.filterNot { c -> c.isISOControl() || c.category == CharCategory.FORMAT })
    }
    return (
        of(MailParty.Role.FROM, mime.from) + of(MailParty.Role.REPLY_TO, mime.replyTo) +
            of(MailParty.Role.TO, mime.to) + of(MailParty.Role.CC, mime.cc) + of(MailParty.Role.BCC, mime.bcc)
        ).filter { it.isWellFormed }
}

/** The `https:` target if there is one, a link being one step for the user; else the first. */
private fun listUnsubscribeOf(mime: MailMimeMessage): String =
    (mime.listUnsubscribe.firstOrNull { it.startsWith("https:", ignoreCase = true) } ?: mime.listUnsubscribe.firstOrNull())
        ?.takeIf { it.length <= MAX_HEADER_VALUE && it.none { c -> c.isWhitespace() || c.isISOControl() } }
        .orEmpty()

private fun isStorableId(id: String): Boolean = id.length <= MAX_HEADER_VALUE && id.none { it.isWhitespace() || it.isISOControl() }

private const val MAX_HEADER_VALUE = 998

private val DRAFT_ROLES = setOf(MailParty.Role.TO, MailParty.Role.CC, MailParty.Role.BCC)
