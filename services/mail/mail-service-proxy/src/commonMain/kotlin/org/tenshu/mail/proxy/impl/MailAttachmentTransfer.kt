package org.tenshu.mail.proxy.impl

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailSyncResult
import org.tenshu.mail.proxy.MailAttachmentStore
import org.tenshu.mail.proxy.MailAttachmentTransit
import org.tenshu.mail.values
import org.tenshu.sync.common.FetchedShare
import org.tenshu.sync.common.ShareMeta
import org.tenshu.sync.common.fetchShare
import org.tenshu.sync.common.shareChunkCountFor
import org.tenshu.sync.common.uploadShareBytes

/**
 * Moves attachment bytes over the relay's share plane
 * (`docs/proposals/mail-private-email-service.md` §3.8): [ensureUploaded] before a message is
 * posted, [fetchPending] after mail is collected.
 *
 * ⚠⚠ **The share is transit, not storage.** A device that holds an attachment row and not its
 * bytes fetches them and keeps its own copy; nothing ever reads an attachment from the share
 * to show it.
 */
@OptIn(ExperimentalEncodingApi::class)
internal class MailAttachmentTransfer(
    private val sessionContext: SessionContext,
    private val store: MailAttachmentStore,
    private val transit: MailAttachmentTransit,
    private val crypto: SyncCryptoManager,
    private val nowEpochMs: () -> Long,
) {
    class Tally(var fetched: Int = 0, var outcome: String = MailSyncResult.Outcome.COMPLETE)

    /**
     * Make sure every one of [attachments] has a live transit share, uploading from this device's
     * copy where it has none, the old one is about to expire, or it was reported gone.
     *
     * @return the rows with their share pointers, or `null` if that is not possible **from this
     *   device now**: it does not hold the whole file (another of the user's devices does), an
     *   upload failed, or the attachment was removed meanwhile. The caller leaves the message owed
     *   and tries again next run.
     */
    suspend fun ensureUploaded(attachments: List<MailAttachment>): List<MailAttachment>? {
        val ready = ArrayList<MailAttachment>(attachments.size)
        for (row in attachments) {
            val now = nowEpochMs()
            if (row.shareId.get().isNotEmpty() && !row.unavailable.get() &&
                row.shareExpiresAtEpochMs.get() > now + REUSE_MARGIN_MS
            ) {
                ready += row
                continue
            }
            // This device's copy, else pulled from the content plane: the device that attached
            // the file need not be the one that sends.
            // ⚠⚠ The whole file or nothing. The message tells every recipient the row's size; a
            // file cut short by a crash or a full disk would upload as a share of another size,
            // and every recipient would refuse it for good.
            val bytes = sessionContext.pieceBytes(row, store.fileDatabase) ?: return null

            val shareId = Base64.UrlSafe.encode(store.newSecret(SHARE_ID_BYTES)).trimEnd('=')
            val key = store.newSecret(SHARE_KEY_BYTES)
            val expiresAt = now + MailAttachment.TRANSIT_MS
            val failure = uploadShareBytes(
                crypto = crypto,
                relay = transit.relay,
                shareId = shareId,
                kShare = key,
                meta = ShareMeta(row.fileName.get(), row.mimeType.get(), bytes.size.toLong()),
                bytes = bytes,
                expiresAtMillis = expiresAt,
            )
            // ⚠ The upload suspended: the row may have been removed, or changed, meanwhile. Saving
            // the snapshot taken before it would bring a deleted row back past its tombstone.
            val current = currentRow(row)
            if (failure != null || current == null) {
                // Nothing will ever point at this share: take it back rather than leave it to
                // hold relay storage until it expires.
                transit.relay.deleteShare(shareId)
                return null
            }
            val uploaded = sessionContext.saveMailAttachmentRow(
                current.values().copy(
                    shareId = shareId,
                    shareKey = Base64.UrlSafe.encode(key).trimEnd('='),
                    shareExpiresAtEpochMs = expiresAt,
                    unavailable = false,
                ),
            )
            ready += uploaded
        }
        return ready
    }

    /**
     * Fetch the bytes of every piece this device holds a row for and not the whole file, up to
     * [MAX_FETCH_BYTES_PER_RUN], and keep them here. ⚠ Eager, inside the transit window, so the
     * bytes are re-homed into the realm (`publishMailContent`) before the share expires.
     *
     *  - A share that is **gone**, or serves bytes that do not open under its key or are not the
     *    size the message declared, marks the row [MailAttachment.unavailable]: the transit copy is
     *    gone. A device of the user that already re-homed the bytes still serves them through the
     *    content plane. ⚠ The relay
     *    decides what is gone, never this device's clock: `unavailable` syncs to every device,
     *    and a clock a month fast must not write off attachments that are still there.
     *  - A share the relay **answers with an error** for is left for the next run, and the run
     *    goes on: one share that always errors must not starve the rest.
     *  - An **unreachable** relay ends the run.
     */
    suspend fun fetchPending(): Tally {
        val tally = Tally()
        var budget = MAX_FETCH_BYTES_PER_RUN
        for (row in sessionContext.attachmentRows()) {
            if (row.shareId.get().isEmpty() || row.unavailable.get()) continue
            val path = MailAttachment.localPathOf(row.blobId.get())
            val size = row.sizeBytes.get()
            // ⚠ "Here" means the whole file. One of another size is a write that was cut short,
            // and is fetched again over it.
            if (store.fileDatabase.fileSize(path) == size) continue
            if (size > budget) continue
            val key = try {
                val encoded = row.shareKey.get()
                Base64.UrlSafe.decode(encoded + "=".repeat((4 - encoded.length % 4) % 4))
            } catch (e: IllegalArgumentException) {
                markUnavailable(row)
                continue
            }
            val fetched = fetchShare(
                crypto = crypto,
                reader = transit.reader,
                shareId = row.shareId.get(),
                kShare = key,
                maxBytes = size,
                // Exactly as many chunks as a file of this size is uploaded in.
                maxChunks = shareChunkCountFor(size),
            )
            when (fetched) {
                is FetchedShare.Ok -> when {
                    // ⚠ The size the message declared, not the size the share claims: the two
                    // are written by the same sender, and a mismatch is not something to store.
                    fetched.bytes.size.toLong() != size -> markUnavailable(row)
                    // Removed while it was being fetched: nothing names these bytes any more.
                    currentRow(row) == null -> Unit
                    else -> {
                        store.fileDatabase.writeRawByteArray(path, fetched.bytes)
                        budget -= size
                        tally.fetched++
                    }
                }

                FetchedShare.Gone, FetchedShare.Corrupt -> markUnavailable(row)

                FetchedShare.Failed -> Unit

                FetchedShare.Unreachable -> {
                    tally.outcome = MailSyncResult.Outcome.OFFLINE
                    return tally
                }
            }
        }
        return tally
    }

    /** [row] as the store holds it now, or `null` if it has been removed. */
    private fun currentRow(row: MailAttachment): MailAttachment? =
        sessionContext.database.getData(sessionContext.mailAttachmentDataId(row.attachmentId.get())) as? MailAttachment

    /** ⚠ On the row as it is now; a row removed while its share was being read stays removed. */
    private fun markUnavailable(row: MailAttachment) {
        val current = currentRow(row) ?: return
        sessionContext.saveMailAttachmentRow(current.values().copy(unavailable = true))
    }

    private companion object {
        const val SHARE_ID_BYTES = 16
        const val SHARE_KEY_BYTES = 32

        /** A share with less than this left is not handed to another recipient: it is uploaded again. */
        const val REUSE_MARGIN_MS: Long = 24L * 60 * 60 * 1000

        /** Two full messages' worth: bounds what one sync run downloads and holds. */
        const val MAX_FETCH_BYTES_PER_RUN: Long = 2 * MailAttachment.MAX_BYTES_PER_MESSAGE
    }
}
