package org.tenshu.mail

import org.tenshu.core.Data
import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.string
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/**
 * Create or rewrite a draft.
 *
 * [messageId] is chosen by the caller, so a draft has its id before its first save. A new draft
 * starts its own conversation unless [threadId] names one; an existing draft keeps the thread,
 * folder and read state it has, and only its content is replaced.
 *
 * Fails if [messageId] names a message that is not an unsent draft: sent and received mail is
 * never rewritten.
 *
 * @param recipients every party but the sender: `TO`, `CC`, `BCC` and `REPLY_TO` entries. A draft
 *   may name anyone; sending refuses what this version cannot deliver yet (`SendMailMessage`).
 * @param body the plain-text body. When [htmlBody] is given, its plain-text rendering.
 * @param htmlBody an HTML body, or `null` for a plain-text message. An HTML body, and a plain body
 *   longer than `MailBodyFormat.INLINE_MAX_CHARS`, is kept whole on the realm's content plane as
 *   the message's body piece (`MailMessage.bodyFormat`); the row keeps the start of [body].
 *   At most `MailBodyFormat.MAX_BYTES` UTF-8 bytes.
 * @param fromAccountId the account at another provider the message is to be sent from (§3.11
 *   *Sending from an account*), or `null` for a message to the user's Tenshu contacts. Saved on
 *   every save, so a draft can change where it goes from. ⚠ Must name an account that can send.
 * @param replyToMessageId the message this one answers, or `null`. A message from the internet
 *   gives the draft its `In-Reply-To` and `References`, so the recipients' mail programs thread the
 *   answer under it. Read on the first save only.
 */
suspend fun MailService.saveMailDraft(
    messageId: String,
    recipients: List<MailParty>,
    subject: String,
    body: String,
    threadId: String? = null,
    htmlBody: String? = null,
    fromAccountId: String? = null,
    replyToMessageId: String? = null,
): TResult<Data?> =
    findOperation<SaveMailDraft>(SaveMailDraft.ID)
        .saveMailDraft(messageId, MailParty.encode(recipients), subject, body, threadId, htmlBody, fromAccountId, replyToMessageId)
        .asTaskInteractor<Data?>()
        .execute()

interface SaveMailDraft : Operation {

    override val schema: OperationSchema get() = Schema

    /** @param recipients as [MailParty.encode] writes them. */
    fun saveMailDraft(
        messageId: String,
        recipients: String,
        subject: String,
        body: String,
        threadId: String?,
        htmlBody: String?,
        fromAccountId: String?,
        replyToMessageId: String?,
    ): RequestObject

    companion object {
        const val ID = "${MailService.ID}/saveMailDraft"

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = {
                string(id = Params.MESSAGE_ID)
                string(id = Params.RECIPIENTS)
                string(id = Params.SUBJECT)
                string(id = Params.BODY)
                string(id = Params.THREAD_ID, isOptional = true)
                string(id = Params.HTML_BODY, isOptional = true)
                // Mail service version 6 (§3.11 *Sending from an account*).
                string(id = Params.FROM_ACCOUNT_ID, isOptional = true)
                string(id = Params.REPLY_TO_MESSAGE_ID, isOptional = true)
            },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val MESSAGE_ID = "$ID/messageId"
        const val RECIPIENTS = "$ID/recipients"
        const val SUBJECT = "$ID/subject"
        const val BODY = "$ID/body"
        const val THREAD_ID = "$ID/threadId"
        const val HTML_BODY = "$ID/htmlBody"
        const val FROM_ACCOUNT_ID = "$ID/fromAccountId"
        const val REPLY_TO_MESSAGE_ID = "$ID/replyToMessageId"
    }
}
