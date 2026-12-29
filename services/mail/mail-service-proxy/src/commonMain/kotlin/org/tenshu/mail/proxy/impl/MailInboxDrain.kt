package org.tenshu.mail.proxy.impl

import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailInboxKey
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.MailSyncResult
import org.tenshu.mail.common.InboxHeader
import org.tenshu.mail.common.MailInboxReader
import org.tenshu.mail.common.MailRelayException
import org.tenshu.mail.common.OpenedInboxHeader
import org.tenshu.mail.common.deliveredMailMessageId
import org.tenshu.mail.common.dmarcResultFor
import org.tenshu.mail.common.internetThreadId
import org.tenshu.mail.common.openInboxChunks
import org.tenshu.mail.common.openInboxHeader
import org.tenshu.mail.isSource
import org.tenshu.mail.mime.MailMime
import org.tenshu.mail.mime.MailMimeMessage
import org.tenshu.mail.proxy.MailProxyComponents
import org.tenshu.mail.proxy.MailTransport
import org.tenshu.sync.common.ContentResolvability
import org.tenshu.sync.common.FileContentSyncEmitter

/**
 * Drains the user's internet inbox (`docs/proposals/mail-private-email-service.md` §3.10
 * *Draining*): for each header queued under one of the user's inbox ids, open it with the inbox
 * key its id names, fetch and check the chunks, write the message through the import's receive
 * path ([keepInternetMessage]), and only then ack.
 *
 * | A header that | Is | And on the server |
 * |---|---|---|
 * | opens, chunks whole | written | acked once its bytes left the device |
 * | opens, already held | left as it is | acked once its bytes left the device |
 * | no key here opens | counted `held` | kept, for a device that has the key |
 * | opens, a newer format | counted `deferred` | kept, for an app that reads it |
 * | opens, chunks missing or a wrong hash | counted `held` | kept until it expires |
 *
 * ⚠⚠ Keyed by the edge's delivery id ([deliveredMailMessageId]), never the `Message-ID`: two
 * devices draining at once write the same rows, and a header queued again changes nothing.
 * ⚠⚠ Acked only after the row is saved **and** its pieces are on the content plane ([ackOwed],
 * run after `publishMailContent`): the server deletes on ack, and for internet mail it holds the
 * only other copy. Handed to the uploader is not enough, it waits for Wi-Fi: the relay is asked. A message
 * whose writer is gone before its pieces were there is filled in from the inbox by another device ([fillIn]).
 * Until then a marker on this device says the message was written, so a header
 * listed again is never written a second time, even after the user deleted the row.
 * ⚠ A header held after its chunks were fetched is not fetched again for a while ([HeldBackoff]):
 * one bad 25 MiB message would otherwise be downloaded on every poll until it expires.
 */
internal class MailInboxDrain(
    private val sessionContext: SessionContext,
    private val components: MailProxyComponents,
    private val transport: MailTransport,
) {
    class Tally(
        var received: Int = 0,
        var held: Int = 0,
        var deferred: Int = 0,
        var outcome: String = MailSyncResult.Outcome.COMPLETE,
        /** Written here, or already here: acked by [ackOwed] once their bytes left the device. */
        val owed: MutableList<Owed> = ArrayList(),
    )

    /** One queued header whose message this device holds: [seq] in [inboxId], the row [messageId]. */
    class Owed(val inboxId: String, val seq: Long, val messageId: String)

    private val backoff: HeldBackoff? = components.syncGate?.heldDeliveries
    private val unconfirmed: HeldBackoff? = components.syncGate?.unconfirmedDeliveries

    suspend fun run(): Tally {
        val tally = Tally()
        val reader = transport.inboxReader ?: return tally
        if (components.attachments == null) return tally
        val keys = sessionContext.mailInboxKeys()
        if (keys.isEmpty()) return tally
        val privateKeys = keys.associate { it.keyId.get() to it.privateKey.get() }
        for (inboxId in MailInboxKey.inboxIdsOf(keys)) {
            try {
                drain(reader, inboxId, privateKeys, tally)
            } catch (e: MailRelayException) {
                // Reading and acking need no credential: the server is unreachable or unwell. What
                // was not acked stays queued for the next run.
                tally.outcome = MailSyncResult.Outcome.OFFLINE
                return tally
            }
        }
        return tally
    }

    private suspend fun drain(reader: MailInboxReader, inboxId: String, privateKeys: Map<String, ByteArray>, tally: Tally) {
        var after = 0L
        // Bounded, so a server that never returns an empty page cannot hold a sync cycle forever.
        repeat(MAX_PAGES_PER_INBOX) {
            val page = reader.list(inboxId, after)
            if (page.isEmpty()) return
            for (queued in page) {
                when (val opened = openInboxHeader(transport.cryptoManager, queued.header, inboxId, privateKeys::get)) {
                    is OpenedInboxHeader.Opened -> {
                        val header = opened.header
                        val messageId = deliveredMailMessageId(header.deliveryId)
                        // ⚠⚠ Already here, or written here and deleted since: left exactly as the
                        // user left it, and acked.
                        val held = sessionContext.mailMessageById(messageId)
                        if (held != null || wasWritten(messageId)) {
                            held?.let { fillIn(it, header) { rawOf(reader, inboxId, queued, header) } }
                            tally.owed += Owed(inboxId, queued.seq, messageId)
                            continue
                        }
                        if (backoff?.skip(header.deliveryId) == true) {
                            tally.held++
                            continue
                        }
                        val raw = rawOf(reader, inboxId, queued, header)
                        if (raw == null || !store(messageId, header, raw)) {
                            backoff?.held(header.deliveryId)
                            tally.held++
                            continue
                        }
                        backoff?.forget(header.deliveryId)
                        tally.received++
                        tally.owed += Owed(inboxId, queued.seq, messageId)
                    }

                    is OpenedInboxHeader.NoKey, OpenedInboxHeader.Unreadable -> tally.held++
                    OpenedInboxHeader.Newer -> tally.deferred++
                }
            }
            after = page.last().seq
        }
    }

    /** The message's bytes, or `null` when a chunk is missing or is not what [header] says. */
    private suspend fun rawOf(reader: MailInboxReader, inboxId: String, queued: MailInboxReader.QueuedHeader, header: InboxHeader): ByteArray? {
        if (queued.chunkCount != header.chunks) return null
        return openInboxChunks(transport.cryptoManager, header, (0 until header.chunks).map { reader.chunk(inboxId, queued.seq, it) })
    }

    /**
     * Puts the pieces of [message] on this device when no other one will publish them: its row came from a device that
     * was lost, reset or signed out before its upload. ⚠ After a while only, as that device is normally about to.
     */
    private suspend fun fillIn(message: MailMessage, header: InboxHeader, raw: suspend () -> ByteArray?) {
        val store = components.attachments ?: return
        val emitter = components.blockEmitterHolder?.fileContentEmitter ?: return
        if (components.nowEpochMs() - header.arrivedAt < WRITER_PUBLISHES_MS) return
        val messageId = message.messageId.get()
        // ⚠ A newer reader's version names pieces this one cannot make: a device with that version has to do it.
        val readBy = importedReaderVersionOf(messageId, message.contentId.get()) ?: return
        if (readBy > components.readerVersion) return
        val pieces = piecesByMessage()[messageId].orEmpty().filter { it.contentId.get() == message.contentId.get() }
        val missing = pieces.filter { store.fileDatabase.fileSize(MailAttachment.localPathOf(it.blobId.get())) != it.sizeBytes.get() }
        if (missing.isEmpty() || backoff?.skip(header.deliveryId) == true) return
        val isLost = missing.any {
            emitter.contentResolvability(sessionContext.mailAttachmentDataId(it.attachmentId.get()), it.blobId.get()) == ContentResolvability.ABSENT
        }
        val bytes = if (isLost) raw() else null
        val (mime, reading) = bytes?.let { readingOf(messageId, it) } ?: run {
            backoff?.held(header.deliveryId)
            return
        }
        if (reading.contentId == message.contentId.get()) {
            sessionContext.keepInternetMessage(store, bytes, reading)
        } else {
            // An older reader's: every version names the same source, so with that one here this reader can read it again.
            val source = pieces.firstOrNull { it.isSource } ?: return
            store.fileDatabase.writeRawByteArray(MailAttachment.localPathOf(source.blobId.get()), bytes)
            sessionContext.rereadOne(messageId, pieces, components.readerVersion, components, isDatedAlike = message.sentAtEpochMs.get() == sentAtOf(mime, header))
            // ⚠⚠ Not read again, its pieces stay missing, and the next run would fetch all of it once more.
            if (sessionContext.mailMessageById(messageId)?.contentId?.get() != reading.contentId) {
                backoff?.held(header.deliveryId)
                return
            }
        }
        backoff?.forget(header.deliveryId)
    }

    /**
     * The message's own date, but never after the edge took it: a future date would pin it to
     * the top. ⚠ From the header and the bytes alone, so two devices write the same row.
     */
    private fun sentAtOf(mime: MailMimeMessage, header: InboxHeader): Long =
        (mime.dateEpochMs ?: header.arrivedAt).coerceIn(1L, maxOf(1L, header.arrivedAt))

    /** ⚠ One read of every piece row of the mailbox for a whole run, not one for each message. Read again for the ack, after what the run wrote. */
    private var pieceRows: Map<String, List<MailAttachment>>? = null

    private fun piecesByMessage(): Map<String, List<MailAttachment>> =
        pieceRows ?: sessionContext.attachmentRows().groupBy { it.messageId.get() }.also { pieceRows = it }

    /**
     * Acks every header of [tally] whose message's pieces are on the content plane, or whose row
     * is gone; the rest stay queued for the next run. ⚠⚠ After `publishMailContent`. A runtime
     * with no content plane acks once the row is saved: there is nowhere further for it to go.
     */
    suspend fun ackOwed(tally: Tally) {
        val reader = transport.inboxReader ?: return
        if (tally.owed.isEmpty()) return
        val files = components.attachments?.fileDatabase ?: return
        val emitter = components.blockEmitterHolder?.fileContentEmitter
        pieceRows = null
        val ready = tally.owed.filter { owed ->
            if (emitter == null) return@filter true
            val message = sessionContext.mailMessageById(owed.messageId) ?: return@filter true
            val isOurs = wasWritten(owed.messageId)
            // ⚠ The relay is not asked with every run for days about what another device has still to upload.
            if (!isOurs && unconfirmed?.skip(owed.messageId) == true) return@filter false
            val pieces = piecesByMessage()[owed.messageId].orEmpty().filter { it.contentId.get() == message.contentId.get() }
            // ⚠⚠ A row that came without its pieces' rows names nothing yet. The source piece is always among them.
            // ⚠ Each piece is asked for, not only up to the first that is missing: all of them have to be handed over again.
            val isThere = pieces.any { it.isSource } && pieces.count { !emitter.isOnTheRelay(it, files) } == 0
            if (isThere) unconfirmed?.forget(owed.messageId) else if (!isOurs) unconfirmed?.held(owed.messageId)
            isThere
        }
        try {
            for ((inboxId, owed) in ready.groupBy { it.inboxId }) {
                reader.ack(inboxId, owed.map { it.seq })
                for (it in owed) files.deleteFile(writtenMarkerOf(it.messageId))
            }
        } catch (e: MailRelayException) {
            // Still queued, and still marked as written here: the next run acks them.
            tally.outcome = MailSyncResult.Outcome.OFFLINE
        }
    }

    private suspend fun FileContentSyncEmitter.isOnTheRelay(piece: MailAttachment, files: FileDatabase): Boolean {
        // Waits here to go, so it is not there: no need to ask.
        if (hasQueuedContentAt(MailAttachment.localPathOf(piece.blobId.get()))) return false
        val state = contentResolvability(sessionContext.mailAttachmentDataId(piece.attachmentId.get()), piece.blobId.get())
        // ⚠ Handed over once, neither there nor waiting to go: the next run hands it over again.
        if (state == ContentResolvability.ABSENT) files.deleteFile(piece.publishedMarker)
        return state == ContentResolvability.RESOLVABLE
    }

    private fun wasWritten(messageId: String): Boolean =
        components.attachments?.fileDatabase?.fileSize(writtenMarkerOf(messageId)) != null

    /**
     * Writes the message [raw] as the row [messageId]. False when the import's receive path would
     * refuse it too (more attachments than a message may hold): kept on the server, counted held.
     */
    private suspend fun store(messageId: String, header: InboxHeader, raw: ByteArray): Boolean {
        val store = components.attachments ?: return false
        val (mime, reading) = readingOf(messageId, raw) ?: return false
        sessionContext.keepInternetMessage(store, raw, reading)
        val folder = if (header.spam) MailFolder.SPAM else MailFolder.INBOX
        val values = reading.applyTo(
            MailMessageValues(
                messageId = messageId,
                threadId = internetThreadId(mime) ?: messageId,
                origin = MailOrigin.RECEIVED,
                identity = header.rcptTo.lowercase(),
                spamReason = if (header.spam) MailSecurity.spamReasonOf(header.spamScore) else "",
                sentAtEpochMs = sentAtOf(mime, header),
                receivedAtEpochMs = header.arrivedAt,
                folder = folder,
                // Never unread in Spam, as in Trash (D14).
                read = folder == MailFolder.SPAM,
            ),
        )
        // ⚠⚠ The DMARC pass counts only for the sender this row shows: the stored party, not the header's first
        // address, which the row leaves out when it cannot hold it.
        val security = MailSecurity.ofEdge(spf = header.spf, dkim = header.dkim, dmarc = header.dmarcResultFor(values.shownSender), arc = header.arc)
        sessionContext.saveData(MailMessage.create(sessionContext.context, values.copy(security = security)))
        // ⚠⚠ After the row, never before: a marker with no row would be acked as written.
        store.fileDatabase.writeRawByteArray(writtenMarkerOf(messageId), WRITTEN)
        return true
    }

    private fun readingOf(messageId: String, raw: ByteArray): Pair<MailMimeMessage, ImportedReading>? {
        if (raw.size > MailMime.MAX_BYTES) return null
        // ⚠⚠ Without `X-GM-THRID`: in a delivered message it is the sender's header, and would let
        // anyone place a message in any of the user's Gmail-imported threads.
        val mime = MailMime.read(raw).copy(gmailThreadId = null)
        return ImportedReading.of(mime, raw.size.toLong(), messageId, components.readerVersion)?.let { mime to it }
    }

    private companion object {
        /**
         * How long the device that wrote a message has to upload its pieces before another one does it. ⚠ A phone can be on
         * mobile data all day, and what two devices upload is stored twice until the relay collects it.
         */
        const val WRITER_PUBLISHES_MS = 24 * 60 * 60 * 1000L

        const val MAX_PAGES_PER_INBOX = 16
        val WRITTEN = byteArrayOf(1)

        /** Present from the write until the ack: this device wrote the delivered message [messageId]. */
        fun writtenMarkerOf(messageId: String): String = "/.mail/inbox-written/$messageId"
    }
}

/**
 * Which deliveries not to fetch, or not to ask the relay about, again yet: after each try in vain one is skipped for twice as many runs as before, up to [MAX_SKIPS]. ⚠ In memory, one per
 * runtime ([org.tenshu.mail.proxy.MailSyncGate]); used under its exchange lock, so unlocked.
 */
internal class HeldBackoff {
    private class Entry(var skipsLeft: Int, var nextSkips: Int)

    private val entries = LinkedHashMap<String, Entry>()

    /** True when [deliveryId] is to be counted held without fetching its chunks this run. */
    fun skip(deliveryId: String): Boolean {
        val entry = entries[deliveryId] ?: return false
        if (entry.skipsLeft == 0) return false
        entry.skipsLeft--
        return true
    }

    /** [deliveryId] was fetched and held: skip it for the next runs. */
    fun held(deliveryId: String) {
        val entry = entries.getOrPut(deliveryId) { Entry(0, 1) }
        entry.skipsLeft = entry.nextSkips
        entry.nextSkips = minOf(entry.nextSkips * 2, MAX_SKIPS)
        while (entries.size > MAX_ENTRIES) entries.remove(entries.keys.first())
    }

    fun forget(deliveryId: String) {
        entries.remove(deliveryId)
    }

    private companion object {
        /** About an hour and a half at the 60 to 90 s poll. */
        const val MAX_SKIPS = 64

        /** An inbox holds at most 1000 messages. */
        const val MAX_ENTRIES = 1000
    }
}
