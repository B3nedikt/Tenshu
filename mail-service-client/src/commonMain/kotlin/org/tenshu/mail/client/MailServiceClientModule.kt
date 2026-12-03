package org.tenshu.mail.client

import org.tenshu.core.common.impl.CompositeRo
import org.tenshu.core.common.module.operation
import org.tenshu.core.common.module.service
import org.tenshu.core.common.module.tModule
import org.tenshu.core.common.module.type
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.mail.DeleteMailMessage
import org.tenshu.mail.MailService
import org.tenshu.mail.MailSyncResult
import org.tenshu.mail.MoveMailMessage
import org.tenshu.mail.SaveMailDraft
import org.tenshu.mail.SendMailMessage
import org.tenshu.mail.SetMailMessageRead
import org.tenshu.mail.SyncMail
import org.tenshu.mail.AddMailAttachment
import org.tenshu.mail.GetMailAttachmentData
import org.tenshu.mail.RemoveMailAttachment
import org.tenshu.mail.client.impl.AddMailAttachmentRo
import org.tenshu.mail.client.impl.GetMailAttachmentDataRo
import org.tenshu.mail.client.impl.RemoveMailAttachmentRo
import org.tenshu.mail.client.impl.DeleteMailMessageRo
import org.tenshu.mail.client.impl.MailServiceRo
import org.tenshu.mail.client.impl.MoveMailMessageRo
import org.tenshu.mail.client.impl.SaveMailDraftRo
import org.tenshu.mail.client.impl.SendMailMessageRo
import org.tenshu.mail.client.impl.SetMailMessageReadRo
import org.tenshu.mail.client.impl.SyncMailRo

/**
 * ⚠ The `roFactory` registration is what dispatch actually resolves: declaring an operation's
 * schema alone leaves every call dying as an opaque `error/internal`.
 */
val mailServiceClientModule = tModule {

    operation(
        interfaceClass = SaveMailDraft::class,
        protocolSchema = SaveMailDraft.Schema,
        roFactory = ::SaveMailDraftRo
    )

    operation(
        interfaceClass = MoveMailMessage::class,
        protocolSchema = MoveMailMessage.Schema,
        roFactory = ::MoveMailMessageRo
    )

    operation(
        interfaceClass = SetMailMessageRead::class,
        protocolSchema = SetMailMessageRead.Schema,
        roFactory = ::SetMailMessageReadRo
    )

    operation(
        interfaceClass = DeleteMailMessage::class,
        protocolSchema = DeleteMailMessage.Schema,
        roFactory = ::DeleteMailMessageRo
    )

    operation(
        interfaceClass = SendMailMessage::class,
        protocolSchema = SendMailMessage.Schema,
        roFactory = ::SendMailMessageRo
    )

    operation(
        interfaceClass = SyncMail::class,
        protocolSchema = SyncMail.Schema,
        roFactory = ::SyncMailRo
    )

    operation(
        interfaceClass = AddMailAttachment::class,
        protocolSchema = AddMailAttachment.Schema,
        roFactory = ::AddMailAttachmentRo
    )

    operation(
        interfaceClass = RemoveMailAttachment::class,
        protocolSchema = RemoveMailAttachment.Schema,
        roFactory = ::RemoveMailAttachmentRo
    )

    operation(
        interfaceClass = GetMailAttachmentData::class,
        protocolSchema = GetMailAttachmentData.Schema,
        roFactory = ::GetMailAttachmentDataRo
    )

    // The typed RO for `SyncMail`'s return value. ⚠ Without it the call dies before it is sent,
    // with "No request object factory registered" — `MailExchangeTest` runs through it.
    type(
        interfaceClass = MailSyncResult::class,
        dataSchema = MailSyncResult.Schema,
        roFactory = { chain, ctx ->
            object : CompositeRo(chain, ctx, MailSyncResult.Schema), MailSyncResult {
                override val schema: CompositeSchema get() = MailSyncResult.Schema
            }
        }
    )

    service(
        interfaceClass = MailService::class,
        serviceSchema = MailService.Schema,
        roFactory = ::MailServiceRo
    )
}
