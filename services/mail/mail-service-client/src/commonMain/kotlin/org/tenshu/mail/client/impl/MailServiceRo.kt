package org.tenshu.mail.client.impl

import org.tenshu.core.collection.list.TList
import org.tenshu.core.common.impl.ServiceRo
import org.tenshu.core.core.TComponent
import org.tenshu.core.core.TContext
import org.tenshu.core.request.RequestChain
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailLabelEntry
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailOutboxEntry
import org.tenshu.mail.MailService

internal class MailServiceRo(
    override val requestChain: RequestChain,
    context: TContext,
) : MailService, ServiceRo(requestChain, context) {

    override val components: Map<String, TComponent>
        get() = context.components

    override val messages: TList<MailMessage>
        get() = serviceRelation(MailService.Relations.MESSAGES, MailMessage.Schema)

    override val outbox: TList<MailOutboxEntry>
        get() = serviceRelation(MailService.Relations.OUTBOX, MailOutboxEntry.Schema)

    override val attachments: TList<MailAttachment>
        get() = serviceRelation(MailService.Relations.ATTACHMENTS, MailAttachment.Schema)

    override val labels: TList<MailLabel>
        get() = serviceRelation(MailService.Relations.LABELS, MailLabel.Schema)

    override val labelEntries: TList<MailLabelEntry>
        get() = serviceRelation(MailService.Relations.LABEL_ENTRIES, MailLabelEntry.Schema)
}
