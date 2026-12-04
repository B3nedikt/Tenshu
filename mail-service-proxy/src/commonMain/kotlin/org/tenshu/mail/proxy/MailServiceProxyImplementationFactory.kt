package org.tenshu.mail.proxy

import org.tenshu.core.common.proxy.executor.OperationImplementation
import org.tenshu.mail.AddMailAttachment
import org.tenshu.mail.DeleteMailMessage
import org.tenshu.mail.GetMailAttachmentData
import org.tenshu.mail.MailService
import org.tenshu.mail.MoveMailMessage
import org.tenshu.mail.RemoveMailAttachment
import org.tenshu.mail.SaveMailDraft
import org.tenshu.mail.SendMailMessage
import org.tenshu.mail.SetMailMessageRead
import org.tenshu.mail.SyncMail
import org.tenshu.mail.proxy.impl.AddMailAttachmentImplementation
import org.tenshu.mail.proxy.impl.DeleteMailMessageImplementation
import org.tenshu.mail.proxy.impl.GetMailAttachmentDataImplementation
import org.tenshu.mail.proxy.impl.RemoveMailAttachmentImplementation
import org.tenshu.mail.proxy.impl.MoveMailMessageImplementation
import org.tenshu.mail.proxy.impl.SaveMailDraftImplementation
import org.tenshu.mail.proxy.impl.SendMailMessageImplementation
import org.tenshu.mail.proxy.impl.SetMailMessageReadImplementation
import org.tenshu.mail.proxy.impl.SyncMailImplementation

/**
 * @param components the host's clock, tombstone emitter and mail transport; see
 *   [MailProxyComponents] for what each is for and what leaving one out costs.
 * @return `null` for an id this service does not own, so factories can be chained with `?:`.
 */
fun mailServiceProxyImplementationFactory(
    id: String,
    components: MailProxyComponents,
): OperationImplementation? = when (id) {
    SaveMailDraft.ID -> SaveMailDraftImplementation(components.nowEpochMs)
    MoveMailMessage.ID -> MoveMailMessageImplementation(components.nowEpochMs)
    SetMailMessageRead.ID -> SetMailMessageReadImplementation(components.nowEpochMs)
    DeleteMailMessage.ID -> DeleteMailMessageImplementation(components)
    SendMailMessage.ID -> SendMailMessageImplementation(components)
    SyncMail.ID -> SyncMailImplementation(components)
    AddMailAttachment.ID -> AddMailAttachmentImplementation(components)
    RemoveMailAttachment.ID -> RemoveMailAttachmentImplementation(components)
    GetMailAttachmentData.ID -> GetMailAttachmentDataImplementation(components)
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
