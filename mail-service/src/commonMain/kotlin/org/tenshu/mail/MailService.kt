package org.tenshu.mail

import org.tenshu.core.Service
import org.tenshu.core.collection.list.TList
import org.tenshu.core.schema.ServiceSchema
import org.tenshu.core.schema.service
import org.tenshu.core.schema.serviceDataRelation
import org.tenshu.core.schema.typeOf

/**
 * The mail service (`docs/proposals/mail-private-email-service.md` §3.6).
 *
 * Its relations are read with the standard chain DSL:
 *
 * ```
 * service.messages.search<MailMessage> { folder equalTo MailFolder.INBOX }
 * service.messages.search<MailMessage> { threadId equalTo id }
 * service.outbox.search<MailOutboxEntry> { messageId equalTo id }   // still being delivered?
 * ```
 *
 * Mail between two Tenshu contacts only. A message is sent with [sendMailMessage], which is a
 * local write, and moved over the network by [syncMail], which both delivers what is owed and
 * collects what has arrived.
 */
interface MailService : Service {

    override val schema: ServiceSchema get() = Schema

    val messages: TList<MailMessage>

    /** Deliveries still owed, or given up. Empty when everything sent has reached its mailbox. */
    val outbox: TList<MailOutboxEntry>

    /**
     * Every attachment row this device knows. ⚠ A message's attachments are only the rows of its
     * current `contentId` ([MailAttachment]): filter on both `messageId` and `contentId`.
     */
    val attachments: TList<MailAttachment>

    companion object {
        const val ID = "tenshu/mail/service"

        val Schema: ServiceSchema = service(
            id = ID,
            version = 1,
            relations = listOf(
                // `maintained`: the generic RelationMaintainer files every locally-known row,
                // whether an operation saved it or sync delivered it.
                serviceDataRelation(
                    id = Relations.MESSAGES,
                    type = TList.typeOf(MailMessage.Schema),
                    maintained = true,
                ),
                serviceDataRelation(
                    id = Relations.OUTBOX,
                    type = TList.typeOf(MailOutboxEntry.Schema),
                    maintained = true,
                ),
                serviceDataRelation(
                    id = Relations.ATTACHMENTS,
                    type = TList.typeOf(MailAttachment.Schema),
                    maintained = true,
                ),
            ),
        )
    }

    object Relations {
        const val MESSAGES = "$ID/messages"
        const val OUTBOX = "$ID/outbox"
        const val ATTACHMENTS = "$ID/attachments"
    }
}
