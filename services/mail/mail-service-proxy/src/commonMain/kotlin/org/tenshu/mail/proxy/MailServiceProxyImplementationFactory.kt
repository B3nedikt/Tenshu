package org.tenshu.mail.proxy

import org.tenshu.core.common.proxy.executor.OperationImplementation
import org.tenshu.mail.AddMailAccount
import org.tenshu.mail.SetMailAccountSending
import org.tenshu.mail.DiscoverMailServers
import org.tenshu.mail.MirrorMailAccounts
import org.tenshu.mail.RemoveMailAccount
import org.tenshu.mail.proxy.impl.AddMailAccountImplementation
import org.tenshu.mail.proxy.impl.SetMailAccountSendingImplementation
import org.tenshu.mail.proxy.impl.DiscoverMailServersImplementation
import org.tenshu.mail.proxy.impl.MirrorMailAccountsImplementation
import org.tenshu.mail.proxy.impl.RemoveMailAccountImplementation
import org.tenshu.mail.AddMailAttachment
import org.tenshu.mail.DeleteMailMessage
import org.tenshu.mail.GetMailAttachmentBytes
import org.tenshu.mail.GetMailAttachmentData
import org.tenshu.mail.MailService
import org.tenshu.mail.MoveMailMessage
import org.tenshu.mail.ImportMailMessage
import org.tenshu.mail.PublishMailDraft
import org.tenshu.mail.RemoveMailAttachment
import org.tenshu.mail.SaveMailDraft
import org.tenshu.mail.SendMailMessage
import org.tenshu.mail.SetMailMessageRead
import org.tenshu.mail.SyncMail
import org.tenshu.mail.RegisterMailAddress
import org.tenshu.mail.ReleaseMailAddress
import org.tenshu.mail.RotateMailInboxKey
import org.tenshu.mail.proxy.impl.RotateMailInboxKeyImplementation
import org.tenshu.mail.proxy.impl.RegisterMailAddressImplementation
import org.tenshu.mail.proxy.impl.ReleaseMailAddressImplementation
import org.tenshu.mail.proxy.impl.AddMailAttachmentImplementation
import org.tenshu.mail.proxy.impl.DeleteMailMessageImplementation
import org.tenshu.mail.proxy.impl.GetMailAttachmentBytesImplementation
import org.tenshu.mail.proxy.impl.GetMailAttachmentDataImplementation
import org.tenshu.mail.proxy.impl.ImportMailMessageImplementation
import org.tenshu.mail.proxy.impl.PublishMailDraftImplementation
import org.tenshu.mail.proxy.impl.RemoveMailAttachmentImplementation
import org.tenshu.mail.proxy.impl.MoveMailMessageImplementation
import org.tenshu.mail.proxy.impl.SaveMailDraftImplementation
import org.tenshu.mail.proxy.impl.SendMailMessageImplementation
import org.tenshu.mail.proxy.impl.SetMailMessageReadImplementation
import org.tenshu.mail.proxy.impl.SyncMailImplementation
import org.tenshu.mail.CreateMailLabel
import org.tenshu.mail.proxy.impl.CreateMailLabelImplementation
import org.tenshu.mail.UpdateMailLabel
import org.tenshu.mail.proxy.impl.UpdateMailLabelImplementation
import org.tenshu.mail.DeleteMailLabel
import org.tenshu.mail.proxy.impl.DeleteMailLabelImplementation
import org.tenshu.mail.ReorderMailLabel
import org.tenshu.mail.proxy.impl.ReorderMailLabelImplementation
import org.tenshu.mail.ApplyMailLabel
import org.tenshu.mail.proxy.impl.ApplyMailLabelImplementation
import org.tenshu.mail.RemoveMailLabel
import org.tenshu.mail.proxy.impl.RemoveMailLabelImplementation

/**
 * @param components the host's clock, tombstone emitter and mail transport; see
 *   [MailProxyComponents] for what each is for and what leaving one out costs.
 * @return `null` for an id this service does not own, so factories can be chained with `?:`.
 */
fun mailServiceProxyImplementationFactory(
    id: String,
    components: MailProxyComponents,
): OperationImplementation? = when (id) {
    SaveMailDraft.ID -> SaveMailDraftImplementation(components)
    MoveMailMessage.ID -> MoveMailMessageImplementation(components.nowEpochMs)
    SetMailMessageRead.ID -> SetMailMessageReadImplementation(components.nowEpochMs)
    DeleteMailMessage.ID -> DeleteMailMessageImplementation(components)
    SendMailMessage.ID -> SendMailMessageImplementation(components)
    SyncMail.ID -> SyncMailImplementation(components)
    AddMailAttachment.ID -> AddMailAttachmentImplementation(components)
    RemoveMailAttachment.ID -> RemoveMailAttachmentImplementation(components)
    PublishMailDraft.ID -> PublishMailDraftImplementation(components)
    ImportMailMessage.ID -> ImportMailMessageImplementation(components)
    RegisterMailAddress.ID -> RegisterMailAddressImplementation(components)
    ReleaseMailAddress.ID -> ReleaseMailAddressImplementation(components)
    RotateMailInboxKey.ID -> RotateMailInboxKeyImplementation(components)
    GetMailAttachmentData.ID -> GetMailAttachmentDataImplementation(components)
    CreateMailLabel.ID -> CreateMailLabelImplementation(components.nowEpochMs)
    UpdateMailLabel.ID -> UpdateMailLabelImplementation(components.nowEpochMs)
    DeleteMailLabel.ID -> DeleteMailLabelImplementation(components)
    ReorderMailLabel.ID -> ReorderMailLabelImplementation(components.nowEpochMs)
    ApplyMailLabel.ID -> ApplyMailLabelImplementation(components.nowEpochMs)
    RemoveMailLabel.ID -> RemoveMailLabelImplementation(components.nowEpochMs)
    GetMailAttachmentBytes.ID -> GetMailAttachmentBytesImplementation(components)
    AddMailAccount.ID -> AddMailAccountImplementation(components)
    SetMailAccountSending.ID -> SetMailAccountSendingImplementation(components)
    DiscoverMailServers.ID -> DiscoverMailServersImplementation(components)
    RemoveMailAccount.ID -> RemoveMailAccountImplementation(components)
    MirrorMailAccounts.ID -> MirrorMailAccountsImplementation(components)
    else -> null
}

/**
 * As above, for a host that can only build its components at dispatch time (its tombstone emitter
 * is filled after the factory chain is assembled). [components] is called only for an id this
 * service owns, so every other operation's dispatch builds nothing.
 */
fun mailServiceProxyImplementationFactory(
    id: String,
    components: () -> MailProxyComponents,
): OperationImplementation? =
    if (id.startsWith("${MailService.ID}/")) mailServiceProxyImplementationFactory(id, components()) else null
