package org.tenshu.mail.common.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.mail.MailAttachment

internal class MailAttachmentDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), MailAttachment {

    override val schema: CompositeSchema
        get() = MailAttachment.Schema
}
