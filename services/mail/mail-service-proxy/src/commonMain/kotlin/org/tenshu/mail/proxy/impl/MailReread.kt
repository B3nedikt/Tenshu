package org.tenshu.mail.proxy.impl

import kotlinx.coroutines.CancellationException
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.common.importedMailContentId
import org.tenshu.mail.contentId
import org.tenshu.mail.isSource
import org.tenshu.mail.isUnsentDraft
import org.tenshu.mail.kind
import org.tenshu.mail.messageId
import org.tenshu.mail.mime.MailMime
import org.tenshu.mail.proxy.MailProxyComponents
import org.tenshu.mail.values

/**
 * Reads imported mail again from its source piece, when this device's reader is newer than the one
 * that read it (`mail-private-email-service.md` §3.9 *Reading imported mail again*). Run on every
 * `SyncMail`, a share of the work at a time ([budgetBytes] of source read per run), until a pass
 * over every imported message at this reader's version is done.
 *
 * A message is read again when:
 * - its content is still a reading: its `contentId` is one an older reader derives
 *   ([importedMailContentId]). ⚠⚠ A draft (an imported one the user may be editing) and content
 *   a newer reader wrote are left alone;
 * - and this device holds its source's bytes. ⚠ They are fetched only when read, so a message whose
 *   source is elsewhere waits for the device that has it.
 *
 * A reading that comes out the same writes nothing. A different one is written as a new content
 * version under this reader's derived ids ([ImportedReading]): the pieces, then the row's content
 * fields (the folder, labels, read state, thread and dates are the user's or fixed, and stay). The
 * older readings' rows go only once the new one is on the content plane ([retireOlderReadings]).
 * The source's bytes stay, since every reading names the one source blob ([importedMailSourceBlobId]).
 *
 * ⚠⚠ Two devices with the same reader write the same rows and bytes, and of two readers the newer
 * one's content wins the merge on every device (`ImportedReading.applyTo`), so devices on
 * different builds converge on the newest reading.
 */
internal suspend fun SessionContext.rereadImportedMail(
    components: MailProxyComponents,
    budgetBytes: Long = REREAD_BUDGET_BYTES,
) {
    val store = components.attachments ?: return
    val version = components.readerVersion
    // Every import so far was read by version 1: there is nothing older to read again.
    if (version <= 1) return
    val files = store.fileDatabase
    val pass = RereadPass.read(files)
    if (pass.version > version || (pass.version == version && pass.done)) return
    val resumed = if (pass.version == version) pass else RereadPass(version)

    val rowsByMessage = attachmentRows().groupBy { it.messageId.get() }
    val imported = rowsByMessage.filterValues { rows -> rows.any { it.isSource } }.keys.sorted()
        .filter { resumed.after == null || it > resumed.after }
    var spent = 0L
    var failed = resumed.failed
    for ((index, messageId) in imported.withIndex()) {
        if (spent >= budgetBytes) {
            resumed.copy(after = imported[index - 1], failed = failed).write(files)
            return
        }
        // ⚠ One message's failure must not stop the mail exchange that runs after this: it is
        // skipped, and the pass is tried again (a few times) instead of being marked done.
        val outcome = try {
            rereadOne(messageId, rowsByMessage.getValue(messageId), version, components)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Outcome(spent = 0, finished = false)
        }
        spent += outcome.spent
        if (!outcome.finished) failed = true
    }
    val tried = resumed.attempts + 1
    if (failed && tried < MAX_PASS_ATTEMPTS) {
        RereadPass(version, attempts = tried).write(files)
    } else {
        RereadPass(version, attempts = tried, done = true).write(files)
    }
}

/** What reading one message again came to: source bytes read, and whether it is settled. */
internal class Outcome(val spent: Long, val finished: Boolean = true)

/** Reads [messageId] again if it is due, or finishes a reading an earlier run wrote. */
internal suspend fun SessionContext.rereadOne(
    messageId: String,
    rows: List<MailAttachment>,
    version: Int,
    components: MailProxyComponents,
    /** Whether its `sentAt` is the same on every device although the file does not say it: a delivered one has the edge's. */
    isDatedAlike: Boolean = false,
): Outcome {
    val store = components.attachments ?: return Outcome(0)
    val message = mailMessageById(messageId) ?: return Outcome(0)
    if (message.isUnsentDraft) return Outcome(0)
    val current = message.values()
    val readBy = importedReaderVersionOf(messageId, current.contentId) ?: return Outcome(0)
    // Read by this reader here, in an earlier run whose older reading could not go yet.
    if (readBy == version) return Outcome(0, finished = retireOlderReadings(messageId, version, components))
    if (readBy > version) return Outcome(0)
    val source = rows.firstOrNull { it.isSource && it.contentId.get() == current.contentId } ?: return Outcome(0)
    // ⚠ The whole file or nothing: a source cut short reads as a message without its end.
    val raw = store.fileDatabase.wholeBytesOf(source) ?: return Outcome(0)
    val spent = raw.size.toLong()
    if (raw.size > MailMime.MAX_BYTES) return Outcome(spent)
    val mime = MailMime.read(raw)
    // ⚠⚠ Only a message dated by its file, as every device that imported it dated it. Undated or
    // future-dated, its `sentAt` is the import's clock, which differs between devices, and the
    // merge orders content by `sentAt` before the reader's version: an older reading could win
    // back over this one after its rows were removed.
    if (mime.dateEpochMs != current.sentAtEpochMs && !isDatedAlike) return Outcome(spent)
    val reading = ImportedReading.of(mime, raw.size.toLong(), messageId, version) ?: return Outcome(spent)
    val read = reading.applyTo(current)
    // ⚠⚠ A DMARC pass holds for the sender it was stored with, and the row does not say for which domain.
    val next = if (read.shownSender == current.shownSender) read else read.copy(security = MailSecurity.withoutDmarcPass(read.security))
    val pieces = rows.filter { !it.isSource && it.contentId.get() == current.contentId }
    if (readsTheSame(current, next, pieces, reading, store.fileDatabase)) return Outcome(spent)

    keepMailBytes(store.fileDatabase, reading.rows)
    reading.writeBytes(store)
    reading.rows.forEach { saveMailAttachmentRow(it) }
    saveData(MailMessage.create(context, next))
    return Outcome(spent, finished = retireOlderReadings(messageId, version, components))
}

/**
 * Removes the rows of [messageId]'s readings older than [version], once this device has put the
 * current reading on the content plane; returns whether it did.
 *
 * ⚠⚠ The newer reading first: every one of its rows declares its edge (the source's too, which
 * names the bytes the older source row declared) and its bytes are uploaded. Removed before, the
 * older rows' tombstones free the older bytes while the newer ones are on this device alone, and
 * a source no row declares any more is freed with them. Not published, the older rows stay, and
 * a later run tries again.
 * ⚠ A newer reader's rows, on their way ahead of their message's row, stay too.
 */
private suspend fun SessionContext.retireOlderReadings(messageId: String, version: Int, components: MailProxyComponents): Boolean {
    val files = components.attachments?.fileDatabase ?: return true
    val rows = attachmentRows().filter { it.messageId.get() == messageId }
    val older = rows.filter { (importedReaderVersionOf(messageId, it.contentId.get()) ?: Int.MAX_VALUE) < version }
    if (older.isEmpty()) return true
    val current = rows.filter { importedReaderVersionOf(messageId, it.contentId.get()) == version }
    if (components.blockEmitterHolder?.fileContentEmitter != null) {
        publishMailContent(components, onlyMessageId = messageId, candidates = current)
        if (current.any { files.fileSize(it.publishedMarker) == null }) return false
    }
    removeAttachmentRowsExcept(messageId, keep = rows - older.toSet(), components)
    return true
}

/**
 * Whether [next] says nothing [current] does not: the same content fields, and pieces with the
 * same names, types and bytes. ⚠ A piece whose bytes are not here counts as different: written
 * again, it costs a copy, while a reading left out keeps a reader's mistake.
 */
private fun readsTheSame(
    current: MailMessageValues,
    next: MailMessageValues,
    pieces: List<MailAttachment>,
    reading: ImportedReading,
    files: FileDatabase,
): Boolean {
    if (next.copy(contentId = current.contentId, editedAtEpochMs = current.editedAtEpochMs) != current) return false
    val fresh = reading.attachments + listOfNotNull(reading.body)
    if (fresh.size != pieces.size) return false
    val byPlace = pieces.associateBy { it.kind.get() to it.values().position }
    return fresh.all { piece ->
        val old = byPlace[piece.values.kind to piece.values.position] ?: return@all false
        val was = old.values()
        was.fileName == piece.values.fileName &&
            was.mimeType == piece.values.mimeType &&
            was.inlineCid == piece.values.inlineCid &&
            was.sizeBytes == piece.values.sizeBytes &&
            files.readBytes(MailAttachment.localPathOf(was.blobId))?.get()?.contentEquals(piece.bytes) == true
    }
}

/**
 * How far the re-read has come on this device, kept in one local file: the reader version of the
 * pass, how many passes at it have run to their end, whether this one has had a failure so far,
 * the last message it reached while it is under way, and whether it is [done].
 * ⚠ Local, as the work is: each device reads what it holds.
 */
private data class RereadPass(
    val version: Int,
    val attempts: Int = 0,
    val failed: Boolean = false,
    val after: String? = null,
    val done: Boolean = false,
) {
    fun write(files: FileDatabase) {
        val line = listOf("$version", "$attempts", if (failed) "1" else "0", if (done) "done" else "open", after.orEmpty())
        files.writeRawByteArray(REREAD_PASS, line.joinToString(" ").encodeToByteArray())
    }

    companion object {
        fun read(files: FileDatabase): RereadPass {
            val parts = files.readBytes(REREAD_PASS)?.get()?.decodeToString()?.split(' ', limit = 5)
                ?: return RereadPass(0)
            if (parts.size < 5) return RereadPass(0)
            return RereadPass(
                version = parts[0].toIntOrNull() ?: 0,
                attempts = parts[1].toIntOrNull() ?: 0,
                failed = parts[2] == "1",
                done = parts[3] == "done",
                after = parts[4].ifEmpty { null },
            )
        }
    }
}

/** A pass with a failure runs again, up to this many times, before it is left as done. */
private const val MAX_PASS_ATTEMPTS = 3

/**
 * The reader version whose derived `contentId` [contentId] is, for the imported message
 * [messageId] (`importedMailContentId`), or `null` when it is none: content no reader wrote, such
 * as a draft the user edited. ⚠ Looks [MAX_READER_VERSION] versions up, far past any build.
 */
internal fun importedReaderVersionOf(messageId: String, contentId: String): Int? =
    (1..MAX_READER_VERSION).firstOrNull { importedMailContentId(messageId, it) == contentId }

private const val MAX_READER_VERSION = 64

private const val REREAD_PASS = "/.mail/reread"

/** About one large export's worth of messages, or a few hundred ordinary ones, per `SyncMail`. */
internal const val REREAD_BUDGET_BYTES: Long = 32L * 1024 * 1024
