package org.tenshu.mail.proxy.impl

import org.tenshu.core.Data
import org.tenshu.core.common.proxy.DataObserver
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.ObserverPhase
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.entity.DataId
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailAttachmentValues
import org.tenshu.mail.MailOutboxEntry
import org.tenshu.mail.proxy.MailProxyComponents

/**
 * The local files of mail pieces whose rows were removed on this device
 * (`mail-private-email-service.md` §3.8, *Bytes of removed pieces*).
 *
 * A piece row goes in many ways: deleted here, or by another device's tombstone, superseded, or
 * read again. Only some of those ways run code of ours that knows the row's file, and a tombstone
 * runs none, so the file of a row another device removed stayed for ever. Every removal now notes
 * the row's file and its published marker here, and [sweepRemovedMailBytes] deletes those no
 * stored row names any more.
 *
 * ⚠⚠ Never deleted where the row goes: another row may name the same bytes (a draft's copy keeps the
 * `blobId`, two readings share their source, a re-import writes the same derived ids), and may still
 * be on its way. The sweep asks the store at the time it runs. ⚠⚠ Nor while the message is still
 * owed to a recipient: a row the outbox misses may come back, and the delivery needs its bytes.
 *
 * ⚠ A device-local file, never a synced row: which files one device holds is nobody else's business.
 * Each line is `b`, the `blobId` and the `messageId`, or `a` and the `attachmentId`, separated by
 * tabs; a line that does not read so is dropped, which costs disk, never mail.
 */
internal const val REMOVED_MAIL_BYTES = "/.mail/removed"

/** Read and write [REMOVED_MAIL_BYTES]. Callers hold the store's lock (`database.transaction`). */
internal class RemovedMailBytes(private val files: FileDatabase) {

    fun read(): Set<String> =
        files.readBytes(REMOVED_MAIL_BYTES)?.get()?.decodeToString()
            ?.lineSequence()?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
            .orEmpty()

    fun write(entries: Set<String>) {
        if (entries.isEmpty()) {
            files.deleteFile(REMOVED_MAIL_BYTES)
        } else {
            files.writeRawByteArray(REMOVED_MAIL_BYTES, entries.sorted().joinToString("") { "$it\n" }.encodeToByteArray())
        }
    }

    /**
     * Appends [entries], repeats and all: [read] gives a set. ⚠ An append, not a rewrite, because it
     * runs in every removal's lock, and a burst of tombstones (a folder deleted for good elsewhere)
     * would otherwise rewrite the whole list once per piece.
     */
    fun add(entries: Collection<String>) {
        if (entries.isEmpty()) return
        files.writeBytesRange(REMOVED_MAIL_BYTES, files.fileSize(REMOVED_MAIL_BYTES) ?: 0L, entries.joinToString("") { "$it\n" }.encodeToByteArray())
    }

    fun remove(entries: Collection<String>) {
        val current = read()
        if (entries.any { it in current }) write(current - entries.toSet())
    }

    companion object {
        fun blob(blobId: String, messageId: String): String = "b\t$blobId\t$messageId"
        fun row(attachmentId: String): String = "a\t$attachmentId"

        /** The `blobId` of a [blob] entry, else `null`. */
        fun blobOf(entry: String): String? = entry.split('\t').takeIf { it.size == 3 && it[0] == "b" }?.get(1)
    }
}

/**
 * Notes every mail piece row this store removes, by any path: an operation here, a cascade, or
 * another device's tombstone, which has no operation of ours to hook.
 *
 * ⚠ Runs inside the delete's fanout, where a throw would fail the delete or the sync tick, so the
 * note is best-effort: a lost one costs disk, never mail.
 */
internal class RemovedMailBytesRecorder(
    private val sessionContext: SessionContext,
    private val files: () -> FileDatabase?,
) : DataObserver {

    override fun beforeDataDeleted(dataId: DataId, origin: WriteOrigin) {
        val id = dataId as? DataId.StringDataId ?: return
        if (id.type.get() != MailAttachment.ID) return
        val store = files() ?: return
        val row = sessionContext.database.getData(dataId) as? MailAttachment ?: return
        val entries = listOfNotNull(
            row.blobId.get().takeIf { it.isNotEmpty() }?.let { RemovedMailBytes.blob(it, row.messageId.get()) },
            RemovedMailBytes.row(row.attachmentId.get()),
        )
        runCatching { sessionContext.database.transaction { RemovedMailBytes(store).add(entries) } }
            .onFailure { println("MailBytesSweep -> could not note ${row.attachmentId.get()}: $it") }
    }

    override fun onDataSaved(data: Data, origin: WriteOrigin) = Unit

    override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) = Unit
}

/**
 * Installs the [RemovedMailBytesRecorder], once per proxy, store-wide: a row removed through any
 * session, the proxy caller or ingest is noted once. [files] is read at each removal, since the
 * web runtime's file store hydrates after init; `null` = no file store, nothing to note.
 */
internal fun SessionContext.installRemovedMailBytesRecorder(files: () -> FileDatabase?) {
    val store = proxy
    store.observerRegistry.addIfAbsent(
        phase = ObserverPhase.POLICY,
        present = { it is RemovedMailBytesRecorder },
        create = { RemovedMailBytesRecorder(store.caller, files) },
    )
}

/**
 * Takes [rows] off the list before a write names them again: an import or a re-read writes derived
 * ids, which a removed row may have named. ⚠⚠ Before the bytes are written, in the store's lock, so
 * a sweep either ran before (and the write puts the file back) or finds them off the list.
 *
 * ⚠⚠ A row removed since its edge was declared loses its published marker here: the removal freed
 * the edge, and with the marker the row written again would never declare it.
 */
internal fun SessionContext.keepMailBytes(files: FileDatabase, rows: Collection<MailAttachmentValues>) {
    val blobs = rows.mapTo(mutableSetOf()) { it.blobId }
    val removedRows = rows.mapTo(mutableSetOf()) { RemovedMailBytes.row(MailAttachment.idFor(it)) }
    database.transaction {
        val list = RemovedMailBytes(files)
        val settled = list.read().filter { RemovedMailBytes.blobOf(it) in blobs || it in removedRows }
        for (entry in settled) {
            if (entry in removedRows) files.deleteFile(publishedMarkerOf(entry.substringAfter('\t')))
        }
        list.remove(settled)
    }
}

/**
 * Deletes the noted files that no stored piece row names, and the published markers of rows that
 * are gone; returns how many files went. Part of every `SyncMail`.
 *
 * ⚠⚠ The decide-and-delete is one `database.transaction`, so no row lands between "nothing names
 * it" and the delete. ⚠ Kept for a later run: a file the content plane still has an upload queued
 * from, one noted after the queue was asked, and one of a message the outbox still owes.
 */
internal suspend fun SessionContext.sweepRemovedMailBytes(components: MailProxyComponents): Int {
    val files = components.attachments?.fileDatabase ?: return 0
    val list = RemovedMailBytes(files)
    val pending = database.transaction { list.read() }
    if (pending.isEmpty()) return 0
    val emitter = components.blockEmitterHolder?.fileContentEmitter
    val queued = pending.filterTo(mutableSetOf()) { entry ->
        val blobId = RemovedMailBytes.blobOf(entry) ?: return@filterTo false
        emitter?.hasQueuedContentAt(MailAttachment.localPathOf(blobId)) == true
    }
    return database.transaction {
        val rows = attachmentRows()
        val namedBlobs = rows.mapTo(mutableSetOf()) { it.blobId.get() }
        val heldRows = rows.mapTo(mutableSetOf()) { it.attachmentId.get() }
        val owed = outboxEntries().filter { it.state.get() == MailOutboxEntry.State.PENDING }.mapTo(mutableSetOf()) { it.messageId.get() }
        var deleted = 0
        val keep = mutableSetOf<String>()
        for (entry in list.read()) {
            val parts = entry.split('\t')
            when {
                entry !in pending || entry in queued -> keep += entry
                parts.size == 3 && parts[0] == "b" -> when {
                    // Named again: off the list. A later removal notes it afresh.
                    parts[1] in namedBlobs -> Unit
                    parts[2] in owed -> keep += entry
                    else -> {
                        if (files.fileSize(MailAttachment.localPathOf(parts[1])) != null) deleted++
                        files.deleteFile(MailAttachment.localPathOf(parts[1]))
                    }
                }
                parts.size == 2 && parts[0] == "a" -> if (parts[1] !in heldRows) files.deleteFile(publishedMarkerOf(parts[1]))
                // Unreadable: dropped.
                else -> Unit
            }
        }
        list.write(keep)
        deleted
    }
}
