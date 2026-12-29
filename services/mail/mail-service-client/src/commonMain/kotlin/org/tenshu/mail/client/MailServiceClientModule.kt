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
import org.tenshu.mail.GetMailAttachmentBytes
import org.tenshu.mail.GetMailAttachmentData
import org.tenshu.mail.ImportMailMessage
import org.tenshu.mail.AddMailAccount
import org.tenshu.mail.SetMailAccountSending
import org.tenshu.mail.DiscoverMailServers
import org.tenshu.mail.MirrorMailAccounts
import org.tenshu.mail.RegisterMailAddress
import org.tenshu.mail.RemoveMailAccount
import org.tenshu.mail.ReleaseMailAddress
import org.tenshu.mail.client.impl.AddMailAccountRo
import org.tenshu.mail.client.impl.SetMailAccountSendingRo
import org.tenshu.mail.client.impl.DiscoverMailServersRo
import org.tenshu.mail.client.impl.MirrorMailAccountsRo
import org.tenshu.mail.client.impl.RegisterMailAddressRo
import org.tenshu.mail.client.impl.RemoveMailAccountRo
import org.tenshu.mail.client.impl.ReleaseMailAddressRo
import org.tenshu.mail.RotateMailInboxKey
import org.tenshu.mail.client.impl.RotateMailInboxKeyRo
import org.tenshu.mail.PublishMailDraft
import org.tenshu.mail.RemoveMailAttachment
import org.tenshu.mail.client.impl.AddMailAttachmentRo
import org.tenshu.mail.client.impl.GetMailAttachmentBytesRo
import org.tenshu.mail.client.impl.GetMailAttachmentDataRo
import org.tenshu.mail.client.impl.ImportMailMessageRo
import org.tenshu.mail.client.impl.PublishMailDraftRo
import org.tenshu.mail.client.impl.RemoveMailAttachmentRo
import org.tenshu.mail.client.impl.DeleteMailMessageRo
import org.tenshu.mail.client.impl.MailServiceRo
import org.tenshu.mail.client.impl.MoveMailMessageRo
import org.tenshu.mail.client.impl.SaveMailDraftRo
import org.tenshu.mail.client.impl.SendMailMessageRo
import org.tenshu.mail.client.impl.SetMailMessageReadRo
import org.tenshu.mail.client.impl.SyncMailRo
import org.tenshu.mail.CreateMailLabel
import org.tenshu.mail.client.impl.CreateMailLabelRo
import org.tenshu.mail.UpdateMailLabel
import org.tenshu.mail.client.impl.UpdateMailLabelRo
import org.tenshu.mail.DeleteMailLabel
import org.tenshu.mail.client.impl.DeleteMailLabelRo
import org.tenshu.mail.ReorderMailLabel
import org.tenshu.mail.client.impl.ReorderMailLabelRo
import org.tenshu.mail.ApplyMailLabel
import org.tenshu.mail.client.impl.ApplyMailLabelRo
import org.tenshu.mail.RemoveMailLabel
import org.tenshu.mail.client.impl.RemoveMailLabelRo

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
        interfaceClass = PublishMailDraft::class,
        protocolSchema = PublishMailDraft.Schema,
        roFactory = ::PublishMailDraftRo
    )

    operation(
        interfaceClass = ImportMailMessage::class,
        protocolSchema = ImportMailMessage.Schema,
        roFactory = ::ImportMailMessageRo
    )

    operation(
        interfaceClass = RegisterMailAddress::class,
        protocolSchema = RegisterMailAddress.Schema,
        roFactory = ::RegisterMailAddressRo
    )
    operation(
        interfaceClass = AddMailAccount::class,
        protocolSchema = AddMailAccount.Schema,
        roFactory = ::AddMailAccountRo
    )
    operation(
        interfaceClass = SetMailAccountSending::class,
        protocolSchema = SetMailAccountSending.Schema,
        roFactory = ::SetMailAccountSendingRo
    )
    operation(
        interfaceClass = DiscoverMailServers::class,
        protocolSchema = DiscoverMailServers.Schema,
        roFactory = ::DiscoverMailServersRo
    )
    operation(
        interfaceClass = RemoveMailAccount::class,
        protocolSchema = RemoveMailAccount.Schema,
        roFactory = ::RemoveMailAccountRo
    )
    operation(
        interfaceClass = MirrorMailAccounts::class,
        protocolSchema = MirrorMailAccounts.Schema,
        roFactory = ::MirrorMailAccountsRo
    )

    operation(
        interfaceClass = ReleaseMailAddress::class,
        protocolSchema = ReleaseMailAddress.Schema,
        roFactory = ::ReleaseMailAddressRo
    )

    operation(
        interfaceClass = RotateMailInboxKey::class,
        protocolSchema = RotateMailInboxKey.Schema,
        roFactory = ::RotateMailInboxKeyRo
    )

    operation(
        interfaceClass = GetMailAttachmentData::class,
        protocolSchema = GetMailAttachmentData.Schema,
        roFactory = ::GetMailAttachmentDataRo
    )

    operation(
        interfaceClass = CreateMailLabel::class,
        protocolSchema = CreateMailLabel.Schema,
        roFactory = ::CreateMailLabelRo
    )

    operation(
        interfaceClass = UpdateMailLabel::class,
        protocolSchema = UpdateMailLabel.Schema,
        roFactory = ::UpdateMailLabelRo
    )

    operation(
        interfaceClass = DeleteMailLabel::class,
        protocolSchema = DeleteMailLabel.Schema,
        roFactory = ::DeleteMailLabelRo
    )

    operation(
        interfaceClass = ReorderMailLabel::class,
        protocolSchema = ReorderMailLabel.Schema,
        roFactory = ::ReorderMailLabelRo
    )

    operation(
        interfaceClass = ApplyMailLabel::class,
        protocolSchema = ApplyMailLabel.Schema,
        roFactory = ::ApplyMailLabelRo
    )

    operation(
        interfaceClass = RemoveMailLabel::class,
        protocolSchema = RemoveMailLabel.Schema,
        roFactory = ::RemoveMailLabelRo
    )

    // The on-demand resolver of `MailAttachment.Bytes`.
    operation(
        interfaceClass = GetMailAttachmentBytes::class,
        protocolSchema = GetMailAttachmentBytes.Schema,
        roFactory = ::GetMailAttachmentBytesRo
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
