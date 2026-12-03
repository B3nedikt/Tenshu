package org.tenshu.mail.proxy.impl

import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.common.util.toHexLower
import org.tenshu.core.entity.DataId
import org.tenshu.core.security.SyncCryptoManager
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
import org.tenshu.mail.MailSyncResult
import org.tenshu.mail.common.MailEnvelope
import org.tenshu.mail.common.MailEnvelopeAttachment
import org.tenshu.mail.common.MailRelayException
import org.tenshu.mail.common.OpenedMail
import org.tenshu.mail.common.deriveMailAddress
import org.tenshu.mail.common.openMail
import org.tenshu.mail.common.receivedAttachmentContentId
import org.tenshu.mail.common.receivedMailMessageId
import org.tenshu.mail.common.sealMail
import org.tenshu.mail.fingerprintsWithRole
import org.tenshu.mail.proxy.MailProxyComponents
import org.tenshu.mail.proxy.MailTransport

/**
 * The envelope a sent [MailMessage] travels as. The message id is the id on the wire.
 *
 * @param attachments the message's attachment rows. One with no share yet is written with a
 *   placeholder pointer of the real length, which is only good for measuring the envelope.
 */
internal fun MailMessage.toEnvelope(attachments: List<MailAttachment> = emptyList()): MailEnvelope = MailEnvelope(
    id = messageId.get(),
    thread = threadId.get(),
    to = fingerprintsWithRole(MailParty.Role.TO).distinct(),
    subject = subject.get(),
    body = body.get(),
    sentAt = sentAtEpochMs.get(),
    attachments = attachments.map {
        MailEnvelopeAttachment(
            share = it.shareId.get().ifEmpty { "A".repeat(22) },
            key = it.shareKey.get().ifEmpty { "A".repeat(43) },
            name = it.fileName.get(),
            mime = it.mimeType.get(),
            size = it.sizeBytes.get(),
            cid = it.inlineCid.get(),
            expiresAt = it.shareExpiresAtEpochMs.get().takeIf { stamp -> stamp > 0L } ?: Long.MAX_VALUE,
        )
    },
)

internal fun ExecutionContext.outboxEntries(): List<MailOutboxEntry> =
    (database.getArrayData(relationReference(MailService.Relations.OUTBOX))?.toList() ?: emptyList())
        .filterIsInstance<MailOutboxEntry>()

internal fun ExecutionContext.outboxEntryDataId(entryId: String): DataId =
    DataId.StringDataId.create(context = context, type = MailOutboxEntry.ID, keyValue = entryId)

/**
 * The send half of `SyncMail`: posts what the outbox owes
 * (`mail-private-email-service.md` §3.7).
 *
 * An entry is deleted only after the mail server has stored that copy. Anything that stops a
 * post leaves the entry as it was, so the next run tries again. ⚠ A post whose reply was lost is
 * therefore posted twice; the recipient files a message by its id, so the second copy is inert.
 *
 * ⚠⚠ **A device with no sending credential still does the part only it can do.** It posts
 * nothing, and it uploads the attachments it holds of every message still owed, so that a device
 * with a session, which may not have the bytes, can deliver. It never stops at the first entry.
 */
internal class MailOutboxFlush(
    private val executionContext: ExecutionContext,
    private val components: MailProxyComponents,
    private val transport: MailTransport,
    private val keyPair: SyncCryptoManager.KeyPair,
) {
    class Tally(var delivered: Int = 0, var failed: Int = 0, var outcome: String = MailSyncResult.Outcome.COMPLETE)

    private val attachmentTransfer = components.attachmentTransfer(executionContext, transport)

    suspend fun run(): Tally {
        val tally = Tally()
        val contacts = MailContactDirectory(executionContext)
        // Whether this device has a sending credential; asked once, at the first copy that is owed.
        var canPost: Boolean? = null

        for (entry in executionContext.outboxEntries()) {
            if (entry.state.get() != MailOutboxEntry.State.PENDING) continue
            val recipient = entry.recipientFingerprint.get()
            val message = executionContext.mailMessageById(entry.messageId.get())

            // The message was deleted before it went out, or this recipient was taken off it:
            // nothing is owed any more.
            if (message == null || recipient !in message.fingerprintsWithRole(MailParty.Role.TO)) {
                drop(entry)
                continue
            }
            // ⚠ Not sent yet. `SendMailMessage` writes its entries before it fixes the message, so
            // an entry can briefly — or after a crash, lastingly — name a draft the user may
            // still edit. Posting it would deliver a message that was never sent.
            if (message.sentAtEpochMs.get() <= 0L) continue

            val contact = contacts.byFingerprint(recipient)
            if (contact == null) {
                giveUp(entry, MailOutboxEntry.Failure.NO_CONTACT)
                tally.failed++
                continue
            }

            if (canPost == null) {
                canPost = try {
                    transport.relayClient.canPost()
                } catch (e: MailRelayException) {
                    // The credential could not be read: the account server is unreachable.
                    tally.outcome = MailSyncResult.Outcome.OFFLINE
                    return tally
                }
            }

            // ⚠ Attachments go up before the message that points at them, and whether or not this
            // device can post: the upload is the half of a delivery only a device holding the
            // bytes can do. A message whose attachments are not all on this device yet, or cannot
            // be uploaded from it now, stays owed: another of the user's devices holds the bytes,
            // or the relay refused, and the next run tries again. ⚠⚠ Never posted with a short
            // set: each recipient's copy is built here, one run or one device apart, and they
            // must all be the same.
            val attachments = executionContext.completeAttachmentsOf(message)
            val uploaded = when {
                attachments == null -> null
                attachments.isEmpty() -> emptyList()
                else -> attachmentTransfer?.ensureUploaded(attachments)
            }

            // ⚠⚠ No credential: no request. The server would answer `401` every run, for every
            // copy. The copy stays owed, to a device of this user that has a session; the loop
            // goes on, so a later message's attachments still go up.
            if (canPost == false) {
                tally.outcome = MailSyncResult.Outcome.NOT_SIGNED_IN
                continue
            }
            if (uploaded == null) continue

            val sealed = sealMail(
                crypto = transport.cryptoManager,
                envelope = message.toEnvelope(uploaded),
                senderPublicKey = keyPair.publicKey,
                recipientPublicKey = contact.publicKey,
                sharedSecret = contact.sharedSecret,
            )
            try {
                transport.relayClient.post(sealed.addressHex, sealed.sealed)
                drop(entry)
                tally.delivered++
            } catch (e: MailRelayException) {
                when (e.kind) {
                    // Retrying the rest would fail the same way.
                    MailRelayException.Kind.TRANSPORT -> {
                        tally.outcome = MailSyncResult.Outcome.OFFLINE
                        return tally
                    }

                    // ⚠ Stops here, unlike a device with no credential, and deliberately uploads
                    // nothing further. The token is the account's: a server that refuses it
                    // (lapsed plan, expired or foreign token) refuses it from every device of this
                    // user, and the share plane takes the same token. Uploading the rest would
                    // hold relay storage for messages nobody can post until the token is good
                    // again, and the run after that uploads them anyway.
                    MailRelayException.Kind.NOT_ENTITLED -> {
                        tally.outcome = MailSyncResult.Outcome.NOT_ENTITLED
                        return tally
                    }

                    // The credential went between the check and the post (signed out mid-run).
                    MailRelayException.Kind.NOT_SIGNED_IN -> {
                        canPost = false
                        tally.outcome = MailSyncResult.Outcome.NOT_SIGNED_IN
                    }

                    // This mailbox is full, or this sender is at its cap for now; other
                    // recipients' mailboxes may still take theirs.
                    MailRelayException.Kind.THROTTLED -> Unit

                    MailRelayException.Kind.TOO_LARGE -> {
                        giveUp(entry, MailOutboxEntry.Failure.TOO_LARGE)
                        tally.failed++
                    }
                }
            }
        }
        return tally
    }

    private fun drop(entry: MailOutboxEntry) {
        val dataId = executionContext.outboxEntryDataId(entry.entryId.get())
        executionContext.deleteData(dataId)
        // Another device holds this entry too, and would otherwise post the copy again.
        components.tombstoneEmitter?.emit(targetEntityId = dataId, targetEntityType = MailOutboxEntry.ID)
    }

    private fun giveUp(entry: MailOutboxEntry, failure: String) {
        executionContext.saveData(
            MailOutboxEntry.create(
                context = executionContext.context,
                messageId = entry.messageId.get(),
                recipientFingerprint = entry.recipientFingerprint.get(),
                queuedAtEpochMs = entry.queuedAtEpochMs.get(),
                state = MailOutboxEntry.State.FAILED,
                failure = failure,
            )
        )
    }
}

/**
 * The collect half of `SyncMail`: reads each contact's mailbox, keeps what is genuine, and
 * acknowledges what it has dealt with (`mail-private-email-service.md` §3.7).
 *
 * ⚠⚠ **A message is acknowledged only after its row is saved.** The server deletes on ack, so the
 * other order would lose mail to a crash in between.
 */
internal class MailCollector(
    private val executionContext: ExecutionContext,
    private val components: MailProxyComponents,
    private val transport: MailTransport,
    private val keyPair: SyncCryptoManager.KeyPair,
) {
    class Tally(
        var received: Int = 0,
        var rejected: Int = 0,
        var deferred: Int = 0,
        var outcome: String = MailSyncResult.Outcome.COMPLETE,
    )

    suspend fun run(): Tally {
        val tally = Tally()
        for (contact in MailContactDirectory(executionContext).mailable()) {
            try {
                collectFrom(contact, tally)
            } catch (e: MailRelayException) {
                // Reading and acknowledging need no credential, so whatever went wrong here is the
                // server being unreachable or unwell. Stop; the mail stays queued.
                tally.outcome = MailSyncResult.Outcome.OFFLINE
                return tally
            }
        }
        return tally
    }

    private suspend fun collectFrom(contact: MailContact, tally: Tally) {
        // The mailbox this contact posts to for this user: the contact is the sender.
        val address = deriveMailAddress(
            senderPublicKey = contact.publicKey,
            recipientPublicKey = keyPair.publicKey,
            sharedSecret = contact.sharedSecret,
        ).toHexLower()

        var after = 0L
        // Bounded, so a server that never returns an empty page cannot hold a sync cycle forever.
        repeat(MAX_PAGES_PER_CONTACT) {
            val page = transport.relayClient.list(address, after)
            if (page.isEmpty()) return
            val done = ArrayList<Long>(page.size)
            for (queued in page) {
                val opened = openMail(
                    crypto = transport.cryptoManager,
                    sealed = queued.sealed,
                    senderPublicKey = contact.publicKey,
                    myPublicKey = keyPair.publicKey,
                    myPrivateKey = keyPair.privateKey,
                    sharedSecret = contact.sharedSecret,
                )
                when (opened) {
                    is OpenedMail.Genuine -> {
                        if (store(contact, opened.envelope)) tally.received++
                        done += queued.seq
                    }

                    // Not from this contact. Deleted, so junk cannot fill the mailbox, and never
                    // stored or shown.
                    OpenedMail.NotGenuine -> {
                        tally.rejected++
                        done += queued.seq
                    }

                    // Genuine but too new for this app: left where it is for one that can read it.
                    is OpenedMail.Unsupported -> tally.deferred++
                }
            }
            transport.relayClient.ack(address, done)
            after = page.last().seq
        }
    }

    /** Saves [envelope] as an inbox row unless this device already holds it. True when it was new. */
    private fun store(contact: MailContact, envelope: MailEnvelope): Boolean {
        // ⚠⚠ The sender is the contact whose keys opened the message — never a field of it — and
        // is hashed into the key, so one contact cannot name another's row.
        val messageId = receivedMailMessageId(contact.fingerprint, envelope.id)

        // ⚠⚠ Already here: leave it exactly as it is. The server replaying a message, or this
        // device collecting one a second time, must not put a message the user has filed back in
        // the inbox. (The same message collected by *another* device is `MailMessageMerger`'s job.)
        if (executionContext.mailMessageById(messageId) != null) return false

        val now = components.nowEpochMs()
        // The sender's clock is the sender's word; a time in the future would pin the message to
        // the top of the inbox.
        val sentAt = envelope.sentAt.coerceIn(0L, now)
        val textSize = (envelope.subject.encodeToByteArray().size + envelope.body.encodeToByteArray().size).toLong()
        // ⚠⚠ Derived ids, not minted ones: two devices that collect the same message write the
        // same attachment rows and name the same bytes. And the rows before the message: a crash
        // in between leaves rows no message names yet, and the next run writes both again.
        val contentId =
            if (envelope.attachments.isEmpty()) "" else receivedAttachmentContentId(messageId, envelope.attachments)
        envelope.attachments.forEachIndexed { position, attachment ->
            executionContext.saveData(
                MailAttachment.create(
                    executionContext.context,
                    MailAttachmentValues(
                        messageId = messageId,
                        contentId = contentId,
                        position = position,
                        blobId = "$contentId-$position",
                        fileName = attachment.name,
                        mimeType = attachment.mime,
                        sizeBytes = attachment.size,
                        inlineCid = attachment.cid,
                        shareId = attachment.share,
                        shareKey = attachment.key,
                        shareExpiresAtEpochMs = attachment.expiresAt,
                    ),
                )
            )
        }
        executionContext.saveData(
            MailMessage.create(
                executionContext.context,
                MailMessageValues(
                    messageId = messageId,
                    threadId = envelope.thread.ifBlank { envelope.id },
                    origin = MailOrigin.RECEIVED,
                    // ⚠⚠ Never let a party the row cannot store reach `create`: it would throw on every sync
                    // and stall collection. `openMail` refuses such envelopes; this is the second line.
                    parties = listOf(MailParty.from(contact.fingerprint)) +
                        envelope.to.map { MailParty.to(it) }.filter { it.isWellFormed },
                    subject = envelope.subject,
                    preview = MailMessageValues.previewOf(envelope.body),
                    body = envelope.body,
                    contentId = contentId,
                    attachmentCount = envelope.attachments.size.toLong(),
                    sizeBytes = textSize + envelope.attachments.sumOf { it.size },
                    security = MailSecurity.CONTACT_SEALED,
                    editedAtEpochMs = sentAt,
                    sentAtEpochMs = sentAt,
                    receivedAtEpochMs = now,
                    folder = MailFolder.INBOX,
                    read = false,
                    // Every register stamp stays `0`: the user has not touched it. Any state they
                    // set later, on any device, outranks this one.
                ),
            )
        )
        return true
    }

    private companion object {
        const val MAX_PAGES_PER_CONTACT = 16
    }
}

/** The transfer for this run, or `null` on a host with no file store or no share plane configured. */
internal fun MailProxyComponents.attachmentTransfer(
    executionContext: ExecutionContext,
    transport: MailTransport,
): MailAttachmentTransfer? {
    val store = attachments ?: return null
    val transit = store.transit ?: return null
    return MailAttachmentTransfer(executionContext, store, transit, transport.cryptoManager, nowEpochMs)
}
