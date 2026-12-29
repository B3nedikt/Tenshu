package org.tenshu.mail.proxy.impl

import kotlin.coroutines.cancellation.CancellationException
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.mail.MailAccount
import org.tenshu.mail.MailBodyFormat
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailHtml
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailOutboxEntry
import org.tenshu.mail.MailParty
import org.tenshu.mail.parties
import org.tenshu.mail.proxy.MailProxyComponents
import org.tenshu.mail.proxy.imap.ImapClient
import org.tenshu.mail.proxy.imap.ImapException
import org.tenshu.mail.proxy.imap.ImapSecurity
import org.tenshu.mail.proxy.smtp.MailMimeWriter
import org.tenshu.mail.proxy.smtp.MimeAddress
import org.tenshu.mail.proxy.smtp.MimeAttachment
import org.tenshu.mail.proxy.smtp.MimeOutgoing
import org.tenshu.mail.proxy.smtp.SmtpClient
import org.tenshu.mail.proxy.smtp.SmtpException

/**
 * Sends the mail the outbox owes from one account, on the device holding its login
 * (`mail-private-email-service.md` §3.11 *Sending from an account*). Run by the mirror after Mail's
 * changes and before any mailbox is read.
 *
 * Per message, oldest first: the whole message is built here from its row and pieces, handed to the
 * account's SMTP server, and noted in the account's state ([MailAccountState.awaited]) **before**
 * its outbox entry goes. On a server other than Gmail a copy then goes into the Sent mailbox, as
 * mail programs do; Gmail keeps its own. When the mirror reads that copy, it joins the sent row
 * by its `Message-ID` rather than becoming a second one.
 *
 * | What happens | The entry |
 * |---|---|
 * | The server took it | deleted |
 * | It was taken before, and the run stopped before the entry went | deleted, not sent again |
 * | A piece is not on this device yet | kept |
 * | The server refused it for good (`5xx`) | `FAILED`, `refused` or `too-large` |
 * | A refusal for now (`4xx`), or the session broke before the message was handed over | kept; after [MAX_TRIES], `FAILED`, `gave-up` |
 * | The session broke after the message was handed over, before the server answered | `FAILED`, `unknown`: never sent again on its own |
 * | The login was refused, or the server not reached | kept: every message would fail the same way |
 * | The message was deleted before it went | deleted: deleting before delivery unsends |
 */
internal class MailAccountSender(
    private val sessionContext: SessionContext,
    private val components: MailProxyComponents,
    private val failures: MutableMap<String, Int>,
) {
    class Outcome(var sent: Int = 0, var failed: Int = 0)

    suspend fun send(
        imap: ImapClient,
        account: MailAccount,
        password: String,
        connect: suspend (MailAccount.Sending) -> SmtpClient,
        mirrored: Map<String, String>,
        gmail: Boolean,
        state: MailAccountState,
        saveState: () -> Unit,
    ): Outcome {
        val outcome = Outcome()
        forgetOldAwaited(state)
        val accountId = account.accountId.get()
        val owed = sessionContext.outboxEntries()
            .filter { it.state.get() == MailOutboxEntry.State.PENDING && MailOutboxEntry.accountIdOf(it.recipientFingerprint.get()) == accountId }
            .sortedWith(compareBy({ it.queuedAtEpochMs.get() }, { it.entryId.get() }))
        if (owed.isEmpty()) return outcome
        val files = components.attachments?.fileDatabase ?: return outcome
        val sending = account.sending
        var smtp: SmtpClient? = null
        try {
            for (entry in owed) {
                val message = sessionContext.mailMessageById(entry.messageId.get())
                if (message == null) {
                    drop(entry)
                    continue
                }
                // Not fixed yet: `SendMailMessage` writes its entry before the message.
                if (message.sentAtEpochMs.get() <= 0L) continue
                // ⚠⚠ Sent already, by an earlier run that stopped before the entry went. (An outcome
                // not known is a failed entry, never pending, so it never reaches here.)
                if (state.awaitedFor(message.messageId.get()) != null) {
                    drop(entry)
                    continue
                }
                if (sending == null) {
                    giveUp(entry, MailOutboxEntry.Failure.NO_ACCOUNT)
                    outcome.failed++
                    continue
                }
                val built = build(message, account, files) ?: continue
                val key = "send:${entry.entryId.get()}"
                // ⚠ A session is kept only once it is signed in: one whose login failed would send
                // nothing, and its server's "authentication required" read as a refusal for good.
                val client = smtp ?: try {
                    connect(sending).also { opened ->
                        try {
                            opened.login(account.username.get(), password)
                        } catch (e: Throwable) {
                            opened.close()
                            throw e
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Not reached, not protected, or not signed in: every message would fail the
                    // same way, so they all wait for the next run.
                    return outcome
                }
                smtp = client
                try {
                    client.send(account.address.get(), built.recipients, built.bytes)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SmtpException) {
                    when (e.reason) {
                        SmtpException.Reason.REFUSED -> {
                            giveUp(entry, MailOutboxEntry.Failure.REFUSED)
                            outcome.failed++
                            continue
                        }
                        SmtpException.Reason.TOO_LARGE -> {
                            giveUp(entry, MailOutboxEntry.Failure.TOO_LARGE)
                            outcome.failed++
                            continue
                        }
                        // ⚠⚠ It may have been delivered: noted as sent, so its copy joins the row if it
                        // was, and said to the user rather than sent again.
                        SmtpException.Reason.UNKNOWN -> {
                            state.awaited[built.messageIdHeader] =
                                MailAccountState.Awaited(message.messageId.get(), components.nowEpochMs(), built.messageIdHeader)
                            saveState()
                            failures.remove(key)
                            giveUp(entry, MailOutboxEntry.Failure.UNKNOWN)
                            outcome.failed++
                            return outcome
                        }
                        SmtpException.Reason.AUTH_FAILED, SmtpException.Reason.INSECURE -> return outcome
                        SmtpException.Reason.TEMPORARY -> if (countFailure(key, entry, outcome)) continue else return outcome
                        SmtpException.Reason.PROTOCOL, SmtpException.Reason.CLOSED -> {
                            countFailure(key, entry, outcome)
                            return outcome
                        }
                    }
                } catch (e: ImapException) {
                    // The session broke before the message was handed over: nothing was sent.
                    countFailure(key, entry, outcome)
                    return outcome
                } catch (e: Exception) {
                    println("MailAccountSender -> ${e::class.simpleName}")
                    countFailure(key, entry, outcome)
                    return outcome
                }
                // ⚠⚠ Noted before anything else, so a run that stops from here on never sends it again.
                val now = components.nowEpochMs()
                state.awaited[built.messageIdHeader] = MailAccountState.Awaited(message.messageId.get(), now, built.messageIdHeader)
                saveState()
                failures.remove(key)
                drop(entry)
                outcome.sent++
                if (!gmail) keepSentCopy(imap, mirrored, built.bytes)
            }
            return outcome
        } finally {
            smtp?.quit()
        }
    }

    /** The message as sent and as kept in Sent (no Bcc header in it), and its envelope recipients. */
    private class Built(val bytes: ByteArray, val recipients: List<String>, val messageIdHeader: String)

    /** The message as the internet carries it, or `null` while a piece of it is not on this device. */
    private suspend fun build(message: MailMessage, account: MailAccount, files: FileDatabase): Built? {
        val pieces = sessionContext.completePiecesOf(message) ?: return null
        val bodyBytes = pieces.body?.let { sessionContext.pieceBytes(it, files) ?: return null }
        val attachments = pieces.attachments.map { piece ->
            val bytes = sessionContext.pieceBytes(piece, files) ?: return null
            MimeAttachment(
                fileName = piece.fileName.get(),
                mimeType = piece.mimeType.get(),
                bytes = bytes,
                contentId = piece.inlineCid.get().takeIf { it.isNotEmpty() },
            )
        }
        val (text, html) = when (message.bodyFormat.get()) {
            MailBodyFormat.HTML -> {
                val markup = bodyBytes?.decodeToString() ?: return null
                MailHtml.toPlainText(markup) to markup
            }
            MailBodyFormat.TEXT -> (bodyBytes?.decodeToString() ?: return null) to null
            else -> message.body.get() to null
        }
        val parties = message.parties()
        fun addresses(role: String) = parties.filter { it.role == role }.map { MimeAddress(it.address, it.displayName) }
        val messageIdHeader = message.internetMessageId.get().ifEmpty { internetMessageIdFor(message.messageId.get(), account.address.get()) }
        val bytes = MailMimeWriter.write(
            MimeOutgoing(
                from = MimeAddress(account.address.get()),
                to = addresses(MailParty.Role.TO),
                cc = addresses(MailParty.Role.CC),
                replyTo = addresses(MailParty.Role.REPLY_TO),
                subject = message.subject.get(),
                dateEpochMs = message.sentAtEpochMs.get(),
                messageId = messageIdHeader,
                inReplyTo = message.inReplyTo.get().ifEmpty { null },
                references = message.references.get().split(' ').filter { it.isNotEmpty() },
                text = text,
                html = html,
                attachments = attachments,
            ),
        )
        val recipients = parties
            .filter { it.role == MailParty.Role.TO || it.role == MailParty.Role.CC || it.role == MailParty.Role.BCC }
            .map { it.address }
            .distinct()
        if (recipients.isEmpty()) return null
        return Built(bytes, recipients, messageIdHeader)
    }

    /**
     * A copy in the mailbox Mail mirrors as Sent, read and so never unread there. ⚠ A server that
     * refuses it only loses the server's copy: the message went, and Mail's Sent row stays.
     */
    private suspend fun keepSentCopy(imap: ImapClient, mirrored: Map<String, String>, message: ByteArray) {
        val sent = mirrored.entries.firstOrNull { it.value == MailFolder.SENT }?.key ?: return
        try {
            imap.append(sent, listOf("\\Seen"), message)
        } catch (e: ImapException) {
            if (e.reason != ImapException.Reason.NO && e.reason != ImapException.Reason.BAD) throw e
        }
    }

    /**
     * Counts one more failure of [entry]; at [MAX_TRIES], gives it up. True when given up, so the
     * run can go on to the next message.
     */
    private fun countFailure(key: String, entry: MailOutboxEntry, outcome: Outcome): Boolean {
        val tries = (failures[key] ?: 0) + 1
        if (tries < MAX_TRIES) {
            failures[key] = tries
            return false
        }
        failures.remove(key)
        giveUp(entry, MailOutboxEntry.Failure.GAVE_UP)
        outcome.failed++
        return true
    }

    /** A copy not mirrored within [AWAIT_MS] never will be: its server keeps none, or changed its id. */
    private fun forgetOldAwaited(state: MailAccountState) {
        val now = components.nowEpochMs()
        state.awaited.values.removeAll { now - it.sentAtEpochMs > AWAIT_MS }
    }

    private fun drop(entry: MailOutboxEntry) {
        val dataId = sessionContext.outboxEntryDataId(entry.entryId.get())
        sessionContext.deleteData(dataId)
        components.tombstoneEmitter?.emit(targetEntityId = dataId, targetEntityType = MailOutboxEntry.ID)
    }

    private fun giveUp(entry: MailOutboxEntry, failure: String) {
        sessionContext.saveData(
            MailOutboxEntry.create(
                context = sessionContext.context,
                messageId = entry.messageId.get(),
                recipientFingerprint = entry.recipientFingerprint.get(),
                queuedAtEpochMs = entry.queuedAtEpochMs.get(),
                state = MailOutboxEntry.State.FAILED,
                failure = failure,
            )
        )
    }

    companion object {
        /** How many temporary refusals or broken sessions one message gets before it is given up. */
        const val MAX_TRIES = 5

        /** How long a sent message's copy is looked for on the server. */
        const val AWAIT_MS = 30L * 24 * 60 * 60 * 1000

        /** [security] as the connector takes it. */
        fun securityOf(security: String): ImapSecurity = ImapSecurity.valueOf(security)
    }
}
