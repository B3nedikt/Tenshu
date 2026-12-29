package org.tenshu.mail.proxy.impl

import org.tenshu.core.Data
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TBoolean
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.common.proxy.executor.read
import org.tenshu.mail.DeleteMailMessage
import org.tenshu.mail.MailAccountChange
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailAttachmentValues
import org.tenshu.mail.MailBodyFormat
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailHtml
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.MoveMailMessage
import org.tenshu.mail.SaveMailDraft
import org.tenshu.mail.SetMailMessageRead
import org.tenshu.mail.isUnsentDraft
import org.tenshu.mail.values
import org.tenshu.mail.proxy.MailProxyComponents

/*
 * The mail operations that only ever touch the user's own realm
 * (`docs/proposals/mail-private-email-service.md` §3.6): no network, no crypto. The rows are
 * `Syncable(Eager)`, so ordinary sync carries them to the user's other devices. Sending and the
 * exchange with the mail server are in `MailSendImplementations.kt`.
 */

/**
 * Creates a draft, or replaces the content of one.
 *
 * ⚠⚠ A replace-write: on an edit, the thread and every state register are read from the stored
 * row and carried across. Only the content and its stamp change.
 *
 * ## The body (`mail-private-email-service.md` §3.6, *Toward parity* item 1)
 *
 * A short plain body stays whole on the row ([MailBodyFormat.INLINE]). An HTML body, or a plain
 * body longer than [MailBodyFormat.INLINE_MAX_CHARS], is written whole as the body piece of the
 * content, and the row keeps the start of its plain text.
 *
 * ⚠⚠ **A changed off-row body is a new version of the content.** It takes a new `contentId`, and
 * every attachment row is written again under it, so the body and the attachments are always one
 * version and the merge picks them whole. An unchanged body keeps the `contentId`. A local write
 * only: the bytes reach the content plane at the next `SyncMail` (`publishMailContent`).
 *
 * ⚠⚠ **A version is kept only by the device that minted it.** A save on any other device writes a
 * copy, so this device can collect its own superseded versions while the draft is still open
 * (`removeOwnSupersededVersions`) and a long draft holds one version, not one per autosave.
 */
internal class SaveMailDraftImplementation(
    private val components: MailProxyComponents,
) : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val messageId = params.read<TString>(SaveMailDraft.Params.MESSAGE_ID).get()
        val recipientsEncoded = params.read<TString>(SaveMailDraft.Params.RECIPIENTS).get()
        val subject = params.read<TString>(SaveMailDraft.Params.SUBJECT).get()
        val body = params.read<TString>(SaveMailDraft.Params.BODY).get()
        val threadId = (params?.get(SaveMailDraft.Params.THREAD_ID) as? TString)?.get()
        val htmlBody = (params?.get(SaveMailDraft.Params.HTML_BODY) as? TString)?.get()
        val fromAccountId = (params?.get(SaveMailDraft.Params.FROM_ACCOUNT_ID) as? TString)?.get()
        val replyToMessageId = (params?.get(SaveMailDraft.Params.REPLY_TO_MESSAGE_ID) as? TString)?.get()

        if (messageId.isBlank()) {
            throw sessionContext.invalid(SaveMailDraft.Params.MESSAGE_ID, InvalidParameter.Reasons.EMPTY)
        }
        // Every entry must survive the round trip, name a role this version knows, and not be a
        // FROM: the sender of a draft is this user.
        val recipients = MailParty.decode(recipientsEncoded)
        if (MailParty.encode(recipients) != recipientsEncoded && recipientsEncoded.isNotEmpty() ||
            recipients.any { !it.isKnownRole || it.role == MailParty.Role.FROM }
        ) {
            throw sessionContext.invalid(SaveMailDraft.Params.RECIPIENTS, InvalidParameter.Reasons.BAD_FORMAT)
        }

        // ⚠ An account that can send, or none: a draft is never saved as going from an account it
        // cannot go from (§3.11 *Sending from an account*).
        val fromAccount = fromAccountId?.let { id ->
            sessionContext.mailAccounts().firstOrNull { it.accountId.get() == id && it.canSend }
                ?: throw sessionContext.invalid(SaveMailDraft.Params.FROM_ACCOUNT_ID, InvalidParameter.Reasons.NOT_READY)
        }

        // The whole body, and how it is held.
        val plain = if (htmlBody != null) body.ifBlank { MailHtml.toPlainText(htmlBody) } else body
        val format = when {
            htmlBody != null -> MailBodyFormat.HTML
            body.length > MailBodyFormat.INLINE_MAX_CHARS -> MailBodyFormat.TEXT
            else -> MailBodyFormat.INLINE
        }
        val fullBody: ByteArray? = when (format) {
            MailBodyFormat.HTML -> htmlBody!!.encodeToByteArray()
            MailBodyFormat.TEXT -> body.encodeToByteArray()
            else -> null
        }
        if (fullBody != null && fullBody.size > MailBodyFormat.MAX_BYTES) {
            val param = if (htmlBody != null) SaveMailDraft.Params.HTML_BODY else SaveMailDraft.Params.BODY
            throw sessionContext.invalid(param, InvalidParameter.Reasons.OUT_OF_RANGE)
        }
        val rowBody = if (format == MailBodyFormat.INLINE) plain else MailBodyFormat.rowStartOf(plain)

        val now = components.nowEpochMs()
        val existing = sessionContext.mailMessageById(messageId)
        if (existing != null && !existing.isUnsentDraft) {
            // Sent and received mail is never rewritten.
            throw sessionContext.invalid(SaveMailDraft.Params.MESSAGE_ID, InvalidParameter.Reasons.OUT_OF_RANGE)
        }
        val content = sessionContext.draftContent(messageId, existing, format, fullBody)

        // ⚠⚠ On an edit only the content and its stamp change; every register is carried across.
        val answered = if (existing == null) replyToMessageId?.let { sessionContext.mailMessageById(it) } else null
        val base = existing?.values() ?: MailMessageValues(
            messageId = messageId,
            threadId = threadId?.takeIf { it.isNotBlank() } ?: messageId,
            // What the recipients' mail programs thread an answer by (RFC 5322 §3.6.4).
            inReplyTo = answered?.internetMessageId?.get().orEmpty(),
            references = answered?.let(::referencesAnswering).orEmpty(),
            origin = MailOrigin.OWN,
            security = MailSecurity.LOCAL,
            folder = MailFolder.DRAFTS,
            folderChangedAtEpochMs = now,
            read = true,
            readChangedAtEpochMs = now,
        )
        sessionContext.saveData(
            MailMessage.create(
                sessionContext.context,
                base.copy(
                    // The sender of a draft from an account is that account; of any other, this user.
                    identity = fromAccount?.address?.get()?.lowercase().orEmpty(),
                    parties = listOfNotNull(fromAccount?.let { MailParty(role = MailParty.Role.FROM, address = it.address.get()) }) + recipients,
                    subject = subject,
                    preview = MailMessageValues.previewOf(rowBody),
                    body = rowBody,
                    bodyFormat = format,
                    contentId = content.contentId,
                    sizeBytes = (subject.encodeToByteArray().size + rowBody.encodeToByteArray().size).toLong() +
                        content.offRowBytes,
                    // Past the stored stamp as well as the clock, so a second save always supersedes
                    // the first even when the clock has not moved.
                    editedAtEpochMs = advancedStamp(now, base.editedAtEpochMs),
                ),
            )
        )
        // After the message row names the new version, never before.
        val store = components.attachments
        if (content.minted && store != null) {
            sessionContext.removeOwnSupersededVersions(messageId, content.contentId, store, components.tombstoneEmitter)
        }
        return null as T
    }

    /** The draft's content version after this save, and the size of what is off the row. */
    private class DraftContent(val contentId: String, val offRowBytes: Long, val minted: Boolean = false)

    /**
     * Keeps [existing]'s content version when its off-row body is unchanged; otherwise writes a new
     * one: the body piece, then every attachment again, under a new `contentId`.
     *
     * ⚠⚠ Rows before the message, as for an attachment change: a crash in between leaves rows no
     * message names, never a message naming rows that are not there. The superseded version is
     * left in place until the content is fixed (`removeAttachmentRowsExcept`).
     */
    private fun SessionContext.draftContent(
        messageId: String,
        existing: MailMessage?,
        format: String,
        fullBody: ByteArray?,
    ): DraftContent {
        val offRowNow = existing?.let { (it.sizeBytes.get() - textSizeOf(it)).coerceAtLeast(0L) } ?: 0L
        val currentFormat = existing?.bodyFormat?.get() ?: MailBodyFormat.INLINE
        val store = this@SaveMailDraftImplementation.components.attachments
        val currentId = existing?.contentId?.get() ?: ""
        // A version another device minted is never kept: it may collect it (`removeOwnSupersededVersions`).
        // ⚠ Without a file store (the web) nothing is minted here and nothing is collected, so an
        // inline version is kept as before; a version with a body piece needs the store anyway.
        val keepable = currentId.isEmpty() || store == null || store.isMinted(currentId)
        if (fullBody == null && currentFormat == MailBodyFormat.INLINE && keepable) {
            // Nothing off the row before or after: the attachments' share of the size is carried
            // across from the row, not recounted from the rows, which may not all be here.
            return DraftContent(existing?.contentId?.get() ?: "", offRowNow)
        }
        if (existing != null && keepable && format == currentFormat && fullBody != null && store != null) {
            val current = bodyPieceOf(existing)?.let { store.fileDatabase.wholeBytesOf(it) }
            if (current != null && current.contentEquals(fullBody)) {
                return DraftContent(existing.contentId.get(), offRowNow)
            }
        }
        // A new version. ⚠ The attachments are written again, so they must all be here; and the
        // body bytes need a file store.
        if (store == null) throw invalid(SaveMailDraft.Params.MESSAGE_ID, InvalidParameter.Reasons.NOT_READY)
        val attachments = existing?.let {
            completeAttachmentsOf(it) ?: throw invalid(SaveMailDraft.Params.MESSAGE_ID, InvalidParameter.Reasons.NOT_READY)
        }.orEmpty()

        val contentId = if (fullBody == null && attachments.isEmpty()) "" else store.newId()
        store.markMinted(contentId)
        var offRow = 0L
        if (fullBody != null) {
            val blobId = store.newId()
            // The bytes before the row that names them.
            store.fileDatabase.writeRawByteArray(MailAttachment.localPathOf(blobId), fullBody)
            saveMailAttachmentRow(
                MailAttachmentValues(
                    messageId = messageId,
                    contentId = contentId,
                    position = 0,
                    kind = MailAttachment.Kind.BODY,
                    blobId = blobId,
                    fileName = if (format == MailBodyFormat.HTML) "body.html" else "body.txt",
                    mimeType = format,
                    sizeBytes = fullBody.size.toLong(),
                )
            )
            offRow += fullBody.size
        }
        attachments.forEach { row ->
            saveMailAttachmentRow(row.values().copy(contentId = contentId))
            offRow += row.sizeBytes.get()
        }
        return DraftContent(contentId, offRow, minted = true)
    }
}

internal class MoveMailMessageImplementation(
    private val nowEpochMs: () -> Long,
) : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val messageId = params.read<TString>(MoveMailMessage.Params.MESSAGE_ID).get()
        val folder = params.read<TString>(MoveMailMessage.Params.FOLDER).get()

        // A system folder, or a user folder that exists here. ⚠ Never a folder value this version
        // does not know: it cannot write one.
        if (folder !in MailFolder.ALL && !sessionContext.isExistingUserFolder(folder)) {
            throw sessionContext.invalid(MoveMailMessage.Params.FOLDER, InvalidParameter.Reasons.BAD_FORMAT)
        }
        val existing = sessionContext.requireMailMessage(messageId, MoveMailMessage.Params.MESSAGE_ID)
        if (!MailFolder.isAllowed(existing.origin.get(), existing.sentAtEpochMs.get(), folder)) {
            throw sessionContext.invalid(MoveMailMessage.Params.FOLDER, InvalidParameter.Reasons.OUT_OF_RANGE)
        }
        // Moving a message to where it already is changes nothing, and must not advance the stamp:
        // a no-op that outranks another device's real change would undo it.
        if (existing.folder.get() != folder) {
            val now = nowEpochMs()
            sessionContext.saveData(
                sessionContext.withFolder(existing, folder = folder, nowEpochMs = now)
            )
            // An account's message moves on its server too (§3.11 *Mail's changes on the server*).
            sessionContext.queueAccountChange(listOf(existing), MailAccountChange.Kind.MOVE, now, folder = folder)
        }
        return null as T
    }
}

/**
 * Marks up to [SetMailMessageRead.MAX_MESSAGE_IDS] messages read or unread, as one write batch.
 *
 * ⚠ An id with no message is skipped, not refused: "Mark all as read" acts on what the list showed,
 * and a message deleted on another device since must not fail the rest. A message already as asked
 * is left alone, so its stamp keeps the time the user last changed it.
 */
internal class SetMailMessageReadImplementation(
    private val nowEpochMs: () -> Long,
) : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val idsParam = SetMailMessageRead.Params.MESSAGE_IDS
        val list = params?.get(idsParam) as? TList<*> ?: throw sessionContext.invalid(idsParam, InvalidParameter.Reasons.BAD_FORMAT)
        val messageIds = list.toList().map { (it as? TString)?.get() ?: throw sessionContext.invalid(idsParam, InvalidParameter.Reasons.BAD_FORMAT) }
        if (messageIds.size > SetMailMessageRead.MAX_MESSAGE_IDS) throw sessionContext.invalid(idsParam, InvalidParameter.Reasons.OUT_OF_RANGE)
        val read = params.read<TBoolean>(SetMailMessageRead.Params.READ).get()

        val now = nowEpochMs()
        val changed = mutableListOf<MailMessage>()
        for (messageId in messageIds.distinct()) {
            val existing = sessionContext.mailMessageById(messageId) ?: continue
            if (existing.read.get() != read) {
                sessionContext.saveData(sessionContext.withRead(existing, read = read, nowEpochMs = now))
                changed += existing
            }
        }
        // An account's messages change on its server too (§3.11 *Mail's changes on the server*).
        sessionContext.queueAccountChange(changed, if (read) MailAccountChange.Kind.READ else MailAccountChange.Kind.UNREAD, now)
        return null as T
    }
}

/**
 * Removes the row and emits its tombstone.
 *
 * ⚠⚠ `SyncObserver.onDataDeleted` is a deliberate no-op, so the tombstone is this operation's
 * duty: without one the delete never leaves the device, and the row comes back with the next
 * write from anywhere else. ⚠ Emitted even when this device holds no such row — another device
 * may hold one this device has not pulled yet.
 */
internal class DeleteMailMessageImplementation(
    private val components: MailProxyComponents,
) : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val messageId = params.read<TString>(DeleteMailMessage.Params.MESSAGE_ID).get()
        // An account's message is deleted on its server too (§3.11 *Mail's changes on the server*).
        // ⚠ Here, not in [deleteMessageForGood]: the mirror deletes through that what the server deleted.
        sessionContext.mailMessageById(messageId)?.let { sessionContext.queueAccountChange(listOf(it), MailAccountChange.Kind.DELETE, components.nowEpochMs()) }
        sessionContext.deleteMessageForGood(messageId, components)
        return null as T
    }
}

/** Deletes [messageId] for good, on every device: the row, its attachments and its labels. */
internal fun SessionContext.deleteMessageForGood(messageId: String, components: MailProxyComponents) {
    val dataId = mailMessageDataId(messageId)
    deleteData(dataId)
    components.tombstoneEmitter?.emit(targetEntityId = dataId, targetEntityType = MailMessage.ID)
    // ⚠ Every attachment row of every content version goes with it, each with its own
    // tombstone, and the bytes this device holds for them.
    removeAttachmentRowsExcept(messageId, keep = emptyList(), components)
    // ⚠ And every label row of it, applied or removed, each with its own tombstone.
    deleteLabelEntries(labelEntryRows().filter { it.messageId.get() == messageId }, components.tombstoneEmitter)
}

/**
 * The `References` of an answer to [answered]: its own references and its id, the newest
 * [MAX_REFERENCES] (RFC 5322 §3.6.4). `""` for a message with no internet id.
 */
internal fun referencesAnswering(answered: MailMessage): String {
    val id = answered.internetMessageId.get()
    if (id.isEmpty()) return ""
    return (answered.references.get().split(' ').filter { it.isNotEmpty() } + id).distinct().takeLast(MAX_REFERENCES).joinToString(" ")
}

private const val MAX_REFERENCES = 20
